package com.example.data.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File

object UpdateConstants {
    const val EXPECTED_PACKAGE_NAME = "com.keepwise.app"
    const val GITHUB_OWNER = "mJNayim"
    const val GITHUB_REPO = "Keepwise"
    const val GITHUB_API_LATEST_URL = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    const val GITHUB_RELEASES_PAGE_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"
    const val GITHUB_RELEASE_DOWNLOAD_PREFIX = "/$GITHUB_OWNER/$GITHUB_REPO/releases/download/"
    const val PLAY_STORE_MARKET_URL = "market://details?id=$EXPECTED_PACKAGE_NAME"
    const val PLAY_STORE_WEB_URL = "https://play.google.com/store/apps/details?id=$EXPECTED_PACKAGE_NAME"
    const val PLAY_STORE_PACKAGE_NAME = "com.android.vending"
    const val CHECKSUMS_ASSET_NAME = "SHA256SUMS.txt"

    // Pinned official Keepwise production App-Signing Key digests (lowercase hex, no colons).
    // Debug key and Google Play upload key (d9629062...) are strictly rejected for APK installs.
    const val EXPECTED_APP_SIGNING_SHA256 = "60d79d27d4d6ef933c734889da665fa5f4386b5976e63c5ec1b093dc90d76196"
    const val EXPECTED_APP_SIGNING_SHA1 = "9510637d8ec14650769dbf71287d85db371881e0"

    const val UPDATES_CACHE_SUBDIR = "keepwise_updates"
    const val TEMP_PART_FILENAME = "keepwise-update.apk.part"
    const val READY_APK_FILENAME = "keepwise-update.apk"

    const val MAX_API_RESPONSE_BYTES = 1024L * 1024L // 1 MiB
    const val MAX_CHECKSUM_FILE_BYTES = 64L * 1024L // 64 KiB
    const val MAX_APK_BYTES = 100L * 1024L * 1024L // 100 MiB
    const val MAX_DOWNLOAD_REDIRECTS = 2

    val ALLOWED_API_HOSTS = setOf("api.github.com")
    val ALLOWED_INITIAL_ASSET_HOSTS = setOf("github.com")
    val ALLOWED_REDIRECT_ASSET_HOSTS = setOf(
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github.com"
    )
}

enum class DistributionChannel {
    GITHUB_APK,
    GOOGLE_PLAY
}

data class SemanticVersion(
    val major: Int,
    val minor: Int,
    val patch: Int
) : Comparable<SemanticVersion> {

    override fun compareTo(other: SemanticVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val STRICT_SEMVER_REGEX = Regex("^v?(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)$")

        fun parse(raw: String): SemanticVersion? {
            val trimmed = raw.trim()
            val match = STRICT_SEMVER_REGEX.matchEntire(trimmed) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            return SemanticVersion(major, minor, patch)
        }
    }
}

@Serializable
data class GitHubReleaseAssetDto(
    val name: String = "",
    @SerialName("browser_download_url")
    val browserDownloadUrl: String = "",
    val size: Long = -1L,
    val state: String = ""
)

@Serializable
data class GitHubReleaseDto(
    @SerialName("tag_name")
    val tagName: String = "",
    val name: String? = null,
    val body: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    @SerialName("published_at")
    val publishedAt: String? = null,
    @SerialName("html_url")
    val htmlUrl: String? = null,
    val assets: List<GitHubReleaseAssetDto> = emptyList()
)

data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long
)

data class VerifiedReleaseCandidate(
    val version: SemanticVersion,
    val tagName: String,
    val releaseName: String,
    val releaseNotes: String,
    val publishedAt: String?,
    val htmlUrl: String,
    val selectedAbiLabel: String,
    val apkAsset: ReleaseAsset,
    val checksumAsset: ReleaseAsset,
    val declaredVersionCode: Long? = null
)

data class PlayUpdateCandidate(
    val availableVersionCode: Int,
    val flexibleAllowed: Boolean,
    val immediateAllowed: Boolean,
    val fallbackUrl: String = UpdateConstants.PLAY_STORE_WEB_URL
)

enum class UpdateFailureReason {
    NETWORK_ERROR,
    TIMEOUT,
    RATE_LIMITED,
    NO_PUBLISHED_RELEASE,
    DRAFT_OR_PRERELEASE,
    MALFORMED_METADATA,
    UNTRUSTED_URL_OR_REDIRECT,
    MISSING_APK_ASSET,
    INCOMPATIBLE_ABI,
    MISSING_CHECKSUM_FILE,
    MALFORMED_CHECKSUM_FILE,
    DOWNLOAD_INTERRUPTED,
    DOWNLOAD_TOO_LARGE,
    CHECKSUM_MISMATCH,
    PACKAGE_MISMATCH,
    VERSION_NOT_NEWER,
    INVALID_SIGNER,
    PLAY_UNAVAILABLE,
    INSTALLER_ERROR
}

sealed interface UpdateCheckResult {
    data class GitHubUpdateAvailable(val candidate: VerifiedReleaseCandidate) : UpdateCheckResult
    data class GitHubUpToDate(val latestVersion: SemanticVersion?, val checkedAtMillis: Long) : UpdateCheckResult
    data class PlayUpdateAvailable(val candidate: PlayUpdateCandidate) : UpdateCheckResult
    data class PlayUpToDate(val checkedAtMillis: Long) : UpdateCheckResult
    data class Failed(
        val reason: UpdateFailureReason,
        val detail: String? = null,
        val fallbackUrl: String? = null
    ) : UpdateCheckResult
}

data class ApkMetadata(
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    val hasMultipleSigners: Boolean,
    val signerCertSha256Hex: List<String>,
    val signerCertSha1Hex: List<String>
)

sealed interface VerificationResult {
    data class Valid(
        val apkFile: File,
        val sha256Hex: String,
        val versionCode: Long,
        val versionName: String
    ) : VerificationResult

    data class Invalid(
        val reason: UpdateFailureReason,
        val detail: String
    ) : VerificationResult
}

data class DownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long?
) {
    val fraction: Float?
        get() = totalBytes?.takeIf { it > 0L }?.let { total ->
            (bytesDownloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        }
}

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data class UpToDate(val latestVersionLabel: String?) : UpdateUiState
    data class GitHubUpdateAvailable(val candidate: VerifiedReleaseCandidate) : UpdateUiState
    data class PlayUpdateAvailable(val candidate: PlayUpdateCandidate) : UpdateUiState
    data class PlayUpdateDownloading(val bytesDownloaded: Long, val totalBytes: Long?) : UpdateUiState
    data object PlayUpdateDownloaded : UpdateUiState
    data class Downloading(
        val candidate: VerifiedReleaseCandidate,
        val progress: DownloadProgress
    ) : UpdateUiState
    data class Verifying(val candidate: VerifiedReleaseCandidate) : UpdateUiState
    data class ReadyToInstall(
        val candidate: VerifiedReleaseCandidate,
        val verifiedSha256: String,
        val apkFile: File
    ) : UpdateUiState
    data class PermissionRequired(
        val candidate: VerifiedReleaseCandidate,
        val verifiedSha256: String,
        val apkFile: File
    ) : UpdateUiState
    data class CheckFailed(
        val reason: UpdateFailureReason,
        val detail: String? = null,
        val fallbackUrl: String? = null
    ) : UpdateUiState
    data class DownloadFailed(
        val candidate: VerifiedReleaseCandidate,
        val reason: UpdateFailureReason,
        val detail: String? = null
    ) : UpdateUiState
    data class VerificationFailed(
        val candidate: VerifiedReleaseCandidate,
        val reason: UpdateFailureReason,
        val detail: String? = null
    ) : UpdateUiState
}

data class UpdateScreenState(
    val channel: DistributionChannel,
    val currentVersionName: String,
    val currentVersionCode: Long,
    val lastSuccessfulCheckMillis: Long? = null,
    val status: UpdateUiState = UpdateUiState.Idle,
    val devicePrimaryAbi: String = "unknown"
)
