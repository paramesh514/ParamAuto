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
 *  maneuver bar, smaller ETA, no lanes in the bar).
 *
 *  Detection uses the STABLE area when the host reports one: it
 *  excludes system bars and split panels but not host template
 *  cards, so a card inset (visible area only) stays FULL while a
 *  real panel (stable area inset) is compact. Without a stable
 *  area the visible area is used with relative thresholds. */
object CarCompactMode {
    /** Right edge at/below this = another app panel on the right. */
    const val RIGHT_PANEL_FRACTION = 0.78f
    /** Height at/below this = true top/bottom split, not host bars. */
    const val HEIGHT_FRACTION = 0.50f
    /** Left edge at/after this fraction = a left-side split panel
     *  (RHD / media card on the left) when the STABLE area is inset
     *  that far; a visible-only left inset is a host template card
     *  (2026-12-12 screenshot: left 520, top 200 on 1280x720 stayed
     *  FULL). Without a stable area, the top must also be within
     *  [LEFT_PANEL_MAX_TOP_FRACTION] of the height — relative, so a
     *  tall top status bar on a 1080p/1440p RHD unit (56-80px)
     *  still reads as a side split, not full. */
    const val LEFT_PANEL_FRACTION = 0.22f
    const val LEFT_PANEL_MAX_TOP_FRACTION = 0.14f
    /** AA bottom bar reserve when host has not reported an area:
     *  HUD bottom sits above the bar, never behind it. */
    const val AA_BAR_RESERVE = 84f
    const val MANEUVER_TOP = 8f
    /** Banner top before the first host callback: legacy clearance
     *  below the host's own top strip. */
    const val MANEUVER_TOP_UNREPORTED = 22f

    fun isCompact(
        area: CarVisibleArea, surfaceW: Float, surfaceH: Float,
        stable: CarVisibleArea? = null
    ): Boolean {
        if (!area.reported || surfaceW <= 0f || surfaceH <= 0f) return false
        // Full view (2026-12-12 screenshot): host template cards
        // obscure the LEFT/top, shrinking visible width/height —
        // that alone falsely read compact, hiding all controls and
        // pushing the banner mid-screen. Compact ONLY on a real
        // split. A small square / 3:4 portrait FULL-screen head
        // unit is full: its area fills the surface, so no split
        // inset exists to detect — never classify by aspect/size
        // alone. A widescreen split wider than RIGHT_PANEL_FRACTION
        // keeps full controls, which fit at that width; hudArea
        // still keeps the HUD left of that panel.
        val panel = stable?.takeIf { it.reported }
        val rightSplit = (panel?.right ?: area.right) <= surfaceW * RIGHT_PANEL_FRACTION
        val leftSplit = if (panel != null) {
            panel.left >= surfaceW * LEFT_PANEL_FRACTION
        } else {
            area.left >= surfaceW * LEFT_PANEL_FRACTION &&
                area.top <= surfaceH * LEFT_PANEL_MAX_TOP_FRACTION
        }
        val heightSplit = (panel?.height ?: area.height) <= surfaceH * HEIGHT_FRACTION
        return rightSplit || leftSplit || heightSplit
    }

    /** HUD layout area, distinct from map visible area. Full:
     *  left/top anchor to the STABLE area (system dock/status bar
     *  excluded, host-card insets ignored so controls stay left and
     *  the banner at the extreme top), right edge preserves the
     *  reported visible/stable right so speeds/cards never slide
     *  under a right panel, bottom at the visible bottom (above
     *  the AA bar; reserve when unreported). Compact: the reported
     *  panel area itself. */
    fun hudArea(
        area: CarVisibleArea, surfaceW: Float, surfaceH: Float, compact: Boolean,
        stable: CarVisibleArea? = null
    ): CarVisibleArea {
        val panel = stable?.takeIf { it.reported }
        if (compact && area.reported) {
            // Intersect with the stable panel: out-of-order
            // callbacks must not let the bottom HUD dip behind
            // the AA bar / split panel (r4 high). A degenerate
            // intersection (stale panel vs fresh visible area)
            // falls back to whichever rect is usable on-surface.
            var left = area.left
            var top = area.top
            var right = area.right
            var bottom = area.bottom
            if (panel != null) {
                left = maxOf(left, panel.left)
                top = maxOf(top, panel.top)
                right = minOf(right, panel.right)
                bottom = minOf(bottom, panel.bottom)
                if (right <= left || bottom <= top) {
                    val panelUsable = panel.right > panel.left &&
                        panel.bottom > panel.top &&
                        panel.left < surfaceW && panel.top < surfaceH &&
                        panel.right > 0f && panel.bottom > 0f
                    val src = if (panelUsable) panel else area
                    left = src.left; top = src.top
                    right = src.right; bottom = src.bottom
                }
            }
            return sanitized(left, top, right, bottom, surfaceW, surfaceH, reported = true)
        }
        var left = panel?.left ?: 0f
        var top = panel?.top ?: 0f
        var right = if (area.reported) area.right else surfaceW
        if (panel != null) right = minOf(right, panel.right)
        var bottom = if (area.reported) area.bottom
            else (surfaceH - AA_BAR_RESERVE).coerceAtLeast(surfaceH * 0.5f)
        if (panel != null) bottom = minOf(bottom, panel.bottom)
        // Preserve reported: before the first host callback the
        // rail/cards must still clear the host button band via
        // cardTop (120), not the reported-edge 12.
        return sanitized(left, top, right, bottom, surfaceW, surfaceH, area.reported)
    }

    /** Never negative width/height (r4 high): a stale stable area
     *  (panel.left >= surfaceW after a shrink, surfaceW == 0)
     *  resets that axis to the full surface instead of leaving
     *  right <= left. Bounds clamp onto the surface first. */
    private fun sanitized(
        leftIn: Float, topIn: Float, rightIn: Float, bottomIn: Float,
        surfaceW: Float, surfaceH: Float, reported: Boolean
    ): CarVisibleArea {
        val w = surfaceW.coerceAtLeast(0f)
        val h = surfaceH.coerceAtLeast(0f)
        var left = leftIn.coerceIn(0f, w)
        var top = topIn.coerceIn(0f, h)
        var right = rightIn.coerceIn(0f, w)
        var bottom = bottomIn.coerceIn(0f, h)
        if (right <= left) { left = 0f; right = w }
        if (bottom <= top) { top = 0f; bottom = h }
        return CarVisibleArea(left, top, right, bottom, reported)
    }

    /** Banner at the extreme top of the HUD area: full HUD top is
     *  the stable top, but a compact bottom/offset panel starts at
     *  area.top — a hardcoded 8 drew the banner behind the host
     *  bar above the panel. Unreported keeps legacy clearance. */
    fun maneuverTop(area: CarVisibleArea): Float =
        if (area.reported) area.top + MANEUVER_TOP else MANEUVER_TOP_UNREPORTED
    fun maneuverLeft(area: CarVisibleArea, compact: Boolean): Float =
        area.left + if (compact) 10f else CarControlRail.RESERVED
    fun maneuverWidth(compact: Boolean): Float = if (compact) 290f else 440f
    fun maneuverHeight(compact: Boolean, hasLanes: Boolean): Float =
        if (compact) 68f else if (hasLanes) 148f else 104f

    /** Compact contract (Param, 2026-12-12): NO controls at all —
     *  no surface rail/pills and no host action strip; maneuver
     *  bar is smaller with no lane strip; speed limit + current
     *  speed stay. The surface ETA pill is the ETA in BOTH modes
     *  (the host card cannot carry our X, and on Param's head
     *  unit it may not render at all): full mode draws the X
     *  close/end-route button on the ETA pill, compact hides it
     *  with every other control. */
    fun hostControlsVisible(compact: Boolean): Boolean = !compact
    fun hostEtaCardVisible(compact: Boolean): Boolean = false
    fun surfaceEtaAlwaysDrawn(compact: Boolean): Boolean = true
    fun etaCloseVisible(compact: Boolean): Boolean = !compact
    fun laneStripVisible(compact: Boolean, maneuverDistanceM: Double, speedMs: Double): Boolean =
        !compact && ManeuverLogic.shouldShowLaneGuidance(maneuverDistanceM, speedMs)
}

/** Surface ETA pill geometry (layer 2, pure): one layout shared
 *  by CarMapRenderer (draws it) and NavScreen (hit-tests the X),
 *  so the close button tapped is exactly the one drawn. Full
 *  mode reserves a [CLOSE_W] segment at the pill's right end for
 *  the X (full pill height = touch target); compact has none. */
data class CarEtaRect(
    val left: Float, val top: Float, val right: Float, val bottom: Float
) {
    val width: Float get() = right - left
    fun contains(x: Float, y: Float): Boolean =
        x >= left && x <= right && y >= top && y <= bottom
}

object CarEtaPill {
    const val CLOSE_W = 44f
    const val TEXT_PAD = 32f
    const val BOTTOM_MARGIN = 16f

    data class Layout(val pill: CarEtaRect, val close: CarEtaRect?)

    /** Null when even a minimal pill cannot fit left of the
     *  speed cluster (narrow panel) — draw nothing rather than
     *  slide under the cluster. */
    fun layout(
        area: CarVisibleArea, compact: Boolean, textWidth: Float,
        clusterW: Float, clusterEdge: Float
    ): Layout? {
        val reserved = if (compact) 10f else CarControlRail.RESERVED
        val maxW = area.width - reserved - clusterW - clusterEdge - 24f
        if (maxW < 60f) return null
        val closeW = if (CarCompactMode.etaCloseVisible(compact)) CLOSE_W else 0f
        val pillW = minOf(textWidth + TEXT_PAD + closeW, maxW)
        val pillH = if (compact) 30f else 40f
        val left = area.left + reserved
        val bottom = area.bottom - BOTTOM_MARGIN
        val pill = CarEtaRect(left, bottom - pillH, left + pillW, bottom)
        val close = if (closeW > 0f) {
            CarEtaRect(pill.right - closeW, pill.top, pill.right, pill.bottom)
        } else null
        return Layout(pill, close)
    }

    /** Width left for the ETA text once padding + X are reserved. */
    fun textMaxWidth(layout: Layout): Float =
        (layout.pill.width - TEXT_PAD - (layout.close?.width ?: 0f))
            .coerceAtLeast(0f)
}
