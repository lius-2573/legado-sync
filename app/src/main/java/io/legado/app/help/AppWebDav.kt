package io.legado.app.help

import android.net.Uri
import androidx.room.withTransaction
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.ProgressPolicy.Action
import io.legado.app.help.book.isNotShelf
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.config.AppConfig
import io.legado.app.help.storage.Backup
import io.legado.app.help.storage.Restore
import io.legado.app.help.storage.RestoreMode
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.DavHttpFailure
import io.legado.app.lib.webdav.WebDav
import io.legado.app.lib.webdav.WebDavException
import io.legado.app.lib.webdav.WebDavFile
import io.legado.app.model.ReadBook
import io.legado.app.model.remote.RemoteBookWebDav
import io.legado.app.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splitties.init.appCtx
import java.io.File
import java.lang.ref.WeakReference
import java.security.MessageDigest

/** Reading the configured credentials never performs I/O against the server. */
object AppWebDav {
    private const val defaultWebDavUrl = "https://dav.jianguoyun.com/dav/"

    private class Session(val root: String, val auth: Authorization) {
        val mutex = Mutex()
        val readyDirs = mutableSetOf<String>()
        val books by lazy {
            RemoteBookWebDav("${root}books/", auth) { ready("books/", auth) }
        }
        val key by lazy {
            MessageDigest.getInstance("SHA-256").digest("$root\u0000${auth.username}".toByteArray())
                .joinToString("") { "%02x".format(it) }
        }
        @Volatile var jump: Jump? = null
    }

    private class Jump(val book: WeakReference<Book>, val chapter: Int)
    private var session: Session? = null

    val authorization get() = configured()?.auth
    val defaultBookWebDav get() = configured()?.books
    val accountKey get() = configured()?.key
    val isOk get() = authorization != null

    val isJianGuoYun get() = rootWebDavUrl.startsWith(defaultWebDavUrl, true)

    private val rootWebDavUrl: String
        get() {
            val configUrl = appCtx.getPrefString(PreferKey.webDavUrl)?.trim()
            var url = if (configUrl.isNullOrEmpty()) defaultWebDavUrl else configUrl
            if (!url.endsWith("/")) url = "${url}/"
            AppConfig.webDavDir?.trim()?.let {
                if (it.isNotEmpty()) {
                    url = "${url}${it}/"
                }
            }
            return url
        }

    @Synchronized
    private fun configured(): Session? {
        val root = rootWebDavUrl
        val account = appCtx.getPrefString(PreferKey.webDavAccount)
        val password = appCtx.getPrefString(PreferKey.webDavPassword)
        val previous = session
        session = when {
            account.isNullOrBlank() || password.isNullOrEmpty() -> null
            previous != null && previous.root == root && previous.auth.username == account &&
                previous.auth.password == password -> previous
            else -> Session(root, Authorization(account, password))
        }
        return session
    }

    /** Only remember successful PROPFIND/MKCOLs. Offline starts and transient failures are retryable. */
    private suspend fun ready(
        directory: String = "", auth: Authorization? = authorization, forceProbe: Boolean = false
    ): Session {
        val current = checkNotNull(configured()) { "请先配置 WebDAV 账号和应用密码" }
        check(current.auth === auth) { "WebDAV 配置已变更" }
        check(NetworkUtils.isAvailable()) { "网络未连接，请联网后重试" }
        current.mutex.withLock {
            if (forceProbe) current.readyDirs.clear()
            for (dir in listOf("", directory)) {
                check(configured() === current) { "WebDAV 配置已变更" }
                if (dir in current.readyDirs) continue
                try {
                    WebDav(current.root + dir, current.auth).ensureDirectory()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DavHttpFailure) {
                    throw e
                } catch (_: Exception) {
                    error("WebDAV 连接失败，请检查网络和服务器地址")
                }
                current.readyDirs.add(dir)
            }
        }
        check(configured() === current) { "WebDAV 配置已变更" }
        return current
    }

    suspend fun ensureAuthorization(): Authorization = ready().auth

    suspend fun checkConnection() {
        ready(forceProbe = true)
    }

    suspend fun upConfig() {
        if (!isOk) return
        try {
            ensureAuthorization()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            appCtx.toastOnUi(e.message ?: "WebDAV 配置失败")
        }
    }

    @Throws(Exception::class)
    suspend fun getBackupNames(): ArrayList<String> {
        val names = arrayListOf<String>()
        ready().let {
            var files = WebDav(it.root, it.auth).listFiles()
            files = files.sortedWith { o1, o2 ->
                AlphanumComparator.compare(o1.displayName, o2.displayName)
            }.reversed()
            files.forEach { webDav ->
                val name = webDav.displayName
                if (name.startsWith("backup")) {
                    names.add(name)
                }
            }
        }
        return names
    }

    @Throws(WebDavException::class)
    suspend fun restoreWebDav(name: String, mode: RestoreMode) = Backup.mutex.withLock {
        ready().let { current ->
            val webDav = WebDav(current.root + name, current.auth)
            webDav.downloadTo(Backup.zipFilePath, true)
            check(configured() === current) { "WebDAV 配置已变更" }
            File(Backup.zipFilePath).inputStream().use { Restore.restoreArchive(it, mode) }
        }
    }

    internal fun localBooksFolder(): WebDav {
        val current = configured() ?: error("请先配置 WebDAV")
        val auth = current.auth
        val root = current.root
        check(root.startsWith("https://", true)) { "本地书籍备份需要 HTTPS" }
        check(AppConfig.backupLocalBooks && auth.username == appCtx.getPrefString(PreferKey.webDavAccount) &&
            auth.password == appCtx.getPrefString(PreferKey.webDavPassword)) { "请重新确认 WebDAV 设置" }
        return WebDav("${root}localBooks/", auth)
    }

    suspend fun hasBackUp(backUpName: String): Boolean {
        if (!isOk) return false
        val current = ready()
        return WebDav(current.root + backUpName, current.auth).exists()
    }

    suspend fun lastBackUp(): Result<WebDavFile?> {
        return kotlin.runCatching {
            val current = ready()
            WebDav(current.root, current.auth).listFiles()
                .filter { it.displayName.startsWith("backup") }
                .maxByOrNull { it.lastModify }
        }.onFailure { if (it is CancellationException) throw it }
    }

    /**
     * webDav备份
     * @param fileName 备份文件名
     */
    @Throws(Exception::class)
    suspend fun backUpWebDav(fileName: String): Boolean {
        if (!NetworkUtils.isAvailable()) return false
        if (!isOk) return false
        val current = ready()
        WebDav(current.root + fileName, current.auth).upload(Backup.zipFilePath)
        return true
    }

    /**
     * 上传背景图片
     */
    suspend fun upBgs(files: Array<File>) {
        if (files.isEmpty() || !isOk || !NetworkUtils.isAvailable()) return
        val current = ready("background/")
        val folder = "${current.root}background/"
        val bgWebDavFiles = WebDav(folder, current.auth).listFiles()
            .map { it.displayName }
            .toSet()
        files.forEach {
            if (!bgWebDavFiles.contains(it.name) && it.exists()) {
                WebDav("$folder${it.name}", current.auth)
                    .upload(it)
            }
        }
    }

    /**
     * 下载背景图片
     */
    suspend fun downBgs(): Boolean =
        io.legado.app.help.storage.BackgroundRestore.download(configured()?.let { WebDav("${it.root}background/", it.auth) })

    @Suppress("unused")
    suspend fun exportWebDav(byteArray: ByteArray, fileName: String) {
        if (!NetworkUtils.isAvailable()) return
        try {
            authorization?.let {
                // 如果导出的本地文件存在,开始上传
                val putUrl = ready("books/", it).root + "books/" + fileName
                WebDav(putUrl, it).upload(byteArray, "text/plain")
            }
        } catch (e: Exception) {
            val msg = "WebDav导出\n${e.localizedMessage}"
            AppLog.put(msg, e)
            appCtx.toastOnUi(msg)
        }
    }

    suspend fun exportWebDav(uri: Uri, fileName: String) {
        if (!NetworkUtils.isAvailable()) return
        try {
            authorization?.let {
                // 如果导出的本地文件存在,开始上传
                val putUrl = ready("books/", it).root + "books/" + fileName
                WebDav(putUrl, it).upload(uri, "text/plain")
            }
        } catch (e: Exception) {
            val msg = "WebDav导出\n${e.localizedMessage}"
            AppLog.put(msg, e)
            appCtx.toastOnUi(msg)
        }
    }

    fun markExplicitJump(book: Book) {
        configured()?.jump = Jump(WeakReference(book), book.durChapterIndex)
    }

    suspend fun uploadBookProgress(book: Book) {
        if (AppConfig.timedProgressSync) {
            ProgressSync.flush()
            return
        }
        val local = BookProgress(book)
        uploadOrdinary(local, book) {
            if (BookProgress(book) == local) book.syncTime = System.currentTimeMillis()
        }
    }

    suspend fun uploadBookProgress(bookProgress: BookProgress, onSuccess: (() -> Unit)? = null) {
        if (AppConfig.timedProgressSync) {
            ProgressSync.record(bookProgress, true)
            return
        }
        uploadOrdinary(bookProgress, null, onSuccess)
    }

    private suspend fun uploadOrdinary(local: BookProgress, book: Book?, onSuccess: (() -> Unit)?) {
        if (!AppConfig.syncBookProgress || !OrdinaryProgressPolicy.valid(local)) return
        val current = configured() ?: return
        val jump = current.jump?.takeIf { book != null && it.book.get() === book && it.chapter == local.durChapterIndex }
        try {
            withOrdinaryProgress(local, current.auth) { dav, version, remote ->
                // Recheck after the GET. An old onPause save or web edit may already be obsolete.
                if (book != null && (BookProgress(book) != local || ReadBook.book === book &&
                        (ReadBook.durChapterIndex != local.durChapterIndex || ReadBook.durChapterPos != local.durChapterPos))
                ) return@withOrdinaryProgress
                val stored = appDb.bookDao.getBook(local.name, local.author)
                if (stored != null && (!OrdinaryProgressPolicy.valid(local, stored.totalChapterNum) ||
                        stored.durChapterTime > local.durChapterTime || stored.durChapterTime == local.durChapterTime &&
                        !ProgressPolicy.samePage(BookProgress(stored), local))) return@withOrdinaryProgress
                when (OrdinaryProgressPolicy.decide(local, remote, jump != null && jump === current.jump)) {
                    Action.PUSH -> writeOrdinaryProgress(dav, version, local)
                    Action.KEEP -> SyncDiagnostics.report("阅读进度一致", remote, true)
                    else -> {
                        SyncDiagnostics.report("云端进度有变化，请在阅读页手动核对", remote)
                        return@withOrdinaryProgress
                    }
                }
                if (current.jump === jump) current.jump = null
                onSuccess?.invoke()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val status = "上传进度失败：${progressError(e)}"
            SyncDiagnostics.report(status)
            AppLog.put(status)
        }
    }

    internal suspend fun progressClient(name: String, author: String, auth: Authorization): WebDav {
        val current = ready("bookProgress/", auth)
        return WebDav("${current.root}bookProgress/" + getProgressFileName(name, author), auth)
    }

    private fun getProgressFileName(name: String, author: String): String {
        return UrlUtil.replaceReservedChar("${name}_${author}") + ".json"
    }

    internal fun progressError(e: Throwable): String = when (e) {
        is IllegalStateException -> e.message ?: "进度核对失败"
        is java.io.IOException -> "网络连接失败，请稍后重试"
        else -> "无法读取或更新进度，请检查云端文件"
    }

    private fun checkOrdinary(local: BookProgress, auth: Authorization, manual: Boolean) {
        check(auth === authorization && AppConfig.syncBookProgress && !AppConfig.timedProgressSync) {
            "同步配置已变更"
        }
        check(manual || !ProgressSync.hasPendingOrProtected(local)) { "本机进度受保护或有待上传的更改" }
    }

    /** Own the sync lock for a single reconciliation, never for the whole shelf. */
    internal suspend fun <T> withOrdinaryProgress(
        local: BookProgress, auth: Authorization, manual: Boolean = false,
        block: suspend (WebDav, WebDav.Version?, BookProgress?) -> T
    ): T {
        val dav = progressClient(local.name, local.author, auth)
        return ProgressSync.withSyncLock {
            checkOrdinary(local, auth, manual)
            val version = dav.readVersion()
            val remote = version?.let { ProgressPolicy.decode(GSON, it.json, local) }
            checkOrdinary(local, auth, manual)
            block(dav, version, remote)
        }
    }

    /** Called only inside withOrdinaryProgress, after the caller checked its local snapshot. */
    internal suspend fun writeOrdinaryProgress(
        dav: WebDav, version: WebDav.Version?, local: BookProgress, confirmed: Boolean = false
    ): BookProgress {
        checkOrdinary(local, dav.authorization, confirmed)
        check(OrdinaryProgressPolicy.valid(local)) { "本机进度无效" }
        val uploaded = local.copy(deviceName = SyncOptions.deviceName)
        dav.writeVersion(GSON.toJson(uploaded), version) {
            checkOrdinary(local, dav.authorization, confirmed)
        }
        checkOrdinary(local, dav.authorization, confirmed)
        SyncDiagnostics.report("已上传阅读进度", uploaded, true)
        return uploaded
    }

    suspend fun getBookProgress(book: Book): BookProgress? {
        val local = BookProgress(book)
        val auth = authorization ?: return null
        return withOrdinaryProgress(local, auth) { _, _, remote -> remote }
    }

    suspend fun downloadAllBookProgress() {
        if (!isOk || !AppConfig.syncBookProgress) return
        try {
            syncShelfProgress()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("启动同步进度失败：${progressError(e)}")
        }
    }

    /** An empty, successfully read collection is different from a failed or unreadable one. */
    suspend fun syncShelfProgress(): List<BookProgress> = try {
        check(AppConfig.syncBookProgress) { "阅读进度同步已关闭" }
        val current = ready("bookProgress/")
        val folder = WebDav("${current.root}bookProgress/", current.auth)
        val names = folder.listFiles().filterNot { it.isDir }.mapTo(hashSetOf()) { it.displayName }
        val candidates = mutableListOf<BookProgress>()
        var failures = 0
        for (book in appDb.bookDao.all) {
            currentCoroutineContext().ensureActive()
            check(configured() === current && AppConfig.syncBookProgress) { "同步配置已变更" }
            val fileName = getProgressFileName(book.name, book.author)
            if (book.isNotShelf || fileName !in names) continue
            val local = BookProgress(book)
            if (ReadBook.isInUse(local) || ProgressSync.hasPendingOrProtected(local)) continue
            try {
                val client = WebDav(folder.path + fileName, current.auth)
                val version = client.readVersion() ?: continue
                val remote = ProgressPolicy.decode(GSON, version.json, local)
                if (applyShelfProgress(current, book, remote)) {
                    candidates += remote
                    SyncDiagnostics.report("已核对书架进度", remote, true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is DavHttpFailure && e.code == 401) throw e
                failures++
                AppLog.put("跳过一条云端进度：${progressError(e)}")
            }
        }
        check(configured() === current && AppConfig.syncBookProgress) { "同步配置已变更" }
        check(failures == 0 || candidates.isNotEmpty()) { "有 $failures 条云端进度读取失败，请重试" }
        if (failures > 0) SyncDiagnostics.report("书架同步完成，跳过 $failures 条异常进度", success = true)
        else if (candidates.isEmpty()) SyncDiagnostics.report("已核对书架进度", success = true)
        candidates
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val message = progressError(e)
        SyncDiagnostics.report("书架同步失败：$message")
        throw IllegalStateException(message)
    }

    private suspend fun applyShelfProgress(current: Session, before: Book, remote: BookProgress): Boolean =
        ProgressSync.withSyncLock {
            appDb.withTransaction {
                check(configured() === current && AppConfig.syncBookProgress) { "同步配置已变更" }
                val book = appDb.bookDao.getBook(before.bookUrl) ?: return@withTransaction false
                val local = BookProgress(book)
                if (book.isNotShelf || local != BookProgress(before) || ReadBook.isInUse(local) ||
                    ProgressSync.hasPendingOrProtected(local)) return@withTransaction false
                check(OrdinaryProgressPolicy.valid(remote, book.totalChapterNum)) { "进度超出本机目录" }
                if (book.totalChapterNum > 0 && remote.durChapterIndex >= book.simulatedTotalChapterNum()) {
                    return@withTransaction false
                }
                when (OrdinaryProgressPolicy.decide(local, remote)) {
                    Action.PULL -> appDb.bookDao.restoreProgress(
                        remote.name, remote.author, remote.durChapterIndex, remote.durChapterPos,
                        remote.durChapterTitle, remote.durChapterTime
                    ) == 1
                    Action.KEEP -> remote.durChapterTime >= local.durChapterTime
                    else -> false
                }
            }
        }
}