package io.legado.app.ui.config

import android.content.Context
import io.legado.app.R
import io.legado.app.help.storage.RestoreMode
import io.legado.app.lib.dialogs.alert

internal fun Context.showRestoreModeDialog(
    title: String = getString(R.string.restore_mode_title),
    onRestore: (RestoreMode) -> Unit
) {
    var mode = RestoreMode.PROGRESS_ONLY
    alert(title) {
        singleChoiceItems(
            arrayOf(getString(R.string.restore_progress_only), getString(R.string.restore_full)),
            checkedItem = 0
        ) { _, which ->
            mode = if (which == 1) RestoreMode.FULL else RestoreMode.PROGRESS_ONLY
        }
        positiveButton(R.string.restore) { onRestore(mode) }
        cancelButton()
    }
}
