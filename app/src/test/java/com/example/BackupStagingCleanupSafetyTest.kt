package com.example

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.backup.PassphraseRequiredForBackupException
import com.example.data.backup.drive.DriveAuthOutcome
import com.example.data.backup.drive.DriveBackupLocalStore
import com.example.data.backup.drive.DriveBackupRepository
import com.example.data.backup.drive.DriveBackupRestClient
import com.example.data.backup.drive.DriveConnectOutcome
import com.example.data.backup.drive.DriveNetworkCheckResult
import com.example.data.backup.drive.DriveRemoteBackupItem
import com.example.data.backup.drive.DriveTokenGateway
import com.example.data.crypto.CryptoKeyManager
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.ui.settings.SettingsViewModel
import com.example.worker.backup.BackupReminderScheduler
import com.example.worker.backup.DriveBackupScheduler
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.warranty.WarrantyAlertScheduler
import com.google.crypto.tink.Aead
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupStagingCleanupSafetyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var baseContext: Context
    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var isolatedContext: Context
    private lateinit var db: KeepwiseDatabase
    private lateinit var fileManager: DocumentStorageManager
    private lateinit var prefs: KeepwisePreferences
    private lateinit var repo: AssetRepositoryImpl
    private lateinit var backupManager: KeepwiseBackupManager
    private var server: HttpServer? = null

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        filesDir = tempFolder.newFolder("vault_files")
        cacheDir = tempFolder.newFolder("vault_cache")
        isolatedContext = StagingTestContext(baseContext, filesDir, cacheDir)
        db = Room.inMemoryDatabaseBuilder(isolatedContext, KeepwiseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        fileManager = DocumentStorageManager(isolatedContext)
        prefs = KeepwisePreferences(isolatedContext)
        repo = AssetRepositoryImpl(
            databaseProvider = { db },
            fileManager = fileManager,
            expiryScheduler = ExpiryAlertScheduler(isolatedContext),
            warrantyScheduler = WarrantyAlertScheduler(isolatedContext)
        )
        backupManager = KeepwiseBackupManager(
            context = isolatedContext,
            repository = repo,
            fileManager = fileManager,
            preferences = prefs,
            backupReminderScheduler = BackupReminderScheduler(isolatedContext)
        )
    }

    @After
    fun tearDown() {
        server?.stop(0)
        db.close()
    }

    @Test
    fun `active backup staging survives cleanup even across aged timestamps and future clock`() = runBlocking {
        val docBytes = "warranty-card-payload".toByteArray(Charsets.UTF_8)
        val sha = fileManager.writeVerifiedBytes(docBytes)
        repo.saveAsset(AssetEntity(id = "item-1", name = "Router", category = "Electronics & Appliances"))
        db.documentDao().upsertDocument(
            DocumentEntity("doc-1", "item-1", "router.pdf", "application/pdf", sha, docBytes.size.toLong())
        )

        val staged = backupManager.createStagedPortableArchive()
        assertTrue(staged.file.exists())
        assertTrue(backupManager.isStagingEntryProtected(staged.file))

        // Age staged file well beyond 2 hours and also test future wall-clock cutoff
        val oldTimestamp = System.currentTimeMillis() - (5L * 60L * 60L * 1000L)
        assertTrue(staged.file.setLastModified(oldTimestamp))

        val deleted = backupManager.pruneStaleStagingEntries(nowMillis = System.currentTimeMillis() + 10_000_000L)
        assertEquals(0, deleted)
        assertTrue("Active backup staging archive must not be deleted", staged.file.exists())

        staged.cleanup()
        assertFalse(staged.file.exists())
        assertFalse(backupManager.isStagingEntryProtected(staged.file))
    }

    @Test
    fun `active Drive download staging survives concurrent cleanup`() = runBlocking {
        val docBytes = "drive-restore-doc".toByteArray(Charsets.UTF_8)
        val sha = fileManager.writeVerifiedBytes(docBytes)
        repo.saveAsset(AssetEntity(id = "dl-item-1", name = "Toaster", category = "Electronics & Appliances"))
        db.documentDao().upsertDocument(
            DocumentEntity("dl-doc-1", "dl-item-1", "receipt.pdf", "application/pdf", sha, docBytes.size.toLong())
        )
        val archiveBytes = ByteArrayOutputStream().apply { backupManager.exportPortableToStream(this) }.toByteArray()
        val archiveSha = sha256Hex(archiveBytes)

        val downloadStarted = CountDownLatch(1)
        val allowFinishDownload = CountDownLatch(1)
        val url = startMockServer { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.rawQuery.orEmpty()
            when {
                path == "/drive/v3/about" -> respondJson(ex, 200, """{"user":{"emailAddress":"dl@example.com"}}""")
                path == "/drive/v3/files" && query.contains("backup_root") ->
                    respondJson(ex, 200, """{"files":[{"id":"folder-dl","name":"Keepwise Backups","trashed":false}]}""")
                path == "/drive/v3/files" ->
                    respondJson(ex, 200, """{"files":[]}""")
                path == "/drive/v3/files/remote-dl-1" && query.contains("alt=media") -> {
                    ex.responseHeaders.add("Content-Type", "application/octet-stream")
                    ex.sendResponseHeaders(200, archiveBytes.size.toLong())
                    ex.responseBody.use { out ->
                        out.write(archiveBytes, 0, minOf(64, archiveBytes.size))
                        out.flush()
                        downloadStarted.countDown()
                        allowFinishDownload.await(5, TimeUnit.SECONDS)
                        if (archiveBytes.size > 64) {
                            out.write(archiveBytes, 64, archiveBytes.size - 64)
                        }
                    }
                }
                else -> respondJson(ex, 404, "{}")
            }
        }

        val dstFilesDir = tempFolder.newFolder("dst_files")
        val dstCacheDir = tempFolder.newFolder("dst_cache")
        val dstContext = StagingTestContext(baseContext, dstFilesDir, dstCacheDir)
        val dstDb = Room.inMemoryDatabaseBuilder(dstContext, KeepwiseDatabase::class.java).allowMainThreadQueries().build()
        val dstFiles = DocumentStorageManager(dstContext)
        val dstPrefs = KeepwisePreferences(dstContext)
        val dstRepo = AssetRepositoryImpl({ dstDb }, dstFiles)
        val dstBackup = KeepwiseBackupManager(dstContext, dstRepo, dstFiles, dstPrefs)
        val localStore = DriveBackupLocalStore(dstContext)
        val driveRepo = DriveBackupRepository(
            appContext = dstContext,
            localStore = localStore,
            preferences = dstPrefs,
            backupManager = dstBackup,
            cryptoKeyManager = CryptoKeyManager(dstContext, aeadProvider = { TestAesGcmAead() }),
            tokenGateway = StaticFakeGateway(),
            restClient = DriveBackupRestClient(apiBaseUrl = "$url/drive/v3", uploadBaseUrl = "$url/upload/drive/v3"),
            scheduler = DriveBackupScheduler(dstContext),
            networkPolicyChecker = { DriveNetworkCheckResult.ALLOWED }
        )

        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        assertTrue(driveRepo.startInteractiveConnect(controller.get()) is DriveConnectOutcome.Connected)

        val item = DriveRemoteBackupItem(
            id = "remote-dl-1",
            fileName = "keepwise_backup.hvbackup",
            createdAtMillis = 1_800_000_000_000L,
            sizeBytes = archiveBytes.size.toLong(),
            sha256Checksum = archiveSha
        )

        val dlJob = launch(Dispatchers.IO) {
            val res = driveRepo.downloadAndInspectBackup(item)
            assertTrue(res.isSuccess)
            val inspected = res.getOrThrow()
            try {
                assertNotNull(inspected.resolveStagedDocFile(sha))
            } finally {
                inspected.cleanupStaging()
            }
        }

        assertTrue(downloadStarted.await(5, TimeUnit.SECONDS))
        val stagingDir = File(dstCacheDir, "keepwise_backup_staging")
        val activeDownloadFile = stagingDir.listFiles()?.firstOrNull { it.name.startsWith("drive_download_") }
        assertNotNull("Expected active download file in staging", activeDownloadFile)
        assertTrue(dstBackup.isStagingEntryProtected(activeDownloadFile!!))

        // Aggressive cleanup with future clock must NOT remove the active download file
        assertEquals(0, dstBackup.pruneStaleStagingEntries(nowMillis = System.currentTimeMillis() + 20_000_000L))
        assertTrue(activeDownloadFile.exists())

        allowFinishDownload.countDown()
        dlJob.join()
        assertFalse(activeDownloadFile.exists())
        assertEquals(0, dstBackup.activeProtectedStagingCount())
        dstDb.close()
    }

    @Test
    fun `restore preview awaiting confirmation survives cleanup even when timestamp exceeds two hours`() = runBlocking {
        val docBytes = "preview-doc-content".toByteArray(Charsets.UTF_8)
        val sha = fileManager.writeVerifiedBytes(docBytes)
        repo.saveAsset(AssetEntity(id = "prev-item", name = "Milk", category = "Food & Pantry"))
        db.documentDao().upsertDocument(
            DocumentEntity("prev-doc", "prev-item", "bill.jpg", "image/jpeg", sha, docBytes.size.toLong())
        )
        val archiveBytes = ByteArrayOutputStream().apply { backupManager.exportPortableToStream(this) }.toByteArray()

        val inspection = backupManager.inspectFullBackupStream(ByteArrayInputStream(archiveBytes))
        val previewDir = inspection.stagingDir
        assertNotNull(previewDir)
        assertTrue(backupManager.isStagingEntryProtected(previewDir!!))

        // Simulate user leaving confirmation dialog open for 4 hours
        val fourHoursAgo = System.currentTimeMillis() - (4L * 60L * 60L * 1000L)
        previewDir.walkBottomUp().forEach { it.setLastModified(fourHoursAgo) }

        // Neither explicit cleanup nor createTempWorkFile() may remove the held inspection preview
        assertEquals(0, backupManager.pruneStaleStagingEntries())
        backupManager.createTempWorkFile("test_trigger_", ".tmp")
        assertTrue(previewDir.exists())
        assertNotNull(inspection.resolveStagedDocFile(sha))

        // Restore still completes cleanly using the protected preview
        repo.deleteAsset("prev-item")
        val summary = backupManager.applyVerifiedFullBackup(inspection, replaceExisting = true, restoreSettings = false)
        assertEquals(1, summary.restoredAssetCount)
        assertEquals(1, summary.verifiedFileCount)
        assertArrayEquals(docBytes, fileManager.readStoredFileBytes(sha))
        assertFalse(previewDir.exists())
        assertFalse(backupManager.isStagingEntryProtected(previewDir))
    }

    @Test
    fun `released staging and orphaned stale entries can be cleaned once abandoned`() = runBlocking {
        val lease = backupManager.acquireTempWorkFile("export_zip_", ".zip")
        val managedFile = lease.file
        managedFile.writeText("temp-payload")
        assertTrue(backupManager.isStagingEntryProtected(managedFile))
        assertEquals(0, backupManager.pruneStaleStagingEntries(nowMillis = System.currentTimeMillis() + 20_000_000L))
        lease.close()
        assertFalse(managedFile.exists())
        assertFalse(backupManager.isStagingEntryProtected(managedFile))

        // Simulated leftover managed file from an earlier crashed process (no active lease)
        val stagingDir = File(cacheDir, "keepwise_backup_staging").apply { mkdirs() }
        val abandonedFile = File(stagingDir, "export_zip_${UUID.randomUUID()}.zip").apply {
            writeText("stale")
        }
        val abandonedDir = File(stagingDir, "restore_stage_${UUID.randomUUID()}").apply {
            mkdirs()
            File(this, "vault_manifest.json").writeText("{}")
        }

        val now = System.currentTimeMillis()
        // Fresh entries within 2 hours are preserved
        assertEquals(0, backupManager.pruneStaleStagingEntries(nowMillis = now))
        assertTrue(abandonedFile.exists())
        assertTrue(abandonedDir.exists())

        // Stale (> 2h) abandoned managed entries are cleaned cleanly
        val threeHoursAgo = now - (3L * 60L * 60L * 1000L)
        abandonedFile.setLastModified(threeHoursAgo)
        abandonedDir.walkBottomUp().forEach { it.setLastModified(threeHoursAgo) }
        val cleaned = backupManager.pruneStaleStagingEntries(nowMillis = now)
        assertEquals(2, cleaned)
        assertFalse(abandonedFile.exists())
        assertFalse(abandonedDir.exists())
    }

    @Test
    fun `failed and cancelled operations release staging protection cleanly`() = runBlocking {
        // 1. Corrupt archive fails inspection and releases staging dir
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                backupManager.inspectFullBackupStream(ByteArrayInputStream("BAD!".toByteArray()))
            }
        }
        assertEquals(0, backupManager.activeProtectedStagingCount())

        // 2. Legacy encrypted backup without passphrase throws PassphraseRequired and releases staging dir
        val encBytes = ByteArrayOutputStream().apply {
            backupManager.exportToStream(this, "StrongPass1!".toCharArray())
        }.toByteArray()
        assertThrows(PassphraseRequiredForBackupException::class.java) {
            runBlocking {
                backupManager.inspectFullBackupStream(ByteArrayInputStream(encBytes), null)
            }
        }
        assertEquals(0, backupManager.activeProtectedStagingCount())

        // 3. Cancelled Drive download releases drive_download_ lease and deletes partial file
        val started = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val url = startMockServer { ex ->
            when {
                ex.requestURI.path == "/drive/v3/about" ->
                    respondJson(ex, 200, """{"user":{"emailAddress":"cancel@example.com"}}""")
                ex.requestURI.path == "/drive/v3/files" && ex.requestURI.rawQuery.orEmpty().contains("backup_root") ->
                    respondJson(ex, 200, """{"files":[{"id":"folder-cancel","name":"Keepwise Backups","trashed":false}]}""")
                ex.requestURI.path == "/drive/v3/files" ->
                    respondJson(ex, 200, """{"files":[]}""")
                ex.requestURI.path == "/drive/v3/files/cancel-id" -> {
                    ex.responseHeaders.add("Content-Type", "application/octet-stream")
                    ex.sendResponseHeaders(200, 1024L)
                    ex.responseBody.use { out ->
                        out.write(ByteArray(16))
                        out.flush()
                        started.countDown()
                        releaseServer.await(5, TimeUnit.SECONDS)
                    }
                }
                else -> respondJson(ex, 404, "{}")
            }
        }
        val driveCrypto = CryptoKeyManager(isolatedContext, aeadProvider = { TestAesGcmAead() })
        val driveRepo = DriveBackupRepository(
            appContext = isolatedContext,
            localStore = DriveBackupLocalStore(isolatedContext),
            preferences = prefs,
            backupManager = backupManager,
            cryptoKeyManager = driveCrypto,
            tokenGateway = StaticFakeGateway(),
            restClient = DriveBackupRestClient(apiBaseUrl = "$url/drive/v3", uploadBaseUrl = "$url/upload/drive/v3"),
            scheduler = DriveBackupScheduler(isolatedContext),
            networkPolicyChecker = { DriveNetworkCheckResult.ALLOWED }
        )
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        assertTrue(driveRepo.startInteractiveConnect(controller.get()) is DriveConnectOutcome.Connected)

        val job = launch(Dispatchers.IO) {
            driveRepo.downloadAndInspectBackup(
                DriveRemoteBackupItem(
                    id = "cancel-id",
                    fileName = "cancel.hvbackup",
                    createdAtMillis = 1_800_000_000_000L,
                    sizeBytes = 1024L
                )
            )
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        releaseServer.countDown()

        assertEquals(0, backupManager.activeProtectedStagingCount())
        val stagingLeftovers = File(cacheDir, "keepwise_backup_staging").listFiles().orEmpty()
        assertEquals(0, stagingLeftovers.size)

        // 4. Cancelled SettingsViewModel restore inspection leaves zero protected staging entries
        val vm = SettingsViewModel(
            repository = repo,
            preferences = prefs,
            backupManager = backupManager,
            warrantyScheduler = WarrantyAlertScheduler(isolatedContext),
            cryptoKeyManager = driveCrypto,
            driveBackupRepository = driveRepo,
            appContext = isolatedContext
        )
        vm.clearPendingFullRestore()
        assertEquals(0, backupManager.activeProtectedStagingCount())
    }

    @Test
    fun `concurrent cleanup cannot remove entries being created or used`() = runBlocking {
        val futureClock = System.currentTimeMillis() + 24L * 60L * 60L * 1000L
        val workers = (1..8).map { workerIdx ->
            launch(Dispatchers.IO) {
                repeat(10) {
                    backupManager.acquireTempWorkDir("restore_stage_").use { dirLease ->
                        val marker = File(dirLease.file, "payload_$workerIdx.bin")
                        marker.writeText("active")
                        assertEquals(0, backupManager.pruneStaleStagingEntries(nowMillis = futureClock))
                        assertTrue(dirLease.file.exists())
                        assertTrue(marker.exists())
                    }
                }
            }
        }
        val cleaners = (1..4).map {
            launch(Dispatchers.IO) {
                repeat(25) {
                    backupManager.pruneStaleStagingEntries(nowMillis = futureClock)
                }
            }
        }
        (workers + cleaners).joinAll()
        assertEquals(0, backupManager.activeProtectedStagingCount())
        assertEquals(0, File(cacheDir, "keepwise_backup_staging").listFiles().orEmpty().size)
    }

    @Test
    fun `unrelated stale managed entries are cleaned while active preview survives`() = runBlocking {
        repo.saveAsset(AssetEntity(id = "a1", name = "Soap", category = "Personal Care"))
        val bytes = ByteArrayOutputStream().apply { backupManager.exportPortableToStream(this) }.toByteArray()
        val activeInspection = backupManager.inspectFullBackupStream(ByteArrayInputStream(bytes))

        val stagingDir = File(cacheDir, "keepwise_backup_staging")
        val stalePkg = File(stagingDir, "drive_pkg_${UUID.randomUUID()}.hvbackup").apply { writeText("old-pkg") }
        val staleDl = File(stagingDir, "drive_download_${UUID.randomUUID()}.hvbackup").apply { writeText("old-dl") }
        val staleRestore = File(stagingDir, "restore_stage_${UUID.randomUUID()}").apply {
            mkdirs()
            File(this, "doc").writeText("old-doc")
        }

        val now = System.currentTimeMillis()
        val old = now - (4L * 60L * 60L * 1000L)
        activeInspection.stagingDir?.walkBottomUp()?.forEach { it.setLastModified(old) }
        stalePkg.setLastModified(old)
        staleDl.setLastModified(old)
        staleRestore.walkBottomUp().forEach { it.setLastModified(old) }

        val deleted = backupManager.pruneStaleStagingEntries(nowMillis = now)
        assertEquals(3, deleted)
        assertFalse(stalePkg.exists())
        assertFalse(staleDl.exists())
        assertFalse(staleRestore.exists())
        assertTrue(activeInspection.stagingDir?.exists() == true)

        activeInspection.cleanupStaging()
    }

    @Test
    fun `invalid paths unexpected files non-UUID dirs and invalid age bounds are preserved`() {
        val stagingDir = File(cacheDir, "keepwise_backup_staging").apply { mkdirs() }
        val unexpectedFile = File(stagingDir, "important_manual_notes.txt").apply { writeText("keep me") }
        val unexpectedBackup = File(stagingDir, "custom_backup.hvbackup").apply { writeText("keep backup") }
        val nonUuidDir = File(stagingDir, "restore_stage_manual_folder").apply {
            mkdirs()
            File(this, "keep.txt").writeText("keep")
        }
        val invalidManagedDirWithFreshChild = File(stagingDir, "restore_stage_${UUID.randomUUID()}").apply {
            mkdirs()
        }
        val freshChild = File(invalidManagedDirWithFreshChild, "fresh.json").apply { writeText("{}") }

        val now = System.currentTimeMillis()
        val old = now - (5L * 60L * 60L * 1000L)
        unexpectedFile.setLastModified(old)
        unexpectedBackup.setLastModified(old)
        nonUuidDir.walkBottomUp().forEach { it.setLastModified(old) }
        invalidManagedDirWithFreshChild.setLastModified(old)
        freshChild.setLastModified(now - 60_000L)

        // Invalid path segments are rejected safely
        assertThrows(IllegalArgumentException::class.java) {
            backupManager.createTempWorkFile("../escape_", ".tmp")
        }
        assertThrows(IllegalArgumentException::class.java) {
            backupManager.acquireTempWorkFile("bad/prefix_", ".tmp")
        }

        // Negative maxAgeMillis preserves everything conservatively
        assertEquals(0, backupManager.pruneStaleStagingEntries(maxAgeMillis = -1L, nowMillis = now))

        // Unexpected files, non-UUID dirs, and dir with fresh child must all be preserved
        assertEquals(0, backupManager.pruneStaleStagingEntries(nowMillis = now))
        assertTrue(unexpectedFile.exists())
        assertTrue(unexpectedBackup.exists())
        assertTrue(nonUuidDir.exists())
        assertTrue(invalidManagedDirWithFreshChild.exists())
        assertTrue(freshChild.exists())
    }

    private fun startMockServer(handler: (HttpExchange) -> Unit): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex ->
            try {
                handler(ex)
            } catch (t: Throwable) {
                t.printStackTrace()
                runCatching { ex.sendResponseHeaders(500, -1) }
            }
        }
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}"
    }

    private fun respondJson(ex: HttpExchange, code: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, if (code == 204) -1L else bytes.size.toLong())
        if (code != 204) {
            ex.responseBody.use { it.write(bytes) }
        } else {
            ex.close()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class TestAesGcmAead : Aead {
        private val key = SecretKeySpec(ByteArray(32) { (it + 3).toByte() }, "AES")

        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray?): ByteArray {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            if (associatedData != null) cipher.updateAAD(associatedData)
            return iv + cipher.doFinal(plaintext)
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

    private class StaticFakeGateway : DriveTokenGateway {
        override suspend fun authorizeForeground(activity: Activity, hintedEmail: String?): DriveAuthOutcome =
            DriveAuthOutcome.TokenAcquired("tok-1", listOf("drive.file"))

        override fun extractResultFromIntent(context: Context, data: Intent?): DriveAuthOutcome =
            DriveAuthOutcome.Failed(detail = "cancelled")

        override suspend fun authorizeBackground(applicationContext: Context, hintedEmail: String?): DriveAuthOutcome =
            DriveAuthOutcome.TokenAcquired("tok-1", listOf("drive.file"))

        override suspend fun clearToken(context: Context, accessToken: String): Boolean = true

        override suspend fun revokeDriveScope(context: Context, hintedEmail: String?): Boolean = true
    }

    private class StagingTestContext(
        base: Context,
        private val customFilesDir: File,
        private val customCacheDir: File
    ) : ContextWrapper(base) {
        override fun getFilesDir(): File = customFilesDir
        override fun getCacheDir(): File = customCacheDir
    }
}
