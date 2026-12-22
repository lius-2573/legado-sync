package io.legado.app.help.storage

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDav
import io.legado.app.help.DirectLinkUpload
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.config.ThemeConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.utils.*
import io.legado.app.utils.compress.ZipUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splitties.init.appCtx
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * 备份
 */
object Backup {

    val backupPath: String by lazy {
        appCtx.filesDir.getFile("backup").createFolderIfNotExist().absolutePath
    }
    val zipFilePath = "${appCtx.externalFiles.absolutePath}${File.separator}tmp_backup.zip"

    // Backup and restore both use the same temporary ZIP and extraction directory.
    internal val mutex = Mutex()

    private val backupFileNames by lazy {
        arrayOf(
            "bookshelf.json",
            LocalBookBackup.MANIFEST,
            "bookmark.json",
            "bookGroup.json",
            "bookSource.json",
            "rssSources.json",
            "rssStar.json",
            "replaceRule.json",
            "readRecord.json",
            "searchHistory.json",
            "sourceSub.json",
            "txtTocRule.json",
            "httpTTS.json",
            "keyboardAssists.json",
            "dictRule.json",
            "servers.json",
            DirectLinkUpload.ruleFileName,
            ReadBookConfig.configFileName,
            ReadBookConfig.shareConfigFileName,
            ThemeConfig.configFileName,
            "config.xml"
        )
    }

    private fun getNowZipFileName(): String {
        val backupDate = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            .format(Date(System.currentTimeMillis()))
        val deviceName = AppConfig.webDavDeviceName
        return if (deviceName?.isNotBlank() == true) {
            "backup${backupDate}-${deviceName}.zip"
        } else {
            "backup${backupDate}.zip"
        }
    }

    @Volatile private var nextAttempt = 0L

    private fun shouldBackup(): Boolean {
        if (android.os.SystemClock.elapsedRealtime() < nextAttempt) return false
        val lastBackup = LocalConfig.lastBackup
        return lastBackup + TimeUnit.DAYS.toMillis(1) < System.currentTimeMillis()
    }

    fun autoBack(context: Context) {
        if (shouldBackup()) {
            Coroutine.async {
                mutex.withLock {
                    if (shouldBackup()) {
                        nextAttempt = android.os.SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(15)
                        val backupZipFileName = getNowZipFileName()
                        if (!AppWebDav.hasBackUp(backupZipFileName)) {
                            backupLocked(context, AppConfig.backupPath)
                        } else {
                            LocalConfig.lastBackup = System.currentTimeMillis()
                        }
                    }
                }
            }.onError {
                AppLog.put("自动备份失败\n${it.localizedMessage}")
            }
        }
    }

    suspend fun backup(context: Context, path: String?): String = mutex.withLock {
        backupLocked(context, path)
    }

    private suspend fun backupLocked(context: Context, path: String?): String {
        val password = LocalConfig.password
        val secrets = BackupSecrets(password) { key, text -> BackupAES(key).encryptBase64(text) }
        FileUtils.delete(backupPath)
        check(File(backupPath).mkdirs()) { "无法初始化备份临时目录" }
        val books = appDb.bookDao.all
        writeListToJson(books, "bookshelf.json", backupPath)
        val messages = mutableListOf<String>()
        if (AppConfig.backupLocalBooks) {
            val local = LocalBookBackup.candidates(books)
            val records = try {
                LocalBookBackup.upload(local)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.put("原文件备份不可用：${e.localizedMessage}")
                emptyList()
            }
            writeListToJson(records, LocalBookBackup.MANIFEST, backupPath)
            if (local.size > records.size) {
                messages.add(context.getString(R.string.backup_books_partial, local.size - records.size))
            }
        }
        writeListToJson(appDb.bookmarkDao.all, "bookmark.json", backupPath)
        writeListToJson(appDb.bookGroupDao.all, "bookGroup.json", backupPath)
        writeListToJson(appDb.bookSourceDao.all, "bookSource.json", backupPath)
        writeListToJson(appDb.rssSourceDao.all, "rssSources.json", backupPath)
        writeListToJson(appDb.rssStarDao.all, "rssStar.json", backupPath)
        writeListToJson(appDb.replaceRuleDao.all, "replaceRule.json", backupPath)
        writeListToJson(appDb.readRecordDao.all, "readRecord.json", backupPath)
        writeListToJson(appDb.searchKeywordDao.all, "searchHistory.json", backupPath)
        writeListToJson(appDb.ruleSubDao.all, "sourceSub.json", backupPath)
        writeListToJson(appDb.txtTocRuleDao.all, "txtTocRule.json", backupPath)
        writeListToJson(appDb.httpTTSDao.all, "httpTTS.json", backupPath)
        writeListToJson(appDb.keyboardAssistsDao.all, "keyboardAssists.json", backupPath)
        writeListToJson(appDb.dictRuleDao.all, "dictRule.json", backupPath)
        val servers = appDb.serverDao.all
        if (servers.isNotEmpty()) {
            secrets.protect(GSON.toJson(servers))?.let { File(backupPath, "servers.json").writeText(it) }
        }
        coroutineContext.ensureActive()
        GSON.toJson(ReadBookConfig.configList).let {
            FileUtils.createFileIfNotExist(backupPath + File.separator + ReadBookConfig.configFileName)
                .writeText(it)
        }
        GSON.toJson(ReadBookConfig.shareConfig).let {
            FileUtils.createFileIfNotExist(backupPath + File.separator + ReadBookConfig.shareConfigFileName)
                .writeText(it)
        }
        GSON.toJson(ThemeConfig.configList).let {
            FileUtils.createFileIfNotExist(backupPath + File.separator + ThemeConfig.configFileName)
                .writeText(it)
        }
        DirectLinkUpload.getConfig()?.let {
            FileUtils.createFileIfNotExist(backupPath + File.separator + DirectLinkUpload.ruleFileName)
                .writeText(GSON.toJson(it))
        }
        coroutineContext.ensureActive()
        val values = appCtx.defaultSharedPreferences.all.filterKeys(BackupConfig::keyIsNotIgnore)
        BackupPreferences.write(File(backupPath, "config.xml"), secrets.preferences(values))
        if (secrets.skipped) {
            messages.add(context.getString(if (password.isNullOrBlank()) R.string.backup_no_password
                else R.string.backup_encryption_error))
        }
        coroutineContext.ensureActive()
        val zipFileName = getNowZipFileName()
        val paths = arrayListOf(*backupFileNames)
        for (i in 0 until paths.size) {
            paths[i] = backupPath + File.separator + paths[i]
        }
        FileUtils.delete(zipFilePath)
        val backupFileName = if (AppConfig.onlyLatestBackup) {
            "backup.zip"
        } else {
            zipFileName
        }
        check(ZipUtils.zipFiles(paths, zipFilePath)) { "无法生成备份压缩包" }
        val localOk = try {
            when {
                path.isNullOrBlank() -> {
                    copyBackup(context.getExternalFilesDir(null)!!, backupFileName)
                }

                path.isContentScheme() -> {
                    copyBackup(context, Uri.parse(path), backupFileName)
                }

                else -> {
                    copyBackup(File(path), backupFileName)
                }
            }
            true
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            AppLog.put("本地备份目录写入失败：${e.localizedMessage}")
            false
        }
        messages.add(context.getString(if (localOk) R.string.backup_local_ok else R.string.backup_local_error))
        val remoteOk = try {
            AppWebDav.backUpWebDav(zipFileName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("WebDAV 备份上传失败：${e.localizedMessage}")
            false
        }
        if (remoteOk) messages.add(context.getString(R.string.backup_remote_ok))
        else if (AppWebDav.isOk || AppConfig.backupLocalBooks ||
            !appCtx.getPrefString(PreferKey.webDavAccount).isNullOrBlank()) {
            messages.add(context.getString(R.string.backup_remote_error))
        }
        FileUtils.delete(backupPath)
        FileUtils.delete(zipFilePath)
        check(localOk || remoteOk) { messages.joinToString("\n") }
        if (remoteOk || !AppConfig.backupLocalBooks) LocalConfig.lastBackup = System.currentTimeMillis()
        coroutineContext.ensureActive()
        if (remoteOk) try {
            val directory = File(appCtx.externalFiles.canonicalFile, "bg")
            val files = ReadBookConfig.getAllPicBgStr().mapNotNull(BackgroundFiles::name).distinct()
                .map { BackgroundFiles.target(directory, it) }
            AppWebDav.upBgs(files.toTypedArray())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("背景图片上传失败：${e.localizedMessage}")
            messages.add(context.getString(R.string.backup_bg_error))
        }
        return messages.joinToString("\n").also { AppLog.put(it) }
    }

    private suspend fun writeListToJson(list: List<Any>, fileName: String, path: String) {
        coroutineContext.ensureActive()
        withContext(IO) {
            if (list.isNotEmpty()) {
                val file = FileUtils.createFileIfNotExist(path + File.separator + fileName)
                file.outputStream().buffered().use {
                    GSON.writeToOutputStream(it, list)
                }
            }
        }
    }

    @Throws(Exception::class)
    @Suppress("SameParameterValue")
    private fun copyBackup(context: Context, uri: Uri, fileName: String) {
        require(fileName == File(fileName).name)
        val treeDoc = DocumentFile.fromTreeUri(context, uri)!!
        val previous = treeDoc.findFile(fileName)
        check(previous == null || previous.isFile)
        val pending = if (previous == null) fileName else "pending-${UUID.randomUUID()}.zip"
        val fileDoc = treeDoc.createFile("", pending)
            ?: throw NoStackTraceException("创建文件失败")
        check(fileDoc.uri != previous?.uri)
        var installed = false
        var moved = false
        try {
            val source = File(zipFilePath)
            val output = fileDoc.openOutputStream() ?: throw NoStackTraceException("打开OutputStream失败")
            output.use { out -> source.inputStream().use { check(it.copyTo(out) == source.length()) } }
            val length = fileDoc.length()
            check(length == source.length() || (length <= 0 && previous == null)) { "无法确认本地备份写入完整" }
            if (previous != null) {
                // SAF has no atomic replace. Keep the old file if the provider cannot rename.
                moved = previous.renameTo("previous-${UUID.randomUUID()}.zip")
                check(moved && fileDoc.renameTo(fileName) && fileDoc.name == fileName) {
                    "备份目录不支持安全替换"
                }
            }
            installed = true
            previous?.delete()
        } finally {
            if (!installed) {
                fileDoc.delete()
                if (moved) previous?.renameTo(fileName)
            }
        }
    }

    @Throws(Exception::class)
    @Suppress("SameParameterValue")
    private fun copyBackup(rootFile: File, fileName: String) {
        require(fileName == File(fileName).name)
        File(rootFile, fileName).replaceFromTemp { temp ->
            val source = File(zipFilePath)
            temp.outputStream().use { output ->
                source.inputStream().use { check(it.copyTo(output) == source.length()) }
                output.fd.sync()
            }
        }
    }

    suspend fun clearCache() = mutex.withLock {
        FileUtils.delete(backupPath)
        FileUtils.delete(zipFilePath)
        Unit
    }
}
