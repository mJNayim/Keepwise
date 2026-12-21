package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.data.crypto.PassphraseProvider
import com.example.domain.model.DocumentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

class Converters {
    @TypeConverter
    fun fromDocumentType(type: DocumentType): String = type.name

    @TypeConverter
    fun toDocumentType(value: String): DocumentType = DocumentType.fromNameOrDefault(value)
}

@Database(
    entities = [
        AssetEntity::class,
        DocumentEntity::class,
        NotificationDispatchEntity::class,
        CloudBackupRecoveryMetadataEntity::class
    ],
    version = 3,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class KeepwiseDatabase : RoomDatabase() {
    abstract fun assetDao(): AssetDao
    abstract fun documentDao(): DocumentDao
    abstract fun notificationDispatchDao(): NotificationDispatchDao
    abstract fun cloudBackupRecoveryDao(): CloudBackupRecoveryDao

    companion object {
        // Retained database filename for seamless encrypted storage upgrades
        const val DATABASE_NAME = "home_vault_encrypted.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE assets ADD COLUMN expiryDateEpochDay INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE assets ADD COLUMN quantity REAL NOT NULL DEFAULT 1.0")
                db.execSQL("ALTER TABLE assets ADD COLUMN unit TEXT NOT NULL DEFAULT 'pcs'")
                db.execSQL("ALTER TABLE assets ADD COLUMN isArchived INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS notification_dispatches (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        itemId TEXT NOT NULL,
                        stage TEXT NOT NULL,
                        triggerEpochDay INTEGER NOT NULL,
                        status TEXT NOT NULL DEFAULT 'DELIVERED',
                        lastAttemptAtMillis INTEGER NOT NULL DEFAULT 0,
                        deliveredAtMillis INTEGER DEFAULT NULL,
                        dispatchedAtMillis INTEGER NOT NULL DEFAULT 0,
                        FOREIGN KEY (itemId) REFERENCES assets(id) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE UNIQUE INDEX IF NOT EXISTS index_notification_dispatches_itemId_stage_triggerEpochDay
                    ON notification_dispatches(itemId, stage, triggerEpochDay)
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS index_notification_dispatches_itemId
                    ON notification_dispatches(itemId)
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS cloud_backup_recovery_metadata (
                        id INTEGER NOT NULL PRIMARY KEY,
                        lifecycleState TEXT NOT NULL,
                        cloudPublicationAuthorized INTEGER NOT NULL DEFAULT 0,
                        containsSyntheticDemoData INTEGER NOT NULL DEFAULT 0,
                        emptyDeleteConfirmed INTEGER NOT NULL DEFAULT 0,
                        lineageId TEXT DEFAULT NULL,
                        lastRestoredGeneration INTEGER NOT NULL DEFAULT 0,
                        lastRestoredEpoch INTEGER NOT NULL DEFAULT 0,
                        lastRestoredSha256 TEXT DEFAULT NULL,
                        lastCommittedGeneration INTEGER NOT NULL DEFAULT 0,
                        lastCommittedEpoch INTEGER NOT NULL DEFAULT 0,
                        lastCommittedSha256 TEXT DEFAULT NULL,
                        updatedAtMillis INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
            }
        }

        fun buildEncrypted(context: Context, passphrase: ByteArray): KeepwiseDatabase {
            System.loadLibrary("sqlcipher")
            val factory = SupportOpenHelperFactory(passphrase)
            return Room.databaseBuilder(
                context.applicationContext,
                KeepwiseDatabase::class.java,
                DATABASE_NAME
            )
                .openHelperFactory(factory)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build()
        }

        fun buildInMemoryForTesting(context: Context): KeepwiseDatabase {
            return Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                KeepwiseDatabase::class.java
            )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .allowMainThreadQueries()
                .build()
        }
    }
}

/**
 * Lazily opens the SQLCipher-encrypted Room database strictly on Dispatchers.IO without blocking
 * the main thread or using runBlocking during app startup.
 */
class KeepwiseDatabaseProvider(
    private val context: Context,
    private val passphraseProvider: PassphraseProvider
) {
    private val mutex = Mutex()

    @Volatile
    private var instance: KeepwiseDatabase? = null

    suspend fun getDatabase(): KeepwiseDatabase {
        instance?.let { return it }
        return mutex.withLock {
            instance?.let { return@withLock it }
            withContext(Dispatchers.IO) {
                val passphrase = passphraseProvider.getOrCreateDatabasePassphrase()
                val db = KeepwiseDatabase.buildEncrypted(context, passphrase)
                instance = db
                db
            }
        }
    }
}
