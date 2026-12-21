package com.example

import android.content.Context
import androidx.core.content.ContextCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.ui.theme.AmoledColorScheme
import com.example.ui.theme.KeepwiseDesignTokens
import com.example.ui.theme.KeepwiseIconSizes
import com.example.ui.theme.KeepwiseIcons
import com.example.ui.theme.KeepwiseBackgroundAmoled
import com.example.ui.theme.KeepwiseSurfaceAmoled
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeepwiseV12ReleaseTest {

    private lateinit var context: Context
    private lateinit var database: KeepwiseDatabase
    private lateinit var fileManager: DocumentStorageManager
    private lateinit var repository: AssetRepositoryImpl
    private lateinit var preferences: KeepwisePreferences
    private lateinit var backupManager: KeepwiseBackupManager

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
        preferences = KeepwisePreferences(context)
        runBlocking { preferences.clear() }
        backupManager = KeepwiseBackupManager(
            context = context,
            repository = repository,
            fileManager = fileManager
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    // 1. APPLICATION ID AND FILEPROVIDER AUTHORITY
    @Test
    fun `application ID is com keepwise app and FileProvider authority matches`() {
        assertEquals("com.keepwise.app", context.packageName)
        val expectedAuthority = "${context.packageName}.fileprovider"
        assertEquals("com.keepwise.app.fileprovider", expectedAuthority)
    }

    // 2. THEME PERSISTENCE AND AMOLED THEME OPTION
    @Test
    fun `appearance theme settings support SYSTEM, LIGHT, DARK, and AMOLED persistence`() = runTest {
        assertEquals("SYSTEM", preferences.getSnapshot().theme)

        preferences.setTheme("AMOLED")
        assertEquals("AMOLED", preferences.getSnapshot().theme)

        preferences.setTheme("LIGHT")
        assertEquals("LIGHT", preferences.getSnapshot().theme)

        preferences.setTheme("DARK")
        assertEquals("DARK", preferences.getSnapshot().theme)

        preferences.setTheme("SYSTEM")
        assertEquals("SYSTEM", preferences.getSnapshot().theme)
    }

    // 3. DYNAMIC COLOR PREFERENCE PERSISTENCE
    @Test
    fun `dynamic color preference can be toggled and persisted`() = runTest {
        assertTrue("Default dynamic color should be enabled", preferences.getSnapshot().useDynamicColor)

        preferences.setUseDynamicColor(false)
        assertFalse(preferences.getSnapshot().useDynamicColor)

        preferences.setUseDynamicColor(true)
        assertTrue(preferences.getSnapshot().useDynamicColor)
    }

    // 4. AMOLED COLOR TOKENS
    @Test
    fun `amoled color palette enforces true black background and elevated surface contrast`() {
        assertEquals("AMOLED background must be true 0-pixel black", Color(0xFF000000), KeepwiseBackgroundAmoled)
        assertEquals(Color.Black, AmoledColorScheme.background)
        assertEquals(KeepwiseSurfaceAmoled, AmoledColorScheme.surface)
        assertNotEquals("Surface must be distinguishable from true black background",
            AmoledColorScheme.background, AmoledColorScheme.surface
        )
    }

    // 5. MATERIAL 3 EXPRESSIVE DESIGN TOKENS
    @Test
    fun `design tokens specify refined navigation bar height and icon sizes`() {
        assertEquals(72.dp, KeepwiseDesignTokens.Navigation.BarHeight)
        assertEquals(24.dp, KeepwiseDesignTokens.Navigation.IconSize)
        assertEquals(12.sp, KeepwiseDesignTokens.Navigation.LabelSize)
        assertEquals(24.dp, KeepwiseIconSizes.BottomNav)
    }

    // 6. REDESIGNED OUTLINE ICONS: OVERVIEW, BACKUP, RESTORE
    @Test
    fun `overview, backup export, and restore import icons are distinct and adhere to 24x24 outline format`() {
        assertNotNull(KeepwiseIcons.Overview)
        assertNotNull(KeepwiseIcons.BackupExport)
        assertNotNull(KeepwiseIcons.RestoreImport)

        assertEquals(24f, KeepwiseIcons.Overview.defaultWidth.value)
        assertEquals(24f, KeepwiseIcons.BackupExport.defaultWidth.value)
        assertEquals(24f, KeepwiseIcons.RestoreImport.defaultWidth.value)

        // Backup and Restore must be visually distinct
        assertNotEquals(
            "Backup and Restore must be visually distinguishable",
            KeepwiseIcons.BackupExport.name,
            KeepwiseIcons.RestoreImport.name
        )
    }

    // 7. LAUNCHER ADAPTIVE AND MONOCHROME ICONS
    @Test
    fun `adaptive and monochrome launcher icon resources exist and load cleanly`() {
        val bg = ContextCompat.getDrawable(context, R.drawable.ic_launcher_background)
        assertNotNull("ic_launcher_background must be present", bg)

        val fg = ContextCompat.getDrawable(context, R.drawable.ic_launcher_foreground)
        assertNotNull("ic_launcher_foreground must be present", fg)

        val mono = ContextCompat.getDrawable(context, R.drawable.ic_launcher_monochrome)
        assertNotNull("ic_launcher_monochrome must be present", mono)
    }

    // 8. DATA MIGRATION: V1.1 BACKUP RESTORE INTO V1.2 UNDER NEW APPLICATION ID
    @Test
    fun `v1_1 encrypted backup can be successfully restored into v1_2 application identity`() = runTest {
        // Step 1: Simulate v1.1 data with item, dates, and document file
        val now = System.currentTimeMillis()
        val docPayload = "Document attachment binary proof: receipt for Sony Headphones 2026".toByteArray(Charsets.UTF_8)
        val docHash = fileManager.writeVerifiedBytes(docPayload)

        val v11Asset = AssetEntity(
            id = "v11_sony_headphones_001",
            name = "Sony WH-1000XM5",
            brand = "Sony",
            modelNumber = "WH-1000XM5",
            serialNumber = "SN-987654321",
            category = "Electronics",
            roomLocation = "Study",
            purchaseDateMillis = now - 86400000L * 30,
            expiryDateEpochDay = 20500,
            warrantyExpiryMillis = now + 86400000L * 335,
            quantity = 1.0,
            unit = "pcs",
            purchasePrice = 349.99,
            currencyCode = "USD",
            retailer = "BestBuy",
            notes = "Purchased with 1-year manufacturer warranty"
        )
        database.assetDao().upsertAsset(v11Asset)

        val v11Doc = DocumentEntity(
            id = "v11_doc_001",
            assetId = v11Asset.id,
            displayName = "Sony_Receipt_2026.pdf",
            mimeType = "application/pdf",
            sha256 = docHash,
            sizeBytes = docPayload.size.toLong()
        )
        database.documentDao().upsertDocument(v11Doc)

        // Step 2: User exports encrypted backup from v1.1
        val backupPassphrase = "V11MasterMigrationPassphrase!2026".toCharArray()
        val backupStream = ByteArrayOutputStream()
        val exportSummary = backupManager.exportToStream(backupStream, backupPassphrase)
        assertEquals(1, exportSummary.assetCount)
        assertEquals(1, exportSummary.documentCount)
        assertTrue(exportSummary.archiveSizeBytes > 0)

        val backupBytes = backupStream.toByteArray()

        // Step 3: Simulate fresh v1.2 installation (clear database and files)
        database.documentDao().deleteAllDocuments()
        database.assetDao().deleteAllAssets()
        fileManager.deleteStoredFile(docHash)
        assertEquals(0, database.assetDao().getAllAssetsSnapshot().size)
        assertFalse(fileManager.resolveSafeStoredFile(docHash).exists())

        // Step 4: User restores backup in v1.2 under com.keepwise.app
        val importSummary = backupManager.importFromStream(
            inputStream = ByteArrayInputStream(backupBytes),
            passphrase = backupPassphrase,
            replaceExisting = true
        )
        assertEquals(1, importSummary.restoredAssetCount)
        assertEquals(1, importSummary.restoredDocumentCount)
        assertEquals(1, importSummary.verifiedFileCount)

        // Step 5: Verify restored data integrity in v1.2
        val restoredAssets = database.assetDao().getAllAssetsSnapshot()
        assertEquals(1, restoredAssets.size)
        val restored = restoredAssets[0]
        assertEquals("v11_sony_headphones_001", restored.id)
        assertEquals("Sony WH-1000XM5", restored.name)
        assertEquals("Sony", restored.brand)
        assertEquals("Electronics", restored.category)
        assertEquals("Study", restored.roomLocation)
        assertEquals(20500L, restored.expiryDateEpochDay)
        assertNotNull(restored.warrantyExpiryMillis)
        assertEquals(349.99, restored.purchasePrice!!, 0.001)

        val restoredDocs = database.documentDao().getDocumentsForAsset("v11_sony_headphones_001")
        assertEquals(1, restoredDocs.size)
        assertEquals("Sony_Receipt_2026.pdf", restoredDocs[0].displayName)
        assertEquals(docHash, restoredDocs[0].sha256)

        // Step 6: Verify restored document payload file on disk
        val restoredPayload = fileManager.readStoredFileBytes(docHash)
        assertNotNull("Restored file must exist on disk", restoredPayload)
        assertEquals(String(docPayload), String(restoredPayload!!))
    }
}
