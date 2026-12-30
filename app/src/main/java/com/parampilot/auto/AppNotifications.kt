package com.parampilot.auto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * I-67: a real notification channel for time-sensitive events
 * (arrival, software update, connection loss) instead of
 * in-app Toasts only. Posting is permission-gated on API 33+.
 */
object AppNotifications {
    private const val CHANNEL_ID = "paramauto_events"
    const val ID_ARRIVAL = 1001
    const val ID_UPDATE = 1002
    const val ID_CONNECTION = 1003
    const val ID_APP_UPDATE = 1004
    const val ID_MODEL = 1005

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, "ParamAuto events",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = "Arrival, updates and connection events" }
        )
    }

    /** Returns true only when the notification was actually posted. */
    fun post(
        context: Context, id: Int, title: String, text: String,
        tapIntent: Intent? = null
    ): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        // Disabled app/channel notifications are silently dropped by
        // the OS; report false so callers do not dedupe unseen alerts.
        if (!nm.areNotificationsEnabled()) return false
        if (nm.getNotificationChannel(CHANNEL_ID)?.importance ==
            NotificationManager.IMPORTANCE_NONE
        ) return false
        val launch = tapIntent ?: Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context, id, launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        return try {
            nm.notify(id, notification)
            true
        } catch (e: Exception) {
            android.util.Log.w("ParamAuto", "Notification failed: ${e.message}")
            false
        }
    }
}
