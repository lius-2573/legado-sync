package io.legado.app.help.storage

import com.google.gson.Gson
import io.legado.app.constant.BookType
import io.legado.app.data.entities.BookProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ProgressRestoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val before = BookProgress("甲", "乙", 3, 10, 20, "第四章")
    private val newer = before.copy(durChapterIndex = 4, durChapterPos = 0, durChapterTime = 30, durChapterTitle = "第五章")
    private val local = RestoreShelfBook("file://local", before, 10, false)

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

    @Test fun onlyStrictlyNewerForwardMovementIsAutomatic() {
        val forward = RestoreRow(newer, local)
        assertEquals(RestoreStatus.NEWER, forward.status)
        assertEquals(newer, forward.change(false)?.after)
        for (unsafe in listOf(
            newer.copy(durChapterTime = 20), newer.copy(durChapterTime = 10),
            newer.copy(durChapterIndex = 2), newer.copy(durChapterIndex = 3, durChapterPos = 9)
        )) {
            val row = RestoreRow(unsafe, local)
            assertEquals(RestoreStatus.ROLLBACK, row.status)
            assertNull(row.change(false))
            assertEquals(unsafe, row.change(true)?.after)
        }
    }

    @Test fun evenForceCannotChooseMissingUnchangedOutOfRangeOrOpenBooks() {
        val rows = listOf(
            RestoreRow(newer, null) to RestoreStatus.MISSING,
            RestoreRow(before.copy(durChapterTime = 100), local) to RestoreStatus.UNCHANGED,
            RestoreRow(newer, local.copy(chapters = 4)) to RestoreStatus.OUT_OF_RANGE,
            RestoreRow(newer, local.copy(inUse = true)) to RestoreStatus.IN_USE
        )
        rows.forEach { (row, status) ->
            assertEquals(status, row.status)
            assertFalse(row.selectable)
            assertNull(row.change(true))
        }
        assertTrue(RestoreRow(newer, local.copy(chapters = 0)).selectable)
    }

    @Test fun previewDeduplicatesByNameAndAuthorAndCountsAllSkippedRows() {
        val shelf = Gson().toJson(listOf(newer, before, newer.copy(author = "其他"), null))
        val preview = ProgressRestore.preview(backup("bookshelf.json" to shelf)) {
            if (it.name == before.name && it.author == before.author) local else null
        }
        assertEquals(4, preview.total)
        assertEquals(listOf(RestoreStatus.NEWER, RestoreStatus.MISSING), preview.rows.map { it.status })
        assertEquals(listOf(newer), preview.rows.mapNotNull { it.change(false)?.after })
    }

    @Test fun restoreAndUndoRecheckShelfIdentityProgressAndReader() {
        val change = requireNotNull(RestoreRow(newer, local).change(false))
        assertTrue(change.stillApplies(local))
        assertFalse(change.stillApplies(local.copy(progress = before.copy(durChapterPos = 11))))
        assertFalse(change.stillApplies(local.copy(chapters = 3)))
        val applied = local.copy(progress = newer)
        val undo = change.reverse()
        assertEquals(before, undo.after)
        assertTrue(undo.stillApplies(applied))
        assertFalse(undo.stillApplies(null))
        assertFalse(undo.stillApplies(applied.copy(url = "file://reimported")))
        assertFalse(undo.stillApplies(applied.copy(inUse = true)))
        for (edited in listOf(
            newer.copy(durChapterIndex = 5), newer.copy(durChapterPos = 1),
            newer.copy(durChapterTime = 31), newer.copy(durChapterTitle = "新章节")
        )) assertFalse(undo.stillApplies(applied.copy(progress = edited)))
    }

    @Test fun singleMultipleAndSelectAllKeepRollbackExplicitAndNeverSelectMissingRows() {
        val safe = RestoreRow(newer, local)
        val other = local.copy(progress = before.copy(name = "丙"))
        val older = RestoreRow(newer.copy(name = "丙", durChapterTime = 1), other)
        val missing = RestoreRow(newer.copy(name = "丁"), null)
        val selection = RestoreSelection(listOf(safe, older, missing))
        assertEquals(setOf(safe), selection.selected)
        selection.toggle(older)
        selection.toggle(missing)
        assertEquals(setOf(safe, older), selection.selected)
        assertEquals(listOf(newer), selection.selected.mapNotNull { it.change(false)?.after })
        selection.toggle(safe)
        assertEquals(setOf(older), selection.selected)
        selection.toggleAll()
        assertTrue(selection.allSelected)
        assertEquals(setOf(safe, older), selection.selected)
        selection.toggleAll()
        assertTrue(selection.selected.isEmpty())
        assertFalse(RestoreSelection(listOf(missing)).canSelect)
    }

    @Test fun cancellingWhileParsingDoesNotPublishAPartialPreview() {
        val input = backup("bookshelf.json" to Gson().toJson(listOf(before, newer)))
        var count = 0
        val failure = runCatching {
            ProgressRestore.preview(input, {
                if (++count == 2) throw java.util.concurrent.CancellationException()
            }) { error("Should not access the shelf") }
        }.exceptionOrNull()
        assertTrue(failure is java.util.concurrent.CancellationException)
    }

    @Test fun snapshotSurvivesRestartAndNoOpButDoesNotKeepOlderRestores() {
        fun journal() = RestoreJournal(folder.root, Gson())
        val change = RestoreChange(local.url, before.copy(durChapterTime = 0, durChapterTitle = null), newer)
        assertNull(journal().read())
        journal().save(listOf(change))
        journal().save(emptyList())
        assertEquals(listOf(change), journal().read()?.changes)
        journal().save(listOf(change.reverse()))
        assertEquals(listOf(change.reverse()), journal().read()?.changes)
        journal().clear()
        assertNull(journal().read())
    }
}
