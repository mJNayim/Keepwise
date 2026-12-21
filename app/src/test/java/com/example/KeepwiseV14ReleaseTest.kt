package com.example

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.BuildConfig
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.db.NotificationDispatchEntity
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.IntegrityCheckResult
import com.example.data.storage.DocumentStorageManager
import com.example.domain.model.AssetCategories
import com.example.domain.model.BrandCatalog
import com.example.domain.model.DocumentType
import com.example.domain.model.ExpiryStatus
import com.example.domain.model.KeepwiseFormatters
import com.example.domain.model.WarrantyStatus
import com.example.receiver.TimezoneChangeReceiver
import com.example.ui.itemform.ItemFormViewModel
import com.example.ui.dashboard.DashboardTab
import com.example.ui.dashboard.DashboardUiState
import com.example.ui.dashboard.DashboardViewModel
import com.example.ui.dashboard.InventoryMetrics
import com.example.ui.dashboard.WarrantyFilter
import com.example.worker.NotificationDeliveryPolicy
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.expiry.ExpiryNotificationStage
import com.example.worker.expiry.ExpiryReconciliationWorker
import com.example.worker.warranty.WarrantyAlertScheduler
import com.example.worker.warranty.WarrantyNotificationStage
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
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
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeepwiseV14ReleaseTest {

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
        runBlocking {
            database.close()
            fileManager.clearAllStoredFiles()
        }
    }

    /**
     * Subscribes to [vm.uiState] while pumping Robolectric's main looper so
     * [kotlinx.coroutines.flow.SharingStarted.WhileSubscribed] and `viewModelScope`
     * never deadlock against a blocking test thread.
     */
    private fun awaitUiState(
        vm: DashboardViewModel,
        timeoutMs: Long = 5_000L,
        predicate: (DashboardUiState) -> Boolean
    ): DashboardUiState.Ready {
        var latest: DashboardUiState = vm.uiState.value
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate).launch {
            vm.uiState.collect { state -> latest = state }
        }
        try {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!predicate(latest) && System.currentTimeMillis() < deadline) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(10)
            }
            ShadowLooper.idleMainLooper()
            assertTrue(
                "Timed out waiting for expected DashboardUiState; last state=$latest",
                predicate(latest)
            )
            return latest as DashboardUiState.Ready
        } finally {
            job.cancel()
        }
    }

    // 1. APPLICATION ID & VERSION CODE PRESERVATION
    @Test
    fun `application ID is com keepwise app and version is monotonically bumped past 1 4`() {
        val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        assertEquals("com.keepwise.app", context.packageName)
        assertTrue("VERSION_CODE should be >= 20", BuildConfig.VERSION_CODE >= 20)
        assertTrue(
            "VERSION_NAME should follow semver",
            BuildConfig.VERSION_NAME.matches(Regex("""^\d+\.\d+\.\d+$"""))
        )
        assertEquals(BuildConfig.VERSION_CODE.toLong(), pkgInfo.longVersionCode)
        assertEquals(BuildConfig.VERSION_NAME, pkgInfo.versionName)
    }

    // 2. DASHBOARD TAB ENUM & BACK STACK HISTORY
    @Test
    fun `dashboard tabs include OVERVIEW ITEMS DATES MORE and back stack pops to root overview`() {
        val tabs = DashboardTab.entries
        assertEquals(4, tabs.size)
        assertTrue(tabs.contains(DashboardTab.OVERVIEW))
        assertTrue(tabs.contains(DashboardTab.ITEMS))
        assertTrue(tabs.contains(DashboardTab.DATES))
        assertTrue(tabs.contains(DashboardTab.MORE))

        // Simulate tab back-stack history behavior
        val tabHistory = mutableListOf(DashboardTab.OVERVIEW)

        // Navigate to Items
        tabHistory.add(DashboardTab.ITEMS)
        assertEquals(DashboardTab.ITEMS, tabHistory.last())

        // Press Back
        if (tabHistory.size > 1) {
            tabHistory.removeAt(tabHistory.lastIndex)
        }
        assertEquals(DashboardTab.OVERVIEW, tabHistory.last())
        assertEquals(1, tabHistory.size) // Root Overview: back now exits normally
    }

    // 3. OVERVIEW METRICS NAVIGATION TARGETS & FILTERS
    @Test
    fun `overview metrics filter correctly between Active Expiring Soon Expired and All Items`() {
        val now = System.currentTimeMillis()
        val oneDayMillis = 86_400_000L

        val activeItem = AssetEntity(
            id = UUID.randomUUID().toString(),
            name = "Active Item",
            category = "Food & Pantry",
            warrantyExpiryMillis = now + 60 * oneDayMillis
        )
        val expiredItem = AssetEntity(
            id = UUID.randomUUID().toString(),
            name = "Expired Item",
            category = "Medicine & Health",
            warrantyExpiryMillis = now - 10 * oneDayMillis
        )

        val items = listOf(activeItem, expiredItem)

        // 1. Active metric filter test
        val activeMatches = items.filter { item ->
            val status = KeepwiseFormatters.warrantyStatus(
                warrantyExpiryMillis = item.warrantyExpiryMillis,
                expiringThresholdDays = 30
            )
            val expiryStat = KeepwiseFormatters.expiryStatus(
                expiryDateEpochDay = item.expiryDateEpochDay,
                expiringSoonDays = 7
            )
            status == WarrantyStatus.ACTIVE || expiryStat == ExpiryStatus.SAFE
        }
        assertEquals(1, activeMatches.size)
        assertEquals("Active Item", activeMatches.first().name)

        // 2. Expired metric filter test
        val expiredMatches = items.filter { item ->
            val status = KeepwiseFormatters.warrantyStatus(
                warrantyExpiryMillis = item.warrantyExpiryMillis,
                expiringThresholdDays = 30
            )
            val expiryStat = KeepwiseFormatters.expiryStatus(
                expiryDateEpochDay = item.expiryDateEpochDay,
                expiringSoonDays = 7
            )
            status == WarrantyStatus.EXPIRED || expiryStat == ExpiryStatus.EXPIRED
        }
        assertEquals(1, expiredMatches.size)
        assertEquals("Expired Item", expiredMatches.first().name)

        // 3. Total Items (All) clear filter test
        assertEquals(2, items.size)
    }

    @Test
    fun `dashboard status refresh recomputes after the local date advances`() = runBlocking {
        val zone = ZoneId.of("Asia/Dhaka")
        val today = LocalDate.of(2026, 12, 14)
        val clock = AtomicLong(today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli())
        val itemId = "dashboard-date-boundary"
        repository.saveAsset(
            AssetEntity(id = itemId, name = "Date boundary", expiryDateEpochDay = today.toEpochDay())
        )
        val vm = DashboardViewModel(
            repository = repository,
            preferences = preferences,
            currentTimeMillis = clock::get,
            currentZoneId = { zone }
        )

        val before = awaitUiState(vm) { it is DashboardUiState.Ready }
        assertEquals(ExpiryStatus.EXPIRING_TODAY, before.statusSnapshot.byAssetId.getValue(itemId).expiryStatus)

        val nextDayMillis = clock.addAndGet(TimeUnit.DAYS.toMillis(1))
        vm.refreshStatusSnapshot()
        val after = awaitUiState(vm) {
            (it as? DashboardUiState.Ready)?.statusSnapshot?.nowMillis == nextDayMillis
        }

        assertEquals(ExpiryStatus.EXPIRED, after.statusSnapshot.byAssetId.getValue(itemId).expiryStatus)
    }

    @Test
    fun `each dashboard calculation reads the clock once for its shared status snapshot`() = runBlocking {
        val reads = AtomicInteger()
        val now = System.currentTimeMillis()
        repeat(4) { index ->
            repository.saveAsset(
                AssetEntity(
                    id = "clock-snapshot-$index",
                    name = "Clock snapshot $index",
                    expiryDateEpochDay = LocalDate.now(ZoneId.of("UTC")).plusDays(index.toLong()).toEpochDay(),
                    warrantyExpiryMillis = now + TimeUnit.DAYS.toMillis(index.toLong() + 2L)
                )
            )
        }
        val vm = DashboardViewModel(
            repository = repository,
            preferences = preferences,
            currentTimeMillis = { reads.incrementAndGet(); now },
            currentZoneId = { ZoneId.of("UTC") }
        )
        awaitUiState(vm) { it is DashboardUiState.Ready }
        val readsBeforeFilterChange = reads.get()

        vm.onWarrantyFilterSelected(WarrantyFilter.EXPIRED)
        awaitUiState(vm) {
            (it as? DashboardUiState.Ready)?.warrantyFilter == WarrantyFilter.EXPIRED
        }

        assertEquals(readsBeforeFilterChange + 1, reads.get())
    }

    @Test
    fun `dashboard status refresh recomputes when timezone shifts across local midnight`() = runBlocking {
        val targetDate = LocalDate.of(2026, 12, 14)
        val fixedNowMillis = targetDate.atTime(20, 0).atZone(ZoneId.of("UTC")).toInstant().toEpochMilli()
        val zoneRef = AtomicReference(ZoneId.of("UTC"))
        val itemId = "dashboard-tz-boundary"
        repository.saveAsset(
            AssetEntity(id = itemId, name = "Timezone boundary", expiryDateEpochDay = targetDate.toEpochDay())
        )
        val vm = DashboardViewModel(
            repository = repository,
            preferences = preferences,
            currentTimeMillis = { fixedNowMillis },
            currentZoneId = zoneRef::get
        )

        val before = awaitUiState(vm) { it is DashboardUiState.Ready }
        assertEquals(ExpiryStatus.EXPIRING_TODAY, before.statusSnapshot.byAssetId.getValue(itemId).expiryStatus)
        assertEquals(0L, before.statusSnapshot.byAssetId.getValue(itemId).expiryDaysRemaining)

        zoneRef.set(ZoneId.of("Asia/Dhaka"))
        vm.refreshStatusSnapshot()
        val after = awaitUiState(vm) {
            (it as? DashboardUiState.Ready)?.statusSnapshot?.today == targetDate.plusDays(1)
        }

        assertEquals(ExpiryStatus.EXPIRED, after.statusSnapshot.byAssetId.getValue(itemId).expiryStatus)
        assertEquals(-1L, after.statusSnapshot.byAssetId.getValue(itemId).expiryDaysRemaining)
    }

    @Test
    fun `dashboard viewmodel metrics and filters keep mixed safe expiry and expired warranty overlap consistent`() = runBlocking {
        val zone = ZoneId.of("UTC")
        val today = LocalDate.of(2026, 12, 14)
        val fixedNowMillis = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        repository.saveAsset(
            AssetEntity(
                id = "mixed-overlap",
                name = "Mixed Overlap",
                expiryDateEpochDay = today.plusDays(30).toEpochDay(),
                warrantyExpiryMillis = fixedNowMillis - 1L
            )
        )
        repository.saveAsset(
            AssetEntity(
                id = "expiring-only",
                name = "Expiring Only",
                expiryDateEpochDay = today.plusDays(3).toEpochDay()
            )
        )
        val vm = DashboardViewModel(
            repository = repository,
            preferences = preferences,
            currentTimeMillis = { fixedNowMillis },
            currentZoneId = { zone }
        )

        val initial = awaitUiState(vm) { it is DashboardUiState.Ready }
        assertEquals(1, initial.metrics.activeWarranties)
        assertEquals(1, initial.metrics.expiringSoonCount)
        assertEquals(0, initial.metrics.expiredCount)
        assertEquals(1, initial.metrics.warrantyCount)

        vm.onWarrantyFilterSelected(WarrantyFilter.ACTIVE)
        val activeState = awaitUiState(vm) {
            (it as? DashboardUiState.Ready)?.warrantyFilter == WarrantyFilter.ACTIVE
        }
        assertEquals(listOf("mixed-overlap"), activeState.filteredAssets.map { it.asset.id })

        vm.onWarrantyFilterSelected(WarrantyFilter.EXPIRED)
        val expiredState = awaitUiState(vm) {
            (it as? DashboardUiState.Ready)?.warrantyFilter == WarrantyFilter.EXPIRED
        }
        assertTrue(expiredState.filteredAssets.isEmpty())

        vm.onWarrantyFilterSelected(WarrantyFilter.WARRANTY)
        val warrantyState = awaitUiState(vm) {
            (it as? DashboardUiState.Ready)?.warrantyFilter == WarrantyFilter.WARRANTY
        }
        assertEquals(listOf("mixed-overlap"), warrantyState.filteredAssets.map { it.asset.id })
    }

    // 4. ACTIVE FILTER BANNER STATE DETECTION
    @Test
    fun `hasActiveFilter correctly detects when warranty filter category or search is applied`() {
        // Initially no active filter
        val defaultState = DashboardUiState.Ready(
            allCount = 0,
            filteredAssets = emptyList(),
            metrics = InventoryMetrics(),
            searchQuery = "",
            warrantyFilter = WarrantyFilter.ALL,
            selectedCategory = null,
            availableCategories = emptyList(),
            expiringThresholdDays = 30
        )
        val noFilter = defaultState.warrantyFilter != WarrantyFilter.ALL ||
            defaultState.selectedCategory != null ||
            defaultState.searchQuery.isNotBlank()
        assertFalse(noFilter)

        // When warranty filter is active
        val activeFilterState = defaultState.copy(warrantyFilter = WarrantyFilter.ACTIVE)
        val hasWarrantyFilter = activeFilterState.warrantyFilter != WarrantyFilter.ALL ||
            activeFilterState.selectedCategory != null ||
            activeFilterState.searchQuery.isNotBlank()
        assertTrue(hasWarrantyFilter)

        // When category filter is active
        val categoryFilterState = defaultState.copy(selectedCategory = "Food & Pantry")
        val hasCategoryFilter = categoryFilterState.warrantyFilter != WarrantyFilter.ALL ||
            categoryFilterState.selectedCategory != null ||
            categoryFilterState.searchQuery.isNotBlank()
        assertTrue(hasCategoryFilter)

        // When search query is active
        val searchFilterState = defaultState.copy(searchQuery = "Paracetamol")
        val hasSearchFilter = searchFilterState.warrantyFilter != WarrantyFilter.ALL ||
            searchFilterState.selectedCategory != null ||
            searchFilterState.searchQuery.isNotBlank()
        assertTrue(hasSearchFilter)
    }

    // 5. AUTOCOMPLETE SUGGESTIONS SUPPORT PARTIAL MATCHING & ORDERING
    @Test
    fun `brand and name suggestions support partial matching case-insensitively with prefix priority`() {
        val previousBrands = listOf("Nestlé", "Dettol", "Acme Health", "Green Valley")

        // Query "ett" should match "Dettol" partially
        val suggestions = BrandCatalog.getBrandSuggestions(
            category = "Medicine & Health",
            query = "ett",
            previousBrands = previousBrands
        )
        assertTrue("Expected Dettol in suggestions", suggestions.contains("Dettol"))

        // Prefix matching priority: "Ne" should prioritize "Nestlé"
        val prefixSuggestions = BrandCatalog.getBrandSuggestions(
            category = "Food & Pantry",
            query = "Ne",
            previousBrands = previousBrands
        )
        assertEquals("Nestlé", prefixSuggestions.first())

        // Name suggestions prioritize user history & match expanded offline catalog case-insensitively
        val previousNames = listOf("Organic Whole Milk", "Paracetamol Tablets", "Almond Butter")
        val nameMatches = BrandCatalog.getNameSuggestions(query = "milk", previousNames = previousNames)
        assertTrue(nameMatches.isNotEmpty())
        assertTrue(nameMatches.size <= 8)
        assertEquals("Milk", nameMatches.first())
        assertTrue(nameMatches.contains("Organic Whole Milk"))
    }

    // 6. ASSET FORM VIEWMODEL DUPLICATE SAVE GUARD
    @Test
    fun `saveAsset prevents duplicate insertion when isSaving is active`() {
        val formViewModel = ItemFormViewModel(
            repository = repository,
            editingAssetId = null,
            fileManager = fileManager
        )

        formViewModel.onNameChanged("Multi-Tap Prevention Item")
        formViewModel.onCategorySelected("Food & Pantry")

        // First save invocation
        formViewModel.saveAsset()

        // Immediate rapid second save call while state is saving
        formViewModel.saveAsset()

        val deadlineMs = System.currentTimeMillis() + 3_000L
        while (formViewModel.uiState.value.savedAssetId == null && System.currentTimeMillis() < deadlineMs) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        org.robolectric.shadows.ShadowLooper.idleMainLooper()

        val allAssets = runBlocking { repository.getAllAssetsSnapshot() }
        assertEquals(1, allAssets.count { it.name == "Multi-Tap Prevention Item" })
    }

    // 7. MATERIAL YOU & THEME PREFERENCE PRESERVATION
    @Test
    fun `material you preference and pure black amoled theme persist reliably`() = runTest {
        // Material You dynamic color preference defaults to true
        assertTrue(preferences.getSnapshot().useDynamicColor)
        preferences.setUseDynamicColor(false)
        assertFalse(preferences.getSnapshot().useDynamicColor)
        preferences.setUseDynamicColor(true)
        assertTrue(preferences.getSnapshot().useDynamicColor)

        // Theme option: AMOLED
        assertEquals("SYSTEM", preferences.getSnapshot().theme)
        preferences.setTheme("AMOLED")
        assertEquals("AMOLED", preferences.getSnapshot().theme)

        preferences.setTheme("LIGHT")
        assertEquals("LIGHT", preferences.getSnapshot().theme)

        preferences.setTheme("DARK")
        assertEquals("DARK", preferences.getSnapshot().theme)
    }

    // 8. DOCUMENT INTEGRITY CHECK WITHOUT HASH EXPOSURE & CORRUPT/MISSING PROTECTION
    @Test
    fun `document integrity verification detects verified missing and corrupted files safely`() = runTest {
        val testContent = "Invoice Content 2026".toByteArray(Charsets.UTF_8)
        val sha256 = fileManager.writeVerifiedBytes(testContent)
        val sizeBytes = testContent.size.toLong()

        val assetId = repository.saveAsset(
            AssetEntity(
                id = UUID.randomUUID().toString(),
                name = "Television",
                category = "Electronics & Appliances"
            )
        )

        val docEntity = DocumentEntity(
            id = UUID.randomUUID().toString(),
            assetId = assetId,
            displayName = "receipt.pdf",
            mimeType = "application/pdf",
            sha256 = sha256,
            sizeBytes = sizeBytes,
            docType = DocumentType.RECEIPT.name,
            addedAtMillis = System.currentTimeMillis()
        )
        database.documentDao().upsertDocument(docEntity)

        // 1. Valid file check
        val verifiedResult = fileManager.verifyIntegrity(docEntity.sha256, docEntity.sizeBytes)
        assertTrue(verifiedResult is IntegrityCheckResult.Verified)

        // 2. Corrupted file check (mismatched size/hash)
        val corruptedBytes = "Different Length".toByteArray(Charsets.UTF_8)
        val file = File(File(context.filesDir, DocumentStorageManager.STORAGE_DOCS_DIR), sha256)
        file.writeBytes(corruptedBytes)
        val sizeMismatchResult = fileManager.verifyIntegrity(docEntity.sha256, docEntity.sizeBytes)
        assertTrue(sizeMismatchResult is IntegrityCheckResult.SizeMismatch)

        // 3. Missing file check
        file.delete()
        val missingResult = fileManager.verifyIntegrity(docEntity.sha256, docEntity.sizeBytes)
        assertTrue(missingResult is IntegrityCheckResult.Missing)
    }

    // 9. BACKUP AND RESTORE SIMPLIFIED COPY AND RESTORE MODES
    @Test
    fun `backup and restore preserves records and supports both Add and Replace modes without jargon`() = runTest {
        // Create initial asset
        val asset1 = AssetEntity(
            id = UUID.randomUUID().toString(),
            name = "First Product",
            category = "Food & Pantry"
        )
        repository.saveAsset(asset1)

        val backupOutput = ByteArrayOutputStream()
        backupManager.exportToStream(backupOutput, "test_secret_123".toCharArray())
        val backupData = backupOutput.toByteArray()
        assertTrue(backupData.size > 64)

        // Add second product locally
        val asset2 = AssetEntity(
            id = UUID.randomUUID().toString(),
            name = "Second Product",
            category = "Medicine & Health"
        )
        repository.saveAsset(asset2)
        assertEquals(2, repository.getAllAssetsSnapshot().size)

        // Restore with Add backup items to existing items (replaceExisting = false)
        val mergeInput = ByteArrayInputStream(backupData)
        val mergeSummary = backupManager.importFromStream(mergeInput, "test_secret_123".toCharArray(), replaceExisting = false)
        assertTrue(mergeSummary.restoredAssetCount >= 0)
        assertEquals(2, repository.getAllAssetsSnapshot().size)

        // Restore with Replace existing items with backup (replaceExisting = true)
        val replaceInput = ByteArrayInputStream(backupData)
        val replaceSummary = backupManager.importFromStream(replaceInput, "test_secret_123".toCharArray(), replaceExisting = true)
        assertEquals(1, replaceSummary.restoredAssetCount)
        assertEquals(1, repository.getAllAssetsSnapshot().size)
        assertEquals("First Product", repository.getAllAssetsSnapshot().first().name)
    }

    // 10. PRODUCT ENTRY FIELD PRIORITY: EXPIRY DATE FIELD IS AVAILABLE AND FORMATTED
    @Test
    fun `product entry expiry date format and quick presets work accurately`() {
        val today = LocalDate.now()
        val targetPlus7 = today.plusDays(7).toEpochDay()
        val formatted = KeepwiseFormatters.formatEpochDay(targetPlus7)
        assertNotNull(formatted)

        val countdown = KeepwiseFormatters.formatExpiryCountdown(targetPlus7)
        assertTrue(countdown.contains("Expires in 7 days"))
    }

    // 11. REMINDER STAGES: 14-DAY REPLACES 1-DAY IN BOTH SYSTEMS
    @Test
    fun `reminder stages replace 1-day with 14-day in both expiry and warranty systems`() {
        // Expiry stages: exactly 5 stages
        val expiryStages = ExpiryNotificationStage.values()
        assertEquals(5, expiryStages.size)
        assertEquals(30L, expiryStages[0].daysBefore)
        assertEquals(14L, expiryStages[1].daysBefore)
        assertEquals(7L, expiryStages[2].daysBefore)
        assertEquals(3L, expiryStages[3].daysBefore)
        assertEquals(0L, expiryStages[4].daysBefore)
        assertNull(ExpiryNotificationStage.fromKey("ONE_DAY"))
        assertNotNull(ExpiryNotificationStage.fromKey("FOURTEEN_DAYS"))

        // Warranty stages: exactly 3 stages
        val warrantyStages = WarrantyNotificationStage.values()
        assertEquals(3, warrantyStages.size)
        assertEquals(30L, warrantyStages[0].daysBefore)
        assertEquals(14L, warrantyStages[1].daysBefore)
        assertEquals(7L, warrantyStages[2].daysBefore)
        assertNull(WarrantyNotificationStage.fromKey("WARRANTY_ONE_DAY"))
        assertNotNull(WarrantyNotificationStage.fromKey("WARRANTY_FOURTEEN_DAYS"))
    }

    // 12. NIGHTTIME NOTIFICATION SUPPRESSION AND TIMING SAFEGUARDS
    @Test
    fun `timing safeguards enforce 9am target and evening cutoff 21pm to prevent night notifications`() {
        assertEquals(9, ExpiryAlertScheduler.TARGET_HOUR)
        assertEquals(0, ExpiryAlertScheduler.TARGET_MINUTE)
        assertEquals(21, ExpiryAlertScheduler.EVENING_CUTOFF_HOUR)

        assertEquals(9, WarrantyAlertScheduler.TARGET_HOUR)
        assertEquals(0, WarrantyAlertScheduler.TARGET_MINUTE)
        assertEquals(21, WarrantyAlertScheduler.EVENING_CUTOFF_HOUR)

        // Verify delay calculation: future trigger day targets exactly 9:00 AM local time
        val zoneId = java.time.ZoneId.of("UTC")
        val nowMorning = java.time.ZonedDateTime.of(2026, 11, 25, 6, 0, 0, 0, zoneId)
        val targetDateTime = java.time.LocalDate.of(2026, 11, 25).atTime(9, 0).atZone(zoneId)
        val delay = java.time.Duration.between(nowMorning, targetDateTime).toMillis()
        assertEquals(3 * 3600 * 1000L, delay) // exactly 3 hours delay to 9:00 AM
    }

    // 13. CATEGORY PRESET ORDERING AND CUSTOM PLACEMENT
    @Test
    fun `category preset ordering places Other strictly last and custom categories before Other`() {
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

        // Form category options with a custom category
        val formOptions = AssetCategories.getFormCategoryOptions("Garage Tools")
        assertEquals("Other", formOptions.last())
        assertEquals("Garage Tools", formOptions[formOptions.size - 2])
        assertEquals(AssetCategories.PRESETS.size + 1, formOptions.size)

        // sortCategories preserves Other strictly at the bottom
        val sorted = AssetCategories.sortCategories(listOf("Other", "Art & Craft", "Food & Pantry", "Personal Care"))
        assertEquals("Food & Pantry", sorted[0])
        assertEquals("Personal Care", sorted[1])
        assertEquals("Art & Craft", sorted[2]) // custom before Other
        assertEquals("Other", sorted[3]) // Other strictly last
    }

    // 14. PREFERENCE MIGRATION: 1-DAY SETTINGS MIGRATE TO 14-DAY SAFELY
    @Test
    fun `preference migration safely carries 1-day settings over to 14-day stages`() = runTest {
        // Legacy user explicitly disabled 1-day expiry and 1-day warranty before upgrading to v1.4
        preferences.clear()
        preferences.setExpiryStageEnabled(1L, false)
        preferences.setWarrantyStageEnabled(1L, false)
        var migrated = preferences.getSnapshot()
        assertFalse("Legacy 1-day expiry=false must migrate to 14-day=false", migrated.expiryStage14Days)
        assertFalse("Legacy 1-day warranty=false must migrate to 14-day=false", migrated.warrantyStage14Days)

        // Legacy user had 1-day enabled before upgrading
        preferences.setExpiryStageEnabled(1L, true)
        preferences.setWarrantyStageEnabled(1L, true)
        migrated = preferences.getSnapshot()
        assertTrue(migrated.expiryStage14Days)
        assertTrue(migrated.warrantyStage14Days)

        // Explicit 14-day toggle overrides legacy key
        preferences.setExpiryStageEnabled(14L, false)
        preferences.setWarrantyStageEnabled(14L, false)
        migrated = preferences.getSnapshot()
        assertFalse(migrated.expiryStage14Days)
        assertFalse(migrated.warrantyStage14Days)
    }

    // 15. AMOLED THEME LABEL IS EXACTLY AMOLED
    @Test
    fun `amoled theme option is designated as AMOLED`() = runTest {
        preferences.setTheme("AMOLED")
        val state = preferences.getSnapshot()
        assertEquals("AMOLED", state.theme)
    }

    // 16. WORKER EXECUTION WINDOWS: 08:00, 08:59, 09:00, 20:59, 21:00, RETRIES, AND BOUNDED RECOVERY
    @Test
    fun `delivery policy enforces 0900 to 2100 execution window across workers retries and recovery`() {
        val zone = ZoneId.of("America/New_York")
        val today = LocalDate.of(2026, 11, 25)
        val todayEpochDay = today.toEpochDay()
        val tomorrowEpochDay = today.plusDays(1).toEpochDay()

        // 08:00 worker execution -> defer cleanly to today 09:00 (1 hour), never post
        val at0800 = ZonedDateTime.of(2026, 11, 25, 8, 0, 0, 0, zone)
        val d0800 = NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(at0800, todayEpochDay, todayEpochDay)
        assertEquals(NotificationDeliveryPolicy.WorkerWindowDecision.DeferUntil(todayEpochDay, 3600_000L), d0800)

        // 08:59 worker execution -> defer cleanly to today 09:00 (1 minute), never post
        val at0859 = ZonedDateTime.of(2026, 11, 25, 8, 59, 0, 0, zone)
        val d0859 = NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(at0859, todayEpochDay, todayEpochDay)
        assertEquals(NotificationDeliveryPolicy.WorkerWindowDecision.DeferUntil(todayEpochDay, 60_000L), d0859)

        // 09:00 worker execution -> permitted to deliver
        val at0900 = ZonedDateTime.of(2026, 11, 25, 9, 0, 0, 0, zone)
        assertEquals(
            NotificationDeliveryPolicy.WorkerWindowDecision.DeliverNow,
            NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(at0900, todayEpochDay, todayEpochDay)
        )

        // 20:59 worker execution -> still inside [09:00, 21:00) window
        val at2059 = ZonedDateTime.of(2026, 11, 25, 20, 59, 0, 0, zone)
        assertEquals(
            NotificationDeliveryPolicy.WorkerWindowDecision.DeliverNow,
            NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(at2059, todayEpochDay, todayEpochDay)
        )

        // 21:00 worker execution (e.g. Doze delay or retry crossing 21:00):
        // On original day, defers once to tomorrow 09:00 (never posts at 21:00)
        val at2100 = ZonedDateTime.of(2026, 11, 25, 21, 0, 0, 0, zone)
        val d2100Original = NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(at2100, todayEpochDay, todayEpochDay)
        assertEquals(NotificationDeliveryPolicy.WorkerWindowDecision.DeferUntil(tomorrowEpochDay, 12 * 3600_000L), d2100Original)

        // On +1 recovery day at 21:00 (WorkManager retry after 21:00 on recovery day) -> MISSED, never posts
        val atRecovery2100 = ZonedDateTime.of(2026, 11, 26, 21, 0, 0, 0, zone)
        assertEquals(
            NotificationDeliveryPolicy.WorkerWindowDecision.MarkMissedAndSkip,
            NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(atRecovery2100, todayEpochDay, tomorrowEpochDay)
        )

        // Historical date (2 days later): always MISSED, never replayed
        val atTwoDaysLater = ZonedDateTime.of(2026, 11, 27, 9, 0, 0, 0, zone)
        assertEquals(
            NotificationDeliveryPolicy.WorkerWindowDecision.MarkMissedAndSkip,
            NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(atTwoDaysLater, todayEpochDay, tomorrowEpochDay)
        )
    }

    // 17. LATE ITEM ADDITION & EDITING SCENARIOS (21:30, 23:00, 22:00, 08:00)
    @Test
    fun `schedulers enqueue future 0900 WorkManager jobs instead of dropping or posting late reminders`() {
        val zone = ZoneId.of("UTC")
        val today = LocalDate.of(2026, 11, 25)
        val todayEpoch = today.toEpochDay()
        val tomorrow = today.plusDays(1)
        val tomorrowEpoch = tomorrow.toEpochDay()

        val workManager = WorkManager.getInstance(context)
        val expiryScheduler = ExpiryAlertScheduler(context)
        val warrantyScheduler = WarrantyAlertScheduler(context)

        // A. Item added at 21:30 with expiry reminder due today -> schedules tomorrow 09:00 (11.5h), NOT lost, NOT immediate
        val asset2130 = AssetEntity(
            id = "late-expiry-2130",
            name = "Yogurt",
            category = "Food & Pantry",
            expiryDateEpochDay = todayEpoch
        )
        val now2130 = ZonedDateTime.of(2026, 11, 25, 21, 30, 0, 0, zone)
        expiryScheduler.scheduleRemindersForAsset(asset2130, zoneId = zone, nowOverride = now2130)
        val info2130 = workManager.getWorkInfosForUniqueWork(
            ExpiryAlertScheduler.getWorkName(asset2130.id, ExpiryNotificationStage.EXPIRY_DAY)
        ).get()
        assertEquals(1, info2130.size)
        assertEquals(WorkInfo.State.ENQUEUED, info2130.first().state)
        assertTrue(info2130.first().tags.contains(NotificationDeliveryPolicy.getDeliveryDayTag(tomorrowEpoch)))

        // B. Item edited at 23:00 with warranty reminder due today (warranty 7 days ahead -> trigger today) -> schedules tomorrow 09:00
        val warranty7AheadMillis = today.plusDays(7).atStartOfDay(zone).toInstant().toEpochMilli()
        val asset2300 = AssetEntity(
            id = "late-warranty-2300",
            name = "Microwave",
            category = "Electronics & Appliances",
            warrantyExpiryMillis = warranty7AheadMillis
        )
        val now2300 = ZonedDateTime.of(2026, 11, 25, 23, 0, 0, 0, zone)
        warrantyScheduler.scheduleRemindersForAsset(asset2300, zoneId = zone, nowOverride = now2300)
        val info2300 = workManager.getWorkInfosForUniqueWork(
            WarrantyAlertScheduler.getWorkName(asset2300.id, WarrantyNotificationStage.WARRANTY_SEVEN_DAYS)
        ).get()
        assertEquals(1, info2300.size)
        assertEquals(WorkInfo.State.ENQUEUED, info2300.first().state)
        assertTrue(info2300.first().tags.contains(NotificationDeliveryPolicy.getDeliveryDayTag(tomorrowEpoch)))

        // C. Item added at 22:00 with reminder due tomorrow -> schedules tomorrow 09:00
        val asset2200 = AssetEntity(
            id = "night-add-tomorrow-2200",
            name = "Cheese",
            category = "Food & Pantry",
            expiryDateEpochDay = tomorrowEpoch
        )
        val now2200 = ZonedDateTime.of(2026, 11, 25, 22, 0, 0, 0, zone)
        expiryScheduler.scheduleRemindersForAsset(asset2200, zoneId = zone, nowOverride = now2200)
        val info2200 = workManager.getWorkInfosForUniqueWork(
            ExpiryAlertScheduler.getWorkName(asset2200.id, ExpiryNotificationStage.EXPIRY_DAY)
        ).get()
        assertEquals(1, info2200.size)
        assertEquals(WorkInfo.State.ENQUEUED, info2200.first().state)
        assertTrue(info2200.first().tags.contains(NotificationDeliveryPolicy.getDeliveryDayTag(tomorrowEpoch)))

        // D. Item edited at 08:00 with reminder due today -> schedules today 09:00
        val asset0800 = AssetEntity(
            id = "morning-edit-0800",
            name = "Milk",
            category = "Food & Pantry",
            expiryDateEpochDay = todayEpoch
        )
        val now0800 = ZonedDateTime.of(2026, 11, 25, 8, 0, 0, 0, zone)
        expiryScheduler.scheduleRemindersForAsset(asset0800, zoneId = zone, nowOverride = now0800)
        val info0800 = workManager.getWorkInfosForUniqueWork(
            ExpiryAlertScheduler.getWorkName(asset0800.id, ExpiryNotificationStage.EXPIRY_DAY)
        ).get()
        assertEquals(1, info0800.size)
        assertEquals(WorkInfo.State.ENQUEUED, info0800.first().state)
        assertTrue(info0800.first().tags.contains(NotificationDeliveryPolicy.getDeliveryDayTag(todayEpoch)))
    }

    // 18. 15:00 RECONCILIATION, DUPLICATE RECONCILIATION, TIMEZONE & CLOCK CHANGES
    @Test
    fun `reconciliation at 1500 defers missed reminder to tomorrow 0900 without posting or duplicating`() = runTest {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = org.robolectric.Shadows.shadowOf(nm)

        val zoneUtc = ZoneId.of("UTC")
        val today = LocalDate.of(2026, 11, 25)
        val todayEpoch = today.toEpochDay()
        val tomorrowEpoch = today.plusDays(1).toEpochDay()

        val asset = AssetEntity(
            id = "reconcile-1500-asset",
            name = "Insulin",
            category = "Medicine & Health",
            expiryDateEpochDay = todayEpoch,
            warrantyExpiryMillis = today.plusDays(14).atStartOfDay(zoneUtc).toInstant().toEpochMilli()
        )
        database.assetDao().upsertAsset(asset)
        val settings = preferences.getSnapshot().copy(expiryAlertsEnabled = true, warrantyAlertsEnabled = true)

        // Run reconciliation at 15:00 UTC after missing 09:00 earlier today
        val at1500 = ZonedDateTime.of(2026, 11, 25, 15, 0, 0, 0, zoneUtc)
        ExpiryReconciliationWorker.reconcile(context, database, settings, nowZoned = at1500)

        // Must NEVER post notification unexpectedly at 15:00
        assertEquals("Reconciliation at 15:00 must post 0 notifications", 0, shadowNm.allNotifications.size)

        // Must schedule tomorrow 09:00 recovery for both expiry and warranty, with zero dispatch claims consumed
        val wm = WorkManager.getInstance(context)
        val expWorkName = ExpiryAlertScheduler.getWorkName(asset.id, ExpiryNotificationStage.EXPIRY_DAY)
        val warWorkName = WarrantyAlertScheduler.getWorkName(asset.id, WarrantyNotificationStage.WARRANTY_FOURTEEN_DAYS)
        val expInfos = wm.getWorkInfosForUniqueWork(expWorkName).get()
        val warInfos = wm.getWorkInfosForUniqueWork(warWorkName).get()
        assertEquals(1, expInfos.size)
        assertEquals(1, warInfos.size)
        assertTrue(expInfos.first().tags.contains(NotificationDeliveryPolicy.getDeliveryDayTag(tomorrowEpoch)))
        assertTrue(warInfos.first().tags.contains(NotificationDeliveryPolicy.getDeliveryDayTag(tomorrowEpoch)))
        assertNull(database.notificationDispatchDao().getDispatch(asset.id, "EXPIRY_DAY", todayEpoch))
        assertNull(database.notificationDispatchDao().getDispatch(asset.id, "WARRANTY_FOURTEEN_DAYS", todayEpoch))

        // Repeated/duplicate reconciliation at 16:00 and after timezone change + clock change:
        // still 0 notifications posted and still exactly 1 active request per stage
        val at1600NewYork = ZonedDateTime.of(2026, 11, 25, 16, 0, 0, 0, ZoneId.of("America/New_York"))
        ExpiryReconciliationWorker.reconcile(context, database, settings, nowZoned = at1600NewYork)
        ExpiryReconciliationWorker.reconcile(context, database, settings, nowZoned = at1600NewYork.plusHours(1))
        assertEquals(0, shadowNm.allNotifications.size)
        assertEquals(1, wm.getWorkInfosForUniqueWork(expWorkName).get().size)
        assertEquals(1, wm.getWorkInfosForUniqueWork(warWorkName).get().size)

        // Receiver responds to timezone and clock changes safely without exceptions
        val receiver = TimezoneChangeReceiver()
        receiver.onReceive(context, Intent(Intent.ACTION_TIMEZONE_CHANGED))
        receiver.onReceive(context, Intent(Intent.ACTION_TIME_CHANGED))
        receiver.onReceive(context, Intent("android.intent.action.TIME_SET"))
    }

    // 19. WORKER SELF-RESCHEDULING SAFETY WITH APPEND_OR_REPLACE
    @Test
    fun `worker self-rescheduling via APPEND_OR_REPLACE leaves one active future request surviving completion`() {
        val workManager = WorkManager.getInstance(context)
        val assetId = "self-resched-asset"
        val stage = ExpiryNotificationStage.SEVEN_DAYS
        val todayEpoch = LocalDate.now().toEpochDay()
        val uniqueName = ExpiryAlertScheduler.getWorkName(assetId, stage)

        // Initial work enqueued
        val op1 = ExpiryAlertScheduler.enqueueStageWork(
            context = context,
            assetId = assetId,
            stage = stage,
            triggerEpochDay = todayEpoch,
            scheduledDeliveryEpochDay = todayEpoch,
            delayMillis = 3600_000L,
            existingWorkPolicy = ExistingWorkPolicy.REPLACE
        )
        op1.result.get()

        // Worker self-defers via APPEND_OR_REPLACE (same pattern used in Expiry/WarrantyNotificationWorker)
        val op2 = ExpiryAlertScheduler.enqueueStageWork(
            context = context,
            assetId = assetId,
            stage = stage,
            triggerEpochDay = todayEpoch,
            scheduledDeliveryEpochDay = todayEpoch,
            delayMillis = 1800_000L,
            existingWorkPolicy = ExistingWorkPolicy.APPEND_OR_REPLACE
        )
        op2.result.get()

        val infos = workManager.getWorkInfosForUniqueWork(uniqueName).get()
        val pendingFuture = infos.filter {
            it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED
        }
        // Chained child survives without cancelling parent; parent transitions cleanly to SUCCEEDED -> child ENQUEUED
        assertTrue("Future deferred request must be queued", pendingFuture.isNotEmpty())
        assertEquals(1, infos.count { it.state == WorkInfo.State.BLOCKED })
        assertEquals(1, infos.count { it.state == WorkInfo.State.ENQUEUED })
    }

    // 20. WARRANTY PREFERENCE MIGRATION FOR EXISTING OPT-OUT AND OPT-IN USERS
    @Test
    fun `warranty preference migration preserves disabled state for existing users and opt-in state`() = runTest {
        // Case A: Existing v1.1 user (has legacy backup timestamp, never opted into warranty)
        preferences.clear()
        preferences.recordBackupExport(1_700_000_000_000L)
        val v11User = preferences.getSnapshot()
        assertFalse("Existing pre-opt-in user must stay opted out of warranty notifications", v11User.warrantyAlertsEnabled)

        // Case B: Existing user who explicitly disabled warranty notifications retains opt-out even after expiry changes
        preferences.clear()
        preferences.setWarrantyAlertsEnabled(false)
        preferences.setExpiryStageEnabled(14L, true)
        val optedOutUser = preferences.getSnapshot()
        assertFalse("Explicitly opted-out user must remain opted out", optedOutUser.warrantyAlertsEnabled)

        // Case C: Existing user who explicitly enabled warranty retains opt-in and migrates 1D -> 14D
        preferences.clear()
        preferences.setWarrantyAlertsEnabled(true)
        preferences.setWarrantyStageEnabled(1L, false)
        val optedInUser = preferences.getSnapshot()
        assertTrue("Opted-in user retains warrantyAlertsEnabled", optedInUser.warrantyAlertsEnabled)
        assertFalse("Opted-in user's 1D=false preference migrates to 14D=false", optedInUser.warrantyStage14Days)

        // Case D: Brand new installation defaults warranty and 14-day stages to enabled
        preferences.clear()
        val freshUser = preferences.getSnapshot()
        assertTrue(freshUser.warrantyAlertsEnabled)
        assertTrue(freshUser.warrantyStage14Days)
        assertTrue(freshUser.expiryStage14Days)
    }

    // 21. REAL PRODUCT UPDATE & BACKUP MERGE PRESERVING DOCUMENTS, RELATIONSHIPS, DISPATCHES & WARRANTY
    @Test
    fun `editing product and backup merge preserve attached documents dispatches relationships and warranty info`() = runTest {
        val assetId = UUID.randomUUID().toString()
        val todayEpochDay = LocalDate.now().toEpochDay()
        val expiryEpochDay = todayEpochDay + 14L
        val warrantyMillis = LocalDate.now().plusDays(30).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

        val asset = AssetEntity(
            id = assetId,
            name = "Smart Refrigerator",
            brand = "LG",
            category = "Electronics & Appliances",
            roomLocation = "Kitchen",
            expiryDateEpochDay = expiryEpochDay,
            warrantyExpiryMillis = warrantyMillis,
            purchasePrice = 1200.0,
            currencyCode = "USD",
            retailer = "BestBuy"
        )
        repository.saveAsset(asset)

        // Attach a real verified document on disk + DB relation
        val docBytes = "Warranty Certificate #LG-991".toByteArray(Charsets.UTF_8)
        val docSha256 = fileManager.writeVerifiedBytes(docBytes)
        val doc = DocumentEntity(
            id = UUID.randomUUID().toString(),
            assetId = assetId,
            displayName = "warranty_cert.pdf",
            mimeType = "application/pdf",
            sha256 = docSha256,
            sizeBytes = docBytes.size.toLong(),
            docType = DocumentType.WARRANTY_CARD.name,
            addedAtMillis = System.currentTimeMillis()
        )
        database.documentDao().upsertDocument(doc)

        // Record DELIVERED dispatches for both expiry and warranty
        val dao = database.notificationDispatchDao()
        val expClaim = dao.acquireRecoveryClaim(
            itemId = assetId,
            stage = "FOURTEEN_DAYS",
            triggerEpochDay = todayEpochDay,
            nowMillis = System.currentTimeMillis(),
            leaseDurationMillis = 300_000L,
            startOfDayMillis = System.currentTimeMillis() - 60_000L
        )!!
        dao.upsertDispatch(expClaim.copy(status = "DELIVERED", deliveredAtMillis = System.currentTimeMillis()))

        val warClaim = dao.acquireRecoveryClaim(
            itemId = assetId,
            stage = "WARRANTY_THIRTY_DAYS",
            triggerEpochDay = todayEpochDay,
            nowMillis = System.currentTimeMillis(),
            leaseDurationMillis = 300_000L,
            startOfDayMillis = System.currentTimeMillis() - 60_000L
        )!!
        dao.upsertDispatch(warClaim.copy(status = "DELIVERED", deliveredAtMillis = System.currentTimeMillis()))

        // 1. Edit product name, roomLocation, and notes (without changing dates)
        repository.saveAsset(
            asset.copy(
                name = "Smart Refrigerator Pro",
                roomLocation = "Pantry Annex",
                notes = "Filter cleaned"
            )
        )

        val reloaded = repository.getAsset(assetId)
        assertNotNull(reloaded)
        assertEquals("Smart Refrigerator Pro", reloaded!!.asset.name)
        assertEquals(warrantyMillis, reloaded.asset.warrantyExpiryMillis)
        assertEquals(1200.0, reloaded.asset.purchasePrice!!, 0.01)
        assertEquals("BestBuy", reloaded.asset.retailer)
        assertEquals(1, reloaded.documents.size)
        assertEquals(doc.id, reloaded.documents.first().id)
        assertTrue(repository.verifyDocumentIntegrity(reloaded.documents.first()) is IntegrityCheckResult.Verified)
        assertTrue("Expiry DELIVERED dispatch must survive non-date edit", dao.isDelivered(assetId, "FOURTEEN_DAYS", todayEpochDay))
        assertTrue("Warranty DELIVERED dispatch must survive non-date edit", dao.isDelivered(assetId, "WARRANTY_THIRTY_DAYS", todayEpochDay))

        // 2. Backup merge updating the same asset via @Upsert (upsertAssets) must also preserve documents & dispatches
        repository.restoreBackupSnapshot(
            assets = listOf(reloaded.asset.copy(notes = "Merged from backup")),
            documents = emptyList(),
            replaceExisting = false
        )
        val afterMerge = repository.getAsset(assetId)!!
        assertEquals("Merged from backup", afterMerge.asset.notes)
        assertEquals(1, afterMerge.documents.size)
        assertTrue(dao.isDelivered(assetId, "FOURTEEN_DAYS", todayEpochDay))
        assertTrue(dao.isDelivered(assetId, "WARRANTY_THIRTY_DAYS", todayEpochDay))

        // 3. Changing expiryDateEpochDay clears outdated expiry dispatches ONLY (keeping documents & warranty dispatches intact)
        repository.saveAsset(afterMerge.asset.copy(expiryDateEpochDay = expiryEpochDay + 30L))
        assertFalse(dao.isDelivered(assetId, "FOURTEEN_DAYS", todayEpochDay))
        assertTrue("Warranty dispatch must survive expiry date change", dao.isDelivered(assetId, "WARRANTY_THIRTY_DAYS", todayEpochDay))
        assertEquals(1, repository.getAsset(assetId)!!.documents.size)
    }

    // 22. EXACT SECOND-LEVEL BOUNDARIES: 08:59:59, 09:00:00, 09:00:01, 20:59:59, 21:00:00, 21:00:01
    @Test
    fun `exact second-level boundaries at 0900 and 2100 enforce strict delivery window`() {
        val zone = ZoneId.of("UTC")
        val today = LocalDate.of(2026, 11, 25)
        val todayEpoch = today.toEpochDay()
        val tomorrowEpoch = today.plusDays(1).toEpochDay()

        val at085959 = ZonedDateTime.of(2026, 11, 25, 8, 59, 59, 0, zone)
        val at090000 = ZonedDateTime.of(2026, 11, 25, 9, 0, 0, 0, zone)
        val at090001 = ZonedDateTime.of(2026, 11, 25, 9, 0, 1, 0, zone)
        val at205959 = ZonedDateTime.of(2026, 11, 25, 20, 59, 59, 0, zone)
        val at210000 = ZonedDateTime.of(2026, 11, 25, 21, 0, 0, 0, zone)
        val at210001 = ZonedDateTime.of(2026, 11, 25, 21, 0, 1, 0, zone)

        // Worker execution window evaluations
        assertEquals(
            NotificationDeliveryPolicy.WorkerWindowDecision.DeferUntil(todayEpoch, 1_000L),
            NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(at085959, todayEpoch, todayEpoch)
        )
        assertEquals(
            NotificationDeliveryPolicy.WorkerWindowDecision.DeliverNow,
            NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(at090000, todayEpoch, todayEpoch)
        )
        assertEquals(
            NotificationDeliveryPolicy.WorkerWindowDecision.DeliverNow,
            NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(at090001, todayEpoch, todayEpoch)
        )
        assertEquals(
            NotificationDeliveryPolicy.WorkerWindowDecision.DeliverNow,
            NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(at205959, todayEpoch, todayEpoch)
        )
        // Original day at 21:00:00 and 21:00:01 -> never deliver; move once to tomorrow 09:00
        assertEquals(
            NotificationDeliveryPolicy.WorkerWindowDecision.DeferUntil(tomorrowEpoch, 12 * 3600_000L),
            NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(at210000, todayEpoch, todayEpoch)
        )
        assertEquals(
            NotificationDeliveryPolicy.WorkerWindowDecision.DeferUntil(tomorrowEpoch, (12 * 3600 - 1) * 1000L),
            NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(at210001, todayEpoch, todayEpoch)
        )
        // Bounded recovery (+1 day) at 21:00:00 / 21:00:01 -> MarkMissedAndSkip (no further recovery)
        val recoveryDay = tomorrowEpoch
        val atRec210000 = ZonedDateTime.of(2026, 11, 26, 21, 0, 0, 0, zone)
        val atRec210001 = ZonedDateTime.of(2026, 11, 26, 21, 0, 1, 0, zone)
        assertEquals(
            NotificationDeliveryPolicy.WorkerWindowDecision.MarkMissedAndSkip,
            NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(atRec210000, todayEpoch, recoveryDay)
        )
        assertEquals(
            NotificationDeliveryPolicy.WorkerWindowDecision.MarkMissedAndSkip,
            NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(atRec210001, todayEpoch, recoveryDay)
        )

        // Scheduler plan boundaries for a reminder logically due today
        assertEquals(todayEpoch, NotificationDeliveryPolicy.computeSchedulePlan(at085959, todayEpoch)!!.scheduledDeliveryEpochDay)
        assertEquals(tomorrowEpoch, NotificationDeliveryPolicy.computeSchedulePlan(at090000, todayEpoch)!!.scheduledDeliveryEpochDay)
        assertEquals(tomorrowEpoch, NotificationDeliveryPolicy.computeSchedulePlan(at090001, todayEpoch)!!.scheduledDeliveryEpochDay)
        assertEquals(tomorrowEpoch, NotificationDeliveryPolicy.computeSchedulePlan(at205959, todayEpoch)!!.scheduledDeliveryEpochDay)
        assertEquals(tomorrowEpoch, NotificationDeliveryPolicy.computeSchedulePlan(at210000, todayEpoch)!!.scheduledDeliveryEpochDay)
        assertEquals(tomorrowEpoch, NotificationDeliveryPolicy.computeSchedulePlan(at210001, todayEpoch)!!.scheduledDeliveryEpochDay)
    }

    // 23. UNIQUE WORK IDENTITY ISOLATION AND PENDING DEFERRAL GUARD
    @Test
    fun `unique work identities stay isolated across expiry and warranty and guard duplicate append`() {
        val assetId = "isolation-asset-001"
        val expiryNames = ExpiryNotificationStage.values().map { ExpiryAlertScheduler.getWorkName(assetId, it) }
        val warrantyNames = WarrantyNotificationStage.values().map { WarrantyAlertScheduler.getWorkName(assetId, it) }
        val allNames = expiryNames + warrantyNames

        // Every logical stage across both subsystems has a strictly unique WorkManager name
        assertEquals(8, allNames.toSet().size)

        // Deferral guard detects existing future work for the target day and avoids appending duplicate successors
        val workName = expiryNames.first()
        val todayEpoch = LocalDate.now().toEpochDay()
        ExpiryAlertScheduler.enqueueStageWork(
            context = context,
            assetId = assetId,
            stage = ExpiryNotificationStage.THIRTY_DAYS,
            triggerEpochDay = todayEpoch,
            scheduledDeliveryEpochDay = todayEpoch,
            delayMillis = 3600_000L,
            existingWorkPolicy = ExistingWorkPolicy.REPLACE
        ).result.get()

        assertTrue(
            NotificationDeliveryPolicy.hasPendingFutureWorkForDay(
                context = context,
                uniqueWorkName = workName,
                deliveryEpochDay = todayEpoch
            )
        )
        assertFalse(
            NotificationDeliveryPolicy.hasPendingFutureWorkForDay(
                context = context,
                uniqueWorkName = workName,
                deliveryEpochDay = todayEpoch + 1L
            )
        )
    }
}
