package io.legado.app.ui.book.read

import java.io.FileNotFoundException
import java.net.URLDecoder

enum class LocalBookAccessIssueType {
    PERMISSION_EXPIRED,
    FILE_NOT_FOUND,
    OTHER
}

enum class LocalBookAccessTrigger {
    OPEN_BOOK,
    LOAD_TOC
}

data class LocalBookAccessIssue(
    val eventId: Long,
    val bookUrl: String,
    val bookName: String,
    val originName: String,
    val type: LocalBookAccessIssueType,
    val originalDirHint: String?,
    val initialDirUriString: String?,
    val detailMessage: String?,
    val trigger: LocalBookAccessTrigger
)

data class LocalBookProgressSnapshot(
    val durChapterIndex: Int,
    val durChapterPos: Int,
    val durChapterTitle: String?,
    val durChapterTime: Long
)

object LocalBookAccessClassifier {

    private const val CONTENT_SCHEME_PREFIX = "content://"
    private const val FILE_SCHEME_PREFIX = "file://"
    private const val PRIMARY_STORAGE_PREFIX = "/storage/emulated/0/"
    private const val MAX_CAUSE_DEPTH = 6

    fun isContentUri(uriString: String): Boolean =
        uriString.startsWith(CONTENT_SCHEME_PREFIX, ignoreCase = true)

    fun extractTreeUriString(uriString: String): String? {
        if (!isContentUri(uriString)) return null
        val clean = stripQueryAndFragment(uriString)
        val afterScheme = clean.substring(CONTENT_SCHEME_PREFIX.length)
        val firstSlash = afterScheme.indexOf('/')
        if (firstSlash <= 0) return null
        val authority = afterScheme.substring(0, firstSlash)
        val segments = afterScheme.substring(firstSlash + 1).split('/')
        if (segments.size < 2 || segments[0] != "tree" || segments[1].isBlank()) return null
        return "$CONTENT_SCHEME_PREFIX$authority/tree/${segments[1]}"
    }

    fun extractOriginalDirHint(bookUrl: String): String? {
        if (bookUrl.isBlank()) return null
        if (isContentUri(bookUrl)) {
            val treeUri = extractTreeUriString(bookUrl)
            if (treeUri != null) {
                val decodedTreeId = safeUrlDecode(treeUri.substringAfter("/tree/", ""))
                return formatDocIdAsDirHint(decodedTreeId, isDirectoryId = true)
            }
            val clean = stripQueryAndFragment(bookUrl)
            val afterScheme = clean.substring(CONTENT_SCHEME_PREFIX.length)
            val firstSlash = afterScheme.indexOf('/')
            if (firstSlash <= 0) return null
            val segments = afterScheme.substring(firstSlash + 1).split('/')
            val docIdx = segments.indexOf("document")
            if (docIdx >= 0 && docIdx + 1 < segments.size && segments[docIdx + 1].isNotBlank()) {
                return formatDocIdAsDirHint(safeUrlDecode(segments[docIdx + 1]), isDirectoryId = false)
            }
            return null
        }

        val rawPath = if (bookUrl.startsWith(FILE_SCHEME_PREFIX, ignoreCase = true)) {
            safeUrlDecode(stripQueryAndFragment(bookUrl).substring(FILE_SCHEME_PREFIX.length))
        } else {
            bookUrl
        }
        val normalized = rawPath.replace('\\', '/').trimEnd('/')
        val lastSlash = normalized.lastIndexOf('/')
        if (lastSlash <= 0) return null
        return formatFileSystemDirHint(normalized.substring(0, lastSlash))
    }

    fun hasPersistedReadGrant(
        bookUrl: String,
        treeUriString: String?,
        persistedReadUris: Set<String>
    ): Boolean {
        if (persistedReadUris.isEmpty()) return false
        if (bookUrl in persistedReadUris) return true
        if (treeUriString != null && treeUriString in persistedReadUris) return true

        val normalizedBook = normalizeContentUri(bookUrl)
        val normalizedTree = treeUriString?.let { normalizeContentUri(it) }
        return persistedReadUris.any { granted ->
            val normalizedGranted = normalizeContentUri(granted)
            normalizedGranted == normalizedBook ||
                (normalizedTree != null && normalizedGranted == normalizedTree)
        }
    }

    fun isPermissionException(error: Throwable?): Boolean {
        var current = error
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (current is SecurityException) return true
            val msg = current.message
            if (!msg.isNullOrBlank() && (
                    msg.contains("Permission Denial", ignoreCase = true) ||
                    msg.contains("Permission denied", ignoreCase = true) ||
                    msg.contains("EACCES", ignoreCase = true) ||
                    msg.contains("requires that you obtain access", ignoreCase = true)
                )
            ) {
                return true
            }
            current = current.cause
            depth++
        }
        return false
    }

    fun isFileNotFoundException(error: Throwable?): Boolean {
        if (isPermissionException(error)) return false
        var current = error
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (current is FileNotFoundException) return true
            current = current.cause
            depth++
        }
        return false
    }

    fun classify(
        isContentScheme: Boolean,
        hasUriReadPermission: Boolean,
        error: Throwable?
    ): LocalBookAccessIssueType {
        if (isPermissionException(error)) {
            return LocalBookAccessIssueType.PERMISSION_EXPIRED
        }
        if (isFileNotFoundException(error)) {
            return if (isContentScheme && !hasUriReadPermission) {
                LocalBookAccessIssueType.PERMISSION_EXPIRED
            } else {
                LocalBookAccessIssueType.FILE_NOT_FOUND
            }
        }
        return LocalBookAccessIssueType.OTHER
    }

    fun resolveRestoredProgress(
        snapshot: LocalBookProgressSnapshot,
        chapterCount: Int
    ): LocalBookProgressSnapshot {
        if (chapterCount <= 0) return snapshot
        val clampedIndex = snapshot.durChapterIndex.coerceIn(0, chapterCount - 1)
        val restoredPos = if (clampedIndex == snapshot.durChapterIndex) {
            snapshot.durChapterPos.coerceAtLeast(0)
        } else {
            0
        }
        return snapshot.copy(durChapterIndex = clampedIndex, durChapterPos = restoredPos)
    }

    private fun stripQueryAndFragment(uriString: String): String {
        val qIdx = uriString.indexOf('?')
        val hIdx = uriString.indexOf('#')
        val cut = when {
            qIdx >= 0 && hIdx >= 0 -> minOf(qIdx, hIdx)
            qIdx >= 0 -> qIdx
            hIdx >= 0 -> hIdx
            else -> uriString.length
        }
        return uriString.substring(0, cut)
    }

    private fun normalizeContentUri(uriString: String): String {
        val clean = stripQueryAndFragment(uriString)
        if (!isContentUri(clean)) return clean
        val afterScheme = clean.substring(CONTENT_SCHEME_PREFIX.length)
        val firstSlash = afterScheme.indexOf('/')
        if (firstSlash <= 0) return clean.lowercase()
        val authority = afterScheme.substring(0, firstSlash).lowercase()
        val decodedPath = afterScheme.substring(firstSlash + 1)
            .split('/')
            .joinToString("/") { safeUrlDecode(it) }
        return "$CONTENT_SCHEME_PREFIX$authority/$decodedPath"
    }

    private fun formatDocIdAsDirHint(decodedDocId: String, isDirectoryId: Boolean): String? {
        if (decodedDocId.startsWith("raw:", ignoreCase = true)) {
            val rawPath = decodedDocId.substring(4).replace('\\', '/').trimEnd('/')
            val targetPath = if (isDirectoryId) {
                rawPath
            } else {
                val idx = rawPath.lastIndexOf('/')
                if (idx <= 0) return null
                rawPath.substring(0, idx)
            }
            return formatFileSystemDirHint(targetPath)
        }
        val colonIdx = decodedDocId.indexOf(':')
        if (colonIdx <= 0) return null
        val volume = decodedDocId.substring(0, colonIdx)
        val relPath = decodedDocId.substring(colonIdx + 1).replace('\\', '/').trim('/')
        if (volume.equals("msf", ignoreCase = true) ||
            volume.equals("msd", ignoreCase = true) ||
            volume.equals("document", ignoreCase = true) ||
            volume.equals("audio", ignoreCase = true) ||
            volume.equals("video", ignoreCase = true) ||
            volume.equals("image", ignoreCase = true)
        ) {
            return null
        }
        val dirPath = if (isDirectoryId) {
            relPath
        } else {
            val lastSlash = relPath.lastIndexOf('/')
            if (lastSlash <= 0) "" else relPath.substring(0, lastSlash)
        }
        return when {
            volume.equals("primary", ignoreCase = true) -> dirPath.ifBlank { null }
            dirPath.isNotBlank() -> "$volume/$dirPath"
            else -> volume
        }
    }

    private fun formatFileSystemDirHint(dirPath: String): String? {
        val cleaned = dirPath.trimEnd('/')
        if (cleaned.isBlank()) return null
        if (cleaned.startsWith(PRIMARY_STORAGE_PREFIX, ignoreCase = true)) {
            return cleaned.substring(PRIMARY_STORAGE_PREFIX.length).ifBlank { null }
        }
        if (cleaned.equals(PRIMARY_STORAGE_PREFIX.trimEnd('/'), ignoreCase = true)) return null
        return cleaned
    }

    private fun safeUrlDecode(value: String): String =
        try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: Throwable) {
            value
        }
}

/**
 * Deterministic state machine guarding local-book re-authorization prompts so that
 * cancelling, selecting a wrong directory, or failing a retry never loops dialogs.
 */
class LocalBookReauthCoordinator {

    enum class State {
        IDLE,
        PROMPT_SHOWN,
        PICKER_LAUNCHED,
        RETRYING_AFTER_REAUTH,
        SETTLED_NO_AUTO_PROMPT
    }

    private var state: State = State.IDLE
    private var activeBookKey: String? = null
    private var lastHandledEventId: Long = 0L
    private var pendingIssueBookKey: String? = null

    @Synchronized
    fun currentState(): State = state

    @Synchronized
    fun hasPendingIssueFor(bookKey: String?): Boolean =
        !bookKey.isNullOrBlank() && pendingIssueBookKey == bookKey

    @Synchronized
    fun onBookOpened(bookKey: String) {
        if (activeBookKey != bookKey) {
            activeBookKey = bookKey
            state = State.IDLE
            pendingIssueBookKey = null
        }
    }

    @Synchronized
    fun shouldAutoPrompt(
        eventId: Long,
        bookKey: String,
        issueType: LocalBookAccessIssueType
    ): Boolean {
        if (eventId <= lastHandledEventId) return false
        lastHandledEventId = eventId
        if (activeBookKey != bookKey) {
            activeBookKey = bookKey
            state = State.IDLE
        }
        if (issueType == LocalBookAccessIssueType.OTHER) return false
        pendingIssueBookKey = bookKey
        if (state != State.IDLE) {
            if (state == State.RETRYING_AFTER_REAUTH) {
                state = State.SETTLED_NO_AUTO_PROMPT
            }
            return false
        }
        state = State.PROMPT_SHOWN
        return true
    }

    @Synchronized
    fun onDialogDismissedWithoutAction(bookKey: String) {
        if (activeBookKey == bookKey && state == State.PROMPT_SHOWN) {
            state = State.SETTLED_NO_AUTO_PROMPT
        }
    }

    @Synchronized
    fun onPickerLaunched(bookKey: String) {
        activeBookKey = bookKey
        state = State.PICKER_LAUNCHED
    }

    @Synchronized
    fun onPickerLaunchFailed(bookKey: String) {
        if (activeBookKey == bookKey) {
            state = State.SETTLED_NO_AUTO_PROMPT
        }
    }

    @Synchronized
    fun onPickerCancelled(bookKey: String) {
        if (activeBookKey == bookKey) {
            state = State.SETTLED_NO_AUTO_PROMPT
        }
    }

    @Synchronized
    fun onWrongDirectorySelected(bookKey: String) {
        if (activeBookKey == bookKey) {
            state = State.SETTLED_NO_AUTO_PROMPT
        }
    }

    @Synchronized
    fun onReauthRetryStarted(oldBookKey: String, newBookKey: String) {
        if (activeBookKey != oldBookKey) return
        activeBookKey = newBookKey
        pendingIssueBookKey = newBookKey
        state = State.RETRYING_AFTER_REAUTH
    }

    @Synchronized
    fun onRetrySucceeded(bookKey: String) {
        if (activeBookKey == null || activeBookKey == bookKey) {
            activeBookKey = bookKey
            pendingIssueBookKey = null
            state = State.IDLE
        }
    }

    @Synchronized
    fun onRetryFailed(bookKey: String) {
        if (activeBookKey == bookKey) {
            pendingIssueBookKey = bookKey
            state = State.SETTLED_NO_AUTO_PROMPT
        }
    }

    @Synchronized
    fun onManualRetryRequested(bookKey: String) {
        activeBookKey = bookKey
        state = State.IDLE
    }
}
