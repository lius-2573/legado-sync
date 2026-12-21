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
    fun remember(history: List<BookProgress>, vararg points: BookProgress?): List<BookProgress> {
        val result = history.toMutableList()
        for (p in points) {
            if (p == null || p.durChapterIndex < 0 || p.durChapterPos !in 0 until Int.MAX_VALUE) continue
            result.removeAll { samePage(it, p) }
            result.add(0, p)
        }
        return result.take(10)
    }

    /** A wake-up edit is not evidence that the reader wanted to undo unseen cloud progress. */
    fun guard(
        action: Action, local: BookProgress, remote: BookProgress?, seen: Long,
        explicit: Boolean, blocked: Boolean
    ): Action {
        if (blocked && (remote == null || !samePage(local, remote))) return Action.CONFLICT
        if (action != Action.PUSH || remote == null || explicit) return action
        val behind = local.durChapterIndex < remote.durChapterIndex ||
            (local.durChapterIndex == remote.durChapterIndex && local.durChapterPos < remote.durChapterPos)
        return if (behind && (remote.durChapterTime > seen ||
                remote.durChapterIndex - local.durChapterIndex >= 5)) Action.CONFLICT else action
    }

    fun decode(gson: Gson, json: String, local: BookProgress): BookProgress {
        // Gson silently defaults absent primitive fields to zero (the start of the book).
        val obj = gson.fromJson(json, JsonObject::class.java)
        check(obj != null && obj.has("durChapterIndex") && obj.has("durChapterPos") &&
            !obj["durChapterIndex"].isJsonNull && !obj["durChapterPos"].isJsonNull) { "云端进度不完整" }
        val p = gson.fromJson(obj, BookProgress::class.java)
        check(p.name == local.name && p.author == local.author && p.durChapterIndex >= 0 &&
            p.durChapterPos in 0 until Int.MAX_VALUE && p.durChapterTime > 0) { "云端进度无效" }
        return p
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
