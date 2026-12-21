package com.example.worker.expiry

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
import com.example.MainActivity
import com.example.R
import com.example.data.db.AssetEntity
import com.example.ui.components.localizedCategoryLabel
import com.example.util.AppLocaleManager

object ExpiryNotificationHelper {
    const val CHANNEL_ID = "keepwise_product_expiry_reminders"
    const val DETERMINISTIC_NOTIFICATION_ID = 2026

    fun ensureChannel(context: Context) {
        val localizedContext = AppLocaleManager.localizedContext(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                localizedContext.getString(R.string.notification_channel_expiry_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = localizedContext.getString(R.string.notification_channel_expiry_desc)
                enableVibration(true)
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

    fun isChannelEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = manager.getNotificationChannel(CHANNEL_ID) ?: return true
            return channel.importance != NotificationManager.IMPORTANCE_NONE
        }
        return true
    }

    fun getDeterministicTag(assetId: String, stageKey: String): String {
        return "keepwise_expiry_${assetId}_$stageKey"
    }

    fun postExpiryNotification(
        context: Context,
        asset: AssetEntity,
        stage: ExpiryNotificationStage,
        tag: String = getDeterministicTag(asset.id, stage.stageKey),
        notificationId: Int = DETERMINISTIC_NOTIFICATION_ID
    ): Boolean {
        if (!hasNotificationPermission(context)) return false

        ensureChannel(context)
        val localizedContext = AppLocaleManager.localizedContext(context)

        val title = when (stage) {
            ExpiryNotificationStage.THIRTY_DAYS -> localizedContext.getString(R.string.notif_expiry_title_30d, asset.name)
            ExpiryNotificationStage.FOURTEEN_DAYS -> localizedContext.getString(R.string.notif_expiry_title_14d, asset.name)
            ExpiryNotificationStage.SEVEN_DAYS -> localizedContext.getString(R.string.notif_expiry_title_7d, asset.name)
            ExpiryNotificationStage.THREE_DAYS -> localizedContext.getString(R.string.notif_expiry_title_3d, asset.name)
            ExpiryNotificationStage.EXPIRY_DAY -> localizedContext.getString(R.string.notif_expiry_title_today, asset.name)
        }
        val metaParts = mutableListOf<String>()
        if (asset.category.isNotBlank()) metaParts.add(localizedCategoryLabel(localizedContext, asset.category))
        if (asset.roomLocation.isNotBlank()) metaParts.add(asset.roomLocation)
        val metaPrefix = if (metaParts.isNotEmpty()) "${metaParts.joinToString(" • ")}. " else ""
        val content = when (stage) {
            ExpiryNotificationStage.THIRTY_DAYS -> localizedContext.getString(R.string.notif_expiry_body_30d, metaPrefix)
            ExpiryNotificationStage.FOURTEEN_DAYS -> localizedContext.getString(R.string.notif_expiry_body_14d, metaPrefix)
            ExpiryNotificationStage.SEVEN_DAYS -> localizedContext.getString(R.string.notif_expiry_body_7d, metaPrefix)
            ExpiryNotificationStage.THREE_DAYS -> localizedContext.getString(R.string.notif_expiry_body_3d, metaPrefix)
            ExpiryNotificationStage.EXPIRY_DAY -> localizedContext.getString(R.string.notif_expiry_body_today, metaPrefix)
        }

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("target_asset_id", asset.id)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            (asset.id.hashCode() xor stage.hashCode()) and 0x7FFFFFFF,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()

        return try {
            NotificationManagerCompat.from(context).notify(tag, notificationId, notification)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Throwable) {
            false
        }
    }
}
