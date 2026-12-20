package io.legado.app.ui.association

import android.content.Context
import android.net.Uri
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.http.newCallResponse
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.http.unCompress
import io.legado.app.utils.GSON
import io.legado.app.utils.inputStream
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.isJsonObject
import io.legado.app.utils.isUri
import java.io.File
import java.io.InputStream

internal object ImportSourceHelper {
    sealed class PreparedSource {
        data class Ready(val isObject: Boolean, val openStream: () -> InputStream) : PreparedSource()
        data class Mismatch(val info: SourceMismatchInfo) : PreparedSource()
    }

    suspend fun prepare(context: Context, rawSource: String, expectedType: ImportSourceType): PreparedSource {
        val text = rawSource.trim().removePrefix("\uFEFF").trim()
        val open: () -> InputStream = when {
            text.isJsonObject() || text.isJsonArray() -> ({ text.byteInputStream() })
            text.isAbsUrl() -> return download(context, listOf(text), expectedType)
            text.isUri() -> ({ Uri.parse(text).inputStream(context).getOrThrow() })
            else -> throw NoStackTraceException(context.getString(R.string.wrong_format))
        }
        val detected = open().use { ImportSourceTypeDetector.detect(it) }
        if (detected.detectedType == ImportSourceType.SOURCE_URLS) {
            return download(context, detected.sourceUrls, expectedType)
        }
        return evaluate(context, detected, expectedType, text, open)
    }

    private fun evaluate(context: Context, detection: SourceDetectionResult, expected: ImportSourceType,
                         source: String, open: () -> InputStream): PreparedSource {
        when (detection.detectedType) {
            ImportSourceType.MIXED -> throw NoStackTraceException(context.getString(R.string.import_source_type_mixed))
            ImportSourceType.UNKNOWN, ImportSourceType.SOURCE_URLS ->
                throw NoStackTraceException(context.getString(R.string.wrong_format))
            else -> Unit
        }
        ImportSourceTypeDetector.resolveMismatch(detection, expected, source)?.let {
            return PreparedSource.Mismatch(it)
        }
        return PreparedSource.Ready(detection.isObject, open)
    }

    // Separate snapshots prevent a second dialog from overwriting the first user's selection.
    private suspend fun download(context: Context, urls: List<String>, expected: ImportSourceType): PreparedSource {
        val dir = File(context.cacheDir, "source-imports").apply { mkdirs() }
        val expiry = System.currentTimeMillis() - 86400000L
        dir.listFiles()?.filter { it.lastModified() < expiry }?.forEach { it.delete() }
        val file = File.createTempFile("import-", ".json", dir)
        try {
            if (urls.size == 1) {
                fetch(urls.first()) { input -> file.outputStream().use { input.copyTo(it) } }
            } else {
                JsonWriter(file.bufferedWriter()).use { out ->
                    out.beginArray()
                    for (url in urls) fetch(url) { input ->
                        val reader = JsonReader(input.bufferedReader())
                        if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                            reader.beginArray()
                            while (reader.hasNext()) GSON.toJson(JsonParser.parseReader(reader), out)
                            reader.endArray()
                        } else GSON.toJson(JsonParser.parseReader(reader), out)
                        require(reader.peek() == JsonToken.END_DOCUMENT)
                    }
                    out.endArray()
                }
            }
            val detected = file.inputStream().use { ImportSourceTypeDetector.detect(it) }
            return evaluate(context, detected, expected, Uri.fromFile(file).toString()) { file.inputStream() }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    private suspend fun fetch(url: String, consume: (InputStream) -> Unit) {
        require(url.isAbsUrl())
        okHttpClient.newCallResponse {
            url(url.removeSuffix("#requestWithoutUA"))
            if (url.endsWith("#requestWithoutUA")) header(AppConst.UA_NAME, "null")
        }.use { response ->
            if (!response.isSuccessful) throw NoStackTraceException("HTTP ${response.code}")
            requireNotNull(response.body).unCompress(consume)
        }
    }
}
