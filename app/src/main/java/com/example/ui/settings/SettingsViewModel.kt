package com.example.ui.settings

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.data.backup.BackupInspectionResult
import com.example.data.backup.CloudBackupDiagnostics
import com.example.data.backup.CloudBackupSnapshotManager
import com.example.data.backup.FullBackupInspection
import com.example.data.backup.InventoryBackupInspection
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.backup.PassphraseRequiredForBackupException
import com.example.data.backup.PreparedInventoryBackup
import com.example.data.backup.drive.DriveAutoBackupFrequency
import com.example.data.backup.drive.DriveAvailableBackupsLoadState
import com.example.data.backup.drive.DriveBackupLocalState
import com.example.data.backup.drive.DriveBackupOperationProgress
import com.example.data.backup.drive.DriveBackupRepository
import com.example.data.backup.drive.DriveBackupStage
import com.example.data.backup.drive.DriveBackupStepOutcome
import com.example.data.backup.drive.DriveConnectOutcome
import com.example.data.backup.drive.DriveRemoteBackupItem
import com.example.data.crypto.CryptoKeyManager
import com.example.data.prefs.BackupReminderFrequency
import com.example.data.prefs.DriveBackupHistoryEntry
import com.example.data.prefs.KeepwisePreferences
import com.example.data.prefs.KeepwiseSettingsState
import com.example.data.repository.AssetRepository
import com.example.data.repository.InventoryRestorePreview
import com.example.domain.model.KeepwiseFormatters
import com.example.util.AppLanguage
import com.example.util.AppLocaleManager
import com.example.worker.WarrantyCheckWorker
import com.example.worker.WarrantyScanReport
import com.example.worker.backup.BackupReminderScheduler
import com.example.worker.warranty.WarrantyAlertScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class PendingInventoryRestoreState(
    val uri: Uri,
    val displayName: String,
    val inspection: InventoryBackupInspection,
    val preview: InventoryRestorePreview
)

data class PendingDriveRestoreState(
    val backupItem: DriveRemoteBackupItem,
    val inspection: FullBackupInspection
)

data class PendingFullUnprotectedRestoreState(
    val uri: Uri,
    val displayName: String,
    val inspection: FullBackupInspection
)

data class PendingDrivePassphrasePrompt(
    val backupItem: DriveRemoteBackupItem
)

data class SettingsUiState(
    val settings: KeepwiseSettingsState = KeepwiseSettingsState(),
    val assetCount: Int = 0,
    val documentCount: Int = 0,
    val storageDiskBytes: Long = 0L,
    val isHardwareSealed: Boolean = false,
    val isBusy: Boolean = false,
    val busyLabel: String = "",
    val feedbackMessage: String? = null,
    val isFeedbackError: Boolean = false,
    val lastScanReport: WarrantyScanReport? = null,
    val pendingInventoryCreateLaunch: PreparedInventoryBackup? = null,
    val pendingFullImportUri: Uri? = null,
    val pendingFullRestore: PendingFullUnprotectedRestoreState? = null,
    val pendingInventoryRestore: PendingInventoryRestoreState? = null,
    val cloudBackupDiagnostics: CloudBackupDiagnostics? = null,
    val isCloudBackupBusy: Boolean = false,
    val driveState: DriveBackupLocalState? = null,
    val driveBackupProgress: DriveBackupOperationProgress = DriveBackupOperationProgress(),
    val availableBackupsLoadState: DriveAvailableBackupsLoadState = DriveAvailableBackupsLoadState.IDLE,
    val availableBackupsError: String? = null,
    val nextScheduledBackupMillis: Long? = null,
    val pendingDriveConsentIntent: PendingIntent? = null,
    val pendingDriveRestore: PendingDriveRestoreState? = null,
    val pendingDrivePassphrasePrompt: PendingDrivePassphrasePrompt? = null
)

private data class CombinedDriveUiState(
    val localState: DriveBackupLocalState? = null,
    val backupProgress: DriveBackupOperationProgress = DriveBackupOperationProgress(),
    val backupsLoadState: DriveAvailableBackupsLoadState = DriveAvailableBackupsLoadState.IDLE,
    val backupsLoadError: String? = null,
    val nextScheduledBackupMillis: Long? = null
)

private data class SettingsOperationState(
    val diskBytes: Long = 0L,
    val isBusy: Boolean = false,
    val busyLabel: String = "",
    val feedbackMessage: String? = null,
    val isFeedbackError: Boolean = false,
    val lastScanReport: WarrantyScanReport? = null,
    val optimisticDefaultCurrency: String? = null,
    val pendingInventoryCreateLaunch: PreparedInventoryBackup? = null,
    val pendingFullImportUri: Uri? = null,
    val pendingFullRestore: PendingFullUnprotectedRestoreState? = null,
    val pendingInventoryRestore: PendingInventoryRestoreState? = null,
    val cloudBackupDiagnostics: CloudBackupDiagnostics? = null,
    val isCloudBackupBusy: Boolean = false,
    val pendingDriveConsentIntent: PendingIntent? = null,
    val pendingDriveRestore: PendingDriveRestoreState? = null,
    val pendingDrivePassphrasePrompt: PendingDrivePassphrasePrompt? = null
)

class SettingsViewModel(
    private val repository: AssetRepository,
    private val preferences: KeepwisePreferences,
    private val backupManager: KeepwiseBackupManager,
    private val warrantyScheduler: WarrantyAlertScheduler,
    private val cryptoKeyManager: CryptoKeyManager,
    private val currencyWriter: (suspend (String) -> Unit)? = null,
    private val backupReminderScheduler: BackupReminderScheduler? = null,
    private val cloudBackupManager: CloudBackupSnapshotManager? = null,
    private val cloudClockMillis: () -> Long = { System.currentTimeMillis() },
    private val driveBackupRepository: DriveBackupRepository? = null,
    private val appContext: Context? = null
) : ViewModel() {

    private val opState = MutableStateFlow(SettingsOperationState())
    private val currencyWriteMutex = Mutex()

    @Volatile
    private var latestCurrencyRequestSeq: Long = 0L

    @Volatile
    private var activePreparedInventory: PreparedInventoryBackup? = null

    private val driveStateFlow = driveBackupRepository?.driveStateFlow ?: flowOf(null)
    private val backupProgressFlow = driveBackupRepository?.backupProgressFlow
        ?: flowOf(DriveBackupOperationProgress())
    private val backupsLoadStateFlow = driveBackupRepository?.backupsLoadStateFlow
        ?: flowOf(DriveAvailableBackupsLoadState.IDLE)
    private val backupsLoadErrorFlow = driveBackupRepository?.backupsLoadErrorFlow
        ?: flowOf(null)
    private val nextScheduledBackupMillisFlow = driveBackupRepository?.nextScheduledBackupMillisFlow
        ?: flowOf(null)

    private val combinedDriveFlow = combine(
        driveStateFlow,
        backupProgressFlow,
        backupsLoadStateFlow,
        backupsLoadErrorFlow,
        nextScheduledBackupMillisFlow
    ) { localState, progress, loadState, loadError, nextMillis ->
        CombinedDriveUiState(
            localState = localState,
            backupProgress = progress,
            backupsLoadState = loadState,
            backupsLoadError = loadError,
            nextScheduledBackupMillis = nextMillis
        )
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        preferences.settingsFlow,
        repository.observeAllAssets().catch { e ->
            setFeedback(e.message ?: "Unable to access local app storage.", isError = true)
            emit(emptyList())
        },
        opState,
        combinedDriveFlow
    ) { settings, assets, op, drive ->
        val effectiveCurrency = op.optimisticDefaultCurrency ?: settings.defaultCurrency
        val effectiveSettings = if (effectiveCurrency == settings.defaultCurrency) {
            settings
        } else {
            settings.copy(defaultCurrency = effectiveCurrency)
        }
        SettingsUiState(
            settings = effectiveSettings,
            assetCount = assets.size,
            documentCount = assets.sumOf { it.documents.size },
            storageDiskBytes = op.diskBytes,
            isHardwareSealed = cryptoKeyManager.isHardwareKeystoreSealed(),
            isBusy = op.isBusy,
            busyLabel = op.busyLabel,
            feedbackMessage = op.feedbackMessage,
            isFeedbackError = op.isFeedbackError,
            lastScanReport = op.lastScanReport,
            pendingInventoryCreateLaunch = op.pendingInventoryCreateLaunch,
            pendingFullImportUri = op.pendingFullImportUri,
            pendingFullRestore = op.pendingFullRestore,
            pendingInventoryRestore = op.pendingInventoryRestore,
            cloudBackupDiagnostics = op.cloudBackupDiagnostics,
            isCloudBackupBusy = op.isCloudBackupBusy,
            driveState = drive.localState,
            driveBackupProgress = drive.backupProgress,
            availableBackupsLoadState = drive.backupsLoadState,
            availableBackupsError = drive.backupsLoadError,
            nextScheduledBackupMillis = drive.nextScheduledBackupMillis,
            pendingDriveConsentIntent = op.pendingDriveConsentIntent,
            pendingDriveRestore = op.pendingDriveRestore,
            pendingDrivePassphrasePrompt = op.pendingDrivePassphrasePrompt
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState()
    )

    init {
        refreshDiskUsage()
        refreshCloudBackupDiagnostics()
        viewModelScope.launch {
            runCatching { driveBackupRepository?.ensureAutoBackupScheduled() }
        }
    }

    fun refreshDiskUsage() {
        viewModelScope.launch {
            val bytes = repository.getTotalStorageDiskUsageBytes()
            opState.update { it.copy(diskBytes = bytes) }
        }
    }

    fun setAlertsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setWarrantyAlertsEnabled(enabled)
            val settings = preferences.getSnapshot()
            if (enabled) {
                val assets = repository.getAllAssetsSnapshot()
                for (item in assets) {
                    warrantyScheduler.scheduleRemindersForAsset(item, settings)
                }
                setFeedback("Warranty alerts scheduled.", isError = false)
            } else {
                warrantyScheduler.cancelAllWarrantyReminders()
                setFeedback("Warranty alerts paused.", isError = false)
            }
        }
    }

    fun setTheme(theme: String) {
        viewModelScope.launch {
            preferences.setTheme(theme)
            setFeedback(localized(R.string.msg_theme_updated, "Theme updated."), isError = false)
        }
    }

    fun setUseDynamicColor(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setUseDynamicColor(enabled)
            val msg = if (enabled) {
                localized(R.string.msg_dynamic_color_on, "Dynamic device colors enabled.")
            } else {
                localized(R.string.msg_dynamic_color_off, "Keepwise palette enabled.")
            }
            setFeedback(msg, isError = false)
        }
    }

    fun setDateFormat(format: String) {
        viewModelScope.launch {
            preferences.setDateFormat(format)
            setFeedback(
                localized(R.string.msg_date_format_updated, "Date format set to $format.", format),
                isError = false
            )
        }
    }

    fun setDefaultCurrency(currency: String) {
        val requestSeq = synchronized(this) {
            latestCurrencyRequestSeq += 1
            latestCurrencyRequestSeq
        }
        opState.update {
            it.copy(
                optimisticDefaultCurrency = currency,
                feedbackMessage = null,
                isFeedbackError = false
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            currencyWriteMutex.withLock {
                // Skip superseded intermediate requests when the user taps multiple currencies rapidly.
                if (requestSeq != latestCurrencyRequestSeq) return@withLock
                try {
                    val writer = currencyWriter ?: { target -> preferences.setDefaultCurrency(target) }
                    writer(currency)
                    if (requestSeq == latestCurrencyRequestSeq) {
                        opState.update { it.copy(optimisticDefaultCurrency = null) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (requestSeq == latestCurrencyRequestSeq) {
                        val storedCurrency = runCatching { preferences.getSnapshot().defaultCurrency }.getOrNull()
                        val msg = if (!storedCurrency.isNullOrBlank()) {
                            "Couldn't save default currency. Kept $storedCurrency."
                        } else {
                            "Couldn't save default currency."
                        }
                        opState.update {
                            it.copy(
                                optimisticDefaultCurrency = null,
                                feedbackMessage = msg,
                                isFeedbackError = true
                            )
                        }
                    }
                }
            }
        }
    }

    fun setLanguage(language: String) {
        viewModelScope.launch {
            preferences.setLanguage(language)
            val display = AppLanguage.fromStored(language).displayLabel
            setFeedback(
                localized(R.string.feedback_language_updated, "Language set to $language.", display),
                isError = false
            )
        }
    }

    fun setAlertLeadDays(days: Int) {
        viewModelScope.launch {
            preferences.setAlertLeadDays(days)
            setFeedback("Alert window updated to $days days before expiry.", isError = false)
        }
    }

    fun runImmediateWarrantyScan(context: Context) {
        viewModelScope.launch {
            opState.update { it.copy(isBusy = true, busyLabel = "Scanning warranties…") }
            try {
                val settings = preferences.getSnapshot()
                val assets = repository.getAllAssetsSnapshot()
                val report = WarrantyCheckWorker.runWarrantyScan(
                    context = context.applicationContext,
                    assets = assets,
                    leadDays = settings.alertLeadDays,
                    postNotification = settings.alertsEnabled
                )
                preferences.recordWarrantyCheck()
                val msg = if (report.expiringSoon.isEmpty() && report.expiredRecently.isEmpty()) {
                    "All clear — no warranties expiring within ${settings.alertLeadDays} days."
                } else {
                    "Found ${report.expiringSoon.size} expiring soon and ${report.expiredRecently.size} recently expired."
                }
                opState.update {
                    it.copy(
                        isBusy = false,
                        busyLabel = "",
                        lastScanReport = report,
                        feedbackMessage = msg,
                        isFeedbackError = false
                    )
                }
            } catch (e: Exception) {
                opState.update {
                    it.copy(
                        isBusy = false,
                        busyLabel = "",
                        feedbackMessage = e.message ?: "Warranty scan failed.",
                        isFeedbackError = true
                    )
                }
            }
        }
    }

    fun exportPortableBackup(uri: Uri) {
        if (opState.value.isBusy) return
        viewModelScope.launch {
            opState.update {
                it.copy(
                    isBusy = true,
                    busyLabel = localized(R.string.progress_creating_backup, "Saving backup file…")
                )
            }
            try {
                val summary = backupManager.exportPortableToUri(uri)
                preferences.recordBackupExport()
                val sizeLabel = KeepwiseFormatters.formatFileSize(summary.archiveSizeBytes)
                setFeedback(
                    localized(
                        R.string.local_backup_saved_msg,
                        "Saved backup file (${summary.assetCount} items, ${summary.documentCount} files, $sizeLabel).",
                        summary.assetCount,
                        summary.documentCount,
                        sizeLabel
                    ),
                    isError = false
                )
            } catch (e: Exception) {
                setFeedback(
                    e.message ?: localized(R.string.drive_error_backup_failed, "Couldn't save backup."),
                    isError = true
                )
            } finally {
                opState.update { it.copy(isBusy = false, busyLabel = "") }
            }
        }
    }

    fun exportEncryptedBackup(uri: Uri, passphrase: CharArray) {
        viewModelScope.launch {
            opState.update { it.copy(isBusy = true, busyLabel = "Creating backup…") }
            try {
                val summary = backupManager.exportToUri(uri, passphrase)
                preferences.recordBackupExport()
                val sizeLabel = KeepwiseFormatters.formatFileSize(summary.archiveSizeBytes)
                setFeedback(
                    "Exported ${summary.assetCount} items & ${summary.documentCount} docs ($sizeLabel).",
                    isError = false
                )
            } catch (e: Exception) {
                setFeedback(e.message ?: "Couldn't create backup.", isError = true)
            } finally {
                passphrase.fill('\u0000')
                opState.update { it.copy(isBusy = false, busyLabel = "") }
            }
        }
    }

    fun importEncryptedBackup(uri: Uri, passphrase: CharArray, replaceExisting: Boolean) {
        viewModelScope.launch {
            opState.update { it.copy(isBusy = true, busyLabel = "Restoring backup…") }
            try {
                val summary = backupManager.importFromUri(uri, passphrase, replaceExisting)
                refreshDiskUsage()
                refreshCloudBackupDiagnostics()
                setFeedback(
                    "Restored ${summary.restoredAssetCount} items & ${summary.verifiedFileCount} verified files.",
                    isError = false
                )
            } catch (e: Exception) {
                setFeedback(e.message ?: "Couldn't restore backup.", isError = true)
            } finally {
                passphrase.fill('\u0000')
                opState.update { it.copy(isBusy = false, busyLabel = "") }
            }
        }
    }

    fun prepareDriveInventoryBackup() {
        if (opState.value.isBusy) return
        viewModelScope.launch {
            opState.update { it.copy(isBusy = true, busyLabel = "Preparing inventory backup…") }
            try {
                val prepared = backupManager.prepareInventoryBackup()
                activePreparedInventory = prepared
                opState.update {
                    it.copy(
                        isBusy = false,
                        busyLabel = "",
                        pendingInventoryCreateLaunch = prepared
                    )
                }
            } catch (e: Exception) {
                activePreparedInventory = null
                opState.update {
                    it.copy(
                        isBusy = false,
                        busyLabel = "",
                        feedbackMessage = e.message ?: "Couldn't prepare inventory backup.",
                        isFeedbackError = true
                    )
                }
            }
        }
    }

    fun consumeDriveCreateLaunch() {
        opState.update { it.copy(pendingInventoryCreateLaunch = null) }
    }

    fun cancelDriveInventoryBackup() {
        activePreparedInventory = null
        opState.update { it.copy(pendingInventoryCreateLaunch = null) }
    }

    fun writePreparedDriveInventoryBackup(uri: Uri) {
        viewModelScope.launch {
            val existingPrepared = activePreparedInventory
            activePreparedInventory = null
            opState.update {
                it.copy(
                    isBusy = true,
                    busyLabel = "Saving inventory backup…",
                    pendingInventoryCreateLaunch = null
                )
            }
            try {
                val prepared = existingPrepared ?: backupManager.prepareInventoryBackup()
                val result = backupManager.writePreparedInventoryBackup(uri, prepared)
                preferences.recordDriveInventoryExport(
                    DriveBackupHistoryEntry(
                        exportedAtMillis = result.exportedAtMillis,
                        fileName = result.fileName,
                        itemCount = result.itemCount,
                        sizeBytes = result.sizeBytes
                    )
                )
                val sizeLabel = KeepwiseFormatters.formatFileSize(result.sizeBytes)
                setFeedback(
                    "Saved ${result.itemCount} items (${result.fileName}, $sizeLabel).",
                    isError = false
                )
            } catch (e: Exception) {
                setFeedback(
                    "Couldn't save backup: ${e.message ?: "selected storage unavailable."}",
                    isError = true
                )
            } finally {
                opState.update { it.copy(isBusy = false, busyLabel = "") }
            }
        }
    }

    fun inspectBackupUri(uri: Uri) {
        if (opState.value.isBusy) return
        viewModelScope.launch {
            opState.update { it.copy(isBusy = true, busyLabel = "Checking backup file…") }
            var unownedInspection: FullBackupInspection? = null
            try {
                when (val inspected = backupManager.inspectBackupUri(uri)) {
                    is BackupInspectionResult.FullUnprotected -> {
                        val fullInspection = backupManager.inspectFullBackupUri(inspected.uri)
                        unownedInspection = fullInspection
                        coroutineContext.ensureActive()
                        var previousInspection: FullBackupInspection? = null
                        opState.update { state ->
                            previousInspection = state.pendingFullRestore?.inspection
                            state.copy(
                                pendingFullRestore = PendingFullUnprotectedRestoreState(
                                    uri = inspected.uri,
                                    displayName = inspected.displayName,
                                    inspection = fullInspection
                                )
                            )
                        }
                        unownedInspection = null
                        previousInspection?.cleanupStaging()
                    }
                    is BackupInspectionResult.FullEncrypted -> {
                        opState.update { it.copy(pendingFullImportUri = inspected.uri) }
                    }
                    is BackupInspectionResult.InventoryOnly -> {
                        val preview = backupManager.previewInventoryRestore(inspected.inspection.manifest.assets)
                        opState.update {
                            it.copy(
                                pendingInventoryRestore = PendingInventoryRestoreState(
                                    uri = inspected.uri,
                                    displayName = inspected.displayName,
                                    inspection = inspected.inspection,
                                    preview = preview
                                )
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setFeedback(
                    e.message ?: "Selected file is not a valid Keepwise backup.",
                    isError = true
                )
            } finally {
                unownedInspection?.cleanupStaging()
                withContext(NonCancellable) {
                    opState.update { it.copy(isBusy = false, busyLabel = "") }
                }
            }
        }
    }

    fun confirmPortableFileRestore(replaceExisting: Boolean) {
        val pending = opState.value.pendingFullRestore ?: return
        if (opState.value.isBusy) return
        viewModelScope.launch {
            opState.update {
                it.copy(
                    isBusy = true,
                    busyLabel = localized(R.string.progress_restoring_backup, "Restoring backup…"),
                    pendingFullRestore = null
                )
            }
            try {
                val summary = backupManager.applyVerifiedFullBackup(
                    inspected = pending.inspection,
                    replaceExisting = replaceExisting,
                    restoreSettings = true
                )
                refreshDiskUsage()
                refreshCloudBackupDiagnostics()
                setFeedback(
                    localized(
                        R.string.local_restore_complete_msg,
                        "Restore Complete (${summary.restoredAssetCount} items & ${summary.verifiedFileCount} files).",
                        summary.restoredAssetCount,
                        summary.verifiedFileCount
                    ),
                    isError = false
                )
            } catch (e: Exception) {
                setFeedback(
                    e.message ?: localized(R.string.drive_error_backup_corrupted, "Couldn't restore backup."),
                    isError = true
                )
            } finally {
                pending.inspection.cleanupStaging()
                opState.update { it.copy(isBusy = false, busyLabel = "") }
            }
        }
    }

    fun clearPendingFullRestore() {
        val current = opState.value.pendingFullRestore
        opState.update { it.copy(pendingFullRestore = null) }
        current?.inspection?.cleanupStaging()
    }

    fun clearPendingFullImport() {
        opState.update { it.copy(pendingFullImportUri = null) }
    }

    fun clearPendingInventoryRestore() {
        opState.update { it.copy(pendingInventoryRestore = null) }
    }

    fun applyInventoryRestore(replaceExisting: Boolean) {
        val pending = opState.value.pendingInventoryRestore ?: return
        viewModelScope.launch {
            opState.update {
                it.copy(
                    isBusy = true,
                    busyLabel = "Restoring inventory…",
                    pendingInventoryRestore = null
                )
            }
            try {
                val summary = backupManager.applyValidatedInventoryRestore(
                    assets = pending.inspection.manifest.assets,
                    replaceExisting = replaceExisting
                )
                refreshDiskUsage()
                refreshCloudBackupDiagnostics()
                val msg = if (replaceExisting) {
                    "Replaced inventory: ${summary.insertedCount} added, ${summary.updatedCount} updated, " +
                        "${summary.removedItemCount} removed (${summary.preservedAttachmentCount} docs kept, " +
                        "${summary.removedAttachmentCount} removed)."
                } else {
                    "Merged inventory: ${summary.insertedCount} added, ${summary.updatedCount} updated, " +
                        "${summary.retainedCount} kept (${summary.preservedAttachmentCount} docs preserved)."
                }
                setFeedback(msg, isError = false)
            } catch (e: Exception) {
                setFeedback(e.message ?: "Couldn't restore inventory backup.", isError = true)
            } finally {
                opState.update { it.copy(isBusy = false, busyLabel = "") }
            }
        }
    }

    fun setBackupReminderFrequency(frequency: BackupReminderFrequency) {
        viewModelScope.launch {
            preferences.setBackupReminderFrequency(frequency)
            backupReminderScheduler?.updateSchedule(frequency)
            val msg = if (frequency == BackupReminderFrequency.OFF) {
                "Backup reminder turned off."
            } else {
                "${frequency.label} local backup reminder scheduled."
            }
            setFeedback(msg, isError = false)
        }
    }

    fun notifyBackupReminderPermissionRequired() {
        setFeedback("Allow notification permission to enable backup reminders.", isError = false)
    }

    fun clearFeedback() {
        opState.update { it.copy(feedbackMessage = null) }
    }

    fun refreshCloudBackupDiagnostics() {
        val manager = cloudBackupManager ?: return
        viewModelScope.launch {
            runCatching { manager.readDiagnostics(cloudClockMillis) }
                .onSuccess { diag ->
                    opState.update { it.copy(cloudBackupDiagnostics = diag) }
                }
        }
    }

    fun authorizeCloudBackup() {
        val manager = cloudBackupManager ?: return
        if (opState.value.isCloudBackupBusy) return
        viewModelScope.launch {
            opState.update { it.copy(isCloudBackupBusy = true) }
            try {
                val diag = manager.authorizeCloudBackupPublication(repository, cloudClockMillis)
                opState.update { it.copy(isCloudBackupBusy = false, cloudBackupDiagnostics = diag) }
                val message: String
                val isError: Boolean
                when {
                    diag.localState.lastQuotaExceededBytes != null -> {
                        message = "Cloud backup enabled, but your inventory is too large for Android cloud backup."
                        isError = true
                    }
                    diag.localState.lastBackupRequestAccepted == true -> {
                        message = "Cloud backup enabled and backup request sent to Android."
                        isError = false
                    }
                    else -> {
                        message = "Cloud backup enabled. Waiting for Android to accept the backup request."
                        isError = false
                    }
                }
                setFeedback(message, isError = isError)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val refreshed = runCatching { manager.readDiagnostics(cloudClockMillis) }.getOrNull()
                opState.update {
                    it.copy(
                        isCloudBackupBusy = false,
                        cloudBackupDiagnostics = refreshed ?: it.cloudBackupDiagnostics
                    )
                }
                setFeedback(e.message ?: "Couldn't enable cloud backup.", isError = true)
            }
        }
    }

    fun disableCloudBackup() {
        val manager = cloudBackupManager ?: return
        if (opState.value.isCloudBackupBusy) return
        viewModelScope.launch {
            opState.update { it.copy(isCloudBackupBusy = true) }
            try {
                val diag = manager.disableCloudBackupPublication(repository, cloudClockMillis)
                opState.update { it.copy(isCloudBackupBusy = false, cloudBackupDiagnostics = diag) }
                setFeedback(
                    "Cloud backup paused on this device. Your existing cloud backup was not deleted.",
                    isError = false
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val refreshed = runCatching { manager.readDiagnostics(cloudClockMillis) }.getOrNull()
                opState.update {
                    it.copy(
                        isCloudBackupBusy = false,
                        cloudBackupDiagnostics = refreshed ?: it.cloudBackupDiagnostics
                    )
                }
                setFeedback(e.message ?: "Couldn't pause cloud backup.", isError = true)
            }
        }
    }

    fun confirmEmptyCloudBackup() {
        val manager = cloudBackupManager ?: return
        if (opState.value.isCloudBackupBusy) return
        viewModelScope.launch {
            opState.update { it.copy(isCloudBackupBusy = true) }
            try {
                val diag = manager.confirmIntentionallyEmptyCloudSnapshot(repository, cloudClockMillis)
                opState.update { it.copy(isCloudBackupBusy = false, cloudBackupDiagnostics = diag) }
                setFeedback(
                    if (diag.localState.lastBackupRequestAccepted == true) {
                        "Empty list confirmed and backup request sent to Android."
                    } else {
                        "Empty list confirmed for cloud backup and waiting for Android."
                    },
                    isError = false
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val refreshed = runCatching { manager.readDiagnostics(cloudClockMillis) }.getOrNull()
                opState.update {
                    it.copy(
                        isCloudBackupBusy = false,
                        cloudBackupDiagnostics = refreshed ?: it.cloudBackupDiagnostics
                    )
                }
                setFeedback(e.message ?: "Couldn't confirm empty cloud backup.", isError = true)
            }
        }
    }

    fun requestCloudBackup() {
        val manager = cloudBackupManager ?: return
        if (opState.value.isCloudBackupBusy) return
        viewModelScope.launch {
            opState.update { it.copy(isCloudBackupBusy = true) }
            try {
                val diag = manager.requestCloudBackup(repository, cloudClockMillis)
                opState.update { it.copy(isCloudBackupBusy = false, cloudBackupDiagnostics = diag) }
                setFeedback(
                    "Backup request sent to Android. Android controls when backups happen.",
                    isError = false
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val refreshed = runCatching { manager.readDiagnostics(cloudClockMillis) }.getOrNull()
                opState.update {
                    it.copy(
                        isCloudBackupBusy = false,
                        cloudBackupDiagnostics = refreshed ?: it.cloudBackupDiagnostics
                    )
                }
                setFeedback(e.message ?: "Couldn't request cloud backup.", isError = true)
            }
        }
    }

    fun retryPendingCloudBackup() {
        val manager = cloudBackupManager ?: return
        if (opState.value.isCloudBackupBusy) return
        viewModelScope.launch {
            opState.update { it.copy(isCloudBackupBusy = true) }
            try {
                val submitted = manager.retryPendingCloudBackupRequestIfNeeded(repository, cloudClockMillis)
                val diag = manager.readDiagnostics(cloudClockMillis)
                opState.update { it.copy(isCloudBackupBusy = false, cloudBackupDiagnostics = diag) }
                val message = if (submitted) {
                    "Backup request sent to Android."
                } else {
                    "Cloud backup request is still waiting for Android."
                }
                setFeedback(message, isError = diag.localState.lastQuotaExceededBytes != null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val refreshed = runCatching { manager.readDiagnostics(cloudClockMillis) }.getOrNull()
                opState.update {
                    it.copy(
                        isCloudBackupBusy = false,
                        cloudBackupDiagnostics = refreshed ?: it.cloudBackupDiagnostics
                    )
                }
                setFeedback(e.message ?: "Couldn't retry cloud backup request.", isError = true)
            }
        }
    }

    fun connectGoogleDrive(activity: Activity) {
        val repo = driveBackupRepository ?: return
        if (opState.value.isBusy) return
        viewModelScope.launch {
            opState.update {
                it.copy(
                    isBusy = true,
                    busyLabel = localized(R.string.progress_connecting_google, "Connecting Google Account…")
                )
            }
            try {
                handleDriveConnectOutcome(repo.startInteractiveConnect(activity))
            } finally {
                opState.update { it.copy(isBusy = false, busyLabel = "") }
            }
        }
    }

    fun completeGoogleDriveConnect(data: Intent?) {
        val repo = driveBackupRepository ?: return
        viewModelScope.launch {
            opState.update {
                it.copy(
                    isBusy = true,
                    busyLabel = localized(R.string.progress_connecting_google, "Connecting Google Account…"),
                    pendingDriveConsentIntent = null
                )
            }
            try {
                handleDriveConnectOutcome(repo.completeConnectFromIntent(data))
            } finally {
                opState.update { it.copy(isBusy = false, busyLabel = "") }
            }
        }
    }

    fun consumeDriveConsentIntent() {
        opState.update { it.copy(pendingDriveConsentIntent = null) }
    }

    private fun handleDriveConnectOutcome(outcome: DriveConnectOutcome) {
        when (outcome) {
            is DriveConnectOutcome.NeedsConsent -> {
                opState.update { it.copy(pendingDriveConsentIntent = outcome.intentSender) }
            }
            is DriveConnectOutcome.Connected -> {
                setFeedback(
                    localized(
                        R.string.drive_backup_connected_msg,
                        "Connected ${outcome.email} to Google Drive.",
                        outcome.email
                    ),
                    isError = false
                )
            }
            is DriveConnectOutcome.Failed -> {
                setFeedback(outcome.message, isError = true)
            }
        }
    }

    fun disconnectGoogleDrive(activity: Activity) {
        val repo = driveBackupRepository ?: return
        if (opState.value.isBusy) return
        viewModelScope.launch {
            opState.update { it.copy(isBusy = true, busyLabel = "") }
            try {
                val revoked = repo.disconnect(activity)
                setFeedback(
                    if (revoked) {
                        localized(R.string.drive_backup_disconnected_msg, "Disconnected Google Account.")
                    } else {
                        localized(
                            R.string.drive_disconnect_revocation_pending,
                            "Local connection cleared. Remove Keepwise access from your Google Account settings if needed."
                        )
                    },
                    isError = false
                )
            } finally {
                opState.update { it.copy(isBusy = false, busyLabel = "") }
            }
        }
    }

    fun refreshDriveBackups() {
        val repo = driveBackupRepository ?: return
        viewModelScope.launch {
            repo.refreshAvailableBackups()
        }
    }

    fun setAutoBackupEnabled(enabled: Boolean) {
        val repo = driveBackupRepository ?: return
        viewModelScope.launch {
            repo.setAutoBackupEnabled(enabled)
        }
    }

    fun setAutoBackupFrequency(frequency: DriveAutoBackupFrequency) {
        val repo = driveBackupRepository ?: return
        viewModelScope.launch {
            repo.setAutoBackupFrequency(frequency)
        }
    }

    fun setBackupOverMobileData(enabled: Boolean) {
        val repo = driveBackupRepository ?: return
        viewModelScope.launch {
            repo.setBackupOverMobileData(enabled)
        }
    }

    fun backupNowToDrive() {
        val repo = driveBackupRepository ?: return
        viewModelScope.launch {
            val alreadyRunning = repo.backupProgressFlow.value.isRunning
            val started = repo.enqueueManualBackup()
            if (!started && alreadyRunning) {
                setFeedback(
                    localized(R.string.drive_backup_already_running, "Backup is already running in the background."),
                    isError = false
                )
            }
        }
    }

    fun clearDriveBackupOutcome() {
        driveBackupRepository?.clearBackupProgressOutcome()
    }

    fun inspectDriveBackupForRestore(
        backupItem: DriveRemoteBackupItem,
        passphrase: CharArray? = null
    ) {
        val repo = driveBackupRepository ?: run {
            passphrase?.fill('\u0000')
            return
        }
        if (opState.value.isBusy) {
            passphrase?.fill('\u0000')
            return
        }
        viewModelScope.launch {
            opState.update {
                it.copy(
                    isBusy = true,
                    busyLabel = localized(R.string.progress_downloading_backup, "Downloading & verifying backup…")
                )
            }
            var unownedInspection: FullBackupInspection? = null
            try {
                val res = repo.downloadAndInspectBackup(backupItem, passphrase)
                res.onSuccess { inspection ->
                    unownedInspection = inspection
                    coroutineContext.ensureActive()
                    var previousInspection: FullBackupInspection? = null
                    opState.update { state ->
                        previousInspection = state.pendingDriveRestore?.inspection
                        state.copy(
                            pendingDrivePassphrasePrompt = null,
                            pendingDriveRestore = PendingDriveRestoreState(
                                backupItem = backupItem,
                                inspection = inspection
                            )
                        )
                    }
                    unownedInspection = null
                    previousInspection?.cleanupStaging()
                }.onFailure { err ->
                    if (err is PassphraseRequiredForBackupException && passphrase == null) {
                        opState.update {
                            it.copy(
                                pendingDrivePassphrasePrompt = PendingDrivePassphrasePrompt(backupItem)
                            )
                        }
                    } else {
                        setFeedback(
                            err.message ?: localized(R.string.drive_error_backup_corrupted, "Backup verification failed."),
                            isError = true
                        )
                    }
                }
            } finally {
                unownedInspection?.cleanupStaging()
                passphrase?.fill('\u0000')
                withContext(NonCancellable) {
                    opState.update { it.copy(isBusy = false, busyLabel = "") }
                }
            }
        }
    }

    fun clearPendingDrivePassphrasePrompt() {
        opState.update { it.copy(pendingDrivePassphrasePrompt = null) }
    }

    fun confirmDriveRestore(replaceExisting: Boolean = true) {
        val repo = driveBackupRepository ?: return
        val pending = opState.value.pendingDriveRestore ?: return
        if (opState.value.isBusy) return
        viewModelScope.launch {
            opState.update {
                it.copy(
                    isBusy = true,
                    busyLabel = localized(R.string.progress_restoring_backup, "Restoring backup…"),
                    pendingDriveRestore = null
                )
            }
            try {
                val res = repo.applyInspectedDriveRestore(pending.inspection, replaceExisting)
                res.onSuccess { summary ->
                    refreshDiskUsage()
                    setFeedback(
                        localized(
                            R.string.drive_restore_complete_msg,
                            "Restore Complete (${summary.restoredAssetCount} items & ${summary.verifiedFileCount} files).",
                            summary.restoredAssetCount,
                            summary.verifiedFileCount
                        ),
                        isError = false
                    )
                }.onFailure { err ->
                    setFeedback(
                        err.message ?: localized(R.string.drive_error_backup_corrupted, "Could not restore backup."),
                        isError = true
                    )
                }
            } finally {
                pending.inspection.cleanupStaging()
                opState.update { it.copy(isBusy = false, busyLabel = "") }
            }
        }
    }

    fun clearPendingDriveRestore() {
        val current = opState.value.pendingDriveRestore
        opState.update { it.copy(pendingDriveRestore = null) }
        current?.inspection?.cleanupStaging()
    }

    override fun onCleared() {
        opState.value.pendingFullRestore?.inspection?.cleanupStaging()
        opState.value.pendingDriveRestore?.inspection?.cleanupStaging()
        super.onCleared()
    }

    private fun localized(resId: Int, fallback: String, vararg args: Any): String {
        val ctx = appContext?.let { AppLocaleManager.localizedContext(it) } ?: return fallback
        return runCatching { ctx.getString(resId, *args) }.getOrDefault(fallback)
    }

    private fun setFeedback(message: String, isError: Boolean) {
        opState.update {
            it.copy(
                feedbackMessage = message,
                isFeedbackError = isError
            )
        }
    }

    companion object {
        fun factory(
            repository: AssetRepository,
            preferences: KeepwisePreferences,
            backupManager: KeepwiseBackupManager,
            warrantyScheduler: WarrantyAlertScheduler,
            cryptoKeyManager: CryptoKeyManager,
            backupReminderScheduler: BackupReminderScheduler? = null,
            cloudBackupManager: CloudBackupSnapshotManager? = null,
            driveBackupRepository: DriveBackupRepository? = null,
            appContext: Context? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SettingsViewModel(
                    repository = repository,
                    preferences = preferences,
                    backupManager = backupManager,
                    warrantyScheduler = warrantyScheduler,
                    cryptoKeyManager = cryptoKeyManager,
                    backupReminderScheduler = backupReminderScheduler,
                    cloudBackupManager = cloudBackupManager,
                    driveBackupRepository = driveBackupRepository,
                    appContext = appContext
                ) as T
            }
        }
    }
}
