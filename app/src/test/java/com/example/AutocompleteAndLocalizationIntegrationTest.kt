package com.example

import android.content.Context
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.crypto.CryptoKeyManager
import com.example.data.db.AssetEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.domain.model.AssetCategories
import com.example.ui.itemform.AddEditItemScreen
import com.example.ui.itemform.ItemFormViewModel
import com.example.ui.settings.SettingsScreen
import com.example.ui.settings.SettingsViewModel
import com.example.ui.theme.KeepwiseTheme
import com.example.util.AppLanguage
import com.example.util.AppLocaleManager
import com.example.worker.warranty.WarrantyAlertScheduler
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class AutocompleteAndLocalizationIntegrationTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var db: KeepwiseDatabase
    private lateinit var files: DocumentStorageManager
    private lateinit var repo: AssetRepositoryImpl
    private lateinit var initialDefaultLocale: Locale

    @Before
    fun setUp() {
        initialDefaultLocale = Locale.getDefault()
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("keepwise_app_locale", Context.MODE_PRIVATE).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, KeepwiseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        files = DocumentStorageManager(context)
        repo = AssetRepositoryImpl(databaseProvider = { db }, fileManager = files)
    }

    @After
    fun tearDown() {
        db.close()
        runBlocking { files.clearAllStoredFiles() }
        context.getSharedPreferences("keepwise_app_locale", Context.MODE_PRIVATE).edit().clear().commit()
        Locale.setDefault(initialDefaultLocale)
    }

    @Test
    fun `item form autocomplete isolates target field refreshes on category change and saves custom names`() = runBlocking {
        repo.saveAsset(
            AssetEntity(
                id = "hist-1",
                name = "Deshi Kalojira Rice",
                brand = "Aarong Earth",
                modelNumber = "",
                serialNumber = "",
                category = "Food & Pantry",
                roomLocation = "Kitchen",
                purchaseDateMillis = null,
                expiryDateEpochDay = null,
                warrantyExpiryMillis = null,
                quantity = 1.0,
                unit = "Kilograms",
                isArchived = false,
                purchasePrice = null,
                currencyCode = "BDT",
                retailer = "",
                notes = "",
                createdAtMillis = 1_000L,
                updatedAtMillis = 1_000L
            )
        )

        val vm = ItemFormViewModel(
            repository = repo,
            editingAssetId = null,
            fileManager = files
        )

        // Allow async loadSuggestions() to populate history
        val deadline = System.currentTimeMillis() + 5_000L
        while (vm.uiState.value.previousNames.isEmpty() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }

        // Pre-populate unrelated fields so we can verify autocomplete never overwrites them
        vm.onCategorySelected("Food & Pantry")
        vm.onExpiryEpochDaySelected(21_000L)
        vm.onPurchaseDateSelected(1_700_000_000_000L)
        vm.onWarrantyExpirySelected(1_730_000_000_000L)
        vm.onPriceChanged("250")
        vm.onQuantityChanged("2")
        vm.onUnitSelected("Litres")

        // User history + catalog suggestions work without clearing user values
        vm.onNameChanged("Deshi")
        assertTrue(vm.uiState.value.nameSuggestions.contains("Deshi Kalojira Rice"))

        vm.onNameChanged("PRAN")
        assertTrue(vm.uiState.value.nameSuggestions.contains("PRAN Mango Juice"))
        vm.onNameSuggestionSelected("PRAN Mango Juice")

        assertEquals("Mango Juice", vm.uiState.value.name)
        assertEquals("PRAN", vm.uiState.value.brand)
        assertTrue(vm.uiState.value.nameSuggestions.isEmpty())
        assertEquals("Food & Pantry", vm.uiState.value.category)
        assertEquals(21_000L, vm.uiState.value.expiryDateEpochDay)
        assertEquals(1_700_000_000_000L, vm.uiState.value.purchaseDateMillis)
        assertEquals(1_730_000_000_000L, vm.uiState.value.warrantyExpiryMillis)
        assertEquals("250", vm.uiState.value.purchasePriceText)
        assertEquals("2", vm.uiState.value.quantityText)
        assertEquals("Litres", vm.uiState.value.unit)

        // Category change updates active brand/name suggestions dynamically
        vm.onBrandChanged("Wal")
        vm.onCategorySelected("Electronics & Appliances")
        assertTrue(vm.uiState.value.brandSuggestions.contains("Walton"))
        vm.onBrandSuggestionSelected("Walton")
        assertEquals("Walton", vm.uiState.value.brand)
        assertTrue(vm.uiState.value.brandSuggestions.isEmpty())

        // Custom names not in the catalog can always be entered and saved cleanly
        vm.onNameChanged("Custom Artisanal Mortar")
        assertTrue(vm.uiState.value.nameSuggestions.isEmpty())
        vm.saveAsset()
        val saveDeadline = System.currentTimeMillis() + 5_000L
        while (vm.uiState.value.savedAssetId == null && System.currentTimeMillis() < saveDeadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        val savedId = vm.uiState.value.savedAssetId
        assertFalse(savedId.isNullOrBlank())
        val stored = repo.getAsset(savedId!!)?.asset
        assertEquals("Custom Artisanal Mortar", stored?.name)
        assertEquals("Walton", stored?.brand)
        assertEquals("Electronics & Appliances", stored?.category)
    }

    @Test
    fun `bengali locale resources resolve distinct strings and format arguments without changing english defaults`() {
        val enConfig = Configuration(context.resources.configuration).apply {
            setLocale(Locale.ENGLISH)
        }
        val bnConfig = Configuration(context.resources.configuration).apply {
            setLocale(Locale.forLanguageTag("bn-BD"))
        }
        val enContext = context.createConfigurationContext(enConfig)
        val bnContext = context.createConfigurationContext(bnConfig)

        assertEquals("Overview", enContext.getString(R.string.tab_overview))
        assertEquals("একনজর", bnContext.getString(R.string.tab_overview))
        assertEquals("Back Up Now", enContext.getString(R.string.action_backup_now))
        assertEquals("এখনই ব্যাকআপ নিন", bnContext.getString(R.string.action_backup_now))

        // Dynamic formatted resources must format cleanly in Bengali locale
        val replaceWarningBn = bnContext.getString(R.string.dialog_replace_confirm_body, 5, 2, 10, 4)
        assertTrue(replaceWarningBn.contains("5") || replaceWarningBn.contains("৫"))
        assertTrue(replaceWarningBn.contains("10") || replaceWarningBn.contains("১০"))
        val expiryTitleBn = bnContext.getString(R.string.notif_expiry_title_7d, "নাপা প্যারাসিটামল")
        assertTrue(expiryTitleBn.contains("নাপা প্যারাসিটামল"))

        // Internal database category identifiers remain untouched English constants
        assertEquals("Food & Pantry", AssetCategories.PRESETS.first())
    }

    @Test
    fun `language selector persists english and bengali selection across context wrapping and updates UI`() = runBlocking {
        // Default state leaves explicit locale unset (preserves existing install language)
        assertNull(AppLocaleManager.getExplicitLanguageTag(context))
        assertEquals("Overview", AppLocaleManager.wrapContext(context).getString(R.string.tab_overview))

        val prefs = KeepwisePreferences(context)
        val crypto = CryptoKeyManager(context)
        val warrantyScheduler = WarrantyAlertScheduler(context)
        val backupManager = KeepwiseBackupManager(context, repo, files, prefs)
        val settingsVm = SettingsViewModel(
            repository = repo,
            preferences = prefs,
            backupManager = backupManager,
            warrantyScheduler = warrantyScheduler,
            cryptoKeyManager = crypto,
            appContext = context
        )

        composeTestRule.setContent {
            KeepwiseTheme {
                SettingsScreen(viewModel = settingsVm, onNavigateBack = {})
            }
        }

        // Tap interactive Language row -> select বাংলা
        composeTestRule.onNodeWithTag("setting_row_language").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("language_selection_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("language_option_bn").performClick()
        composeTestRule.waitForIdle()

        val deadline = System.currentTimeMillis() + 3_000L
        while (prefs.getSnapshot().language != AppLanguage.BENGALI.storedValue && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        assertEquals(AppLanguage.BENGALI.storedValue, prefs.getSnapshot().language)
        assertEquals("bn", AppLocaleManager.getExplicitLanguageTag(context))

        // Simulated restart context resolves Bengali UI strings immediately
        val restartedBn = AppLocaleManager.wrapContext(context)
        assertEquals("একনজর", restartedBn.getString(R.string.tab_overview))
        assertEquals("ভাষা", restartedBn.getString(R.string.settings_language_label))
        assertEquals("এখনই ব্যাকআপ নিন", restartedBn.getString(R.string.action_backup_now))

        // Switching back to English persists and restores English UI strings
        AppLocaleManager.applyLanguage(context, AppLanguage.ENGLISH)
        prefs.setLanguage(AppLanguage.ENGLISH.storedValue)
        assertEquals("en", AppLocaleManager.getExplicitLanguageTag(context))
        val restartedEn = AppLocaleManager.wrapContext(context)
        assertEquals("Overview", restartedEn.getString(R.string.tab_overview))
        assertEquals("Back Up Now", restartedEn.getString(R.string.action_backup_now))
    }

    @Test
    fun `structured selection handles multiword, cross-category, Bengali, and brand-only entries without overwriting form state`() {
        val vm = ItemFormViewModel(
            repository = repo,
            editingAssetId = null,
            fileManager = files
        )
        vm.onExpiryEpochDaySelected(20_500L)
        vm.onWarrantyExpirySelected(1_800_000_000_000L)
        vm.onQuantityChanged("3")
        vm.onPriceChanged("1500")

        // Multiword product name + brand in Food & Pantry
        vm.onNameChanged("Radhuni Turmeric")
        vm.onNameSuggestionSelected("Radhuni Turmeric Powder")
        assertEquals("Turmeric Powder", vm.uiState.value.name)
        assertEquals("Radhuni", vm.uiState.value.brand)
        assertEquals("Food & Pantry", vm.uiState.value.category)

        // Cross-category selection switches category cleanly while preserving dates, quantity, and price
        vm.onNameChanged("Walton Refrig")
        vm.onNameSuggestionSelected("Walton Refrigerator")
        assertEquals("Refrigerator", vm.uiState.value.name)
        assertEquals("Walton", vm.uiState.value.brand)
        assertEquals("Electronics & Appliances", vm.uiState.value.category)
        assertEquals(20_500L, vm.uiState.value.expiryDateEpochDay)
        assertEquals(1_800_000_000_000L, vm.uiState.value.warrantyExpiryMillis)
        assertEquals("3", vm.uiState.value.quantityText)
        assertEquals("1500", vm.uiState.value.purchasePriceText)

        // Manual category override afterward remains possible
        vm.onCategorySelected("Home & Furniture")
        assertEquals("Home & Furniture", vm.uiState.value.category)

        // Bengali product selection populates Bengali product and brand names
        vm.onNameChanged("হলুদ")
        vm.onNameSuggestionSelected("রাঁধুনি হলুদ গুঁড়া")
        assertEquals("হলুদ গুঁড়া", vm.uiState.value.name)
        assertEquals("রাঁধুনি", vm.uiState.value.brand)
        assertEquals("Food & Pantry", vm.uiState.value.category)

        // Brand-only suggestion updates brand without overwriting custom item name or category
        vm.onNameChanged("Custom Spice Blend")
        vm.onBrandChanged("PR")
        vm.onBrandSuggestionSelected("PRAN")
        assertEquals("Custom Spice Blend", vm.uiState.value.name)
        assertEquals("PRAN", vm.uiState.value.brand)
        assertEquals("Food & Pantry", vm.uiState.value.category)
    }

    @Test
    fun `autocomplete popup stays compact with bounded height across standard and compact screen heights`() {
        val vm = ItemFormViewModel(
            repository = repo,
            editingAssetId = null,
            fileManager = files
        )
        val compactConfig = Configuration(context.resources.configuration).apply {
            screenHeightDp = 480
        }
        composeTestRule.setContent {
            CompositionLocalProvider(LocalConfiguration provides compactConfig) {
                KeepwiseTheme(themeMode = "AMOLED") {
                    Box(modifier = Modifier.requiredHeight(480.dp)) {
                        AddEditItemScreen(
                            viewModel = vm,
                            onNavigateBack = {},
                            onSaved = {},
                            isImeVisibleOverride = true
                        )
                    }
                }
            }
        }

        val nameInput = composeTestRule.onNodeWithTag("asset_name_input")
        nameInput.performTextInput("PRAN")
        composeTestRule.waitForIdle()

        val menu = composeTestRule.onNodeWithTag("name_suggestions_menu")
        menu.assertIsDisplayed()
        val bounds = menu.getUnclippedBoundsInRoot()
        val height = bounds.bottom - bounds.top
        assertTrue("Expected compact autocomplete popup height <= 170dp on 480dp screen, got $height", height <= 170.dp)

        // Scrolling inside menu and tapping item populates structured fields and dismisses popup
        composeTestRule.onNodeWithTag("name_suggestion_item_PRAN Mango Juice")
            .performScrollTo()
            .performClick()
        composeTestRule.waitForIdle()
        menu.assertDoesNotExist()
        assertEquals("Mango Juice", vm.uiState.value.name)
        assertEquals("PRAN", vm.uiState.value.brand)
        assertEquals("Food & Pantry", vm.uiState.value.category)
    }
}
