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

    /** Bitmap viewport anchor baked into fetched frames (0.5,0.60);
     *  the on-screen puck anchor is [CarVehicleAnchor] (locked
     *  layout 2026-12-13), and frames are shifted onto it. */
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

/** Simplified car layout (Param, 2026-12-19): NO controls
 *  on the right side at all — right half is route + speed
 *  limit / current speed only (host car icon stays). The
 *  status pill (transport / comma internet / phone-to-comma
 *  GPS dots, status only), the Recenter/Mute/More column
 *  and the More panel all sit in the left gap right of the
 *  host cards. Everything else that existed — alternate
 *  routes, search, pin, zoom +/-, north, GPS toggle, globe
 *  status — lives behind More, hidden until tapped
 *  (merge-standards rule: nothing dropped). Our duplicate
 *  close X is removed entirely; the host ETA X / host End
 *  action is the only cancel/end control. Compact keeps no
 *  surface controls. */
enum class CarRailButton { HOME, GLOBE, SATELLITE, MUTE, COMPASS, RECENTER, ZOOM_IN, ZOOM_OUT, ALTERNATE_ROUTES, SEARCH, PIN, MORE }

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
    const val GAP = 8f
    const val EDGE = 12f
    /** Width reserved at the HUD left (gap right of the host
     *  cards) for the primary control column; surface
     *  cards/pills anchor right of it. */
    const val RESERVED = EDGE + BUTTON + 8f
    /** Label drawn under each primary/panel button. */
    const val LABEL_H = 18f
    const val STATUS_PILL_H = 34f
    const val STATUS_PILL_W = 204f
    /** More panel: 2 columns beside the primary column, so
     *  even expanded it stays on the left/gap side. */
    const val PANEL_COLS = 2
    const val PANEL_CELL_W = 76f
    const val PANEL_CELL_H = 68f
    const val PANEL_PAD = 8f
    const val PANEL_HEADER_H = 44f

    /** Always-visible gap/left column, top-to-bottom. */
    val PRIMARY_BUTTONS = listOf(
        CarRailButton.RECENTER, CarRailButton.MUTE, CarRailButton.MORE
    )
    /** Status-pill dots, left-to-right: transport, comma
     *  internet, phone-to-comma GPS. Dots, not buttons; the
     *  globe/GPS actions are preserved in the More panel. */
    val STATUS_BUTTONS = listOf(
        CarRailButton.HOME, CarRailButton.GLOBE, CarRailButton.SATELLITE
    )
    /** Behind More while navigating. No cancel X here: the
     *  host ETA X is the only close control (2026-12-19). */
    val MORE_BUTTONS_NAV = listOf(
        CarRailButton.ALTERNATE_ROUTES, CarRailButton.SEARCH,
        CarRailButton.PIN, CarRailButton.ZOOM_IN,
        CarRailButton.ZOOM_OUT, CarRailButton.COMPASS,
        CarRailButton.SATELLITE, CarRailButton.GLOBE
    )
    /** Nav-only buttons (tap gating in NavScreen). */
    val NAV_ONLY_BUTTONS = listOf(
        CarRailButton.ALTERNATE_ROUTES, CarRailButton.PIN
    )
    /** Behind More while idle: nav-only actions stay hidden,
     *  exactly as before (alt/pin were navigating-only). */
    val MORE_BUTTONS_IDLE =
        MORE_BUTTONS_NAV.filterNot { it in NAV_ONLY_BUTTONS }

    fun moreButtons(navigating: Boolean): List<CarRailButton> =
        if (navigating) MORE_BUTTONS_NAV else MORE_BUTTONS_IDLE

    fun label(button: CarRailButton): String = when (button) {
        CarRailButton.RECENTER -> "Recenter"
        CarRailButton.MUTE -> "Mute"
        CarRailButton.MORE -> "More"
        CarRailButton.ALTERNATE_ROUTES -> "Alt routes"
        CarRailButton.SEARCH -> "Search"
        CarRailButton.PIN -> "Pin"
        CarRailButton.ZOOM_IN -> "Zoom +"
        CarRailButton.ZOOM_OUT -> "Zoom −"
        CarRailButton.COMPASS -> "North"
        CarRailButton.SATELLITE -> "GPS"
        CarRailButton.GLOBE -> "Net"
        CarRailButton.HOME -> "Link"
    }

    /** Tapping these keeps the panel open for repeat taps. */
    fun keepsPanelOpen(button: CarRailButton): Boolean =
        button == CarRailButton.ZOOM_IN ||
            button == CarRailButton.ZOOM_OUT ||
            button == CarRailButton.COMPASS

    private fun topStart(area: CarVisibleArea, minTop: Float): Float {
        val startMin = if (area.reported) area.top + 8f else area.cardTop
        // minTop carries the raw visible-area top so the pill
        // never clips under a genuine host top bar; clamped so
        // a phantom top cannot push everything off-area.
        return if (area.reported)
            maxOf(startMin, minOf(minTop + 8f, area.bottom - 112f))
            else startMin
    }

    /** Scale for pill + primary column on short areas. */
    private fun primaryScale(area: CarVisibleArea, minTop: Float): Float {
        val avail = (area.bottom - topStart(area, minTop) - 8f)
            .coerceAtLeast(1f)
        val natural = STATUS_PILL_H + GAP +
            PRIMARY_BUTTONS.size * (BUTTON + LABEL_H) +
            (PRIMARY_BUTTONS.size - 1) * GAP
        return minOf(1f, avail / natural)
    }

    /** Status pill: top of the left gap, above the primary
     *  column (never on the right side). */
    fun statusPillRect(
        area: CarVisibleArea, minTop: Float = area.top
    ): CarEtaRect {
        val scale = primaryScale(area, minTop)
        // Left half only, even on narrow HUDs (review r2).
        val w = minOf(STATUS_PILL_W * scale,
            (area.width / 2f - EDGE).coerceAtLeast(1f))
        val left = area.left + EDGE
        val top = topStart(area, minTop)
        return CarEtaRect(left, top, left + w,
            top + STATUS_PILL_H * scale)
    }

    /** More panel geometry: immediately right of the primary
     *  gap column, top-aligned under the status pill, scaled
     *  to fit the HUD without reaching the speed cluster. */
    fun panelNaturalWidth(): Float =
        PANEL_COLS * PANEL_CELL_W + 2 * PANEL_PAD

    /** Notice pill left edge (full): right of the status pill. */
    fun noticeLeft(area: CarVisibleArea): Float =
        statusPillRect(area).right + GAP

    fun morePanelRect(
        area: CarVisibleArea, navigating: Boolean,
        minTop: Float = area.top,
        etaFallbackVisible: Boolean = false
    ): CarEtaRect {
        val rows = (moreButtons(navigating).size + PANEL_COLS - 1) /
            PANEL_COLS
        val header = if (navigating) PANEL_HEADER_H else 0f
        val naturalW = panelNaturalWidth()
        val naturalH = header + rows * PANEL_CELL_H + 2 * PANEL_PAD
        val scale0 = primaryScale(area, minTop)
        val panelLeft = area.left + EDGE + BUTTON * scale0 + GAP
        // Left half only + clear of the speed cluster (r2).
        val rightLimit = minOf(
            area.right - EDGE - SpeedHudPlacement.CLUSTER_W - GAP,
            area.left + area.width / 2f)
        val availW = (rightLimit - panelLeft).coerceAtLeast(1f)
        val topLimit = statusPillRect(area, minTop).bottom + GAP
        // Stop above the fallback ETA pill only when it is
        // actually shown, else use the full height (r1+r2).
        val bottomLimit = if (etaFallbackVisible)
            area.bottom - CarEtaPill.BOTTOM_MARGIN -
                CarEtaPill.FULL_FALLBACK_H - GAP
            else area.bottom - EDGE
        val availH = (bottomLimit - topLimit).coerceAtLeast(1f)
        val scale = minOf(1f, availW / naturalW, availH / naturalH)
        val w = naturalW * scale
        val h = naturalH * scale
        return CarEtaRect(panelLeft, topLimit,
            panelLeft + w, topLimit + h)
    }

    private fun moreRects(
        area: CarVisibleArea, navigating: Boolean, minTop: Float,
        etaFallbackVisible: Boolean = false
    ): List<CarRailRect> {
        val panel = morePanelRect(area, navigating, minTop,
            etaFallbackVisible)
        val rows = (moreButtons(navigating).size + PANEL_COLS - 1) /
            PANEL_COLS
        val header = if (navigating) PANEL_HEADER_H else 0f
        val scale = panel.width / panelNaturalWidth()
        val btn = BUTTON * scale
        return moreButtons(navigating).mapIndexed { i, button ->
            val col = i % PANEL_COLS
            val row = i / PANEL_COLS
            val cellLeft = panel.left + PANEL_PAD * scale +
                col * PANEL_CELL_W * scale
            val cellTop = panel.top + (PANEL_PAD + header) * scale +
                row * PANEL_CELL_H * scale
            val left = cellLeft + (PANEL_CELL_W * scale - btn) / 2f
            CarRailRect(button, left, cellTop, left + btn, cellTop + btn)
        }
    }

    /**
     * Primary column (always) + More panel buttons (only when
     * [moreExpanded]). Every rect inside [area] on the
     * left/gap side; nothing is drawn on the right side.
     */
    fun rects(
        area: CarVisibleArea, navigating: Boolean = false,
        minTop: Float = area.top, moreExpanded: Boolean = false,
        etaFallbackVisible: Boolean = false
    ): List<CarRailRect> {
        val scale = primaryScale(area, minTop)
        val btn = BUTTON * scale
        val labelH = LABEL_H * scale
        val gap = GAP * scale
        val x = area.left + EDGE
        var top = statusPillRect(area, minTop).bottom + gap
        val out = mutableListOf<CarRailRect>()
        for (button in PRIMARY_BUTTONS) {
            out += CarRailRect(button, x, top, x + btn, top + btn)
            top += btn + labelH + gap
        }
        if (moreExpanded) out += moreRects(area, navigating, minTop,
            etaFallbackVisible)
        return out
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
    /** Left inset at/above this = host NavigationTemplate cards
     *  (widescreen cards ~19% of 1920; dock inset <=10%). */
    const val HOST_CARD_LEFT_FRACTION = 0.15f
    /** Host NavigationTemplate cards inset the HUD area far
     *  left: gap column sits right of the inset inside the HUD. */
    fun isHostCardInset(area: CarVisibleArea, surfaceW: Float): Boolean =
        area.reported && surfaceW > 0f &&
            area.left >= surfaceW * HOST_CARD_LEFT_FRACTION
    /** Left reserve inside HUD area for surface cards/pills:
     *  compact panel edge; full clears the gap control column
     *  (simplified layout, 2026-12-19). */
    fun leftReserve(compact: Boolean): Float =
        if (compact) MANEUVER_LEFT_COMPACT else CarControlRail.RESERVED
    /** Height at/below this = true top/bottom split, not host bars. */
    const val HEIGHT_FRACTION = 0.50f
    // NOTE: a left inset is NOT a compact trigger (2026-12-15
    // v91 photo): the host NavigationTemplate maneuver + ETA
    // cards occupy the left ~47% persistently, so the stable
    // area (smallest always-visible rect) is inset from the left
    // exactly like a left split panel — indistinguishable
    // geometrically, and it hid the whole control rail in full
    // view. Compact is only a right panel or a height split;
    // a genuine left panel keeps full controls (rail may sit
    // under that panel, but false-compact on every LHD
    // navigation is worse).
    /** AA bottom bar reserve when host has not reported an area:
     *  HUD bottom sits above the bar, never behind it. */
    const val AA_BAR_RESERVE = 84f
    /** Banner offset from the HUD/panel top edge: extreme top
     *  (Param, 2026-12-13), reported or not — the old unreported
     *  legacy clearance below the host's top strip is gone. */
    const val MANEUVER_TOP = 8f
    /** Compact banner offset from the panel's left edge. */
    const val MANEUVER_LEFT_COMPACT = 8f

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
        val heightSplit = (panel?.height ?: area.height) <= surfaceH * HEIGHT_FRACTION
        return rightSplit || heightSplit
    }

    /** HUD layout area, distinct from map visible area. Full:
     *  left/top anchor to the SURFACE corner (0,0), ignoring
     *  visible AND stable insets — on Param's head unit those
     *  insets are phantom host-template reservations (2026-12-13
     *  photo: empty map at the top/left, yet the banner floated
     *  a quarter-screen down and in; "Move turn banner top and
     *  left"). Right edge preserves the reported visible/stable
     *  right so speeds/cards never slide under a right panel,
     *  bottom at the visible/stable bottom (above the AA bar;
     *  reserve when unreported). Compact: the reported panel
     *  area itself, so the smaller banner stays inside the panel
     *  at its top-left. */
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
        // Full view: top at surface top; left at surface edge
        // unless host NavigationTemplate cards inset the visible
        // area far left (>=15%: maneuver+ETA cards, v91 photo) —
        // then HUD/rail anchor inside the visible area, right of
        // the cards, instead of drawing behind them at x=12.
        val left = if (isHostCardInset(area, surfaceW)) area.left else 0f
        val top = 0f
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
     *  the surface top (0), a compact bottom/offset panel starts
     *  at area.top — a hardcoded 8 drew the compact banner behind
     *  the host bar above the panel. */
    fun maneuverTop(area: CarVisibleArea): Float = area.top + MANEUVER_TOP

    /** Compact contract (Param, 2026-12-12): NO surface controls
     *  — no rail; host RoutingInfo/TravelEstimate carry maneuver
     *  (with lanes) + ETA in both modes (NF-2), compact host End
     *  keeps ETA-X cancel-next semantics, speed limit + current
     *  speed stay. Surface ETA pill is fallback-only, when the
     *  host estimate cannot exist (see surfaceEtaFallbackVisible);
     *  fallback has no X — host ETA X / host End only. */
    /** Locked layout (Param, 2026-12-14): while navigating, NO
     *  host action strip — it renders extra buttons top-right
     *  (Alt/Routes/Bookmark/End) duplicating the surface rail +
     *  ETA action row; only speeds belong on the right.
     *  NavigationTemplate REQUIRES an action strip, so while
     *  navigating/compact the strip is Action.APP_ICON only
     *  (no Search/Alt/End buttons). Idle full keeps
     *  Search/Home/Work. Param (2026-12-14): Search hung
     *  visible while navigating — that was the error fallback
     *  strip after build() threw on the missing strip. */
    fun hostControlsVisible(compact: Boolean, hasNav: Boolean = false): Boolean =
        !compact && !hasNav
    /** Idle host strip actions, in order (Search idle-only).
     *  NavScreen builds the strip from this list. */
    fun idleHostActions(): List<CarHostAction> =
        listOf(CarHostAction.SEARCH, CarHostAction.HOME,
            CarHostAction.WORK)
    /** Navigating/compact strip: APP_ICON placeholder only —
     *  template build() throws without a strip, and any real
     *  button would hang over the map on button presses. */
    fun navHostActions(compact: Boolean = false, hasNav: Boolean = true): List<CarHostAction> =
        if (compact && hasNav) listOf(CarHostAction.APP_ICON, CarHostAction.END)
        else listOf(CarHostAction.APP_ICON)
    /** Single source for host strip in every state. */
    fun hostActions(compact: Boolean, hasNav: Boolean): List<CarHostAction> =
        if (hostControlsVisible(compact, hasNav)) idleHostActions()
        else navHostActions(compact, hasNav)
    /** Merge standards + our logic (Param, 2026-12-15): host
     *  TravelEstimate is the ETA when it exists (NF-2, no
     *  duplicate surface card); when no real distance+ETA pair
     *  backs it the host card vanishes entirely, so the surface
     *  fallback pill restores the partial truth + destination
     *  name instead of showing nothing. */
    fun surfaceEtaFallbackVisible(hostEstimatePresent: Boolean): Boolean =
        !hostEstimatePresent
}

/** Surface fallback ETA card geometry (layer 2, pure): drawn
 *  only when the host TravelEstimate cannot exist. Full and
 *  compact: bottom-left card, two text rows, NO close X —
 *  the host ETA X / host End is the only cancel control
 *  (Param, 2026-12-19). */
data class CarEtaRect(
    val left: Float, val top: Float, val right: Float, val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    fun contains(x: Float, y: Float): Boolean =
        x >= left && x <= right && y >= top && y <= bottom
}

enum class CarHostAction(val title: String) {
    SEARCH("Search"), HOME("Home"), WORK("Work"), APP_ICON("AppIcon"), END("End")
}

// No SEARCH: hanging search button on car while navigating
// removed (Param, 2026-12-14); alt/pin/more remain.
enum class CarEtaAction { ALTERNATE_ROUTES, PIN }

object CarEtaPill {
    const val BOTTOM_MARGIN = 16f
    const val FULL_W = 360f
    /** Full fallback height: two text rows, smaller card
     *  (simplified layout, 2026-12-19 diagram). */
    const val FULL_FALLBACK_H = 88f
    const val COMPACT_W = 340f
    const val COMPACT_H = 84f

    data class Layout(val pill: CarEtaRect)

    /** Null when even a minimal card cannot fit left of the
     *  speed cluster (narrow panel) — draw nothing rather than
     *  slide under the cluster. Fixed card width so the rows
     *  never jump as numbers change. */
    fun layout(
        area: CarVisibleArea, compact: Boolean,
        clusterW: Float, clusterEdge: Float,
        leftReserve: Float? = null
    ): Layout? {
        val reserved = leftReserve ?: if (compact)
            CarCompactMode.MANEUVER_LEFT_COMPACT
            else CarControlRail.RESERVED
        var maxW = area.width - reserved - clusterW - clusterEdge - 24f
        // Full card stays in the left half on wide screens
        // (locked layout); narrow screens may cross it rather
        // than vanish.
        if (!compact && area.width >= 760f) {
            maxW = minOf(maxW, area.width * 0.5f - reserved - 8f)
        }
        if (maxW < 120f) return null
        val cardW = minOf(if (compact) COMPACT_W else FULL_W, maxW)
        val cardH = if (compact) COMPACT_H else FULL_FALLBACK_H
        val left = area.left + reserved
        val bottom = area.bottom - BOTTOM_MARGIN
        val pill = CarEtaRect(left, bottom - cardH, left + cardW, bottom)
        return Layout(pill)
    }

    /** Text left inset (no close X any more). */
    fun textLeftInset(layout: Layout): Float = 16f
}
