package com.parampilot.auto

/** Pure decisions for Play Car App Quality VI-1 / NF-2..NF-5. */
object AaQualityPolicy {
    const val SAFE_PHONE_SUFFIX = "Only look at your phone when it is safe to do so."

    fun phoneActionMessage(action: String): String =
        "${action.trim().trimEnd('.')}. $SAFE_PHONE_SUFFIX"

    fun locationPermissionMessage(): String =
        phoneActionMessage("Location permission is needed on your phone")

    fun nextStopPhoneMessage(name: String): String =
        "Next stop: $name could not be resolved. Pick it once parked."

    /** NF-2: host template owns TBT/lanes/ETA in every mode. */
    fun hostRoutingInfoVisible(hasDestination: Boolean, hasStepDistance: Boolean): Boolean =
        hasDestination && hasStepDistance

    fun hostEtaVisible(hasDestination: Boolean, hasEstimate: Boolean): Boolean =
        hasDestination && hasEstimate

    /**
     * Host step distance (2026-12-16 v95 photo: direction card
     * missing entirely, only surface fallback ETA shown). A
     * loading-only RoutingInfo renders as NO card on the head
     * unit, so while a destination is active the host step must
     * carry a real distance whenever any honest distance exists:
     * next-maneuver first, else trip-total remaining (cue names
     * the destination then — never a fabricated turn). Null only
     * when nothing real backs a number.
     */
    fun hostStepDistanceM(
        stepM: Double?, stepMiles: Double?,
        totalM: Double?, totalMiles: Double?
    ): Double? {
        fun ok(v: Double?) = v?.takeIf { it.isFinite() && it > 0.0 }
        return ok(stepM)
            ?: ok(stepMiles)?.times(Units.METERS_PER_MILE)
            ?: ok(totalM)
            ?: ok(totalMiles)?.times(Units.METERS_PER_MILE)
    }

    /** True when [hostStepDistanceM] fell back to trip total. */
    fun hostStepIsTotalFallback(stepM: Double?, stepMiles: Double?): Boolean =
        !(stepM != null && stepM.isFinite() && stepM > 0.0) &&
            !(stepMiles != null && stepMiles.isFinite() && stepMiles > 0.0)

    /** NF-3/NF-5: TBT notification only while we are guiding. */
    fun tbtNotificationVisible(
        hasDestination: Boolean,
        hostStopped: Boolean,
        hasCue: Boolean = true
    ): Boolean = hasDestination && !hostStopped

    fun notificationTitle(distanceText: String?, cue: String): String =
        listOfNotNull(distanceText?.takeIf { it.isNotBlank() }, cue.takeIf { it.isNotBlank() })
            .joinToString(" · ").ifBlank { "Navigation" }

    fun notificationText(destination: String, etaText: String?): String =
        listOfNotNull(
            destination.takeIf { it.isNotBlank() }?.let { "To $it" },
            etaText?.takeIf { it.isNotBlank() }
        ).joinToString(" · ").ifBlank { "Turn-by-turn navigation" }

    /**
     * VI-1 driving-mode phone lockout (Play vc66, notified
     * 2026-12-09): features requiring phone interaction are
     * disabled while driving. Driving = an Android Auto session
     * is live or the comma reports driving/engaged, AND the
     * vehicle is moving (>5 mph), or comma state alone says
     * driving/engaged. Parked/idle phone use is untouched.
     */
    fun phoneLockout(
        carSessionActive: Boolean,
        deviceState: String?,
        speedMs: Double,
        hasActiveDestination: Boolean = false
    ): Boolean {
        val state = deviceState?.lowercase()?.trim()
        val moving = speedMs.isFinite() && speedMs > 2.2
        if (state == "parked" && !moving) return false
        val commaDriving = state == "driving" || state == "engaged"
        if (commaDriving) return true
        // AA session guiding a trip is driving mode even without
        // comma speed (Play reviewer / no-comma case).
        if (carSessionActive && hasActiveDestination) return true
        return moving && (carSessionActive || state == "started")
    }

    const val LOCKOUT_TITLE = "Driving mode"
    const val LOCKOUT_MESSAGE =
        "Phone controls are disabled while driving. " +
            "Use Android Auto. Only look at your phone when it is safe to do so."

    /** Bucket distance so 1 Hz template rebuilds do not spam notify(). */
    fun distanceBucketMeters(meters: Double?): Long? = when {
        meters == null || !meters.isFinite() || meters < 0 -> null
        meters < 200 -> (meters / 10).toLong() * 10
        meters < 1000 -> (meters / 50).toLong() * 50
        else -> (meters / 100).toLong() * 100
    }
}
