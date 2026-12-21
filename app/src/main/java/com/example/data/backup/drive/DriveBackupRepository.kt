package com.example.data.backup.drive

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.R
import com.example.data.backup.BackupImportSummary
import com.example.data.backup.FullBackupInspection
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.backup.StagedBackupArchive
import com.example.data.crypto.CryptoKeyManager
import com.example.data.prefs.KeepwisePreferences
import com.example.worker.backup.DriveBackupNotificationHelper
import com.example.worker.backup.DriveBackupScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

sealed interface DriveConnectOutcome {
    data class Connected(val email: String, val backupCount: Int) : DriveConnectOutcome
    data class NeedsConsent(val intentSender: android.app.PendingIntent) : DriveConnectOutcome
    data class Failed(val message: String, val errorCode: DriveBackupErrorCode) : DriveConnectOutcome
}

sealed interface DriveBackupStepOutcome {
    data class Success(
        val fileName: String,
        val sizeBytes: Long,
        val timestampMillis: Long,
        val prunedCount: Int
    ) : DriveBackupStepOutcome

    data class Skipped(val reason: String) : DriveBackupStepOutcome
    data class RetryableFailure(val message: String, val errorCode: DriveBackupErrorCode) : DriveBackupStepOutcome
    data class NeedsReauth(val message: String, val errorCode: DriveBackupErrorCode) : DriveBackupStepOutcome
    data class Failed(val message: String, val errorCode: DriveBackupErrorCode) : DriveBackupStepOutcome
}

class DriveBackupRepository(
    private val appContext: Context,
    private val localStore: DriveBackupLocalStore,
    private val preferences: KeepwisePreferences,
    private val backupManager: KeepwiseBackupManager,
    private val cryptoKeyManager: CryptoKeyManager,
    private val tokenGateway: DriveTokenGateway = GmsDriveTokenGateway(),
    private val restClient: DriveBackupRestClient = DriveBackupRestClient(),
    private val scheduler: DriveBackupScheduler = DriveBackupScheduler(appContext),
    private val nowMillisProvider: () -> Long = { System.currentTimeMillis() },
    private val networkPolicyChecker: (Boolean) -> DriveNetworkCheckResult = { requireUnmetered ->
        checkDeviceNetwork(appContext, requireUnmetered)
    }
) {

    private val backupMutex = Mutex()
    private val refreshMutex = Mutex()

    private val _backupProgressFlow = MutableStateFlow(DriveBackupOperationProgress())
    val backupProgressFlow: StateFlow<DriveBackupOperationProgress> = _backupProgressFlow.asStateFlow()

    private val _backupsLoadStateFlow = MutableStateFlow(DriveAvailableBackupsLoadState.IDLE)
    val backupsLoadStateFlow: StateFlow<DriveAvailableBackupsLoadState> = _backupsLoadStateFlow.asStateFlow()

    private val _backupsLoadErrorFlow = MutableStateFlow<String?>(null)
    val backupsLoadErrorFlow: StateFlow<String?> = _backupsLoadErrorFlow.asStateFlow()

    private val _nextScheduledBackupMillisFlow = MutableStateFlow<Long?>(null)
    val nextScheduledBackupMillisFlow: StateFlow<Long?> = _nextScheduledBackupMillisFlow.asStateFlow()

    val driveStateFlow: Flow<DriveBackupLocalState> = localStore.stateFlow

    suspend fun getSnapshot(): DriveBackupLocalState = localStore.getSnapshot()

    suspend fun enqueueManualBackup(): Boolean {
        if (backupMutex.isLocked || _backupProgressFlow.value.isRunning) {
            return false
        }
        val snap = localStore.getSnapshot()
        if (snap.connectedEmail.isNullOrBlank()) {
            val msg = appContext.getString(R.string.drive_error_not_connected)
            _backupProgressFlow.value = DriveBackupOperationProgress(
                isRunning = false,
                stage = DriveBackupStage.FAILED,
                errorMessage = msg,
                isError = true
            )
            return false
        }
        if (snap.autoBackupFrequency == DriveAutoBackupFrequency.OFF) {
            val msg = appContext.getString(R.string.drive_error_backups_paused)
            _backupProgressFlow.value = DriveBackupOperationProgress(
                isRunning = false,
                stage = DriveBackupStage.FAILED,
                errorMessage = msg,
                isError = true
            )
            return false
        }
        when (networkPolicyChecker(!snap.backupOverMobileData)) {
            DriveNetworkCheckResult.NO_CONNECTION -> {
                val msg = appContext.getString(R.string.drive_error_network)
                _backupProgressFlow.value = DriveBackupOperationProgress(
                    isRunning = false,
                    stage = DriveBackupStage.FAILED,
                    errorMessage = msg,
                    isError = true
                )
                return false
            }
            DriveNetworkCheckResult.REQUIRES_UNMETERED_WIFI -> {
                val msg = appContext.getString(R.string.drive_error_wifi_required)
                _backupProgressFlow.value = DriveBackupOperationProgress(
                    isRunning = false,
                    stage = DriveBackupStage.FAILED,
                    errorMessage = msg,
                    isError = true
                )
                return false
            }
            DriveNetworkCheckResult.ALLOWED -> Unit
        }

        val opId = "manual-${UUID.randomUUID()}"
        _backupProgressFlow.value = DriveBackupOperationProgress(
            isRunning = true,
            stage = DriveBackupStage.PREPARING,
            operationId = opId
        )
        scheduler.enqueueManualBackupNow(opId, backupOverMobileData = snap.backupOverMobileData)
        return true
    }

    fun clearBackupProgressOutcome() {
        val current = _backupProgressFlow.value
        if (!current.isRunning && current.stage != DriveBackupStage.IDLE) {
            _backupProgressFlow.value = DriveBackupOperationProgress()
        }
    }

    fun refreshNextScheduledBackupTime() {
        _nextScheduledBackupMillisFlow.value = scheduler.getNextAutoBackupTimeMillis()
    }

    suspend fun setAutoBackupEnabled(enabled: Boolean) {
        val targetFreq = if (enabled) DriveAutoBackupFrequency.DAILY else DriveAutoBackupFrequency.MANUAL_ONLY
        setAutoBackupFrequency(targetFreq)
    }

    suspend fun setAutoBackupFrequency(frequency: DriveAutoBackupFrequency) {
        localStore.setAutoBackupFrequency(frequency)
        val snap = localStore.getSnapshot()
        if (!snap.connectedEmail.isNullOrBlank() && !snap.revocationPending) {
            scheduler.scheduleAutoBackup(frequency, snap.backupOverMobileData)
        } else {
            scheduler.cancelAutoBackup()
        }
        refreshNextScheduledBackupTime()
    }

    suspend fun setBackupOverMobileData(enabled: Boolean) {
        localStore.setBackupOverMobileData(enabled)
        val snap = localStore.getSnapshot()
        if (!snap.connectedEmail.isNullOrBlank() && !snap.revocationPending) {
            scheduler.scheduleAutoBackup(snap.autoBackupFrequency, enabled)
        }
        refreshNextScheduledBackupTime()
    }

    suspend fun ensureAutoBackupScheduled() {
        val snap = localStore.getSnapshot()
        if (!snap.connectedEmail.isNullOrBlank() && !snap.revocationPending) {
            scheduler.ensureAutoBackupScheduled(snap.autoBackupFrequency, snap.backupOverMobileData)
        } else {
            scheduler.cancelAutoBackup()
        }
        refreshNextScheduledBackupTime()
    }

    suspend fun startInteractiveConnect(activity: Activity): DriveConnectOutcome {
        val hint = localStore.getSnapshot().connectedEmail
        return when (val auth = tokenGateway.authorizeForeground(activity, hint)) {
            is DriveAuthOutcome.ResolutionRequired -> {
                val pending = auth.pendingIntent
                if (pending != null) {
                    DriveConnectOutcome.NeedsConsent(pending)
                } else {
                    val msg = appContext.getString(R.string.drive_error_reconnect_required)
                    localStore.recordAttentionNeeded(DriveBackupErrorCode.AUTH_REQUIRED, msg)
                    DriveConnectOutcome.Failed(msg, DriveBackupErrorCode.AUTH_REQUIRED)
                }
            }
            is DriveAuthOutcome.TokenAcquired -> completeAuthorizationWithToken(auth.accessToken)
            is DriveAuthOutcome.Failed -> {
                val code = if (auth.isTransientNetwork) {
                    DriveBackupErrorCode.NETWORK_ERROR
                } else if (auth.accountUnavailable) {
                    DriveBackupErrorCode.ACCOUNT_UNAVAILABLE
                } else {
                    DriveBackupErrorCode.AUTH_REQUIRED
                }
                val msg = if (auth.isTransientNetwork) {
                    appContext.getString(R.string.drive_error_network)
                } else {
                    appContext.getString(R.string.drive_error_connect_failed)
                }
                localStore.recordTransientFailure(code, msg)
                DriveConnectOutcome.Failed(msg, code)
            }
        }
    }

    suspend fun completeConnectFromIntent(data: Intent?): DriveConnectOutcome {
        return when (val auth = tokenGateway.extractResultFromIntent(appContext, data)) {
            is DriveAuthOutcome.TokenAcquired -> completeAuthorizationWithToken(auth.accessToken)
            is DriveAuthOutcome.ResolutionRequired -> {
                val msg = appContext.getString(R.string.drive_error_reconnect_required)
                localStore.recordAttentionNeeded(DriveBackupErrorCode.AUTH_REQUIRED, msg)
                DriveConnectOutcome.Failed(msg, DriveBackupErrorCode.AUTH_REQUIRED)
            }
            is DriveAuthOutcome.Failed -> {
                val msg = appContext.getString(R.string.drive_error_connect_failed)
                val code = if (auth.isTransientNetwork) DriveBackupErrorCode.NETWORK_ERROR else DriveBackupErrorCode.AUTH_REQUIRED
                localStore.recordTransientFailure(code, msg)
                DriveConnectOutcome.Failed(msg, code)
            }
        }
    }

    private suspend fun completeAuthorizationWithToken(token: String): DriveConnectOutcome {
        var mutableToken: String? = token
        return try {
            val snapshot = localStore.getSnapshot()
            val email = when (val aboutRes = restClient.fetchAccountEmail(mutableToken!!)) {
                is DriveRestResult.Success -> aboutRes.value
                is DriveRestResult.Unauthorized,
                is DriveRestResult.Forbidden -> {
                    val msg = appContext.getString(R.string.drive_error_reconnect_required)
                    localStore.recordAttentionNeeded(DriveBackupErrorCode.AUTH_REQUIRED, msg)
                    return DriveConnectOutcome.Failed(msg, DriveBackupErrorCode.AUTH_REQUIRED)
                }
                is DriveRestResult.NetworkFailure,
                is DriveRestResult.RetryableServerError -> {
                    val msg = appContext.getString(R.string.drive_error_network)
                    localStore.recordTransientFailure(DriveBackupErrorCode.NETWORK_ERROR, msg)
                    return DriveConnectOutcome.Failed(msg, DriveBackupErrorCode.NETWORK_ERROR)
                }
                else -> {
                    val msg = appContext.getString(R.string.drive_error_connect_failed)
                    localStore.recordTransientFailure(DriveBackupErrorCode.OTHER, msg)
                    return DriveConnectOutcome.Failed(msg, DriveBackupErrorCode.OTHER)
                }
            }

            val activeToken = mutableToken
            val folderId = when (val folderRes = restClient.ensureBackupFolder(activeToken, snapshot.driveFolderId)) {
                is DriveRestResult.Success -> folderRes.value
                is DriveRestResult.Forbidden -> {
                    val isQuota = folderRes.reason.equals("storageQuotaExceeded", ignoreCase = true)
                    val code = if (isQuota) DriveBackupErrorCode.STORAGE_FULL else DriveBackupErrorCode.AUTH_REQUIRED
                    val msg = if (isQuota) {
                        appContext.getString(R.string.drive_error_storage_full)
                    } else {
                        appContext.getString(R.string.drive_error_reconnect_required)
                    }
                    localStore.recordAttentionNeeded(code, msg)
                    return DriveConnectOutcome.Failed(msg, code)
                }
                is DriveRestResult.Unauthorized -> {
                    val msg = appContext.getString(R.string.drive_error_reconnect_required)
                    localStore.recordAttentionNeeded(DriveBackupErrorCode.AUTH_REQUIRED, msg)
                    return DriveConnectOutcome.Failed(msg, DriveBackupErrorCode.AUTH_REQUIRED)
                }
                else -> {
                    val msg = appContext.getString(R.string.drive_error_network)
                    localStore.recordTransientFailure(DriveBackupErrorCode.NETWORK_ERROR, msg)
                    return DriveConnectOutcome.Failed(msg, DriveBackupErrorCode.NETWORK_ERROR)
                }
            }

            val backups = listBackupsOrEmpty(activeToken, folderId)
            runCatching { cryptoKeyManager.clearSealedPassphrase() }
            localStore.recordConnected(email = email, folderId = folderId, availableBackups = backups)
            DriveBackupNotificationHelper.cancelReconnectNotification(appContext)
            ensureAutoBackupScheduled()
            DriveConnectOutcome.Connected(email = email, backupCount = backups.size)
        } finally {
            mutableToken = null
        }
    }

    suspend fun refreshAvailableBackups(): DriveBackupStepOutcome {
        if (!refreshMutex.tryLock()) {
            return DriveBackupStepOutcome.Skipped("Already refreshing.")
        }
        return try {
            val snap = localStore.getSnapshot()
            val email = snap.connectedEmail?.takeIf { it.isNotBlank() }
                ?: return DriveBackupStepOutcome.Skipped("Not connected")
            if (snap.revocationPending) {
                val msg = appContext.getString(R.string.drive_error_reconnect_required)
                _backupsLoadStateFlow.value = DriveAvailableBackupsLoadState.FAILED
                _backupsLoadErrorFlow.value = msg
                return DriveBackupStepOutcome.NeedsReauth(msg, DriveBackupErrorCode.REVOCATION_PENDING)
            }

            _backupsLoadStateFlow.value = DriveAvailableBackupsLoadState.LOADING
            _backupsLoadErrorFlow.value = null

            val outcome = executeWithSingle401Refresh(
                operationId = "refresh-${UUID.randomUUID()}",
                email = email
            ) { token ->
                val folderId = when (val f = restClient.ensureBackupFolder(token, snap.driveFolderId)) {
                    is DriveRestResult.Success -> f.value
                    else -> return@executeWithSingle401Refresh mapRestFailure(f)
                }
                when (val listed = restClient.listBackupFiles(token, folderId)) {
                    is DriveRestResult.Success -> {
                        val items = toRemoteBackupItems(listed.value)
                        localStore.updateAvailableBackups(items, folderId = folderId)
                        DriveBackupStepOutcome.Success(
                            fileName = "",
                            sizeBytes = 0L,
                            timestampMillis = nowMillisProvider(),
                            prunedCount = 0
                        )
                    }
                    else -> mapRestFailure(listed)
                }
            }

            when (outcome) {
                is DriveBackupStepOutcome.Success -> {
                    _backupsLoadStateFlow.value = DriveAvailableBackupsLoadState.LOADED
                    _backupsLoadErrorFlow.value = null
                }
                is DriveBackupStepOutcome.NeedsReauth -> {
                    _backupsLoadStateFlow.value = DriveAvailableBackupsLoadState.FAILED
                    _backupsLoadErrorFlow.value = outcome.message
                }
                is DriveBackupStepOutcome.RetryableFailure -> {
                    _backupsLoadStateFlow.value = DriveAvailableBackupsLoadState.FAILED
                    _backupsLoadErrorFlow.value = outcome.message
                }
                is DriveBackupStepOutcome.Failed -> {
                    _backupsLoadStateFlow.value = DriveAvailableBackupsLoadState.FAILED
                    _backupsLoadErrorFlow.value = outcome.message
                }
                is DriveBackupStepOutcome.Skipped -> Unit
            }
            outcome
        } finally {
            refreshMutex.unlock()
        }
    }

    suspend fun performManualDriveBackup(
        operationId: String = "manual-${UUID.randomUUID()}"
    ): DriveBackupStepOutcome {
        if (!backupMutex.tryLock()) {
            return DriveBackupStepOutcome.Skipped(
                appContext.getString(R.string.drive_backup_already_running)
            )
        }
        return try {
            performDriveBackupInternal(
                operationId = operationId,
                isBackground = false
            )
        } finally {
            backupMutex.unlock()
        }
    }

    suspend fun performBackgroundAutoBackup(operationId: String): DriveBackupStepOutcome {
        if (!backupMutex.tryLock()) {
            return DriveBackupStepOutcome.Skipped("Another backup is already running.")
        }
        return try {
            val snap = localStore.getSnapshot()
            if (snap.autoBackupFrequency == DriveAutoBackupFrequency.OFF ||
                snap.autoBackupFrequency == DriveAutoBackupFrequency.MANUAL_ONLY
            ) {
                return DriveBackupStepOutcome.Skipped("Automatic backup disabled.")
            }
            if (snap.connectedEmail.isNullOrBlank() || snap.revocationPending) {
                return DriveBackupStepOutcome.Skipped("Google account not connected.")
            }
            if (snap.status == DriveConnectionStatus.NEEDS_ATTENTION &&
                (snap.lastErrorCode == DriveBackupErrorCode.AUTH_REQUIRED ||
                    snap.lastErrorCode == DriveBackupErrorCode.ACCOUNT_UNAVAILABLE)
            ) {
                return DriveBackupStepOutcome.Skipped("Account requires interactive reconnection.")
            }
            performDriveBackupInternal(
                operationId = operationId,
                isBackground = true
            )
        } finally {
            backupMutex.unlock()
        }
    }

    private suspend fun performDriveBackupInternal(
        operationId: String,
        isBackground: Boolean
    ): DriveBackupStepOutcome {
        val snap = localStore.getSnapshot()
        val email = snap.connectedEmail?.takeIf { it.isNotBlank() }
            ?: run {
                val msg = appContext.getString(R.string.drive_error_not_connected)
                _backupProgressFlow.value = DriveBackupOperationProgress(
                    isRunning = false,
                    stage = DriveBackupStage.FAILED,
                    operationId = operationId,
                    errorMessage = msg,
                    isError = true
                )
                return DriveBackupStepOutcome.Failed(msg, DriveBackupErrorCode.ACCOUNT_UNAVAILABLE)
            }
        if (snap.autoBackupFrequency == DriveAutoBackupFrequency.OFF) {
            val msg = appContext.getString(R.string.drive_error_backups_paused)
            _backupProgressFlow.value = DriveBackupOperationProgress(
                isRunning = false,
                stage = DriveBackupStage.FAILED,
                operationId = operationId,
                errorMessage = msg,
                isError = true
            )
            return DriveBackupStepOutcome.Failed(msg, DriveBackupErrorCode.OTHER)
        }
        when (networkPolicyChecker(!snap.backupOverMobileData)) {
            DriveNetworkCheckResult.NO_CONNECTION -> {
                val msg = appContext.getString(R.string.drive_error_network)
                _backupProgressFlow.value = DriveBackupOperationProgress(
                    isRunning = false,
                    stage = DriveBackupStage.FAILED,
                    operationId = operationId,
                    errorMessage = msg,
                    isError = true
                )
                return DriveBackupStepOutcome.RetryableFailure(msg, DriveBackupErrorCode.NETWORK_ERROR)
            }
            DriveNetworkCheckResult.REQUIRES_UNMETERED_WIFI -> {
                val msg = appContext.getString(R.string.drive_error_wifi_required)
                _backupProgressFlow.value = DriveBackupOperationProgress(
                    isRunning = false,
                    stage = DriveBackupStage.FAILED,
                    operationId = operationId,
                    errorMessage = msg,
                    isError = true
                )
                return if (isBackground) {
                    DriveBackupStepOutcome.RetryableFailure(msg, DriveBackupErrorCode.NETWORK_ERROR)
                } else {
                    DriveBackupStepOutcome.Failed(msg, DriveBackupErrorCode.NETWORK_ERROR)
                }
            }
            DriveNetworkCheckResult.ALLOWED -> Unit
        }
        if (snap.revocationPending) {
            val msg = appContext.getString(R.string.drive_error_reconnect_required)
            _backupProgressFlow.value = DriveBackupOperationProgress(
                isRunning = false,
                stage = DriveBackupStage.FAILED,
                operationId = operationId,
                errorMessage = msg,
                isError = true
            )
            return DriveBackupStepOutcome.NeedsReauth(msg, DriveBackupErrorCode.REVOCATION_PENDING)
        }

        localStore.setInProgress(true)
        _backupProgressFlow.value = DriveBackupOperationProgress(
            isRunning = true,
            stage = DriveBackupStage.PREPARING,
            operationId = operationId
        )
        var stagedArchive: StagedBackupArchive? = null
        try {
            _backupProgressFlow.value = DriveBackupOperationProgress(
                isRunning = true,
                stage = DriveBackupStage.CREATING_ARCHIVE,
                operationId = operationId
            )
            try {
                stagedArchive = backupManager.createStagedPortableArchive()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                val msg = e.message ?: appContext.getString(R.string.drive_error_backup_failed)
                localStore.recordAttentionNeeded(DriveBackupErrorCode.INVALID_BACKUP, msg, operationId)
                _backupProgressFlow.value = DriveBackupOperationProgress(
                    isRunning = false,
                    stage = DriveBackupStage.FAILED,
                    operationId = operationId,
                    errorMessage = msg,
                    isError = true
                )
                return DriveBackupStepOutcome.Failed(msg, DriveBackupErrorCode.INVALID_BACKUP)
            } catch (e: SecurityException) {
                val msg = e.message ?: appContext.getString(R.string.drive_error_backup_failed)
                localStore.recordAttentionNeeded(DriveBackupErrorCode.INVALID_BACKUP, msg, operationId)
                _backupProgressFlow.value = DriveBackupOperationProgress(
                    isRunning = false,
                    stage = DriveBackupStage.FAILED,
                    operationId = operationId,
                    errorMessage = msg,
                    isError = true
                )
                return DriveBackupStepOutcome.Failed(msg, DriveBackupErrorCode.INVALID_BACKUP)
            } catch (_: Throwable) {
                val msg = appContext.getString(R.string.drive_error_backup_failed)
                localStore.recordAttentionNeeded(DriveBackupErrorCode.OTHER, msg, operationId)
                _backupProgressFlow.value = DriveBackupOperationProgress(
                    isRunning = false,
                    stage = DriveBackupStage.FAILED,
                    operationId = operationId,
                    errorMessage = msg,
                    isError = true
                )
                return DriveBackupStepOutcome.Failed(msg, DriveBackupErrorCode.OTHER)
            }

            val expectedSize = stagedArchive.summary.archiveSizeBytes
            val expectedSha256 = stagedArchive.sha256Hex
            val archiveFile = stagedArchive.file
            val timestamp = nowMillisProvider()
            val formattedStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timestamp))
            val archiveName = "keepwise_backup_$formattedStamp.hvbackup"

            val stepOutcome = executeWithSingle401Refresh(
                operationId = operationId,
                email = email
            ) { token ->
                runUploadAndRetentionLocked(
                    token = token,
                    operationId = operationId,
                    cachedFolderId = localStore.getSnapshot().driveFolderId,
                    archiveName = archiveName,
                    archiveFile = archiveFile,
                    expectedSize = expectedSize,
                    expectedSha256 = expectedSha256,
                    timestampMillis = timestamp
                )
            }

            when (stepOutcome) {
                is DriveBackupStepOutcome.Success -> {
                    preferences.recordBackupExport(stepOutcome.timestampMillis)
                    DriveBackupNotificationHelper.cancelReconnectNotification(appContext)
                    _backupsLoadStateFlow.value = DriveAvailableBackupsLoadState.LOADED
                    _backupsLoadErrorFlow.value = null
                    _backupProgressFlow.value = DriveBackupOperationProgress(
                        isRunning = false,
                        stage = DriveBackupStage.COMPLETED,
                        operationId = operationId,
                        completedMessage = appContext.getString(R.string.drive_backup_done_short)
                    )
                }
                is DriveBackupStepOutcome.NeedsReauth -> {
                    localStore.recordAttentionNeeded(stepOutcome.errorCode, stepOutcome.message, operationId)
                    _backupProgressFlow.value = DriveBackupOperationProgress(
                        isRunning = false,
                        stage = DriveBackupStage.FAILED,
                        operationId = operationId,
                        errorMessage = stepOutcome.message,
                        isError = true
                    )
                }
                is DriveBackupStepOutcome.Failed -> {
                    localStore.recordAttentionNeeded(stepOutcome.errorCode, stepOutcome.message, operationId)
                    _backupProgressFlow.value = DriveBackupOperationProgress(
                        isRunning = false,
                        stage = DriveBackupStage.FAILED,
                        operationId = operationId,
                        errorMessage = stepOutcome.message,
                        isError = true
                    )
                }
                is DriveBackupStepOutcome.RetryableFailure -> {
                    if (!isBackground) {
                        localStore.recordTransientFailure(stepOutcome.errorCode, stepOutcome.message)
                    } else {
                        localStore.setInProgress(false)
                    }
                    _backupProgressFlow.value = DriveBackupOperationProgress(
                        isRunning = false,
                        stage = DriveBackupStage.FAILED,
                        operationId = operationId,
                        errorMessage = stepOutcome.message,
                        isError = true
                    )
                }
                is DriveBackupStepOutcome.Skipped -> {
                    localStore.setInProgress(false)
                    _backupProgressFlow.value = DriveBackupOperationProgress()
                }
            }
            return stepOutcome
        } finally {
            stagedArchive?.cleanup()
            localStore.setInProgress(false)
        }
    }

    private suspend fun runUploadAndRetentionLocked(
        token: String,
        operationId: String,
        cachedFolderId: String?,
        archiveName: String,
        archiveFile: File,
        expectedSize: Long,
        expectedSha256: String,
        timestampMillis: Long
    ): DriveBackupStepOutcome {
        val currentState = localStore.getSnapshot()
        val existingCheckpoint = currentState.pendingCheckpoints[operationId]

        val folderId = existingCheckpoint?.folderId?.takeIf { it.isNotBlank() }
            ?: when (val folderRes = restClient.ensureBackupFolder(token, cachedFolderId)) {
                is DriveRestResult.Success -> folderRes.value
                else -> return mapRestFailure(folderRes)
            }

        // First check if a previous retry attempt actually succeeded remotely using its pre-generated ID.
        if (existingCheckpoint != null && existingCheckpoint.fileId.isNotBlank()) {
            when (val priorRemote = restClient.getFileMetadata(token, existingCheckpoint.fileId)) {
                is DriveRestResult.Success -> {
                    if (DriveBackupRestClient.matchesVerifiedArchive(
                            priorRemote.value,
                            existingCheckpoint.expectedSizeBytes,
                            existingCheckpoint.expectedSha256
                        )
                    ) {
                        return finalizeRetentionAndRecordSuccess(
                            token = token,
                            operationId = operationId,
                            folderId = folderId,
                            verifiedRemote = priorRemote.value,
                            timestampMillis = timestampMillis
                        )
                    }
                }
                is DriveRestResult.NotFound -> Unit
                else -> return mapRestFailure(priorRemote)
            }
        }

        val fileId = existingCheckpoint?.fileId?.takeIf { it.isNotBlank() }
            ?: when (val idRes = restClient.generateFileId(token)) {
                is DriveRestResult.Success -> idRes.value
                else -> return mapRestFailure(idRes)
            }

        localStore.savePendingCheckpoint(
            PendingDriveUploadCheckpoint(
                operationId = operationId,
                fileId = fileId,
                archiveName = archiveName,
                expectedSizeBytes = expectedSize,
                expectedSha256 = expectedSha256,
                folderId = folderId,
                refreshedAuthOnce = existingCheckpoint?.refreshedAuthOnce ?: false,
                updatedAtMillis = timestampMillis
            )
        )

        _backupProgressFlow.value = DriveBackupOperationProgress(
            isRunning = true,
            stage = DriveBackupStage.UPLOADING,
            operationId = operationId
        )
        val uploadedMeta = when (
            val uploadRes = restClient.uploadBackupArchive(
                accessToken = token,
                folderId = folderId,
                fileId = fileId,
                fileName = archiveName,
                archiveFile = archiveFile,
                sha256Hex = expectedSha256,
                formatTag = DriveBackupRestClient.FORMAT_HVZIP_V1
            )
        ) {
            is DriveRestResult.Success -> uploadRes.value
            is DriveRestResult.Conflict -> {
                when (val conflictCheck = restClient.getFileMetadata(token, fileId)) {
                    is DriveRestResult.Success -> conflictCheck.value
                    is DriveRestResult.NotFound -> {
                        return DriveBackupStepOutcome.RetryableFailure(
                            appContext.getString(R.string.drive_error_network),
                            DriveBackupErrorCode.SERVER_RETRYABLE
                        )
                    }
                    else -> return mapRestFailure(conflictCheck)
                }
            }
            else -> return mapRestFailure(uploadRes)
        }

        _backupProgressFlow.value = DriveBackupOperationProgress(
            isRunning = true,
            stage = DriveBackupStage.VERIFYING,
            operationId = operationId
        )
        if (!DriveBackupRestClient.matchesVerifiedArchive(uploadedMeta, expectedSize, expectedSha256)) {
            return DriveBackupStepOutcome.Failed(
                appContext.getString(R.string.drive_error_verification_failed),
                DriveBackupErrorCode.INVALID_BACKUP
            )
        }

        return finalizeRetentionAndRecordSuccess(
            token = token,
            operationId = operationId,
            folderId = folderId,
            verifiedRemote = uploadedMeta,
            timestampMillis = timestampMillis
        )
    }

    private suspend fun finalizeRetentionAndRecordSuccess(
        token: String,
        operationId: String,
        folderId: String,
        verifiedRemote: DriveRemoteFileMetadata,
        timestampMillis: Long
    ): DriveBackupStepOutcome {
        val listedFiles = when (val listRes = restClient.listBackupFiles(token, folderId)) {
            is DriveRestResult.Success -> listRes.value
            else -> emptyList()
        }

        val toPrune = DriveBackupRestClient.selectBackupsToPrune(
            files = listedFiles,
            protectedNewFileId = verifiedRemote.id,
            maxRetained = MAX_RETAINED_BACKUPS
        )
        val deletedIds = mutableSetOf<String>()
        for (oldBackup in toPrune) {
            when (val del = restClient.deleteFile(token, oldBackup.id)) {
                is DriveRestResult.Success,
                is DriveRestResult.NotFound -> deletedIds.add(oldBackup.id)
                else -> break
            }
        }

        val remainingFiles = if (listedFiles.isEmpty()) {
            listOf(verifiedRemote)
        } else {
            listedFiles.filterNot { it.id in deletedIds }
        }
        val availableItems = toRemoteBackupItems(remainingFiles)
        val sizeBytes = verifiedRemote.size?.toLongOrNull() ?: 0L

        localStore.recordBackupSuccess(
            operationId = operationId,
            folderId = folderId,
            timestampMillis = timestampMillis,
            sizeBytes = sizeBytes,
            availableBackups = availableItems
        )

        return DriveBackupStepOutcome.Success(
            fileName = verifiedRemote.name,
            sizeBytes = sizeBytes,
            timestampMillis = timestampMillis,
            prunedCount = deletedIds.size
        )
    }

    suspend fun downloadAndInspectBackup(
        backupItem: DriveRemoteBackupItem,
        passphrase: CharArray? = null
    ): Result<FullBackupInspection> = withContext(Dispatchers.IO) {
        val copy = passphrase?.copyOf()
        val downloadLease = backupManager.acquireTempWorkFile("drive_download_", ".hvbackup")
        val downloadFile = downloadLease.file
        try {
            val snap = localStore.getSnapshot()
            val email = snap.connectedEmail?.takeIf { it.isNotBlank() }
                ?: return@withContext Result.failure(
                    IllegalStateException(appContext.getString(R.string.drive_error_not_connected))
                )

            var downloadedSummary: DownloadedFileSummary? = null
            val step = executeWithSingle401Refresh(
                operationId = "download-${UUID.randomUUID()}",
                email = email
            ) { token ->
                when (val dl = restClient.downloadFileToFile(token, backupItem.id, downloadFile)) {
                    is DriveRestResult.Success -> {
                        downloadedSummary = dl.value
                        DriveBackupStepOutcome.Success(backupItem.fileName, dl.value.bytesWritten, nowMillisProvider(), 0)
                    }
                    else -> mapRestFailure(dl)
                }
            }

            if (step !is DriveBackupStepOutcome.Success) {
                val msg = when (step) {
                    is DriveBackupStepOutcome.NeedsReauth -> step.message
                    is DriveBackupStepOutcome.RetryableFailure -> step.message
                    is DriveBackupStepOutcome.Failed -> step.message
                    is DriveBackupStepOutcome.Skipped -> step.reason
                    is DriveBackupStepOutcome.Success -> ""
                }
                return@withContext Result.failure(IllegalStateException(msg))
            }

            val summary = downloadedSummary
                ?: return@withContext Result.failure(IllegalStateException(appContext.getString(R.string.drive_error_restore_download)))
            if (backupItem.sizeBytes > 0L && summary.bytesWritten != backupItem.sizeBytes) {
                return@withContext Result.failure(
                    SecurityException(appContext.getString(R.string.drive_error_backup_corrupted))
                )
            }
            val expectedHash = backupItem.sha256Checksum?.trim()?.takeIf { it.isNotEmpty() }
            if (expectedHash != null && !summary.sha256Hex.equals(expectedHash, ignoreCase = true)) {
                return@withContext Result.failure(
                    SecurityException(appContext.getString(R.string.drive_error_backup_corrupted))
                )
            }

            val inspected = backupManager.inspectFullBackupFile(downloadFile, copy)
            Result.success(inspected)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            downloadLease.close()
            copy?.fill('\u0000')
        }
    }

    suspend fun applyInspectedDriveRestore(
        inspected: FullBackupInspection,
        replaceExisting: Boolean = true
    ): Result<BackupImportSummary> = withContext(Dispatchers.IO) {
        runCatching {
            backupManager.applyVerifiedFullBackup(
                inspected = inspected,
                replaceExisting = replaceExisting,
                restoreSettings = true
            )
        }
    }

    suspend fun disconnect(activity: Activity): Boolean {
        val hint = localStore.getSnapshot().connectedEmail
        val revoked = tokenGateway.revokeDriveScope(activity, hint)
        scheduler.cancelAutoBackup()
        DriveBackupNotificationHelper.cancelReconnectNotification(appContext)
        cryptoKeyManager.clearSealedPassphrase()
        localStore.resetOnDisconnect(
            revocationSucceeded = revoked,
            errorMessage = if (revoked) null else appContext.getString(R.string.drive_disconnect_revocation_pending)
        )
        _backupsLoadStateFlow.value = DriveAvailableBackupsLoadState.IDLE
        _backupsLoadErrorFlow.value = null
        _nextScheduledBackupMillisFlow.value = null
        _backupProgressFlow.value = DriveBackupOperationProgress()
        return revoked
    }

    private suspend fun executeWithSingle401Refresh(
        operationId: String,
        email: String,
        driveCall: suspend (String) -> DriveBackupStepOutcome
    ): DriveBackupStepOutcome {
        var token: String? = null
        try {
            when (val auth = tokenGateway.authorizeBackground(appContext, email)) {
                is DriveAuthOutcome.TokenAcquired -> token = auth.accessToken
                is DriveAuthOutcome.ResolutionRequired -> {
                    return DriveBackupStepOutcome.NeedsReauth(
                        appContext.getString(R.string.drive_error_reconnect_required),
                        DriveBackupErrorCode.AUTH_REQUIRED
                    )
                }
                is DriveAuthOutcome.Failed -> {
                    return if (auth.isTransientNetwork && !auth.accountUnavailable) {
                        DriveBackupStepOutcome.RetryableFailure(
                            appContext.getString(R.string.drive_error_network),
                            DriveBackupErrorCode.NETWORK_ERROR
                        )
                    } else {
                        DriveBackupStepOutcome.NeedsReauth(
                            appContext.getString(R.string.drive_error_reconnect_required),
                            DriveBackupErrorCode.ACCOUNT_UNAVAILABLE
                        )
                    }
                }
            }

            val initialToken = token
            val firstResult = driveCall(initialToken)
            if (firstResult !is DriveBackupStepOutcome.NeedsReauth ||
                firstResult.errorCode != DriveBackupErrorCode.AUTH_REQUIRED
            ) {
                return firstResult
            }

            if (!localStore.tryClaimAuthRefresh(operationId, nowMillisProvider())) {
                return firstResult
            }

            tokenGateway.clearToken(appContext, initialToken)
            token = null

            val refreshedToken = when (val refreshed = tokenGateway.authorizeBackground(appContext, email)) {
                is DriveAuthOutcome.TokenAcquired -> {
                    token = refreshed.accessToken
                    refreshed.accessToken
                }
                is DriveAuthOutcome.ResolutionRequired -> {
                    return DriveBackupStepOutcome.NeedsReauth(
                        appContext.getString(R.string.drive_error_reconnect_required),
                        DriveBackupErrorCode.AUTH_REQUIRED
                    )
                }
                is DriveAuthOutcome.Failed -> {
                    return if (refreshed.isTransientNetwork) {
                        DriveBackupStepOutcome.RetryableFailure(
                            appContext.getString(R.string.drive_error_network),
                            DriveBackupErrorCode.NETWORK_ERROR
                        )
                    } else {
                        DriveBackupStepOutcome.NeedsReauth(
                            appContext.getString(R.string.drive_error_reconnect_required),
                            DriveBackupErrorCode.AUTH_REQUIRED
                        )
                    }
                }
            }

            return driveCall(refreshedToken)
        } finally {
            token = null
        }
    }

    private fun mapRestFailure(failure: DriveRestResult<*>): DriveBackupStepOutcome {
        return when (failure) {
            is DriveRestResult.Unauthorized -> DriveBackupStepOutcome.NeedsReauth(
                appContext.getString(R.string.drive_error_reconnect_required),
                DriveBackupErrorCode.AUTH_REQUIRED
            )
            is DriveRestResult.Forbidden -> {
                val reasons = failure.reasons.ifEmpty { listOfNotNull(failure.reason) }
                when {
                    reasons.any { it.equals("storageQuotaExceeded", ignoreCase = true) } ->
                        DriveBackupStepOutcome.Failed(
                            appContext.getString(R.string.drive_error_storage_full),
                            DriveBackupErrorCode.STORAGE_FULL
                        )
                    reasons.any {
                        it.equals("rateLimitExceeded", ignoreCase = true) ||
                            it.equals("userRateLimitExceeded", ignoreCase = true)
                    } -> DriveBackupStepOutcome.RetryableFailure(
                        appContext.getString(R.string.drive_error_server_retry),
                        DriveBackupErrorCode.SERVER_RETRYABLE
                    )
                    reasons.any {
                        it.equals("insufficientPermissions", ignoreCase = true) ||
                            it.equals("insufficientFilePermissions", ignoreCase = true)
                    } -> DriveBackupStepOutcome.NeedsReauth(
                        appContext.getString(R.string.drive_error_reconnect_required),
                        DriveBackupErrorCode.AUTH_REQUIRED
                    )
                    else -> DriveBackupStepOutcome.Failed(
                        appContext.getString(R.string.drive_error_backup_failed),
                        DriveBackupErrorCode.OTHER
                    )
                }
            }
            is DriveRestResult.RetryableServerError -> DriveBackupStepOutcome.RetryableFailure(
                appContext.getString(R.string.drive_error_server_retry),
                DriveBackupErrorCode.SERVER_RETRYABLE
            )
            is DriveRestResult.NetworkFailure -> DriveBackupStepOutcome.RetryableFailure(
                appContext.getString(R.string.drive_error_network),
                DriveBackupErrorCode.NETWORK_ERROR
            )
            is DriveRestResult.NotFound -> DriveBackupStepOutcome.Failed(
                appContext.getString(R.string.drive_error_backup_not_found),
                DriveBackupErrorCode.OTHER
            )
            is DriveRestResult.Conflict -> DriveBackupStepOutcome.RetryableFailure(
                appContext.getString(R.string.drive_error_server_retry),
                DriveBackupErrorCode.SERVER_RETRYABLE
            )
            is DriveRestResult.MalformedResponse,
            is DriveRestResult.OtherHttpError -> DriveBackupStepOutcome.Failed(
                appContext.getString(R.string.drive_error_backup_failed),
                DriveBackupErrorCode.OTHER
            )
            is DriveRestResult.Success -> DriveBackupStepOutcome.Skipped("")
        }
    }

    private suspend fun listBackupsOrEmpty(token: String, folderId: String): List<DriveRemoteBackupItem> {
        return when (val res = restClient.listBackupFiles(token, folderId)) {
            is DriveRestResult.Success -> toRemoteBackupItems(res.value)
            else -> emptyList()
        }
    }

    private fun toRemoteBackupItems(files: List<DriveRemoteFileMetadata>): List<DriveRemoteBackupItem> {
        return files
            .asSequence()
            .filter(DriveBackupRestClient::isVerifiedBackupMetadata)
            .map { file ->
                DriveRemoteBackupItem(
                    id = file.id,
                    fileName = file.name.ifBlank { "keepwise_backup.hvbackup" },
                    createdAtMillis = DriveBackupRestClient.parseCreatedMillis(file.createdTime),
                    sizeBytes = file.size?.toLongOrNull() ?: 0L,
                    sha256Checksum = file.sha256Checksum
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: file.appProperties[DriveBackupRestClient.PROP_SHA256],
                    isFullBackup = file.appProperties[DriveBackupRestClient.PROP_FULL_BACKUP]
                        ?.equals("true", ignoreCase = true) ?: true,
                    isEncryptedLegacy = file.appProperties[DriveBackupRestClient.PROP_FORMAT]
                        ?.equals(DriveBackupRestClient.FORMAT_HVBAK_LEGACY, ignoreCase = true) ?: false
                )
            }
            .sortedByDescending { it.createdAtMillis }
            .toList()
    }

    companion object {
        const val MAX_RETAINED_BACKUPS = 6

        fun checkDeviceNetwork(context: Context, requireUnmetered: Boolean): DriveNetworkCheckResult {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return DriveNetworkCheckResult.ALLOWED
            val active = cm.activeNetwork ?: return DriveNetworkCheckResult.NO_CONNECTION
            val caps = cm.getNetworkCapabilities(active) ?: return DriveNetworkCheckResult.NO_CONNECTION
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                return DriveNetworkCheckResult.NO_CONNECTION
            }
            if (requireUnmetered) {
                val isCellularOnly = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                if (cm.isActiveNetworkMetered || isCellularOnly) {
                    return DriveNetworkCheckResult.REQUIRES_UNMETERED_WIFI
                }
            }
            return DriveNetworkCheckResult.ALLOWED
        }
    }
}
