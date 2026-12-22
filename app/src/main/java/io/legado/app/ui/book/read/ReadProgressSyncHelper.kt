package io.legado.app.ui.book.read

import android.view.Menu
import android.widget.ArrayAdapter
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.AppWebDav
import io.legado.app.help.ProgressSync
import io.legado.app.help.SyncDiagnostics
import io.legado.app.help.SyncOptions
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.dialogs.alert
import io.legado.app.model.ReadBook
import io.legado.app.utils.applyTint
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Dialogs are scoped to one reader. Never apply a result to a book opened in the meantime. */
internal class ReadProgressSyncHelper(
    private val activity: ReadBookActivity,
    private val readMenu: ReadMenu
) {
    private var resumed = false
    private var current: Book? = null
    private var prompt: AlertDialog? = null
    private var manualPrompt: AlertDialog? = null
    private var showing: ProgressSync.Conflict? = null
    private var historyDialog: AlertDialog? = null
    private var historyJob: Job? = null

    fun attach(refreshMenu: () -> Unit) {
        ProgressSync.conflict.observe(activity) { item ->
            if (item == null || item.remote != deferredRemote) deferredRemote = null
            refreshMenu()
            updateStatus()
            updatePrompt(item)
        }
        SyncDiagnostics.status.observe(activity) { updateStatus() }
    }

    fun onBookChanging() {
        current = null
        readMenu.setSyncStatus(null)
        historyJob?.cancel()
        historyDialog?.dismiss()
        prompt?.dismiss()
        manualPrompt?.dismiss()
        showing = null
    }

    fun onBookUpdated(book: Book?) {
        if (current !== book) onBookChanging()
        current = book
        updateStatus()
        updatePrompt(ProgressSync.conflict.value)
    }

    fun onResume(bookChanged: Boolean) {
        resumed = true
        if (bookChanged) onBookChanging() else if (activity.isInitFinish) onBookUpdated(ReadBook.book)
    }

    fun onPause() {
        resumed = false
    }

    fun updateMenu(menu: Menu) {
        val timed = AppConfig.timedProgressSync
        val conflict = ReadBook.book?.let(::hasMatchingConflict) == true
        menu.findItem(R.id.menu_progress_history)?.isVisible = timed
        val item = menu.findItem(R.id.menu_get_progress) ?: return
        item.setTitle(when {
            conflict -> R.string.reader_sync_resolve
            timed -> R.string.sync_book_progress_t
            else -> R.string.get_book_progress
        })
        // isOk now reads preferences only, so the menu needn't wait for a network check.
        item.isVisible = conflict || AppConfig.syncBookProgress && AppWebDav.isOk
    }

    // ReadMenu calls back just before it becomes visible. Don't redraw the hidden menu on page turns.
    fun onMenuShow() = updateStatus(opening = true)

    private fun updateStatus(opening: Boolean = false) {
        if (!opening && !readMenu.isVisible) return
        val book = current
        if (book == null || !active(book) || !AppConfig.syncBookProgress || !SyncOptions.showSyncStatus) {
            readMenu.setSyncStatus(null)
            return
        }
        val source = SyncDiagnostics.detail(book)
        val summary = SyncDiagnostics.status.value.orEmpty()
        val noStatus = activity.getString(R.string.progress_sync_no_status)
        if (!AppConfig.timedProgressSync && source.isBlank() && (summary.isBlank() || summary == noStatus)) {
            readMenu.setSyncStatus(null)
            return
        }
        val conflict = hasMatchingConflict(book)
        val status = if (conflict) activity.getString(R.string.reader_sync_conflict) else summary.ifBlank { noStatus }
        val message = if (source.isBlank()) status else "$status\n$source"
        if (conflict) readMenu.setSyncStatus(message) { onSyncMenuClick(book) }
        else readMenu.setSyncStatus(message)
    }

    private fun active(book: Book) = resumed && !activity.isFinishing && !activity.isDestroyed &&
        book === ReadBook.book && book === current

    private fun valid(book: Book) = active(book) && AppConfig.timedProgressSync

    private fun hasMatchingConflict(book: Book): Boolean {
        val item = ProgressSync.conflict.value ?: return false
        return AppConfig.timedProgressSync && item.local.name == book.name && item.local.author == book.author
    }

    fun onSyncMenuClick(book: Book): Boolean {
        if (!hasMatchingConflict(book)) return false
        if (valid(book)) {
            deferredRemote = null
            updatePrompt(ProgressSync.conflict.value, manual = true)
        }
        return true
    }

    private fun updatePrompt(item: ProgressSync.Conflict?, manual: Boolean = false) {
        val book = current
        val matching = book != null && valid(book) && hasMatchingConflict(book)
        if (matching && showing === item && prompt?.isShowing == true) return
        prompt?.dismiss()
        showing = null
        if (item == null || book == null || !matching) return
        if (!ReaderSyncPresentation.shouldPrompt(manual, SyncOptions.deferConflicts, item.remote == deferredRemote)) return
        historyJob?.cancel()
        historyDialog?.dismiss()
        showing = item
        prompt = conflictDialog(book, item.local, item.remote, later = { deferredRemote = item.remote }) { local ->
            if (valid(book) && ProgressSync.conflict.value === item) {
                ProgressSync.resolve(item, local)
            } else activity.toastOnUi(R.string.sync_conflict_resolve_failed)
        }
    }

    private fun validManual(book: Book, progress: BookProgress) = active(book) &&
        AppConfig.syncBookProgress && !AppConfig.timedProgressSync &&
        progress.name == book.name && progress.author == book.author

    fun confirmCreateProgress(book: Book, local: BookProgress, upload: () -> Unit) {
        if (!validManual(book, local)) return
        manualPrompt?.dismiss()
        manualPrompt = activity.alert(R.string.sync_book_progress_t) {
            setMessage(activity.getString(R.string.reader_sync_create_message, book.name,
                detail(book, local, local = true)))
            positiveButton(R.string.reader_sync_upload) {
                if (validManual(book, local)) upload()
                else activity.toastOnUi(R.string.sync_conflict_resolve_failed)
            }
            cancelButton()
        }
    }

    /** Non-timed sync only supplies this callback for an explicit check from the reader menu. */
    fun confirmManualSync(book: Book, remote: BookProgress, choose: (Boolean) -> Unit) {
        if (!validManual(book, remote)) return
        manualPrompt?.dismiss()
        manualPrompt = conflictDialog(book, BookProgress(book), remote) { local ->
            if (validManual(book, remote)) choose(local)
            else activity.toastOnUi(R.string.sync_conflict_resolve_failed)
        }
    }

    private fun conflictDialog(
        book: Book,
        local: BookProgress,
        remote: BookProgress,
        later: () -> Unit = {},
        choose: (Boolean) -> Unit
    ) = activity.alert(R.string.sync_conflict_title) {
        setMessage(activity.getString(R.string.sync_conflict_message, book.name,
            detail(book, local, local = true), detail(book, remote)))
        setCancelable(false)
        positiveButton(R.string.sync_conflict_keep_local) { choose(true) }
        negativeButton(R.string.sync_conflict_use_cloud) { choose(false) }
        neutralButton(R.string.sync_conflict_later) { later() }
    }

    fun openHistory() {
        val book = ReadBook.book ?: return
        if (!valid(book)) return
        historyJob?.cancel()
        historyDialog?.dismiss()
        historyJob = activity.lifecycleScope.launch {
            val records = withContext(IO) { ProgressSync.history(book) }
            if (!valid(book)) return@launch
            if (records.isEmpty()) {
                activity.toastOnUi(R.string.sync_history_empty)
                return@launch
            }
            val rows = records.map { detail(book, it, R.string.sync_history_item_format) }
            historyDialog = AlertDialog.Builder(activity)
                .setTitle(R.string.sync_progress_history)
                .setAdapter(ArrayAdapter(activity, R.layout.item_reader_sync_history, rows)) { _, index ->
                    if (valid(book)) confirmRestore(book, records[index])
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show().applyTint()
        }
    }

    private fun confirmRestore(book: Book, progress: BookProgress) {
        historyDialog = activity.alert(R.string.sync_history_restore_title) {
            setMessage(activity.getString(R.string.sync_history_restore_message, book.name, detail(book, progress)))
            positiveButton(R.string.sync_history_restore_action) {
                if (!valid(book) || !ProgressSync.restore(book, progress)) {
                    activity.toastOnUi(R.string.sync_history_restore_failed)
                }
            }
            cancelButton()
        }
    }

    private fun detail(
        book: Book,
        p: BookProgress,
        format: Int = R.string.sync_history_detail_format,
        local: Boolean = false
    ): String {
        val title = p.durChapterTitle?.takeIf { it.isNotBlank() } ?: activity.getString(R.string.sync_history_untitled)
        val time = if (p.durChapterTime > 0) DateFormat.getDateTimeInstance().format(Date(p.durChapterTime))
            else activity.getString(R.string.sync_history_unknown_time)
        val device = ReaderSyncPresentation.device(p.deviceName, if (local) SyncOptions.deviceName else null)
            ?: activity.getString(R.string.sync_unknown_device)
        val percent = ReaderSyncPresentation.chapterPercent(p.durChapterIndex, book.totalChapterNum) ?: "—"
        return activity.getString(format, p.durChapterIndex + 1, title, time, p.durChapterPos, percent, device)
    }

    fun onDestroy() = onBookChanging()

    companion object {
        // Keep 'later' across rotation and page turns until the remote version changes.
        private var deferredRemote: BookProgress? = null
    }
}
