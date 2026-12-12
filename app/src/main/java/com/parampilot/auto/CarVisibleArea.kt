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

/** The fixed left control rail (I-50): zoom +/-, re-centre, compass,
 *  drawn on the surface so the controls are always visible at the
 *  left edge like Google Maps, instead of the host's map action
 *  strip, which fades and sits on the right. */
enum class CarRailButton { ZOOM_IN, ZOOM_OUT, RECENTER, COMPASS }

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

object CarControlRail {
    const val BUTTON = 48f
    const val GAP = 10f
    const val EDGE = 14f

    /** Width the rail reserves at the left of the visible area;
     *  cards and pills start right of this. */
    const val RESERVED = EDGE + BUTTON + 14f

    fun rects(area: CarVisibleArea): List<CarRailRect> {
        val buttons = CarRailButton.values()
        // Scale down on short areas so rail never overflows bottom.
        val avail = (area.height - 16f).coerceAtLeast(120f)
        val scale = minOf(1f, avail / (buttons.size * BUTTON + (buttons.size - 1) * GAP))
        val btn = BUTTON * scale; val gap = GAP * scale
        val totalH = buttons.size * btn + (buttons.size - 1) * gap
        val maxTop = (area.bottom - totalH - 8f).coerceAtLeast(area.top + 8f)
        val startTop = (area.centerY - totalH / 2f).coerceIn(area.top + 8f, maxTop)
        val left = area.left + EDGE
        return buttons.mapIndexed { i, button ->
            val top = startTop + i * (btn + gap)
            CarRailRect(button, left, top, left + btn, top + btn)
        }
    }
}
