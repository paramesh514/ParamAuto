package com.parampilot.auto

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Reads navigation notifications from other map apps ONLY
 * (Google Maps/Waze/...), and only after the user grants
 * notification access in system settings. Non-map packages are
 * dropped by package name before any text is read.
 */
class MapNotificationListenerService : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg !in MapNotificationParser.MAP_PACKAGES) return
        // Only live navigation (r4 HIGH): ongoing or
        // navigation-category notifications. Review prompts,
        // offline-map downloads and traffic alerts from the same
        // packages must never pop a "Navigate to …?" dialog.
        val notification = sbn.notification ?: return
        if (!sbn.isOngoing &&
            notification.category != Notification.CATEGORY_NAVIGATION
        ) return
        val extras = notification.extras ?: return
        val parsed = MapNotificationParser.parse(
            packageName = pkg,
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
            bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        ) ?: return
        if (parsed.rejectedStatusDestination &&
            ExternalMapNav.noteRejectedStatus(
                pkg, SystemClock.elapsedRealtime()
            )
        ) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "external map status line rejected as destination: " +
                    "source=${parsed.rejectedSource} pkg=$pkg " +
                    "(ETA/arrive line, not a place)"
            )
        }
        val isNew = ExternalMapNav.note(parsed, pkg)
        if (isNew && parsed.destination != null) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "external map destination pending: ${parsed.destination} " +
                    "source=${parsed.destinationSource} pkg=$pkg"
            )
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg !in MapNotificationParser.MAP_PACKAGES) return
        // The external app ended/cancelled navigation: an
        // unconsumed offer from it is stale (r4 HIGH).
        if (ExternalMapNav.clearPendingFromPackage(pkg)) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "external map offer cleared: $pkg notification removed"
            )
        }
    }

    companion object {
        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver, "enabled_notification_listeners"
            ) ?: return false
            val mine = ComponentName(
                context, MapNotificationListenerService::class.java
            ).flattenToString()
            return enabled.split(':').any { it.equals(mine, ignoreCase = true) }
        }
    }
}
