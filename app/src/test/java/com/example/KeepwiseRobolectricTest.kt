package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.KeepwiseBackupManager
import com.example.data.db.AssetEntity
import com.example.data.db.DocumentEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.repository.AssetRepositoryImpl
import com.example.data.storage.IntegrityCheckResult
import com.example.data.storage.DocumentStorageManager
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeepwiseRobolectricTest {

    private lateinit var context: Context
    private lateinit var database: KeepwiseDatabase
    private lateinit var fileManager: DocumentStorageManager
    private lateinit var repository: AssetRepositoryImpl
    private lateinit var backupManager: KeepwiseBackupManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = KeepwiseDatabase.buildInMemoryForTesting(context)
        fileManager = DocumentStorageManager(context)
        repository = AssetRepositoryImpl(
            databaseProvider = { database },
            fileManager = fileManager
        )
        backupManager = KeepwiseBackupManager(context, repository, fileManager)
    }

    @After
    fun tearDown() = runTest {
        fileManager.clearAllStoredFiles()
        database.close()
    }

    @Test
    fun `path confinement rejects traversal and malformed hashes`() {
        assertThrows(IllegalArgumentException::class.java) {
            fileManager.resolveSafeStoredFile("../secret.db")
        }
        assertThrows(IllegalArgumentException::class.java) {
            fileManager.resolveSafeStoredFile("not-a-valid-sha256")
        }
    }

    @Test
    fun `stored file integrity detects verified file and detects corruption`() = runTest {
        val sampleReceipt = "Receipt #1024 - LG Air Conditioner 1.5 Ton".toByteArray()
        val sha256 = fileManager.writeVerifiedBytes(sampleReceipt)

        val verified = fileManager.verifyIntegrity(sha256, sampleReceipt.size.toLong())
        assertTrue(verified is IntegrityCheckResult.Verified)

        // Corrupt the file on disk while keeping same length
        val storedFile = fileManager.resolveSafeStoredFile(sha256)
        val mutated = sampleReceipt.copyOf()
        mutated[0] = 'X'.code.toByte()
        storedFile.writeBytes(mutated)

        val mismatch = fileManager.verifyIntegrity(sha256, sampleReceipt.size.toLong())
        assertTrue(mismatch is IntegrityCheckResult.HashMismatch)
    }

    @Test
    fun `reference counted file cleanup keeps shared sha256 until last reference deleted`() = runTest {
        val assetAId = repository.saveAsset(
            AssetEntity(id = "asset-a", name = "Sony OLED TV", category = "Electronics")
        )
        val assetBId = repository.saveAsset(
            AssetEntity(id = "asset-b", name = "Sony Soundbar", category = "Audio & Media")
        )

        val sharedReceipt = "Combined Invoice #9981".toByteArray()
        val sha256 = fileManager.writeVerifiedBytes(sharedReceipt)

        val docA = DocumentEntity(
            id = UUID.randomUUID().toString(),
            assetId = assetAId,
            displayName = "invoice.pdf",
            mimeType = "application/pdf",
            sha256 = sha256,
            sizeBytes = sharedReceipt.size.toLong()
        )
        val docB = DocumentEntity(
            id = UUID.randomUUID().toString(),
            assetId = assetBId,
            displayName = "invoice.pdf",
            mimeType = "application/pdf",
            sha256 = sha256,
            sizeBytes = sharedReceipt.size.toLong()
        )
        database.documentDao().upsertDocuments(listOf(docA, docB))

        // Delete Asset A — file must remain on disk because Asset B still references it
        repository.deleteAsset(assetAId)
        assertTrue(fileManager.resolveSafeStoredFile(sha256).exists())

        // Delete Asset B — ref count drops to 0, file must be deleted from disk
        repository.deleteAsset(assetBId)
        assertFalse(fileManager.resolveSafeStoredFile(sha256).exists())
    }

    @Test
    fun `full hvbackup export wipe and restore preserves assets and verified documents`() = runTest {
        val assetId = repository.saveAsset(
            AssetEntity(
                id = "asset-backup-1",
                name = "Bosch Washing Machine",
                brand = "Bosch",
                modelNumber = "WAJ2426MIN",
                serialNumber = "BSCH-99421",
                category = "Appliances",
                purchasePrice = 68500.0,
                currencyCode = "BDT"
            )
        )
        val warrantyBytes = "Bosch Official 5-Year Motor Warranty".toByteArray()
        val sha256 = fileManager.writeVerifiedBytes(warrantyBytes)
        database.documentDao().upsertDocument(
            DocumentEntity(
                id = "doc-backup-1",
                assetId = assetId,
                displayName = "bosch_warranty.txt",
                mimeType = "text/plain",
                sha256 = sha256,
                sizeBytes = warrantyBytes.size.toLong(),
                docType = "WARRANTY_CARD"
            )
        )

        val outStream = ByteArrayOutputStream()
        val exportSummary = backupManager.exportToStream(
            outputStream = outStream,
            passphrase = "PortableBackupKey!2026".toCharArray()
        )
        assertEquals(1, exportSummary.assetCount)
        assertEquals(1, exportSummary.documentCount)

        // Wipe database and stored files completely to simulate fresh device restore
        repository.deleteAsset(assetId)
        assertFalse(fileManager.resolveSafeStoredFile(sha256).exists())
        assertEquals(0, repository.getAllAssetsSnapshot().size)

        // Restore from encrypted .hvbackup bytes
        val importSummary = backupManager.importFromStream(
            inputStream = ByteArrayInputStream(outStream.toByteArray()),
            passphrase = "PortableBackupKey!2026".toCharArray(),
            replaceExisting = true
        )
        assertEquals(1, importSummary.restoredAssetCount)
        assertEquals(1, importSummary.verifiedFileCount)

        val restored = repository.getAsset(assetId)
        assertNotNull(restored)
        assertEquals("Bosch Washing Machine", restored!!.asset.name)
        assertEquals("BDT", restored.asset.currencyCode)
        assertEquals(1, restored.documents.size)
        assertTrue(
            fileManager.verifyIntegrity(sha256, warrantyBytes.size.toLong()) is IntegrityCheckResult.Verified
        )
    }
}
