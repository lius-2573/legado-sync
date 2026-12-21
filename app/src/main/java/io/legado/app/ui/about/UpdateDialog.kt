package io.legado.app.ui.about

import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.constant.AppConst
import io.legado.app.databinding.DialogUpdateBinding
import io.legado.app.help.update.AppUpdate
import io.legado.app.help.update.SyncUpdateInstaller
import io.legado.app.help.update.SyncUpdatePolicy
import io.legado.app.help.update.SyncUpdatePrefs
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.accentColor
import io.legado.app.lib.theme.primaryColor
import io.legado.app.utils.setLayout
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.noties.markwon.Markwon
import io.noties.markwon.ext.tables.TablePlugin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class UpdateDialog() : BaseDialogFragment(R.layout.dialog_update) {

    companion object {
        const val TAG = "sync_update_dialog"

        private const val ARG_TAG_NAME = "newVersion"
        private const val ARG_VERSION_NAME = "versionName"
        private const val ARG_VERSION_CODE = "versionCode"
        private const val ARG_UPDATE_BODY = "updateBody"
        private const val ARG_URL = "url"
        private const val ARG_NAME = "name"
        private const val ARG_SHA256_URL = "sha256Url"
        private const val ARG_SHA256_NAME = "sha256Name"
        private const val ARG_RELEASE_PAGE_URL = "releasePageUrl"
        private const val ARG_APK_SIZE = "apkSize"
        private const val ARG_FROM_STARTUP = "fromStartup"
    }

    constructor(
        updateInfo: AppUpdate.UpdateInfo,
        fromStartup: Boolean = false
    ) : this() {
        arguments = Bundle().apply {
            putString(ARG_TAG_NAME, updateInfo.tagName)
            putString(ARG_VERSION_NAME, updateInfo.versionName)
            putLong(ARG_VERSION_CODE, updateInfo.versionCode)
            putString(ARG_UPDATE_BODY, updateInfo.updateLog)
            putString(ARG_URL, updateInfo.downloadUrl)
            putString(ARG_NAME, updateInfo.fileName)
            putString(ARG_SHA256_URL, updateInfo.sha256Url)
            putString(ARG_SHA256_NAME, updateInfo.sha256FileName)
            putString(ARG_RELEASE_PAGE_URL, updateInfo.releasePageUrl)
            putLong(ARG_APK_SIZE, updateInfo.apkSize)
            putBoolean(ARG_FROM_STARTUP, fromStartup)
        }
    }

    val binding by viewBinding(DialogUpdateBinding::bind)

    private var downloadJob: Job? = null
    private var verifiedApk: SyncUpdateInstaller.VerifiedApk? = null
    private var currentUpdateInfo: AppUpdate.UpdateInfo? = null
    private var fromStartup: Boolean = false

    private val unknownSourcesLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (!isAdded) return@registerForActivityResult
            val apk = verifiedApk ?: return@registerForActivityResult
            if (SyncUpdateInstaller.canRequestPackageInstalls(requireContext())) {
                launchVerifiedInstall(apk)
            } else {
                showStatus(
                    message = getString(R.string.sync_update_unknown_sources_denied),
                    showProgress = false
                )
                updateActionState(isBusy = false, hasVerifiedApk = true)
            }
        }

    override fun onStart() {
        super.onStart()
        setLayout(0.9f, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        val args = arguments ?: return dismiss()
        val tagName = args.getString(ARG_TAG_NAME)
        val url = args.getString(ARG_URL)
        val name = args.getString(ARG_NAME)
        if (tagName.isNullOrBlank() || url.isNullOrBlank() || name.isNullOrBlank()) {
            toastOnUi(getString(R.string.sync_update_error_invalid_release))
            dismiss()
            return
        }

        val versionName = args.getString(ARG_VERSION_NAME).orEmpty().ifBlank { tagName }
        val versionCode = args.getLong(ARG_VERSION_CODE, 0L)
        val updateBody = args.getString(ARG_UPDATE_BODY).orEmpty()
        val sha256Url = args.getString(ARG_SHA256_URL).orEmpty()
        val sha256Name = args.getString(ARG_SHA256_NAME).orEmpty()
        val releasePageUrl = args.getString(ARG_RELEASE_PAGE_URL)
            .orEmpty()
            .ifBlank { SyncUpdatePolicy.RELEASES_PAGE_URL }
        val apkSize = args.getLong(ARG_APK_SIZE, 0L)
        fromStartup = args.getBoolean(ARG_FROM_STARTUP, false)

        val updateInfo = AppUpdate.UpdateInfo(
            tagName = tagName,
            updateLog = updateBody,
            downloadUrl = url,
            fileName = name,
            versionCode = versionCode,
            versionName = versionName,
            sha256Url = sha256Url,
            sha256FileName = sha256Name,
            releasePageUrl = releasePageUrl,
            apkSize = apkSize
        )
        currentUpdateInfo = updateInfo

        binding.toolBar.setBackgroundColor(primaryColor)
        binding.toolBar.title = versionName
        binding.btnInstall.setTextColor(accentColor)

        val installedVersionCode = SyncUpdateInstaller.getInstalledVersionCode(requireContext())
        binding.tvVersionInfo.text = getString(
            R.string.sync_update_version_summary,
            AppConst.appInfo.versionName,
            installedVersionCode,
            versionName,
            versionCode
        )
        binding.tvRepoHint.text = getString(R.string.sync_update_repo_hint, tagName)

        val markdownBody = updateBody.ifBlank { getString(R.string.sync_update_no_release_notes) }
        binding.textView.post {
            if (!isAdded) return@post
            Markwon.builder(requireContext())
                .usePlugin(TablePlugin.create(requireContext()))
                .build()
                .setMarkdown(binding.textView, markdownBody)
        }

        binding.toolBar.inflateMenu(R.menu.app_update)
        binding.toolBar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_download -> onPrimaryActionClick()
                R.id.menu_ignore_version -> ignoreAndDismiss(updateInfo.versionCode)
            }
            true
        }

        binding.btnIgnore.isVisible = fromStartup && versionCode > 0L
        binding.btnIgnore.setOnClickListener {
            ignoreAndDismiss(updateInfo.versionCode)
        }
        binding.btnClose.setOnClickListener {
            if (downloadJob?.isActive == true) {
                downloadJob?.cancel()
                showStatus(getString(R.string.sync_update_status_cancelled), showProgress = false)
                updateActionState(isBusy = false, hasVerifiedApk = false, isRetry = true)
            } else {
                dismiss()
            }
        }
        binding.btnInstall.setOnClickListener {
            onPrimaryActionClick()
        }

        updateActionState(isBusy = false, hasVerifiedApk = false)
    }

    override fun onDestroyView() {
        downloadJob?.cancel()
        downloadJob = null
        super.onDestroyView()
    }

    private fun onPrimaryActionClick() {
        if (downloadJob?.isActive == true) return
        val cachedVerified = verifiedApk
        if (cachedVerified != null && cachedVerified.file.isFile) {
            launchVerifiedInstall(cachedVerified)
        } else {
            startDownloadAndVerify()
        }
    }

    private fun ignoreAndDismiss(versionCode: Long) {
        if (downloadJob?.isActive == true) {
            downloadJob?.cancel()
        }
        if (versionCode > 0L) {
            SyncUpdatePrefs.setIgnoredVersionCode(requireContext(), versionCode)
        }
        dismiss()
    }

    private fun startDownloadAndVerify() {
        val updateInfo = currentUpdateInfo ?: return
        val appContext = requireContext().applicationContext
        verifiedApk = null
        updateActionState(isBusy = true, hasVerifiedApk = false)
        showStatus(
            message = getString(R.string.sync_update_status_fetching_checksum),
            showProgress = true,
            indeterminate = true
        )

        downloadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val verified = SyncUpdateInstaller.downloadAndVerify(
                    context = appContext,
                    updateInfo = updateInfo
                ) { progress ->
                    view?.post {
                        if (!isAdded || view == null || downloadJob?.isActive != true) return@post
                        renderProgress(progress)
                    }
                }
                verifiedApk = verified
                launchVerifiedInstall(verified)
            } catch (_: CancellationException) {
                if (isAdded && view != null) {
                    showStatus(getString(R.string.sync_update_status_cancelled), showProgress = false)
                    updateActionState(isBusy = false, hasVerifiedApk = false, isRetry = true)
                }
            } catch (t: Throwable) {
                verifiedApk = null
                if (isAdded) {
                    val errorMsg = t.localizedMessage
                        ?: t.message
                        ?: getString(R.string.sync_update_error_unknown)
                    showStatus(errorMsg, showProgress = false)
                    toastOnUi(errorMsg)
                    updateActionState(isBusy = false, hasVerifiedApk = false, isRetry = true)
                }
            }
        }
    }

    private fun launchVerifiedInstall(apk: SyncUpdateInstaller.VerifiedApk) {
        val ctx = context ?: return
        updateActionState(isBusy = true, hasVerifiedApk = true)
        showStatus(
            message = getString(R.string.sync_update_status_verifying),
            showProgress = true,
            indeterminate = true
        )

        downloadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                when (val prep = SyncUpdateInstaller.prepareInstall(ctx.applicationContext, apk)) {
                    is SyncUpdateInstaller.InstallPreparation.NeedsUnknownSourcesPermission -> {
                        if (!isAdded) return@launch
                        showStatus(
                            message = getString(R.string.sync_update_unknown_sources_needed),
                            showProgress = false
                        )
                        updateActionState(isBusy = false, hasVerifiedApk = true)
                        promptUnknownSourcesPermission(prep.settingsIntent)
                    }

                    is SyncUpdateInstaller.InstallPreparation.Ready -> {
                        if (!isAdded) return@launch
                        showStatus(
                            message = getString(R.string.sync_update_status_launching_installer),
                            showProgress = false
                        )
                        updateActionState(isBusy = false, hasVerifiedApk = true)
                        runCatching {
                            startActivity(prep.installIntent)
                        }.onFailure { error ->
                            val msg = getString(
                                R.string.sync_update_error_launch_installer,
                                error.localizedMessage ?: error.javaClass.simpleName
                            )
                            showStatus(msg, showProgress = false)
                            toastOnUi(msg)
                        }
                    }
                }
            } catch (_: CancellationException) {
                if (isAdded && view != null) {
                    updateActionState(isBusy = false, hasVerifiedApk = verifiedApk?.file?.isFile == true)
                }
            } catch (t: Throwable) {
                verifiedApk = null
                if (isAdded) {
                    val errorMsg = t.localizedMessage
                        ?: t.message
                        ?: getString(R.string.sync_update_error_unknown)
                    showStatus(errorMsg, showProgress = false)
                    toastOnUi(errorMsg)
                    updateActionState(isBusy = false, hasVerifiedApk = false, isRetry = true)
                }
            }
        }
    }

    private fun promptUnknownSourcesPermission(settingsIntent: android.content.Intent) {
        val ctx = context ?: return
        ctx.alert(
            titleResource = R.string.sync_update_unknown_sources_title,
            messageResource = R.string.sync_update_unknown_sources_message
        ) {
            positiveButton(R.string.sync_update_action_open_settings) {
                runCatching {
                    unknownSourcesLauncher.launch(settingsIntent)
                }.onFailure { error ->
                    val msg = getString(
                        R.string.sync_update_error_launch_installer,
                        error.localizedMessage ?: error.javaClass.simpleName
                    )
                    showStatus(msg, showProgress = false)
                    toastOnUi(msg)
                }
            }
            negativeButton(R.string.sync_update_action_cancel) {
                showStatus(
                    message = getString(R.string.sync_update_unknown_sources_denied),
                    showProgress = false
                )
            }
        }
    }

    private fun renderProgress(progress: SyncUpdateInstaller.DownloadProgress) {
        when (progress) {
            is SyncUpdateInstaller.DownloadProgress.FetchingChecksum -> {
                showStatus(
                    message = getString(R.string.sync_update_status_fetching_checksum),
                    showProgress = true,
                    indeterminate = true
                )
            }

            is SyncUpdateInstaller.DownloadProgress.Downloading -> {
                val ctx = context ?: return
                val downloadedText = Formatter.formatShortFileSize(ctx, progress.downloadedBytes)
                if (progress.totalBytes > 0L) {
                    val percent = ((progress.downloadedBytes * 100L) / progress.totalBytes)
                        .toInt()
                        .coerceIn(0, 100)
                    val totalText = Formatter.formatShortFileSize(ctx, progress.totalBytes)
                    showStatus(
                        message = getString(
                            R.string.sync_update_status_downloading,
                            percent,
                            downloadedText,
                            totalText
                        ),
                        showProgress = true,
                        indeterminate = false,
                        progressPercent = percent
                    )
                } else {
                    showStatus(
                        message = getString(
                            R.string.sync_update_status_downloading_unknown,
                            downloadedText
                        ),
                        showProgress = true,
                        indeterminate = true
                    )
                }
            }

            is SyncUpdateInstaller.DownloadProgress.Verifying -> {
                showStatus(
                    message = getString(R.string.sync_update_status_verifying),
                    showProgress = true,
                    indeterminate = true
                )
            }
        }
    }

    private fun showStatus(
        message: String,
        showProgress: Boolean,
        indeterminate: Boolean = false,
        progressPercent: Int = 0
    ) {
        binding.llProgress.isVisible = true
        binding.tvStatus.text = message
        binding.pbDownload.isVisible = showProgress
        if (showProgress) {
            binding.pbDownload.isIndeterminate = indeterminate
            if (!indeterminate) {
                binding.pbDownload.progress = progressPercent
            }
        }
    }

    private fun updateActionState(
        isBusy: Boolean,
        hasVerifiedApk: Boolean,
        isRetry: Boolean = false
    ) {
        binding.btnInstall.isEnabled = !isBusy
        binding.btnInstall.setText(
            when {
                hasVerifiedApk -> R.string.sync_update_action_install
                isRetry -> R.string.sync_update_action_retry
                else -> R.string.sync_update_action_download
            }
        )
        binding.btnClose.setText(
            if (isBusy) R.string.sync_update_action_cancel else R.string.sync_update_action_later
        )
        binding.btnIgnore.isVisible = fromStartup && !isBusy && (currentUpdateInfo?.versionCode ?: 0L) > 0L
        binding.toolBar.menu.findItem(R.id.menu_download)?.isEnabled = !isBusy
    }

}
