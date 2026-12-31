package com.parampilot.auto

/**
 * Pure decision logic for "ParamAuto update available" notifications
 * (Paramesh, 2026-12-30). Version truth comes from the Play In-App
 * Updates API, which reports the version Play would install for this
 * user/track — authoritative, unlike a bogala.in version file that
 * could go stale or disagree with the user's track.
 *
 * Event-based: the check runs on app foreground (onResume), never on
 * a polling timer. Throttled so foreground churn costs nothing.
 */
object AppUpdatePolicy {

    /** Minimum gap between Play checks; Play IPC is local/cheap. */
    const val CHECK_INTERVAL_MS = 60L * 60L * 1000L

    // Mirrors Play's UpdateAvailability without depending on it here,
    // so this policy stays unit-testable on the JVM.
    const val AVAILABILITY_UNKNOWN = 0
    const val AVAILABILITY_NOT_AVAILABLE = 1
    const val AVAILABILITY_AVAILABLE = 2
    const val AVAILABILITY_IN_PROGRESS = 3

    enum class Decision { NOTIFY, SKIP_UP_TO_DATE, SKIP_ALREADY_NOTIFIED, SKIP_IN_PROGRESS, SKIP_UNKNOWN }


    /**
     * Notify once per available versionCode. A newer release after an
     * ignored one notifies again; the same release never repeats.
     */
    fun decide(
        availability: Int,
        availableVersionCode: Int,
        installedVersionCode: Int,
        lastNotifiedVersionCode: Int,
    ): Decision = when {
        availability == AVAILABILITY_IN_PROGRESS -> Decision.SKIP_IN_PROGRESS
        availability == AVAILABILITY_NOT_AVAILABLE -> Decision.SKIP_UP_TO_DATE
        availability != AVAILABILITY_AVAILABLE -> Decision.SKIP_UNKNOWN
        installedVersionCode <= 0 || availableVersionCode <= 0 ->
            Decision.SKIP_UNKNOWN
        availableVersionCode <= installedVersionCode -> Decision.SKIP_UP_TO_DATE
        availableVersionCode <= lastNotifiedVersionCode -> Decision.SKIP_ALREADY_NOTIFIED
        else -> Decision.NOTIFY
    }
}
