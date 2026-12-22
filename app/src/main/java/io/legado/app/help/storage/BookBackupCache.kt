package io.legado.app.help.storage

import com.google.gson.Gson
import java.io.File

/** File identity is local-only. In particular it must never become part of localBookFiles.json. */
internal data class BookFileStamp(val source: String, val size: Long, val modified: Long) {
    // Avoid caching writes in the same coarse (e.g. FAT) timestamp tick.
    fun reliable() = source.isNotBlank() && size > 0 && modified in 1..(System.currentTimeMillis() - 2_000)
}

/** Disposable private index. A hit requires both a stable local source and a fresh DAV listing. */
internal class BookBackupCache(private val file: File, private val gson: Gson) {
    private data class Entry(val stamp: BookFileStamp, val record: BookFileRecord)

    private val previous = try {
        file.bufferedReader().use { gson.fromJson(it, Array<Entry>::class.java) }
            .associateBy { it.record.bookUrl }
    } catch (_: Exception) {
        emptyMap()
    }
    private val verified = mutableListOf<Entry>()

    fun lookup(url: String, extension: String, stamp: BookFileStamp?, remote: Map<String, Long>): BookFileRecord? {
        if (stamp == null || !stamp.reliable()) return null
        val entry = previous[url] ?: return null
        val record = entry.record
        if (stamp != entry.stamp || record.extension != extension || record.size != stamp.size) return null
        // fileName validates the cached digest, extension and size. Malformed cache = miss.
        val name = runCatching { record.fileName }.getOrNull() ?: return null
        return record.takeIf { remote[name] == record.size }
    }

    fun remember(record: BookFileRecord, before: BookFileStamp?, after: BookFileStamp?) {
        if (before != null && before == after && before.reliable() && before.size == record.size) {
            verified.add(Entry(before, record))
        }
    }

    fun save() {
        file.replaceFromTemp { temp -> temp.bufferedWriter().use { gson.toJson(verified, it) } }
    }
}
