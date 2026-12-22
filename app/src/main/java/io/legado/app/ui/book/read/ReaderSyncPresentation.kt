package io.legado.app.ui.book.read

import io.legado.app.help.SyncLogPolicy
import java.text.NumberFormat
import java.util.Locale

internal object ReaderSyncPresentation {
    fun shouldPrompt(manual: Boolean, deferConflicts: Boolean, later: Boolean): Boolean =
        manual || (!deferConflicts && !later)

    // A history entry has a character offset but not the length of that chapter.
    fun chapterPercent(index: Int, total: Int, locale: Locale = Locale.getDefault()): String? {
        if (index !in 0 until total) return null
        val fraction = if (index == total - 1) 1.0 else ((index + 1.0) / total).coerceAtMost(0.999)
        return NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 }.format(fraction)
    }

    // Do not attribute older cloud records without metadata to this device.
    fun device(recorded: String?, localFallback: String?): String? {
        return SyncLogPolicy.label(recorded).ifBlank { SyncLogPolicy.label(localFallback) }.ifBlank { null }
    }
}
