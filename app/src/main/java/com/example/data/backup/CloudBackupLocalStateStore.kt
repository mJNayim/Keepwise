package com.example.data.backup

import android.content.Context

enum class CloudBackupRestoreStatus {
    NONE,
    RESTORED_FROM_CLOUD_SNAPSHOT,
    ALREADY_IMPORTED_SKIPPED,
    SKIPPED_LOCAL_NOT_EMPTY,
    REJECTED_CORRUPT,
    REJECTED_UNSUPPORTED_VERSION
}

enum class RestorePhase {
    NONE,
    DB_IMPORTING,
    PREFS_APPLYING,
    ALERTS_SCHEDULING
}

enum class RecoveryLifecycleState {
    FRESH_EMPTY_UNPUBLISHED,
    UNRESOLVED_RESTORE_PENDING,
    RESTORED_FROM_CLOUD,
    UNVERIFIED_LEGACY,
    ACTIVE_USER_INVENTORY,
    LOCAL_ONLY_UNPUBLISHED,
    LOCAL_ONLY_SYNTHETIC,
    INTENTIONALLY_EMPTY_AWAITING_CONFIRMATION,
    INTENTIONALLY_EMPTY_PUBLISHED,
    SNAPSHOT_MISSING_OR_INVALID
}

data class CloudBackupLocalState(
    val isInitialized: Boolean = false,
    val generation: Long = 0L,
    val generationEpoch: Long = 0L,
    val maxObservedGeneration: Long = 0L,
    val mutationSeq: Long = 0L,
    val syncedSeq: Long = 0L,
    val restorePhase: RestorePhase = RestorePhase.NONE,
    val inProgressRestoreSha256: String? = null,
    val inProgressRestoreGeneration: Long = 0L,
    val inProgressRestoreEpoch: Long = 0L,
    val lastImportedSha256: String? = null,
    val lastImportedGeneration: Long = 0L,
    val lastImportedEpoch: Long = 0L,
    val lastRestoreStatus: CloudBackupRestoreStatus = CloudBackupRestoreStatus.NONE,
    val lastRestoreDetail: String? = null,
    val lifecycleState: RecoveryLifecycleState = RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED,
    val cloudPublicationAuthorized: Boolean = false,
    val containsSyntheticDemoData: Boolean = false,
    val emptyDeleteConfirmed: Boolean = false,
    val lineageId: String? = null,
    val lastBackupRequestMillis: Long? = null,
    val lastBackupRequestAccepted: Boolean? = null,
    val lastBackupRequestDetail: String? = null,
    val pendingBackupRequestRetry: Boolean = false,
    val pendingBackupRequestSha256: String? = null,
    val lastAgentBackupInvokedMillis: Long? = null,
    val lastKnownTransportQuotaBytes: Long? = null,
    val lastQuotaExceededBytes: Long? = null,
    val lastStartupReconciliationError: String? = null,
    val pendingRoomMetadataSync: Boolean = false,
    val lastBackupTransportFlags: Int? = null,
    val lastTransportPolicyAllowed: Boolean? = null,
    val lastTransportPolicyDetail: String? = null
) {
    val snapshotDirty: Boolean
        get() = mutationSeq > syncedSeq

    val canPublishToCloud: Boolean
        get() = cloudPublicationAuthorized &&
            !containsSyntheticDemoData &&
            lifecycleState != RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING &&
            lifecycleState != RecoveryLifecycleState.LOCAL_ONLY_UNPUBLISHED &&
            lifecycleState != RecoveryLifecycleState.LOCAL_ONLY_SYNTHETIC &&
            lifecycleState != RecoveryLifecycleState.UNVERIFIED_LEGACY &&
            lifecycleState != RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED
}

/**
 * Device-local tracking state for Key-Value Cloud Backup.
 *
 * Stored in `SharedPreferences` (excluded by `backup_rules.xml` and `data_extraction_rules.xml`),
 * ensuring device-local state stays isolated from cloud transfers and absent on fresh installs.
 */
class CloudBackupLocalStateStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun read(): CloudBackupLocalState {
        val statusName = prefs.getString(KEY_LAST_RESTORE_STATUS, CloudBackupRestoreStatus.NONE.name)
        val status = runCatching { CloudBackupRestoreStatus.valueOf(statusName ?: "") }
            .getOrDefault(CloudBackupRestoreStatus.NONE)
        val phaseName = prefs.getString(KEY_RESTORE_PHASE, RestorePhase.NONE.name)
        val phase = runCatching { RestorePhase.valueOf(phaseName ?: "") }
            .getOrDefault(RestorePhase.NONE)
        val legacyDirty = prefs.getBoolean(KEY_SNAPSHOT_DIRTY, false)
        val mutationSeq = prefs.getLong(KEY_MUTATION_SEQ, if (legacyDirty) 1L else 0L)
        val syncedSeq = prefs.getLong(KEY_SYNCED_SEQ, 0L)
        val lifecycleName = prefs.getString(
            KEY_LIFECYCLE_STATE,
            RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED.name
        )
        val lifecycleState = runCatching { RecoveryLifecycleState.valueOf(lifecycleName ?: "") }
            .getOrDefault(RecoveryLifecycleState.FRESH_EMPTY_UNPUBLISHED)
        return CloudBackupLocalState(
            isInitialized = prefs.getBoolean(KEY_IS_INITIALIZED, false),
            generation = prefs.getLong(KEY_GENERATION, 0L)
                .coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION),
            generationEpoch = prefs.getLong(KEY_GENERATION_EPOCH, 0L)
                .coerceIn(CloudBackupSnapshotCodec.MIN_EPOCH, CloudBackupSnapshotCodec.MAX_EPOCH),
            maxObservedGeneration = prefs.getLong(KEY_MAX_OBSERVED_GENERATION, 0L)
                .coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION),
            mutationSeq = mutationSeq,
            syncedSeq = syncedSeq,
            restorePhase = phase,
            inProgressRestoreSha256 = prefs.getString(KEY_IN_PROGRESS_RESTORE_SHA256, null),
            inProgressRestoreGeneration = prefs.getLong(KEY_IN_PROGRESS_RESTORE_GENERATION, 0L)
                .coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION),
            inProgressRestoreEpoch = prefs.getLong(KEY_IN_PROGRESS_RESTORE_EPOCH, 0L)
                .coerceIn(CloudBackupSnapshotCodec.MIN_EPOCH, CloudBackupSnapshotCodec.MAX_EPOCH),
            lastImportedSha256 = prefs.getString(KEY_LAST_IMPORTED_SHA256, null),
            lastImportedGeneration = prefs.getLong(KEY_LAST_IMPORTED_GENERATION, 0L)
                .coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION),
            lastImportedEpoch = prefs.getLong(KEY_LAST_IMPORTED_EPOCH, 0L)
                .coerceIn(CloudBackupSnapshotCodec.MIN_EPOCH, CloudBackupSnapshotCodec.MAX_EPOCH),
            lastRestoreStatus = status,
            lastRestoreDetail = prefs.getString(KEY_LAST_RESTORE_DETAIL, null),
            lifecycleState = lifecycleState,
            cloudPublicationAuthorized = prefs.getBoolean(KEY_CLOUD_PUBLICATION_AUTHORIZED, false),
            containsSyntheticDemoData = prefs.getBoolean(KEY_CONTAINS_SYNTHETIC_DEMO_DATA, false),
            emptyDeleteConfirmed = prefs.getBoolean(KEY_EMPTY_DELETE_CONFIRMED, false),
            lineageId = prefs.getString(KEY_LINEAGE_ID, null),
            lastBackupRequestMillis = prefs.getLong(KEY_LAST_BACKUP_REQUEST_MILLIS, -1L).takeIf { it > 0L },
            lastBackupRequestAccepted = if (prefs.contains(KEY_LAST_BACKUP_REQUEST_ACCEPTED)) {
                prefs.getBoolean(KEY_LAST_BACKUP_REQUEST_ACCEPTED, false)
            } else {
                null
            },
            lastBackupRequestDetail = prefs.getString(KEY_LAST_BACKUP_REQUEST_DETAIL, null),
            pendingBackupRequestRetry = prefs.getBoolean(KEY_PENDING_BACKUP_REQUEST_RETRY, false),
            pendingBackupRequestSha256 = prefs.getString(KEY_PENDING_BACKUP_REQUEST_SHA256, null),
            lastAgentBackupInvokedMillis = prefs.getLong(KEY_LAST_AGENT_BACKUP_MILLIS, -1L).takeIf { it > 0L },
            lastKnownTransportQuotaBytes = prefs.getLong(KEY_LAST_KNOWN_TRANSPORT_QUOTA_BYTES, -1L).takeIf { it > 0L },
            lastQuotaExceededBytes = prefs.getLong(KEY_LAST_QUOTA_EXCEEDED_BYTES, -1L).takeIf { it > 0L },
            lastStartupReconciliationError = prefs.getString(KEY_LAST_STARTUP_RECONCILIATION_ERROR, null),
            pendingRoomMetadataSync = prefs.getBoolean(KEY_PENDING_ROOM_METADATA_SYNC, false),
            lastBackupTransportFlags = if (prefs.contains(KEY_LAST_BACKUP_TRANSPORT_FLAGS)) {
                prefs.getInt(KEY_LAST_BACKUP_TRANSPORT_FLAGS, 0)
            } else {
                null
            },
            lastTransportPolicyAllowed = if (prefs.contains(KEY_LAST_TRANSPORT_POLICY_ALLOWED)) {
                prefs.getBoolean(KEY_LAST_TRANSPORT_POLICY_ALLOWED, false)
            } else {
                null
            },
            lastTransportPolicyDetail = prefs.getString(KEY_LAST_TRANSPORT_POLICY_DETAIL, null)
        )
    }

    @Synchronized
    fun ensureMutationContextFlags(
        markInitialized: Boolean = false,
        isSyntheticDemo: Boolean? = null
    ) {
        if (!markInitialized && isSyntheticDemo != true) return
        prefs.edit().apply {
            if (markInitialized) {
                putBoolean(KEY_IS_INITIALIZED, true)
            }
            if (isSyntheticDemo == true) {
                putBoolean(KEY_CONTAINS_SYNTHETIC_DEMO_DATA, true)
                putString(KEY_LIFECYCLE_STATE, RecoveryLifecycleState.LOCAL_ONLY_SYNTHETIC.name)
            }
        }.commit()
    }

    @Synchronized
    fun beginMutation(
        markInitialized: Boolean = false,
        isSyntheticDemo: Boolean? = null
    ): Long {
        val currentSeq = prefs.getLong(KEY_MUTATION_SEQ, 0L)
        val nextSeq = currentSeq + 1L
        prefs.edit().apply {
            putLong(KEY_MUTATION_SEQ, nextSeq)
            putBoolean(KEY_SNAPSHOT_DIRTY, true)
            if (markInitialized) {
                putBoolean(KEY_IS_INITIALIZED, true)
            }
            if (isSyntheticDemo == true) {
                putBoolean(KEY_CONTAINS_SYNTHETIC_DEMO_DATA, true)
                putString(KEY_LIFECYCLE_STATE, RecoveryLifecycleState.LOCAL_ONLY_SYNTHETIC.name)
            }
        }.commit()
        return nextSeq
    }

    @Synchronized
    fun updateRecoveryPolicy(
        lifecycleState: RecoveryLifecycleState,
        cloudPublicationAuthorized: Boolean? = null,
        containsSyntheticDemoData: Boolean? = null,
        emptyDeleteConfirmed: Boolean? = null,
        lineageId: String? = null,
        clearLineageId: Boolean = false,
        isInitialized: Boolean? = null
    ) {
        prefs.edit().apply {
            putString(KEY_LIFECYCLE_STATE, lifecycleState.name)
            if (cloudPublicationAuthorized != null) {
                putBoolean(KEY_CLOUD_PUBLICATION_AUTHORIZED, cloudPublicationAuthorized)
            }
            if (containsSyntheticDemoData != null) {
                putBoolean(KEY_CONTAINS_SYNTHETIC_DEMO_DATA, containsSyntheticDemoData)
            }
            if (emptyDeleteConfirmed != null) {
                putBoolean(KEY_EMPTY_DELETE_CONFIRMED, emptyDeleteConfirmed)
            }
            if (clearLineageId) {
                remove(KEY_LINEAGE_ID)
            } else if (lineageId != null) {
                putString(KEY_LINEAGE_ID, lineageId)
            }
            if (isInitialized != null) {
                putBoolean(KEY_IS_INITIALIZED, isInitialized)
            }
        }.commit()
    }

    @Synchronized
    fun observeExternalGeneration(externalGeneration: Long, externalEpoch: Long = 0L) {
        val curEpoch = prefs.getLong(KEY_GENERATION_EPOCH, 0L)
            .coerceIn(CloudBackupSnapshotCodec.MIN_EPOCH, CloudBackupSnapshotCodec.MAX_EPOCH)
        if (externalEpoch != curEpoch ||
            curEpoch != 0L ||
            externalGeneration !in CloudBackupSnapshotCodec.MIN_GENERATION..CloudBackupSnapshotCodec.MAX_ADOPTED_FOREIGN_GENERATION
        ) {
            return
        }
        val curMax = prefs.getLong(KEY_MAX_OBSERVED_GENERATION, 0L)
            .coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION)
        if (externalGeneration > curMax) {
            prefs.edit()
                .putLong(KEY_MAX_OBSERVED_GENERATION, externalGeneration)
                .commit()
        }
    }

    @Synchronized
    fun beginRestoreCheckpoint(sha256Hex: String, generation: Long, generationEpoch: Long = 0L) {
        val safeGen = generation.coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION)
        val safeEpoch = generationEpoch.coerceIn(CloudBackupSnapshotCodec.MIN_EPOCH, CloudBackupSnapshotCodec.MAX_EPOCH)
        prefs.edit()
            .putString(KEY_RESTORE_PHASE, RestorePhase.DB_IMPORTING.name)
            .putString(KEY_IN_PROGRESS_RESTORE_SHA256, sha256Hex)
            .putLong(KEY_IN_PROGRESS_RESTORE_GENERATION, safeGen)
            .putLong(KEY_IN_PROGRESS_RESTORE_EPOCH, safeEpoch)
            .commit()
    }

    @Synchronized
    fun advanceRestoreCheckpoint(phase: RestorePhase) {
        prefs.edit()
            .putString(KEY_RESTORE_PHASE, phase.name)
            .commit()
    }

    @Synchronized
    fun completeRestoreCheckpoint(
        sha256Hex: String,
        generation: Long,
        detail: String?,
        generationEpoch: Long = 0L,
        lineageId: String? = null,
        restoredLifecycleState: RecoveryLifecycleState = RecoveryLifecycleState.RESTORED_FROM_CLOUD,
        emptyDeleteConfirmed: Boolean = false,
        cloudPublicationAuthorized: Boolean
    ) {
        val safeGen = generation.coerceIn(
            CloudBackupSnapshotCodec.MIN_GENERATION,
            CloudBackupSnapshotCodec.MAX_GENERATION
        )
        val safeEpoch = generationEpoch.coerceIn(CloudBackupSnapshotCodec.MIN_EPOCH, CloudBackupSnapshotCodec.MAX_EPOCH)
        val curGen = prefs.getLong(KEY_GENERATION, 0L)
            .coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION)
        val curEpoch = prefs.getLong(KEY_GENERATION_EPOCH, 0L)
            .coerceIn(CloudBackupSnapshotCodec.MIN_EPOCH, CloudBackupSnapshotCodec.MAX_EPOCH)
        val curMax = prefs.getLong(KEY_MAX_OBSERVED_GENERATION, 0L)
            .coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION)
        val curMutationSeq = prefs.getLong(KEY_MUTATION_SEQ, 0L)

        val adoptRestoredCursor = safeEpoch == 0L && curEpoch == 0L &&
            safeGen <= CloudBackupSnapshotCodec.MAX_ADOPTED_FOREIGN_GENERATION
        val nextLocalGen = if (adoptRestoredCursor) maxOf(curGen, curMax, safeGen) else curGen
        val nextLocalMax = if (adoptRestoredCursor) nextLocalGen else curMax

        prefs.edit().apply {
            putBoolean(KEY_IS_INITIALIZED, true)
            putLong(KEY_GENERATION, nextLocalGen)
            putLong(KEY_GENERATION_EPOCH, curEpoch)
            putLong(KEY_MAX_OBSERVED_GENERATION, nextLocalMax)
            putLong(KEY_SYNCED_SEQ, curMutationSeq)
            putBoolean(KEY_SNAPSHOT_DIRTY, false)
            putBoolean(KEY_PENDING_BACKUP_REQUEST_RETRY, false)
            remove(KEY_PENDING_BACKUP_REQUEST_SHA256)
            remove(KEY_LAST_STARTUP_RECONCILIATION_ERROR)
            putBoolean(KEY_PENDING_ROOM_METADATA_SYNC, false)
            putString(KEY_RESTORE_PHASE, RestorePhase.NONE.name)
            remove(KEY_IN_PROGRESS_RESTORE_SHA256)
            remove(KEY_IN_PROGRESS_RESTORE_GENERATION)
            remove(KEY_IN_PROGRESS_RESTORE_EPOCH)
            putString(KEY_LAST_IMPORTED_SHA256, sha256Hex)
            putLong(KEY_LAST_IMPORTED_GENERATION, safeGen)
            putLong(KEY_LAST_IMPORTED_EPOCH, safeEpoch)
            putString(KEY_LAST_RESTORE_STATUS, CloudBackupRestoreStatus.RESTORED_FROM_CLOUD_SNAPSHOT.name)
            putString(KEY_LIFECYCLE_STATE, restoredLifecycleState.name)
            putBoolean(KEY_CLOUD_PUBLICATION_AUTHORIZED, cloudPublicationAuthorized)
            putBoolean(KEY_CONTAINS_SYNTHETIC_DEMO_DATA, false)
            putBoolean(KEY_EMPTY_DELETE_CONFIRMED, emptyDeleteConfirmed)
            if (!lineageId.isNullOrBlank()) {
                putString(KEY_LINEAGE_ID, lineageId)
            }
            if (detail != null) putString(KEY_LAST_RESTORE_DETAIL, detail)
            else remove(KEY_LAST_RESTORE_DETAIL)
        }.commit()
    }

    @Synchronized
    fun abortRestoreCheckpoint(
        initialized: Boolean,
        markDirtyIfInitialized: Boolean = initialized
    ) {
        val curSeq = prefs.getLong(KEY_MUTATION_SEQ, 0L)
        val curSynced = prefs.getLong(KEY_SYNCED_SEQ, 0L)
        val nextSeq = if (markDirtyIfInitialized && curSeq <= curSynced) curSynced + 1L else curSeq
        prefs.edit().apply {
            putString(KEY_RESTORE_PHASE, RestorePhase.NONE.name)
            remove(KEY_IN_PROGRESS_RESTORE_SHA256)
            remove(KEY_IN_PROGRESS_RESTORE_GENERATION)
            remove(KEY_IN_PROGRESS_RESTORE_EPOCH)
            putBoolean(KEY_IS_INITIALIZED, initialized)
            putLong(KEY_MUTATION_SEQ, nextSeq)
            putBoolean(KEY_SNAPSHOT_DIRTY, nextSeq > curSynced)
        }.commit()
    }

    @Synchronized
    fun markSnapshotCommitted(
        generation: Long,
        syncedSeq: Long,
        initialized: Boolean,
        snapshotSha256: String? = null,
        generationEpoch: Long = 0L,
        lifecycleState: RecoveryLifecycleState? = null,
        cloudPublicationAuthorized: Boolean? = null,
        containsSyntheticDemoData: Boolean? = null,
        emptyDeleteConfirmed: Boolean? = null,
        lineageId: String? = null,
        markRequestIntentPending: Boolean = false
    ) {
        val safeGen = generation.coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION)
        val safeEpoch = generationEpoch.coerceIn(CloudBackupSnapshotCodec.MIN_EPOCH, CloudBackupSnapshotCodec.MAX_EPOCH)
        val curEpoch = prefs.getLong(KEY_GENERATION_EPOCH, 0L)
            .coerceIn(CloudBackupSnapshotCodec.MIN_EPOCH, CloudBackupSnapshotCodec.MAX_EPOCH)
        val curMax = prefs.getLong(KEY_MAX_OBSERVED_GENERATION, 0L)
            .coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION)
        val updatedMax = if (safeEpoch != curEpoch) safeGen else maxOf(curMax, safeGen)
        val curMutationSeq = prefs.getLong(KEY_MUTATION_SEQ, 0L)
        val curSyncedSeq = prefs.getLong(KEY_SYNCED_SEQ, 0L)
        val updatedSyncedSeq = maxOf(curSyncedSeq, syncedSeq)
        val stillDirty = curMutationSeq > updatedSyncedSeq
        prefs.edit().apply {
            putBoolean(KEY_IS_INITIALIZED, initialized)
            putLong(KEY_GENERATION, safeGen)
            putLong(KEY_GENERATION_EPOCH, safeEpoch)
            putLong(KEY_MAX_OBSERVED_GENERATION, updatedMax)
            putLong(KEY_SYNCED_SEQ, updatedSyncedSeq)
            putBoolean(KEY_SNAPSHOT_DIRTY, stillDirty)
            if (snapshotSha256 != null) {
                putString(KEY_LAST_IMPORTED_SHA256, snapshotSha256)
                putLong(KEY_LAST_IMPORTED_GENERATION, safeGen)
                putLong(KEY_LAST_IMPORTED_EPOCH, safeEpoch)
            }
            if (markRequestIntentPending && snapshotSha256 != null) {
                putBoolean(KEY_PENDING_BACKUP_REQUEST_RETRY, true)
                putString(KEY_PENDING_BACKUP_REQUEST_SHA256, snapshotSha256)
            }
            if (lifecycleState != null) {
                putString(KEY_LIFECYCLE_STATE, lifecycleState.name)
            }
            if (cloudPublicationAuthorized != null) {
                putBoolean(KEY_CLOUD_PUBLICATION_AUTHORIZED, cloudPublicationAuthorized)
            }
            if (containsSyntheticDemoData != null) {
                putBoolean(KEY_CONTAINS_SYNTHETIC_DEMO_DATA, containsSyntheticDemoData)
            }
            if (emptyDeleteConfirmed != null) {
                putBoolean(KEY_EMPTY_DELETE_CONFIRMED, emptyDeleteConfirmed)
            }
            if (lineageId != null) {
                putString(KEY_LINEAGE_ID, lineageId)
            }
        }.commit()
    }

    @Synchronized
    fun markRestoreOutcome(
        status: CloudBackupRestoreStatus,
        detail: String?,
        importedSha256: String? = null,
        importedGeneration: Long? = null,
        markInitialized: Boolean? = null
    ) {
        val curMax = prefs.getLong(KEY_MAX_OBSERVED_GENERATION, 0L)
            .coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION)
        prefs.edit().apply {
            putString(KEY_LAST_RESTORE_STATUS, status.name)
            if (detail != null) putString(KEY_LAST_RESTORE_DETAIL, detail)
            else remove(KEY_LAST_RESTORE_DETAIL)

            if (importedSha256 != null) putString(KEY_LAST_IMPORTED_SHA256, importedSha256)
            if (importedGeneration != null) {
                val safeImported = importedGeneration.coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION)
                putLong(KEY_LAST_IMPORTED_GENERATION, safeImported)
                if (safeImported <= CloudBackupSnapshotCodec.MAX_ADOPTED_FOREIGN_GENERATION) {
                    putLong(KEY_MAX_OBSERVED_GENERATION, maxOf(curMax, safeImported))
                }
            }
            if (markInitialized != null) putBoolean(KEY_IS_INITIALIZED, markInitialized)
        }.commit()
    }

    @Synchronized
    internal fun seedLocalCursorForTesting(epoch: Long, generation: Long) {
        val safeEpoch = epoch.coerceIn(CloudBackupSnapshotCodec.MIN_EPOCH, CloudBackupSnapshotCodec.MAX_EPOCH)
        val safeGen = generation.coerceIn(0L, CloudBackupSnapshotCodec.MAX_GENERATION)
        prefs.edit()
            .putBoolean(KEY_IS_INITIALIZED, true)
            .putBoolean(KEY_CLOUD_PUBLICATION_AUTHORIZED, true)
            .putString(KEY_LIFECYCLE_STATE, RecoveryLifecycleState.ACTIVE_USER_INVENTORY.name)
            .putLong(KEY_GENERATION_EPOCH, safeEpoch)
            .putLong(KEY_GENERATION, safeGen)
            .putLong(KEY_MAX_OBSERVED_GENERATION, safeGen)
            .commit()
    }

    @Synchronized
    fun recordBackupRequest(
        requestedAtMillis: Long,
        accepted: Boolean,
        detail: String,
        markRetryPending: Boolean = !accepted,
        requestedSnapshotSha256: String? = null
    ) {
        val currentPendingSha = prefs.getString(KEY_PENDING_BACKUP_REQUEST_SHA256, null)
        val matchesLatestTarget = requestedSnapshotSha256 == null ||
            currentPendingSha == null ||
            currentPendingSha == requestedSnapshotSha256
        prefs.edit().apply {
            putLong(KEY_LAST_BACKUP_REQUEST_MILLIS, requestedAtMillis.coerceAtLeast(1L))
            putBoolean(KEY_LAST_BACKUP_REQUEST_ACCEPTED, accepted)
            putString(KEY_LAST_BACKUP_REQUEST_DETAIL, detail)
            if (accepted) {
                if (matchesLatestTarget) {
                    putBoolean(KEY_PENDING_BACKUP_REQUEST_RETRY, false)
                    remove(KEY_PENDING_BACKUP_REQUEST_SHA256)
                }
                remove(KEY_LAST_QUOTA_EXCEEDED_BYTES)
            } else {
                putBoolean(
                    KEY_PENDING_BACKUP_REQUEST_RETRY,
                    markRetryPending || !matchesLatestTarget
                )
                if (markRetryPending && requestedSnapshotSha256 != null && matchesLatestTarget) {
                    putString(KEY_PENDING_BACKUP_REQUEST_SHA256, requestedSnapshotSha256)
                }
            }
        }.commit()
    }

    @Synchronized
    fun markBackupRequestDeferred(
        snapshotSha256: String?,
        detail: String
    ) {
        val currentPendingSha = prefs.getString(KEY_PENDING_BACKUP_REQUEST_SHA256, null)
        prefs.edit().apply {
            putBoolean(KEY_PENDING_BACKUP_REQUEST_RETRY, true)
            if (snapshotSha256 != null && (currentPendingSha == null || currentPendingSha == snapshotSha256)) {
                putString(KEY_PENDING_BACKUP_REQUEST_SHA256, snapshotSha256)
            }
            putString(KEY_LAST_BACKUP_REQUEST_DETAIL, detail)
        }.commit()
    }

    @Synchronized
    fun clearPendingBackupRequestIfMatches(snapshotSha256: String) {
        if (!prefs.getBoolean(KEY_PENDING_BACKUP_REQUEST_RETRY, false)) return
        val currentPendingSha = prefs.getString(KEY_PENDING_BACKUP_REQUEST_SHA256, null)
        if (currentPendingSha == null || currentPendingSha == snapshotSha256) {
            prefs.edit()
                .putBoolean(KEY_PENDING_BACKUP_REQUEST_RETRY, false)
                .remove(KEY_PENDING_BACKUP_REQUEST_SHA256)
                .commit()
        }
    }

    @Synchronized
    fun recordTransportQuota(quotaBytes: Long) {
        if (quotaBytes <= 0L) return
        prefs.edit()
            .putLong(KEY_LAST_KNOWN_TRANSPORT_QUOTA_BYTES, quotaBytes)
            .commit()
    }

    @Synchronized
    fun recordKvAgentBackupInvoked(
        invokedAtMillis: Long,
        reportedQuotaBytes: Long? = null,
        exportedSnapshotSha256: String? = null
    ) {
        val currentPendingSha = prefs.getString(KEY_PENDING_BACKUP_REQUEST_SHA256, null)
        val matchesPendingTarget = exportedSnapshotSha256 == null ||
            currentPendingSha == null ||
            currentPendingSha == exportedSnapshotSha256
        prefs.edit().apply {
            putLong(KEY_LAST_AGENT_BACKUP_MILLIS, invokedAtMillis.coerceAtLeast(1L))
            if (matchesPendingTarget) {
                putBoolean(KEY_PENDING_BACKUP_REQUEST_RETRY, false)
                remove(KEY_PENDING_BACKUP_REQUEST_SHA256)
            }
            if (reportedQuotaBytes != null && reportedQuotaBytes > 0L) {
                putLong(KEY_LAST_KNOWN_TRANSPORT_QUOTA_BYTES, reportedQuotaBytes)
            }
            remove(KEY_LAST_QUOTA_EXCEEDED_BYTES)
        }.commit()
    }

    @Synchronized
    fun recordKvQuotaExceeded(attemptedBytes: Long, quotaBytes: Long, reportedTransportQuotaBytes: Long? = null) {
        prefs.edit().apply {
            putLong(KEY_LAST_QUOTA_EXCEEDED_BYTES, attemptedBytes.coerceAtLeast(1L))
            putBoolean(KEY_LAST_BACKUP_REQUEST_ACCEPTED, false)
            putBoolean(KEY_PENDING_BACKUP_REQUEST_RETRY, false)
            remove(KEY_PENDING_BACKUP_REQUEST_SHA256)
            if (reportedTransportQuotaBytes != null && reportedTransportQuotaBytes > 0L) {
                putLong(KEY_LAST_KNOWN_TRANSPORT_QUOTA_BYTES, reportedTransportQuotaBytes)
            }
            putString(
                KEY_LAST_BACKUP_REQUEST_DETAIL,
                "Snapshot size ($attemptedBytes B) exceeded Key-Value quota ceiling ($quotaBytes B)."
            )
        }.commit()
    }

    @Synchronized
    fun recordStartupReconciliationOutcome(errorDetail: String?) {
        prefs.edit().apply {
            if (errorDetail.isNullOrBlank()) {
                remove(KEY_LAST_STARTUP_RECONCILIATION_ERROR)
            } else {
                putString(KEY_LAST_STARTUP_RECONCILIATION_ERROR, errorDetail)
            }
        }.commit()
    }

    @Synchronized
    fun recordRoomMetadataSyncStatus(pending: Boolean) {
        prefs.edit()
            .putBoolean(KEY_PENDING_ROOM_METADATA_SYNC, pending)
            .commit()
    }

    @Synchronized
    fun recordTransportPolicyOutcome(
        allowed: Boolean,
        transportFlags: Int?,
        reasonDetail: String? = null
    ) {
        prefs.edit().apply {
            if (transportFlags != null) {
                putInt(KEY_LAST_BACKUP_TRANSPORT_FLAGS, transportFlags)
            } else {
                remove(KEY_LAST_BACKUP_TRANSPORT_FLAGS)
            }
            putBoolean(KEY_LAST_TRANSPORT_POLICY_ALLOWED, allowed)
            if (allowed || reasonDetail.isNullOrBlank()) {
                remove(KEY_LAST_TRANSPORT_POLICY_DETAIL)
            } else {
                putString(KEY_LAST_TRANSPORT_POLICY_DETAIL, reasonDetail)
            }
        }.commit()
    }

    @Synchronized
    fun disableCloudPublication(
        lifecycleState: RecoveryLifecycleState,
        isInitialized: Boolean,
        detail: String
    ) {
        val currentSeq = prefs.getLong(KEY_MUTATION_SEQ, 0L)
        prefs.edit()
            .putString(KEY_LIFECYCLE_STATE, lifecycleState.name)
            .putBoolean(KEY_CLOUD_PUBLICATION_AUTHORIZED, false)
            .putBoolean(KEY_EMPTY_DELETE_CONFIRMED, false)
            .putBoolean(KEY_IS_INITIALIZED, isInitialized)
            .putLong(KEY_SYNCED_SEQ, currentSeq)
            .putBoolean(KEY_SNAPSHOT_DIRTY, false)
            .putBoolean(KEY_PENDING_BACKUP_REQUEST_RETRY, false)
            .remove(KEY_PENDING_BACKUP_REQUEST_SHA256)
            .remove(KEY_LAST_BACKUP_REQUEST_ACCEPTED)
            .putString(KEY_LAST_BACKUP_REQUEST_DETAIL, detail)
            .remove(KEY_LAST_QUOTA_EXCEEDED_BYTES)
            .remove(KEY_LAST_TRANSPORT_POLICY_ALLOWED)
            .remove(KEY_LAST_TRANSPORT_POLICY_DETAIL)
            .commit()
    }

    @Synchronized
    fun clearForTesting() {
        prefs.edit().clear().commit()
    }

    companion object {
        internal const val PREFS_NAME = "keepwise_cloud_backup_local_state"
        private const val KEY_IS_INITIALIZED = "is_inventory_initialized"
        private const val KEY_GENERATION = "snapshot_generation"
        private const val KEY_GENERATION_EPOCH = "snapshot_generation_epoch"
        private const val KEY_MAX_OBSERVED_GENERATION = "max_observed_generation"
        private const val KEY_MUTATION_SEQ = "mutation_seq"
        private const val KEY_SYNCED_SEQ = "synced_seq"
        private const val KEY_SNAPSHOT_DIRTY = "snapshot_dirty"
        private const val KEY_RESTORE_PHASE = "restore_phase"
        private const val KEY_IN_PROGRESS_RESTORE_SHA256 = "in_progress_restore_sha256"
        private const val KEY_IN_PROGRESS_RESTORE_GENERATION = "in_progress_restore_generation"
        private const val KEY_IN_PROGRESS_RESTORE_EPOCH = "in_progress_restore_epoch"
        private const val KEY_LAST_IMPORTED_SHA256 = "last_imported_sha256"
        private const val KEY_LAST_IMPORTED_GENERATION = "last_imported_generation"
        private const val KEY_LAST_IMPORTED_EPOCH = "last_imported_epoch"
        private const val KEY_LAST_RESTORE_STATUS = "last_restore_status"
        private const val KEY_LAST_RESTORE_DETAIL = "last_restore_detail"
        private const val KEY_LIFECYCLE_STATE = "recovery_lifecycle_state"
        private const val KEY_CLOUD_PUBLICATION_AUTHORIZED = "cloud_publication_authorized"
        private const val KEY_CONTAINS_SYNTHETIC_DEMO_DATA = "contains_synthetic_demo_data"
        private const val KEY_EMPTY_DELETE_CONFIRMED = "empty_delete_confirmed"
        private const val KEY_LINEAGE_ID = "recovery_lineage_id"
        private const val KEY_LAST_BACKUP_REQUEST_MILLIS = "kv_last_backup_request_millis"
        private const val KEY_LAST_BACKUP_REQUEST_ACCEPTED = "kv_last_backup_request_accepted"
        private const val KEY_LAST_BACKUP_REQUEST_DETAIL = "kv_last_backup_request_detail"
        private const val KEY_PENDING_BACKUP_REQUEST_RETRY = "kv_pending_backup_request_retry"
        private const val KEY_PENDING_BACKUP_REQUEST_SHA256 = "kv_pending_backup_request_sha256"
        private const val KEY_LAST_AGENT_BACKUP_MILLIS = "kv_last_agent_backup_millis"
        private const val KEY_LAST_KNOWN_TRANSPORT_QUOTA_BYTES = "kv_last_known_transport_quota_bytes"
        private const val KEY_LAST_QUOTA_EXCEEDED_BYTES = "kv_last_quota_exceeded_bytes"
        private const val KEY_LAST_STARTUP_RECONCILIATION_ERROR = "kv_last_startup_reconciliation_error"
        private const val KEY_PENDING_ROOM_METADATA_SYNC = "kv_pending_room_metadata_sync"
        private const val KEY_LAST_BACKUP_TRANSPORT_FLAGS = "kv_last_backup_transport_flags"
        private const val KEY_LAST_TRANSPORT_POLICY_ALLOWED = "kv_last_transport_policy_allowed"
        private const val KEY_LAST_TRANSPORT_POLICY_DETAIL = "kv_last_transport_policy_detail"
    }
}
