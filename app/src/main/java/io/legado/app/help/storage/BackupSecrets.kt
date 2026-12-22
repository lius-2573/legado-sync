package io.legado.app.help.storage

import io.legado.app.constant.PreferKey
import kotlinx.coroutines.CancellationException

/** New archives never use the legacy empty key or substitute plaintext for failed encryption. */
internal class BackupSecrets(
    private val password: String?,
    private val encrypt: (password: String, value: String) -> String
) {
    var skipped = false
        private set

    fun protect(value: String): String? {
        if (!password.isNullOrBlank()) {
            try {
                val result = encrypt(password, value)
                if (result.isNotBlank() && result != value) return result
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Crypto errors may contain the input. Report only a generic, localized warning.
            }
        }
        skipped = true
        return null
    }

    fun preferences(values: Map<String, *>): Map<String, *> {
        val secret = values[PreferKey.webDavPassword] as? String
        val encrypted = secret?.takeIf { it.isNotEmpty() }?.let(::protect)
        if (encrypted != null) return values + (PreferKey.webDavPassword to encrypted)

        // Never restore another server's address alongside a password already on the device.
        if (password.isNullOrBlank() && davKeys.any { !(values[it] as? String).isNullOrBlank() }) {
            skipped = true
        }
        return values - davKeys
    }

    companion object {
        val davKeys = setOf(PreferKey.webDavPassword, PreferKey.webDavAccount,
            PreferKey.webDavUrl, PreferKey.webDavDir)

        /** A missing URL/dir means the archived account used the app defaults, not the local ones. */
        fun restoreDav(values: Map<String, *>, decrypt: (String) -> String): Map<String, String?>? {
            if (davKeys.any { it in values && values[it] !is String }) return null
            val encrypted = values[PreferKey.webDavPassword] as? String
            if (encrypted.isNullOrBlank() || (values[PreferKey.webDavAccount] as? String).isNullOrBlank()) return null
            val secret = try {
                decrypt(encrypted)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return null
            }
            if (secret.isBlank() || secret == encrypted || '\uFFFD' in secret) return null
            return davKeys.associateWith { if (it == PreferKey.webDavPassword) secret else values[it] as? String }
        }
    }
}
