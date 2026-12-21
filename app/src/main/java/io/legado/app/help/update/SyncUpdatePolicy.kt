package io.legado.app.help.update

import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure JVM policy & validation logic for Legado Sync in-app GitHub Releases updates.
 *
 * Release contract:
 * - Repository: github.com/lius-2573/legado-sync
 * - Official latest API: https://api.github.com/repos/lius-2573/legado-sync/releases/latest
 * - Tag: sync-3.25.<N> (positive integer N)
 * - APK asset: Legado-Sync-3.25.<N>.apk
 * - Checksum asset: Legado-Sync-3.25.<N>.apk.sha256
 * - versionCode = 20000 + N
 * - versionName = 3.25-Sync.<N>
 */
object SyncUpdatePolicy {

    const val REPO_OWNER = "lius-2573"
    const val REPO_NAME = "legado-sync"
    const val REPO_SLUG = "$REPO_OWNER/$REPO_NAME"

    const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/$REPO_SLUG/releases/latest"
    const val RELEASES_PAGE_URL =
        "https://github.com/$REPO_SLUG/releases/latest"

    const val VERSION_CODE_BASE = 20000L
    const val TAG_PREFIX = "sync-3.25."
    const val VERSION_NAME_PREFIX = "3.25-Sync."
    const val APK_PREFIX = "Legado-Sync-3.25."
    const val APK_SUFFIX = ".apk"
    const val SHA256_SUFFIX = ".apk.sha256"

    const val MAX_REDIRECTS = 5
    const val MAX_SHA256_FILE_BYTES = 8L * 1024L
    const val MAX_APK_FILE_BYTES = 300L * 1024L * 1024L

    private val TAG_REGEX = Regex("^sync-3\\.25\\.([1-9][0-9]*)$")
    private val SHA256_LINE_REGEX = Regex("^([0-9a-fA-F]{64})(?:[ \\t]+\\*?(.+))?$")
    private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

    private val TRUSTED_DOWNLOAD_REDIRECT_HOSTS = setOf(
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )

    enum class FailureReason {
        ALREADY_UP_TO_DATE,
        PRE_RELEASE_OR_DRAFT,
        INVALID_RELEASE_METADATA,
        MISSING_ASSET,
        UNTRUSTED_URL,
        INVALID_SHA256_FILE,
        SHA256_MISMATCH,
        CORRUPT_APK,
        PACKAGE_NAME_MISMATCH,
        SIGNATURE_MISMATCH,
        VERSION_CODE_MISMATCH,
        VERSION_NOT_INCREMENTED
    }

    sealed class PolicyResult<out T> {
        data class Success<T>(val value: T) : PolicyResult<T>()
        data class Failure(val reason: FailureReason, val detail: String) : PolicyResult<Nothing>()
    }

    data class ParsedReleaseTag(
        val tagName: String,
        val buildNumber: Long,
        val versionCode: Long,
        val versionName: String,
        val apkFileName: String,
        val sha256FileName: String
    )

    data class ParsedRelease(
        val tag: ParsedReleaseTag,
        val releaseNotes: String,
        val apkDownloadUrl: String,
        val sha256DownloadUrl: String,
        val releasePageUrl: String,
        val apkSize: Long
    )

    data class ApkVerificationInput(
        val expectedSha256: String,
        val actualSha256: String,
        val expectedPackageName: String,
        val apkPackageName: String?,
        val installedCertDigests: Set<String>,
        val apkCertDigests: Set<String>,
        val currentVersionCode: Long,
        val expectedReleaseVersionCode: Long,
        val apkVersionCode: Long?
    )

    fun parseReleaseTag(tagName: String?): ParsedReleaseTag? {
        if (tagName.isNullOrEmpty()) return null
        val match = TAG_REGEX.matchEntire(tagName) ?: return null
        val buildNumber = match.groupValues[1].toLongOrNull() ?: return null
        if (buildNumber <= 0L || buildNumber > Int.MAX_VALUE.toLong() - VERSION_CODE_BASE) {
            return null
        }
        val versionCode = VERSION_CODE_BASE + buildNumber
        return ParsedReleaseTag(
            tagName = tagName,
            buildNumber = buildNumber,
            versionCode = versionCode,
            versionName = "$VERSION_NAME_PREFIX$buildNumber",
            apkFileName = "$APK_PREFIX$buildNumber$APK_SUFFIX",
            sha256FileName = "$APK_PREFIX$buildNumber$SHA256_SUFFIX"
        )
    }

    fun isTrustedApiUrl(url: String?): Boolean {
        val uri = parseHttpsUri(url) ?: return false
        if (!uri.host.equals("api.github.com", ignoreCase = true)) return false
        val expectedPath = "/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
        return uri.rawPath == expectedPath &&
            uri.path == expectedPath &&
            uri.rawQuery == null &&
            uri.rawFragment == null
    }

    fun isTrustedAssetDownloadUrl(
        url: String?,
        expectedTag: String,
        expectedFileName: String
    ): Boolean {
        if (expectedTag.isEmpty() || expectedFileName.isEmpty()) return false
        if (hasSuspiciousPathSegment(expectedTag) || hasSuspiciousPathSegment(expectedFileName)) {
            return false
        }
        val uri = parseHttpsUri(url) ?: return false
        if (!uri.host.equals("github.com", ignoreCase = true)) return false
        val expectedPath = "/$REPO_OWNER/$REPO_NAME/releases/download/$expectedTag/$expectedFileName"
        return uri.rawPath == expectedPath &&
            uri.path == expectedPath &&
            uri.rawQuery == null &&
            uri.rawFragment == null
    }

    fun isTrustedRedirectUrl(
        url: String?,
        expectedTag: String,
        expectedFileName: String
    ): Boolean {
        val uri = parseHttpsUri(url) ?: return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (host == "github.com") {
            return isTrustedAssetDownloadUrl(url, expectedTag, expectedFileName)
        }
        if (host !in TRUSTED_DOWNLOAD_REDIRECT_HOSTS) {
            return false
        }
        val rawPath = uri.rawPath ?: return false
        if (rawPath.isBlank() || !rawPath.startsWith("/")) return false
        return !hasSuspiciousEncodedPath(rawPath)
    }

    fun isTrustedReleasePageUrl(url: String?, expectedTag: String): Boolean {
        if (expectedTag.isEmpty() || hasSuspiciousPathSegment(expectedTag)) return false
        val uri = parseHttpsUri(url) ?: return false
        if (!uri.host.equals("github.com", ignoreCase = true)) return false
        val expectedPath = "/$REPO_OWNER/$REPO_NAME/releases/tag/$expectedTag"
        return uri.rawPath == expectedPath &&
            uri.path == expectedPath &&
            uri.rawQuery == null &&
            uri.rawFragment == null
    }

    fun selectReleaseUpdate(
        release: GithubRelease,
        currentVersionCode: Long
    ): PolicyResult<ParsedRelease> {
        if (release.draft || release.isPreRelease) {
            return PolicyResult.Failure(
                FailureReason.PRE_RELEASE_OR_DRAFT,
                "Release is draft or prerelease"
            )
        }
        val parsedTag = parseReleaseTag(release.tagName)
            ?: return PolicyResult.Failure(
                FailureReason.INVALID_RELEASE_METADATA,
                "Invalid release tag: ${release.tagName}"
            )
        if (parsedTag.versionCode <= currentVersionCode) {
            return PolicyResult.Failure(
                FailureReason.ALREADY_UP_TO_DATE,
                "Current versionCode=$currentVersionCode >= release versionCode=${parsedTag.versionCode}"
            )
        }
        val assets = release.assets
            ?: return PolicyResult.Failure(
                FailureReason.MISSING_ASSET,
                "Release has no assets"
            )
        val apkAsset = assets.firstOrNull {
            it.name == parsedTag.apkFileName && isAssetUploaded(it.state)
        } ?: return PolicyResult.Failure(
            FailureReason.MISSING_ASSET,
            "Missing APK asset: ${parsedTag.apkFileName}"
        )
        val sha256Asset = assets.firstOrNull {
            it.name == parsedTag.sha256FileName && isAssetUploaded(it.state)
        } ?: return PolicyResult.Failure(
            FailureReason.MISSING_ASSET,
            "Missing SHA-256 asset: ${parsedTag.sha256FileName}"
        )
        if (!isTrustedAssetDownloadUrl(apkAsset.apkUrl, parsedTag.tagName, parsedTag.apkFileName)) {
            return PolicyResult.Failure(
                FailureReason.UNTRUSTED_URL,
                "Untrusted APK download URL: ${apkAsset.apkUrl}"
            )
        }
        if (!isTrustedAssetDownloadUrl(
                sha256Asset.apkUrl,
                parsedTag.tagName,
                parsedTag.sha256FileName
            )
        ) {
            return PolicyResult.Failure(
                FailureReason.UNTRUSTED_URL,
                "Untrusted SHA-256 download URL: ${sha256Asset.apkUrl}"
            )
        }
        val releasePageUrl = if (isTrustedReleasePageUrl(release.htmlUrl, parsedTag.tagName)) {
            release.htmlUrl!!
        } else {
            "https://github.com/$REPO_SLUG/releases/tag/${parsedTag.tagName}"
        }
        return PolicyResult.Success(
            ParsedRelease(
                tag = parsedTag,
                releaseNotes = release.body?.trim().orEmpty(),
                apkDownloadUrl = apkAsset.apkUrl,
                sha256DownloadUrl = sha256Asset.apkUrl,
                releasePageUrl = releasePageUrl,
                apkSize = apkAsset.size
            )
        )
    }

    fun parseSha256Checksum(content: String, expectedFileName: String): PolicyResult<String> {
        val cleaned = content.removePrefix("\uFEFF")
        val lines = cleaned.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (lines.isEmpty()) {
            return PolicyResult.Failure(
                FailureReason.INVALID_SHA256_FILE,
                "Checksum file is empty"
            )
        }
        if (lines.size == 1) {
            val match = SHA256_LINE_REGEX.matchEntire(lines[0])
                ?: return PolicyResult.Failure(
                    FailureReason.INVALID_SHA256_FILE,
                    "Malformed SHA-256 line"
                )
            val hash = match.groupValues[1].lowercase(Locale.ROOT)
            val listedFile = match.groupValues[2].trim()
            if (listedFile.isNotEmpty()) {
                val baseName = extractBaseName(listedFile)
                if (baseName != expectedFileName) {
                    return PolicyResult.Failure(
                        FailureReason.INVALID_SHA256_FILE,
                        "Checksum filename mismatch: $listedFile"
                    )
                }
            }
            return PolicyResult.Success(hash)
        }
        val matchedHashes = linkedSetOf<String>()
        for (line in lines) {
            val match = SHA256_LINE_REGEX.matchEntire(line) ?: continue
            val listedFile = match.groupValues[2].trim()
            if (listedFile.isNotEmpty() && extractBaseName(listedFile) == expectedFileName) {
                matchedHashes.add(match.groupValues[1].lowercase(Locale.ROOT))
            }
        }
        return when (matchedHashes.size) {
            1 -> PolicyResult.Success(matchedHashes.first())
            0 -> PolicyResult.Failure(
                FailureReason.INVALID_SHA256_FILE,
                "No checksum entry found for $expectedFileName"
            )
            else -> PolicyResult.Failure(
                FailureReason.INVALID_SHA256_FILE,
                "Conflicting checksum entries for $expectedFileName"
            )
        }
    }

    fun verifyDownloadedApk(input: ApkVerificationInput): PolicyResult<Unit> {
        if (!SHA256_HEX_REGEX.matches(input.expectedSha256) ||
            !SHA256_HEX_REGEX.matches(input.actualSha256)
        ) {
            return PolicyResult.Failure(
                FailureReason.SHA256_MISMATCH,
                "Invalid SHA-256 digest format"
            )
        }
        val expectedBytes = input.expectedSha256.lowercase(Locale.ROOT).toByteArray(Charsets.US_ASCII)
        val actualBytes = input.actualSha256.lowercase(Locale.ROOT).toByteArray(Charsets.US_ASCII)
        if (!MessageDigest.isEqual(expectedBytes, actualBytes)) {
            return PolicyResult.Failure(
                FailureReason.SHA256_MISMATCH,
                "APK SHA-256 mismatch"
            )
        }
        val apkPackageName = input.apkPackageName
        val apkVersionCode = input.apkVersionCode
        if (apkPackageName.isNullOrBlank() || apkVersionCode == null) {
            return PolicyResult.Failure(
                FailureReason.CORRUPT_APK,
                "Unable to parse APK metadata"
            )
        }
        if (apkPackageName != input.expectedPackageName) {
            return PolicyResult.Failure(
                FailureReason.PACKAGE_NAME_MISMATCH,
                "Package mismatch: expected=${input.expectedPackageName}, actual=$apkPackageName"
            )
        }
        val normalizedInstalled = input.installedCertDigests
            .map { it.lowercase(Locale.ROOT) }
            .filter { SHA256_HEX_REGEX.matches(it) }
            .toSet()
        val normalizedApk = input.apkCertDigests
            .map { it.lowercase(Locale.ROOT) }
            .filter { SHA256_HEX_REGEX.matches(it) }
            .toSet()
        if (normalizedInstalled.isEmpty() ||
            normalizedApk.isEmpty() ||
            normalizedInstalled != normalizedApk
        ) {
            return PolicyResult.Failure(
                FailureReason.SIGNATURE_MISMATCH,
                "Signing certificate mismatch"
            )
        }
        if (apkVersionCode != input.expectedReleaseVersionCode) {
            return PolicyResult.Failure(
                FailureReason.VERSION_CODE_MISMATCH,
                "APK versionCode=$apkVersionCode != expected=${input.expectedReleaseVersionCode}"
            )
        }
        if (apkVersionCode <= input.currentVersionCode) {
            return PolicyResult.Failure(
                FailureReason.VERSION_NOT_INCREMENTED,
                "APK versionCode=$apkVersionCode <= current=${input.currentVersionCode}"
            )
        }
        return PolicyResult.Success(Unit)
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return toHexLower(digest)
    }

    fun toHexLower(bytes: ByteArray): String {
        val hexChars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hexChars[i * 2] = digits[v ushr 4]
            hexChars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hexChars)
    }

    private fun isAssetUploaded(state: String?): Boolean {
        return state.isNullOrBlank() || state == "uploaded"
    }

    private fun extractBaseName(path: String): String {
        val normalized = path.removePrefix("./").replace('\\', '/')
        return normalized.substringAfterLast('/')
    }

    private fun parseHttpsUri(url: String?): URI? {
        if (url.isNullOrBlank()) return null
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.userInfo != null) return null
        if (uri.host.isNullOrBlank()) return null
        if (uri.port != -1 && uri.port != 443) return null
        return uri
    }

    private fun hasSuspiciousPathSegment(value: String): Boolean {
        return value.contains('/') ||
            value.contains('\\') ||
            value.contains("..") ||
            value.contains('%') ||
            value.contains('?') ||
            value.contains('#')
    }

    private fun hasSuspiciousEncodedPath(rawPath: String): Boolean {
        val lower = rawPath.lowercase(Locale.ROOT)
        return lower.contains("..") ||
            lower.contains("%2e") ||
            lower.contains("%5c") ||
            lower.contains('\\')
    }
}
