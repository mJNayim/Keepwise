package com.example.worker.expiry

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.KeepwiseApplication
import com.example.data.db.KeepwiseDatabase
import com.example.data.db.NotificationDispatchDao
import com.example.data.prefs.KeepwiseSettingsState
import com.example.worker.NotificationDeliveryPolicy
import com.example.worker.awaitConfirmed
import com.example.worker.warranty.WarrantyAlertScheduler
import com.example.worker.warranty.WarrantyNotificationStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class ExpiryReconciliationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? KeepwiseApplication ?: return Result.success()
        app.ensureBackgroundSchedulingInitialized()
        val container = app.container
        container.cloudBackupManager.reconcileOnStartup(container.repository)
        val database = container.getDatabase()
        val settings = container.preferences.getSnapshot()

        reconcile(
            context = applicationContext,
            database = database,
            settings = settings,
            nowZoned = ZonedDateTime.now(ZoneId.systemDefault())
        )
        return Result.success()
    }

    companion object {
        /**
         * Reconciles WorkManager reminder schedules and dispatch ledger states without ever
         * posting notifications directly. Any missed reminders eligible for bounded +1 recovery
         * are scheduled for the next permitted 09:00 AM local window.
         */
        suspend fun reconcile(
            context: Context,
            database: KeepwiseDatabase,
            settings: KeepwiseSettingsState,
            nowZoned: ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault())
        ) {
            val assetDao = database.assetDao()
            val dispatchDao = database.notificationDispatchDao()
            val workManager = WorkManager.getInstance(context)
            val expiryScheduler = ExpiryAlertScheduler(context)
            val warrantyScheduler = WarrantyAlertScheduler(context)
            val todayEpochDay = nowZoned.toLocalDate().toEpochDay()

            val assets = assetDao.getAllAssetsSnapshot()

            for (asset in assets) {
                if (asset.isArchived) {
                    expiryScheduler.cancelRemindersForAsset(asset.id)
                    warrantyScheduler.cancelRemindersForAsset(asset.id)
                    continue
                }

                // 1. Reconcile Product Expiry Reminders
                val expiryEpochDay = asset.expiryDateEpochDay
                if (expiryEpochDay == null || !settings.expiryAlertsEnabled) {
                    expiryScheduler.cancelRemindersForAsset(asset.id)
                } else {
                    for (stage in ExpiryNotificationStage.values()) {
                        val stageEnabled = when (stage) {
                            ExpiryNotificationStage.THIRTY_DAYS -> settings.expiryStage30Days
                            ExpiryNotificationStage.FOURTEEN_DAYS -> settings.expiryStage14Days
                            ExpiryNotificationStage.SEVEN_DAYS -> settings.expiryStage7Days
                            ExpiryNotificationStage.THREE_DAYS -> settings.expiryStage3Days
                            ExpiryNotificationStage.EXPIRY_DAY -> settings.expiryStage0Day
                        }
                        val workName = ExpiryAlertScheduler.getWorkName(asset.id, stage)
                        if (!stageEnabled) {
                            workManager.cancelUniqueWork(workName)
                            continue
                        }

                        val triggerEpochDay = expiryEpochDay - stage.daysBefore
                        applyReconciliationDecision(
                            context = context,
                            workManager = workManager,
                            dispatchDao = dispatchDao,
                            itemId = asset.id,
                            stageKey = stage.stageKey,
                            workName = workName,
                            triggerEpochDay = triggerEpochDay,
                            todayEpochDay = todayEpochDay,
                            nowZoned = nowZoned
                        ) { plan ->
                            ExpiryAlertScheduler.enqueueStageWork(
                                context = context,
                                assetId = asset.id,
                                stage = stage,
                                triggerEpochDay = plan.triggerEpochDay,
                                scheduledDeliveryEpochDay = plan.scheduledDeliveryEpochDay,
                                delayMillis = plan.delayMillis,
                                existingWorkPolicy = ExistingWorkPolicy.REPLACE
                            )
                        }
                    }
                }

                // 2. Reconcile Warranty Reminders (calendar-date arithmetic in local timezone)
                val warrantyMillis = asset.warrantyExpiryMillis
                if (warrantyMillis == null || !settings.warrantyAlertsEnabled) {
                    warrantyScheduler.cancelRemindersForAsset(asset.id)
                } else {
                    val warrantyLocalDate = Instant.ofEpochMilli(warrantyMillis)
                        .atZone(nowZoned.zone)
                        .toLocalDate()
                    for (stage in WarrantyNotificationStage.values()) {
                        val stageEnabled = when (stage) {
                            WarrantyNotificationStage.WARRANTY_THIRTY_DAYS -> settings.warrantyStage30Days
                            WarrantyNotificationStage.WARRANTY_FOURTEEN_DAYS -> settings.warrantyStage14Days
                            WarrantyNotificationStage.WARRANTY_SEVEN_DAYS -> settings.warrantyStage7Days
                        }
                        val workName = WarrantyAlertScheduler.getWorkName(asset.id, stage)
                        if (!stageEnabled) {
                            workManager.cancelUniqueWork(workName)
                            continue
                        }

                        val triggerEpochDay = warrantyLocalDate.minusDays(stage.daysBefore).toEpochDay()
                        applyReconciliationDecision(
                            context = context,
                            workManager = workManager,
                            dispatchDao = dispatchDao,
                            itemId = asset.id,
                            stageKey = stage.stageKey,
                            workName = workName,
                            triggerEpochDay = triggerEpochDay,
                            todayEpochDay = todayEpochDay,
                            nowZoned = nowZoned
                        ) { plan ->
                            WarrantyAlertScheduler.enqueueStageWork(
                                context = context,
                                assetId = asset.id,
                                stage = stage,
                                triggerEpochDay = plan.triggerEpochDay,
                                scheduledDeliveryEpochDay = plan.scheduledDeliveryEpochDay,
                                delayMillis = plan.delayMillis,
                                existingWorkPolicy = ExistingWorkPolicy.REPLACE
                            )
                        }
                    }
                }
            }
        }

        private suspend fun applyReconciliationDecision(
            context: Context,
            workManager: WorkManager,
            dispatchDao: NotificationDispatchDao,
            itemId: String,
            stageKey: String,
            workName: String,
            triggerEpochDay: Long,
            todayEpochDay: Long,
            nowZoned: ZonedDateTime,
            enqueue: (NotificationDeliveryPolicy.SchedulePlan) -> Operation
        ) {
            val existingStatus = dispatchDao.getDispatch(itemId, stageKey, triggerEpochDay)?.status
            val hasActiveWorkForToday = NotificationDeliveryPolicy.hasActiveWorkForDay(
                context = context,
                uniqueWorkName = workName,
                deliveryEpochDay = todayEpochDay
            )

            when (
                val decision = NotificationDeliveryPolicy.evaluateReconciliationAction(
                    now = nowZoned,
                    triggerEpochDay = triggerEpochDay,
                    existingStatus = existingStatus,
                    hasActiveWorkForToday = hasActiveWorkForToday
                )
            ) {
                NotificationDeliveryPolicy.ReconciliationDecision.CancelOnly -> {
                    workManager.cancelUniqueWork(workName)
                }
                NotificationDeliveryPolicy.ReconciliationDecision.MarkMissedAndCancel -> {
                    NotificationDeliveryPolicy.markMissedIfUnfinalized(
                        dispatchDao = dispatchDao,
                        itemId = itemId,
                        stageKey = stageKey,
                        triggerEpochDay = triggerEpochDay
                    )
                    workManager.cancelUniqueWork(workName)
                }
                NotificationDeliveryPolicy.ReconciliationDecision.KeepExisting -> Unit
                is NotificationDeliveryPolicy.ReconciliationDecision.Schedule -> {
                    enqueue(decision.plan).awaitConfirmed()
                }
            }
        }
    }
}
