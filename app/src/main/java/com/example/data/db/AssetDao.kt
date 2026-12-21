package com.example.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface AssetDao {
    @Transaction
    @Query("SELECT * FROM assets ORDER BY updatedAtMillis DESC")
    fun observeAllAssetsWithDocuments(): Flow<List<AssetWithDocuments>>

    @Transaction
    @Query("SELECT * FROM assets WHERE id = :assetId LIMIT 1")
    fun observeAssetWithDocuments(assetId: String): Flow<AssetWithDocuments?>

    @Transaction
    @Query("SELECT * FROM assets WHERE id = :assetId LIMIT 1")
    suspend fun getAssetWithDocuments(assetId: String): AssetWithDocuments?

    @Query("SELECT * FROM assets ORDER BY updatedAtMillis DESC")
    suspend fun getAllAssetsSnapshot(): List<AssetEntity>

    @Query("SELECT DISTINCT name FROM assets WHERE name != '' ORDER BY updatedAtMillis DESC")
    suspend fun getDistinctNames(): List<String>

    @Query("SELECT DISTINCT brand FROM assets WHERE brand != '' ORDER BY updatedAtMillis DESC")
    suspend fun getDistinctBrands(): List<String>

    @Query(
        """
        SELECT * FROM assets
        WHERE warrantyExpiryMillis IS NOT NULL
          AND warrantyExpiryMillis <= :cutoffMillis
        ORDER BY warrantyExpiryMillis ASC
        """
    )
    suspend fun getAssetsWithWarrantyUpTo(cutoffMillis: Long): List<AssetEntity>

    @Query(
        """
        SELECT * FROM assets
        WHERE expiryDateEpochDay IS NOT NULL
          AND expiryDateEpochDay <= :cutoffEpochDay
          AND isArchived = 0
        ORDER BY expiryDateEpochDay ASC
        """
    )
    suspend fun getAssetsWithExpiryUpTo(cutoffEpochDay: Long): List<AssetEntity>

    @Query(
        """
        SELECT * FROM assets
        WHERE expiryDateEpochDay IS NOT NULL
          AND isArchived = 0
        ORDER BY expiryDateEpochDay ASC
        """
    )
    suspend fun getAllProductsWithExpirySnapshot(): List<AssetEntity>

    @Upsert
    suspend fun upsertAsset(asset: AssetEntity)

    @Upsert
    suspend fun upsertAssets(assets: List<AssetEntity>)

    @Update
    suspend fun updateAsset(asset: AssetEntity)

    @Query("DELETE FROM assets WHERE id = :assetId")
    suspend fun deleteAssetById(assetId: String)

    @Query("DELETE FROM assets WHERE id IN (:assetIds)")
    suspend fun deleteAssetsByIds(assetIds: List<String>)

    @Query("DELETE FROM assets")
    suspend fun deleteAllAssets()
}
