package com.parampilot.auto

/**
 * Where the AA speed cluster (speed-limit sign + live speed box) sits on
 * the car surface. Layer 2: the renderer only draws where this says.
 *
 * Field report (Param, 2026-11-05, photo of the school run): while
 * navigating, the cluster was anchored bottom-left — exactly where the
 * Android Auto host draws its own destination/ETA card. The host card
 * is taller than the old h-138 allowance (a two-line destination name
 * makes it taller still), so the sign was half-buried and the live
 * speed box was completely hidden behind it.
 *
 * Rule: idle (no destination) keeps the cluster bottom-left — no host
 * card is shown then. While navigating it moves to the bottom-right,
 * right of the host card and below the status pills, with the same
 * bottom margin the idle placement has always used.
 */
object SpeedHudPlacement {

    /** Sign 46 + spacing 8 + speed box 58, per CarSurfaceHudDrawer. */
    const val CLUSTER_W = 112f
    const val EDGE = 20f
    const val BOTTOM_MARGIN = 24f

    data class Anchor(val startX: Float, val bottomY: Float)

    fun anchor(w: Float, h: Float, isNavRunning: Boolean): Anchor =
        anchor(w, h, isNavRunning, CarVisibleArea.effective(null, w, h))

    /**
     * I-44/I-45/I-46: the cluster lives inside the host-reported
     * visible area — its right edge at the visible right (not under
     * the split-screen music panel) and its bottom above the
     * visible bottom (not behind Google's bottom bar, where the
     * limit number used to hide). With a reported area the top of
     * the cluster starts at the visible top; unreported, the legacy
     * band below the host's buttons applies.
     */
    fun anchor(w: Float, h: Float, isNavRunning: Boolean, area: CarVisibleArea): Anchor {
        // I-58: speed limit + current speed together at the top,
        // fully visible below the host bar in both layouts.
        val startX = (area.right - EDGE - CLUSTER_W)
            .coerceAtLeast(area.left + CarControlRail.RESERVED)
        val desiredBottom = if (area.reported) area.top + 12f + CLUSTER_H else TOP_BOTTOM_Y
        // Never below the visible bottom (I-44); on a very short
        // visible area the bottom clamp wins over the top offset so
        // the limit number is never the part that disappears.
        val bottomY = minOf(desiredBottom, area.bottom - BOTTOM_MARGIN)
            .coerceAtLeast(area.top + CLUSTER_H * 0.6f)
        return Anchor(startX = startX, bottomY = bottomY)
    }

    const val TOP_BOTTOM_Y = 204f // below 120f host top band

    /** Sign 58 + gap 2 + offset box 26 + source label ~13, per
     *  CarSurfaceHudDrawer. */
    const val CLUSTER_H = 99f
}
