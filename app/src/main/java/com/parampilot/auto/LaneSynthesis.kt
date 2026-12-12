package com.parampilot.auto

/**
 * I-57: when the comma/Google routing supplies no lane data, the
 * phone synthesizes a minimal lane strip from the maneuver
 * modifier so the car turn card is never blank: turn lanes on the
 * turn side (active), through lanes beside them.
 */
object LaneSynthesis {
    fun synthesize(modifier: String?): List<LaneInfo> {
        val m = modifier?.lowercase() ?: return emptyList()
        return when {
            m.contains("uturn") || m.contains("u-turn") -> listOf(
                LaneInfo(listOf("uturn"), true),
                LaneInfo(listOf("straight"), false)
            )
            m.contains("left") -> listOf(
                LaneInfo(listOf("left"), true),
                LaneInfo(listOf("straight"), false)
            )
            m.contains("right") -> listOf(
                LaneInfo(listOf("straight"), false),
                LaneInfo(listOf("right"), true)
            )
            m.contains("straight") || m.contains("continue") -> listOf(
                LaneInfo(listOf("straight"), true)
            )
            else -> emptyList()
        }
    }
}
