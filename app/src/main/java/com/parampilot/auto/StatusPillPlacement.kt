package com.parampilot.auto

/**
 * Layer-2 placement for transient car-surface status pills
 * ("Rerouting…", "Ending route…") and warning ribbons.
 *
 * Host NavigationTemplate cards own the left; the HUD area starts
 * right of them, so pills/ribbons anchor at the HUD top (right of
 * the gap column reserve), stacked in slots — no phantom offset
 * for the deleted surface maneuver card (review 2026-12-15: that
 * offset pushed ribbons into the fallback ETA pill on 800x480).
 * Slot 0 rerouting, slot 1 ending, slots 2+ ribbons, so nothing
 * overlaps. Compact ribbons keep the compact host-bar offset.
 */
object StatusPillPlacement {

    const val PILL_H: Float = 34f
    const val SLOT_GAP: Float = 4f
    const val RIBBON_H: Float = 34f
    const val COMPACT_HOST_BANNER_H: Float = 68f

    /** Left edge inside HUD, clear of gap column. */
    fun transientLeft(
        area: CarVisibleArea,
        leftReserve: Float = CarControlRail.RESERVED
    ): Float = area.left + leftReserve

    fun transientTop(area: CarVisibleArea, slot: Int): Float =
        area.top + 8f + slot * (PILL_H + SLOT_GAP)

    fun ribbonLeft(
        area: CarVisibleArea, compact: Boolean = false,
        leftReserve: Float? = null
    ): Float = area.left + (leftReserve ?: if (compact)
        CarCompactMode.MANEUVER_LEFT_COMPACT else CarControlRail.RESERVED)

    /** Full: below both transient slots. Compact: below the
     *  compact host bar band (no transient pills in compact). */
    fun ribbonTop(area: CarVisibleArea, index: Int, compact: Boolean = false): Float =
        if (compact) {
            CarCompactMode.maneuverTop(area) + COMPACT_HOST_BANNER_H +
                10f + index * (RIBBON_H + SLOT_GAP)
        } else {
            transientTop(area, slot = 2 + index)
        }

    /** Ribbon width cap: clear of the speed cluster + right
     *  column and the HUD right edge. */
    fun ribbonMaxWidth(
        area: CarVisibleArea, compact: Boolean = false,
        leftReserve: Float? = null
    ): Float = (SpeedHudPlacement.clusterLeft(area, compact) -
            12f - ribbonLeft(area, compact, leftReserve)).coerceAtLeast(0f)
}
