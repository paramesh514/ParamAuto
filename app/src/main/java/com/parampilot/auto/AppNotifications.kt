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

    fun post(context: Context, id: Int, title: String, text: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val launch = Intent(context, MainActivity::class.java).apply {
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
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(id, notification)
        } catch (e: Exception) {
            android.util.Log.w("ParamAuto", "Notification failed: ${e.message}")
        }
    }
}
