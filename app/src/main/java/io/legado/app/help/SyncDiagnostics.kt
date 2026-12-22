package io.legado.app.help

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import io.legado.app.R
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.config.AppConfig
import io.legado.app.utils.GSON
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.getPrefString
import splitties.init.appCtx
import java.text.DateFormat
import java.util.Date

/** Local, bounded diagnostics. Reading status on the UI thread must never initialize WebDAV. */
object SyncDiagnostics {
    private val prefs by lazy { appCtx.getSharedPreferences("sync_diagnostics", Context.MODE_PRIVATE) }
    private val scope: String get() = MD5Utils.md5Encode(GSON.toJson(listOf(
        appCtx.getPrefString(PreferKey.webDavUrl), AppConfig.webDavDir,
        appCtx.getPrefString(PreferKey.webDavAccount)
    )))
    private fun sourceKey(id: String, name: String, author: String) =
        "$id:book:" + MD5Utils.md5Encode(GSON.toJson(listOf(name, author)))

    private val changes by lazy { MutableLiveData(currentStatus()) }
    val status: LiveData<String> get() = changes
    private fun currentStatus() = prefs.getString("$scope:status", null)
        ?: appCtx.getString(R.string.progress_sync_no_status)

    fun refresh() = changes.postValue(currentStatus())

    @Synchronized
    fun report(status: String, book: BookProgress? = null, success: Boolean = false) {
        val id = scope
        val text = SyncLogPolicy.message(status)
        if (text.isBlank()) return
        val now = System.currentTimeMillis()
        val edit = prefs.edit()
        var changed = text != prefs.getString("$id:status", null)
        if (success && book != null && book.durChapterTime > 0) {
            val key = sourceKey(id, book.name, book.author)
            val source = "${book.durChapterTime}\t${SyncLogPolicy.label(book.deviceName)}"
            if (prefs.getString(key, null) != source) {
                edit.putString(key, source)
                changed = true
            }
        }
        val subject = book?.let { "《${SyncLogPolicy.label(it.name)}》" }.orEmpty()
        val last = prefs.getLong("$id:lastEvent", 0L)
        if (!changed && now - last in 0L until 30_000L &&
            (!success || prefs.getLong("$id:success", 0L) >= last)) return
        if (success) edit.putLong("$id:success", now)
        val log = prefs.getString("$id:log", null).orEmpty()
        edit.putString("$id:status", text).putLong("$id:lastEvent", now)
            .putString("$id:log", SyncLogPolicy.prepend(log, now, "$subject$text")).apply()
        changes.postValue(text)
    }

    fun detail(book: Book): String {
        val entry = prefs.getString(sourceKey(scope, book.name, book.author), null) ?: return ""
        val time = entry.substringBefore('\t').toLongOrNull() ?: return ""
        val device = entry.substringAfter('\t', "").ifBlank { appCtx.getString(R.string.sync_unknown_device) }
        return appCtx.getString(R.string.sync_device_at, device, date(time))
    }

    fun summary(): String {
        val last = prefs.getLong("$scope:success", 0)
        val time = if (last > 0) date(last) else appCtx.getString(R.string.progress_sync_never)
        return appCtx.getString(R.string.progress_sync_details, currentStatus(), time)
    }

    fun log(): String {
        val formatter = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
        return prefs.getString("$scope:log", null).orEmpty().lineSequence().mapNotNull { line ->
            val time = line.substringBefore('\t').toLongOrNull() ?: return@mapNotNull null
            "${formatter.format(Date(time))}\n${line.substringAfter('\t')}"
        }.joinToString("\n\n").ifEmpty { appCtx.getString(R.string.progress_sync_no_status) }
    }

    @Synchronized
    fun clearLog() = prefs.edit().remove("$scope:log").apply()

    private fun date(time: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        .format(Date(time))
}
