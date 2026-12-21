package io.legado.app.help.update

import android.content.Context
import androidx.annotation.Keep
import io.legado.app.R
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import kotlinx.coroutines.CoroutineScope
import splitties.init.appCtx

@Keep
@Suppress("unused")
object AppUpdateGitHub : AppUpdate.AppUpdateInterface {

    suspend fun checkLatestRelease(context: Context = appCtx): AppUpdate.UpdateInfo {
        val body = SyncUpdateInstaller.fetchLatestReleaseJson(context)
        val release = GSON.fromJsonObject<GithubRelease>(body)
            .getOrElse {
                throw NoStackTraceException(
                    context.getString(R.string.sync_update_error_invalid_release)
                )
            }
        val currentVersionCode = SyncUpdateInstaller.getInstalledVersionCode(context)
        return when (val result = SyncUpdatePolicy.selectReleaseUpdate(release, currentVersionCode)) {
            is SyncUpdatePolicy.PolicyResult.Success -> {
                val parsed = result.value
                AppUpdate.UpdateInfo(
                    tagName = parsed.tag.tagName,
                    updateLog = parsed.releaseNotes,
                    downloadUrl = parsed.apkDownloadUrl,
                    fileName = parsed.tag.apkFileName,
                    versionCode = parsed.tag.versionCode,
                    versionName = parsed.tag.versionName,
                    sha256Url = parsed.sha256DownloadUrl,
                    sha256FileName = parsed.tag.sha256FileName,
                    releasePageUrl = parsed.releasePageUrl,
                    apkSize = parsed.apkSize
                )
            }

            is SyncUpdatePolicy.PolicyResult.Failure -> {
                throw NoStackTraceException(
                    SyncUpdateInstaller.mapFailureMessage(context, result.reason)
                )
            }
        }
    }

    override fun check(
        scope: CoroutineScope,
    ): Coroutine<AppUpdate.UpdateInfo> {
        return Coroutine.async(scope) {
            checkLatestRelease(appCtx)
        }.timeout(20000)
    }
}
