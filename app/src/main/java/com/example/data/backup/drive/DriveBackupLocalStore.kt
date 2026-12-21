package com.example.data.backup.drive

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.driveBackupDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "keepwise_drive_backup_prefs"
)

/**
 * Persists strictly non-secret Google Drive backup status, folder metadata, available backup
 * summary entries, and per-operation duplicate-resistant upload checkpoints.
 * Never persists OAuth access tokens, refresh tokens, or backup passphrases.
 */
class DriveBackupLocalStore(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val stateFlow: Flow<DriveBackupLocalState> = context.driveBackupDataStore.data.map { prefs ->
        val rawStatus = prefs[KEY_STATUS]
        val parsedStatus = runCatching {
            if (rawStatus.isNullOrBlank()) DriveConnectionStatus.NOT_CONNECTED
            else DriveConnectionStatus.valueOf(rawStatus)
        }.getOrDefault(DriveConnectionStatus.NOT_CONNECTED)

        val rawErrorCode = prefs[KEY_LAST_ERROR_CODE]
        val parsedErrorCode = runCatching {
            if (rawErrorCode.isNullOrBlank()) DriveBackupErrorCode.NONE
            else DriveBackupErrorCode.valueOf(rawErrorCode)
        }.getOrDefault(DriveBackupErrorCode.NONE)

        val rawFreq = prefs[KEY_AUTO_BACKUP_FREQUENCY]
        val parsedFrequency = runCatching {
            if (!rawFreq.isNullOrBlank()) {
                DriveAutoBackupFrequency.valueOf(rawFreq)
            } else if (prefs.contains(KEY_AUTO_BACKUP_ENABLED)) {
                if (prefs[KEY_AUTO_BACKUP_ENABLED] == true) DriveAutoBackupFrequency.DAILY
                else DriveAutoBackupFrequency.MANUAL_ONLY
            } else {
                DriveAutoBackupFrequency.DAILY
            }
        }.getOrDefault(DriveAutoBackupFrequency.DAILY)

        val backupOverMobileData = prefs[KEY_BACKUP_OVER_MOBILE_DATA] ?: false
        val isAutoScheduled = parsedFrequency == DriveAutoBackupFrequency.DAILY ||
            parsedFrequency == DriveAutoBackupFrequency.WEEKLY ||
            parsedFrequency == DriveAutoBackupFrequency.MONTHLY

        DriveBackupLocalState(
            connectedEmail = prefs[KEY_CONNECTED_EMAIL],
            driveFolderId = prefs[KEY_DRIVE_FOLDER_ID],
            status = parsedStatus,
            autoBackupEnabled = isAutoScheduled,
            autoBackupFrequency = parsedFrequency,
            backupOverMobileData = backupOverMobileData,
            hasPassphraseConfigured = prefs[KEY_HAS_PASSPHRASE_CONFIGURED] ?: false,
            lastBackupMillis = prefs[KEY_LAST_BACKUP_MILLIS],
            lastBackupSizeBytes = prefs[KEY_LAST_BACKUP_SIZE_BYTES],
            lastErrorCode = parsedErrorCode,
            lastErrorMessage = prefs[KEY_LAST_ERROR_MESSAGE],
            revocationPending = prefs[KEY_REVOCATION_PENDING] ?: false,
            availableBackups = decodeBackups(prefs[KEY_AVAILABLE_BACKUPS_JSON]),
            pendingCheckpoints = decodeCheckpoints(prefs[KEY_PENDING_CHECKPOINTS_JSON])
        )
    }

    suspend fun getSnapshot(): DriveBackupLocalState = withContext(Dispatchers.IO) {
        stateFlow.first()
    }

    suspend fun recordConnected(
        email: String,
        folderId: String,
        availableBackups: List<DriveRemoteBackupItem>
    ) = withContext(Dispatchers.IO) {
        context.driveBackupDataStore.edit { prefs ->
            val previousEmail = prefs[KEY_CONNECTED_EMAIL]
            val accountChanged = !previousEmail.isNullOrBlank() &&
                !previousEmail.equals(email, ignoreCase = true)
            if (accountChanged) {
                prefs.remove(KEY_PENDING_CHECKPOINTS_JSON)
                prefs.remove(KEY_LAST_BACKUP_MILLIS)
                prefs.remove(KEY_LAST_BACKUP_SIZE_BYTES)
            }
            val trimmedBackups = availableBackups.take(MAX_LISTED_BACKUPS)
            prefs[KEY_CONNECTED_EMAIL] = email
            prefs[KEY_DRIVE_FOLDER_ID] = folderId
            prefs[KEY_REVOCATION_PENDING] = false
            prefs.remove(KEY_LAST_ERROR_CODE)
            prefs.remove(KEY_LAST_ERROR_MESSAGE)
            prefs[KEY_AVAILABLE_BACKUPS_JSON] = json.encodeToString(trimmedBackups)
            prefs[KEY_STATUS] = resolvedIdleStatus(prefs, trimmedBackups).name
        }
    }

    suspend fun setPassphraseConfigured(configured: Boolean) = withContext(Dispatchers.IO) {
        context.driveBackupDataStore.edit { prefs ->
            prefs[KEY_HAS_PASSPHRASE_CONFIGURED] = configured
        }
    }

    suspend fun setAutoBackupEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        val targetFreq = if (enabled) DriveAutoBackupFrequency.DAILY else DriveAutoBackupFrequency.MANUAL_ONLY
        setAutoBackupFrequency(targetFreq)
    }

    suspend fun setAutoBackupFrequency(frequency: DriveAutoBackupFrequency) = withContext(Dispatchers.IO) {
        context.driveBackupDataStore.edit { prefs ->
            prefs[KEY_AUTO_BACKUP_FREQUENCY] = frequency.name
            prefs[KEY_AUTO_BACKUP_ENABLED] = (
                frequency == DriveAutoBackupFrequency.DAILY ||
                    frequency == DriveAutoBackupFrequency.WEEKLY ||
                    frequency == DriveAutoBackupFrequency.MONTHLY
                )
        }
    }

    suspend fun setBackupOverMobileData(enabled: Boolean) = withContext(Dispatchers.IO) {
        context.driveBackupDataStore.edit { prefs ->
            prefs[KEY_BACKUP_OVER_MOBILE_DATA] = enabled
        }
    }

    suspend fun updateAvailableBackups(
        backups: List<DriveRemoteBackupItem>,
        folderId: String? = null
    ) = withContext(Dispatchers.IO) {
        context.driveBackupDataStore.edit { prefs ->
            if (!folderId.isNullOrBlank()) {
                prefs[KEY_DRIVE_FOLDER_ID] = folderId
            }
            val trimmedBackups = backups.take(MAX_LISTED_BACKUPS)
            prefs[KEY_AVAILABLE_BACKUPS_JSON] = json.encodeToString(trimmedBackups)
            if (prefs[KEY_STATUS] != DriveConnectionStatus.IN_PROGRESS.name) {
                prefs[KEY_STATUS] = resolvedIdleStatus(prefs, trimmedBackups).name
                prefs.remove(KEY_LAST_ERROR_CODE)
                prefs.remove(KEY_LAST_ERROR_MESSAGE)
            }
        }
    }

    suspend fun setInProgress(inProgress: Boolean) = withContext(Dispatchers.IO) {
        context.driveBackupDataStore.edit { prefs ->
            val current = prefs[KEY_STATUS]
            if (inProgress) {
                prefs[KEY_STATUS] = DriveConnectionStatus.IN_PROGRESS.name
            } else if (current == DriveConnectionStatus.IN_PROGRESS.name) {
                val backups = decodeBackups(prefs[KEY_AVAILABLE_BACKUPS_JSON])
                prefs[KEY_STATUS] = resolvedIdleStatus(prefs, backups).name
            }
        }
    }

    private fun resolvedIdleStatus(
        prefs: Preferences,
        backups: List<DriveRemoteBackupItem>
    ): DriveConnectionStatus {
        val hasEmail = !prefs[KEY_CONNECTED_EMAIL].isNullOrBlank()
        if (!hasEmail) return DriveConnectionStatus.NOT_CONNECTED
        val hasBackup = prefs[KEY_LAST_BACKUP_MILLIS] != null || backups.isNotEmpty()
        return if (hasBackup) DriveConnectionStatus.BACKED_UP else DriveConnectionStatus.CONNECTED
    }

    suspend fun recordBackupSuccess(
        operationId: String,
        folderId: String,
        timestampMillis: Long,
        sizeBytes: Long,
        availableBackups: List<DriveRemoteBackupItem>
    ) = withContext(Dispatchers.IO) {
        context.driveBackupDataStore.edit { prefs ->
            prefs[KEY_DRIVE_FOLDER_ID] = folderId
            prefs[KEY_STATUS] = DriveConnectionStatus.BACKED_UP.name
            prefs[KEY_LAST_BACKUP_MILLIS] = timestampMillis
            prefs[KEY_LAST_BACKUP_SIZE_BYTES] = sizeBytes
            prefs[KEY_REVOCATION_PENDING] = false
            prefs.remove(KEY_LAST_ERROR_CODE)
            prefs.remove(KEY_LAST_ERROR_MESSAGE)
            prefs[KEY_AVAILABLE_BACKUPS_JSON] = json.encodeToString(availableBackups.take(MAX_LISTED_BACKUPS))
            removeCheckpointLocked(prefs, operationId)
        }
    }

    suspend fun recordAttentionNeeded(
        errorCode: DriveBackupErrorCode,
        message: String,
        clearPendingOperationId: String? = null
    ) = withContext(Dispatchers.IO) {
        context.driveBackupDataStore.edit { prefs ->
            prefs[KEY_STATUS] = DriveConnectionStatus.NEEDS_ATTENTION.name
            prefs[KEY_LAST_ERROR_CODE] = errorCode.name
            prefs[KEY_LAST_ERROR_MESSAGE] = DriveBackupLogSanitizer.sanitize(message)
            if (clearPendingOperationId != null) {
                removeCheckpointLocked(prefs, clearPendingOperationId)
            }
        }
    }

    suspend fun recordTransientFailure(
        errorCode: DriveBackupErrorCode,
        message: String
    ) = withContext(Dispatchers.IO) {
        context.driveBackupDataStore.edit { prefs ->
            val hasEmail = !prefs[KEY_CONNECTED_EMAIL].isNullOrBlank()
            prefs[KEY_STATUS] = if (hasEmail) {
                DriveConnectionStatus.NEEDS_ATTENTION.name
            } else {
                DriveConnectionStatus.NOT_CONNECTED.name
            }
            prefs[KEY_LAST_ERROR_CODE] = errorCode.name
            prefs[KEY_LAST_ERROR_MESSAGE] = DriveBackupLogSanitizer.sanitize(message)
        }
    }

    suspend fun savePendingCheckpoint(checkpoint: PendingDriveUploadCheckpoint) = withContext(Dispatchers.IO) {
        context.driveBackupDataStore.edit { prefs ->
            val map = decodeCheckpoints(prefs[KEY_PENDING_CHECKPOINTS_JSON]).toMutableMap()
            map[checkpoint.operationId] = checkpoint
            pruneCheckpoints(map, protectedId = checkpoint.operationId, nowMillis = checkpoint.updatedAtMillis)
            prefs[KEY_PENDING_CHECKPOINTS_JSON] = json.encodeToString(map)
        }
    }

    suspend fun tryClaimAuthRefresh(operationId: String, nowMillis: Long = System.currentTimeMillis()): Boolean =
        withContext(Dispatchers.IO) {
            var claimed = false
            context.driveBackupDataStore.edit { prefs ->
                val map = decodeCheckpoints(prefs[KEY_PENDING_CHECKPOINTS_JSON]).toMutableMap()
                val existing = map[operationId]
                if (existing?.refreshedAuthOnce == true) {
                    claimed = false
                } else if (existing != null) {
                    map[operationId] = existing.copy(refreshedAuthOnce = true, updatedAtMillis = nowMillis)
                    prefs[KEY_PENDING_CHECKPOINTS_JSON] = json.encodeToString(map)
                    claimed = true
                } else {
                    map[operationId] = PendingDriveUploadCheckpoint(
                        operationId = operationId,
                        fileId = "",
                        archiveName = "",
                        expectedSizeBytes = 0L,
                        expectedSha256 = "",
                        refreshedAuthOnce = true,
                        updatedAtMillis = nowMillis
                    )
                    pruneCheckpoints(map, protectedId = operationId, nowMillis = nowMillis)
                    prefs[KEY_PENDING_CHECKPOINTS_JSON] = json.encodeToString(map)
                    claimed = true
                }
            }
            claimed
        }

    suspend fun removePendingCheckpoint(operationId: String) = withContext(Dispatchers.IO) {
        context.driveBackupDataStore.edit { prefs ->
            removeCheckpointLocked(prefs, operationId)
        }
    }

    suspend fun resetOnDisconnect(
        revocationSucceeded: Boolean,
        errorMessage: String? = null
    ) = withContext(Dispatchers.IO) {
        context.driveBackupDataStore.edit { prefs ->
            prefs.remove(KEY_CONNECTED_EMAIL)
            prefs.remove(KEY_DRIVE_FOLDER_ID)
            prefs.remove(KEY_LAST_BACKUP_MILLIS)
            prefs.remove(KEY_LAST_BACKUP_SIZE_BYTES)
            prefs.remove(KEY_AVAILABLE_BACKUPS_JSON)
            prefs.remove(KEY_PENDING_CHECKPOINTS_JSON)
            prefs[KEY_HAS_PASSPHRASE_CONFIGURED] = false
            // Preserve user's chosen backup frequency and mobile-data preference across disconnects.
            prefs[KEY_REVOCATION_PENDING] = !revocationSucceeded
            if (revocationSucceeded) {
                prefs[KEY_STATUS] = DriveConnectionStatus.NOT_CONNECTED.name
                prefs.remove(KEY_LAST_ERROR_CODE)
                prefs.remove(KEY_LAST_ERROR_MESSAGE)
            } else {
                prefs[KEY_STATUS] = DriveConnectionStatus.NOT_CONNECTED.name
                prefs[KEY_LAST_ERROR_CODE] = DriveBackupErrorCode.REVOCATION_PENDING.name
                if (!errorMessage.isNullOrBlank()) {
                    prefs[KEY_LAST_ERROR_MESSAGE] = DriveBackupLogSanitizer.sanitize(errorMessage)
                } else {
                    prefs.remove(KEY_LAST_ERROR_MESSAGE)
                }
            }
        }
    }

    private fun removeCheckpointLocked(prefs: MutablePreferences, operationId: String) {
        val map = decodeCheckpoints(prefs[KEY_PENDING_CHECKPOINTS_JSON]).toMutableMap()
        if (map.remove(operationId) != null) {
            if (map.isEmpty()) {
                prefs.remove(KEY_PENDING_CHECKPOINTS_JSON)
            } else {
                prefs[KEY_PENDING_CHECKPOINTS_JSON] = json.encodeToString(map)
            }
        }
    }

    private fun pruneCheckpoints(
        map: MutableMap<String, PendingDriveUploadCheckpoint>,
        protectedId: String,
        nowMillis: Long
    ) {
        if (map.size <= MAX_CHECKPOINTS) return
        val cutoff = nowMillis - CHECKPOINT_TTL_MILLIS
        val expired = map.entries
            .filter { it.key != protectedId && it.value.updatedAtMillis in 1 until cutoff }
            .map { it.key }
        expired.forEach { map.remove(it) }
        while (map.size > MAX_CHECKPOINTS) {
            val oldest = map.entries
                .filter { it.key != protectedId }
                .minByOrNull { it.value.updatedAtMillis }
                ?.key ?: break
            map.remove(oldest)
        }
    }

    private fun decodeBackups(raw: String?): List<DriveRemoteBackupItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString<List<DriveRemoteBackupItem>>(raw).take(MAX_LISTED_BACKUPS)
        }.getOrDefault(emptyList())
    }

    private fun decodeCheckpoints(raw: String?): Map<String, PendingDriveUploadCheckpoint> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, PendingDriveUploadCheckpoint>>(raw)
        }.getOrDefault(emptyMap())
    }

    companion object {
        private const val MAX_LISTED_BACKUPS = 12
        private const val MAX_CHECKPOINTS = 8
        private const val CHECKPOINT_TTL_MILLIS = 7L * 24L * 60L * 60L * 1000L

        private val KEY_CONNECTED_EMAIL = stringPreferencesKey("drive_connected_email")
        private val KEY_DRIVE_FOLDER_ID = stringPreferencesKey("drive_folder_id")
        private val KEY_STATUS = stringPreferencesKey("drive_connection_status")
        private val KEY_AUTO_BACKUP_ENABLED = booleanPreferencesKey("drive_auto_backup_enabled")
        private val KEY_AUTO_BACKUP_FREQUENCY = stringPreferencesKey("drive_auto_backup_frequency")
        private val KEY_BACKUP_OVER_MOBILE_DATA = booleanPreferencesKey("drive_backup_over_mobile_data")
        private val KEY_HAS_PASSPHRASE_CONFIGURED = booleanPreferencesKey("drive_has_passphrase_configured")
        private val KEY_LAST_BACKUP_MILLIS = longPreferencesKey("drive_last_backup_millis")
        private val KEY_LAST_BACKUP_SIZE_BYTES = longPreferencesKey("drive_last_backup_size_bytes")
        private val KEY_LAST_ERROR_CODE = stringPreferencesKey("drive_last_error_code")
        private val KEY_LAST_ERROR_MESSAGE = stringPreferencesKey("drive_last_error_message")
        private val KEY_REVOCATION_PENDING = booleanPreferencesKey("drive_revocation_pending")
        private val KEY_AVAILABLE_BACKUPS_JSON = stringPreferencesKey("drive_available_backups_json")
        private val KEY_PENDING_CHECKPOINTS_JSON = stringPreferencesKey("drive_pending_checkpoints_json")
    }
}
