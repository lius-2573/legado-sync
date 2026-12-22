package io.legado.app.help.storage

import androidx.annotation.Keep
import com.google.gson.Gson
import java.io.File

@Keep
internal data class RestoreSnapshot(val time: Long, val changes: List<RestoreChange>)

/** Access is serialized by Backup.mutex. Do not use the ZIP staging area or backed-up preferences. */
internal class RestoreJournal(directory: File, private val gson: Gson) {
    private val file = File(directory, "progress-restore.json")

    fun read(): RestoreSnapshot? = if (!file.exists()) null else {
        requireNotNull(gson.fromJson(file.readText(), RestoreSnapshot::class.java))
    }

    fun save(changes: List<RestoreChange>) {
        if (changes.isEmpty()) return
        val temp = File(file.parentFile, "${file.name}.tmp")
        val snapshot = RestoreSnapshot(System.currentTimeMillis(), changes)
        temp.outputStream().use {
            it.write(gson.toJson(snapshot).toByteArray())
            it.fd.sync()
        }
        // Same directory on internal storage: publish atomically before the first SQL update.
        check(temp.renameTo(file)) { "Cannot save reading progress snapshot" }
    }

    fun clear() {
        check(file.delete() || !file.exists()) { "Cannot remove reading progress snapshot" }
    }
}
