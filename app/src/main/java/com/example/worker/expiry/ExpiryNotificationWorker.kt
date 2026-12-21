package com.example.worker.expiry

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.KeepwiseApplication
import com.example.worker.NotificationDeliveryPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.time.ZonedDateTime

class ExpiryNotificationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val assetId = inputData.getString(KEY_ASSET_ID) ?: return Result.success()
        val stageKey = inputData.getString(KEY_STAGE) ?: return Result.success()
        val triggerEpochDay = inputData.getLong(KEY_TRIGGER_EPOCH_DAY, -1L)
        if (triggerEpochDay == -1L) return Result.success()
        val scheduledDeliveryEpochDay = inputData.getLong(KEY_DELIVERY_EPOCH_DAY, triggerEpochDay)

        val stage = ExpiryNotificationStage.fromKey(stageKey) ?: return Result.success()

        val app = applicationContext as? KeepwiseApplication ?: return Result.success()
        val container = app.container
        val prefs = container.preferences.getSnapshot()

        // 1. Check if expiry alerts master switch and specific stage are enabled
        if (!prefs.expiryAlertsEnabled) {
            return Result.success()
        }
        val stageEnabled = when (stage) {
            ExpiryNotificationStage.THIRTY_DAYS -> prefs.expiryStage30Days
            ExpiryNotificationStage.FOURTEEN_DAYS -> prefs.expiryStage14Days
            ExpiryNotificationStage.SEVEN_DAYS -> prefs.expiryStage7Days
            ExpiryNotificationStage.THREE_DAYS -> prefs.expiryStage3Days
            ExpiryNotificationStage.EXPIRY_DAY -> prefs.expiryStage0Day
        }
        if (!stageEnabled) {
            return Result.success()
        }

        val database = container.databaseProvider.getDatabase()
        val assetDao = database.assetDao()
        val dispatchDao = database.notificationDispatchDao()

        // 2. Safety check: does asset exist and not deleted/archived?
        val assetWithDocs = assetDao.getAssetWithDocuments(assetId) ?: return Result.success()
        val asset = assetWithDocs.asset
        if (asset.isArchived) return Result.success()

        // 3. Safety check: is expiry date still valid and matching expected trigger?
        val expiryEpochDay = asset.expiryDateEpochDay ?: return Result.success()
        val expectedTriggerDay = expiryEpochDay - stage.daysBefore
        if (expectedTriggerDay != triggerEpochDay) {
            // Expiry date was modified after this work was scheduled; discard stale trigger
            return Result.success()
        }

        // 4. Skip if ledger entry is already finalized (DELIVERED, MISSED, CAP_EXCEEDED)
        val existingDispatch = dispatchDao.getDispatch(assetId, stage.stageKey, triggerEpochDay)
        if (existingDispatch != null &&
            (existingDispatch.status == "DELIVERED" ||
                existingDispatch.status == "MISSED" ||
                existingDispatch.status == "CAP_EXCEEDED")
        ) {
            return Result.success()
        }

        // 5. Enforce local [09:00, 21:00) delivery window (handles early wakes, retries after 21:00, and stale days)
        val zoneId = ZoneId.systemDefault()
        val nowZoned = ZonedDateTime.now(zoneId)
        when (
            val decision = NotificationDeliveryPolicy.evaluateWorkerExecutionWindow(
                now = nowZoned,
                triggerEpochDay = triggerEpochDay,
                scheduledDeliveryEpochDay = scheduledDeliveryEpochDay
            )
        ) {
            is NotificationDeliveryPolicy.WorkerWindowDecision.DeferUntil -> {
                val workName = ExpiryAlertScheduler.getWorkName(assetId, stage)
                if (!NotificationDeliveryPolicy.hasPendingFutureWorkForDay(
                        context = applicationContext,
                        uniqueWorkName = workName,
                        deliveryEpochDay = decision.scheduledDeliveryEpochDay
                    )
                ) {
                    // APPEND_OR_REPLACE chains replacement as child of current worker and never cancels us mid-flight
                    val operation = ExpiryAlertScheduler.enqueueStageWork(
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

        // 5. Atomically acquire recovery claim lease
        val now = System.currentTimeMillis()
        val todayLocalDate = nowZoned.toLocalDate()
        val startOfDayMillis = todayLocalDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val claim = dispatchDao.acquireRecoveryClaim(
            itemId = assetId,
            stage = stage.stageKey,
            triggerEpochDay = triggerEpochDay,
            nowMillis = now,
            leaseDurationMillis = CLAIM_LEASE_DURATION_MS,
            startOfDayMillis = startOfDayMillis,
            maxGlobalLimit = 5
        ) ?: return Result.success() // Already delivered, active unexpired claim held by another worker, or global cap reached

        // 5. Check notification permission
        if (!ExpiryNotificationHelper.hasNotificationPermission(applicationContext)) {
            // Requirement C: Permission denied - do NOT mark as delivered!
            dispatchDao.upsertDispatch(
                claim.copy(
                    status = "PERMISSION_DENIED",
                    lastAttemptAtMillis = now
                )
            )
            return Result.success()
        }

        // 6. Post notification with deterministic tag and ID
        val tag = ExpiryNotificationHelper.getDeterministicTag(assetId, stage.stageKey)
        val posted = ExpiryNotificationHelper.postExpiryNotification(
            context = applicationContext,
            asset = asset,
            stage = stage,
            tag = tag,
            notificationId = ExpiryNotificationHelper.DETERMINISTIC_NOTIFICATION_ID
        )

        if (!posted) {
            // Failed to post, leave as CLAIMED (lease will expire) so recovery can retry
            return Result.retry()
        }

        // 7. Mark as DELIVERED only after successful post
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
        const val CLAIM_LEASE_DURATION_MS = 5 * 60 * 1000L // 5 minutes
    }
}
