package com.example

import android.Manifest
import android.app.backup.BackupAgent
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.data.backup.BackupRequestFaultStage
import com.example.data.backup.CloudBackupLocalStateStore
import com.example.data.backup.CloudBackupRestoreStatus
import com.example.data.backup.CloudBackupSnapshotCodec
import com.example.data.backup.CloudBackupSnapshotManager
import com.example.data.backup.CorruptedSnapshotException
import com.example.data.backup.InventoryBackupCodec
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.backup.KeepwiseKeyValueBackupAgent
import com.example.data.backup.KeyValueBackupRequester
import com.example.data.backup.KvBackupOutput
import com.example.data.backup.KvRestoreInput
import com.example.data.backup.PortableSettingsSnapshot
import com.example.data.backup.RecoveryLifecycleState
import com.example.data.backup.RestoreFaultStage
import com.example.data.backup.RestorePhase
import com.example.data.backup.UnsupportedSnapshotVersionException
import com.example.data.crypto.CryptoKeyManager
import com.example.data.db.AssetEntity
import com.example.data.db.CloudBackupRecoveryMetadataEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.BackupReminderFrequency
import com.example.data.prefs.DriveBackupHistoryEntry
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepository
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.domain.model.DocumentType
import com.example.ui.itemform.ItemFormViewModel
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.expiry.ExpiryNotificationStage
import com.example.worker.expiry.ExpiryReconciliationWorker
import com.example.worker.warranty.WarrantyAlertScheduler
import com.example.worker.warranty.WarrantyNotificationStage
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CloudBackupStage1Test {

    private lateinit var context: Context
    private val openDbs = mutableListOf<KeepwiseDatabase>()
    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cleanupStorage()
    }

    @After
    fun tearDown() {
        runCatching {
            if (WorkManager.isInitialized()) {
                WorkManager.getInstance(context).cancelAllWork().result.get()
            }
        }
        (context.applicationContext as? KeepwiseApplication)?.overrideContainerForTesting(null, resetBackgroundScheduling = true)
        openDbs.forEach { if (it.isOpen) it.close() }
        openDbs.clear()
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
        cleanupStorage()
    }

    private fun cleanupStorage() {
        File(context.filesDir, CloudBackupSnapshotManager.BACKUP_DIR_NAME).deleteRecursively()
        File(context.filesDir, CloudBackupSnapshotManager.STAGING_DIR_NAME).deleteRecursively()
        File(context.filesDir, DocumentStorageManager.STORAGE_DOCS_DIR).deleteRecursively()
        File(context.filesDir, "datastore").deleteRecursively()
        context.deleteDatabase(KeepwiseDatabase.DATABASE_NAME)
        File(context.filesDir.parentFile, "shared_prefs").listFiles()?.forEach { file ->
            if (file.name.startsWith("keepwise_cloud_backup") ||
                file.name.startsWith(CryptoKeyManager.CRYPTO_PREFS_NAME) ||
                file.name.startsWith(CryptoKeyManager.TINK_PREFS_NAME)
            ) {
                file.delete()
            }
        }
        CloudBackupLocalStateStore(context).clearForTesting()
        runBlocking { KeepwisePreferences(context).clear() }
    }

    private fun createInMemoryDb(): KeepwiseDatabase =
        Room.inMemoryDatabaseBuilder(context, KeepwiseDatabase::class.java)
            .addMigrations(KeepwiseDatabase.MIGRATION_1_2, KeepwiseDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()
            .also { openDbs.add(it) }

    private fun createWiredRepository(
        db: KeepwiseDatabase,
        prefs: KeepwisePreferences,
        manager: CloudBackupSnapshotManager,
        clockMillis: () -> Long = { System.currentTimeMillis() }
    ): AssetRepositoryImpl {
        lateinit var repo: AssetRepositoryImpl
        prefs.setPortableMutationCoordinator { block -> manager.runWithSerializationLock(block) }
        prefs.setOnBeforePortableSettingsChangedListener { manager.markMutationPending(markInitialized = false) }
        prefs.setOnPortableSettingsChangedListener {
            manager.syncSnapshotAfterMutation(
                repo,
                markInitialized = false,
                mutationAlreadyMarked = true,
                clockMillis = clockMillis
            )
        }
        repo = AssetRepositoryImpl(
            databaseProvider = { db },
            fileManager = DocumentStorageManager(context),
            expiryScheduler = ExpiryAlertScheduler(context),
            warrantyScheduler = WarrantyAlertScheduler(context),
            initialOnInventoryChanged = { markInit ->
                manager.syncSnapshotAfterMutation(
                    repo,
                    markInitialized = markInit,
                    mutationAlreadyMarked = true,
                    clockMillis = clockMillis
                )
            },
            initialOnBeforeInventoryMutation = { manager.markMutationPending(markInitialized = false) },
            initialMutationCoordinator = { block -> manager.runWithSerializationLock(block) },
            initialOnBeforeSyntheticMutation = { manager.markMutationPending(markInitialized = true, isSyntheticDemo = true) },
            initialOnSyntheticInventoryChanged = {
                manager.syncSnapshotAfterMutation(
                    repo,
                    markInitialized = true,
                    isSyntheticDemo = true,
                    mutationAlreadyMarked = true,
                    clockMillis = clockMillis
                )
            }
        )
        return repo
    }

    private fun fullSampleAsset(id: String, isArchived: Boolean = true): AssetEntity =
        AssetEntity(
            id = id,
            name = "Full Production Microwave",
            brand = "LG",
            modelNumber = "MS2043DB",
            serialNumber = "SN-FULL-19",
            category = "Electronics & Appliances",
            roomLocation = "Main Kitchen Counter",
            purchaseDateMillis = 1_700_000_000_000L,
            expiryDateEpochDay = 20_950L,
            warrantyExpiryMillis = 1_850_000_000_000L,
            quantity = 2.5,
            unit = "kg",
            isArchived = isArchived,
            purchasePrice = 18_450.75,
            currencyCode = "USD",
            retailer = "Best Electronics Flagship",
            notes = "Includes inverter magnetron warranty & spare tray.",
            createdAtMillis = 1_699_000_000_000L,
            updatedAtMillis = 1_701_000_000_000L
        )

    private fun newTempPfd(initialBytes: ByteArray? = null): ParcelFileDescriptor {
        val file = File(context.cacheDir, "kv_stage1_${System.nanoTime()}.bin")
        file.parentFile?.mkdirs()
        file.writeBytes(initialBytes ?: ByteArray(0))
        tempFiles.add(file)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
    }

    private class RecordingKvBackupOutput(
        override val quotaBytes: Long? = null,
        override val transportFlags: Int? = BackupAgent.FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED
    ) : KvBackupOutput {
        val writtenEntities = linkedMapOf<String, ByteArray>()
        val headerCalls = mutableListOf<Pair<String, Int>>()

        override fun writeEntityHeader(key: String, dataSize: Int): Int {
            headerCalls.add(key to dataSize)
            if (dataSize < 0) writtenEntities.remove(key) else writtenEntities[key] = ByteArray(0)
            return 0
        }

        override fun writeEntityData(data: ByteArray, size: Int): Int {
            val lastKey = writtenEntities.keys.lastOrNull() ?: return -1
            writtenEntities[lastKey] = data.copyOf(size)
            return size
        }
    }

    private class MemoryKvRestoreInput(
        private val entities: List<Pair<String, ByteArray>>
    ) : KvRestoreInput {
        private var idx = -1
        override fun readNextHeader(): Boolean {
            idx += 1
            return idx < entities.size
        }

        override val key: String? get() = entities.getOrNull(idx)?.first
        override val dataSize: Int get() = entities.getOrNull(idx)?.second?.size ?: -1
        override fun readEntityData(data: ByteArray, offset: Int, size: Int): Int {
            val bytes = entities.getOrNull(idx)?.second ?: return -1
            System.arraycopy(bytes, 0, data, offset, minOf(size, bytes.size))
            return minOf(size, bytes.size)
        }

        override fun skipEntityData() {}
    }

    @Test
    fun `all 19 asset fields and all 16 portable settings round-trip cleanly while excluding device-local state`(): Unit = runBlocking {
        val sourceDb = createInMemoryDb()
        val sourcePrefs = KeepwisePreferences(context)
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = sourcePrefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val sourceRepo = createWiredRepository(sourceDb, sourcePrefs, manager)

        sourcePrefs.setExpiryAlertsEnabled(false)
        sourcePrefs.setExpiryStageEnabled(30L, false)
        sourcePrefs.setExpiryStageEnabled(14L, true)
        sourcePrefs.setExpiryStageEnabled(7L, false)
        sourcePrefs.setExpiryStageEnabled(3L, true)
        sourcePrefs.setExpiryStageEnabled(0L, false)
        sourcePrefs.setWarrantyAlertsEnabled(true)
        sourcePrefs.setWarrantyStageEnabled(30L, false)
        sourcePrefs.setWarrantyStageEnabled(14L, true)
        sourcePrefs.setWarrantyStageEnabled(7L, false)
        sourcePrefs.setTheme("AMOLED")
        sourcePrefs.setUseDynamicColor(false)
        sourcePrefs.setDateFormat("yyyy-MM-dd")
        sourcePrefs.setDefaultCurrency("USD")
        sourcePrefs.setLanguage("English (UK)")
        sourcePrefs.setAlertLeadDays(45)
        // Device-local prefs that must NEVER migrate
        sourcePrefs.setHasSeenNotificationIntro(true)
        sourcePrefs.recordBackupExport(9_999_999L)
        sourcePrefs.recordDriveInventoryExport(DriveBackupHistoryEntry(8_888L, "ignored.kwinv", 1, 100L))
        sourcePrefs.setBackupReminderFrequency(BackupReminderFrequency.WEEKLY)

        val expected = fullSampleAsset("asset-19-fields", isArchived = true)
        sourceRepo.saveAsset(expected)
        manager.authorizeCloudBackupPublication(sourceRepo)
        val savedExpected = sourceRepo.getAllAssetsSnapshot().single()

        // Attach a document and confirm documents are excluded from KV snapshot and don't trigger dataChanged
        val docSource = File(context.cacheDir, "receipt_test.pdf").apply { writeBytes("PDF-DATA".toByteArray()) }
        tempFiles.add(docSource)
        sourceRepo.attachDocument(expected.id, Uri.fromFile(docSource), DocumentType.RECEIPT)

        // Transfer snapshot via agent backup -> agent restore onto a wiped installation
        val out = RecordingKvBackupOutput()
        val oldPfd = newTempPfd()
        val newPfd = newTempPfd()
        val agent = KeepwiseKeyValueBackupAgent().apply { attachContextForTesting(context) }
        agent.performBackup(oldPfd, out, newPfd)
        oldPfd.close()
        newPfd.close()
        val wireBytes = out.writtenEntities[KeepwiseKeyValueBackupAgent.ENTITY_KEY]
        assertNotNull(wireBytes)
        val inspected = CloudBackupSnapshotCodec.decodeAndValidate(wireBytes!!)
        assertFalse(wireBytes.toString(Charsets.UTF_8).contains("PDF-DATA"))
        assertEquals(expected.name, inspected.payload.assets.single().name)
        assertNull(inspected.payload.portableSettings.let {
            val serialized = kotlinx.serialization.json.Json.encodeToString(
                PortableSettingsSnapshot.serializer(),
                it
            )
            serialized.takeIf { json ->
                listOf(
                    "hasSeenNotificationIntro",
                    "lastWarrantyCheckMillis",
                    "lastBackupMillis",
                    "lastDriveInventoryBackupMillis",
                    "driveBackupHistory",
                    "backupReminderFrequency"
                ).any { forbidden -> json.contains(forbidden) }
            }
        })

        // Wipe local DB, prefs, snapshot, and state (simulating clean install)
        cleanupStorage()
        val restorePrefs = KeepwisePreferences(context)
        val targetAgent = KeepwiseKeyValueBackupAgent().apply { attachContextForTesting(context) }
        val restoreNewState = newTempPfd()
        targetAgent.performRestore(
            MemoryKvRestoreInput(listOf(KeepwiseKeyValueBackupAgent.ENTITY_KEY to wireBytes)),
            16L,
            restoreNewState
        )
        restoreNewState.close()

        val targetDb = createInMemoryDb()
        val targetManager = CloudBackupSnapshotManager(
            context = context,
            preferences = restorePrefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val targetRepo = createWiredRepository(targetDb, restorePrefs, targetManager)
        val diag = targetManager.reconcileOnStartup(targetRepo)

        assertEquals(CloudBackupRestoreStatus.RESTORED_FROM_CLOUD_SNAPSHOT, diag.localState.lastRestoreStatus)
        assertEquals(RecoveryLifecycleState.RESTORED_FROM_CLOUD, diag.localState.lifecycleState)
        assertTrue(targetRepo.getAllDocumentsSnapshot().isEmpty())

        val restored = targetRepo.getAllAssetsSnapshot().single()
        assertEquals(expected.id, restored.id)
        assertEquals(expected.name, restored.name)
        assertEquals(expected.brand, restored.brand)
        assertEquals(expected.modelNumber, restored.modelNumber)
        assertEquals(expected.serialNumber, restored.serialNumber)
        assertEquals(expected.category, restored.category)
        assertEquals(expected.roomLocation, restored.roomLocation)
        assertEquals(expected.purchaseDateMillis, restored.purchaseDateMillis)
        assertEquals(expected.expiryDateEpochDay, restored.expiryDateEpochDay)
        assertEquals(expected.warrantyExpiryMillis, restored.warrantyExpiryMillis)
        assertEquals(expected.quantity, restored.quantity, 0.0001)
        assertEquals(expected.unit, restored.unit)
        assertEquals(expected.isArchived, restored.isArchived)
        assertEquals(expected.purchasePrice!!, restored.purchasePrice!!, 0.0001)
        assertEquals(expected.currencyCode, restored.currencyCode)
        assertEquals(expected.retailer, restored.retailer)
        assertEquals(savedExpected.notes, restored.notes)
        assertEquals(savedExpected.createdAtMillis, restored.createdAtMillis)
        assertEquals(savedExpected.updatedAtMillis, restored.updatedAtMillis)

        val settings = restorePrefs.getSnapshot()
        assertFalse(settings.expiryAlertsEnabled)
        assertFalse(settings.expiryStage30Days)
        assertTrue(settings.expiryStage14Days)
        assertFalse(settings.expiryStage7Days)
        assertTrue(settings.expiryStage3Days)
        assertFalse(settings.expiryStage0Day)
        assertTrue(settings.warrantyAlertsEnabled)
        assertFalse(settings.warrantyStage30Days)
        assertTrue(settings.warrantyStage14Days)
        assertFalse(settings.warrantyStage7Days)
        assertEquals("AMOLED", settings.theme)
        assertFalse(settings.useDynamicColor)
        assertEquals("yyyy-MM-dd", settings.dateFormat)
        assertEquals("USD", settings.defaultCurrency)
        assertEquals("English (UK)", settings.language)
        assertEquals(45, settings.alertLeadDays)
        // Device-local fields remained excluded from the snapshot and stay unset on target install
        assertNull(settings.lastWarrantyCheckMillis)
        assertNull(settings.lastBackupMillis)
        assertNull(settings.lastDriveInventoryBackupMillis)
        assertTrue(settings.driveBackupHistory.isEmpty())
        assertEquals(BackupReminderFrequency.OFF, settings.backupReminderFrequency)
    }

    @Test
    fun `document attach and delete do not trigger snapshot generation or dataChanged`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val requests = AtomicInteger(0)
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                requests.incrementAndGet()
                Result.success(Unit)
            },
            minRequestIntervalMillis = 0L
        )
        val repo = createWiredRepository(db, prefs, manager)
        val assetId = repo.saveAsset(fullSampleAsset("doc-no-trigger"))
        manager.authorizeCloudBackupPublication(repo)
        val beforeGen = manager.readDiagnostics().snapshotGeneration
        val requestsBefore = requests.get()

        val docSource = File(context.cacheDir, "attach_only.jpg").apply { writeBytes("IMG".toByteArray()) }
        tempFiles.add(docSource)
        val doc = repo.attachDocument(assetId, Uri.fromFile(docSource), DocumentType.RECEIPT)
        repo.deleteDocument(doc.id)

        assertEquals(beforeGen, manager.readDiagnostics().snapshotGeneration)
        assertEquals(requestsBefore, requests.get())
    }

    @Test
    fun `codec rejects corrupt truncated unsupported version bad checksum and excessive decompression`() {
        val valid = CloudBackupSnapshotCodec.encode(
            assets = listOf(fullSampleAsset("codec-1")),
            portableSettings = PortableSettingsSnapshot(),
            generation = 1L,
            intentionallyEmpty = false,
            exportedAtMillis = 1_796_000_000_000L,
            lineageId = "lin-codec"
        )

        assertThrows(CorruptedSnapshotException::class.java) {
            CloudBackupSnapshotCodec.decodeAndValidate(valid.copyOf(valid.size / 2))
        }

        val badChecksum = valid.copyOf().also { it[valid.size - 1] = (it[valid.size - 1].toInt() xor 0xFF).toByte() }
        assertThrows(CorruptedSnapshotException::class.java) {
            CloudBackupSnapshotCodec.decodeAndValidate(badChecksum)
        }

        val badVersion = valid.copyOf().also { it[8] = 99 }
        assertThrows(UnsupportedSnapshotVersionException::class.java) {
            CloudBackupSnapshotCodec.decodeAndValidate(badVersion)
        }

        assertThrows(CorruptedSnapshotException::class.java) {
            CloudBackupSnapshotCodec.decodeAndValidate(valid + byteArrayOf(0x01, 0x02))
        }

        // Decompression length mismatch / bomb check: claim uncompressedLen = 8 bytes when gzip expands larger
        val rawJson = "{\"schemaVersion\":1}".toByteArray()
        val gzip = CloudBackupSnapshotCodec.gzipCompress(rawJson)
        val sum = MessageDigest.getInstance("SHA-256").digest(rawJson)
        val bomb = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { dos ->
                dos.write("KWAUTOBK".toByteArray(Charsets.US_ASCII))
                dos.writeByte(1)
                dos.writeLong(1_796_000_000_000L)
                dos.writeLong(1L)
                dos.writeInt(8)
                dos.writeInt(gzip.size)
                dos.write(sum)
                dos.write(gzip)
            }
        }.toByteArray()
        assertThrows(CorruptedSnapshotException::class.java) {
            CloudBackupSnapshotCodec.decodeAndValidate(bomb)
        }
    }

    @Test
    fun `atomic replacement failure preserves prior validated snapshot`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val initialManager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val repo = createWiredRepository(db, prefs, initialManager)
        repo.saveAsset(fullSampleAsset("lkg-1"))
        initialManager.authorizeCloudBackupPublication(repo)
        val originalBytes = initialManager.snapshotFile.readBytes()

        val failingManager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            fileMover = { _, _ -> throw IOException("Simulated atomic rename failure") },
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val failingRepo = createWiredRepository(db, prefs, failingManager)
        assertThrows(IOException::class.java) {
            runBlocking { failingRepo.saveAsset(fullSampleAsset("lkg-2")) }
        }
        assertArrayEquals(originalBytes, failingManager.snapshotFile.readBytes())
    }

    @Test
    fun `generation rollover increments epoch and ignores extreme foreign generations`() {
        val rollover = CloudBackupSnapshotCodec.nextLocalGeneration(
            currentEpoch = 0L,
            currentFloorGeneration = CloudBackupSnapshotCodec.MAX_GENERATION
        )
        assertEquals(1L, rollover.epoch)
        assertEquals(CloudBackupSnapshotCodec.MIN_GENERATION, rollover.generation)

        val store = CloudBackupLocalStateStore(context)
        store.seedLocalCursorForTesting(epoch = 0L, generation = 3L)
        store.observeExternalGeneration(CloudBackupSnapshotCodec.MAX_GENERATION, externalEpoch = 0L)
        val state = store.read()
        assertEquals(3L, state.maxObservedGeneration)
    }

    @Test
    fun `synthetic data is isolated and rejected from cloud backup and codec`(): Unit = runBlocking {
        assertThrows(IllegalArgumentException::class.java) {
            CloudBackupSnapshotCodec.encode(
                assets = listOf(fullSampleAsset("syn-bad")),
                portableSettings = PortableSettingsSnapshot(),
                generation = 1L,
                intentionallyEmpty = false,
                datasetOrigin = CloudBackupSnapshotCodec.DATASET_ORIGIN_SYNTHETIC_DEMO,
                lineageId = "lin-syn"
            )
        }

        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val repo = createWiredRepository(db, prefs, manager)
        repo.saveSyntheticAsset(fullSampleAsset("syn-1"))
        val diag = manager.readDiagnostics()
        assertFalse(diag.snapshotExists)
        assertTrue(diag.localState.containsSyntheticDemoData)
        assertFalse(diag.localState.canPublishToCloud)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { manager.authorizeCloudBackupPublication(repo) }
        }
    }

    @Test
    fun `intentional empty confirmation protects previous non-empty snapshot until confirmed`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val repo = createWiredRepository(db, prefs, manager)
        repo.saveAsset(fullSampleAsset("empty-protect-1"))
        manager.authorizeCloudBackupPublication(repo)
        val nonEmptyBytes = manager.snapshotFile.readBytes()

        repo.deleteAsset("empty-protect-1")
        val awaiting = manager.readDiagnostics()
        assertEquals(RecoveryLifecycleState.INTENTIONALLY_EMPTY_AWAITING_CONFIRMATION, awaiting.localState.lifecycleState)
        assertArrayEquals(nonEmptyBytes, manager.snapshotFile.readBytes())

        val confirmed = manager.confirmIntentionallyEmptyCloudSnapshot(repo)
        assertEquals(RecoveryLifecycleState.INTENTIONALLY_EMPTY_PUBLISHED, confirmed.localState.lifecycleState)
        assertEquals(0, confirmed.snapshotItemCount)
        assertTrue(confirmed.snapshotIntentionallyEmpty == true)
    }

    @Test
    fun `existing local inventory blocks foreign cloud restore and checkpoint resumes interrupted restore`(): Unit = runBlocking {
        val bytes = CloudBackupSnapshotCodec.encode(
            assets = listOf(fullSampleAsset("cloud-item")),
            portableSettings = PortableSettingsSnapshot(theme = "DARK"),
            generation = 2L,
            intentionallyEmpty = false,
            lineageId = "lin-foreign"
        )
        val prefs = KeepwisePreferences(context)
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        manager.snapshotDir
        manager.snapshotFile.writeBytes(bytes)

        val localDb = createInMemoryDb()
        val localRepo = createWiredRepository(localDb, prefs, manager)
        localDb.assetDao().upsertAsset(fullSampleAsset("existing-local-item"))

        val conflictDiag = manager.reconcileOnStartup(localRepo)
        assertEquals(CloudBackupRestoreStatus.SKIPPED_LOCAL_NOT_EMPTY, conflictDiag.localState.lastRestoreStatus)
        assertEquals(RecoveryLifecycleState.UNRESOLVED_RESTORE_PENDING, conflictDiag.localState.lifecycleState)
        assertEquals("existing-local-item", localRepo.getAllAssetsSnapshot().single().id)

        // Verify checkpointed restore recovery when faulted after DB import before prefs
        cleanupStorage()
        val cleanPrefs = KeepwisePreferences(context)
        val faultManager = CloudBackupSnapshotManager(
            context = context,
            preferences = cleanPrefs,
            restoreStageHook = { stage ->
                if (stage == RestoreFaultStage.AFTER_DB_IMPORT_BEFORE_PREFS) {
                    throw IllegalStateException("Simulated crash mid-restore")
                }
            },
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        faultManager.snapshotDir
        faultManager.snapshotFile.writeBytes(bytes)
        val resumeDb = createInMemoryDb()
        val resumeRepo = createWiredRepository(resumeDb, cleanPrefs, faultManager)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { faultManager.reconcileOnStartup(resumeRepo) }
        }
        val resumedManager = CloudBackupSnapshotManager(
            context = context,
            preferences = cleanPrefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val resumedDiag = resumedManager.reconcileOnStartup(resumeRepo)
        assertEquals(CloudBackupRestoreStatus.RESTORED_FROM_CLOUD_SNAPSHOT, resumedDiag.localState.lastRestoreStatus)
        assertEquals("DARK", cleanPrefs.getSnapshot().theme)
    }

    @Test
    fun `failed dataChanged request persists retry pending and retries cleanly on next eligible startup`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val now = AtomicLong(1_796_280_000_000L)
        var shouldFail = true
        val attempts = AtomicInteger(0)

        val failingManager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                attempts.incrementAndGet()
                if (shouldFail) Result.failure(IllegalStateException("Transport offline")) else Result.success(Unit)
            }
        )
        val repo = createWiredRepository(db, prefs, failingManager) { now.get() }
        repo.saveAsset(fullSampleAsset("retry-1"))
        val diagAfterFail = failingManager.authorizeCloudBackupPublication(repo) { now.get() }

        assertEquals(1, attempts.get())
        assertEquals(false, diagAfterFail.localState.lastBackupRequestAccepted)
        assertTrue(diagAfterFail.localState.pendingBackupRequestRetry)
        assertFalse(diagAfterFail.localState.snapshotDirty)

        // Subsequent eligible foreground startup retries automatically once requester recovers
        shouldFail = false
        now.addAndGet(5_000L)
        val restartManager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                attempts.incrementAndGet()
                Result.success(Unit)
            }
        )
        val restartRepo = createWiredRepository(db, prefs, restartManager) { now.get() }
        val retriedDiag = restartManager.reconcileOnStartup(restartRepo) { now.get() }

        assertEquals(2, attempts.get())
        assertEquals(true, retriedDiag.localState.lastBackupRequestAccepted)
        assertFalse(retriedDiag.localState.pendingBackupRequestRetry)
    }

    @Test
    fun `dynamic quota enforcement unchanged suppression and onQuotaExceeded work safely`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val repo = createWiredRepository(db, prefs, manager)
        repo.saveAsset(fullSampleAsset("quota-1"))
        manager.authorizeCloudBackupPublication(repo)
        val snapshotBytes = manager.snapshotFile.readBytes()
        assertTrue(snapshotBytes.size > 400)

        val agent = KeepwiseKeyValueBackupAgent().apply { attachContextForTesting(context) }

        // 1. Dynamic quota smaller than snapshot -> emits 0 entities, records quota exceeded
        val smallQuotaOut = RecordingKvBackupOutput(quotaBytes = (snapshotBytes.size - 10).toLong())
        val pfdOld1 = newTempPfd()
        val pfdNew1 = newTempPfd()
        agent.performBackup(pfdOld1, smallQuotaOut, pfdNew1)
        pfdOld1.close()
        pfdNew1.close()
        assertTrue(smallQuotaOut.writtenEntities.isEmpty())
        val afterQuotaState = CloudBackupLocalStateStore(context).read()
        assertEquals(snapshotBytes.size.toLong(), afterQuotaState.lastQuotaExceededBytes)
        assertEquals(false, afterQuotaState.lastBackupRequestAccepted)

        // 2. Subsequent sufficient quota succeeds, and repeat pass with unchanged digest emits 0 bytes
        val okQuotaOut = RecordingKvBackupOutput(quotaBytes = 5L * 1024L * 1024L)
        val pfdOld2 = newTempPfd()
        val stateFile = File(context.cacheDir, "kv_agent_state_${System.nanoTime()}.bin").also { tempFiles.add(it) }
        val pfdNew2 = ParcelFileDescriptor.open(stateFile, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE)
        agent.performBackup(pfdOld2, okQuotaOut, pfdNew2)
        pfdOld2.close()
        pfdNew2.close()
        assertEquals(1, okQuotaOut.writtenEntities.size)

        val unchangedOut = RecordingKvBackupOutput(quotaBytes = 5L * 1024L * 1024L)
        val pfdOld3 = ParcelFileDescriptor.open(stateFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val pfdNew3 = newTempPfd()
        agent.performBackup(pfdOld3, unchangedOut, pfdNew3)
        pfdOld3.close()
        pfdNew3.close()
        assertTrue(unchangedOut.writtenEntities.isEmpty())

        // 3. Framework onQuotaExceeded callback records quota cleanly
        agent.handleQuotaExceeded(4_000_000L, 2_000_000L)
        assertEquals(4_000_000L, CloudBackupLocalStateStore(context).read().lastQuotaExceededBytes)
    }

    @Test
    fun `ItemFormViewModel edit preserves isArchived flag`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val repo = createWiredRepository(db, prefs, manager)
        repo.saveAsset(fullSampleAsset("archived-edit-1", isArchived = true))

        val vm = ItemFormViewModel(
            repository = repo,
            editingAssetId = "archived-edit-1",
            fileManager = DocumentStorageManager(context),
            preferences = prefs
        )
        repeat(40) {
            ShadowLooper.idleMainLooper()
            if (!vm.uiState.value.isLoading && vm.uiState.value.name.isNotEmpty()) return@repeat
            delay(25)
        }
        assertTrue(vm.uiState.value.isArchived)
        vm.onNameChanged("Renamed Archived Item")
        vm.saveAsset()
        repeat(40) {
            ShadowLooper.idleMainLooper()
            if (vm.uiState.value.savedAssetId != null) return@repeat
            delay(25)
        }
        val reloaded = repo.getAsset("archived-edit-1")!!.asset
        assertEquals("Renamed Archived Item", reloaded.name)
        assertTrue("isArchived must remain true after editing", reloaded.isArchived)
    }

    @Test
    fun `hvbackup and kwinv imports stay independent and coordinate authorized cloud snapshot`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val requests = AtomicInteger(0)
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                requests.incrementAndGet()
                Result.success(Unit)
            },
            minRequestIntervalMillis = 0L
        )
        val repo = createWiredRepository(db, prefs, manager)
        val fileManager = DocumentStorageManager(context)
        val backupManager = KeepwiseBackupManager(context, repo, fileManager)

        repo.saveAsset(fullSampleAsset("seed-1"))
        manager.authorizeCloudBackupPublication(repo)
        val docBytes = "Doc binary".toByteArray()
        val docFile = File(context.cacheDir, "hv_doc.txt").apply { writeBytes(docBytes) }
        tempFiles.add(docFile)
        repo.attachDocument("seed-1", Uri.fromFile(docFile), DocumentType.RECEIPT)

        // Export .hvbackup and .kwinv
        val hvOut = ByteArrayOutputStream()
        val hvSummary = backupManager.exportToStream(hvOut, "CorrectPassphrase123!".toCharArray())
        assertEquals(1, hvSummary.assetCount)
        assertEquals(1, hvSummary.documentCount)

        val kwinvOut = ByteArrayOutputStream()
        backupManager.exportInventoryToStream(kwinvOut, nowMillis = 1_796_280_000_000L)
        val inspection = InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(kwinvOut.toByteArray()))
        assertEquals(1, inspection.manifest.itemCount)

        // Import .kwinv and .hvbackup into repo; verify coordinated cloud snapshot generation advances
        val reqBefore = requests.get()
        backupManager.importInventoryFromStream(ByteArrayInputStream(kwinvOut.toByteArray()), replaceExisting = true)
        backupManager.importFromStream(
            ByteArrayInputStream(hvOut.toByteArray()),
            "CorrectPassphrase123!".toCharArray(),
            replaceExisting = true
        )
        assertTrue(requests.get() > reqBefore)
        assertEquals(1, repo.getAllDocumentsSnapshot().size)
    }

    @Test
    fun `durable request intent survives crash before dataChanged and duplicate after dataChanged before clear`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val now = AtomicLong(1_800_000_000_000L)
        val requests = AtomicInteger(0)

        // 1. Simulate crash/cancellation right after snapshot commit, before dataChanged() is invoked
        val preRequestFaultManager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                requests.incrementAndGet()
                Result.success(Unit)
            },
            backupRequestStageHook = { stage ->
                if (stage == BackupRequestFaultStage.AFTER_SNAPSHOT_COMMIT_BEFORE_REQUEST) {
                    throw IllegalStateException("Simulated process death before dataChanged()")
                }
            }
        )
        val repo1 = createWiredRepository(db, prefs, preRequestFaultManager) { now.get() }
        repo1.saveAsset(fullSampleAsset("durable-1"))
        assertThrows(IllegalStateException::class.java) {
            runBlocking { preRequestFaultManager.authorizeCloudBackupPublication(repo1) { now.get() } }
        }
        val expectedSha1 = preRequestFaultManager.readDiagnostics { now.get() }.localState.lastImportedSha256
        assertNotNull(expectedSha1)
        val crashedState = CloudBackupLocalStateStore(context).read()
        assertEquals(0, requests.get())
        assertFalse(crashedState.snapshotDirty)
        assertTrue(crashedState.pendingBackupRequestRetry)
        assertEquals(expectedSha1, crashedState.pendingBackupRequestSha256)

        // 2. Restart recovers and submits dataChanged() cleanly without claiming upload completion
        now.addAndGet(5_000L)
        val recoveredManager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                requests.incrementAndGet()
                Result.success(Unit)
            }
        )
        val recoveredRepo = createWiredRepository(db, prefs, recoveredManager) { now.get() }
        val recoveredDiag = recoveredManager.reconcileOnStartup(recoveredRepo) { now.get() }
        assertEquals(1, requests.get())
        assertFalse(recoveredDiag.localState.pendingBackupRequestRetry)
        assertNull(recoveredDiag.localState.pendingBackupRequestSha256)
        assertEquals(true, recoveredDiag.localState.lastBackupRequestAccepted)
        val reqDetail = recoveredDiag.localState.lastBackupRequestDetail.orEmpty()
        assertTrue(reqDetail.contains("cannot be confirmed", ignoreCase = true))

        // 3. Simulate crash right after dataChanged() returns success, before pending flag clears -> duplicate allowed
        now.addAndGet(5_000L)
        val postCallFaultManager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                requests.incrementAndGet()
                Result.success(Unit)
            },
            backupRequestStageHook = { stage ->
                if (stage == BackupRequestFaultStage.AFTER_DATA_CHANGED_BEFORE_CLEAR) {
                    throw IllegalStateException("Simulated death right after dataChanged()")
                }
            }
        )
        val repo3 = createWiredRepository(db, prefs, postCallFaultManager) { now.get() }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { repo3.saveAsset(fullSampleAsset("durable-2")) }
        }
        assertEquals(2, requests.get())
        assertTrue(CloudBackupLocalStateStore(context).read().pendingBackupRequestRetry)

        now.addAndGet(5_000L)
        val retryAfterPostCallCrash = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                requests.incrementAndGet()
                Result.success(Unit)
            }
        )
        val repo4 = createWiredRepository(db, prefs, retryAfterPostCallCrash) { now.get() }
        val finalDiag = retryAfterPostCallCrash.reconcileOnStartup(repo4) { now.get() }
        assertEquals(3, requests.get())
        assertFalse(finalDiag.localState.pendingBackupRequestRetry)
        assertNull(finalDiag.localState.pendingBackupRequestSha256)
        assertEquals(true, finalDiag.localState.lastBackupRequestAccepted)

        // 4. Direct thrown exception from requester preserves pending intent for retry
        val throwingRequesterManager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                requests.incrementAndGet()
                runCatching { throw RuntimeException("Binder failure") }
            }
        )
        now.addAndGet(5_000L)
        val repo5 = createWiredRepository(db, prefs, throwingRequesterManager) { now.get() }
        repo5.saveAsset(fullSampleAsset("durable-3"))
        val failedState = CloudBackupLocalStateStore(context).read()
        assertEquals(4, requests.get())
        assertEquals(false, failedState.lastBackupRequestAccepted)
        assertTrue(failedState.pendingBackupRequestRetry)
    }

    @Test
    fun `cooldown deferral preserves pending intent across rapid edits and never clears newer snapshot intent`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val now = AtomicLong(1_800_100_000_000L)
        val requests = AtomicInteger(0)

        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                requests.incrementAndGet()
                Result.success(Unit)
            },
            minRequestIntervalMillis = 10_000L
        )
        val repo = createWiredRepository(db, prefs, manager) { now.get() }

        repo.saveAsset(fullSampleAsset("cd-1"))
        val diag1 = manager.authorizeCloudBackupPublication(repo) { now.get() }
        assertEquals(1, requests.get())
        assertFalse(diag1.localState.pendingBackupRequestRetry)

        // Rapid mutation #1 inside 10s cooldown -> snapshot commits gen2, request deferred cleanly
        now.addAndGet(1_000L)
        repo.saveAsset(fullSampleAsset("cd-2"))
        val afterRapid1 = CloudBackupLocalStateStore(context).read()
        val sha2 = afterRapid1.lastImportedSha256
        assertNotNull(sha2)
        assertEquals(1, requests.get())
        assertTrue(afterRapid1.pendingBackupRequestRetry)
        assertEquals(sha2, afterRapid1.pendingBackupRequestSha256)

        // Rapid mutation #2 still inside cooldown -> snapshot advances to gen3/sha3 while sha2 was pending
        now.addAndGet(1_000L)
        repo.saveAsset(fullSampleAsset("cd-3"))
        val afterRapid2 = CloudBackupLocalStateStore(context).read()
        val sha3 = afterRapid2.lastImportedSha256
        assertNotNull(sha3)
        assertTrue(sha3 != sha2)
        assertEquals(1, requests.get())
        assertTrue(afterRapid2.pendingBackupRequestRetry)
        assertEquals(sha3, afterRapid2.pendingBackupRequestSha256)

        // Older snapshot completion ack must NOT clear newer pending sha3 intent
        CloudBackupLocalStateStore(context).recordBackupRequest(
            requestedAtMillis = now.get(),
            accepted = true,
            detail = "Stale completion for sha2",
            requestedSnapshotSha256 = sha2
        )
        val stillPendingForSha3 = CloudBackupLocalStateStore(context).read()
        assertTrue(stillPendingForSha3.pendingBackupRequestRetry)
        assertEquals(sha3, stillPendingForSha3.pendingBackupRequestSha256)

        // Calling retry inside cooldown still defers safely without losing intent
        assertFalse(manager.retryPendingCloudBackupRequestIfNeeded(repo) { now.get() })
        assertTrue(CloudBackupLocalStateStore(context).read().pendingBackupRequestRetry)

        // Advance past cooldown -> retry submits dataChanged() once and clears sha3 intent
        now.addAndGet(15_000L)
        assertTrue(manager.retryPendingCloudBackupRequestIfNeeded(repo) { now.get() })
        assertEquals(2, requests.get())
        val finalState = CloudBackupLocalStateStore(context).read()
        assertFalse(finalState.pendingBackupRequestRetry)
        assertNull(finalState.pendingBackupRequestSha256)
    }

    @Test
    fun `unchanged BackupAgent pass clears matching pending intent but keeps newer pending snapshot intent`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester { Result.failure(IllegalStateException("Offline")) }
        )
        val repo = createWiredRepository(db, prefs, manager)
        repo.saveAsset(fullSampleAsset("agent-match-1"))
        val diag = manager.authorizeCloudBackupPublication(repo)
        val sha1 = diag.localState.lastImportedSha256!!
        assertTrue(diag.localState.pendingBackupRequestRetry)

        val agent = KeepwiseKeyValueBackupAgent().apply { attachContextForTesting(context) }
        val stateFile = File(context.cacheDir, "kv_match_${System.nanoTime()}.bin").also { tempFiles.add(it) }
        val pfdOld1 = newTempPfd()
        val pfdNew1 = ParcelFileDescriptor.open(stateFile, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE)
        val out1 = RecordingKvBackupOutput()
        agent.performBackup(pfdOld1, out1, pfdNew1)
        pfdOld1.close()
        pfdNew1.close()
        assertEquals(1, out1.writtenEntities.size)
        assertFalse(CloudBackupLocalStateStore(context).read().pendingBackupRequestRetry)

        // Arm pending intent for same sha1 via failed manual requestCloudBackup -> unchanged agent pass clears it cleanly
        assertThrows(IllegalStateException::class.java) {
            runBlocking { manager.requestCloudBackup(repo) }
        }
        assertTrue(CloudBackupLocalStateStore(context).read().pendingBackupRequestRetry)

        val unchangedOut = RecordingKvBackupOutput()
        val pfdOld2 = ParcelFileDescriptor.open(stateFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val pfdNew2 = newTempPfd()
        agent.performBackup(pfdOld2, unchangedOut, pfdNew2)
        pfdOld2.close()
        pfdNew2.close()
        assertTrue(unchangedOut.writtenEntities.isEmpty())
        val afterMatch = CloudBackupLocalStateStore(context).read()
        assertFalse(afterMatch.pendingBackupRequestRetry)
        assertNull(afterMatch.pendingBackupRequestSha256)

        // Arm pending intent tied to a different newer sha -> unchanged pass on older snapshot preserves newer retry
        val newerSha = "f".repeat(64)
        CloudBackupLocalStateStore(context).markBackupRequestDeferred(newerSha, "Newer snapshot pending")
        val pfdOld3 = ParcelFileDescriptor.open(stateFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val pfdNew3 = newTempPfd()
        agent.performBackup(pfdOld3, RecordingKvBackupOutput(), pfdNew3)
        pfdOld3.close()
        pfdNew3.close()
        val afterMismatch = CloudBackupLocalStateStore(context).read()
        assertTrue(afterMismatch.pendingBackupRequestRetry)
        assertEquals(newerSha, afterMismatch.pendingBackupRequestSha256)
        assertTrue(sha1 != newerSha)
    }

    @Test
    fun `restore checkpoint resumes cleanly from AFTER_DB_COMMIT_BEFORE_CHECKPOINT, AFTER_PREFS_BEFORE_ALERTS, and AFTER_ALERTS_BEFORE_COMPLETE`(): Unit = runBlocking {
        val futureExpiryDay = LocalDate.now(ZoneId.systemDefault()).plusDays(14).toEpochDay()
        val futureWarrantyMillis = LocalDate.now(ZoneId.systemDefault()).plusDays(20)
            .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val checkpointAsset = fullSampleAsset("ckpt-asset-1", isArchived = false).copy(
            expiryDateEpochDay = futureExpiryDay,
            warrantyExpiryMillis = futureWarrantyMillis
        )
        val snapshotBytes = CloudBackupSnapshotCodec.encode(
            assets = listOf(checkpointAsset),
            portableSettings = PortableSettingsSnapshot(
                expiryAlertsEnabled = true,
                warrantyAlertsEnabled = true,
                theme = "DARK"
            ),
            generation = 4L,
            intentionallyEmpty = false,
            lineageId = "lin-ckpt-all"
        )

        val stages = listOf(
            RestoreFaultStage.AFTER_DB_COMMIT_BEFORE_CHECKPOINT to RestorePhase.DB_IMPORTING,
            RestoreFaultStage.AFTER_PREFS_BEFORE_ALERTS to RestorePhase.ALERTS_SCHEDULING,
            RestoreFaultStage.AFTER_ALERTS_BEFORE_COMPLETE to RestorePhase.ALERTS_SCHEDULING
        )
        val wm = WorkManager.getInstance(context)

        for ((faultStage, expectedPersistedPhase) in stages) {
            cleanupStorage()
            wm.cancelAllWork().result.get()

            val db = createInMemoryDb()
            val prefs = KeepwisePreferences(context)
            val faultManager = CloudBackupSnapshotManager(
                context = context,
                preferences = prefs,
                restoreStageHook = { stage ->
                    if (stage == faultStage) {
                        throw IllegalStateException("Injected fault at $faultStage")
                    }
                },
                backupRequester = KeyValueBackupRequester { Result.success(Unit) }
            )
            faultManager.snapshotDir
            faultManager.snapshotFile.writeBytes(snapshotBytes)
            val faultRepo = createWiredRepository(db, prefs, faultManager)

            assertThrows(IllegalStateException::class.java) {
                runBlocking { faultManager.reconcileOnStartup(faultRepo) }
            }
            val midState = CloudBackupLocalStateStore(context).read()
            assertEquals("Phase mismatch for $faultStage", expectedPersistedPhase, midState.restorePhase)
            assertTrue(midState.lastRestoreStatus != CloudBackupRestoreStatus.RESTORED_FROM_CLOUD_SNAPSHOT)

            // Resume startup reconciliation without fault -> completes cleanly with no duplication + confirmed alerts
            val resumeManager = CloudBackupSnapshotManager(
                context = context,
                preferences = prefs,
                backupRequester = KeyValueBackupRequester { Result.success(Unit) }
            )
            val resumeRepo = createWiredRepository(db, prefs, resumeManager)
            val diag = resumeManager.reconcileOnStartup(resumeRepo)

            assertEquals(RestorePhase.NONE, diag.localState.restorePhase)
            assertEquals(CloudBackupRestoreStatus.RESTORED_FROM_CLOUD_SNAPSHOT, diag.localState.lastRestoreStatus)
            assertEquals("DARK", prefs.getSnapshot().theme)
            val restoredAssets = resumeRepo.getAllAssetsSnapshot()
            assertEquals("Assets must not duplicate after resuming $faultStage", 1, restoredAssets.size)
            assertEquals("ckpt-asset-1", restoredAssets.single().id)

            val expiryWork = wm.getWorkInfosForUniqueWork(
                ExpiryAlertScheduler.getWorkName("ckpt-asset-1", ExpiryNotificationStage.SEVEN_DAYS)
            ).get()
            val warrantyWork = wm.getWorkInfosForUniqueWork(
                WarrantyAlertScheduler.getWorkName("ckpt-asset-1", WarrantyNotificationStage.WARRANTY_SEVEN_DAYS)
            ).get()
            assertTrue(
                "Expiry alert work missing after resuming $faultStage",
                expiryWork.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
            )
            assertTrue(
                "Warranty alert work missing after resuming $faultStage",
                warrantyWork.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
            )
        }
    }

    @Test
    fun `recovery catches up committed DB asset after atomic replacement failure and tracks single mutationSeq increment`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val requests = AtomicInteger(0)
        val initManager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                requests.incrementAndGet()
                Result.success(Unit)
            }
        )
        val initRepo = createWiredRepository(db, prefs, initManager)
        initRepo.saveAsset(fullSampleAsset("catchup-1"))
        val seqAfterSave = CloudBackupLocalStateStore(context).read().mutationSeq
        assertEquals(1L, seqAfterSave)
        initManager.authorizeCloudBackupPublication(initRepo)
        val seqAfterAuth = CloudBackupLocalStateStore(context).read().mutationSeq
        assertEquals(2L, seqAfterAuth)

        val failingManager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            fileMover = { _, _ -> throw IOException("Disk rename failure") },
            backupRequester = KeyValueBackupRequester {
                requests.incrementAndGet()
                Result.success(Unit)
            }
        )
        val failingRepo = createWiredRepository(db, prefs, failingManager)
        assertThrows(IOException::class.java) {
            runBlocking { failingRepo.saveAsset(fullSampleAsset("catchup-2")) }
        }
        val dirtyState = CloudBackupLocalStateStore(context).read()
        assertEquals(3L, dirtyState.mutationSeq)
        assertTrue(dirtyState.snapshotDirty)
        assertEquals(2, db.assetDao().getAllAssetsSnapshot().size)

        val recoveringManager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                requests.incrementAndGet()
                Result.success(Unit)
            }
        )
        val recoveringRepo = createWiredRepository(db, prefs, recoveringManager)
        val caughtUpDiag = recoveringManager.reconcileOnStartup(recoveringRepo)
        assertFalse(caughtUpDiag.localState.snapshotDirty)
        assertEquals(2, caughtUpDiag.snapshotItemCount)
        assertTrue(requests.get() >= 2)
    }

    @Test
    fun `executeSafeAppStartup and MainActivity handle reconciliation and scheduling failures independently`(): Unit = runBlocking {
        // 1. Both succeed
        var schedCalls = 0
        val okOutcome = executeSafeAppStartup(
            reconcile = {},
            initializeScheduling = { schedCalls += 1 }
        )
        assertTrue(okOutcome.reconciliationSucceeded)
        assertTrue(okOutcome.schedulingSucceeded)
        assertEquals(1, schedCalls)

        // 2. Reconciliation throws -> scheduling is still attempted and succeeds
        schedCalls = 0
        var recFailureRecorded = false
        val recFailOutcome = executeSafeAppStartup(
            reconcile = { throw IllegalStateException("Reconcile boom") },
            initializeScheduling = { schedCalls += 1 },
            onReconciliationFailure = { recFailureRecorded = true }
        )
        assertFalse(recFailOutcome.reconciliationSucceeded)
        assertTrue(recFailureRecorded)
        assertTrue(recFailOutcome.schedulingSucceeded)
        assertEquals(1, schedCalls)

        // 3. Scheduling throws -> reconciliation remains successful and outcome returns cleanly
        var schedFailureRecorded = false
        val schedFailOutcome = executeSafeAppStartup(
            reconcile = {},
            initializeScheduling = { throw IllegalStateException("WorkManager boom") },
            onSchedulingFailure = { schedFailureRecorded = true }
        )
        assertTrue(schedFailOutcome.reconciliationSucceeded)
        assertFalse(schedFailOutcome.schedulingSucceeded)
        assertTrue(schedFailureRecorded)

        // 4. Both throw -> neither conceals the other
        var errA: Throwable? = null
        var errB: Throwable? = null
        val bothFailOutcome = executeSafeAppStartup(
            reconcile = { throw IllegalStateException("Fail A") },
            initializeScheduling = { throw IllegalStateException("Fail B") },
            onReconciliationFailure = { errA = it },
            onSchedulingFailure = { errB = it }
        )
        assertFalse(bothFailOutcome.reconciliationSucceeded)
        assertFalse(bothFailOutcome.schedulingSucceeded)
        assertEquals("Fail A", errA?.message)
        assertEquals("Fail B", errB?.message)

        // 5. Real CloudBackupSnapshotManager records startup error, leaves isStartupReconciliationDone=false, retries cleanly
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val app = context.applicationContext as KeepwiseApplication
        val shouldFailRepo = AtomicBoolean(true)
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val innerRepo = createWiredRepository(db, prefs, manager)
        val flakyRepo = object : AssetRepository by innerRepo {
            override suspend fun getAllAssetsSnapshot(): List<AssetEntity> {
                if (shouldFailRepo.get()) throw IllegalStateException("Simulated transient DB failure")
                return innerRepo.getAllAssetsSnapshot()
            }
        }
        app.overrideContainerForTesting(
            KeepwiseAppContainer(
                context = context,
                repositoryOverride = flakyRepo,
                databaseOverride = db,
                cloudBackupManagerOverride = manager
            ),
            resetBackgroundScheduling = true
        )

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val endTime = System.currentTimeMillis() + 5_000L
        while (!app.backgroundSchedulingInitialized && System.currentTimeMillis() < endTime) {
            ShadowLooper.idleMainLooper()
            delay(25)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("MainActivity must initialize background scheduling despite reconcile failure", app.backgroundSchedulingInitialized)
        assertFalse("Failed reconciliation must stay false for subsequent retry", manager.isStartupReconciliationDone)
        assertNotNull(CloudBackupLocalStateStore(context).read().lastStartupReconciliationError)
        controller.pause().stop().destroy()

        // Retry once DB failure clears -> succeeds cleanly and clears recorded error
        shouldFailRepo.set(false)
        manager.reconcileOnStartup(flakyRepo)
        assertTrue(manager.isStartupReconciliationDone)
        assertNull(CloudBackupLocalStateStore(context).read().lastStartupReconciliationError)
    }

    @Test
    fun `ExpiryReconciliationWorker doWork restores staged cloud backup and confirms scheduling`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val futureExpiryDay = LocalDate.now(ZoneId.systemDefault()).plusDays(10).toEpochDay()
        val asset = fullSampleAsset("worker-restore-1", isArchived = false).copy(
            expiryDateEpochDay = futureExpiryDay
        )
        val snapshotBytes = CloudBackupSnapshotCodec.encode(
            assets = listOf(asset),
            portableSettings = PortableSettingsSnapshot(expiryAlertsEnabled = true),
            generation = 1L,
            intentionallyEmpty = false,
            lineageId = "lin-worker-rec"
        )

        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        manager.snapshotDir
        manager.snapshotFile.writeBytes(snapshotBytes)
        val repo = createWiredRepository(db, prefs, manager)

        val app = context.applicationContext as KeepwiseApplication
        app.overrideContainerForTesting(
            KeepwiseAppContainer(
                context = context,
                repositoryOverride = repo,
                databaseOverride = db,
                cloudBackupManagerOverride = manager
            ),
            resetBackgroundScheduling = true
        )

        val wm = WorkManager.getInstance(context)
        wm.cancelAllWork().result.get()
        val request = OneTimeWorkRequestBuilder<ExpiryReconciliationWorker>().build()
        wm.enqueue(request).result.get()

        withTimeout(15_000L) {
            while (true) {
                ShadowLooper.idleMainLooper()
                val info = wm.getWorkInfoById(request.id).get()
                if (info != null && info.state.isFinished) {
                    assertEquals(WorkInfo.State.SUCCEEDED, info.state)
                    break
                }
                delay(50)
            }
        }

        assertTrue(app.backgroundSchedulingInitialized)
        assertTrue(manager.isStartupReconciliationDone)
        assertEquals(1, repo.getAllAssetsSnapshot().size)
        val periodic = wm.getWorkInfosForUniqueWork(ExpiryAlertScheduler.UNIQUE_PERIODIC_RECONCILIATION).get()
        assertTrue(
            "Worker must schedule periodic reconciliation",
            periodic.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
        )
        val scheduled = wm.getWorkInfosForUniqueWork(
            ExpiryAlertScheduler.getWorkName("worker-restore-1", ExpiryNotificationStage.SEVEN_DAYS)
        ).get()
        assertTrue(scheduled.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING })
    }

    @Test
    fun `minor fixes verify writeAgentState channel position, Room metadata sync recovery, and lock reentrancy`(): Unit = runBlocking {
        // 1. writeAgentState explicitly resets seeked channel position to 0
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val repo = createWiredRepository(db, prefs, manager)
        repo.saveAsset(fullSampleAsset("seek-1"))
        manager.authorizeCloudBackupPublication(repo)

        val seekedFile = File(context.cacheDir, "kv_seek_${System.nanoTime()}.bin").also {
            tempFiles.add(it)
            it.writeBytes(ByteArray(32))
        }
        FileChannel.open(seekedFile.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
            ch.position(20L)
        }
        val oldPfd = newTempPfd()
        val newPfd = ParcelFileDescriptor.open(seekedFile, ParcelFileDescriptor.MODE_READ_WRITE)
        val agent = KeepwiseKeyValueBackupAgent().apply { attachContextForTesting(context) }
        agent.performBackup(oldPfd, RecordingKvBackupOutput(), newPfd)
        oldPfd.close()
        newPfd.close()
        // Repeating with seekedFile as oldState must recognize magic at offset 0 and emit 0 entities
        val oldVerifyPfd = ParcelFileDescriptor.open(seekedFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val newVerifyPfd = newTempPfd()
        val verifyOut = RecordingKvBackupOutput()
        agent.performBackup(oldVerifyPfd, verifyOut, newVerifyPfd)
        oldVerifyPfd.close()
        newVerifyPfd.close()
        assertTrue(verifyOut.writtenEntities.isEmpty())

        // 2. Transient Room metadata save failure marks pendingRoomMetadataSync and repairs automatically on retry
        cleanupStorage()
        val db2 = createInMemoryDb()
        val prefs2 = KeepwisePreferences(context)
        val failMetaSave = AtomicBoolean(true)
        val manager2 = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs2,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val baseRepo = createWiredRepository(db2, prefs2, manager2)
        val flakyMetaRepo = object : AssetRepository by baseRepo {
            override suspend fun saveRecoveryMetadata(metadata: CloudBackupRecoveryMetadataEntity) {
                if (failMetaSave.get()) throw IOException("Transient SQLite busy")
                baseRepo.saveRecoveryMetadata(metadata)
            }
        }
        baseRepo.saveAsset(fullSampleAsset("meta-retry-1"))
        manager2.authorizeCloudBackupPublication(flakyMetaRepo)
        assertTrue(CloudBackupLocalStateStore(context).read().pendingRoomMetadataSync)

        failMetaSave.set(false)
        manager2.syncSnapshotAfterMutation(flakyMetaRepo, markInitialized = true)
        assertFalse(CloudBackupLocalStateStore(context).read().pendingRoomMetadataSync)
        assertNotNull(baseRepo.getRecoveryMetadata())

        // 3. Standalone restoreFromCloudBackup succeeds reentrantly and respects serialization lock
        baseRepo.restoreFromCloudBackup(listOf(fullSampleAsset("cloud-lock-1")), null)
        assertEquals("cloud-lock-1", baseRepo.getAllAssetsSnapshot().single().id)
    }

    @Test
    fun `disableCloudBackupPublication preserves remote backup, blocks retry and agent emissions, and increments generation on re-enable`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val docManager = DocumentStorageManager(context)
        val dataChangedCount = AtomicInteger(0)
        var now = 2_000_000_000L

        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                dataChangedCount.incrementAndGet()
                Result.success(Unit)
            },
            minRequestIntervalMillis = 0L
        )
        val repo = createWiredRepository(db, prefs, manager) { now }
        repo.saveAsset(fullSampleAsset("disable-1"))
        val docBytes = "Important Warranty PDF".toByteArray(Charsets.UTF_8)
        val docSha = docManager.writeVerifiedBytes(docBytes)

        val backupManager = KeepwiseBackupManager(context, repo, docManager)
        val hvBackupFile = File(context.cacheDir, "stage3_2_keep_${System.nanoTime()}.hvbackup").also {
            tempFiles.add(it)
        }
        backupManager.exportToUri(Uri.fromFile(hvBackupFile), "strong-passphrase".toCharArray())
        assertTrue(hvBackupFile.exists() && hvBackupFile.length() > 0L)

        // Authorize cloud backup (gen 1) and run BackupAgent once so agent oldState is populated
        val initialDiag = manager.authorizeCloudBackupPublication(repo) { now }
        assertTrue(initialDiag.localState.cloudPublicationAuthorized)
        assertEquals(1L, initialDiag.snapshotGeneration)
        val lineageBeforeDisable = initialDiag.localState.lineageId
        assertNotNull(lineageBeforeDisable)
        val requestsBeforeDisable = dataChangedCount.get()
        assertEquals(1, requestsBeforeDisable)

        val agent = KeepwiseKeyValueBackupAgent().apply { attachContextForTesting(context) }
        val pfdOld0 = newTempPfd()
        val pfdAgent1 = newTempPfd()
        val out1 = RecordingKvBackupOutput()
        agent.performBackup(pfdOld0, out1, pfdAgent1) { now + 5_000L }
        assertTrue(out1.writtenEntities.containsKey(KeepwiseKeyValueBackupAgent.ENTITY_KEY))
        pfdOld0.close()

        // Disable cloud backup: preserves remote backup (no dataChanged, no -1 entity deletion)
        now += 10_000L
        val disabledDiag = manager.disableCloudBackupPublication(repo) { now }
        assertFalse(disabledDiag.localState.cloudPublicationAuthorized)
        assertFalse(disabledDiag.localState.canPublishToCloud)
        assertEquals(RecoveryLifecycleState.LOCAL_ONLY_UNPUBLISHED, disabledDiag.localState.lifecycleState)
        assertFalse(disabledDiag.localState.pendingBackupRequestRetry)
        assertFalse(disabledDiag.snapshotExists)
        assertEquals(1L, disabledDiag.localState.generation)
        assertEquals(lineageBeforeDisable, disabledDiag.localState.lineageId)
        assertEquals(requestsBeforeDisable, dataChangedCount.get())

        // Retry API refuses to republish when disabled
        assertFalse(manager.retryPendingCloudBackupRequestIfNeeded(repo) { now + 1_000L })
        assertEquals(requestsBeforeDisable, dataChangedCount.get())

        // Simulate process restart via fresh CloudBackupSnapshotManager instance
        val restartedManager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                dataChangedCount.incrementAndGet()
                Result.success(Unit)
            },
            minRequestIntervalMillis = 0L
        )
        val restartedRepo = createWiredRepository(db, prefs, restartedManager) { now + 20_000L }
        val afterRestart = restartedManager.reconcileOnStartup(restartedRepo) { now + 20_000L }
        assertFalse(afterRestart.localState.cloudPublicationAuthorized)
        assertEquals(RecoveryLifecycleState.LOCAL_ONLY_UNPUBLISHED, afterRestart.localState.lifecycleState)
        assertFalse(afterRestart.localState.pendingBackupRequestRetry)
        assertEquals(requestsBeforeDisable, dataChangedCount.get())

        // Invoking BackupAgent while disabled must emit 0 entity headers (no -1 delete!) and keep prior state
        val pfdAgent2 = newTempPfd()
        val disabledAgentOut = RecordingKvBackupOutput()
        agent.performBackup(pfdAgent1, disabledAgentOut, pfdAgent2) { now + 30_000L }
        pfdAgent1.close()
        assertTrue(disabledAgentOut.headerCalls.isEmpty())
        assertTrue(disabledAgentOut.writtenEntities.isEmpty())
        assertEquals(1_699_000_000_000L, repo.getAllAssetsSnapshot().single().createdAtMillis)
        assertTrue(File(context.filesDir, "${DocumentStorageManager.STORAGE_DOCS_DIR}/$docSha").exists())
        assertTrue(hvBackupFile.exists())

        // Re-enable produces strictly monotonic generation (gen + 1 = 2) and submits request
        val reenabledDiag = restartedManager.authorizeCloudBackupPublication(restartedRepo) { now + 40_000L }
        assertTrue(reenabledDiag.localState.cloudPublicationAuthorized)
        assertEquals(RecoveryLifecycleState.ACTIVE_USER_INVENTORY, reenabledDiag.localState.lifecycleState)
        assertEquals(2L, reenabledDiag.snapshotGeneration)
        assertEquals(lineageBeforeDisable, reenabledDiag.localState.lineageId)
        assertTrue(reenabledDiag.snapshotExists)
        assertEquals(requestsBeforeDisable + 1, dataChangedCount.get())

        val pfdAgent3 = newTempPfd()
        val reenabledAgentOut = RecordingKvBackupOutput()
        agent.performBackup(pfdAgent2, reenabledAgentOut, pfdAgent3) { now + 50_000L }
        pfdAgent2.close()
        pfdAgent3.close()
        assertTrue(reenabledAgentOut.writtenEntities.containsKey(KeepwiseKeyValueBackupAgent.ENTITY_KEY))
        val reenabledInspection = CloudBackupSnapshotCodec.decodeAndValidate(
            reenabledAgentOut.writtenEntities.getValue(KeepwiseKeyValueBackupAgent.ENTITY_KEY)
        )
        assertEquals(2L, reenabledInspection.generation)
    }

    @Test
    fun `BackupAgent transport security policy rejects unencrypted, D2D, null, and quota+transport failures while preserving retry for valid CSE`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val allowRequest = AtomicBoolean(true)
        var now = 3_000_000_000L
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                if (allowRequest.get()) Result.success(Unit)
                else Result.failure(IllegalStateException("Temporary Binder error"))
            },
            minRequestIntervalMillis = 0L
        )
        val repo = createWiredRepository(db, prefs, manager) { now }
        repo.saveAsset(fullSampleAsset("transport-1"))
        manager.authorizeCloudBackupPublication(repo) { now }

        // Put a newer mutation while requester temporarily fails so pendingBackupRequestRetry = true
        allowRequest.set(false)
        now += 5_000L
        repo.saveAsset(fullSampleAsset("transport-2"))
        val pendingBeforeAgent = CloudBackupLocalStateStore(context).read()
        assertTrue(pendingBeforeAgent.pendingBackupRequestRetry)
        val pendingSha = pendingBeforeAgent.pendingBackupRequestSha256
        assertNotNull(pendingSha)

        val agent = KeepwiseKeyValueBackupAgent().apply { attachContextForTesting(context) }

        // A. Missing CSE flag (flags = 0) -> blocked, 0 headers, pending retry preserved
        val pfdOldA = newTempPfd()
        val pfdNewA = newTempPfd()
        val outA = RecordingKvBackupOutput(transportFlags = 0)
        agent.performBackup(pfdOldA, outA, pfdNewA) { now + 1_000L }
        assertTrue(outA.headerCalls.isEmpty())
        val stateA = CloudBackupLocalStateStore(context).read()
        assertEquals(false, stateA.lastTransportPolicyAllowed)
        assertEquals(0, stateA.lastBackupTransportFlags)
        assertNotNull(stateA.lastTransportPolicyDetail)
        assertNull(stateA.lastAgentBackupInvokedMillis)
        assertTrue(stateA.pendingBackupRequestRetry)
        assertEquals(pendingSha, stateA.pendingBackupRequestSha256)
        pfdOldA.close()
        pfdNewA.close()

        // B. Direct D2D transfer flag (2) -> blocked, 0 headers
        val pfdOldB = newTempPfd()
        val pfdNewB = newTempPfd()
        val outB = RecordingKvBackupOutput(transportFlags = BackupAgent.FLAG_DEVICE_TO_DEVICE_TRANSFER)
        agent.performBackup(pfdOldB, outB, pfdNewB) { now + 2_000L }
        assertTrue(outB.headerCalls.isEmpty())
        val stateB = CloudBackupLocalStateStore(context).read()
        assertEquals(false, stateB.lastTransportPolicyAllowed)
        assertEquals(BackupAgent.FLAG_DEVICE_TO_DEVICE_TRANSFER, stateB.lastBackupTransportFlags)
        assertTrue(stateB.pendingBackupRequestRetry)
        pfdOldB.close()
        pfdNewB.close()

        // C. CSE + D2D combined (3) -> D2D still blocked!
        val combinedFlags = BackupAgent.FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED or BackupAgent.FLAG_DEVICE_TO_DEVICE_TRANSFER
        val pfdOldC = newTempPfd()
        val pfdNewC = newTempPfd()
        val outC = RecordingKvBackupOutput(transportFlags = combinedFlags)
        agent.performBackup(pfdOldC, outC, pfdNewC) { now + 3_000L }
        assertTrue(outC.headerCalls.isEmpty())
        assertEquals(false, CloudBackupLocalStateStore(context).read().lastTransportPolicyAllowed)
        pfdOldC.close()
        pfdNewC.close()

        // D. Null / unknown transport flags -> fail-closed blocked
        val pfdOldD = newTempPfd()
        val pfdNewD = newTempPfd()
        val outD = RecordingKvBackupOutput(transportFlags = null)
        agent.performBackup(pfdOldD, outD, pfdNewD) { now + 4_000L }
        assertTrue(outD.headerCalls.isEmpty())
        val stateD = CloudBackupLocalStateStore(context).read()
        assertEquals(false, stateD.lastTransportPolicyAllowed)
        assertNull(stateD.lastBackupTransportFlags)
        assertTrue(stateD.pendingBackupRequestRetry)
        pfdOldD.close()
        pfdNewD.close()

        // E. Quota failure combined with transport rejection -> records BOTH transport block and quota error
        val pfdOldE = newTempPfd()
        val pfdNewE = newTempPfd()
        val outQuotaAndBlocked = RecordingKvBackupOutput(quotaBytes = 128L, transportFlags = 0)
        agent.performBackup(pfdOldE, outQuotaAndBlocked, pfdNewE) { now + 5_000L }
        assertTrue(outQuotaAndBlocked.headerCalls.isEmpty())
        val stateE = CloudBackupLocalStateStore(context).read()
        assertEquals(false, stateE.lastTransportPolicyAllowed)
        assertNotNull(stateE.lastQuotaExceededBytes)
        pfdOldE.close()
        pfdNewE.close()

        // F. Retry on valid CSE transport (flags = FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED, sufficient quota) -> succeeds and clears error!
        val pfdOldF = newTempPfd()
        val pfdNewF = newTempPfd()
        val outCse = RecordingKvBackupOutput(
            quotaBytes = 4L * 1024L * 1024L,
            transportFlags = BackupAgent.FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED
        )
        agent.performBackup(pfdOldF, outCse, pfdNewF) { now + 6_000L }
        assertTrue(outCse.writtenEntities.containsKey(KeepwiseKeyValueBackupAgent.ENTITY_KEY))
        val stateF = CloudBackupLocalStateStore(context).read()
        assertEquals(true, stateF.lastTransportPolicyAllowed)
        assertEquals(BackupAgent.FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED, stateF.lastBackupTransportFlags)
        assertNull(stateF.lastTransportPolicyDetail)
        assertNull(stateF.lastQuotaExceededBytes)
        assertNotNull(stateF.lastAgentBackupInvokedMillis)
        assertFalse(stateF.pendingBackupRequestRetry)
        pfdOldF.close()
        pfdNewF.close()
    }

    @Test
    fun `Stage 4 manifest activates KeepwiseKeyValueBackupAgent for v1 5 1 (18) without adding network permissions`(): Unit = runBlocking {
        assertEquals("com.keepwise.app", context.packageName)
        assertTrue("VERSION_CODE should be >= 20", BuildConfig.VERSION_CODE >= 20)
        assertTrue(
            "VERSION_NAME should follow semver",
            BuildConfig.VERSION_NAME.matches(Regex("""^\d+\.\d+\.\d+$"""))
        )

        val appInfo = context.applicationInfo
        assertTrue((appInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP) != 0)
        assertEquals(
            KeepwiseKeyValueBackupAgent::class.java.name,
            appInfo.backupAgentName
        )

        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        assertEquals(BuildConfig.VERSION_CODE.toLong(), pkgInfo.longVersionCode)
        assertEquals(BuildConfig.VERSION_NAME, pkgInfo.versionName)
        val perms = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(perms.contains(Manifest.permission.INTERNET))
        assertTrue(perms.contains(Manifest.permission.ACCESS_NETWORK_STATE))

        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = KeepwisePreferences(context),
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val diagnostics = manager.readDiagnostics()
        assertTrue(diagnostics.manifestBackupEnabled)
        assertFalse(diagnostics.localState.cloudPublicationAuthorized)
    }

    @Test
    fun `Stage 6_1 instrumentation evaluates and logs actual transport flags while disabled, synthetic, missing, blocked, and CSE-allowed without emitting deletion headers`(): Unit = runBlocking {
        val db = createInMemoryDb()
        val prefs = KeepwisePreferences(context)
        val allowRequest = AtomicBoolean(true)
        var now = 4_000_000_000L
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester {
                if (allowRequest.get()) Result.success(Unit)
                else Result.failure(IllegalStateException("Transient failure"))
            },
            minRequestIntervalMillis = 0L
        )
        val repo = createWiredRepository(db, prefs, manager) { now }
        repo.saveAsset(fullSampleAsset("stage61-secret-microwave"))
        val agent = KeepwiseKeyValueBackupAgent().apply { attachContextForTesting(context) }

        // 1. Disabled publication with valid CSE flag -> flags inspected & logged, 0 entities, 0 deletion headers
        ShadowLog.clear()
        val pfdOld1 = newTempPfd()
        val pfdNew1 = newTempPfd()
        val outDisabledCse = RecordingKvBackupOutput(transportFlags = BackupAgent.FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED)
        val diagDisabledCse = agent.performBackup(pfdOld1, outDisabledCse, pfdNew1) { now + 100L }
        pfdOld1.close()
        pfdNew1.close()
        assertTrue(outDisabledCse.headerCalls.isEmpty())
        assertEquals(BackupAgent.FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED, diagDisabledCse.rawTransportFlags)
        assertTrue(diagDisabledCse.cseFlagPresent)
        assertFalse(diagDisabledCse.d2dFlagPresent)
        assertTrue(diagDisabledCse.policyAllowed)
        assertFalse(diagDisabledCse.cloudPublicationAuthorized)
        assertEquals(0, diagDisabledCse.entitiesEmitted)
        assertEquals(0, diagDisabledCse.deletionHeadersEmitted)
        assertEquals("SKIPPED_PUBLICATION_DISABLED", diagDisabledCse.outcome)
        assertNull(CloudBackupLocalStateStore(context).read().lastTransportPolicyAllowed)
        val logs1 = ShadowLog.getLogsForTag(KeepwiseKeyValueBackupAgent.LOG_TAG)
        assertEquals(1, logs1.size)
        assertTrue(logs1.single().msg.contains("flags=1 cse=true d2d=false policyAllowed=true"))
        assertTrue(logs1.single().msg.contains("entities=0 deletionHeaders=0"))
        assertFalse(logs1.single().msg.contains("stage61-secret-microwave"))

        // 2. Disabled publication with rejected D2D / 0 / null flags -> flags evaluated, 0 entities, 0 deletions, prefs untouched
        listOf(
            0 to Pair(false, false),
            BackupAgent.FLAG_DEVICE_TO_DEVICE_TRANSFER to Pair(false, true),
            null to Pair(false, false)
        ).forEach { (flags, expectedBits) ->
            val pOld = newTempPfd()
            val pNew = newTempPfd()
            val out = RecordingKvBackupOutput(transportFlags = flags)
            val rep = agent.performBackup(pOld, out, pNew) { now + 200L }
            pOld.close()
            pNew.close()
            assertTrue(out.headerCalls.isEmpty())
            assertEquals(flags, rep.rawTransportFlags)
            assertEquals(expectedBits.first, rep.cseFlagPresent)
            assertEquals(expectedBits.second, rep.d2dFlagPresent)
            assertFalse(rep.policyAllowed)
            assertEquals(0, rep.entitiesEmitted)
            assertEquals(0, rep.deletionHeadersEmitted)
            assertEquals("SKIPPED_PUBLICATION_DISABLED", rep.outcome)
        }

        // 3. Synthetic demo data present -> fail-closed 0 entities, 0 deletions
        CloudBackupLocalStateStore(context).ensureMutationContextFlags(markInitialized = true, isSyntheticDemo = true)
        val pOldSyn = newTempPfd()
        val pNewSyn = newTempPfd()
        val outSyn = RecordingKvBackupOutput(transportFlags = BackupAgent.FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED)
        val repSyn = agent.performBackup(pOldSyn, outSyn, pNewSyn) { now + 300L }
        pOldSyn.close()
        pNewSyn.close()
        assertTrue(outSyn.headerCalls.isEmpty())
        assertEquals(0, repSyn.entitiesEmitted)
        assertEquals(0, repSyn.deletionHeadersEmitted)
        assertEquals("SKIPPED_SYNTHETIC_DATA", repSyn.outcome)

        // Reset to real non-synthetic inventory, authorize, then remove snapshot file to test missing-snapshot guard
        CloudBackupLocalStateStore(context).clearForTesting()
        val repoClean = createWiredRepository(db, prefs, manager) { now + 400L }
        manager.authorizeCloudBackupPublication(repoClean) { now + 400L }
        assertTrue(manager.snapshotFile.delete())
        val pOldMiss = newTempPfd()
        val pNewMiss = newTempPfd()
        val outMiss = RecordingKvBackupOutput(transportFlags = BackupAgent.FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED)
        val repMiss = agent.performBackup(pOldMiss, outMiss, pNewMiss) { now + 500L }
        pOldMiss.close()
        pNewMiss.close()
        assertTrue(outMiss.headerCalls.isEmpty())
        assertEquals(0, repMiss.entitiesEmitted)
        assertEquals(0, repMiss.deletionHeadersEmitted)
        assertEquals("SKIPPED_SNAPSHOT_MISSING", repMiss.outcome)

        // 4. Recreate snapshot with pending retry armed, then test blocked transport & CSE recovery
        allowRequest.set(false)
        repoClean.saveAsset(fullSampleAsset("stage61-live-item"))
        assertTrue(CloudBackupLocalStateStore(context).read().pendingBackupRequestRetry)

        ShadowLog.clear()
        val pOldBlock = newTempPfd()
        val pNewBlock = newTempPfd()
        val outBlock = RecordingKvBackupOutput(transportFlags = BackupAgent.FLAG_DEVICE_TO_DEVICE_TRANSFER)
        val repBlock = agent.performBackup(pOldBlock, outBlock, pNewBlock) { now + 600L }
        pOldBlock.close()
        pNewBlock.close()
        assertTrue(outBlock.headerCalls.isEmpty())
        assertFalse(repBlock.policyAllowed)
        assertTrue(repBlock.pendingRetryBefore)
        assertTrue(repBlock.pendingRetryAfter)
        assertEquals(0, repBlock.entitiesEmitted)
        assertEquals(0, repBlock.deletionHeadersEmitted)
        assertEquals("BLOCKED_TRANSPORT_POLICY", repBlock.outcome)
        assertTrue(ShadowLog.getLogsForTag(KeepwiseKeyValueBackupAgent.LOG_TAG).single().msg.contains("pendingRetry=true->true"))

        // Allowed CSE transport emits entity and clears matching pending retry
        val okStateFile = File(context.cacheDir, "kv_stage61_state_${System.nanoTime()}.bin").also {
            tempFiles.add(it)
            it.writeBytes(ByteArray(0))
        }
        val pOldOk = newTempPfd()
        val pNewOk = ParcelFileDescriptor.open(okStateFile, ParcelFileDescriptor.MODE_READ_WRITE)
        val outOk = RecordingKvBackupOutput(transportFlags = BackupAgent.FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED)
        val repOk = agent.performBackup(pOldOk, outOk, pNewOk) { now + 700L }
        pOldOk.close()
        pNewOk.close()
        assertTrue(repOk.policyAllowed)
        assertEquals(1, repOk.entitiesEmitted)
        assertEquals(0, repOk.deletionHeadersEmitted)
        assertTrue(repOk.pendingRetryBefore)
        assertFalse(repOk.pendingRetryAfter)
        assertEquals("EMITTED_ENTITY", repOk.outcome)

        // Unchanged snapshot no-op logs 0 entities, 0 deletions
        val pOldNoop = ParcelFileDescriptor.open(okStateFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val pNewNoop = newTempPfd()
        val outNoop = RecordingKvBackupOutput(transportFlags = BackupAgent.FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED)
        val repNoop = agent.performBackup(pOldNoop, outNoop, pNewNoop) { now + 800L }
        pOldNoop.close()
        pNewNoop.close()
        assertTrue(outNoop.headerCalls.isEmpty())
        assertEquals(0, repNoop.entitiesEmitted)
        assertEquals(0, repNoop.deletionHeadersEmitted)
        assertEquals("NOOP_UNCHANGED_SNAPSHOT", repNoop.outcome)
    }
}
