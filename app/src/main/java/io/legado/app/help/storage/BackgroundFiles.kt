package io.legado.app.help.storage

import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.InputStream
import kotlin.coroutines.coroutineContext

internal object BackgroundFiles {
    private const val maxBytes = 32L * 1024 * 1024
    private val formats = setOf("jpg", "jpeg", "jfif", "png", "webp", "bmp", "gif", "heic", "heif", "avif")

    /** Older read configs contain absolute paths from a different device. Only reuse the leaf. */
    fun name(value: String): String? {
        if ('/' in value && !value.startsWith('/')) return null
        if (value.any { it.isISOControl() || it in "\\:?#%{}" } || ".." in value.split('/')) return null
        val leaf = value.substringAfterLast('/')
        if (leaf.startsWith('.') || leaf.trim() != leaf || leaf.toByteArray().size > 255) return null
        return leaf.takeIf { it.substringAfterLast('.', "").lowercase() in formats }
    }

    fun target(directory: File, leaf: String): File {
        require(leaf == name(leaf))
        val file = File(directory, leaf)
        require(directory == directory.canonicalFile && file == file.canonicalFile)
        return file
    }

    suspend fun install(
        directory: File, name: String, expected: Long,
        isImage: (File) -> Boolean, download: suspend () -> InputStream
    ) {
        val file = target(directory, name)
        if (file.isFile) return
        require(expected in 0..maxBytes)
        check(directory.isDirectory || directory.mkdirs())
        val temp = File.createTempFile("bg-", ".part", directory)
        try {
            var size = 0L
            download().use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        coroutineContext.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        check(size <= maxBytes && (expected == 0L || size <= expected))
                        output.write(buffer, 0, count)
                    }
                }
            }
            check(size > 0 && (expected == 0L || size == expected) && isImage(temp))
            coroutineContext.ensureActive()
            // Reserve the name exclusively after validation. renameTo alone would clobber a
            // background chosen locally while the download was in progress.
            if (!target(directory, name).createNewFile()) {
                check(file.isFile)
                return
            }
            if (!temp.renameTo(file)) {
                file.delete()
                error("无法保存背景图片")
            }
        } finally {
            temp.delete()
        }
    }
}
