package com.example.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DocumentDao {
    @Query("SELECT * FROM documents WHERE assetId = :assetId ORDER BY addedAtMillis DESC")
    fun observeDocumentsForAsset(assetId: String): Flow<List<DocumentEntity>>

    @Query("SELECT * FROM documents WHERE assetId = :assetId")
    suspend fun getDocumentsForAsset(assetId: String): List<DocumentEntity>

    @Query("SELECT * FROM documents WHERE id = :documentId LIMIT 1")
    suspend fun getDocumentById(documentId: String): DocumentEntity?

    @Query("SELECT * FROM documents ORDER BY addedAtMillis DESC")
    suspend fun getAllDocumentsSnapshot(): List<DocumentEntity>

    @Query("SELECT COUNT(*) FROM documents WHERE sha256 = :sha256")
    suspend fun countBySha256(sha256: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDocument(document: DocumentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDocuments(documents: List<DocumentEntity>)

    @Query("DELETE FROM documents WHERE id = :documentId")
    suspend fun deleteDocumentById(documentId: String)

    @Query("DELETE FROM documents")
    suspend fun deleteAllDocuments()
}
