package io.legado.app.ui.book.read

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ReaderSyncPresentationTest {
    @Test fun devicePreferenceAndLaterSuppressOnlyAutomaticPrompts() {
        for (defer in listOf(false, true)) {
            for (later in listOf(false, true)) {
                assertTrue(ReaderSyncPresentation.shouldPrompt(true, defer, later))
                assertEquals(!defer && !later, ReaderSyncPresentation.shouldPrompt(false, defer, later))
            }
        }
    }

    @Test fun historicalSourceIsNotGuessedFromTheCurrentDevice() {
        assertNull(ReaderSyncPresentation.device(null, null))
        assertNull(ReaderSyncPresentation.device("  ", null))
        assertEquals("Phone", ReaderSyncPresentation.device(null, "Phone"))
        assertEquals("Reader", ReaderSyncPresentation.device(" Reader\n", "Phone"))
        assertFalse(ReaderSyncPresentation.device("Phone\nTab", null)!!.contains('\n'))
    }

    @Test fun chapterPercentUsesOneBasedChaptersAndAvoidsPrematureCompletion() {
        fun percent(index: Int, total: Int) = ReaderSyncPresentation.chapterPercent(index, total, Locale.US)
        assertEquals("25%", percent(0, 4))
        assertEquals("66.7%", percent(1, 3))
        assertEquals("99.9%", percent(9998, 10000))
        assertEquals("100%", percent(2, 3))
        assertNull(percent(-1, 2))
        assertNull(percent(0, 0))
        assertNull(percent(4, 4))
    }
}
