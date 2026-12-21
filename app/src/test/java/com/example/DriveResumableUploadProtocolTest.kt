package com.example

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.backup.drive.DriveAuthOutcome
import com.example.data.backup.drive.DriveBackupErrorCode
import com.example.data.backup.drive.DriveBackupLocalStore
import com.example.data.backup.drive.DriveBackupRepository
import com.example.data.backup.drive.DriveBackupRestClient
import com.example.data.backup.drive.DriveBackupStepOutcome
import com.example.data.backup.drive.DriveConnectOutcome
import com.example.data.backup.drive.DriveNetworkCheckResult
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
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DriveResumableUploadProtocolTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private var server: HttpServer? = null
    private lateinit var sourceFile: File
    private lateinit var sourceBytes: ByteArray
    private lateinit var sourceSha256: String

    @Before
    fun setUp() {
        val total = 600_000 // > 512 KiB; forces multiple 256 KiB chunks + smaller final chunk (75,712 bytes)
        sourceBytes = ByteArray(total) { idx -> ((idx * 31 + 17) and 0xFF).toByte() }
        sourceFile = File(tempFolder.root, "resumable_test_payload.hvbackup").apply {
            writeBytes(sourceBytes)
        }
        sourceSha256 = sha256Hex(sourceBytes)
    }

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
    }

    @Test
    fun `1 and 7 - normal multi-chunk upload enforces 256 KiB blocks and smaller final chunk`() = runBlocking {
        val chunkSize = 256 * 1024
        val reassembled = ByteArrayOutputStream()
        val seenMethods = CopyOnWriteArrayList<String>()
        val seenContentRanges = CopyOnWriteArrayList<String>()
        val seenContentLengths = CopyOnWriteArrayList<Long>()
        var initHeadersOk = false

        lateinit var url: String
        url = startMockServer { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.rawQuery.orEmpty()
            val method = ex.requestMethod
            seenMethods.add("$method $path")
            when {
                method == "POST" && path == "/upload/drive/v3/files" && query.contains("uploadType=resumable") -> {
                    val xType = ex.requestHeaders.getFirst("X-Upload-Content-Type")
                    val xLen = ex.requestHeaders.getFirst("X-Upload-Content-Length")?.toLongOrNull()
                    initHeadersOk = (xType == DriveBackupRestClient.BACKUP_MIME_TYPE && xLen == sourceBytes.size.toLong())
                    ex.requestBody.readBytes()
                    ex.responseHeaders.add("Location", "$url/upload/session/s-normal")
                    respondJson(ex, 200, "")
                }
                method == "PUT" && path == "/upload/session/s-normal" -> {
                    val range = ex.requestHeaders.getFirst("Content-Range").orEmpty()
                    val cLen = ex.requestHeaders.getFirst("Content-Length")?.toLongOrNull() ?: -1L
                    seenContentRanges.add(range)
                    seenContentLengths.add(cLen)
                    val chunk = ex.requestBody.readBytes()
                    assertEquals(cLen, chunk.size.toLong())
                    val (start, end, total) = parseChunkRange(range)
                    assertEquals(reassembled.size().toLong(), start)
                    assertEquals(chunk.size.toLong(), end - start + 1L)
                    reassembled.write(chunk)
                    if (end + 1L < total) {
                        assertEquals("Non-final chunk must be multiple of 256 KiB", 0, chunk.size % (256 * 1024))
                        ex.responseHeaders.add("Range", "bytes=0-$end")
                        ex.sendResponseHeaders(308, -1L)
                        ex.close()
                    } else {
                        respondJson(
                            ex,
                            200,
                            """{"id":"file-normal-1","name":"test.hvbackup","size":"$total","createdTime":"2026-12-14T00:00:00Z","trashed":false,"sha256Checksum":"$sourceSha256","appProperties":{"keepwiseSha256":"$sourceSha256"}}"""
                        )
                    }
                }
                else -> respondJson(ex, 404, "{}")
            }
        }

        val client = DriveBackupRestClient(
            apiBaseUrl = "$url/drive/v3",
            uploadBaseUrl = "$url/upload/drive/v3",
            resumableThresholdBytes = 256 * 1024L,
            resumableChunkSizeBytes = 300_000 // intentionally unaligned -> client must align down to 256 KiB
        )
        val result = client.uploadBackupArchive(
            accessToken = "tok-1",
            folderId = "folder-1",
            fileId = "file-normal-1",
            fileName = "test.hvbackup",
            archiveFile = sourceFile,
            sha256Hex = sourceSha256
        )
        assertTrue("Expected Success, got $result", result is DriveRestResult.Success)
        assertTrue(initHeadersOk)
        assertEquals(
            listOf(
                "bytes 0-262143/600000",
                "bytes 262144-524287/600000",
                "bytes 524288-599999/600000"
            ),
            seenContentRanges
        )
        assertEquals(listOf(chunkSize.toLong(), chunkSize.toLong(), 75_712L), seenContentLengths)
        assertArrayEquals(sourceBytes, reassembled.toByteArray())
    }

    @Test
    fun `2 - 308 with partial Range acknowledgement re-sends unacknowledged tail from server Range`() = runBlocking {
        val committed = ByteArray(sourceBytes.size)
        var committedLength = 0L
        val partialAckTriggered = AtomicBoolean(false)
        val seenRanges = CopyOnWriteArrayList<String>()

        lateinit var url: String
        url = startMockServer { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            when {
                method == "POST" && path == "/upload/drive/v3/files" -> {
                    ex.requestBody.readBytes()
                    ex.responseHeaders.add("Location", "$url/upload/session/s-partial")
                    respondJson(ex, 200, "")
                }
                method == "PUT" && path == "/upload/session/s-partial" -> {
                    val range = ex.requestHeaders.getFirst("Content-Range").orEmpty()
                    seenRanges.add(range)
                    val (start, end, total) = parseChunkRange(range)
                    val body = ex.requestBody.readBytes()
                    if (!partialAckTriggered.getAndSet(true)) {
                        // Client attempted 512 KiB (0..524287); server only commits first 256 KiB (0..262143)
                        assertEquals(0L, start)
                        assertEquals(524_287L, end)
                        System.arraycopy(body, 0, committed, 0, 262_144)
                        committedLength = 262_144L
                        ex.responseHeaders.add("Range", "bytes=0-262143")
                        ex.sendResponseHeaders(308, -1L)
                        ex.close()
                    } else {
                        assertEquals("Next chunk MUST start at server-acknowledged byte 262144", 262_144L, start)
                        System.arraycopy(body, 0, committed, start.toInt(), body.size)
                        committedLength = end + 1L
                        assertEquals(total, committedLength)
                        respondJson(
                            ex,
                            200,
                            """{"id":"file-partial-1","name":"test.hvbackup","size":"$total","createdTime":"2026-12-14T00:00:00Z","sha256Checksum":"$sourceSha256","appProperties":{"keepwiseSha256":"$sourceSha256"}}"""
                        )
                    }
                }
                else -> respondJson(ex, 404, "{}")
            }
        }

        val client = DriveBackupRestClient(
            apiBaseUrl = "$url/drive/v3",
            uploadBaseUrl = "$url/upload/drive/v3",
            resumableThresholdBytes = 256 * 1024L,
            resumableChunkSizeBytes = 512 * 1024
        )
        val result = client.uploadBackupArchive("tok-2", "f1", "file-partial-1", "test.hvbackup", sourceFile, sourceSha256)
        assertTrue("Expected Success after partial Range recovery, got $result", result is DriveRestResult.Success)
        assertEquals(listOf("bytes 0-524287/600000", "bytes 262144-599999/600000"), seenRanges)
        assertArrayEquals(sourceBytes, committed)
    }

    @Test
    fun `3 - 308 without Range header keeps offset at zero and never skips unacknowledged chunk`() = runBlocking {
        val committed = ByteArrayOutputStream()
        val seenRanges = CopyOnWriteArrayList<String>()
        val omitRangeOnce = AtomicBoolean(true)

        lateinit var url: String
        url = startMockServer { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            when {
                method == "POST" && path == "/upload/drive/v3/files" -> {
                    ex.requestBody.readBytes()
                    ex.responseHeaders.add("Location", "$url/upload/session/s-norng")
                    respondJson(ex, 200, "")
                }
                method == "PUT" && path == "/upload/session/s-norng" -> {
                    val range = ex.requestHeaders.getFirst("Content-Range").orEmpty()
                    seenRanges.add(range)
                    val (start, end, total) = parseChunkRange(range)
                    val body = ex.requestBody.readBytes()
                    if (omitRangeOnce.getAndSet(false)) {
                        // Simulate 308 WITHOUT Range header (0 bytes committed)
                        ex.sendResponseHeaders(308, -1L)
                        ex.close()
                    } else {
                        assertEquals("Must write at contiguous offset ${committed.size()}", committed.size().toLong(), start)
                        committed.write(body)
                        if (end + 1L < total) {
                            ex.responseHeaders.add("Range", "bytes=0-$end")
                            ex.sendResponseHeaders(308, -1L)
                            ex.close()
                        } else {
                            respondJson(
                                ex,
                                200,
                                """{"id":"file-norng-1","name":"test.hvbackup","size":"$total","createdTime":"2026-12-14T00:00:00Z","sha256Checksum":"$sourceSha256","appProperties":{"keepwiseSha256":"$sourceSha256"}}"""
                            )
                        }
                    }
                }
                else -> respondJson(ex, 404, "{}")
            }
        }

        val client = DriveBackupRestClient(
            apiBaseUrl = "$url/drive/v3",
            uploadBaseUrl = "$url/upload/drive/v3",
            resumableThresholdBytes = 256 * 1024L,
            resumableChunkSizeBytes = 256 * 1024
        )
        val result = client.uploadBackupArchive("tok-3", "f1", "file-norng-1", "test.hvbackup", sourceFile, sourceSha256)
        assertTrue("Expected Success, got $result", result is DriveRestResult.Success)
        // First two PUTs both start at byte 0 because 308 without Range acknowledged 0 bytes
        assertEquals("bytes 0-262143/600000", seenRanges[0])
        assertEquals("bytes 0-262143/600000", seenRanges[1])
        assertArrayEquals(sourceBytes, committed.toByteArray())
    }

    @Test
    fun `4 - connection interruption triggers Content-Range status query and resumes from acknowledged offset`() = runBlocking {
        val committed = ByteArray(sourceBytes.size)
        var committedEnd = -1L
        val statusQueries = CopyOnWriteArrayList<String>()
        val dropSecondChunkOnce = AtomicBoolean(true)

        lateinit var url: String
        url = startMockServer { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            when {
                method == "POST" && path == "/upload/drive/v3/files" -> {
                    ex.requestBody.readBytes()
                    ex.responseHeaders.add("Location", "$url/upload/session/s-drop")
                    respondJson(ex, 200, "")
                }
                method == "PUT" && path == "/upload/session/s-drop" -> {
                    val range = ex.requestHeaders.getFirst("Content-Range").orEmpty()
                    val contentLength = ex.requestHeaders.getFirst("Content-Length")?.toLongOrNull() ?: -1L
                    if (range.startsWith("bytes */")) {
                        assertEquals(0L, contentLength)
                        statusQueries.add(range)
                        ex.requestBody.readBytes()
                        ex.responseHeaders.add("Range", "bytes=0-$committedEnd")
                        ex.sendResponseHeaders(308, -1L)
                        ex.close()
                    } else {
                        val (start, end, total) = parseChunkRange(range)
                        if (start == 262_144L && dropSecondChunkOnce.getAndSet(false)) {
                            // Read only 64 KiB of the second chunk, commit it, and abruptly drop the connection!
                            val partial = readExact(ex.requestBody, 65_536)
                            System.arraycopy(partial, 0, committed, 262_144, partial.size)
                            committedEnd = 262_144L + 65_536L - 1L // 327679
                            ex.close()
                        } else {
                            val body = ex.requestBody.readBytes()
                            assertEquals(committedEnd + 1L, start)
                            System.arraycopy(body, 0, committed, start.toInt(), body.size)
                            committedEnd = end
                            if (end + 1L < total) {
                                ex.responseHeaders.add("Range", "bytes=0-$committedEnd")
                                ex.sendResponseHeaders(308, -1L)
                                ex.close()
                            } else {
                                respondJson(
                                    ex,
                                    200,
                                    """{"id":"file-drop-1","name":"test.hvbackup","size":"$total","createdTime":"2026-12-14T00:00:00Z","sha256Checksum":"$sourceSha256","appProperties":{"keepwiseSha256":"$sourceSha256"}}"""
                                )
                            }
                        }
                    }
                }
                else -> respondJson(ex, 404, "{}")
            }
        }

        val client = DriveBackupRestClient(
            apiBaseUrl = "$url/drive/v3",
            uploadBaseUrl = "$url/upload/drive/v3",
            resumableThresholdBytes = 256 * 1024L,
            resumableChunkSizeBytes = 256 * 1024
        )
        val result = client.uploadBackupArchive("tok-4", "f1", "file-drop-1", "test.hvbackup", sourceFile, sourceSha256)
        assertTrue("Expected Success after dropped-connection status recovery, got $result", result is DriveRestResult.Success)
        assertEquals(listOf("bytes */600000"), statusQueries)
        assertArrayEquals(sourceBytes, committed)
    }

    @Test
    fun `5 - 5xx triggers resumable status query and recovers cleanly`() = runBlocking {
        val committed = ByteArray(sourceBytes.size)
        var committedEnd = -1L
        val fail503Once = AtomicBoolean(true)
        val statusQueryCount = AtomicInteger(0)

        lateinit var url: String
        url = startMockServer { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            when {
                method == "POST" && path == "/upload/drive/v3/files" -> {
                    ex.requestBody.readBytes()
                    ex.responseHeaders.add("Location", "$url/upload/session/s-503")
                    respondJson(ex, 200, "")
                }
                method == "PUT" && path == "/upload/session/s-503" -> {
                    val range = ex.requestHeaders.getFirst("Content-Range").orEmpty()
                    if (range == "bytes */600000") {
                        assertEquals(0L, ex.requestHeaders.getFirst("Content-Length")?.toLongOrNull() ?: -1L)
                        statusQueryCount.incrementAndGet()
                        ex.requestBody.readBytes()
                        ex.responseHeaders.add("Range", "bytes=0-$committedEnd")
                        ex.sendResponseHeaders(308, -1L)
                        ex.close()
                    } else {
                        val (start, end, total) = parseChunkRange(range)
                        val body = ex.requestBody.readBytes()
                        if (start == 262_144L && fail503Once.getAndSet(false)) {
                            // Fail mid-transfer with 503 after committing 0 additional bytes
                            respondJson(ex, 503, """{"error":{"code":503,"message":"Backend error"}}""")
                        } else {
                            assertEquals(committedEnd + 1L, start)
                            System.arraycopy(body, 0, committed, start.toInt(), body.size)
                            committedEnd = end
                            if (end + 1L < total) {
                                ex.responseHeaders.add("Range", "bytes=0-$committedEnd")
                                ex.sendResponseHeaders(308, -1L)
                                ex.close()
                            } else {
                                respondJson(
                                    ex,
                                    200,
                                    """{"id":"file-503-1","name":"test.hvbackup","size":"$total","createdTime":"2026-12-14T00:00:00Z","sha256Checksum":"$sourceSha256","appProperties":{"keepwiseSha256":"$sourceSha256"}}"""
                                )
                            }
                        }
                    }
                }
                else -> respondJson(ex, 404, "{}")
            }
        }

        val client = DriveBackupRestClient(
            apiBaseUrl = "$url/drive/v3",
            uploadBaseUrl = "$url/upload/drive/v3",
            resumableThresholdBytes = 256 * 1024L,
            resumableChunkSizeBytes = 256 * 1024
        )
        val result = client.uploadBackupArchive("tok-5", "f1", "file-503-1", "test.hvbackup", sourceFile, sourceSha256)
        assertTrue("Expected Success after 503 status recovery, got $result", result is DriveRestResult.Success)
        assertEquals(1, statusQueryCount.get())
        assertArrayEquals(sourceBytes, committed)
    }

    @Test
    fun `6 - expired resumable session returning 404 restarts upload safely with new session URI`() = runBlocking {
        val initCount = AtomicInteger(0)
        val session2Buffer = ByteArrayOutputStream()
        val expireChunk2InSession1 = AtomicBoolean(true)

        lateinit var url: String
        url = startMockServer { ex ->
            val path = ex.requestURI.path
            val method = ex.requestMethod
            when {
                method == "POST" && path == "/upload/drive/v3/files" -> {
                    val idx = initCount.incrementAndGet()
                    ex.requestBody.readBytes()
                    ex.responseHeaders.add("Location", "$url/upload/session/s-exp-$idx")
                    respondJson(ex, 200, "")
                }
                method == "PUT" && path == "/upload/session/s-exp-1" -> {
                    val range = ex.requestHeaders.getFirst("Content-Range").orEmpty()
                    val (start, end, _) = parseChunkRange(range)
                    ex.requestBody.readBytes()
                    if (start == 0L) {
                        ex.responseHeaders.add("Range", "bytes=0-$end")
                        ex.sendResponseHeaders(308, -1L)
                        ex.close()
                    } else if (expireChunk2InSession1.getAndSet(false)) {
                        respondJson(ex, 404, """{"error":{"code":404,"message":"Upload session expired"}}""")
                    } else {
                        respondJson(ex, 404, "{}")
                    }
                }
                method == "PUT" && path == "/upload/session/s-exp-2" -> {
                    val range = ex.requestHeaders.getFirst("Content-Range").orEmpty()
                    val (start, end, total) = parseChunkRange(range)
                    val body = ex.requestBody.readBytes()
                    assertEquals(session2Buffer.size().toLong(), start)
                    session2Buffer.write(body)
                    if (end + 1L < total) {
                        ex.responseHeaders.add("Range", "bytes=0-$end")
                        ex.sendResponseHeaders(308, -1L)
                        ex.close()
                    } else {
                        respondJson(
                            ex,
                            200,
                            """{"id":"file-exp-1","name":"test.hvbackup","size":"$total","createdTime":"2026-12-14T00:00:00Z","sha256Checksum":"$sourceSha256","appProperties":{"keepwiseSha256":"$sourceSha256"}}"""
                        )
                    }
                }
                else -> respondJson(ex, 404, "{}")
            }
        }

        val client = DriveBackupRestClient(
            apiBaseUrl = "$url/drive/v3",
            uploadBaseUrl = "$url/upload/drive/v3",
            resumableThresholdBytes = 256 * 1024L,
            resumableChunkSizeBytes = 256 * 1024
        )
        val result = client.uploadBackupArchive("tok-6", "f1", "file-exp-1", "test.hvbackup", sourceFile, sourceSha256)
        assertTrue("Expected Success after 404 session restart, got $result", result is DriveRestResult.Success)
        assertEquals(2, initCount.get())
        assertArrayEquals(sourceBytes, session2Buffer.toByteArray())
    }

    @Test
    fun `8 - failed verification after resumable upload prevents retention pruning`() = runBlocking {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val filesDir = tempFolder.newFolder("ret_files")
        val cacheDir = tempFolder.newFolder("ret_cache")
        val ctx = object : ContextWrapper(baseContext) {
            override fun getFilesDir(): File = filesDir
            override fun getCacheDir(): File = cacheDir
        }
        val db = Room.inMemoryDatabaseBuilder(ctx, KeepwiseDatabase::class.java).allowMainThreadQueries().build()
        val docManager = DocumentStorageManager(ctx)
        val prefs = KeepwisePreferences(ctx)
        val repo = AssetRepositoryImpl({ db }, docManager, ExpiryAlertScheduler(ctx), WarrantyAlertScheduler(ctx))
        val backupManager = KeepwiseBackupManager(ctx, repo, docManager, prefs, BackupReminderScheduler(ctx))
        val crypto = CryptoKeyManager(ctx, aeadProvider = { AesGcmTestAead() })
        val localStore = DriveBackupLocalStore(ctx)
        prefs.clear()
        crypto.clearSealedPassphrase()
        localStore.resetOnDisconnect(revocationSucceeded = true)

        // Seed 600 KB incompressible attachment so upload uses resumable protocol
        val randFile = File(tempFolder.root, "large_ret_doc.bin")
        val expectedDocSha = writePseudoRandomFile(randFile, 600_000L)
        docManager.writeVerifiedFile(randFile, expectedDocSha)
        randFile.delete()
        repo.saveAsset(AssetEntity(id = "r-1", name = "Camera", category = "Electronics & Appliances"))
        db.documentDao().upsertDocument(
            DocumentEntity("rd-1", "r-1", "manual.bin", "application/octet-stream", expectedDocSha, 600_000L)
        )

        val deleteCount = AtomicInteger(0)
        val olderJson = (1..6).joinToString(",") { idx ->
            """{"id":"old-$idx","name":"keepwise_backup_0$idx.hvbackup","size":"200","createdTime":"2026-11-0${idx}T12:00:00Z","trashed":false,"sha256Checksum":"${idx.toString().repeat(64)}","appProperties":{"keepwiseRole":"backup_archive","keepwiseSha256":"${idx.toString().repeat(64)}"}}"""
        }

        lateinit var url: String
        url = startMockServer { ex ->
            val path = ex.requestURI.path
            val query = ex.requestURI.rawQuery.orEmpty()
            val method = ex.requestMethod
            when {
                method == "GET" && path == "/drive/v3/about" ->
                    respondJson(ex, 200, """{"user":{"emailAddress":"prune@example.com"}}""")
                method == "GET" && path == "/drive/v3/files/folder-r" ->
                    respondJson(ex, 200, """{"id":"folder-r","name":"Keepwise Backups","trashed":false}""")
                method == "GET" && path == "/drive/v3/files" && query.contains("backup_root") ->
                    respondJson(ex, 200, """{"files":[{"id":"folder-r","name":"Keepwise Backups","trashed":false}]}""")
                method == "GET" && path == "/drive/v3/files" ->
                    respondJson(ex, 200, """{"files":[$olderJson]}""")
                method == "GET" && path == "/drive/v3/files/generateIds" ->
                    respondJson(ex, 200, """{"ids":["resumable-bad-verify"]}""")
                method == "GET" && path == "/drive/v3/files/resumable-bad-verify" ->
                    respondJson(ex, 404, "{}")
                method == "POST" && path == "/upload/drive/v3/files" && query.contains("uploadType=resumable") -> {
                    ex.requestBody.readBytes()
                    ex.responseHeaders.add("Location", "$url/upload/session/s-bad-verify")
                    respondJson(ex, 200, "")
                }
                method == "PUT" && path == "/upload/session/s-bad-verify" -> {
                    val range = ex.requestHeaders.getFirst("Content-Range").orEmpty()
                    val (_, end, total) = parseChunkRange(range)
                    ex.requestBody.readBytes()
                    if (end + 1L < total) {
                        ex.responseHeaders.add("Range", "bytes=0-$end")
                        ex.sendResponseHeaders(308, -1L)
                        ex.close()
                    } else {
                        // Return deliberately wrong sha256Checksum to fail post-upload verification
                        val wrongSha = "f".repeat(64)
                        respondJson(
                            ex,
                            200,
                            """{"id":"resumable-bad-verify","name":"keepwise_backup.hvbackup","size":"$total","createdTime":"2026-12-14T00:00:00Z","trashed":false,"sha256Checksum":"$wrongSha","appProperties":{"keepwiseRole":"backup_archive","keepwiseSha256":"$wrongSha"}}"""
                        )
                    }
                }
                method == "DELETE" -> {
                    deleteCount.incrementAndGet()
                    respondJson(ex, 204, "")
                }
                else -> respondJson(ex, 404, "{}")
            }
        }

        val gateway = FakeDriveTokenGateway().apply {
            foregroundOutcome = DriveAuthOutcome.TokenAcquired("tok-r-fg", listOf("drive.file"))
            backgroundOutcomes.add(DriveAuthOutcome.TokenAcquired("tok-r-bg", listOf("drive.file")))
        }
        val driveRepo = DriveBackupRepository(
            appContext = ctx,
            localStore = localStore,
            preferences = prefs,
            backupManager = backupManager,
            cryptoKeyManager = crypto,
            tokenGateway = gateway,
            restClient = DriveBackupRestClient(
                apiBaseUrl = "$url/drive/v3",
                uploadBaseUrl = "$url/upload/drive/v3",
                resumableThresholdBytes = 256 * 1024L,
                resumableChunkSizeBytes = 256 * 1024
            ),
            scheduler = DriveBackupScheduler(ctx),
            networkPolicyChecker = { DriveNetworkCheckResult.ALLOWED }
        )

        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        assertTrue(driveRepo.startInteractiveConnect(controller.get()) is DriveConnectOutcome.Connected)

        val outcome = driveRepo.performManualDriveBackup("op-resumable-bad-verify")
        assertTrue("Expected Failed verification, got $outcome", outcome is DriveBackupStepOutcome.Failed)
        assertEquals(DriveBackupErrorCode.INVALID_BACKUP, (outcome as DriveBackupStepOutcome.Failed).errorCode)
        assertEquals("Retention pruning MUST NOT run on unverified upload", 0, deleteCount.get())

        db.close()
        docManager.clearAllStoredFiles()
        prefs.clear()
        DriveBackupScheduler(ctx).cancelAutoBackup()
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun parseChunkRange(header: String): Triple<Long, Long, Long> {
        val m = Regex("""bytes (\d+)-(\d+)/(\d+)""").find(header)
            ?: throw AssertionError("Unexpected Content-Range header: $header")
        return Triple(m.groupValues[1].toLong(), m.groupValues[2].toLong(), m.groupValues[3].toLong())
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var off = 0
        while (off < count) {
            val r = input.read(out, off, count - off)
            if (r == -1) break
            off += r
        }
        return if (off == count) out else out.copyOf(off)
    }

    private fun writePseudoRandomFile(target: File, totalBytes: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        var state = 0x123456789ABCDEF0L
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

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(Locale.US, it) }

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

    private class AesGcmTestAead : Aead {
        private val key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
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

    private class FakeDriveTokenGateway : DriveTokenGateway {
        var foregroundOutcome: DriveAuthOutcome = DriveAuthOutcome.Failed(detail = "unset")
        val backgroundOutcomes = ArrayDeque<DriveAuthOutcome>()
        override suspend fun authorizeForeground(activity: Activity, hintedEmail: String?): DriveAuthOutcome = foregroundOutcome
        override fun extractResultFromIntent(context: Context, data: Intent?): DriveAuthOutcome = foregroundOutcome
        override suspend fun authorizeBackground(applicationContext: Context, hintedEmail: String?): DriveAuthOutcome =
            if (backgroundOutcomes.isNotEmpty()) backgroundOutcomes.removeFirst() else DriveAuthOutcome.TokenAcquired("bg-tok", listOf("drive.file"))
        override suspend fun clearToken(context: Context, accessToken: String): Boolean = true
        override suspend fun revokeDriveScope(context: Context, hintedEmail: String?): Boolean = true
    }
}
