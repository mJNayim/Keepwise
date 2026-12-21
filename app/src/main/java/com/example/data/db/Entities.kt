package com.example.data.db

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "assets")
data class AssetEntity(
    @PrimaryKey
    val id: String,
    val name: String,
    val brand: String = "",
    val modelNumber: String = "",
    val serialNumber: String = "",
    val category: String = "Pantry",
    val roomLocation: String = "",
    val purchaseDateMillis: Long? = null,
    val expiryDateEpochDay: Long? = null,
    val warrantyExpiryMillis: Long? = null,
    val quantity: Double = 1.0,
    val unit: String = "pcs",
    val isArchived: Boolean = false,
    val purchasePrice: Double? = null,
    val currencyCode: String = "BDT",
    val retailer: String = "",
    val notes: String = "",
    val createdAtMillis: Long = System.currentTimeMillis(),
    val updatedAtMillis: Long = System.currentTimeMillis()
)

@Serializable
@Entity(
    tableName = "documents",
    foreignKeys = [
        ForeignKey(
            entity = AssetEntity::class,
            parentColumns = ["id"],
            childColumns = ["assetId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["assetId"]),
        Index(value = ["sha256"])
    ]
)
data class DocumentEntity(
    @PrimaryKey
    val id: String,
    val assetId: String,
    val displayName: String,
    val mimeType: String,
    val sha256: String,
    val sizeBytes: Long,
    val docType: String = "RECEIPT",
    val addedAtMillis: Long = System.currentTimeMillis()
)

data class AssetWithDocuments(
    @Embedded
    val asset: AssetEntity,
    @Relation(
        parentColumn = "id",
        entityColumn = "assetId"
    )
    val documents: List<DocumentEntity>
)

@Serializable
@Entity(
    tableName = "notification_dispatches",
    foreignKeys = [
        ForeignKey(
            entity = AssetEntity::class,
            parentColumns = ["id"],
            childColumns = ["itemId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["itemId", "stage", "triggerEpochDay"], unique = true),
        Index(value = ["itemId"])
    ]
)
data class NotificationDispatchEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val itemId: String,
    val stage: String,
    val triggerEpochDay: Long,
    val status: String = "DELIVERED",
    val lastAttemptAtMillis: Long = System.currentTimeMillis(),
    val deliveredAtMillis: Long? = null,
    val dispatchedAtMillis: Long = System.currentTimeMillis()
)

@Entity(tableName = "cloud_backup_recovery_metadata")
data class CloudBackupRecoveryMetadataEntity(
    @PrimaryKey
    val id: Int = SINGLETON_ID,
    val lifecycleState: String,
    val cloudPublicationAuthorized: Boolean = false,
    val containsSyntheticDemoData: Boolean = false,
    val emptyDeleteConfirmed: Boolean = false,
    val lineageId: String? = null,
    val lastRestoredGeneration: Long = 0L,
    val lastRestoredEpoch: Long = 0L,
    val lastRestoredSha256: String? = null,
    val lastCommittedGeneration: Long = 0L,
    val lastCommittedEpoch: Long = 0L,
    val lastCommittedSha256: String? = null,
    val updatedAtMillis: Long = 0L
) {
    companion object {
        const val SINGLETON_ID = 1
    }
}
