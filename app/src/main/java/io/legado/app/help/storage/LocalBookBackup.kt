package io.legado.app.help.storage

import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.AppWebDav
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isNotShelf
import io.legado.app.lib.webdav.WebDav
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import splitties.init.appCtx
import java.io.File
import kotlin.coroutines.coroutineContext

/** The ZIP contains only a manifest. Content-addressed files are shared by dated backups. */
internal object LocalBookBackup {
    const val MANIFEST = "localBookFiles.json"

    private fun WebDav.child(record: BookFileRecord): WebDav {
        val current = AppWebDav.localBooksFolder()
        check(path == current.path && authorization === current.authorization) { "WebDAV 设置已变更" }
        return WebDav(path + record.fileName, authorization)
    }

    suspend fun upload(books: List<Book>): List<BookFileRecord> {
        if (books.isEmpty()) return emptyList()
        val folder = AppWebDav.localBooksFolder()
        check(folder.makeAsDir()) { "无法创建 WebDAV 本地书籍目录" }
        val sizes = folder.listFiles().associate { it.displayName to it.size }.toMutableMap()
        val records = mutableListOf<BookFileRecord>()
        for (book in books) {
            coroutineContext.ensureActive()
            try {
                val ext = requireNotNull(LocalBookLink.extension(book)) { "不支持的书籍格式" }
                val record = LocalBookLink.open(book).use { BookFileRecord.measure(book.bookUrl, ext, it) }
                if (sizes[record.fileName] != record.size) {
                    // Snapshot a single file only when it actually needs uploading. A SAF document
                    // can change between reads; don't publish different bytes under an old digest.
                    val temp = File.createTempFile("backup-book-", ".part", appCtx.cacheDir)
                    try {
                        LocalBookLink.open(book).use { input ->
                            temp.outputStream().use { output ->
                                check(BookFileRecord.measure(book.bookUrl, ext, input, output, record.size) == record) {
                                    "文件已变化，请重试"
                                }
                            }
                        }
                        folder.child(record).upload(temp)
                        sizes[record.fileName] = record.size
                    } finally {
                        temp.delete()
                    }
                }
                records.add(record)
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                AppLog.put("无法备份《${book.name}》：请在书架打开该书，重新授权原目录")
            } catch (e: Exception) {
                AppLog.put("原文件备份失败《${book.name}》：${e.localizedMessage}")
            }
        }
        return records
    }

    fun candidates(books: List<Book>) = books.filter { it.isLocal && !it.isNotShelf }

    private suspend fun matches(book: Book, record: BookFileRecord): Boolean {
        return try {
            LocalBookLink.extension(book) == record.extension && record.matches(LocalBookLink.open(book))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    suspend fun restore(book: Book, record: BookFileRecord): Book {
        require(book.bookUrl == record.bookUrl && LocalBookLink.extension(book) == record.extension)
        // The shelf has a unique (name, author) index. Never evict a working different edition.
        val existing = appDb.bookDao.getBook(book.name, book.author)
        val result = when {
            existing != null && matches(existing, record) -> book.copy(
                bookUrl = existing.bookUrl, origin = existing.origin, originName = existing.originName,
                type = existing.type, latestChapterTime = existing.latestChapterTime
            )
            existing != null && (!existing.isLocal || LocalBookLink.readable(existing)) ->
                error("本机已存在不同版本，保留原书")
            matches(book, record) -> book
            else -> {
                val file = record.install(LocalBookLink.directory) {
                    AppWebDav.localBooksFolder().child(record).downloadInputStream()
                }
                LocalBookLink.link(book, file)
            }
        }
        val owner = appDb.bookDao.getBook(result.bookUrl)
        check(owner == null || (owner.name == book.name && owner.author == book.author)) { "文件已关联其他书籍" }
        if (existing != null && existing.durChapterTime > result.durChapterTime) {
            result.durChapterTime = existing.durChapterTime
            result.durChapterIndex = existing.durChapterIndex
            result.durChapterPos = existing.durChapterPos
            result.durChapterTitle = existing.durChapterTitle
        }
        return result
    }
}
