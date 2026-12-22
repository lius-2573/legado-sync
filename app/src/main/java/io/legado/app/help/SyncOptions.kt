package io.legado.app.help

import io.legado.app.help.config.AppConfig
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefString
import splitties.init.appCtx

/** Device preferences are excluded from both backup and restore by BackupConfig. */
object SyncOptions {
    val deviceName get() = SyncLogPolicy.label(AppConfig.webDavDeviceName)
    val adaptiveSync get() = appCtx.getPrefBoolean("syncDevice_adaptive", true)
    val showSyncStatus get() = appCtx.getPrefBoolean("syncDevice_status", true)
    val deferConflicts get() = appCtx.getPrefBoolean("syncDevice_deferConflicts")
    val offerHandoff get() = appCtx.getPrefBoolean("syncDevice_handoff")
    val showBackupPrompt get() = appCtx.getPrefBoolean("syncDevice_backupPrompt", true)
    val historyLimit get() = when (appCtx.getPrefString("syncDevice_history")) {
        "50" -> 50
        "20" -> 20
        else -> 10
    }
}
