package com.example.data.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

sealed interface InstallLaunchResult {
    data object Launched : InstallLaunchResult
    data object PermissionRequired : InstallLaunchResult
    data class Failed(val detail: String) : InstallLaunchResult
}

class UpdateInstaller(
    private val context: Context,
    private val updatesDir: File
) {

    fun canRequestPackageInstalls(): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    fun buildUnknownSourcesSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
        }

    fun launchInstall(apkFile: File, activityContext: Context? = null): InstallLaunchResult {
        if (!canRequestPackageInstalls()) {
            return InstallLaunchResult.PermissionRequired
        }
        val canonicalDir = runCatching { updatesDir.canonicalFile }.getOrElse {
            return InstallLaunchResult.Failed("Invalid updates directory")
        }
        val canonicalApk = runCatching { apkFile.canonicalFile }.getOrElse {
            return InstallLaunchResult.Failed("Invalid APK path")
        }
        if (!canonicalApk.isFile || !canonicalApk.path.startsWith(canonicalDir.path + File.separator)) {
            return InstallLaunchResult.Failed("APK path outside private updates directory")
        }

        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                canonicalApk
            )
            val launchContext = activityContext ?: context
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (launchContext !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            launchContext.startActivity(intent)
            InstallLaunchResult.Launched
        }.getOrElse { ex ->
            InstallLaunchResult.Failed(ex.message ?: "Unable to launch package installer")
        }
    }

    fun openExternalUrl(url: String, activityContext: Context? = null): Boolean {
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase() ?: return false
        if (scheme != "https" && scheme != "market") return false
        val launchContext = activityContext ?: context
        val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
            if (launchContext !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return runCatching {
            launchContext.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openGooglePlayListing(activityContext: Context? = null): Boolean {
        if (openExternalUrl(UpdateConstants.PLAY_STORE_MARKET_URL, activityContext)) {
            return true
        }
        return openExternalUrl(UpdateConstants.PLAY_STORE_WEB_URL, activityContext)
    }
}
