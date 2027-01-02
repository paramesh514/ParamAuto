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
        if (notification.flags and
            Notification.FLAG_GROUP_SUMMARY != 0
        ) return // summary duplicate, not a session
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
        // Galaxy-style phone sharing: Google Maps destination
        // auto-shares when ParamAuto has no destination (the
        // gate itself is checked in MainActivity at arm/pick
        // time); turns never become destinations. Other map
        // apps keep the offer dialog.
        val autoShare = pkg == GOOGLE_MAPS_PACKAGE &&
            ExternalMapAutoSharePrefs.isEnabled(this)
        val sessionKey = sbn.key // stable across reposts; postTime changes
        val isNew = ExternalMapNav.note(
            parsed, pkg, SystemClock.elapsedRealtime(),
            sessionKey, autoShare
        )
        if (isNew && parsed.destination != null) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "external map destination pending: ${parsed.destination} " +
                    "source=${parsed.destinationSource} pkg=$pkg " +
                    "autoShare=$autoShare"
            )
        }
    }

    override fun onListenerDisconnected() {
        ExternalMapNav.clearAll()
        super.onListenerDisconnected()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg !in MapNotificationParser.MAP_PACKAGES) return
        // The external app ended/cancelled navigation: an
        // unconsumed offer from it is stale (r4 HIGH).
        val sessionKey = sbn.key // stable across reposts; postTime changes
        if (ExternalMapNav.clearPendingFromPackage(pkg, sessionKey)) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "external map offer cleared: $pkg notification removed"
            )
        }
    }

    companion object {
        const val GOOGLE_MAPS_PACKAGE =
            "com.google.android.apps.maps"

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

/**
 * Auto-share toggle (default ON; notification access itself
 * is the opt-in). Read fresh at notification/dialog time —
 * the listener can run before any client initializes.
 */
object ExternalMapAutoSharePrefs {
    private const val PREFS = "map_notifications"
    private const val KEY_AUTO_SHARE_GOOGLE_MAPS =
        "auto_share_google_maps_destination"

    fun isEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_SHARE_GOOGLE_MAPS, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_SHARE_GOOGLE_MAPS, enabled)
            .apply()
    }
}
