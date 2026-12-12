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

    /** Maneuver card height for a nav state: taller with lanes. */
    fun maneuverCardHeight(hasLanes: Boolean): Float = if (hasLanes) 140f else 96f

    /** Left edge of a transient pill: right of the control rail,
     *  aligned with the maneuver card. */
    fun transientLeft(area: CarVisibleArea): Float =
        area.left + CarControlRail.RESERVED

    /** Top of the transient pill in [slot], below the maneuver card. */
    fun transientTop(area: CarVisibleArea, maneuverCardHeight: Float, slot: Int): Float {
        val maneuverTop = if (area.reported) area.top + 12f else 22f
        return maneuverTop + maneuverCardHeight + 10f +
            slot * (PILL_H + SLOT_GAP)
    }
}
