package io.legado.app.ui.book.read

import android.view.Menu
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.ProgressSync
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.dialogs.alert
import io.legado.app.model.ReadBook
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Dialogs are scoped to one reader. Never apply a result to a book opened in the meantime. */
internal class ReadProgressSyncHelper(private val activity: ReadBookActivity) {
    private var current: Book? = null
    private var prompt: AlertDialog? = null
    private var showing: ProgressSync.Conflict? = null
    private var historyDialog: AlertDialog? = null
    private var historyJob: Job? = null

    fun attach() {
        ProgressSync.conflict.observe(activity) { item ->
            if (item == null || item.remote != deferredRemote) deferredRemote = null
            updatePrompt(item)
        }
    }

    fun onBookChanging() {
        current = null
        historyJob?.cancel()
        historyDialog?.dismiss()
        prompt?.dismiss()
        showing = null
    }

    fun onBookUpdated(book: Book?) {
        if (current !== book) onBookChanging()
        current = book
        updatePrompt(ProgressSync.conflict.value)
    }

    fun onResume(bookChanged: Boolean) {
        if (bookChanged) onBookChanging() else if (activity.isInitFinish) onBookUpdated(ReadBook.book)
    }

    fun updateMenu(menu: Menu) {
        menu.findItem(R.id.menu_progress_history)?.isVisible = AppConfig.timedProgressSync
        menu.findItem(R.id.menu_get_progress)?.setTitle(
            if (AppConfig.timedProgressSync) R.string.sync_book_progress_t else R.string.get_book_progress
        )
    }

    private fun valid(book: Book) = !activity.isFinishing && !activity.isDestroyed &&
        AppConfig.timedProgressSync && book === ReadBook.book && book === current

    fun hasMatchingConflict(book: Book): Boolean {
        val item = ProgressSync.conflict.value ?: return false
        return AppConfig.timedProgressSync && item.local.name == book.name && item.local.author == book.author
    }

    fun onSyncMenuClick(book: Book): Boolean {
        if (!hasMatchingConflict(book)) return false
        deferredRemote = null
        onBookUpdated(book)
        return true
    }

    private fun updatePrompt(item: ProgressSync.Conflict?) {
        if (showing === item && prompt?.isShowing == true) return
        prompt?.dismiss()
        showing = null
        val book = current ?: return
        if (item == null || item.remote == deferredRemote || !valid(book) || !hasMatchingConflict(book)) return
        historyJob?.cancel()
        historyDialog?.dismiss()
        showing = item
        fun choose(local: Boolean) {
            if (valid(book) && ProgressSync.conflict.value === item) {
                ProgressSync.resolve(item, local)
            } else activity.toastOnUi(R.string.sync_conflict_resolve_failed)
        }
        prompt = activity.alert(R.string.sync_conflict_title) {
            setMessage(activity.getString(R.string.sync_conflict_message, book.name, detail(item.local), detail(item.remote)))
            setCancelable(false)
            positiveButton(R.string.sync_conflict_keep_local) { choose(true) }
            negativeButton(R.string.sync_conflict_use_cloud) { choose(false) }
            neutralButton(R.string.sync_conflict_later) { deferredRemote = item.remote }
        }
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
            historyDialog = activity.alert(R.string.sync_progress_history) {
                items(records.map { detail(it, R.string.sync_history_item_format) }) { _, index ->
                    if (valid(book)) confirmRestore(book, records[index])
                }
                cancelButton()
            }
        }
    }

    private fun confirmRestore(book: Book, progress: BookProgress) {
        historyDialog = activity.alert(R.string.sync_history_restore_title) {
            setMessage(activity.getString(R.string.sync_history_restore_message, book.name, detail(progress)))
            positiveButton(R.string.sync_history_restore_action) {
                if (!valid(book) || !ProgressSync.restore(book, progress)) {
                    activity.toastOnUi(R.string.sync_history_restore_failed)
                }
            }
            cancelButton()
        }
    }

    private fun detail(p: BookProgress, format: Int = R.string.sync_history_detail_format): String {
        val title = p.durChapterTitle?.takeIf { it.isNotBlank() } ?: activity.getString(R.string.sync_history_untitled)
        val time = if (p.durChapterTime > 0) DateFormat.getDateTimeInstance().format(Date(p.durChapterTime))
            else activity.getString(R.string.sync_history_unknown_time)
        return activity.getString(format, p.durChapterIndex + 1, title, time, p.durChapterPos)
    }

    fun onDestroy() = onBookChanging()

    companion object {
        // Keep 'later' across rotation and page turns until the remote version changes.
        private var deferredRemote: BookProgress? = null
    }
}
