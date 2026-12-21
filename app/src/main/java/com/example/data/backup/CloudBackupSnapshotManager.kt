package com.example.data.backup

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import com.example.data.db.CloudBackupRecoveryMetadataEntity
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

data class CloudBackupDiagnostics(
    val packageId: String,
    val snapshotExists: Boolean,
    val snapshotSizeBytes: Long,
    val snapshotGeneration: Long?,
    val snapshotItemCount: Int?,
    val snapshotExportedAtMillis: Long?,
    val snapshotIntentionallyEmpty: Boolean?,
    val snapshotSha256Prefix: String?,
    val snapshotReadable: Boolean,
    val localState: CloudBackupLocalState,
    val snapshotEpoch: Long? = null,
    val snapshotFileLastModifiedMillis: Long? = null,
    val manifestBackupEnabled: Boolean = false,
    val transportStatusVerifiable: Boolean = false,
    val checkedAtMillis: Long? = null,
    val validationError: String? = null
)

enum class RestoreFaultStage {
    BEFORE_DB_IMPORT,
    AFTER_DB_COMMIT_BEFORE_CHECKPOINT,
    AFTER_DB_IMPORT_BEFORE_PREFS,
    AFTER_PREFS_BEFORE_ALERTS,
    AFTER_ALERTS_BEFORE_COMPLETE
}

enum class BackupRequestFaultStage {
    AFTER_SNAPSHOT_COMMIT_BEFORE_REQUEST,
    AFTER_DATA_CHANGED_BEFORE_CLEAR
}

/**
 * Coordinates serialized, atomic Key-Value Cloud Backup snapshot generation, dynamic quota
 * preflight checks, retryable `BackupManager.dataChanged()` requests, and checkpointed restore.
 */
class CloudBackupSnapshotManager(
    private val context: Context,
    private val preferences: KeepwisePreferences,
    private val localStateStore: CloudBackupLocalStateStore = CloudBackupLocalStateStore(context),
    private val fileMover: (File, File) -> Unit = ::atomicReplaceFile,
    private val restoreStageHook: ((RestoreFaultStage) -> Unit)? = null,
    private val backupRequester: KeyValueBackupRequester = AndroidKeyValueBackupRequester(context),
    private val minRequestIntervalMillis: Long = 2_000L,
    private val backupRequestStageHook: ((BackupRequestFaultStage) -> Unit)? = null
) {
    private val mutex = Mutex()
    private var lastAutoRequestAttemptMillis: Long = Long.MIN_VALUE

    private class SerializationLockElement(val owner: CloudBackupSnapshotManager) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<SerializationLockElement>
    }

    suspend fun <T> runWithSerializationLock(block: suspend () -> T): T {
        return if (coroutineContext[SerializationLockElement]?.owner === this) {
            block()
        } else {
            mutex.withLock {
                withContext(SerializationLockElement(this)) {
                    block()
                }
            }
        }
    }

    @Volatile
    var isStartupReconciliationDone: Boolean = false
        private set

    val snapshotDir: File
        get() = File(context.filesDir, BACKUP_DIR_NAME).apply { if (!exists()) mkdirs() }

    val stagingDir: File
        get() = File(context.filesDir, STAGING_DIR_NAME).apply { if (!exists()) mkdirs() }

    val snapshotFile: File
        get() = File(snapshotDir, SNAPSHOT_FILE_NAME)

    fun markMutationPending(
        markInitialized: Boolean = false,
        isSyntheticDemo: Boolean = false
    ): Long = localStateStore.beginMutation(
        markInitialized = markInitialized,
        isSyntheticDemo = if (isSyntheticDemo) true else null
    )

    suspend fun reconcileOnStartup(
        repository: AssetRepository,
        clockMillis: () -> Long = { System.currentTimeMillis() }
    ): CloudBackupDiagnostics = runWithSerializationLock {
        withContext(Dispatchers.IO) {
            try {
                reconcileStartupLocked(repository, clockMillis)
                localStateStore.recordStartupReconciliationOutcome(null)
                val diag = readDiagnosticsLocked(clockMillis)
                isStartupReconciliationDone = true
                diag
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                isStartupReconciliationDone = false
                localStateStore.recordStartupReconciliationOutcome(
                    t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName
                )
                throw t
            }
        }
    }

    suspend fun syncSnapshotAfterMutation(
        repository: AssetRepository,
        markInitialized: Boolean,
        isSyntheticDemo: Boolean = false,
        mutationAlreadyMarked: Boolean = false,
        clockMillis: () -> Long = { System.currentTimeMillis() }
    ): CloudBackupDiagnostics = runWithSerializationLock {
        withContext(Dispatchers.IO) {
            if (mutationAlreadyMarked) {
                localStateStore.ensureMutationContextFlags(
                    markInitialized = markInitialized,
                    isSyntheticDemo = if (isSyntheticDemo) true else null
                )
            } else {
                localStateStore.beginMutation(
                    markInitialized = markInitialized,
                    isSyntheticDemo = if (isSyntheticDemo) true else null
                )
            }
            crossCheckAndNormalizeStateLocked(repository, clockMillis)
            writeLatestSnapshotLocked(repository, clockMillis)
            readDiagnosticsLocked(clockMillis)
        }
    }

    suspend fun authorizeCloudBackupPublication(
        repository: AssetRepository,
        clockMillis: () -> Long = { System.currentTimeMillis() }
    ): CloudBackupDiagnostics = runWithSerializationLock {
        withContext(Dispatchers.IO) {
            val state = crossCheckAndNormalizeStateLocked(repository, clockMillis)
            val assets = repository.getAllAssetsSnapshot()
            if (state.containsSyntheticDemoData) {
                throw IllegalStateException(
                    "Synthetic demo data cannot be authorized for cloud backup."
                )
            }
            if (assets.isEmpty()) {
                throw IllegalStateException(
                    "Add real inventory items before enabling cloud backup."
                )
            }
            val lineage = state.lineageId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
            localStateStore.updateRecoveryPolicy(
                lifecycleState = RecoveryLifecycleState.ACTIVE_USER_INVENTORY,
                cloudPublicationAuthorized = true,
                containsSyntheticDemoData = false,
                emptyDeleteConfirmed = false,
                lineageId = lineage,
                isInitialized = true
            )
            localStateStore.beginMutation(markInitialized = true)
            persistRoomRecoveryMetadataLocked(
                repository = repository,
                state = localStateStore.read(),
                nowMillis = clockMillis().coerceAtLeast(1L)
            )
            writeLatestSnapshotLocked(repository, clockMillis)
            readDiagnosticsLocked(clockMillis)
        }
    }

    suspend fun confirmIntentionallyEmptyCloudSnapshot(
        repository: AssetRepository,
        clockMillis: () -> Long = { System.currentTimeMillis() }
    ): CloudBackupDiagnostics = runWithSerializationLock {
        withContext(Dispatchers.IO) {
            val state = crossCheckAndNormalizeStateLocked(repository, clockMillis)
            val assets = repository.getAllAssetsSnapshot()
            if (assets.isNotEmpty()) {
                throw IllegalStateException(
                    "Cannot confirm empty cloud backup while ${assets.size} items exist."
                )
            }
            if (!state.cloudPublicationAuthorized || !state.canPublishToCloud) {
                throw IllegalStateException(
                    "Cloud publication is paused; refusing to publish an empty tombstone over an unverified cloud recovery point."
                )
            }
            localStateStore.beginMutation(markInitialized = true)
            writeLatestSnapshotLocked(
                repository = repository,
                clockMillis = clockMillis,
                allowConfirmedEmpty = true
            )
            readDiagnosticsLocked(clockMillis)
        }
    }

    /**
     * Pauses/disables cloud backup publication on this device without deleting any remote
     * Google backup (no `-1` entity deletion header and no `BackupManager.dataChanged()` call).
     *
     * Preserves monotonic generation counters and lineage identity so later re-enablement
     * produces a strictly higher snapshot generation.
     */
    suspend fun disableCloudBackupPublication(
        repository: AssetRepository,
        clockMillis: () -> Long = { System.currentTimeMillis() }
    ): CloudBackupDiagnostics = runWithSerializationLock {
        withContext(Dispatchers.IO) {
            val nowMillis = clockMillis().coerceAtLeast(1L)
            val state = crossCheckAndNormalizeStateLocked(repository, clockMillis)
            val assets = repository.getAllAssetsSnapshot()
            val targetLifecycle = when {
                state.containsSyntheticDemoData -> RecoveryLifecycleState.LOCAL_ONLY_SYNTHETIC
                state.lifecycleState == RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING ->
                    RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING
                state.lifecycleState == RecoveryLifecycleState.UNVERIFIED_LEGACY ->
                    RecoveryLifecycleState.UNVERIFIED_LEGACY
                assets.isEmpty() && !state.isInitialized ->
                    RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED
                else -> RecoveryLifecycleState.LOCAL_ONLY_UNPUBLISHED
            }
            localStateStore.disableCloudPublication(
                lifecycleState = targetLifecycle,
                isInitialized = state.isInitialized || assets.isNotEmpty(),
                detail = "Cloud backup paused on this device. Existing remote cloud backups are not deleted."
            )
            snapshotFile.takeIf { it.exists() }?.delete()
            persistRoomRecoveryMetadataLocked(
                repository = repository,
                state = localStateStore.read(),
                nowMillis = nowMillis
            )
            readDiagnosticsLocked(clockMillis)
        }
    }

    suspend fun requestCloudBackup(
        repository: AssetRepository,
        clockMillis: () -> Long = { System.currentTimeMillis() }
    ): CloudBackupDiagnostics = runWithSerializationLock {
        withContext(Dispatchers.IO) {
            val nowMillis = clockMillis().coerceAtLeast(1L)
            val state = crossCheckAndNormalizeStateLocked(repository, clockMillis)
            if (state.containsSyntheticDemoData) {
                throw IllegalStateException(
                    "Synthetic demo data cannot request a cloud backup."
                )
            }
            if (!state.canPublishToCloud) {
                throw IllegalStateException(
                    "Cloud backup is not authorized for the current inventory state (${state.lifecycleState.name})."
                )
            }
            val file = snapshotFile
            if (!file.exists()) {
                throw IllegalStateException("No valid local snapshot exists yet.")
            }
            val bytes = file.readBytes()
            val effectiveCeiling = KeepwiseKeyValueBackupAgent.computeEffectiveEntityCeilingBytes(
                state.lastKnownTransportQuotaBytes
            )
            if (bytes.size.toLong() > effectiveCeiling) {
                localStateStore.recordKvQuotaExceeded(
                    attemptedBytes = bytes.size.toLong(),
                    quotaBytes = effectiveCeiling,
                    reportedTransportQuotaBytes = state.lastKnownTransportQuotaBytes
                )
                throw IllegalStateException(
                    "Snapshot size (${bytes.size} B) exceeds Key-Value quota ceiling ($effectiveCeiling B)."
                )
            }
            val inspection = CloudBackupSnapshotCodec.decodeAndValidate(bytes)

            val result = backupRequester.requestDataChanged()
            if (result.isSuccess) {
                lastAutoRequestAttemptMillis = nowMillis
                backupRequestStageHook?.invoke(BackupRequestFaultStage.AFTER_DATA_CHANGED_BEFORE_CLEAR)
                localStateStore.recordBackupRequest(
                    requestedAtMillis = nowMillis,
                    accepted = true,
                    detail = "Backup requested from Android (BackupManager.dataChanged). Upload is scheduled by Android and cannot be confirmed from the app.",
                    requestedSnapshotSha256 = inspection.sha256Hex
                )
            } else {
                val err = result.exceptionOrNull()
                val msg = err?.message?.takeIf { it.isNotBlank() } ?: "BackupManager.dataChanged() failed."
                localStateStore.recordBackupRequest(
                    requestedAtMillis = nowMillis,
                    accepted = false,
                    detail = "Backup request could not be submitted: $msg",
                    markRetryPending = true,
                    requestedSnapshotSha256 = inspection.sha256Hex
                )
                throw IllegalStateException("Backup request could not be submitted: $msg", err)
            }
            readDiagnosticsLocked(clockMillis)
        }
    }

    suspend fun retryPendingCloudBackupRequestIfNeeded(
        repository: AssetRepository,
        clockMillis: () -> Long = { System.currentTimeMillis() }
    ): Boolean = runWithSerializationLock {
        withContext(Dispatchers.IO) {
            val nowMillis = clockMillis().coerceAtLeast(1L)
            val state = crossCheckAndNormalizeStateLocked(repository, clockMillis)
            if (!state.pendingBackupRequestRetry ||
                !state.canPublishToCloud ||
                state.containsSyntheticDemoData ||
                !snapshotFile.exists()
            ) {
                return@withContext false
            }
            val bytes = runCatching { snapshotFile.readBytes() }.getOrNull() ?: return@withContext false
            val effectiveCeiling = KeepwiseKeyValueBackupAgent.computeEffectiveEntityCeilingBytes(
                state.lastKnownTransportQuotaBytes
            )
            if (bytes.isEmpty() || bytes.size.toLong() > effectiveCeiling) {
                if (bytes.size.toLong() > effectiveCeiling) {
                    localStateStore.recordKvQuotaExceeded(
                        attemptedBytes = bytes.size.toLong(),
                        quotaBytes = effectiveCeiling,
                        reportedTransportQuotaBytes = state.lastKnownTransportQuotaBytes
                    )
                }
                return@withContext false
            }
            val inspection = runCatching { CloudBackupSnapshotCodec.decodeAndValidate(bytes) }.getOrNull()
                ?: return@withContext false
            requestAutoBackupIfCoalescedLocked(
                nowMillis = nowMillis,
                bypassCooldown = false,
                targetSnapshotSha256 = inspection.sha256Hex
            )
            val updated = localStateStore.read()
            !updated.pendingBackupRequestRetry && updated.lastBackupRequestAccepted == true
        }
    }

    suspend fun readDiagnostics(
        clockMillis: () -> Long = { System.currentTimeMillis() }
    ): CloudBackupDiagnostics = runWithSerializationLock {
        withContext(Dispatchers.IO) {
            readDiagnosticsLocked(clockMillis)
        }
    }

    private fun isAuthorizedLifecycle(state: RecoveryLifecycleState): Boolean =
        state == RecoveryLifecycleState.RESTORED_FROM_CLOUD ||
            state == RecoveryLifecycleState.ACTIVE_USER_INVENTORY ||
            state == RecoveryLifecycleState.INTENTIONALLY_EMPTY_AWAITING_CONFIRMATION ||
            state == RecoveryLifecycleState.INTENTIONALLY_EMPTY_PUBLISHED

    private suspend fun crossCheckAndNormalizeStateLocked(
        repository: AssetRepository,
        clockMillis: () -> Long
    ): CloudBackupLocalState {
        val local = localStateStore.read()
        val meta = runCatching { repository.getRecoveryMetadata() }.getOrNull()
        val assets = repository.getAllAssetsSnapshot()

        if (!local.isInitialized && meta != null) {
            val metaLifecycle = runCatching { RecoveryLifecycleState.valueOf(meta.lifecycleState) }
                .getOrDefault(RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING)
            val safeAuthorized = meta.cloudPublicationAuthorized &&
                !meta.containsSyntheticDemoData &&
                isAuthorizedLifecycle(metaLifecycle)
            val restoredLifecycle = when {
                meta.containsSyntheticDemoData -> RecoveryLifecycleState.LOCAL_ONLY_SYNTHETIC
                !safeAuthorized && isAuthorizedLifecycle(metaLifecycle) ->
                    RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING
                !safeAuthorized &&
                    metaLifecycle == RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED &&
                    assets.isNotEmpty() ->
                    RecoveryLifecycleState.LOCAL_ONLY_UNPUBLISHED
                else -> metaLifecycle
            }
            localStateStore.updateRecoveryPolicy(
                lifecycleState = restoredLifecycle,
                cloudPublicationAuthorized = safeAuthorized,
                containsSyntheticDemoData = meta.containsSyntheticDemoData,
                emptyDeleteConfirmed = meta.emptyDeleteConfirmed && safeAuthorized,
                lineageId = meta.lineageId,
                isInitialized = true
            )
            val restoredSeq = maxOf(meta.lastCommittedGeneration, meta.lastRestoredGeneration)
            if (restoredSeq > 0L) {
                localStateStore.observeExternalGeneration(meta.lastCommittedGeneration, meta.lastCommittedEpoch)
                localStateStore.observeExternalGeneration(meta.lastRestoredGeneration, meta.lastRestoredEpoch)
            }
            return localStateStore.read()
        }

        if (local.isInitialized && meta == null && assets.isEmpty() && local.restorePhase == RestorePhase.NONE) {
            val existingSeq = local.mutationSeq
            localStateStore.updateRecoveryPolicy(
                lifecycleState = RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING,
                cloudPublicationAuthorized = false,
                emptyDeleteConfirmed = false,
                isInitialized = false
            )
            localStateStore.markSnapshotCommitted(
                generation = local.generation,
                syncedSeq = existingSeq,
                initialized = false,
                snapshotSha256 = null,
                generationEpoch = local.generationEpoch,
                lifecycleState = RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING,
                cloudPublicationAuthorized = false
            )
            return localStateStore.read()
        }

        if (meta != null && local.restorePhase == RestorePhase.NONE) {
            val metaLifecycle = runCatching { RecoveryLifecycleState.valueOf(meta.lifecycleState) }.getOrNull()
            val combinedSynthetic = meta.containsSyntheticDemoData || local.containsSyntheticDemoData
            val lineageMismatch = !meta.lineageId.isNullOrBlank() &&
                !local.lineageId.isNullOrBlank() &&
                meta.lineageId != local.lineageId
            val localEffectivelyAuthorized = local.cloudPublicationAuthorized &&
                isAuthorizedLifecycle(local.lifecycleState)
            val metaEffectivelyAuthorized = meta.cloudPublicationAuthorized &&
                (metaLifecycle == null || isAuthorizedLifecycle(metaLifecycle))
            val combinedAuthorized = !combinedSynthetic &&
                !lineageMismatch &&
                metaEffectivelyAuthorized &&
                localEffectivelyAuthorized
            val resolvedLifecycle = when {
                combinedSynthetic -> RecoveryLifecycleState.LOCAL_ONLY_SYNTHETIC
                lineageMismatch -> RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING
                combinedAuthorized -> local.lifecycleState
                metaLifecycle == RecoveryLifecycleState.SNAPSHOT_MISSING_OR_INVALID ||
                    local.lifecycleState == RecoveryLifecycleState.SNAPSHOT_MISSING_OR_INVALID ->
                    RecoveryLifecycleState.SNAPSHOT_MISSING_OR_INVALID
                metaLifecycle == RecoveryLifecycleState.UNVERIFIED_LEGACY ||
                    local.lifecycleState == RecoveryLifecycleState.UNVERIFIED_LEGACY ->
                    RecoveryLifecycleState.UNVERIFIED_LEGACY
                metaLifecycle == RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING ||
                    local.lifecycleState == RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING ->
                    RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING
                local.lifecycleState == RecoveryLifecycleState.LOCAL_ONLY_UNPUBLISHED &&
                    !meta.cloudPublicationAuthorized ->
                    RecoveryLifecycleState.LOCAL_ONLY_UNPUBLISHED
                metaLifecycle == RecoveryLifecycleState.LOCAL_ONLY_UNPUBLISHED &&
                    !local.cloudPublicationAuthorized ->
                    RecoveryLifecycleState.LOCAL_ONLY_UNPUBLISHED
                local.lifecycleState == RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED &&
                    metaLifecycle == RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED &&
                    !local.cloudPublicationAuthorized &&
                    !meta.cloudPublicationAuthorized ->
                    if (assets.isEmpty()) {
                        RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED
                    } else {
                        RecoveryLifecycleState.LOCAL_ONLY_UNPUBLISHED
                    }
                assets.isEmpty() &&
                    local.lifecycleState == RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED &&
                    metaLifecycle == RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED ->
                    RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED
                else -> RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING
            }
            val resolvedEmptyConfirmed = combinedAuthorized &&
                local.emptyDeleteConfirmed &&
                meta.emptyDeleteConfirmed

            if (combinedSynthetic != local.containsSyntheticDemoData ||
                combinedAuthorized != local.cloudPublicationAuthorized ||
                resolvedLifecycle != local.lifecycleState ||
                resolvedEmptyConfirmed != local.emptyDeleteConfirmed
            ) {
                localStateStore.updateRecoveryPolicy(
                    lifecycleState = resolvedLifecycle,
                    cloudPublicationAuthorized = combinedAuthorized,
                    containsSyntheticDemoData = combinedSynthetic,
                    emptyDeleteConfirmed = resolvedEmptyConfirmed
                )
            }
            val normalizedLocal = localStateStore.read()
            if (normalizedLocal.pendingRoomMetadataSync ||
                meta.containsSyntheticDemoData != normalizedLocal.containsSyntheticDemoData ||
                meta.cloudPublicationAuthorized != normalizedLocal.cloudPublicationAuthorized ||
                meta.lifecycleState != normalizedLocal.lifecycleState.name ||
                meta.emptyDeleteConfirmed != normalizedLocal.emptyDeleteConfirmed ||
                meta.lineageId != normalizedLocal.lineageId ||
                meta.lastCommittedGeneration != normalizedLocal.generation ||
                meta.lastCommittedEpoch != normalizedLocal.generationEpoch ||
                meta.lastCommittedSha256 != normalizedLocal.lastImportedSha256
            ) {
                persistRoomRecoveryMetadataLocked(
                    repository = repository,
                    state = normalizedLocal,
                    nowMillis = clockMillis().coerceAtLeast(1L)
                )
            }
        }
        return localStateStore.read()
    }

    private suspend fun persistRoomRecoveryMetadataLocked(
        repository: AssetRepository,
        state: CloudBackupLocalState,
        nowMillis: Long
    ) {
        val existingMeta = runCatching { repository.getRecoveryMetadata() }
            .onFailure { t -> Log.w(TAG, "Failed reading Room recovery metadata", t) }
            .getOrNull()
        val entity = CloudBackupRecoveryMetadataEntity(
            id = CloudBackupRecoveryMetadataEntity.SINGLETON_ID,
            lifecycleState = state.lifecycleState.name,
            cloudPublicationAuthorized = state.cloudPublicationAuthorized,
            containsSyntheticDemoData = state.containsSyntheticDemoData,
            emptyDeleteConfirmed = state.emptyDeleteConfirmed,
            lineageId = state.lineageId,
            lastRestoredGeneration = existingMeta?.lastRestoredGeneration ?: 0L,
            lastRestoredEpoch = existingMeta?.lastRestoredEpoch ?: 0L,
            lastRestoredSha256 = existingMeta?.lastRestoredSha256,
            lastCommittedGeneration = state.generation,
            lastCommittedEpoch = state.generationEpoch,
            lastCommittedSha256 = state.lastImportedSha256,
            updatedAtMillis = nowMillis.coerceAtLeast(1L)
        )
        runCatching { repository.saveRecoveryMetadata(entity) }
            .onSuccess {
                if (localStateStore.read().pendingRoomMetadataSync) {
                    localStateStore.recordRoomMetadataSyncStatus(pending = false)
                }
            }
            .onFailure { t ->
                Log.w(TAG, "Failed persisting Room recovery metadata; marking pending sync", t)
                localStateStore.recordRoomMetadataSyncStatus(pending = true)
            }
    }

    private suspend fun reconcileStartupLocked(
        repository: AssetRepository,
        clockMillis: () -> Long
    ) {
        val initialState = crossCheckAndNormalizeStateLocked(repository, clockMillis)
        val file = snapshotFile
        val nowMillis = clockMillis().coerceAtLeast(1L)

        if (file.exists()) {
            val fileBytes = try {
                file.readBytes()
            } catch (e: Exception) {
                if (initialState.restorePhase != RestorePhase.NONE) {
                    val hasExisting = repository.getAllAssetsSnapshot().isNotEmpty()
                    localStateStore.abortRestoreCheckpoint(
                        initialized = hasExisting || initialState.isInitialized,
                        markDirtyIfInitialized = hasExisting || initialState.isInitialized
                    )
                }
                localStateStore.updateRecoveryPolicy(
                    lifecycleState = RecoveryLifecycleState.SNAPSHOT_MISSING_OR_INVALID,
                    cloudPublicationAuthorized = false
                )
                localStateStore.markRestoreOutcome(
                    status = CloudBackupRestoreStatus.REJECTED_CORRUPT,
                    detail = e.message ?: "Unable to read local cloud backup snapshot."
                )
                persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)
                return
            }

            val inspection = try {
                CloudBackupSnapshotCodec.decodeAndValidate(fileBytes)
            } catch (e: UnsupportedSnapshotVersionException) {
                if (initialState.restorePhase != RestorePhase.NONE) {
                    val hasExisting = repository.getAllAssetsSnapshot().isNotEmpty()
                    localStateStore.abortRestoreCheckpoint(
                        initialized = hasExisting || initialState.isInitialized,
                        markDirtyIfInitialized = hasExisting || initialState.isInitialized
                    )
                }
                localStateStore.updateRecoveryPolicy(
                    lifecycleState = RecoveryLifecycleState.SNAPSHOT_MISSING_OR_INVALID,
                    cloudPublicationAuthorized = false
                )
                localStateStore.markRestoreOutcome(
                    status = CloudBackupRestoreStatus.REJECTED_UNSUPPORTED_VERSION,
                    detail = e.message
                )
                persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)
                return
            } catch (e: Exception) {
                if (initialState.restorePhase != RestorePhase.NONE) {
                    val hasExisting = repository.getAllAssetsSnapshot().isNotEmpty()
                    localStateStore.abortRestoreCheckpoint(
                        initialized = hasExisting || initialState.isInitialized,
                        markDirtyIfInitialized = hasExisting || initialState.isInitialized
                    )
                }
                localStateStore.updateRecoveryPolicy(
                    lifecycleState = RecoveryLifecycleState.SNAPSHOT_MISSING_OR_INVALID,
                    cloudPublicationAuthorized = false
                )
                localStateStore.markRestoreOutcome(
                    status = CloudBackupRestoreStatus.REJECTED_CORRUPT,
                    detail = e.message ?: "Corrupted cloud backup snapshot."
                )
                persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)
                return
            }

            localStateStore.observeExternalGeneration(
                externalGeneration = inspection.generation,
                externalEpoch = inspection.payload.generationEpoch
            )
            var state = localStateStore.read()

            if (state.restorePhase != RestorePhase.NONE) {
                if (state.inProgressRestoreSha256 == inspection.sha256Hex) {
                    executeCheckpointedRestoreLocked(
                        repository = repository,
                        inspection = inspection,
                        startPhase = state.restorePhase,
                        clockMillis = clockMillis
                    )
                    return
                } else {
                    val existingAssets = repository.getAllAssetsSnapshot()
                    if (existingAssets.isNotEmpty()) {
                        localStateStore.abortRestoreCheckpoint(initialized = true, markDirtyIfInitialized = true)
                        localStateStore.updateRecoveryPolicy(
                            lifecycleState = RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING,
                            cloudPublicationAuthorized = false,
                            isInitialized = true
                        )
                        localStateStore.markRestoreOutcome(
                            status = CloudBackupRestoreStatus.SKIPPED_LOCAL_NOT_EMPTY,
                            detail = "Preserved ${existingAssets.size} local items after snapshot changed mid-restore (gen ${inspection.generation}).",
                            markInitialized = true
                        )
                        persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)
                        return
                    }
                    localStateStore.abortRestoreCheckpoint(initialized = false, markDirtyIfInitialized = false)
                    state = localStateStore.read()
                }
            }

            val alreadyImported = state.isInitialized &&
                state.lastImportedSha256 == inspection.sha256Hex &&
                state.lastImportedGeneration == inspection.generation &&
                state.lastImportedEpoch == inspection.payload.generationEpoch

            if (alreadyImported) {
                if (state.snapshotDirty) {
                    writeLatestSnapshotLocked(repository, clockMillis)
                } else if (state.pendingBackupRequestRetry &&
                    state.canPublishToCloud &&
                    !state.containsSyntheticDemoData
                ) {
                    val effectiveCeiling = KeepwiseKeyValueBackupAgent.computeEffectiveEntityCeilingBytes(
                        state.lastKnownTransportQuotaBytes
                    )
                    if (fileBytes.size.toLong() <= effectiveCeiling) {
                        requestAutoBackupIfCoalescedLocked(
                            nowMillis = nowMillis,
                            bypassCooldown = false,
                            targetSnapshotSha256 = inspection.sha256Hex
                        )
                    } else {
                        localStateStore.recordKvQuotaExceeded(
                            attemptedBytes = fileBytes.size.toLong(),
                            quotaBytes = effectiveCeiling,
                            reportedTransportQuotaBytes = state.lastKnownTransportQuotaBytes
                        )
                    }
                }
                return
            }

            val existingAssets = repository.getAllAssetsSnapshot()
            val meta = runCatching { repository.getRecoveryMetadata() }.getOrNull()

            if (!state.isInitialized && existingAssets.isEmpty() && meta == null) {
                localStateStore.beginRestoreCheckpoint(
                    sha256Hex = inspection.sha256Hex,
                    generation = inspection.generation,
                    generationEpoch = inspection.payload.generationEpoch
                )
                executeCheckpointedRestoreLocked(
                    repository = repository,
                    inspection = inspection,
                    startPhase = RestorePhase.DB_IMPORTING,
                    clockMillis = clockMillis
                )
                return
            }

            if (!state.isInitialized && existingAssets.isNotEmpty()) {
                localStateStore.beginMutation(markInitialized = true)
                localStateStore.updateRecoveryPolicy(
                    lifecycleState = if (state.containsSyntheticDemoData) {
                        RecoveryLifecycleState.LOCAL_ONLY_SYNTHETIC
                    } else {
                        RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING
                    },
                    cloudPublicationAuthorized = false,
                    isInitialized = true
                )
                localStateStore.markRestoreOutcome(
                    status = CloudBackupRestoreStatus.SKIPPED_LOCAL_NOT_EMPTY,
                    detail = "Preserved ${existingAssets.size} existing local items; skipped foreign snapshot gen ${inspection.generation}.",
                    markInitialized = true
                )
                localStateStore.markSnapshotCommitted(
                    generation = state.generation,
                    syncedSeq = localStateStore.read().mutationSeq,
                    initialized = true,
                    snapshotSha256 = null,
                    generationEpoch = state.generationEpoch
                )
                persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)
                return
            }

            if (state.snapshotDirty ||
                state.lastImportedSha256 != inspection.sha256Hex ||
                state.lastImportedGeneration != inspection.generation ||
                state.lastImportedEpoch != inspection.payload.generationEpoch
            ) {
                if (state.canPublishToCloud) {
                    if (!state.snapshotDirty) {
                        localStateStore.beginMutation(markInitialized = true)
                    }
                    writeLatestSnapshotLocked(repository, clockMillis)
                } else {
                    localStateStore.markSnapshotCommitted(
                        generation = state.generation,
                        syncedSeq = state.mutationSeq,
                        initialized = state.isInitialized,
                        snapshotSha256 = null,
                        generationEpoch = state.generationEpoch
                    )
                    persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)
                }
            }
            return
        }

        val existingAssets = repository.getAllAssetsSnapshot()
        if (initialState.restorePhase != RestorePhase.NONE) {
            localStateStore.abortRestoreCheckpoint(
                initialized = existingAssets.isNotEmpty() || initialState.isInitialized,
                markDirtyIfInitialized = existingAssets.isNotEmpty() || initialState.isInitialized
            )
        }

        val state = localStateStore.read()
        when {
            !state.isInitialized && existingAssets.isEmpty() -> {
                val targetLifecycle = if (state.lifecycleState == RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING) {
                    RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING
                } else {
                    RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED
                }
                localStateStore.updateRecoveryPolicy(
                    lifecycleState = targetLifecycle,
                    cloudPublicationAuthorized = false,
                    containsSyntheticDemoData = false,
                    emptyDeleteConfirmed = false,
                    isInitialized = false
                )
                if (state.snapshotDirty) {
                    localStateStore.markSnapshotCommitted(
                        generation = state.generation,
                        syncedSeq = state.mutationSeq,
                        initialized = false,
                        snapshotSha256 = null,
                        generationEpoch = state.generationEpoch,
                        lifecycleState = targetLifecycle,
                        cloudPublicationAuthorized = false
                    )
                }
            }
            state.snapshotDirty && state.canPublishToCloud &&
                (existingAssets.isNotEmpty() || state.emptyDeleteConfirmed) -> {
                writeLatestSnapshotLocked(repository, clockMillis)
            }
            state.isInitialized && state.cloudPublicationAuthorized && !state.snapshotDirty -> {
                localStateStore.updateRecoveryPolicy(
                    lifecycleState = RecoveryLifecycleState.SNAPSHOT_MISSING_OR_INVALID,
                    cloudPublicationAuthorized = false
                )
                persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)
            }
            else -> {
                writeLatestSnapshotLocked(repository, clockMillis)
            }
        }
    }

    private suspend fun executeCheckpointedRestoreLocked(
        repository: AssetRepository,
        inspection: CloudBackupInspection,
        startPhase: RestorePhase,
        clockMillis: () -> Long
    ) {
        val nowMillis = clockMillis().coerceAtLeast(1L)
        val restoredLineage = inspection.payload.lineageId.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        val restoredVerified = inspection.provenance == SnapshotProvenance.VERIFIED_USER
        val restoredEmpty = inspection.payload.assets.isEmpty() && inspection.payload.intentionallyEmpty
        val restoredLifecycle = when {
            restoredVerified && restoredEmpty -> RecoveryLifecycleState.INTENTIONALLY_EMPTY_PUBLISHED
            restoredVerified -> RecoveryLifecycleState.RESTORED_FROM_CLOUD
            else -> RecoveryLifecycleState.UNVERIFIED_LEGACY
        }
        val restoredAuthorized = restoredVerified
        val restoredEmptyConfirmed = restoredEmpty
        val roomMetadataOnRestore = CloudBackupRecoveryMetadataEntity(
            id = CloudBackupRecoveryMetadataEntity.SINGLETON_ID,
            lifecycleState = restoredLifecycle.name,
            cloudPublicationAuthorized = restoredAuthorized,
            containsSyntheticDemoData = false,
            emptyDeleteConfirmed = restoredEmptyConfirmed,
            lineageId = restoredLineage,
            lastRestoredGeneration = inspection.generation,
            lastRestoredEpoch = inspection.payload.generationEpoch,
            lastRestoredSha256 = inspection.sha256Hex,
            lastCommittedGeneration = inspection.generation,
            lastCommittedEpoch = inspection.payload.generationEpoch,
            lastCommittedSha256 = inspection.sha256Hex,
            updatedAtMillis = nowMillis
        )

        var currentPhase = startPhase
        if (currentPhase == RestorePhase.DB_IMPORTING) {
            restoreStageHook?.invoke(RestoreFaultStage.BEFORE_DB_IMPORT)
            repository.restoreFromCloudBackup(
                assets = inspection.payload.assets,
                recoveryMetadata = roomMetadataOnRestore
            )
            restoreStageHook?.invoke(RestoreFaultStage.AFTER_DB_COMMIT_BEFORE_CHECKPOINT)
            localStateStore.advanceRestoreCheckpoint(RestorePhase.PREFS_APPLYING)
            restoreStageHook?.invoke(RestoreFaultStage.AFTER_DB_IMPORT_BEFORE_PREFS)
            currentPhase = RestorePhase.PREFS_APPLYING
        }
        if (currentPhase == RestorePhase.PREFS_APPLYING) {
            preferences.applyPortableSettings(inspection.payload.portableSettings)
            localStateStore.advanceRestoreCheckpoint(RestorePhase.ALERTS_SCHEDULING)
            restoreStageHook?.invoke(RestoreFaultStage.AFTER_PREFS_BEFORE_ALERTS)
            currentPhase = RestorePhase.ALERTS_SCHEDULING
        }
        if (currentPhase == RestorePhase.ALERTS_SCHEDULING) {
            repository.rescheduleAllAlerts(preferences.getSnapshot())
            restoreStageHook?.invoke(RestoreFaultStage.AFTER_ALERTS_BEFORE_COMPLETE)
        }
        localStateStore.completeRestoreCheckpoint(
            sha256Hex = inspection.sha256Hex,
            generation = inspection.generation,
            detail = "Restored ${inspection.payload.itemCount} items (gen ${inspection.generation}).",
            generationEpoch = inspection.payload.generationEpoch,
            lineageId = restoredLineage,
            restoredLifecycleState = restoredLifecycle,
            emptyDeleteConfirmed = restoredEmptyConfirmed,
            cloudPublicationAuthorized = restoredAuthorized
        )
    }

    private suspend fun writeLatestSnapshotLocked(
        repository: AssetRepository,
        clockMillis: () -> Long,
        allowConfirmedEmpty: Boolean = false
    ) {
        val state = localStateStore.read()
        val targetSeq = state.mutationSeq
        val assets = repository.getAllAssetsSnapshot()
        val nowMillis = clockMillis().coerceAtLeast(1L)

        if (!state.isInitialized && assets.isEmpty()) {
            localStateStore.markSnapshotCommitted(
                generation = state.generation,
                syncedSeq = targetSeq,
                initialized = false,
                snapshotSha256 = null,
                generationEpoch = state.generationEpoch,
                lifecycleState = RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED,
                cloudPublicationAuthorized = false,
                containsSyntheticDemoData = false,
                emptyDeleteConfirmed = false
            )
            return
        }

        if (state.containsSyntheticDemoData) {
            if (assets.isEmpty()) {
                val clearedState = if (state.cloudPublicationAuthorized) {
                    RecoveryLifecycleState.INTENTIONALLY_EMPTY_AWAITING_CONFIRMATION
                } else {
                    RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED
                }
                localStateStore.markSnapshotCommitted(
                    generation = state.generation,
                    syncedSeq = targetSeq,
                    initialized = state.cloudPublicationAuthorized,
                    snapshotSha256 = null,
                    generationEpoch = state.generationEpoch,
                    lifecycleState = clearedState,
                    containsSyntheticDemoData = false,
                    emptyDeleteConfirmed = false
                )
                persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)
            } else {
                localStateStore.markSnapshotCommitted(
                    generation = state.generation,
                    syncedSeq = targetSeq,
                    initialized = true,
                    snapshotSha256 = null,
                    generationEpoch = state.generationEpoch,
                    lifecycleState = RecoveryLifecycleState.LOCAL_ONLY_SYNTHETIC,
                    cloudPublicationAuthorized = false,
                    containsSyntheticDemoData = true,
                    emptyDeleteConfirmed = false
                )
                persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)
            }
            return
        }

        if (assets.isEmpty() && !state.cloudPublicationAuthorized) {
            localStateStore.markSnapshotCommitted(
                generation = state.generation,
                syncedSeq = targetSeq,
                initialized = false,
                snapshotSha256 = null,
                generationEpoch = state.generationEpoch,
                lifecycleState = RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED,
                cloudPublicationAuthorized = false,
                containsSyntheticDemoData = false,
                emptyDeleteConfirmed = false
            )
            persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)
            return
        }

        if (!state.canPublishToCloud) {
            val holdLifecycle = when (state.lifecycleState) {
                RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING ->
                    RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING
                RecoveryLifecycleState.SNAPSHOT_MISSING_OR_INVALID ->
                    RecoveryLifecycleState.SNAPSHOT_MISSING_OR_INVALID
                RecoveryLifecycleState.UNVERIFIED_LEGACY ->
                    RecoveryLifecycleState.UNVERIFIED_LEGACY
                else -> RecoveryLifecycleState.LOCAL_ONLY_UNPUBLISHED
            }
            localStateStore.markSnapshotCommitted(
                generation = state.generation,
                syncedSeq = targetSeq,
                initialized = state.isInitialized,
                snapshotSha256 = null,
                generationEpoch = state.generationEpoch,
                lifecycleState = holdLifecycle,
                cloudPublicationAuthorized = false,
                emptyDeleteConfirmed = false
            )
            persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)
            return
        }

        val emptyConfirmed = state.emptyDeleteConfirmed || allowConfirmedEmpty
        if (assets.isEmpty() && !emptyConfirmed) {
            localStateStore.markSnapshotCommitted(
                generation = state.generation,
                syncedSeq = targetSeq,
                initialized = true,
                snapshotSha256 = null,
                generationEpoch = state.generationEpoch,
                lifecycleState = RecoveryLifecycleState.INTENTIONALLY_EMPTY_AWAITING_CONFIRMATION,
                cloudPublicationAuthorized = true,
                containsSyntheticDemoData = false,
                emptyDeleteConfirmed = false
            )
            persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)
            return
        }

        val existingValidated = snapshotFile.takeIf { it.exists() }
            ?.let { file -> runCatching { CloudBackupSnapshotCodec.decodeAndValidate(file.readBytes()) }.getOrNull() }
        val existingAdoptableFloor = existingValidated?.takeIf {
            it.payload.generationEpoch == state.generationEpoch &&
                state.generationEpoch == 0L &&
                it.generation <= CloudBackupSnapshotCodec.MAX_ADOPTED_FOREIGN_GENERATION
        }?.generation ?: 0L
        val lastImportedAdoptableFloor = if (
            state.lastImportedEpoch == state.generationEpoch &&
            state.generationEpoch == 0L &&
            state.lastImportedGeneration <= CloudBackupSnapshotCodec.MAX_ADOPTED_FOREIGN_GENERATION
        ) {
            state.lastImportedGeneration
        } else {
            0L
        }

        val currentFloor = maxOf(
            state.generation,
            state.maxObservedGeneration,
            lastImportedAdoptableFloor,
            existingAdoptableFloor
        )
        val nextCursor = CloudBackupSnapshotCodec.nextLocalGeneration(
            currentEpoch = state.generationEpoch,
            currentFloorGeneration = currentFloor
        )

        val portableSettings = PortableSettingsSnapshot.fromSettingsState(preferences.getSnapshot())
        val intentionallyEmpty = assets.isEmpty() && state.isInitialized && emptyConfirmed
        val targetOrigin = if (intentionallyEmpty) {
            CloudBackupSnapshotCodec.DATASET_ORIGIN_INTENTIONALLY_EMPTY
        } else {
            CloudBackupSnapshotCodec.DATASET_ORIGIN_USER
        }
        val effectiveLineage = state.lineageId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

        val encodedBytes = CloudBackupSnapshotCodec.encode(
            assets = assets,
            portableSettings = portableSettings,
            generation = nextCursor.generation,
            intentionallyEmpty = intentionallyEmpty,
            exportedAtMillis = nowMillis,
            generationEpoch = nextCursor.epoch,
            datasetOrigin = targetOrigin,
            lineageId = effectiveLineage,
            emptyDeleteConfirmed = intentionallyEmpty
        )

        val verified = CloudBackupSnapshotCodec.decodeAndValidate(encodedBytes)

        val tempFile = File(stagingDir, ".tmp_${UUID.randomUUID()}.kwab")
        try {
            FileOutputStream(tempFile).use { fos ->
                fos.write(encodedBytes)
                fos.flush()
                fos.fd.sync()
            }
            val target = snapshotFile
            target.parentFile?.mkdirs()
            fileMover(tempFile, target)

            val committedLifecycle = if (intentionallyEmpty) {
                RecoveryLifecycleState.INTENTIONALLY_EMPTY_PUBLISHED
            } else {
                RecoveryLifecycleState.ACTIVE_USER_INVENTORY
            }
            val effectiveCeiling = KeepwiseKeyValueBackupAgent.computeEffectiveEntityCeilingBytes(
                localStateStore.read().lastKnownTransportQuotaBytes
            )
            val withinQuota = encodedBytes.size.toLong() <= effectiveCeiling
            localStateStore.markSnapshotCommitted(
                generation = nextCursor.generation,
                syncedSeq = targetSeq,
                initialized = true,
                snapshotSha256 = verified.sha256Hex,
                generationEpoch = nextCursor.epoch,
                lifecycleState = committedLifecycle,
                cloudPublicationAuthorized = true,
                containsSyntheticDemoData = false,
                emptyDeleteConfirmed = intentionallyEmpty,
                lineageId = effectiveLineage,
                markRequestIntentPending = withinQuota
            )
            persistRoomRecoveryMetadataLocked(repository, localStateStore.read(), nowMillis)

            if (!withinQuota) {
                localStateStore.recordKvQuotaExceeded(
                    attemptedBytes = encodedBytes.size.toLong(),
                    quotaBytes = effectiveCeiling,
                    reportedTransportQuotaBytes = localStateStore.read().lastKnownTransportQuotaBytes
                )
            } else {
                backupRequestStageHook?.invoke(BackupRequestFaultStage.AFTER_SNAPSHOT_COMMIT_BEFORE_REQUEST)
                requestAutoBackupIfCoalescedLocked(
                    nowMillis = nowMillis,
                    bypassCooldown = false,
                    targetSnapshotSha256 = verified.sha256Hex
                )
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    private fun requestAutoBackupIfCoalescedLocked(
        nowMillis: Long,
        bypassCooldown: Boolean,
        targetSnapshotSha256: String? = null
    ) {
        val state = localStateStore.read()
        if (!state.canPublishToCloud || state.containsSyntheticDemoData) return
        val effectiveSha = targetSnapshotSha256 ?: state.pendingBackupRequestSha256 ?: state.lastImportedSha256
        if (!bypassCooldown &&
            lastAutoRequestAttemptMillis != Long.MIN_VALUE &&
            nowMillis - lastAutoRequestAttemptMillis < minRequestIntervalMillis
        ) {
            // Preserve durable pending request intent across coalescing cooldown deferral.
            localStateStore.markBackupRequestDeferred(
                snapshotSha256 = effectiveSha,
                detail = "Backup request deferred by coalescing cooldown; retry remains armed until Android dataChanged succeeds."
            )
            return
        }
        lastAutoRequestAttemptMillis = nowMillis
        val result = backupRequester.requestDataChanged()
        if (result.isSuccess) {
            backupRequestStageHook?.invoke(BackupRequestFaultStage.AFTER_DATA_CHANGED_BEFORE_CLEAR)
            localStateStore.recordBackupRequest(
                requestedAtMillis = nowMillis,
                accepted = true,
                detail = "Backup requested from Android (BackupManager.dataChanged). Upload is scheduled by Android and cannot be confirmed from the app.",
                requestedSnapshotSha256 = effectiveSha
            )
        } else {
            val msg = result.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                ?: "BackupManager.dataChanged() failed."
            localStateStore.recordBackupRequest(
                requestedAtMillis = nowMillis,
                accepted = false,
                detail = "Backup request could not be submitted: $msg",
                markRetryPending = true,
                requestedSnapshotSha256 = effectiveSha
            )
        }
    }

    private fun readDiagnosticsLocked(
        clockMillis: () -> Long = { System.currentTimeMillis() }
    ): CloudBackupDiagnostics {
        val checkedAt = clockMillis()
        val state = localStateStore.read()
        val manifestAllowBackup = (context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP) != 0
        val file = snapshotFile
        if (!file.exists()) {
            return CloudBackupDiagnostics(
                packageId = context.packageName,
                snapshotExists = false,
                snapshotSizeBytes = 0L,
                snapshotGeneration = null,
                snapshotItemCount = null,
                snapshotExportedAtMillis = null,
                snapshotIntentionallyEmpty = null,
                snapshotSha256Prefix = null,
                snapshotReadable = false,
                localState = state,
                snapshotEpoch = null,
                snapshotFileLastModifiedMillis = null,
                manifestBackupEnabled = manifestAllowBackup,
                transportStatusVerifiable = false,
                checkedAtMillis = checkedAt,
                validationError = null
            )
        }
        val sizeBytes = file.length()
        val lastModified = file.lastModified().takeIf { it > 0L }
        val bytesResult = runCatching { file.readBytes() }
        if (bytesResult.isFailure) {
            val readErr = bytesResult.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                ?: "Unable to read local snapshot file."
            return CloudBackupDiagnostics(
                packageId = context.packageName,
                snapshotExists = true,
                snapshotSizeBytes = sizeBytes,
                snapshotGeneration = null,
                snapshotItemCount = null,
                snapshotExportedAtMillis = null,
                snapshotIntentionallyEmpty = null,
                snapshotSha256Prefix = null,
                snapshotReadable = false,
                localState = state,
                snapshotEpoch = null,
                snapshotFileLastModifiedMillis = lastModified,
                manifestBackupEnabled = manifestAllowBackup,
                transportStatusVerifiable = false,
                checkedAtMillis = checkedAt,
                validationError = readErr
            )
        }
        val decodedResult = runCatching { CloudBackupSnapshotCodec.decodeAndValidate(bytesResult.getOrThrow()) }
        val inspected = decodedResult.getOrNull()
        val validationError = decodedResult.exceptionOrNull()?.let { ex ->
            ex.message?.takeIf { it.isNotBlank() } ?: "Local snapshot failed integrity validation."
        }
        return CloudBackupDiagnostics(
            packageId = context.packageName,
            snapshotExists = true,
            snapshotSizeBytes = sizeBytes,
            snapshotGeneration = inspected?.generation,
            snapshotItemCount = inspected?.payload?.itemCount,
            snapshotExportedAtMillis = inspected?.exportedAtMillis,
            snapshotIntentionallyEmpty = inspected?.payload?.intentionallyEmpty,
            snapshotSha256Prefix = inspected?.sha256Hex?.take(12),
            snapshotReadable = inspected != null,
            localState = state,
            snapshotEpoch = inspected?.payload?.generationEpoch,
            snapshotFileLastModifiedMillis = lastModified,
            manifestBackupEnabled = manifestAllowBackup,
            transportStatusVerifiable = false,
            checkedAtMillis = checkedAt,
            validationError = validationError
        )
    }

    companion object {
        private const val TAG = "CloudBackupSnapshotMgr"
        const val BACKUP_DIR_NAME = "cloud_backup"
        const val STAGING_DIR_NAME = "cloud_backup_staging"
        const val SNAPSHOT_FILE_NAME = "inventory_snapshot.kwab"

        fun atomicReplaceFile(tempFile: File, targetFile: File) {
            val tempParent = tempFile.parentFile?.toPath()
                ?: throw IOException("Staging directory missing for ${tempFile.name}")
            val targetParent = targetFile.parentFile?.toPath()
                ?: throw IOException("Target directory missing for ${targetFile.name}")
            val sameFileStore = try {
                if (tempParent.toString().length < 240 && targetParent.toString().length < 240) {
                    Files.getFileStore(tempParent) == Files.getFileStore(targetParent)
                } else {
                    true
                }
            } catch (_: UnsupportedOperationException) {
                true
            } catch (_: SecurityException) {
                true
            } catch (_: java.nio.file.AccessDeniedException) {
                true
            }
            if (!sameFileStore) {
                throw IOException(
                    "Staging and snapshot directories are not on the same filesystem; " +
                        "refusing non-atomic replacement."
                )
            }
            try {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (e: Exception) {
                throw IOException(
                    "Atomic snapshot replacement failed; previous snapshot preserved.",
                    e
                )
            }
        }
    }
}
