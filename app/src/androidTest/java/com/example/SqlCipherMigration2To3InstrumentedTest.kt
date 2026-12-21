package com.example

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.db.CloudBackupRecoveryMetadataEntity
import com.example.data.db.KeepwiseDatabase
import kotlinx.coroutines.runBlocking
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/**
 * Isolated Stage 2.2 Android/ARM64 SQLCipher v2 -> v3 migration verification test.
 *
 * Runs strictly inside the dedicated `com.keepwise.app.migrationtest` package using a
 * disposable encrypted database and sandboxed document directory. Never touches `com.keepwise.app`.
 */
@RunWith(AndroidJUnit4::class)
class SqlCipherMigration2To3InstrumentedTest {

    private lateinit var targetContext: Context
    private lateinit var sandboxDocsDir: File

    @Before
    fun setUp() {
        targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(EXPECTED_TEST_APP_ID, targetContext.packageName)
        assertNotEquals(PRODUCTION_APP_ID, targetContext.packageName)
        assertNotEquals(KeepwiseDatabase.DATABASE_NAME, DISPOSABLE_DB_NAME)

        sandboxDocsDir = File(targetContext.filesDir, SANDBOX_DOCS_DIR_NAME)
        targetContext.deleteDatabase(DISPOSABLE_DB_NAME)
        sandboxDocsDir.deleteRecursively()
        sandboxDocsDir.mkdirs()
    }

    @After
    fun tearDown() {
        targetContext.deleteDatabase(DISPOSABLE_DB_NAME)
        sandboxDocsDir.deleteRecursively()
    }

    @Test
    fun encrypted_sqlcipher_v2_database_migrates_in_place_to_v3_and_preserves_all_data(): Unit = runBlocking {
        // Guardrail: verify backup/cloud backup remain inactive in the test variant manifest too
        val allowBackup = (targetContext.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP) != 0
        assertFalse("Cloud backup must remain disabled in migrationTest variant", allowBackup)

        System.loadLibrary("sqlcipher")

        // In-memory test-only passphrase (never logged or included in assertions/reports)
        val testPassphrase = byteArrayOf(
            0x73, 0x74, 0x61, 0x67, 0x65, 0x32, 0x32, 0x2d,
            0x64, 0x69, 0x73, 0x70, 0x6f, 0x73, 0x61, 0x62,
            0x6c, 0x65, 0x2d, 0x6b, 0x65, 0x79, 0x2d, 0x32,
            0x30, 0x32, 0x36, 0x2d, 0x61, 0x72, 0x6d, 0x36
        )

        // 1. Prepare disposable document file inside isolated test sandbox
        val docBytes = "Stage 2.2 Disposable Encrypted Migration Receipt Payload v2->v3".toByteArray(Charsets.UTF_8)
        val expectedDocSha256 = sha256Hex(docBytes)
        val docFile = File(sandboxDocsDir, expectedDocSha256)
        docFile.writeBytes(docBytes)
        assertTrue(docFile.exists())

        // 2. Create genuine SQLCipher-encrypted v2 database via production v1+MIGRATION_1_2 schema
        val v2Factory = SupportOpenHelperFactory(testPassphrase.copyOf())
        val v2Helper = v2Factory.create(
            SupportSQLiteOpenHelper.Configuration.builder(targetContext)
                .name(DISPOSABLE_DB_NAME)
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
        assertEquals(2, v2Db.version)

        val preCipherVersion = queryPragmaString(v2Db, "PRAGMA cipher_version")
        assertFalse("SQLCipher runtime PRAGMA cipher_version must not be blank", preCipherVersion.isBlank())

        // Populate Asset #1: archived item with all optional fields populated
        v2Db.execSQL(
            """
            INSERT INTO assets (
                id, name, brand, modelNumber, serialNumber, category, roomLocation,
                purchaseDateMillis, expiryDateEpochDay, warrantyExpiryMillis, purchasePrice,
                currencyCode, retailer, notes, createdAtMillis, updatedAtMillis,
                quantity, unit, isArchived
            ) VALUES (
                'stage22-asset-archived', 'Samsung Fridge Compressor', 'Samsung', 'RT38K',
                'SN-22-ARC', 'Electronics & Appliances', 'Kitchen',
                1700000000000, 21100, 1860000000000, 74500.5,
                'BDT', 'Samsung Electra', 'Archived extended warranty note',
                1699500000000, 1701200000000,
                2.5, 'units', 1
            )
            """.trimIndent()
        )

        // Populate Asset #2: active item with NULL optional fields
        v2Db.execSQL(
            """
            INSERT INTO assets (
                id, name, brand, modelNumber, serialNumber, category, roomLocation,
                purchaseDateMillis, expiryDateEpochDay, warrantyExpiryMillis, purchasePrice,
                currencyCode, retailer, notes, createdAtMillis, updatedAtMillis,
                quantity, unit, isArchived
            ) VALUES (
                'stage22-asset-nullopts', 'Pantry Honey', '', '',
                '', 'Food & Pantry', '',
                NULL, NULL, NULL, NULL,
                'USD', '', '',
                1700100000000, 1700200000000,
                1.0, 'jar', 0
            )
            """.trimIndent()
        )

        // Populate Document metadata row
        v2Db.execSQL(
            """
            INSERT INTO documents (
                id, assetId, displayName, mimeType, sha256, sizeBytes, docType, addedAtMillis
            ) VALUES (
                'stage22-doc-1', 'stage22-asset-archived', 'Samsung_Receipt_2026.pdf',
                'application/pdf', '$expectedDocSha256', ${docBytes.size}, 'RECEIPT', 1700050000000
            )
            """.trimIndent()
        )

        // Populate NotificationDispatch rows (DELIVERED + CLAIMED with NULL deliveredAtMillis)
        v2Db.execSQL(
            """
            INSERT INTO notification_dispatches (
                itemId, stage, triggerEpochDay, status, lastAttemptAtMillis, deliveredAtMillis, dispatchedAtMillis
            ) VALUES (
                'stage22-asset-archived', 'SEVEN_DAYS', 21093, 'DELIVERED',
                1700060000000, 1700060000000, 1700060000000
            )
            """.trimIndent()
        )
        v2Db.execSQL(
            """
            INSERT INTO notification_dispatches (
                itemId, stage, triggerEpochDay, status, lastAttemptAtMillis, deliveredAtMillis, dispatchedAtMillis
            ) VALUES (
                'stage22-asset-nullopts', 'THREE_DAYS', 21097, 'CLAIMED',
                1700070000000, NULL, 1700070000000
            )
            """.trimIndent()
        )

        val preAssetsCount = queryScalarLong(v2Db, "SELECT COUNT(*) FROM assets")
        val preDocsCount = queryScalarLong(v2Db, "SELECT COUNT(*) FROM documents")
        val preDispatchesCount = queryScalarLong(v2Db, "SELECT COUNT(*) FROM notification_dispatches")
        assertEquals(2L, preAssetsCount)
        assertEquals(1L, preDocsCount)
        assertEquals(2L, preDispatchesCount)
        v2Helper.close()

        // Confirm raw DB file on disk is SQLCipher ciphertext (must NOT have plaintext SQLite magic header)
        val dbFile = targetContext.getDatabasePath(DISPOSABLE_DB_NAME)
        assertTrue("Encrypted v2 DB file must exist before migration", dbFile.exists())
        val preHeader = readFilePrefix(dbFile, 16)
        assertFalse(
            "Pre-migration DB must be SQLCipher encrypted, not plaintext SQLite",
            preHeader.contentEquals(SQLITE_PLAINTEXT_HEADER)
        )

        // 3. Open the exact same encrypted v2 file via production Room + SupportOpenHelperFactory + MIGRATION_2_3
        val migratedDb = openProductionMigratedRoomDb(testPassphrase.copyOf())
        val writableSql = migratedDb.openHelper.writableDatabase
        assertEquals(3, writableSql.version)
        val postCipherVersion = queryPragmaString(writableSql, "PRAGMA cipher_version")
        assertEquals(preCipherVersion, postCipherVersion)

        // Confirm cloud_backup_recovery_metadata table exists and starts empty
        assertTrue(tableExists(writableSql, "cloud_backup_recovery_metadata"))
        assertNull(migratedDb.cloudBackupRecoveryDao().getMetadata())

        // Verify both assets and every single field survived migration
        val assets = migratedDb.assetDao().getAllAssetsSnapshot().associateBy { it.id }
        assertEquals(2, assets.size)

        val archived = assets.getValue("stage22-asset-archived")
        assertEquals("Samsung Fridge Compressor", archived.name)
        assertEquals("Samsung", archived.brand)
        assertEquals("RT38K", archived.modelNumber)
        assertEquals("SN-22-ARC", archived.serialNumber)
        assertEquals("Electronics & Appliances", archived.category)
        assertEquals("Kitchen", archived.roomLocation)
        assertEquals(1700000000000L, archived.purchaseDateMillis)
        assertEquals(21100L, archived.expiryDateEpochDay)
        assertEquals(1860000000000L, archived.warrantyExpiryMillis)
        assertEquals(2.5, archived.quantity, 0.0001)
        assertEquals("units", archived.unit)
        assertTrue(archived.isArchived)
        assertEquals(74500.5, archived.purchasePrice!!, 0.0001)
        assertEquals("BDT", archived.currencyCode)
        assertEquals("Samsung Electra", archived.retailer)
        assertEquals("Archived extended warranty note", archived.notes)
        assertEquals(1699500000000L, archived.createdAtMillis)
        assertEquals(1701200000000L, archived.updatedAtMillis)

        val nullOpts = assets.getValue("stage22-asset-nullopts")
        assertEquals("Pantry Honey", nullOpts.name)
        assertEquals("", nullOpts.brand)
        assertEquals("", nullOpts.modelNumber)
        assertEquals("", nullOpts.serialNumber)
        assertEquals("Food & Pantry", nullOpts.category)
        assertEquals("", nullOpts.roomLocation)
        assertNull(nullOpts.purchaseDateMillis)
        assertNull(nullOpts.expiryDateEpochDay)
        assertNull(nullOpts.warrantyExpiryMillis)
        assertEquals(1.0, nullOpts.quantity, 0.0001)
        assertEquals("jar", nullOpts.unit)
        assertFalse(nullOpts.isArchived)
        assertNull(nullOpts.purchasePrice)
        assertEquals("USD", nullOpts.currencyCode)
        assertEquals("", nullOpts.retailer)
        assertEquals("", nullOpts.notes)
        assertEquals(1700100000000L, nullOpts.createdAtMillis)
        assertEquals(1700200000000L, nullOpts.updatedAtMillis)

        // Verify document metadata + physical sandbox document file SHA-256
        val docs = migratedDb.documentDao().getAllDocumentsSnapshot()
        assertEquals(1, docs.size)
        val doc = docs.single()
        assertEquals("stage22-doc-1", doc.id)
        assertEquals("stage22-asset-archived", doc.assetId)
        assertEquals("Samsung_Receipt_2026.pdf", doc.displayName)
        assertEquals("application/pdf", doc.mimeType)
        assertEquals(expectedDocSha256, doc.sha256)
        assertEquals(docBytes.size.toLong(), doc.sizeBytes)
        assertEquals("RECEIPT", doc.docType)
        assertEquals(1700050000000L, doc.addedAtMillis)
        assertTrue(docFile.exists())
        val actualDocBytes = docFile.readBytes()
        assertArrayEquals(docBytes, actualDocBytes)
        assertEquals(expectedDocSha256, sha256Hex(actualDocBytes))

        // Verify notification dispatches
        val dispatches = migratedDb.notificationDispatchDao()
        val d1 = dispatches.getDispatch("stage22-asset-archived", "SEVEN_DAYS", 21093L)
        assertNotNull(d1)
        assertEquals("DELIVERED", d1!!.status)
        assertEquals(1700060000000L, d1.deliveredAtMillis)

        val d2 = dispatches.getDispatch("stage22-asset-nullopts", "THREE_DAYS", 21097L)
        assertNotNull(d2)
        assertEquals("CLAIMED", d2!!.status)
        assertNull(d2.deliveredAtMillis)

        // Insert & verify cloud_backup_recovery_metadata row
        val insertedMeta = CloudBackupRecoveryMetadataEntity(
            lifecycleState = "ACTIVE_USER_INVENTORY",
            cloudPublicationAuthorized = true,
            containsSyntheticDemoData = false,
            emptyDeleteConfirmed = false,
            lineageId = "stage22-arm64-lineage",
            lastRestoredGeneration = 0L,
            lastRestoredEpoch = 0L,
            lastRestoredSha256 = null,
            lastCommittedGeneration = 7L,
            lastCommittedEpoch = 0L,
            lastCommittedSha256 = "b".repeat(64),
            updatedAtMillis = 1796300000000L
        )
        migratedDb.cloudBackupRecoveryDao().upsertMetadata(insertedMeta)
        val readBackMeta = migratedDb.cloudBackupRecoveryDao().getMetadata()
        assertEquals(insertedMeta, readBackMeta)
        migratedDb.close()

        // Confirm migrated DB remains encrypted on disk
        val postHeader = readFilePrefix(dbFile, 16)
        assertFalse(
            "Post-migration DB must remain SQLCipher encrypted, not plaintext SQLite",
            postHeader.contentEquals(SQLITE_PLAINTEXT_HEADER)
        )

        // 4. Negative check: wrong passphrase must fail to open/query
        val wrongPassphrase = "wrong-passphrase-stage22-must-fail".toByteArray(Charsets.UTF_8)
        val wrongDb = Room.databaseBuilder(targetContext, KeepwiseDatabase::class.java, DISPOSABLE_DB_NAME)
            .openHelperFactory(SupportOpenHelperFactory(wrongPassphrase))
            .addMigrations(KeepwiseDatabase.MIGRATION_1_2, KeepwiseDatabase.MIGRATION_2_3)
            .build()
        try {
            wrongDb.openHelper.writableDatabase.query("SELECT COUNT(*) FROM assets").use { cursor ->
                cursor.moveToFirst()
            }
            fail("Encrypted migrated database unexpectedly opened with an incorrect passphrase")
        } catch (_: Throwable) {
            // Expected SQLCipher decryption failure
        } finally {
            runCatching { wrongDb.close() }
        }

        // 5. Reopen migrated encrypted database cleanly with correct passphrase & re-verify records
        val reopenedDb = openProductionMigratedRoomDb(testPassphrase.copyOf())
        assertEquals(3, reopenedDb.openHelper.writableDatabase.version)
        assertEquals(2, reopenedDb.assetDao().getAllAssetsSnapshot().size)
        assertEquals(1, reopenedDb.documentDao().getAllDocumentsSnapshot().size)
        assertEquals(insertedMeta, reopenedDb.cloudBackupRecoveryDao().getMetadata())
        reopenedDb.close()

        // 6. Verify no unintended or production database filename exists in test sandbox
        val dbNames = targetContext.databaseList().toList()
        assertFalse(
            "Production database filename must never be created in migration test sandbox",
            dbNames.any { it.startsWith(KeepwiseDatabase.DATABASE_NAME) }
        )
        assertTrue(
            "Only disposable test database (and SQLite sidecars) may exist, got $dbNames",
            dbNames.all { it.startsWith(DISPOSABLE_DB_NAME) }
        )

        Log.i(
            TAG,
            "STAGE2_2_OK package=${targetContext.packageName} cipherVersion=$postCipherVersion " +
                "preVer=2 postVer=3 preAssets=$preAssetsCount postAssets=2 preDocs=$preDocsCount " +
                "postDocs=1 preDispatches=$preDispatchesCount docSha256Match=true " +
                "encryptedBeforeAfter=true wrongPassphraseRejected=true dbs=$dbNames"
        )
    }

    private fun openProductionMigratedRoomDb(passphraseCopy: ByteArray): KeepwiseDatabase {
        return Room.databaseBuilder(
            targetContext,
            KeepwiseDatabase::class.java,
            DISPOSABLE_DB_NAME
        )
            .openHelperFactory(SupportOpenHelperFactory(passphraseCopy))
            .addMigrations(KeepwiseDatabase.MIGRATION_1_2, KeepwiseDatabase.MIGRATION_2_3)
            .build()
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

    private fun queryPragmaString(db: SupportSQLiteDatabase, sql: String): String {
        db.query(sql).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
        }
    }

    private fun queryScalarLong(db: SupportSQLiteDatabase, sql: String): Long {
        db.query(sql).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }

    private fun tableExists(db: SupportSQLiteDatabase, tableName: String): Boolean {
        db.query("SELECT name FROM sqlite_master WHERE type='table' AND name=?", arrayOf(tableName))
            .use { cursor -> return cursor.moveToFirst() }
    }

    private fun readFilePrefix(file: File, count: Int): ByteArray {
        val buf = ByteArray(count)
        file.inputStream().use { input ->
            val read = input.read(buf)
            return if (read < count) buf.copyOf(maxOf(0, read)) else buf
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val TAG = "Stage22Migration"
        private const val PRODUCTION_APP_ID = "com.keepwise.app"
        private const val EXPECTED_TEST_APP_ID = "com.keepwise.app.migrationtest"
        private const val DISPOSABLE_DB_NAME = "stage2_2_disposable_migration_v2.db"
        private const val SANDBOX_DOCS_DIR_NAME = "stage2_2_disposable_docs"
        private val SQLITE_PLAINTEXT_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    }
}
