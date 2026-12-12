package com.parampilot.auto

/**
 * Detects a genuine mid-trip reroute from successive nav snapshots
 * (Feature 9): the comma recomputed the route for the destination that
 * is already active. A reroute is exactly: the same non-null destination
 * stays active, a previous routeKey existed, and the new routeKey
 * differs. The first publish for a destination, a destination change or
 * clear, and unchanged/unknown keys are never reroutes.
 *
 * Full-review fix (2026-12-12, Gemini H3 / Claude M2): switching
 * directly from destination A to B whose first snapshot carries no
 * routeKey yet kept A's key under B, so B's first real key read as
 * a reroute. A destination change now resets the remembered key
 * to whatever the new destination's snapshot carries (even null).
 * Thread-safe: snapshots arrive from poll, UI-action and heal
 * threads concurrently.
 */
class RouteChangeTracker {

    private var lastDestKey: String? = null
    private var lastRouteKey: String? = null

    /**
     * Feeds one snapshot's destination key (null when no destination is
     * active) and route key (null when the snapshot carries none).
     * Returns true only for a same-destination routeKey change.
     */
    @Synchronized
    fun onSnapshot(destKey: String?, routeKey: String?): Boolean {
        val rerouted = destKey != null && routeKey != null &&
            lastDestKey == destKey &&
            lastRouteKey != null && lastRouteKey != routeKey
        when {
            destKey == null -> {
                // Destination cleared: the next destination starts fresh.
                lastDestKey = null
                lastRouteKey = null
            }
            destKey != lastDestKey -> {
                // Destination switch: the old destination's routeKey
                // says nothing about the new one — adopt this
                // snapshot's key as-is, null included, so the new
                // destination's first real key is not a "reroute".
                lastDestKey = destKey
                lastRouteKey = routeKey
            }
            routeKey != null -> lastRouteKey = routeKey
            // Same destination, absent key: says nothing; keep the
            // last known one so a later change is still detected.
        }
        return rerouted
    }
}
