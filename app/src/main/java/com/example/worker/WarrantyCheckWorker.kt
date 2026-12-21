package com.example.worker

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
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.KeepwiseApplication
import com.example.MainActivity
import com.example.R
import com.example.data.db.AssetEntity
import com.example.domain.model.KeepwiseFormatters
import com.example.domain.model.WarrantyStatus
import java.util.concurrent.TimeUnit

data class WarrantyScanReport(
    val totalAssets: Int,
    val expiringSoon: List<AssetEntity>,
    val expiredRecently: List<AssetEntity>,
    val notificationPosted: Boolean
)

object WarrantyNotificationHelper {
    const val CHANNEL_ID = "home_vault_warranty_alerts"
    private const val NOTIFICATION_ID = 4102

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel_warranty_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.notification_channel_warranty_desc)
            }
            manager.createNotificationChannel(channel)
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun postWarrantyAlert(
        context: Context,
        expiringSoon: List<AssetEntity>,
        expiredRecently: List<AssetEntity>
    ): Boolean {
        if (expiringSoon.isEmpty() && expiredRecently.isEmpty()) return false
        if (!hasNotificationPermission(context)) return false

        ensureChannel(context)

        val title = when {
            expiringSoon.isNotEmpty() && expiredRecently.isNotEmpty() ->
                "${expiringSoon.size} expiring soon, ${expiredRecently.size} recently expired"
            expiringSoon.size == 1 ->
                "Warranty expiring soon: ${expiringSoon.first().name}"
            expiringSoon.isNotEmpty() ->
                "${expiringSoon.size} warranties expiring soon"
            expiredRecently.size == 1 ->
                "Warranty expired: ${expiredRecently.first().name}"
            else ->
                "${expiredRecently.size} warranties recently expired"
        }

        val summaryLines = (expiringSoon + expiredRecently).take(4).joinToString(separator = "\n") { asset ->
            val days = asset.warrantyExpiryMillis?.let { KeepwiseFormatters.daysUntil(it) } ?: 0L
            if (days >= 0) "${asset.name} — $days days left" else "${asset.name} — expired ${-days}d ago"
        }

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(summaryLines.lineSequence().firstOrNull().orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(summaryLines))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        return try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }
}

class WarrantyCheckWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? KeepwiseApplication ?: return Result.success()
        val container = app.container
        val prefs = container.preferences.getSnapshot()
        if (!prefs.alertsEnabled) {
            return Result.success()
        }

        return try {
            runWarrantyScan(
                context = applicationContext,
                assets = container.repository.getAllAssetsSnapshot(),
                leadDays = prefs.alertLeadDays,
                postNotification = true
            )
            container.preferences.recordWarrantyCheck()
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        fun runWarrantyScan(
            context: Context,
            assets: List<AssetEntity>,
            leadDays: Int,
            postNotification: Boolean,
            nowMillis: Long = System.currentTimeMillis()
        ): WarrantyScanReport {
            val expiringSoon = mutableListOf<AssetEntity>()
            val expiredRecently = mutableListOf<AssetEntity>()

            for (asset in assets) {
                val expiry = asset.warrantyExpiryMillis ?: continue
                val status = KeepwiseFormatters.warrantyStatus(
                    warrantyExpiryMillis = expiry,
                    nowMillis = nowMillis,
                    expiringThresholdDays = leadDays
                )
                val days = KeepwiseFormatters.daysUntil(expiry, nowMillis)
                when (status) {
                    WarrantyStatus.EXPIRING_SOON -> expiringSoon.add(asset)
                    WarrantyStatus.EXPIRED -> if (days >= -14L) expiredRecently.add(asset)
                    else -> Unit
                }
            }

            val posted = if (postNotification) {
                WarrantyNotificationHelper.postWarrantyAlert(context, expiringSoon, expiredRecently)
            } else {
                false
            }

            return WarrantyScanReport(
                totalAssets = assets.size,
                expiringSoon = expiringSoon,
                expiredRecently = expiredRecently,
                notificationPosted = posted
            )
        }
    }
}

class LegacyWarrantyPeriodicScheduler(private val context: Context) {

    fun scheduleDailyChecks() {
        val request = PeriodicWorkRequestBuilder<WarrantyCheckWorker>(24, TimeUnit.HOURS)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_PERIODIC_WORK,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }

    fun cancelDailyChecks() {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_PERIODIC_WORK)
    }

    fun enqueueImmediateCheck() {
        val request = OneTimeWorkRequestBuilder<WarrantyCheckWorker>().build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_IMMEDIATE_WORK,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    companion object {
        private const val UNIQUE_PERIODIC_WORK = "home_vault_daily_warranty_check"
        private const val UNIQUE_IMMEDIATE_WORK = "home_vault_immediate_warranty_check"
    }
}
