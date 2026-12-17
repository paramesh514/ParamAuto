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

/** Split control columns (Param, 2026-12-15, approved diagram
 *  paramauto-layout-v93d): host NavigationTemplate cards own the
 *  left, so map controls sit immediately right of the host-card
 *  inset as a vertical column — North,
 *  recenter, Zoom +/− pill (plus/minus last) — and status icons
 *  (transport, Globe comma internet, Satellite phone-to-comma GPS,
 *  Mute) form a vertical column at the extreme right, starting
 *  below the host car icon at the top-right. Same button
 *  size/style as the previous single rail. Speed cluster sits
 *  bottom-right left of the status column (SpeedHudPlacement). */
enum class CarRailButton { HOME, GLOBE, SATELLITE, MUTE, COMPASS, RECENTER, ZOOM_IN, ZOOM_OUT, ALTERNATE_ROUTES, SEARCH, PIN, MORE, ETA_X }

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

    /** Width reserved at the left of the HUD area for cards that
     *  must clear the gap column. The column always sits inside
     *  the HUD/visible area (right of the host-card inset), so
     *  this reserve always applies in full mode. */
    const val RESERVED = EDGE + BUTTON + 8f

    /** Gap column top-to-bottom: North first, zoom pill last. */
    val LEFT_BUTTONS = listOf(
        CarRailButton.COMPASS, CarRailButton.RECENTER,
        CarRailButton.ZOOM_IN, CarRailButton.ZOOM_OUT
    )
    /** Extreme-right status column top-to-bottom. */
    val RIGHT_BUTTONS = listOf(
        CarRailButton.HOME, CarRailButton.GLOBE,
        CarRailButton.SATELLITE, CarRailButton.MUTE
    )
    /** Former ETA-card bottom buttons (Param, 2026-12-15),
     *  below the status group on the right while navigating:
     *  alternate routes, search, pin/bookmark, more, ETA X
     *  (cancel next destination). */
    val ETA_BUTTONS = listOf(
        CarRailButton.ALTERNATE_ROUTES, CarRailButton.SEARCH,
        CarRailButton.PIN, CarRailButton.MORE, CarRailButton.ETA_X
    )

    /**
     * Both columns for [area] (the HUD area). The gap column
     * anchors at the HUD area's left edge — which hudArea sets
     * to the host-reported visible-area left inset when the
     * NavigationTemplate direction/ETA cards occupy the left —
     * so every button is inside the area the host guarantees
     * unoccluded (SurfaceCallback.onVisibleAreaChanged). It
     * must NOT anchor at the surface edge left of that inset:
     * the visible rect is one rectangle right of the cards and
     * carries no vertical gap bounds between them, so a
     * surface-edge column centred vertically draws behind the
     * direction card (North hidden) and the ETA card
     * (recenter/zoom clipped) — v96/97 highway photo,
     * 2026-12-17. Gap column is vertically centred in the HUD;
     * status column starts one button below the top at the
     * extreme right, clear of the host car icon. Scales down
     * on short areas. Before the host reports an area, cardTop
     * clears its button band.
     */
    fun rects(area: CarVisibleArea, navigating: Boolean = false, minTop: Float = area.top): List<CarRailRect> {
        val startMin = if (area.reported) area.top + 8f else area.cardTop
        // hudArea.top is forced 0 in full mode; minTop carries
        // the raw visible-area top so North never clips under a
        // genuine host top bar (review r2). Left column only:
        // applying it to avail/right column shrank all right
        // buttons on card insets (review r3 F1). Clamped so a
        // phantom top near the bottom cannot push the column
        // off-area or crush it below usable size.
        val leftStartMin = if (area.reported)
            maxOf(startMin, minOf(minTop + 8f, area.bottom - 112f))
            else startMin
        val avail = (area.bottom - startMin - 8f).coerceAtLeast(1f)
        // Tallest column: host car-icon reserve + 4 status
        // buttons (+ 5 ETA buttons and a double group gap while
        // navigating); gap column has 2 gaps (zoom pill halves
        // adjacent).
        val naturalH = if (navigating) 10 * BUTTON + 10 * GAP
            else 5 * BUTTON + 4 * GAP
        val scale = minOf(1f, avail / naturalH)
        val btn = BUTTON * scale
        val gap = GAP * scale
        val leftAvail = (area.bottom - leftStartMin - 8f).coerceAtLeast(1f)
        val leftScale = minOf(1f, leftAvail / (4 * BUTTON + 2 * GAP))
        val leftBtn = BUTTON * leftScale
        val leftGap = GAP * leftScale
        val leftX = area.left + EDGE
        val rightX = (area.right - EDGE - btn).coerceAtLeast(leftX + leftBtn + gap)
        // Gap column centred in the HUD height, clamped on-area.
        val leftH = 4 * leftBtn + 2 * leftGap
        val leftTop = (area.centerY - leftH / 2f)
            .coerceIn(leftStartMin,
                (area.bottom - leftH - 8f).coerceAtLeast(leftStartMin))
        val rightButtons = if (navigating) RIGHT_BUTTONS + ETA_BUTTONS
            else RIGHT_BUTTONS
        val rightH = rightButtons.size * btn +
            (rightButtons.size - 1) * gap + if (navigating) gap else 0f
        // Below the host car icon (top-right, Param 2026-12-15).
        val rightTop = (startMin + btn + gap)
            .coerceAtMost((area.bottom - rightH - 8f).coerceAtLeast(startMin))
        val out = mutableListOf<CarRailRect>()
        var top = leftTop
        for ((i, button) in LEFT_BUTTONS.withIndex()) {
            if (i > 0 && button != CarRailButton.ZOOM_OUT) top += leftGap
            out += CarRailRect(button, leftX, top, leftX + leftBtn, top + leftBtn)
            top += leftBtn
        }
        top = rightTop
        for ((i, button) in rightButtons.withIndex()) {
            if (i > 0) top += gap
            // Extra gap separates status group from ETA group.
            if (button == CarRailButton.ALTERNATE_ROUTES) top += gap
            out += CarRailRect(button, rightX, top, rightX + btn, top + btn)
            top += btn
        }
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
     *  compact panel edge (no surface controls); full always
     *  the rail reserve — the gap column sits inside the HUD
     *  area right of the host-card inset (2026-12-17), so
     *  cards/pills must clear it there too. */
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
     *  compact fallback keeps its X, full fallback needs none
     *  (right column carries ETA X + action buttons). */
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
 *  only when the host TravelEstimate cannot exist. Full:
 *  bottom-left text card (right column carries alt/search/pin/
 *  more/X). Compact: smaller card with X + two text rows.
 *  One layout shared by CarMapRenderer (draws) and NavScreen
 *  (hit-tests compact X), so tapped = drawn. */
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
enum class CarEtaAction { ALTERNATE_ROUTES, PIN, MORE }

object CarEtaPill {
    const val CLOSE_W = 44f
    const val BOTTOM_MARGIN = 16f
    const val FULL_W = 440f
    /** Full fallback height: two text rows, no action row (the
     *  right column carries alt/search/pin/more/X, 2026-12-15). */
    const val FULL_FALLBACK_H = 104f
    const val COMPACT_W = 340f
    const val COMPACT_H = 84f

    data class Layout(
        val pill: CarEtaRect,
        val close: CarEtaRect?
    )

    /** Null when even a minimal card cannot fit left of the
     *  speed cluster (narrow panel) — draw nothing rather than
     *  slide under the cluster. Fixed card width so the rows
     *  never jump as numbers change. */
    fun layout(
        area: CarVisibleArea, compact: Boolean,
        clusterW: Float, clusterEdge: Float,
        leftReserve: Float? = null, closeVisible: Boolean = compact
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
        val close = if (closeVisible)
            CarEtaRect(pill.left, pill.top, pill.left + CLOSE_W, pill.top + CLOSE_W)
            else null
        return Layout(pill, close)
    }

    /** Text left inset: right of the X when shown, else 16. */
    fun textLeftInset(layout: Layout): Float =
        if (layout.close != null) CLOSE_W + 8f else 16f
}
