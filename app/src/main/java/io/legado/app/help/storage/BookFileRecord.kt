package io.legado.app.help.storage

import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** Only a validated digest and a known suffix can become part of a path. */
internal data class BookFileRecord(
    val bookUrl: String,
    val extension: String,
    val sha256: String,
    val size: Long
) {
    val fileName: String
        get() {
            require(extension in formats && digestPattern.matches(sha256) && size in 1..maxSize)
            return "$sha256.$extension"
        }

    suspend fun matches(input: InputStream): Boolean =
        input.use { measure(bookUrl, extension, it, limit = size) == this }

    // A cancelled, truncated or corrupt download never replaces an existing file.
    suspend fun install(directory: File, download: suspend () -> InputStream): File {
        val target = File(directory, fileName)
        check(directory.isDirectory || directory.mkdirs())
        if (target.isFile && target.length() == size && matches(target.inputStream())) return target
        check(directory.usableSpace > size + 4 * 1024 * 1024) { "本地存储空间不足" }
        val temp = File.createTempFile("book-", ".part", directory)
        try {
            download().use { input ->
                temp.outputStream().use { output ->
                    check(measure(bookUrl, extension, input, output, size) == this) { "书籍校验失败" }
                }
            }
            coroutineContext.ensureActive()
            check(temp.renameTo(target)) { "无法保存本地书籍" }
            return target
        } finally {
            temp.delete()
        }
    }

    companion object {
        val formats = setOf("txt", "epub", "umd", "pdf", "mobi", "azw", "azw3")
        private val digestPattern = Regex("[0-9a-f]{64}")
        private const val maxSize = 512L * 1024 * 1024

        suspend fun measure(
            url: String, extension: String, input: InputStream, output: OutputStream? = null,
            limit: Long = maxSize
        ): BookFileRecord {
            require(extension in formats && limit in 1..maxSize)
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var size = 0L
            while (true) {
                coroutineContext.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                size += count
                check(size <= limit) { "书籍超过大小限制" }
                digest.update(buffer, 0, count)
                output?.write(buffer, 0, count)
            }
            check(size > 0) { "书籍文件为空" }
            val hex = digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            return BookFileRecord(url, extension, hex, size)
        }
    }
}
