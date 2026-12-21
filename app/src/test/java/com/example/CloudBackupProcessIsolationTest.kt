package com.example

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.data.backup.CloudBackupLocalStateStore
import com.example.data.backup.CloudBackupSnapshotCodec
import com.example.data.backup.CloudBackupSnapshotManager
import com.example.data.backup.KeepwiseKeyValueBackupAgent
import com.example.data.backup.KeyValueBackupRequester
import com.example.data.backup.KvBackupOutput
import com.example.data.backup.KvRestoreInput
import com.example.data.backup.PortableSettingsSnapshot
import com.example.data.crypto.CryptoKeyManager
import com.example.data.db.AssetEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.prefs.KeepwisePreferences
import com.example.worker.expiry.ExpiryAlertScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Dedicated JVM-isolated test class (`forkEvery = 1`) verifying that a fresh backup-agent startup
 * does NOT initialize WorkManager, Room, SQLCipher, Android Keystore, or Tink.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CloudBackupProcessIsolationTest {

    private lateinit var context: Context
    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
        File(context.filesDir, CloudBackupSnapshotManager.BACKUP_DIR_NAME).deleteRecursively()
        File(context.filesDir, CloudBackupSnapshotManager.STAGING_DIR_NAME).deleteRecursively()
        CloudBackupLocalStateStore(context).clearForTesting()
    }

    @Test
    fun `backup-only startup does not initialize WorkManager Room SQLCipher Keystore or Tink`() {
        val app = context.applicationContext as KeepwiseApplication
        assertFalse(
            "KeepwiseApplication.onCreate() must NOT initialize background scheduling or WorkManager",
            app.backgroundSchedulingInitialized
        )
        assertFalse("WorkManager must not be initialized after Application.onCreate()", WorkManager.isInitialized())

        val prefs = KeepwisePreferences(context)
        val manager = CloudBackupSnapshotManager(
            context = context,
            preferences = prefs,
            backupRequester = KeyValueBackupRequester { Result.success(Unit) }
        )
        val asset = AssetEntity(
            id = "iso-1",
            name = "Isolated Vacuum",
            category = "Appliances",
            createdAtMillis = 1_700_000_000_000L,
            updatedAtMillis = 1_700_000_100_000L
        )
        val bytes = CloudBackupSnapshotCodec.encode(
            assets = listOf(asset),
            portableSettings = PortableSettingsSnapshot(),
            generation = 1L,
            intentionallyEmpty = false,
            lineageId = "lin-iso"
        )
        manager.snapshotDir
        manager.snapshotFile.writeBytes(bytes)
        CloudBackupLocalStateStore(context).seedLocalCursorForTesting(0L, 1L)

        val agent = KeepwiseKeyValueBackupAgent().apply { attachContextForTesting(context) }
        val pfdOld = newTempPfd()
        val pfdNew = newTempPfd()
        val out = object : KvBackupOutput {
            val written = linkedMapOf<String, ByteArray>()
            override val transportFlags: Int = android.app.backup.BackupAgent.FLAG_CLIENT_SIDE_ENCRYPTION_ENABLED
            override fun writeEntityHeader(key: String, dataSize: Int): Int {
                written[key] = ByteArray(0)
                return 0
            }

            override fun writeEntityData(data: ByteArray, size: Int): Int {
                val key = written.keys.last()
                written[key] = data.copyOf(size)
                return size
            }
        }
        agent.performBackup(pfdOld, out, pfdNew)
        pfdOld.close()
        pfdNew.close()
        assertEquals(1, out.written.size)

        val pfdRestoreNew = newTempPfd()
        val restoreInput = object : KvRestoreInput {
            var index = -1
            override fun readNextHeader(): Boolean {
                index += 1
                return index == 0
            }

            override val key: String? get() = if (index == 0) KeepwiseKeyValueBackupAgent.ENTITY_KEY else null
            override val dataSize: Int get() = if (index == 0) bytes.size else -1
            override fun readEntityData(data: ByteArray, offset: Int, size: Int): Int {
                System.arraycopy(bytes, 0, data, offset, bytes.size)
                return bytes.size
            }

            override fun skipEntityData() {}
        }
        agent.performRestore(restoreInput, 16L, pfdRestoreNew)
        pfdRestoreNew.close()

        assertFalse("BackupAgent must never trigger WorkManager initialization", WorkManager.isInitialized())
        assertFalse("Database file must not be created by BackupAgent", context.getDatabasePath(KeepwiseDatabase.DATABASE_NAME).exists())
        assertFalse("CryptoKeyManager must stay unsealed during BackupAgent run", app.container.cryptoKeyManager.isHardwareKeystoreSealed())
        val sharedPrefsDir = File(context.filesDir.parentFile, "shared_prefs")
        assertFalse(File(sharedPrefsDir, "${CryptoKeyManager.CRYPTO_PREFS_NAME}.xml").exists())
        assertFalse(File(sharedPrefsDir, "${CryptoKeyManager.TINK_PREFS_NAME}.xml").exists())

        // Interactive foreground initialization DOES initialize WorkManager and periodic reconciliation
        app.ensureBackgroundSchedulingInitialized()
        assertTrue(app.backgroundSchedulingInitialized)
        assertTrue(WorkManager.isInitialized())
        val periodic = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(ExpiryAlertScheduler.UNIQUE_PERIODIC_RECONCILIATION)
            .get()
        assertEquals(1, periodic.size)
        assertTrue(periodic.first().state == WorkInfo.State.ENQUEUED || periodic.first().state == WorkInfo.State.RUNNING)
    }

    private fun newTempPfd(): ParcelFileDescriptor {
        val file = File(context.cacheDir, "kv_iso_${System.nanoTime()}.bin")
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(0))
        tempFiles.add(file)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
    }
}
