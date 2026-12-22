package io.legado.app.help.storage

import io.legado.app.constant.PreferKey
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupSafetyTest {
    @get:Rule val tmp = TemporaryFolder()
    private val prefs = mapOf(PreferKey.webDavPassword to "secret", PreferKey.webDavAccount to "account",
        PreferKey.webDavUrl to "https://example.org", PreferKey.webDavDir to "books", "other" to 42)

    @Test fun syncSettingsAreLocalEvenWhenReadingAnOldArchive() {
        for (key in listOf(PreferKey.syncBookProgress, PreferKey.timedProgressSync,
            PreferKey.progressIntervalSeconds, "syncDevice_uuid", "syncDevice_label")) {
            assertFalse(BackupConfig.keyIsNotIgnore(key))
        }
        assertTrue(BackupConfig.keyIsNotIgnore(PreferKey.webDavPassword))
    }

    @Test fun missingPasswordAndEncryptionFailureNeverExposeSecrets() {
        for (password in listOf(null, "", "  ", "configured")) {
            var attempts = 0
            val secrets = BackupSecrets(password) { _, value -> attempts++; error(value) }
            assertNull(secrets.protect("server secret"))
            assertEquals(mapOf("other" to 42), secrets.preferences(prefs))
            assertTrue(secrets.skipped)
            assertEquals(if (password.isNullOrBlank()) 0 else 2, attempts)
        }
    }

    @Test fun encryptedBackupsPreserveNonSecretValuesAndDoNotSwallowCancellation() {
        val secrets = BackupSecrets("local") { key, _ -> assertEquals("local", key); "encrypted" }
        assertEquals(prefs + (PreferKey.webDavPassword to "encrypted"), secrets.preferences(prefs))
        assertEquals("encrypted", secrets.protect("server secret"))
        assertFalse(secrets.skipped)
        val cancelled = BackupSecrets("key") { _, _ -> throw CancellationException() }
        assertThrows(CancellationException::class.java) { cancelled.preferences(prefs) }
    }

    @Test fun davRestoreDoesNotMixEndpointsOrPasswordsAfterAnError() {
        assertNull(BackupSecrets.restoreDav(prefs) { error("bad key") })
        assertNull(BackupSecrets.restoreDav(prefs) { it })
        assertNull(BackupSecrets.restoreDav(prefs - PreferKey.webDavAccount) { "pw" })
        assertNull(BackupSecrets.restoreDav(prefs + (PreferKey.webDavUrl to 12)) { "pw" })
        val result = BackupSecrets.restoreDav(prefs - PreferKey.webDavDir) { "decrypted" }!!
        assertEquals(BackupSecrets.davKeys, result.keys)
        assertEquals("decrypted", result[PreferKey.webDavPassword])
        assertEquals("https://example.org", result[PreferKey.webDavUrl])
        assertNull(result[PreferKey.webDavDir])
    }

    @Test fun partialWritePreservesMostRecentLocalArchive() {
        val archive = tmp.newFile("backup.zip").apply { writeText("good") }
        assertTrue(runCatching {
            archive.replaceFromTemp { it.writeText("partial"); error("disk full") }
        }.isFailure)
        assertEquals("good", archive.readText())
        archive.replaceFromTemp { it.writeText("new") }
        assertEquals("new", archive.readText())
        assertEquals(1, tmp.root.listFiles()!!.size)
    }
}
