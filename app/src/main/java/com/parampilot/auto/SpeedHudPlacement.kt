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
 * Rule (Param, 2026-12-19): cluster at the extreme
 * bottom-right above the AA bottom bar, in both full and
 * compact; it is the only thing on the right side besides
 * the route (all controls moved to the left gap).
 */
object SpeedHudPlacement {

    /** Sign 56 + spacing 10 + speed box 96, per CarSurfaceHudDrawer (Spec 5B). */
    const val CLUSTER_W = 162f
    /** Compact sign 48 + spacing 8 + speed box 82, per CarSurfaceHudDrawer. */
    const val CLUSTER_W_COMPACT = 138f
    /** Legacy (Param Connect (beta) OFF): sign 46 + spacing 8 + speed box 58. */
    const val CLUSTER_W_LEGACY = 112f
    const val EDGE = 20f
    /** Provenance label ("comma"/"route") drawn below bottomY:
     *  baseline bottomY+13, descenders to ~bottomY+16. */
    const val SOURCE_LABEL_H = 16f
    /** bottomY sits this far above the HUD bottom, so the source
     *  label below it still clears the AA bottom bar (12 clipped
     *  it behind the bar). */
    const val BOTTOM_MARGIN = SOURCE_LABEL_H + 8f

    data class Anchor(val startX: Float, val bottomY: Float)

    /** Width of the speed cluster for [compact] vs full AA mode, derived from [HudTokens]. */
    fun clusterWidth(
        compact: Boolean = false,
        modern: Boolean = HudTokens.modernEnabled()
    ): Float {
        val ff = if (compact) HudTokens.FormFactor.CAR_COMPACT else HudTokens.FormFactor.CAR_FULL
        val spec = HudTokens.specFor(ff, modern)
        return spec.speedLimitWidthDp.toFloat() +
            spec.speedClusterSpacingDp.toFloat() +
            spec.speedBoxWidthDp.toFloat()
    }

    /** Height of the speed cluster for [compact] vs full AA mode, derived from [HudTokens]. */
    fun clusterHeight(
        compact: Boolean = false,
        modern: Boolean = HudTokens.modernEnabled()
    ): Float {
        val ff = if (compact) HudTokens.FormFactor.CAR_COMPACT else HudTokens.FormFactor.CAR_FULL
        val spec = HudTokens.specFor(ff, modern)
        return spec.speedLimitHeightDp.toFloat() +
            spec.offsetBadgeGapDp.toFloat() +
            spec.offsetBadgeHeightDp.toFloat() +
            SOURCE_LABEL_H
    }

    /**
     * I-44/I-45/I-46: the cluster lives inside the host-reported
     * HUD area — right edge at the HUD right (not under the
     * split-screen music panel), bottom above the AA bar.
     */
    /** Left edge of the cluster; single source for ribbon /
     *  watermark width caps (review r1 shotgun-surgery). No left
     *  clamp: on a narrow inset area it pushed the cluster into
     *  the status column. */
    fun clusterLeft(
        area: CarVisibleArea,
        compact: Boolean = false,
        modern: Boolean = HudTokens.modernEnabled()
    ): Float = area.right - CarControlRail.EDGE - clusterWidth(compact, modern)

    fun anchor(
        area: CarVisibleArea,
        compact: Boolean = false,
        modern: Boolean = HudTokens.modernEnabled()
    ): Anchor {
        val startX = clusterLeft(area, compact, modern)
        // Bottom-right above the AA bar: area.bottom is the HUD
        // area bottom (visible bottom / bar reserve), so the
        // cluster never hangs mid-right nor behind the bar.
        val bottomY = (area.bottom - BOTTOM_MARGIN)
            .coerceAtLeast(area.top + clusterHeight(compact, modern) * 0.6f)
        return Anchor(startX = startX, bottomY = bottomY)
    }


    /** Sign 68 + gap 4 + offset box 30 + source label 16, per
     *  CarSurfaceHudDrawer (Spec 5B). */
    const val CLUSTER_H = 118f
    /** Compact sign 56 + gap 4 + offset box 26 + source label 16. */
    const val CLUSTER_H_COMPACT = 102f
    /** Legacy (Param Connect (beta) OFF): sign 58 + gap 2 + offset box 26 + source label 16. */
    const val CLUSTER_H_LEGACY = 102f
}
