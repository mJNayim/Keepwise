package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.backup.KeepwiseBackupManifest
import com.example.data.backup.drive.DriveBackupRestClient
import com.example.data.db.AssetEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.DocumentStorageManager
import com.example.ui.detail.resolveSafeExternalMimeType
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupSecurityHardeningTest {

    private lateinit var context: Context
    private lateinit var db: KeepwiseDatabase
    private lateinit var storage: DocumentStorageManager
    private lateinit var repo: AssetRepositoryImpl
    private lateinit var backupManager: KeepwiseBackupManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, KeepwiseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        storage = DocumentStorageManager(context)
        repo = AssetRepositoryImpl(databaseProvider = { db }, fileManager = storage)
        backupManager = KeepwiseBackupManager(context, repo, storage)
    }

    @After
    fun tearDown() {
        runBlocking {
            db.close()
            storage.clearAllStoredFiles()
        }
    }

    @Test
    fun `external MIME allowlist blocks executable and HTML types while keeping safe document types`() {
        assertEquals("application/pdf", resolveSafeExternalMimeType("application/pdf"))
        assertEquals("application/pdf", resolveSafeExternalMimeType("Application/PDF; charset=utf-8"))
        assertEquals("image/jpeg", resolveSafeExternalMimeType("image/jpeg"))
        assertEquals("image/png", resolveSafeExternalMimeType("image/png"))
        assertEquals("text/plain", resolveSafeExternalMimeType("text/plain"))

        assertEquals("application/octet-stream", resolveSafeExternalMimeType("application/vnd.android.package-archive"))
        assertEquals("application/octet-stream", resolveSafeExternalMimeType("text/html"))
        assertEquals("application/octet-stream", resolveSafeExternalMimeType("image/svg+xml"))
        assertEquals("application/octet-stream", resolveSafeExternalMimeType("application/x-sh"))
        assertEquals("application/octet-stream", resolveSafeExternalMimeType("application/javascript"))
    }

    @Test
    fun `Drive OkHttp client disables HTTP and SSL redirects to protect bearer tokens`() {
        val client = DriveBackupRestClient.defaultHttpClient()
        assertFalse("HTTP redirects must be disabled", client.followRedirects)
        assertFalse("SSL redirects must be disabled", client.followSslRedirects)
    }

    @Test
    fun `backup archive rejects directory entries`() = runBlocking {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry("docs/"))
            zip.closeEntry()
        }
        val envelope = KeepwiseBackupManager.encodePortableEnvelope(baos.toByteArray())
        val error = runCatching {
            backupManager.inspectFullBackupStream(envelope.inputStream(), passphrase = null)
        }.exceptionOrNull()
        assertTrue("Expected SecurityException for directory entry, got $error", error is SecurityException)
    }

    @Test
    fun `backup archive rejects entry-count floods exceeding safe limit`() = runBlocking {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            repeat(KeepwiseBackupManager.MAX_ARCHIVE_ENTRIES + 1) { i ->
                val payload = i.toString().toByteArray(Charsets.UTF_8)
                val shaHex = digest.digest(payload).joinToString("") { "%02x".format(it) }
                zip.putNextEntry(ZipEntry("docs/$shaHex"))
                zip.write(payload)
                zip.closeEntry()
            }
        }
        val envelope = KeepwiseBackupManager.encodePortableEnvelope(baos.toByteArray())
        val error = runCatching {
            backupManager.inspectFullBackupStream(envelope.inputStream(), passphrase = null)
        }.exceptionOrNull()
        assertTrue("Expected SecurityException for entry flood, got $error", error is SecurityException)
        assertTrue("Unexpected error message: ${error?.message}", error?.message?.contains("entry count") == true)
    }

    @Test
    fun `backup archive rejects path traversal entries`() = runBlocking {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry("docs/../../evil.txt"))
            zip.write("bad".toByteArray())
            zip.closeEntry()
        }
        val envelope = KeepwiseBackupManager.encodePortableEnvelope(baos.toByteArray())
        val error = runCatching {
            backupManager.inspectFullBackupStream(envelope.inputStream(), passphrase = null)
        }.exceptionOrNull()
        assertTrue("Expected SecurityException for traversal entry, got $error", error is SecurityException)
    }

    @Test
    fun `HVZIP001 portable backup round-trip continues to work after security hardening`() = runBlocking {
        repo.saveAsset(AssetEntity(id = "sec-1", name = "Water Filter"))
        val out = ByteArrayOutputStream()
        val export = backupManager.exportPortableToStream(out)
        assertEquals(1, export.assetCount)

        val inspected = backupManager.inspectFullBackupStream(out.toByteArray().inputStream(), passphrase = null)
        try {
            assertEquals(1, inspected.manifest.assets.size)
            assertEquals("Water Filter", inspected.manifest.assets.single().name)
        } finally {
            inspected.cleanupStaging()
        }
    }
}
