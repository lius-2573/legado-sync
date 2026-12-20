package io.legado.app.ui.association

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PushbackReader
import java.io.Reader
import java.io.StringReader

enum class ImportSourceType {
    BOOK_SOURCE,
    RSS_SOURCE,
    SOURCE_URLS,
    MIXED,
    UNKNOWN
}

data class SourceDetectionResult(
    val detectedType: ImportSourceType,
    val count: Int = 0,
    val sourceUrls: List<String> = emptyList(),
    val isObject: Boolean = false
)

data class SourceMismatchInfo(
    val expectedType: ImportSourceType,
    val detectedType: ImportSourceType,
    val detectedCount: Int,
    val switchSource: String
)

/**
 * Streaming JSON detector for BookSource vs RssSource.
 * Uses Gson JsonReader (O(1) memory) to inspect only top-level non-blank
 * `bookSourceUrl` / `sourceUrl` (or `sourceUrls`) keys consistently.
 * Mixed or incomplete arrays are classified as MIXED and never silently dropped.
 */
object ImportSourceTypeDetector {

    fun detect(rawJson: String): SourceDetectionResult {
        val trimmed = rawJson.removePrefix("\uFEFF").trim()
        if (!looksLikeJson(trimmed)) {
            return SourceDetectionResult(ImportSourceType.UNKNOWN)
        }
        return detect(StringReader(trimmed))
    }

    fun detect(inputStream: InputStream): SourceDetectionResult {
        return detect(InputStreamReader(inputStream, Charsets.UTF_8))
    }

    fun detect(reader: Reader): SourceDetectionResult {
        return kotlin.runCatching {
            val pb = PushbackReader(reader, 1)
            val first = pb.read()
            if (first == -1) {
                return@runCatching SourceDetectionResult(ImportSourceType.UNKNOWN)
            }
            if (first != 0xFEFF) {
                pb.unread(first)
            }
            val jsonReader = JsonReader(pb).apply { isLenient = true }
            val result = when (jsonReader.peek()) {
                JsonToken.BEGIN_OBJECT -> detectObject(jsonReader).copy(isObject = true)
                JsonToken.BEGIN_ARRAY -> detectArray(jsonReader)
                else -> SourceDetectionResult(ImportSourceType.UNKNOWN)
            }
            if (jsonReader.peek() != JsonToken.END_DOCUMENT) {
                SourceDetectionResult(ImportSourceType.UNKNOWN)
            } else {
                result
            }
        }.getOrElse {
            SourceDetectionResult(ImportSourceType.UNKNOWN)
        }
    }

    fun resolveMismatch(
        detection: SourceDetectionResult,
        expectedType: ImportSourceType,
        switchSource: String
    ): SourceMismatchInfo? {
        val opposite = when (expectedType) {
            ImportSourceType.BOOK_SOURCE -> ImportSourceType.RSS_SOURCE
            ImportSourceType.RSS_SOURCE -> ImportSourceType.BOOK_SOURCE
            else -> return null
        }
        return if (detection.detectedType == opposite && detection.count > 0) {
            SourceMismatchInfo(
                expectedType = expectedType,
                detectedType = opposite,
                detectedCount = detection.count,
                switchSource = switchSource
            )
        } else {
            null
        }
    }

    private fun detectObject(reader: JsonReader): SourceDetectionResult {
        var hasBook = false
        var hasRss = false
        val urls = mutableListOf<String>()

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "bookSourceUrl" -> {
                    if (readNonBlankString(reader) != null) hasBook = true
                }
                "sourceUrl" -> {
                    if (readNonBlankString(reader) != null) hasRss = true
                }
                "sourceUrls" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            readNonBlankString(reader)?.let { urls.add(it) }
                        }
                        reader.endArray()
                    } else {
                        reader.skipValue()
                    }
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        return when {
            hasBook && hasRss -> SourceDetectionResult(ImportSourceType.MIXED)
            hasBook -> SourceDetectionResult(ImportSourceType.BOOK_SOURCE, count = 1)
            hasRss -> SourceDetectionResult(ImportSourceType.RSS_SOURCE, count = 1)
            urls.isNotEmpty() -> SourceDetectionResult(ImportSourceType.SOURCE_URLS, sourceUrls = urls)
            else -> SourceDetectionResult(ImportSourceType.UNKNOWN)
        }
    }

    private fun detectArray(reader: JsonReader): SourceDetectionResult {
        var bookCount = 0
        var rssCount = 0
        var invalidCount = 0
        var hasBothInItem = false

        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                invalidCount++
                continue
            }
            var hasBook = false
            var hasRss = false
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "bookSourceUrl" -> {
                        if (readNonBlankString(reader) != null) hasBook = true
                    }
                    "sourceUrl" -> {
                        if (readNonBlankString(reader) != null) hasRss = true
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            when {
                hasBook && hasRss -> hasBothInItem = true
                hasBook -> bookCount++
                hasRss -> rssCount++
                else -> invalidCount++
            }
        }
        reader.endArray()

        return when {
            hasBothInItem -> SourceDetectionResult(ImportSourceType.MIXED)
            bookCount > 0 && rssCount > 0 -> SourceDetectionResult(ImportSourceType.MIXED)
            bookCount > 0 && invalidCount > 0 -> SourceDetectionResult(ImportSourceType.MIXED)
            rssCount > 0 && invalidCount > 0 -> SourceDetectionResult(ImportSourceType.MIXED)
            bookCount > 0 -> SourceDetectionResult(ImportSourceType.BOOK_SOURCE, count = bookCount)
            rssCount > 0 -> SourceDetectionResult(ImportSourceType.RSS_SOURCE, count = rssCount)
            else -> SourceDetectionResult(ImportSourceType.UNKNOWN)
        }
    }

    private fun readNonBlankString(reader: JsonReader): String? {
        return if (reader.peek() == JsonToken.STRING) {
            reader.nextString().trim().takeIf { it.isNotEmpty() }
        } else {
            reader.skipValue()
            null
        }
    }

    private fun looksLikeJson(text: String): Boolean {
        return (text.startsWith("{") && text.endsWith("}")) ||
            (text.startsWith("[") && text.endsWith("]"))
    }
}
