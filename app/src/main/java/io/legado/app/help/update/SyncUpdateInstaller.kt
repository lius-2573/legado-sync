package io.legado.app.help.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import io.legado.app.BuildConfig
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.http.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Secure HTTPS-only GitHub Release client, APK downloader, integrity/signature verifier,
 * and system installer handoff for Legado Sync.
 */
object SyncUpdateInstaller {

    private const val UPDATE_CACHE_DIR = "sync_updates"
    private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    private const val BUFFER_SIZE = 16 * 1024
    private val downloadLock = Mutex()

    sealed class DownloadProgress {
        object FetchingChecksum : DownloadProgress()
        data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : DownloadProgress()
        object Verifying : DownloadProgress()
    }

    sealed class InstallPreparation {
        data class NeedsUnknownSourcesPermission(val settingsIntent: Intent) : InstallPreparation()
        data class Ready(val installIntent: Intent) : InstallPreparation()
    }

    data class VerifiedApk(
        val file: File,
        val sha256: String,
        val expectedVersionCode: Long
    )

    /**
     * Dedicated TLS-only OkHttpClient using system trust store and default strict hostname
     * verification. Never inherits the shared app client's unsafe SSL or cleartext settings.
     */
    private val baseSecureClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .connectionSpecs(
                listOf(
                    ConnectionSpec.MODERN_TLS,
                    ConnectionSpec.COMPATIBLE_TLS
                )
            )
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val apiClient: OkHttpClient by lazy {
        baseSecureClient.newBuilder()
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        baseSecureClient.newBuilder()
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.MINUTES)
            .build()
    }

    private fun userAgent(context: Context): String {
        val versionName = runCatching {
            getPackageInfoCompat(context.packageManager, context.packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { BuildConfig.VERSION_NAME }
        return "Legado-Sync/$versionName (${context.packageName})"
    }

    suspend fun fetchLatestReleaseJson(context: Context): String = withContext(Dispatchers.IO) {
        val apiUrl = SyncUpdatePolicy.LATEST_RELEASE_API_URL
        executeValidatedGet(
            context = context,
            client = apiClient,
            initialUrl = apiUrl,
            headers = mapOf(
                "Accept" to "application/vnd.github+json",
                "X-GitHub-Api-Version" to "2022-11-28",
                "User-Agent" to userAgent(context)
            ),
            initialValidator = { SyncUpdatePolicy.isTrustedApiUrl(it) },
            redirectValidator = { SyncUpdatePolicy.isTrustedApiUrl(it) }
        ).use { response ->
            if (!response.isSuccessful) {
                throw NoStackTraceException(httpErrorMessage(context, response.code))
            }
            val body = response.body?.string()
            if (body.isNullOrBlank()) {
                throw NoStackTraceException(context.getString(R.string.sync_update_error_empty_response))
            }
            body
        }
    }

    suspend fun downloadAndVerify(
        context: Context,
        updateInfo: AppUpdate.UpdateInfo,
        onProgress: (DownloadProgress) -> Unit
    ): VerifiedApk = downloadLock.withLock {
        downloadLocked(context, updateInfo, onProgress)
    }

    private suspend fun downloadLocked(
        context: Context,
        updateInfo: AppUpdate.UpdateInfo,
        onProgress: (DownloadProgress) -> Unit
    ): VerifiedApk = withContext(Dispatchers.IO) {
        val parsedTag = SyncUpdatePolicy.parseReleaseTag(updateInfo.tagName)
            ?: throw NoStackTraceException(context.getString(R.string.sync_update_error_invalid_release))
        if (!SyncUpdatePolicy.isTrustedAssetDownloadUrl(
                updateInfo.downloadUrl,
                parsedTag.tagName,
                parsedTag.apkFileName
            ) || !SyncUpdatePolicy.isTrustedAssetDownloadUrl(
                updateInfo.sha256Url,
                parsedTag.tagName,
                parsedTag.sha256FileName
            )
        ) {
            throw NoStackTraceException(context.getString(R.string.sync_update_error_untrusted_url))
        }

        onProgress(DownloadProgress.FetchingChecksum)
        val expectedSha256 = fetchExpectedSha256(context, updateInfo.sha256Url, parsedTag)

        val updateDir = File(context.cacheDir, UPDATE_CACHE_DIR).apply {
            if (!exists() && !mkdirs()) {
                throw NoStackTraceException(context.getString(R.string.sync_update_error_storage))
            }
        }
        val targetFile = File(updateDir, parsedTag.apkFileName)
        if (targetFile.isFile && targetFile.length() > 0L) {
            onProgress(DownloadProgress.Verifying)
            val cachedDigest = runCatching { computeFileSha256(targetFile) }.getOrNull()
            if (cachedDigest != null &&
                verifyApkFile(context, targetFile, expectedSha256, cachedDigest, parsedTag.versionCode)
                    is SyncUpdatePolicy.PolicyResult.Success
            ) {
                cleanupStaleFiles(updateDir, keepName = targetFile.name)
                return@withContext VerifiedApk(targetFile, expectedSha256, parsedTag.versionCode)
            }
            targetFile.delete()
        }

        cleanupStaleFiles(updateDir, keepName = null)

        val partFile = File(updateDir, "${parsedTag.apkFileName}.part")
        partFile.delete()

        val actualSha256 = try {
            downloadFileWithSha256(
                context = context,
                downloadUrl = updateInfo.downloadUrl,
                parsedTag = parsedTag,
                destFile = partFile,
                onProgress = onProgress
            )
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        }

        if (targetFile.exists() && !targetFile.delete()) {
            partFile.delete()
            throw NoStackTraceException(context.getString(R.string.sync_update_error_storage))
        }
        if (!partFile.renameTo(targetFile)) {
            partFile.delete()
            throw NoStackTraceException(context.getString(R.string.sync_update_error_storage))
        }

        onProgress(DownloadProgress.Verifying)
        val verification = verifyApkFile(
            context = context,
            apkFile = targetFile,
            expectedSha256 = expectedSha256,
            actualSha256 = actualSha256,
            expectedVersionCode = parsedTag.versionCode
        )
        if (verification is SyncUpdatePolicy.PolicyResult.Failure) {
            targetFile.delete()
            throw NoStackTraceException(mapFailureMessage(context, verification.reason))
        }

        VerifiedApk(targetFile, expectedSha256, parsedTag.versionCode)
    }

    suspend fun prepareInstall(
        context: Context,
        verifiedApk: VerifiedApk
    ): InstallPreparation = withContext(Dispatchers.IO) {
        if (!verifiedApk.file.isFile) {
            throw NoStackTraceException(context.getString(R.string.sync_update_error_file_missing))
        }
        val actualSha256 = computeFileSha256(verifiedApk.file)
        val recheck = verifyApkFile(
            context = context,
            apkFile = verifiedApk.file,
            expectedSha256 = verifiedApk.sha256,
            actualSha256 = actualSha256,
            expectedVersionCode = verifiedApk.expectedVersionCode
        )
        if (recheck is SyncUpdatePolicy.PolicyResult.Failure) {
            verifiedApk.file.delete()
            throw NoStackTraceException(mapFailureMessage(context, recheck.reason))
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            )
            return@withContext InstallPreparation.NeedsUnknownSourcesPermission(settingsIntent)
        }

        val apkUri = FileProvider.getUriForFile(context, AppConst.authority, verifiedApk.file)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (installIntent.resolveActivity(context.packageManager) == null) {
            throw NoStackTraceException(context.getString(R.string.sync_update_error_no_installer))
        }
        InstallPreparation.Ready(installIntent)
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
    }

    fun getInstalledVersionCode(context: Context): Long {
        val info = runCatching {
            getPackageInfoCompat(context.packageManager, context.packageName, 0)
        }.getOrNull() ?: return BuildConfig.VERSION_CODE.toLong()
        return getLongVersionCodeCompat(info)
    }

    fun mapFailureMessage(context: Context, reason: SyncUpdatePolicy.FailureReason): String {
        return when (reason) {
            SyncUpdatePolicy.FailureReason.ALREADY_UP_TO_DATE ->
                context.getString(R.string.sync_update_already_latest)
            SyncUpdatePolicy.FailureReason.PRE_RELEASE_OR_DRAFT,
            SyncUpdatePolicy.FailureReason.INVALID_RELEASE_METADATA ->
                context.getString(R.string.sync_update_error_invalid_release)
            SyncUpdatePolicy.FailureReason.MISSING_ASSET ->
                context.getString(R.string.sync_update_error_missing_asset)
            SyncUpdatePolicy.FailureReason.UNTRUSTED_URL ->
                context.getString(R.string.sync_update_error_untrusted_url)
            SyncUpdatePolicy.FailureReason.INVALID_SHA256_FILE ->
                context.getString(R.string.sync_update_error_invalid_sha256)
            SyncUpdatePolicy.FailureReason.SHA256_MISMATCH ->
                context.getString(R.string.sync_update_error_sha256_mismatch)
            SyncUpdatePolicy.FailureReason.CORRUPT_APK ->
                context.getString(R.string.sync_update_error_corrupt_apk)
            SyncUpdatePolicy.FailureReason.PACKAGE_NAME_MISMATCH ->
                context.getString(R.string.sync_update_error_package_mismatch)
            SyncUpdatePolicy.FailureReason.SIGNATURE_MISMATCH ->
                context.getString(R.string.sync_update_error_signature_mismatch)
            SyncUpdatePolicy.FailureReason.VERSION_CODE_MISMATCH,
            SyncUpdatePolicy.FailureReason.VERSION_NOT_INCREMENTED ->
                context.getString(R.string.sync_update_error_version_not_incremented)
        }
    }

    private suspend fun fetchExpectedSha256(
        context: Context,
        sha256Url: String,
        parsedTag: SyncUpdatePolicy.ParsedReleaseTag
    ): String {
        val rawText = executeValidatedGet(
            context = context,
            client = apiClient,
            initialUrl = sha256Url,
            headers = mapOf("User-Agent" to userAgent(context)),
            initialValidator = {
                SyncUpdatePolicy.isTrustedAssetDownloadUrl(
                    it,
                    parsedTag.tagName,
                    parsedTag.sha256FileName
                )
            },
            redirectValidator = {
                SyncUpdatePolicy.isTrustedRedirectUrl(
                    it,
                    parsedTag.tagName,
                    parsedTag.sha256FileName
                )
            }
        ).use { response ->
            if (!response.isSuccessful) {
                throw NoStackTraceException(httpErrorMessage(context, response.code))
            }
            val body = response.body
                ?: throw NoStackTraceException(context.getString(R.string.sync_update_error_invalid_sha256))
            val contentLength = body.contentLength()
            if (contentLength > SyncUpdatePolicy.MAX_SHA256_FILE_BYTES) {
                throw NoStackTraceException(context.getString(R.string.sync_update_error_invalid_sha256))
            }
            readLimitedUtf8(body.byteStream(), SyncUpdatePolicy.MAX_SHA256_FILE_BYTES)
        }

        return when (val parsed =
            SyncUpdatePolicy.parseSha256Checksum(rawText, parsedTag.apkFileName)) {
            is SyncUpdatePolicy.PolicyResult.Success -> parsed.value
            is SyncUpdatePolicy.PolicyResult.Failure ->
                throw NoStackTraceException(mapFailureMessage(context, parsed.reason))
        }
    }

    private suspend fun downloadFileWithSha256(
        context: Context,
        downloadUrl: String,
        parsedTag: SyncUpdatePolicy.ParsedReleaseTag,
        destFile: File,
        onProgress: (DownloadProgress) -> Unit
    ): String {
        return executeValidatedGet(
            context = context,
            client = downloadClient,
            initialUrl = downloadUrl,
            headers = mapOf("User-Agent" to userAgent(context)),
            initialValidator = {
                SyncUpdatePolicy.isTrustedAssetDownloadUrl(
                    it,
                    parsedTag.tagName,
                    parsedTag.apkFileName
                )
            },
            redirectValidator = {
                SyncUpdatePolicy.isTrustedRedirectUrl(
                    it,
                    parsedTag.tagName,
                    parsedTag.apkFileName
                )
            }
        ).use { response ->
            if (!response.isSuccessful) {
                throw NoStackTraceException(httpErrorMessage(context, response.code))
            }
            val body = response.body
                ?: throw NoStackTraceException(context.getString(R.string.sync_update_error_empty_response))
            val totalBytes = body.contentLength()
            if (totalBytes > SyncUpdatePolicy.MAX_APK_FILE_BYTES) {
                throw NoStackTraceException(context.getString(R.string.sync_update_error_file_too_large))
            }

            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(BUFFER_SIZE)
            var downloaded = 0L
            var lastNotifyMs = 0L

            onProgress(DownloadProgress.Downloading(0L, totalBytes))
            body.byteStream().use { input ->
                FileOutputStream(destFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        downloaded += read
                        if (downloaded > SyncUpdatePolicy.MAX_APK_FILE_BYTES) {
                            throw NoStackTraceException(
                                context.getString(R.string.sync_update_error_file_too_large)
                            )
                        }
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        val now = System.currentTimeMillis()
                        if (now - lastNotifyMs >= 100L) {
                            lastNotifyMs = now
                            onProgress(DownloadProgress.Downloading(downloaded, totalBytes))
                        }
                    }
                    output.flush()
                }
            }
            onProgress(DownloadProgress.Downloading(downloaded, if (totalBytes > 0L) totalBytes else downloaded))
            SyncUpdatePolicy.toHexLower(digest.digest())
        }
    }

    private suspend fun executeValidatedGet(
        context: Context,
        client: OkHttpClient,
        initialUrl: String,
        headers: Map<String, String>,
        initialValidator: (String) -> Boolean,
        redirectValidator: (String) -> Boolean
    ): Response {
        if (!initialValidator(initialUrl)) {
            throw NoStackTraceException(context.getString(R.string.sync_update_error_untrusted_url))
        }
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val reqBuilder = Request.Builder().url(currentUrl).get()
            if (redirects == 0) {
                headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            } else {
                headers["User-Agent"]?.let { reqBuilder.header("User-Agent", it) }
            }
            val response = try {
                client.newCall(reqBuilder.build()).await()
            } catch (e: IOException) {
                throw NoStackTraceException(
                    context.getString(
                        R.string.sync_update_error_network,
                        e.localizedMessage ?: e.javaClass.simpleName
                    )
                )
            }
            if (!response.isRedirect) {
                return response
            }
            val location = response.header("Location")
            val resolved = location?.let { response.request.url.resolve(it)?.toString() }
            response.close()
            if (resolved.isNullOrBlank() || !redirectValidator(resolved)) {
                throw NoStackTraceException(context.getString(R.string.sync_update_error_untrusted_url))
            }
            redirects++
            if (redirects > SyncUpdatePolicy.MAX_REDIRECTS) {
                throw NoStackTraceException(context.getString(R.string.sync_update_error_too_many_redirects))
            }
            currentUrl = resolved
        }
    }

    private fun verifyApkFile(
        context: Context,
        apkFile: File,
        expectedSha256: String,
        actualSha256: String,
        expectedVersionCode: Long
    ): SyncUpdatePolicy.PolicyResult<Unit> {
        val pm = context.packageManager
        val signingFlags = signingQueryFlags()
        val installedInfo = runCatching {
            getPackageInfoCompat(pm, context.packageName, signingFlags)
        }.getOrNull()
        val archiveInfo = runCatching {
            getPackageArchiveInfoCompat(pm, apkFile.absolutePath, signingFlags)
        }.getOrNull()

        val installedCerts = installedInfo?.let { extractSigningCertDigests(it) }.orEmpty()
        val archiveCerts = archiveInfo?.let { extractSigningCertDigests(it) }.orEmpty()
        val currentVersionCode = installedInfo?.let { getLongVersionCodeCompat(it) }
            ?: BuildConfig.VERSION_CODE.toLong()
        val apkVersionCode = archiveInfo?.let { getLongVersionCodeCompat(it) }

        return SyncUpdatePolicy.verifyDownloadedApk(
            SyncUpdatePolicy.ApkVerificationInput(
                expectedSha256 = expectedSha256,
                actualSha256 = actualSha256,
                expectedPackageName = context.packageName,
                apkPackageName = archiveInfo?.packageName,
                installedCertDigests = installedCerts,
                apkCertDigests = archiveCerts,
                currentVersionCode = currentVersionCode,
                expectedReleaseVersionCode = expectedVersionCode,
                apkVersionCode = apkVersionCode
            )
        )
    }

    private fun signingQueryFlags(): Int {
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }
    }

    private fun getPackageInfoCompat(
        pm: PackageManager,
        packageName: String,
        flags: Int
    ): PackageInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, flags)
        }
    }

    private fun getPackageArchiveInfoCompat(
        pm: PackageManager,
        archivePath: String,
        flags: Int
    ): PackageInfo? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(archivePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(archivePath, flags)
        }
    }

    private fun getLongVersionCodeCompat(packageInfo: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            packageInfo.versionCode.toLong()
        }
    }

    private fun extractSigningCertDigests(packageInfo: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = packageInfo.signingInfo
            val modern = if (signingInfo != null) {
                if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.apkContentsSigners ?: signingInfo.signingCertificateHistory
                }
            } else {
                null
            }
            if (!modern.isNullOrEmpty()) {
                modern
            } else {
                @Suppress("DEPRECATION")
                packageInfo.signatures
            }
        } else {
            @Suppress("DEPRECATION")
            packageInfo.signatures
        }
        if (signatures.isNullOrEmpty()) return emptySet()
        return signatures.mapNotNull { sig ->
            sig?.toByteArray()?.let { SyncUpdatePolicy.sha256Hex(it) }
        }.toSet()
    }

    private fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return SyncUpdatePolicy.toHexLower(digest.digest())
    }

    private fun readLimitedUtf8(input: java.io.InputStream, maxBytes: Long): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(2048)
        var total = 0L
        input.use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw NoStackTraceException("Checksum file too large")
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun cleanupStaleFiles(dir: File, keepName: String?) {
        dir.listFiles()?.forEach { file ->
            if (file.name != keepName) {
                file.delete()
            }
        }
    }

    private fun httpErrorMessage(context: Context, code: Int): String {
        return when (code) {
            403, 429 -> context.getString(R.string.sync_update_error_rate_limited, code)
            404 -> context.getString(R.string.sync_update_error_release_not_found)
            else -> context.getString(R.string.sync_update_error_http, code)
        }
    }
}
