package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.KeepwiseDatabase
import com.example.data.storage.IntegrityCheckResult
import com.example.data.storage.DocumentStorageManager
import kotlinx.coroutines.test.runTest
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RoomMigrationTest {

    private lateinit var context: Context
    private lateinit var fileManager: DocumentStorageManager
    private val testPassphrase = "test-sqlcipher-passphrase-256".toByteArray(Charsets.UTF_8)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        fileManager = DocumentStorageManager(context)
        context.deleteDatabase("test_migration.db")
        context.deleteDatabase("test_migration_encrypted.db")
    }

    @After
    fun tearDown() {
        context.deleteDatabase("test_migration.db")
        context.deleteDatabase("test_migration_encrypted.db")
    }

    @Test
    fun migration_1_to_2_preserves_assets_documents_foreign_keys_and_files() = runTest {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name("test_migration.db")
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    createV1Schema(db)
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()

        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        val db = helper.writableDatabase

        // 1. Insert existing assets in version 1
        db.execSQL(
            """
            INSERT INTO assets (
                id, name, brand, modelNumber, serialNumber, category, roomLocation,
                purchaseDateMillis, warrantyExpiryMillis, purchasePrice, currencyCode, retailer,
                notes, createdAtMillis, updatedAtMillis
            ) VALUES (
                'asset-1', 'LG Refrigerator', 'LG', 'GN-B372', 'SN-12345', 'Appliances', 'Kitchen',
                1700000000000, 1731542400000, 85000.0, 'BDT', 'Transcom Digital',
                'Compressor 10yr warranty', 1700000000000, 1700000000000
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO assets (
                id, name, brand, modelNumber, serialNumber, category, roomLocation,
                purchaseDateMillis, warrantyExpiryMillis, purchasePrice, currencyCode, retailer,
                notes, createdAtMillis, updatedAtMillis
            ) VALUES (
                'asset-2', 'Sony Bravia OLED', 'Sony', 'A80K', 'SN-99887', 'Electronics', 'Living Room',
                1705000000000, 1736553600000, 195000.0, 'BDT', 'Sony Rangs',
                'Panel warranty 2yr', 1705000000000, 1705000000000
            )
            """.trimIndent()
        )

        // 2. Insert existing document records in version 1
        val testFileContent = "Invoice for LG Refrigerator - Receipt Content 2026".toByteArray(Charsets.UTF_8)
        val testSha256 = DocumentStorageManager.computeSha256(testFileContent)
        val writtenSha = fileManager.writeVerifiedBytes(testFileContent, expectedSha256 = testSha256)
        val physicalFile = fileManager.resolveSafeStoredFile(writtenSha)
        assertTrue("Document physical file must exist before migration", physicalFile.exists())

        db.execSQL(
            """
            INSERT INTO documents (
                id, assetId, displayName, mimeType, sha256, sizeBytes, docType, addedAtMillis
            ) VALUES (
                'doc-1', 'asset-1', 'LG_Invoice.pdf', 'application/pdf', '$testSha256',
                ${testFileContent.size}, 'INVOICE', 1700000050000
            )
            """.trimIndent()
        )

        // 3. Execute Migration 1 -> 2
        KeepwiseDatabase.MIGRATION_1_2.migrate(db)

        // 4. Verify existing asset records and IDs
        val cursor1 = db.query("SELECT * FROM assets WHERE id = 'asset-1'")
        assertTrue("Migrated asset-1 must exist", cursor1.moveToFirst())
        assertEquals("LG Refrigerator", cursor1.getString(cursor1.getColumnIndexOrThrow("name")))
        assertEquals("LG", cursor1.getString(cursor1.getColumnIndexOrThrow("brand")))
        assertEquals("GN-B372", cursor1.getString(cursor1.getColumnIndexOrThrow("modelNumber")))
        assertEquals("SN-12345", cursor1.getString(cursor1.getColumnIndexOrThrow("serialNumber")))

        // 5. Verify existing warranty expiry dates
        val warranty = cursor1.getLong(cursor1.getColumnIndexOrThrow("warrantyExpiryMillis"))
        assertEquals(1731542400000L, warranty)

        // 6. Verify defaults for all newly introduced columns
        val isExpiryNull = cursor1.isNull(cursor1.getColumnIndexOrThrow("expiryDateEpochDay"))
        assertTrue("expiryDateEpochDay must default to NULL", isExpiryNull)
        assertEquals(1.0, cursor1.getDouble(cursor1.getColumnIndexOrThrow("quantity")), 0.001)
        assertEquals("pcs", cursor1.getString(cursor1.getColumnIndexOrThrow("unit")))
        assertEquals(0, cursor1.getInt(cursor1.getColumnIndexOrThrow("isArchived")))
        cursor1.close()

        val cursor2 = db.query("SELECT * FROM assets WHERE id = 'asset-2'")
        assertTrue("Migrated asset-2 must exist", cursor2.moveToFirst())
        assertEquals(1736553600000L, cursor2.getLong(cursor2.getColumnIndexOrThrow("warrantyExpiryMillis")))
        cursor2.close()

        // 7. Verify existing document records and foreign keys
        val docCursor = db.query("SELECT * FROM documents WHERE id = 'doc-1'")
        assertTrue("Migrated document must exist", docCursor.moveToFirst())
        assertEquals("asset-1", docCursor.getString(docCursor.getColumnIndexOrThrow("assetId")))
        assertEquals("LG_Invoice.pdf", docCursor.getString(docCursor.getColumnIndexOrThrow("displayName")))
        assertEquals(testSha256, docCursor.getString(docCursor.getColumnIndexOrThrow("sha256")))
        docCursor.close()

        // 8. Verify existing document physical files survive intact
        assertTrue("Physical document file must exist after migration", physicalFile.exists())
        val integrity = fileManager.verifyIntegrity(testSha256, testFileContent.size.toLong())
        assertTrue("Document SHA-256 integrity check must pass", integrity is IntegrityCheckResult.Verified)

        // 9. Verify notification_dispatches table creation and unique constraints
        db.execSQL(
            """
            INSERT INTO notification_dispatches (itemId, stage, triggerEpochDay, dispatchedAtMillis)
            VALUES ('asset-1', 'SEVEN_DAYS', 20786, 1700000000000)
            """.trimIndent()
        )
        val dispatchCursor = db.query("SELECT COUNT(*) FROM notification_dispatches WHERE itemId = 'asset-1'")
        assertTrue(dispatchCursor.moveToFirst())
        assertEquals(1, dispatchCursor.getInt(0))
        dispatchCursor.close()

        // Duplicate (itemId, stage, triggerEpochDay) must be rejected
        assertThrows(Exception::class.java) {
            db.execSQL(
                """
                INSERT INTO notification_dispatches (itemId, stage, triggerEpochDay, dispatchedAtMillis)
                VALUES ('asset-1', 'SEVEN_DAYS', 20786, 1700000005000)
                """.trimIndent()
            )
        }

        // 10. Verify Foreign Key Cascade on deletion
        db.execSQL("PRAGMA foreign_keys = ON;")
        db.execSQL("DELETE FROM assets WHERE id = 'asset-1'")

        val docAfterDelete = db.query("SELECT COUNT(*) FROM documents WHERE id = 'doc-1'")
        assertTrue(docAfterDelete.moveToFirst())
        assertEquals("Document must be cascade-deleted when asset is deleted", 0, docAfterDelete.getInt(0))
        docAfterDelete.close()

        val dispatchAfterDelete = db.query("SELECT COUNT(*) FROM notification_dispatches WHERE itemId = 'asset-1'")
        assertTrue(dispatchAfterDelete.moveToFirst())
        assertEquals("Dispatch records must be cascade-deleted when asset is deleted", 0, dispatchAfterDelete.getInt(0))
        dispatchAfterDelete.close()

        helper.close()
    }

    @Test
    fun migration_1_to_2_integration_with_room_daos_and_disk_database() = runTest {
        val dbFile = context.getDatabasePath("test_migration_room_dao.db")
        if (dbFile.exists()) dbFile.delete()

        // 1. Build a v1 database on disk
        val v1Config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name("test_migration_room_dao.db")
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    createV1Schema(db)
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()

        val v1Helper = FrameworkSQLiteOpenHelperFactory().create(v1Config)
        val v1Db = v1Helper.writableDatabase

        // Insert v1 record
        v1Db.execSQL(
            """
            INSERT INTO assets (
                id, name, brand, modelNumber, serialNumber, category, roomLocation,
                purchaseDateMillis, warrantyExpiryMillis, purchasePrice, currencyCode, retailer,
                notes, createdAtMillis, updatedAtMillis
            ) VALUES (
                'dao-asset-1', 'Pantry Milk', 'Aarong Dairy', '', '', 'Food & Pantry', 'Fridge',
                1700000000000, NULL, 110.0, 'BDT', 'Shwapno Supermarket',
                'UHT Pasteurized', 1700000000000, 1700000000000
            )
            """.trimIndent()
        )
        v1Helper.close()

        // 2. Open via Room v2 with MIGRATION_1_2 and verify DAO access
        val roomDb = Room.databaseBuilder(
            context,
            KeepwiseDatabase::class.java,
            "test_migration_room_dao.db"
        )
            .addMigrations(KeepwiseDatabase.MIGRATION_1_2, KeepwiseDatabase.MIGRATION_2_3)
            .build()

        // 3. Query through Room DAOs
        val asset = roomDb.assetDao().getAssetWithDocuments("dao-asset-1")
        assertNotNull("Migrated record must be retrievable by Room DAO", asset)
        assertEquals("Pantry Milk", asset!!.asset.name)
        assertEquals(110.0, asset.asset.purchasePrice!!, 0.001)
        assertNull("expiryDateEpochDay should default to null", asset.asset.expiryDateEpochDay)
        assertEquals(1.0, asset.asset.quantity, 0.001)
        assertEquals("pcs", asset.asset.unit)
        assertEquals(false, asset.asset.isArchived)

        // 4. Update with Keepwise expiry epoch day and quantity
        val updated = asset.asset.copy(
            expiryDateEpochDay = 20786L,
            quantity = 2.0,
            unit = "liters"
        )
        roomDb.assetDao().upsertAsset(updated)

        val retrievedUpdated = roomDb.assetDao().getAssetWithDocuments("dao-asset-1")
        assertNotNull(retrievedUpdated)
        assertEquals(20786L, retrievedUpdated!!.asset.expiryDateEpochDay)
        assertEquals(2.0, retrievedUpdated.asset.quantity, 0.001)
        assertEquals("liters", retrievedUpdated.asset.unit)

        // 5. Test NotificationDispatchDao
        val insertedDispatchId = roomDb.notificationDispatchDao().insertDispatch(
            com.example.data.db.NotificationDispatchEntity(
                itemId = "dao-asset-1",
                stage = "THREE_DAYS",
                triggerEpochDay = 20786L
            )
        )
        assertTrue("Dispatch record should insert successfully", insertedDispatchId > 0)
        assertTrue(roomDb.notificationDispatchDao().hasDispatch("dao-asset-1", "THREE_DAYS", 20786L))
        assertTrue("Dispatch record should be marked delivered", roomDb.notificationDispatchDao().isDelivered("dao-asset-1", "THREE_DAYS", 20786L))
        val dispatchRecord = roomDb.notificationDispatchDao().getDispatch("dao-asset-1", "THREE_DAYS", 20786L)
        assertNotNull("Retrieved dispatch record must not be null", dispatchRecord)
        assertEquals("DELIVERED", dispatchRecord!!.status)

        // Unique constraint check via Room DAO
        val duplicateId = roomDb.notificationDispatchDao().insertDispatch(
            com.example.data.db.NotificationDispatchEntity(
                itemId = "dao-asset-1",
                stage = "THREE_DAYS",
                triggerEpochDay = 20786L
            )
        )
        assertEquals("Duplicate dispatch should be ignored (OnConflictStrategy.IGNORE)", -1L, duplicateId)

        roomDb.close()
    }

    @Test
    fun migration_1_to_2_operates_successfully_on_encrypted_sqlcipher_database_when_native_available() = runTest {
        val isSqlCipherNativeAvailable = try {
            System.loadLibrary("sqlcipher")
            true
        } catch (e: UnsatisfiedLinkError) {
            false
        }

        if (!isSqlCipherNativeAvailable) {
            println("Skipping SQLCipher native helper test: libsqlcipher.so is an Android-only native library not present on Windows host JVM.")
            return@runTest
        }

        val factory = SupportOpenHelperFactory(testPassphrase)

        // 1. Build a v1 SQLCipher database
        val v1Config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name("test_migration_encrypted.db")
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    createV1Schema(db)
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()

        val v1Helper = factory.create(v1Config)
        val encDb = v1Helper.writableDatabase

        // Insert encrypted v1 record
        encDb.execSQL(
            """
            INSERT INTO assets (
                id, name, brand, modelNumber, serialNumber, category, roomLocation,
                purchaseDateMillis, warrantyExpiryMillis, purchasePrice, currencyCode, retailer,
                notes, createdAtMillis, updatedAtMillis
            ) VALUES (
                'enc-asset-1', 'Encrypted Pantry Milk', 'Aarong Dairy', '', '', 'Food & Pantry', 'Fridge',
                1700000000000, NULL, 110.0, 'BDT', 'Shwapno Supermarket',
                'UHT Pasteurized', 1700000000000, 1700000000000
            )
            """.trimIndent()
        )
        v1Helper.close()

        // 2. Open via Room v2 with MIGRATION_1_2 and the same SQLCipher encryption passphrase
        val roomDb = Room.databaseBuilder(
            context,
            KeepwiseDatabase::class.java,
            "test_migration_encrypted.db"
        )
            .openHelperFactory(factory)
            .addMigrations(KeepwiseDatabase.MIGRATION_1_2, KeepwiseDatabase.MIGRATION_2_3)
            .build()

        // 3. Query through Room DAOs
        val asset = roomDb.assetDao().getAssetWithDocuments("enc-asset-1")
        assertNotNull("Migrated encrypted record must be retrievable by Room DAO", asset)
        assertEquals("Encrypted Pantry Milk", asset!!.asset.name)
        assertEquals(110.0, asset.asset.purchasePrice!!, 0.001)
        assertNull("expiryDateEpochDay should default to null", asset.asset.expiryDateEpochDay)
        assertEquals(1.0, asset.asset.quantity, 0.001)
        assertEquals("pcs", asset.asset.unit)
        assertEquals(false, asset.asset.isArchived)

        roomDb.close()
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
