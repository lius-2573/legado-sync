package io.legado.app.ui.main

import io.legado.app.data.entities.BookProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShelfSyncPolicyTest {
    private val remote = BookProgress("Title", "Author", 1, 0, 100L, null, "Tablet")

    @Test fun timedSyncDoesNotScanTheShelfUnlessHandoffIsEnabled() {
        assertFalse(ShelfSyncPolicy.scanOnStartup(true, timed = true, handoff = false))
        assertTrue(ShelfSyncPolicy.scanOnStartup(true, timed = true, handoff = true))
        assertTrue(ShelfSyncPolicy.scanOnStartup(true, timed = false, handoff = false))
        assertFalse(ShelfSyncPolicy.scanOnStartup(false, timed = false, handoff = true))
    }

    @Test fun onlyTheSameRemoteVersionIsSilencedAndFailureCanClearIt() {
        val identity = "61001:backup.zip"
        assertFalse(ShelfSyncPolicy.shouldPrompt(61_000, 1_000, identity, null))
        assertFalse(ShelfSyncPolicy.shouldPrompt(61_001, 1_000, identity, identity))
        assertTrue(ShelfSyncPolicy.shouldPrompt(61_001, 1_000, identity, null))
        assertTrue(ShelfSyncPolicy.shouldPrompt(61_002, 1_000, "61002:backup.zip", identity))
        assertTrue(ShelfSyncPolicy.shouldPrompt(61_001, 1_000, "61001:backup2.zip", identity))
    }

    @Test fun handoffUsesTheNewestEligibleBookNotTheMostAdvancedChapter() {
        val records = listOf(
            remote.copy(durChapterTime = 90, durChapterIndex = 20), remote,
            remote.copy(durChapterTime = 101, deviceName = " phone "),
            remote.copy(durChapterTime = 102, deviceName = null),
            remote.copy(durChapterTime = 103, deviceName = " "),
            remote.copy(durChapterTime = 104, name = "Deleted"),
            remote.copy(durChapterTime = 105, durChapterIndex = -1),
            remote.copy(durChapterTime = 106, durChapterPos = Int.MAX_VALUE),
            remote.copy(durChapterTime = 107, deviceName = "\u202E\n"),
            remote.copy(durChapterTime = Long.MAX_VALUE)
        )
        assertEquals(remote, ShelfSyncPolicy.latestHandoff(records, "Phone", 0, 120) {
            it.name == "Title"
        })
        assertNull(ShelfSyncPolicy.latestHandoff(records, "Phone", 100, 120) { it.name == "Title" })
        assertNull(ShelfSyncPolicy.latestHandoff(records, "", 0, 120) { true })
    }
}
