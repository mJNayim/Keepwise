package com.example

import android.content.Context
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.crypto.CryptoKeyManager
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.data.storage.IntegrityCheckResult
import com.example.domain.model.AssetCategories
import com.example.domain.model.DocumentType
import com.example.ui.itemform.ItemFormViewModel
import com.example.ui.dashboard.DashboardScreen
import com.example.ui.dashboard.DashboardTab
import com.example.ui.dashboard.DashboardViewModel
import com.example.ui.dashboard.applyDashboardTabSelection
import com.example.ui.dashboard.popNonOverviewDashboardTab
import com.example.ui.navigation.KeepwiseNavDisplay
import com.example.ui.navigation.KeepwiseRoute
import com.example.ui.notifications.NotificationsScreen
import com.example.ui.notifications.NotificationsViewModel
import com.example.ui.settings.BackupRestoreScreen
import com.example.ui.settings.SettingsScreen
import com.example.ui.settings.SettingsViewModel
import com.example.ui.theme.KeepwiseTheme
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.warranty.WarrantyAlertScheduler
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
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
class KeepwiseUiAndNavigationRefinementTest {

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
            fileManager = fileManager,
            expiryScheduler = ExpiryAlertScheduler(context),
            warrantyScheduler = WarrantyAlertScheduler(context)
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

    private fun seedDiskDocForItem(assetId: String, docId: String, content: String): File {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val sha256 = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val storedFile = fileManager.resolveSafeStoredFile(sha256)
        storedFile.parentFile?.mkdirs()
        storedFile.writeBytes(bytes)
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
                    addedAtMillis = System.currentTimeMillis()
                )
            )
        }
        return storedFile
    }

    // 1. OVERVIEW LONG-PRESS DELETION (RECENTLY ADDED + NEEDS ATTENTION + SHARED FILE INTEGRITY)
    @Test
    fun `overview long press deletes selected item safely while preserving siblings and shared files`() {
        val soonEpochDay = LocalDate.now(ZoneId.systemDefault()).plusDays(2).toEpochDay()
        val futureEpochDay = LocalDate.now(ZoneId.systemDefault()).plusDays(60).toEpochDay()

        val recentId = "overview-recent-milk"
        val attentionId = "overview-attention-meds"
        val siblingId = "overview-sibling-keep"

        runBlocking {
            repository.saveAsset(
                AssetEntity(
                    id = siblingId,
                    name = "Olive Oil",
                    category = "Food & Pantry",
                    expiryDateEpochDay = futureEpochDay,
                    createdAtMillis = 1000L
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = attentionId,
                    name = "Eye Drops",
                    category = "Medicine & Health",
                    expiryDateEpochDay = soonEpochDay,
                    createdAtMillis = 2000L
                )
            )
            repository.saveAsset(
                AssetEntity(
                    id = recentId,
                    name = "Greek Yogurt",
                    category = "Food & Pantry",
                    expiryDateEpochDay = futureEpochDay,
                    createdAtMillis = 3000L
                )
            )
        }

        // Seed unreferenced file for recentId and a shared SHA-256 file referenced by both attentionId and siblingId
        val uniqueFile = seedDiskDocForItem(recentId, "doc-yogurt", "yogurt-receipt-only")
        val sharedFileA = seedDiskDocForItem(attentionId, "doc-meds-shared", "shared-pharmacy-invoice")
        val sharedFileB = seedDiskDocForItem(siblingId, "doc-oil-shared", "shared-pharmacy-invoice")
        assertEquals(sharedFileA.absolutePath, sharedFileB.absolutePath)
        assertTrue(uniqueFile.exists() && sharedFileA.exists())

        val dashboardVm = DashboardViewModel(repository = repository, preferences = preferences)
        var openedDetailId by mutableStateOf<String?>(null)

        composeTestRule.setContent {
            KeepwiseTheme {
                DashboardScreen(
                    viewModel = dashboardVm,
                    onAddAssetClick = {},
                    onAssetClick = { openedDetailId = it },
                    initialTab = DashboardTab.OVERVIEW
                )
            }
        }

        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            runCatching {
                composeTestRule.onNodeWithTag("asset_card_$recentId").assertIsDisplayed()
                composeTestRule.onNodeWithTag("needs_attention_card_$attentionId").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }

        // No permanent delete buttons visible initially
        composeTestRule.onNodeWithTag("card_delete_button_$recentId").assertDoesNotExist()
        composeTestRule.onNodeWithTag("card_delete_button_$attentionId").assertDoesNotExist()

        // Normal tap on Overview card still opens Item Details
        composeTestRule.onNodeWithTag("asset_card_$siblingId").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals(siblingId, openedDetailId)
        openedDetailId = null

        // Long-press Recently Added card does NOT show long-press delete or delete the item
        composeTestRule.onNodeWithTag("asset_card_$recentId").performScrollTo().performTouchInput { longClick() }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("card_delete_button_$recentId").assertDoesNotExist()
        composeTestRule.onNodeWithTag("card_delete_button_$attentionId").assertDoesNotExist()
        composeTestRule.onNodeWithTag("swipe_delete_recent_$recentId").assertDoesNotExist()
        assertNotNull(runBlocking { repository.getAsset(recentId) })

        // Swipe-left Recently Added card -> reveals red delete action -> Cancel preserves item & file
        composeTestRule.onNodeWithTag("asset_card_$recentId").performScrollTo().performTouchInput {
            swipeLeft(startX = right - 10f, endX = left + 10f)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("swipe_delete_recent_$recentId").assertIsDisplayed()
        composeTestRule.onNodeWithTag("swipe_delete_attention_$attentionId").assertDoesNotExist()

        composeTestRule.onNodeWithTag("swipe_delete_recent_$recentId").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Delete Item?").assertIsDisplayed()
        composeTestRule.onNodeWithText("Are you sure you want to delete \"Greek Yogurt\"?").assertIsDisplayed()
        composeTestRule.onNodeWithTag("cancel_delete_item_button").performClick()
        composeTestRule.waitForIdle()
        assertNotNull(runBlocking { repository.getAsset(recentId) })
        assertTrue(uniqueFile.exists())
        composeTestRule.onNodeWithTag("swipe_delete_recent_$recentId").assertDoesNotExist()

        // Swipe-left Recently Added card -> confirm Delete -> removes item & unreferenced file
        composeTestRule.onNodeWithTag("asset_card_$recentId").performScrollTo().performTouchInput {
            swipeLeft(startX = right - 10f, endX = left + 10f)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("swipe_delete_recent_$recentId").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("confirm_delete_item_button").performClick()

        val deleteDeadline = System.currentTimeMillis() + 3_000L
        while (runBlocking { repository.getAsset(recentId) } != null && System.currentTimeMillis() < deleteDeadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(15)
        }
        composeTestRule.waitForIdle()
        assertNull(runBlocking { repository.getAsset(recentId) })
        assertFalse("Unreferenced disk file must be deleted", uniqueFile.exists())

        // Long-press Needs Attention does not trigger delete; swipe-left confirms deletion while keeping shared file!
        composeTestRule.onNodeWithTag("needs_attention_card_$attentionId").performScrollTo().performTouchInput { longClick() }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("card_delete_button_$attentionId").assertDoesNotExist()
        composeTestRule.onNodeWithTag("swipe_delete_attention_$attentionId").assertDoesNotExist()

        composeTestRule.onNodeWithTag("needs_attention_card_$attentionId").performScrollTo().performTouchInput {
            swipeLeft(startX = right - 10f, endX = left + 10f)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("swipe_delete_attention_$attentionId").assertIsDisplayed()
        composeTestRule.onNodeWithTag("swipe_delete_attention_$attentionId").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Are you sure you want to delete \"Eye Drops\"?").assertIsDisplayed()
        composeTestRule.onNodeWithTag("confirm_delete_item_button").performClick()

        val deleteAttentionDeadline = System.currentTimeMillis() + 3_000L
        while (runBlocking { repository.getAsset(attentionId) } != null && System.currentTimeMillis() < deleteAttentionDeadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(15)
        }
        composeTestRule.waitForIdle()

        assertNull(runBlocking { repository.getAsset(attentionId) })
        assertNotNull("Sibling item must stay intact", runBlocking { repository.getAsset(siblingId) })
        assertTrue(
            "Disk file shared with remaining sibling item must NOT be deleted",
            sharedFileB.exists()
        )
        assertEquals(1, runBlocking { repository.getAllAssetsSnapshot().size })
        assertEquals(1, runBlocking { repository.getAllDocumentsSnapshot().size })
    }

    // 2. MORE SUBSECTIONS & OVERVIEW BACK NAVIGATION IN REAL KEEPWISEDNAVDISPLAY
    @Test
    fun `all More subsections return to More on Back and preserve top-level Back and stack integrity`() {
        val container = KeepwiseAppContainer(context, repositoryOverride = repository)
        lateinit var navController: NavHostController

        composeTestRule.setContent {
            navController = rememberNavController()
            KeepwiseTheme {
                KeepwiseNavDisplay(
                    container = container,
                    navController = navController
                )
            }
        }
        composeTestRule.waitForIdle()

        fun pressSystemBack() {
            composeTestRule.runOnUiThread {
                composeTestRule.activity.onBackPressedDispatcher.onBackPressed()
            }
            ShadowLooper.idleMainLooper()
            composeTestRule.waitForIdle()
        }

        // Start on Overview, switch to More
        composeTestRule.onNodeWithTag("nav_tab_overview").assertIsSelected()
        composeTestRule.onNodeWithTag("nav_tab_more").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_more").assertIsSelected()

        // 1) Overview -> More -> Settings -> Back (system) -> More
        composeTestRule.onNodeWithTag("more_menu_settings").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Appearance").assertIsDisplayed()
        assertEquals(3, navController.currentBackStack.value.count { it.destination.route != null })

        pressSystemBack()
        composeTestRule.onNodeWithTag("nav_tab_more").assertIsSelected()
        composeTestRule.onNodeWithTag("more_menu_settings").assertIsDisplayed()
        assertEquals(2, navController.currentBackStack.value.count { it.destination.route != null })

        // 2) Overview -> More -> Notifications -> Back (system) -> More
        composeTestRule.onNodeWithTag("more_menu_notifications").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Notifications").assertIsDisplayed()
        pressSystemBack()
        composeTestRule.onNodeWithTag("nav_tab_more").assertIsSelected()
        composeTestRule.onNodeWithTag("more_menu_notifications").assertIsDisplayed()

        // 3) Overview -> More -> Documents -> Back (top bar) -> More
        composeTestRule.onNodeWithTag("more_menu_documents").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Documents").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Navigate back").performClick()
        ShadowLooper.idleMainLooper()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_more").assertIsSelected()
        composeTestRule.onNodeWithTag("more_menu_documents").assertIsDisplayed()

        // 4) Overview -> More -> Backup & Restore -> Back (system) -> More
        composeTestRule.onNodeWithTag("more_menu_backup_restore").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Backup & Restore").assertIsDisplayed()
        pressSystemBack()
        composeTestRule.onNodeWithTag("nav_tab_more").assertIsSelected()

        // 5) Items -> Dates -> More -> Settings -> Back -> More -> Back -> Overview -> Back exits
        composeTestRule.onNodeWithTag("nav_tab_items").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_items").assertIsSelected()

        composeTestRule.onNodeWithTag("nav_tab_dates").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_dates").assertIsSelected()

        composeTestRule.onNodeWithTag("nav_tab_more").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("more_menu_settings").performClick()
        composeTestRule.waitForIdle()

        // First Back: Settings -> More
        pressSystemBack()
        composeTestRule.onNodeWithTag("nav_tab_more").assertIsSelected()
        assertFalse(composeTestRule.activity.isFinishing)

        // Second Back: More -> Overview directly (skipping Dates & Items)
        pressSystemBack()
        composeTestRule.onNodeWithTag("nav_tab_overview").assertIsSelected()
        assertFalse(composeTestRule.activity.isFinishing)

        // Third Back: Overview exits activity
        assertFalse(composeTestRule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
        pressSystemBack()
        assertTrue("Back on Overview must finish activity", composeTestRule.activity.isFinishing)
    }

    // 3. IMPROVED CURRENCY SELECTOR MENU ACROSS WIDTHS & THEMES + EXISTING ITEM PRESERVATION
    @Test
    fun `refined currency selector menu displays symbols names codes checkmarks across themes and widths`() {
        val existingId = "existing-item-eur"
        runBlocking {
            repository.saveAsset(
                AssetEntity(
                    id = existingId,
                    name = "Espresso Machine",
                    category = "Electronics & Appliances",
                    purchasePrice = 499.0,
                    currencyCode = "EUR"
                )
            )
        }

        val settingsVm = SettingsViewModel(
            repository = repository,
            preferences = preferences,
            backupManager = KeepwiseBackupManager(context, repository, fileManager),
            warrantyScheduler = WarrantyAlertScheduler(context),
            cryptoKeyManager = CryptoKeyManager(context)
        )
        var widthDp by mutableStateOf(320.dp)
        var themeMode by mutableStateOf("AMOLED")
        var fontScale by mutableStateOf(1.15f)

        composeTestRule.setContent {
            KeepwiseTheme(themeMode = themeMode, useDynamicColor = false) {
                val base = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density = base.density, fontScale = fontScale)
                ) {
                    Box(modifier = Modifier.requiredWidth(widthDp)) {
                        SettingsScreen(
                            viewModel = settingsVm,
                            onNavigateBack = {}
                        )
                    }
                }
            }
        }

        // Wait for initial preferences state
        composeTestRule.waitUntil(timeoutMillis = 3_000L) {
            ShadowLooper.idleMainLooper()
            runCatching {
                composeTestRule.onNodeWithTag("setting_row_currency").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }

        // Open refined currency menu on narrow 320dp + AMOLED theme + 1.15x font scale
        composeTestRule.onNodeWithTag("setting_row_currency").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("currency_selector_menu").assertIsDisplayed()
        composeTestRule.onNodeWithText("Select Default Currency").assertIsDisplayed()

        // Default BDT selected with checkmark, name, symbol, and code
        composeTestRule.onNodeWithTag("currency_option_bdt").assertIsSelected()
        composeTestRule.onNodeWithTag("currency_check_bdt", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("currency_name_bdt", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("currency_code_bdt", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("currency_check_usd", useUnmergedTree = true).assertDoesNotExist()

        // Verify all 8 currencies remain present and aligned inside narrow menu width without overflow/overlap
        AssetCategories.SETTINGS_CURRENCY_OPTIONS.forEach { option ->
            val tag = option.code.lowercase()
            composeTestRule.onNodeWithTag("currency_option_$tag").performScrollTo().assertIsDisplayed()
            val nameBounds = composeTestRule.onNodeWithTag("currency_name_$tag", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val codeBounds = composeTestRule.onNodeWithTag("currency_code_$tag", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue(
                "Currency code ${option.code} must sit cleanly to the right of its name without overlap",
                codeBounds.left >= nameBounds.right
            )
            assertTrue(
                "Currency code ${option.code} must fit within menu width without clipping",
                (codeBounds.right - codeBounds.left) >= 16.dp
            )
        }

        // Select USD -> persists as default currency and updates Settings row value
        composeTestRule.onNodeWithTag("currency_option_usd").performScrollTo().performClick()
        val deadline = System.currentTimeMillis() + 5_000L
        while (runBlocking { preferences.getSnapshot().defaultCurrency } != "USD" && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            composeTestRule.waitForIdle()
            Thread.sleep(15)
        }
        assertEquals("USD", runBlocking { preferences.getSnapshot().defaultCurrency })
        composeTestRule.onNodeWithTag("currency_selector_menu").assertDoesNotExist()
        composeTestRule.onNodeWithText("USD").assertIsDisplayed()

        // Verify Light and Dark themes + standard width render menu cleanly with USD now checked
        listOf("LIGHT", "DARK").forEach { mode ->
            widthDp = 412.dp
            fontScale = 1.0f
            themeMode = mode
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("setting_row_currency").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("currency_option_usd").assertIsSelected()
            composeTestRule.onNodeWithTag("currency_check_usd", useUnmergedTree = true).assertIsDisplayed()
            composeTestRule.onNodeWithTag("currency_option_usd").performClick()
            composeTestRule.waitForIdle()
        }

        // Existing item keeps its original EUR currency while new items default to Settings USD
        val savedExisting = runBlocking { repository.getAsset(existingId) }
        assertNotNull(savedExisting)
        assertEquals("EUR", savedExisting!!.asset.currencyCode)

        val newItemVm = ItemFormViewModel(
            repository = repository,
            editingAssetId = null,
            fileManager = fileManager,
            preferences = preferences
        )
        val formDeadline = System.currentTimeMillis() + 3_000L
        while (newItemVm.uiState.value.currencyCode != "USD" && System.currentTimeMillis() < formDeadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(15)
        }
        assertEquals("USD", newItemVm.uiState.value.currencyCode)
    }

    // 4. NAVIGATION LOOP PREVENTION: SCENARIOS A-F IN REAL KEEPWISEDNAVDISPLAY
    @Test
    fun `scenario A exact failure sequence exits cleanly via Settings to More to Overview without replaying Items or Dates`() {
        runBlocking {
            repository.saveAsset(AssetEntity(id = "search-1", name = "Matcha Tea", category = "Food & Pantry"))
            repository.saveAsset(AssetEntity(id = "search-2", name = "Desk Lamp", category = "Home & Furniture"))
        }

        val container = KeepwiseAppContainer(context, repositoryOverride = repository)
        lateinit var navController: NavHostController

        composeTestRule.setContent {
            navController = rememberNavController()
            KeepwiseTheme {
                KeepwiseNavDisplay(
                    container = container,
                    navController = navController
                )
            }
        }
        composeTestRule.waitForIdle()

        fun pressSystemBack() {
            composeTestRule.runOnUiThread {
                composeTestRule.activity.onBackPressedDispatcher.onBackPressed()
            }
            ShadowLooper.idleMainLooper()
            composeTestRule.waitForIdle()
        }

        // Overview -> Items (enter search query) -> Dates -> More -> Settings
        composeTestRule.onNodeWithTag("nav_tab_overview").assertIsSelected()
        composeTestRule.onNodeWithTag("nav_tab_items").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("dashboard_search_input").performTextInput("Matcha")
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("nav_tab_dates").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_more").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("more_menu_settings").performClick()
        composeTestRule.waitForIdle()

        // Verify stack is [Overview, More, Settings] — Items & Dates are NOT in the back stack
        val routesAtSettings = navController.currentBackStack.value.filter { it.destination.route != null }
        assertEquals(3, routesAtSettings.size)
        assertTrue(routesAtSettings[0].destination.hasRoute<KeepwiseRoute.Overview>())
        assertTrue(routesAtSettings[1].destination.hasRoute<KeepwiseRoute.More>())
        assertTrue(routesAtSettings[2].destination.hasRoute<KeepwiseRoute.Settings>())
        assertTrue(composeTestRule.activity.onBackPressedDispatcher.hasEnabledCallbacks())

        // Back #1: Settings -> More
        pressSystemBack()
        composeTestRule.onNodeWithTag("nav_tab_more").assertIsSelected()
        assertFalse(composeTestRule.activity.isFinishing)
        assertEquals(2, navController.currentBackStack.value.count { it.destination.route != null })

        // Back #2: More -> Overview (Dates & Items are NOT replayed)
        pressSystemBack()
        composeTestRule.onNodeWithTag("nav_tab_overview").assertIsSelected()
        assertFalse(composeTestRule.activity.isFinishing)
        assertEquals(1, navController.currentBackStack.value.count { it.destination.route != null })
        assertFalse(
            "On Overview, NavHost Back callback must yield directly to system Activity finish",
            composeTestRule.activity.onBackPressedDispatcher.hasEnabledCallbacks()
        )

        // Verify Items search query stayed intact while switching tabs and visiting Settings
        composeTestRule.onNodeWithTag("nav_tab_items").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("asset_card_search-1").assertIsDisplayed()
        composeTestRule.onNodeWithTag("asset_card_search-2").assertDoesNotExist()
        pressSystemBack() // Items -> Overview
        composeTestRule.onNodeWithTag("nav_tab_overview").assertIsSelected()

        // Back #3: Overview exits Activity
        pressSystemBack()
        assertTrue(
            "Overview -> Items -> Dates -> More -> Settings -> Back -> More -> Back -> Overview -> Back must exit",
            composeTestRule.activity.isFinishing
        )
    }

    @Test
    fun `scenario B through F reversed tabs repeated More subsections and rapid Back consistency`() {
        val container = KeepwiseAppContainer(context, repositoryOverride = repository)
        lateinit var navController: NavHostController

        composeTestRule.setContent {
            navController = rememberNavController()
            KeepwiseTheme {
                KeepwiseNavDisplay(
                    container = container,
                    navController = navController
                )
            }
        }
        composeTestRule.waitForIdle()

        fun pressSystemBack() {
            composeTestRule.runOnUiThread {
                composeTestRule.activity.onBackPressedDispatcher.onBackPressed()
            }
            ShadowLooper.idleMainLooper()
            composeTestRule.waitForIdle()
        }

        // Scenario E: Repeated main-tab switching never accumulates back stack entries
        listOf("nav_tab_dates", "nav_tab_items", "nav_tab_more", "nav_tab_dates", "nav_tab_items", "nav_tab_more")
            .forEach { tabTag ->
                composeTestRule.onNodeWithTag(tabTag).performClick()
                composeTestRule.waitForIdle()
            }
        assertEquals(2, navController.currentBackStack.value.count { it.destination.route != null })

        // Scenario D: Reopen More -> Settings -> Back -> More 4 times without accumulating duplicates
        repeat(4) { iteration ->
            composeTestRule.onNodeWithTag("more_menu_settings").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithText("Appearance").assertIsDisplayed()
            assertEquals(
                "Iteration $iteration must keep stack height at 3",
                3,
                navController.currentBackStack.value.count { it.destination.route != null }
            )
            // Scenario F: Rapid double-tap on Settings top-bar Back must pop Settings once -> More
            val topBarBack = composeTestRule.onNodeWithTag("nav_back_button")
            topBarBack.performClick()
            runCatching { topBarBack.performClick() }
            ShadowLooper.idleMainLooper()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("nav_tab_more").assertIsSelected()
            assertEquals(2, navController.currentBackStack.value.count { it.destination.route != null })
        }

        // Verify helper unit invariants align with flat hierarchy
        val history = mutableListOf(DashboardTab.OVERVIEW)
        applyDashboardTabSelection(history, DashboardTab.DATES)
        applyDashboardTabSelection(history, DashboardTab.ITEMS)
        applyDashboardTabSelection(history, DashboardTab.MORE)
        assertEquals(listOf(DashboardTab.OVERVIEW, DashboardTab.MORE), history)
        assertEquals(DashboardTab.OVERVIEW, popNonOverviewDashboardTab(history))

        // Scenario B + Scenario F rapid system Back: Settings -> Back -> More -> Back -> Overview -> Back -> Exit
        composeTestRule.onNodeWithTag("more_menu_settings").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.runOnUiThread {
            composeTestRule.activity.onBackPressedDispatcher.onBackPressed()
            composeTestRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        ShadowLooper.idleMainLooper()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_tab_overview").assertIsSelected()
        assertFalse(composeTestRule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
        assertFalse(composeTestRule.activity.isFinishing)

        pressSystemBack()
        assertTrue(composeTestRule.activity.isFinishing)
    }

    // 5. OPTIMISTIC CURRENCY UPDATE, FAILURE RECONCILIATION & CONSECUTIVE WRITE SERIALIZATION
    @Test
    fun `currency selection updates UI state optimistically without snackbar churn and persists to DataStore`() {
        val settingsVm = SettingsViewModel(
            repository = repository,
            preferences = preferences,
            backupManager = KeepwiseBackupManager(context, repository, fileManager),
            warrantyScheduler = WarrantyAlertScheduler(context),
            cryptoKeyManager = CryptoKeyManager(context)
        )

        composeTestRule.setContent {
            KeepwiseTheme {
                SettingsScreen(
                    viewModel = settingsVm,
                    onNavigateBack = {}
                )
            }
        }

        composeTestRule.waitUntil(timeoutMillis = 3_000L) {
            ShadowLooper.idleMainLooper()
            runCatching {
                composeTestRule.onNodeWithTag("setting_row_currency").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }

        // Open menu and select EUR -> UI state reflects EUR immediately without feedback snackbar
        composeTestRule.onNodeWithTag("setting_row_currency").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("currency_option_eur").performScrollTo().performClick()
        assertEquals(
            "Settings UI state must update optimistically on currency selection",
            "EUR",
            settingsVm.uiState.value.settings.defaultCurrency
        )
        composeTestRule.waitForIdle()
        assertNull("Currency selection should not trigger redundant snackbar", settingsVm.uiState.value.feedbackMessage)
        composeTestRule.onNodeWithText("Default currency set to", substring = true).assertDoesNotExist()
        composeTestRule.onNodeWithText("EUR").assertIsDisplayed()

        // DataStore background persistence catches up cleanly on Dispatchers.IO
        val deadline = System.currentTimeMillis() + 5_000L
        while (runBlocking { preferences.getSnapshot().defaultCurrency } != "EUR" && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(15)
        }
        assertEquals("EUR", runBlocking { preferences.getSnapshot().defaultCurrency })
    }

    @Test
    fun `failed currency persistence reconciles UI back to stored value and notifies user cleanly`() {
        runBlocking { preferences.setDefaultCurrency("BDT") }
        val writeFailedSignal = CompletableDeferred<Unit>()
        val failingVm = SettingsViewModel(
            repository = repository,
            preferences = preferences,
            backupManager = KeepwiseBackupManager(context, repository, fileManager),
            warrantyScheduler = WarrantyAlertScheduler(context),
            cryptoKeyManager = CryptoKeyManager(context),
            currencyWriter = { _ ->
                delay(40)
                writeFailedSignal.complete(Unit)
                throw IOException("Simulated DataStore disk failure")
            }
        )

        composeTestRule.setContent {
            KeepwiseTheme {
                SettingsScreen(
                    viewModel = failingVm,
                    onNavigateBack = {}
                )
            }
        }

        composeTestRule.waitUntil(timeoutMillis = 3_000L) {
            ShadowLooper.idleMainLooper()
            failingVm.uiState.value.settings.defaultCurrency == "BDT"
        }

        // Tap USD -> UI shows USD optimistically immediately, then reconciles to BDT after IO failure
        composeTestRule.onNodeWithTag("setting_row_currency").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("currency_option_usd").performScrollTo().performClick()
        assertEquals("USD", failingVm.uiState.value.settings.defaultCurrency)

        runBlocking { writeFailedSignal.await() }
        val reconcileDeadline = System.currentTimeMillis() + 3_000L
        while (failingVm.uiState.value.settings.defaultCurrency != "BDT" && System.currentTimeMillis() < reconcileDeadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(15)
        }
        composeTestRule.waitForIdle()

        assertEquals(
            "Failed persistence must reconcile UI back to actual persisted DataStore currency",
            "BDT",
            failingVm.uiState.value.settings.defaultCurrency
        )
        assertEquals("BDT", runBlocking { preferences.getSnapshot().defaultCurrency })
        composeTestRule.onNodeWithText("Couldn't save default currency", substring = true).assertIsDisplayed()
    }

    @Test
    fun `rapid consecutive currency selections serialize cleanly and never let older writes overwrite latest`() {
        val persistedSequence = CopyOnWriteArrayList<String>()
        val usdWriteStarted = CompletableDeferred<Unit>()
        val allowUsdFinish = CompletableDeferred<Unit>()
        val finalPersisted = CompletableDeferred<Unit>()
        val serializedVm = SettingsViewModel(
            repository = repository,
            preferences = preferences,
            backupManager = KeepwiseBackupManager(context, repository, fileManager),
            warrantyScheduler = WarrantyAlertScheduler(context),
            cryptoKeyManager = CryptoKeyManager(context),
            currencyWriter = { code ->
                if (code == "USD") {
                    usdWriteStarted.complete(Unit)
                    allowUsdFinish.await()
                } else {
                    delay(20)
                }
                preferences.setDefaultCurrency(code)
                persistedSequence.add(code)
                if (code == "GBP") {
                    finalPersisted.complete(Unit)
                }
            }
        )

        composeTestRule.setContent {
            KeepwiseTheme {
                SettingsScreen(
                    viewModel = serializedVm,
                    onNavigateBack = {}
                )
            }
        }

        composeTestRule.waitUntil(timeoutMillis = 3_000L) {
            ShadowLooper.idleMainLooper()
            runCatching {
                composeTestRule.onNodeWithTag("setting_row_currency").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }

        // Start USD write and hold it in-flight, then tap EUR and GBP rapidly
        serializedVm.setDefaultCurrency("USD")
        runBlocking { usdWriteStarted.await() }
        serializedVm.setDefaultCurrency("EUR")
        serializedVm.setDefaultCurrency("GBP")
        ShadowLooper.idleMainLooper()
        composeTestRule.waitForIdle()
        assertEquals("GBP", serializedVm.uiState.value.settings.defaultCurrency)

        // Allow in-flight USD write to finish; UI must remain GBP, superseded EUR must be skipped, and GBP must finish last
        allowUsdFinish.complete(Unit)
        runBlocking { finalPersisted.await() }
        val settledDeadline = System.currentTimeMillis() + 3_000L
        while (runBlocking { preferences.getSnapshot().defaultCurrency } != "GBP" && System.currentTimeMillis() < settledDeadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(15)
        }
        ShadowLooper.idleMainLooper()
        composeTestRule.waitForIdle()

        assertEquals("GBP", runBlocking { preferences.getSnapshot().defaultCurrency })
        assertEquals("GBP", serializedVm.uiState.value.settings.defaultCurrency)
        assertEquals(listOf("USD", "GBP"), persistedSequence.toList())
    }

    // 6. LEGACY TERMINOLOGY CLEANUP & COMPATIBILITY IDENTIFIER AUDIT
    @Test
    fun `user facing strings use Keepwise Item terminology while compatibility storage IDs remain intact`() {
        assertEquals("Keepwise", context.getString(R.string.app_name))
        assertEquals("Add Item", context.getString(R.string.add_item_title))
        assertEquals("Edit Item", context.getString(R.string.edit_item_title))
        assertEquals("Item Details", context.getString(R.string.item_detail_title))
        assertEquals("Delete Item", context.getString(R.string.action_delete_item))
        assertEquals("Backup Data", context.getString(R.string.action_export_backup))
        assertEquals("Import Data", context.getString(R.string.action_import_backup))

        val subtitle = context.getString(R.string.app_subtitle)
        assertFalse(subtitle.contains("Vault", ignoreCase = true))
        assertFalse(subtitle.contains("Asset", ignoreCase = true))

        // Verify upgrade-critical identifiers remained unchanged
        assertEquals("com.keepwise.app", context.packageName)
        assertTrue(BuildConfig.VERSION_CODE >= 17)
        assertEquals("home_vault_encrypted.db", KeepwiseDatabase.DATABASE_NAME)
        assertEquals("vault_docs", DocumentStorageManager.STORAGE_DOCS_DIR)
        assertEquals("home_vault_crypto_prefs", CryptoKeyManager.CRYPTO_PREFS_NAME)
    }

    // 7. SIMPLIFIED BACKUP & RESTORE DIALOG UI, SMALL SCREEN LAYOUT, MERGE/REPLACE & WRONG PASSPHRASE SAFETY
    private fun createSeededHvBackupFile(passphrase: String): Pair<File, String> {
        val backupAssetId = "backup-item-espresso"
        val docBytes = "Espresso warranty card bytes".toByteArray(Charsets.UTF_8)
        val sha256 = runBlocking { fileManager.writeVerifiedBytes(docBytes) }
        runBlocking {
            repository.saveAsset(
                AssetEntity(
                    id = backupAssetId,
                    name = "Backup Espresso Maker",
                    category = "Electronics & Appliances",
                    purchasePrice = 399.0,
                    currencyCode = "USD"
                )
            )
            database.documentDao().upsertDocument(
                DocumentEntity(
                    id = "backup-doc-1",
                    assetId = backupAssetId,
                    displayName = "espresso_warranty.pdf",
                    mimeType = "application/pdf",
                    sha256 = sha256,
                    sizeBytes = docBytes.size.toLong(),
                    docType = "WARRANTY_CARD"
                )
            )
        }

        val backupManager = KeepwiseBackupManager(context, repository, fileManager)
        val outFile = File(context.cacheDir, "test_backup_${System.nanoTime()}.hvbackup")
        runBlocking {
            outFile.outputStream().use { stream ->
                backupManager.exportToStream(stream, passphrase.toCharArray())
            }
            // Reset repository so each test seeds its own local pre-restore inventory cleanly
            database.documentDao().deleteAllDocuments()
            database.assetDao().deleteAllAssets()
            fileManager.clearAllStoredFiles()
        }
        return outFile to sha256
    }

    @Config(sdk = [36], qualifiers = "w320dp-h640dp-420dpi")
    @Test
    fun `simplified Backup & Restore screen and Restore Backup dialog work on small screens and execute Merge mode`() {
        val (backupFile, backedUpSha) = createSeededHvBackupFile("KeepwisePass123!")
        try {
            runBlocking {
                repository.saveAsset(AssetEntity(id = "local-existing-item", name = "Existing Blender", category = "Home & Furniture"))
            }

            val settingsVm = SettingsViewModel(
                repository = repository,
                preferences = preferences,
                backupManager = KeepwiseBackupManager(context, repository, fileManager),
                warrantyScheduler = WarrantyAlertScheduler(context),
                cryptoKeyManager = CryptoKeyManager(context)
            )

            // Render on narrow 320dp screen + 1.15x font scale first without dialog, then open dialog
            var activeImportUri by mutableStateOf<Uri?>(null)
            composeTestRule.setContent {
                KeepwiseTheme {
                    val base = LocalDensity.current
                    CompositionLocalProvider(
                        LocalDensity provides Density(density = base.density, fontScale = 1.15f)
                    ) {
                        Box(modifier = Modifier.requiredWidth(320.dp)) {
                            BackupRestoreScreen(
                                viewModel = settingsVm,
                                onNavigateBack = {},
                                initialImportUri = activeImportUri
                            )
                        }
                    }
                }
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithText("Google Drive & device backups").assertIsDisplayed()
            composeTestRule.onNodeWithText("Offline device backups").assertDoesNotExist()
            composeTestRule.onNodeWithText("Backups stay offline", substring = true).assertDoesNotExist()

            activeImportUri = Uri.fromFile(backupFile)
            val openDeadline = System.currentTimeMillis() + 5_000L
            while (settingsVm.uiState.value.pendingFullImportUri == null && System.currentTimeMillis() < openDeadline) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(20)
            }
            composeTestRule.waitForIdle()

            // Background screen simplified wording
            composeTestRule.onNodeWithText("Google Drive & device backups").assertIsDisplayed()
            composeTestRule.onNodeWithText("Offline device backups").assertDoesNotExist()
            composeTestRule.onNodeWithText("Encrypted Local Archives").assertDoesNotExist()
            composeTestRule.onNodeWithText("Backup Your Keepwise Data").assertDoesNotExist()

            // Legacy password-protected restore dialog wording
            composeTestRule.onNode(hasText("Restore Backup") and hasAnyAncestor(isDialog())).assertIsDisplayed()
            composeTestRule.onNodeWithText("Backup Password").assertIsDisplayed()
            composeTestRule.onNodeWithTag("import_passphrase_input").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithText("Enter password").assertIsDisplayed()
            composeTestRule.onNodeWithText("Enter Backup Passphrase").assertDoesNotExist()
            composeTestRule.onNodeWithText("Enter the passphrase used when this backup was created.").assertDoesNotExist()
            composeTestRule.onNodeWithText("Add backup items to existing items").assertDoesNotExist()
            composeTestRule.onNodeWithText("Replace existing items with backup").assertDoesNotExist()

            composeTestRule.onNodeWithText("Restore Mode").assertIsDisplayed()
            composeTestRule.onNodeWithText("Merge with existing data").assertIsDisplayed()
            composeTestRule.onNodeWithText("Add or update items from this backup while keeping other items already on your phone.").assertIsDisplayed()
            composeTestRule.onNodeWithText("Replace existing data").assertIsDisplayed()
            composeTestRule.onNodeWithText("Remove your current items and documents, then replace them with this backup and its settings.").assertIsDisplayed()

            // Dialog mode cards fit comfortably inside 320dp screen bounds without horizontal overflow
            val mergeCardBounds = composeTestRule.onNodeWithTag("restore_option_merge").getUnclippedBoundsInRoot()
            val replaceCardBounds = composeTestRule.onNodeWithTag("restore_option_replace").getUnclippedBoundsInRoot()
            assertTrue(mergeCardBounds.right <= 320.dp)
            assertTrue(replaceCardBounds.right <= 320.dp)

            // Restore disabled while passphrase is empty; visibility toggle & whole-card selection work
            composeTestRule.onNodeWithTag("dialog_confirm_import_button").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("import_passphrase_visibility_toggle").performClick()
            composeTestRule.onNodeWithTag("restore_option_replace").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("restore_option_replace").assertIsSelected()
            composeTestRule.onNodeWithTag("restore_option_merge").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("restore_option_merge").assertIsSelected()

            // Enter valid passphrase -> Restore becomes enabled and executes Merge
            composeTestRule.onNodeWithTag("import_passphrase_input").performTextInput("KeepwisePass123!")
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("dialog_confirm_import_button").assertIsEnabled().performClick()

            val deadline = System.currentTimeMillis() + 8_000L
            while (runBlocking { repository.getAllAssetsSnapshot().size } < 2 && System.currentTimeMillis() < deadline) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(20)
            }
            composeTestRule.waitForIdle()

            val restoredItems = runBlocking { repository.getAllAssetsSnapshot() }
            assertEquals(2, restoredItems.size)
            assertTrue(restoredItems.any { it.name == "Existing Blender" })
            assertTrue(restoredItems.any { it.name == "Backup Espresso Maker" })
            assertTrue(
                runBlocking { fileManager.verifyIntegrity(backedUpSha, "Espresso warranty card bytes".toByteArray().size.toLong()) }
                    is IntegrityCheckResult.Verified
            )
        } finally {
            backupFile.delete()
        }
    }

    @Test
    fun `simplified Restore Backup dialog enforces destructive Replace confirmation and handles invalid passphrase`() {
        val (backupFile, backedUpSha) = createSeededHvBackupFile("CorrectSecret#99")
        try {
            runBlocking {
                repository.saveAsset(AssetEntity(id = "local-to-replace", name = "Old Kettle", category = "Home & Furniture"))
            }

            var activeUri by mutableStateOf<Uri?>(Uri.fromFile(backupFile))
            val settingsVm = SettingsViewModel(
                repository = repository,
                preferences = preferences,
                backupManager = KeepwiseBackupManager(context, repository, fileManager),
                warrantyScheduler = WarrantyAlertScheduler(context),
                cryptoKeyManager = CryptoKeyManager(context)
            )

            composeTestRule.setContent {
                KeepwiseTheme {
                    BackupRestoreScreen(
                        viewModel = settingsVm,
                        onNavigateBack = {},
                        initialImportUri = activeUri
                    )
                }
            }
            val initDeadline = System.currentTimeMillis() + 5_000L
            while (settingsVm.uiState.value.pendingFullImportUri == null && System.currentTimeMillis() < initDeadline) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(20)
            }
            composeTestRule.waitForIdle()

            // 1. Invalid passphrase under Merge produces clear error and preserves existing items
            composeTestRule.onNodeWithTag("import_passphrase_input").performTextInput("WrongPass!")
            composeTestRule.onNodeWithTag("dialog_confirm_import_button").performClick()

            val errDeadline = System.currentTimeMillis() + 8_000L
            while (settingsVm.uiState.value.feedbackMessage == null && System.currentTimeMillis() < errDeadline) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(20)
            }
            composeTestRule.waitForIdle()
            assertTrue(settingsVm.uiState.value.isFeedbackError)
            composeTestRule.onNodeWithText("Incorrect passphrase", substring = true).assertIsDisplayed()
            assertEquals(1, runBlocking { repository.getAllAssetsSnapshot().size })
            assertEquals("Old Kettle", runBlocking { repository.getAllAssetsSnapshot().first().name })

            // Reopen dialog cleanly by changing URI param for Replace mode verification
            activeUri = null
            composeTestRule.waitForIdle()
            activeUri = Uri.fromFile(backupFile)
            val reopenDeadline = System.currentTimeMillis() + 5_000L
            while (settingsVm.uiState.value.pendingFullImportUri == null && System.currentTimeMillis() < reopenDeadline) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(20)
            }
            composeTestRule.waitForIdle()

            // 2. Replace mode triggers destructive confirmation before running replace
            composeTestRule.onNodeWithTag("import_passphrase_input").performTextInput("CorrectSecret#99")
            composeTestRule.onNodeWithTag("restore_option_replace").performClick()
            composeTestRule.onNodeWithTag("dialog_confirm_import_button").performClick()
            composeTestRule.waitForIdle()

            // Confirmation dialog appears before replacing data
            composeTestRule.onNodeWithText("Replace Existing Data?").assertIsDisplayed()
            assertEquals("Old Kettle", runBlocking { repository.getAllAssetsSnapshot().first().name })

            // Confirm destructive replace -> Old Kettle removed, backup item + document restored
            composeTestRule.onNodeWithTag("dialog_confirm_replace_button").performClick()
            val replaceDeadline = System.currentTimeMillis() + 8_000L
            while (runBlocking { repository.getAsset("backup-item-espresso") } == null && System.currentTimeMillis() < replaceDeadline) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(20)
            }
            composeTestRule.waitForIdle()

            val afterReplace = runBlocking { repository.getAllAssetsSnapshot() }
            assertEquals(1, afterReplace.size)
            assertEquals("Backup Espresso Maker", afterReplace.first().name)
            assertNull(runBlocking { repository.getAsset("local-to-replace") })
            assertTrue(
                runBlocking { fileManager.verifyIntegrity(backedUpSha, "Espresso warranty card bytes".toByteArray().size.toLong()) }
                    is IntegrityCheckResult.Verified
            )
        } finally {
            backupFile.delete()
        }
    }

    @Test
    fun `settings hides duplicate About section while notifications preserves compact schedule switches`() {
        val settingsVm = SettingsViewModel(
            repository = repository,
            preferences = preferences,
            backupManager = KeepwiseBackupManager(context, repository, fileManager),
            warrantyScheduler = WarrantyAlertScheduler(context),
            cryptoKeyManager = CryptoKeyManager(context)
        )
        val notifVm = NotificationsViewModel(
            preferences = preferences,
            repository = repository,
            expiryScheduler = ExpiryAlertScheduler(context),
            warrantyScheduler = WarrantyAlertScheduler(context)
        )

        var showNotifications by mutableStateOf(false)
        composeTestRule.setContent {
            KeepwiseTheme(themeMode = "AMOLED", useDynamicColor = false) {
                if (!showNotifications) {
                    SettingsScreen(
                        viewModel = settingsVm,
                        onNavigateBack = {}
                    )
                } else {
                    NotificationsScreen(
                        viewModel = notifVm,
                        onNavigateBack = {}
                    )
                }
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Data & Privacy").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("About Keepwise").assertDoesNotExist()
        composeTestRule.onNodeWithText("Created by JNayim").assertDoesNotExist()

        showNotifications = true
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("expiry_master_switch").assertIsDisplayed()
        composeTestRule.onNodeWithTag("expiry_stage_30d_switch").assertIsDisplayed()
        composeTestRule.onNodeWithTag("warranty_master_switch").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("warranty_stage_30d_switch").performScrollTo().assertIsDisplayed()
    }
}
