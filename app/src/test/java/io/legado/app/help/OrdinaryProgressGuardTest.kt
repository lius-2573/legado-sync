package io.legado.app.help

import io.legado.app.data.entities.BookProgress
import io.legado.app.help.ProgressPolicy.Action.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrdinaryProgressGuardTest {
    private val local = BookProgress("书", "作者", 2, 15, 100, null)

    @Test fun uploadCannotReplaceNewerOrAmbiguousCloudEdits() {
        val ahead = local.copy(durChapterIndex = 3)
        assertEquals(PULL, OrdinaryProgressPolicy.decide(local, ahead.copy(durChapterTime = 101), true))
        assertEquals(CONFLICT, OrdinaryProgressPolicy.decide(local, ahead, true))
        assertEquals(CONFLICT, OrdinaryProgressPolicy.decide(local, ahead.copy(durChapterTime = 99)))
        assertEquals(PUSH, OrdinaryProgressPolicy.decide(local, ahead.copy(durChapterTime = 99), true))
        assertEquals(PUSH, OrdinaryProgressPolicy.decide(local, null))
        assertEquals(KEEP, OrdinaryProgressPolicy.decide(local, local.copy(durChapterTime = 101)))
    }

    @Test fun rollbackNeedsConfirmationAndForwardPullRequiresNewerTime() {
        val behind = local.copy(durChapterPos = 14)
        assertEquals(CONFLICT, OrdinaryProgressPolicy.decide(local, behind.copy(durChapterTime = 101)))
        assertEquals(PUSH, OrdinaryProgressPolicy.decide(local, behind.copy(durChapterTime = 99)))
        assertEquals(PULL, OrdinaryProgressPolicy.decide(local, local.copy(durChapterPos = 16, durChapterTime = 101)))
        assertEquals(CONFLICT, OrdinaryProgressPolicy.decide(local, local.copy(durChapterPos = 16)))
    }

    @Test fun identityAndBoundsAreCheckedEvenForExplicitJumps() {
        for (bad in listOf(local.copy(name = "另一书"), local.copy(author = "另一人"),
            local.copy(durChapterTime = 0), local.copy(durChapterIndex = -1),
            local.copy(durChapterPos = Int.MAX_VALUE), local.copy(durChapterIndex = Int.MAX_VALUE))) {
            assertEquals(CONFLICT, OrdinaryProgressPolicy.decide(local, bad, true))
        }
        assertFalse(OrdinaryProgressPolicy.valid(local, 2))
        assertTrue(OrdinaryProgressPolicy.valid(local, 3))
        assertTrue(OrdinaryProgressPolicy.valid(local.copy(durChapterIndex = 0, durChapterPos = 0), 1))
    }
}
