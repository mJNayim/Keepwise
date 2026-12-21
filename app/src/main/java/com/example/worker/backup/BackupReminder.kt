package com.example.worker.backup

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.MainActivity
import com.example.R
import com.example.data.prefs.BackupReminderFrequency
import com.example.data.prefs.KeepwisePreferences
import com.example.util.AppLocaleManager
import java.util.concurrent.TimeUnit

object BackupReminderNotificationHelper {
    const val CHANNEL_ID = "keepwise_backup_reminders"
    const val NOTIFICATION_ID = 2028
    const val EXTRA_OPEN_BACKUP_RESTORE = "open_backup_restore"

    fun ensureChannel(context: Context) {
        val localizedContext = AppLocaleManager.localizedContext(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                localizedContext.getString(R.string.notification_channel_backup_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = localizedContext.getString(R.string.notification_channel_backup_desc)
            }
            manager.createNotificationChannel(channel)
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return false
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun postReminderNotification(context: Context): Boolean {
        if (!hasNotificationPermission(context)) return false
        ensureChannel(context)
        val localizedContext = AppLocaleManager.localizedContext(context)

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_BACKUP_RESTORE, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(localizedContext.getString(R.string.backup_reminder_notif_title))
            .setContentText(localizedContext.getString(R.string.backup_reminder_notif_body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()

        return try {
            NotificationManagerCompat.from(context).notify("keepwise_backup_reminder", NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Throwable) {
            false
        }
    }
}

class BackupReminderWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val settings = KeepwisePreferences(applicationContext).getSnapshot()
        if (settings.backupReminderFrequency == BackupReminderFrequency.OFF) {
            return Result.success()
        }
        BackupReminderNotificationHelper.postReminderNotification(applicationContext)
        return Result.success()
    }
}

class BackupReminderScheduler(private val context: Context) {

    fun updateSchedule(frequency: BackupReminderFrequency) {
        val workManager = WorkManager.getInstance(context)
        when (frequency) {
            BackupReminderFrequency.OFF -> {
                workManager.cancelUniqueWork(UNIQUE_WORK_NAME)
            }
            BackupReminderFrequency.WEEKLY -> {
                enqueuePeriodic(workManager, intervalDays = 7L)
            }
            BackupReminderFrequency.MONTHLY -> {
                enqueuePeriodic(workManager, intervalDays = 30L)
            }
        }
    }

    private fun enqueuePeriodic(workManager: WorkManager, intervalDays: Long) {
        val request = PeriodicWorkRequestBuilder<BackupReminderWorker>(intervalDays, TimeUnit.DAYS)
            .setInitialDelay(intervalDays, TimeUnit.DAYS)
            .addTag(TAG_BACKUP_REMINDER)
            .build()
        workManager.enqueueUniquePeriodicWork(
            UNIQUE_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }

    companion object {
        const val UNIQUE_WORK_NAME = "keepwise_drive_backup_reminder"
        const val TAG_BACKUP_REMINDER = "keepwise_backup_reminder"
    }
}
