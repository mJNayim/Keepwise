package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.CloudBackupRecoveryMetadataEntity
import com.example.data.db.KeepwiseDatabase
import com.example.data.storage.DocumentStorageManager
import com.example.data.storage.IntegrityCheckResult
import kotlinx.coroutines.test.runTest
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CloudBackupStage1MigrationTest {

    private lateinit var context: Context
    private lateinit var fileManager: DocumentStorageManager
    private val testDbNames = listOf(
        "test_stage1_v2_v3.db",
        "test_stage1_v2_v3_enc.db",
        KeepwiseDatabase.DATABASE_NAME
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        fileManager = DocumentStorageManager(context)
        testDbNames.forEach { context.deleteDatabase(it) }
    }

    @After
    fun tearDown() {
        testDbNames.forEach { context.deleteDatabase(it) }
    }

    @Test
    fun migration_2_to_3_preserves_assets_documents_dispatches_and_adds_recovery_metadata() = runTest {
        val dbName = "test_stage1_v2_v3.db"
        val docBytes = "Populated v2 receipt payload".toByteArray(Charsets.UTF_8)
        val sha256 = DocumentStorageManager.computeSha256(docBytes)
        fileManager.writeVerifiedBytes(docBytes, expectedSha256 = sha256)

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(2) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        createV1Schema(db)
                        KeepwiseDatabase.MIGRATION_1_2.migrate(db)
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                })
                .build()
        )
        val v2Db = helper.writableDatabase
        v2Db.execSQL(
            """
            INSERT INTO assets (
                id, name, brand, modelNumber, serialNumber, category, roomLocation,
                purchaseDateMillis, warrantyExpiryMillis, purchasePrice, currencyCode, retailer,
                notes, createdAtMillis, updatedAtMillis, expiryDateEpochDay, quantity, unit, isArchived
            ) VALUES (
                'v2-asset-1', 'Bosch Kettle', 'Bosch', 'TWK3P', 'SN-001', 'Appliances', 'Kitchen',
                1700000000000, 1731542400000, 5200.0, 'BDT', 'Best Electronics',
                'Archived warranty item', 1700000000000, 1700000100000, 20850, 2.0, 'pcs', 1
            )
            """.trimIndent()
        )
        v2Db.execSQL(
            """
            INSERT INTO documents (
                id, assetId, displayName, mimeType, sha256, sizeBytes, docType, addedAtMillis
            ) VALUES (
                'v2-doc-1', 'v2-asset-1', 'Kettle_Receipt.pdf', 'application/pdf', '$sha256',
                ${docBytes.size}, 'RECEIPT', 1700000050000
            )
            """.trimIndent()
        )
        v2Db.execSQL(
            """
            INSERT INTO notification_dispatches (
                itemId, stage, triggerEpochDay, status, lastAttemptAtMillis, deliveredAtMillis, dispatchedAtMillis
            ) VALUES (
                'v2-asset-1', 'SEVEN_DAYS', 20843, 'DELIVERED', 1700000060000, 1700000060000, 1700000060000
            )
            """.trimIndent()
        )
        helper.close()

        val roomDb = Room.databaseBuilder(context, KeepwiseDatabase::class.java, dbName)
            .addMigrations(KeepwiseDatabase.MIGRATION_1_2, KeepwiseDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()

        val migrated = roomDb.assetDao().getAssetWithDocuments("v2-asset-1")
        assertNotNull(migrated)
        assertEquals("Bosch Kettle", migrated!!.asset.name)
        assertTrue(migrated.asset.isArchived)
        assertEquals(20850L, migrated.asset.expiryDateEpochDay)
        assertEquals(2.0, migrated.asset.quantity, 0.001)
        assertEquals(1, migrated.documents.size)
        assertEquals(sha256, migrated.documents.first().sha256)

        val integrity = fileManager.verifyIntegrity(sha256, docBytes.size.toLong())
        assertTrue(integrity is IntegrityCheckResult.Verified)
        assertTrue(roomDb.notificationDispatchDao().hasDispatch("v2-asset-1", "SEVEN_DAYS", 20843L))

        assertNull(roomDb.cloudBackupRecoveryDao().getMetadata())
        val meta = CloudBackupRecoveryMetadataEntity(
            lifecycleState = "ACTIVE_USER_INVENTORY",
            cloudPublicationAuthorized = true,
            containsSyntheticDemoData = false,
            emptyDeleteConfirmed = false,
            lineageId = "lin-stage1-mig",
            lastCommittedGeneration = 3L,
            updatedAtMillis = 1_796_280_000_000L
        )
        roomDb.cloudBackupRecoveryDao().upsertMetadata(meta)
        val stored = roomDb.cloudBackupRecoveryDao().getMetadata()
        assertNotNull(stored)
        assertEquals("ACTIVE_USER_INVENTORY", stored!!.lifecycleState)
        assertEquals(true, stored.cloudPublicationAuthorized)
        assertEquals(3L, stored.lastCommittedGeneration)

        roomDb.close()
    }

    @Test
    fun encrypted_database_migration_2_to_3_via_buildEncrypted_when_native_sqlcipher_available() = runTest {
        val sqlcipherLoaded = try {
            System.loadLibrary("sqlcipher")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
        if (!sqlcipherLoaded) {
            println(
                "NOT EXECUTED ON HOST JVM: libsqlcipher.so unavailable; encrypted v2->v3 SQLCipher migration requires Android/ARM64 runtime verification."
            )
            return@runTest
        }

        val passphrase = "stage1-encrypted-passphrase-256".toByteArray(Charsets.UTF_8)
        val factory = SupportOpenHelperFactory(passphrase)
        val v2Helper = factory.create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(KeepwiseDatabase.DATABASE_NAME)
                .callback(object : SupportSQLiteOpenHelper.Callback(2) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        createV1Schema(db)
                        KeepwiseDatabase.MIGRATION_1_2.migrate(db)
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                })
                .build()
        )
        val v2Db = v2Helper.writableDatabase
        v2Db.execSQL(
            """
            INSERT INTO assets (
                id, name, brand, modelNumber, serialNumber, category, roomLocation,
                purchaseDateMillis, warrantyExpiryMillis, purchasePrice, currencyCode, retailer,
                notes, createdAtMillis, updatedAtMillis, expiryDateEpochDay, quantity, unit, isArchived
            ) VALUES (
                'enc-v2-1', 'Encrypted Microwave', 'LG', 'MS204', 'SN-E1', 'Appliances', 'Kitchen',
                1700000000000, NULL, 12500.0, 'BDT', 'LG Store',
                'Encrypted v2 item', 1700000000000, 1700000000000, 20900, 1.0, 'pcs', 0
            )
            """.trimIndent()
        )
        v2Helper.close()

        val encryptedDb = KeepwiseDatabase.buildEncrypted(context, passphrase)
        val item = encryptedDb.assetDao().getAssetWithDocuments("enc-v2-1")
        assertNotNull(item)
        assertEquals("Encrypted Microwave", item!!.asset.name)
        assertNull(encryptedDb.cloudBackupRecoveryDao().getMetadata())
        encryptedDb.close()
    }

    private fun createV1Schema(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS assets (
                id TEXT PRIMARY KEY NOT NULL,
                name TEXT NOT NULL,
                brand TEXT NOT NULL,
                modelNumber TEXT NOT NULL,
                serialNumber TEXT NOT NULL,
                category TEXT NOT NULL,
                roomLocation TEXT NOT NULL,
                purchaseDateMillis INTEGER,
                warrantyExpiryMillis INTEGER,
                purchasePrice REAL,
                currencyCode TEXT NOT NULL,
                retailer TEXT NOT NULL,
                notes TEXT NOT NULL,
                createdAtMillis INTEGER NOT NULL,
                updatedAtMillis INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS documents (
                id TEXT PRIMARY KEY NOT NULL,
                assetId TEXT NOT NULL,
                displayName TEXT NOT NULL,
                mimeType TEXT NOT NULL,
                sha256 TEXT NOT NULL,
                sizeBytes INTEGER NOT NULL,
                docType TEXT NOT NULL,
                addedAtMillis INTEGER NOT NULL,
                FOREIGN KEY (assetId) REFERENCES assets(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS index_documents_assetId ON documents(assetId)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_documents_sha256 ON documents(sha256)")
    }
}
