package com.example

import android.app.backup.BackupAgent
import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.printToString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.CloudBackupLocalStateStore
import com.example.data.backup.CloudBackupSnapshotManager
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.backup.KeepwiseKeyValueBackupAgent
import com.example.data.backup.KeyValueBackupRequester
import com.example.data.backup.KvBackupOutput
import com.example.data.backup.RecoveryLifecycleState
import com.example.data.crypto.CryptoKeyManager
import com.example.data.db.AssetEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.ui.settings.BackupRestoreScreen
import com.example.ui.settings.SettingsViewModel
import com.example.ui.theme.KeepwiseTheme
import com.example.worker.backup.BackupReminderScheduler
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.warranty.WarrantyAlertScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CloudBackupUiAndViewModelTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var database: KeepwiseDatabase
    private lateinit var fileManager: DocumentStorageManager
    private lateinit var repository: AssetRepositoryImpl
    private lateinit var preferences: KeepwisePreferences
    private lateinit var backupManager: KeepwiseBackupManager
    private lateinit var cloudManager: CloudBackupSnapshotManager
    private val allowBackupRequest = AtomicBoolean(true)
    private var fixedClockMillis: Long = 1_800_000_000_000L
    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cleanupCloudStorage()
        database = Room.inMemoryDatabaseBuilder(
            context,
            KeepwiseDatabase::class.java
        ).addMigrations(KeepwiseDatabase.MIGRATION_1_2, KeepwiseDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()
        fileManager = DocumentStorageManager(context)
        preferences = KeepwisePreferences(context).apply {
            setPortableMutationCoordinator { block -> cloudManager.runWithSerializationLock(block) }
            setOnBeforePortableSettingsChangedListener { cloudManager.markMutationPending(markInitialized = false) }
            setOnPortableSettingsChangedListener {
                cloudManager.syncSnapshotAfterMutation(
                    repository,
                    markInitialized = false,
                    mutationAlreadyMarked = true,
                    clockMillis = { fixedClockMillis }
                )
            }
        }
        cloudManager = CloudBackupSnapshotManager(
            context = context,
            preferences = preferences,
            backupRequester = KeyValueBackupRequester {
                if (allowBackupRequest.get()) Result.success(Unit)
                else Result.failure(IllegalStateException("GMS Backup offline"))
            },
            minRequestIntervalMillis = 0L
        )
        repository = AssetRepositoryImpl(
            databaseProvider = { database },
            fileManager = fileManager,
            expiryScheduler = ExpiryAlertScheduler(context),
            warrantyScheduler = WarrantyAlertScheduler(context),
            initialOnInventoryChanged = { markInit ->
                cloudManager.syncSnapshotAfterMutation(
                    repository,
                    markInitialized = markInit,
                    mutationAlreadyMarked = true,
                    clockMillis = { fixedClockMillis }
                )
            },
            initialOnBeforeInventoryMutation = { cloudManager.markMutationPending(markInitialized = false) },
            initialMutationCoordinator = { block -> cloudManager.runWithSerializationLock(block) }
        )
        backupManager = KeepwiseBackupManager(context, repository, fileManager)
        runBlocking { preferences.clear() }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        database.close()
        fileManager.clearAllStoredFiles()
        preferences.clear()
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
        cleanupCloudStorage()
    }

    private fun cleanupCloudStorage() {
        File(context.filesDir, CloudBackupSnapshotManager.BACKUP_DIR_NAME).deleteRecursively()
        File(context.filesDir, CloudBackupSnapshotManager.STAGING_DIR_NAME).deleteRecursively()
        CloudBackupLocalStateStore(context).clearForTesting()
    }

    private fun createViewModel(): SettingsViewModel = SettingsViewModel(
        repository = repository,
        preferences = preferences,
        backupManager = backupManager,
        warrantyScheduler = WarrantyAlertScheduler(context),
        cryptoKeyManager = CryptoKeyManager(context),
        backupReminderScheduler = BackupReminderScheduler(context),
        cloudBackupManager = cloudManager,
        cloudClockMillis = { fixedClockMillis }
    )

    private fun sampleAsset(id: String, name: String = "Bosch Dishwasher"): AssetEntity = AssetEntity(
        id = id,
        name = name,
        category = "Electronics & Appliances"
    )

    private val verticalLazyList = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)

    private fun waitUntil(
        timeoutMs: Long = 5_000L,
        pumpCompose: Boolean = false,
        condition: () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            if (pumpCompose) {
                composeTestRule.waitForIdle()
            }
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        if (pumpCompose) {
            composeTestRule.waitForIdle()
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Condition timed out after ${timeoutMs}ms", condition())
    }

    private fun assertNodeDisplayedWithDebug(tag: String) {
        val interaction = composeTestRule.onNodeWithTag(tag)
        try {
            interaction.assertIsDisplayed()
        } catch (e: AssertionError) {
            val dump = runCatching { interaction.printToString() }.getOrElse { it.message ?: "unavailable" }
            throw AssertionError("Node '$tag' not displayed. Dump:\n$dump", e)
        }
    }

    @Test
    fun `SettingsViewModel drives authorize, request, retry, empty-confirm, and disable transitions honestly`(): Unit = runBlocking {
        repository.saveAsset(sampleAsset("vm-1"))
        val vm = createViewModel()
        val collectJob = launch(Dispatchers.Unconfined) { vm.uiState.collect {} }
        try {
            waitUntil { vm.uiState.value.cloudBackupDiagnostics != null }

            val initialDiag = requireNotNull(vm.uiState.value.cloudBackupDiagnostics)
            assertFalse(initialDiag.localState.cloudPublicationAuthorized)
            assertEquals(RecoveryLifecycleState.LOCAL_ONLY_UNPUBLISHED, initialDiag.localState.lifecycleState)

            // Authorize
            vm.authorizeCloudBackup()
            waitUntil {
                vm.uiState.value.cloudBackupDiagnostics?.localState?.cloudPublicationAuthorized == true &&
                    !vm.uiState.value.isCloudBackupBusy
            }
            val afterEnable = requireNotNull(vm.uiState.value.cloudBackupDiagnostics)
            assertTrue(afterEnable.snapshotExists)
            assertEquals(true, afterEnable.localState.lastBackupRequestAccepted)
            assertFalse(vm.uiState.value.feedbackMessage.orEmpty().contains("upload complete", ignoreCase = true))

            // Request fails -> retry remains pending
            allowBackupRequest.set(false)
            fixedClockMillis += 10_000L
            vm.requestCloudBackup()
            waitUntil { !vm.uiState.value.isCloudBackupBusy && vm.uiState.value.isFeedbackError }
            val afterFail = requireNotNull(vm.uiState.value.cloudBackupDiagnostics)
            assertTrue(afterFail.localState.pendingBackupRequestRetry)
            assertEquals(false, afterFail.localState.lastBackupRequestAccepted)

            // Retry succeeds -> clears pending retry
            allowBackupRequest.set(true)
            fixedClockMillis += 10_000L
            vm.retryPendingCloudBackup()
            waitUntil {
                vm.uiState.value.cloudBackupDiagnostics?.localState?.pendingBackupRequestRetry == false &&
                    !vm.uiState.value.isCloudBackupBusy
            }
            assertEquals(true, vm.uiState.value.cloudBackupDiagnostics?.localState?.lastBackupRequestAccepted)

            // Delete item -> awaiting empty confirmation -> confirm empty
            repository.deleteAsset("vm-1")
            vm.refreshCloudBackupDiagnostics()
            waitUntil {
                vm.uiState.value.cloudBackupDiagnostics?.localState?.lifecycleState ==
                    RecoveryLifecycleState.INTENTIONALLY_EMPTY_AWAITING_CONFIRMATION
            }
            fixedClockMillis += 10_000L
            vm.confirmEmptyCloudBackup()
            waitUntil {
                vm.uiState.value.cloudBackupDiagnostics?.localState?.lifecycleState ==
                    RecoveryLifecycleState.INTENTIONALLY_EMPTY_PUBLISHED &&
                    !vm.uiState.value.isCloudBackupBusy
            }

            // Disable preserves remote backup
            fixedClockMillis += 10_000L
            vm.disableCloudBackup()
            waitUntil {
                vm.uiState.value.cloudBackupDiagnostics?.localState?.cloudPublicationAuthorized == false &&
                    !vm.uiState.value.isCloudBackupBusy
            }
            assertTrue(vm.uiState.value.feedbackMessage.orEmpty().contains("not deleted", ignoreCase = true))
        } finally {
            collectJob.cancel()
        }
    }

    @Test
    fun `BackupRestoreScreen renders streamlined hierarchy and keeps internal backup keys hidden`(): Unit = runBlocking {
        repository.saveAsset(sampleAsset("ui-1"))
        val vm = createViewModel()

        composeTestRule.setContent {
            KeepwiseTheme {
                BackupRestoreScreen(viewModel = vm, onNavigateBack = {})
            }
        }
        composeTestRule.waitForIdle()
        waitUntil(pumpCompose = true) {
            vm.uiState.value.cloudBackupDiagnostics != null && vm.uiState.value.assetCount == 1
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("backup_status_card").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("action_backup_now").performScrollTo().assertIsDisplayed()
        composeTestRule.onNode(verticalLazyList).performScrollToKey("local_backup_section")
        composeTestRule.onNodeWithText("Save Backup File").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("Choose Backup File").performScrollTo().assertIsDisplayed()
        composeTestRule.onNode(verticalLazyList).performScrollToKey("auto_backup_card")
        composeTestRule.onNodeWithTag("auto_backup_card").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText(KeepwiseKeyValueBackupAgent.ENTITY_KEY, substring = true).assertDoesNotExist()
        composeTestRule.onNodeWithText("SQLCipher", substring = true, ignoreCase = true).assertDoesNotExist()
    }

    @Test
    fun `BackupRestoreScreen supports narrow 320dp font-scaled layout and ViewModel cloud authorization lifecycle`(): Unit = runBlocking {
        repository.saveAsset(sampleAsset("ui-tr-1"))
        val vm = createViewModel()

        composeTestRule.setContent {
            KeepwiseTheme {
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.15f)) {
                    Box(modifier = Modifier.requiredWidth(320.dp)) {
                        BackupRestoreScreen(viewModel = vm, onNavigateBack = {})
                    }
                }
            }
        }
        composeTestRule.waitForIdle()
        waitUntil(pumpCompose = true) { vm.uiState.value.cloudBackupDiagnostics != null }

        vm.authorizeCloudBackup()
        waitUntil(pumpCompose = true) { vm.uiState.value.cloudBackupDiagnostics?.localState?.cloudPublicationAuthorized == true }

        val agent = KeepwiseKeyValueBackupAgent().apply { attachContextForTesting(context) }
        val oldF = File.createTempFile("kv_ui_old", ".bin", context.cacheDir).also { tempFiles.add(it) }
        val newF = File.createTempFile("kv_ui_new", ".bin", context.cacheDir).also { tempFiles.add(it) }
        ParcelFileDescriptor.open(oldF, ParcelFileDescriptor.MODE_READ_WRITE).use { pOld ->
            ParcelFileDescriptor.open(newF, ParcelFileDescriptor.MODE_READ_WRITE).use { pNew ->
                agent.performBackup(
                    oldState = pOld,
                    data = object : KvBackupOutput {
                        override val transportFlags: Int = BackupAgent.FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED
                        override fun writeEntityHeader(key: String, dataSize: Int): Int = 0
                        override fun writeEntityData(data: ByteArray, size: Int): Int = size
                    },
                    newState = pNew,
                    clockMillis = { fixedClockMillis + 2_000L }
                )
            }
        }
        vm.refreshCloudBackupDiagnostics()
        waitUntil(pumpCompose = true) { vm.uiState.value.cloudBackupDiagnostics?.localState?.lastAgentBackupInvokedMillis != null }

        repository.deleteAsset("ui-tr-1")
        vm.refreshCloudBackupDiagnostics()
        waitUntil(pumpCompose = true) {
            vm.uiState.value.cloudBackupDiagnostics?.localState?.lifecycleState ==
                RecoveryLifecycleState.INTENTIONALLY_EMPTY_AWAITING_CONFIRMATION
        }
        vm.confirmEmptyCloudBackup()
        waitUntil(pumpCompose = true) {
            vm.uiState.value.cloudBackupDiagnostics?.localState?.lifecycleState ==
                RecoveryLifecycleState.INTENTIONALLY_EMPTY_PUBLISHED
        }
        assertNotNull(vm.uiState.value.cloudBackupDiagnostics)
    }

    @Test
    fun `BackupRestoreScreen disables cloud publication authorization cleanly when local inventory is empty`(): Unit = runBlocking {
        val vm = createViewModel()

        composeTestRule.setContent {
            KeepwiseTheme {
                BackupRestoreScreen(viewModel = vm, onNavigateBack = {})
            }
        }
        composeTestRule.waitForIdle()
        waitUntil(pumpCompose = true) { vm.uiState.value.cloudBackupDiagnostics != null }

        assertEquals(0, vm.uiState.value.assetCount)
        assertFalse(vm.uiState.value.cloudBackupDiagnostics!!.localState.cloudPublicationAuthorized)
    }
}
