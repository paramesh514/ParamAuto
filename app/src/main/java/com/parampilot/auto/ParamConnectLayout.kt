package com.parampilot.auto

/**
 * Param Connect (beta) layout (Paramesh, 2026-12-30).
 *
 * Phone, Param Connect ON only, NO click/tap needed:
 *  - Non-driving + no destination set -> full car screen
 *    (Tesla/sunny inspired: top-down RAV4, doors/lock/fuel/
 *    odometer/telemetry, everything else).
 *  - Driving (gear in a driving gear, or moving) OR a
 *    destination is set -> map screen (gear pill /
 *    destination-set only).
 * Param Connect OFF: legacy layout/labels unchanged, always
 * the map. Pure shared policy (phone applies the screen,
 * Android Auto keeps its host surface and only shares the
 * map/car label split); no control is dropped, items only
 * move surface. Callers re-evaluate on state-change events
 * (watcher body/driving, destination, toggle, speed), never
 * by polling this policy.
 */
object ParamConnectLayout {

    enum class Screen { CAR, MAP }
    private fun normalize(g: String?) = g?.trim()?.lowercase(java.util.Locale.ROOT)

    /** Moving threshold when gear is unknown/stale: ~5 mph.
     *  A fresh proven Park outranks phone GPS speed (walking
     *  away from a parked car must not flip to the map). */
    const val MOVING_SPEED_MS = 2.2

    fun isPark(gear: String?): Boolean =
        normalize(gear).let { it == "park" || it == "p" }

    /**
     * Automatic phone screen decision.
     * [hasBodyState]: a watcher body snapshot exists at all;
     * without one non-driving is unproven, so the map stays
     * (honest unknown, never trap the user on a blank car).
     * [gearFresh]: snapshot fresh enough to trust its gear.
     */
    fun screen(
        paramConnectOn: Boolean,
        hasBodyState: Boolean,
        gear: String?,
        gearFresh: Boolean,
        speedMs: Double,
        destinationSet: Boolean
    ): Screen {
        if (!paramConnectOn) return Screen.MAP // OFF: legacy
        if (destinationSet) return Screen.MAP
        if (!hasBodyState) return Screen.MAP
        if (drivingGear(gear) != null) { // stale drive fails safe
            return Screen.MAP
        }
        if (gearFresh && isPark(gear)) return Screen.CAR
        // Gear unknown/stale/neutral-unproven: motion decides.
        // A stale Park while actually moving must show the map.
        if (speedMs.isFinite() && speedMs > MOVING_SPEED_MS) {
            return Screen.MAP
        }
        return Screen.CAR
    }

    /** Gear letter while driving (not parked), else null. */
    fun drivingGear(gear: String?): String? = when (
        normalize(gear)) {
        "drive", "d" -> "D"
        "reverse", "r" -> "R"
        "neutral", "n" -> "N"
        "sport", "s" -> "S"
        "brake", "b" -> "B"
        "low", "l" -> "L"
        "manual", "m" -> "M"
        else -> null // park/unknown: not driving, honest absence
    }

    /**
     * Map-screen pill. OFF: [legacyLabel] unchanged. ON: only
     * gear (driving) and destination-set; null when neither.
     */
    fun mapLabel(
        paramConnectOn: Boolean,
        gear: String?,
        destinationSet: Boolean,
        legacyLabel: String?
    ): String? {
        if (!paramConnectOn) return legacyLabel
        val g = drivingGear(gear)
        return when {
            g != null && destinationSet ->
                "Gear $g │ 📍 Destination set"
            g != null -> "Gear $g"
            destinationSet -> "📍 Destination set"
            else -> null
        }
    }

    /** Car-screen label: everything else only. */
    fun carScreenLabel(
        paramConnectOn: Boolean,
        gear: String?,
        destinationSet: Boolean,
        telemetryLabel: String?
    ): String? = telemetryLabel
}
