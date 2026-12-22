package io.legado.app.help

import com.google.gson.Gson
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.ProgressPolicy.Action.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressPolicyTest {
    private val gson = Gson()
    private val local = BookProgress("测试", "作者", 2, 18, 100, null)

    @Test fun wakingAndTurningOnePageCannotUndoUnseenCloudEdits() {
        val remote = local.copy(durChapterIndex = 3, durChapterTime = 99)
        assertEquals(CONFLICT, ProgressPolicy.guard(PUSH, local, remote, 80, false, false))
        assertEquals(CONFLICT, ProgressPolicy.guard(PUSH, local, remote.copy(durChapterIndex = 2,
            durChapterPos = 40), 80, false, false))
        assertEquals(PUSH, ProgressPolicy.guard(PUSH, local, remote, 99, false, false))
    }

    @Test fun unexpectedFiveChapterRollbackRequiresConfirmation() {
        val remote = local.copy(durChapterIndex = 7, durChapterTime = 99)
        assertEquals(CONFLICT, ProgressPolicy.guard(PUSH, local, remote, 99, false, false))
        assertEquals(PUSH, ProgressPolicy.guard(PUSH, local, remote, 99, true, false))
        assertEquals(PULL, ProgressPolicy.guard(PULL, local, remote, 99, false, false))
    }

    @Test fun deferredConflictSurvivesNextEditAndReopen() {
        val remote = local.copy(durChapterIndex = 7)
        assertEquals(CONFLICT, ProgressPolicy.guard(PUSH, local, remote, 99, true, true))
        assertEquals(CONFLICT, ProgressPolicy.guard(PULL, local, remote, 99, false, true))
        assertEquals(KEEP, ProgressPolicy.guard(KEEP, local, local, 100, false, true))
    }

    @Test fun restoreProtectsBothCopiesEvenAfterTurningPagesOrJumping() {
        for (time in listOf(80L, 100L, 150L)) {
            val cloud = local.copy(durChapterIndex = 1, durChapterTime = time)
            for (pending in listOf(null, 120L)) {
                val baseline = ProgressPolicy.decide(pending, 0, time, false)
                for (explicit in listOf(false, true)) {
                    assertEquals(CONFLICT, ProgressPolicy.guard(baseline, local, cloud, 0,
                        explicit, blocked = false, restored = true))
                }
            }
        }
    }

    @Test fun restoreNeverCreatesAnUploadUnlessTheReaderMoves() {
        val idle = ProgressPolicy.decide(null, 0, null, false)
        assertEquals(KEEP, ProgressPolicy.guard(idle, local, null, 0, false, false, restored = true))
        val moved = ProgressPolicy.decide(120, 0, null, false)
        assertEquals(PUSH, ProgressPolicy.guard(moved, local, null, 0, false, false, restored = true))
        val same = local.copy(durChapterTime = 75, deviceName = "另一台设备")
        assertEquals(KEEP, ProgressPolicy.guard(KEEP, local, same, 0, false, false, restored = true))
    }

    @Test fun staleSavesCannotResurrectTheDiscardedQueue() {
        assertFalse(ProgressPolicy.canQueue(99, null, 100))
        assertFalse(ProgressPolicy.canQueue(100, null, 100))
        assertTrue(ProgressPolicy.canQueue(101, null, 100))
        assertFalse(ProgressPolicy.canQueue(101, 102, 100))
        assertTrue(ProgressPolicy.canQueue(101, 101, null))
    }

    @Test fun historyKeepsTenDistinctPositionsNewestFirst() {
        var h = emptyList<BookProgress>()
        for (i in 0..14) h = ProgressPolicy.remember(h, local.copy(durChapterIndex = i))
        assertEquals((14 downTo 5).toList(), h.map { it.durChapterIndex })
        val back = h.last().copy(durChapterTime = 150)
        val after = ProgressPolicy.remember(h, back, null, local.copy(durChapterPos = Int.MAX_VALUE))
        assertEquals(10, after.size)
        assertEquals(back, after.first())
        assertEquals(h.first(), after[1])
    }

    @Test fun historyHonorsExpandedLimitsAndRetainsLatestDevicePerPage() {
        for (limit in listOf(20, 50)) {
            val pages = (1..60).map { local.copy(durChapterIndex = it) }
            val history = ProgressPolicy.remember(emptyList(), *pages.toTypedArray(), limit = limit)
            assertEquals(pages.takeLast(limit).reversed(), history)
            val revised = history.last().copy(deviceName = "平板")
            val updated = ProgressPolicy.remember(history, revised, limit = limit)
            assertEquals(listOf(revised) + history.dropLast(1), updated)
            assertEquals(revised, ProgressPolicy.decode(gson, gson.toJson(revised), local))
            assertEquals(updated.take(10), ProgressPolicy.remember(updated))
        }
    }

    @Test fun originalFormatAllowsZeroPositionAndMissingTitle() {
        val first = local.copy(durChapterIndex = 0, durChapterPos = 0)
        assertEquals(first, ProgressPolicy.decode(gson, gson.toJson(first), local))
    }

    @Test fun partialFileCannotResetToFirstPage() {
        for (field in listOf("durChapterIndex", "durChapterPos", "durChapterTime")) {
            val obj = gson.toJsonTree(local).asJsonObject
            obj.remove(field)
            assertTrue(runCatching { ProgressPolicy.decode(gson, obj.toString(), local) }.isFailure)
            obj.add(field, null)
            assertTrue(runCatching { ProgressPolicy.decode(gson, obj.toString(), local) }.isFailure)
        }
    }

    @Test fun badNumericFieldsCannotCoerceToZeroOrWrapAround() {
        for (key in listOf("durChapterIndex", "durChapterPos", "durChapterTime")) {
            for (bad in listOf("false", "1.5", "1e15", "9223372036854775808", "\"invalid\"")) {
                val obj = gson.toJsonTree(local).asJsonObject
                obj.add(key, com.google.gson.JsonParser.parseString(bad))
                assertTrue(runCatching { ProgressPolicy.decode(gson, obj.toString(), local) }.isFailure)
            }
        }
        val legacy = gson.toJsonTree(local).asJsonObject.apply { addProperty("durChapterPos", "18") }
        assertEquals(local, ProgressPolicy.decode(gson, legacy.toString(), local))
        val huge = local.copy(durChapterIndex = Int.MAX_VALUE)
        assertTrue(runCatching { ProgressPolicy.decode(gson, gson.toJson(huge), local) }.isFailure)
    }

    @Test fun rejectWrongBookAndTransientPageMarkers() {
        for (bad in listOf(local.copy(author = "其他"), local.copy(name = "其他"),
            local.copy(durChapterIndex = -1), local.copy(durChapterPos = Int.MAX_VALUE))) {
            assertTrue(runCatching { ProgressPolicy.decode(gson, gson.toJson(bad), local) }.isFailure)
        }
    }

    @Test fun idleReaderNeverCreatesOrUploads() {
        assertEquals(KEEP, ProgressPolicy.decide(null, 0, null, false))
        assertEquals(KEEP, ProgressPolicy.decide(null, 10, 10, true))
    }

    @Test fun changedPositionCreatesFile() {
        assertEquals(PUSH, ProgressPolicy.decide(11, 0, null, false))
    }

    @Test fun firstSyncDoesNotSilentlyReplaceNewerExistingReading() {
        assertEquals(CONFLICT, ProgressPolicy.decide(null, 0, 11, false, 12))
        assertEquals(PULL, ProgressPolicy.decide(null, 0, 13, false, 12))
        assertEquals(PULL, ProgressPolicy.decide(null, 10, 11, false, 12))
        assertEquals(PUSH, ProgressPolicy.decide(13, 0, 11, false, 12))
    }

    @Test fun offlineEditCannotOverwriteNewerRemote() {
        assertEquals(PULL, ProgressPolicy.decide(11, 10, 12, false))
    }

    @Test fun laterEditWinsEvenForRereading() {
        assertEquals(PUSH, ProgressPolicy.decide(12, 10, 11, false))
        assertEquals(PULL, ProgressPolicy.decide(null, 10, 12, false))
    }

    @Test fun retryAfterLostResponseIsIdempotent() {
        assertEquals(KEEP, ProgressPolicy.decide(12, 10, 12, true))
    }

    @Test fun returningToSamePageBeforeTimerDoesNotUpload() {
        assertEquals(KEEP, ProgressPolicy.decide(15, 10, 10, true))
    }

    @Test fun staleQueueCannotRecreateDeletedCloudFile() {
        assertEquals(CONFLICT, ProgressPolicy.decide(10, 12, null, false))
    }

    @Test fun ambiguousEditsAndStaleServerAreNotOverwritten() {
        assertEquals(CONFLICT, ProgressPolicy.decide(12, 10, 12, false))
        assertEquals(CONFLICT, ProgressPolicy.decide(null, 12, 11, false))
    }
}
