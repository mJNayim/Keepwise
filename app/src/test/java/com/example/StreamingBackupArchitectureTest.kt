package com.example

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.BackupArchiveKind
import com.example.data.backup.InventoryBackupCodec
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.backup.KeepwiseBackupManifest
import com.example.data.backup.PassphraseRequiredForBackupException
import com.example.data.backup.PortableSettingsSnapshot
import com.example.data.backup.drive.DriveAuthOutcome
import com.example.data.backup.drive.DriveBackupErrorCode
import com.example.data.backup.drive.DriveBackupLocalStore
import com.example.data.backup.drive.DriveBackupRepository
import com.example.data.backup.drive.DriveBackupRestClient
import com.example.data.backup.drive.DriveBackupStepOutcome
import com.example.data.backup.drive.DriveConnectOutcome
import com.example.data.backup.drive.DriveNetworkCheckResult
import com.example.data.backup.drive.DriveRemoteBackupItem
import com.example.data.backup.drive.DriveRestResult
import com.example.data.backup.drive.DriveTokenGateway
import com.example.data.crypto.CryptoKeyManager
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.KeepwisePreferences
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.worker.backup.BackupReminderScheduler
import com.example.worker.backup.DriveBackupScheduler
import com.example.worker.expiry.ExpiryAlertScheduler
import com.example.worker.warranty.WarrantyAlertScheduler
import com.google.crypto.tink.Aead
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StreamingBackupArchitectureTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var baseContext: Context
    private lateinit var srcFilesDir: File
    private lateinit var srcCacheDir: File
    private lateinit var srcContext: Context
    private lateinit var srcDb: KeepwiseDatabase
    private lateinit var srcFiles: DocumentStorageManager
    private lateinit var srcRepo: AssetRepositoryImpl
    private lateinit var srcPrefs: KeepwisePreferences
    private lateinit var srcBackupManager: KeepwiseBackupManager
    private lateinit var cryptoKeyManager: CryptoKeyManager
    private lateinit var localStore: DriveBackupLocalStore

    private lateinit var dstFilesDir: File
    private lateinit var dstCacheDir: File
    private lateinit var dstContext: Context
    private lateinit var dstDb: KeepwiseDatabase
    private lateinit var dstFiles: DocumentStorageManager
    private lateinit var dstRepo: AssetRepositoryImpl
    private lateinit var dstPrefs: KeepwisePreferences
    private lateinit var dstBackupManager: KeepwiseBackupManager

    private var server: HttpServer? = null

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()

        srcFilesDir = tempFolder.newFolder("src_files")
        srcCacheDir = tempFolder.newFolder("src_cache")
        srcContext = IsolatedDirsContext(baseContext, srcFilesDir, srcCacheDir)
        srcDb = Room.inMemoryDatabaseBuilder(srcContext, KeepwiseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        srcFiles = DocumentStorageManager(srcContext)
        srcPrefs = KeepwisePreferences(srcContext)
        srcRepo = AssetRepositoryImpl(
            databaseProvider = { srcDb },
            fileManager = srcFiles,
            expiryScheduler = ExpiryAlertScheduler(srcContext),
            warrantyScheduler = WarrantyAlertScheduler(srcContext)
        )
        srcBackupManager = KeepwiseBackupManager(
            context = srcContext,
            repository = srcRepo,
            fileManager = srcFiles,
            preferences = srcPrefs,
            backupReminderScheduler = BackupReminderScheduler(srcContext)
        )
        cryptoKeyManager = CryptoKeyManager(srcContext, aeadProvider = { AesGcmTestAead() })
        localStore = DriveBackupLocalStore(srcContext)

        dstFilesDir = tempFolder.newFolder("dst_files")
        dstCacheDir = tempFolder.newFolder("dst_cache")
        dstContext = IsolatedDirsContext(baseContext, dstFilesDir, dstCacheDir)
        dstDb = Room.inMemoryDatabaseBuilder(dstContext, KeepwiseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dstFiles = DocumentStorageManager(dstContext)
        dstPrefs = KeepwisePreferences(dstContext)
        dstRepo = AssetRepositoryImpl(
            databaseProvider = { dstDb },
            fileManager = dstFiles,
            expiryScheduler = ExpiryAlertScheduler(dstContext),
            warrantyScheduler = WarrantyAlertScheduler(dstContext)
        )
        dstBackupManager = KeepwiseBackupManager(
            context = dstContext,
            repository = dstRepo,
            fileManager = dstFiles,
            preferences = dstPrefs,
            backupReminderScheduler = BackupReminderScheduler(dstContext)
        )

        runBlocking {
            srcPrefs.clear()
            dstPrefs.clear()
            cryptoKeyManager.clearSealedPassphrase()
            localStore.resetOnDisconnect(revocationSucceeded = true)
            DriveBackupScheduler(srcContext).cancelAutoBackup()
        }
    }

    @After
    fun tearDown() = runBlocking {
        server?.stop(0)
        server = null
        srcDb.close()
        dstDb.close()
        srcFiles.clearAllStoredFiles()
        dstFiles.clearAllStoredFiles()
        srcPrefs.clear()
        dstPrefs.clear()
        cryptoKeyManager.clearSealedPassphrase()
        DriveBackupScheduler(srcContext).cancelAutoBackup()
    }

    @Test
    fun `streaming full backup creation, restoration, HVZIP001 compatibility, and cleanup succeed`() = runBlocking {
        val docPayload = "Synthetic portable receipt content".toByteArray(Charsets.UTF_8)
        val docSha = srcFiles.writeVerifiedBytes(docPayload)
        srcRepo.saveAsset(AssetEntity(id = "item-1", name = "Water Filter", category = "Home & Furniture"))
        srcDb.documentDao().upsertDocument(
            DocumentEntity("doc-1", "item-1", "filter_receipt.txt", "text/plain", docSha, docPayload.size.toLong())
        )
        srcPrefs.setTheme("DARK")
        srcPrefs.setDefaultCurrency("GBP")

        val exportFile = File(tempFolder.root, "stream_portable.hvbackup")
        val exportSummary = srcBackupManager.exportPortableToUri(Uri.fromFile(exportFile))
        assertEquals(1, exportSummary.assetCount)
        assertEquals(1, exportSummary.documentCount)
        assertEquals(exportFile.length(), exportSummary.archiveSizeBytes)
        assertStagingEmpty(srcCacheDir, srcFilesDir)

        // Interoperability with legacy encode/decode helpers
        val legacyDecodedZip = KeepwiseBackupManager.decodePortableEnvelope(exportFile.readBytes())
        assertTrue(legacyDecodedZip.isNotEmpty())

        val inspected = dstBackupManager.inspectFullBackupUri(Uri.fromFile(exportFile))
        val stagedFile = inspected.resolveStagedDocFile(docSha)
        assertNotNull(stagedFile)
        assertTrue(stagedFile!!.isFile)

        val importSummary = dstBackupManager.applyVerifiedFullBackup(
            inspected = inspected,
            replaceExisting = true,
            restoreSettings = true
        )
        assertEquals(1, importSummary.restoredAssetCount)
        assertEquals(1, importSummary.verifiedFileCount)
        assertArrayEquals(docPayload, dstFiles.readStoredFileBytes(docSha))
        assertEquals("DARK", dstPrefs.getSnapshot().theme)
        assertEquals("GBP", dstPrefs.getSnapshot().defaultCurrency)
        assertStagingEmpty(dstCacheDir, dstFilesDir)
    }

    @Test
    fun `large multi-megabyte attachments stream via chunked resumable Drive upload and streaming download`() = runBlocking {
        // Seed 3 x 2 MiB incompressible synthetic attachments (6 MiB total) streamed directly without whole-file ByteArray
        val specs = listOf("large_1.bin" to 1, "large_2.bin" to 2, "large_3.bin" to 3)
        srcRepo.saveAsset(AssetEntity(id = "large-asset", name = "Home Server", category = "Electronics & Appliances"))
        val expectedHashes = mutableMapOf<String, String>()
        val chunkSize = 256 * 1024 // 256 KiB (triggers multiple PUT chunks over 5 MiB threshold)
        val totalAttachmentBytes = 2 * 1024 * 1024L

        for ((name, seed) in specs) {
            val generatedFile = File(tempFolder.root, name)
            val expectedSha = writeDeterministicPseudoRandomFile(generatedFile, totalAttachmentBytes, seed)
            val storedSha = srcFiles.writeVerifiedFile(generatedFile, expectedSha256 = expectedSha)
            assertEquals(expectedSha, storedSha)
            expectedHashes[name] = storedSha
            srcDb.documentDao().upsertDocument(
                DocumentEntity(
                    id = "doc-$name",
                    assetId = "large-asset",
                    displayName = name,
                    mimeType = "application/octet-stream",
                    sha256 = storedSha,
                    sizeBytes = totalAttachmentBytes
                )
            )
            generatedFile.delete()
        }

        val remoteDir = tempFolder.newFolder("mock_drive_storage")
        val uploadedBlob = File(remoteDir, "resumable_target.hvbackup")
        val contentRangeHeaders = CopyOnWriteArrayList<String>()
        val chunkPutCount = AtomicInteger(0)
        val initResumableCount = AtomicInteger(0)
        var latestMetaJson = ""
        lateinit var baseUrl: String

        baseUrl = startMockServer { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.rawQuery.orEmpty()
            val method = ex.requestMethod
            when {
                method == "GET" && path == "/drive/v3/about" ->
                    respondJson(ex, 200, """{"user":{"emailAddress":"large@example.com"}}""")
                method == "GET" && path == "/drive/v3/files/folder-large" ->
                    respondJson(ex, 200, """{"id":"folder-large","name":"Keepwise Backups","trashed":false}""")
                method == "GET" && path == "/drive/v3/files" && query.contains("backup_root") ->
                    respondJson(ex, 200, """{"files":[{"id":"folder-large","name":"Keepwise Backups","trashed":false}]}""")
                method == "GET" && path == "/drive/v3/files" ->
                    respondJson(ex, 200, """{"files":[$latestMetaJson]}""")
                method == "GET" && path == "/drive/v3/files/generateIds" ->
                    respondJson(ex, 200, """{"ids":["large-drive-1"]}""")
                method == "POST" && path == "/upload/drive/v3/files" && query.contains("uploadType=resumable") -> {
                    initResumableCount.incrementAndGet()
                    drainAndDiscard(ex.requestBody)
                    uploadedBlob.writeBytes(ByteArray(0))
                    ex.responseHeaders.add("Location", "$baseUrl/upload/session/sess-large-1")
                    respondJson(ex, 200, "")
                }
                method == "PUT" && path == "/upload/session/sess-large-1" -> {
                    val range = ex.requestHeaders.getFirst("Content-Range").orEmpty()
                    contentRangeHeaders.add(range)
                    chunkPutCount.incrementAndGet()
                    val match = Regex("""bytes (\d+)-(\d+)/(\d+)""").find(range)!!
                    val start = match.groupValues[1].toLong()
                    val end = match.groupValues[2].toLong()
                    val total = match.groupValues[3].toLong()
                    assertTrue("Single chunk must stay bounded", (end - start + 1L) <= chunkSize)
                    appendChunkToFile(ex.requestBody, uploadedBlob, start, end - start + 1L)
                    if (end + 1L < total) {
                        ex.responseHeaders.add("Range", "bytes=0-$end")
                        ex.sendResponseHeaders(308, -1L)
                        ex.close()
                    } else {
                        val sha = fileSha256Hex(uploadedBlob)
                        latestMetaJson = """{"id":"large-drive-1","name":"keepwise_backup.hvbackup","size":"$total","createdTime":"2026-12-14T00:00:00Z","trashed":false,"sha256Checksum":"$sha","appProperties":{"keepwiseRole":"backup_archive","keepwiseFullBackup":"true","keepwiseFormat":"hvzip_v1","keepwiseSha256":"$sha"}}"""
                        respondJson(ex, 200, latestMetaJson)
                    }
                }
                method == "GET" && path == "/drive/v3/files/large-drive-1" && query.contains("alt=media") -> {
                    ex.responseHeaders.add("Content-Type", "application/octet-stream")
                    ex.sendResponseHeaders(200, uploadedBlob.length())
                    FileInputStream(uploadedBlob).use { input ->
                        ex.responseBody.use { out -> input.copyTo(out, 8192) }
                    }
                }
                else -> respondJson(ex, 404, """{"error":{"code":404,"message":"Unexpected $method $path?$query"}}""")
            }
        }

        val gateway = FakeDriveTokenGateway().apply {
            foregroundOutcome = DriveAuthOutcome.TokenAcquired("tok-fg", listOf("drive.file"))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("tok-bg-1", listOf("drive.file")))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("tok-bg-2", listOf("drive.file")))
        }
        val driveRepo = DriveBackupRepository(
            appContext = srcContext,
            localStore = localStore,
            preferences = srcPrefs,
            backupManager = srcBackupManager,
            cryptoKeyManager = cryptoKeyManager,
            tokenGateway = gateway,
            restClient = DriveBackupRestClient(
                apiBaseUrl = "$baseUrl/drive/v3",
                uploadBaseUrl = "$baseUrl/upload/drive/v3",
                resumableThresholdBytes = 1024 * 1024L,
                resumableChunkSizeBytes = chunkSize
            ),
            scheduler = DriveBackupScheduler(srcContext),
            networkPolicyChecker = { DriveNetworkCheckResult.ALLOWED }
        )

        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        assertTrue(driveRepo.startInteractiveConnect(controller.get()) is DriveConnectOutcome.Connected)

        val backupOutcome = driveRepo.performManualDriveBackup("large-upload-op")
        assertTrue("Expected Success, got $backupOutcome", backupOutcome is DriveBackupStepOutcome.Success)
        assertEquals(1, initResumableCount.get())
        assertTrue("Expected multi-chunk resumable PUTs (>2), got ${chunkPutCount.get()}", chunkPutCount.get() > 2)
        assertTrue(contentRangeHeaders.first().startsWith("bytes 0-"))
        assertStagingEmpty(srcCacheDir, srcFilesDir)

        // Now download via streaming Drive client and restore cleanly on destination device
        val dstDriveRepo = DriveBackupRepository(
            appContext = dstContext,
            localStore = DriveBackupLocalStore(dstContext),
            preferences = dstPrefs,
            backupManager = dstBackupManager,
            cryptoKeyManager = CryptoKeyManager(dstContext, aeadProvider = { AesGcmTestAead() }),
            tokenGateway = FakeDriveTokenGateway().apply {
                backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("tok-dl", listOf("drive.file")))
            },
            restClient = DriveBackupRestClient(
                apiBaseUrl = "$baseUrl/drive/v3",
                uploadBaseUrl = "$baseUrl/upload/drive/v3"
            ),
            scheduler = DriveBackupScheduler(dstContext),
            networkPolicyChecker = { DriveNetworkCheckResult.ALLOWED }
        )
        dstDriveRepo.getSnapshot() // ensure store initialized
        DriveBackupLocalStore(dstContext).recordConnected(
            email = "large@example.com",
            folderId = "folder-large",
            availableBackups = emptyList()
        )
        val item = DriveRemoteBackupItem(
            id = "large-drive-1",
            fileName = "keepwise_backup.hvbackup",
            createdAtMillis = 1_797_000_000_000L,
            sizeBytes = uploadedBlob.length(),
            sha256Checksum = fileSha256Hex(uploadedBlob),
            isFullBackup = true,
            isEncryptedLegacy = false
        )
        val inspectedRes = dstDriveRepo.downloadAndInspectBackup(item)
        assertTrue(inspectedRes.isSuccess)
        val importRes = dstDriveRepo.applyInspectedDriveRestore(inspectedRes.getOrThrow(), replaceExisting = true)
        assertTrue(importRes.isSuccess)
        assertEquals(3, importRes.getOrThrow().verifiedFileCount)

        for ((_, sha) in expectedHashes) {
            val restoredFile = dstFiles.resolveSafeStoredFile(sha)
            assertTrue(restoredFile.isFile)
            assertEquals(totalAttachmentBytes, restoredFile.length())
            assertEquals(sha, fileSha256Hex(restoredFile))
        }
        assertStagingEmpty(dstCacheDir, dstFilesDir)
    }

    @Test
    fun `legacy HVBAK001 passphrase encryption and KWINV001 inventory backups remain compatible`() = runBlocking {
        val docBytes = "Legacy encrypted contract bytes".toByteArray(Charsets.UTF_8)
        val docSha = srcFiles.writeVerifiedBytes(docBytes)
        srcRepo.saveAsset(AssetEntity(id = "leg-1", name = "Laptop", category = "Electronics & Appliances"))
        srcDb.documentDao().upsertDocument(
            DocumentEntity("leg-doc-1", "leg-1", "laptop.pdf", "application/pdf", docSha, docBytes.size.toLong())
        )

        val hvFile = File(tempFolder.root, "legacy_encrypted.hvbackup")
        val pass = "LegacyPass!123".toCharArray()
        val exportSummary = srcBackupManager.exportToUri(Uri.fromFile(hvFile), pass)
        assertTrue(exportSummary.archiveSizeBytes > 0L)
        assertEquals(BackupArchiveKind.FULL_ENCRYPTED, InventoryBackupCodec.peekBackupKind(FileInputStream(hvFile)))

        // Decrypt with missing passphrase -> PassphraseRequiredForBackupException
        assertThrows(PassphraseRequiredForBackupException::class.java) {
            runBlocking { dstBackupManager.inspectFullBackupUri(Uri.fromFile(hvFile), null) }
        }
        // Decrypt with wrong passphrase -> SecurityException
        assertThrows(SecurityException::class.java) {
            runBlocking { dstBackupManager.inspectFullBackupUri(Uri.fromFile(hvFile), "WrongPass!123".toCharArray()) }
        }

        // Valid restore
        val restored = dstBackupManager.importFromUri(Uri.fromFile(hvFile), pass, replaceExisting = true)
        assertEquals(1, restored.restoredAssetCount)
        assertEquals(1, restored.verifiedFileCount)
        assertArrayEquals(docBytes, dstFiles.readStoredFileBytes(docSha))
        assertStagingEmpty(srcCacheDir, srcFilesDir)
        assertStagingEmpty(dstCacheDir, dstFilesDir)

        // Legacy in-memory envelope created by previous encryptEnvelope still restores via streaming path
        val manifest = KeepwiseBackupManifest(
            formatVersion = 1,
            schemaVersion = KeepwiseBackupManager.CURRENT_SCHEMA_VERSION,
            exportedAtMillis = 1_796_000_000_000L,
            assets = listOf(AssetEntity(id = "old-1", name = "Fridge", category = "Appliances")),
            documents = emptyList(),
            portableSettings = PortableSettingsSnapshot(theme = "AMOLED")
        )
        val legacyBytes = KeepwiseBackupManager.encryptEnvelope(
            buildRawZipBytes(manifest, emptyMap()),
            "OldPass#456".toCharArray(),
            iterations = 20_000
        )
        val legacyRestored = dstBackupManager.importFromStream(
            ByteArrayInputStream(legacyBytes),
            "OldPass#456".toCharArray(),
            replaceExisting = true
        )
        assertEquals(1, legacyRestored.restoredAssetCount)
        assertEquals("AMOLED", dstPrefs.getSnapshot().theme)

        // KWINV001 compatibility preserved alongside HVZIP001/HVBAK001
        val kwinvBytes = InventoryBackupCodec.encode(listOf(AssetEntity(id = "inv-1", name = "Toaster", category = "Kitchen")), 1_796_000_000_000L)
        assertEquals(BackupArchiveKind.INVENTORY_ONLY, InventoryBackupCodec.peekBackupKind(ByteArrayInputStream(kwinvBytes)))
        val kwinvImport = dstBackupManager.importInventoryFromStream(ByteArrayInputStream(kwinvBytes), replaceExisting = true)
        assertEquals(1, kwinvImport.insertedCount)
        assertStagingEmpty(dstCacheDir, dstFilesDir)
    }

    @Test
    fun `corrupted, truncated, mismatched SHA-256, Zip Slip, and oversized entries fail safely without leaving temp files`() = runBlocking {
        val docBytes = "Valid inner doc".toByteArray(Charsets.UTF_8)
        val docSha = srcFiles.writeVerifiedBytes(docBytes)
        srcRepo.saveAsset(AssetEntity(id = "sec-1", name = "Safe Item", category = "Other"))
        srcDb.documentDao().upsertDocument(
            DocumentEntity("sec-doc-1", "sec-1", "safe.txt", "text/plain", docSha, docBytes.size.toLong())
        )

        val validPortable = File(tempFolder.root, "valid_portable.hvbackup")
        srcBackupManager.exportPortableToUri(Uri.fromFile(validPortable))
        val validBytes = validPortable.readBytes()

        // 1. Truncated HVZIP001
        assertThrowsAny {
            runBlocking { dstBackupManager.inspectFullBackupStream(ByteArrayInputStream(validBytes.copyOf(20))) }
        }
        assertThrowsAny {
            runBlocking { dstBackupManager.inspectFullBackupStream(ByteArrayInputStream(validBytes.copyOf(validBytes.size - 10))) }
        }

        // 2. Corrupted envelope checksum in HVZIP001
        val badEnvelopeSha = validBytes.copyOf()
        badEnvelopeSha[15] = (badEnvelopeSha[15].toInt() xor 0xFF).toByte()
        assertThrows(SecurityException::class.java) {
            runBlocking { dstBackupManager.inspectFullBackupStream(ByteArrayInputStream(badEnvelopeSha)) }
        }

        // 3. Corrupted inner document hash inside valid outer HVZIP001 checksum
        val sampleManifest = KeepwiseBackupManifest(
            formatVersion = 1,
            schemaVersion = KeepwiseBackupManager.CURRENT_SCHEMA_VERSION,
            exportedAtMillis = 1_796_000_000_000L,
            assets = listOf(AssetEntity(id = "bad-1", name = "Tampered", category = "Other")),
            documents = listOf(DocumentEntity("d1", "bad-1", "tampered.bin", "application/octet-stream", docSha, docBytes.size.toLong()))
        )
        val badDocZip = buildRawZipBytes(sampleManifest, mapOf(docSha to "DIFFERENT CONTENT!".toByteArray()))
        assertThrows(SecurityException::class.java) {
            runBlocking {
                dstBackupManager.inspectFullBackupStream(
                    ByteArrayInputStream(KeepwiseBackupManager.encodePortableEnvelope(badDocZip))
                )
            }
        }

        // 4. Truncated & tampered HVBAK001
        val hvOut = ByteArrayOutputStream()
        srcBackupManager.exportToStream(hvOut, "SecPass!999".toCharArray())
        val hvBytes = hvOut.toByteArray()
        assertThrowsAny {
            runBlocking { dstBackupManager.inspectFullBackupStream(ByteArrayInputStream(hvBytes.copyOf(45)), "SecPass!999".toCharArray()) }
        }
        val tamperedHv = hvBytes.copyOf()
        tamperedHv[tamperedHv.size - 5] = (tamperedHv[tamperedHv.size - 5].toInt() xor 0x01).toByte()
        assertThrows(SecurityException::class.java) {
            runBlocking { dstBackupManager.inspectFullBackupStream(ByteArrayInputStream(tamperedHv), "SecPass!999".toCharArray()) }
        }

        // 5. Zip Slip / traversal entry
        val slipZip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.putNextEntry(ZipEntry("../evil.txt"))
                zip.write("pwn".toByteArray())
                zip.closeEntry()
            }
        }.toByteArray()
        assertThrows(SecurityException::class.java) {
            runBlocking {
                dstBackupManager.inspectFullBackupStream(
                    ByteArrayInputStream(KeepwiseBackupManager.encodePortableEnvelope(slipZip))
                )
            }
        }

        // 6. Oversized single entry (>50 MiB uncompressed zeroes compressed cleanly in a small stream)
        val oversizedZipFile = File(tempFolder.root, "oversized_entry.zip")
        val zeroSha = MessageDigest.getInstance("SHA-256").let { md ->
            val zeros = ByteArray(64 * 1024)
            var left = 51L * 1024L * 1024L
            while (left > 0) {
                val n = minOf(zeros.size.toLong(), left).toInt()
                md.update(zeros, 0, n)
                left -= n
            }
            md.digest().joinToString("") { "%02x".format(Locale.US, it) }
        }
        FileOutputStream(oversizedZipFile).use { fos ->
            ZipOutputStream(fos).use { zip ->
                zip.putNextEntry(ZipEntry("docs/$zeroSha"))
                val zeros = ByteArray(64 * 1024)
                var left = 51L * 1024L * 1024L
                while (left > 0) {
                    val n = minOf(zeros.size.toLong(), left).toInt()
                    zip.write(zeros, 0, n)
                    left -= n
                }
                zip.closeEntry()
            }
        }
        val oversizedEnv = File(tempFolder.root, "oversized.hvbackup")
        writePortableEnvelopeFile(oversizedZipFile, oversizedEnv)
        assertThrows(SecurityException::class.java) {
            runBlocking {
                dstBackupManager.inspectFullBackupUri(Uri.fromFile(oversizedEnv))
            }
        }

        // 7. Oversized attachment rejected during export without creating backup
        val oversizeDocHash = "a".repeat(64)
        val oversizeDocFile = srcFiles.resolveSafeStoredFile(oversizeDocHash)
        // Sparse / repeating write >50 MiB only on test temp disk
        FileOutputStream(oversizeDocFile).use { fos ->
            val chunk = ByteArray(1024 * 1024)
            repeat(51) { fos.write(chunk) }
        }
        srcDb.documentDao().upsertDocument(
            DocumentEntity("too-big", "sec-1", "huge.bin", "application/octet-stream", oversizeDocHash, 51L * 1024L * 1024L)
        )
        assertThrows(SecurityException::class.java) {
            runBlocking { srcBackupManager.exportPortableToStream(ByteArrayOutputStream()) }
        }
        oversizeDocFile.delete()

        assertStagingEmpty(srcCacheDir, srcFilesDir)
        assertStagingEmpty(dstCacheDir, dstFilesDir)
    }

    @Test
    fun `write failures, low storage, and cancellation across export, extraction, upload, and download clean temp files`() = runBlocking {
        val randFile = File(tempFolder.root, "incompressible_cancel.bin")
        val docSize = 64L * 1024L
        val docSha = writeDeterministicPseudoRandomFile(randFile, docSize, seed = 99)
        srcFiles.writeVerifiedFile(randFile, expectedSha256 = docSha)
        randFile.delete()
        srcRepo.saveAsset(AssetEntity(id = "c-1", name = "Router", category = "Electronics & Appliances"))
        srcDb.documentDao().upsertDocument(
            DocumentEntity("c-doc-1", "c-1", "router.bin", "application/octet-stream", docSha, docSize)
        )

        // 1. Export IOException ("No space left on device") cleans temp files
        val failingOut = object : OutputStream() {
            var count = 0
            override fun write(b: Int) {
                if (++count > 1024) throw IOException("No space left on device")
            }
        }
        assertThrows(IOException::class.java) {
            runBlocking { srcBackupManager.exportPortableToStream(failingOut) }
        }
        assertStagingEmpty(srcCacheDir, srcFilesDir)

        // Create valid archive for read/extraction cancellation tests
        val archiveFile = File(tempFolder.root, "cancellable_src.hvbackup")
        srcBackupManager.exportPortableToUri(Uri.fromFile(archiveFile))

        // 2. Mid-extraction coroutine cancellation cleans stagingDir
        val readStarted = CountDownLatch(1)
        val slowStream = object : FilterInputStream(FileInputStream(archiveFile)) {
            var bytes = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, minOf(len, 1024))
                bytes += maxOf(0, n)
                if (bytes >= 8 * 1024) {
                    readStarted.countDown()
                    Thread.sleep(50)
                }
                return n
            }
        }
        val extractJob = launch(Dispatchers.IO) {
            dstBackupManager.inspectFullBackupStream(slowStream)
        }
        assertTrue(readStarted.await(5, TimeUnit.SECONDS))
        extractJob.cancelAndJoin()
        assertStagingEmpty(dstCacheDir, dstFilesDir)

        // 3. Cancellation mid-upload cancels HTTP call, cleans staged archive, does not prune
        val uploadEntered = CountDownLatch(1)
        val allowServerReturn = CountDownLatch(1)
        val downloadEntered = CountDownLatch(1)
        val allowDownloadContinue = CountDownLatch(1)
        val deleteCalls = AtomicInteger(0)

        lateinit var url: String
        url = startMockServer { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.rawQuery.orEmpty()
            val method = ex.requestMethod
            when {
                method == "GET" && path == "/drive/v3/about" ->
                    respondJson(ex, 200, """{"user":{"emailAddress":"cancel@example.com"}}""")
                method == "GET" && path == "/drive/v3/files/folder-c" ->
                    respondJson(ex, 200, """{"id":"folder-c","name":"Keepwise Backups","trashed":false}""")
                method == "GET" && path == "/drive/v3/files" && query.contains("backup_root") ->
                    respondJson(ex, 200, """{"files":[{"id":"folder-c","name":"Keepwise Backups","trashed":false}]}""")
                method == "GET" && path == "/drive/v3/files/generateIds" ->
                    respondJson(ex, 200, """{"ids":["cancel-id-1"]}""")
                method == "POST" && path == "/upload/drive/v3/files" -> {
                    uploadEntered.countDown()
                    allowServerReturn.await(5, TimeUnit.SECONDS)
                    respondJson(ex, 503, "{}")
                }
                method == "GET" && path == "/drive/v3/files/dl-cancel-1" -> {
                    val data = archiveFile.readBytes()
                    ex.responseHeaders.add("Content-Type", "application/octet-stream")
                    ex.sendResponseHeaders(200, data.size.toLong())
                    ex.responseBody.use { out ->
                        out.write(data, 0, minOf(2048, data.size))
                        out.flush()
                        downloadEntered.countDown()
                        allowDownloadContinue.await(5, TimeUnit.SECONDS)
                    }
                }
                method == "DELETE" -> {
                    deleteCalls.incrementAndGet()
                    respondJson(ex, 204, "")
                }
                else -> respondJson(ex, 404, "{}")
            }
        }

        val gateway = FakeDriveTokenGateway().apply {
            foregroundOutcome = DriveAuthOutcome.TokenAcquired("fg-c", listOf("drive.file"))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("bg-c1", listOf("drive.file")))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("bg-c2", listOf("drive.file")))
        }
        val driveRepo = DriveBackupRepository(
            appContext = srcContext,
            localStore = localStore,
            preferences = srcPrefs,
            backupManager = srcBackupManager,
            cryptoKeyManager = cryptoKeyManager,
            tokenGateway = gateway,
            restClient = DriveBackupRestClient(apiBaseUrl = "$url/drive/v3", uploadBaseUrl = "$url/upload/drive/v3"),
            scheduler = DriveBackupScheduler(srcContext),
            networkPolicyChecker = { DriveNetworkCheckResult.ALLOWED }
        )
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        assertTrue(driveRepo.startInteractiveConnect(controller.get()) is DriveConnectOutcome.Connected)

        val uploadJob = launch(Dispatchers.IO) {
            driveRepo.performManualDriveBackup("op-cancel-upload")
        }
        assertTrue(uploadEntered.await(5, TimeUnit.SECONDS))
        uploadJob.cancelAndJoin()
        allowServerReturn.countDown()
        assertEquals(0, deleteCalls.get())
        assertStagingEmpty(srcCacheDir, srcFilesDir)

        // 4. Cancellation mid-download deletes temp download file cleanly
        val dlDest = dstBackupManager.createTempWorkFile("dl_cancel_", ".hvbackup")
        val dlJob = launch(Dispatchers.IO) {
            DriveBackupRestClient(apiBaseUrl = "$url/drive/v3", uploadBaseUrl = "$url/upload/drive/v3")
                .downloadFileToFile("bg-c2", "dl-cancel-1", dlDest)
        }
        assertTrue(downloadEntered.await(5, TimeUnit.SECONDS))
        dlJob.cancelAndJoin()
        allowDownloadContinue.countDown()
        assertFalse("Cancelled download temp file must be deleted", dlDest.exists())
        assertStagingEmpty(dstCacheDir, dstFilesDir)
    }

    @Test
    fun `partial Drive failures and failed verification never prune older backups and restore failures preserve user data`() = runBlocking {
        val existingBytes = "Protected existing attachment payload".toByteArray(Charsets.UTF_8)
        val existingSha = srcFiles.writeVerifiedBytes(existingBytes)
        srcRepo.saveAsset(AssetEntity(id = "keep-1", name = "Existing Fridge", category = "Appliances"))
        srcDb.documentDao().upsertDocument(
            DocumentEntity("keep-doc-1", "keep-1", "fridge.pdf", "application/pdf", existingSha, existingBytes.size.toLong())
        )
        srcPrefs.setTheme("DARK")

        val olderJson = (1..6).joinToString(",") { idx ->
            """{"id":"old-$idx","name":"keepwise_backup_0$idx.hvbackup","size":"200","createdTime":"2026-11-0${idx}T12:00:00Z","trashed":false,"sha256Checksum":"${idx.toString().repeat(64)}","appProperties":{"keepwiseRole":"backup_archive","keepwiseSha256":"${idx.toString().repeat(64)}"}}"""
        }
        val deleteCalls = AtomicInteger(0)
        val returnMismatchedHash = AtomicBoolean(true)
        val returnTruncatedDownload = AtomicBoolean(true)
        val archivePayload = ByteArrayOutputStream().apply { srcBackupManager.exportPortableToStream(this) }.toByteArray()

        val url = startMockServer { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.rawQuery.orEmpty()
            val method = ex.requestMethod
            when {
                method == "GET" && path == "/drive/v3/about" ->
                    respondJson(ex, 200, """{"user":{"emailAddress":"verify@example.com"}}""")
                method == "GET" && path == "/drive/v3/files/folder-v" ->
                    respondJson(ex, 200, """{"id":"folder-v","name":"Keepwise Backups","trashed":false}""")
                method == "GET" && path == "/drive/v3/files" && query.contains("backup_root") ->
                    respondJson(ex, 200, """{"files":[{"id":"folder-v","name":"Keepwise Backups","trashed":false}]}""")
                method == "GET" && path == "/drive/v3/files" ->
                    respondJson(ex, 200, """{"files":[$olderJson]}""")
                method == "GET" && path == "/drive/v3/files/generateIds" ->
                    respondJson(ex, 200, """{"ids":["new-verify-1"]}""")
                method == "GET" && path == "/drive/v3/files/new-verify-1" && query.contains("alt=media") -> {
                    val body = if (returnTruncatedDownload.get()) archivePayload.copyOf(128) else archivePayload
                    ex.responseHeaders.add("Content-Type", "application/octet-stream")
                    // Advertise full length while returning truncated body to simulate partial network drop
                    ex.sendResponseHeaders(200, archivePayload.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                method == "GET" && path == "/drive/v3/files/new-verify-1" ->
                    respondJson(ex, 404, "{}")
                method == "POST" && path == "/upload/drive/v3/files" -> {
                    drainAndDiscard(ex.requestBody)
                    val sha = if (returnMismatchedHash.get()) "0".repeat(64) else ByteArray(0).size.toString()
                    respondJson(
                        ex,
                        200,
                        """{"id":"new-verify-1","name":"keepwise_backup.hvbackup","size":"${archivePayload.size}","createdTime":"2026-12-14T00:00:00Z","trashed":false,"sha256Checksum":"$sha","appProperties":{"keepwiseRole":"backup_archive","keepwiseSha256":"$sha"}}"""
                    )
                }
                method == "DELETE" -> {
                    deleteCalls.incrementAndGet()
                    respondJson(ex, 204, "")
                }
                else -> respondJson(ex, 404, "{}")
            }
        }

        val gateway = FakeDriveTokenGateway().apply {
            foregroundOutcome = DriveAuthOutcome.TokenAcquired("fg-v", listOf("drive.file"))
        }
        val restClient = DriveBackupRestClient(apiBaseUrl = "$url/drive/v3", uploadBaseUrl = "$url/upload/drive/v3")
        val driveRepo = DriveBackupRepository(
            appContext = srcContext,
            localStore = localStore,
            preferences = srcPrefs,
            backupManager = srcBackupManager,
            cryptoKeyManager = cryptoKeyManager,
            tokenGateway = gateway,
            restClient = restClient,
            scheduler = DriveBackupScheduler(srcContext),
            networkPolicyChecker = { DriveNetworkCheckResult.ALLOWED }
        )
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        assertTrue(driveRepo.startInteractiveConnect(controller.get()) is DriveConnectOutcome.Connected)

        // 1. Failed upload verification does NOT prune any of the 6 existing backups
        val uploadRes = driveRepo.performManualDriveBackup("op-bad-verify")
        assertTrue(uploadRes is DriveBackupStepOutcome.Failed)
        assertEquals(DriveBackupErrorCode.INVALID_BACKUP, (uploadRes as DriveBackupStepOutcome.Failed).errorCode)
        assertEquals(0, deleteCalls.get())
        assertStagingEmpty(srcCacheDir, srcFilesDir)

        // 2. Partial/truncated download fails cleanly and removes temp file
        val dlDest = dstBackupManager.createTempWorkFile("partial_dl_", ".hvbackup")
        val dlRes = restClient.downloadFileToFile("fg-v", "new-verify-1", dlDest)
        assertTrue("Expected NetworkFailure for truncated stream, got $dlRes", dlRes is DriveRestResult.NetworkFailure)
        assertFalse(dlDest.exists())
        assertStagingEmpty(dstCacheDir, dstFilesDir)

        // 3. Mid-restore failure on staged file preserves existing DB, settings, and attachment bytes
        val incomingBytes = "Incoming doomed payload".toByteArray()
        val incomingSha = DocumentStorageManager.computeSha256(incomingBytes)
        val incomingManifest = KeepwiseBackupManifest(
            formatVersion = 1,
            schemaVersion = KeepwiseBackupManager.CURRENT_SCHEMA_VERSION,
            exportedAtMillis = 1_797_000_000_000L,
            assets = listOf(AssetEntity(id = "doomed-1", name = "Doomed Item", category = "Other")),
            documents = listOf(DocumentEntity("doomed-doc", "doomed-1", "doomed.bin", "application/octet-stream", incomingSha, incomingBytes.size.toLong())),
            portableSettings = PortableSettingsSnapshot(theme = "LIGHT")
        )
        val doomedArchive = KeepwiseBackupManager.encodePortableEnvelope(
            buildRawZipBytes(incomingManifest, mapOf(incomingSha to incomingBytes))
        )
        val failingBackupManager = KeepwiseBackupManager(
            context = srcContext,
            repository = srcRepo,
            fileManager = srcFiles,
            preferences = srcPrefs,
            backupReminderScheduler = BackupReminderScheduler(srcContext),
            onAfterSettingsRestore = { throw IllegalStateException("Injected post-settings fault") }
        )
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                failingBackupManager.importFromStream(
                    ByteArrayInputStream(doomedArchive),
                    replaceExisting = true,
                    restoreSettings = true
                )
            }
        }
        assertEquals("Existing Fridge", srcRepo.getAllAssetsSnapshot().single().name)
        assertEquals("DARK", srcPrefs.getSnapshot().theme)
        assertArrayEquals(existingBytes, srcFiles.readStoredFileBytes(existingSha))
        assertFalse(srcFiles.resolveSafeStoredFile(incomingSha).exists())
        assertStagingEmpty(srcCacheDir, srcFilesDir)
    }

    // -------------------------------------------------------------------------
    // Helpers & Fakes
    // -------------------------------------------------------------------------

    private fun assertStagingEmpty(cacheDir: File, filesDir: File) {
        val staging = File(cacheDir, "keepwise_backup_staging")
        val remainingStaging = staging.listFiles().orEmpty()
        assertEquals(
            "Expected empty staging dir, found: ${remainingStaging.joinToString { it.name }}",
            0,
            remainingStaging.size
        )
        val docsDir = File(filesDir, DocumentStorageManager.STORAGE_DOCS_DIR)
        val remainingTmpDocs = docsDir.listFiles()?.filter { it.name.startsWith(".tmp_") }.orEmpty()
        assertEquals(
            "Expected no leftover .tmp_ doc files, found: ${remainingTmpDocs.joinToString { it.name }}",
            0,
            remainingTmpDocs.size
        )
    }

    private fun writeDeterministicPseudoRandomFile(target: File, totalBytes: Long, seed: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        var state = seed.toLong() * 6364136223846793005L + 1442695040888963407L
        var remaining = totalBytes
        FileOutputStream(target).use { out ->
            while (remaining > 0L) {
                val n = minOf(buf.size.toLong(), remaining).toInt()
                for (i in 0 until n) {
                    state = state * 6364136223846793005L + 1442695040888963407L
                    buf[i] = (state ushr 56).toByte()
                }
                digest.update(buf, 0, n)
                out.write(buf, 0, n)
                remaining -= n
            }
            out.flush()
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
    }

    private fun writePortableEnvelopeFile(zipFile: File, destFile: File) {
        val zipSha = MessageDigest.getInstance("SHA-256").let { md ->
            val buf = ByteArray(8192)
            FileInputStream(zipFile).use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read == -1) break
                    md.update(buf, 0, read)
                }
            }
            md.digest()
        }
        FileOutputStream(destFile).use { out ->
            out.write("HVZIP001".toByteArray(Charsets.US_ASCII))
            out.write(1)
            out.write(zipSha)
            FileInputStream(zipFile).use { it.copyTo(out, 8192) }
        }
    }

    private fun buildRawZipBytes(manifest: KeepwiseBackupManifest, docs: Map<String, ByteArray>): ByteArray {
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

    private fun fileSha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        FileInputStream(file).use { input ->
            while (true) {
                val r = input.read(buf)
                if (r == -1) break
                md.update(buf, 0, r)
            }
        }
        return md.digest().joinToString("") { "%02x".format(Locale.US, it) }
    }

    private fun appendChunkToFile(input: InputStream, file: File, expectedOffset: Long, expectedLen: Long) {
        assertEquals(expectedOffset, file.length())
        var written = 0L
        val buf = ByteArray(8192)
        FileOutputStream(file, true).use { out ->
            while (true) {
                val r = input.read(buf)
                if (r == -1) break
                out.write(buf, 0, r)
                written += r
            }
            out.flush()
        }
        assertEquals(expectedLen, written)
    }

    private fun drainAndDiscard(input: InputStream) {
        val buf = ByteArray(8192)
        while (input.read(buf) != -1) {
            // discard
        }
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
        exchange.sendResponseHeaders(code, if (code == 204 || (code == 200 && bytes.isEmpty())) -1L else bytes.size.toLong())
        if (code != 204 && bytes.isNotEmpty()) {
            exchange.responseBody.use { it.write(bytes) }
        } else {
            exchange.close()
        }
    }

    private fun <T : Throwable> assertThrows(expectedClass: Class<T>, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            if (expectedClass.isInstance(t)) return
            throw AssertionError("Expected ${expectedClass.simpleName}, got ${t::class.java.simpleName}: ${t.message}", t)
        }
        throw AssertionError("Expected ${expectedClass.simpleName} to be thrown")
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

    private class IsolatedDirsContext(
        base: Context,
        private val customFilesDir: File,
        private val customCacheDir: File
    ) : ContextWrapper(base) {
        override fun getFilesDir(): File = customFilesDir
        override fun getCacheDir(): File = customCacheDir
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
