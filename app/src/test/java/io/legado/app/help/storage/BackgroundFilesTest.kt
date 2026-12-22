package io.legado.app.help.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class BackgroundFilesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val directory get() = File(tmp.root.canonicalFile, "bg")

    @Test fun onlySafeImageNamesCanBecomeLocalOrRemoteChildren() {
        assertEquals("夜 空.JPG", BackgroundFiles.name("/other/device/bg/夜 空.JPG"))
        assertEquals("one.webp", BackgroundFiles.name("one.webp"))
        for (name in listOf("", "..", "../a.png", "/x/../a.png", "x/a.png", "x\\a.png", "a%2fb.png",
            "a#b.png", "a?b.png", "a\u0000.png", ".hidden.png", "https://evil/a.png", "config.xml")) {
            assertNull(name, BackgroundFiles.name(name))
        }
        assertTrue(runCatching { BackgroundFiles.target(directory, "/absolute/a.png") }.isFailure)
    }

    @Test fun symlinkedDirectoryOrFileIsRejectedBeforeWriting() = runBlocking {
        val elsewhere = tmp.newFolder("outside")
        val alias = File(tmp.root, "alias")
        Files.createSymbolicLink(alias.toPath(), elsewhere.toPath())
        assertTrue(directory.mkdir())
        val existing = File(elsewhere, "a.png").apply { writeText("important") }
        Files.createSymbolicLink(File(directory, "a.png").toPath(), existing.toPath())
        for (root in listOf(directory, alias)) {
            var called = false
            assertTrue(runCatching {
                BackgroundFiles.install(root, "a.png", 1, { true }) { called = true; "x".byteInputStream() }
            }.isFailure)
            assertFalse(called)
        }
        assertEquals("important", existing.readText())
    }

    @Test fun downloadsOnlyMissingFilesAndDoesNotClobberConcurrentAdditions() = runBlocking {
        val file = File(directory, "a.png")
        BackgroundFiles.install(directory, file.name, 4, { it.readText() == "data" }) { "data".byteInputStream() }
        BackgroundFiles.install(directory, file.name, 4, { true }) { error("not expected") }
        assertEquals("data", file.readText())
        val concurrent = File(directory, "b.png")
        BackgroundFiles.install(directory, concurrent.name, 0, { true }) {
            concurrent.writeText("local")
            "remote".byteInputStream()
        }
        assertEquals("local", concurrent.readText())
        assertEquals(2, directory.listFiles()!!.size)
    }

    @Test fun truncatedInvalidOversizedAndCancelledDownloadsLeaveNoPartials() = runBlocking {
        for (length in listOf(1L, 3L, 5L, Long.MAX_VALUE)) {
            assertTrue(runCatching {
                BackgroundFiles.install(directory, "file.png", length, { false }) { "bad".byteInputStream() }
            }.isFailure)
        }
        val result = runCatching {
            BackgroundFiles.install(directory, "file.png", 0, { true }) { throw CancellationException() }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(0, directory.listFiles()!!.size)
    }
}
