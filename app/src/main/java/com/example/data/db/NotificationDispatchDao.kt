package com.example.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert

@Dao
interface NotificationDispatchDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDispatch(dispatch: NotificationDispatchEntity): Long

    @Update
    suspend fun updateDispatch(dispatch: NotificationDispatchEntity)

    @Upsert
    suspend fun upsertDispatch(dispatch: NotificationDispatchEntity): Long

    @Transaction
    suspend fun acquireClaim(
        itemId: String,
        stage: String,
        triggerEpochDay: Long,
        nowMillis: Long,
        leaseDurationMillis: Long
    ): NotificationDispatchEntity? {
        val existing = getDispatch(itemId, stage, triggerEpochDay)
        if (existing != null) {
            if (existing.status == "DELIVERED") {
                return null // Already delivered
            }
            if (existing.status == "CLAIMED" && (nowMillis - existing.lastAttemptAtMillis < leaseDurationMillis)) {
                return null // Active unexpired lease held by another worker
            }
            // Expired lease or retry after permission denial/missed: acquire claim
            val updated = existing.copy(
                status = "CLAIMED",
                lastAttemptAtMillis = nowMillis
            )
            updateDispatch(updated)
            return updated
        } else {
            // New entry: attempt atomic insert
            val newEntity = NotificationDispatchEntity(
                itemId = itemId,
                stage = stage,
                triggerEpochDay = triggerEpochDay,
                status = "CLAIMED",
                lastAttemptAtMillis = nowMillis,
                deliveredAtMillis = null,
                dispatchedAtMillis = nowMillis
            )
            val rowId = insertDispatch(newEntity)
            if (rowId != -1L) {
                return newEntity.copy(id = rowId)
            } else {
                // Concurrent insert occurred; re-check inside transaction
                val concurrent = getDispatch(itemId, stage, triggerEpochDay)
                return if (concurrent != null && concurrent.status != "DELIVERED" &&
                    (concurrent.status != "CLAIMED" || nowMillis - concurrent.lastAttemptAtMillis >= leaseDurationMillis)) {
                    val reacquired = concurrent.copy(status = "CLAIMED", lastAttemptAtMillis = nowMillis)
                    updateDispatch(reacquired)
                    reacquired
                } else {
                    null
                }
            }
        }
    }

    @Query(
        """
        SELECT COUNT(*) FROM notification_dispatches
        WHERE (status = 'DELIVERED' AND deliveredAtMillis >= :sinceMillis)
           OR (status = 'CLAIMED' AND (:nowMillis - lastAttemptAtMillis < :leaseDurationMillis))
        """
    )
    suspend fun countActiveOrDeliveredSince(sinceMillis: Long, nowMillis: Long, leaseDurationMillis: Long): Int

    @Transaction
    suspend fun acquireRecoveryClaim(
        itemId: String,
        stage: String,
        triggerEpochDay: Long,
        nowMillis: Long,
        leaseDurationMillis: Long,
        startOfDayMillis: Long,
        maxGlobalLimit: Int = 5
    ): NotificationDispatchEntity? {
        val currentCount = countActiveOrDeliveredSince(
            sinceMillis = startOfDayMillis,
            nowMillis = nowMillis,
            leaseDurationMillis = leaseDurationMillis
        )
        if (currentCount >= maxGlobalLimit) {
            val existing = getDispatch(itemId, stage, triggerEpochDay)
            if (existing == null) {
                // Explicitly record that this reminder was suppressed by the daily notification cap
                upsertDispatch(
                    NotificationDispatchEntity(
                        itemId = itemId,
                        stage = stage,
                        triggerEpochDay = triggerEpochDay,
                        status = "CAP_EXCEEDED",
                        lastAttemptAtMillis = nowMillis,
                        deliveredAtMillis = null,
                        dispatchedAtMillis = nowMillis
                    )
                )
            } else if (existing.status != "DELIVERED" && existing.status != "CAP_EXCEEDED") {
                upsertDispatch(
                    existing.copy(
                        status = "CAP_EXCEEDED",
                        lastAttemptAtMillis = nowMillis
                    )
                )
            }
            return null // Global combined recovery cap reached
        }
        return acquireClaim(
            itemId = itemId,
            stage = stage,
            triggerEpochDay = triggerEpochDay,
            nowMillis = nowMillis,
            leaseDurationMillis = leaseDurationMillis
        )
    }

    @Query(
        """
        SELECT * FROM notification_dispatches
        WHERE itemId = :itemId AND stage = :stage AND triggerEpochDay = :triggerEpochDay
        LIMIT 1
        """
    )
    suspend fun getDispatch(itemId: String, stage: String, triggerEpochDay: Long): NotificationDispatchEntity?

    @Query(
        """
        SELECT COUNT(*) FROM notification_dispatches
        WHERE itemId = :itemId AND stage = :stage AND triggerEpochDay = :triggerEpochDay AND status = 'DELIVERED'
        """
    )
    suspend fun countDeliveredDispatch(itemId: String, stage: String, triggerEpochDay: Long): Int

    suspend fun isDelivered(itemId: String, stage: String, triggerEpochDay: Long): Boolean {
        return countDeliveredDispatch(itemId, stage, triggerEpochDay) > 0
    }

    @Query(
        """
        SELECT COUNT(*) FROM notification_dispatches
        WHERE itemId = :itemId AND stage = :stage AND triggerEpochDay = :triggerEpochDay
        """
    )
    suspend fun countDispatch(itemId: String, stage: String, triggerEpochDay: Long): Int

    suspend fun hasDispatch(itemId: String, stage: String, triggerEpochDay: Long): Boolean {
        return countDispatch(itemId, stage, triggerEpochDay) > 0
    }

    @Query("SELECT * FROM notification_dispatches WHERE itemId = :itemId")
    suspend fun getDispatchesForItem(itemId: String): List<NotificationDispatchEntity>

    @Query("DELETE FROM notification_dispatches WHERE itemId = :itemId")
    suspend fun deleteDispatchesForItem(itemId: String)

    @Query("DELETE FROM notification_dispatches WHERE itemId = :itemId AND stage NOT LIKE 'WARRANTY_%'")
    suspend fun deleteExpiryDispatchesForItem(itemId: String)

    @Query("DELETE FROM notification_dispatches WHERE itemId = :itemId AND stage LIKE 'WARRANTY_%'")
    suspend fun deleteWarrantyDispatchesForItem(itemId: String)

    @Query(
        """
        DELETE FROM notification_dispatches
        WHERE itemId = :itemId AND triggerEpochDay != :currentTriggerEpochDay
        """
    )
    suspend fun pruneOutdatedDispatchesForItem(itemId: String, currentTriggerEpochDay: Long)

    @Query("DELETE FROM notification_dispatches")
    suspend fun clearAllDispatches()
}
