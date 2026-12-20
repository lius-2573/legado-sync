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

    // Don't replay an offline edit into another account or directory.
    private fun prefix(): String? {
        val account = appCtx.getPrefString(PreferKey.webDavAccount)
        if (account.isNullOrBlank()) return null
        return GSON.toJson(listOf(appCtx.getPrefString(PreferKey.webDavUrl), AppConfig.webDavDir, account)) + ":"
    }

    private fun key(path: String, p: BookProgress) = path + GSON.toJson(listOf(p.name, p.author))

    /** Called on the serial reader save executor, before scheduling any network work. */
    @Synchronized
    fun record(p: BookProgress, immediate: Boolean) {
        if (!AppConfig.timedProgressSync || p.durChapterTime <= 0 || p.durChapterIndex < 0 ||
            p.durChapterPos !in 0 until Int.MAX_VALUE) return
        val id = key(prefix() ?: return, p)
        val old = prefs.getString(id, null)?.let { GSON.fromJson(it, BookProgress::class.java) }
        if (old != null && old.durChapterTime > p.durChapterTime) return
        val edit = prefs.edit().putString(id, GSON.toJson(p)).putString("status", "待上传")
        if (!edit.commit()) AppLog.put("阅读进度队列写入失败")
        if (immediate) flush()
    }

    fun flush() {
        if (AppConfig.timedProgressSync) wake.trySend(Unit)
    }

    fun opened(book: Book, jumped: Boolean) {
        // saveRead updates the shelf timestamp even when the user has not moved.
        opening = BookProgress(book).takeIf { it.durChapterIndex > 0 || it.durChapterPos > 0 }
        active = book
        if (jumped) {
            val progress = BookProgress(book).copy(durChapterTime = System.currentTimeMillis())
            globalExecutor.execute { record(progress, true) }
        } else flush()
    }

    fun resume(reloading: Boolean) {
        if (reloading) active = null
        reading = true
        timer?.cancel()
        if (!AppConfig.timedProgressSync) return
        if (!reloading) flush()
        timer = scope.launch {
            while (AppConfig.timedProgressSync) {
                delay(AppConfig.progressIntervalSeconds * 1000L)
                if (SystemClock.elapsedRealtime() >= retryAt) flush()
            }
        }
    }

    fun pause() {
        reading = false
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
                    ReadBook.saveRead()
                    globalExecutor.execute { flush() }
                }
            }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF))
        scope.launch {
            var next = 0L
            var retry: Job? = null
            var backoff = 30L
            for (signal in wake) {
                delay((next - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                if (!AppConfig.timedProgressSync) continue
                next = SystemClock.elapsedRealtime() + 3000
                val ok = runCatching { drain() }.getOrElse { failure(it); false }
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

    private suspend fun drain(): Boolean {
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
            } catch (e: Exception) {
                failure(e)
                failed = true
            }
            if (queue.size > 1) delay(1000)
        }
        if (!failed) synchronized(this) {
            val status = when {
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
        val action = ProgressPolicy.decide(pending?.durChapterTime, seen, remote?.durChapterTime, same, firstLocalEdit)
        when (action) {
            Action.CONFLICT -> error("进度版本冲突，请核对设备时间和阅读位置")
            Action.PUSH -> dav.writeVersion(requireNotNull(snapshot), version)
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
        val stamp = if (action == Action.PUSH) local.durChapterTime else remote?.durChapterTime ?: return true
        synchronized(this) {
            waitingForReader.remove(id)
            if (stamp == seen && snapshot == null) return true
            val edit = prefs.edit().putLong("seen:$id", stamp)
            if (snapshot != null && prefs.getString(id, null) == snapshot) edit.remove(id)
            check(edit.commit()) { "同步结果写入失败" }
        }
        return true
    }
}
