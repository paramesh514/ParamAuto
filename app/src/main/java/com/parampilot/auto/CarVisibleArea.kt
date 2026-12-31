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
    val reported: Boolean,
    /** Left inset is host NavigationTemplate cards (gap is
     *  LEFT of inset), not a dock/panel (controls right of
     *  inset). Set by CarCompactMode.hudArea only. */
    val hostCardInset: Boolean = false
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
 *  in the middle or on the right side — right side is route
 *  + speed limit / current speed only (host car icon
 *  stays). ALL app controls sit in the left gap between
 *  the host turn card and host ETA bar: status pill
 *  (transport / Net / GPS, once only — tappable Net/GPS
 *  segments, no More duplicates), Recenter/Mute/More row,
 *  and the More panel (alt routes, search, pin, zoom +/-,
 *  north) filling the same gap when expanded. Our
 *  duplicate close X is removed; host ETA X / host End is
 *  the only cancel/end control. Compact keeps no surface
 *  controls. */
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
    /** Legacy reserve name kept for surface cards/pills: they
     *  now anchor at the surface left edge (fallback ETA sits
     *  where the host ETA bar would), not right of a column. */
    const val RESERVED = EDGE
    /** Label drawn under each primary/panel button. */
    const val LABEL_H = 14f
    const val STATUS_PILL_H = 48f
    const val STATUS_PILL_W = 300f
    /** Narrow-gap status pill floor (3 x 48px segments). */
    const val STATUS_PILL_MIN_W = 144f
    /** Minimum readable side-slot width (transient/ribbon). */
    const val SIDE_SLOT_MIN_W = 80f
    /** More panel: 4 columns inside the left gap, so even
     *  expanded it stays between the host cards. */
    const val PANEL_COLS = 4
    const val PANEL_CELL_W = 76f
    const val PANEL_CELL_H = 56f
    const val PANEL_PAD = 4f
    const val PANEL_HEADER_H = 52f
    /** Visual circle inside an expanded More cell; the full
     *  cell is the hit rect, so touch targets stay >=48px
     *  on 800x480 even though the panel scales to the gap
     *  (GeminiMax review 2026-12-20). */
    const val PANEL_BUTTON = 42f
    const val PANEL_CLOSE_HIT_W = 56f
    const val NOTICE_H = 34f
    const val NOTICE_MIN_H = 26f
    const val IDLE_CARD_MAX_W = 380f
    const val IDLE_CARD_MIN_W = 80f
    const val IDLE_CARD_GAP = 8f
    const val IDLE_CARD_H = 96f
    const val IDLE_ARRIVAL_DRIVEN_H = 118f
    const val IDLE_ARRIVAL_DRIVEN_COMPACT_H = 100f
    /** Primary row cell (button + label centred in it). */
    const val PRIMARY_CELL_W = 76f
    /** Widest left-gap cluster on a no-inset surface. */
    const val GAP_MAX_W = 420f
    /** Host turn card occupies roughly the top 37% of the
     *  HUD height; host ETA bar the bottom ~104px/25%. The
     *  exposed map between them on the left is the control
     *  gap (Param photo 2026-12-19, v109 controls sat in the
     *  middle at the visible-area inset). */
    const val TURN_CARD_FRACTION = 0.37f
    const val ETA_BAR_MIN_H = 104f
    const val ETA_BAR_FRACTION = 0.25f

    /** Always-visible left-gap row, left-to-right. */
    val PRIMARY_BUTTONS = listOf(
        CarRailButton.RECENTER, CarRailButton.MUTE, CarRailButton.MORE
    )
    /** Status-pill segments, left-to-right: transport, comma
     *  internet (Net), phone-to-comma GPS. GPS/Net live ONLY
     *  here (Param, 2026-12-19: no duplicates in More); the
     *  Net/GPS segments are tappable (toast / GPS toggle),
     *  transport is status only. */
    val STATUS_BUTTONS = listOf(
        CarRailButton.HOME, CarRailButton.GLOBE, CarRailButton.SATELLITE
    )
    /** Behind More while navigating. No cancel X (host ETA X
     *  only) and no GPS/Net duplicates (status pill only). */
    val MORE_BUTTONS_NAV = listOf(
        CarRailButton.ALTERNATE_ROUTES, CarRailButton.SEARCH,
        CarRailButton.PIN, CarRailButton.ZOOM_IN,
        CarRailButton.ZOOM_OUT, CarRailButton.COMPASS
    )
    /** Nav-only buttons (tap gating in NavScreen). */
    val NAV_ONLY_BUTTONS = listOf(
        CarRailButton.ALTERNATE_ROUTES, CarRailButton.PIN
    )
    /** Behind More while idle: nav-only actions stay hidden. */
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

    /**
     * The left gap between the host turn card (top-left) and
     * host ETA bar (bottom-left), in surface coordinates.
     * [area] is the HUD area: its left edge is the host-card
     * inset when cards are present (controls used to anchor
     * there, landing mid-screen in the v109 photo), so the
     * gap is the exposed strip LEFT of that inset, capped at
     * the surface midline. With no inset the gap is the left
     * [GAP_MAX_W] of the surface, same vertical band.
     * [minTop] is the raw visible-area top: the gap starts
     * below it and below the estimated turn-card bottom.
     */
    fun gapRect(
        area: CarVisibleArea, minTop: Float = area.top
    ): CarEtaRect {
        val gapLeft = if (area.hostCardInset) EDGE
            else area.left + EDGE
        val gapRight = if (area.hostCardInset) {
            minOf(area.left, area.right / 2f)
        } else {
            minOf(area.left + area.width / 2f, gapLeft + GAP_MAX_W)
        }
        var gapTop = maxOf(
            area.top + area.height * TURN_CARD_FRACTION,
            if (area.reported) minTop + 28f else area.cardTop)
        var gapBottom = area.bottom - maxOf(
            ETA_BAR_MIN_H, area.height * ETA_BAR_FRACTION)
        // Degenerate/phantom insets: shrink inside the real
        // gap above the ETA reserve; never jump onto the
        // host ETA bar. Only an inverted band shifts top up.
        // Never jump behind the host top bar (minTop).
        val maxTop = maxOf(area.top, area.bottom - 24f)
        val topFloor = if (area.reported)
            minOf(maxOf(area.top, minTop), maxTop) else area.top
        if (gapBottom - gapTop < 24f) {
            gapTop = maxOf(topFloor, gapBottom - 48f)
        }
        gapTop = gapTop.coerceIn(topFloor, maxTop)
        gapBottom = maxOf(gapTop + 24f,
            minOf(gapBottom, area.bottom))
        return CarEtaRect(gapLeft, gapTop,
            maxOf(gapLeft + 24f, gapRight - EDGE), gapBottom)
    }

    private fun collapsedNaturalW(): Float = maxOf(
        STATUS_PILL_W, PRIMARY_BUTTONS.size * PRIMARY_CELL_W)
    private fun collapsedNaturalH(statusVisible: Boolean = true): Float =
        (if (statusVisible) STATUS_PILL_H + 4f else 0f) +
            BUTTON + LABEL_H
    private fun collapsedScale(
        area: CarVisibleArea, minTop: Float,
        statusVisible: Boolean = true
    ): Float {
        val gap = gapRect(area, minTop)
        return minOf(1f, gap.width / collapsedNaturalW(),
            gap.height / collapsedNaturalH(statusVisible))
            .coerceAtLeast(0.1f)
    }
    /** Top of the collapsed cluster: top-aligned in the gap
     *  so a warning ribbon fits below it, above the ETA bar. */
    private fun collapsedTop(
        area: CarVisibleArea, minTop: Float
    ): Float = gapRect(area, minTop).top

    /** Bottom of collapsed cluster (pill+row+labels). */
    fun collapsedBottom(
        area: CarVisibleArea, minTop: Float = area.top,
        statusVisible: Boolean = true
    ): Float = collapsedTop(area, minTop) +
        collapsedNaturalH(statusVisible) *
        collapsedScale(area, minTop, statusVisible)

    /** Warning ribbons in the left gap: first full gap
     *  width below the cluster (fits 800x480 above ETA bar),
     *  second in the notice slot right of the status pill —
     *  two full-width rows cannot fit the gap height. */
    fun ribbonRect(
        area: CarVisibleArea, index: Int,
        minTop: Float = area.top, statusVisible: Boolean = true
    ): CarEtaRect {
        val gap = gapRect(area, minTop)
        if (index > 0) {
            // Hidden status: slot 1 stacks below slot 0.
            val top = statusSideSlotTop(area, minTop, statusVisible) +
                if (statusVisible) 0f else index * 34f
            return CarEtaRect(
                statusSideSlotLeft(area, minTop, statusVisible), top,
                gap.right, top + 30f)
        }
        val top = collapsedBottom(area, minTop, statusVisible) + 4f
        return CarEtaRect(gap.left, top, gap.right, top + 30f)
    }

    /** Idle notice pill below the collapsed cluster (shares
     *  slot 0 with warning ribbons; renderer lets safety
     *  ribbons win). Height clamps to the gap so 800x480
     *  keeps a 30px notice; null when < NOTICE_MIN_H fits
     *  instead of overlapping the primary row. */
    fun noticeRect(
        area: CarVisibleArea, minTop: Float = area.top,
        statusVisible: Boolean = true
    ): CarEtaRect? {
        val gap = gapRect(area, minTop)
        if (gap.width < 80f) return null
        val top = collapsedBottom(area, minTop, statusVisible) + 4f
        val availH = gap.bottom - top
        if (availH < NOTICE_MIN_H) return null
        return CarEtaRect(gap.left, top, gap.right,
            top + minOf(NOTICE_H, availH))
    }

    /** Blinker/BSM corner badges on car (Paramesh white
     *  circles, 2026-12-26): left badge just right of the
     *  host TBT banner top area, right badge in the
     *  top-right corner. This explicitly overrides the
     *  right-half route+speed-only rule for these two
     *  status glyphs only — they sit in the top band,
     *  clear of the TBT card, speed HUD (bottom-right)
     *  and ETA bar; route may pass underneath the
     *  translucent disc. Null when the surface is too
     *  narrow for both without overlapping. */
    data class BlinkerBsmCorners(
        val left: CarEtaRect, val right: CarEtaRect
    )

    /** Top bound for badges: below host strip when
     *  unreported, never above caller minTop. */
    private fun blinkerMinTop(
        area: CarVisibleArea, minTop: Float
    ): Float = if (area.reported) {
        maxOf(area.top, minTop) + EDGE
    } else {
        maxOf(area.cardTop, minTop)
    }

    private fun clearsEtaBar(
        area: CarVisibleArea, bottom: Float
    ): Boolean = bottom <= area.bottom -
        maxOf(ETA_BAR_MIN_H, area.height * ETA_BAR_FRACTION)

    fun blinkerBsmCornerRects(
        area: CarVisibleArea, minTop: Float = area.top
    ): BlinkerBsmCorners? {
        val d = minOf(HudTokens.CAR_FULL.badgeSlotDp.toFloat(), area.height * 0.16f)
        if (d < 44f) return null
        val top = blinkerMinTop(area, minTop)
        // Host TBT card right edge: reported inset when the host gives one,
        // else its usual width — capped at half the visible width so narrow /
        // split-screen AA surfaces (<= 540px) still place both badges cleanly.
        val halfW = area.width / 2f
        val cardRight = if (area.hostCardInset) area.left
            else area.left + minOf(
                halfW,
                maxOf(360f, minOf(440f, area.width * 0.36f))
            )
        // Idle top-zone card (when present) uses the same half-width
        // cap as idleCardLayout so narrower / dock-inset surfaces
        // do not over-reserve and collide leftX into rightX.
        val idleRight = if (!area.hostCardInset) {
            val idleW = minOf(
                IDLE_CARD_MAX_W,
                (halfW - 2f * EDGE).coerceAtLeast(0f)
            )
            area.left + EDGE + idleW
        } else 0f
        val leftX = maxOf(cardRight, idleRight) + 16f
        val rightX = area.right - EDGE - d
        if (leftX + d + 16f > rightX) return null
        if (!clearsEtaBar(area, top + d)) return null
        return BlinkerBsmCorners(
            left = CarEtaRect(leftX, top, leftX + d, top + d),
            right = CarEtaRect(rightX, top, rightX + d, top + d)
        )
    }

    /** Compact/minimal AA badges (Paramesh voice,
     *  2026-12-26): separated left/right using the middle
     *  space of the compact panel — never both on the same
     *  side. Left badge centred at 1/4 panel width, right
     *  badge at 3/4, in the middle band below the compact
     *  banner and above the ETA/speed reserve. Null when
     *  the panel is too small for readable badges. */
    fun blinkerBsmCompactRects(
        area: CarVisibleArea, minTop: Float = area.top
    ): BlinkerBsmCorners? {
        val d = minOf(
            HudTokens.CAR_COMPACT.badgeSlotDp.toFloat(),
            area.width * 0.16f,
            area.height * 0.14f
        )
        if (d < 40f) return null
        val cy = area.top + area.height * 0.44f
        val top = maxOf(cy - d / 2f, blinkerMinTop(area, minTop))
        if (!clearsEtaBar(area, top + d)) return null
        val leftCx = area.left + area.width * 0.25f
        val rightCx = area.left + area.width * 0.75f
        if (rightCx - leftCx < d + 16f) return null
        return BlinkerBsmCorners(
            left = CarEtaRect(
                leftCx - d / 2f, top, leftCx + d / 2f, top + d
            ),
            right = CarEtaRect(
                rightCx - d / 2f, top, rightCx + d / 2f, top + d
            )
        )
    }

    /** Pure placement for idle surface cards (primary =
     *  arrival/drive summary, secondary = end-route). Never
     *  overlaps the gap cluster or host top bar: prefers the
     *  top zone above the gap, else the bottom-left ETA
     *  reserve below the gap (idle has no host ETA bar),
     *  else null. Both cursors tracked so primary in the
     *  bottom zone cannot be overdrawn by secondary. */
    data class IdleCardLayout(
        val primary: CarEtaRect?,
        val secondary: CarEtaRect?
    )

    fun idleCardLayout(
        area: CarVisibleArea,
        minTop: Float = area.top,
        primaryHeight: Float = 0f,
        primaryMinHeight: Float = primaryHeight,
        hasSecondary: Boolean = false,
        secondaryHeight: Float = IDLE_CARD_H
    ): IdleCardLayout {
        val left = if (area.hostCardInset) EDGE
            else area.left + EDGE
        val rightLimit = if (area.hostCardInset)
            minOf(area.left, area.right / 2f)
            else area.left + area.width / 2f
        val width = minOf(IDLE_CARD_MAX_W,
            (rightLimit - left - EDGE).coerceAtLeast(0f))
        if (width < IDLE_CARD_MIN_W)
            return IdleCardLayout(null, null)
        val gap = gapRect(area, minTop)
        var topCursor = if (area.reported)
            maxOf(area.cardTop, minTop + GAP) else area.cardTop
        val topZoneEnd = gap.top - IDLE_CARD_GAP
        var bottomCursor = gap.bottom + 4f
        fun place(h: Float): CarEtaRect? {
            if (h <= 0f) return null
            if (topZoneEnd - topCursor >= h) {
                val r = CarEtaRect(left, topCursor,
                    left + width, topCursor + h)
                topCursor += h + IDLE_CARD_GAP
                return r
            }
            if (area.bottom - bottomCursor >= h) {
                val r = CarEtaRect(left, bottomCursor,
                    left + width, bottomCursor + h)
                bottomCursor += h + IDLE_CARD_GAP
                return r
            }
            return null
        }
        val primary = if (primaryHeight > 0f) {
            place(primaryHeight) ?: if (
                primaryMinHeight < primaryHeight)
                place(primaryMinHeight) else null
        } else null
        val secondary = if (hasSecondary)
            place(secondaryHeight) else null
        return IdleCardLayout(primary, secondary)
    }

    /** Status pill: top row of the left gap. */
    fun statusPillRect(
        area: CarVisibleArea, minTop: Float = area.top
    ): CarEtaRect {
        val scale = collapsedScale(area, minTop)
        val gap = gapRect(area, minTop)
        val top = collapsedTop(area, minTop)
        // Narrow gap: shrink pill so side slot keeps >=80px
        // for transient/RouteSync, unless that would crush
        // status segments below 48px each.
        val maxW = STATUS_PILL_W * scale
        val minW = STATUS_PILL_MIN_W * scale
        val availForPill = gap.width - GAP - SIDE_SLOT_MIN_W
        val pillW = if (availForPill >= minW)
            minOf(maxW, availForPill)
        else minOf(maxW, gap.width)
        return CarEtaRect(gap.left, top,
            gap.left + pillW,
            top + STATUS_PILL_H * scale)
    }

    /** Tappable status-pill segments (Net toast, GPS toggle;
     *  transport status-only). Hit rects only — the pill
     *  segments are the visual, no circles drawn. */
    fun statusRects(
        area: CarVisibleArea, minTop: Float = area.top
    ): List<CarRailRect> {
        val pill = statusPillRect(area, minTop)
        val segW = pill.width / STATUS_BUTTONS.size
        return STATUS_BUTTONS.mapIndexed { i, button ->
            CarRailRect(button, pill.left + i * segW, pill.top,
                if (i == STATUS_BUTTONS.lastIndex) pill.right
                else pill.left + (i + 1) * segW, pill.bottom)
        }
    }

    /** Shared secondary slot in the gap, right of the
     *  status pill (transient pills, ribbon slot 1). */
    fun statusSideSlotLeft(
        area: CarVisibleArea, minTop: Float = area.top,
        statusVisible: Boolean = true
    ): Float = if (statusVisible)
        statusPillRect(area, minTop).right + GAP
    else gapRect(area, minTop).left
    fun statusSideSlotTop(
        area: CarVisibleArea, minTop: Float = area.top,
        statusVisible: Boolean = true
    ): Float = if (statusVisible)
        statusPillRect(area, minTop).top
    // Below the primary row: never over Recenter/Mute/More.
    else collapsedBottom(area, minTop, statusVisible = false) + 4f
    fun statusSideSlotMaxWidth(
        area: CarVisibleArea, minTop: Float = area.top,
        statusVisible: Boolean = true
    ): Float = (gapRect(area, minTop).right -
        statusSideSlotLeft(area, minTop, statusVisible))
        .coerceAtLeast(0f)

    fun panelNaturalWidth(): Float =
        PANEL_COLS * PANEL_CELL_W + 2 * PANEL_PAD
    fun panelNaturalHeight(navigating: Boolean): Float {
        val rows = (moreButtons(navigating).size + PANEL_COLS - 1) /
            PANEL_COLS
        // Header always: More close corner must never
        // overlap row 0 (idle Compass, review r1).
        return PANEL_HEADER_H + rows * PANEL_CELL_H + 2 * PANEL_PAD
    }

    /** More close hit width: >=48px where panel can spare
     *  25% of its width. */
    fun moreCloseWidth(panelWidth: Float, scaleX: Float): Float =
        maxOf(48f, PANEL_CLOSE_HIT_W * scaleX)
            .coerceAtMost(panelWidth * 0.25f)

    /** More panel: fills the left gap (4x2), centred in it.
     *  While expanded it replaces the collapsed cluster in
     *  the gap; More (header corner) / tap-outside collapses
     *  back to status pill + primary row. */
    fun morePanelRect(
        area: CarVisibleArea, navigating: Boolean,
        minTop: Float = area.top
    ): CarEtaRect {
        val gap = gapRect(area, minTop)
        val naturalW = panelNaturalWidth()
        val naturalH = panelNaturalHeight(navigating)
        // Independent X/Y scale: header+cells keep >=48px
        // height on 800x480 even at narrow host insets.
        val scaleX = minOf(1f, gap.width / naturalW)
            .coerceAtLeast(0.05f)
        val scaleY = minOf(1f, gap.height / naturalH)
            .coerceAtLeast(0.05f)
        val w = naturalW * scaleX
        val h = naturalH * scaleY
        val left = gap.left + maxOf(0f, (gap.width - w) / 2f)
        val top = gap.top + maxOf(0f, (gap.height - h) / 2f)
        return CarEtaRect(left, top, left + w, top + h)
    }

    private fun moreRects(
        area: CarVisibleArea, navigating: Boolean, minTop: Float
    ): List<CarRailRect> {
        val panel = morePanelRect(area, navigating, minTop)
        val scaleX = panel.width / panelNaturalWidth()
        val scaleY = panel.height / panelNaturalHeight(navigating)
        val cellW = PANEL_CELL_W * scaleX
        val cellH = PANEL_CELL_H * scaleY
        val headerBandBottom = panel.top +
            (PANEL_PAD + PANEL_HEADER_H) * scaleY
        // Full-cell hit rects: >=48px touch targets on
        // 800x480; renderer draws circle+label inside.
        val buttons = moreButtons(navigating)
            .mapIndexed { i, button ->
                val col = i % PANEL_COLS
                val row = i / PANEL_COLS
                val cellLeft = panel.left +
                    PANEL_PAD * scaleX + col * cellW
                val cellTop = headerBandBottom + row * cellH
                CarRailRect(button, cellLeft, cellTop,
                    cellLeft + cellW, cellTop + cellH)
            }
        // More close in the panel header corner, strictly
        // above row 0, wide enough to tap on 800x480.
        val closeW = moreCloseWidth(panel.width, scaleX)
        val close = CarRailRect(
            CarRailButton.MORE,
            panel.right - closeW, panel.top,
            panel.right, headerBandBottom)
        return listOf(close) + buttons
    }

    /**
     * Collapsed: Recenter/Mute/More row in the left gap
     * (status pill segments are [statusRects]). Expanded:
     * More close + panel buttons filling the same gap.
     * Nothing is drawn in the middle or on the right side.
     */
    fun rects(
        area: CarVisibleArea, navigating: Boolean = false,
        minTop: Float = area.top, moreExpanded: Boolean = false,
        statusVisible: Boolean = true
    ): List<CarRailRect> {
        if (moreExpanded) return moreRects(area, navigating, minTop)
        val scale = collapsedScale(area, minTop, statusVisible)
        val gap = gapRect(area, minTop)
        val btn = BUTTON * scale
        val top = collapsedTop(area, minTop) +
            (if (statusVisible) STATUS_PILL_H + 4f else 0f) * scale
        return PRIMARY_BUTTONS.mapIndexed { i, button ->
            val cellLeft = gap.left + i * PRIMARY_CELL_W * scale
            val left = cellLeft +
                (PRIMARY_CELL_W * scale - btn) / 2f
            CarRailRect(button, left, top, left + btn, top + btn)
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
    /** Left inset at/above this = host NavigationTemplate cards
     *  (widescreen cards ~19% of 1920; dock inset <=10%). */
    const val HOST_CARD_LEFT_FRACTION = 0.15f
    /** Host NavigationTemplate cards inset the HUD area far
     *  left: gap column sits right of the inset inside the HUD. */
    fun isHostCardInset(area: CarVisibleArea, surfaceW: Float): Boolean =
        area.reported && surfaceW > 0f &&
            area.left >= maxOf(surfaceW * HOST_CARD_LEFT_FRACTION, 240f)
    /** Left reserve for surface cards/pills: compact panel
     *  edge; full anchors at the surface left edge (controls
     *  are in the left gap, fallback ETA where the host ETA
     *  bar would sit). */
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
        // area far left (>=15%: maneuver+ETA cards) — then HUD
        // left carries that inset so CarControlRail.gapRect can
        // place controls in the exposed left gap BETWEEN the
        // cards (x < inset), never at the inset itself, which
        // landed them mid-screen (v109 photo, 2026-12-19).
        val hostInset = isHostCardInset(area, surfaceW)
        val left = if (area.reported) area.left else 0f
        val top = 0f
        var right = if (area.reported) area.right else surfaceW
        if (panel != null) right = minOf(right, panel.right)
        var bottom = if (area.reported) area.bottom
            else (surfaceH - AA_BAR_RESERVE).coerceAtLeast(surfaceH * 0.5f)
        if (panel != null) bottom = minOf(bottom, panel.bottom)
        // Preserve reported: before the first host callback the
        // rail/cards must still clear the host button band via
        // cardTop (120), not the reported-edge 12.
        return sanitized(left, top, right, bottom, surfaceW, surfaceH,
            area.reported, hostInset)
    }

    /** Never negative width/height (r4 high): a stale stable area
     *  (panel.left >= surfaceW after a shrink, surfaceW == 0)
     *  resets that axis to the full surface instead of leaving
     *  right <= left. Bounds clamp onto the surface first. */
    private fun sanitized(
        leftIn: Float, topIn: Float, rightIn: Float, bottomIn: Float,
        surfaceW: Float, surfaceH: Float, reported: Boolean,
        hostCardInset: Boolean = false
    ): CarVisibleArea {
        val w = surfaceW.coerceAtLeast(0f)
        val h = surfaceH.coerceAtLeast(0f)
        var left = leftIn.coerceIn(0f, w)
        var top = topIn.coerceIn(0f, h)
        var right = rightIn.coerceIn(0f, w)
        var bottom = bottomIn.coerceIn(0f, h)
        if (right <= left) { left = 0f; right = w }
        if (bottom <= top) { top = 0f; bottom = h }
        return CarVisibleArea(left, top, right, bottom, reported,
            hostCardInset && left > 0f)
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
        // Full: bottom-LEFT where the host ETA bar would sit
        // (x = surface edge), width capped left of the speed
        // cluster and inside the left half. Compact: panel
        // bottom-left as before.
        val left = if (compact || !area.hostCardInset)
            area.left + reserved else CarControlRail.EDGE
        var maxW = area.right - clusterW - clusterEdge - 24f - left
        if (!compact) {
            maxW = minOf(maxW, area.right / 2f - left - 8f)
            if (area.hostCardInset) {
                maxW = minOf(maxW, area.left - left - 8f)
            }
        }
        if (maxW < 120f) return null
        val cardW = minOf(if (compact) COMPACT_W else FULL_W, maxW)
        val cardH = if (compact) COMPACT_H else FULL_FALLBACK_H
        val bottom = area.bottom - BOTTOM_MARGIN
        val pill = CarEtaRect(left, bottom - cardH, left + cardW, bottom)
        return Layout(pill)
    }

    /** Text left inset (no close X any more). */
    fun textLeftInset(layout: Layout): Float = 16f
}
