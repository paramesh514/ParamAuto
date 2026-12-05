package com.parampilot.auto

/**
 * Layer 2: should a send of [candidate] be blocked because it is the
 * SAME destination the user just arrived at, while they are still
 * there? (Param, 2026-12-05: "Don't send navigation again and again
 * if destination reached and user try to set [the] same destination.")
 *
 * Without this, the loop is: arrive → comma ends the trip → user
 * taps the same place again (or a queued send flushes) → the comma
 * accepts it and immediately reports "arrived" again → repeat. The
 * 5-second duplicate suppression in the send path cannot catch it:
 * each cycle takes longer than that.
 *
 * The block is place- and presence-based, not a blanket cooldown:
 * - a DIFFERENT destination is never blocked;
 * - with a live position, the candidate is blocked only while the
 *   user is still within [RADIUS_M] of the arrived destination —
 *   drive away and setting it again is a real new trip;
 * - with no live position, presence cannot be proven, so the block
 *   lasts only [NO_POSITION_WINDOW_MS] after the arrival — long
 *   enough to break the tap-arrive-tap loop, short enough not to
 *   swallow a later genuine re-set.
 */
object ArrivedResendGuard {

    const val RADIUS_M: Double = 300.0
    const val NO_POSITION_WINDOW_MS: Long = 15 * 60_000L

    fun shouldBlock(
        candidate: NavDestination,
        arrived: NavDestination?,
        arrivedAtMs: Long,
        nowMs: Long,
        hereLat: Double,
        hereLng: Double,
        hereHasFix: Boolean
    ): Boolean {
        if (arrived == null || arrivedAtMs <= 0L) return false
        if (!samePlace(candidate, arrived)) return false
        if (hereHasFix && arrived.hasCoordinates) {
            return GuidanceMath.haversineM(hereLat, hereLng, arrived.latitude, arrived.longitude) <= RADIUS_M
        }
        return nowMs - arrivedAtMs in 0..NO_POSITION_WINDOW_MS
    }

    /**
     * Same place, for guard purposes. [NavDestination.isSameAs] is
     * the primary check; it refuses one-sided coordinates outright
     * (a search-picked candidate carries none until the comma
     * confirms it), so for that case fall back to the name+address
     * match isSameAs itself uses when neither side has coordinates.
     */
    fun samePlace(a: NavDestination, b: NavDestination): Boolean {
        if (a.isSameAs(b)) return true
        if (a.hasCoordinates == b.hasCoordinates) return false
        return a.name.isNotBlank() && a.name.equals(b.name, ignoreCase = true) &&
            (a.placeName.isBlank() || b.placeName.isBlank() ||
                a.placeName.equals(b.placeName, ignoreCase = true))
    }
}
