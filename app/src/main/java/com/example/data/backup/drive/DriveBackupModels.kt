package com.example.data.backup.drive

import kotlinx.serialization.Serializable

enum class DriveConnectionStatus {
    NOT_CONNECTED,
    CONNECTED,
    BACKED_UP,
    IN_PROGRESS,
    NEEDS_ATTENTION
}

enum class DriveBackupErrorCode {
    NONE,
    AUTH_REQUIRED,
    ACCOUNT_UNAVAILABLE,
    REVOCATION_PENDING,
    NETWORK_ERROR,
    STORAGE_FULL,
    SERVER_RETRYABLE,
    INVALID_BACKUP,
    LOCAL_KEY_UNAVAILABLE,
    PASSPHRASE_REQUIRED,
    OTHER
}

@Serializable
data class DriveRemoteBackupItem(
    val id: String,
    val fileName: String,
    val createdAtMillis: Long,
    val sizeBytes: Long,
    val sha256Checksum: String? = null,
    val isFullBackup: Boolean = true,
    val isEncryptedLegacy: Boolean = false
)

@Serializable
data class PendingDriveUploadCheckpoint(
    val operationId: String,
    val fileId: String,
    val archiveName: String,
    val expectedSizeBytes: Long,
    val expectedSha256: String,
    val folderId: String? = null,
    val refreshedAuthOnce: Boolean = false,
    val updatedAtMillis: Long = 0L
)

enum class DriveAutoBackupFrequency {
    DAILY,
    WEEKLY,
    MONTHLY,
    MANUAL_ONLY,
    OFF
}

enum class DriveNetworkCheckResult {
    ALLOWED,
    NO_CONNECTION,
    REQUIRES_UNMETERED_WIFI
}

enum class DriveBackupStage {
    IDLE,
    PREPARING,
    CREATING_ARCHIVE,
    UPLOADING,
    VERIFYING,
    COMPLETED,
    FAILED
}

data class DriveBackupOperationProgress(
    val isRunning: Boolean = false,
    val stage: DriveBackupStage = DriveBackupStage.IDLE,
    val operationId: String? = null,
    val completedMessage: String? = null,
    val errorMessage: String? = null,
    val isError: Boolean = false
)

enum class DriveAvailableBackupsLoadState {
    IDLE,
    LOADING,
    LOADED,
    FAILED
}

data class DriveBackupLocalState(
    val connectedEmail: String? = null,
    val driveFolderId: String? = null,
    val status: DriveConnectionStatus = DriveConnectionStatus.NOT_CONNECTED,
    val autoBackupEnabled: Boolean = false,
    val autoBackupFrequency: DriveAutoBackupFrequency = DriveAutoBackupFrequency.DAILY,
    val backupOverMobileData: Boolean = false,
    val hasPassphraseConfigured: Boolean = false,
    val lastBackupMillis: Long? = null,
    val lastBackupSizeBytes: Long? = null,
    val lastErrorCode: DriveBackupErrorCode = DriveBackupErrorCode.NONE,
    val lastErrorMessage: String? = null,
    val revocationPending: Boolean = false,
    val availableBackups: List<DriveRemoteBackupItem> = emptyList(),
    val pendingCheckpoints: Map<String, PendingDriveUploadCheckpoint> = emptyMap()
)

object DriveBackupLogSanitizer {
    private val bearerRegex = Regex("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+")
    private val googleTokenRegex = Regex("ya29\\.[A-Za-z0-9._-]+")

    fun sanitize(raw: String?, maxLength: Int = 180): String {
        if (raw.isNullOrBlank()) return ""
        val redacted = bearerRegex.replace(raw, "Bearer [REDACTED]")
            .let { googleTokenRegex.replace(it, "[REDACTED]") }
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
        return if (redacted.length <= maxLength) redacted else redacted.take(maxLength) + "…"
    }
}
