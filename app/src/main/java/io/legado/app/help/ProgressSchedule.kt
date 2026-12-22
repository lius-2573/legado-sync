package io.legado.app.help

/** Poll against elapsed time. Page turns shorten an idle wait, but never postpone a due poll. */
internal object ProgressSchedule {
    fun remainingMillis(
        seconds: Int, adaptive: Boolean, lastPoll: Long, lastActivity: Long, now: Long
    ): Long {
        val base = seconds * 1_000L
        val step = maxOf(60_000L, base * 2)
        val idle = lastPoll - lastActivity
        val interval = when {
            !adaptive || idle < step -> base
            idle < step * 2 -> base * 2
            idle < step * 4 -> base * 4
            else -> base * 8
        }
        return (interval.coerceAtMost(900_000L) - (now - lastPoll)).coerceAtLeast(0L)
    }

    fun nextRetryMillis(previous: Long): Long = if (previous == 0L) 30_000L
        else (previous * 2).coerceAtMost(300_000L)
}
