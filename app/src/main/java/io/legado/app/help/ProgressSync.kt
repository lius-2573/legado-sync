package io.legado.app.help

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.google.gson.JsonParseException
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.ProgressPolicy.Action
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.webdav.Authorization
import io.legado.app.model.ReadBook
import io.legado.app.utils.GSON
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.getPrefString
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splitties.init.appCtx
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

/** One app-wide writer. Reader lifecycle controls polling, not the lifetime of queued writes. */
object ProgressSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val movement = Channel<Unit>(Channel.CONFLATED)
    private val retryRequested = AtomicBoolean()
    private val syncMutex = Mutex()
    private val readerWrites by lazy { globalExecutor.asCoroutineDispatcher() }
    // Don't re-fetch a closed book on every reader tick. A restore can invalidate an entry.
    private val waitingForReader = ConcurrentHashMap<String, String>()
    private val prefs by lazy { appCtx.getSharedPreferences("progress_sync", Context.MODE_PRIVATE) }
    private var timer: Job? = null
    @Volatile private var retryAt = 0L
    @Volatile private var lastActivity = 0L
    @Volatile private var reading = false
    @Volatile private var active: Book? = null
    @Volatile private var opening: BookProgress? = null
    private val wakeCheck = AtomicReference<Any?>(null)
    data class Conflict(val local: BookProgress, val remote: BookProgress)
    private data class Prompt(val id: String, val snapshot: String?, val item: Conflict, val choice: Boolean? = null)
    private val prompt = AtomicReference<Prompt?>(null)
    private val conflictEvents = MutableLiveData<Conflict?>()
    val conflict: LiveData<Conflict?> = conflictEvents

    // Don't replay an offline edit into another account or directory.
    private fun prefix(): String? {
        val account = appCtx.getPrefString(PreferKey.webDavAccount)
        if (account.isNullOrBlank()) return null
        return GSON.toJson(listOf(appCtx.getPrefString(PreferKey.webDavUrl), AppConfig.webDavDir, account)) + ":"
    }

    private fun key(path: String, p: BookProgress) = path + GSON.toJson(listOf(p.name, p.author))

    /** Serialize ordinary sync, timed reconciliation and progress restore. Never block Main. */
    suspend fun <T> withSyncLock(block: suspend () -> T): T = syncMutex.withLock { block() }

    fun hasPendingOrProtected(p: BookProgress): Boolean {
        val id = key(prefix() ?: return false, p)
        return prefs.contains(id) || prefs.contains("restored:$id") || prefs.getBoolean("blocked:$id", false)
    }

    private fun forgetConflict(id: String) {
        waitingForReader.remove(id)
        prompt.get()?.takeIf { it.id == id }?.let {
            if (prompt.compareAndSet(it, null)) conflictEvents.postValue(null)
        }
    }

    /** Only under withSyncLock after an explicitly confirmed ordinary sync or an equal page. */
    @Synchronized
    fun confirmOrdinary(p: BookProgress) {
        if (AppConfig.timedProgressSync) return
        val id = key(prefix() ?: return, p)
        val points = ProgressPolicy.remember(historyFor(id), p, limit = SyncOptions.historyLimit)
        val edit = prefs.edit().remove(id).remove("jump:$id").remove("blocked:$id").remove("restored:$id")
            .putLong("seen:$id", p.durChapterTime).putString("history:$id", GSON.toJson(points))
        check(edit.commit()) { "同步结果写入失败" }
        forgetConflict(id)
    }

    suspend fun withRestoreLock(apply: suspend () -> List<BookProgress>): List<BookProgress> =
        withSyncLock {
            val path = prefix()
            // A preceding PULL schedules its DB update on the serial reader executor. Drain
            // those saves before the caller rechecks the rows and commits its transaction.
            withContext(readerWrites) { Unit }
            val restored = apply()
            if (path != null && restored.isNotEmpty()) {
                // The DB transaction has committed. Finish the matching preference update
                // even if the dialog closes, without running a disk commit on Main.
                withContext(NonCancellable + Dispatchers.IO) {
                    protectRestored(path, restored)
                    if (prefix() == path) SyncDiagnostics.report("已恢复本机进度，打开阅读页后核对云端")
                }
            }
            restored
        }

    // record() cannot suspend. Share only this non-suspending commit with it, never the
    // network lock or the DB transaction (which may switch threads).
    @Synchronized
    private fun protectRestored(path: String, restored: List<BookProgress>) {
        val edit = prefs.edit()
        val now = System.currentTimeMillis()
        for (p in restored) {
            val id = key(path, p)
            edit.remove(id).remove("jump:$id").remove("blocked:$id").remove("seen:$id")
                .putLong("restored:$id", now)
            forgetConflict(id)
        }
        check(edit.commit()) { "已恢复本机进度，但同步保护写入失败" }
    }

    private fun historyFor(id: String): List<BookProgress> = runCatching {
        val json = prefs.getString("history:$id", null) ?: return emptyList()
        GSON.fromJson(json, Array<BookProgress>::class.java).take(SyncOptions.historyLimit)
    }.getOrDefault(emptyList())

    fun history(book: Book): List<BookProgress> {
        val path = prefix() ?: return emptyList()
        return historyFor(key(path, BookProgress(book)))
    }

    private fun clearPrompt() {
        if (prompt.getAndSet(null) != null) conflictEvents.postValue(null)
    }

    fun resolve(item: Conflict, useLocal: Boolean) {
        val p = prompt.get() ?: return
        val path = prefix() ?: return
        if (p.item !== item || p.id != key(path, item.local) || !reading || !AppConfig.timedProgressSync) return
        if (prompt.compareAndSet(p, p.copy(choice = useLocal))) {
            conflictEvents.value = null
            flush() // Re-read and compare both snapshots before acting on this decision.
        }
    }

    fun restore(book: Book, progress: BookProgress): Boolean {
        if (!reading || book !== ReadBook.book || book !== active || !AppConfig.timedProgressSync ||
            progress.name != book.name || progress.author != book.author ||
            progress.durChapterIndex !in 0 until minOf(ReadBook.chapterSize, ReadBook.simulatedChapterSize) ||
            progress.durChapterPos !in 0 until Int.MAX_VALUE) return false
        val path = prefix() ?: return false
        val id = key(path, progress)
        if (progress !in historyFor(id)) return false
        val previous = BookProgress(book).copy(durChapterIndex = ReadBook.durChapterIndex, durChapterPos = ReadBook.durChapterPos)
        val target = progress.copy(durChapterTime = System.currentTimeMillis(), deviceName = SyncOptions.deviceName)
        clearPrompt()
        ReadBook.applyCloudProgress(target)
        globalExecutor.execute {
            synchronized(this) {
                if (prefix() != path || !AppConfig.timedProgressSync) return@execute
                val points = ProgressPolicy.remember(historyFor(id), previous, target, limit = SyncOptions.historyLimit)
                prefs.edit().putString("history:$id", GSON.toJson(points)).remove("blocked:$id").apply()
                record(target, true, true)
            }
        }
        return true
    }

    /** Called on the serial reader save executor, before scheduling any network work. */
    @Synchronized
    fun record(p: BookProgress, immediate: Boolean, explicitJump: Boolean = false) {
        if (!AppConfig.timedProgressSync || p.durChapterTime <= 0 || p.durChapterIndex < 0 ||
            p.durChapterPos !in 0 until Int.MAX_VALUE) return
        val id = key(prefix() ?: return, p)
        val old = prefs.getString(id, null)?.let {
            runCatching { GSON.fromJson(it, BookProgress::class.java) }.getOrNull()
        }
        val restoredAt = prefs.getLong("restored:$id", 0L).takeIf { it > 0L }
        if (!ProgressPolicy.canQueue(p.durChapterTime, old?.durChapterTime, restoredAt)) return
        val edit = prefs.edit().putString(id, GSON.toJson(p.copy(deviceName = SyncOptions.deviceName)))
        if (explicitJump) edit.putInt("jump:$id", p.durChapterIndex)
        else if (old?.durChapterIndex != p.durChapterIndex) edit.remove("jump:$id")
        val saved = edit.commit()
        SyncDiagnostics.report(when {
            !saved -> "阅读进度队列写入失败"
            restoredAt != null || prefs.getBoolean("blocked:$id", false) -> "本机进度受保护，等待核对云端"
            else -> "待上传"
        })
        if (reading && active?.let { it.name == p.name && it.author == p.author } == true) markActive()
        if (immediate || wakeCheck.get() != null) flush()
    }

    fun flush() {
        if (AppConfig.timedProgressSync) wake.trySend(Unit)
    }

    fun retryNow() {
        if (!AppConfig.timedProgressSync) return
        retryRequested.set(true)
        retryAt = 0L
        flush()
    }

    private fun markActive() {
        lastActivity = SystemClock.elapsedRealtime()
        movement.trySend(Unit)
    }

    fun opened(book: Book, jumped: Boolean) {
        clearPrompt()
        // Compare the initial local position, not a later page turn, on first sync.
        opening = BookProgress(book).takeIf { it.durChapterIndex > 0 || it.durChapterPos > 0 }
        active = book
        if (jumped) {
            markActive()
            val progress = BookProgress(book).copy(durChapterTime = System.currentTimeMillis())
            globalExecutor.execute { record(progress, true, true) }
        } else prioritizeReader()
    }

    private fun prioritizeReader() {
        if (!AppConfig.timedProgressSync || !reading || active == null) return
        markActive()
        wakeCheck.set(Any())
        flush()
    }

    fun resume(reloading: Boolean) {
        if (reloading) active = null
        reading = true
        timer?.cancel()
        if (!AppConfig.timedProgressSync) return
        lastActivity = SystemClock.elapsedRealtime()
        if (!reloading) prioritizeReader()
        timer = scope.launch {
            var lastPoll = SystemClock.elapsedRealtime()
            while (AppConfig.timedProgressSync) {
                val wait = ProgressSchedule.remainingMillis(AppConfig.progressIntervalSeconds,
                    SyncOptions.adaptiveSync, lastPoll, lastActivity, SystemClock.elapsedRealtime())
                if (wait > 0L && withTimeoutOrNull(wait) { movement.receive() } != null) continue
                lastPoll = SystemClock.elapsedRealtime()
                if (lastPoll >= retryAt) flush()
            }
        }
    }

    fun pause() {
        reading = false
        wakeCheck.set(null)
        timer?.cancel()
        globalExecutor.execute { flush() }
    }

    fun start() {
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        runCatching {
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { retryNow() }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    // onAvailable can arrive before the default route / captive portal is ready.
                    if (Build.VERSION.SDK_INT >= 23 && retryAt > 0L &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) retryNow()
                }
            })
        }.onFailure { SyncDiagnostics.report("无法监听网络恢复，将按间隔重试") }
        appCtx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (reading && AppConfig.timedProgressSync) {
                    if (intent.action == Intent.ACTION_SCREEN_ON) {
                        prioritizeReader()
                        return
                    }
                    ReadBook.saveRead()
                    globalExecutor.execute { flush() }
                }
            }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) })
        scope.launch {
            var next = 0L
            var retry: Job? = null
            var backoff = 0L
            for (signal in wake) {
                if (wakeCheck.get() == null && !retryRequested.get()) {
                    delay((next - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                }
                if (!AppConfig.timedProgressSync) continue
                next = SystemClock.elapsedRealtime() + 3000
                val priority = wakeCheck.get()
                val force = retryRequested.getAndSet(false)
                if (force) backoff = 0L
                retry?.cancel()
                val ok = try {
                    drain(priority, force)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    failure(e)
                    false
                }
                wakeCheck.compareAndSet(priority, null)
                if (ok) {
                    retryAt = 0L
                    backoff = 0L
                } else {
                    backoff = ProgressSchedule.nextRetryMillis(backoff)
                    val wait = backoff
                    retryAt = SystemClock.elapsedRealtime() + wait
                    retry = launch { delay(wait); flush() }
                }
            }
        }
        flush()
    }

    private fun failure(e: Exception) {
        val reason = when (e) {
            is TimeoutCancellationException, is SocketTimeoutException -> "连接超时"
            is SSLException -> "安全连接失败，请检查证书"
            is IOException -> "网络异常，请检查连接"
            is JsonParseException -> "进度文件格式错误"
            is IllegalStateException -> e.message ?: "请检查 WebDAV 配置"
            else -> e.javaClass.simpleName
        }
        SyncDiagnostics.report("进度同步失败：$reason，将自动重试")
    }

    private suspend fun drain(priority: Any?, force: Boolean): Boolean {
        val path = prefix() ?: run {
            SyncDiagnostics.report("请先配置 WebDAV 账号")
            return true
        }
        val currentId = withContext(Dispatchers.Main) {
            active?.takeIf { reading && it === ReadBook.book }?.let { key(path, BookProgress(it)) }
        }
        val queue = linkedSetOf<String>()
        if (currentId != null) {
            waitingForReader.remove(currentId)
            queue.add(currentId)
        }
        var deferred = false
        prefs.all.forEach { (id, value) ->
            // Keep the visible position separate from the durable pending edit.
            if (id.startsWith(path) && id !in queue) {
                if (force) waitingForReader.remove(id)
                if (waitingForReader[id] == value) return@forEach
                queue.add(id)
            }
        }
        if (queue.isEmpty()) return true
        if (!NetworkUtils.isAvailable()) {
            SyncDiagnostics.report("离线，联网后自动重试")
            return false
        }
        val auth = withTimeout(20_000) { AppWebDav.ensureAuthorization() }
        var error: Exception? = null
        for ((index, id) in queue.withIndex()) {
            if (path != prefix() || !AppConfig.timedProgressSync || auth !== AppWebDav.authorization) return true
            try {
                // Lock one book at a time. Restore needn't wait through the whole offline queue.
                val done = withSyncLock {
                    withTimeout(20_000) { reconcile(path, id, id == currentId, auth) }
                }
                if (!done) deferred = true
                if (id == currentId) wakeCheck.compareAndSet(priority, null)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                error = e
            }
            if (priority !== wakeCheck.get() && wakeCheck.get() != null) return true
            if (index < queue.size - 1) delay(1000)
        }
        if (error != null) {
            failure(error)
            return false
        }
        synchronized(this) {
            when {
                prompt.get() != null -> SyncDiagnostics.report("进度冲突，请在阅读页确认")
                deferred -> SyncDiagnostics.report("有进度等待重新核对")
                prefs.all.any { (id, value) -> id.startsWith(path) && waitingForReader[id] != value } ->
                    SyncDiagnostics.report("待上传")
            }
        }
        return true
    }

    private suspend fun reconcile(path: String, id: String, current: Boolean, auth: Authorization): Boolean {
        if (path != prefix() || !AppConfig.timedProgressSync || auth !== AppWebDav.authorization) return false
        // Only IDs survive a suspension outside the lock. A queued position may have been
        // superseded by a restore, in which case a closed book must not be synced at all.
        val snapshot = prefs.getString(id, null)
        val pending = snapshot?.let {
            checkNotNull(GSON.fromJson(it, BookProgress::class.java)) { "本机待传进度无效" }
                .also { p -> check(id == key(path, p)) { "本机待传书籍不匹配" } }
        }
        val visible = if (current) withContext(Dispatchers.Main) {
            active?.takeIf { reading && it === ReadBook.book }?.let { BookProgress(it) }
                ?.takeIf { key(path, it) == id }
        } else null
        val book = visible ?: pending ?: return true
        val local = (pending ?: book).copy(deviceName = SyncOptions.deviceName)
        val seen = prefs.getLong("seen:$id", 0)
        val restored = prefs.contains("restored:$id")
        val dav = AppWebDav.progressClient(local.name, local.author, auth)
        if (path != prefix()) return false
        val version = dav.readVersion()
        val remote = version?.let { ProgressPolicy.decode(GSON, it.json, local) }
        if (!AppConfig.timedProgressSync || path != prefix() || AppWebDav.authorization !== auth ||
            snapshot != prefs.getString(id, null)) return false
        val same = remote != null && ProgressPolicy.samePage(local, remote)
        val firstLocalEdit = opening?.takeIf {
            it.name == book.name && it.author == book.author && it.durChapterIndex == book.durChapterIndex &&
                it.durChapterPos == book.durChapterPos
        }?.durChapterTime
        val baseline = ProgressPolicy.decide(pending?.durChapterTime, seen, remote?.durChapterTime, same, firstLocalEdit)
        val guarded = ProgressPolicy.guard(baseline, local, remote, seen,
            pending != null && prefs.getInt("jump:$id", -1) == local.durChapterIndex,
            prefs.getBoolean("blocked:$id", false), restored)
        val previous = prompt.get()?.takeIf { it.id == id }
        val choice = previous?.takeIf {
            it.snapshot == snapshot && it.item.remote == remote && ProgressPolicy.samePage(it.item.local, local)
        }?.choice
        val action = when (choice) {
            true -> Action.PUSH
            false -> Action.PULL
            null -> guarded
        }
        var uploaded = local
        when (action) {
            Action.CONFLICT -> {
                if (remote == null) error("云端文件已删除，请核对阅读位置")
                synchronized(this) {
                    if (snapshot != prefs.getString(id, null)) return false
                    if (!prefs.getBoolean("blocked:$id", false)) {
                        check(prefs.edit().putBoolean("blocked:$id", true).commit())
                    }
                }
                val shown = withContext(Dispatchers.Main) {
                    val b = active
                    if (!reading || b == null || b !== ReadBook.book || b.name != local.name ||
                        b.author != local.author || path != prefix() || !AppConfig.timedProgressSync ||
                        snapshot != prefs.getString(id, null)) return@withContext false
                    if (previous == null || previous.choice != null || previous.snapshot != snapshot ||
                        previous.item.remote != remote || !ProgressPolicy.samePage(previous.item.local, local)) {
                        val item = Conflict(local, remote)
                        prompt.set(Prompt(id, snapshot, item))
                        conflictEvents.value = item
                    }
                    true
                }
                if (!shown && snapshot != null) waitingForReader[id] = snapshot
                return false
            }
            Action.PUSH -> {
                if (choice == true) {
                    val time = System.currentTimeMillis()
                    check(time > maxOf(seen, requireNotNull(remote).durChapterTime)) { "请先校准设备时间" }
                    uploaded = local.copy(durChapterTime = time)
                }
                fun stillCurrent() = snapshot == prefs.getString(id, null) && path == prefix() &&
                    AppConfig.timedProgressSync && auth === AppWebDav.authorization
                if (!stillCurrent()) return false
                dav.writeVersion(GSON.toJson(uploaded), version) {
                    check(stillCurrent()) { "本机进度或同步配置已变化" }
                }
            }
            Action.PULL -> {
                val applied = withContext(Dispatchers.Main) {
                    val b = active ?: return@withContext false
                    if (!reading || b !== ReadBook.book || b.name != book.name || b.author != book.author ||
                        ReadBook.durChapterIndex != book.durChapterIndex || ReadBook.durChapterPos != book.durChapterPos ||
                        !AppConfig.timedProgressSync || path != prefix() || auth !== AppWebDav.authorization ||
                        prefs.getString(id, null) != snapshot
                    ) return@withContext false
                    val target = requireNotNull(remote)
                    check(target.durChapterIndex < minOf(ReadBook.chapterSize, ReadBook.simulatedChapterSize)) {
                        "进度超出当前可读目录，请刷新目录"
                    }
                    ReadBook.applyCloudProgress(target)
                    true
                }
                if (!applied) {
                    if (snapshot != null) waitingForReader[id] = snapshot
                    return false
                }
            }
            Action.KEEP -> Unit
        }
        if (path != prefix() || auth !== AppWebDav.authorization) return false
        val synced = if (action == Action.PUSH) uploaded else remote
        if (synced == null) {
            SyncDiagnostics.report("云端暂无进度，保留本机", local, success = true)
            return true
        }
        val stamp = synced.durChapterTime
        synchronized(this) {
            waitingForReader.remove(id)
            if (previous != null && prompt.compareAndSet(previous, null)) conflictEvents.postValue(null)
            if (!restored && stamp == seen && snapshot == null && action == Action.KEEP &&
                !prefs.getBoolean("blocked:$id", false) && prefs.contains("history:$id")) return@synchronized
            val edit = prefs.edit().putLong("seen:$id", stamp)
            val history = historyFor(id)
            val limit = SyncOptions.historyLimit
            val points = when (action) {
                Action.PUSH -> ProgressPolicy.remember(history, remote, uploaded, limit = limit)
                Action.PULL -> ProgressPolicy.remember(history, book, pending, remote, limit = limit)
                else -> ProgressPolicy.remember(history, remote, limit = limit)
            }
            edit.putString("history:$id", GSON.toJson(points))
            if (prefs.getString(id, null) == snapshot) {
                edit.remove(id).remove("jump:$id").remove("blocked:$id").remove("restored:$id")
            }
            check(edit.commit()) { "同步结果写入失败" }
        }
        val status = when (action) {
            Action.PUSH -> "已上传阅读进度"
            Action.PULL -> "已采用云端进度"
            else -> "本机与云端进度一致"
        }
        SyncDiagnostics.report(status, synced, success = true)
        return true
    }
}
