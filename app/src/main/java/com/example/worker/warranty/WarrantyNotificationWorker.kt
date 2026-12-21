package com.example.worker.warranty

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.KeepwiseApplication
import com.example.worker.NotificationDeliveryPolicy
import com.example.worker.expiry.ExpiryNotificationWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class WarrantyNotificationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val assetId = inputData.getString(KEY_ASSET_ID) ?: return Result.success()
        val stageKey = inputData.getString(KEY_STAGE) ?: return Result.success()
        val triggerEpochDay = inputData.getLong(KEY_TRIGGER_EPOCH_DAY, -1L)
        if (triggerEpochDay == -1L) return Result.success()
        val scheduledDeliveryEpochDay = inputData.getLong(KEY_DELIVERY_EPOCH_DAY, triggerEpochDay)

        val stage = WarrantyNotificationStage.fromKey(stageKey) ?: return Result.success()

        val app = applicationContext as? KeepwiseApplication ?: return Result.success()
        val container = app.container
        val prefs = container.preferences.getSnapshot()

        // 1. Check if warranty alerts master switch is enabled
        if (!prefs.warrantyAlertsEnabled) {
            return Result.success()
        }

        // 2. Check if this specific stage is enabled
        val stageEnabled = when (stage) {
            WarrantyNotificationStage.WARRANTY_THIRTY_DAYS -> prefs.warrantyStage30Days
            WarrantyNotificationStage.WARRANTY_FOURTEEN_DAYS -> prefs.warrantyStage14Days
            WarrantyNotificationStage.WARRANTY_SEVEN_DAYS -> prefs.warrantyStage7Days
        }
        if (!stageEnabled) {
            return Result.success()
        }

        val database = container.databaseProvider.getDatabase()
        val assetDao = database.assetDao()
        val dispatchDao = database.notificationDispatchDao()

        // 3. Safety check: does item exist and not archived?
        val assetWithDocs = assetDao.getAssetWithDocuments(assetId) ?: return Result.success()
        val asset = assetWithDocs.asset
        if (asset.isArchived) return Result.success()

        // 4. Safety check: does item still have warrantyExpiryMillis and does target date match?
        val warrantyExpiryMillis = asset.warrantyExpiryMillis ?: return Result.success()
        val zoneId = ZoneId.systemDefault()
        val warrantyLocalDate = Instant.ofEpochMilli(warrantyExpiryMillis).atZone(zoneId).toLocalDate()
        val expectedTriggerDay = warrantyLocalDate.minusDays(stage.daysBefore).toEpochDay()

        if (expectedTriggerDay != triggerEpochDay) {
            // Warranty date was modified since scheduled; discard stale trigger
            return Result.success()
        }

        // 5. Skip if ledger entry is already finalized (DELIVERED, MISSED, CAP_EXCEEDED)
        val existingDispatch = dispatchDao.getDispatch(assetId, stage.stageKey, triggerEpochDay)
        if (existingDispatch != null &&
            (existingDispatch.status == "DELIVERED" ||
                existingDispatch.status == "MISSED" ||
                existingDispatch.status == "CAP_EXCEEDED")
        ) {
            return Result.success()
        }

        // 6. Enforce local [09:00, 21:00) delivery window (handles early wakes, retries after 21:00, and stale days)
        val nowZoned = ZonedDateTime.now(zoneId)
        when (
            val decision = NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(
                now = nowZoned,
                triggerEpochDay = triggerEpochDay,
                scheduledDeliveryEpochDay = scheduledDeliveryEpochDay
            )
        ) {
            is NotificationDeliveryPolicy.WorkerWindowDecision.DeferUntil -> {
                val workName = WarrantyAlertScheduler.getWorkName(assetId, stage)
                if (!NotificationDeliveryPolicy.hasPendingFutureWorkForDay(
                        context = applicationContext,
                        uniqueWorkName = workName,
                        deliveryEpochDay = decision.scheduledDeliveryEpochDay
                    )
                ) {
                    // APPEND_OR_REPLACE chains replacement as child of current worker and never cancels us mid-flight
                    val operation = WarrantyAlertScheduler.enqueueStageWork(
                        context = applicationContext,
                        assetId = assetId,
                        stage = stage,
                        triggerEpochDay = triggerEpochDay,
                        scheduledDeliveryEpochDay = decision.scheduledDeliveryEpochDay,
                        delayMillis = decision.delayMillis,
                        existingWorkPolicy = androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE
                    )
                    withContext(Dispatchers.IO) {
                        operation.result.get()
                    }
                }
                return Result.success()
            }
            NotificationDeliveryPolicy.WorkerWindowDecision.MarkMissedAndSkip -> {
                NotificationDeliveryPolicy.markMissedIfUnfinalized(
                    dispatchDao = dispatchDao,
                    itemId = assetId,
                    stageKey = stage.stageKey,
                    triggerEpochDay = triggerEpochDay
                )
                return Result.success()
            }
            NotificationDeliveryPolicy.WorkerWindowDecision.DeliverNow -> Unit
        }

        // 6. Atomically acquire recovery claim lease
        val now = System.currentTimeMillis()
        val todayLocalDate = nowZoned.toLocalDate()
        val startOfDayMillis = todayLocalDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val claim = dispatchDao.acquireRecoveryClaim(
            itemId = assetId,
            stage = stage.stageKey,
            triggerEpochDay = triggerEpochDay,
            nowMillis = now,
            leaseDurationMillis = ExpiryNotificationWorker.CLAIM_LEASE_DURATION_MS,
            startOfDayMillis = startOfDayMillis,
            maxGlobalLimit = 5
        ) ?: return Result.success() // Already delivered, actively claimed, or global recovery cap reached

        // 6. Check notification permission & channel
        if (!WarrantyNotificationHelper.hasNotificationPermission(applicationContext) ||
            !WarrantyNotificationHelper.isChannelEnabled(applicationContext)
        ) {
            dispatchDao.upsertDispatch(
                claim.copy(
                    status = "PERMISSION_DENIED",
                    lastAttemptAtMillis = now
                )
            )
            return Result.success()
        }

        // 7. Post notification with deterministic tag and ID
        val tag = WarrantyNotificationHelper.getDeterministicTag(assetId, stage.stageKey)
        val posted = WarrantyNotificationHelper.postWarrantyNotification(
            context = applicationContext,
            asset = asset,
            stage = stage,
            tag = tag,
            notificationId = WarrantyNotificationHelper.DETERMINISTIC_NOTIFICATION_ID
        )

        if (!posted) {
            return Result.retry()
        }

        // 8. Mark DELIVERED only after post succeeds
        val deliveredNow = System.currentTimeMillis()
        dispatchDao.upsertDispatch(
            claim.copy(
                status = "DELIVERED",
                lastAttemptAtMillis = deliveredNow,
                deliveredAtMillis = deliveredNow,
                dispatchedAtMillis = deliveredNow
            )
        )

        return Result.success()
    }

    companion object {
        const val KEY_ASSET_ID = "key_asset_id"
        const val KEY_STAGE = "key_stage"
        const val KEY_TRIGGER_EPOCH_DAY = "key_trigger_epoch_day"
        const val KEY_DELIVERY_EPOCH_DAY = "key_delivery_epoch_day"
    }
}
