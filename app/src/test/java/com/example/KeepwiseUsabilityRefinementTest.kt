package com.example

import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.domain.model.AssetCategories
import com.example.domain.model.BrandCatalog
import com.example.ui.itemform.AddEditItemScreen
import com.example.ui.itemform.ItemFormViewModel
import com.example.ui.dashboard.DashboardScreen
import com.example.ui.dashboard.DashboardTab
import com.example.ui.dashboard.DashboardViewModel
import com.example.ui.dashboard.applyDashboardTabSelection
import com.example.ui.dashboard.popNonOverviewDashboardTab
import com.example.ui.theme.KeepwiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class KeepwiseUsabilityRefinementTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var database: KeepwiseDatabase
    private lateinit var fileManager: DocumentStorageManager
    private lateinit var preferences: KeepwisePreferences
    private lateinit var repository: AssetRepositoryImpl

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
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
            if (database.isOpen) {
                database.close()
            }
            fileManager.clearAllStoredFiles()
        }
    }

    // 1. OVERVIEW BACK NAVIGATION SEQUENCES
    @Test
    fun `back on Overview exits app after Items to Overview sequence`() {
        val dashboardVm = DashboardViewModel(repository = repository, preferences = preferences)
        composeTestRule.setContent {
            KeepwiseTheme {
                DashboardScreen(
                    viewModel = dashboardVm,
                    onAddAssetClick = {},
                    onAssetClick = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("nav_tab_items").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_items").assertIsSelected()

        composeTestRule.onNodeWithTag("nav_tab_overview").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_overview").assertIsSelected()

        assertFalse(
            "BackHandler must be disabled when Overview is active",
            composeTestRule.activity.onBackPressedDispatcher.hasEnabledCallbacks()
        )
        composeTestRule.runOnUiThread {
            composeTestRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeTestRule.waitForIdle()
        assertTrue("Back on Overview must finish the activity", composeTestRule.activity.isFinishing)
    }

    @Test
    fun `back on Overview exits app after More to Overview sequence`() {
        val dashboardVm = DashboardViewModel(repository = repository, preferences = preferences)
        composeTestRule.setContent {
            KeepwiseTheme {
                DashboardScreen(
                    viewModel = dashboardVm,
                    onAddAssetClick = {},
                    onAssetClick = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("nav_tab_more").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_more").assertIsSelected()

        composeTestRule.onNodeWithTag("nav_tab_overview").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_overview").assertIsSelected()

        assertFalse(composeTestRule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
        composeTestRule.runOnUiThread {
            composeTestRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeTestRule.waitForIdle()
        assertTrue(composeTestRule.activity.isFinishing)
    }

    @Test
    fun `back on Overview exits app after Items to Overview to More to Overview sequence`() {
        val dashboardVm = DashboardViewModel(repository = repository, preferences = preferences)
        composeTestRule.setContent {
            KeepwiseTheme {
                DashboardScreen(
                    viewModel = dashboardVm,
                    onAddAssetClick = {},
                    onAssetClick = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("nav_tab_items").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_overview").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_more").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_overview").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("nav_tab_overview").assertIsSelected()
        assertFalse(composeTestRule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
        composeTestRule.runOnUiThread {
            composeTestRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeTestRule.waitForIdle()
        assertTrue(composeTestRule.activity.isFinishing)
    }

    @Test
    fun `back on non-Overview destinations returns directly to Overview without replaying prior main tabs`() {
        val dashboardVm = DashboardViewModel(repository = repository, preferences = preferences)
        composeTestRule.setContent {
            KeepwiseTheme {
                DashboardScreen(
                    viewModel = dashboardVm,
                    onAddAssetClick = {},
                    onAssetClick = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("nav_tab_items").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_dates").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_more").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_more").assertIsSelected()
        assertTrue(composeTestRule.activity.onBackPressedDispatcher.hasEnabledCallbacks())

        // First Back from More goes directly to Overview without replaying Dates or Items
        composeTestRule.runOnUiThread {
            composeTestRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeTestRule.waitForIdle()
        assertFalse(composeTestRule.activity.isFinishing)
        composeTestRule.onNodeWithTag("nav_tab_overview").assertIsSelected()

        // Second Back on Overview exits app
        assertFalse(composeTestRule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
        composeTestRule.runOnUiThread {
            composeTestRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeTestRule.waitForIdle()
        assertTrue(composeTestRule.activity.isFinishing)
    }

    @Test
    fun `dashboard tab history helper maintains flat Overview plus active tab hierarchy`() {
        val history = mutableListOf(DashboardTab.OVERVIEW)
        applyDashboardTabSelection(history, DashboardTab.ITEMS)
        applyDashboardTabSelection(history, DashboardTab.DATES)
        applyDashboardTabSelection(history, DashboardTab.MORE)
        assertEquals(listOf(DashboardTab.OVERVIEW, DashboardTab.MORE), history)

        assertEquals(DashboardTab.OVERVIEW, popNonOverviewDashboardTab(history))
        assertEquals(listOf(DashboardTab.OVERVIEW), history)

        applyDashboardTabSelection(history, DashboardTab.DATES)
        assertEquals(listOf(DashboardTab.OVERVIEW, DashboardTab.DATES), history)
        applyDashboardTabSelection(history, DashboardTab.OVERVIEW)
        assertEquals(listOf(DashboardTab.OVERVIEW), history)
    }

    // 2. FLOATING CHECKMARK SAVE BUTTON BEHAVIOR & VALIDATION PARITY
    @Test
    fun `floating checkmark stays visible while scrolling hides on IME and saves with validation parity`() {
        val formViewModel = ItemFormViewModel(
            repository = repository,
            editingAssetId = null,
            fileManager = fileManager
        )
        var imeVisible by mutableStateOf(false)
        var savedId by mutableStateOf<String?>(null)

        composeTestRule.setContent {
            KeepwiseTheme {
                AddEditItemScreen(
                    viewModel = formViewModel,
                    onNavigateBack = {},
                    onSaved = { savedId = it },
                    isImeVisibleOverride = imeVisible
                )
            }
        }

        // Visible initially as a circular touch target >= 48dp with Save Item contentDescription
        val fabNode = composeTestRule.onNodeWithTag("save_asset_button")
        fabNode.assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Save Item").assertIsDisplayed()
        val fabBounds = fabNode.getUnclippedBoundsInRoot()
        assertEquals(fabBounds.right - fabBounds.left, fabBounds.bottom - fabBounds.top)
        assertTrue((fabBounds.right - fabBounds.left) >= 48.dp)

        // Remains visible while scrolling down to Notes and Attachments
        composeTestRule.onNode(
            hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        ).performScrollToKey("section_attachments")
        composeTestRule.waitForIdle()
        fabNode.assertIsDisplayed()

        // Validation parity: empty name fails inline without navigating/saving
        fabNode.performClick()
        composeTestRule.waitForIdle()
        assertEquals("Item name is required", formViewModel.uiState.value.nameError)

        // Hides cleanly when IME keyboard is active and restores when dismissed
        imeVisible = true
        composeTestRule.waitForIdle()
        fabNode.assertDoesNotExist()

        imeVisible = false
        composeTestRule.waitForIdle()
        fabNode.assertIsDisplayed()

        // Scroll back to name, type valid custom entry, and double-tap FAB -> saves once
        composeTestRule.onNode(
            hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        ).performScrollToKey("section_name")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("asset_name_input").performTextInput("Electric Kettle")
        composeTestRule.waitForIdle()

        fabNode.performClick()
        fabNode.performClick()

        val deadline = System.currentTimeMillis() + 3_000L
        while (savedId == null && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        ShadowLooper.idleMainLooper()

        val savedAssets = runBlocking { repository.getAllAssetsSnapshot() }
        assertEquals(1, savedAssets.count { it.name == "Electric Kettle" })
    }

    // 3. COMPREHENSIVE OFFLINE ITEM NAME AUTOCOMPLETE
    @Test
    fun `item name catalog covers all categories ranks exact prefix partial and supports custom text`() {
        // Every Keepwise preset category provides relevant curated suggestions when queried
        val categorySampleQueries = mapOf(
            "Food & Pantry" to "Milk",
            "Medicine & Health" to "Paracetamol",
            "Cosmetics & Skincare" to "Sunscreen",
            "Personal Care" to "Shampoo",
            "Household Supplies" to "Detergent",
            "Home & Furniture" to "Cooker",
            "Electronics & Appliances" to "Laptop",
            "Other" to "Passport"
        )
        assertEquals(AssetCategories.PRESETS.toSet(), categorySampleQueries.keys)

        categorySampleQueries.forEach { (category, query) ->
            val suggestions = BrandCatalog.getNameSuggestions(
                query = query,
                previousNames = emptyList(),
                category = category
            )
            assertTrue("Expected offline suggestion for $category with query '$query'", suggestions.isNotEmpty())
        }

        // Exact -> prefix -> partial ranking and bounded count
        val ranked = BrandCatalog.getNameSuggestions(
            query = "milk",
            previousNames = listOf("Skim Milk Powder", "Fresh Farm Milk"),
            category = "Food & Pantry",
            limit = 5
        )
        assertTrue(ranked.size <= 5)
        assertEquals("Milk", ranked.first()) // Exact match ranks #1 even against user history substring matches
        assertTrue(ranked.indexOf("Skim Milk Powder") in 1..4)

        // Verify permissions stay minimal (notifications + Drive backup connectivity only)
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        val requested = packageInfo.requestedPermissions?.toList().orEmpty()
        assertTrue(requested.contains(android.Manifest.permission.INTERNET))
        assertFalse(requested.contains(android.Manifest.permission.ACCESS_FINE_LOCATION))
        assertFalse(requested.contains(android.Manifest.permission.READ_EXTERNAL_STORAGE))
    }

    @Test
    fun `item name autocomplete dropdown filters selects edits and saves custom names in AddEditItemScreen`() {
        val formViewModel = ItemFormViewModel(
            repository = repository,
            editingAssetId = null,
            fileManager = fileManager
        )
        composeTestRule.setContent {
            KeepwiseTheme {
                AddEditItemScreen(
                    viewModel = formViewModel,
                    onNavigateBack = {},
                    onSaved = {},
                    isImeVisibleOverride = false
                )
            }
        }

        val nameInput = composeTestRule.onNodeWithTag("asset_name_input")
        nameInput.performTextInput("Milk")
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("name_suggestions_menu").assertIsDisplayed()
        composeTestRule.onNodeWithTag("name_suggestion_item_Organic Milk").performClick()
        composeTestRule.waitForIdle()
        assertEquals("Organic Milk", formViewModel.uiState.value.name)

        // Post-selection editing places cursor at the end and allows custom free-text entry
        nameInput.performTextInput(" 1L")
        composeTestRule.waitForIdle()
        assertEquals("Organic Milk 1L", formViewModel.uiState.value.name)

        // Category changes + typing + autocomplete selection must not delay or hide Save button
        composeTestRule.onNodeWithTag("save_asset_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("category_dropdown_input").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("category_item_Medicine & Health").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("save_asset_button").assertIsDisplayed()

        nameInput.performTextReplacement("Homemade Kombucha")
        composeTestRule.waitForIdle()
        assertEquals("Homemade Kombucha", formViewModel.uiState.value.name)
        composeTestRule.onNodeWithTag("save_asset_button").assertIsDisplayed()
    }

    // 4. RESPONSIVE PAIRED FIELD LAYOUT (Product Details, Purchase Details, Item Specifications)
    @Test
    fun `item name spans full width while paired fields pair on standard width and stack on narrow or large font`() {
        val formViewModel = ItemFormViewModel(
            repository = repository,
            editingAssetId = null,
            fileManager = fileManager
        )
        var containerWidthDp by mutableStateOf(412.dp)
        var testFontScale by mutableStateOf(1.0f)

        composeTestRule.setContent {
            KeepwiseTheme {
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density = baseDensity.density, fontScale = testFontScale)
                ) {
                    Box(modifier = Modifier.requiredWidth(containerWidthDp)) {
                        AddEditItemScreen(
                            viewModel = formViewModel,
                            onNavigateBack = {},
                            onSaved = {},
                            isImeVisibleOverride = false
                        )
                    }
                }
            }
        }

        // Standard 412dp phone at normal fontScale -> Item Name is prominent full width; Brand + Category pair side by side at ~56dp standard height
        composeTestRule.waitForIdle()
        val stdNameBounds = composeTestRule.onNodeWithTag("asset_name_input").getUnclippedBoundsInRoot()
        val stdBrandBounds = composeTestRule.onNodeWithTag("asset_brand_input").getUnclippedBoundsInRoot()
        val stdCatBounds = composeTestRule.onNodeWithTag("category_dropdown_input").getUnclippedBoundsInRoot()
        val nameHeight = stdNameBounds.bottom - stdNameBounds.top
        val brandHeight = stdBrandBounds.bottom - stdBrandBounds.top
        val catHeight = stdCatBounds.bottom - stdCatBounds.top
        assertTrue("Expected prominent Item Name height >= 56.dp, was $nameHeight", nameHeight >= 55.9.dp)
        assertTrue("Expected standard Brand height >= 54.dp, was $brandHeight", brandHeight >= 54.dp)
        assertTrue(
            "Expected Brand ($brandHeight) and Category ($catHeight) consistent height",
            kotlin.math.abs(brandHeight.value - catHeight.value) <= 2f
        )
        assertTrue(
            "Expected Item Name to be significantly wider than Brand",
            (stdNameBounds.right - stdNameBounds.left) > (stdBrandBounds.right - stdBrandBounds.left) * 1.5f
        )
        assertTrue(
            "Expected Category to sit to the right of Brand on 412dp standard width",
            stdCatBounds.left > stdBrandBounds.right
        )

        // Check Expiry Date row width as full-width baseline
        val expiryDateBounds = composeTestRule.onNodeWithTag("pick_expiry_date_button").getUnclippedBoundsInRoot()

        // Check Quantity (~38%) & Unit (~62%) reduced height vs standard fields on 412dp width
        val listMatcher = hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        composeTestRule.onNode(listMatcher).performScrollToKey("section_quantity")
        composeTestRule.waitForIdle()
        val stdQtyBounds = composeTestRule.onNodeWithTag("asset_quantity_input").getUnclippedBoundsInRoot()
        val stdUnitBounds = composeTestRule.onNodeWithTag("asset_unit_selector").getUnclippedBoundsInRoot()
        val qtyHeight = stdQtyBounds.bottom - stdQtyBounds.top
        val unitHeight = stdUnitBounds.bottom - stdUnitBounds.top
        assertTrue("Expected Quantity compact accessible height >= 46.dp, was $qtyHeight", qtyHeight >= 45.9.dp)
        assertTrue(
            "Expected Quantity ($qtyHeight) smaller than standard Brand ($brandHeight)",
            qtyHeight < brandHeight
        )
        assertTrue(
            "Expected Quantity ($qtyHeight) and Unit ($unitHeight) balanced in height",
            kotlin.math.abs(qtyHeight.value - unitHeight.value) <= 2f
        )
        assertTrue("Expected Unit to sit right of Quantity", stdUnitBounds.left > stdQtyBounds.right)
        assertTrue(
            "Expected Unit wider than Quantity (~62/38 split)",
            (stdUnitBounds.right - stdUnitBounds.left) > (stdQtyBounds.right - stdQtyBounds.left) * 1.3f
        )

        // Check Purchase Details on 412dp width (Retailer + Price paired; full-width Purchase Date without currency dropdown)
        composeTestRule.onNode(listMatcher).performScrollToKey("section_purchase")
        composeTestRule.waitForIdle()
        val stdRetailerBounds = composeTestRule.onNodeWithTag("asset_retailer_input").getUnclippedBoundsInRoot()
        val stdPriceBounds = composeTestRule.onNodeWithTag("asset_price_input").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Price to sit to the right of Purchased From on 412dp width",
            stdPriceBounds.left > stdRetailerBounds.right
        )
        composeTestRule.onNodeWithTag("currency_dropdown_input").assertDoesNotExist()
        composeTestRule.onNodeWithTag("currency_selector_box").assertDoesNotExist()

        val stdPurchaseDateBounds = composeTestRule.onNodeWithTag("pick_purchase_date_button").getUnclippedBoundsInRoot()
        val expiryDateWidth = expiryDateBounds.right - expiryDateBounds.left
        val purchaseDateWidth = stdPurchaseDateBounds.right - stdPurchaseDateBounds.left
        assertTrue(
            "Expected Purchase Date ($purchaseDateWidth) to be full width matching Expiry Date ($expiryDateWidth)",
            kotlin.math.abs(purchaseDateWidth.value - expiryDateWidth.value) <= 2f
        )

        // Verify Purchase Date displays selected date directly in control using readable presentation
        val fixedPurchaseMillis = java.time.LocalDate.of(2026, 11, 26)
            .atStartOfDay(java.time.ZoneOffset.UTC)
            .toInstant()
            .toEpochMilli()
        formViewModel.onPurchaseDateSelected(fixedPurchaseMillis)
        composeTestRule.waitForIdle()
        val formattedPurchase = com.example.domain.model.KeepwiseFormatters.formatDate(fixedPurchaseMillis)
        composeTestRule.onNodeWithText("Purchase Date: $formattedPurchase").assertIsDisplayed()

        // Confirm entire Item Specifications section & fields are removed from Add Item UI
        composeTestRule.onNodeWithTag("asset_model_input").assertDoesNotExist()
        composeTestRule.onNodeWithTag("asset_serial_input").assertDoesNotExist()
        composeTestRule.onNodeWithTag("asset_location_input").assertDoesNotExist()
        composeTestRule.onNodeWithText("ITEM SPECIFICATIONS", ignoreCase = true).assertDoesNotExist()
        composeTestRule.onNodeWithText("Batch / Lot").assertDoesNotExist()
        composeTestRule.onNodeWithText("Room / Location").assertDoesNotExist()

        // Enlarged accessibility fontScale (1.35f) -> Brand + Category and Quantity + Unit stack cleanly
        testFontScale = 1.35f
        composeTestRule.waitForIdle()
        composeTestRule.onNode(listMatcher).performScrollToKey("section_name")
        composeTestRule.waitForIdle()
        val largeBrandBounds = composeTestRule.onNodeWithTag("asset_brand_input").getUnclippedBoundsInRoot()
        val largeCatBounds = composeTestRule.onNodeWithTag("category_dropdown_input").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Brand and Category to stack when fontScale > 1.15f",
            largeCatBounds.top >= largeBrandBounds.bottom
        )

        // Narrow 340dp screen width at normal fontScale -> Brand + Category stack cleanly
        testFontScale = 1.0f
        containerWidthDp = 340.dp
        composeTestRule.waitForIdle()
        val narrowBrandBounds = composeTestRule.onNodeWithTag("asset_brand_input").getUnclippedBoundsInRoot()
        val narrowCatBounds = composeTestRule.onNodeWithTag("category_dropdown_input").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Brand and Category to stack on 340dp narrow width",
            narrowCatBounds.top >= narrowBrandBounds.bottom
        )
    }

    // 5. COMPACT EXPIRY & WARRANTY PRESETS FIT IN ONE ROW WITH >= 48DP ACCESSIBLE TOUCH TARGETS
    @Test
    fun `expiry and warranty presets each fit five items in one row without clipping and preserve accessible targets`() {
        val formViewModel = ItemFormViewModel(
            repository = repository,
            editingAssetId = null,
            fileManager = fileManager
        )
        composeTestRule.setContent {
            KeepwiseTheme {
                Box(modifier = Modifier.requiredWidth(360.dp)) {
                    AddEditItemScreen(
                        viewModel = formViewModel,
                        onNavigateBack = {},
                        onSaved = {},
                        isImeVisibleOverride = false
                    )
                }
            }
        }
        composeTestRule.waitForIdle()

        // Expiry presets: exact 5 options in ONE non-clipped horizontal row
        val expiryRowBounds = composeTestRule.onNodeWithTag("expiry_presets_row").getUnclippedBoundsInRoot()
        val expiryTags = listOf("+3d", "+7d", "+14d", "+30d", "+90d").map { "expiry_preset_$it" }
        var prevExpiryRight = 0.dp
        expiryTags.forEachIndexed { index, tag ->
            val node = composeTestRule.onNodeWithTag(tag)
            node.assertIsDisplayed()
            val bounds = node.getUnclippedBoundsInRoot()
            assertTrue("Expected $tag height >= 48.dp touch target", (bounds.bottom - bounds.top) >= 48.dp)
            assertTrue("Expected $tag to fit on single row", bounds.top == expiryRowBounds.top && bounds.bottom == expiryRowBounds.bottom)
            assertTrue("Expected $tag not clipped past right edge", bounds.right <= expiryRowBounds.right + 0.5.dp)
            if (index > 0) {
                assertTrue("Expected $tag strictly right of previous chip", bounds.left >= prevExpiryRight - 0.5.dp)
            }
            prevExpiryRight = bounds.right
        }

        // Selecting +14d preserves calculation behavior
        composeTestRule.onNodeWithTag("expiry_preset_+14d").performClick()
        composeTestRule.waitForIdle()
        assertEquals(
            java.time.LocalDate.now().plusDays(14).toEpochDay(),
            formViewModel.uiState.value.expiryDateEpochDay
        )

        // Warranty presets: exact 5 options in ONE non-clipped horizontal row & purchase date dependency intact
        val listMatcher = hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        composeTestRule.onNode(listMatcher).performScrollToKey("section_warranty")
        composeTestRule.waitForIdle()

        val warrantyRowBounds = composeTestRule.onNodeWithTag("warranty_presets_row").getUnclippedBoundsInRoot()
        val warrantyTags = listOf("+6mo", "+1yr", "+2yr", "+3yr", "+5yr").map { "warranty_preset_$it" }
        var prevWarrantyRight = 0.dp
        warrantyTags.forEachIndexed { index, tag ->
            val node = composeTestRule.onNodeWithTag(tag)
            node.assertIsDisplayed()
            val bounds = node.getUnclippedBoundsInRoot()
            assertTrue("Expected $tag height >= 48.dp touch target", (bounds.bottom - bounds.top) >= 48.dp)
            assertTrue("Expected $tag to fit on single row", bounds.top == warrantyRowBounds.top && bounds.bottom == warrantyRowBounds.bottom)
            assertTrue("Expected $tag not clipped past right edge", bounds.right <= warrantyRowBounds.right + 0.5.dp)
            if (index > 0) {
                assertTrue("Expected $tag strictly right of previous chip", bounds.left >= prevWarrantyRight - 0.5.dp)
            }
            prevWarrantyRight = bounds.right
        }

        // Absent Purchase Date defaults base to today and computes warranty expiry cleanly
        composeTestRule.onNodeWithTag("warranty_preset_+1yr").performClick()
        composeTestRule.waitForIdle()
        val defaultPurchase = formViewModel.uiState.value.purchaseDateMillis
        assertTrue(defaultPurchase != null)
        assertEquals(
            com.example.domain.model.KeepwiseFormatters.addMonthsToDate(defaultPurchase!!, 12),
            formViewModel.uiState.value.warrantyExpiryMillis
        )

        // With explicit Purchase Date set, warranty preset calculates from that Purchase Date without overwriting it
        val fixedPurchase = java.time.LocalDate.of(2025, 1, 15)
            .atStartOfDay(java.time.ZoneOffset.UTC)
            .toInstant()
            .toEpochMilli()
        formViewModel.onPurchaseDateSelected(fixedPurchase)
        composeTestRule.onNodeWithTag("warranty_preset_+2yr").performClick()
        composeTestRule.waitForIdle()
        assertEquals(fixedPurchase, formViewModel.uiState.value.purchaseDateMillis)
        assertEquals(
            com.example.domain.model.KeepwiseFormatters.addMonthsToDate(fixedPurchase, 24),
            formViewModel.uiState.value.warrantyExpiryMillis
        )
    }

    // 6. SETTINGS-BASED CURRENCY FOR NEW ITEMS & DYNAMIC PRICE LABELS ACROSS ALL 8 CURRENCIES
    @Test
    fun `settings currency controls all eight dynamic Price labels reactively for new items`() {
        var activeCode by mutableStateOf("BDT")
        var currentVm by mutableStateOf(
            ItemFormViewModel(
                repository = repository,
                editingAssetId = null,
                fileManager = fileManager,
                preferences = preferences
            )
        )

        composeTestRule.setContent {
            KeepwiseTheme {
                AddEditItemScreen(
                    viewModel = currentVm,
                    onNavigateBack = {},
                    onSaved = {},
                    isImeVisibleOverride = false
                )
            }
        }

        val listMatcher = hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        composeTestRule.onNode(listMatcher).performScrollToKey("section_purchase")
        composeTestRule.waitForIdle()

        AssetCategories.CURRENCIES.forEach { code ->
            activeCode = code
            runBlocking { preferences.setDefaultCurrency(code) }
            currentVm = ItemFormViewModel(
                repository = repository,
                editingAssetId = null,
                fileManager = fileManager,
                preferences = preferences
            )
            composeTestRule.waitUntil(timeoutMillis = 3_000) {
                ShadowLooper.idleMainLooper()
                currentVm.uiState.value.currencyCode == code
            }
            composeTestRule.onNode(listMatcher).performScrollToKey("section_purchase")
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithText("Price ($code)").assertIsDisplayed()
        }

        // Reactive update while screen stays open: changing Settings GBP -> CAD updates Price label & saved record
        runBlocking { preferences.setDefaultCurrency("GBP") }
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            currentVm.uiState.value.currencyCode == "GBP"
        }
        composeTestRule.onNodeWithText("Price (GBP)").assertIsDisplayed()

        composeTestRule.onNode(listMatcher).performScrollToKey("section_name")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("asset_name_input").performTextInput("Tea Caddy")
        composeTestRule.onNode(listMatcher).performScrollToKey("section_purchase")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("asset_price_input").performTextInput("18.50")
        composeTestRule.onNodeWithTag("save_asset_button").performClick()

        val deadline = System.currentTimeMillis() + 3_000L
        while (currentVm.uiState.value.savedAssetId == null && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(15)
        }
        val saved = runBlocking { repository.getAsset(currentVm.uiState.value.savedAssetId!!) }!!.asset
        assertEquals("GBP", saved.currencyCode)
        assertEquals(18.50, saved.purchasePrice ?: 0.0, 0.001)
    }

    // 7. EXISTING ITEM PRESERVES CURRENCY, NUMERIC PRICE, AND HIDDEN SPECIFICATIONS ON EDIT
    @Test
    fun `editing existing item preserves stored currency price and specification columns even when hidden`() {
        val existingId = "existing-spec-currency-01"
        runBlocking {
            preferences.setDefaultCurrency("EUR")
            repository.saveAsset(
                com.example.data.db.AssetEntity(
                    id = existingId,
                    name = "Virgin Olive Oil",
                    brand = "Borges",
                    modelNumber = "750ml Glass",
                    serialNumber = "LOT-8842-B",
                    category = "Food & Pantry",
                    roomLocation = "Upper Pantry Shelf",
                    purchasePrice = 49.99,
                    currencyCode = "USD",
                    retailer = "FreshMart"
                )
            )
        }

        val editVm = ItemFormViewModel(
            repository = repository,
            editingAssetId = existingId,
            fileManager = fileManager,
            preferences = preferences
        )
        var savedId by mutableStateOf<String?>(null)
        composeTestRule.setContent {
            KeepwiseTheme {
                AddEditItemScreen(
                    viewModel = editVm,
                    onNavigateBack = {},
                    onSaved = { savedId = it },
                    isImeVisibleOverride = false
                )
            }
        }

        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            !editVm.uiState.value.isLoading
        }
        composeTestRule.waitForIdle()

        // Hidden specification fields do not appear in UI
        composeTestRule.onNodeWithTag("asset_model_input").assertDoesNotExist()
        composeTestRule.onNodeWithTag("asset_serial_input").assertDoesNotExist()
        composeTestRule.onNodeWithTag("asset_location_input").assertDoesNotExist()

        // Existing stored currency USD (not Settings EUR) drives Price label & keeps numeric amount intact
        val listMatcher = hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        composeTestRule.onNode(listMatcher).performScrollToKey("section_purchase")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Price (USD)").assertIsDisplayed()
        assertEquals("49.99", editVm.uiState.value.purchasePriceText)

        // Edit product name and save -> specification columns and USD currency survive untouched
        composeTestRule.onNode(listMatcher).performScrollToKey("section_name")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("asset_name_input").performTextReplacement("Extra Virgin Olive Oil")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("save_asset_button").performClick()

        val deadline = System.currentTimeMillis() + 3_000L
        while (savedId == null && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(15)
        }

        val reloaded = runBlocking { repository.getAsset(existingId) }!!.asset
        assertEquals("Extra Virgin Olive Oil", reloaded.name)
        assertEquals("USD", reloaded.currencyCode)
        assertEquals(49.99, reloaded.purchasePrice ?: 0.0, 0.001)
        assertEquals("750ml Glass", reloaded.modelNumber)
        assertEquals("LOT-8842-B", reloaded.serialNumber)
        assertEquals("Upper Pantry Shelf", reloaded.roomLocation)
    }

    // 8. SAVE FAB IMMEDIATE VISIBILITY ON PRODUCTION INSETS PATH (NO DELAY / NO INPUT REQUIRED)
    @Test
    fun `save fab is immediately visible on empty screen without override and ignores dirty validation changes`() {
        val formViewModel = ItemFormViewModel(
            repository = repository,
            editingAssetId = null,
            fileManager = fileManager,
            preferences = preferences
        )
        composeTestRule.setContent {
            KeepwiseTheme {
                AddEditItemScreen(
                    viewModel = formViewModel,
                    onNavigateBack = {},
                    onSaved = {}
                )
            }
        }

        // Frame 0: visible immediately when empty Add Item screen opens, without typing anything
        val fab = composeTestRule.onNodeWithTag("save_asset_button")
        fab.assertIsDisplayed()

        // Dirty validation error -> still visible
        fab.performClick()
        composeTestRule.waitForIdle()
        assertEquals("Item name is required", formViewModel.uiState.value.nameError)
        fab.assertIsDisplayed()

        // Valid dirty input -> still visible
        composeTestRule.onNodeWithTag("asset_name_input").performTextInput("Filter Coffee")
        composeTestRule.waitForIdle()
        fab.assertIsDisplayed()
    }
}
