package io.legado.app.help

import com.google.gson.Gson
import io.legado.app.data.entities.BookProgress
import io.legado.app.help.ProgressPolicy.Action.*
import org.junit.Assert.assertEquals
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
