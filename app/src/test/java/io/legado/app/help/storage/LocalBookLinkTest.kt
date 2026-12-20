package io.legado.app.help.storage

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class LocalBookLinkTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun onlyBooksInAllowedDirectoriesCanBeUploaded() {
        val restored = tmp.newFolder("localBooks")
        val shared = tmp.newFolder("shared")
        fun checkFile(file: File) = LocalBookLink.checkedFile(file, "txt", restored, listOf(shared))
        for (root in listOf(restored, shared)) {
            val book = File(root, "书.TXT").apply { writeText("text") }
            assertEquals(book.canonicalFile, checkFile(book))
        }
        val outside = tmp.newFile("private.txt")
        val restricted = File(shared, "Android/data/test.txt").apply { parentFile!!.mkdirs(); writeText("private") }
        val alias = File(shared, "alias.txt")
        Files.createSymbolicLink(alias.toPath(), outside.toPath())
        for (file in listOf(outside, alias, restricted, File(shared, "../private.txt"),
            File(shared, "other.json").apply { writeText("{}") }, File(shared, "missing.txt"))) {
            assertTrue(runCatching { checkFile(file) }.isFailure)
        }
    }
}
