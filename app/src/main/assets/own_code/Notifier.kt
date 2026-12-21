package com.ruri

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

object Notifier {
    const val THOUGHT_CHANNEL_ID = "ruri_thoughts"
    const val THOUGHT_NOTIFICATION_ID = 2

    /** Alarms and reminders have their own channel: they must be louder than a thought. */
    const val ALARM_CHANNEL_ID = "ruri_alarms"
    const val ALARM_CHANNEL_NAME = "Будильник Рури"

    fun init(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(THOUGHT_CHANNEL_ID, "Мысли Рури", NotificationManager.IMPORTANCE_HIGH)
            val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
            manager.createNotificationChannel(alarmChannel())
        }
    }

    private fun alarmChannel(): NotificationChannel = NotificationChannel(
        ALARM_CHANNEL_ID,
        ALARM_CHANNEL_NAME,
        NotificationManager.IMPORTANCE_HIGH
    ).apply {
        description = "Будильники и напоминания, которые Рури ставит Командиру"
        enableVibration(true)
    }

    /** Creates the alarm channel on Android 8+; the channel carries the importance, not the toast. */
    fun ensureAlarmChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(alarmChannel())
        }
    }

    /**
     * Shows a fired alarm. Unlike a thought this one is not optional: it uses the high-importance
     * alarm channel, the alarm category and its own notification id, so Android treats it as
     * something the Commander has to hear.
     */
    fun alarm(ctx: Context, text: String, notificationId: Int): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            android.util.Log.w("Ruri", "Alarm notification skipped: notifications are not allowed")
            return false
        }
        return try {
            ensureAlarmChannel(ctx)
            val intent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = PendingIntent.getActivity(
                ctx, notificationId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val label = text.trim().ifBlank { "Будильник" }
            val notification = NotificationCompat.Builder(ctx, ALARM_CHANNEL_ID)
                .setContentTitle(ALARM_CHANNEL_NAME)
                .setContentText(label.take(110))
                .setStyle(NotificationCompat.BigTextStyle().bigText(label))
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(notificationId, notification)
            true
        } catch (e: SecurityException) {
            android.util.Log.w("Ruri", "Alarm notification permission denied", e)
            false
        } catch (e: Exception) {
            android.util.Log.e("Ruri", "Alarm notification failed", e)
            false
        }
    }

    internal fun notificationIdFor(messageId: String?): Int =
        messageId?.takeIf { it.isNotBlank() }?.hashCode() ?: System.currentTimeMillis().hashCode()

    fun thought(ctx: Context, text: String, messageId: String? = null) {
        try {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            init(ctx)
            val intent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                if (!messageId.isNullOrBlank()) putExtra("message_id", messageId)
            }
            val pi = PendingIntent.getActivity(
                ctx, messageId?.hashCode() ?: 1, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(ctx, THOUGHT_CHANNEL_ID)
                .setContentTitle("Рури думает")
                .setContentText(text.take(110))
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(notificationIdFor(messageId), notification)
        } catch (e: SecurityException) {
            android.util.Log.w("Ruri", "Notification permission denied", e)
        } catch (e: Exception) {
            android.util.Log.e("Ruri", "Notification failed", e)
        }
    }
}