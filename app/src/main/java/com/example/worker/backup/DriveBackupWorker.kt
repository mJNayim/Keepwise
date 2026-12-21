package com.example.worker.backup

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.KeepwiseApplication
import com.example.MainActivity
import com.example.R
import com.example.data.backup.drive.DriveAutoBackupFrequency
import com.example.data.backup.drive.DriveBackupErrorCode
import com.example.data.backup.drive.DriveBackupStage
import com.example.data.backup.drive.DriveBackupStepOutcome
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

class DriveBackupScheduler(private val context: Context) {

    fun scheduleAutoBackup(
        frequency: DriveAutoBackupFrequency = DriveAutoBackupFrequency.DAILY,
        backupOverMobileData: Boolean = false
    ) {
        when (frequency) {
            DriveAutoBackupFrequency.DAILY,
            DriveAutoBackupFrequency.WEEKLY,
            DriveAutoBackupFrequency.MONTHLY -> enqueueAutoBackup(
                frequency = frequency,
                backupOverMobileData = backupOverMobileData,
                policy = ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE
            )
            DriveAutoBackupFrequency.MANUAL_ONLY,
            DriveAutoBackupFrequency.OFF -> cancelAutoBackup()
        }
    }

    fun ensureAutoBackupScheduled(
        frequency: DriveAutoBackupFrequency = DriveAutoBackupFrequency.DAILY,
        backupOverMobileData: Boolean = false
    ) {
        when (frequency) {
            DriveAutoBackupFrequency.DAILY,
            DriveAutoBackupFrequency.WEEKLY,
            DriveAutoBackupFrequency.MONTHLY -> enqueueAutoBackup(
                frequency = frequency,
                backupOverMobileData = backupOverMobileData,
                policy = ExistingPeriodicWorkPolicy.KEEP
            )
            DriveAutoBackupFrequency.MANUAL_ONLY,
            DriveAutoBackupFrequency.OFF -> cancelAutoBackup()
        }
    }

    private fun enqueueAutoBackup(
        frequency: DriveAutoBackupFrequency,
        backupOverMobileData: Boolean,
        policy: ExistingPeriodicWorkPolicy
    ) {
        val repeatDays = when (frequency) {
            DriveAutoBackupFrequency.DAILY -> 1L
            DriveAutoBackupFrequency.WEEKLY -> 7L
            DriveAutoBackupFrequency.MONTHLY -> 30L
            DriveAutoBackupFrequency.MANUAL_ONLY,
            DriveAutoBackupFrequency.OFF -> return
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (backupOverMobileData) NetworkType.CONNECTED else NetworkType.UNMETERED)
            .setRequiresBatteryNotLow(true)
            .build()

        // Delay first periodic execution by one interval so changing frequency or network
        // preferences updates the WorkManager schedule without triggering an immediate backup.
        val request = PeriodicWorkRequestBuilder<DriveBackupWorker>(repeatDays, TimeUnit.DAYS)
            .setInitialDelay(repeatDays, TimeUnit.DAYS)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.MINUTES)
            .addTag(TAG_AUTO_BACKUP)
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_AUTO_BACKUP_WORK_NAME,
            policy,
            request
        )
    }

    fun enqueueManualBackupNow(
        operationId: String,
        backupOverMobileData: Boolean = false
    ) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (backupOverMobileData) NetworkType.CONNECTED else NetworkType.UNMETERED)
            .build()

        val request = OneTimeWorkRequestBuilder<DriveBackupWorker>()
            .setConstraints(constraints)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(
                workDataOf(
                    KEY_IS_MANUAL to true,
                    KEY_OPERATION_ID to operationId
                )
            )
            .addTag(TAG_MANUAL_BACKUP)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_MANUAL_BACKUP_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun getNextAutoBackupTimeMillis(): Long? {
        return runCatching {
            val infos = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(UNIQUE_AUTO_BACKUP_WORK_NAME)
                .get()
            infos.firstOrNull { it.state == WorkInfo.State.ENQUEUED }
                ?.nextScheduleTimeMillis
                ?.takeIf { it > 0L && it < Long.MAX_VALUE }
        }.getOrNull()
    }

    fun cancelAutoBackup() {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(UNIQUE_AUTO_BACKUP_WORK_NAME)
        wm.cancelAllWorkByTag(TAG_AUTO_BACKUP)
    }

    companion object {
        const val UNIQUE_AUTO_BACKUP_WORK_NAME = "keepwise_drive_auto_backup"
        const val UNIQUE_MANUAL_BACKUP_WORK_NAME = "keepwise_drive_manual_backup"
        const val TAG_AUTO_BACKUP = "keepwise_drive_auto_backup_tag"
        const val TAG_MANUAL_BACKUP = "keepwise_drive_manual_backup_tag"
        const val KEY_IS_MANUAL = "is_manual_backup"
        const val KEY_OPERATION_ID = "operation_id"
    }
}

object DriveBackupNotificationHelper {
    private const val RECONNECT_NOTIFICATION_ID = 2098
    private const val RECONNECT_NOTIFICATION_TAG = "keepwise_drive_reconnect"
    private const val PROGRESS_NOTIFICATION_ID = 2099
    private const val PROGRESS_NOTIFICATION_TAG = "keepwise_drive_progress"

    fun postBackupProgressNotification(context: Context, stageText: String) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        BackupReminderNotificationHelper.ensureChannel(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(BackupReminderNotificationHelper.EXTRA_OPEN_BACKUP_RESTORE, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            PROGRESS_NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, BackupReminderNotificationHelper.CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.drive_progress_notification_title))
            .setContentText(stageText)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context)
                .notify(PROGRESS_NOTIFICATION_TAG, PROGRESS_NOTIFICATION_ID, notification)
        }
    }

    fun cancelBackupProgressNotification(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.cancel(PROGRESS_NOTIFICATION_TAG, PROGRESS_NOTIFICATION_ID)
    }

    fun postReconnectNotification(context: Context) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        BackupReminderNotificationHelper.ensureChannel(context)

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(BackupReminderNotificationHelper.EXTRA_OPEN_BACKUP_RESTORE, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            RECONNECT_NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, BackupReminderNotificationHelper.CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.drive_reconnect_notification_title))
            .setContentText(context.getString(R.string.drive_reconnect_notification_body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()

        runCatching {
            NotificationManagerCompat.from(context)
                .notify(RECONNECT_NOTIFICATION_TAG, RECONNECT_NOTIFICATION_ID, notification)
        }
    }

    fun cancelReconnectNotification(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.cancel(RECONNECT_NOTIFICATION_TAG, RECONNECT_NOTIFICATION_ID)
    }
}

class DriveBackupWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = coroutineScope {
        val app = applicationContext as? KeepwiseApplication ?: return@coroutineScope Result.failure()
        app.ensureBackgroundSchedulingInitialized()

        val isManual = inputData.getBoolean(DriveBackupScheduler.KEY_IS_MANUAL, false)
        val opId = inputData.getString(DriveBackupScheduler.KEY_OPERATION_ID) ?: id.toString()
        val repo = app.container.driveBackupRepository

        val stageObserver = if (isManual) {
            launch {
                repo.backupProgressFlow.collectLatest { progress ->
                    if (progress.isRunning) {
                        val stageLabel = when (progress.stage) {
                            DriveBackupStage.PREPARING -> applicationContext.getString(R.string.backup_stage_preparing)
                            DriveBackupStage.CREATING_ARCHIVE -> applicationContext.getString(R.string.backup_stage_creating)
                            DriveBackupStage.UPLOADING -> applicationContext.getString(R.string.backup_stage_uploading)
                            DriveBackupStage.VERIFYING -> applicationContext.getString(R.string.backup_stage_verifying)
                            else -> applicationContext.getString(R.string.progress_backing_up_drive)
                        }
                        DriveBackupNotificationHelper.postBackupProgressNotification(applicationContext, stageLabel)
                    }
                }
            }
        } else null

        try {
            val outcome = if (isManual) {
                repo.performManualDriveBackup(operationId = opId)
            } else {
                repo.performBackgroundAutoBackup(operationId = opId)
            }
            repo.refreshNextScheduledBackupTime()
            return@coroutineScope when (outcome) {
                is DriveBackupStepOutcome.Success,
                is DriveBackupStepOutcome.Skipped -> {
                    DriveBackupNotificationHelper.cancelReconnectNotification(applicationContext)
                    Result.success()
                }
                is DriveBackupStepOutcome.RetryableFailure -> {
                    if (!isManual && runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()
                }
                is DriveBackupStepOutcome.NeedsReauth -> {
                    DriveBackupNotificationHelper.postReconnectNotification(applicationContext)
                    Result.failure()
                }
                is DriveBackupStepOutcome.Failed -> {
                    if (outcome.errorCode == DriveBackupErrorCode.AUTH_REQUIRED ||
                        outcome.errorCode == DriveBackupErrorCode.ACCOUNT_UNAVAILABLE
                    ) {
                        DriveBackupNotificationHelper.postReconnectNotification(applicationContext)
                    }
                    Result.failure()
                }
            }
        } finally {
            stageObserver?.cancel()
            if (isManual) {
                DriveBackupNotificationHelper.cancelBackupProgressNotification(applicationContext)
            }
        }
    }

    companion object {
        private const val MAX_RETRY_ATTEMPTS = 4
    }
}
