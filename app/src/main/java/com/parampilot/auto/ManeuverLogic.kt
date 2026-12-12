package com.parampilot.auto

/**
 * Pure classification of navigation maneuvers, shared by every display
 * (phone banner, Android Auto surface card, AA template) so all screens
 * make the same decision about what to show (Param, 2026-11-03: "use
 * same logic in both displays").
 */
enum class ManeuverKind {
    /** Continue / straight / depart: no turn of its own. */
    PASS_THROUGH,
    /** A real maneuver: turn, ramp, merge, fork, roundabout, exit. */
    TURN,
    /** Arrival at the destination. */
    ARRIVE,
    /** Anything unrecognized — shown exactly as the comma issued it. */
    OTHER
}

object ManeuverLogic {

    private val TURN_TYPES = setOf(
        "turn", "ramp", "on ramp", "off ramp", "fork",
        "roundabout", "rotary", "merge", "exit", "end of road"
    )
    private val PASS_THROUGH_TYPES = setOf("continue", "straight", "depart")

    /**
     * Classifies one maneuver from its type + modifier words.
     * Deferred-refactor extraction (2026-12-12 batch): the string
     * checks that lived inline in [isPassThrough] are now the
     * [ManeuverKind] enum + this classifier; [isPassThrough] keeps
     * its exact previous semantics on top of it.
     */
    fun classify(type: String, modifier: String): ManeuverKind {
        val t = type.lowercase().trim()
        val m = modifier.lowercase().trim()
        if (t == "arrive" || m == "arrive") return ManeuverKind.ARRIVE
        if (m.contains("left") || m.contains("right")) return ManeuverKind.TURN
        if (m.contains("uturn") || m.contains("u-turn")) return ManeuverKind.TURN
        if (t in TURN_TYPES) return ManeuverKind.TURN
        if (t in PASS_THROUGH_TYPES || m == "straight") {
            return ManeuverKind.PASS_THROUGH
        }
        return ManeuverKind.OTHER
    }

    /**
     * True when a maneuver is a pass-through step: it merely continues
     * along the current road (continue / straight / depart) and carries
     * no turn, ramp, merge or arrival of its own. For a pass-through step
     * the displays derive the NEXT real maneuver from the route steps
     * instead of presenting "Continue" with the destination's name —
     * the behavior Param saw differ between the phone and the car
     * screen on 2026-11-03.
     *
     * Anything with a direction (left / right / u-turn), an arrival, or
     * a real maneuver type is NOT pass-through and is shown exactly as
     * the comma issued it.
     */
    fun isPassThrough(type: String, modifier: String): Boolean =
        classify(type, modifier) == ManeuverKind.PASS_THROUGH

    /** Lane guidance is speed-based (Param, 2026-12-12): about
     *  2 miles before the maneuver at highway speed, as near as
     *  practical (0.5 mi) on local roads — shared phone + car. */
    const val LANE_GUIDANCE_MAX_M = 2.0 * Units.METERS_PER_MILE
    const val LANE_GUIDANCE_MIN_M = 0.5 * Units.METERS_PER_MILE
    const val LANE_GUIDANCE_LEAD_SEC = 112.0

    fun laneGuidanceThresholdM(speedMs: Double): Double =
        (speedMs.coerceAtLeast(0.0) * LANE_GUIDANCE_LEAD_SEC)
            .coerceIn(LANE_GUIDANCE_MIN_M, LANE_GUIDANCE_MAX_M)

    fun shouldShowLaneGuidance(maneuverDistanceM: Double, speedMs: Double = 0.0): Boolean =
        maneuverDistanceM > 0.0 && maneuverDistanceM <= laneGuidanceThresholdM(speedMs)
}
