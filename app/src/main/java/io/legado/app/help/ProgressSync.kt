package io.legado.app.help

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.ProgressPolicy.Action
import io.legado.app.help.config.AppConfig
import io.legado.app.model.ReadBook
import io.legado.app.utils.GSON
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.getPrefString
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import splitties.init.appCtx
import java.util.concurrent.atomic.AtomicReference

/** One app-wide writer. Reader lifecycle controls polling, not the lifetime of queued writes. */
object ProgressSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    // Accessed only by the drain coroutine. Don't re-fetch a closed book on every reader tick.
    private val waitingForReader = mutableMapOf<String, String>()
    private val prefs by lazy { appCtx.getSharedPreferences("progress_sync", Context.MODE_PRIVATE) }
    private var timer: Job? = null
    @Volatile private var retryAt = 0L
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

    private fun historyFor(id: String): List<BookProgress> = runCatching {
        val json = prefs.getString("history:$id", null) ?: return emptyList()
        GSON.fromJson(json, Array<BookProgress>::class.java).toList().take(10)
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
            progress.durChapterIndex !in 0 until ReadBook.chapterSize || progress.durChapterPos !in 0 until Int.MAX_VALUE) return false
        val path = prefix() ?: return false
        val id = key(path, progress)
        if (progress !in historyFor(id)) return false
        val previous = BookProgress(book).copy(durChapterIndex = ReadBook.durChapterIndex, durChapterPos = ReadBook.durChapterPos)
        val target = progress.copy(durChapterTime = System.currentTimeMillis())
        clearPrompt()
        ReadBook.applyCloudProgress(target)
        globalExecutor.execute {
            synchronized(this) {
                if (prefix() != path || !AppConfig.timedProgressSync) return@execute
                val points = ProgressPolicy.remember(historyFor(id), previous, target)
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
        val old = prefs.getString(id, null)?.let { GSON.fromJson(it, BookProgress::class.java) }
        if (old != null && old.durChapterTime > p.durChapterTime) return
        val edit = prefs.edit().putString(id, GSON.toJson(p)).putString("status", "待上传")
        if (explicitJump) edit.putInt("jump:$id", p.durChapterIndex)
        else if (old?.durChapterIndex != p.durChapterIndex) edit.remove("jump:$id")
        if (!edit.commit()) AppLog.put("阅读进度队列写入失败")
        if (immediate || wakeCheck.get() != null) flush()
    }

    fun flush() {
        if (AppConfig.timedProgressSync) wake.trySend(Unit)
    }

    fun opened(book: Book, jumped: Boolean) {
        clearPrompt()
        // saveRead updates the shelf timestamp even when the user has not moved.
        opening = BookProgress(book).takeIf { it.durChapterIndex > 0 || it.durChapterPos > 0 }
        active = book
        if (jumped) {
            val progress = BookProgress(book).copy(durChapterTime = System.currentTimeMillis())
            globalExecutor.execute { record(progress, true, true) }
        } else prioritizeReader()
    }

    private fun prioritizeReader() {
        if (!AppConfig.timedProgressSync || !reading || active == null) return
        wakeCheck.set(Any())
        flush()
    }

    fun resume(reloading: Boolean) {
        if (reloading) active = null
        reading = true
        timer?.cancel()
        if (!AppConfig.timedProgressSync) return
        if (!reloading) prioritizeReader()
        timer = scope.launch {
            while (AppConfig.timedProgressSync) {
                delay(AppConfig.progressIntervalSeconds * 1000L)
                if (SystemClock.elapsedRealtime() >= retryAt) flush()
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
                override fun onAvailable(network: Network) { flush() }
            })
        }.onFailure { AppLog.put("无法监听网络恢复", it) }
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
            var backoff = 30L
            for (signal in wake) {
                if (wakeCheck.get() == null) delay((next - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                if (!AppConfig.timedProgressSync) continue
                next = SystemClock.elapsedRealtime() + 3000
                val priority = wakeCheck.get()
                val ok = runCatching { drain(priority) }.getOrElse { failure(it); false }
                wakeCheck.compareAndSet(priority, null)
                retry?.cancel()
                if (ok) {
                    retryAt = 0L
                    backoff = 30L
                } else {
                    val wait = backoff
                    retryAt = SystemClock.elapsedRealtime() + wait * 1000
                    retry = launch { delay(wait * 1000); flush() }
                    backoff = (backoff * 2).coerceAtMost(300L)
                }
            }
        }
        flush()
    }

    private fun failure(e: Throwable) {
        val reason = if (e is IllegalStateException) e.message else e.javaClass.simpleName
        val message = "进度同步失败：$reason"
        prefs.edit().putString("status", message).apply()
        AppLog.put(message)
    }

    private suspend fun drain(priority: Any?): Boolean {
        val path = prefix() ?: run {
            prefs.edit().putString("status", "请先配置 WebDAV 账号").apply()
            return true
        }
        val current = withContext(Dispatchers.Main) {
            active?.takeIf { reading && it === ReadBook.book }?.let { BookProgress(it) }
        }
        val queue = linkedMapOf<String, BookProgress>()
        if (current != null) {
            val id = key(path, current)
            waitingForReader.remove(id)
            queue[id] = current
        }
        var deferred = false
        prefs.all.forEach { (id, value) ->
            // Keep the visible position separate from the durable pending edit.
            if (id.startsWith(path) && id !in queue) {
                if (waitingForReader[id] == value) {
                    deferred = true
                    return@forEach
                }
                queue[id] = GSON.fromJson(value as String, BookProgress::class.java)
            }
        }
        if (queue.isEmpty()) return true
        if (!NetworkUtils.isAvailable()) {
            prefs.edit().putString("status", "离线，等待联网").apply()
            return false
        }
        var failed = false
        var completed = false
        for ((id, p) in queue) {
            if (path != prefix() || !AppConfig.timedProgressSync) return true
            try {
                if (withTimeout(20000) { reconcile(path, id, p) }) completed = true else deferred = true
                if (p === current) wakeCheck.compareAndSet(priority, null)
            } catch (e: Exception) {
                failure(e)
                failed = true
            }
            if (priority !== wakeCheck.get() && wakeCheck.get() != null) return true
            if (queue.size > 1) delay(1000)
        }
        if (!failed) synchronized(this) {
            val status = when {
                prompt.get() != null -> "进度冲突，请在阅读页确认"
                deferred -> "有进度等待重新核对"
                prefs.all.keys.any { it.startsWith(path) } -> "待上传"
                else -> "已同步"
            }
            val edit = prefs.edit().putString("status", status)
            if (completed) edit.putLong("lastSuccess", System.currentTimeMillis())
            edit.apply()
        }
        return !failed
    }

    private suspend fun reconcile(path: String, id: String, book: BookProgress): Boolean {
        val snapshot = prefs.getString(id, null)
        val pending = snapshot?.let { GSON.fromJson(it, BookProgress::class.java) }
        val local = pending ?: book
        val seen = prefs.getLong("seen:$id", 0)
        val auth = AppWebDav.authorization ?: error("请检查 WebDAV 配置")
        val dav = AppWebDav.progressClient(local.name, local.author, auth)
        if (path != prefix()) return false
        val version = dav.readVersion()
        val remote = version?.let { ProgressPolicy.decode(GSON, it.json, local) }
        if (!AppConfig.timedProgressSync || path != prefix() || AppWebDav.authorization !== auth ||
            snapshot != prefs.getString(id, null)) return false
        val same = remote?.durChapterIndex == local.durChapterIndex && remote?.durChapterPos == local.durChapterPos
        val firstLocalEdit = opening?.takeIf {
            it.name == book.name && it.author == book.author && it.durChapterIndex == book.durChapterIndex &&
                it.durChapterPos == book.durChapterPos
        }?.durChapterTime
        val baseline = ProgressPolicy.decide(pending?.durChapterTime, seen, remote?.durChapterTime, same, firstLocalEdit)
        val guarded = ProgressPolicy.guard(baseline, local, remote, seen,
            pending != null && prefs.getInt("jump:$id", -1) == local.durChapterIndex,
            prefs.getBoolean("blocked:$id", false))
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
                val visible = withContext(Dispatchers.Main) {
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
                if (!visible && snapshot != null) waitingForReader[id] = snapshot
                return false
            }
            Action.PUSH -> {
                if (choice == true) {
                    val time = System.currentTimeMillis()
                    check(time > maxOf(seen, requireNotNull(remote).durChapterTime)) { "请先校准设备时间" }
                    uploaded = local.copy(durChapterTime = time)
                }
                if (snapshot != prefs.getString(id, null) || path != prefix() || !AppConfig.timedProgressSync) return false
                dav.writeVersion(GSON.toJson(uploaded), version)
            }
            Action.PULL -> {
                val applied = withContext(Dispatchers.Main) {
                    val b = active ?: return@withContext false
                    if (!reading || b !== ReadBook.book || b.name != book.name || b.author != book.author ||
                        ReadBook.durChapterIndex != book.durChapterIndex || ReadBook.durChapterPos != book.durChapterPos ||
                        !AppConfig.timedProgressSync || path != prefix() || prefs.getString(id, null) != snapshot
                    ) return@withContext false
                    val target = requireNotNull(remote)
                    check(target.durChapterIndex < ReadBook.chapterSize) { "请刷新本地目录" }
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
        val stamp = if (action == Action.PUSH) uploaded.durChapterTime else remote?.durChapterTime ?: return true
        synchronized(this) {
            waitingForReader.remove(id)
            if (previous != null && prompt.compareAndSet(previous, null)) conflictEvents.postValue(null)
            if (stamp == seen && snapshot == null && action == Action.KEEP && !prefs.getBoolean("blocked:$id", false)
                && prefs.contains("history:$id")) return true
            val edit = prefs.edit().putLong("seen:$id", stamp)
            val history = historyFor(id)
            val points = when (action) {
                Action.PUSH -> ProgressPolicy.remember(history, remote, uploaded)
                Action.PULL -> ProgressPolicy.remember(history, book, pending, remote)
                else -> ProgressPolicy.remember(history, remote)
            }
            edit.putString("history:$id", GSON.toJson(points))
            if (prefs.getString(id, null) == snapshot) {
                edit.remove(id).remove("jump:$id").remove("blocked:$id")
            }
            check(edit.commit()) { "同步结果写入失败" }
        }
        return true
    }
}
