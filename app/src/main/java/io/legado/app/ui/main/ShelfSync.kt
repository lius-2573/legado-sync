package io.legado.app.ui.main

import android.content.Context
import io.legado.app.R
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.AppWebDav
import io.legado.app.help.ProgressPolicy
import io.legado.app.help.ProgressSync
import io.legado.app.help.SyncDiagnostics
import io.legado.app.help.SyncLogPolicy
import io.legado.app.help.SyncOptions
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig
import io.legado.app.model.ReadBook
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

/** One coordinator per MainViewModel. Startup and both shelf styles share the same in-flight scan. */
internal class ShelfSync(private val context: Context, private val scope: CoroutineScope) {
    private val prompts by lazy { context.getSharedPreferences("shelf_prompts", Context.MODE_PRIVATE) }
    private var scan: Deferred<Handoff?>? = null
    private var manual = false

    class RemoteBackup(val account: String, val name: String, modified: Long) {
        val key = "backup:$account"
        val identity = "$modified:$name"
    }

    class Handoff(val account: String, val progress: BookProgress) {
        val device = SyncLogPolicy.label(progress.deviceName)
    }

    suspend fun newerBackup(): RemoteBackup? {
        if (!SyncOptions.showBackupPrompt) return null
        val backup = withContext(IO) {
            val account = AppWebDav.accountKey ?: return@withContext null
            val file = AppWebDav.lastBackUp().getOrNull() ?: return@withContext null
            val backup = RemoteBackup(account, file.displayName, file.lastModify)
            backup.takeIf {
                ShelfSyncPolicy.shouldPrompt(file.lastModify, LocalConfig.lastBackup,
                    it.identity, prompts.getString(it.key, null))
            }
        }
        return backup?.takeIf { !manual && SyncOptions.showBackupPrompt && it.account == AppWebDav.accountKey }
    }

    // Dismissing this particular remote version must not change the local auto-backup clock.
    fun shown(backup: RemoteBackup) {
        prompts.edit().putString(backup.key, backup.identity).apply()
    }

    fun restoreFailed(backup: RemoteBackup) {
        if (prompts.getString(backup.key, null) == backup.identity) {
            prompts.edit().remove(backup.key).apply()
        }
    }

    fun startup(allowHandoff: Boolean): Deferred<Handoff?>? {
        val offer = allowHandoff && SyncOptions.offerHandoff
        if (scan != null || !ShelfSyncPolicy.scanOnStartup(
                AppConfig.syncBookProgress, AppConfig.timedProgressSync, offer
            )) return null
        // Ordinary startup sync runs in the background; only an opted-in handoff needs its result.
        return startScan(offer).takeIf { offer }
    }

    fun syncNow() {
        if (!AppConfig.syncBookProgress) {
            context.toastOnUi(R.string.shelf_sync_disabled)
            return
        }
        val running = scan?.isActive == true
        if (running && manual) return
        context.toastOnUi(R.string.shelf_sync_running)
        manual = true // A manual request during startup takes over feedback, not a second scan.
        ProgressSync.retryNow()
        if (!running) startScan(offer = false)
    }

    private fun startScan(offer: Boolean): Deferred<Handoff?> = scope.async {
        try {
            val account = withContext(IO) { AppWebDav.accountKey }
            if (account == null) {
                if (manual) context.toastOnUi(R.string.shelf_sync_not_configured)
                return@async null
            }
            val records = withContext(IO) { AppWebDav.syncShelfProgress() }
            val handoff = if (offer && !manual && account == AppWebDav.accountKey) withContext(IO) {
                ShelfSyncPolicy.latestHandoff(records, SyncOptions.deviceName,
                    prompts.getLong("handoff:$account", 0L), System.currentTimeMillis()) {
                    matchingBookUrl(it) != null
                }?.let { Handoff(account, it) }
            } else null
            if (manual) context.toastOnUi(context.getString(R.string.shelf_sync_result, records.size))
            handoff?.takeIf { !manual && canContinue(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SyncDiagnostics.report(context.getString(R.string.shelf_sync_failed))
            if (manual) context.toastOnUi(R.string.shelf_sync_failed)
            null
        }
    }.also { scan = it }

    private fun canContinue(handoff: Handoff) = AppConfig.syncBookProgress && SyncOptions.offerHandoff &&
        handoff.account == AppWebDav.accountKey &&
        SyncOptions.deviceName.isNotBlank() && !SyncOptions.deviceName.equals(handoff.device, ignoreCase = true)

    fun shown(handoff: Handoff) {
        prompts.edit().putLong("handoff:${handoff.account}", handoff.progress.durChapterTime).apply()
    }

    suspend fun confirm(handoff: Handoff): String? = try {
        withContext(IO) { matchingBookUrl(handoff.progress) }?.takeIf { canContinue(handoff) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun matchingBookUrl(p: BookProgress): String? {
        val book = appDb.bookDao.findByName(p.name).singleOrNull { !it.isNotShelf && it.author == p.author }
            ?: return null
        if (book.isAudio || ReadBook.isInUse(p) || book.durChapterTime > p.durChapterTime ||
            (book.totalChapterNum > 0 && p.durChapterIndex >= book.totalChapterNum) ||
            !ProgressPolicy.samePage(BookProgress(book), p) || ProgressSync.hasPendingOrProtected(p)
        ) return null
        return book.bookUrl.takeIf { it.isNotBlank() }
    }
}
