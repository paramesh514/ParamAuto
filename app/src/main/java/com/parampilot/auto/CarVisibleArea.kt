package com.parampilot.auto

/**
 * The part of the Android Auto surface the host is not covering
 * (I-45/I-46/I-47): in split-screen the music panel and Google's
 * bottom bar own part of the surface, and every element the surface
 * draws — vehicle anchor, maneuver card, speed cluster, control
 * rail, ETA pill — must live inside the area the host reports via
 * SurfaceCallback.onVisibleAreaChanged / onStableAreaChanged
 * instead of assuming the whole canvas is visible (the speed-limit
 * sign used to sit half-hidden behind Google's bar, I-44).
 *
 * Layer 2: pure geometry, no Android types, so the rules are
 * unit-testable. [reported] distinguishes a host-reported rect from
 * the full-surface fallback used before the first callback: with a
 * reported rect the host bars are already excluded, so elements may
 * start at its edge; with the fallback the legacy top band that
 * clears the host's own buttons still applies.
 */
data class CarVisibleArea(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val reported: Boolean
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f

    /** Vehicle anchor (I-45/I-46 item 17): middle of the navigation
     *  area horizontally, a little below centre vertically so more
     *  road ahead than behind is on screen. */
    val vehicleX: Float get() = centerX
    val vehicleY: Float get() = top + height * 0.60f // match Mapbox viewport (0.5,0.60)

    /** Top edge surface cards start at: the reported edge, or the
     *  legacy band below the host's buttons when unreported. */
    val cardTop: Float get() = if (reported) top + 12f else top + 120f

    companion object {
        /** Smallest rect worth trusting; anything degenerate (empty,
         *  inverted, a sliver during a layout transition) falls back
         *  to the full surface rather than collapsing the layout. */
        private const val MIN_WIDTH = 240f
        private const val MIN_HEIGHT = 180f

        fun effective(reported: CarVisibleArea?, w: Float, h: Float): CarVisibleArea {
            if (reported != null && w > 0f && h > 0f) {
                val left = reported.left.coerceIn(0f, w)
                val top = reported.top.coerceIn(0f, h)
                val right = reported.right.coerceIn(0f, w)
                val bottom = reported.bottom.coerceIn(0f, h)
                if (right - left >= MIN_WIDTH && bottom - top >= MIN_HEIGHT) {
                    return CarVisibleArea(left, top, right, bottom, reported = true)
                }
            }
            return CarVisibleArea(0f, 0f, w, h, reported = false)
        }
    }
}

/** The fixed left control rail (I-50, extended 20c): every
 *  car-display control and status pill lives in this one column at
 *  the left edge of the visible area — transport/Bluetooth status
 *  pill, phone-GPS feed pill, zoom +/-, re-centre, compass/north —
 *  drawn on the surface so the controls are always visible like
 *  Google Maps, instead of the host's map action strip, which
 *  fades and sits on the right. The only elements allowed on the
 *  right are the speed-limit sign + current speed
 *  ([SpeedHudPlacement]); the maneuver and ETA cards keep their
 *  own placement right of [CarControlRail.RESERVED]. */
enum class CarRailButton { ZOOM_IN, ZOOM_OUT, RECENTER, COMPASS }

/** Non-interactive status pills riding the same rail column, above
 *  the buttons. The GPS slot is always reserved (drawn only while
 *  the phone is feeding) so the buttons never jump when it appears. */
enum class CarRailPill { STATUS, GPS }

data class CarRailRect(
    val button: CarRailButton,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    fun contains(x: Float, y: Float): Boolean =
        x >= left && x <= right && y >= top && y <= bottom
}

data class CarRailPillRect(
    val pill: CarRailPill,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    fun contains(x: Float, y: Float): Boolean =
        x >= left && x <= right && y >= top && y <= bottom
}

object CarControlRail {
    const val BUTTON = 48f
    const val GAP = 10f
    const val EDGE = 14f

    /** Status/GPS pill height; pills are rail-width ([BUTTON]). */
    const val PILL_H = 26f

    /** Width the rail reserves at the left of the visible area;
     *  cards and pills start right of this. */
    const val RESERVED = EDGE + BUTTON + 14f

    /** One column layout shared by pills and buttons, so the two
     *  can never overlap however short the visible area gets. */
    private data class Layout(
        val left: Float,
        val btn: Float,
        val pillH: Float,
        val gap: Float,
        val startTop: Float
    )

    private fun layout(area: CarVisibleArea): Layout {
        val buttons = CarRailButton.values().size
        val pills = CarRailPill.values().size
        val slots = buttons + pills
        // Scale down on short areas so the column never overflows.
        val avail = (area.height - 16f).coerceAtLeast(120f)
        val naturalH = pills * PILL_H + buttons * BUTTON + (slots - 1) * GAP
        val scale = minOf(1f, avail / naturalH)
        val btn = BUTTON * scale
        val pillH = PILL_H * scale
        val gap = GAP * scale
        val totalH = pills * pillH + buttons * btn + (slots - 1) * gap
        val maxTop = (area.bottom - totalH - 8f).coerceAtLeast(area.top + 8f)
        // Centred, but never above the card top band (the host's own
        // buttons own that strip until it reports a visible area);
        // on a very short area the bottom clamp wins over the band
        // so the compass is never the part that disappears.
        val startTop = (area.centerY - totalH / 2f)
            .coerceAtLeast(area.cardTop)
            .coerceAtMost(maxTop)
        return Layout(area.left + EDGE, btn, pillH, gap, startTop)
    }

    fun pillRects(area: CarVisibleArea): List<CarRailPillRect> {
        val l = layout(area)
        return CarRailPill.values().mapIndexed { i, pill ->
            val top = l.startTop + i * (l.pillH + l.gap)
            CarRailPillRect(pill, l.left, top, l.left + l.btn, top + l.pillH)
        }
    }

    fun pillRect(area: CarVisibleArea, pill: CarRailPill): CarRailPillRect =
        pillRects(area).first { it.pill == pill }

    fun rects(area: CarVisibleArea): List<CarRailRect> {
        val l = layout(area)
        val pillsH = CarRailPill.values().size * (l.pillH + l.gap)
        return CarRailButton.values().mapIndexed { i, button ->
            val top = l.startTop + pillsH + i * (l.btn + l.gap)
            CarRailRect(button, l.left, top, l.left + l.btn, top + l.btn)
        }
    }
}

/** Split/off-screen compact mode (Param, 2026-12-12): when the
 *  host gives the map only part of the surface, hide all controls;
 *  keep speed limit + current speed, ETA and turn-by-turn (smaller
 *  maneuver bar, smaller ETA, no lanes in the bar). */
object CarCompactMode {
    const val WIDTH_FRACTION = 0.72f
    const val HEIGHT_FRACTION = 0.62f
    fun isCompact(area: CarVisibleArea, surfaceW: Float, surfaceH: Float): Boolean {
        if (!area.reported || surfaceW <= 0f || surfaceH <= 0f) return false
        return area.width <= surfaceW * WIDTH_FRACTION ||
            area.height <= surfaceH * HEIGHT_FRACTION
    }

    /** Compact contract (Param, 2026-12-12): NO controls at all —
     *  no surface rail/pills and no host action strip; the host's
     *  large ETA card is replaced by the surface's smaller ETA
     *  pill (always drawn in compact); maneuver bar is smaller
     *  with no lane strip; speed limit + current speed stay. */
    fun hostControlsVisible(compact: Boolean): Boolean = !compact
    fun hostEtaCardVisible(compact: Boolean): Boolean = !compact
    fun surfaceEtaAlwaysDrawn(compact: Boolean): Boolean = compact
    fun laneStripVisible(compact: Boolean, maneuverDistanceM: Double, speedMs: Double): Boolean =
        !compact && ManeuverLogic.shouldShowLaneGuidance(maneuverDistanceM, speedMs)
}
