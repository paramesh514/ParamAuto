package com.parampilot.auto

/**
 * Layer-2 placement for transient car-surface status pills
 * ("Rerouting…", "Ending route…") and warning ribbons.
 *
 * Full: transient pills sit in the left gap right of the
 * status pill (notice slot; notice is idle-only, transient
 * navigating-only), warning ribbons full gap width below
 * the control cluster — nothing in the middle/right
 * (Param, 2026-12-19). Compact ribbons keep the compact
 * host-bar offset inside the panel.
 */
object StatusPillPlacement {

    const val PILL_H: Float = 34f
    const val SLOT_GAP: Float = 4f
    const val RIBBON_H: Float = 30f
    const val COMPACT_HOST_BANNER_H: Float = 68f

    /** Left edge: gap slot right of the status pill. */
    fun transientLeft(
        area: CarVisibleArea,
        leftReserve: Float = CarControlRail.RESERVED,
        minTop: Float = area.top
    ): Float = CarControlRail.noticeLeft(area, minTop)

    fun transientTop(
        area: CarVisibleArea, slot: Int,
        minTop: Float = area.top
    ): Float = CarControlRail.noticeTop(area, minTop) +
        slot * (PILL_H + SLOT_GAP)

    fun transientMaxWidth(
        area: CarVisibleArea, minTop: Float = area.top
    ): Float = CarControlRail.noticeMaxWidth(area, minTop)

    fun ribbonLeft(
        area: CarVisibleArea, compact: Boolean = false,
        leftReserve: Float? = null,
        minTop: Float = area.top, index: Int = 0
    ): Float = if (compact) area.left +
        CarCompactMode.MANEUVER_LEFT_COMPACT
        else CarControlRail.ribbonRect(area, index, minTop).left

    /** Full: below the left-gap control cluster. Compact:
     *  below the compact host bar band. */
    fun ribbonTop(
        area: CarVisibleArea, index: Int,
        compact: Boolean = false, minTop: Float = area.top
    ): Float =
        if (compact) {
            CarCompactMode.maneuverTop(area) + COMPACT_HOST_BANNER_H +
                10f + index * (RIBBON_H + SLOT_GAP)
        } else {
            CarControlRail.ribbonRect(area, index, minTop).top
        }

    /** Ribbon width cap: full gap width; compact clear of
     *  the speed cluster. */
    fun ribbonMaxWidth(
        area: CarVisibleArea, compact: Boolean = false,
        leftReserve: Float? = null,
        minTop: Float = area.top, index: Int = 0
    ): Float = if (compact) {
        (SpeedHudPlacement.clusterLeft(area, compact) -
            12f - ribbonLeft(area, compact, leftReserve, minTop, index))
            .coerceAtLeast(0f)
    } else {
        CarControlRail.ribbonRect(area, index, minTop).width
    }
}
