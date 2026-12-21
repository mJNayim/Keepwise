package com.example.worker.warranty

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
import com.example.util.AppLocaleManager

object WarrantyNotificationHelper {
    const val CHANNEL_ID = "keepwise_warranty_reminders"
    const val DETERMINISTIC_NOTIFICATION_ID = 2027

    fun ensureChannel(context: Context) {
        val localizedContext = AppLocaleManager.localizedContext(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                localizedContext.getString(R.string.notification_channel_warranty_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = localizedContext.getString(R.string.notification_channel_warranty_desc)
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
        return "keepwise_warranty_${assetId}_$stageKey"
    }

    fun postWarrantyNotification(
        context: Context,
        asset: AssetEntity,
        stage: WarrantyNotificationStage,
        tag: String = getDeterministicTag(asset.id, stage.stageKey),
        notificationId: Int = DETERMINISTIC_NOTIFICATION_ID
    ): Boolean {
        if (!hasNotificationPermission(context) || !isChannelEnabled(context)) return false

        ensureChannel(context)
        val localizedContext = AppLocaleManager.localizedContext(context)

        val title = when (stage) {
            WarrantyNotificationStage.WARRANTY_THIRTY_DAYS ->
                localizedContext.getString(R.string.notif_warranty_title_30d, asset.name)
            WarrantyNotificationStage.WARRANTY_FOURTEEN_DAYS ->
                localizedContext.getString(R.string.notif_warranty_title_14d, asset.name)
            WarrantyNotificationStage.WARRANTY_SEVEN_DAYS ->
                localizedContext.getString(R.string.notif_warranty_title_7d, asset.name)
        }
        val metaParts = mutableListOf<String>()
        if (asset.retailer.isNotBlank()) {
            metaParts.add(localizedContext.getString(R.string.notif_warranty_purchased_from, asset.retailer))
        }
        if (asset.roomLocation.isNotBlank()) metaParts.add(asset.roomLocation)
        val metaPrefix = if (metaParts.isNotEmpty()) "${metaParts.joinToString(" • ")}. " else ""
        val content = when (stage) {
            WarrantyNotificationStage.WARRANTY_THIRTY_DAYS ->
                localizedContext.getString(R.string.notif_warranty_body_30d, metaPrefix)
            WarrantyNotificationStage.WARRANTY_FOURTEEN_DAYS ->
                localizedContext.getString(R.string.notif_warranty_body_14d, metaPrefix)
            WarrantyNotificationStage.WARRANTY_SEVEN_DAYS ->
                localizedContext.getString(R.string.notif_warranty_body_7d, metaPrefix)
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
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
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
