package io.legado.app.help.storage

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.room.withTransaction
import io.legado.app.BuildConfig
import io.legado.app.R
import io.legado.app.constant.AppConst.androidId
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.BookProgress
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Bookmark
import io.legado.app.data.entities.DictRule
import io.legado.app.data.entities.HttpTTS
import io.legado.app.data.entities.KeyboardAssist
import io.legado.app.data.entities.ReadRecord
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.RssStar
import io.legado.app.data.entities.RuleSub
import io.legado.app.data.entities.SearchKeyword
import io.legado.app.data.entities.Server
import io.legado.app.data.entities.TxtTocRule
import io.legado.app.help.AppWebDav
import io.legado.app.help.DirectLinkUpload
import io.legado.app.help.LauncherIconHelp
import io.legado.app.help.ProgressSync
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.upType
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.ThemeConfig
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.LocalBook
import io.legado.app.utils.ACache
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.compress.ZipUtils
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.getPrefString
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.openInputStream
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import kotlin.coroutines.coroutineContext

sealed class RestoreMode {
    object PROGRESS_ONLY : RestoreMode()
    object FULL : RestoreMode()
    internal class Preview(val present: (RestorePreview) -> Unit) : RestoreMode()
}

/**
 * 恢复
 */
object Restore {

    private val journal by lazy { RestoreJournal(appCtx.noBackupFilesDir, GSON) }

    suspend fun restore(context: Context, uri: Uri, mode: RestoreMode): Unit = Backup.mutex.withLock {
        val input = if (uri.isContentScheme()) {
            DocumentFile.fromSingleUri(context, uri)!!.openInputStream()!!
        } else {
            FileInputStream(uri.path!!)
        }
        input.use { restoreArchive(it, mode) }
        if (mode == RestoreMode.FULL) LocalConfig.lastBackup = System.currentTimeMillis()
    }

    /** Both callers hold Backup.mutex. Choose the scope before extracting anything. */
    internal suspend fun restoreArchive(input: InputStream, mode: RestoreMode) {
        when (mode) {
            RestoreMode.PROGRESS_ONLY, is RestoreMode.Preview -> withContext(IO) {
                val preview = ProgressRestore.preview(input, { coroutineContext.ensureActive() }) {
                    coroutineContext.ensureActive()
                    localBook(it)
                }
                coroutineContext.ensureActive()
                if (preview.rows.isEmpty()) {
                    appCtx.toastOnUi(R.string.restore_progress_empty)
                } else if (mode is RestoreMode.Preview) {
                    // Post the preview and return. Never wait for user input under Backup.mutex.
                    mode.present(preview)
                } else {
                    val changes = preview.rows.mapNotNull { it.change(force = false) }
                    val count = applyChanges(changes).size
                    showProgressResult(count, preview.total)
                }
            }
            RestoreMode.FULL -> {
                FileUtils.delete(Backup.backupPath)
                ZipUtils.unZipToPath(input, Backup.backupPath)
                restoreFull(Backup.backupPath)
            }
        }
    }

    private fun localBook(p: BookProgress): RestoreShelfBook? {
        val book = appDb.bookDao.getBook(p.name, p.author) ?: return null
        if (book.type and BookType.notShelf != 0) return null
        return RestoreShelfBook(book.bookUrl, BookProgress(book), book.totalChapterNum, ReadBook.isInUse(p))
    }

    internal suspend fun restoreSelected(rows: List<RestoreRow>, force: Boolean): Int = Backup.mutex.withLock {
        applyChanges(rows.mapNotNull { it.change(force) }).size
    }

    internal fun showProgressResult(count: Int, total: Int, undo: Boolean = false) {
        val message = when {
            count == 0 -> appCtx.getString(R.string.restore_all_skipped, total)
            undo -> appCtx.getString(R.string.restore_undo_result, count, total - count)
            else -> appCtx.getString(R.string.restore_selected_result, count, total - count)
        }
        appCtx.toastOnUi(message)
    }

    internal suspend fun lastProgressRestore(): RestoreSnapshot? = Backup.mutex.withLock { journal.read() }

    internal suspend fun undoProgressRestore(snapshot: RestoreSnapshot): Int = Backup.mutex.withLock {
        // The confirmation could have been left open while a different restore ran.
        if (journal.read() != snapshot) return@withLock 0
        val restored = applyChanges(snapshot.changes.map { it.reverse() }, undo = true)
        if (restored.isNotEmpty()) journal.clear()
        restored.size
    }

    /** Recheck the exact preview (or restored state on undo) inside the same SQL transaction. */
    private suspend fun applyChanges(changes: List<RestoreChange>, undo: Boolean = false): List<BookProgress> {
        if (changes.isEmpty()) return emptyList()
        return ProgressSync.withRestoreLock {
            val caller = coroutineContext
            // Honour cancellation up to publication. Once started, finish the transaction and
            // return the actual rows to ProgressSync even if the activity is destroyed.
            withContext(NonCancellable) {
                appDb.withTransaction {
                    val verified = changes.filter {
                        caller.ensureActive()
                        it.stillApplies(localBook(it.before))
                    }
                    caller.ensureActive()
                    if (!undo) journal.save(verified)
                    verified.map { change ->
                        val p = change.after
                        check(appDb.bookDao.restoreProgress(
                            p.name, p.author, p.durChapterIndex, p.durChapterPos, p.durChapterTitle, p.durChapterTime
                        ) == 1)
                        p
                    }
                }
            }
        }
    }

    private suspend fun restoreFull(path: String) {
        val aes = BackupAES()
        var fileFailures = 0
        fileToListT<Book>(path, "bookshelf.json")?.let {
            val records = if (AppConfig.backupLocalBooks) {
                fileToListT<BookFileRecord>(path, LocalBookBackup.MANIFEST).orEmpty().associateBy { it.bookUrl }
            } else emptyMap()
            val updateBooks = arrayListOf<Book>()
            val newBooks = arrayListOf<Book>()
            val linkedUrls = hashSetOf<String>()
            for (original in it) {
                original.upType()
                val record = records[original.bookUrl]
                val book = if (original.isLocal && record != null) {
                    try {
                        LocalBookBackup.restore(original, record).also { linked ->
                            check(linkedUrls.add(linked.bookUrl)) { "同一文件有多个书架记录" }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        fileFailures++
                        AppLog.put("恢复原文件失败《${original.name}》：${e.localizedMessage}")
                        if (appDb.bookDao.getBook(original.name, original.author) != null ||
                            appDb.bookDao.has(original.bookUrl) == true) continue
                        original
                    }
                } else {
                    if (original.isLocal && !LocalBookLink.readable(original)) {
                        // Legacy ZIPs and skipped files contain a source-device URI only.
                        // REPLACE on (name, author) would otherwise evict a working local copy.
                        val existing = appDb.bookDao.getBook(original.name, original.author)
                        if (existing != null && existing.bookUrl != original.bookUrl) {
                            AppLog.put("保留本机书籍《${original.name}》：备份中的文件地址不可用")
                            continue
                        }
                        fileFailures++
                        AppLog.put("《${original.name}》未找到可用的原文件，请打开书籍授权目录或启用原文件恢复")
                    }
                    original
                }
                if (book.isLocal) book.coverUrl = LocalBook.getCoverPath(book)
                if (appDb.bookDao.has(book.bookUrl) == true) {
                    updateBooks.add(book)
                } else {
                    newBooks.add(book)
                }
            }
            // The original files may have taken minutes to download. Serialize only publication
            // of the shelf, not that network work, with in-flight reader/queue writes.
            ProgressSync.withRestoreLock {
                appDb.withTransaction {
                    val positions = (updateBooks + newBooks).mapNotNull { incoming ->
                        val p = BookProgress(incoming)
                        val old = appDb.bookDao.getBook(p.name, p.author)
                        p.takeIf { ProgressSync.hasPendingOrProtected(p) ||
                            (old != null && (old.durChapterIndex != p.durChapterIndex ||
                                old.durChapterPos != p.durChapterPos)) }
                    }
                    appDb.bookDao.update(*updateBooks.toTypedArray())
                    appDb.bookDao.insert(*newBooks.toTypedArray())
                    positions
                }
            }
        }
        fileToListT<Bookmark>(path, "bookmark.json")?.let {
            appDb.bookmarkDao.insert(*it.toTypedArray())
        }
        fileToListT<BookGroup>(path, "bookGroup.json")?.let {
            appDb.bookGroupDao.insert(*it.toTypedArray())
        }
        fileToListT<BookSource>(path, "bookSource.json")?.let {
            appDb.bookSourceDao.insert(*it.toTypedArray())
        } ?: run {
            val bookSourceFile = File(path, "bookSource.json")
            if (bookSourceFile.exists()) {
                val json = bookSourceFile.readText()
                ImportOldData.importOldSource(json)
            }
        }
        fileToListT<RssSource>(path, "rssSources.json")?.let {
            appDb.rssSourceDao.insert(*it.toTypedArray())
        }
        fileToListT<RssStar>(path, "rssStar.json")?.let {
            appDb.rssStarDao.insert(*it.toTypedArray())
        }
        fileToListT<ReplaceRule>(path, "replaceRule.json")?.let {
            appDb.replaceRuleDao.insert(*it.toTypedArray())
        }
        fileToListT<SearchKeyword>(path, "searchHistory.json")?.let {
            appDb.searchKeywordDao.insert(*it.toTypedArray())
        }
        fileToListT<RuleSub>(path, "sourceSub.json")?.let {
            appDb.ruleSubDao.insert(*it.toTypedArray())
        }
        fileToListT<TxtTocRule>(path, "txtTocRule.json")?.let {
            appDb.txtTocRuleDao.insert(*it.toTypedArray())
        }
        fileToListT<HttpTTS>(path, "httpTTS.json")?.let {
            appDb.httpTTSDao.insert(*it.toTypedArray())
        }
        fileToListT<DictRule>(path, "dictRule.json")?.let {
            appDb.dictRuleDao.insert(*it.toTypedArray())
        }
        fileToListT<KeyboardAssist>(path, "keyboardAssists.json")?.let {
            appDb.keyboardAssistsDao.insert(*it.toTypedArray())
        }
        fileToListT<ReadRecord>(path, "readRecord.json")?.let {
            it.forEach { readRecord ->
                //判断是不是本机记录
                if (readRecord.deviceId != androidId) {
                    appDb.readRecordDao.insert(readRecord)
                } else {
                    val time = appDb.readRecordDao
                        .getReadTime(readRecord.deviceId, readRecord.bookName)
                    if (time == null || time < readRecord.readTime) {
                        appDb.readRecordDao.insert(readRecord)
                    }
                }
            }
        }
        File(path, "servers.json").takeIf {
            it.exists()
        }?.runCatching {
            var json = readText()
            if (!json.isJsonArray()) {
                json = aes.decryptStr(json)
            }
            GSON.fromJsonArray<Server>(json).getOrNull()?.let {
                appDb.serverDao.insert(*it.toTypedArray())
            }
        }?.onFailure {
            AppLog.put("恢复服务器配置出错\n${it.localizedMessage}", it)
        }
        File(path, DirectLinkUpload.ruleFileName).takeIf {
            it.exists()
        }?.runCatching {
            val json = readText()
            ACache.get(cacheDir = false).put(DirectLinkUpload.ruleFileName, json)
        }?.onFailure {
            AppLog.put("恢复直链上传出错\n${it.localizedMessage}", it)
        }
        //恢复主题配置
        File(path, ThemeConfig.configFileName).takeIf {
            it.exists()
        }?.runCatching {
            FileUtils.delete(ThemeConfig.configFilePath)
            copyTo(File(ThemeConfig.configFilePath))
            ThemeConfig.upConfig()
        }?.onFailure {
            AppLog.put("恢复主题出错\n${it.localizedMessage}", it)
        }
        if (!BackupConfig.ignoreReadConfig) {
            //恢复阅读界面配置
            File(path, ReadBookConfig.configFileName).takeIf {
                it.exists()
            }?.runCatching {
                FileUtils.delete(ReadBookConfig.configFilePath)
                copyTo(File(ReadBookConfig.configFilePath))
                ReadBookConfig.initConfigs()
            }?.onFailure {
                AppLog.put("恢复阅读界面出错\n${it.localizedMessage}", it)
            }
            File(path, ReadBookConfig.shareConfigFileName).takeIf {
                it.exists()
            }?.runCatching {
                FileUtils.delete(ReadBookConfig.shareConfigFilePath)
                copyTo(File(ReadBookConfig.shareConfigFilePath))
                ReadBookConfig.initShareConfig()
            }?.onFailure {
                AppLog.put("恢复阅读界面出错\n${it.localizedMessage}", it)
            }
        }
        val backgroundsOk = try {
            BackupConfig.ignoreReadConfig || AppWebDav.downBgs()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("背景图片恢复失败：${e.localizedMessage}")
            false
        }
        var credentialsOk = true
        BackupPreferences.read(File(path, "config.xml"))?.let { map ->
            val edit = appCtx.defaultSharedPreferences.edit()
            // Restore the DAV endpoint and credentials together or keep this device's set.
            // In particular, never send a retained local password to a different server.
            if (!AppConfig.backupLocalBooks && PreferKey.webDavPassword in map) {
                val settings = BackupSecrets.restoreDav(map) { aes.decryptStr(it) }
                if (settings != null) {
                    settings.forEach { (key, value) -> edit.putString(key, value) }
                } else {
                    credentialsOk = false
                    AppLog.put(appCtx.getString(R.string.restore_dav_skipped))
                }
            }
            map.forEach { (key, value) ->
                if (key in BackupSecrets.davKeys || !BackupConfig.keyIsNotIgnore(key)) return@forEach
                when (value) {
                    is Int -> edit.putInt(key, value)
                    is Boolean -> edit.putBoolean(key, value)
                    is Long -> edit.putLong(key, value)
                    is Float -> edit.putFloat(key, value)
                    is String -> edit.putString(key, value)
                }
            }
            edit.apply()
        }
        ReadBookConfig.apply {
            styleSelect = appCtx.getPrefInt(PreferKey.readStyleSelect)
            shareLayout = appCtx.getPrefBoolean(PreferKey.shareLayout)
            hideStatusBar = appCtx.getPrefBoolean(PreferKey.hideStatusBar)
            hideNavigationBar = appCtx.getPrefBoolean(PreferKey.hideNavigationBar)
            autoReadSpeed = appCtx.getPrefInt(PreferKey.autoReadSpeed, 46)
        }
        val result = if (fileFailures > 0) {
            appCtx.getString(R.string.restore_books_partial, fileFailures)
        } else appCtx.getString(R.string.restore_success)
        appCtx.toastOnUi(buildString {
            append(result)
            if (!credentialsOk) append("\n").append(appCtx.getString(R.string.restore_dav_skipped))
            if (!backgroundsOk) append("\n").append(appCtx.getString(R.string.restore_background_error))
        })
        withContext(Main) {
            delay(100)
            if (!BuildConfig.DEBUG) {
                LauncherIconHelp.changeIcon(appCtx.getPrefString(PreferKey.launcherIcon))
            }
            ThemeConfig.applyDayNight(appCtx)
        }
    }

    private inline fun <reified T> fileToListT(path: String, fileName: String): List<T>? {
        try {
            val file = File(path, fileName)
            if (file.exists()) {
                FileInputStream(file).use {
                    return GSON.fromJsonArray<T>(it).getOrThrow()
                }
            }
        } catch (e: Exception) {
            AppLog.put("$fileName\n读取解析出错\n${e.localizedMessage}", e)
            appCtx.toastOnUi("$fileName\n读取文件出错\n${e.localizedMessage}")
        }
        return null
    }

}