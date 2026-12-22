package io.legado.app.help

import io.legado.app.data.entities.BookProgress
import io.legado.app.help.ProgressPolicy.Action

/** Ordinary sync has no persisted `seen` watermark. An unexplained rewind needs user input. */
internal object OrdinaryProgressPolicy {
    fun valid(p: BookProgress, chapterCount: Int = 0): Boolean =
        p.name.isNotBlank() && p.durChapterTime > 0 && p.durChapterIndex in 0 until Int.MAX_VALUE &&
            p.durChapterPos in 0 until Int.MAX_VALUE && (chapterCount == 0 || p.durChapterIndex < chapterCount)

    fun decide(local: BookProgress, remote: BookProgress?, explicitJump: Boolean = false): Action {
        if (remote != null && (!valid(remote) || local.name != remote.name || local.author != remote.author)) {
            return Action.CONFLICT
        }
        val action = ProgressPolicy.decide(
            local.durChapterTime.takeIf { it > 0L }, 0L, remote?.durChapterTime,
            remote != null && ProgressPolicy.samePage(local, remote)
        )
        if (action == Action.PULL && remote != null &&
            (remote.durChapterIndex < local.durChapterIndex ||
                remote.durChapterIndex == local.durChapterIndex && remote.durChapterPos < local.durChapterPos)
        ) return Action.CONFLICT
        return ProgressPolicy.guard(action, local, remote, 0L, explicitJump, false)
    }
}
