package com.example.worker.expiry

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.example.data.db.AssetEntity
import com.example.data.db.NotificationDispatchDao
import com.example.data.prefs.KeepwiseSettingsState
import com.example.worker.NotificationDeliveryPolicy
import com.example.worker.awaitConfirmed
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

class ExpiryAlertScheduler(
    private val context: Context,
    private val enqueueWorkHandler: (String, ExistingWorkPolicy, OneTimeWorkRequest) -> Operation = { workName, policy, request ->
        WorkManager.getInstance(context).enqueueUniqueWork(workName, policy, request)
    },
    private val cancelUniqueWorkHandler: (String) -> Operation = { workName ->
        WorkManager.getInstance(context).cancelUniqueWork(workName)
    },
    private val cancelAllByTagHandler: (String) -> Operation = { tag ->
        WorkManager.getInstance(context).cancelAllWorkByTag(tag)
    }
) {

    fun scheduleRemindersForAsset(
        asset: AssetEntity,
        dispatchDao: NotificationDispatchDao? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
        settings: KeepwiseSettingsState? = null,
        nowOverride: ZonedDateTime? = null
    ) {
        enqueueRemindersForAssetOperations(
            asset = asset,
            dispatchDao = dispatchDao,
            zoneId = zoneId,
            settings = settings,
            nowOverride = nowOverride
        )
    }

    suspend fun scheduleRemindersForAssetAndAwait(
        asset: AssetEntity,
        dispatchDao: NotificationDispatchDao? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
        settings: KeepwiseSettingsState? = null,
        nowOverride: ZonedDateTime? = null
    ) {
        val operations = enqueueRemindersForAssetOperations(
            asset = asset,
            dispatchDao = dispatchDao,
            zoneId = zoneId,
            settings = settings,
            nowOverride = nowOverride
        )
        for (operation in operations) {
            operation.awaitConfirmed()
        }
    }

    private fun enqueueRemindersForAssetOperations(
        asset: AssetEntity,
        dispatchDao: NotificationDispatchDao? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
        settings: KeepwiseSettingsState? = null,
        nowOverride: ZonedDateTime? = null
    ): List<Operation> {
        val operations = mutableListOf<Operation>()
        val expiryEpochDay = asset.expiryDateEpochDay ?: return operations
        if (asset.isArchived) {
            return cancelRemindersForAssetOperations(asset.id)
        }

        // If settings provided and master switch disabled, cancel and skip
        if (settings != null && !settings.expiryAlertsEnabled) {
            return cancelRemindersForAssetOperations(asset.id)
        }

        val now = nowOverride ?: ZonedDateTime.now(zoneId)

        for (stage in ExpiryNotificationStage.values()) {
            if (settings != null) {
                val stageEnabled = when (stage) {
                    ExpiryNotificationStage.THIRTY_DAYS -> settings.expiryStage30Days
                    ExpiryNotificationStage.FOURTEEN_DAYS -> settings.expiryStage14Days
                    ExpiryNotificationStage.SEVEN_DAYS -> settings.expiryStage7Days
                    ExpiryNotificationStage.THREE_DAYS -> settings.expiryStage3Days
                    ExpiryNotificationStage.EXPIRY_DAY -> settings.expiryStage0Day
                }
                if (!stageEnabled) {
                    operations += cancelUniqueWorkHandler(getWorkName(asset.id, stage))
                    continue
                }
            }

            val triggerEpochDay = expiryEpochDay - stage.daysBefore
            val plan = NotificationDeliveryPolicy.computeSchedulePlan(now, triggerEpochDay)
            if (plan == null) {
                operations += cancelUniqueWorkHandler(getWorkName(asset.id, stage))
                continue
            }

            val request = buildStageWorkRequest(
                assetId = asset.id,
                stage = stage,
                triggerEpochDay = plan.triggerEpochDay,
                scheduledDeliveryEpochDay = plan.scheduledDeliveryEpochDay,
                delayMillis = plan.delayMillis
            )
            operations += enqueueWorkHandler(
                getWorkName(asset.id, stage),
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
        return operations
    }

    fun scheduleRemindersForAllAssets(assets: List<AssetEntity>, settings: KeepwiseSettingsState? = null) {
        for (asset in assets) {
            scheduleRemindersForAsset(asset = asset, settings = settings)
        }
    }

    fun cancelRemindersForAsset(assetId: String) {
        cancelRemindersForAssetOperations(assetId)
    }

    suspend fun cancelRemindersForAssetAndAwait(assetId: String) {
        for (operation in cancelRemindersForAssetOperations(assetId)) {
            operation.awaitConfirmed()
        }
    }

    private fun cancelRemindersForAssetOperations(assetId: String): List<Operation> {
        val operations = mutableListOf<Operation>()
        for (stage in ExpiryNotificationStage.values()) {
            operations += cancelUniqueWorkHandler(getWorkName(assetId, stage))
        }
        operations += cancelAllByTagHandler(getAssetTag(assetId))
        return operations
    }

    fun cancelAllExpiryReminders() {
        cancelAllByTagHandler(TAG_EXPIRY_WORK)
    }

    fun schedulePeriodicReconciliation() {
        val request = PeriodicWorkRequestBuilder<ExpiryReconciliationWorker>(12, TimeUnit.HOURS)
            .addTag(TAG_RECONCILIATION_WORK)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_PERIODIC_RECONCILIATION,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    companion object {
        const val TARGET_HOUR = 9
        const val TARGET_MINUTE = 0
        const val EVENING_CUTOFF_HOUR = 21
        const val TAG_EXPIRY_WORK = "keepwise_expiry_work"
        const val TAG_RECONCILIATION_WORK = "keepwise_reconciliation"
        const val UNIQUE_PERIODIC_RECONCILIATION = "keepwise_periodic_reconciliation"
        const val UNIQUE_IMMEDIATE_RECONCILIATION = "keepwise_immediate_reconciliation"

        fun getWorkName(assetId: String, stage: ExpiryNotificationStage): String {
            return "keepwise_expiry_${assetId}_${stage.stageKey}"
        }

        fun getAssetTag(assetId: String): String {
            return "keepwise_asset_$assetId"
        }

        internal fun buildStageWorkRequest(
            assetId: String,
            stage: ExpiryNotificationStage,
            triggerEpochDay: Long,
            scheduledDeliveryEpochDay: Long = triggerEpochDay,
            delayMillis: Long
        ): OneTimeWorkRequest {
            val data = workDataOf(
                ExpiryNotificationWorker.KEY_ASSET_ID to assetId,
                ExpiryNotificationWorker.KEY_STAGE to stage.stageKey,
                ExpiryNotificationWorker.KEY_TRIGGER_EPOCH_DAY to triggerEpochDay,
                ExpiryNotificationWorker.KEY_DELIVERY_EPOCH_DAY to scheduledDeliveryEpochDay
            )

            return OneTimeWorkRequestBuilder<ExpiryNotificationWorker>()
                .setInitialDelay(maxOf(0L, delayMillis), TimeUnit.MILLISECONDS)
                .setInputData(data)
                .addTag(TAG_EXPIRY_WORK)
                .addTag(getAssetTag(assetId))
                .addTag(NotificationDeliveryPolicy.getDeliveryDayTag(scheduledDeliveryEpochDay))
                .build()
        }

        fun enqueueStageWork(
            context: Context,
            assetId: String,
            stage: ExpiryNotificationStage,
            triggerEpochDay: Long,
            scheduledDeliveryEpochDay: Long = triggerEpochDay,
            delayMillis: Long,
            existingWorkPolicy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE
        ): Operation {
            val request = buildStageWorkRequest(
                assetId = assetId,
                stage = stage,
                triggerEpochDay = triggerEpochDay,
                scheduledDeliveryEpochDay = scheduledDeliveryEpochDay,
                delayMillis = delayMillis
            )

            return WorkManager.getInstance(context).enqueueUniqueWork(
                getWorkName(assetId, stage),
                existingWorkPolicy,
                request
            )
        }

        fun enqueueReconciliation(context: Context) {
            val request = OneTimeWorkRequestBuilder<ExpiryReconciliationWorker>()
                .addTag(TAG_RECONCILIATION_WORK)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_IMMEDIATE_RECONCILIATION,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
