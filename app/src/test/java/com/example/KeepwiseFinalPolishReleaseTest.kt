package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.db.NotificationDispatchEntity
import com.example.data.storage.DocumentStorageManager
import com.example.data.repository.AssetRepositoryImpl
import com.example.ui.dashboard.DashboardTab
import com.example.ui.theme.KeepwiseIconSizes
import com.example.ui.theme.KeepwiseIcons
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.DataInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeepwiseFinalPolishReleaseTest {

    private lateinit var context: Context
    private lateinit var database: KeepwiseDatabase
    private lateinit var fileManager: DocumentStorageManager
    private lateinit var repository: AssetRepositoryImpl

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(
            context,
            KeepwiseDatabase::class.java
        ).allowMainThreadQueries().build()
        fileManager = DocumentStorageManager(context)
        repository = AssetRepositoryImpl(
            databaseProvider = { database },
            fileManager = fileManager
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    // 1. LUCIDE-STYLE OUTLINE ICONS & UNIFORM 24X24 GEOMETRY
    @Test
    fun `lucide outline icon system provides consistent 24x24 icons across entire app`() {
        assertNotNull(KeepwiseIcons.Overview)
        assertEquals(24f, KeepwiseIcons.Overview.defaultWidth.value)
        assertEquals(24f, KeepwiseIcons.Overview.defaultHeight.value)

        assertNotNull(KeepwiseIcons.Items)
        assertNotNull(KeepwiseIcons.Dates)
        assertNotNull(KeepwiseIcons.More)
        assertNotNull(KeepwiseIcons.Add)
        assertNotNull(KeepwiseIcons.Notifications)
        assertNotNull(KeepwiseIcons.Settings)
        assertNotNull(KeepwiseIcons.Documents)
        assertNotNull(KeepwiseIcons.BackupRestore)
        assertNotNull(KeepwiseIcons.BackupExport)
        assertNotNull(KeepwiseIcons.RestoreImport)
        assertNotNull(KeepwiseIcons.AlertWarning)
        assertNotNull(KeepwiseIcons.SuccessCircle)
        assertNotNull(KeepwiseIcons.LocationPin)

        // Category outline icons
        assertEquals(KeepwiseIcons.CategoryPantry, KeepwiseIcons.categoryIconFor("Pantry & Groceries"))
        assertEquals(KeepwiseIcons.CategoryHealth, KeepwiseIcons.categoryIconFor("Health & Medicine"))
        assertEquals(KeepwiseIcons.CategoryBeauty, KeepwiseIcons.categoryIconFor("Cosmetics & Skincare"))
        assertEquals(KeepwiseIcons.CategoryElectronics, KeepwiseIcons.categoryIconFor("Electronics"))
        assertEquals(KeepwiseIcons.CategoryHome, KeepwiseIcons.categoryIconFor("Furniture & Decor"))
        assertEquals(KeepwiseIcons.CategoryTools, KeepwiseIcons.categoryIconFor("Tools & Equipment"))
        assertEquals(KeepwiseIcons.CategoryVehicle, KeepwiseIcons.categoryIconFor("Vehicle"))
        assertEquals(KeepwiseIcons.CategoryJewelry, KeepwiseIcons.categoryIconFor("Jewelry"))
    }

    // 2. BOTTOM NAVIGATION & ICON SIZING SPECIFICATION
    @Test
    fun `bottom navigation structure and sizing adhere to specifications`() {
        assertEquals("Bottom nav must have exactly 4 destinations", 4, DashboardTab.entries.size)
        assertEquals(DashboardTab.OVERVIEW, DashboardTab.entries[0])
        assertEquals(DashboardTab.ITEMS, DashboardTab.entries[1])
        assertEquals(DashboardTab.DATES, DashboardTab.entries[2])
        assertEquals(DashboardTab.MORE, DashboardTab.entries[3])

        assertEquals(24f, KeepwiseIconSizes.BottomNav.value)
        assertEquals(20f, KeepwiseIconSizes.InlineAction.value)
        assertEquals(16f, KeepwiseIconSizes.SmallStatus.value)
    }

    // 3. BACKUP RESTORE OPTION A (ADD/MERGE): RETAINS EXISTING AND ADDS NEW
    @Test
    fun `restoreVaultSnapshot with replaceExisting=false merges new items into existing inventory`() = runTest {
        val now = System.currentTimeMillis()
        val existingAsset = AssetEntity(
            id = "existing_item_1",
            name = "Existing Olive Oil",
            category = "Pantry",
            purchaseDateMillis = now,
            expiryDateEpochDay = 20000
        )
        database.assetDao().upsertAsset(existingAsset)

        val backupAsset = AssetEntity(
            id = "backup_item_2",
            name = "Imported Honey",
            category = "Pantry",
            purchaseDateMillis = now,
            expiryDateEpochDay = 20100
        )

        repository.restoreBackupSnapshot(
            assets = listOf(backupAsset),
            documents = emptyList(),
            replaceExisting = false
        )

        val allAssets = database.assetDao().getAllAssetsSnapshot()
        assertEquals("Both existing and backup items must be present after merge", 2, allAssets.size)
        assertTrue(allAssets.any { it.id == "existing_item_1" })
        assertTrue(allAssets.any { it.id == "backup_item_2" })
    }

    // 4. BACKUP RESTORE OPTION B (REPLACE): CLEARS PREVIOUS ITEMS AND NOTIFICATION DISPATCHES
    @Test
    fun `restoreVaultSnapshot with replaceExisting=true clears previous items and all notification dispatches`() = runTest {
        val now = System.currentTimeMillis()
        val oldAsset = AssetEntity(
            id = "old_item_1",
            name = "Old Milk",
            category = "Pantry",
            purchaseDateMillis = now,
            expiryDateEpochDay = 19500
        )
        database.assetDao().upsertAsset(oldAsset)

        // Seed a dispatch record for the old asset
        val oldDispatch = NotificationDispatchEntity(
            itemId = "old_item_1",
            stage = "SEVEN_DAYS",
            triggerEpochDay = 19493,
            status = "DELIVERED",
            lastAttemptAtMillis = now,
            deliveredAtMillis = now,
            dispatchedAtMillis = now
        )
        database.notificationDispatchDao().insertDispatch(oldDispatch)
        assertTrue(database.notificationDispatchDao().isDelivered("old_item_1", "SEVEN_DAYS", 19493))

        // New backup assets to restore
        val newAsset = AssetEntity(
            id = "new_item_from_backup",
            name = "New Cereal",
            category = "Pantry",
            purchaseDateMillis = now,
            expiryDateEpochDay = 20500
        )

        // Execute replace restore
        repository.restoreBackupSnapshot(
            assets = listOf(newAsset),
            documents = emptyList(),
            replaceExisting = true
        )

        // Verify old asset was removed and only new asset exists
        val allAssets = database.assetDao().getAllAssetsSnapshot()
        assertEquals(1, allAssets.size)
        assertEquals("new_item_from_backup", allAssets[0].id)

        // Verify old dispatch was wiped clean
        assertFalse(
            "Old notification dispatch must be cleared on inventory replacement",
            database.notificationDispatchDao().isDelivered("old_item_1", "SEVEN_DAYS", 19493)
        )
        val dispatches = database.notificationDispatchDao().getDispatchesForItem("old_item_1")
        assertTrue("Dispatch list for replaced items must be empty", dispatches.isEmpty())
    }

    // 5. SECURITY SPECIFICATION: 210,000 PBKDF2 ITERATIONS, HVBAK001 HEADER, AES-256-GCM
    @Test
    fun `backup crypto envelope adheres strictly to HVBAK001 format and 210000 default iterations`() {
        val payload = "Keepwise verified backup test payload".toByteArray(Charsets.UTF_8)
        val passphrase = "SecurePassword123".toCharArray()
        val encrypted = KeepwiseBackupManager.encryptEnvelope(payload, passphrase)

        val stream = DataInputStream(ByteArrayInputStream(encrypted))
        val magic = ByteArray(8).also { stream.readFully(it) }
        assertEquals("HVBAK001", String(magic, Charsets.US_ASCII))

        val version = stream.readByte()
        assertEquals(0x01.toByte(), version)

        val iterations = stream.readInt()
        assertEquals("Default PBKDF2 iterations must strictly be 210,000", 210_000, iterations)

        val salt = ByteArray(16).also { stream.readFully(it) }
        assertEquals(16, salt.size)

        val iv = ByteArray(12).also { stream.readFully(it) }
        assertEquals(12, iv.size)

        // Decrypt envelope and verify round-trip
        val decrypted = KeepwiseBackupManager.decryptEnvelope(encrypted, passphrase)
        assertArrayEquals(payload, decrypted)
    }

    // 6. APPLICATION METADATA PRESERVED UNDER NEW APPLICATION ID
    @Test
    fun `application ID is updated to com keepwise app`() {
        assertEquals("com.keepwise.app", context.packageName)
    }
}
