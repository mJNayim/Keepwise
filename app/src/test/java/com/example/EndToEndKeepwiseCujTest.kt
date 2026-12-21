package com.example

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.IntegrityCheckResult
import com.example.data.storage.DocumentStorageManager
import com.example.domain.model.DocumentType
import com.example.ui.itemform.AddEditItemScreen
import com.example.ui.itemform.ItemFormViewModel
import com.example.ui.dashboard.DashboardScreen
import com.example.ui.dashboard.DashboardViewModel
import com.example.ui.detail.ItemDetailScreen
import com.example.ui.detail.ItemDetailViewModel
import com.example.ui.theme.KeepwiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLooper
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    qualifiers = "w412dp-h915dp-420dpi",
    instrumentedPackages = ["androidx.core.content"],
    shadows = [EndToEndKeepwiseCujTest.ShadowSimplePathStrategy::class]
)
class EndToEndKeepwiseCujTest {

    @Implements(className = "androidx.core.content.FileProvider\$SimplePathStrategy")
    class ShadowSimplePathStrategy {
        @Implementation
        fun belongsToRoot(path: String, rootPath: String): Boolean {
            val p = path.replace('\\', '/')
            val r = rootPath.replace('\\', '/')
            val prefix = if (r.endsWith('/')) r else "$r/"
            return p.startsWith(prefix)
        }
    }

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var dbName: String
    private lateinit var database: KeepwiseDatabase
    private lateinit var fileManager: DocumentStorageManager
    private lateinit var preferences: KeepwisePreferences
    private lateinit var repository: AssetRepositoryImpl

    private fun openDiskDatabase(): KeepwiseDatabase {
        context.getDatabasePath(dbName).parentFile?.mkdirs()
        return Room.databaseBuilder(
            context,
            KeepwiseDatabase::class.java,
            dbName
        )
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "e2e_home_vault_${System.nanoTime()}.db"
        database = openDiskDatabase()
        fileManager = DocumentStorageManager(context)
        preferences = KeepwisePreferences(context)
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
            context.deleteDatabase(dbName)
            fileManager.clearAllStoredFiles()
        }
    }

    @Test
    fun `end to end asset registration dashboard update detail restart and document lifecycle`() {
        var currentStep by mutableStateOf("ADD")
        var savedAssetId by mutableStateOf<String?>(null)
        var openedDetailAssetId by mutableStateOf<String?>(null)

        val addViewModel = ItemFormViewModel(repository = repository, editingAssetId = null)
        var dashboardViewModel = DashboardViewModel(repository = repository, preferences = preferences)
        var detailViewModel: ItemDetailViewModel? = null

        composeTestRule.setContent {
            KeepwiseTheme {
                when (currentStep) {
                    "ADD" -> AddEditItemScreen(
                        viewModel = addViewModel,
                        onNavigateBack = {},
                        onSaved = { id -> savedAssetId = id }
                    )
                    "DASHBOARD" -> DashboardScreen(
                        viewModel = dashboardViewModel,
                        onAddAssetClick = {},
                        onAssetClick = { id ->
                            openedDetailAssetId = id
                            currentStep = "DETAIL"
                        },
                        onSettingsClick = {}
                    )
                    "DETAIL" -> {
                        val vm = detailViewModel!!
                        ItemDetailScreen(
                            viewModel = vm,
                            onNavigateBack = { currentStep = "DASHBOARD" },
                            onEditAssetClick = {}
                        )
                    }
                }
            }
        }

        // 1. Register a new household asset via UI
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("asset_name_input").performTextInput("LG Dual Inverter AC")
        composeTestRule.onNodeWithTag("asset_brand_input").performTextInput("LG")

        composeTestRule.onNode((hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))).performScrollToKey("section_purchase")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("asset_price_input").performTextInput("78500")
        composeTestRule.onNodeWithTag("asset_retailer_input").performTextInput("Transcom Digital")

        composeTestRule.onNode((hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))).performScrollToKey("section_notes")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("asset_notes_input").performTextInput("10-year compressor warranty")

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("save_asset_button").performClick()
        try {
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(15)
                savedAssetId != null
            }
        } catch (t: Throwable) {
            val st = addViewModel.uiState.value
            throw AssertionError(
                "Save timed out. uiState: name='${st.name}', cat='${st.category}', price='${st.purchasePriceText}', " +
                    "nameErr=${st.nameError}, catErr=${st.categoryError}, priceErr=${st.priceError}, " +
                    "dateErr=${st.dateError}, saveErr=${st.saveError}, isSaving=${st.isSaving}, savedId=${st.savedAssetId}",
                t
            )
        }

        val assetId = savedAssetId!!

        // 2. Verify all entered information is saved accurately in Room
        val storedRecord = runBlocking { repository.getAsset(assetId) }
        assertNotNull(storedRecord)
        val storedAsset = storedRecord!!.asset
        assertEquals("LG Dual Inverter AC", storedAsset.name)
        assertEquals("LG", storedAsset.brand)
        assertEquals(78500.0, storedAsset.purchasePrice ?: 0.0, 0.001)
        assertEquals("BDT", storedAsset.currencyCode)
        assertEquals("Transcom Digital", storedAsset.retailer)
        assertEquals("10-year compressor warranty", storedAsset.notes)

        // 3. Return to dashboard and verify total items and asset display
        detailViewModel = ItemDetailViewModel(
            assetId = assetId,
            repository = repository,
            fileManager = fileManager,
            preferences = preferences
        )
        currentStep = "DASHBOARD"
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                composeTestRule.onNode((hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))).performScrollToKey(assetId)
                composeTestRule.onNodeWithTag("asset_card_$assetId").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        composeTestRule.onNode((hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))).performScrollToKey("hero_banner")
        composeTestRule.waitForIdle()
        composeTestRule.onAllNodesWithText("৳78,500", substring = true).assertCountEquals(1)
        composeTestRule.onNodeWithText("TOTAL ITEMS").assertIsDisplayed()
        composeTestRule.onNodeWithText("All (1)").assertIsDisplayed()

        // 4. Open asset details from dashboard
        composeTestRule.onNode((hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))).performScrollToKey(assetId)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("asset_card_$assetId").performClick()
        composeTestRule.waitForIdle()
        assertEquals(assetId, openedDetailAssetId)

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                composeTestRule.onNodeWithText("Transcom Digital").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        composeTestRule.onNodeWithText("10-year compressor warranty").assertIsDisplayed()

        // 5. Simulate full application restart: close DB, recreate DB + Repository + ViewModels
        database.close()
        database = openDiskDatabase()
        val restartedRepository = AssetRepositoryImpl(
            databaseProvider = { database },
            fileManager = fileManager
        )
        dashboardViewModel = DashboardViewModel(
            repository = restartedRepository,
            preferences = preferences
        )
        currentStep = "DASHBOARD"
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                composeTestRule.onNode((hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))).performScrollToKey(assetId)
                composeTestRule.onNodeWithTag("asset_card_$assetId").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        composeTestRule.onNodeWithText("LG Dual Inverter AC").assertIsDisplayed()
        composeTestRule.onNode((hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))).performScrollToKey("hero_banner")
        composeTestRule.waitForIdle()
        composeTestRule.onAllNodesWithText("৳78,500", substring = true).assertCountEquals(1)
        composeTestRule.onNodeWithText("TOTAL ITEMS").assertIsDisplayed()
        composeTestRule.onNodeWithText("All (1)").assertIsDisplayed()

        // 6. Test document attachment, SHA-256 verification, FileProvider opening, and deletion
        val restartedDetailVm = ItemDetailViewModel(
            assetId = assetId,
            repository = restartedRepository,
            fileManager = fileManager,
            preferences = preferences
        )
        detailViewModel = restartedDetailVm
        currentStep = "DETAIL"
        composeTestRule.waitForIdle()

        val tempReceiptFile = File(context.cacheDir, "lg_ac_receipt.pdf")
        val receiptContent = "%PDF-1.4\nLG Dual Inverter AC Official Receipt 78500 BDT\n%%EOF".toByteArray()
        tempReceiptFile.writeBytes(receiptContent)

        restartedDetailVm.attachDocument(Uri.fromFile(tempReceiptFile), DocumentType.RECEIPT)

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking { restartedRepository.getAsset(assetId)?.documents.orEmpty().isNotEmpty() }
        }

        val attachedDoc = runBlocking { restartedRepository.getAsset(assetId)!!.documents.single() }
        assertTrue(fileManager.resolveSafeStoredFile(attachedDoc.sha256).exists())
        assertEquals(receiptContent.size.toLong(), attachedDoc.sizeBytes)

        // Verify document card is visible on detail screen
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                composeTestRule.onNode((hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))).performScrollToKey(attachedDoc.id)
                composeTestRule.onNodeWithTag("document_card_${attachedDoc.id}").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }

        // Verify SHA-256 integrity
        val integrity = runBlocking { restartedRepository.verifyDocumentIntegrity(attachedDoc) }
        assertTrue(integrity is IntegrityCheckResult.Verified)

        // Verify opening via FileProvider URI returns readable stream with identical bytes
        val providerUri = runBlocking { restartedDetailVm.getShareableUri(attachedDoc.sha256) }
        assertEquals("content", providerUri.scheme)
        assertTrue(providerUri.authority!!.endsWith(".fileprovider"))
        assertTrue("URI path must start with /vault_docs: ${providerUri.path}", providerUri.path?.startsWith("/vault_docs") == true)
        val streamedBytes = context.contentResolver.openInputStream(providerUri)!!.use { it.readBytes() }
        assertArrayEquals(receiptContent, streamedBytes)

        // Verify FileProvider cannot generate URIs for unrelated files in internal filesDir
        val unrelatedFile = File(context.filesDir, "unrelated_secret.txt").apply { writeText("secret") }
        try {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                unrelatedFile
            )
            org.junit.Assert.fail("FileProvider must reject files outside vault_docs")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message?.contains("Failed to find configured root") == true)
        } finally {
            unrelatedFile.delete()
        }

        // Test confirmed document deletion through UI
        composeTestRule.onNode((hasScrollToKeyAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))).performScrollToKey(attachedDoc.id)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("delete_doc_${attachedDoc.id}").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Remove Document?").assertIsDisplayed()
        composeTestRule.onNodeWithText("Remove").performClick()

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            val docsEmpty = runBlocking { restartedRepository.getAsset(assetId)?.documents.orEmpty().isEmpty() }
            val fileGone = !fileManager.resolveSafeStoredFile(attachedDoc.sha256).exists()
            docsEmpty && fileGone
        }
        assertFalse(fileManager.resolveSafeStoredFile(attachedDoc.sha256).exists())
        tempReceiptFile.delete()
    }
}
