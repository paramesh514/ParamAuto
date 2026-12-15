package com.parampilot.auto

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.car.app.notification.CarAppExtender
import androidx.car.app.notification.CarPendingIntent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * NF-3 turn-by-turn notification: ongoing, CATEGORY_NAVIGATION,
 * CarAppExtender, IMPORTANCE_HIGH with onlyAlertOnce so the
 * host surfaces TBT heads-up/rail updates without repeat alerts.
 */
object NavigationNotification {
    private const val CHANNEL_ID = "paramauto_navigation"
    private const val NOTIFICATION_ID = 4201
    @Volatile private var lastSignature: String? = null
    @Volatile private var permissionJournaled = false

    @Synchronized
    fun post(context: Context, title: String, text: String, signature: String) {
        if (signature == lastSignature) return
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            if (!permissionJournaled) {
                permissionJournaled = true
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "NF-3 TBT notification skipped: POST_NOTIFICATIONS not granted"
                )
            }
            return
        }
        permissionJournaled = false
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Navigation", NotificationManager.IMPORTANCE_HIGH
                ).apply { description = "Turn-by-turn navigation directions" }
            )
        }
        val openIntent = PendingIntent.getActivity(
            app, NOTIFICATION_ID,
            Intent(app, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .extend(
                CarAppExtender.Builder()
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(
                        CarPendingIntent.getCarApp(
                            app, NOTIFICATION_ID,
                            Intent().setComponent(
                                ComponentName(app, ParamAutoCarAppService::class.java)
                            ),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                    )
                    .setImportance(NotificationManagerCompat.IMPORTANCE_HIGH)
                    .build()
            )
            .build()
        try {
            NotificationManagerCompat.from(app).notify(NOTIFICATION_ID, notification)
            lastSignature = signature
        } catch (e: SecurityException) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "NF-3 TBT notification failed: ${e.javaClass.simpleName}"
            )
        }
    }

    @Synchronized
    fun cancel(context: Context) {
        if (lastSignature == null) return
        lastSignature = null
        try {
            NotificationManagerCompat.from(context.applicationContext)
                .cancel(NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }
}
