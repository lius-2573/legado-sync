package io.legado.app.ui.main

import io.legado.app.data.entities.BookProgress
import io.legado.app.help.SyncLogPolicy

internal object ShelfSyncPolicy {
    fun scanOnStartup(enabled: Boolean, timed: Boolean, handoff: Boolean): Boolean =
        enabled && (!timed || handoff)

    fun shouldPrompt(modified: Long, localBackup: Long, identity: String, shown: String?): Boolean =
        modified > localBackup && modified - localBackup > 60_000L && identity != shown

    /** Only offer an unseen edit from a known other device, never guess from the file mtime. */
    fun latestHandoff(
        candidates: List<BookProgress>, device: String, lastOffered: Long, now: Long,
        matchesShelf: (BookProgress) -> Boolean
    ): BookProgress? = candidates.asSequence().filter { p ->
        val source = SyncLogPolicy.label(p.deviceName)
        device.isNotBlank() && source.isNotEmpty() && !source.equals(device.trim(), ignoreCase = true) &&
            p.durChapterTime > lastOffered && p.durChapterTime in 1..(now + 300_000L) &&
            p.durChapterIndex in 0 until Int.MAX_VALUE && p.durChapterPos in 0 until Int.MAX_VALUE
    }.sortedByDescending { it.durChapterTime }.firstOrNull(matchesShelf)
}
