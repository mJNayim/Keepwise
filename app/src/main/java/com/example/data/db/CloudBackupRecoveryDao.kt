package com.example.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

@Dao
interface CloudBackupRecoveryDao {
    @Query("SELECT * FROM cloud_backup_recovery_metadata WHERE id = 1 LIMIT 1")
    suspend fun getMetadata(): CloudBackupRecoveryMetadataEntity?

    @Upsert
    suspend fun upsertMetadata(metadata: CloudBackupRecoveryMetadataEntity)

    @Query("DELETE FROM cloud_backup_recovery_metadata")
    suspend fun clearMetadata()
}
