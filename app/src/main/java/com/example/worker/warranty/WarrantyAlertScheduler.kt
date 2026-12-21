package com.example.worker.warranty

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.example.data.db.AssetEntity
import com.example.data.prefs.KeepwiseSettingsState
import com.example.worker.NotificationDeliveryPolicy
import com.example.worker.awaitConfirmed
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

class WarrantyAlertScheduler(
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
        settings: KeepwiseSettingsState? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
        nowOverride: ZonedDateTime? = null
    ) {
        enqueueRemindersForAssetOperations(
            asset = asset,
            settings = settings,
            zoneId = zoneId,
            nowOverride = nowOverride
        )
    }

    suspend fun scheduleRemindersForAssetAndAwait(
        asset: AssetEntity,
        settings: KeepwiseSettingsState? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
        nowOverride: ZonedDateTime? = null
    ) {
        val operations = enqueueRemindersForAssetOperations(
            asset = asset,
            settings = settings,
            zoneId = zoneId,
            nowOverride = nowOverride
        )
        for (operation in operations) {
            operation.awaitConfirmed()
        }
    }

    private fun enqueueRemindersForAssetOperations(
        asset: AssetEntity,
        settings: KeepwiseSettingsState? = null,
        zoneId: ZoneId = ZoneId.systemDefault(),
        nowOverride: ZonedDateTime? = null
    ): List<Operation> {
        val operations = mutableListOf<Operation>()
        val warrantyExpiryMillis = asset.warrantyExpiryMillis ?: return operations
        if (asset.isArchived) {
            return cancelRemindersForAssetOperations(asset.id)
        }

        if (settings != null && !settings.warrantyAlertsEnabled) {
            return cancelRemindersForAssetOperations(asset.id)
        }

        val now = nowOverride ?: ZonedDateTime.now(zoneId)
        val warrantyLocalDate = Instant.ofEpochMilli(warrantyExpiryMillis).atZone(zoneId).toLocalDate()

        for (stage in WarrantyNotificationStage.values()) {
            if (settings != null) {
                val stageEnabled = when (stage) {
                    WarrantyNotificationStage.WARRANTY_THIRTY_DAYS -> settings.warrantyStage30Days
                    WarrantyNotificationStage.WARRANTY_FOURTEEN_DAYS -> settings.warrantyStage14Days
                    WarrantyNotificationStage.WARRANTY_SEVEN_DAYS -> settings.warrantyStage7Days
                }
                if (!stageEnabled) {
                    operations += cancelUniqueWorkHandler(getWorkName(asset.id, stage))
                    continue
                }
            }

            val targetLocalDate = warrantyLocalDate.minusDays(stage.daysBefore)
            val triggerEpochDay = targetLocalDate.toEpochDay()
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
            scheduleRemindersForAsset(asset, settings)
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
        for (stage in WarrantyNotificationStage.values()) {
            operations += cancelUniqueWorkHandler(getWorkName(assetId, stage))
        }
        return operations
    }

    fun cancelAllWarrantyReminders() {
        cancelAllByTagHandler(TAG_WARRANTY_WORK)
    }

    companion object {
        const val TARGET_HOUR = 9
        const val TARGET_MINUTE = 0
        const val EVENING_CUTOFF_HOUR = 21
        const val TAG_WARRANTY_WORK = "keepwise_warranty_work"

        fun getWorkName(assetId: String, stage: WarrantyNotificationStage): String {
            return "keepwise_warranty_${assetId}_${stage.stageKey}"
        }

        fun getAssetTag(assetId: String): String {
            return "keepwise_asset_$assetId"
        }

        internal fun buildStageWorkRequest(
            assetId: String,
            stage: WarrantyNotificationStage,
            triggerEpochDay: Long,
            scheduledDeliveryEpochDay: Long = triggerEpochDay,
            delayMillis: Long
        ): OneTimeWorkRequest {
            val data = workDataOf(
                WarrantyNotificationWorker.KEY_ASSET_ID to assetId,
                WarrantyNotificationWorker.KEY_STAGE to stage.stageKey,
                WarrantyNotificationWorker.KEY_TRIGGER_EPOCH_DAY to triggerEpochDay,
                WarrantyNotificationWorker.KEY_DELIVERY_EPOCH_DAY to scheduledDeliveryEpochDay
            )

            return OneTimeWorkRequestBuilder<WarrantyNotificationWorker>()
                .setInitialDelay(maxOf(0L, delayMillis), TimeUnit.MILLISECONDS)
                .setInputData(data)
                .addTag(TAG_WARRANTY_WORK)
                .addTag(getAssetTag(assetId))
                .addTag(NotificationDeliveryPolicy.getDeliveryDayTag(scheduledDeliveryEpochDay))
                .build()
        }

        fun enqueueStageWork(
            context: Context,
            assetId: String,
            stage: WarrantyNotificationStage,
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
    }
}
