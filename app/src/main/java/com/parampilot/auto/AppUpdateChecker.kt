package com.parampilot.auto

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.install.InstallException
import com.google.android.play.core.install.model.InstallErrorCode
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Event-based Play update check (Paramesh, 2026-12-30): called from
 * MainActivity.onResume, throttled by [EventCheckGate], no polling
 * timer, no foreground service. When Play reports a newer build for
 * this user/track, posts one notification per versionCode; tapping
 * it opens the Play listing to update.
 *
 * Sideloaded/debug installs fail the Play query permanently — the
 * full interval applies, never a 5-minute retry loop.
 */
object AppUpdateChecker {

    private const val PREFS = "app_update_check"
    private const val KEY_LAST_NOTIFIED_VC = "last_notified_version_code"

    private val inFlight = AtomicBoolean(false)
    private val gate = EventCheckGate(PREFS, AppUpdatePolicy.CHECK_INTERVAL_MS)

    fun checkOnForeground(context: Context) {
        val app = context.applicationContext
        if (!inFlight.compareAndSet(false, true)) return
        if (!gate.tryAcquire(app, System.currentTimeMillis())) {
            inFlight.set(false)
            return
        }
        try {
            AppUpdateManagerFactory.create(app).appUpdateInfo
                .addOnSuccessListener { info ->
                    onInfo(app, info.updateAvailability(), info.availableVersionCode())
                }
                .addOnFailureListener { e ->
                    if (!isPermanent(e)) gate.markFailure(app)
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_APP,
                        "app update check unavailable: ${e.javaClass.simpleName}"
                    )
                }
                // Complete fires for success/failure/cancel alike:
                // a canceled Task must not wedge inFlight forever.
                .addOnCompleteListener { inFlight.set(false) }
        } catch (e: Exception) {
            inFlight.set(false)
            if (!isPermanent(e)) gate.markFailure(app)
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP,
                "app update check failed: ${e.javaClass.simpleName}"
            )
        }
    }

    private fun isPermanent(e: Exception): Boolean =
        e is InstallException && e.errorCode in setOf(
            InstallErrorCode.ERROR_API_NOT_AVAILABLE,
            InstallErrorCode.ERROR_APP_NOT_OWNED,
            InstallErrorCode.ERROR_INVALID_REQUEST,
            InstallErrorCode.ERROR_PLAY_STORE_NOT_FOUND
        )

    private fun onInfo(context: Context, availability: Int, availableVc: Int) {
        val installedVc = installedVersionCode(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lastNotified = prefs.getInt(KEY_LAST_NOTIFIED_VC, 0)
        val decision = AppUpdatePolicy.decide(
            availability, availableVc, installedVc, lastNotified
        )
        ConnectionJournal.record(
            ConnectionJournal.CAT_APP,
            "app update check: availability=$availability available=$availableVc " +
                "installed=$installedVc decision=$decision"
        )
        if (decision == AppUpdatePolicy.Decision.SKIP_UP_TO_DATE) {
            // Updated out-of-band: clear any stale update notification.
            context.getSystemService(NotificationManager::class.java)
                ?.cancel(AppNotifications.ID_APP_UPDATE)
            return
        }
        if (decision != AppUpdatePolicy.Decision.NOTIFY) return
        val playIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse(
                "https://play.google.com/store/apps/details?id=${context.packageName}"
            )
        ).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
        val posted = AppNotifications.post(
            context,
            AppNotifications.ID_APP_UPDATE,
            "ParamAuto update available",
            "Build $availableVc is ready in Google Play — tap to update.",
            playIntent
        )
        // Only dedupe once actually shown: if notifications are
        // blocked, a later check (after grant) can still notify.
        ConnectionJournal.record(
            ConnectionJournal.CAT_APP, "app update notification posted=$posted"
        )
        if (posted) prefs.edit().putInt(KEY_LAST_NOTIFIED_VC, availableVc).apply()
    }

    private fun installedVersionCode(context: Context): Int = try {
        val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode.toInt()
        else @Suppress("DEPRECATION") pkg.versionCode
    } catch (e: Exception) {
        -1
    }
}
