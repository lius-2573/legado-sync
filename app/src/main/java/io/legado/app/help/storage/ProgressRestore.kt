package io.legado.app.help.storage

import androidx.annotation.Keep
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.constant.BookType
import io.legado.app.data.entities.BookProgress
import java.io.InputStream
import java.util.zip.ZipInputStream

internal data class RestoreShelfBook(
    val url: String,
    val progress: BookProgress,
    val chapters: Int,
    val inUse: Boolean
) {
    fun accepts(p: BookProgress) = p.name == progress.name && p.author == progress.author &&
        p.durChapterIndex in 0 until Int.MAX_VALUE && p.durChapterPos in 0 until Int.MAX_VALUE &&
        (chapters == 0 || p.durChapterIndex < chapters)
}

internal enum class RestoreStatus { NEWER, ROLLBACK, UNCHANGED, MISSING, OUT_OF_RANGE, IN_USE }

internal data class RestoreRow(val backup: BookProgress, val local: RestoreShelfBook?) {
    val status: RestoreStatus = when {
        local == null -> RestoreStatus.MISSING
        local.inUse -> RestoreStatus.IN_USE
        !local.accepts(backup) -> RestoreStatus.OUT_OF_RANGE
        backup.durChapterIndex == local.progress.durChapterIndex &&
            backup.durChapterPos == local.progress.durChapterPos -> RestoreStatus.UNCHANGED
        backup.durChapterTime <= local.progress.durChapterTime ||
            backup.durChapterIndex < local.progress.durChapterIndex ||
            (backup.durChapterIndex == local.progress.durChapterIndex &&
                backup.durChapterPos < local.progress.durChapterPos) -> RestoreStatus.ROLLBACK
        else -> RestoreStatus.NEWER
    }
    val selectable get() = status == RestoreStatus.NEWER || status == RestoreStatus.ROLLBACK

    fun change(force: Boolean): RestoreChange? {
        if (local == null || !selectable || (!force && status != RestoreStatus.NEWER)) return null
        return RestoreChange(local.url, local.progress, backup)
    }
}

@Keep
internal data class RestoreChange(val url: String, val before: BookProgress, val after: BookProgress) {
    fun reverse() = RestoreChange(url, after, before)

    // A different URL is fine across devices, but not if the local book was replaced after preview.
    fun stillApplies(book: RestoreShelfBook?): Boolean = book != null && !book.inUse &&
        book.url == url && book.accepts(after) && book.progress.name == before.name &&
        book.progress.author == before.author && book.progress.durChapterIndex == before.durChapterIndex &&
        book.progress.durChapterPos == before.durChapterPos && book.progress.durChapterTime == before.durChapterTime &&
        book.progress.durChapterTitle == before.durChapterTitle
}

internal data class RestorePreview(val rows: List<RestoreRow>, val total: Int)

internal class RestoreSelection(rows: List<RestoreRow>) {
    private val available = rows.filterTo(linkedSetOf()) { it.selectable }
    private val checked = available.filterTo(linkedSetOf()) { it.status == RestoreStatus.NEWER }
    val selected: Set<RestoreRow> get() = checked
    val canSelect get() = available.isNotEmpty()
    val allSelected get() = checked.size == available.size

    fun toggle(row: RestoreRow) {
        if (row in available && !checked.add(row)) checked.remove(row)
    }

    fun toggleAll() {
        if (allSelected) checked.clear() else checked.addAll(available)
    }
}

/** Read only the shelf entry. Never unpack preferences, layouts or book files in this mode. */
internal object ProgressRestore {
    fun preview(
        input: InputStream,
        checkActive: () -> Unit = {},
        local: (BookProgress) -> RestoreShelfBook?
    ): RestorePreview {
        var total = 0
        val positions = read(input) {
            checkActive()
            total++
        }
        val rows = positions.map { RestoreRow(it, local(it)) }.sortedBy { it.status }
        return RestorePreview(rows, total)
    }

    fun read(input: InputStream, onRow: () -> Unit = {}): List<BookProgress> {
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: return emptyList()
                if (entry.name != "bookshelf.json" || entry.isDirectory) continue
                val reader = JsonReader(zip.bufferedReader())
                val positions = linkedMapOf<Pair<String, String>, BookProgress>()
                reader.beginArray()
                while (reader.hasNext()) {
                    onRow()
                    val item = JsonParser.parseReader(reader)
                    if (!item.isJsonObject) continue
                    val p = item.asJsonObject.progress() ?: continue
                    val key = p.name to p.author
                    if (p.durChapterTime > (positions[key]?.durChapterTime ?: 0L)) positions[key] = p
                }
                reader.endArray()
                require(reader.peek() == JsonToken.END_DOCUMENT) { "书架数据格式错误" }
                return positions.values.toList()
            }
        }
    }

    // Missing coordinates must not silently default to the first page.
    private fun JsonObject.progress(): BookProgress? {
        fun field(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString
        val type = field("type")?.toIntOrNull() ?: 0
        if (type and BookType.notShelf != 0) return null
        val name = field("name")?.takeIf { it.isNotBlank() } ?: return null
        val author = field("author") ?: return null
        val index = field("durChapterIndex")?.toIntOrNull() ?: return null
        val pos = field("durChapterPos")?.toIntOrNull() ?: return null
        val time = field("durChapterTime")?.toLongOrNull() ?: return null
        if (index !in 0 until Int.MAX_VALUE || pos !in 0 until Int.MAX_VALUE || time <= 0) return null
        return BookProgress(name, author, index, pos, time, field("durChapterTitle"))
    }
}
