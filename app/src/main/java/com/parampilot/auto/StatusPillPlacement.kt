package com.parampilot.auto

/**
 * Layer-2 placement for the transient car-surface status pills
 * ("Rerouting…", "Ending route…").
 *
 * The persistent status pills (transport/Bluetooth, phone-GPS feed)
 * moved into the left control rail column itself (20c, see
 * [CarControlRail.pillRects]) — every control and status pill is on
 * the left, only speed limit + current speed stay on the right.
 * These transient text pills are wider than the rail, so they hang
 * off its right edge, left-aligned under the maneuver card (which
 * itself starts right of the rail), instead of floating top-centre.
 * Slot 0 is the rerouting pill, slot 1 the ending-route pill, so
 * the two never overlap when both show.
 */
object StatusPillPlacement {

    const val PILL_H: Float = 34f
    const val SLOT_GAP: Float = 4f

    /** Maneuver card height for a nav state: taller with lanes.
     *  Single source in [CarCompactMode.maneuverHeight]. */
    fun maneuverCardHeight(hasLanes: Boolean): Float =
        CarCompactMode.maneuverHeight(compact = false, hasLanes = hasLanes)

    /** Left edge of a transient pill: right of the control rail,
     *  aligned with the maneuver card. */
    fun transientLeft(area: CarVisibleArea): Float =
        area.left + CarControlRail.RESERVED

    /** Top of the transient pill in [slot], below the maneuver card. */
    fun transientTop(area: CarVisibleArea, maneuverCardHeight: Float, slot: Int): Float {
        val maneuverTop = CarCompactMode.maneuverTop(area)
        return maneuverTop + maneuverCardHeight + 10f +
            slot * (PILL_H + SLOT_GAP)
    }

    /** Warning ribbons (stale data, route-sync) ride below the
     *  maneuver card AND both transient slots, right of the rail,
     *  so they never paint over the card, the rail column, or the
     *  rerouting/ending pills. Sized against the tallest (lane)
     *  card so the band is stable whether lanes show or not.
     *  Index 0 = stale, 1 = route-sync. */
    const val RIBBON_H: Float = 34f

    fun ribbonLeft(area: CarVisibleArea, compact: Boolean = false): Float =
        CarCompactMode.maneuverLeft(area, compact)

    /** Compact: ribbons are safety/state alerts, not controls, so
     *  they still draw (r4 high) — directly below the smaller
     *  compact maneuver bar (no lane strip, no transient pills
     *  in compact), aligned with it. Full: below card + pills. */
    fun ribbonTop(area: CarVisibleArea, index: Int, compact: Boolean = false): Float =
        if (compact) {
            CarCompactMode.maneuverTop(area) +
                CarCompactMode.maneuverHeight(compact = true, hasLanes = false) +
                10f + index * (RIBBON_H + SLOT_GAP)
        } else {
            transientTop(area, maneuverCardHeight(hasLanes = true), slot = 2 + index)
        }

    /** Ribbon width cap: right of the rail (full) / panel edge
     *  (compact), clear of the speed cluster on the right and
     *  the HUD right edge. */
    fun ribbonMaxWidth(area: CarVisibleArea, compact: Boolean = false): Float =
        (area.right - SpeedHudPlacement.CLUSTER_W - SpeedHudPlacement.EDGE -
            12f - ribbonLeft(area, compact)).coerceAtLeast(0f)
}
