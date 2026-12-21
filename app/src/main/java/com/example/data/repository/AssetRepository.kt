package com.example.data.repository

import android.net.Uri
import androidx.room.withTransaction
import com.example.data.db.AssetEntity
import com.example.data.db.AssetWithDocuments
import com.example.data.db.CloudBackupRecoveryMetadataEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.db.KeepwiseDatabaseProvider
import com.example.data.db.NotificationDispatchEntity
import com.example.data.prefs.KeepwiseSettingsState
import com.example.data.storage.DocumentStorageManager
import com.example.data.storage.IntegrityCheckResult
import com.example.domain.model.AssetStatusProjector
import com.example.domain.model.DocumentType
import com.example.domain.model.ExpiryStatus
import com.example.domain.model.WarrantyStatus
import java.time.Instant
import java.time.ZoneId
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.warranty.WarrantyAlertScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.util.UUID

data class InventoryRestorePreview(
    val existingItemCount: Int,
    val incomingItemCount: Int,
    val updatedCount: Int,
    val insertedCount: Int,
    val retainedUnmatchedCount: Int,
    val removedItemCount: Int,
    val affectedAttachmentCount: Int,
    val survivingAttachmentCount: Int,
    val totalExistingAttachmentCount: Int
)

data class InventoryRestoreResult(
    val insertedCount: Int,
    val updatedCount: Int,
    val retainedCount: Int,
    val removedItemCount: Int,
    val preservedAttachmentCount: Int,
    val removedAttachmentCount: Int
)

data class BulkDeleteExpiredResult(
    val deletedItemCount: Int,
    val removedDocumentCount: Int,
    val deletedFileCount: Int,
    val preservedSharedFileCount: Int
)

interface AssetRepository {
    fun observeAllAssets(): Flow<List<AssetWithDocuments>>
    fun observeAsset(assetId: String): Flow<AssetWithDocuments?>
    suspend fun getAsset(assetId: String): AssetWithDocuments?
    suspend fun getAllAssetsSnapshot(): List<AssetEntity>
    suspend fun getAllDocumentsSnapshot(): List<DocumentEntity>
    suspend fun getAssetsWithWarrantyUpTo(cutoffMillis: Long): List<AssetEntity>
    suspend fun getAssetsWithExpiryUpTo(cutoffEpochDay: Long): List<AssetEntity>
    suspend fun getAllProductsWithExpirySnapshot(): List<AssetEntity>
    suspend fun getDistinctNames(): List<String>
    suspend fun getDistinctBrands(): List<String>
    suspend fun recordNotificationDispatch(itemId: String, stage: String, triggerEpochDay: Long): Boolean
    suspend fun hasNotificationDispatch(itemId: String, stage: String, triggerEpochDay: Long): Boolean
    suspend fun pruneOutdatedDispatchesForItem(itemId: String, currentTriggerEpochDay: Long)
    suspend fun saveAsset(asset: AssetEntity): String
    suspend fun saveSyntheticAsset(asset: AssetEntity): String = saveAsset(asset)
    suspend fun deleteAsset(assetId: String)
    suspend fun deleteExpiredAssets(
        nowMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        warrantyExpiringThresholdDays: Int = 30
    ): BulkDeleteExpiredResult = BulkDeleteExpiredResult(0, 0, 0, 0)
    suspend fun attachDocument(assetId: String, uri: Uri, docType: DocumentType): DocumentEntity
    suspend fun deleteDocument(documentId: String)
    suspend fun verifyDocumentIntegrity(document: DocumentEntity): IntegrityCheckResult
    suspend fun getDocumentFileUri(sha256: String): Uri
    suspend fun getTotalStorageDiskUsageBytes(): Long
    suspend fun previewInventoryRestore(assets: List<AssetEntity>): InventoryRestorePreview
    suspend fun restoreInventoryOnlySnapshot(
        assets: List<AssetEntity>,
        replaceExisting: Boolean
    ): InventoryRestoreResult
    suspend fun restoreBackupSnapshot(
        assets: List<AssetEntity>,
        documents: List<DocumentEntity>,
        replaceExisting: Boolean
    )
    suspend fun restoreBackupSnapshotDeferredCleanup(
        assets: List<AssetEntity>,
        documents: List<DocumentEntity>,
        replaceExisting: Boolean
    ): List<String> {
        restoreBackupSnapshot(assets, documents, replaceExisting)
        return emptyList()
    }
    suspend fun cleanupOrphanAttachmentFiles(candidateHashes: List<String>) {}
    suspend fun upsertStagedDocuments(assetId: String, documents: List<DocumentEntity>) {
        if (documents.isEmpty()) return
        restoreBackupSnapshot(
            assets = emptyList(),
            documents = documents.map { it.copy(assetId = assetId) },
            replaceExisting = false
        )
    }
    suspend fun restoreFromCloudBackup(
        assets: List<AssetEntity>,
        recoveryMetadata: CloudBackupRecoveryMetadataEntity? = null
    ): InventoryRestoreResult = restoreInventoryOnlySnapshot(assets, replaceExisting = true)
    suspend fun getRecoveryMetadata(): CloudBackupRecoveryMetadataEntity? = null
    suspend fun saveRecoveryMetadata(metadata: CloudBackupRecoveryMetadataEntity) {}
    suspend fun rescheduleAllAlerts(settings: KeepwiseSettingsState? = null) {}
}

class AssetRepositoryImpl(
    private val databaseProvider: suspend () -> KeepwiseDatabase,
    private val fileManager: DocumentStorageManager,
    private val expiryScheduler: ExpiryAlertScheduler? = null,
    private val warrantyScheduler: WarrantyAlertScheduler? = null,
    initialOnInventoryChanged: (suspend (markInitialized: Boolean) -> Unit)? = null,
    initialOnBeforeInventoryMutation: (() -> Unit)? = null,
    initialMutationCoordinator: (suspend (suspend () -> Unit) -> Unit)? = null,
    initialOnBeforeSyntheticMutation: (() -> Unit)? = null,
    initialOnSyntheticInventoryChanged: (suspend () -> Unit)? = null
) : AssetRepository {

    @Volatile
    private var onInventoryChangedListener: (suspend (Boolean) -> Unit)? = initialOnInventoryChanged

    @Volatile
    private var onBeforeInventoryMutationListener: (() -> Unit)? = initialOnBeforeInventoryMutation

    @Volatile
    private var onBeforeSyntheticMutationListener: (() -> Unit)? = initialOnBeforeSyntheticMutation

    @Volatile
    private var onSyntheticInventoryChangedListener: (suspend () -> Unit)? = initialOnSyntheticInventoryChanged

    @Volatile
    private var mutationCoordinator: (suspend (suspend () -> Unit) -> Unit)? = initialMutationCoordinator

    fun setOnInventoryChangedListener(listener: (suspend (Boolean) -> Unit)?) {
        onInventoryChangedListener = listener
    }

    fun setOnBeforeInventoryMutationListener(listener: (() -> Unit)?) {
        onBeforeInventoryMutationListener = listener
    }

    fun setOnBeforeSyntheticMutationListener(listener: (() -> Unit)?) {
        onBeforeSyntheticMutationListener = listener
    }

    fun setOnSyntheticInventoryChangedListener(listener: (suspend () -> Unit)?) {
        onSyntheticInventoryChangedListener = listener
    }

    fun setMutationCoordinator(coordinator: (suspend (suspend () -> Unit) -> Unit)?) {
        mutationCoordinator = coordinator
    }

    private suspend fun <T> runCoordinated(action: suspend () -> T): T {
        val coordinator = mutationCoordinator ?: return action()
        var holder: Any? = null
        coordinator {
            holder = action()
        }
        @Suppress("UNCHECKED_CAST")
        return holder as T
    }

    constructor(
        provider: KeepwiseDatabaseProvider,
        fileManager: DocumentStorageManager,
        expiryScheduler: ExpiryAlertScheduler? = null,
        warrantyScheduler: WarrantyAlertScheduler? = null
    ) : this(
        databaseProvider = { provider.getDatabase() },
        fileManager = fileManager,
        expiryScheduler = expiryScheduler,
        warrantyScheduler = warrantyScheduler
    )

    override fun observeAllAssets(): Flow<List<AssetWithDocuments>> = flow {
        val db = databaseProvider()
        emitAll(db.assetDao().observeAllAssetsWithDocuments())
    }.flowOn(Dispatchers.IO)

    override fun observeAsset(assetId: String): Flow<AssetWithDocuments?> = flow {
        val db = databaseProvider()
        emitAll(db.assetDao().observeAssetWithDocuments(assetId))
    }.flowOn(Dispatchers.IO)

    override suspend fun getAsset(assetId: String): AssetWithDocuments? = withContext(Dispatchers.IO) {
        databaseProvider().assetDao().getAssetWithDocuments(assetId)
    }

    override suspend fun getAllAssetsSnapshot(): List<AssetEntity> = withContext(Dispatchers.IO) {
        databaseProvider().assetDao().getAllAssetsSnapshot()
    }

    override suspend fun getAllDocumentsSnapshot(): List<DocumentEntity> = withContext(Dispatchers.IO) {
        databaseProvider().documentDao().getAllDocumentsSnapshot()
    }

    override suspend fun getAssetsWithWarrantyUpTo(cutoffMillis: Long): List<AssetEntity> =
        withContext(Dispatchers.IO) {
            databaseProvider().assetDao().getAssetsWithWarrantyUpTo(cutoffMillis)
        }

    override suspend fun getAssetsWithExpiryUpTo(cutoffEpochDay: Long): List<AssetEntity> =
        withContext(Dispatchers.IO) {
            databaseProvider().assetDao().getAssetsWithExpiryUpTo(cutoffEpochDay)
        }

    override suspend fun getAllProductsWithExpirySnapshot(): List<AssetEntity> =
        withContext(Dispatchers.IO) {
            databaseProvider().assetDao().getAllProductsWithExpirySnapshot()
        }

    override suspend fun getDistinctNames(): List<String> =
        withContext(Dispatchers.IO) {
            databaseProvider().assetDao().getDistinctNames()
        }

    override suspend fun getDistinctBrands(): List<String> =
        withContext(Dispatchers.IO) {
            databaseProvider().assetDao().getDistinctBrands()
        }

    override suspend fun recordNotificationDispatch(
        itemId: String,
        stage: String,
        triggerEpochDay: Long
    ): Boolean = withContext(Dispatchers.IO) {
        val db = databaseProvider()
        val rowId = db.notificationDispatchDao().insertDispatch(
            NotificationDispatchEntity(
                itemId = itemId,
                stage = stage,
                triggerEpochDay = triggerEpochDay
            )
        )
        rowId != -1L
    }

    override suspend fun hasNotificationDispatch(
        itemId: String,
        stage: String,
        triggerEpochDay: Long
    ): Boolean = withContext(Dispatchers.IO) {
        databaseProvider().notificationDispatchDao().hasDispatch(itemId, stage, triggerEpochDay)
    }

    override suspend fun pruneOutdatedDispatchesForItem(
        itemId: String,
        currentTriggerEpochDay: Long
    ) = withContext(Dispatchers.IO) {
        databaseProvider().notificationDispatchDao().pruneOutdatedDispatchesForItem(itemId, currentTriggerEpochDay)
    }

    override suspend fun saveAsset(asset: AssetEntity): String =
        saveAssetInternal(asset, isSyntheticDemo = false)

    override suspend fun saveSyntheticAsset(asset: AssetEntity): String =
        saveAssetInternal(asset, isSyntheticDemo = true)

    private suspend fun saveAssetInternal(
        asset: AssetEntity,
        isSyntheticDemo: Boolean
    ): String = withContext(Dispatchers.IO) {
        val db = databaseProvider()
        val now = System.currentTimeMillis()
        val id = asset.id.ifBlank { UUID.randomUUID().toString() }
        val normalized = asset.copy(
            id = id,
            name = asset.name.trim(),
            brand = asset.brand.trim(),
            modelNumber = asset.modelNumber.trim(),
            serialNumber = asset.serialNumber.trim(),
            category = asset.category.trim().ifBlank { "Pantry" },
            roomLocation = asset.roomLocation.trim(),
            currencyCode = asset.currencyCode.trim().ifBlank { "BDT" }.uppercase(),
            retailer = asset.retailer.trim(),
            notes = asset.notes.trim(),
            quantity = if (asset.quantity <= 0.0) 1.0 else asset.quantity,
            unit = asset.unit.trim().ifBlank { "pcs" },
            updatedAtMillis = now
        )
        runCoordinated {
            val previousAsset = db.assetDao().getAssetWithDocuments(id)?.asset
            if (isSyntheticDemo) {
                onBeforeSyntheticMutationListener?.invoke() ?: onBeforeInventoryMutationListener?.invoke()
            } else {
                onBeforeInventoryMutationListener?.invoke()
            }
            db.assetDao().upsertAsset(normalized)
            if (normalized.expiryDateEpochDay != null) {
                if (previousAsset != null && previousAsset.expiryDateEpochDay != normalized.expiryDateEpochDay) {
                    db.notificationDispatchDao().deleteExpiryDispatchesForItem(id)
                }
                expiryScheduler?.scheduleRemindersForAsset(normalized, db.notificationDispatchDao())
            } else {
                db.notificationDispatchDao().deleteExpiryDispatchesForItem(id)
                expiryScheduler?.cancelRemindersForAsset(id)
            }

            if (normalized.warrantyExpiryMillis != null) {
                if (previousAsset != null && previousAsset.warrantyExpiryMillis != normalized.warrantyExpiryMillis) {
                    db.notificationDispatchDao().deleteWarrantyDispatchesForItem(id)
                }
                warrantyScheduler?.scheduleRemindersForAsset(normalized)
            } else {
                db.notificationDispatchDao().deleteWarrantyDispatchesForItem(id)
                warrantyScheduler?.cancelRemindersForAsset(id)
            }
            if (isSyntheticDemo) {
                onSyntheticInventoryChangedListener?.invoke() ?: onInventoryChangedListener?.invoke(true)
            } else {
                onInventoryChangedListener?.invoke(true)
            }
            id
        }
    }

    override suspend fun deleteAsset(assetId: String) = withContext(Dispatchers.IO) {
        val db = databaseProvider()
        runCoordinated {
            expiryScheduler?.cancelRemindersForAsset(assetId)
            warrantyScheduler?.cancelRemindersForAsset(assetId)
            val affectedHashes = db.documentDao().getDocumentsForAsset(assetId).map { it.sha256 }.distinct()
            onBeforeInventoryMutationListener?.invoke()
            // Foreign key ON DELETE CASCADE removes child document records atomically
            db.assetDao().deleteAssetById(assetId)
            cleanupOrphanFiles(db, affectedHashes)
            onInventoryChangedListener?.invoke(true)
        }
        Unit
    }

    override suspend fun deleteExpiredAssets(
        nowMillis: Long,
        zoneId: ZoneId,
        warrantyExpiringThresholdDays: Int
    ): BulkDeleteExpiredResult = withContext(Dispatchers.IO) {
        val db = databaseProvider()
        runCoordinated {
            val today = Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate()
            val allAssets = db.assetDao().getAllAssetsSnapshot()
            val expiredIds = allAssets.mapNotNull { asset ->
                val projection = AssetStatusProjector.project(
                    expiryDateEpochDay = asset.expiryDateEpochDay,
                    warrantyExpiryMillis = asset.warrantyExpiryMillis,
                    today = today,
                    nowMillis = nowMillis,
                    warrantyExpiringThresholdDays = warrantyExpiringThresholdDays
                )
                if (projection.expiryStatus == ExpiryStatus.EXPIRED) {
                    asset.id
                } else {
                    null
                }
            }
            if (expiredIds.isEmpty()) {
                return@runCoordinated BulkDeleteExpiredResult(0, 0, 0, 0)
            }

            val allDocs = db.documentDao().getAllDocumentsSnapshot()
            val expiredIdSet = expiredIds.toSet()
            val docsToRemove = allDocs.filter { it.assetId in expiredIdSet }
            val affectedHashes = docsToRemove.map { it.sha256 }.distinct()

            onBeforeInventoryMutationListener?.invoke()
            db.withTransaction {
                for (expiredId in expiredIds) {
                    db.notificationDispatchDao().deleteExpiryDispatchesForItem(expiredId)
                    db.notificationDispatchDao().deleteWarrantyDispatchesForItem(expiredId)
                }
                expiredIds.chunked(SQLITE_MAX_VARS).forEach { chunk ->
                    db.assetDao().deleteAssetsByIds(chunk)
                }
            }

            for (expiredId in expiredIds) {
                expiryScheduler?.cancelRemindersForAsset(expiredId)
                warrantyScheduler?.cancelRemindersForAsset(expiredId)
            }

            var deletedFiles = 0
            var preservedShared = 0
            for (hash in affectedHashes) {
                val deleted = fileManager.deleteStoredFileIfUnreferenced(hash) {
                    db.documentDao().countBySha256(hash) == 0
                }
                if (deleted) {
                    deletedFiles++
                } else if (db.documentDao().countBySha256(hash) > 0 || fileManager.isHashHeld(hash)) {
                    preservedShared++
                }
            }

            onInventoryChangedListener?.invoke(true)
            BulkDeleteExpiredResult(
                deletedItemCount = expiredIds.size,
                removedDocumentCount = docsToRemove.size,
                deletedFileCount = deletedFiles,
                preservedSharedFileCount = preservedShared
            )
        }
    }

    override suspend fun attachDocument(
        assetId: String,
        uri: Uri,
        docType: DocumentType
    ): DocumentEntity = withContext(Dispatchers.IO) {
        val db = databaseProvider()
        var holdReleased = false
        var acquiredHoldSha256: String? = null
        try {
            val imported = fileManager.importFromUri(uri, acquireHold = true) { sha ->
                acquiredHoldSha256 = sha
            }
            val entity = DocumentEntity(
                id = UUID.randomUUID().toString(),
                assetId = assetId,
                displayName = imported.displayName,
                mimeType = imported.mimeType,
                sha256 = imported.sha256,
                sizeBytes = imported.sizeBytes,
                docType = docType.name,
                addedAtMillis = System.currentTimeMillis()
            )
            db.documentDao().upsertDocument(entity)
            entity
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                val heldSha = acquiredHoldSha256
                if (heldSha != null && !holdReleased) {
                    fileManager.releaseHashHold(heldSha)
                    holdReleased = true
                    // The content-addressed file may belong to another committed document or active draft.
                    runCatching { cleanupOrphanFiles(db, listOf(heldSha)) }
                }
            }
            throw t
        } finally {
            val heldSha = acquiredHoldSha256
            if (heldSha != null && !holdReleased) {
                fileManager.releaseHashHold(heldSha)
            }
        }
    }

    override suspend fun deleteDocument(documentId: String) = withContext(Dispatchers.IO) {
        val db = databaseProvider()
        val existing = db.documentDao().getDocumentById(documentId) ?: return@withContext
        db.documentDao().deleteDocumentById(documentId)
        cleanupOrphanFiles(db, listOf(existing.sha256))
    }

    override suspend fun verifyDocumentIntegrity(document: DocumentEntity): IntegrityCheckResult {
        return fileManager.verifyIntegrity(document.sha256, document.sizeBytes)
    }

    override suspend fun getDocumentFileUri(sha256: String): Uri = withContext(Dispatchers.IO) {
        fileManager.getFileProviderUri(sha256)
    }

    override suspend fun getTotalStorageDiskUsageBytes(): Long {
        return fileManager.calculateTotalStorageBytes()
    }

    override suspend fun previewInventoryRestore(assets: List<AssetEntity>): InventoryRestorePreview =
        withContext(Dispatchers.IO) {
            val db = databaseProvider()
            val existingAssets = db.assetDao().getAllAssetsSnapshot()
            val existingDocs = db.documentDao().getAllDocumentsSnapshot()
            val incomingIds = assets.map { it.id }.toSet()
            val existingIds = existingAssets.map { it.id }.toSet()
            val updatedCount = assets.count { it.id in existingIds }
            val insertedCount = assets.size - updatedCount
            val removedIds = existingIds - incomingIds
            val affectedDocCount = existingDocs.count { it.assetId in removedIds }
            InventoryRestorePreview(
                existingItemCount = existingAssets.size,
                incomingItemCount = assets.size,
                updatedCount = updatedCount,
                insertedCount = insertedCount,
                retainedUnmatchedCount = removedIds.size,
                removedItemCount = removedIds.size,
                affectedAttachmentCount = affectedDocCount,
                survivingAttachmentCount = existingDocs.size - affectedDocCount,
                totalExistingAttachmentCount = existingDocs.size
            )
        }

    override suspend fun restoreInventoryOnlySnapshot(
        assets: List<AssetEntity>,
        replaceExisting: Boolean
    ): InventoryRestoreResult = restoreInventoryInternal(
        assets = assets,
        replaceExisting = replaceExisting,
        notifyCloudBackup = true,
        rescheduleAlerts = true
    )

    override suspend fun restoreFromCloudBackup(
        assets: List<AssetEntity>,
        recoveryMetadata: CloudBackupRecoveryMetadataEntity?
    ): InventoryRestoreResult = restoreInventoryInternal(
        assets = assets,
        replaceExisting = true,
        notifyCloudBackup = false,
        rescheduleAlerts = false,
        recoveryMetadata = recoveryMetadata
    )

    override suspend fun getRecoveryMetadata(): CloudBackupRecoveryMetadataEntity? =
        withContext(Dispatchers.IO) {
            databaseProvider().cloudBackupRecoveryDao().getMetadata()
        }

    override suspend fun saveRecoveryMetadata(metadata: CloudBackupRecoveryMetadataEntity) {
        withContext(Dispatchers.IO) {
            databaseProvider().cloudBackupRecoveryDao().upsertMetadata(metadata)
        }
    }

    private suspend fun restoreInventoryInternal(
        assets: List<AssetEntity>,
        replaceExisting: Boolean,
        notifyCloudBackup: Boolean,
        rescheduleAlerts: Boolean,
        recoveryMetadata: CloudBackupRecoveryMetadataEntity? = null
    ): InventoryRestoreResult = withContext(Dispatchers.IO) {
        val executeRestore: suspend () -> InventoryRestoreResult = {
            val db = databaseProvider()
            val existingAssets = db.assetDao().getAllAssetsSnapshot()
            val existingDocs = db.documentDao().getAllDocumentsSnapshot()
            val existingById = existingAssets.associateBy { it.id }
            val incomingIds = assets.map { it.id }.toSet()
            val updatedCount = assets.count { it.id in existingById }
            val insertedCount = assets.size - updatedCount
            val unmatchedExistingIds = existingAssets.map { it.id }.filter { it !in incomingIds }

            val candidateOrphanHashes: List<String>
            val removedDocCount: Int
            val preservedDocCount: Int
            val retainedItemCount: Int
            val removedItemCount: Int

            if (replaceExisting) {
                val docsToDelete = existingDocs.filter { it.assetId in unmatchedExistingIds }
                candidateOrphanHashes = docsToDelete.map { it.sha256 }.distinct()
                removedDocCount = docsToDelete.size
                preservedDocCount = existingDocs.size - removedDocCount
                retainedItemCount = 0
                removedItemCount = unmatchedExistingIds.size
            } else {
                candidateOrphanHashes = emptyList()
                removedDocCount = 0
                preservedDocCount = existingDocs.size
                retainedItemCount = unmatchedExistingIds.size
                removedItemCount = 0
            }

            if (notifyCloudBackup) {
                onBeforeInventoryMutationListener?.invoke()
            }

            db.withTransaction {
                if (replaceExisting) {
                    for (removedId in unmatchedExistingIds) {
                        db.assetDao().deleteAssetById(removedId)
                    }
                    db.notificationDispatchDao().clearAllDispatches()
                } else {
                    for (incoming in assets) {
                        val prev = existingById[incoming.id] ?: continue
                        if (prev.expiryDateEpochDay != incoming.expiryDateEpochDay) {
                            db.notificationDispatchDao().deleteExpiryDispatchesForItem(incoming.id)
                        }
                        if (prev.warrantyExpiryMillis != incoming.warrantyExpiryMillis) {
                            db.notificationDispatchDao().deleteWarrantyDispatchesForItem(incoming.id)
                        }
                    }
                }
                if (assets.isNotEmpty()) {
                    db.assetDao().upsertAssets(assets)
                }
                if (recoveryMetadata != null) {
                    db.cloudBackupRecoveryDao().upsertMetadata(recoveryMetadata)
                }
            }

            if (replaceExisting && candidateOrphanHashes.isNotEmpty()) {
                cleanupOrphanFiles(db, candidateOrphanHashes)
            }
            for (removedId in (if (replaceExisting) unmatchedExistingIds else emptyList())) {
                expiryScheduler?.cancelRemindersForAsset(removedId)
                warrantyScheduler?.cancelRemindersForAsset(removedId)
            }

            if (rescheduleAlerts) {
                rescheduleAlertsForCurrentAssets(db)
            }

            if (notifyCloudBackup) {
                onInventoryChangedListener?.invoke(true)
            }

            InventoryRestoreResult(
                insertedCount = insertedCount,
                updatedCount = updatedCount,
                retainedCount = retainedItemCount,
                removedItemCount = removedItemCount,
                preservedAttachmentCount = preservedDocCount,
                removedAttachmentCount = removedDocCount
            )
        }
        runCoordinated(executeRestore)
    }

    override suspend fun restoreBackupSnapshot(
        assets: List<AssetEntity>,
        documents: List<DocumentEntity>,
        replaceExisting: Boolean
    ) {
        restoreBackupSnapshotInternal(
            assets = assets,
            documents = documents,
            replaceExisting = replaceExisting,
            cleanupOrphansImmediately = true
        )
    }

    override suspend fun restoreBackupSnapshotDeferredCleanup(
        assets: List<AssetEntity>,
        documents: List<DocumentEntity>,
        replaceExisting: Boolean
    ): List<String> = restoreBackupSnapshotInternal(
        assets = assets,
        documents = documents,
        replaceExisting = replaceExisting,
        cleanupOrphansImmediately = false
    )

    override suspend fun cleanupOrphanAttachmentFiles(candidateHashes: List<String>) {
        if (candidateHashes.isEmpty()) return
        withContext(Dispatchers.IO) {
            val db = databaseProvider()
            cleanupOrphanFiles(db, candidateHashes.distinct())
        }
    }

    override suspend fun upsertStagedDocuments(assetId: String, documents: List<DocumentEntity>) {
        if (documents.isEmpty()) return
        withContext(Dispatchers.IO) {
            val db = databaseProvider()
            db.withTransaction {
                if (db.assetDao().getAssetWithDocuments(assetId) == null) return@withTransaction
                db.documentDao().upsertDocuments(documents.map { it.copy(assetId = assetId) })
            }
        }
    }

    private suspend fun restoreBackupSnapshotInternal(
        assets: List<AssetEntity>,
        documents: List<DocumentEntity>,
        replaceExisting: Boolean,
        cleanupOrphansImmediately: Boolean
    ): List<String> = withContext(Dispatchers.IO) {
        val affectsInventory = assets.isNotEmpty() || replaceExisting
        var previousHashes: List<String> = emptyList()
        val executeRestore: suspend () -> Unit = {
            val db = databaseProvider()
            previousHashes = if (replaceExisting) {
                db.documentDao().getAllDocumentsSnapshot().map { it.sha256 }.distinct()
            } else {
                emptyList()
            }

            if (affectsInventory) {
                onBeforeInventoryMutationListener?.invoke()
            }

            db.withTransaction {
                if (replaceExisting) {
                    db.documentDao().deleteAllDocuments()
                    db.assetDao().deleteAllAssets()
                    db.notificationDispatchDao().clearAllDispatches()
                }
                if (assets.isNotEmpty()) {
                    db.assetDao().upsertAssets(assets)
                }
                if (documents.isNotEmpty()) {
                    val validAssetIds = db.assetDao().getAllAssetsSnapshot().map { it.id }.toSet()
                    val validDocs = documents.filter { it.assetId in validAssetIds }
                    if (validDocs.isNotEmpty()) {
                        db.documentDao().upsertDocuments(validDocs)
                    }
                }
            }

            if (cleanupOrphansImmediately && replaceExisting && previousHashes.isNotEmpty()) {
                cleanupOrphanFiles(db, previousHashes)
            }

            rescheduleAlertsForCurrentAssets(db)
            if (affectsInventory) {
                onInventoryChangedListener?.invoke(true)
            }
        }
        if (affectsInventory) {
            runCoordinated(executeRestore)
        } else {
            executeRestore()
        }
        previousHashes
    }

    override suspend fun rescheduleAllAlerts(settings: KeepwiseSettingsState?) = withContext(Dispatchers.IO) {
        val db = databaseProvider()
        rescheduleAlertsForCurrentAssets(db, settings, requireAllSchedulers = true)
    }

    private suspend fun rescheduleAlertsForCurrentAssets(
        db: KeepwiseDatabase,
        settings: KeepwiseSettingsState? = null,
        requireAllSchedulers: Boolean = false
    ) {
        val expiry = if (requireAllSchedulers) {
            expiryScheduler ?: throw IllegalStateException(
                "ExpiryAlertScheduler is required to confirm alert rescheduling."
            )
        } else {
            expiryScheduler
        }
        val warranty = if (requireAllSchedulers) {
            warrantyScheduler ?: throw IllegalStateException(
                "WarrantyAlertScheduler is required to confirm alert rescheduling."
            )
        } else {
            warrantyScheduler
        }

        val allCurrentAssets = db.assetDao().getAllAssetsSnapshot()
        for (item in allCurrentAssets) {
            if (item.expiryDateEpochDay != null && !item.isArchived) {
                expiry?.scheduleRemindersForAssetAndAwait(
                    asset = item,
                    dispatchDao = db.notificationDispatchDao(),
                    settings = settings
                )
            } else {
                expiry?.cancelRemindersForAssetAndAwait(item.id)
            }
            if (item.warrantyExpiryMillis != null && !item.isArchived) {
                warranty?.scheduleRemindersForAssetAndAwait(
                    asset = item,
                    settings = settings
                )
            } else {
                warranty?.cancelRemindersForAssetAndAwait(item.id)
            }
        }
    }

    private suspend fun cleanupOrphanFiles(db: KeepwiseDatabase, candidateHashes: List<String>) {
        for (hash in candidateHashes.distinct()) {
            fileManager.deleteStoredFileIfUnreferenced(hash) {
                db.documentDao().countBySha256(hash) == 0
            }
        }
    }

    companion object {
        private const val SQLITE_MAX_VARS = 500
    }
}
