package io.legado.app.help.update

import android.content.Context
import androidx.core.content.edit
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.ui.about.UpdateDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

object AppUpdate {

    private val startupChecked = AtomicBoolean(false)

    fun checkOnStartup(activity: FragmentActivity) {
        if (!SyncUpdatePrefs.isAutoCheckEnabled(activity)) return
        if (!startupChecked.compareAndSet(false, true)) return
        val appContext = activity.applicationContext
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { AppUpdateGitHub.checkLatestRelease(appContext) }
            }
            result.onSuccess { updateInfo ->
                if (SyncUpdatePrefs.getIgnoredVersionCode(appContext) == updateInfo.versionCode) {
                    return@onSuccess
                }
                if (activity.isFinishing || activity.isDestroyed) {
                    return@onSuccess
                }
                if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    return@onSuccess
                }
                val fm = activity.supportFragmentManager
                if (fm.isStateSaved || fm.findFragmentByTag(UpdateDialog.TAG) != null) {
                    return@onSuccess
                }
                UpdateDialog(updateInfo, fromStartup = true).show(fm, UpdateDialog.TAG)
            }.onFailure { error ->
                val alreadyLatest = appContext.getString(R.string.sync_update_already_latest)
                if (error.message != alreadyLatest) {
                    AppLog.put("Startup update check skipped: ${error.localizedMessage}", error)
                }
            }
        }
    }

    data class UpdateInfo(
        val tagName: String,
        val updateLog: String,
        val downloadUrl: String,
        val fileName: String,
        val versionCode: Long = 0L,
        val versionName: String = tagName,
        val sha256Url: String = "",
        val sha256FileName: String = "",
        val releasePageUrl: String = SyncUpdatePolicy.RELEASES_PAGE_URL,
        val apkSize: Long = 0L
    )

    interface AppUpdateInterface {

        fun check(scope: CoroutineScope): Coroutine<UpdateInfo>

    }

}

object SyncUpdatePrefs {

    const val KEY_AUTO_CHECK_UPDATE = "sync_auto_check_update"
    private const val KEY_IGNORED_VERSION_CODE = "sync_update_ignored_version_code"

    fun isAutoCheckEnabled(context: Context): Boolean {
        return PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            .getBoolean(KEY_AUTO_CHECK_UPDATE, true)
    }

    fun getIgnoredVersionCode(context: Context): Long {
        return PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            .getLong(KEY_IGNORED_VERSION_CODE, 0L)
    }

    fun setIgnoredVersionCode(context: Context, versionCode: Long) {
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext).edit {
            putLong(KEY_IGNORED_VERSION_CODE, versionCode)
        }
    }

    fun clearIgnoredVersion(context: Context) {
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext).edit {
            remove(KEY_IGNORED_VERSION_CODE)
        }
    }
}
