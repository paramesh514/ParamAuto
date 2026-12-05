package com.parampilot.auto

/**
 * Layer-2 gate for phone-side guidance (Addendum 145, Param
 * 2026-11-25: "It should work as navigation app" when the comma is
 * not connected).
 *
 * The phone is the navigator whenever the comma is NOT guiding
 * with a fresh, valid maneuver and a destination is active —
 * while the destination is QUEUED (the comma has not accepted
 * it), and also after the comma accepted but stopped producing
 * guidance (Addendum 182, Param 2026-12-05, phone/car UI parity:
 * at Costco the comma accepted Home, its nav service then 503'd
 * and ended trips within seconds, the car kept rendering map +
 * directions from the shared route state, and the phone showed
 * nothing because its guidance was gated to the queued state
 * alone). Both surfaces consume this one decision and
 * [NavStateManager.phoneManeuver]; only the presentation differs.
 * The moment the comma guides fresh again, phone guidance stands
 * down and the comma's instructions rule.
 *
 * Pure: callers gather the state, this decides.
 */
object PhoneGuidance {

    /** A comma packet counts as "the comma is guiding" only while
     *  it is fresh — the same 6 s staleness bound the car screen
     *  uses for packet freshness (NavScreen STALE_MS). */
    const val COMMA_FRESH_MS = 6000L

    /** An "arrive" maneuver only ends the trip when the destination
     *  is actually close: the arrive STEP can be the next maneuver
     *  while it is still hundreds of meters away. */
    const val ARRIVAL_DISTANCE_M = 75.0

    fun commaIsGuiding(packetAtMs: Long, navValid: Boolean, nowMs: Long): Boolean =
        navValid && packetAtMs > 0L && (nowMs - packetAtMs) < COMMA_FRESH_MS

    /** The phone navigates whenever a destination is active and
     *  the comma is not guiding fresh — queued or accepted. */
    fun shouldGuide(hasDestination: Boolean, commaGuiding: Boolean): Boolean =
        hasDestination && !commaGuiding

    fun isArrival(maneuver: NavManeuver): Boolean =
        maneuver.valid &&
            (maneuver.type == "arrive" || maneuver.modifier == "arrive") &&
            maneuver.distanceM <= ARRIVAL_DISTANCE_M

    /**
     * The phone-fetched route (Addendum 162) is the guidance route
     * only while phone guidance is actually the navigator: the
     * comma is not guiding fresh (destination queued, or accepted
     * but not guiding — Addendum 182) and the route was fetched
     * for the destination on screen. In every other state the
     * comma's route (or straight-line degradation) rules — when
     * the comma guides, this returns null and the phone route is
     * merely standby state, dropped when the destination changes
     * or clears.
     */
    fun effectiveRoute(
        phoneRoute: RouteOption?,
        phoneRouteDestination: NavDestination?,
        activeDestination: NavDestination?,
        commaGuiding: Boolean
    ): RouteOption? {
        if (phoneRoute == null || activeDestination == null) return null
        if (commaGuiding) return null
        return if (phoneRouteDestination?.isSameAs(activeDestination) == true) phoneRoute else null
    }
}
