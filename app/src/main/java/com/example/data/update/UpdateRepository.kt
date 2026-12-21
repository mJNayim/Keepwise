package com.example.data.update

import android.app.Activity
import android.content.Context
import android.os.Build
import com.example.BuildConfig
import com.example.data.prefs.KeepwisePreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

class UpdateRepository(
    private val context: Context,
    private val preferences: KeepwisePreferences,
    private val currentVersionName: String = BuildConfig.VERSION_NAME,
    private val currentVersionCode: Long = BuildConfig.VERSION_CODE.toLong(),
    private val channelProvider: () -> DistributionChannel = { DistributionChannelDetector.detect(context) },
    private val releaseClient: ReleaseMetadataClient = GitHubReleaseClient(),
    private val supportedAbisProvider: () -> List<String> = AbiSelector::deviceSupportedAbis,
    private val updatesDir: File = File(context.cacheDir, UpdateConstants.UPDATES_CACHE_SUBDIR),
    private val downloadManager: UpdateDownloadManager = UpdateDownloadManager(updatesDir),
    private val apkInspector: ApkInspector = AndroidApkInspector(context),
    private val playClient: PlayInAppUpdateClient = AndroidPlayInAppUpdateClient(context),
    private val installer: UpdateInstaller = UpdateInstaller(context, updatesDir),
    private val nowMillisProvider: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
) {

    private val checker = UpdateChecker(
        releaseClient = releaseClient,
        currentVersionName = currentVersionName,
        currentVersionCode = currentVersionCode,
        supportedAbisProvider = supportedAbisProvider,
        nowMillisProvider = nowMillisProvider
    )

    private val verifier = UpdateVerifier(
        apkInspector = apkInspector,
        installedVersionCode = currentVersionCode
    )

    private val primaryAbiLabel: String =
        supportedAbisProvider().firstOrNull() ?: Build.SUPPORTED_ABIS?.firstOrNull() ?: "unknown"

    private val _state = MutableStateFlow(
        UpdateScreenState(
            channel = channelProvider(),
            currentVersionName = currentVersionName,
            currentVersionCode = currentVersionCode,
            devicePrimaryAbi = primaryAbiLabel
        )
    )
    val state: StateFlow<UpdateScreenState> = _state.asStateFlow()

    private var activeCheckJob: Job? = null
    private var activeDownloadJob: Job? = null
    private var lastVerifiedCandidate: VerifiedReleaseCandidate? = null

    init {
        scope.launch {
            preferences.settingsFlow.collect { settings ->
                _state.update { it.copy(lastSuccessfulCheckMillis = settings.lastUpdateCheckMillis) }
            }
        }
        if (channelProvider() == DistributionChannel.GOOGLE_PLAY) {
            playClient.observeInstallState { event ->
                when (event) {
                    is PlayInstallEvent.Downloading -> {
                        _state.update {
                            it.copy(status = UpdateUiState.PlayUpdateDownloading(event.bytesDownloaded, event.totalBytes))
                        }
                    }
                    PlayInstallEvent.Downloaded -> {
                        _state.update { it.copy(status = UpdateUiState.PlayUpdateDownloaded) }
                    }
                    PlayInstallEvent.Failed -> {
                        _state.update {
                            it.copy(
                                status = UpdateUiState.CheckFailed(
                                    reason = UpdateFailureReason.PLAY_UNAVAILABLE,
                                    fallbackUrl = UpdateConstants.PLAY_STORE_WEB_URL
                                )
                            )
                        }
                    }
                    PlayInstallEvent.Canceled -> {
                        _state.update { it.copy(status = UpdateUiState.Idle) }
                    }
                }
            }
        }
    }

    fun checkForUpdates() {
        if (activeCheckJob?.isActive == true || activeDownloadJob?.isActive == true) return
        val channel = channelProvider()
        _state.update { it.copy(channel = channel, status = UpdateUiState.Checking) }

        activeCheckJob = scope.launch {
            val result = when (channel) {
                DistributionChannel.GOOGLE_PLAY -> playClient.checkForUpdate(nowMillisProvider())
                DistributionChannel.GITHUB_APK -> checker.checkGitHubForUpdate()
            }
            when (result) {
                is UpdateCheckResult.GitHubUpToDate -> {
                    preferences.recordUpdateCheck(result.checkedAtMillis)
                    _state.update {
                        it.copy(
                            lastSuccessfulCheckMillis = result.checkedAtMillis,
                            status = UpdateUiState.UpToDate(result.latestVersion?.toString())
                        )
                    }
                }
                is UpdateCheckResult.GitHubUpdateAvailable -> {
                    val checkedAt = nowMillisProvider()
                    preferences.recordUpdateCheck(checkedAt)
                    lastVerifiedCandidate = result.candidate
                    _state.update {
                        it.copy(
                            lastSuccessfulCheckMillis = checkedAt,
                            status = UpdateUiState.GitHubUpdateAvailable(result.candidate)
                        )
                    }
                }
                is UpdateCheckResult.PlayUpToDate -> {
                    preferences.recordUpdateCheck(result.checkedAtMillis)
                    _state.update {
                        it.copy(
                            lastSuccessfulCheckMillis = result.checkedAtMillis,
                            status = UpdateUiState.UpToDate(null)
                        )
                    }
                }
                is UpdateCheckResult.PlayUpdateAvailable -> {
                    val checkedAt = nowMillisProvider()
                    preferences.recordUpdateCheck(checkedAt)
                    _state.update {
                        it.copy(
                            lastSuccessfulCheckMillis = checkedAt,
                            status = UpdateUiState.PlayUpdateAvailable(result.candidate)
                        )
                    }
                }
                is UpdateCheckResult.Failed -> {
                    _state.update {
                        it.copy(
                            status = UpdateUiState.CheckFailed(
                                reason = result.reason,
                                detail = result.detail,
                                fallbackUrl = result.fallbackUrl
                            )
                        )
                    }
                }
            }
        }
    }

    fun startGitHubDownload(candidate: VerifiedReleaseCandidate) {
        if (channelProvider() == DistributionChannel.GOOGLE_PLAY) return
        if (activeDownloadJob?.isActive == true) return
        lastVerifiedCandidate = candidate

        _state.update {
            it.copy(
                status = UpdateUiState.Downloading(
                    candidate = candidate,
                    progress = DownloadProgress(0L, candidate.apkAsset.sizeBytes.takeIf { s -> s > 0L })
                )
            )
        }

        activeDownloadJob = scope.launch {
            try {
                // 1. Fetch official SHA256SUMS.txt first; fail closed before downloading APK.
                val checksumResult = releaseClient.fetchChecksums(candidate.checksumAsset.downloadUrl)
                val rawChecksums = when (checksumResult) {
                    is ChecksumFetchResult.Success -> checksumResult.rawContent
                    is ChecksumFetchResult.Failure -> {
                        _state.update {
                            it.copy(
                                status = UpdateUiState.DownloadFailed(
                                    candidate = candidate,
                                    reason = checksumResult.reason,
                                    detail = checksumResult.detail
                                )
                            )
                        }
                        return@launch
                    }
                }

                // 2. Download APK to app-private temporary storage with real progress updates.
                val downloadResult = downloadManager.downloadApk(
                    url = candidate.apkAsset.downloadUrl,
                    expectedSizeHint = candidate.apkAsset.sizeBytes,
                    onProgress = { progress ->
                        _state.update { current ->
                            if (current.status is UpdateUiState.Downloading) {
                                current.copy(status = UpdateUiState.Downloading(candidate, progress))
                            } else {
                                current
                            }
                        }
                    }
                )

                val apkFile = when (downloadResult) {
                    is DownloadResult.Success -> downloadResult.file
                    DownloadResult.AlreadyRunning -> return@launch
                    is DownloadResult.Failure -> {
                        _state.update {
                            it.copy(
                                status = UpdateUiState.DownloadFailed(
                                    candidate = candidate,
                                    reason = downloadResult.reason,
                                    detail = downloadResult.detail
                                )
                            )
                        }
                        return@launch
                    }
                }

                // 3. Strictly verify checksum, package ID, versionCode/Name, and pinned App-Signing key.
                _state.update { it.copy(status = UpdateUiState.Verifying(candidate)) }
                val verifyResult = verifier.verifyDownloadedApk(
                    apkFile = apkFile,
                    expectedAssetName = candidate.apkAsset.name,
                    expectedVersion = candidate.version,
                    rawChecksumsContent = rawChecksums
                )

                when (verifyResult) {
                    is VerificationResult.Valid -> {
                        val readyStatus = if (installer.canRequestPackageInstalls()) {
                            UpdateUiState.ReadyToInstall(candidate, verifyResult.sha256Hex, verifyResult.apkFile)
                        } else {
                            UpdateUiState.PermissionRequired(candidate, verifyResult.sha256Hex, verifyResult.apkFile)
                        }
                        _state.update { it.copy(status = readyStatus) }
                    }
                    is VerificationResult.Invalid -> {
                        downloadManager.cleanupTempFiles(includeReadyApk = true)
                        _state.update {
                            it.copy(
                                status = UpdateUiState.VerificationFailed(
                                    candidate = candidate,
                                    reason = verifyResult.reason,
                                    detail = verifyResult.detail
                                )
                            )
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                downloadManager.cleanupTempFiles(includeReadyApk = true)
                _state.update { it.copy(status = UpdateUiState.GitHubUpdateAvailable(candidate)) }
                throw cancel
            }
        }
    }

    fun cancelDownload() {
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        downloadManager.cleanupTempFiles(includeReadyApk = true)
        val candidate = lastVerifiedCandidate
        _state.update {
            it.copy(
                status = if (candidate != null) {
                    UpdateUiState.GitHubUpdateAvailable(candidate)
                } else {
                    UpdateUiState.Idle
                }
            )
        }
    }

    fun onInstallClicked(activity: Activity?): InstallLaunchResult {
        val status = _state.value.status
        val (candidate, sha256, apkFile) = when (status) {
            is UpdateUiState.ReadyToInstall -> Triple(status.candidate, status.verifiedSha256, status.apkFile)
            is UpdateUiState.PermissionRequired -> Triple(status.candidate, status.verifiedSha256, status.apkFile)
            else -> return InstallLaunchResult.Failed("No verified update ready")
        }
        val result = installer.launchInstall(apkFile, activity)
        if (result is InstallLaunchResult.PermissionRequired) {
            _state.update {
                it.copy(status = UpdateUiState.PermissionRequired(candidate, sha256, apkFile))
            }
        } else if (result is InstallLaunchResult.Failed) {
            _state.update {
                it.copy(
                    status = UpdateUiState.VerificationFailed(
                        candidate = candidate,
                        reason = UpdateFailureReason.INSTALLER_ERROR,
                        detail = result.detail
                    )
                )
            }
        }
        return result
    }

    fun refreshInstallPermissionState() {
        val current = _state.value.status
        if (current is UpdateUiState.PermissionRequired && installer.canRequestPackageInstalls()) {
            _state.update {
                it.copy(
                    status = UpdateUiState.ReadyToInstall(
                        candidate = current.candidate,
                        verifiedSha256 = current.verifiedSha256,
                        apkFile = current.apkFile
                    )
                )
            }
        }
    }

    fun openInstallPermissionSettings(activity: Activity?) {
        val intent = installer.buildUnknownSourcesSettingsIntent().apply {
            if (activity == null) addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { (activity ?: context).startActivity(intent) }
    }

    fun startPlayUpdate(activity: Activity?, candidate: PlayUpdateCandidate) {
        if (activity != null && playClient.startFlexibleOrImmediateUpdate(activity, candidate)) {
            return
        }
        installer.openGooglePlayListing(activity)
    }

    fun completePlayFlexibleUpdate() {
        playClient.completeFlexibleUpdate()
    }

    fun openGooglePlayListing(activity: Activity?) {
        installer.openGooglePlayListing(activity)
    }

    fun openReleasesPage(activity: Activity?, url: String? = null) {
        val safeUrl = UpdateUrlValidator.validateSafeReleasePageUrl(url)
        installer.openExternalUrl(safeUrl, activity)
    }

    fun cleanupObsoleteDownloads() {
        if (activeDownloadJob?.isActive == true) return
        val status = _state.value.status
        val keepReadyApk = status is UpdateUiState.ReadyToInstall || status is UpdateUiState.PermissionRequired
        downloadManager.cleanupTempFiles(includeReadyApk = !keepReadyApk)
    }
}
