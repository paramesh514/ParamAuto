package com.parampilot.auto

/**
 * Speed-limit provenance label (Feature 5).
 *
 * TelemetryPacket tags the limit's source as "sg" when the comma's
 * own payload carried the limit, "param" (legacy "bogala") when the comma watcher
 * (comma:8080, WatcherSpeedLimit) reported it, and "route" (or the
 * specific phone provider: "google" / "mapbox" / "osm") when the
 * phone derived it from route data. The HUD shows that provenance
 * under the sign so a route-derived limit is never mistaken for
 * the comma's own reading.
 *
 * Pure: returns the short label to draw, or null when nothing should show.
 */
object SpeedLimitSource {
    private val ROUTE_TOKENS = setOf("route", "google", "mapbox", "osm")

    fun label(source: String?, limitMph: Int): String? {
        if (limitMph <= 0) return null
        return when (source?.trim()?.lowercase()) {
            "sg" -> "comma"
            "param", "bogala" -> "param"
            // I-16: every phone-derived provenance labels as
            // "route" — Google/OSM limits were previously either
            // mislabeled "mapbox" upstream or unlabeled here.
            "route", "google", "mapbox", "osm" -> "route"
            // Merged multi-source series ("mapbox+osm").
            else -> {
                val tokens = source?.trim()?.lowercase()?.split('+')
                if (!tokens.isNullOrEmpty() && tokens.all {
                        it in ROUTE_TOKENS })
                    "route" else null
            }
        }
    }
}
