package io.legado.app.ui.book.read

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.MutableLiveData
import io.legado.app.R
import io.legado.app.base.BaseViewModel
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.constant.EventBus
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookProgress
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.AppWebDav
import io.legado.app.help.OrdinaryProgressPolicy
import io.legado.app.help.ProgressPolicy
import io.legado.app.help.ProgressSync
import io.legado.app.help.SyncDiagnostics
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.book.isEpub
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isLocalModified
import io.legado.app.help.book.isMobi
import io.legado.app.help.book.removeLocalUriCache
import io.legado.app.help.book.removeType
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.lib.webdav.Authorization
import io.legado.app.model.ImageProvider
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.model.localBook.EpubFile
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.localBook.MobiFile
import io.legado.app.model.localBook.TextFile
import io.legado.app.model.webBook.WebBook
import io.legado.app.service.BaseReadAloudService
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.ui.book.searchContent.SearchResult
import io.legado.app.utils.DocumentUtils
import io.legado.app.utils.FileUtils
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.mapParallelSafe
import io.legado.app.utils.postEvent
import io.legado.app.utils.toStringArray
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onEmpty
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * 阅读界面数据处理
 */
class ReadBookViewModel(application: Application) : BaseViewModel(application) {
    val localBookAccessIssueLiveData = MutableLiveData<LocalBookAccessIssue>()
    val localBookReauthorizedUrlLiveData = MutableLiveData<String>()
    val reauthCoordinator = LocalBookReauthCoordinator()
    var isInitFinish = false
    var searchContentQuery = ""
    var searchResultList: List<SearchResult>? = null
    var searchResultIndex: Int = 0
    private var changeSourceCoroutine: Coroutine<*>? = null
    private val accessIssueIdGenerator = AtomicLong(0L)
    private var lastLocalBookAccessIssue: LocalBookAccessIssue? = null
    private val progressRequestId = AtomicLong()
    @Volatile private var progressChoice: ProgressChoice? = null

    init {
        AppConfig.detectClickArea()
    }

    /**
     * 初始化
     */
    fun initData(intent: Intent, success: (() -> Unit)? = null) {
        invalidateProgressRequest()
        execute {
            ReadBook.inBookshelf = intent.getBooleanExtra("inBookshelf", true)
            ReadBook.tocChanged = intent.getBooleanExtra("tocChanged", false)
            ReadBook.chapterChanged = intent.getBooleanExtra("chapterChanged", false)
            val bookUrl = intent.getStringExtra("bookUrl")
            val book = when {
                bookUrl.isNullOrEmpty() -> appDb.bookDao.lastReadBook
                else -> appDb.bookDao.getBook(bookUrl)
            } ?: ReadBook.book
            when {
                book != null -> initBook(book)
                else -> ReadBook.upMsg(context.getString(R.string.no_book))
            }
        }.onSuccess {
            success?.invoke()
        }.onError {
            val msg = "初始化数据失败\n${it.localizedMessage}"
            ReadBook.upMsg(msg)
            AppLog.put(msg, it)
        }.onFinally {
            ReadBook.saveRead()
        }
    }

    private suspend fun initBook(book: Book) {
        val isSameBook = ReadBook.book?.bookUrl == book.bookUrl
        if (isSameBook) {
            ReadBook.upData(book)
        } else {
            ReadBook.resetData(book)
        }
        isInitFinish = true
        if (book.isLocal) {
            reauthCoordinator.onBookOpened(book.bookUrl)
        }
        if (!book.isLocal && book.tocUrl.isEmpty() && !loadBookInfo(book)) {
            return
        }
        if (book.isLocal && !checkLocalBookFileExist(book)) {
            return
        }
        if ((ReadBook.chapterSize == 0 || book.isLocalModified()) && !loadChapterListAwait(book)) {
            return
        }
        if (book.isLocal) {
            onLocalBookAccessRestored(book.bookUrl)
        }
        ReadBook.upMsg(null)
        if (ReadBook.simulatedChapterSize > 0 &&
            ReadBook.durChapterIndex > ReadBook.simulatedChapterSize - 1
        ) {
            ReadBook.durChapterIndex = ReadBook.simulatedChapterSize - 1
        }
        if (!isSameBook) {
            ReadBook.loadContent(resetPageOffset = true)
        } else {
            ReadBook.loadOrUpContent()
        }
        if (AppConfig.timedProgressSync) {
            ProgressSync.opened(book, ReadBook.chapterChanged)
            ReadBook.chapterChanged = false
        } else if (ReadBook.chapterChanged) {
            // 有章节跳转不同步阅读进度
            if (AppConfig.syncBookProgress) AppWebDav.markExplicitJump(book)
            ReadBook.chapterChanged = false
        } else if (!isSameBook || !BaseReadAloudService.isRun) {
            syncBookProgress(book)
        }
        if (!book.isLocal && ReadBook.bookSource == null) {
            autoChangeSource(book.name, book.author)
            return
        }
    }

    private fun checkLocalBookFileExist(book: Book): Boolean {
        try {
            LocalBook.getBookInputStream(book).use { }
            return true
        } catch (e: Throwable) {
            handleLocalBookAccessFailure(book, e, LocalBookAccessTrigger.OPEN_BOOK)
            return false
        }
    }

    fun hasPendingLocalBookAccessIssue(): Boolean {
        val book = ReadBook.book ?: return false
        return book.isLocal && reauthCoordinator.hasPendingIssueFor(book.bookUrl)
    }

    fun retryCurrentLocalBook(manual: Boolean = false) {
        val book = ReadBook.book ?: return
        if (!book.isLocal) return
        if (manual) {
            reauthCoordinator.onManualRetryRequested(book.bookUrl)
        }
        execute {
            initBook(book)
        }.onError {
            val msg = "初始化数据失败\n${it.localizedMessage}"
            ReadBook.upMsg(msg)
            AppLog.put(msg, it)
        }.onFinally {
            ReadBook.saveRead()
        }
    }

    fun onLocalBookReauthDismissed(bookUrl: String) {
        reauthCoordinator.onDialogDismissedWithoutAction(bookUrl)
    }

    fun onLocalBookReauthCancelled(bookUrl: String) {
        reauthCoordinator.onPickerCancelled(bookUrl)
        ReadBook.upMsg(context.getString(R.string.local_book_perm_cancelled))
    }

    fun onLocalBookDirSelected(treeUri: Uri) {
        val book = ReadBook.book ?: return
        if (!book.isLocal) return
        val oldBookUrl = book.bookUrl
        val displayFileName = book.originName.ifBlank { book.name }
        val originalDirHint = lastLocalBookAccessIssue
            ?.takeIf { it.bookUrl == oldBookUrl }
            ?.originalDirHint
            ?: LocalBookAccessClassifier.extractOriginalDirHint(oldBookUrl)
        val progressSnapshot = LocalBookProgressSnapshot(
            durChapterIndex = ReadBook.durChapterIndex,
            durChapterPos = ReadBook.durChapterPos,
            durChapterTitle = book.durChapterTitle,
            durChapterTime = book.durChapterTime
        )
        execute {
            ReadBook.upMsg(context.getString(R.string.local_book_perm_reauth_checking))
            val matchedDoc = LocalBookAccessAndroid.findBookInTree(
                treeUri = treeUri,
                originName = book.originName
            )
            if (ReadBook.book !== book || book.bookUrl != oldBookUrl) return@execute
            if (matchedDoc == null || context.contentResolver.openInputStream(matchedDoc.uri)?.use { true } != true) {
                reauthCoordinator.onWrongDirectorySelected(oldBookUrl)
                val msg = if (!originalDirHint.isNullOrBlank()) {
                    context.getString(
                        R.string.local_book_perm_wrong_dir_with_dir,
                        displayFileName,
                        originalDirHint
                    )
                } else {
                    context.getString(R.string.local_book_perm_wrong_dir, displayFileName)
                }
                ReadBook.upMsg(msg)
                context.toastOnUi(msg)
                return@execute
            }

            val newBookUrl = matchedDoc.uri.toString()
            check(oldBookUrl == newBookUrl || appDb.bookDao.has(newBookUrl) != true) { "所选文件已关联其他书籍" }
            reauthCoordinator.onReauthRetryStarted(oldBookUrl, newBookUrl)
            book.removeLocalUriCache()
            TextFile.clear()
            if (book.isEpub) EpubFile.clear()
            if (book.isMobi) MobiFile.clear()

            if (newBookUrl != oldBookUrl) {
                val oldBook = book.copy()
                book.bookUrl = newBookUrl
                book.durChapterIndex = progressSnapshot.durChapterIndex
                book.durChapterPos = progressSnapshot.durChapterPos
                book.durChapterTitle = progressSnapshot.durChapterTitle
                book.durChapterTime = progressSnapshot.durChapterTime
                book.save()
                BookHelp.updateCacheFolder(oldBook, book)
                localBookReauthorizedUrlLiveData.postValue(newBookUrl)
            }
            book.removeLocalUriCache()

            ReadBook.clearTextChapter()
            initBook(book)
        }.onError {
            reauthCoordinator.onRetryFailed(book.bookUrl)
            val msg = "打开本地书籍出错: ${it.localizedMessage}"
            ReadBook.upMsg(msg)
            AppLog.put(msg, it)
        }
    }

    private fun onLocalBookAccessRestored(bookUrl: String) {
        if (lastLocalBookAccessIssue?.bookUrl == bookUrl) {
            lastLocalBookAccessIssue = null
        }
        reauthCoordinator.onRetrySucceeded(bookUrl)
    }

    private fun classifyLocalBookFailure(book: Book, error: Throwable): LocalBookAccessIssueType {
        val isContent = LocalBookAccessClassifier.isContentUri(book.bookUrl)
        val hasGrant = if (isContent) {
            LocalBookAccessAndroid.hasContentUriReadPermission(context, book.bookUrl)
        } else {
            false
        }
        return LocalBookAccessClassifier.classify(isContent, hasGrant, error)
    }

    private fun handleLocalBookAccessFailure(
        book: Book,
        error: Throwable,
        trigger: LocalBookAccessTrigger
    ) {
        val issueType = classifyLocalBookFailure(book, error)
        if (issueType == LocalBookAccessIssueType.PERMISSION_EXPIRED ||
            issueType == LocalBookAccessIssueType.FILE_NOT_FOUND
        ) {
            emitLocalBookAccessIssue(book, error, issueType, trigger)
        } else {
            val msg = "打开本地书籍出错: ${error.localizedMessage}"
            AppLog.put(msg, error)
            ReadBook.upMsg(msg)
        }
    }

    private fun emitLocalBookAccessIssue(
        book: Book,
        error: Throwable,
        issueType: LocalBookAccessIssueType,
        trigger: LocalBookAccessTrigger
    ) {
        val displayFileName = book.originName.ifBlank { book.name }
        val originalDirHint = LocalBookAccessClassifier.extractOriginalDirHint(book.bookUrl)
        val initialDirUriString = LocalBookAccessClassifier.extractTreeUriString(book.bookUrl)
            ?: book.bookUrl.takeIf { LocalBookAccessClassifier.isContentUri(it) }
        val pageMsg = buildLocalBookPageErrorMessage(issueType, displayFileName, originalDirHint)
        ReadBook.upMsg(pageMsg)
        AppLog.put(pageMsg)
        val issue = LocalBookAccessIssue(
            eventId = accessIssueIdGenerator.incrementAndGet(),
            bookUrl = book.bookUrl,
            bookName = book.name,
            originName = book.originName,
            type = issueType,
            originalDirHint = originalDirHint,
            initialDirUriString = initialDirUriString,
            detailMessage = error.localizedMessage,
            trigger = trigger
        )
        lastLocalBookAccessIssue = issue
        localBookAccessIssueLiveData.postValue(issue)
    }

    private fun buildLocalBookPageErrorMessage(
        issueType: LocalBookAccessIssueType,
        displayFileName: String,
        originalDirHint: String?
    ): String {
        return when (issueType) {
            LocalBookAccessIssueType.PERMISSION_EXPIRED -> {
                if (!originalDirHint.isNullOrBlank()) {
                    context.getString(
                        R.string.local_book_perm_page_expired_with_dir,
                        displayFileName,
                        originalDirHint
                    )
                } else {
                    context.getString(R.string.local_book_perm_page_expired, displayFileName)
                }
            }

            LocalBookAccessIssueType.FILE_NOT_FOUND -> {
                if (!originalDirHint.isNullOrBlank()) {
                    context.getString(
                        R.string.local_book_perm_page_missing_with_dir,
                        displayFileName,
                        originalDirHint
                    )
                } else {
                    context.getString(R.string.local_book_perm_page_missing, displayFileName)
                }
            }

            LocalBookAccessIssueType.OTHER -> {
                context.getString(R.string.local_book_perm_page_missing, displayFileName)
            }
        }
    }

    /**
     * 加载详情页
     */
    private suspend fun loadBookInfo(book: Book): Boolean {
        val source = ReadBook.bookSource ?: return true
        try {
            WebBook.getBookInfoAwait(source, book, canReName = false)
            return true
        } catch (e: Throwable) {
            ReadBook.upMsg("详情页出错: ${e.localizedMessage}")
            return false
        }
    }

    /**
     * 加载目录
     */
    fun loadChapterList(book: Book) {
        execute {
            if (loadChapterListAwait(book)) {
                ReadBook.upMsg(null)
                ReadBook.loadContent(resetPageOffset = true)
            }
        }
    }

    private suspend fun loadChapterListAwait(book: Book): Boolean {
        if (book.isLocal) {
            kotlin.runCatching {
                LocalBook.getChapterList(book).let {
                    book.latestChapterTime = System.currentTimeMillis()
                    appDb.bookChapterDao.delByBook(book.bookUrl)
                    appDb.bookChapterDao.insert(*it.toTypedArray())
                    appDb.bookDao.update(book)
                    ReadBook.chapterSize = it.size
                    ReadBook.simulatedChapterSize = book.simulatedTotalChapterNum()
                }
                return true
            }.onFailure {
                val issueType = classifyLocalBookFailure(book, it)
                if (issueType == LocalBookAccessIssueType.PERMISSION_EXPIRED ||
                    issueType == LocalBookAccessIssueType.FILE_NOT_FOUND
                ) {
                    emitLocalBookAccessIssue(book, it, issueType, LocalBookAccessTrigger.LOAD_TOC)
                } else {
                    AppLog.put("LoadTocError:${it.localizedMessage}", it)
                    ReadBook.upMsg("LoadTocError:${it.localizedMessage}")
                }
                return false
            }
        } else {
            ReadBook.bookSource?.let {
                val oldBook = book.copy()
                WebBook.getChapterListAwait(it, book, true)
                    .onSuccess { cList ->
                        if (oldBook.bookUrl == book.bookUrl) {
                            appDb.bookDao.update(book)
                        } else {
                            appDb.bookDao.insert(book)
                            BookHelp.updateCacheFolder(oldBook, book)
                        }
                        appDb.bookChapterDao.delByBook(oldBook.bookUrl)
                        appDb.bookChapterDao.insert(*cList.toTypedArray())
                        ReadBook.chapterSize = cList.size
                        ReadBook.simulatedChapterSize = book.simulatedTotalChapterNum()
                        return true
                    }.onFailure {
                        ReadBook.upMsg(context.getString(R.string.error_load_toc))
                        return false
                    }
            }
        }
        return true
    }

    private class ProgressRequest(val id: Long, val book: Book, val auth: Authorization) {
        val url = book.bookUrl
        val local = BookProgress(book).copy(
            durChapterIndex = ReadBook.durChapterIndex, durChapterPos = ReadBook.durChapterPos
        )
    }

    private class ProgressChoice(val request: ProgressRequest, val remote: BookProgress?)

    private fun invalidateProgressRequest(): Long {
        progressChoice = null
        return progressRequestId.incrementAndGet()
    }

    private fun ProgressRequest.sameSession() = id == progressRequestId.get() && book === ReadBook.book &&
        book.bookUrl == url && book.name == local.name && book.author == local.author &&
        auth === AppWebDav.authorization && AppConfig.syncBookProgress && !AppConfig.timedProgressSync

    private fun ProgressRequest.isCurrent() = sameSession() && book.durChapterTime == local.durChapterTime &&
        ReadBook.durChapterIndex == local.durChapterIndex && ReadBook.durChapterPos == local.durChapterPos

    fun syncBookProgress(
        book: Book,
        onMissing: ((local: BookProgress) -> Unit)? = null,
        alertSync: ((progress: BookProgress) -> Unit)? = null
    ) {
        if (!AppConfig.syncBookProgress || book !== ReadBook.book) return
        if (AppConfig.timedProgressSync) {
            // Manual checks must observe the same pending edits and version guards as polling.
            ProgressSync.flush()
            return
        }
        val auth = AppWebDav.authorization ?: return
        val request = ProgressRequest(invalidateProgressRequest(), book, auth)
        val manual = alertSync != null || onMissing != null
        execute {
            AppWebDav.withOrdinaryProgress(request.local, auth, manual) { _, _, remote ->
                val accepted = withContext(Dispatchers.Main.immediate) {
                    if (!request.isCurrent()) return@withContext false
                    if (remote == null) {
                        if (onMissing != null) {
                            progressChoice = ProgressChoice(request, null)
                            onMissing(request.local)
                        }
                        return@withContext false
                    }
                    checkReaderTarget(remote)
                    val action = OrdinaryProgressPolicy.decide(request.local, remote)
                    when {
                        action == ProgressPolicy.Action.KEEP -> true
                        action == ProgressPolicy.Action.PULL && !ProgressSync.hasPendingOrProtected(request.local) -> {
                            ReadBook.applyCloudProgress(remote)
                            true
                        }
                        else -> {
                            SyncDiagnostics.report("阅读进度有差异，请手动核对", remote)
                            if (alertSync != null) {
                                progressChoice = ProgressChoice(request, remote)
                                alertSync(remote)
                            }
                            false
                        }
                    }
                }
                if (accepted && remote != null && request.sameSession()) {
                    if (manual) ProgressSync.confirmOrdinary(remote)
                    SyncDiagnostics.report("已核对阅读进度", remote, true)
                }
            }
        }.onError { reportProgressError(request, it, manual) }
    }

    /** A dialog can outlive a page turn, book switch, account change or another device's edit. */
    fun confirmCloudProgress(progress: BookProgress, useLocal: Boolean = false) {
        val choice = progressChoice ?: return
        val request = choice.request
        if (progress !== (choice.remote ?: request.local)) return
        progressChoice = null
        if (!request.isCurrent()) return
        execute {
            AppWebDav.withOrdinaryProgress(request.local, request.auth, manual = true) { dav, version, remote ->
                check(remote == choice.remote) { "云端进度已变化，请重新同步" }
                val target = if (useLocal) request.local.copy(durChapterTime = System.currentTimeMillis())
                    else checkNotNull(remote)
                withContext(Dispatchers.Main.immediate) {
                    check(request.isCurrent()) { "本机阅读位置已变化，请重新同步" }
                    checkReaderTarget(target)
                    if (!useLocal) ReadBook.applyCloudProgress(target)
                }
                val result = if (useLocal) {
                    check(target.durChapterTime > (remote?.durChapterTime ?: 0L)) { "请校准设备时间后重试" }
                    val uploaded = AppWebDav.writeOrdinaryProgress(dav, version, target, confirmed = true)
                    withContext(Dispatchers.Main.immediate) {
                        check(request.isCurrent()) { "阅读位置已变化，请重新核对" }
                        ReadBook.saveRead(cloud = uploaded)
                    }
                    uploaded
                } else target
                if (request.sameSession()) {
                    ProgressSync.confirmOrdinary(result)
                    SyncDiagnostics.report("已确认阅读进度", result, true)
                }
            }
        }.onError { reportProgressError(request, it, true) }
    }

    private fun checkReaderTarget(p: BookProgress) {
        check(OrdinaryProgressPolicy.valid(p) && p.durChapterIndex < ReadBook.chapterSize &&
            p.durChapterIndex < ReadBook.simulatedChapterSize) { "进度超出当前目录，请先刷新目录" }
    }

    private fun reportProgressError(request: ProgressRequest, error: Throwable, manual: Boolean) {
        if (!request.sameSession()) return
        val message = "核对阅读进度失败：${AppWebDav.progressError(error)}"
        AppLog.put(message)
        SyncDiagnostics.report(message)
        if (manual) context.toastOnUi(message)
    }

    /**
     * 换源
     */
    fun changeTo(book: Book, toc: List<BookChapter>) {
        invalidateProgressRequest()
        changeSourceCoroutine?.cancel()
        changeSourceCoroutine = execute {
            ReadBook.upMsg(context.getString(R.string.loading))
            ReadBook.book?.migrateTo(book, toc)
            book.removeType(BookType.updateError)
            ReadBook.book?.delete()
            appDb.bookDao.insert(book)
            appDb.bookChapterDao.insert(*toc.toTypedArray())
            ReadBook.resetData(book)
            ReadBook.upMsg(null)
            ReadBook.loadContent(resetPageOffset = true)
            if (AppConfig.timedProgressSync) ProgressSync.opened(book, false)
        }.onError {
            context.toastOnUi("换源失败\n${it.localizedMessage}")
            ReadBook.upMsg(null)
        }.onFinally {
            postEvent(EventBus.SOURCE_CHANGED, book.bookUrl)
        }
    }

    /**
     * 自动换源
     */
    private fun autoChangeSource(name: String, author: String) {
        if (!AppConfig.autoChangeSource) return
        execute {
            val sources = appDb.bookSourceDao.allTextEnabledPart
            flow {
                for (source in sources) {
                    source.getBookSource()?.let {
                        emit(it)
                    }
                }
            }.onStart {
                ReadBook.upMsg(context.getString(R.string.source_auto_changing))
            }.mapParallelSafe(AppConfig.threadCount) { source ->
                val book = WebBook.preciseSearchAwait(this, source, name, author).getOrThrow()
                if (book.tocUrl.isEmpty()) {
                    WebBook.getBookInfoAwait(source, book)
                }
                val toc = WebBook.getChapterListAwait(source, book).getOrThrow()
                val chapter = toc.getOrElse(book.durChapterIndex) {
                    toc.last()
                }
                val nextChapter = toc.getOrElse(chapter.index) {
                    toc.first()
                }
                WebBook.getContentAwait(
                    bookSource = source,
                    book = book,
                    bookChapter = chapter,
                    nextChapterUrl = nextChapter.url
                )
                book to toc
            }.take(1).onEach { (book, toc) ->
                changeTo(book, toc)
            }.onEmpty {
                throw NoStackTraceException("没有合适书源")
            }.onCompletion {
                ReadBook.upMsg(null)
            }.catch {
                AppLog.put("自动换源失败\n${it.localizedMessage}", it)
                context.toastOnUi("自动换源失败\n${it.localizedMessage}")
            }.collect()
        }
    }

    fun openChapter(index: Int, durChapterPos: Int = 0, success: (() -> Unit)? = null) {
        invalidateProgressRequest()
        ReadBook.openChapter(index, durChapterPos, success)
    }

    fun removeFromBookshelf(success: (() -> Unit)?) {
        val book = ReadBook.book
        Coroutine.async {
            book?.delete()
        }.onSuccess {
            success?.invoke()
        }
    }

    fun upBookSource(success: (() -> Unit)?) {
        execute {
            ReadBook.book?.let { book ->
                ReadBook.bookSource = appDb.bookSourceDao.getBookSource(book.origin)
            }
        }.onSuccess {
            success?.invoke()
        }
    }

    fun refreshContentDur(book: Book) {
        execute {
            appDb.bookChapterDao.getChapter(book.bookUrl, ReadBook.durChapterIndex)
                ?.let { chapter ->
                    BookHelp.delContent(book, chapter)
                    ReadBook.loadContent(ReadBook.durChapterIndex, resetPageOffset = false)
                }
        }
    }

    fun refreshContentAfter(book: Book) {
        execute {
            appDb.bookChapterDao.getChapterList(
                book.bookUrl,
                ReadBook.durChapterIndex,
                book.totalChapterNum
            ).forEach { chapter ->
                BookHelp.delContent(book, chapter)
            }
            ReadBook.loadContent(false)
        }
    }

    fun refreshContentAll(book: Book) {
        execute {
            BookHelp.clearCache(book)
            ReadBook.loadContent(false)
        }
    }

    /**
     * 保存内容
     */
    fun saveContent(book: Book, content: String) {
        execute {
            appDb.bookChapterDao.getChapter(book.bookUrl, ReadBook.durChapterIndex)
                ?.let { chapter ->
                    BookHelp.saveText(book, chapter, content)
                    ReadBook.loadContent(ReadBook.durChapterIndex, resetPageOffset = false)
                }
        }
    }

    /**
     * 反转内容
     */
    fun reverseContent(book: Book) {
        execute {
            val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, ReadBook.durChapterIndex)
                ?: return@execute
            val content = BookHelp.getContent(book, chapter) ?: return@execute
            val stringBuilder = StringBuilder()
            content.toStringArray().forEach {
                stringBuilder.insert(0, it)
            }
            BookHelp.saveText(book, chapter, stringBuilder.toString())
            ReadBook.loadContent(ReadBook.durChapterIndex, resetPageOffset = false)
        }
    }

    /**
     * 内容搜索跳转
     */
    fun searchResultPositions(
        textChapter: TextChapter,
        searchResult: SearchResult
    ): Array<Int> {
        // calculate search result's pageIndex
        val pages = textChapter.pages
        val content = textChapter.getContent()
        val queryLength = searchContentQuery.length

        var count = 0
        var index = content.indexOf(searchContentQuery)
        while (count != searchResult.resultCountWithinChapter) {
            index = content.indexOf(searchContentQuery, index + queryLength)
            count += 1
        }
        val contentPosition = index
        var pageIndex = 0
        var length = pages[pageIndex].text.length
        while (length < contentPosition && pageIndex + 1 < pages.size) {
            pageIndex += 1
            length += pages[pageIndex].text.length
        }

        // calculate search result's lineIndex
        val currentPage = pages[pageIndex]
        val curTextLines = currentPage.lines
        var lineIndex = 0
        var curLine = curTextLines[lineIndex]
        length = length - currentPage.text.length + curLine.text.length
        if (curLine.isParagraphEnd) length++
        while (length <= contentPosition && lineIndex + 1 < curTextLines.size) {
            lineIndex += 1
            curLine = curTextLines[lineIndex]
            length += curLine.text.length
            if (curLine.isParagraphEnd) length++
        }

        // charIndex
        val currentLine = currentPage.lines[lineIndex]
        var curLineLength = currentLine.text.length
        if (currentLine.isParagraphEnd) curLineLength++
        length -= curLineLength

        val charIndex = contentPosition - length
        var addLine = 0
        var charIndex2 = 0
        // change line
        if ((charIndex + queryLength) > curLineLength) {
            addLine = 1
            charIndex2 = charIndex + queryLength - curLineLength - 1
        }
        // changePage
        if ((lineIndex + addLine + 1) > currentPage.lines.size) {
            addLine = -1
            charIndex2 = charIndex + queryLength - curLineLength - 1
        }
        return arrayOf(pageIndex, lineIndex, charIndex, addLine, charIndex2)
    }

    /**
     * 翻转删除重复标题
     */
    fun reverseRemoveSameTitle() {
        execute {
            val book = ReadBook.book ?: return@execute
            val textChapter = ReadBook.curTextChapter ?: return@execute
            BookHelp.setRemoveSameTitle(
                book, textChapter.chapter, !textChapter.sameTitleRemoved
            )
            ReadBook.loadContent(ReadBook.durChapterIndex)
        }
    }

    /**
     * 刷新图片
     */
    fun refreshImage(src: String) {
        execute {
            ReadBook.book?.let { book ->
                val vFile = BookHelp.getImage(book, src)
                ImageProvider.bitmapLruCache.remove(vFile.absolutePath)
                vFile.delete()
            }
        }.onFinally {
            ReadBook.loadContent(false)
        }
    }

    /**
     * 保存图片
     */
    @Suppress("BlockingMethodInNonBlockingContext")
    fun saveImage(src: String?, uri: Uri) {
        src ?: return
        val book = ReadBook.book ?: return
        execute {
            val image = BookHelp.getImage(book, src)
            FileInputStream(image).use { input ->
                if (uri.isContentScheme()) {
                    DocumentFile.fromTreeUri(context, uri)?.let { doc ->
                        val imageDoc = DocumentUtils.createFileIfNotExist(doc, image.name)!!
                        context.contentResolver.openOutputStream(imageDoc.uri)!!.use { output ->
                            input.copyTo(output)
                        }
                    }
                } else {
                    val dir = File(uri.path ?: uri.toString())
                    val file = FileUtils.createFileIfNotExist(dir, image.name)
                    FileOutputStream(file).use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }.onError {
            AppLog.put("保存图片出错\n${it.localizedMessage}", it)
            context.toastOnUi("保存图片出错\n${it.localizedMessage}")
        }
    }

    /**
     * 替换规则变化
     */
    fun replaceRuleChanged() {
        execute {
            ReadBook.book?.let {
                ContentProcessor.get(it.name, it.origin).upReplaceRules()
                ReadBook.loadContent(resetPageOffset = false)
            }
        }
    }

    fun disableSource() {
        execute {
            ReadBook.bookSource?.let {
                it.enabled = false
                appDb.bookSourceDao.update(it)
            }
        }
    }

    override fun onCleared() {
        invalidateProgressRequest()
        super.onCleared()
        if (BaseReadAloudService.isRun && BaseReadAloudService.pause) {
            ReadAloud.stop(context)
        }
    }

}
