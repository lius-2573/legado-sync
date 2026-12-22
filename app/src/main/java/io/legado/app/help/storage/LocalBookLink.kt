package io.legado.app.help.storage

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.help.book.isLocal
import kotlinx.coroutines.CancellationException
import splitties.init.appCtx
import java.io.File
import java.io.InputStream

/** Do not use getLocalUri here: it can search by filename, save a stale link or fetch remotely. */
internal object LocalBookLink {
    val directory get() = File(appCtx.filesDir, "localBooks")
    private val androidPrivate = Regex("(?:^|[/:])Android/(?:data|obb|sandbox)(?:/|$)", RegexOption.IGNORE_CASE)

    fun extension(book: Book): String? {
        if (!book.isLocal || (book.origin != BookType.localTag &&
                !book.origin.startsWith("${BookType.localTag}::") && !book.origin.startsWith(BookType.webDavTag))) return null
        if (book.originName.any { it == '/' || it == '\\' || it.isISOControl() }) return null
        return book.originName.substringAfterLast('.', "").lowercase().takeIf { it in BookFileRecord.formats }
    }

    fun readable(book: Book): Boolean = try {
        open(book).use { true }
    } catch (_: Exception) {
        false
    }

    private fun checkedUri(url: String): Uri {
        val uri = Uri.parse(url)
        val authority = requireNotNull(uri.authority)
        val path = requireNotNull(uri.path)
        require(uri.userInfo == null && uri.fragment == null && !authority.startsWith(appCtx.packageName))
        require(!androidPrivate.containsMatchIn(path) && ".." !in path.split('/', ':') && '\u0000' !in path)
        val provider = appCtx.packageManager.resolveContentProvider(authority, 0)
        require(provider?.applicationInfo?.uid != Process.myUid())
        val granted = appCtx.contentResolver.persistedUriPermissions.any {
            it.isReadPermission && (it.uri == uri || url.startsWith("${it.uri}/document/"))
        }
        require(granted || DocumentsContract.isDocumentUri(appCtx, uri)) { "请重新授权书籍目录" }
        return uri
    }

    private fun checkedPath(url: String, ext: String): File {
        val file = if (url.startsWith('/')) File(url) else {
            val uri = Uri.parse(url)
            require(uri.scheme == "file" && uri.authority.isNullOrEmpty() && uri.query == null && uri.fragment == null)
            File(requireNotNull(uri.path))
        }
        val roots = appCtx.getExternalFilesDirs(null).filterNotNull().mapNotNull {
            val path = it.canonicalPath
            if ("/Android/data/" in path) File(path.substringBefore("/Android/data/")) else null
        } + Environment.getExternalStorageDirectory()
        return checkedFile(file, ext, directory, roots)
    }

    fun open(book: Book): InputStream {
        val ext = requireNotNull(extension(book))
        val url = book.bookUrl
        if (!url.startsWith("content://")) return checkedPath(url, ext).inputStream()
        val uri = checkedUri(url)
        val resolver = appCtx.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        check(name?.endsWith(".$ext", true) == true) { "书籍不存在或格式不符" }
        return checkNotNull(resolver.openInputStream(uri)) { "无法读取书籍" }
    }

    /** Unsupported SAF columns and unknown timestamps fall back to reading the actual bytes. */
    fun stamp(book: Book): BookFileStamp? = try {
        val ext = requireNotNull(extension(book))
        val url = book.bookUrl
        if (url.startsWith("content://")) {
            val uri = checkedUri(url)
            // Public metadata alone is not proof that we can still read a document.
            check(appCtx.checkUriPermission(uri, Process.myPid(), Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED)
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            appCtx.contentResolver.query(uri, columns, null, null, null)?.use {
                if (!it.moveToFirst()) return@use null
                val name = it.getString(it.getColumnIndexOrThrow(columns[0]))
                check(name?.endsWith(".$ext", true) == true)
                val size = it.getColumnIndexOrThrow(columns[1])
                val modified = it.getColumnIndexOrThrow(columns[2])
                if (it.isNull(size) || it.isNull(modified)) null
                else BookFileStamp("$uri/$name", it.getLong(size), it.getLong(modified))
            }
        } else {
            val file = checkedPath(url, ext)
            val stat = Os.stat(file.path)
            BookFileStamp("${file.path}:${stat.st_dev}:${stat.st_ino}:${stat.st_ctime}",
                stat.st_size, file.lastModified())
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    internal fun checkedFile(file: File, ext: String, privateDir: File, sharedRoots: List<File>): File {
        require(file.isAbsolute && file.extension.equals(ext, true) && ext in BookFileRecord.formats)
        val target = file.canonicalFile
        require(target.extension.equals(ext, true) && target.isFile && target.canRead()) { "文件不存在或不可读" }
        require(target.parentFile == privateDir.canonicalFile ||
            (!androidPrivate.containsMatchIn(target.path) && sharedRoots.any { target.path.startsWith(it.canonicalPath + '/') })) {
            "仅允许读取已授权的书籍文件"
        }
        return target
    }

    fun link(book: Book, file: File): Book {
        val target = checkedFile(file, requireNotNull(extension(book)), directory, emptyList())
        // Preserve the original filename (format dispatch), TXT TOC pattern and reading position.
        return book.copy(bookUrl = target.path, origin = BookType.localTag,
            type = BookType.local or BookType.text, latestChapterTime = target.lastModified())
    }
}
