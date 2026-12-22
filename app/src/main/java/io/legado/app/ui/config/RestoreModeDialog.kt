package io.legado.app.ui.config

import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.DialogInterface
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.storage.Restore
import io.legado.app.help.storage.RestoreMode
import io.legado.app.help.storage.RestorePreview
import io.legado.app.help.storage.RestoreRow
import io.legado.app.help.storage.RestoreSelection
import io.legado.app.help.storage.RestoreStatus
import io.legado.app.lib.dialogs.alert
import io.legado.app.ui.widget.dialog.WaitDialog
import io.legado.app.utils.applyTint
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.lang.ref.WeakReference
import java.text.DateFormat
import java.util.Date

internal fun Context.showRestoreModeDialog(
    title: String = getString(R.string.restore_mode_title),
    onRestore: (RestoreMode) -> Unit
) = showRestoreModeDialog(title, {}, onRestore)

internal fun Context.showRestoreModeDialog(
    title: String,
    onCancel: () -> Unit,
    onRestore: (RestoreMode) -> Unit
) {
    val host = WeakReference(restoreActivity() ?: return)
    var full = false
    var accepted = false
    alert(title) {
        singleChoiceItems(
            arrayOf(getString(R.string.restore_preview_option), getString(R.string.restore_full)),
            checkedItem = 0
        ) { _, which ->
            full = which == 1
        }
        positiveButton(R.string.restore) {
            accepted = true
            onRestore(if (full) RestoreMode.FULL else RestoreMode.Preview { preview ->
                host.get()?.runRestoreTask { showProgressPreview(preview) }
            })
        }
        onDismiss { if (!accepted) onCancel() }
        cancelButton()
    }
}

private fun Context.restoreActivity() = generateSequence(this) { (it as? ContextWrapper)?.baseContext }
    .filterIsInstance<ComponentActivity>().firstOrNull()

// Preview is posted independently of the download, so dismissing it cannot strand either mutex.
private fun ComponentActivity.runRestoreTask(action: suspend ComponentActivity.() -> Unit) {
    lifecycleScope.launch(Dispatchers.Main) {
        if (isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("恢复阅读进度出错\n${e.localizedMessage}", e)
            appCtx.toastOnUi(R.string.restore_fail)
        }
    }
}

private fun ComponentActivity.track(dialog: Dialog) {
    val observer = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) = dialog.dismiss()
    }
    lifecycle.addObserver(observer)
    dialog.setOnDismissListener { lifecycle.removeObserver(observer) }
}

private fun ComponentActivity.showProgressPreview(preview: RestorePreview) {
    val selection = RestoreSelection(preview.rows)
    val adapter = RestoreAdapter(this, preview.rows, selection.selected)
    val missing = preview.rows.count { it.status == RestoreStatus.MISSING }
    val builder = AlertDialog.Builder(this).setAdapter(adapter, null)
    if (!selection.canSelect) {
        builder.setNegativeButton(android.R.string.ok, null)
    } else {
        builder.setPositiveButton(R.string.restore, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(android.R.string.selectAll, null)
    }
    fun title() = getString(R.string.restore_preview_title, selection.selected.size, preview.total, missing)
    val dialog = builder.setTitle(title()).show().applyTint()
    track(dialog)
    if (!selection.canSelect) return
    val positive = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
    val selectAll = dialog.getButton(DialogInterface.BUTTON_NEUTRAL)
    fun update() {
        dialog.setTitle(title())
        positive.isEnabled = selection.selected.isNotEmpty()
        selectAll.setText(if (selection.allSelected) R.string.restore_clear_selection else android.R.string.selectAll)
        adapter.notifyDataSetChanged()
    }
    dialog.listView.setOnItemClickListener { _, _, index, _ ->
        selection.toggle(adapter.getItem(index))
        update()
    }
    selectAll.setOnClickListener {
        selection.toggleAll()
        update()
    }
    positive.setOnClickListener {
        val rows = selection.selected.toList()
        val rollback = rows.count { it.status == RestoreStatus.ROLLBACK }
        fun restore(force: Boolean) {
            dialog.dismiss()
            applyProgress(preview.total) { Restore.restoreSelected(rows, force) }
        }
        if (rollback == 0) restore(false) else track(alert(R.string.restore_force) {
            setMessage(getString(R.string.restore_force_warning, rollback))
            positiveButton(R.string.restore_force) { restore(true) }
            cancelButton()
        })
    }
    update()
}

private class RestoreAdapter(
    private val context: Context,
    private val rows: List<RestoreRow>,
    private val selected: Set<RestoreRow>
) : BaseAdapter() {
    private val dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)

    override fun getCount() = rows.size
    override fun getItem(position: Int) = rows[position]
    override fun getItemId(position: Int) = position.toLong()
    override fun areAllItemsEnabled() = false
    override fun isEnabled(position: Int) = rows[position].selectable

    private fun location(p: BookProgress) = context.getString(
        R.string.restore_preview_location, p.durChapterIndex + 1, p.durChapterTitle.orEmpty(),
        p.durChapterPos, dateFormat.format(Date(p.durChapterTime))
    )

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val row = rows[position]
        val status = when (row.status) {
            RestoreStatus.NEWER -> R.string.restore_preview_newer
            RestoreStatus.ROLLBACK -> R.string.restore_preview_rollback
            RestoreStatus.UNCHANGED -> R.string.restore_preview_same
            RestoreStatus.MISSING -> R.string.restore_preview_missing
            RestoreStatus.OUT_OF_RANGE -> R.string.restore_preview_range
            RestoreStatus.IN_USE -> R.string.restore_preview_busy
        }
        val view = convertView as? AppCompatCheckBox ?: AppCompatCheckBox(context).apply {
            isClickable = false
            isFocusable = false
            val padding = (12 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        view.isChecked = row in selected
        view.isEnabled = row.selectable
        view.text = context.getString(
            R.string.restore_preview_row, row.backup.name, row.backup.author, context.getString(status),
            row.local?.let { location(it.progress) } ?: "—", location(row.backup)
        )
        return view
    }
}

internal fun Context.showUndoProgressRestore() {
    restoreActivity()?.runRestoreTask {
        val snapshot = withContext(Dispatchers.IO) { Restore.lastProgressRestore() }
        if (snapshot == null) {
            appCtx.toastOnUi(R.string.restore_undo_none)
            return@runRestoreTask
        }
        if (isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@runRestoreTask
        val time = DateFormat.getDateTimeInstance().format(Date(snapshot.time))
        track(alert(R.string.sync_undo_restore) {
            setMessage(getString(R.string.restore_undo_confirm, time, snapshot.changes.size))
            positiveButton(R.string.sync_undo_restore) {
                applyProgress(snapshot.changes.size, undo = true) {
                    Restore.undoProgressRestore(snapshot)
                }
            }
            cancelButton()
        })
    }
}

private fun ComponentActivity.applyProgress(total: Int, undo: Boolean = false, apply: suspend () -> Int) {
    runRestoreTask {
        val job = currentCoroutineContext().job
        val wait = WaitDialog(this)
        wait.setText(R.string.on_restore)
        wait.setOnCancelListener { job.cancel() }
        wait.show()
        track(wait)
        try {
            val count = withContext(Dispatchers.IO) { apply() }
            Restore.showProgressResult(count, total, undo)
        } finally {
            wait.dismiss()
        }
    }
}
