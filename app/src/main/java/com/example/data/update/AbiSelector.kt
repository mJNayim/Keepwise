package com.example.data.update

import android.os.Build

sealed interface ApkSelectionResult {
    data class Selected(
        val asset: ReleaseAsset,
        val abiLabel: String
    ) : ApkSelectionResult

    data class NotFound(
        val reason: UpdateFailureReason
    ) : ApkSelectionResult
}

object AbiSelector {
    const val ABI_ARM64 = "arm64-v8a"
    const val ABI_ARM32 = "armeabi-v7a"
    const val ABI_UNIVERSAL = "universal"

    fun deviceSupportedAbis(): List<String> = Build.SUPPORTED_ABIS?.toList().orEmpty()

    fun expectedApkName(version: SemanticVersion, abiLabel: String): String =
        "Keepwise-$version-$abiLabel.apk"

    /**
     * Selects the best compatible APK asset for the device ABI list:
     * 1. ARM64 APK on devices supporting arm64-v8a.
     * 2. ARM32 APK on devices supporting armeabi-v7a.
     * 3. Universal APK as a fallback when no ABI-specific APK matches.
     */
    fun selectBestApkAsset(
        version: SemanticVersion,
        apkAssets: List<ReleaseAsset>,
        supportedAbis: List<String> = deviceSupportedAbis()
    ): ApkSelectionResult {
        if (apkAssets.isEmpty()) {
            return ApkSelectionResult.NotFound(UpdateFailureReason.MISSING_APK_ASSET)
        }
        val byName = apkAssets.associateBy { it.name }
        val normalizedAbis = supportedAbis.map { it.trim().lowercase() }.toSet()

        val candidatesInOrder = buildList {
            if (ABI_ARM64 in normalizedAbis) {
                add(ABI_ARM64)
            }
            if (ABI_ARM32 in normalizedAbis) {
                add(ABI_ARM32)
            }
            add(ABI_UNIVERSAL)
        }

        for (abi in candidatesInOrder) {
            val match = byName[expectedApkName(version, abi)]
            if (match != null) {
                return ApkSelectionResult.Selected(asset = match, abiLabel = abi)
            }
        }

        // Only APK assets exist for incompatible ABIs or non-standard names.
        val hasAnyStandardApk = byName.containsKey(expectedApkName(version, ABI_ARM64)) ||
            byName.containsKey(expectedApkName(version, ABI_ARM32)) ||
            byName.containsKey(expectedApkName(version, ABI_UNIVERSAL))

        return ApkSelectionResult.NotFound(
            if (hasAnyStandardApk) UpdateFailureReason.INCOMPATIBLE_ABI
            else UpdateFailureReason.MISSING_APK_ASSET
        )
    }
}
