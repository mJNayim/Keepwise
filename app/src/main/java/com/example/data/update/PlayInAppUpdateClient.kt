package com.example.data.update

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

object DistributionChannelDetector {
    fun detect(context: Context): DistributionChannel {
        val installer = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getInstallerPackageName(context.packageName)
            }
        }.getOrNull()
        return fromInstallerPackageName(installer)
    }

    internal fun fromInstallerPackageName(installerPackageName: String?): DistributionChannel =
        if (installerPackageName == UpdateConstants.PLAY_STORE_PACKAGE_NAME) {
            DistributionChannel.GOOGLE_PLAY
        } else {
            DistributionChannel.GITHUB_APK
        }
}

sealed interface PlayInstallEvent {
    data class Downloading(val bytesDownloaded: Long, val totalBytes: Long?) : PlayInstallEvent
    data object Downloaded : PlayInstallEvent
    data object Failed : PlayInstallEvent
    data object Canceled : PlayInstallEvent
}

interface PlayInAppUpdateClient {
    suspend fun checkForUpdate(nowMillis: Long = System.currentTimeMillis()): UpdateCheckResult
    fun startFlexibleOrImmediateUpdate(activity: Activity, candidate: PlayUpdateCandidate): Boolean
    fun completeFlexibleUpdate()
    fun observeInstallState(listener: (PlayInstallEvent) -> Unit)
    fun clearInstallStateObserver()
}

class AndroidPlayInAppUpdateClient(
    context: Context
) : PlayInAppUpdateClient {

    private val appUpdateManager: AppUpdateManager by lazy {
        AppUpdateManagerFactory.create(context.applicationContext)
    }

    @Volatile
    private var lastUpdateInfo: AppUpdateInfo? = null

    private var activeListener: InstallStateUpdatedListener? = null

    override suspend fun checkForUpdate(nowMillis: Long): UpdateCheckResult =
        suspendCancellableCoroutine { cont ->
            runCatching {
                appUpdateManager.appUpdateInfo
                    .addOnSuccessListener { info ->
                        lastUpdateInfo = info
                        if (!cont.isActive) return@addOnSuccessListener
                        val result = when (info.updateAvailability()) {
                            UpdateAvailability.UPDATE_AVAILABLE,
                            UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS -> {
                                if (info.installStatus() == InstallStatus.DOWNLOADED) {
                                    UpdateCheckResult.PlayUpdateAvailable(
                                        PlayUpdateCandidate(
                                            availableVersionCode = info.availableVersionCode(),
                                            flexibleAllowed = info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE),
                                            immediateAllowed = info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)
                                        )
                                    )
                                } else {
                                    UpdateCheckResult.PlayUpdateAvailable(
                                        PlayUpdateCandidate(
                                            availableVersionCode = info.availableVersionCode(),
                                            flexibleAllowed = info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE),
                                            immediateAllowed = info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)
                                        )
                                    )
                                }
                            }
                            UpdateAvailability.UPDATE_NOT_AVAILABLE -> UpdateCheckResult.PlayUpToDate(nowMillis)
                            else -> UpdateCheckResult.Failed(
                                reason = UpdateFailureReason.PLAY_UNAVAILABLE,
                                detail = "Play update availability unknown",
                                fallbackUrl = UpdateConstants.PLAY_STORE_WEB_URL
                            )
                        }
                        cont.resume(result)
                    }
                    .addOnFailureListener { ex ->
                        if (!cont.isActive) return@addOnFailureListener
                        cont.resume(
                            UpdateCheckResult.Failed(
                                reason = UpdateFailureReason.PLAY_UNAVAILABLE,
                                detail = ex.message,
                                fallbackUrl = UpdateConstants.PLAY_STORE_WEB_URL
                            )
                        )
                    }
            }.onFailure { ex ->
                if (cont.isActive) {
                    cont.resume(
                        UpdateCheckResult.Failed(
                            reason = UpdateFailureReason.PLAY_UNAVAILABLE,
                            detail = ex.message,
                            fallbackUrl = UpdateConstants.PLAY_STORE_WEB_URL
                        )
                    )
                }
            }
        }

    override fun startFlexibleOrImmediateUpdate(
        activity: Activity,
        candidate: PlayUpdateCandidate
    ): Boolean {
        val info = lastUpdateInfo ?: return false
        val updateType = when {
            candidate.flexibleAllowed && info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE) -> AppUpdateType.FLEXIBLE
            candidate.immediateAllowed && info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE) -> AppUpdateType.IMMEDIATE
            else -> return false
        }
        return runCatching {
            val options = AppUpdateOptions.newBuilder(updateType).build()
            appUpdateManager.startUpdateFlow(info, activity, options)
            true
        }.getOrDefault(false)
    }

    override fun completeFlexibleUpdate() {
        runCatching { appUpdateManager.completeUpdate() }
    }

    override fun observeInstallState(listener: (PlayInstallEvent) -> Unit) {
        clearInstallStateObserver()
        val wrapped = InstallStateUpdatedListener { state ->
            when (state.installStatus()) {
                InstallStatus.DOWNLOADING -> listener(
                    PlayInstallEvent.Downloading(
                        bytesDownloaded = state.bytesDownloaded(),
                        totalBytes = state.totalBytesToDownload().takeIf { it > 0L }
                    )
                )
                InstallStatus.DOWNLOADED -> listener(PlayInstallEvent.Downloaded)
                InstallStatus.FAILED -> listener(PlayInstallEvent.Failed)
                InstallStatus.CANCELED -> listener(PlayInstallEvent.Canceled)
                else -> Unit
            }
        }
        activeListener = wrapped
        runCatching { appUpdateManager.registerListener(wrapped) }
    }

    override fun clearInstallStateObserver() {
        val listener = activeListener ?: return
        activeListener = null
        runCatching { appUpdateManager.unregisterListener(listener) }
    }
}
