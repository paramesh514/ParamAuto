package com.parampilot.auto

/**
 * Lane guidance policy (Paramesh 2026-12-14: "always 2 lanes,
 * selected lane wrong"). Root cause: with no real lane data the
 * car synthesized a fixed 2-lane strip from the modifier, so the
 * count and highlighted lane were fabricated. Now: show lanes
 * ONLY when a real source supplied per-lane directions + active
 * flags (comma instruction or Mapbox banner/intersections).
 * A bare laneCount without directions is not enough — hide.
 */
object LaneGuidance {
    fun lanesToShow(nav: NavManeuver): List<LaneInfo> =
        if (nav.lanes.isNotEmpty() && nav.lanes.all { it.directions.isNotEmpty() }) nav.lanes
        else emptyList()

    fun journalLine(nav: NavManeuver): String {
        val shown = lanesToShow(nav)
        val selected = shown.indices.filter { shown[it].active }
        val source = nav.laneSource.ifEmpty {
            if (nav.lanes.isNotEmpty()) "comma" else "none"
        }
        return "lanes: count=${shown.size} selected=$selected source=$source" +
            if (shown.isEmpty()) " (hidden, no real lane data)" else ""
    }
}

