package io.legado.app.help

import com.google.gson.Gson
import com.google.gson.JsonObject
import io.legado.app.data.entities.BookProgress

/** Order edits, not chapters: a later edit may intentionally point backwards. */
internal object ProgressPolicy {
    enum class Action { PUSH, PULL, KEEP, CONFLICT }

    fun samePage(a: BookProgress, b: BookProgress) = a.durChapterIndex == b.durChapterIndex &&
        a.durChapterPos == b.durChapterPos && a.name == b.name && a.author == b.author

    /** Newest first; repeated idle checks must not evict other positions. */
    fun remember(
        history: List<BookProgress>, vararg points: BookProgress?, limit: Int = 10
    ): List<BookProgress> {
        val result = history.toMutableList()
        for (p in points) {
            if (p == null || p.durChapterIndex < 0 || p.durChapterPos !in 0 until Int.MAX_VALUE) continue
            result.removeAll { samePage(it, p) }
            result.add(0, p)
        }
        return result.take(limit)
    }

    /** Saves capture wall time before entering the reader executor, not when record() runs. */
    fun canQueue(time: Long, queued: Long?, restoredAt: Long?): Boolean =
        time > 0 && (queued == null || time >= queued) && (restoredAt == null || time > restoredAt)

    /** A wake-up edit is not evidence that the reader wanted to undo unseen cloud progress. */
    fun guard(
        action: Action, local: BookProgress, remote: BookProgress?, seen: Long,
        explicit: Boolean, blocked: Boolean, restored: Boolean = false
    ): Action {
        // Neither a later page turn nor an explicit jump consents to replacing the other copy.
        if (restored && remote != null && !samePage(local, remote)) return Action.CONFLICT
        if (blocked && (remote == null || !samePage(local, remote))) return Action.CONFLICT
        if (action != Action.PUSH || remote == null || explicit) return action
        val behind = local.durChapterIndex < remote.durChapterIndex ||
            (local.durChapterIndex == remote.durChapterIndex && local.durChapterPos < remote.durChapterPos)
        return if (behind && (remote.durChapterTime > seen ||
                remote.durChapterIndex - local.durChapterIndex >= 5)) Action.CONFLICT else action
    }

    fun decode(gson: Gson, json: String, local: BookProgress): BookProgress {
        // Don't let the app's permissive numeric adapters coerce bad fields to the first page.
        val obj = checkNotNull(gson.fromJson(json, JsonObject::class.java)) { "云端进度不完整" }
        fun text(key: String) = obj[key]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        fun number(key: String) = obj[key]?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
        val index = number("durChapterIndex")
        val pos = number("durChapterPos")
        val time = number("durChapterTime")
        check(text("name") == local.name && text("author") == local.author &&
            index != null && index in 0L until Int.MAX_VALUE.toLong() &&
            pos != null && pos in 0L until Int.MAX_VALUE.toLong() && time != null && time > 0) { "云端进度无效" }
        return BookProgress(local.name, local.author, index.toInt(), pos.toInt(), time,
            text("durChapterTitle"), text("deviceName"))
    }

    fun decide(
        pending: Long?, seen: Long, remote: Long?, samePosition: Boolean, firstLocalEdit: Long? = null
    ): Action {
        if (remote == null) return when {
            pending == null -> Action.KEEP
            pending > seen -> Action.PUSH
            else -> Action.CONFLICT
        }
        if (remote < seen) return Action.CONFLICT
        if (samePosition) return Action.KEEP
        if (pending == null && seen == 0L && firstLocalEdit != null && firstLocalEdit >= remote) {
            return Action.CONFLICT
        }
        if (pending != null) {
            if (pending > remote) return Action.PUSH
            if (pending == remote) return Action.CONFLICT
        }
        return Action.PULL
    }
}
