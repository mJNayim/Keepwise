package com.example

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import com.example.domain.model.BrandCatalog
import com.example.ui.camera.CameraCaptureFiles
import com.example.util.AppLocaleManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.example.data.backup.CloudBackupSnapshotManager
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.backup.drive.DriveBackupLocalStore
import com.example.data.backup.drive.DriveBackupRepository
import com.example.data.crypto.CryptoKeyManager
import com.example.data.db.KeepwiseDatabase
import com.example.data.db.KeepwiseDatabaseProvider
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepository
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.data.update.UpdateRepository
import com.example.worker.WarrantyNotificationHelper
import com.example.worker.backup.BackupReminderNotificationHelper
import com.example.worker.backup.BackupReminderScheduler
import com.example.worker.backup.DriveBackupScheduler
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.expiry.ExpiryNotificationHelper
import com.example.worker.warranty.WarrantyAlertScheduler

class KeepwiseAppContainer(
    context: Context,
    private val repositoryOverride: AssetRepository? = null,
    private val databaseOverride: KeepwiseDatabase? = null,
    private val cloudBackupManagerOverride: CloudBackupSnapshotManager? = null
) {
    private val appContext = context.applicationContext
    val applicationContext: Context get() = appContext

    val cryptoKeyManager: CryptoKeyManager by lazy {
        CryptoKeyManager(appContext)
    }

    val fileManager: DocumentStorageManager by lazy {
        DocumentStorageManager(appContext)
    }

    val databaseProvider: KeepwiseDatabaseProvider by lazy {
        KeepwiseDatabaseProvider(appContext, cryptoKeyManager)
    }

    val expiryScheduler: ExpiryAlertScheduler by lazy {
        ExpiryAlertScheduler(appContext)
    }

    val warrantyScheduler: WarrantyAlertScheduler by lazy {
        WarrantyAlertScheduler(appContext)
    }

    val preferences: KeepwisePreferences by lazy {
        KeepwisePreferences(appContext).apply {
            setPortableMutationCoordinator { block ->
                cloudBackupManager.runWithSerializationLock(block)
            }
            setOnBeforePortableSettingsChangedListener {
                cloudBackupManager.markMutationPending(markInitialized = false)
            }
            setOnPortableSettingsChangedListener {
                cloudBackupManager.syncSnapshotAfterMutation(
                    repository = repository,
                    markInitialized = false,
                    mutationAlreadyMarked = true
                )
            }
        }
    }

    val cloudBackupManager: CloudBackupSnapshotManager by lazy {
        cloudBackupManagerOverride ?: CloudBackupSnapshotManager(appContext, preferences)
    }

    internal suspend fun getDatabase(): KeepwiseDatabase =
        databaseOverride ?: databaseProvider.getDatabase()

    val repository: AssetRepository by lazy {
        repositoryOverride ?: AssetRepositoryImpl(
            databaseProvider = { getDatabase() },
            fileManager = fileManager,
            expiryScheduler = expiryScheduler,
            warrantyScheduler = warrantyScheduler,
            initialOnInventoryChanged = { markInitialized ->
                cloudBackupManager.syncSnapshotAfterMutation(
                    repository = repository,
                    markInitialized = markInitialized,
                    mutationAlreadyMarked = true
                )
            },
            initialOnBeforeInventoryMutation = {
                cloudBackupManager.markMutationPending(markInitialized = false)
            },
            initialMutationCoordinator = { block ->
                cloudBackupManager.runWithSerializationLock(block)
            },
            initialOnBeforeSyntheticMutation = {
                cloudBackupManager.markMutationPending(markInitialized = true, isSyntheticDemo = true)
            },
            initialOnSyntheticInventoryChanged = {
                cloudBackupManager.syncSnapshotAfterMutation(
                    repository = repository,
                    markInitialized = true,
                    isSyntheticDemo = true,
                    mutationAlreadyMarked = true
                )
            }
        )
    }

    val backupManager: KeepwiseBackupManager by lazy {
        KeepwiseBackupManager(appContext, repository, fileManager, preferences, backupReminderScheduler)
    }

    val backupReminderScheduler: BackupReminderScheduler by lazy {
        BackupReminderScheduler(appContext)
    }

    val driveBackupLocalStore: DriveBackupLocalStore by lazy {
        DriveBackupLocalStore(appContext)
    }

    val driveBackupScheduler: DriveBackupScheduler by lazy {
        DriveBackupScheduler(appContext)
    }

    val driveBackupRepository: DriveBackupRepository by lazy {
        DriveBackupRepository(
            appContext = appContext,
            localStore = driveBackupLocalStore,
            preferences = preferences,
            backupManager = backupManager,
            cryptoKeyManager = cryptoKeyManager,
            scheduler = driveBackupScheduler
        )
    }

    val updateRepository: UpdateRepository by lazy {
        UpdateRepository(
            context = appContext,
            preferences = preferences
        )
    }

    @Volatile
    internal var backgroundSchedulingInitialized: Boolean = false
}

class KeepwiseApplication : Application(), Configuration.Provider {
    private lateinit var defaultContainer: KeepwiseAppContainer

    val container: KeepwiseAppContainer
        get() = testingContainerOverride ?: defaultContainer

    val backgroundSchedulingInitialized: Boolean
        get() = container.backgroundSchedulingInitialized

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setDefaultProcessName(packageName)
            .build()

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(AppLocaleManager.wrapContext(base))
    }

    override fun onCreate() {
        super.onCreate()
        BrandCatalog.init(this)
        // Keep backup-agent-only process launches strictly isolated: only construct the lazy
        // dependency container here and never touch WorkManager, Room, SQLCipher, Keystore, or Tink.
        defaultContainer = KeepwiseAppContainer(this)
    }

    /**
     * Initializes notification channels and periodic WorkManager reconciliation from interactive UI
     * or WorkManager worker entrypoints, never during a BackupAgent-only process startup.
     */
    @Synchronized
    fun ensureBackgroundSchedulingInitialized() {
        val activeContainer = container
        if (activeContainer.backgroundSchedulingInitialized) return
        WarrantyNotificationHelper.ensureChannel(this)
        ExpiryNotificationHelper.ensureChannel(this)
        BackupReminderNotificationHelper.ensureChannel(this)
        activeContainer.expiryScheduler.schedulePeriodicReconciliation()
        activeContainer.backgroundSchedulingInitialized = true
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { CameraCaptureFiles.cleanupStaleCaptures(this@KeepwiseApplication) }
            runCatching { activeContainer.fileManager.cleanupStaleTempFiles() }
            runCatching { activeContainer.backupManager.pruneStaleStagingEntries() }
            runCatching { activeContainer.updateRepository.cleanupObsoleteDownloads() }
        }
    }

    @Synchronized
    internal fun overrideContainerForTesting(
        containerOverride: KeepwiseAppContainer?,
        resetBackgroundScheduling: Boolean = false
    ) {
        testingContainerOverride = containerOverride
        if (resetBackgroundScheduling) {
            container.backgroundSchedulingInitialized = false
        }
    }

    companion object {
        @Volatile
        private var testingContainerOverride: KeepwiseAppContainer? = null
    }
}
