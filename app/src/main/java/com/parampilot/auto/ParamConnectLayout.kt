package com.parampilot.auto

/**
 * Car/map layout (Paramesh, 2026-12-30; 2026-12-31:
 * Param Connect gate removed, comma gate instead — No
 * comma = no non-map UI).
 *
 * Phone with a comma, NO click/tap needed:
 *  - Non-driving + no destination set -> full car screen
 *    (Tesla/sunny inspired: top-down RAV4, doors/lock/fuel/
 *    odometer/telemetry, everything else).
 *  - Driving (gear in a driving gear, or moving) OR a
 *    destination is set -> map screen (gear pill /
 *    destination-set only).
 * Param Connect no longer gates this screen; it still gates
 * driving/blinker/lane/JWT features elsewhere. No comma
 * (phone-only) never shows the car screen. Pure shared
 * policy (phone applies the screen,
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
        hasComma: Boolean,
        hasBodyState: Boolean,
        gear: String?,
        gearFresh: Boolean,
        speedMs: Double,
        destinationSet: Boolean
    ): Screen {
        if (!hasComma) return Screen.MAP // No comma: no non-map UI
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

    /**
     * Map overlay (search bar/chips, bottom HUD/dock, speed,
     * routes, recenter, blinker/BSM corners) exists only on
     * the MAP screen. On the phone CAR (non-map) screen it is
     * removed entirely to match the approved v7 render
     * (Paramesh, 2026-12-30: "Remove Map over relay in phone
     * nonmap ui") — no search/bottom drawn over the car hero.
     * Search returns only on demand via the car screen's
     * "Where to?" tap, and automatically on MAP.
     */
    fun mapOverlayVisible(screen: Screen): Boolean =
        bottomOverlayVisible(overlayMode(screen, false))

    /** Three overlay states (review: no boolean pair). */
    enum class OverlayMode { MAP, CAR, CAR_SEARCH }

    fun overlayMode(
        screen: Screen, searchRevealed: Boolean
    ): OverlayMode = when {
        screen == Screen.MAP -> OverlayMode.MAP
        searchRevealed -> OverlayMode.CAR_SEARCH
        else -> OverlayMode.CAR
    }

    /** Search container: map, or revealed over car screen. */
    fun searchVisible(mode: OverlayMode): Boolean =
        mode != OverlayMode.CAR

    /** Bottom/banner/dock overlay: map screen only, never
     *  revealed with search over the car screen. */
    fun bottomOverlayVisible(mode: OverlayMode): Boolean =
        mode == OverlayMode.MAP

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
