package io.legado.app.help.storage

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BookBackupCacheTest {
    @get:Rule val tmp = TemporaryFolder()
    private val file get() = File(tmp.root, "index.json")
    private val record = BookFileRecord("content://documents/42", "txt", "a".repeat(64), 8)
    private val source = BookFileStamp("content://documents/42/book.txt", 8, 1_700_000_000_000)
    private val remote = mapOf(record.fileName to record.size)
    private fun cache() = BookBackupCache(file, Gson())

    @Test fun onlyReuseStableSourcesWithFreshRemoteConfirmation() {
        cache().apply { remember(record, source, source); save() }
        val index = cache()
        val url = record.bookUrl
        assertEquals(record, index.lookup(url, "txt", source, remote))
        assertNull(index.lookup("content://documents/1", "txt", source, remote))
        assertNull(index.lookup(url, "pdf", source, remote))
        assertNull(index.lookup(url, "txt", source.copy(source = "other"), remote))
        assertNull(index.lookup(url, "txt", source.copy(modified = source.modified + 1), remote))
        assertNull(index.lookup(url, "txt", source.copy(size = 7), remote))
        assertNull(index.lookup(url, "txt", source, emptyMap()))
        assertNull(index.lookup(url, "txt", source, mapOf(record.fileName to 7L)))
    }

    @Test fun unstableSafMetadataAndChangesDuringReadDoNotCreateHits() {
        for (stamp in listOf(null, source.copy(modified = 0), source.copy(modified = Long.MAX_VALUE),
            source.copy(size = 0), source.copy(size = 1))) {
            cache().apply { remember(record, stamp, stamp); save() }
            assertNull(cache().lookup(record.bookUrl, "txt", stamp, remote))
        }
        cache().apply { remember(record, source, source.copy(modified = 10)); save() }
        assertNull(cache().lookup(record.bookUrl, "txt", source, remote))
    }

    @Test fun corruptIndexFallsBackToMeasurement() {
        cache().apply { remember(record.copy(sha256 = "../invalid"), source, source); save() }
        assertNull(cache().lookup(record.bookUrl, "txt", source, remote))
        for (broken in listOf("", "null", "[{}]", "[{", "[{\"record\":{}}]")) {
            file.writeText(broken)
            assertNull(cache().lookup(record.bookUrl, "txt", source, remote))
        }
    }
}
