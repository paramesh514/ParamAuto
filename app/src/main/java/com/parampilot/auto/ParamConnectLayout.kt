package com.parampilot.auto

/**
 * Param Connect (beta) layout split (Paramesh, 2026-12-30),
 * applied on both phone and car:
 *  - Map screen: gear while driving + destination-set only.
 *  - Car screen (Android Auto + phone top-down): everything
 *    else (signals/BSM/lead/kinematics/lane suggestion/body).
 * Pure policy, shared phone+car; no control is dropped, items
 * only move surface. Param Connect OFF keeps legacy labels.
 */
object ParamConnectLayout {

    /** Gear letter while driving (not parked), else null. */
    fun drivingGear(gear: String?): String? = when (
        gear?.trim()?.lowercase()
    ) {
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
