package io.legado.app.ui.book.read

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

class LocalBookAccessPolicyTest {

    private val safTreeDocUrl =
        "content://com.android.externalstorage.documents/tree/primary%3ABooks%2FFiction/document/primary%3ABooks%2FFiction%2Fnovel.txt"
    private val safTreeUri =
        "content://com.android.externalstorage.documents/tree/primary%3ABooks%2FFiction"
    private val safSingleDocUrl =
        "content://com.android.externalstorage.documents/document/primary%3ADownload%2FNovels%2Fbook.epub"

    @Test
    fun classify_securityException_isPermissionExpired() {
        val sec = SecurityException("Permission Denial: opening provider requires ACTION_OPEN_DOCUMENT")
        assertEquals(
            LocalBookAccessIssueType.PERMISSION_EXPIRED,
            LocalBookAccessClassifier.classify(isContentScheme = true, hasUriReadPermission = true, error = sec)
        )
        assertEquals(
            LocalBookAccessIssueType.PERMISSION_EXPIRED,
            LocalBookAccessClassifier.classify(isContentScheme = false, hasUriReadPermission = false, error = sec)
        )
    }

    @Test
    fun classify_eaccesFileNotFound_isPermissionExpired() {
        val eacces = FileNotFoundException("/storage/emulated/0/Books/a.txt: open failed: EACCES (Permission denied)")
        assertEquals(
            LocalBookAccessIssueType.PERMISSION_EXPIRED,
            LocalBookAccessClassifier.classify(isContentScheme = false, hasUriReadPermission = false, error = eacces)
        )
    }

    @Test
    fun classify_contentUriWithoutGrant_fileNotFound_isPermissionExpired() {
        // LocalBook.getBookInputStream converts SecurityException into FileNotFoundException.
        val wrapped = FileNotFoundException("文件不存在")
        assertEquals(
            LocalBookAccessIssueType.PERMISSION_EXPIRED,
            LocalBookAccessClassifier.classify(isContentScheme = true, hasUriReadPermission = false, error = wrapped)
        )
    }

    @Test
    fun classify_contentUriWithGrant_fileNotFound_isFileNotFound() {
        val missing = FileNotFoundException("文件不存在")
        assertEquals(
            LocalBookAccessIssueType.FILE_NOT_FOUND,
            LocalBookAccessClassifier.classify(isContentScheme = true, hasUriReadPermission = true, error = missing)
        )
    }

    @Test
    fun classify_plainFileMissing_isFileNotFound() {
        val missing = FileNotFoundException("/storage/emulated/0/Books/deleted.txt (No such file or directory)")
        assertEquals(
            LocalBookAccessIssueType.FILE_NOT_FOUND,
            LocalBookAccessClassifier.classify(isContentScheme = false, hasUriReadPermission = false, error = missing)
        )
    }

    @Test
    fun classify_otherIoOrParseError_isOther() {
        assertEquals(
            LocalBookAccessIssueType.OTHER,
            LocalBookAccessClassifier.classify(
                isContentScheme = true,
                hasUriReadPermission = false,
                error = IOException("Unexpected EOF")
            )
        )
        assertEquals(
            LocalBookAccessIssueType.OTHER,
            LocalBookAccessClassifier.classify(
                isContentScheme = true,
                hasUriReadPermission = true,
                error = IllegalStateException("Empty TOC")
            )
        )
    }

    @Test
    fun extractTreeUriAndDirHints() {
        assertEquals(safTreeUri, LocalBookAccessClassifier.extractTreeUriString(safTreeDocUrl))
        assertNull(LocalBookAccessClassifier.extractTreeUriString(safSingleDocUrl))
        assertNull(LocalBookAccessClassifier.extractTreeUriString("/storage/emulated/0/Books/a.txt"))

        assertEquals("Books/Fiction", LocalBookAccessClassifier.extractOriginalDirHint(safTreeDocUrl))
        assertEquals("Download/Novels", LocalBookAccessClassifier.extractOriginalDirHint(safSingleDocUrl))
        assertEquals(
            "Books/SciFi",
            LocalBookAccessClassifier.extractOriginalDirHint("/storage/emulated/0/Books/SciFi/dune.epub")
        )
        assertEquals(
            "Books",
            LocalBookAccessClassifier.extractOriginalDirHint("file:///storage/emulated/0/Books/novel.txt")
        )
        assertNull(
            LocalBookAccessClassifier.extractOriginalDirHint("content://com.android.providers.downloads.documents/document/msf%3A12345")
        )
    }

    @Test
    fun persistedReadGrant_matchesExactAndNormalizedTreeUri() {
        val treeLowerEncoded = "content://com.android.externalstorage.documents/tree/primary%3aBooks%2fFiction"
        assertTrue(
            LocalBookAccessClassifier.hasPersistedReadGrant(
                bookUrl = safTreeDocUrl,
                treeUriString = safTreeUri,
                persistedReadUris = setOf(treeLowerEncoded)
            )
        )
        assertFalse(
            LocalBookAccessClassifier.hasPersistedReadGrant(
                bookUrl = safTreeDocUrl,
                treeUriString = safTreeUri,
                persistedReadUris = setOf("content://com.android.externalstorage.documents/tree/primary%3AOther")
            )
        )
    }

    @Test
    fun coordinator_cancelOrWrongDirNeverLoops_untilManualRetryOrDifferentBook() {
        val coord = LocalBookReauthCoordinator()

        // First permission error prompts once.
        assertTrue(coord.shouldAutoPrompt(1L, safTreeDocUrl, LocalBookAccessIssueType.PERMISSION_EXPIRED))
        assertEquals(LocalBookReauthCoordinator.State.PROMPT_SHOWN, coord.currentState())

        // Duplicate eventId or re-delivered error while shown does not loop.
        assertFalse(coord.shouldAutoPrompt(1L, safTreeDocUrl, LocalBookAccessIssueType.PERMISSION_EXPIRED))
        assertFalse(coord.shouldAutoPrompt(2L, safTreeDocUrl, LocalBookAccessIssueType.PERMISSION_EXPIRED))

        // User dismisses dialog -> settled, no auto-prompt loop.
        coord.onDialogDismissedWithoutAction(safTreeDocUrl)
        assertEquals(LocalBookReauthCoordinator.State.SETTLED_NO_AUTO_PROMPT, coord.currentState())
        assertFalse(coord.shouldAutoPrompt(3L, safTreeDocUrl, LocalBookAccessIssueType.PERMISSION_EXPIRED))

        // Explicit manual retry resets suppression.
        coord.onManualRetryRequested(safTreeDocUrl)
        assertTrue(coord.shouldAutoPrompt(4L, safTreeDocUrl, LocalBookAccessIssueType.PERMISSION_EXPIRED))

        // User launches picker then cancels -> settled, no loop.
        coord.onPickerLaunched(safTreeDocUrl)
        coord.onPickerCancelled(safTreeDocUrl)
        assertEquals(LocalBookReauthCoordinator.State.SETTLED_NO_AUTO_PROMPT, coord.currentState())
        assertFalse(coord.shouldAutoPrompt(5L, safTreeDocUrl, LocalBookAccessIssueType.PERMISSION_EXPIRED))

        // Manual retry -> user picks WRONG directory -> settled, no loop.
        coord.onManualRetryRequested(safTreeDocUrl)
        assertTrue(coord.shouldAutoPrompt(6L, safTreeDocUrl, LocalBookAccessIssueType.PERMISSION_EXPIRED))
        coord.onPickerLaunched(safTreeDocUrl)
        coord.onWrongDirectorySelected(safTreeDocUrl)
        assertEquals(LocalBookReauthCoordinator.State.SETTLED_NO_AUTO_PROMPT, coord.currentState())
        assertFalse(coord.shouldAutoPrompt(7L, safTreeDocUrl, LocalBookAccessIssueType.PERMISSION_EXPIRED))

        // Opening a DIFFERENT book resets state cleanly.
        coord.onBookOpened(safSingleDocUrl)
        assertTrue(coord.shouldAutoPrompt(8L, safSingleDocUrl, LocalBookAccessIssueType.FILE_NOT_FOUND))
    }

    @Test
    fun coordinator_reauthRetryFailureDoesNotLoop_andSuccessResets() {
        val coord = LocalBookReauthCoordinator()
        val newUrl =
            "content://com.android.externalstorage.documents/tree/primary%3ABooks%2FFiction/document/primary%3ABooks%2FFiction%2Fnovel.txt"

        assertTrue(coord.shouldAutoPrompt(1L, safTreeDocUrl, LocalBookAccessIssueType.PERMISSION_EXPIRED))
        coord.onPickerLaunched(safTreeDocUrl)
        coord.onReauthRetryStarted(safTreeDocUrl, newUrl)

        // If retry itself fails with another access issue, do NOT auto-prompt again.
        assertFalse(coord.shouldAutoPrompt(2L, newUrl, LocalBookAccessIssueType.PERMISSION_EXPIRED))
        assertEquals(LocalBookReauthCoordinator.State.SETTLED_NO_AUTO_PROMPT, coord.currentState())

        // If a later manual retry succeeds, state returns to IDLE and clears pending issue.
        coord.onManualRetryRequested(newUrl)
        coord.onReauthRetryStarted(newUrl, newUrl)
        coord.onRetrySucceeded(newUrl)
        assertEquals(LocalBookReauthCoordinator.State.IDLE, coord.currentState())
        assertFalse(coord.hasPendingIssueFor(newUrl))
    }

    @Test
    fun resolveRestoredProgress_preservesProgressAndClampsSafely() {
        val snap = LocalBookProgressSnapshot(
            durChapterIndex = 42,
            durChapterPos = 1580,
            durChapterTitle = "Chapter 43",
            durChapterTime = 1700000000000L
        )

        // Exact restoration when chapter count covers index.
        val exact = LocalBookAccessClassifier.resolveRestoredProgress(snap, chapterCount = 100)
        assertEquals(42, exact.durChapterIndex)
        assertEquals(1580, exact.durChapterPos)
        assertEquals("Chapter 43", exact.durChapterTitle)

        // Never resets to -1 or 0 when chapterCount == 0.
        val zeroChapters = LocalBookAccessClassifier.resolveRestoredProgress(snap, chapterCount = 0)
        assertEquals(42, zeroChapters.durChapterIndex)
        assertEquals(1580, zeroChapters.durChapterPos)

        // Clamps safely if chapter list shrunk below saved index.
        val shrunk = LocalBookAccessClassifier.resolveRestoredProgress(snap, chapterCount = 20)
        assertEquals(19, shrunk.durChapterIndex)
        assertEquals(0, shrunk.durChapterPos)
    }
}
