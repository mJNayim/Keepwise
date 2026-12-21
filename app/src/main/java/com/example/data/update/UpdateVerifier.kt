package com.example.data.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

interface ApkInspector {
    fun inspect(apkFile: File): ApkMetadata?
}

class AndroidApkInspector(private val context: Context) : ApkInspector {
    @Suppress("DEPRECATION")
    override fun inspect(apkFile: File): ApkMetadata? {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
        } ?: return null

        val signingInfo = pkgInfo.signingInfo ?: return null
        val hasMultiple = signingInfo.hasMultipleSigners()
        val signers = if (hasMultiple) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory
        }?.toList().orEmpty()

        val sha256List = signers.map { sha256Hex(it.toByteArray()) }
        val sha1List = signers.map { sha1Hex(it.toByteArray()) }

        return ApkMetadata(
            packageName = pkgInfo.packageName.orEmpty(),
            versionCode = PackageInfoCompat.getLongVersionCode(pkgInfo),
            versionName = pkgInfo.versionName,
            hasMultipleSigners = hasMultiple,
            signerCertSha256Hex = sha256List,
            signerCertSha1Hex = sha1List
        )
    }
}

object ChecksumFileParser {
    private val LINE_REGEX = Regex("^([0-9a-fA-F]{64})\\s+\\*?([^\\s/\\\\]+)$")

    /**
     * Parses a standard SHA256SUMS.txt file and returns the exact expected lowercase SHA-256 hex
     * for [targetFileName]. Rejects missing, malformed, or conflicting duplicate entries.
     */
    fun extractExpectedSha256(rawContent: String, targetFileName: String): Result<String> {
        if (rawContent.isBlank()) {
            return Result.failure(IllegalArgumentException("Checksum file is empty"))
        }
        val matches = mutableSetOf<String>()
        val lines = rawContent.lineSequence()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val match = LINE_REGEX.matchEntire(line)
                ?: return Result.failure(IllegalArgumentException("Malformed checksum line"))
            val digest = match.groupValues[1].lowercase()
            val fileName = match.groupValues[2]
            if (fileName == targetFileName) {
                matches.add(digest)
            }
        }
        return when (matches.size) {
            0 -> Result.failure(NoSuchElementException("No checksum entry found for $targetFileName"))
            1 -> Result.success(matches.first())
            else -> Result.failure(IllegalStateException("Conflicting duplicate checksums for $targetFileName"))
        }
    }
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun sha1Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun computeFileSha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(16 * 1024)
    FileInputStream(file).use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

class UpdateVerifier(
    private val apkInspector: ApkInspector,
    private val expectedPackageName: String = UpdateConstants.EXPECTED_PACKAGE_NAME,
    private val installedVersionCode: Long,
    private val expectedSignerSha256: String = UpdateConstants.EXPECTED_APP_SIGNING_SHA256,
    private val expectedSignerSha1: String = UpdateConstants.EXPECTED_APP_SIGNING_SHA1,
    private val maxApkBytes: Long = UpdateConstants.MAX_APK_BYTES
) {

    suspend fun verifyDownloadedApk(
        apkFile: File,
        expectedAssetName: String,
        expectedVersion: SemanticVersion,
        rawChecksumsContent: String
    ): VerificationResult = withContext(Dispatchers.IO) {
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            return@withContext reject(apkFile, UpdateFailureReason.DOWNLOAD_INTERRUPTED, "APK file is missing or empty")
        }
        if (apkFile.length() > maxApkBytes) {
            return@withContext reject(apkFile, UpdateFailureReason.DOWNLOAD_TOO_LARGE, "APK exceeds safe size limit")
        }

        val expectedSha256 = ChecksumFileParser.extractExpectedSha256(rawChecksumsContent, expectedAssetName)
            .getOrElse { ex ->
                val reason = if (ex is NoSuchElementException) {
                    UpdateFailureReason.MISSING_CHECKSUM_FILE
                } else {
                    UpdateFailureReason.MALFORMED_CHECKSUM_FILE
                }
                return@withContext reject(apkFile, reason, ex.message ?: "Checksum validation failed")
            }

        val actualSha256 = runCatching { computeFileSha256Hex(apkFile) }
            .getOrElse { ex ->
                return@withContext reject(
                    apkFile,
                    UpdateFailureReason.CHECKSUM_MISMATCH,
                    "Failed to calculate SHA-256: ${ex.message}"
                )
            }

        if (!constantTimeEquals(actualSha256, expectedSha256)) {
            return@withContext reject(
                apkFile,
                UpdateFailureReason.CHECKSUM_MISMATCH,
                "SHA-256 mismatch (expected ${expectedSha256.take(12)}..., got ${actualSha256.take(12)}...)"
            )
        }

        val metadata = apkInspector.inspect(apkFile)
            ?: return@withContext reject(
                apkFile,
                UpdateFailureReason.MALFORMED_METADATA,
                "Could not read Android package metadata or signatures from APK"
            )

        if (metadata.packageName != expectedPackageName) {
            return@withContext reject(
                apkFile,
                UpdateFailureReason.PACKAGE_MISMATCH,
                "Unexpected package ID: ${metadata.packageName}"
            )
        }

        if (metadata.versionCode <= installedVersionCode) {
            return@withContext reject(
                apkFile,
                UpdateFailureReason.VERSION_NOT_NEWER,
                "APK versionCode ${metadata.versionCode} is not newer than installed $installedVersionCode"
            )
        }

        val apkSemVer = metadata.versionName?.let(SemanticVersion::parse)
        if (apkSemVer != null && apkSemVer != expectedVersion) {
            return@withContext reject(
                apkFile,
                UpdateFailureReason.VERSION_NOT_NEWER,
                "APK versionName ${metadata.versionName} does not match release version $expectedVersion"
            )
        }

        if (metadata.hasMultipleSigners) {
            return@withContext reject(
                apkFile,
                UpdateFailureReason.INVALID_SIGNER,
                "Multiple APK signers are not allowed"
            )
        }

        if (metadata.signerCertSha256Hex.isEmpty() || metadata.signerCertSha1Hex.isEmpty()) {
            return@withContext reject(
                apkFile,
                UpdateFailureReason.INVALID_SIGNER,
                "APK contains no signing certificate"
            )
        }

        // For rotated signing histories, inspect the most recent certificate (or sole signer).
        val activeSha256 = metadata.signerCertSha256Hex.last().lowercase()
        val activeSha1 = metadata.signerCertSha1Hex.last().lowercase()

        val matchesSha256 = constantTimeEquals(activeSha256, expectedSignerSha256.lowercase())
        val matchesSha1 = constantTimeEquals(activeSha1, expectedSignerSha1.lowercase())

        if (!matchesSha256 || !matchesSha1) {
            return@withContext reject(
                apkFile,
                UpdateFailureReason.INVALID_SIGNER,
                "APK signer does not match pinned Keepwise App-Signing Key"
            )
        }

        VerificationResult.Valid(
            apkFile = apkFile,
            sha256Hex = actualSha256,
            versionCode = metadata.versionCode,
            versionName = metadata.versionName ?: expectedVersion.toString()
        )
    }

    private fun reject(apkFile: File, reason: UpdateFailureReason, detail: String): VerificationResult.Invalid {
        runCatching {
            if (apkFile.exists()) apkFile.delete()
        }
        return VerificationResult.Invalid(reason = reason, detail = detail)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
