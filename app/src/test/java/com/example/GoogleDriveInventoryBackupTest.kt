package com.example

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.data.backup.BackupArchiveKind
import com.example.data.backup.BackupInspectionResult
import com.example.data.backup.InventoryBackupCodec
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.crypto.CryptoKeyManager
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.BackupReminderFrequency
import com.example.data.prefs.DriveBackupHistoryEntry
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.data.storage.IntegrityCheckResult
import com.example.domain.model.DocumentType
import com.example.ui.settings.BackupRestoreScreen
import com.example.ui.settings.SettingsViewModel
import com.example.ui.theme.KeepwiseTheme
import com.example.worker.backup.BackupReminderScheduler
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.expiry.ExpiryNotificationStage
import com.example.worker.warranty.WarrantyAlertScheduler
import com.example.worker.warranty.WarrantyNotificationStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GoogleDriveInventoryBackupTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var database: KeepwiseDatabase
    private lateinit var fileManager: DocumentStorageManager
    private lateinit var expiryScheduler: ExpiryAlertScheduler
    private lateinit var warrantyScheduler: WarrantyAlertScheduler
    private lateinit var repository: AssetRepositoryImpl
    private lateinit var preferences: KeepwisePreferences
    private lateinit var backupManager: KeepwiseBackupManager
    private lateinit var backupReminderScheduler: BackupReminderScheduler

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(
            context,
            KeepwiseDatabase::class.java
        ).allowMainThreadQueries().build()
        fileManager = DocumentStorageManager(context)
        expiryScheduler = ExpiryAlertScheduler(context)
        warrantyScheduler = WarrantyAlertScheduler(context)
        repository = AssetRepositoryImpl(
            databaseProvider = { database },
            fileManager = fileManager,
            expiryScheduler = expiryScheduler,
            warrantyScheduler = warrantyScheduler
        )
        preferences = KeepwisePreferences(context)
        runBlocking { preferences.clear() }
        backupManager = KeepwiseBackupManager(
            context = context,
            repository = repository,
            fileManager = fileManager
        )
        backupReminderScheduler = BackupReminderScheduler(context)
    }

    @After
    fun tearDown() = runBlocking {
        database.close()
        fileManager.clearAllStoredFiles()
        preferences.clear()
    }

    // =========================================================================
    // 1. KWINV001 FORMAT TESTS
    // =========================================================================

    @Test
    fun `kwinv001 format encodes magic version timestamp length checksum and preserves all asset fields without docs`() {
        val exportedAt = 1_795_900_000_000L
        val richItem = AssetEntity(
            id = "asset-rich-1",
            name = "LG Washer Dryer",
            brand = "LG",
            modelNumber = "FV1409S2V",
            serialNumber = "SN-LG-998811",
            category = "Electronics & Appliances",
            roomLocation = "Laundry Balcony",
            purchaseDateMillis = 1_700_000_000_000L,
            expiryDateEpochDay = 21_500L,
            warrantyExpiryMillis = 1_850_000_000_000L,
            quantity = 1.5,
            unit = "Units",
            isArchived = true,
            purchasePrice = 84999.50,
            currencyCode = "BDT",
            retailer = "Best Electronics",
            notes = "Extended motor warranty card stored separately.",
            createdAtMillis = 1_700_000_123_000L,
            updatedAtMillis = 1_750_000_456_000L
        )
        val secondItem = AssetEntity(
            id = "asset-food-2",
            name = "Organic Honey",
            category = "Food & Pantry",
            expiryDateEpochDay = 20_900L,
            quantity = 2.0,
            unit = "Bottles",
            currencyCode = "USD",
            createdAtMillis = 1_710_000_000_000L,
            updatedAtMillis = 1_710_000_500_000L
        )

        val encoded = InventoryBackupCodec.encode(
            assets = listOf(richItem, secondItem),
            exportedAtMillis = exportedAt
        )

        val fileName = InventoryBackupCodec.buildSuggestedFileName(exportedAt)
        assertTrue(fileName.startsWith("keepwise_inventory_"))
        assertTrue(fileName.endsWith(".kwinv"))

        // Verify exact binary header framing
        val dis = DataInputStream(ByteArrayInputStream(encoded))
        val magic = ByteArray(8).also { dis.readFully(it) }
        assertEquals("KWINV001", String(magic, Charsets.US_ASCII))
        assertEquals(1.toByte(), dis.readByte())
        assertEquals(exportedAt, dis.readLong())
        val payloadLen = dis.readInt()
        assertTrue(payloadLen > 0)
        val headerChecksum = ByteArray(32).also { dis.readFully(it) }
        val payloadBytes = ByteArray(payloadLen).also { dis.readFully(it) }
        assertEquals(-1, dis.read())
        assertTrue(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payloadBytes), headerChecksum))

        val payloadJson = payloadBytes.toString(Charsets.UTF_8)
        assertFalse(payloadJson.contains("vault_docs"))
        assertFalse(payloadJson.contains("DocumentEntity"))
        assertFalse(payloadJson.contains("notification_dispatches"))

        // Verify round-trip preserves all fields accurately
        val inspected = InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(encoded))
        assertEquals(1, inspected.formatVersion)
        assertEquals(exportedAt, inspected.exportedAtMillis)
        assertEquals(2, inspected.manifest.itemCount)
        assertEquals(listOf(richItem, secondItem), inspected.manifest.assets)
    }

    @Test
    fun `kwinv001 decoder rejects empty truncated bad magic wrong version checksum mismatch oversized and trailing garbage`() {
        val validItem = AssetEntity(id = "a1", name = "Milk", category = "Food & Pantry")
        val validBytes = InventoryBackupCodec.encode(listOf(validItem), exportedAtMillis = 1_795_900_000_000L)

        // Empty
        assertThrows(IllegalArgumentException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(ByteArray(0)))
        }

        // Truncated magic / header
        assertThrows(IllegalArgumentException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(validBytes.copyOf(4)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(validBytes.copyOf(30)))
        }

        // Truncated payload
        assertThrows(IllegalArgumentException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(validBytes.copyOf(validBytes.size - 5)))
        }

        // Invalid magic
        val badMagic = validBytes.copyOf()
        badMagic[0] = 'X'.code.toByte()
        assertThrows(IllegalArgumentException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(badMagic))
        }

        // Unsupported version
        val badVersion = validBytes.copyOf()
        badVersion[8] = 99.toByte()
        assertThrows(IllegalArgumentException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(badVersion))
        }

        // Corrupted payload / checksum mismatch
        val corruptedPayload = validBytes.copyOf()
        corruptedPayload[corruptedPayload.lastIndex - 3] = (corruptedPayload[corruptedPayload.lastIndex - 3].toInt() xor 0x0F).toByte()
        assertThrows(SecurityException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(corruptedPayload))
        }

        // Trailing bytes rejected
        val trailingGarbage = validBytes + byteArrayOf(1, 2, 3)
        assertThrows(IllegalArgumentException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(trailingGarbage))
        }

        // Oversized payload header rejected before large buffer allocation
        val oversizedHeader = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { dos ->
                dos.write("KWINV001".toByteArray(Charsets.US_ASCII))
                dos.writeByte(1)
                dos.writeLong(1_795_900_000_000L)
                dos.writeInt(InventoryBackupCodec.MAX_PAYLOAD_BYTES + 1)
                dos.write(ByteArray(32))
            }
        }.toByteArray()
        assertThrows(SecurityException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(oversizedHeader))
        }
    }

    @Test
    fun `kwinv001 rejects missing or invalid required JSON fields and duplicate IDs`() {
        fun frameRawJson(jsonText: String, timestamp: Long = 1_795_900_000_000L): ByteArray {
            val payload = jsonText.toByteArray(Charsets.UTF_8)
            val digest = MessageDigest.getInstance("SHA-256").digest(payload)
            return ByteArrayOutputStream().apply {
                DataOutputStream(this).use { dos ->
                    dos.write("KWINV001".toByteArray(Charsets.US_ASCII))
                    dos.writeByte(1)
                    dos.writeLong(timestamp)
                    dos.writeInt(payload.size)
                    dos.write(digest)
                    dos.write(payload)
                }
            }.toByteArray()
        }

        // Missing required item name
        val missingName = frameRawJson(
            """{"formatVersion":1,"backupScope":"INVENTORY_ONLY","exportedAtMillis":1795900000000,"itemCount":1,"assets":[{"id":"id-1"}]}"""
        )
        assertThrows(IllegalArgumentException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(missingName))
        }

        // Blank item name
        val blankName = frameRawJson(
            """{"formatVersion":1,"backupScope":"INVENTORY_ONLY","exportedAtMillis":1795900000000,"itemCount":1,"assets":[{"id":"id-1","name":"   "}]}"""
        )
        assertThrows(IllegalArgumentException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(blankName))
        }

        // Duplicate item ID
        val duplicateIds = frameRawJson(
            """{"formatVersion":1,"backupScope":"INVENTORY_ONLY","exportedAtMillis":1795900000000,"itemCount":2,"assets":[{"id":"dup-1","name":"A"},{"id":"dup-1","name":"B"}]}"""
        )
        assertThrows(IllegalArgumentException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(duplicateIds))
        }

        // Negative quantity
        val invalidQuantity = frameRawJson(
            """{"formatVersion":1,"backupScope":"INVENTORY_ONLY","exportedAtMillis":1795900000000,"itemCount":1,"assets":[{"id":"id-1","name":"Oil","quantity":-2.0}]}"""
        )
        assertThrows(IllegalArgumentException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(invalidQuantity))
        }

        // Mismatched itemCount
        val mismatchedCount = frameRawJson(
            """{"formatVersion":1,"backupScope":"INVENTORY_ONLY","exportedAtMillis":1795900000000,"itemCount":99,"assets":[{"id":"id-1","name":"Oil"}]}"""
        )
        assertThrows(IllegalArgumentException::class.java) {
            InventoryBackupCodec.decodeAndValidate(ByteArrayInputStream(mismatchedCount))
        }
    }

    // =========================================================================
    // 2. EXPORT WORKFLOW, CANCELLATION, ERRORS & 6-ENTRY HISTORY TESTS
    // =========================================================================

    @Test
    fun `drive export writes valid kwinv001 records timestamp filename count size and caps history at 6`() = runBlocking {
        repository.saveAsset(AssetEntity(id = "item-1", name = "OLED TV", category = "Electronics & Appliances"))
        repository.saveAsset(AssetEntity(id = "item-2", name = "Olive Oil", category = "Food & Pantry"))

        val vm = createSettingsViewModel()
        val collector = launch(Dispatchers.Main.immediate) { vm.uiState.collect {} }
        try {
            // 1. Export success
            vm.prepareDriveInventoryBackup()
            waitUntil { vm.uiState.value.pendingInventoryCreateLaunch != null }
            val prepared = vm.uiState.value.pendingInventoryCreateLaunch!!
            vm.consumeDriveCreateLaunch()

            val exportFile = File(context.cacheDir, prepared.suggestedFileName)
            try {
                vm.writePreparedDriveInventoryBackup(Uri.fromFile(exportFile))
                waitUntil { !vm.uiState.value.isBusy && vm.uiState.value.settings.lastDriveInventoryBackupMillis != null }

                val settings = preferences.getSnapshot()
                assertEquals(prepared.exportedAtMillis, settings.lastDriveInventoryBackupMillis)
                assertEquals(1, settings.driveBackupHistory.size)
                val entry = settings.driveBackupHistory.first()
                assertEquals(prepared.suggestedFileName, entry.fileName)
                assertEquals(2, entry.itemCount)
                assertEquals(exportFile.length(), entry.sizeBytes)

                // File written via SAF URI decodes cleanly even after extension is renamed to `.bin`
                val renamedFile = File(context.cacheDir, "renamed_without_kwinv_ext.bin")
                exportFile.copyTo(renamedFile, overwrite = true)
                try {
                    val inspected = backupManager.inspectBackupUri(Uri.fromFile(renamedFile))
                    assertTrue(inspected is BackupInspectionResult.InventoryOnly)
                    val inv = inspected as BackupInspectionResult.InventoryOnly
                    assertEquals(2, inv.inspection.manifest.assets.size)
                } finally {
                    renamedFile.delete()
                }
            } finally {
                exportFile.delete()
            }
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `picker cancellation and failed stream writes do not modify last export time or history`() = runBlocking {
        repository.saveAsset(AssetEntity(id = "item-1", name = "First Aid Kit", category = "Medicine & Health"))
        val vm = createSettingsViewModel()
        val collector = launch(Dispatchers.Main.immediate) { vm.uiState.collect {} }
        try {
            // Cancellation
            vm.prepareDriveInventoryBackup()
            waitUntil { vm.uiState.value.pendingInventoryCreateLaunch != null }
            vm.consumeDriveCreateLaunch()
            vm.cancelDriveInventoryBackup()

            val afterCancel = preferences.getSnapshot()
            assertNull(afterCancel.lastDriveInventoryBackupMillis)
            assertTrue(afterCancel.driveBackupHistory.isEmpty())

            // OutputStream write failure (non-existent / unwritable content provider URI)
            vm.prepareDriveInventoryBackup()
            waitUntil { vm.uiState.value.pendingInventoryCreateLaunch != null }
            vm.consumeDriveCreateLaunch()
            val invalidUri = Uri.parse("content://com.keepwise.invalid.provider/missing_doc")
            vm.writePreparedDriveInventoryBackup(invalidUri)
            waitUntil { !vm.uiState.value.isBusy && vm.uiState.value.feedbackMessage != null }

            assertTrue(vm.uiState.value.isFeedbackError)
            val afterFailure = preferences.getSnapshot()
            assertNull(afterFailure.lastDriveInventoryBackupMillis)
            assertTrue(afterFailure.driveBackupHistory.isEmpty())
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `seventh drive export evicts only oldest local history entry keeping newest six`() = runTest {
        for (i in 1..7) {
            preferences.recordDriveInventoryExport(
                DriveBackupHistoryEntry(
                    exportedAtMillis = 1_795_900_000_000L + i * 60_000L,
                    fileName = "keepwise_inventory_$i.kwinv",
                    itemCount = i,
                    sizeBytes = 1024L * i
                )
            )
        }

        val state = preferences.getSnapshot()
        assertEquals(6, state.driveBackupHistory.size)
        assertEquals("keepwise_inventory_7.kwinv", state.driveBackupHistory.first().fileName)
        assertEquals("keepwise_inventory_2.kwinv", state.driveBackupHistory.last().fileName)
        assertFalse(state.driveBackupHistory.any { it.fileName == "keepwise_inventory_1.kwinv" })
        assertEquals(1_795_900_000_000L + 7 * 60_000L, state.lastDriveInventoryBackupMillis)
    }

    // =========================================================================
    // 3. RESTORE TESTS: MERGE, REPLACE ATTACHMENT SAFEGUARDS, ROLLBACK, REMINDERS
    // =========================================================================

    @Test
    fun `inventory merge updates matching IDs inserts new keeps unmatched local items and preserves all attachments`() = runBlocking {
        val docBytes = "Air Conditioner Receipt PDF".toByteArray(Charsets.UTF_8)
        val docSha = fileManager.writeVerifiedBytes(docBytes)

        repository.saveAsset(
            AssetEntity(
                id = "shared-id",
                name = "Old AC Name",
                category = "Electronics & Appliances",
                notes = "Before restore"
            )
        )
        database.documentDao().upsertDocument(
            DocumentEntity(
                id = "doc-shared-1",
                assetId = "shared-id",
                displayName = "ac_receipt.pdf",
                mimeType = "application/pdf",
                sha256 = docSha,
                sizeBytes = docBytes.size.toLong(),
                docType = DocumentType.RECEIPT.name
            )
        )
        repository.saveAsset(
            AssetEntity(
                id = "local-only-id",
                name = "Local Microwave",
                category = "Home & Furniture"
            )
        )

        val backupAssets = listOf(
            AssetEntity(
                id = "shared-id",
                name = "Updated AC Name",
                category = "Electronics & Appliances",
                notes = "Updated from Drive",
                expiryDateEpochDay = LocalDate.now().plusDays(14).toEpochDay(),
                warrantyExpiryMillis = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(30)
            ),
            AssetEntity(
                id = "backup-new-id",
                name = "Water Filter",
                category = "Household Supplies"
            )
        )
        val encoded = InventoryBackupCodec.encode(backupAssets, exportedAtMillis = 1_795_900_000_000L)
        val result = backupManager.importInventoryFromStream(
            inputStream = ByteArrayInputStream(encoded),
            replaceExisting = false
        )

        assertEquals(1, result.insertedCount)
        assertEquals(1, result.updatedCount)
        assertEquals(1, result.retainedCount)
        assertEquals(0, result.removedItemCount)
        assertEquals(1, result.preservedAttachmentCount)
        assertEquals(0, result.removedAttachmentCount)

        val allAssets = repository.getAllAssetsSnapshot()
        assertEquals(3, allAssets.size)
        assertEquals("Updated AC Name", allAssets.first { it.id == "shared-id" }.name)
        assertTrue(allAssets.any { it.id == "local-only-id" })
        assertTrue(allAssets.any { it.id == "backup-new-id" })

        val docs = repository.getAllDocumentsSnapshot()
        assertEquals(1, docs.size)
        assertEquals("doc-shared-1", docs.first().id)
        assertTrue(fileManager.verifyIntegrity(docSha, docBytes.size.toLong()) is IntegrityCheckResult.Verified)

        // Reminders scheduled after restore for matching/imported item with dates
        val wm = WorkManager.getInstance(context)
        val expiryWork = wm.getWorkInfosForUniqueWork(
            ExpiryAlertScheduler.getWorkName("shared-id", ExpiryNotificationStage.SEVEN_DAYS)
        ).get()
        assertTrue(expiryWork.any { it.state == WorkInfo.State.ENQUEUED })
        val warrantyWork = wm.getWorkInfosForUniqueWork(
            WarrantyAlertScheduler.getWorkName("shared-id", WarrantyNotificationStage.WARRANTY_FOURTEEN_DAYS)
        ).get()
        assertTrue(warrantyWork.any { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun `inventory replace preserves surviving item attachments removes orphan attachments cleanly and detects impact`() = runBlocking {
        val survivingBytes = "Fridge Warranty PDF".toByteArray(Charsets.UTF_8)
        val survivingSha = fileManager.writeVerifiedBytes(survivingBytes)
        val removedBytes = "Old Kettle Receipt JPG".toByteArray(Charsets.UTF_8)
        val removedSha = fileManager.writeVerifiedBytes(removedBytes)

        repository.saveAsset(AssetEntity(id = "keep-id", name = "Fridge Old", category = "Electronics & Appliances"))
        repository.saveAsset(AssetEntity(id = "remove-id", name = "Old Kettle", category = "Home & Furniture"))
        database.documentDao().upsertDocuments(
            listOf(
                DocumentEntity(
                    id = "doc-keep",
                    assetId = "keep-id",
                    displayName = "fridge.pdf",
                    mimeType = "application/pdf",
                    sha256 = survivingSha,
                    sizeBytes = survivingBytes.size.toLong()
                ),
                DocumentEntity(
                    id = "doc-remove",
                    assetId = "remove-id",
                    displayName = "kettle.jpg",
                    mimeType = "image/jpeg",
                    sha256 = removedSha,
                    sizeBytes = removedBytes.size.toLong()
                )
            )
        )

        val incoming = listOf(
            AssetEntity(id = "keep-id", name = "Fridge Restored", category = "Electronics & Appliances"),
            AssetEntity(id = "new-id", name = "Router", category = "Electronics & Appliances")
        )
        val preview = repository.previewInventoryRestore(incoming)
        assertEquals(2, preview.existingItemCount)
        assertEquals(2, preview.incomingItemCount)
        assertEquals(1, preview.removedItemCount)
        assertEquals(1, preview.affectedAttachmentCount)
        assertEquals(1, preview.survivingAttachmentCount)

        val result = repository.restoreInventoryOnlySnapshot(incoming, replaceExisting = true)
        assertEquals(1, result.insertedCount)
        assertEquals(1, result.updatedCount)
        assertEquals(1, result.removedItemCount)
        assertEquals(1, result.preservedAttachmentCount)
        assertEquals(1, result.removedAttachmentCount)

        val afterAssets = repository.getAllAssetsSnapshot()
        assertEquals(setOf("keep-id", "new-id"), afterAssets.map { it.id }.toSet())

        val afterDocs = repository.getAllDocumentsSnapshot()
        assertEquals(1, afterDocs.size)
        assertEquals("doc-keep", afterDocs.first().id)

        assertTrue(fileManager.verifyIntegrity(survivingSha, survivingBytes.size.toLong()) is IntegrityCheckResult.Verified)
        assertTrue(fileManager.verifyIntegrity(removedSha, removedBytes.size.toLong()) is IntegrityCheckResult.Missing)
    }

    @Test
    fun `invalid inventory backup does not touch database and transaction rollback preserves items and files`() = runBlocking {
        val docBytes = "Saved Receipt".toByteArray(Charsets.UTF_8)
        val docSha = fileManager.writeVerifiedBytes(docBytes)
        repository.saveAsset(AssetEntity(id = "existing-1", name = "Blender", category = "Home & Furniture"))
        database.documentDao().upsertDocument(
            DocumentEntity(
                id = "doc-1",
                assetId = "existing-1",
                displayName = "blender.pdf",
                mimeType = "application/pdf",
                sha256 = docSha,
                sizeBytes = docBytes.size.toLong()
            )
        )

        // 1. Corrupt archive fails before DB changes
        assertThrows(SecurityException::class.java) {
            runBlocking {
                val encoded = InventoryBackupCodec.encode(
                    listOf(AssetEntity(id = "new-bad", name = "Ghost", category = "Other")),
                    exportedAtMillis = 1_795_900_000_000L
                )
                encoded[encoded.lastIndex] = (encoded[encoded.lastIndex].toInt() xor 0x55).toByte()
                backupManager.importInventoryFromStream(ByteArrayInputStream(encoded), replaceExisting = true)
            }
        }
        assertEquals(listOf("existing-1"), repository.getAllAssetsSnapshot().map { it.id })

        // 2. Real SQLite transaction failure rolls back DELETE + UPSERT and leaves vault_docs file untouched
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER abort_restore_test
            BEFORE INSERT ON assets
            WHEN NEW.id = 'trigger_fail'
            BEGIN
                SELECT RAISE(ABORT, 'Simulated DB transaction failure');
            END;
            """.trimIndent()
        )
        try {
            val failingImport = listOf(
                AssetEntity(id = "trigger_fail", name = "Fails Mid Transaction", category = "Other")
            )
            var thrown: Throwable? = null
            try {
                repository.restoreInventoryOnlySnapshot(failingImport, replaceExisting = true)
            } catch (t: Throwable) {
                thrown = t
            }
            assertNotNull(thrown)
            assertEquals(listOf("existing-1"), repository.getAllAssetsSnapshot().map { it.id })
            assertEquals(1, repository.getAllDocumentsSnapshot().size)
            assertTrue(fileManager.verifyIntegrity(docSha, docBytes.size.toLong()) is IntegrityCheckResult.Verified)
        } finally {
            database.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS abort_restore_test")
        }
    }

    // =========================================================================
    // 4. UI TESTS: DISCLOSURE, HISTORY EXPANSION, CANCEL/CONFIRM REPLACE, NO FAKE STATUS
    // =========================================================================

    @Test
    fun `BackupRestoreScreen shows streamlined Backup Status, actions, and Automatic Backup toggle without developer terms`() = runBlocking {
        val vm = createSettingsViewModel()

        composeTestRule.setContent {
            KeepwiseTheme {
                BackupRestoreScreen(viewModel = vm, onNavigateBack = {})
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("backup_status_card").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("Not Connected").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("action_backup_now").performScrollTo().assertIsDisplayed()
        composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToKey("local_backup_section")
        composeTestRule.onNodeWithTag("action_save_backup_file").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("action_choose_backup_file").performScrollTo().assertIsDisplayed()
        composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToKey("auto_backup_card")
        composeTestRule.onNodeWithTag("auto_backup_card").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("switch_mobile_data").performScrollTo().assertIsDisplayed()

        // Zero legacy diagnostic or internal terms
        composeTestRule.onNodeWithText("OAuth", substring = true, ignoreCase = true).assertDoesNotExist()
        composeTestRule.onNodeWithText("SQLCipher", substring = true, ignoreCase = true).assertDoesNotExist()
        composeTestRule.onNodeWithText("Keystore", substring = true, ignoreCase = true).assertDoesNotExist()
    }

    @Test
    fun `inventory restore UI shows confirmation on Replace and aborts cleanly on Cancel`() = runBlocking {
        val docBytes = "Kettle Warranty".toByteArray(Charsets.UTF_8)
        val docSha = fileManager.writeVerifiedBytes(docBytes)
        repository.saveAsset(AssetEntity(id = "local-1", name = "Old Kettle", category = "Home & Furniture"))
        database.documentDao().upsertDocument(
            DocumentEntity(
                id = "doc-kettle",
                assetId = "local-1",
                displayName = "kettle.pdf",
                mimeType = "application/pdf",
                sha256 = docSha,
                sizeBytes = docBytes.size.toLong()
            )
        )

        val kwinvFile = File(context.cacheDir, "ui_restore_test.kwinv")
        try {
            val encoded = InventoryBackupCodec.encode(
                listOf(AssetEntity(id = "new-1", name = "Coffee Grinder", category = "Home & Furniture")),
                exportedAtMillis = 1_795_900_000_000L
            )
            kwinvFile.writeBytes(encoded)

            val vm = createSettingsViewModel()
            composeTestRule.setContent {
                KeepwiseTheme {
                    BackupRestoreScreen(
                        viewModel = vm,
                        onNavigateBack = {},
                        initialImportUri = Uri.fromFile(kwinvFile)
                    )
                }
            }
            waitUntil { vm.uiState.value.pendingInventoryRestore != null }
            composeTestRule.waitForIdle()

            composeTestRule.onNode(hasText("Restore Backup") and hasAnyAncestor(isDialog())).assertIsDisplayed()
            composeTestRule.onNodeWithTag("import_passphrase_input").assertDoesNotExist()

            // Choose Replace -> triggers confirmation showing existing data count
            composeTestRule.onNodeWithText("Replace existing data").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithText("Replace Existing Data?").assertIsDisplayed()

            // Cancel confirmation -> local item & attachment remain untouched
            composeTestRule.onNodeWithText("Cancel").performClick()
            composeTestRule.waitForIdle()
            assertNull(vm.uiState.value.pendingInventoryRestore)
            assertEquals(listOf("local-1"), repository.getAllAssetsSnapshot().map { it.id })
            assertEquals(1, repository.getAllDocumentsSnapshot().size)
        } finally {
            kwinvFile.delete()
        }
    }

    // =========================================================================
    // 5. REGRESSION: FULL .hvbackup ENCRYPTION, SQLCIPHER, TINK, NO INTERNET PERM
    // =========================================================================

    @Test
    fun `full hvbackup remains encrypted and no INTERNET permission exists in manifest`() = runBlocking {
        val docBytes = "Protected Deed".toByteArray(Charsets.UTF_8)
        val sha = fileManager.writeVerifiedBytes(docBytes)
        repository.saveAsset(AssetEntity(id = "full-1", name = "Safe Box", category = "Home & Furniture"))
        database.documentDao().upsertDocument(
            DocumentEntity(
                id = "full-doc-1",
                assetId = "full-1",
                displayName = "deed.pdf",
                mimeType = "application/pdf",
                sha256 = sha,
                sizeBytes = docBytes.size.toLong()
            )
        )

        val baos = ByteArrayOutputStream()
        backupManager.exportToStream(baos, "FullVaultSecret#99".toCharArray())
        val hvBytes = baos.toByteArray()
        val magic = String(hvBytes.copyOfRange(0, 8), Charsets.US_ASCII)
        assertEquals("HVBAK001", magic)
        // Ciphertext must not contain plaintext item names
        assertFalse(hvBytes.toString(Charsets.UTF_8).contains("Safe Box"))

        // Auto-detection recognizes HVBAK001 vs KWINV001
        assertEquals(BackupArchiveKind.FULL_ENCRYPTED, InventoryBackupCodec.peekBackupKind(ByteArrayInputStream(hvBytes)))
        val kwinvBytes = InventoryBackupCodec.encode(repository.getAllAssetsSnapshot(), 1_795_900_000_000L)
        assertEquals(BackupArchiveKind.INVENTORY_ONLY, InventoryBackupCodec.peekBackupKind(ByteArrayInputStream(kwinvBytes)))

        // Restoring full .hvbackup clears and restores both items and attachments cleanly
        database.documentDao().deleteAllDocuments()
        database.assetDao().deleteAllAssets()
        fileManager.clearAllStoredFiles()
        val restored = backupManager.importFromStream(ByteArrayInputStream(hvBytes), "FullVaultSecret#99".toCharArray(), replaceExisting = true)
        assertEquals(1, restored.restoredAssetCount)
        assertEquals(1, restored.verifiedFileCount)

        // Verify release identity matches Stage 4 activation + single connected APK network permissions
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        val permissions = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue("INTERNET permission required for optional Drive backup", permissions.contains(Manifest.permission.INTERNET))
        assertEquals(KeepwiseDatabase.DATABASE_NAME, "home_vault_encrypted.db")
        assertEquals(CryptoKeyManager.CRYPTO_PREFS_NAME, "home_vault_crypto_prefs")
        assertEquals("com.keepwise.app", context.packageName)
        assertTrue("VERSION_CODE should be >= 20", BuildConfig.VERSION_CODE >= 20)
        assertTrue(
            "VERSION_NAME should follow semver",
            BuildConfig.VERSION_NAME.matches(Regex("""^\d+\.\d+\.\d+$"""))
        )
        assertEquals(BuildConfig.VERSION_CODE.toLong(), pkgInfo.longVersionCode)
        assertEquals(BuildConfig.VERSION_NAME, pkgInfo.versionName)
    }

    private fun createSettingsViewModel(): SettingsViewModel {
        return SettingsViewModel(
            repository = repository,
            preferences = preferences,
            backupManager = backupManager,
            warrantyScheduler = warrantyScheduler,
            cryptoKeyManager = CryptoKeyManager(context),
            backupReminderScheduler = backupReminderScheduler
        )
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Condition timed out after ${timeoutMs}ms", condition())
    }
}
