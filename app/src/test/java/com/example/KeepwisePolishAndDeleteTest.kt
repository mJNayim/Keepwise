package com.example

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
import com.example.domain.model.DocumentType
import com.example.ui.itemform.AddEditItemScreen
import com.example.ui.itemform.ItemFormViewModel
import com.example.ui.dashboard.DashboardScreen
import com.example.ui.dashboard.DashboardTab
import com.example.ui.dashboard.DashboardViewModel
import com.example.ui.detail.ItemDetailScreen
import com.example.ui.detail.ItemDetailViewModel
import com.example.ui.settings.SettingsScreen
import com.example.ui.settings.SettingsViewModel
import com.example.ui.theme.KeepwiseTheme
import com.example.worker.warranty.WarrantyAlertScheduler
import java.io.File
import java.security.MessageDigest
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
class KeepwisePolishAndDeleteTest {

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

    private fun seedDiskDocForItem(assetId: String, docId: String, content: String): File {
        val bytes = content.toByteArray()
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val targetFile = fileManager.resolveSafeStoredFile(sha256)
        targetFile.parentFile?.mkdirs()
        targetFile.writeBytes(bytes)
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
        return targetFile
    }

    // 1. USER-FACING LANGUAGE & SIMPLE DELETE DIALOG
    @Test
    fun `detail delete dialog uses simple Item wording and user-facing strings remove legacy vault jargon`() {
        val itemId = "hotop-item-001"
        runBlocking {
            repository.saveAsset(
                AssetEntity(
                    id = itemId,
                    name = "Hotop",
                    category = "Food & Pantry"
                )
            )
        }

        // String & model label audit checks
        assertEquals("Item Photo", DocumentType.PHOTO.label)
        assertEquals("Item Details", context.getString(R.string.item_detail_title))
        assertEquals("Delete Item", context.getString(R.string.action_delete_item))

        val detailVm = ItemDetailViewModel(
            assetId = itemId,
            repository = repository,
            fileManager = fileManager,
            preferences = preferences
        )
        var navigatedBack by mutableStateOf(false)

        composeTestRule.setContent {
            KeepwiseTheme {
                ItemDetailScreen(
                    viewModel = detailVm,
                    onNavigateBack = { navigatedBack = true },
                    onEditAssetClick = {}
                )
            }
        }

        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            runCatching {
                composeTestRule.onNodeWithTag("delete_asset_button").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }

        // Open delete confirmation dialog
        composeTestRule.onNodeWithTag("delete_asset_button").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Delete Item?").assertIsDisplayed()
        composeTestRule.onNodeWithText("Are you sure you want to delete \"Hotop\"?").assertIsDisplayed()
        composeTestRule.onNodeWithText("Delete Asset?").assertDoesNotExist()
        composeTestRule.onNodeWithText("asset or entry", substring = true, ignoreCase = true).assertDoesNotExist()
        composeTestRule.onNodeWithText("vault storage", substring = true, ignoreCase = true).assertDoesNotExist()

        // Cancel preserves item
        composeTestRule.onNodeWithTag("cancel_delete_item_button").performClick()
        composeTestRule.waitForIdle()
        assertFalse(navigatedBack)
        assertNotNull(runBlocking { repository.getAsset(itemId) })

        // Confirm Delete removes item
        composeTestRule.onNodeWithTag("delete_asset_button").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("confirm_delete_item_button").performClick()

        val deadline = System.currentTimeMillis() + 3_000L
        while (!navigatedBack && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(15)
        }
        assertTrue(navigatedBack)
        assertNull(runBlocking { repository.getAsset(itemId) })
    }

    // 2. ADD ITEM AUTOFOCUS & ONE-SHOT KEYBOARD OPENING
    @Test
    fun `add item autofocuses Item Name requests keyboard once and skips reopening on recomposition or edit`() {
        var keyboardShowCalls by mutableIntStateOf(0)
        var keyboardHideCalls by mutableIntStateOf(0)
        val fakeKeyboardController = object : SoftwareKeyboardController {
            override fun show() {
                keyboardShowCalls++
            }

            override fun hide() {
                keyboardHideCalls++
            }
        }

        val addVm = ItemFormViewModel(
            repository = repository,
            editingAssetId = null,
            fileManager = fileManager,
            preferences = preferences
        )
        var imeVisible by mutableStateOf(true)

        composeTestRule.setContent {
            KeepwiseTheme {
                CompositionLocalProvider(LocalSoftwareKeyboardController provides fakeKeyboardController) {
                    AddEditItemScreen(
                        viewModel = addVm,
                        onNavigateBack = {},
                        onSaved = {},
                        isImeVisibleOverride = imeVisible
                    )
                }
            }
        }

        composeTestRule.waitForIdle()
        // Focus is automatically placed in Item Name and keyboard requested without manual tap
        composeTestRule.onNodeWithTag("asset_name_input").assertIsFocused()
        assertEquals(1, keyboardShowCalls)

        // Immediate typing goes straight into focused Item Name
        composeTestRule.onNode(isFocused()).performTextInput("Honey")
        composeTestRule.waitForIdle()
        assertEquals("Honey", addVm.uiState.value.name)

        // Autocomplete selection works cleanly without re-opening dismissed keyboard
        composeTestRule.onNodeWithTag("asset_name_input").performTextReplacement("Milk")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("name_suggestion_item_Organic Milk").performClick()
        composeTestRule.waitForIdle()
        assertEquals("Organic Milk", addVm.uiState.value.name)

        // Category change & dismissing keyboard must not trigger another keyboard show() call
        composeTestRule.onNodeWithTag("category_dropdown_input").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("category_item_Medicine & Health").performClick()
        composeTestRule.waitForIdle()
        imeVisible = false
        composeTestRule.waitForIdle()
        assertEquals(1, keyboardShowCalls)
        composeTestRule.onNodeWithTag("save_asset_button").assertIsDisplayed()
    }

    @Test
    fun `editing existing item does not trigger new-item autofocus keyboard popup`() {
        val existingId = "edit-no-autofocus-01"
        runBlocking {
            repository.saveAsset(AssetEntity(id = existingId, name = "Existing Toaster", category = "Electronics & Appliances"))
        }
        var keyboardShowCalls = 0
        val fakeKeyboardController = object : SoftwareKeyboardController {
            override fun show() {
                keyboardShowCalls++
            }

            override fun hide() {}
        }
        val editVm = ItemFormViewModel(
            repository = repository,
            editingAssetId = existingId,
            fileManager = fileManager,
            preferences = preferences
        )
        composeTestRule.setContent {
            KeepwiseTheme {
                CompositionLocalProvider(LocalSoftwareKeyboardController provides fakeKeyboardController) {
                    AddEditItemScreen(
                        viewModel = editVm,
                        onNavigateBack = {},
                        onSaved = {},
                        isImeVisibleOverride = false
                    )
                }
            }
        }
        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            !editVm.uiState.value.isLoading
        }
        composeTestRule.waitForIdle()
        assertEquals(0, keyboardShowCalls)
    }

    // 3. SETTINGS PAGE CLEANUP & SINGLE-LINE STORAGE LABEL
    @Test
    fun `settings removes appearance descriptions preserves theme controls and keeps Document & Receipt Files single-line`() {
        val settingsVm = SettingsViewModel(
            repository = repository,
            preferences = preferences,
            backupManager = KeepwiseBackupManager(context, repository, fileManager),
            warrantyScheduler = WarrantyAlertScheduler(context),
            cryptoKeyManager = CryptoKeyManager(context)
        )
        var widthDp by mutableStateOf(412.dp)
        var fontScale by mutableStateOf(1.0f)

        composeTestRule.setContent {
            KeepwiseTheme {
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

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Appearance").assertIsDisplayed()
        composeTestRule.onNodeWithText("Theme Mode").assertIsDisplayed()
        composeTestRule.onNodeWithText("Application theme, AMOLED mode, and colors").assertDoesNotExist()
        composeTestRule.onNodeWithText(
            "Choose between light, dark, system, or genuine AMOLED pure black (#000000)."
        ).assertDoesNotExist()

        // Theme controls continue working
        composeTestRule.onNodeWithTag("theme_chip_amoled").performClick()
        val themeDeadline = System.currentTimeMillis() + 5_000L
        while (runBlocking { preferences.getSnapshot().theme } != "AMOLED" && System.currentTimeMillis() < themeDeadline) {
            ShadowLooper.idleMainLooper()
            composeTestRule.waitForIdle()
            Thread.sleep(15)
        }
        assertEquals("AMOLED", runBlocking { preferences.getSnapshot().theme })

        // Verify Document & Receipt Files stays on a single line cleanly across standard, narrow, and scaled layouts
        val listMatcher = hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        composeTestRule.onNode(listMatcher).performScrollToKey("settings_storage_section")
        composeTestRule.waitForIdle()

        fun assertSingleLineStorageRow() {
            val labelBounds = composeTestRule.onNodeWithTag("storage_docs_label").getUnclippedBoundsInRoot()
            val sizeBounds = composeTestRule.onNodeWithTag("storage_usage_label").getUnclippedBoundsInRoot()
            val labelHeight = labelBounds.bottom - labelBounds.top
            assertTrue("Expected single-line height (< 28.dp) at current scale, was $labelHeight", labelHeight < 28.dp)
            assertTrue("Expected size value cleanly to the right of Document & Receipt Files", sizeBounds.left >= labelBounds.right)
        }

        assertSingleLineStorageRow()

        widthDp = 340.dp
        composeTestRule.waitForIdle()
        assertSingleLineStorageRow()

        widthDp = 412.dp
        fontScale = 1.25f
        composeTestRule.waitForIdle()
        val scaledLabelBounds = composeTestRule.onNodeWithTag("storage_docs_label").getUnclippedBoundsInRoot()
        val scaledSizeBounds = composeTestRule.onNodeWithTag("storage_usage_label").getUnclippedBoundsInRoot()
        assertTrue((scaledLabelBounds.bottom - scaledLabelBounds.top) < 34.dp)
        assertTrue(scaledSizeBounds.left >= scaledLabelBounds.right)
    }

    // 4. LONG-PRESS CONTEXTUAL DELETE ON ITEM CARDS WITH ATTACHMENT CLEANUP
    @Test
    fun `long press reveals contextual delete icon cancels safely confirms deletion and preserves sibling items and files`() {
        val itemAId = "longpress-item-a"
        val itemBId = "longpress-item-b"
        runBlocking {
            repository.saveAsset(AssetEntity(id = itemAId, name = "Hotop", category = "Food & Pantry"))
            repository.saveAsset(AssetEntity(id = itemBId, name = "Aspirin", category = "Medicine & Health"))
        }
        val fileA = seedDiskDocForItem(itemAId, "doc-a", "receipt-bytes-item-a")
        val fileB = seedDiskDocForItem(itemBId, "doc-b", "receipt-bytes-item-b")
        assertTrue(fileA.exists() && fileB.exists())

        val dashboardVm = DashboardViewModel(repository = repository, preferences = preferences)
        var openedDetailId by mutableStateOf<String?>(null)

        composeTestRule.setContent {
            KeepwiseTheme {
                DashboardScreen(
                    viewModel = dashboardVm,
                    onAddAssetClick = {},
                    onAssetClick = { openedDetailId = it },
                    initialTab = DashboardTab.ITEMS
                )
            }
        }

        composeTestRule.waitUntil(timeoutMillis = 3_000) {
            ShadowLooper.idleMainLooper()
            runCatching {
                composeTestRule.onNodeWithTag("asset_card_$itemAId").assertIsDisplayed()
                composeTestRule.onNodeWithTag("asset_card_$itemBId").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }

        // Normal tap still opens Item Details
        composeTestRule.onNodeWithTag("asset_card_$itemBId").performClick()
        composeTestRule.waitForIdle()
        assertEquals(itemBId, openedDetailId)
        openedDetailId = null

        // No permanent delete buttons visible before long-press
        composeTestRule.onNodeWithTag("card_delete_button_$itemAId").assertDoesNotExist()
        composeTestRule.onNodeWithTag("card_delete_button_$itemBId").assertDoesNotExist()

        // Long press Item A must NOT show long-press delete action anymore or delete
        composeTestRule.onNodeWithTag("asset_card_$itemAId").performTouchInput { longClick() }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("card_delete_button_$itemAId").assertDoesNotExist()
        composeTestRule.onNodeWithTag("swipe_delete_items_$itemAId").assertDoesNotExist()
        assertNotNull(runBlocking { repository.getAsset(itemAId) })

        // Swipe left reveals compact delete action only on Item A, never deletes automatically
        composeTestRule.onNodeWithTag("asset_card_$itemAId").performTouchInput {
            swipeLeft(startX = right - 10f, endX = left + 10f)
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("swipe_delete_items_$itemAId").assertIsDisplayed()
        composeTestRule.onNodeWithTag("swipe_delete_items_$itemBId").assertDoesNotExist()
        assertNotNull(runBlocking { repository.getAsset(itemAId) })

        // Tapping revealed red delete button opens confirmation dialog with exact Item wording
        composeTestRule.onNodeWithTag("swipe_delete_items_$itemAId").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Delete Item?").assertIsDisplayed()
        composeTestRule.onNodeWithText("Are you sure you want to delete \"Hotop\"?").assertIsDisplayed()

        // Cancel preserves Item A and closes dialog
        composeTestRule.onNodeWithTag("cancel_delete_item_button").performClick()
        composeTestRule.waitForIdle()
        assertNotNull(runBlocking { repository.getAsset(itemAId) })
        assertTrue(fileA.exists())
        composeTestRule.onNodeWithTag("swipe_delete_items_$itemAId").assertDoesNotExist()

        // Swipe left again -> tap revealed delete button -> confirm Delete -> Item A + docA removed; Item B + fileB intact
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
        composeTestRule.waitForIdle()

        assertNull(runBlocking { repository.getAsset(itemAId) })
        assertFalse("Unreferenced file for deleted item must be removed from disk", fileA.exists())
        composeTestRule.onNodeWithTag("asset_card_$itemAId").assertDoesNotExist()

        // Sibling Item B and its document & file remain untouched; dashboard count updates to 1
        assertNotNull(runBlocking { repository.getAsset(itemBId) })
        assertTrue(fileB.exists())
        composeTestRule.onNodeWithTag("asset_card_$itemBId").assertIsDisplayed()
        assertEquals(1, runBlocking { repository.getAllAssetsSnapshot().size })
        assertEquals(1, runBlocking { repository.getAllDocumentsSnapshot().size })
    }
}
