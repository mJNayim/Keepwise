package com.example.data.update

class UpdateChecker(
    private val releaseClient: ReleaseMetadataClient,
    private val currentVersionName: String,
    private val currentVersionCode: Long,
    private val supportedAbisProvider: () -> List<String> = AbiSelector::deviceSupportedAbis,
    private val nowMillisProvider: () -> Long = System::currentTimeMillis,
    private val strictAssetUrlValidation: Boolean = true
) {

    suspend fun checkGitHubForUpdate(): UpdateCheckResult {
        val fetchResult = releaseClient.fetchLatestRelease()
        return when (fetchResult) {
            is GitHubFetchResult.Failure -> UpdateCheckResult.Failed(
                reason = fetchResult.reason,
                detail = fetchResult.detail,
                fallbackUrl = UpdateConstants.GITHUB_RELEASES_PAGE_URL
            )
            is GitHubFetchResult.Success -> evaluateRelease(fetchResult.release)
        }
    }

    internal fun evaluateRelease(release: GitHubReleaseDto): UpdateCheckResult {
        val checkedAt = nowMillisProvider()
        val safePageUrl = UpdateUrlValidator.validateSafeReleasePageUrl(release.htmlUrl)

        if (release.draft || release.prerelease) {
            return UpdateCheckResult.Failed(
                reason = UpdateFailureReason.DRAFT_OR_PRERELEASE,
                detail = release.tagName,
                fallbackUrl = UpdateConstants.GITHUB_RELEASES_PAGE_URL
            )
        }

        val currentVersion = SemanticVersion.parse(currentVersionName)
            ?: return UpdateCheckResult.Failed(
                reason = UpdateFailureReason.MALFORMED_METADATA,
                detail = "Installed version invalid: $currentVersionName"
            )

        val remoteVersion = SemanticVersion.parse(release.tagName)
            ?: return UpdateCheckResult.Failed(
                reason = UpdateFailureReason.MALFORMED_METADATA,
                detail = "Release tag invalid: ${release.tagName}",
                fallbackUrl = safePageUrl
            )

        val declaredVersionCode = parseOptionalVersionCode(release.body)
        val isNewer = isUpdateNewer(
            currentVersion = currentVersion,
            currentVersionCode = currentVersionCode,
            remoteVersion = remoteVersion,
            remoteDeclaredVersionCode = declaredVersionCode
        )
        if (!isNewer) {
            return UpdateCheckResult.GitHubUpToDate(
                latestVersion = remoteVersion,
                checkedAtMillis = checkedAt
            )
        }

        val parsedAssets = release.assets.mapNotNull { dto ->
            val name = dto.name.trim()
            if (name.isBlank() || dto.browserDownloadUrl.isBlank()) return@mapNotNull null
            if (dto.state.isNotBlank() && !dto.state.equals("uploaded", ignoreCase = true)) {
                return@mapNotNull null
            }
            if (strictAssetUrlValidation && UpdateUrlValidator.validateInitialAssetUrl(dto.browserDownloadUrl) == null) {
                return@mapNotNull null
            }
            ReleaseAsset(
                name = name,
                downloadUrl = dto.browserDownloadUrl,
                sizeBytes = dto.size
            )
        }

        val checksumAsset = parsedAssets.firstOrNull { it.name == UpdateConstants.CHECKSUMS_ASSET_NAME }
            ?: return UpdateCheckResult.Failed(
                reason = UpdateFailureReason.MISSING_CHECKSUM_FILE,
                detail = "Release ${release.tagName} is missing ${UpdateConstants.CHECKSUMS_ASSET_NAME}",
                fallbackUrl = safePageUrl
            )

        val apkAssets = parsedAssets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        val selection = AbiSelector.selectBestApkAsset(
            version = remoteVersion,
            apkAssets = apkAssets,
            supportedAbis = supportedAbisProvider()
        )
        val selected = when (selection) {
            is ApkSelectionResult.Selected -> selection
            is ApkSelectionResult.NotFound -> return UpdateCheckResult.Failed(
                reason = selection.reason,
                detail = "No compatible APK for ${release.tagName}",
                fallbackUrl = safePageUrl
            )
        }

        if (selected.asset.sizeBytes > UpdateConstants.MAX_APK_BYTES) {
            return UpdateCheckResult.Failed(
                reason = UpdateFailureReason.DOWNLOAD_TOO_LARGE,
                detail = "APK size ${selected.asset.sizeBytes} exceeds safe limit",
                fallbackUrl = safePageUrl
            )
        }

        val cleanTitle = release.name?.trim()?.takeIf { it.isNotBlank() } ?: "Keepwise $remoteVersion"
        val cleanNotes = release.body?.trim().orEmpty()

        return UpdateCheckResult.GitHubUpdateAvailable(
            VerifiedReleaseCandidate(
                version = remoteVersion,
                tagName = release.tagName.trim(),
                releaseName = cleanTitle,
                releaseNotes = cleanNotes,
                publishedAt = release.publishedAt?.trim()?.takeIf { it.isNotBlank() },
                htmlUrl = safePageUrl,
                selectedAbiLabel = selected.abiLabel,
                apkAsset = selected.asset,
                checksumAsset = checksumAsset,
                declaredVersionCode = declaredVersionCode
            )
        )
    }

    companion object {
        private val VERSION_CODE_HINT_REGEX =
            Regex("(?im)^\\s*(?:versionCode|version_code|Version Code)\\s*[:=]\\s*(\\d+)\\s*$")

        internal fun parseOptionalVersionCode(releaseBody: String?): Long? {
            if (releaseBody.isNullOrBlank()) return null
            val match = VERSION_CODE_HINT_REGEX.find(releaseBody) ?: return null
            return match.groupValues[1].toLongOrNull()?.takeIf { it > 0L }
        }

        internal fun isUpdateNewer(
            currentVersion: SemanticVersion,
            currentVersionCode: Long,
            remoteVersion: SemanticVersion,
            remoteDeclaredVersionCode: Long?
        ): Boolean {
            if (remoteVersion > currentVersion) return true
            if (remoteVersion < currentVersion) return false
            return remoteDeclaredVersionCode != null && remoteDeclaredVersionCode > currentVersionCode
        }
    }
}
