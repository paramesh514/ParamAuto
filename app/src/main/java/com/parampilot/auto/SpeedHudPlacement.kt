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
 * Rule (Param, 2026-12-15 approved diagram): cluster bottom-right
 * above the AA bottom bar, immediately LEFT of the extreme-right
 * status column ([CarControlRail.RIGHT_BUTTONS]) so the two never
 * overlap. Compact has no status column, so the cluster keeps the
 * extreme right there.
 */
object SpeedHudPlacement {

    /** Sign 46 + spacing 8 + speed box 58, per CarSurfaceHudDrawer. */
    const val CLUSTER_W = 112f
    const val EDGE = 20f
    /** Provenance label ("comma"/"route") drawn below bottomY:
     *  baseline bottomY+13, descenders to ~bottomY+16. */
    const val SOURCE_LABEL_H = 16f
    /** bottomY sits this far above the HUD bottom, so the source
     *  label below it still clears the AA bottom bar (12 clipped
     *  it behind the bar). */
    const val BOTTOM_MARGIN = SOURCE_LABEL_H + 8f

    data class Anchor(val startX: Float, val bottomY: Float)

    /**
     * I-44/I-45/I-46: the cluster lives inside the host-reported
     * HUD area — right edge at the HUD right (not under the
     * split-screen music panel), bottom above the AA bar.
     */
    /** Left edge of the cluster; single source for ribbon /
     *  watermark width caps (review r1 shotgun-surgery). No left
     *  clamp: on a narrow inset area it pushed the cluster into
     *  the status column. */
    fun clusterLeft(area: CarVisibleArea, compact: Boolean = false): Float {
        val statusReserve = if (compact) 0f
            else CarControlRail.EDGE + CarControlRail.BUTTON + CarControlRail.GAP
        return area.right - statusReserve - EDGE - CLUSTER_W
    }

    fun anchor(area: CarVisibleArea, compact: Boolean = false): Anchor {
        val startX = clusterLeft(area, compact)
        // Bottom-right above the AA bar: area.bottom is the HUD
        // area bottom (visible bottom / bar reserve), so the
        // cluster never hangs mid-right nor behind the bar.
        val bottomY = (area.bottom - BOTTOM_MARGIN)
            .coerceAtLeast(area.top + CLUSTER_H * 0.6f)
        return Anchor(startX = startX, bottomY = bottomY)
    }


    /** Sign 58 + gap 2 + offset box 26 + source label 16, per
     *  CarSurfaceHudDrawer. */
    const val CLUSTER_H = 102f
}
