package io.legado.app.help.storage

import io.legado.app.constant.BookType
import io.legado.app.data.entities.BookProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ProgressRestoreTest {
    private fun backup(vararg entries: Pair<String, String>) = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zip ->
            entries.forEach { (name, body) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray())
                zip.closeEntry()
            }
        }
    }.toByteArray().inputStream()

    @Test fun onlyReadsPositionsFromTheRootShelfEntry() {
        val shelf = """[
            {"name":"甲","author":"作者","bookUrl":"content://other-device/book","group":99,
             "readConfig":{"pageAnim":1},"durChapterIndex":3,"durChapterPos":25,
             "durChapterTime":1700000000000,"durChapterTitle":"第四章"},
            {"name":"乙","author":"","durChapterIndex":0,"durChapterPos":0,"durChapterTime":42}
        ]"""
        val archive = backup(
            "config.xml" to "not XML", "readConfig.json" to "not JSON",
            "nested/bookshelf.json" to "not a shelf", "bookshelf.json" to shelf,
            "localBookFiles.json" to "not a manifest"
        )
        assertEquals(listOf(
            BookProgress("甲", "作者", 3, 25, 1700000000000L, "第四章"),
            BookProgress("乙", "", 0, 0, 42L, null)
        ), ProgressRestore.read(archive))
    }

    @Test fun invalidAndTemporaryRowsDoNotResetBooksToTheFirstPage() {
        val row = """"name":"甲","author":"乙","durChapterIndex":1,"durChapterTime":12"""
        val shelf = """[
            null, {}, {$row}, {$row,"durChapterPos":null}, {$row,"durChapterPos":-1},
            {$row,"durChapterPos":2147483647}, {$row,"durChapterPos":"bad"},
            {$row,"durChapterPos":9,"type":${BookType.notShelf or BookType.text}},
            {"name":"甲","author":"乙","durChapterPos":3,"durChapterTime":12},
            {$row,"durChapterPos":8}
        ]"""
        assertEquals(listOf(BookProgress("甲", "乙", 1, 8, 12L, null)),
            ProgressRestore.read(backup("bookshelf.json" to shelf)))
    }

    @Test fun noShelfDoesNotFallBackToSettings() {
        assertTrue(ProgressRestore.read(backup("config.xml" to "settings")).isEmpty())
    }

    @Test fun malformedShelfDoesNotYieldAPartialRestore() {
        val truncated = """[{"name":"甲","author":"乙","durChapterIndex":1,"durChapterTime":12,"durChapterPos":9},"""
        assertTrue(runCatching { ProgressRestore.read(backup("bookshelf.json" to truncated)) }.isFailure)
    }
}
