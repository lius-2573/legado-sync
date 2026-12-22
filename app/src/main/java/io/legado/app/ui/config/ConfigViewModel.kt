package io.legado.app.ui.config

import android.app.Application
import android.content.Context
import io.legado.app.R
import io.legado.app.base.BaseViewModel
import io.legado.app.data.appDb
import io.legado.app.help.AppWebDav
import io.legado.app.help.ProgressSync
import io.legado.app.help.SyncDiagnostics
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.utils.FileUtils
import io.legado.app.utils.restart
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import splitties.init.appCtx

class ConfigViewModel(application: Application) : BaseViewModel(application) {

    private var retrying = false

    fun upWebDavConfig() {
        SyncDiagnostics.refresh()
        execute {
            AppWebDav.upConfig()
        }
    }

    fun retrySync() {
        if (retrying || !AppConfig.syncBookProgress) return
        retrying = true
        SyncDiagnostics.report(context.getString(R.string.sync_retrying))
        execute {
            AppWebDav.checkConnection()
            if (AppConfig.timedProgressSync) {
                SyncDiagnostics.report(context.getString(R.string.sync_retry_started))
                ProgressSync.retryNow()
            } else {
                AppWebDav.syncShelfProgress()
            }
        }.onError {
            if (it !is CancellationException) {
                val reason = (it as? IllegalStateException)?.message
                SyncDiagnostics.report(reason ?: context.getString(R.string.sync_retry_failed))
            }
        }.onFinally { retrying = false }
    }

    fun clearCache() {
        execute {
            BookHelp.clearCache()
            FileUtils.delete(context.cacheDir.absolutePath)
        }.onSuccess {
            context.toastOnUi(R.string.clear_cache_success)
        }
    }

    fun clearWebViewData() {
        execute {
            FileUtils.delete(context.getDir("webview", Context.MODE_PRIVATE))
            context.toastOnUi(R.string.clear_webview_data_success)
            delay(3000)
            appCtx.restart()
        }
    }

    fun shrinkDatabase() {
        execute {
            appDb.openHelper.writableDatabase.execSQL("VACUUM")
        }.onSuccess {
            context.toastOnUi(R.string.success)
        }
    }

}
