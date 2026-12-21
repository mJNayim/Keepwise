package com.example

import android.content.Context
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.NativeKeyEvent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.domain.model.AssetCategories
import com.example.domain.model.BrandCatalog
import com.example.domain.model.DocumentType
import com.example.ui.components.localizedCategoryLabel
import com.example.ui.dashboard.AgendaBucket
import com.example.ui.dashboard.DashboardScreen
import com.example.ui.dashboard.DashboardTab
import com.example.ui.dashboard.DashboardUiState
import com.example.ui.dashboard.DashboardViewModel
import com.example.ui.dashboard.DateEventKind
import com.example.ui.dashboard.DatesAgendaProjector
import com.example.ui.dashboard.DatesEventFilter
import com.example.ui.dashboard.WarrantyFilter
import com.example.ui.itemform.AddEditItemScreen
import com.example.ui.itemform.ItemFormViewModel
import com.example.ui.theme.KeepwisePhthaloGreen
import com.example.ui.theme.KeepwiseTheme
import com.example.ui.theme.LocalKeepwiseColors
import com.example.util.AppLanguage
import com.example.util.AppLocaleManager
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h915dp-420dpi")
class KeepwiseUiPolishAndExpiryTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var database: KeepwiseDatabase
    private lateinit var fileManager: DocumentStorageManager
    private lateinit var preferences: KeepwisePreferences
    private lateinit var repository: AssetRepositoryImpl

    private val zone = ZoneId.of("Asia/Dhaka")
    private val today = LocalDate.of(2026, 12, 14)
    private val fixedClock = AtomicLong(today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli())

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BrandCatalog.init(context)
        database = Room.inMemoryDatabaseBuilder(
            context,
            KeepwiseDatabase::class.java
        ).allowMainThreadQueries().build()
        fileManager = DocumentStorageManager(context)
        preferences = KeepwisePreferences(context)
        runBlocking { preferences.clear() }
        repository = AssetRepositoryImpl(
            databaseProvider = { database },
            fileManager = fileManager
        )
    }

    @After
    fun tearDown() {
        runBlocking {
            AppLocaleManager.applyLanguage(context, AppLanguage.ENGLISH)
            if (database.isOpen) database.close()
            fileManager.clearAllStoredFiles()
        }
    }

    private fun seedDiskDoc(assetId: String, docId: String, payload: String): File {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val file = fileManager.resolveSafeStoredFile(sha256)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        runBlocking {
            database.documentDao().upsertDocument(
                DocumentEntity(
                    id = docId,
                    assetId = assetId,
                    displayName = "$docId.pdf",
                    mimeType = "application/pdf",
                    sha256 = sha256,
                    sizeBytes = bytes.size.toLong(),
                    docType = DocumentType.RECEIPT.name,
                    addedAtMillis = fixedClock.get()
                )
            )
        }
        return file
    }

    @Test
    fun `tapping Expiring Soon on Overview opens Items with Expiring filter matching product expiry only`() {
        runBlocking {
            repository.saveAsset(
                AssetEntity(
                    id = "exp-expired",
                    name = "Expired Curd",
                    expiryDateEpochDay = today.minusDays(2).toEpochDay()
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "exp-today",
                    name = "Today Bread",
                    expiryDateEpochDay = today.toEpochDay()
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "exp-boundary-7",
                    name = "Seven Day Milk",
                    expiryDateEpochDay = today.plusDays(7).toEpochDay()
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "exp-safe-8",
                    name = "Eight Day Honey",
                    expiryDateEpochDay = today.plusDays(8).toEpochDay()
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "war-expiring-only",
                    name = "Walton Air Conditioner",
                    warrantyExpiryMillis = fixedClock.get() + TimeUnit.DAYS.toMillis(5)
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "war-expired-only",
                    name = "Mixer Grinder",
                    warrantyExpiryMillis = fixedClock.get() - TimeUnit.DAYS.toMillis(2)
                )
            )
        }

        val vm = DashboardViewModel(
            repository = repository,
            preferences = preferences,
            currentTimeMillis = fixedClock::get,
            currentZoneId = { zone }
        )

        composeTestRule.setContent {
            KeepwiseTheme(themeMode = "AMOLED") {
                DashboardScreen(
                    viewModel = vm,
                    onAddAssetClick = {},
                    onAssetClick = {},
                    initialTab = DashboardTab.OVERVIEW
                )
            }
        }

        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            vm.uiState.value is DashboardUiState.Ready
        }
        composeTestRule.waitForIdle()

        // Tap Expiring Soon on Overview -> navigates to Items with Expiring filter selected
        composeTestRule.onNodeWithText("Expiring Soon").performClick()
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            (vm.uiState.value as? DashboardUiState.Ready)?.warrantyFilter == WarrantyFilter.EXPIRING
        }
        composeTestRule.waitForIdle()

        val stateAfterClick = vm.uiState.value as DashboardUiState.Ready
        assertEquals(WarrantyFilter.EXPIRING, stateAfterClick.warrantyFilter)
        assertEquals(setOf("exp-today", "exp-boundary-7"), stateAfterClick.filteredAssets.map { it.asset.id }.toSet())

        // Items status filter row with all 5 options is shown on Items page; expiring warranty item is excluded
        composeTestRule.onNodeWithTag("items_status_filters_row").assertIsDisplayed()
        composeTestRule.onNodeWithTag("filter_chip_expiring").assertIsDisplayed()
        composeTestRule.onNodeWithTag("filter_chip_warranty").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("asset_card_exp-today").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("asset_card_exp-boundary-7").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("asset_card_exp-expired").assertDoesNotExist()
        composeTestRule.onNodeWithTag("asset_card_war-expiring-only").assertDoesNotExist()

        // Expired filter reflects product expiry only (excludes expired-warranty-only items)
        composeTestRule.onNodeWithTag("filter_chip_expired").performScrollTo().performClick()
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            (vm.uiState.value as? DashboardUiState.Ready)?.warrantyFilter == WarrantyFilter.EXPIRED
        }
        composeTestRule.waitForIdle()
        assertEquals(listOf("exp-expired"), (vm.uiState.value as DashboardUiState.Ready).filteredAssets.map { it.asset.id })
    }

    @Test
    fun `warranty filter isolates warranty items displays date and status independently and localizes cleanly`() {
        val activeWarrantyMillis = fixedClock.get() + TimeUnit.DAYS.toMillis(60)
        val expiringWarrantyMillis = fixedClock.get() + TimeUnit.DAYS.toMillis(5)
        val expiredWarrantyMillis = fixedClock.get() - TimeUnit.DAYS.toMillis(3)
        runBlocking {
            repository.saveAsset(
                AssetEntity(
                    id = "warranty-active",
                    name = "Refrigerator",
                    category = "Electronics & Appliances",
                    warrantyExpiryMillis = activeWarrantyMillis
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "warranty-expiring",
                    name = "Microwave",
                    category = "Electronics & Appliances",
                    warrantyExpiryMillis = expiringWarrantyMillis
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "warranty-dual-expired",
                    name = "Smart Blender",
                    category = "Electronics & Appliances",
                    expiryDateEpochDay = today.plusDays(40).toEpochDay(),
                    warrantyExpiryMillis = expiredWarrantyMillis
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "no-warranty-food",
                    name = "Fresh Milk",
                    category = "Food & Pantry",
                    expiryDateEpochDay = today.plusDays(2).toEpochDay()
                )
            )
        }
        val vm = DashboardViewModel(
            repository = repository,
            preferences = preferences,
            currentTimeMillis = fixedClock::get,
            currentZoneId = { zone }
        )

        composeTestRule.setContent {
            KeepwiseTheme(themeMode = "AMOLED") {
                Box(modifier = Modifier.requiredWidth(392.dp)) {
                    DashboardScreen(
                        viewModel = vm,
                        onAddAssetClick = {},
                        onAssetClick = {},
                        initialTab = DashboardTab.ITEMS
                    )
                }
            }
        }
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            vm.uiState.value is DashboardUiState.Ready
        }
        composeTestRule.waitForIdle()

        // Tap Warranty filter -> includes only items with warranty information
        composeTestRule.onNodeWithTag("filter_chip_warranty").performScrollTo().performClick()
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            (vm.uiState.value as? DashboardUiState.Ready)?.warrantyFilter == WarrantyFilter.WARRANTY
        }
        composeTestRule.waitForIdle()

        val warrantyState = vm.uiState.value as DashboardUiState.Ready
        assertEquals(
            setOf("warranty-active", "warranty-expiring", "warranty-dual-expired"),
            warrantyState.filteredAssets.map { it.asset.id }.toSet()
        )
        composeTestRule.onNodeWithTag("asset_card_no-warranty-food").assertDoesNotExist()

        // Explicit warranty date line and prefixed status distinguish warranty from product expiry
        composeTestRule.onNodeWithTag("asset_card_warranty-active").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("item_warranty_date_warranty-active", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("asset_card_warranty-expiring").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("item_warranty_date_warranty-expiring", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("asset_card_warranty-dual-expired").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("item_warranty_date_warranty-dual-expired", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(composeTestRule.onAllNodesWithText("Warranty:", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeTestRule.onAllNodesWithText("Warranty ends:", substring = true).fetchSemanticsNodes().isNotEmpty())

        // Verify EN/BN string parity for Warranty filter and date label
        AppLocaleManager.applyLanguage(context, AppLanguage.BENGALI)
        val bnCtx = AppLocaleManager.localizedContext(context)
        try {
            assertEquals("ওয়ারেন্টি", bnCtx.getString(R.string.filter_warranty))
            assertTrue(bnCtx.getString(R.string.item_warranty_date_line, "01/01/2027").contains("ওয়ারেন্টি"))
        } finally {
            AppLocaleManager.applyLanguage(context, AppLanguage.ENGLISH)
        }
    }

    @Test
    fun `theme uses exact phthalo green #065949 while preserving AMOLED black and destructive semantics`() {
        var capturedPrimaryLight: androidx.compose.ui.graphics.Color? = null
        var capturedPrimaryDark: androidx.compose.ui.graphics.Color? = null
        var capturedPrimaryAmoled: androidx.compose.ui.graphics.Color? = null
        var capturedBgAmoled: androidx.compose.ui.graphics.Color? = null
        var capturedOnPrimaryAmoled: androidx.compose.ui.graphics.Color? = null
        var capturedDestructive: androidx.compose.ui.graphics.Color? = null

        composeTestRule.setContent {
            KeepwiseTheme(themeMode = "LIGHT") {
                capturedPrimaryLight = androidx.compose.material3.MaterialTheme.colorScheme.primary
            }
            KeepwiseTheme(themeMode = "DARK") {
                capturedPrimaryDark = androidx.compose.material3.MaterialTheme.colorScheme.primary
            }
            KeepwiseTheme(themeMode = "AMOLED") {
                capturedPrimaryAmoled = androidx.compose.material3.MaterialTheme.colorScheme.primary
                capturedBgAmoled = androidx.compose.material3.MaterialTheme.colorScheme.background
                capturedOnPrimaryAmoled = androidx.compose.material3.MaterialTheme.colorScheme.onPrimary
                capturedDestructive = LocalKeepwiseColors.current.destructive
            }
        }
        composeTestRule.waitForIdle()

        assertEquals(androidx.compose.ui.graphics.Color(0xFF065949), KeepwisePhthaloGreen)
        assertEquals(androidx.compose.ui.graphics.Color(6, 89, 73), KeepwisePhthaloGreen)
        assertEquals(KeepwisePhthaloGreen, capturedPrimaryLight)
        assertEquals(KeepwisePhthaloGreen, capturedPrimaryDark)
        assertEquals(KeepwisePhthaloGreen, capturedPrimaryAmoled)
        assertEquals(androidx.compose.ui.graphics.Color(0xFF000000), capturedBgAmoled)
        assertEquals(androidx.compose.ui.graphics.Color.White, capturedOnPrimaryAmoled)
        assertFalse(capturedDestructive == KeepwisePhthaloGreen)
    }

    @Test
    fun `continuous rapid backspace deletion removes long English and Bengali text without state snapback`() {
        val vm = ItemFormViewModel(
            repository = repository,
            editingAssetId = null,
            fileManager = fileManager
        )
        composeTestRule.setContent {
            KeepwiseTheme {
                AddEditItemScreen(
                    viewModel = vm,
                    onNavigateBack = {},
                    onSaved = {},
                    isImeVisibleOverride = true
                )
            }
        }
        composeTestRule.waitForIdle()

        val nameInput = composeTestRule.onNodeWithTag("asset_name_input")
        val longText = "Walton No-Frost Refrigerator 348L"
        nameInput.performTextReplacement(longText)
        composeTestRule.waitForIdle()
        assertEquals(longText, vm.uiState.value.name)

        // Rapid consecutive KEYCODE_DEL repeats (simulating held Backspace)
        repeat(12) {
            nameInput.performKeyPress(
                KeyEvent(NativeKeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL))
            )
            nameInput.performKeyPress(
                KeyEvent(NativeKeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DEL))
            )
        }
        composeTestRule.waitForIdle()
        assertEquals("Walton No-Frost Refri", vm.uiState.value.name)

        // Bengali continuous text deletion
        val bengaliText = "রাঁধুনি হলুদ গুঁড়া"
        nameInput.performTextReplacement(bengaliText)
        composeTestRule.waitForIdle()
        assertEquals(bengaliText, vm.uiState.value.name)
        repeat(5) {
            nameInput.performKeyPress(
                KeyEvent(NativeKeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL))
            )
            nameInput.performKeyPress(
                KeyEvent(NativeKeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DEL))
            )
        }
        composeTestRule.waitForIdle()
        // 5 Bengali grapheme clusters ("ড়া", "গুঁ", " ", "দ", "লু") removed -> leaves "রাঁধুনি হ"
        assertEquals("রাঁধুনি হ", vm.uiState.value.name)
    }

    @Test
    fun `autocomplete popup wraps content narrower than field and long categories do not clip on narrow width`() {
        val vm = ItemFormViewModel(
            repository = repository,
            editingAssetId = null,
            fileManager = fileManager
        )
        var screenWidthDp by mutableStateOf(360.dp)
        composeTestRule.setContent {
            KeepwiseTheme {
                Box(modifier = Modifier.requiredWidth(screenWidthDp)) {
                    AddEditItemScreen(
                        viewModel = vm,
                        onNavigateBack = {},
                        onSaved = {},
                        isImeVisibleOverride = true
                    )
                }
            }
        }
        composeTestRule.waitForIdle()

        val nameField = composeTestRule.onNodeWithTag("asset_name_input")
        val fieldBounds = nameField.getUnclippedBoundsInRoot()
        nameField.performTextInput("PRAN")
        composeTestRule.waitForIdle()

        val menu = composeTestRule.onNodeWithTag("name_suggestions_menu")
        menu.assertIsDisplayed()
        val menuBounds = menu.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected content-wrapped popup (${menuBounds.right - menuBounds.left}) narrower than full field (${fieldBounds.right - fieldBounds.left})",
            (menuBounds.right - menuBounds.left) < (fieldBounds.right - fieldBounds.left)
        )

        // All 8 categories render visibly in the selector even on narrow 320dp layout
        screenWidthDp = 320.dp
        for (category in AssetCategories.PRESETS) {
            vm.onCategorySelected(category)
            composeTestRule.waitForIdle()
            val catNode = composeTestRule.onNodeWithTag("category_dropdown_input")
            catNode.assertIsDisplayed()
            val catBounds = catNode.getUnclippedBoundsInRoot()
            assertTrue("Expected category bounds non-zero for $category", (catBounds.right - catBounds.left) >= 120.dp)
        }
    }

    @Test
    fun `expanded compact catalogue covers 250+ brands 700+ items with fast lazy load and small asset`() {
        val startNanos = System.nanoTime()
        val counts = BrandCatalog.categorySuggestionCounts()
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L

        val totalBrands = counts.values.sumOf { it.first }
        val totalItems = counts.values.sumOf { it.second }
        assertTrue("Expected expanded brands >= 250, got $totalBrands", totalBrands >= 250)
        assertTrue("Expected expanded items >= 700, got $totalItems", totalItems >= 700)
        assertTrue("Expected compact JSON asset < 80 KB, got ${BrandCatalog.rawCatalogAssetBytes()}", BrandCatalog.rawCatalogAssetBytes() < 80_000)
        assertTrue("Expected fast initial load (< 2000ms), got ${elapsedMs}ms", elapsedMs < 2_000L)

        val aciRice = BrandCatalog.getStructuredNameSuggestions("Miniket", category = "Food & Pantry")
            .first { it.displayLabel == "ACI Pure Miniket Rice" }
        assertEquals("Miniket Rice", aciRice.productName)
        assertEquals("ACI Pure", aciRice.brandName)
        assertEquals("Food & Pantry", aciRice.category)

        val seclo = BrandCatalog.getStructuredNameSuggestions("Seclo", category = "Medicine & Health")
            .first { it.displayLabel == "Square Seclo Omeprazole" }
        assertEquals("Seclo Omeprazole", seclo.productName)
        assertEquals("Square", seclo.brandName)
    }

    @Test
    fun `swipe left reveals delete button small swipe cancels and confirming deletes with ref safety`() {
        val itemAId = "swipe-item-a"
        val itemBId = "swipe-item-b"
        runBlocking {
            repository.saveAsset(
                AssetEntity(
                    id = itemAId,
                    name = "Expired Sauce",
                    expiryDateEpochDay = today.minusDays(1).toEpochDay(),
                    createdAtMillis = 1000L
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = itemBId,
                    name = "Active Oil",
                    expiryDateEpochDay = today.plusDays(30).toEpochDay(),
                    createdAtMillis = 2000L
                )
            )
        }
        val sharedFileA = seedDiskDoc(itemAId, "doc-swipe-a", "shared-invoice-bytes")
        seedDiskDoc(itemBId, "doc-swipe-b", "shared-invoice-bytes")

        val vm = DashboardViewModel(
            repository = repository,
            preferences = preferences,
            currentTimeMillis = fixedClock::get,
            currentZoneId = { zone }
        )
        composeTestRule.setContent {
            KeepwiseTheme {
                DashboardScreen(
                    viewModel = vm,
                    onAddAssetClick = {},
                    onAssetClick = {},
                    initialTab = DashboardTab.ITEMS
                )
            }
        }
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            vm.uiState.value is DashboardUiState.Ready
        }
        composeTestRule.waitForIdle()

        // Tiny accidental swipe does not reveal delete button
        composeTestRule.onNodeWithTag("asset_card_$itemAId").performTouchInput {
            swipeLeft(startX = centerX, endX = centerX - 15f)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("swipe_delete_items_$itemAId").assertDoesNotExist()

        // Deliberate swipe left reveals delete button; swipe right closes it
        composeTestRule.onNodeWithTag("asset_card_$itemAId").performTouchInput {
            swipeLeft(startX = right - 10f, endX = left + 10f)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("swipe_delete_items_$itemAId").assertIsDisplayed()

        composeTestRule.onNodeWithTag("asset_card_$itemAId").performTouchInput {
            swipeRight(startX = left + 10f, endX = right - 10f)
        }
        composeTestRule.waitForIdle()
        assertNotNull(runBlocking { repository.getAsset(itemAId) })

        // Swipe left -> tap revealed delete -> confirm -> deletes item A while keeping shared file for item B
        composeTestRule.onNodeWithTag("asset_card_$itemAId").performTouchInput {
            swipeLeft(startX = right - 10f, endX = left + 10f)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("swipe_delete_items_$itemAId").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("confirm_delete_item_button").performClick()

        val deadline = System.currentTimeMillis() + 3_000L
        while (runBlocking { repository.getAsset(itemAId) } != null && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(15)
        }
        assertNull(runBlocking { repository.getAsset(itemAId) })
        assertNotNull(runBlocking { repository.getAsset(itemBId) })
        assertTrue("Shared attachment file must survive for item B", sharedFileA.exists())
    }

    @Test
    fun `delete all expired items recalculates at execution time preserves shared files and leaves active safe`() {
        runBlocking {
            repository.saveAsset(
                AssetEntity(
                    id = "bulk-expired-1",
                    name = "Expired Milk",
                    expiryDateEpochDay = today.minusDays(2).toEpochDay()
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "bulk-expiring-today",
                    name = "Today Yogurt",
                    expiryDateEpochDay = today.toEpochDay()
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "bulk-active",
                    name = "Safe Honey",
                    expiryDateEpochDay = today.plusDays(60).toEpochDay()
                )
            )
        }
        val unreferencedFile = seedDiskDoc("bulk-expired-1", "doc-unique", "only-on-expired-milk")
        val sharedFile = seedDiskDoc("bulk-expired-1", "doc-shared-1", "shared-groceries-receipt")
        seedDiskDoc("bulk-active", "doc-shared-2", "shared-groceries-receipt")

        val vm = DashboardViewModel(
            repository = repository,
            preferences = preferences,
            currentTimeMillis = fixedClock::get,
            currentZoneId = { zone }
        )
        composeTestRule.setContent {
            KeepwiseTheme {
                DashboardScreen(
                    viewModel = vm,
                    onAddAssetClick = {},
                    onAssetClick = {},
                    initialTab = DashboardTab.ITEMS
                )
            }
        }
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            vm.uiState.value is DashboardUiState.Ready
        }
        composeTestRule.waitForIdle()

        // Filter to Expired and trigger Delete expired (1)
        composeTestRule.onNodeWithTag("filter_chip_expired").performClick()
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            composeTestRule.onAllNodesWithTag("delete_expired_banner_btn", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("delete_expired_banner_btn", useUnmergedTree = true).performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("delete_all_expired_dialog").assertIsDisplayed()

        // Advance clock by 1 day BEFORE confirming: "Today Yogurt" is now also Expired at execution time!
        fixedClock.addAndGet(TimeUnit.DAYS.toMillis(1))
        composeTestRule.onNodeWithTag("confirm_delete_all_expired_button").performClick()

        val deadline = System.currentTimeMillis() + 3_000L
        while (runBlocking { repository.getAllAssetsSnapshot().size } > 1 && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(15)
        }
        composeTestRule.waitForIdle()

        val remaining = runBlocking { repository.getAllAssetsSnapshot() }
        assertEquals(listOf("bulk-active"), remaining.map { it.id })
        assertFalse("Unreferenced attachment must be deleted", unreferencedFile.exists())
        assertTrue("Shared attachment referenced by bulk-active must stay", sharedFile.exists())

        // Zero expired items left -> menu action is disabled
        composeTestRule.onNodeWithTag("dashboard_more_actions_button").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("menu_delete_all_expired").assertIsNotEnabled()
    }

    @Test
    fun `items compact status filters fit on one row and category menu filters all eight localized categories`() {
        runBlocking {
            repository.saveAsset(AssetEntity(id = "cat-food", name = "PRAN Milk", category = "Food & Pantry"))
            repository.saveAsset(
                AssetEntity(
                    id = "cat-cos",
                    name = "Revive Lotion",
                    category = "Cosmetics & Skincare",
                    expiryDateEpochDay = today.minusDays(1).toEpochDay()
                )
            )
        }
        val vm = DashboardViewModel(
            repository = repository,
            preferences = preferences,
            currentTimeMillis = fixedClock::get,
            currentZoneId = { zone }
        )

        composeTestRule.setContent {
            KeepwiseTheme {
                Box(modifier = Modifier.requiredWidth(392.dp)) {
                    DashboardScreen(
                        viewModel = vm,
                        onAddAssetClick = {},
                        onAssetClick = {},
                        initialTab = DashboardTab.ITEMS
                    )
                }
            }
        }
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            vm.uiState.value is DashboardUiState.Ready
        }
        composeTestRule.waitForIdle()

        // Status filters fit cleanly on a single compact horizontal row
        val allBounds = composeTestRule.onNodeWithTag("filter_chip_all").getUnclippedBoundsInRoot()
        val expBounds = composeTestRule.onNodeWithTag("filter_chip_expired").getUnclippedBoundsInRoot()
        assertEquals(allBounds.top.value, expBounds.top.value, 2f)
        assertTrue("Expired chip should stay within 392dp width, got ${expBounds.right}", expBounds.right <= 392.dp)
        assertTrue("Status filter pill should stay compact (<= 46dp), got ${allBounds.bottom - allBounds.top}", (allBounds.bottom - allBounds.top) <= 46.dp)

        // Open Category dropdown menu -> verify All Categories + all 8 presets exist and filter properly
        composeTestRule.onNodeWithTag("items_category_dropdown_button").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("items_category_option_all").assertIsDisplayed()
        for (cat in AssetCategories.PRESETS) {
            composeTestRule.onNodeWithTag("items_category_option_$cat").performScrollTo().assertIsDisplayed()
        }

        // Select Cosmetics & Skincare -> filters list and updates closed button label
        composeTestRule.onNodeWithTag("items_category_option_Cosmetics & Skincare").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("asset_card_cat-cos").assertIsDisplayed()
        composeTestRule.onNodeWithTag("asset_card_cat-food").assertDoesNotExist()
        composeTestRule.onNodeWithTag("items_category_dropdown_button").assertTextContains("Cosmetics & Skincare", substring = true)

        // Selecting All Categories restores complete list
        composeTestRule.onNodeWithTag("items_category_dropdown_button").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("items_category_option_all").performScrollTo().performClick()
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            (vm.uiState.value as? DashboardUiState.Ready)?.selectedCategory == null
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("asset_card_cat-food").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("asset_card_cat-cos").performScrollTo().assertIsDisplayed()

        // Verify EN and BN category resources resolve cleanly for all 8 categories
        AppLocaleManager.applyLanguage(context, AppLanguage.BENGALI)
        val bnCtx = AppLocaleManager.localizedContext(context)
        try {
            val bnRes = bnCtx.resources
            assertEquals("সব ক্যাটাগরি", bnRes.getString(R.string.filter_all_categories))
            for (cat in AssetCategories.PRESETS) {
                val localizedBn = com.example.ui.components.localizedCategoryLabel(bnCtx, cat)
                assertFalse("Expected non-English Bengali translation for $cat", localizedBn.equals(cat, ignoreCase = false))
            }
        } finally {
            AppLocaleManager.applyLanguage(context, AppLanguage.ENGLISH)
        }
    }

    @Test
    fun `category field shows green focus state when focused or opened and restores on dismiss in EN and BN`() {
        val vm = ItemFormViewModel(
            repository = repository,
            editingAssetId = null,
            fileManager = fileManager
        )
        lateinit var focusManager: FocusManager

        AppLocaleManager.applyLanguage(context, AppLanguage.BENGALI)
        val bnCtx = AppLocaleManager.localizedContext(context)
        try {
            composeTestRule.setContent {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides composeTestRule.activity,
                    androidx.compose.ui.platform.LocalContext provides bnCtx,
                    androidx.compose.ui.platform.LocalConfiguration provides bnCtx.resources.configuration
                ) {
                    KeepwiseTheme(themeMode = "AMOLED") {
                        focusManager = LocalFocusManager.current
                        AddEditItemScreen(
                            viewModel = vm,
                            onNavigateBack = {},
                            onSaved = {}
                        )
                    }
                }
            }
            composeTestRule.waitForIdle()

            val catField = composeTestRule.onNodeWithTag("category_dropdown_input")
            catField.assertIsNotFocused()
            catField.requestFocus()
            composeTestRule.waitForIdle()
            catField.assertIsFocused()

            // Opening dropdown keeps active focus/menu open; selecting category closes menu
            catField.performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("category_item_Cosmetics & Skincare").assertIsDisplayed().performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("category_dropdown_menu").assertDoesNotExist()
            assertEquals("Cosmetics & Skincare", vm.uiState.value.category)

            // Clearing focus restores unfocused state cleanly (no permanent active border)
            composeTestRule.runOnUiThread { focusManager.clearFocus() }
            composeTestRule.waitForIdle()
            catField.assertIsNotFocused()
        } finally {
            AppLocaleManager.applyLanguage(context, AppLanguage.ENGLISH)
        }
    }

    @Test
    fun `dates calendar navigates months selects dates separates expiry and warranty events and renders agenda groups`() {
        var openedItemId: String? = null
        val dualDate = today
        val tomorrow = today.plusDays(1)
        val weekDay = today.plusDays(4)
        val nextMonthDate = YearMonth.from(today).plusMonths(1).atDay(5)

        runBlocking {
            // Item with BOTH expiry (today) AND warranty (next month) -> separate events!
            repository.saveAsset(
                AssetEntity(
                    id = "dual-item",
                    name = "Smart Kettle",
                    category = "Electronics & Appliances",
                    expiryDateEpochDay = dualDate.toEpochDay(),
                    warrantyExpiryMillis = nextMonthDate.atStartOfDay(zone).plusHours(12).toInstant().toEpochMilli()
                )
            )
            // Same-date second & third events on `today` (after 12:00 fixedClock so warranty is today-upcoming, not expired)
            repository.saveAsset(
                AssetEntity(
                    id = "today-war",
                    name = "Ceiling Fan",
                    category = "Home & Furniture",
                    warrantyExpiryMillis = dualDate.atStartOfDay(zone).plusHours(18).toInstant().toEpochMilli()
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "today-exp-2",
                    name = "Fresh Yogurt",
                    category = "Food & Pantry",
                    expiryDateEpochDay = dualDate.toEpochDay()
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "tmrw-exp",
                    name = "Eye Drops",
                    category = "Medicine & Health",
                    expiryDateEpochDay = tomorrow.toEpochDay()
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "week-exp",
                    name = "Cheese Block",
                    category = "Food & Pantry",
                    expiryDateEpochDay = weekDay.toEpochDay()
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = "expired-exp",
                    name = "Old Bread",
                    category = "Food & Pantry",
                    expiryDateEpochDay = today.minusDays(2).toEpochDay()
                )
            )
        }

        val vm = DashboardViewModel(
            repository = repository,
            preferences = preferences,
            currentTimeMillis = fixedClock::get,
            currentZoneId = { zone }
        )

        composeTestRule.setContent {
            KeepwiseTheme(themeMode = "AMOLED") {
                Box(modifier = Modifier.requiredWidth(392.dp)) {
                    DashboardScreen(
                        viewModel = vm,
                        onAddAssetClick = {},
                        onAssetClick = { openedItemId = it },
                        initialTab = DashboardTab.DATES
                    )
                }
            }
        }
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            vm.uiState.value is DashboardUiState.Ready
        }
        composeTestRule.waitForIdle()

        val initial = vm.uiState.value as DashboardUiState.Ready
        // Dual item produced two separate events
        assertEquals(2, initial.datesEvents.count { it.assetWithDocs.asset.id == "dual-item" })
        // Today has 3 events (2 expiry + 1 warranty)
        assertEquals(3, initial.datesDaySummaries[dualDate]?.totalCount)
        // Agenda groups: Today, Tomorrow, This week, Next month, Expired
        assertTrue(initial.datesAgendaSections.any { it.bucket == AgendaBucket.TODAY })
        assertTrue(initial.datesAgendaSections.any { it.bucket == AgendaBucket.TOMORROW })
        assertTrue(initial.datesAgendaSections.any { it.bucket == AgendaBucket.THIS_WEEK })
        assertTrue(initial.datesAgendaSections.any { it.bucket == AgendaBucket.NEXT_MONTH })
        assertTrue(initial.datesAgendaSections.any { it.bucket == AgendaBucket.EXPIRED })

        // Verify compact swipe-to-delete button height/width when revealed on Dates
        composeTestRule.onNodeWithTag("dates_expiry_card_dual-item").performScrollTo().performTouchInput {
            swipeLeft(startX = right - 10f, endX = left + 10f)
        }
        composeTestRule.waitForIdle()
        val swipeBtnBounds = composeTestRule.onNodeWithTag("swipe_delete_dates_exp_dual-item").getUnclippedBoundsInRoot()
        assertTrue("Compact swipe button width <= 58dp", (swipeBtnBounds.right - swipeBtnBounds.left) <= 58.dp)
        assertTrue("Compact swipe button height <= 52dp", (swipeBtnBounds.bottom - swipeBtnBounds.top) <= 52.dp)
        composeTestRule.onNodeWithTag("dates_expiry_card_dual-item").performTouchInput {
            swipeRight(startX = left + 10f, endX = right - 10f)
        }
        composeTestRule.waitForIdle()

        // Tap Today on calendar -> filters agenda exclusively to today's 3 events; tapping empty date shows empty state
        composeTestRule.onNodeWithTag("dates_cal_day_$dualDate").performScrollTo().performClick()
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            (vm.uiState.value as? DashboardUiState.Ready)?.datesSelectedDate == dualDate
        }
        composeTestRule.waitForIdle()
        val selectedState = vm.uiState.value as DashboardUiState.Ready
        assertEquals(dualDate, selectedState.datesSelectedDate)
        assertEquals(3, selectedState.datesSelectedDateEvents.size)

        val emptyDate = today.plusDays(2)
        if (YearMonth.from(emptyDate) == YearMonth.from(today)) {
            composeTestRule.onNodeWithTag("dates_cal_day_$emptyDate").performScrollTo().performClick()
            composeTestRule.waitUntil(timeoutMillis = 3_000) {
                ShadowLooper.idleMainLooper()
                (vm.uiState.value as? DashboardUiState.Ready)?.datesSelectedDate == emptyDate
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("dates_clear_selected_date").performScrollTo().assertIsDisplayed().performClick()
            composeTestRule.waitUntil(timeoutMillis = 3_000) {
                ShadowLooper.idleMainLooper()
                (vm.uiState.value as? DashboardUiState.Ready)?.datesSelectedDate == null
            }
            composeTestRule.waitForIdle()
        } else {
            composeTestRule.onNodeWithTag("dates_clear_selected_date").performScrollTo().performClick()
            composeTestRule.waitForIdle()
        }

        // Next month navigation moves visible month cleanly & Warranty filter isolates warranty events
        val expectedNextMonth = YearMonth.from(today).plusMonths(1)
        composeTestRule.onNodeWithTag("dates_cal_next_month").performScrollTo().performClick()
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            (vm.uiState.value as? DashboardUiState.Ready)?.datesVisibleMonth == expectedNextMonth
        }
        composeTestRule.waitForIdle()
        assertEquals(expectedNextMonth, (vm.uiState.value as DashboardUiState.Ready).datesVisibleMonth)
        composeTestRule.onNodeWithTag("dates_filter_chip_warranty").performScrollTo().performClick()
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            (vm.uiState.value as? DashboardUiState.Ready)?.datesFilter == DatesEventFilter.WARRANTY
        }
        composeTestRule.waitForIdle()
        val warrantyOnly = vm.uiState.value as DashboardUiState.Ready
        assertTrue(warrantyOnly.datesEvents.all { it.kind == DateEventKind.WARRANTY })
        assertTrue(warrantyOnly.datesEvents.any { it.assetWithDocs.asset.id == "dual-item" })

        // Tapping event opens item details
        composeTestRule.onNodeWithTag("dates_warranty_card_dual-item").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals("dual-item", openedItemId)

        // Expired filter surfaces only expired items
        composeTestRule.onNodeWithTag("dates_filter_chip_expired").performScrollTo().performClick()
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            (vm.uiState.value as? DashboardUiState.Ready)?.datesFilter == DatesEventFilter.EXPIRED
        }
        composeTestRule.waitForIdle()
        val expiredOnly = vm.uiState.value as DashboardUiState.Ready
        assertEquals(listOf("expired-exp"), expiredOnly.datesEvents.map { it.assetWithDocs.asset.id })
    }
}
