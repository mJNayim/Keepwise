package com.example

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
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
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.data.backup.BackupImportSummary
import com.example.data.backup.BackupInspectionResult
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.backup.KeepwiseBackupManifest
import com.example.data.backup.PassphraseRequiredForBackupException
import com.example.data.backup.drive.DriveAuthOutcome
import com.example.data.backup.drive.DriveAutoBackupFrequency
import com.example.data.backup.drive.DriveBackupLocalStore
import com.example.data.backup.drive.DriveBackupRepository
import com.example.data.backup.drive.DriveBackupRestClient
import com.example.data.backup.drive.DriveBackupStepOutcome
import com.example.data.backup.drive.DriveConnectOutcome
import com.example.data.backup.drive.DriveConnectionStatus
import com.example.data.backup.drive.DriveNetworkCheckResult
import com.example.data.backup.drive.DriveTokenGateway
import com.example.data.crypto.CryptoKeyManager
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.BackupReminderFrequency
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.data.storage.IntegrityCheckResult
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import com.example.ui.onboarding.WelcomeEntryScreen
import com.example.ui.settings.BackupRestoreScreen
import com.example.ui.settings.SettingsViewModel
import com.example.ui.theme.KeepwiseTheme
import com.example.worker.backup.BackupReminderScheduler
import com.example.worker.backup.DriveBackupScheduler
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.warranty.WarrantyAlertScheduler
import com.google.crypto.tink.Aead
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PermanentBackupRestoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var baseContext: Context
    private lateinit var sourceContext: Context
    private lateinit var sourceDb: KeepwiseDatabase
    private lateinit var sourceFiles: DocumentStorageManager
    private lateinit var sourceRepo: AssetRepositoryImpl
    private lateinit var sourcePrefs: KeepwisePreferences
    private lateinit var sourceBackupManager: KeepwiseBackupManager
    private lateinit var cryptoKeyManager: CryptoKeyManager
    private lateinit var localStore: DriveBackupLocalStore
    private var server: HttpServer? = null

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val srcFilesDir = tempFolder.newFolder("source_app_files")
        sourceContext = IsolatedFilesContext(baseContext, srcFilesDir)
        sourceDb = Room.inMemoryDatabaseBuilder(sourceContext, KeepwiseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        sourceFiles = DocumentStorageManager(sourceContext)
        sourcePrefs = KeepwisePreferences(sourceContext)
        sourceRepo = AssetRepositoryImpl(
            databaseProvider = { sourceDb },
            fileManager = sourceFiles,
            expiryScheduler = ExpiryAlertScheduler(sourceContext),
            warrantyScheduler = WarrantyAlertScheduler(sourceContext)
        )
        sourceBackupManager = KeepwiseBackupManager(
            context = sourceContext,
            repository = sourceRepo,
            fileManager = sourceFiles,
            preferences = sourcePrefs,
            backupReminderScheduler = BackupReminderScheduler(sourceContext)
        )
        cryptoKeyManager = CryptoKeyManager(sourceContext, aeadProvider = { AesGcmTestAead() })
        localStore = DriveBackupLocalStore(sourceContext)
        runBlocking {
            sourcePrefs.clear()
            cryptoKeyManager.clearSealedPassphrase()
            localStore.resetOnDisconnect(revocationSucceeded = true)
            DriveBackupScheduler(sourceContext).cancelAutoBackup()
        }
    }

    @After
    fun tearDown() = runBlocking {
        server?.stop(0)
        server = null
        sourceDb.close()
        sourceFiles.clearAllStoredFiles()
        sourcePrefs.clear()
        cryptoKeyManager.clearSealedPassphrase()
        DriveBackupScheduler(sourceContext).cancelAutoBackup()
    }

    // -------------------------------------------------------------------------
    // 1. Full backup includes inventory, attachments, settings & cross-device restore
    // -------------------------------------------------------------------------

    @Test
    fun `full hvbackup preserves inventory, attachments, custom category, settings, and restores cleanly to a new phone`() = runBlocking {
        val doc1Bytes = "Receipt PDF payload 01".toByteArray()
        val doc2Bytes = "Warranty JPG payload 02".toByteArray()
        val sha1 = sourceFiles.writeVerifiedBytes(doc1Bytes)
        val sha2 = sourceFiles.writeVerifiedBytes(doc2Bytes)

        val futureExpiryDay = java.time.LocalDate.now().plusDays(10).toEpochDay()
        val futureWarrantyMillis = System.currentTimeMillis() + 20L * 24L * 3600L * 1000L

        val item1 = AssetEntity(
            id = "item-1",
            name = "Organic Olive Oil",
            brand = "TerraVerde",
            category = "Custom Pantry Specialty",
            roomLocation = "Kitchen Pantry",
            expiryDateEpochDay = futureExpiryDay,
            quantity = 2.0,
            unit = "bottles",
            notes = "Cold-pressed"
        )
        val item2 = AssetEntity(
            id = "item-2",
            name = "LG Washer",
            brand = "LG",
            modelNumber = "WM-900",
            serialNumber = "SN-900-XY",
            category = "Electronics & Appliances",
            warrantyExpiryMillis = futureWarrantyMillis,
            purchasePrice = 54000.0,
            currencyCode = "USD",
            retailer = "Best Electronics"
        )
        sourceRepo.saveAsset(item1)
        sourceRepo.saveAsset(item2)
        sourceDb.documentDao().upsertDocument(
            DocumentEntity("doc-1", "item-1", "olive_receipt.pdf", "application/pdf", sha1, doc1Bytes.size.toLong())
        )
        sourceDb.documentDao().upsertDocument(
            DocumentEntity("doc-2", "item-2", "washer_warranty.jpg", "image/jpeg", sha2, doc2Bytes.size.toLong())
        )

        sourcePrefs.setTheme("AMOLED")
        sourcePrefs.setUseDynamicColor(false)
        sourcePrefs.setDefaultCurrency("USD")
        sourcePrefs.setDateFormat("yyyy-MM-dd")
        sourcePrefs.setExpiryAlertsEnabled(true)
        sourcePrefs.setExpiryStageEnabled(30L, false)
        sourcePrefs.setWarrantyAlertsEnabled(true)
        sourcePrefs.setWarrantyStageEnabled(14L, false)
        sourcePrefs.setAlertLeadDays(45)
        sourcePrefs.setBackupReminderFrequency(BackupReminderFrequency.WEEKLY)

        val passphrase = "CrossDeviceStrong!2026".toCharArray()
        val out = ByteArrayOutputStream()
        val exportSummary = sourceBackupManager.exportToStream(out, passphrase)
        val encryptedBytes = out.toByteArray()

        assertEquals(2, exportSummary.assetCount)
        assertEquals(2, exportSummary.documentCount)
        assertTrue(exportSummary.includesSettings)
        // Archive ciphertext must not leak plaintext strings
        val rawStr = encryptedBytes.toString(Charsets.UTF_8)
        assertFalse(rawStr.contains("Organic Olive Oil"))
        assertFalse(rawStr.contains("Custom Pantry Specialty"))
        assertFalse(rawStr.contains("AMOLED"))

        // Simulate a completely separate new phone (separate Room DB, empty storage, separate DataStore/prefs folder)
        val destFilesDir = tempFolder.newFolder("new_phone_files")
        val destContext = IsolatedFilesContext(baseContext, destFilesDir)
        val destDb = Room.inMemoryDatabaseBuilder(destContext, KeepwiseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val destFiles = DocumentStorageManager(destContext)
        val destPrefs = KeepwisePreferences(destContext)
        destPrefs.clear()
        val destRepo = AssetRepositoryImpl(
            databaseProvider = { destDb },
            fileManager = destFiles,
            expiryScheduler = ExpiryAlertScheduler(destContext),
            warrantyScheduler = WarrantyAlertScheduler(destContext)
        )
        val destBackupManager = KeepwiseBackupManager(
            context = destContext,
            repository = destRepo,
            fileManager = destFiles,
            preferences = destPrefs,
            backupReminderScheduler = BackupReminderScheduler(destContext)
        )

        try {
            val importSummary: BackupImportSummary = destBackupManager.importFromStream(
                ByteArrayInputStream(encryptedBytes),
                "CrossDeviceStrong!2026".toCharArray(),
                replaceExisting = true
            )

            assertEquals(2, importSummary.restoredAssetCount)
            assertEquals(2, importSummary.restoredDocumentCount)
            assertEquals(2, importSummary.verifiedFileCount)
            assertTrue(importSummary.settingsRestored)

            val restoredAssets = destRepo.getAllAssetsSnapshot()
            assertEquals(2, restoredAssets.size)
            assertTrue(restoredAssets.any { it.category == "Custom Pantry Specialty" && it.expiryDateEpochDay == futureExpiryDay })
            assertTrue(restoredAssets.any { it.name == "LG Washer" && it.warrantyExpiryMillis == futureWarrantyMillis })
            assertArrayEquals(doc1Bytes, destFiles.readStoredFileBytes(sha1))
            assertArrayEquals(doc2Bytes, destFiles.readStoredFileBytes(sha2))

            val restoredPrefs = destPrefs.getSnapshot()
            assertEquals("AMOLED", restoredPrefs.theme)
            assertFalse(restoredPrefs.useDynamicColor)
            assertEquals("USD", restoredPrefs.defaultCurrency)
            assertEquals("yyyy-MM-dd", restoredPrefs.dateFormat)
            assertFalse(restoredPrefs.expiryStage30Days)
            assertTrue(restoredPrefs.warrantyAlertsEnabled)
            assertFalse(restoredPrefs.warrantyStage14Days)
            assertEquals(45, restoredPrefs.alertLeadDays)
            assertEquals(BackupReminderFrequency.WEEKLY, restoredPrefs.backupReminderFrequency)

            val reminderJobs = WorkManager.getInstance(destContext)
                .getWorkInfosForUniqueWork(BackupReminderScheduler.UNIQUE_WORK_NAME)
                .get()
            assertTrue(reminderJobs.any { it.state == WorkInfo.State.ENQUEUED })
        } finally {
            destDb.close()
            destFiles.clearAllStoredFiles()
            destPrefs.clear()
        }
    }

    // -------------------------------------------------------------------------
    // 2. Corrupted, wrong-passphrase, unsupported-schema, Zip-slip failure safety
    // -------------------------------------------------------------------------

    @Test
    fun `invalid or corrupted backups reject safely without modifying existing database, files, or settings`() = runBlocking {
        val origBytes = "Original user deed".toByteArray()
        val origSha = sourceFiles.writeVerifiedBytes(origBytes)
        sourceRepo.saveAsset(AssetEntity(id = "keep-1", name = "Family Passport", category = "Documents"))
        sourceDb.documentDao().upsertDocument(
            DocumentEntity("keep-doc", "keep-1", "passport.pdf", "application/pdf", origSha, origBytes.size.toLong())
        )
        sourcePrefs.setTheme("DARK")

        val baos = ByteArrayOutputStream()
        sourceBackupManager.exportToStream(baos, "ValidPass!123".toCharArray())
        val validEnvelope = baos.toByteArray()

        // A. Wrong passphrase leaves everything untouched
        var wrongPassThrown = false
        try {
            sourceBackupManager.importFromStream(
                ByteArrayInputStream(validEnvelope),
                "WrongPass!999".toCharArray(),
                replaceExisting = true
            )
        } catch (_: SecurityException) {
            wrongPassThrown = true
        }
        assertTrue(wrongPassThrown)

        // B. Corrupted ciphertext byte
        val corrupted = validEnvelope.copyOf().also { it[it.lastIndex - 3] = (it[it.lastIndex - 3].toInt() xor 0xFF).toByte() }
        assertThrowsAny {
            runBlocking {
                sourceBackupManager.importFromStream(
                    ByteArrayInputStream(corrupted),
                    "ValidPass!123".toCharArray(),
                    replaceExisting = true
                )
            }
        }

        // C. Unsupported future schema version
        val unsupportedZip = buildRawZip(
            manifest = KeepwiseBackupManifest(
                formatVersion = 1,
                schemaVersion = 99,
                exportedAtMillis = System.currentTimeMillis(),
                assets = emptyList(),
                documents = emptyList()
            ),
            docs = emptyMap()
        )
        val unsupportedEnvelope = KeepwiseBackupManager.encryptEnvelope(unsupportedZip, "ValidPass!123".toCharArray(), 20_000)
        assertThrowsAny {
            runBlocking {
                sourceBackupManager.importFromStream(
                    ByteArrayInputStream(unsupportedEnvelope),
                    "ValidPass!123".toCharArray(),
                    replaceExisting = true
                )
            }
        }

        // D. Zip-slip entry rejected before touching data
        val slipZip = ByteArrayOutputStream().use { zipBaos ->
            ZipOutputStream(zipBaos).use { zip ->
                zip.putNextEntry(ZipEntry("../../evil.txt"))
                zip.write("bad".toByteArray())
                zip.closeEntry()
            }
            zipBaos.toByteArray()
        }
        val slipEnvelope = KeepwiseBackupManager.encryptEnvelope(slipZip, "ValidPass!123".toCharArray(), 20_000)
        assertThrowsAny {
            runBlocking {
                sourceBackupManager.importFromStream(
                    ByteArrayInputStream(slipEnvelope),
                    "ValidPass!123".toCharArray(),
                    replaceExisting = true
                )
            }
        }

        // Confirm zero damage to original user DB, documents, and settings
        assertEquals(listOf("keep-1"), sourceRepo.getAllAssetsSnapshot().map { it.id })
        assertTrue(sourceFiles.verifyIntegrity(origSha, origBytes.size.toLong()) is IntegrityCheckResult.Verified)
        assertEquals("DARK", sourcePrefs.getSnapshot().theme)
    }

    // -------------------------------------------------------------------------
    // 3. Google Drive upload, 1x 401 refresh, duplicate-safe retry, 6-backup retention & restore
    // -------------------------------------------------------------------------

    @Test
    fun `drive backup encrypts archive, handles 401 and 503 retries idempotently, retains 6 backups, and restores to new device`() = runBlocking {
        val docBytes = "Drive Receipt Content".toByteArray()
        val docSha = sourceFiles.writeVerifiedBytes(docBytes)
        sourceRepo.saveAsset(AssetEntity(id = "drv-1", name = "Laptop Charger", brand = "Anker", category = "Electronics"))
        sourceDb.documentDao().upsertDocument(
            DocumentEntity("drv-doc-1", "drv-1", "anker.pdf", "application/pdf", docSha, docBytes.size.toLong())
        )
        sourcePrefs.setTheme("AMOLED")
        sourcePrefs.setDefaultCurrency("EUR")

        val storedDriveBlobs = ConcurrentHashMap<String, ByteArray>()
        val deletedIds = CopyOnWriteArrayList<String>()
        val generateIdsCount = AtomicInteger(0)
        val fail401Once = AtomicInteger(1)
        val fail503Once = AtomicInteger(1)

        // Pre-seed 6 older verified backups in Drive
        val olderFilesJson = (1..6).joinToString(",") { idx ->
            """{"id":"old-$idx","name":"keepwise_backup_0$idx.hvbackup","size":"200","createdTime":"2026-11-0${idx}T12:00:00Z","trashed":false,"sha256Checksum":"${idx.toString().repeat(64)}","appProperties":{"keepwiseRole":"backup_archive","keepwiseSha256":"${idx.toString().repeat(64)}"}}"""
        }

        var latestUploadedSha = ""
        var latestUploadedSize = 0
        var latestUploadedId = ""

        val url = startMockServer { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            if (ex.requestHeaders.getFirst("Authorization")?.contains("stale-tok") == true &&
                fail401Once.getAndDecrement() > 0
            ) {
                respondJson(ex, 401, """{"error":{"code":401,"message":"Token expired","errors":[{"reason":"authError"}]}}""")
                return@startMockServer
            }
            when {
                method == "GET" && path == "/drive/v3/about" ->
                    respondJson(ex, 200, """{"user":{"emailAddress":"user@example.com"}}""")
                method == "GET" && path == "/drive/v3/files/folder-prod" ->
                    respondJson(ex, 200, """{"id":"folder-prod","name":"Keepwise Backups","trashed":false}""")
                method == "GET" && path == "/drive/v3/files/generateIds" -> {
                    val count = generateIdsCount.incrementAndGet()
                    respondJson(ex, 200, """{"ids":["new-backup-id-$count"]}""")
                }
                method == "GET" && (path == "/drive/v3/files/new-backup-id-1" || path == "/drive/v3/files/old-6") -> {
                    val requestedId = path.substringAfterLast('/')
                    val existing = storedDriveBlobs[requestedId]
                    if (existing == null) {
                        respondJson(ex, 404, """{"error":{"code":404,"message":"Not found"}}""")
                    } else {
                        ex.responseHeaders.add("Content-Type", "application/octet-stream")
                        ex.sendResponseHeaders(200, existing.size.toLong())
                        ex.responseBody.use { it.write(existing) }
                    }
                }
                method == "POST" && path == "/upload/drive/v3/files" -> {
                    if (fail503Once.getAndDecrement() > 0) {
                        respondJson(ex, 503, """{"error":{"code":503,"message":"Temporary upstream error"}}""")
                        return@startMockServer
                    }
                    val ct = ex.requestHeaders.getFirst("Content-Type").orEmpty()
                    val boundary = Regex("boundary=([^;]+)").find(ct)?.groupValues?.get(1) ?: ""
                    val raw = ex.requestBody.readBytes()
                    val metaJson = extractPart(raw, boundary, 0).toString(Charsets.UTF_8)
                    val fileBytes = extractPart(raw, boundary, 1)
                    latestUploadedId = Regex(""""id":"([^"]+)"""").find(metaJson)?.groupValues?.get(1).orEmpty()
                    latestUploadedSize = fileBytes.size
                    latestUploadedSha = DriveBackupRestClient.sha256Hex(fileBytes)
                    storedDriveBlobs[latestUploadedId] = fileBytes
                    respondJson(
                        ex,
                        200,
                        """{"id":"$latestUploadedId","name":"keepwise_backup.hvbackup","size":"$latestUploadedSize","createdTime":"2026-12-07T18:00:00Z","trashed":false,"sha256Checksum":"$latestUploadedSha","appProperties":{"keepwiseRole":"backup_archive","keepwiseSha256":"$latestUploadedSha"}}"""
                    )
                }
                method == "GET" && path == "/drive/v3/files" -> {
                    val q = ex.requestURI.rawQuery.orEmpty()
                    if (q.contains("backup_root")) {
                        respondJson(ex, 200, """{"files":[{"id":"folder-prod","name":"Keepwise Backups","trashed":false}]}""")
                    } else {
                        val uploadedEntry = if (latestUploadedId.isNotEmpty()) {
                            """,{"id":"$latestUploadedId","name":"keepwise_backup.hvbackup","size":"$latestUploadedSize","createdTime":"2026-12-07T18:00:00Z","trashed":false,"sha256Checksum":"$latestUploadedSha","appProperties":{"keepwiseRole":"backup_archive","keepwiseSha256":"$latestUploadedSha"}}"""
                        } else ""
                        respondJson(ex, 200, """{"files":[$olderFilesJson$uploadedEntry]}""")
                    }
                }
                method == "DELETE" -> {
                    deletedIds.add(path.substringAfterLast('/'))
                    respondJson(ex, 204, "")
                }
                else -> respondJson(ex, 404, """{"error":{"code":404,"message":"Unexpected $method $path"}}""")
            }
        }

        val gateway = FakeDriveTokenGateway().apply {
            foregroundOutcome = DriveAuthOutcome.TokenAcquired("fg-tok", listOf("drive.file"))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("stale-tok", listOf("drive.file")))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("fresh-tok-1", listOf("drive.file")))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("fresh-tok-2", listOf("drive.file")))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("fresh-tok-3", listOf("drive.file")))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("fresh-tok-4", listOf("drive.file")))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("fresh-tok-5", listOf("drive.file")))
        }
        val driveRepo = DriveBackupRepository(
            appContext = sourceContext,
            localStore = localStore,
            preferences = sourcePrefs,
            backupManager = sourceBackupManager,
            cryptoKeyManager = cryptoKeyManager,
            tokenGateway = gateway,
            restClient = DriveBackupRestClient(apiBaseUrl = "$url/drive/v3", uploadBaseUrl = "$url/upload/drive/v3"),
            scheduler = DriveBackupScheduler(sourceContext),
            networkPolicyChecker = { DriveNetworkCheckResult.ALLOWED }
        )

        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val connectOutcome = driveRepo.startInteractiveConnect(controller.get())
        assertTrue(connectOutcome is DriveConnectOutcome.Connected)
        assertEquals(6, (connectOutcome as DriveConnectOutcome.Connected).backupCount)

        // Passphrase-free HVZIP001 backup + automatic daily scheduling & status CONNECTED->BACKED_UP
        driveRepo.setAutoBackupEnabled(true)
        assertTrue(localStore.getSnapshot().autoBackupEnabled)
        val scheduledAuto = WorkManager.getInstance(sourceContext)
            .getWorkInfosForUniqueWork(DriveBackupScheduler.UNIQUE_AUTO_BACKUP_WORK_NAME)
            .get()
        assertTrue(scheduledAuto.any { it.state == WorkInfo.State.ENQUEUED })
        val scheduledId = scheduledAuto.first().id

        // Calling ensureAutoBackupScheduled() on app startup must KEEP the existing daily schedule
        driveRepo.ensureAutoBackupScheduled()
        val afterEnsure = WorkManager.getInstance(sourceContext)
            .getWorkInfosForUniqueWork(DriveBackupScheduler.UNIQUE_AUTO_BACKUP_WORK_NAME)
            .get()
        assertEquals(scheduledId, afterEnsure.first().id)

        // Attempt 1 with op-id "op-dup-safe" hits 401 -> refreshes once -> hits 503 retryable
        val attempt1 = driveRepo.performManualDriveBackup(operationId = "op-dup-safe")
        assertTrue(attempt1 is DriveBackupStepOutcome.RetryableFailure)
        assertEquals(listOf("stale-tok"), gateway.clearedTokens)
        assertEquals("new-backup-id-1", localStore.getSnapshot().pendingCheckpoints["op-dup-safe"]?.fileId)

        // Retry with SAME operationId reuses pre-generated ID, succeeds & prunes ONLY oldest verified backup ("old-1")
        val attempt2 = driveRepo.performManualDriveBackup(operationId = "op-dup-safe")
        assertTrue(attempt2 is DriveBackupStepOutcome.Success)
        assertEquals(1, generateIdsCount.get())
        assertEquals(listOf("old-1"), deletedIds.toList())
        assertEquals(6, localStore.getSnapshot().availableBackups.size)
        assertEquals(DriveConnectionStatus.BACKED_UP, localStore.getSnapshot().status)

        // Uploaded bytes use portable passphrase-free HVZIP001 container
        val uploadedArchive = storedDriveBlobs["new-backup-id-1"]!!
        assertTrue(KeepwiseBackupManager.isPortableUnprotectedEnvelope(uploadedArchive))

        // Download & restore into wiped source DB/files WITHOUT any passphrase
        sourceDb.documentDao().deleteAllDocuments()
        sourceDb.assetDao().deleteAllAssets()
        sourceFiles.clearAllStoredFiles()
        sourcePrefs.setTheme("LIGHT")

        val remoteItem = localStore.getSnapshot().availableBackups.first { it.id == "new-backup-id-1" }
        assertTrue(remoteItem.isFullBackup)
        assertFalse(remoteItem.isEncryptedLegacy)
        val inspectRes = driveRepo.downloadAndInspectBackup(remoteItem)
        assertTrue(inspectRes.isSuccess)
        val restoredRes = driveRepo.applyInspectedDriveRestore(inspectRes.getOrThrow(), replaceExisting = true)
        assertTrue(restoredRes.isSuccess)
        assertEquals(1, sourceRepo.getAllAssetsSnapshot().size)
        assertEquals("Laptop Charger", sourceRepo.getAllAssetsSnapshot().first().name)
        assertArrayEquals(docBytes, sourceFiles.readStoredFileBytes(docSha))
        assertEquals("AMOLED", sourcePrefs.getSnapshot().theme)
        assertEquals("EUR", sourcePrefs.getSnapshot().defaultCurrency)

        // Legacy HVBAK001 encrypted backup on Drive still prompts for passphrase and restores cleanly when provided
        val legacyZip = buildRawZip(inspectRes.getOrThrow().manifest, mapOf(docSha to docBytes))
        val legacyBytes = KeepwiseBackupManager.encryptEnvelope(legacyZip, "LegacySecret#42".toCharArray(), 20_000)
        storedDriveBlobs["old-6"] = legacyBytes
        val legacyItem = localStore.getSnapshot().availableBackups.first { it.id == "old-6" }.copy(
            sizeBytes = legacyBytes.size.toLong(),
            sha256Checksum = DriveBackupRestClient.sha256Hex(legacyBytes),
            isEncryptedLegacy = true
        )
        val noPassAttempt = driveRepo.downloadAndInspectBackup(legacyItem)
        assertTrue(noPassAttempt.isFailure)
        assertTrue(noPassAttempt.exceptionOrNull() is PassphraseRequiredForBackupException)
        val withPassAttempt = driveRepo.downloadAndInspectBackup(legacyItem, "LegacySecret#42".toCharArray())
        assertTrue(withPassAttempt.isSuccess)

        // Disabling automatic backup cancels WorkManager job
        driveRepo.setAutoBackupEnabled(false)
        val afterDisable = WorkManager.getInstance(sourceContext)
            .getWorkInfosForUniqueWork(DriveBackupScheduler.UNIQUE_AUTO_BACKUP_WORK_NAME)
            .get()
        assertFalse(afterDisable.any { it.state == WorkInfo.State.ENQUEUED })

        // Disconnect with revoke=false records revocationPending without false success
        gateway.revokeResult = false
        val revoked = driveRepo.disconnect(controller.get())
        assertFalse(revoked)
        assertTrue(localStore.getSnapshot().revocationPending)
        assertNull(localStore.getSnapshot().connectedEmail)
    }

    @Test
    fun `portable passphrase-free local backup preserves full state and BackupRestoreScreen wraps full email cleanly`(): Unit = runBlocking {
        // Seed local inventory + document + preferences
        val docBytes = "Portable local PDF".toByteArray()
        val docSha = sourceFiles.writeVerifiedBytes(docBytes)
        sourceRepo.saveAsset(AssetEntity(id = "loc-1", name = "Air Purifier", brand = "Coway", category = "Appliances"))
        sourceDb.documentDao().upsertDocument(
            DocumentEntity("loc-doc-1", "loc-1", "purifier.pdf", "application/pdf", docSha, docBytes.size.toLong())
        )
        sourcePrefs.setTheme("DARK")
        sourcePrefs.setDefaultCurrency("GBP")

        val portableFile = File(tempFolder.root, "portable_test.hvbackup")
        val summary = sourceBackupManager.exportPortableToUri(Uri.fromFile(portableFile))
        assertEquals(1, summary.assetCount)
        assertEquals(1, summary.documentCount)
        assertTrue(KeepwiseBackupManager.isPortableUnprotectedEnvelope(portableFile.readBytes()))

        // Inspecting local portable file succeeds without any passphrase prompt
        val inspection = sourceBackupManager.inspectBackupUri(Uri.fromFile(portableFile))
        assertTrue(inspection is BackupInspectionResult.FullUnprotected)
        val fullInspection = sourceBackupManager.inspectFullBackupUri(Uri.fromFile(portableFile))

        // Wipe local state and restore passphrase-free
        sourceDb.documentDao().deleteAllDocuments()
        sourceDb.assetDao().deleteAllAssets()
        sourceFiles.clearAllStoredFiles()
        sourcePrefs.setTheme("LIGHT")
        sourcePrefs.setDefaultCurrency("USD")

        sourceBackupManager.applyVerifiedFullBackup(
            inspected = fullInspection,
            replaceExisting = true,
            restoreSettings = true
        )
        assertEquals("Air Purifier", sourceRepo.getAllAssetsSnapshot().single().name)
        assertArrayEquals(docBytes, sourceFiles.readStoredFileBytes(docSha))
        assertEquals("DARK", sourcePrefs.getSnapshot().theme)
        assertEquals("GBP", sourcePrefs.getSnapshot().defaultCurrency)

        // Verify connected full email wrapping and section hierarchy on narrow 320dp screen
        val longEmail = "very.long.account.name.for.testing@googleusercontent.example.com"
        localStore.recordConnected(
            email = longEmail,
            folderId = "folder-1",
            availableBackups = emptyList()
        )
        assertEquals(DriveConnectionStatus.CONNECTED, localStore.getSnapshot().status)

        val driveRepo = DriveBackupRepository(
            appContext = sourceContext,
            localStore = localStore,
            preferences = sourcePrefs,
            backupManager = sourceBackupManager,
            cryptoKeyManager = cryptoKeyManager,
            tokenGateway = FakeDriveTokenGateway(),
            restClient = DriveBackupRestClient(),
            scheduler = DriveBackupScheduler(sourceContext),
            networkPolicyChecker = { DriveNetworkCheckResult.ALLOWED }
        )
        val vm = SettingsViewModel(
            repository = sourceRepo,
            preferences = sourcePrefs,
            backupManager = sourceBackupManager,
            warrantyScheduler = WarrantyAlertScheduler(sourceContext),
            cryptoKeyManager = cryptoKeyManager,
            driveBackupRepository = driveRepo,
            appContext = baseContext
        )

        composeTestRule.setContent {
            KeepwiseTheme(themeMode = "AMOLED") {
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.15f)) {
                    Box(modifier = Modifier.requiredWidth(320.dp)) {
                        BackupRestoreScreen(viewModel = vm, onNavigateBack = {})
                    }
                }
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Connected").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("drive_connected_email").performScrollTo().assertIsDisplayed()
        val emailBounds = composeTestRule.onNodeWithTag("drive_connected_email").getUnclippedBoundsInRoot()
        assertTrue(emailBounds.right <= 320.dp)
        // Disconnect sits directly beside/inside the connected account block and asks confirmation
        composeTestRule.onNodeWithTag("action_disconnect_google").performScrollTo().assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("disconnect_confirm_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithText("Cancel").performClick()
        composeTestRule.waitForIdle()

        // Scroll to Backup Frequency & Mobile Data settings, choose Weekly without triggering another backup
        composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToKey("auto_backup_card")
        composeTestRule.onNodeWithTag("auto_backup_card").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("frequency_selector_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("freq_option_weekly").performClick()
        val freqDeadline = System.currentTimeMillis() + 3_000L
        while (localStore.getSnapshot().autoBackupFrequency != DriveAutoBackupFrequency.WEEKLY && System.currentTimeMillis() < freqDeadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        composeTestRule.waitForIdle()
        assertEquals(DriveAutoBackupFrequency.WEEKLY, localStore.getSnapshot().autoBackupFrequency)
        assertFalse(vm.uiState.value.driveBackupProgress.isRunning)
        composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToKey("mobile_data_setting_row")
        composeTestRule.onNodeWithTag("switch_mobile_data").performScrollTo().assertIsDisplayed()
        assertFalse(localStore.getSnapshot().backupOverMobileData)
        composeTestRule.onNodeWithText("Set Backup Passphrase").assertDoesNotExist()

        // Available Backups expands cleanly & triggers non-blocking refresh
        composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToKey("available_backups_header")
        composeTestRule.onNodeWithTag("available_backups_header").performClick()
        composeTestRule.waitForIdle()
        assertFalse(vm.uiState.value.isBusy)
        composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToKey("available_backups_empty")
        composeTestRule.onNodeWithTag("available_backups_empty_card").performScrollTo().assertIsDisplayed()

        // Single local backup file entry point (no duplicate restore button)
        composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToKey("local_backup_section")
        composeTestRule.onNodeWithTag("local_backup_section_card").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("local_backup_unprotected_warning").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("action_save_backup_file").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("action_choose_backup_file").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("action_restore_choose_file").assertDoesNotExist()

        // Tap Back Up Now -> enqueues non-blocking background WorkManager task with inline stage bar (no modal dialog)
        composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToKey("google_drive_section")
        composeTestRule.onNodeWithTag("action_backup_now").performScrollTo().performClick()
        val deadline = System.currentTimeMillis() + 3_000L
        while (!vm.uiState.value.driveBackupProgress.isRunning && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        composeTestRule.waitForIdle()
        assertFalse(vm.uiState.value.isBusy)
        assertTrue(vm.uiState.value.driveBackupProgress.isRunning)
        composeTestRule.onNodeWithTag("drive_backup_progress_bar").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("drive_backup_stage_label").assertIsDisplayed()
        WorkManager.getInstance(sourceContext).cancelUniqueWork(DriveBackupScheduler.UNIQUE_MANUAL_BACKUP_WORK_NAME)
        composeTestRule.waitForIdle()
    }

    @Test
    fun `concurrent manual and automatic backup calls are serialized without duplicate uploads`(): Unit = runBlocking {
        val uploadStarted = java.util.concurrent.CountDownLatch(1)
        val allowUploadFinish = java.util.concurrent.CountDownLatch(1)
        val uploadCount = AtomicInteger(0)
        val url = startMockServer { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            when {
                method == "GET" && path == "/drive/v3/about" ->
                    respondJson(ex, 200, """{"user":{"emailAddress":"sync@example.com"}}""")
                method == "GET" && path == "/drive/v3/files" -> {
                    val q = ex.requestURI.rawQuery.orEmpty()
                    if (q.contains("backup_root")) {
                        respondJson(ex, 200, """{"files":[{"id":"folder-sync","name":"Keepwise Backups","trashed":false}]}""")
                    } else {
                        respondJson(ex, 200, """{"files":[]}""")
                    }
                }
                method == "GET" && path == "/drive/v3/files/folder-sync" ->
                    respondJson(ex, 200, """{"id":"folder-sync","name":"Keepwise Backups","trashed":false}""")
                method == "GET" && path == "/drive/v3/files/generateIds" ->
                    respondJson(ex, 200, """{"ids":["sync-id-1"]}""")
                method == "POST" && path == "/upload/drive/v3/files" -> {
                    uploadCount.incrementAndGet()
                    uploadStarted.countDown()
                    allowUploadFinish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    val raw = ex.requestBody.readBytes()
                    val boundary = Regex("boundary=([^;]+)").find(ex.requestHeaders.getFirst("Content-Type").orEmpty())?.groupValues?.get(1) ?: ""
                    val fileBytes = extractPart(raw, boundary, 1)
                    val sha = DriveBackupRestClient.sha256Hex(fileBytes)
                    respondJson(
                        ex,
                        200,
                        """{"id":"sync-id-1","name":"keepwise_backup.hvbackup","size":"${fileBytes.size}","createdTime":"2026-12-07T18:30:00Z","trashed":false,"sha256Checksum":"$sha","appProperties":{"keepwiseRole":"backup_archive","keepwiseFullBackup":"true","keepwiseFormat":"hvzip_v1","keepwiseSha256":"$sha"}}"""
                    )
                }
                else -> respondJson(ex, 404, """{"error":{"code":404,"message":"Unexpected $method $path"}}""")
            }
        }
        val gateway = FakeDriveTokenGateway().apply {
            foregroundOutcome = DriveAuthOutcome.TokenAcquired("tok-1", listOf("drive.file"))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("tok-1", listOf("drive.file")))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("tok-2", listOf("drive.file")))
        }
        val driveRepo = DriveBackupRepository(
            appContext = sourceContext,
            localStore = localStore,
            preferences = sourcePrefs,
            backupManager = sourceBackupManager,
            cryptoKeyManager = cryptoKeyManager,
            tokenGateway = gateway,
            restClient = DriveBackupRestClient(apiBaseUrl = "$url/drive/v3", uploadBaseUrl = "$url/upload/drive/v3"),
            scheduler = DriveBackupScheduler(sourceContext),
            networkPolicyChecker = { DriveNetworkCheckResult.ALLOWED }
        )
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        assertTrue(driveRepo.startInteractiveConnect(controller.get()) is DriveConnectOutcome.Connected)
        driveRepo.setAutoBackupEnabled(true)

        val firstJob = async(Dispatchers.IO) {
            driveRepo.performManualDriveBackup(operationId = "op-first")
        }
        assertTrue(uploadStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val secondConcurrent = driveRepo.performBackgroundAutoBackup("op-concurrent-bg")
        assertTrue(secondConcurrent is DriveBackupStepOutcome.Skipped)
        allowUploadFinish.countDown()
        assertTrue(firstJob.await() is DriveBackupStepOutcome.Success)
        assertEquals(1, uploadCount.get())
    }

    // -------------------------------------------------------------------------
    // 4. Offline capability + UI state handling & localization checks
    // -------------------------------------------------------------------------

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `disconnected mode makes zero network calls and redesigned UI exposes localized friendly labels`() = runBlocking {
        val gateway = FakeDriveTokenGateway()
        val offlineCallCount = AtomicInteger(0)
        val url = startMockServer { ex ->
            offlineCallCount.incrementAndGet()
            respondJson(ex, 500, "{}")
        }
        val driveRepo = DriveBackupRepository(
            appContext = sourceContext,
            localStore = localStore,
            preferences = sourcePrefs,
            backupManager = sourceBackupManager,
            cryptoKeyManager = cryptoKeyManager,
            tokenGateway = gateway,
            restClient = DriveBackupRestClient(apiBaseUrl = "$url/drive/v3", uploadBaseUrl = "$url/upload/drive/v3"),
            scheduler = DriveBackupScheduler(sourceContext),
            networkPolicyChecker = { DriveNetworkCheckResult.ALLOWED }
        )

        // Background auto-backup while disconnected performs 0 network or token calls
        val bgRes = driveRepo.performBackgroundAutoBackup("bg-offline-check")
        assertTrue(bgRes is DriveBackupStepOutcome.Skipped)
        assertEquals(0, offlineCallCount.get())
        assertEquals(0, gateway.backgroundCalls.get())

        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val uiScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val vm = SettingsViewModel(
                repository = sourceRepo,
                preferences = sourcePrefs,
                backupManager = sourceBackupManager,
                warrantyScheduler = WarrantyAlertScheduler(sourceContext),
                cryptoKeyManager = cryptoKeyManager,
                driveBackupRepository = driveRepo,
                appContext = baseContext
            )

            composeTestRule.setContent {
                KeepwiseTheme(themeMode = "AMOLED") {
                    BackupRestoreScreen(viewModel = vm, onNavigateBack = {})
                }
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithText("Backup & Restore").assertIsDisplayed()
            composeTestRule.onNodeWithText("Not Connected").performScrollTo().assertIsDisplayed()
            composeTestRule.onNodeWithTag("action_connect_google").performScrollTo().assertIsDisplayed()
            composeTestRule.onNodeWithTag("action_backup_now").performScrollTo().assertIsEnabled().assertIsDisplayed()
            composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .performScrollToKey("local_backup_section")
            composeTestRule.onNodeWithTag("action_choose_backup_file").performScrollTo().assertIsEnabled().assertIsDisplayed()

            // No forbidden jargon anywhere on user screen
            composeTestRule.onNodeWithText("OAuth", substring = true, ignoreCase = true).assertDoesNotExist()
            composeTestRule.onNodeWithText("token", substring = true, ignoreCase = true).assertDoesNotExist()
            composeTestRule.onNodeWithText("worker", substring = true, ignoreCase = true).assertDoesNotExist()
            composeTestRule.onNodeWithText("manifest", substring = true, ignoreCase = true).assertDoesNotExist()
            composeTestRule.onNodeWithText("SQLCipher", substring = true, ignoreCase = true).assertDoesNotExist()
            composeTestRule.onNodeWithText("Keystore", substring = true, ignoreCase = true).assertDoesNotExist()

            // Scroll LazyColumn to Backup Frequency & Mobile Data & verify no passphrase prompt on Save Backup File
            composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .performScrollToKey("auto_backup_card")
            composeTestRule.onNodeWithTag("auto_backup_card").performScrollTo().assertIsDisplayed()
            composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .performScrollToKey("mobile_data_setting_row")
            composeTestRule.onNodeWithTag("switch_mobile_data").performScrollTo().assertIsDisplayed()

            composeTestRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
                .performScrollToKey("local_backup_section")
            composeTestRule.onNodeWithTag("action_save_backup_file").performScrollTo().assertIsDisplayed()
            composeTestRule.onNodeWithTag("local_backup_unprotected_warning").performScrollTo().assertIsDisplayed()
            composeTestRule.onNodeWithText("Set Backup Passphrase").assertDoesNotExist()
            composeTestRule.onNodeWithText("Save Encrypted Backup").assertDoesNotExist()

            // Keep compose pump happy
            ShadowLooper.idleMainLooper()
            uiScope.run { }
            Unit
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `frequency selector, mobile data constraint, onboarding entry, and green theme selection work safely`(): Unit = runBlocking {
        // 1. Mobile data default OFF & unmetered WorkManager constraints + frequency replacement
        var simulatedNetwork = DriveNetworkCheckResult.REQUIRES_UNMETERED_WIFI
        val uploadCount = AtomicInteger(0)
        val url = startMockServer { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            when {
                method == "GET" && path == "/drive/v3/about" ->
                    respondJson(ex, 200, """{"user":{"emailAddress":"freq@example.com"}}""")
                method == "GET" && path == "/drive/v3/files" -> {
                    val q = ex.requestURI.rawQuery.orEmpty()
                    if (q.contains("backup_root")) {
                        respondJson(ex, 200, """{"files":[{"id":"folder-f","name":"Keepwise Backups","trashed":false}]}""")
                    } else {
                        respondJson(ex, 200, """{"files":[]}""")
                    }
                }
                method == "GET" && path == "/drive/v3/files/folder-f" ->
                    respondJson(ex, 200, """{"id":"folder-f","name":"Keepwise Backups","trashed":false}""")
                method == "POST" && path == "/upload/drive/v3/files" -> {
                    uploadCount.incrementAndGet()
                    respondJson(ex, 500, "{}")
                }
                else -> respondJson(ex, 404, "{}")
            }
        }
        val gateway = FakeDriveTokenGateway().apply {
            foregroundOutcome = DriveAuthOutcome.TokenAcquired("tok-freq", listOf("drive.file"))
        }
        val driveRepo = DriveBackupRepository(
            appContext = sourceContext,
            localStore = localStore,
            preferences = sourcePrefs,
            backupManager = sourceBackupManager,
            cryptoKeyManager = cryptoKeyManager,
            tokenGateway = gateway,
            restClient = DriveBackupRestClient(apiBaseUrl = "$url/drive/v3", uploadBaseUrl = "$url/upload/drive/v3"),
            scheduler = DriveBackupScheduler(sourceContext),
            networkPolicyChecker = { requireUnmetered ->
                if (requireUnmetered) simulatedNetwork else DriveNetworkCheckResult.ALLOWED
            }
        )
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        assertTrue(driveRepo.startInteractiveConnect(controller.get()) is DriveConnectOutcome.Connected)
        assertFalse(localStore.getSnapshot().backupOverMobileData)

        // Daily, Weekly, Monthly schedule WorkManager with initial delay + UNMETERED constraint and never trigger immediate backup
        val beforeScheduleMs = System.currentTimeMillis()
        driveRepo.setAutoBackupFrequency(DriveAutoBackupFrequency.WEEKLY)
        var infos = WorkManager.getInstance(sourceContext)
            .getWorkInfosForUniqueWork(DriveBackupScheduler.UNIQUE_AUTO_BACKUP_WORK_NAME).get()
        assertEquals(1, infos.count { it.state == WorkInfo.State.ENQUEUED })
        assertEquals(androidx.work.NetworkType.UNMETERED, infos.first().constraints.requiredNetworkType)
        assertTrue(infos.first().nextScheduleTimeMillis >= beforeScheduleMs + java.util.concurrent.TimeUnit.DAYS.toMillis(6))
        assertEquals(0, uploadCount.get())

        // Switching mobile data ON switches constraint to CONNECTED without triggering upload
        driveRepo.setBackupOverMobileData(true)
        infos = WorkManager.getInstance(sourceContext)
            .getWorkInfosForUniqueWork(DriveBackupScheduler.UNIQUE_AUTO_BACKUP_WORK_NAME).get()
        assertEquals(androidx.work.NetworkType.CONNECTED, infos.first().constraints.requiredNetworkType)
        assertEquals(0, uploadCount.get())

        // Turning mobile data OFF blocks manual backup over metered network with clear Wi-Fi error
        driveRepo.setBackupOverMobileData(false)
        simulatedNetwork = DriveNetworkCheckResult.REQUIRES_UNMETERED_WIFI
        assertFalse(driveRepo.enqueueManualBackup())
        assertTrue(driveRepo.backupProgressFlow.value.errorMessage.orEmpty().contains("Wi-Fi"))

        // MONTHLY -> MANUAL_ONLY -> OFF transitions work cleanly and disconnect preserves frequency
        driveRepo.setAutoBackupFrequency(DriveAutoBackupFrequency.MONTHLY)
        infos = WorkManager.getInstance(sourceContext)
            .getWorkInfosForUniqueWork(DriveBackupScheduler.UNIQUE_AUTO_BACKUP_WORK_NAME).get()
        assertEquals(1, infos.count { it.state == WorkInfo.State.ENQUEUED })

        driveRepo.setAutoBackupFrequency(DriveAutoBackupFrequency.MANUAL_ONLY)
        infos = WorkManager.getInstance(sourceContext)
            .getWorkInfosForUniqueWork(DriveBackupScheduler.UNIQUE_AUTO_BACKUP_WORK_NAME).get()
        assertFalse(infos.any { it.state == WorkInfo.State.ENQUEUED })

        driveRepo.setAutoBackupFrequency(DriveAutoBackupFrequency.OFF)
        simulatedNetwork = DriveNetworkCheckResult.ALLOWED
        assertFalse(driveRepo.enqueueManualBackup())
        assertTrue(driveRepo.backupProgressFlow.value.errorMessage.orEmpty().contains("Off"))
        // Local backup-file export still works when Drive is Off
        val localOut = File(tempFolder.root, "local_when_drive_off.hvbackup")
        assertNotNull(sourceBackupManager.exportPortableToUri(Uri.fromFile(localOut)))

        // Disconnect preserves chosen frequency (WEEKLY)
        driveRepo.setAutoBackupFrequency(DriveAutoBackupFrequency.WEEKLY)
        driveRepo.disconnect(controller.get())
        assertEquals(DriveAutoBackupFrequency.WEEKLY, localStore.getSnapshot().autoBackupFrequency)

        // 2. Onboarding state & WelcomeEntryScreen + green theme verification
        assertFalse(sourcePrefs.getSnapshot().hasCompletedOnboarding)
        sourcePrefs.setTheme("DARK")
        assertTrue(sourcePrefs.getSnapshot().hasCompletedOnboarding)

        var restoreTapped = false
        var continueTapped = false
        var capturedPrimaryDark: Color? = null
        composeTestRule.setContent {
            KeepwiseTheme(themeMode = "DARK", useDynamicColor = false) {
                capturedPrimaryDark = MaterialTheme.colorScheme.primary
                WelcomeEntryScreen(
                    onRestoreBackupClick = { restoreTapped = true },
                    onContinueClick = { continueTapped = true }
                )
            }
        }
        composeTestRule.waitForIdle()
        assertEquals(Color(0xFF065949), capturedPrimaryDark)
        composeTestRule.onNodeWithTag("onboarding_welcome_screen").assertIsDisplayed()
        composeTestRule.onNodeWithTag("onboarding_restore_backup_button").performClick()
        composeTestRule.onNodeWithTag("onboarding_continue_button").performClick()
        assertTrue(restoreTapped)
        assertTrue(continueTapped)
    }

    @Test
    fun `restore defers orphan cleanup and preserves existing files when settings or alert restoration fails`(): Unit = runBlocking {
        // Seed existing inventory + attachment + settings
        val existingBytes = "Existing protected receipt PDF bytes".toByteArray()
        val existingSha = sourceFiles.writeVerifiedBytes(existingBytes)
        sourceRepo.saveAsset(AssetEntity(id = "existing-1", name = "Existing Generator", category = "Home & Furniture"))
        sourceDb.documentDao().upsertDocument(
            DocumentEntity("existing-doc-1", "existing-1", "existing_receipt.pdf", "application/pdf", existingSha, existingBytes.size.toLong())
        )
        sourcePrefs.setTheme("DARK")
        sourcePrefs.setDefaultCurrency("GBP")

        // Export a different backup payload to restore over the seeded state
        val incomingBytes = "Incoming replacement manual PDF bytes".toByteArray()
        val incomingSha = DocumentStorageManager.computeSha256(incomingBytes)
        val incomingManifest = KeepwiseBackupManifest(
            formatVersion = 1,
            schemaVersion = KeepwiseBackupManager.CURRENT_SCHEMA_VERSION,
            exportedAtMillis = System.currentTimeMillis(),
            assets = listOf(AssetEntity(id = "incoming-1", name = "Incoming Washer", category = "Electronics & Appliances")),
            documents = listOf(
                DocumentEntity("incoming-doc-1", "incoming-1", "washer_manual.pdf", "application/pdf", incomingSha, incomingBytes.size.toLong())
            ),
            portableSettings = com.example.data.backup.PortableSettingsSnapshot(
                theme = "LIGHT",
                defaultCurrency = "EUR"
            )
        )
        val zipBytes = buildRawZip(incomingManifest, mapOf(incomingSha to incomingBytes))
        val backupFile = File(tempFolder.root, "fault_restore_test.hvbackup").apply {
            writeBytes(KeepwiseBackupManager.encodePortableEnvelope(zipBytes))
        }
        val inspected = sourceBackupManager.inspectFullBackupUri(Uri.fromFile(backupFile))

        // 1. Fault during settings restoration preserves existing files, DB records, and settings
        val settingsFaultManager = KeepwiseBackupManager(
            context = sourceContext,
            repository = sourceRepo,
            fileManager = sourceFiles,
            preferences = sourcePrefs,
            backupReminderScheduler = BackupReminderScheduler(sourceContext),
            onAfterSettingsRestore = { throw IllegalStateException("Simulated settings failure") }
        )
        assertThrowsAny {
            runBlocking {
                settingsFaultManager.applyVerifiedFullBackup(
                    inspected = inspected,
                    replaceExisting = true,
                    restoreSettings = true
                )
            }
        }
        assertTrue(sourceFiles.resolveSafeStoredFile(existingSha).exists())
        assertArrayEquals(existingBytes, sourceFiles.readStoredFileBytes(existingSha))
        assertFalse(sourceFiles.resolveSafeStoredFile(incomingSha).exists())
        assertEquals("Existing Generator", sourceRepo.getAllAssetsSnapshot().single().name)
        assertEquals("DARK", sourcePrefs.getSnapshot().theme)
        assertEquals("GBP", sourcePrefs.getSnapshot().defaultCurrency)

        // 2. Fault during alert rescheduling preserves existing files, DB records, and settings
        val alertFaultRepo = object : com.example.data.repository.AssetRepository by sourceRepo {
            override suspend fun rescheduleAllAlerts(settings: com.example.data.prefs.KeepwiseSettingsState?) {
                throw IllegalStateException("Simulated alert scheduler failure")
            }
        }
        val alertFaultManager = KeepwiseBackupManager(
            context = sourceContext,
            repository = alertFaultRepo,
            fileManager = sourceFiles,
            preferences = sourcePrefs,
            backupReminderScheduler = BackupReminderScheduler(sourceContext)
        )
        assertThrowsAny {
            runBlocking {
                alertFaultManager.applyVerifiedFullBackup(
                    inspected = inspected,
                    replaceExisting = true,
                    restoreSettings = true
                )
            }
        }
        assertTrue(sourceFiles.resolveSafeStoredFile(existingSha).exists())
        assertArrayEquals(existingBytes, sourceFiles.readStoredFileBytes(existingSha))
        assertFalse(sourceFiles.resolveSafeStoredFile(incomingSha).exists())
        assertEquals("Existing Generator", sourceRepo.getAllAssetsSnapshot().single().name)
        assertEquals("DARK", sourcePrefs.getSnapshot().theme)
        assertEquals("GBP", sourcePrefs.getSnapshot().defaultCurrency)

        // 3. Successful restore now commits and cleans up orphan previous file
        sourceBackupManager.applyVerifiedFullBackup(
            inspected = inspected,
            replaceExisting = true,
            restoreSettings = true
        )
        assertFalse(sourceFiles.resolveSafeStoredFile(existingSha).exists())
        assertTrue(sourceFiles.resolveSafeStoredFile(incomingSha).exists())
        assertEquals("Incoming Washer", sourceRepo.getAllAssetsSnapshot().single().name)
        assertEquals("LIGHT", sourcePrefs.getSnapshot().theme)
        assertEquals("EUR", sourcePrefs.getSnapshot().defaultCurrency)
    }

    // -------------------------------------------------------------------------
    // Test Helpers & Fakes
    // -------------------------------------------------------------------------

    private fun buildRawZip(
        manifest: KeepwiseBackupManifest,
        docs: Map<String, ByteArray>
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        val json = Json { encodeDefaults = true }
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry("vault_manifest.json"))
            zip.write(json.encodeToString(manifest).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for ((sha, bytes) in docs) {
                zip.putNextEntry(ZipEntry("docs/$sha"))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun startMockServer(handler: (HttpExchange) -> Unit): String {
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/") { exchange -> handler(exchange) }
        srv.start()
        server = srv
        return "http://127.0.0.1:${srv.address.port}"
    }

    private fun respondJson(exchange: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (bytes.isNotEmpty()) {
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        }
        exchange.sendResponseHeaders(code, if (code == 204) -1L else bytes.size.toLong())
        if (code != 204) {
            exchange.responseBody.use { it.write(bytes) }
        } else {
            exchange.close()
        }
    }

    private fun extractPart(raw: ByteArray, boundary: String, partIndex: Int): ByteArray {
        val text = raw.toString(Charsets.ISO_8859_1)
        val delim = "--$boundary"
        var pos = 0
        for (i in 0..partIndex) {
            pos = text.indexOf(delim, pos)
            if (pos < 0) return ByteArray(0)
            pos += delim.length
        }
        val headerEnd = text.indexOf("\r\n\r\n", pos) + 4
        val nextDelim = text.indexOf(delim, headerEnd)
        return raw.copyOfRange(headerEnd, nextDelim - 2)
    }

    private fun assertThrowsAny(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: Throwable) {
            threw = true
        }
        assertTrue("Expected operation to throw", threw)
    }

    private class IsolatedFilesContext(
        base: Context,
        private val customFilesDir: File
    ) : ContextWrapper(base) {
        override fun getFilesDir(): File = customFilesDir
    }

    private class AesGcmTestAead : Aead {
        private val key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")

        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray?): ByteArray {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            if (associatedData != null) cipher.updateAAD(associatedData)
            val ct = cipher.doFinal(plaintext)
            return iv + ct
        }

        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray?): ByteArray {
            val iv = ciphertext.copyOfRange(0, 12)
            val ct = ciphertext.copyOfRange(12, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            if (associatedData != null) cipher.updateAAD(associatedData)
            return cipher.doFinal(ct)
        }
    }

    private class FakeDriveTokenGateway : DriveTokenGateway {
        var foregroundOutcome: DriveAuthOutcome = DriveAuthOutcome.Failed(detail = "unset")
        val backgroundOutcomes = ArrayDeque<DriveAuthOutcome>()
        val clearedTokens = CopyOnWriteArrayList<String>()
        val backgroundCalls = AtomicInteger(0)
        var revokeResult = true

        override suspend fun authorizeForeground(activity: Activity, hintedEmail: String?): DriveAuthOutcome = foregroundOutcome
        override fun extractResultFromIntent(context: Context, data: Intent?): DriveAuthOutcome = foregroundOutcome
        override suspend fun authorizeBackground(applicationContext: Context, hintedEmail: String?): DriveAuthOutcome {
            backgroundCalls.incrementAndGet()
            return if (backgroundOutcomes.isNotEmpty()) backgroundOutcomes.removeFirst() else DriveAuthOutcome.TokenAcquired("bg-tok", listOf("drive.file"))
        }
        override suspend fun clearToken(context: Context, accessToken: String): Boolean {
            clearedTokens.add(accessToken)
            return true
        }
        override suspend fun revokeDriveScope(context: Context, hintedEmail: String?): Boolean = revokeResult
    }
}
