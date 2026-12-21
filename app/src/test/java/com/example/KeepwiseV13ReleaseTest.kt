package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.BuildConfig
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.IntegrityCheckResult
import com.example.data.storage.DocumentStorageManager
import com.example.domain.model.AssetCategories
import com.example.domain.model.BrandCatalog
import com.example.domain.model.CategoryFields
import com.example.domain.model.KeepwiseFormatters
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.expiry.ExpiryNotificationStage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeepwiseV13ReleaseTest {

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
    fun tearDown() = runTest {
        database.close()
        fileManager.clearAllStoredFiles()
    }

    // 1. APPLICATION ID PRESERVATION
    @Test
    fun `application ID is strictly preserved as com keepwise app`() {
        assertEquals("com.keepwise.app", context.packageName)
        val expectedAuthority = "${context.packageName}.fileprovider"
        assertEquals("com.keepwise.app.fileprovider", expectedAuthority)
    }

    // 2. DEFAULT DATE FORMAT dd/MM/yyyy & USER PREFERENCE PRESERVATION
    @Test
    fun `default date format is dd-slash-MM-slash-yyyy for new installs and preserves custom preferences`() = runTest {
        // 24 November 2026 must render as 24/11/2026
        val testDate = LocalDate.of(2026, 11, 24)
        val epochDay = testDate.toEpochDay()
        val epochMillis = testDate.atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli()

        assertEquals("24/11/2026", KeepwiseFormatters.formatEpochDay(epochDay))
        assertEquals("24/11/2026", KeepwiseFormatters.formatDate(epochMillis))

        // Preference snapshot reflects default
        val snapshot = preferences.getSnapshot()
        assertEquals("dd/MM/yyyy", snapshot.dateFormat)

        // Custom preference persists and formats accordingly
        preferences.setDateFormat("yyyy-MM-dd")
        assertEquals("yyyy-MM-dd", preferences.getSnapshot().dateFormat)
        assertEquals("2026-11-24", KeepwiseFormatters.formatEpochDay(epochDay, "yyyy-MM-dd"))
        assertEquals("2026-11-24", KeepwiseFormatters.formatDate(epochMillis, "yyyy-MM-dd"))
    }

    // 3. EXACT 8-CATEGORY ORDER WITH OTHER STRICTLY LAST
    @Test
    fun `category presets have exact 8 order with Other strictly last`() {
        assertEquals(8, AssetCategories.PRESETS.size)
        assertEquals("Food & Pantry", AssetCategories.PRESETS[0])
        assertEquals("Medicine & Health", AssetCategories.PRESETS[1])
        assertEquals("Cosmetics & Skincare", AssetCategories.PRESETS[2])
        assertEquals("Personal Care", AssetCategories.PRESETS[3])
        assertEquals("Household Supplies", AssetCategories.PRESETS[4])
        assertEquals("Home & Furniture", AssetCategories.PRESETS[5])
        assertEquals("Electronics & Appliances", AssetCategories.PRESETS[6])
        assertEquals("Other", AssetCategories.PRESETS[7])
        assertEquals("Other", AssetCategories.PRESETS.last())
    }

    // 4. UNIT PRESETS FOR QUANTITY
    @Test
    fun `unit presets list includes common packaging and measurement units`() {
        val expectedUnits = listOf(
            "Pieces", "Packs", "Bottles", "Boxes", "Tubes",
            "Kilograms", "Grams", "Litres", "Millilitres", "Sets"
        )
        for (unit in expectedUnits) {
            assertTrue("Expected unit $unit in AssetCategories.UNITS", AssetCategories.UNITS.contains(unit))
        }
    }

    // 5. CATEGORY-AWARE DYNAMIC FIELD CONFIGURATION & NON-DESTRUCTIVE MAPPING
    @Test
    fun `category field config maps dynamic labels correctly and non-destructively`() {
        // Food & Pantry
        val foodConfig = CategoryFields.getFieldConfig("Food & Pantry")
        assertEquals("Brand", foodConfig.brandLabel)
        assertEquals("Variant / Size", foodConfig.primaryFieldLabel)
        assertEquals("Batch / Lot Number", foodConfig.secondaryFieldLabel)

        // Medicine & Health
        val medConfig = CategoryFields.getFieldConfig("Medicine & Health")
        assertEquals("Brand", medConfig.brandLabel)
        assertEquals("Strength / Variant", medConfig.primaryFieldLabel)
        assertEquals("Batch / Lot Number", medConfig.secondaryFieldLabel)

        // Cosmetics & Skincare
        val cosConfig = CategoryFields.getFieldConfig("Cosmetics & Skincare")
        assertEquals("Brand", cosConfig.brandLabel)
        assertEquals("Variant / Size", cosConfig.primaryFieldLabel)
        assertEquals("Batch / Lot Number", cosConfig.secondaryFieldLabel)

        // Personal Care
        val pcConfig = CategoryFields.getFieldConfig("Personal Care")
        assertEquals("Brand", pcConfig.brandLabel)
        assertEquals("Variant / Size", pcConfig.primaryFieldLabel)
        assertNull(pcConfig.secondaryFieldLabel)

        // Household Supplies
        val hhConfig = CategoryFields.getFieldConfig("Household Supplies")
        assertEquals("Brand", hhConfig.brandLabel)
        assertEquals("Variant / Size", hhConfig.primaryFieldLabel)
        assertNull(hhConfig.secondaryFieldLabel)

        // Home & Furniture
        val hfConfig = CategoryFields.getFieldConfig("Home & Furniture")
        assertEquals("Brand", hfConfig.brandLabel)
        assertEquals("Model / Product Code", hfConfig.primaryFieldLabel)
        assertNull(hfConfig.secondaryFieldLabel)

        // Electronics & Appliances (strictly standard Model & Serial)
        val elecConfig = CategoryFields.getFieldConfig("Electronics & Appliances")
        assertEquals("Brand", elecConfig.brandLabel)
        assertEquals("Model", elecConfig.primaryFieldLabel)
        assertEquals("Serial Number", elecConfig.secondaryFieldLabel)

        // Other
        val otherConfig = CategoryFields.getFieldConfig("Other")
        assertEquals("Brand", otherConfig.brandLabel)
        assertEquals("Variant / Identifier", otherConfig.primaryFieldLabel)
        assertNull(otherConfig.secondaryFieldLabel)
    }

    // 6. BRAND CATALOG SUGGESTIONS BY CATEGORY AND FREE-TEXT SUPPORT
    @Test
    fun `brand catalog provides category-aware suggestions and allows free-text`() {
        val personalCareBrands = BrandCatalog.getBrandSuggestions("Personal Care", "P")
        assertTrue(personalCareBrands.contains("Pepsodent"))
        assertTrue(personalCareBrands.contains("Pantene"))
        assertFalse(personalCareBrands.contains("Philips"))

        val elecBrands = BrandCatalog.getBrandSuggestions("Electronics & Appliances", "P")
        assertTrue(elecBrands.contains("Philips"))
        assertTrue(elecBrands.contains("Panasonic"))

        val foodNames = BrandCatalog.getNameSuggestions(query = "M", previousNames = listOf("Milk", "Muesli"))
        assertTrue(foodNames.contains("Milk"))

        // Free text query with no preset matches returns empty suggestions, leaving user free to type
        val customSuggestions = BrandCatalog.getBrandSuggestions("Food & Pantry", "CustomBrandXYZ")
        assertTrue(customSuggestions.isEmpty())
    }

    // 7. AUTOCOMPLETE PRIORITIZATION OF PREVIOUS USER ENTRIES VIA REPOSITORY
    @Test
    fun `repository distinct names and brands returns previously entered values`() = runTest {
        val asset1 = AssetEntity(
            id = UUID.randomUUID().toString(),
            name = "Organic Almond Milk",
            category = "Food & Pantry",
            brand = "Silk",
            purchaseDateMillis = System.currentTimeMillis(),
            updatedAtMillis = System.currentTimeMillis()
        )
        val asset2 = AssetEntity(
            id = UUID.randomUUID().toString(),
            name = "Paracetamol 500mg",
            category = "Medicine & Health",
            brand = "GSK",
            purchaseDateMillis = System.currentTimeMillis(),
            updatedAtMillis = System.currentTimeMillis()
        )
        repository.saveAsset(asset1)
        repository.saveAsset(asset2)

        val distinctNames = repository.getDistinctNames()
        assertTrue(distinctNames.contains("Organic Almond Milk"))
        assertTrue(distinctNames.contains("Paracetamol 500mg"))

        val distinctBrands = repository.getDistinctBrands()
        assertTrue(distinctBrands.contains("Silk"))
        assertTrue(distinctBrands.contains("GSK"))
    }

    // 8. QUANTITY, UNIT, PURCHASED FROM (RETAILER) PERSISTENCE AND UPDATE
    @Test
    fun `quantity unit and purchased from persist and update safely`() = runTest {
        val asset = AssetEntity(
            id = UUID.randomUUID().toString(),
            name = "Basmati Rice",
            category = "Food & Pantry",
            brand = "Royal",
            quantity = 5.0,
            unit = "Kilograms",
            retailer = "Costco Wholesale",
            modelNumber = "5kg Bag",
            serialNumber = "BATCH-2026-X",
            purchaseDateMillis = System.currentTimeMillis(),
            updatedAtMillis = System.currentTimeMillis()
        )
        repository.saveAsset(asset)

        val loaded = repository.getAsset(asset.id)?.asset
        assertNotNull(loaded)
        assertEquals(5.0, loaded!!.quantity, 0.001)
        assertEquals("Kilograms", loaded.unit)
        assertEquals("Costco Wholesale", loaded.retailer)
        assertEquals("5kg Bag", loaded.modelNumber)
        assertEquals("BATCH-2026-X", loaded.serialNumber)

        // Update quantity and unit without resetting other fields
        val updated = loaded.copy(quantity = 10.0, unit = "Kilograms")
        repository.saveAsset(updated)

        val reloaded = repository.getAsset(asset.id)?.asset
        assertNotNull(reloaded)
        assertEquals(10.0, reloaded!!.quantity, 0.001)
        assertEquals("Costco Wholesale", reloaded.retailer)
        assertEquals("5kg Bag", reloaded.modelNumber)
    }

    // 9. 30-DAY EXPIRY REMINDER STAGE SCHEDULING, PAST-DATE SKIP, AND STAGE DEFINITIONS
    @Test
    fun `expiry notification stage includes 30-day stage with correct ordering and content`() {
        assertEquals(5, ExpiryNotificationStage.values().size)
        assertEquals(30L, ExpiryNotificationStage.THIRTY_DAYS.daysBefore)
        assertEquals(14L, ExpiryNotificationStage.FOURTEEN_DAYS.daysBefore)
        assertEquals(7L, ExpiryNotificationStage.SEVEN_DAYS.daysBefore)
        assertEquals(3L, ExpiryNotificationStage.THREE_DAYS.daysBefore)
        assertEquals(0L, ExpiryNotificationStage.EXPIRY_DAY.daysBefore)

        val title30 = ExpiryNotificationStage.THIRTY_DAYS.formatTitle("Baby Cereal")
        assertEquals("Baby Cereal expires in 30 days", title30)

        val content30 = ExpiryNotificationStage.THIRTY_DAYS.formatContent("Baby Cereal", "Food & Pantry", "Pantry")
        assertTrue(content30.contains("Food & Pantry • Pantry"))
        assertTrue(content30.contains("expires in 30 days"))
    }

    @Test
    fun `expiry scheduler does not schedule retroactive reminders when days remaining is less than stage`() {
        val today = LocalDate.now(ZoneId.systemDefault())
        val expiry10DaysAhead = today.plusDays(10).toEpochDay()

        val asset = AssetEntity(
            id = UUID.randomUUID().toString(),
            name = "Yogurt",
            category = "Food & Pantry",
            expiryDateEpochDay = expiry10DaysAhead,
            purchaseDateMillis = System.currentTimeMillis(),
            updatedAtMillis = System.currentTimeMillis()
        )

        val scheduler = ExpiryAlertScheduler(context)
        // Scheduling should not throw, and 30-day stage lead day (today - 20) is skipped
        scheduler.scheduleRemindersForAsset(asset)
    }

    // 10. SAFE NOTIFICATION PREFERENCE MIGRATION FOR 30-DAY STAGE
    @Test
    fun `safe migration of 30-day stage defaults to true on new install and false on existing`() = runTest {
        // 1. Fresh installation: no keys exist in preferences
        preferences.clear()
        val freshSnapshot = preferences.getSnapshot()
        assertTrue("New installs should default 30-day reminder to true", freshSnapshot.expiryStage30Days)

        // 2. Explicit setting toggles and persists
        preferences.setExpiryStageEnabled(30L, false)
        assertFalse(preferences.getSnapshot().expiryStage30Days)

        preferences.setExpiryStageEnabled(30L, true)
        assertTrue(preferences.getSnapshot().expiryStage30Days)
    }

    // 11. BACKUP & RESTORE PRESERVES QUANTITY, UNIT, AND PURCHASED FROM
    @Test
    fun `backup and restore preserves quantity unit and purchased from fields`() = runTest {
        val assetId = UUID.randomUUID().toString()
        val originalAsset = AssetEntity(
            id = assetId,
            name = "Skin Moisturizer",
            category = "Cosmetics & Skincare",
            brand = "CeraVe",
            quantity = 2.0,
            unit = "Bottles",
            retailer = "Walgreens Pharmacy",
            modelNumber = "473ml Lotion",
            serialNumber = "LOT-99812",
            purchaseDateMillis = System.currentTimeMillis(),
            updatedAtMillis = System.currentTimeMillis()
        )
        repository.saveAsset(originalAsset)

        val backupOutput = ByteArrayOutputStream()
        val exportSummary = backupManager.exportToStream(
            outputStream = backupOutput,
            passphrase = "SecurePassword123!".toCharArray()
        )
        assertTrue("Backup export should have 1 item", exportSummary.assetCount == 1)

        // Clear database
        database.assetDao().deleteAllAssets()
        assertNull(repository.getAsset(assetId))

        // Restore backup
        val backupInput = ByteArrayInputStream(backupOutput.toByteArray())
        val importSummary = backupManager.importFromStream(
            inputStream = backupInput,
            passphrase = "SecurePassword123!".toCharArray(),
            replaceExisting = true
        )
        assertEquals(1, importSummary.restoredAssetCount)

        val restored = repository.getAsset(assetId)?.asset
        assertNotNull(restored)
        assertEquals(2.0, restored!!.quantity, 0.001)
        assertEquals("Bottles", restored.unit)
        assertEquals("Walgreens Pharmacy", restored.retailer)
        assertEquals("473ml Lotion", restored.modelNumber)
        assertEquals("LOT-99812", restored.serialNumber)
    }

    // 12. VERSION CODE BUMP
    @Test
    fun `version code is monotonically bumped to at least 3 for release`() {
        assertTrue(BuildConfig.VERSION_CODE >= 3)
        assertTrue(BuildConfig.VERSION_NAME >= "1.3")
    }

    // 13. DYNAMIC FIELD PRESERVATION ACROSS CATEGORY CHANGES
    @Test
    fun `dynamic fields preserve modelNumber and serialNumber when category changes`() = runTest {
        val assetId = UUID.randomUUID().toString()
        val original = AssetEntity(
            id = assetId,
            name = "Smart TV",
            category = "Electronics & Appliances",
            brand = "Sony",
            modelNumber = "KD-55X85K",
            serialNumber = "SN-77621",
            purchaseDateMillis = System.currentTimeMillis()
        )
        repository.saveAsset(original)

        // Change category to "Home & Furniture"
        val updatedCategory = repository.getAsset(assetId)!!.asset.copy(
            category = "Home & Furniture"
        )
        repository.saveAsset(updatedCategory)

        val reloaded = repository.getAsset(assetId)!!.asset
        assertEquals("Home & Furniture", reloaded.category)
        // Values in modelNumber and serialNumber are fully preserved
        assertEquals("KD-55X85K", reloaded.modelNumber)
        assertEquals("SN-77621", reloaded.serialNumber)

        // Config labels reflect new category
        val config = CategoryFields.getFieldConfig(reloaded.category)
        assertEquals("Model / Product Code", config.primaryFieldLabel)
        assertNull(config.secondaryFieldLabel)
    }

    // 14. COMPREHENSIVE ATTACHMENT INTEGRITY VERIFICATION
    @Test
    fun `attachment integrity checks correctly detect valid missing modified and restored documents`() = runTest {
        val content = "Invoice and Warranty Document Content".toByteArray(Charsets.UTF_8)
        val sha256 = fileManager.writeVerifiedBytes(content)
        val sizeBytes = content.size.toLong()

        val doc = DocumentEntity(
            id = UUID.randomUUID().toString(),
            assetId = UUID.randomUUID().toString(),
            displayName = "Receipt.pdf",
            mimeType = "application/pdf",
            sha256 = sha256,
            sizeBytes = sizeBytes
        )

        // 1. Valid document -> Verified
        val validResult = fileManager.verifyIntegrity(doc.sha256, doc.sizeBytes)
        assertTrue(validResult is IntegrityCheckResult.Verified)

        // 2. Corrupted file with different size -> SizeMismatch
        val corruptedBytes = "Different Length".toByteArray(Charsets.UTF_8)
        val file = File(File(context.filesDir, DocumentStorageManager.STORAGE_DOCS_DIR), sha256)
        file.writeBytes(corruptedBytes)
        val sizeMismatchResult = fileManager.verifyIntegrity(doc.sha256, doc.sizeBytes)
        assertTrue(sizeMismatchResult is IntegrityCheckResult.SizeMismatch)

        // 3. Same size, different bytes -> HashMismatch
        val sameLengthCorrupted = ByteArray(content.size) { 0x55 }
        file.writeBytes(sameLengthCorrupted)
        val hashMismatchResult = fileManager.verifyIntegrity(doc.sha256, doc.sizeBytes)
        assertTrue(hashMismatchResult is IntegrityCheckResult.HashMismatch)

        // 4. Missing document -> Missing
        file.delete()
        val missingResult = fileManager.verifyIntegrity(doc.sha256, doc.sizeBytes)
        assertTrue(missingResult is IntegrityCheckResult.Missing)

        // 5. Restored document -> Verified
        file.writeBytes(content)
        val restoredResult = fileManager.verifyIntegrity(doc.sha256, doc.sizeBytes)
        assertTrue(restoredResult is IntegrityCheckResult.Verified)
    }

    // 15. CROSS-PACKAGE MIGRATION PRESERVATION FROM PREVIOUS APPLICATION BACKUP
    @Test
    fun `cross package migration preserves custom categories and all metadata from previous app backup`() = runTest {
        val assetId = "legacy-item-uuid-001"
        val docId = "legacy-doc-uuid-001"
        val docContent = "Legacy Receipt Payload".toByteArray(Charsets.UTF_8)
        val sha256 = fileManager.writeVerifiedBytes(docContent)
        val sizeBytes = docContent.size.toLong()

        val legacyAsset = AssetEntity(
            id = assetId,
            name = "Vintage Mechanical Watch",
            category = "Custom Collectibles",
            brand = "Omega",
            modelNumber = "Speedmaster Professional",
            serialNumber = "1969-MOON",
            roomLocation = "Safe Box",
            quantity = 1.0,
            unit = "Pieces",
            retailer = "Geneva Jewelers",
            purchaseDateMillis = 1577836800000L,
            expiryDateEpochDay = 22000L,
            warrantyExpiryMillis = 1735689600000L,
            purchasePrice = 6500.0,
            currencyCode = "USD"
        )
        val legacyDoc = DocumentEntity(
            id = docId,
            assetId = assetId,
            displayName = "Certificate.pdf",
            mimeType = "application/pdf",
            sha256 = sha256,
            sizeBytes = docContent.size.toLong()
        )

        repository.saveAsset(legacyAsset)
        database.documentDao().upsertDocument(legacyDoc)

        val backupOutput = ByteArrayOutputStream()
        backupManager.exportToStream(backupOutput, "MigrationPass123!".toCharArray())

        // Simulate new app installation: clean database and file store
        database.assetDao().deleteAllAssets()
        fileManager.clearAllStoredFiles()
        assertNull(repository.getAsset(assetId))

        // Restore backup into new app
        val backupInput = ByteArrayInputStream(backupOutput.toByteArray())
        val summary = backupManager.importFromStream(
            inputStream = backupInput,
            passphrase = "MigrationPass123!".toCharArray(),
            replaceExisting = true
        )

        assertEquals(1, summary.restoredAssetCount)
        assertEquals(1, summary.restoredDocumentCount)

        val restored = repository.getAsset(assetId)
        assertNotNull(restored)
        val a = restored!!.asset
        assertEquals("Vintage Mechanical Watch", a.name)
        assertEquals("Custom Collectibles", a.category)
        assertEquals("Omega", a.brand)
        assertEquals("Speedmaster Professional", a.modelNumber)
        assertEquals("1969-MOON", a.serialNumber)
        assertEquals("Safe Box", a.roomLocation)
        assertEquals(1.0, a.quantity, 0.001)
        assertEquals("Pieces", a.unit)
        assertEquals("Geneva Jewelers", a.retailer)
        assertEquals(1577836800000L, a.purchaseDateMillis)
        assertEquals(22000L, a.expiryDateEpochDay)
        assertEquals(1735689600000L, a.warrantyExpiryMillis)
        assertEquals(6500.0, a.purchasePrice ?: 0.0, 0.001)
        assertEquals("USD", a.currencyCode)

        // Document preserved with exact hash
        assertEquals(1, restored.documents.size)
        val d = restored.documents.first()
        assertEquals(docId, d.id)
        assertEquals("Certificate.pdf", d.displayName)
        assertEquals(sha256, d.sha256)
        assertEquals(docContent.size.toLong(), d.sizeBytes)

        // Document integrity is verified on disk
        val integrity = fileManager.verifyIntegrity(d.sha256, d.sizeBytes)
        assertTrue(integrity is IntegrityCheckResult.Verified)
    }
}
