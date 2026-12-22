package io.legado.app.help

import org.junit.Assert.assertEquals
import org.junit.Test

class ProgressScheduleTest {
    @Test fun activeAndFixedReadersKeepTheirConfiguredInterval() {
        for (seconds in listOf(15, 30, 60, 120, 300)) {
            val expected = seconds * 1_000L
            assertEquals(expected, ProgressSchedule.remainingMillis(seconds, true, 10_000, 9_500, 10_000))
            assertEquals(expected, ProgressSchedule.remainingMillis(seconds, false, 9_000_000, 0, 9_000_000))
        }
    }

    @Test fun idlePollsLengthenGraduallyAndStopAtFifteenMinutes() {
        fun waitAt(tick: Long) = ProgressSchedule.remainingMillis(30, true, tick, 0L, tick)
        assertEquals(30_000L, waitAt(30_000))
        assertEquals(60_000L, waitAt(60_000))
        assertEquals(120_000L, waitAt(120_000))
        assertEquals(240_000L, waitAt(240_000))
        assertEquals(900_000L, ProgressSchedule.remainingMillis(300, true, 9_000_000, 0, 9_000_000))
    }

    @Test fun pageTurnsWakeAnIdlePollWithoutPostponingAnActiveOne() {
        assertEquals(0L, ProgressSchedule.remainingMillis(30, true, 240_000, 295_000, 295_000))
        assertEquals(1L, ProgressSchedule.remainingMillis(30, true, 240_000, 269_999, 269_999))
        assertEquals(0L, ProgressSchedule.remainingMillis(30, true, 240_000, 270_000, 270_000))
    }

    @Test fun failedRetriesBackOffAndResetAfterSuccess() {
        var previous = 0L
        val attempts = List(6) { ProgressSchedule.nextRetryMillis(previous).also { previous = it } }
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L), attempts)
        assertEquals(30_000L, ProgressSchedule.nextRetryMillis(0))
    }
}
