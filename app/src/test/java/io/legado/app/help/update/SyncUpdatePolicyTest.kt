package io.legado.app.help.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncUpdatePolicyTest {

    private val validSha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private val otherSha256 = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
    private val validCert = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val otherCert = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

    @Test
    fun parseReleaseTag_acceptsValidBaselineCountingTags() {
        val tag3 = SyncUpdatePolicy.parseReleaseTag("sync-3.25.3")
        assertNotNull(tag3)
        assertEquals("sync-3.25.3", tag3!!.tagName)
        assertEquals(3L, tag3.buildNumber)
        assertEquals(20003L, tag3.versionCode)
        assertEquals("3.25-Sync.3", tag3.versionName)
        assertEquals("Legado-Sync-3.25.3.apk", tag3.apkFileName)
        assertEquals("Legado-Sync-3.25.3.apk.sha256", tag3.sha256FileName)

        val tag120 = SyncUpdatePolicy.parseReleaseTag("sync-3.25.120")
        assertNotNull(tag120)
        assertEquals(20120L, tag120!!.versionCode)
        assertEquals("3.25-Sync.120", tag120.versionName)
    }

    @Test
    fun parseReleaseTag_rejectsMalformedTags() {
        assertNull(SyncUpdatePolicy.parseReleaseTag(null))
        assertNull(SyncUpdatePolicy.parseReleaseTag(""))
        assertNull(SyncUpdatePolicy.parseReleaseTag("sync-3.25.0"))
        assertNull(SyncUpdatePolicy.parseReleaseTag("sync-3.25.03"))
        assertNull(SyncUpdatePolicy.parseReleaseTag("sync-3.25.-1"))
        assertNull(SyncUpdatePolicy.parseReleaseTag("sync-3.25.3-beta"))
        assertNull(SyncUpdatePolicy.parseReleaseTag("v3.25.3"))
        assertNull(SyncUpdatePolicy.parseReleaseTag("beta"))
        assertNull(SyncUpdatePolicy.parseReleaseTag(" sync-3.25.3 "))
    }

    @Test
    fun urlValidation_enforcesHttpsAndExactRepository() {
        assertTrue(SyncUpdatePolicy.isTrustedApiUrl(SyncUpdatePolicy.LATEST_RELEASE_API_URL))
        assertFalse(
            SyncUpdatePolicy.isTrustedApiUrl(
                "http://api.github.com/repos/lius-2573/legado-sync/releases/latest"
            )
        )
        assertFalse(
            SyncUpdatePolicy.isTrustedApiUrl(
                "https://api.github.com/repos/gedoor/legado/releases/latest"
            )
        )
        assertFalse(
            SyncUpdatePolicy.isTrustedApiUrl(
                "https://api.github.com/repos/lius-2573/legado-sync/releases/latest?foo=bar"
            )
        )

        val apkUrl =
            "https://github.com/lius-2573/legado-sync/releases/download/sync-3.25.3/Legado-Sync-3.25.3.apk"
        assertTrue(
            SyncUpdatePolicy.isTrustedAssetDownloadUrl(
                apkUrl,
                "sync-3.25.3",
                "Legado-Sync-3.25.3.apk"
            )
        )
        assertFalse(
            SyncUpdatePolicy.isTrustedAssetDownloadUrl(
                apkUrl.replace("https://", "http://"),
                "sync-3.25.3",
                "Legado-Sync-3.25.3.apk"
            )
        )
        assertFalse(
            SyncUpdatePolicy.isTrustedAssetDownloadUrl(
                "https://github.com/gedoor/legado/releases/download/sync-3.25.3/Legado-Sync-3.25.3.apk",
                "sync-3.25.3",
                "Legado-Sync-3.25.3.apk"
            )
        )
        assertFalse(
            SyncUpdatePolicy.isTrustedAssetDownloadUrl(
                "https://github.com/lius-2573/legado-sync/releases/download/sync-3.25.4/Legado-Sync-3.25.3.apk",
                "sync-3.25.3",
                "Legado-Sync-3.25.3.apk"
            )
        )
        assertFalse(
            SyncUpdatePolicy.isTrustedAssetDownloadUrl(
                "https://evil@github.com/lius-2573/legado-sync/releases/download/sync-3.25.3/Legado-Sync-3.25.3.apk",
                "sync-3.25.3",
                "Legado-Sync-3.25.3.apk"
            )
        )
    }

    @Test
    fun redirectUrlValidation_allowsOnlyTrustedHttpsGithubHosts() {
        assertTrue(
            SyncUpdatePolicy.isTrustedRedirectUrl(
                "https://objects.githubusercontent.com/github-production-release-asset-123/456?X-Amz-Signature=abc",
                "sync-3.25.3",
                "Legado-Sync-3.25.3.apk"
            )
        )
        assertTrue(
            SyncUpdatePolicy.isTrustedRedirectUrl(
                "https://release-assets.githubusercontent.com/github-production-release-asset-123/456?sig=1",
                "sync-3.25.3",
                "Legado-Sync-3.25.3.apk"
            )
        )
        assertFalse(
            SyncUpdatePolicy.isTrustedRedirectUrl(
                "http://objects.githubusercontent.com/github-production-release-asset-123/456",
                "sync-3.25.3",
                "Legado-Sync-3.25.3.apk"
            )
        )
        assertFalse(
            SyncUpdatePolicy.isTrustedRedirectUrl(
                "https://evil.example.com/Legado-Sync-3.25.3.apk",
                "sync-3.25.3",
                "Legado-Sync-3.25.3.apk"
            )
        )
        assertFalse(
            SyncUpdatePolicy.isTrustedRedirectUrl(
                "https://github.com/other/repo/releases/download/sync-3.25.3/Legado-Sync-3.25.3.apk",
                "sync-3.25.3",
                "Legado-Sync-3.25.3.apk"
            )
        )
    }

    @Test
    fun selectReleaseUpdate_acceptsValidNewerOfficialRelease() {
        val release = buildValidRelease(buildNumber = 4)
        val result = SyncUpdatePolicy.selectReleaseUpdate(release, currentVersionCode = 20003L)
        assertTrue(result is SyncUpdatePolicy.PolicyResult.Success)
        val parsed = (result as SyncUpdatePolicy.PolicyResult.Success).value
        assertEquals("sync-3.25.4", parsed.tag.tagName)
        assertEquals(20004L, parsed.tag.versionCode)
        assertEquals("3.25-Sync.4", parsed.tag.versionName)
        assertEquals(
            "https://github.com/lius-2573/legado-sync/releases/download/sync-3.25.4/Legado-Sync-3.25.4.apk",
            parsed.apkDownloadUrl
        )
        assertEquals(
            "https://github.com/lius-2573/legado-sync/releases/download/sync-3.25.4/Legado-Sync-3.25.4.apk.sha256",
            parsed.sha256DownloadUrl
        )
    }

    @Test
    fun selectReleaseUpdate_rejectsSameOrOlderDraftPrereleaseOrMissingAssets() {
        val same = SyncUpdatePolicy.selectReleaseUpdate(
            buildValidRelease(buildNumber = 3),
            currentVersionCode = 20003L
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.ALREADY_UP_TO_DATE,
            (same as SyncUpdatePolicy.PolicyResult.Failure).reason
        )

        val downgrade = SyncUpdatePolicy.selectReleaseUpdate(
            buildValidRelease(buildNumber = 3),
            currentVersionCode = 20005L
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.ALREADY_UP_TO_DATE,
            (downgrade as SyncUpdatePolicy.PolicyResult.Failure).reason
        )

        val prerelease = SyncUpdatePolicy.selectReleaseUpdate(
            buildValidRelease(buildNumber = 4, isPreRelease = true),
            currentVersionCode = 20003L
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.PRE_RELEASE_OR_DRAFT,
            (prerelease as SyncUpdatePolicy.PolicyResult.Failure).reason
        )

        val draft = SyncUpdatePolicy.selectReleaseUpdate(
            buildValidRelease(buildNumber = 4, draft = true),
            currentVersionCode = 20003L
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.PRE_RELEASE_OR_DRAFT,
            (draft as SyncUpdatePolicy.PolicyResult.Failure).reason
        )

        val missingSha = buildValidRelease(buildNumber = 4).copy(
            assets = buildValidRelease(buildNumber = 4).assets?.filter { it.name.endsWith(".apk") }
        )
        val missingShaResult = SyncUpdatePolicy.selectReleaseUpdate(missingSha, 20003L)
        assertEquals(
            SyncUpdatePolicy.FailureReason.MISSING_ASSET,
            (missingShaResult as SyncUpdatePolicy.PolicyResult.Failure).reason
        )

        val cleartextApk = buildValidRelease(buildNumber = 4).let { r ->
            r.copy(
                assets = r.assets?.map { asset ->
                    if (asset.name.endsWith(".apk")) {
                        asset.copy(apkUrl = asset.apkUrl.replace("https://", "http://"))
                    } else {
                        asset
                    }
                }
            )
        }
        val cleartextResult = SyncUpdatePolicy.selectReleaseUpdate(cleartextApk, 20003L)
        assertEquals(
            SyncUpdatePolicy.FailureReason.UNTRUSTED_URL,
            (cleartextResult as SyncUpdatePolicy.PolicyResult.Failure).reason
        )
    }

    @Test
    fun parseSha256Checksum_handlesStandardFormatsAndRejectsMismatches() {
        val bare = SyncUpdatePolicy.parseSha256Checksum(
            validSha256.uppercase(),
            "Legado-Sync-3.25.3.apk"
        )
        assertEquals(validSha256, (bare as SyncUpdatePolicy.PolicyResult.Success).value)

        val gnuText = SyncUpdatePolicy.parseSha256Checksum(
            "$validSha256  Legado-Sync-3.25.3.apk\n",
            "Legado-Sync-3.25.3.apk"
        )
        assertEquals(validSha256, (gnuText as SyncUpdatePolicy.PolicyResult.Success).value)

        val gnuBinaryWithPath = SyncUpdatePolicy.parseSha256Checksum(
            "$validSha256 *./dist/Legado-Sync-3.25.3.apk",
            "Legado-Sync-3.25.3.apk"
        )
        assertEquals(validSha256, (gnuBinaryWithPath as SyncUpdatePolicy.PolicyResult.Success).value)

        val multiLine = SyncUpdatePolicy.parseSha256Checksum(
            "$otherSha256  other.apk\n$validSha256  Legado-Sync-3.25.3.apk\n",
            "Legado-Sync-3.25.3.apk"
        )
        assertEquals(validSha256, (multiLine as SyncUpdatePolicy.PolicyResult.Success).value)

        val wrongName = SyncUpdatePolicy.parseSha256Checksum(
            "$validSha256  Legado-Sync-3.25.4.apk",
            "Legado-Sync-3.25.3.apk"
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.INVALID_SHA256_FILE,
            (wrongName as SyncUpdatePolicy.PolicyResult.Failure).reason
        )

        val malformed = SyncUpdatePolicy.parseSha256Checksum(
            "not-a-sha256",
            "Legado-Sync-3.25.3.apk"
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.INVALID_SHA256_FILE,
            (malformed as SyncUpdatePolicy.PolicyResult.Failure).reason
        )
    }

    @Test
    fun verifyDownloadedApk_enforcesSha256PackageCertificateAndVersionIncrement() {
        val baseInput = SyncUpdatePolicy.ApkVerificationInput(
            expectedSha256 = validSha256,
            actualSha256 = validSha256.uppercase(),
            expectedPackageName = "io.legado.app.sync.debug",
            apkPackageName = "io.legado.app.sync.debug",
            installedCertDigests = setOf(validCert),
            apkCertDigests = setOf(validCert.uppercase()),
            currentVersionCode = 20003L,
            expectedReleaseVersionCode = 20004L,
            apkVersionCode = 20004L
        )
        assertTrue(
            SyncUpdatePolicy.verifyDownloadedApk(baseInput) is SyncUpdatePolicy.PolicyResult.Success
        )

        val badHash = SyncUpdatePolicy.verifyDownloadedApk(
            baseInput.copy(actualSha256 = otherSha256)
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.SHA256_MISMATCH,
            (badHash as SyncUpdatePolicy.PolicyResult.Failure).reason
        )

        val badPkg = SyncUpdatePolicy.verifyDownloadedApk(
            baseInput.copy(apkPackageName = "io.legado.app.release")
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.PACKAGE_NAME_MISMATCH,
            (badPkg as SyncUpdatePolicy.PolicyResult.Failure).reason
        )

        val badCert = SyncUpdatePolicy.verifyDownloadedApk(
            baseInput.copy(apkCertDigests = setOf(otherCert))
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.SIGNATURE_MISMATCH,
            (badCert as SyncUpdatePolicy.PolicyResult.Failure).reason
        )

        val emptyCert = SyncUpdatePolicy.verifyDownloadedApk(
            baseInput.copy(apkCertDigests = emptySet())
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.SIGNATURE_MISMATCH,
            (emptyCert as SyncUpdatePolicy.PolicyResult.Failure).reason
        )

        val mismatchedCode = SyncUpdatePolicy.verifyDownloadedApk(
            baseInput.copy(apkVersionCode = 20005L)
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.VERSION_CODE_MISMATCH,
            (mismatchedCode as SyncUpdatePolicy.PolicyResult.Failure).reason
        )

        val notIncremented = SyncUpdatePolicy.verifyDownloadedApk(
            baseInput.copy(
                currentVersionCode = 20004L,
                expectedReleaseVersionCode = 20004L,
                apkVersionCode = 20004L
            )
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.VERSION_NOT_INCREMENTED,
            (notIncremented as SyncUpdatePolicy.PolicyResult.Failure).reason
        )

        val corrupt = SyncUpdatePolicy.verifyDownloadedApk(
            baseInput.copy(apkPackageName = null, apkVersionCode = null)
        )
        assertEquals(
            SyncUpdatePolicy.FailureReason.CORRUPT_APK,
            (corrupt as SyncUpdatePolicy.PolicyResult.Failure).reason
        )
    }

    private fun buildValidRelease(
        buildNumber: Long,
        isPreRelease: Boolean = false,
        draft: Boolean = false
    ): GithubRelease {
        val tag = "sync-3.25.$buildNumber"
        val apkName = "Legado-Sync-3.25.$buildNumber.apk"
        val shaName = "Legado-Sync-3.25.$buildNumber.apk.sha256"
        val baseDownload = "https://github.com/lius-2573/legado-sync/releases/download/$tag"
        return GithubRelease(
            assets = listOf(
                Asset(
                    apkUrl = "$baseDownload/$apkName",
                    contentType = "application/vnd.android.package-archive",
                    createdAt = "2026-12-21T00:00:00Z",
                    downloadCount = 1,
                    id = 1001L,
                    name = apkName,
                    state = "uploaded",
                    url = "https://api.github.com/repos/lius-2573/legado-sync/releases/assets/1001",
                    size = 30_000_000L
                ),
                Asset(
                    apkUrl = "$baseDownload/$shaName",
                    contentType = "text/plain",
                    createdAt = "2026-12-21T00:00:00Z",
                    downloadCount = 1,
                    id = 1002L,
                    name = shaName,
                    state = "uploaded",
                    url = "https://api.github.com/repos/lius-2573/legado-sync/releases/assets/1002",
                    size = 96L
                )
            ),
            body = "## Changes\n- Sync update",
            isPreRelease = isPreRelease,
            draft = draft,
            tagName = tag,
            htmlUrl = "https://github.com/lius-2573/legado-sync/releases/tag/$tag",
            name = "3.25-Sync.$buildNumber"
        )
    }
}
