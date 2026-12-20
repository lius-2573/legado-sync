package io.legado.app.help.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BookFileRecordTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun contentNotSourcePathDeterminesFileName() = runBlocking {
        val a = BookFileRecord.measure("content://old/a", "txt", "abc".byteInputStream())
        val b = BookFileRecord.measure("/storage/b", "txt", "abc".byteInputStream())
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad.txt", a.fileName)
        assertEquals(a.fileName, b.fileName)
        assertFalse(a.matches("def".byteInputStream()))
    }

    @Test fun restoreReusesVerifiedFilesOffline() = runBlocking {
        val record = BookFileRecord.measure("a", "epub", "book".byteInputStream())
        val saved = record.install(tmp.root) { "book".byteInputStream() }
        assertEquals(saved, record.install(tmp.root) { error("network not expected") })
        assertEquals("book", saved.readText())
    }

    @Test fun failedDownloadDoesNotReplaceFileOrLeavePartialData() = runBlocking {
        val record = BookFileRecord.measure("a", "txt", "good".byteInputStream())
        val target = File(tmp.root, record.fileName).apply { writeText("old") }
        for (body in listOf("", "bad", "oops", "large")) {
            assertTrue(runCatching { record.install(tmp.root) { body.byteInputStream() } }.isFailure)
            assertEquals("old", target.readText())
            assertEquals(1, tmp.root.listFiles()!!.size)
        }
    }

    @Test fun invalidManifestRejectedBeforeNetworkOrFileCreation() = runBlocking {
        val record = BookFileRecord.measure("a", "txt", "book".byteInputStream())
        for (bad in listOf(record.copy(sha256 = "../evil"), record.copy(extension = "../bad"),
            record.copy(size = Long.MAX_VALUE), record.copy(size = 0))) {
            var called = false
            assertTrue(runCatching { bad.install(tmp.root) { called = true; "book".byteInputStream() } }.isFailure)
            assertFalse(called)
        }
        assertEquals(0, tmp.root.listFiles()!!.size)
    }
}
