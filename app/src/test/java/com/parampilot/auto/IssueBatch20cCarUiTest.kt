package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Left-gap car layout (2026-12-19, Param v109 photo): ALL
 * controls in the left gap between host turn card and ETA
 * bar — status pill (BT/Net/GPS once) + Recenter/Mute/More
 * row, More panel filling the same gap. Middle/right is
 * route + speed cluster only. Host X only, no our-X.
 */
class IssueBatch20cCarUiTest {

    private fun reported(left: Float, top: Float, right: Float, bottom: Float) =
        CarVisibleArea(left, top, right, bottom, reported = true)

    private val areas = listOf(
        CarVisibleArea.effective(null, 800f, 480f),          // unreported full surface
        reported(0f, 0f, 800f, 480f),                        // reported full surface
        reported(0f, 60f, 560f, 420f),                       // split-screen visible area
        reported(120f, 40f, 920f, 520f),                     // offset visible area
        reported(0f, 0f, 800f, 240f),                        // short area: column scales
        reported(0f, 0f, 800f, 180f)                         // shortest trusted area
    )

    @Test fun primaryRowOnlyRecenterMuteMoreInLeftGap() {
        for (area in areas) {
            for (nav in listOf(false, true)) {
                val buttons = CarControlRail.rects(area, navigating = nav)
                assertEquals(CarControlRail.PRIMARY_BUTTONS,
                    buttons.map { it.button })
                val gap = CarControlRail.gapRect(area)
                // Left gap row, inside gap, never middle/right.
                assertTrue(buttons.all {
                    it.left >= gap.left && it.right <= gap.right &&
                        it.top >= gap.top && it.bottom <= gap.bottom })
                for (i in 1 until buttons.size) {
                    assertTrue(buttons[i].left >= buttons[i - 1].right)
                }
            }
        }
    }

    @Test fun noCommaRailHasNoGhostStatusBand() {
        // No comma: primary row anchors at gap top, transient
        // slot starts at gap left with full width.
        for (area in areas) {
            val gap = CarControlRail.gapRect(area)
            val hidden = CarControlRail.rects(
                area, navigating = true, statusVisible = false)
            val shown = CarControlRail.rects(area, navigating = true)
            assertTrue(hidden.first().top < shown.first().top)
            assertEquals(gap.top, hidden.first().top, 0.01f)
            assertEquals(gap.left,
                CarControlRail.statusSideSlotLeft(
                    area, statusVisible = false), 0.01f)
            assertEquals(gap.width,
                CarControlRail.statusSideSlotMaxWidth(
                    area, statusVisible = false), 0.01f)
            assertTrue(CarControlRail.collapsedBottom(
                area, statusVisible = false) <=
                CarControlRail.collapsedBottom(area) + 0.01f)
            // Transient/ribbon slot below primary row, no overlap.
            val slotTop = CarControlRail.statusSideSlotTop(
                area, statusVisible = false)
            assertTrue(hidden.all { slotTop >= it.bottom })
            val ribbon1 = CarControlRail.ribbonRect(
                area, 1, statusVisible = false)
            assertTrue(hidden.all { ribbon1.top >= it.bottom })
        }
    }

    @Test fun morePanelHiddenUntilExpandedAndPreservesAll() {
        val hud = CarCompactMode.hudArea(
            reported(520f, 200f, 1280f, 620f), 1280f, 720f, compact = false)
        // Collapsed: only the primary row, even navigating.
        assertEquals(CarControlRail.PRIMARY_BUTTONS,
            CarControlRail.rects(hud, navigating = true).map { it.button })
        // Expanded navigating: preserved actions (no our-X;
        // host X only), all inside the panel + HUD, panel on
        // the left/gap side, never the right half.
        val expanded = CarControlRail.rects(
            hud, navigating = true, moreExpanded = true)
        assertEquals(listOf(CarRailButton.MORE) +
            CarControlRail.MORE_BUTTONS_NAV, expanded.map { it.button })
        val panel = CarControlRail.morePanelRect(hud, navigating = true)
        val panelButtons = expanded
        assertTrue(panelButtons.all {
            it.left >= panel.left && it.right <= panel.right &&
                it.top >= panel.top && it.bottom <= panel.bottom })
        // Panel in the left gap, left of host inset/midline.
        val gap = CarControlRail.gapRect(hud)
        assertTrue(panel.left >= gap.left && panel.right <= gap.right)
        assertTrue(panel.right <= 640f)
        assertTrue(expanded.all { it.right <= gap.right })
        assertTrue(panel.bottom <= gap.bottom)
        // Idle expanded: no nav-only actions.
        val idle = CarControlRail.rects(hud, moreExpanded = true)
        assertEquals(listOf(CarRailButton.MORE) +
            CarControlRail.MORE_BUTTONS_IDLE, idle.map { it.button })
        assertTrue(idle.none {
            it.button in CarControlRail.NAV_ONLY_BUTTONS })
    }

    @Test fun statusPillLeftGapNetGpsOnceTappable() {
        val hud = CarCompactMode.hudArea(
            reported(520f, 200f, 1280f, 620f), 1280f, 720f, compact = false)
        val pill = CarControlRail.statusPillRect(hud)
        assertEquals(listOf(CarRailButton.HOME, CarRailButton.GLOBE,
            CarRailButton.SATELLITE), CarControlRail.STATUS_BUTTONS)
        // Left gap (left of host inset), above primary row.
        val gap = CarControlRail.gapRect(hud)
        assertEquals(gap.left, pill.left, 0.01f)
        assertTrue(pill.right <= gap.right)
        assertTrue(pill.top >= gap.top)
        val recenter = CarControlRail.rects(hud, navigating = true).first()
        assertTrue(pill.bottom <= recenter.top)
        // Net/GPS tappable segments tile the pill, once only;
        // not duplicated in primary or More rects.
        val segs = CarControlRail.statusRects(hud)
        assertEquals(CarControlRail.STATUS_BUTTONS, segs.map { it.button })
        assertTrue(CarControlRail.rects(hud, navigating = true)
            .none { it.button in CarControlRail.STATUS_BUTTONS })
        assertTrue(CarControlRail.rects(
            hud, navigating = true, moreExpanded = true)
            .none { it.button == CarRailButton.GLOBE ||
                it.button == CarRailButton.SATELLITE })
    }

    @Test fun railScalesDownOnShortAreas() {
        val tall = CarControlRail.rects(reported(0f, 0f, 800f, 620f)).first()
        assertEquals(CarControlRail.BUTTON, tall.right - tall.left, 0.01f)
        val shortArea = reported(0f, 0f, 800f, 240f)
        val short = CarControlRail.rects(shortArea)
        assertTrue(short.first().right - short.first().left <
            CarControlRail.BUTTON)
        val gap = CarControlRail.gapRect(shortArea)
        assertTrue(short.all { it.bottom <= gap.bottom + 0.01f })
    }

    @Test fun unreportedRowClearsHostButtonBand() {
        val area = CarVisibleArea.effective(null, 800f, 480f)
        assertTrue(CarControlRail.rects(area).all { it.top >= area.cardTop })
        assertTrue(CarControlRail.statusPillRect(area).top >= area.cardTop)
    }

    @Test fun hitTestingMatchesRailRects() {
        val area = reported(0f, 0f, 800f, 620f)
        for (rect in CarControlRail.rects(area, navigating = true,
            moreExpanded = true)) {
            assertTrue(rect.contains((rect.left + rect.right) / 2f, (rect.top + rect.bottom) / 2f))
        }
        assertFalse(CarControlRail.rects(area).any { it.contains(400f, 240f) })
    }

    @Test fun speedClusterExtremeBottomRight() {
        for (area in areas) {
            for (nav in listOf(false, true)) { // nav state no longer moves cluster
                val anchor = SpeedHudPlacement.anchor(area)
                // Extreme bottom-right in full and compact.
                assertEquals(
                    area.right - CarControlRail.EDGE,
                    anchor.startX + SpeedHudPlacement.CLUSTER_W, 0.01f
                )
                assertEquals(
                    area.right - CarControlRail.EDGE,
                    SpeedHudPlacement.anchor(area, compact = true).startX +
                        SpeedHudPlacement.CLUSTER_W, 0.01f
                )
                assertTrue(anchor.startX > area.right / 2f)
                // Bottom-right above AA bar, not mid-right.
                assertEquals(area.bottom - SpeedHudPlacement.BOTTOM_MARGIN, anchor.bottomY, 0.01f)
                // Provenance label below bottomY clears the bar.
                assertTrue(anchor.bottomY + 16f <= area.bottom)
                assertTrue(
                    anchor.bottomY + SpeedHudPlacement.SOURCE_LABEL_H <= area.bottom
                )
            }
        }
    }

    @Test fun transientStatusPillsInLeftGapStacked() {
        for (area in areas) {
            val gap = CarControlRail.gapRect(area)
            // Right of status pill, inside the left gap.
            assertEquals(CarControlRail.statusSideSlotLeft(area),
                StatusPillPlacement.transientLeft(area), 0.01f)
            assertTrue(StatusPillPlacement.transientLeft(area) +
                StatusPillPlacement.transientMaxWidth(area) <=
                gap.right + 0.01f)
            // Single transient slot (ending outranks rerouting).
            val slot0 = StatusPillPlacement.transientTop(area)
            assertTrue(slot0 >= gap.top)
            // Ribbons below cluster, inside gap.
            val ribbon = CarControlRail.ribbonRect(area, 0)
            assertTrue(ribbon.left >= gap.left &&
                ribbon.right <= gap.right)
        }
    }

    @Test fun fullHudAnchoredLeftTopBottomAboveBar() {
        // Host cards inset visible area; HUD left carries the
        // inset so gapRect places controls left of it.
        val visible = reported(520f, 200f, 1280f, 620f)
        val hud = CarCompactMode.hudArea(visible, 1280f, 720f, compact = false)
        assertEquals(520f, hud.left, 0.01f); assertEquals(0f, hud.top, 0.01f)
        assertEquals(1280f, hud.right, 0.01f); assertEquals(620f, hud.bottom, 0.01f)
        assertEquals(CarControlRail.EDGE, CarCompactMode.leftReserve(false), 0.01f)
        // Small dock inset (<15%) preserved, not host cards:
        // controls anchor right of the dock.
        val dock = CarCompactMode.hudArea(reported(96f, 56f, 1280f, 620f), 1280f, 720f, false)
        assertEquals(96f, dock.left, 0.01f)
        assertFalse(dock.hostCardInset)
        assertTrue(CarControlRail.gapRect(dock).left >= 96f)
        assertTrue(hud.hostCardInset)
        assertEquals(8f, CarCompactMode.maneuverTop(hud), 0.01f)
        // Unreported: bottom reserves AA bar.
        val un = CarCompactMode.hudArea(CarVisibleArea.effective(null, 1280f, 720f), 1280f, 720f, false)
        assertEquals(720f - CarCompactMode.AA_BAR_RESERVE, un.bottom, 0.01f)
        // Compact: panel area unchanged, smaller banner at its left.
        val panel = reported(0f, 0f, 700f, 620f)
        assertEquals(panel, CarCompactMode.hudArea(panel, 1280f, 720f, compact = true))
        assertEquals(8f, panel.left + CarCompactMode.leftReserve(true), 0.01f)
    }

    @Test fun maneuverTopHonorsPanelTop() {
        // Compact bottom-split panel: banner at panel top + 8,
        // not hardcoded 8 behind the host bar above the panel.
        val panel = reported(0f, 380f, 1280f, 720f)
        assertEquals(388f, CarCompactMode.maneuverTop(panel), 0.01f)
        // Transient pills are full-mode only, in the gap slot.
        assertEquals(CarControlRail.statusSideSlotTop(panel),
            StatusPillPlacement.transientTop(panel), 0.01f)
        // Full HUD top is 0: extreme top as before.
        val hud = CarCompactMode.hudArea(
            reported(520f, 200f, 1280f, 620f), 1280f, 720f, compact = false
        )
        assertEquals(8f, CarCompactMode.maneuverTop(hud), 0.01f)
    }

    @Test fun turnBannerExtremeTopLeftFullAndCompact() {
        // Param, 2026-12-13 photo: banner floated centre-screen
        // over empty map. Full: extreme top, left-aligned right
        // of the control rail (clear of every rail button/pill),
        // whatever insets the host reports.
        val hud = CarCompactMode.hudArea(
            reported(520f, 200f, 1280f, 620f), 1280f, 720f, compact = false,
            stable = reported(96f, 102f, 1280f, 620f)
        )
        assertEquals(8f, CarCompactMode.maneuverTop(hud), 0.01f)
        // Controls in left gap, left of host inset (520).
        assertTrue(CarControlRail.rects(hud, navigating = true)
            .all { it.right <= 520f })
        // Unreported (before first host callback): same extreme top.
        val un = CarCompactMode.hudArea(
            CarVisibleArea.effective(null, 1280f, 720f), 1280f, 720f, false
        )
        assertEquals(8f, CarCompactMode.maneuverTop(un), 0.01f)
        assertEquals(CarControlRail.EDGE, CarCompactMode.leftReserve(false), 0.01f)
        // Compact: smaller banner at the panel's own top-left,
        // even when the panel is offset (bottom/right split).
        val panel = reported(640f, 380f, 1280f, 720f)
        val compactHud = CarCompactMode.hudArea(panel, 1280f, 720f, compact = true)
        assertEquals(388f, CarCompactMode.maneuverTop(compactHud), 0.01f)
        assertEquals(648f, compactHud.left + CarCompactMode.leftReserve(true), 0.01f)
    }

    @Test fun hudAreaPreservesReported() {
        // Unreported fallback: reported stays false so cardTop
        // keeps the rail below the host button band.
        val un = CarCompactMode.hudArea(
            CarVisibleArea.effective(null, 1280f, 720f), 1280f, 720f, false
        )
        assertFalse(un.reported)
        assertEquals(120f, un.cardTop, 0.01f)
        assertTrue(CarControlRail.rects(un).all { it.top >= un.cardTop })
        // Reported full: reported stays true, cardTop at edge+12.
        val rep = CarCompactMode.hudArea(
            reported(520f, 200f, 1280f, 620f), 1280f, 720f, false
        )
        assertTrue(rep.reported)
        assertEquals(12f, rep.cardTop, 0.01f)
    }

    @Test fun warningRibbonsInLeftGapBelowCluster() {
        val hud = CarCompactMode.hudArea(
            reported(364f, 120f, 800f, 400f), 800f, 480f,
            compact = false)
        val gap = CarControlRail.gapRect(hud, minTop = 120f)
        val left = StatusPillPlacement.ribbonLeft(hud, minTop = 120f)
        assertEquals(gap.left, left, 0.01f)
        val staleTop = StatusPillPlacement.ribbonTop(
            hud, index = 0, minTop = 120f)
        val clusterBottom = CarControlRail.rects(
            hud, navigating = true, minTop = 120f).first().bottom +
            CarControlRail.LABEL_H
        assertTrue(staleTop >= clusterBottom)
        assertTrue(staleTop + StatusPillPlacement.RIBBON_H <=
            gap.bottom + 0.01f)
        assertTrue(left + StatusPillPlacement.ribbonMaxWidth(
            hud, minTop = 120f) <= gap.right + 0.01f)
    }

    @Test fun compactWarningRibbonsBelowCompactBanner() {
        // r4 high: stale/route-sync ribbons draw in compact too,
        // below the smaller maneuver bar, aligned with it, clear
        // of the speed cluster and inside the panel.
        val panel = reported(0f, 0f, 700f, 620f)
        assertEquals(8f, StatusPillPlacement.ribbonLeft(panel, compact = true), 0.01f)
        val staleTop = StatusPillPlacement.ribbonTop(panel, index = 0, compact = true)
        val syncTop = StatusPillPlacement.ribbonTop(panel, index = 1, compact = true)
        val bannerBottom = CarCompactMode.maneuverTop(panel) +
            StatusPillPlacement.COMPACT_HOST_BANNER_H
        assertTrue(staleTop >= bannerBottom)
        assertTrue(syncTop >= staleTop + StatusPillPlacement.RIBBON_H)
        assertTrue(syncTop + StatusPillPlacement.RIBBON_H <= panel.bottom)
        assertTrue(
            StatusPillPlacement.ribbonLeft(panel, compact = true) +
                StatusPillPlacement.ribbonMaxWidth(panel, compact = true) <=
                panel.right - SpeedHudPlacement.CLUSTER_W - SpeedHudPlacement.EDGE
        )
        // Full ribbons below the left-gap cluster.
        assertTrue(StatusPillPlacement.ribbonTop(panel, index = 0) >
            CarControlRail.statusPillRect(panel).bottom)
    }

    @Test fun hudAreaNeverInvertedAndCompactIntersectsPanel() {
        // Stale stable area beyond a shrunken surface: axis resets
        // to the full surface, never negative width.
        val stale = CarCompactMode.hudArea(
            reported(0f, 0f, 1280f, 620f), 1280f, 720f, compact = false,
            stable = reported(1400f, 0f, 1600f, 620f)
        )
        assertTrue(stale.width > 0f)
        assertEquals(0f, stale.left, 0.01f)
        assertEquals(1280f, stale.right, 0.01f)
        // Zero surface: zero width, not negative.
        val zero = CarCompactMode.hudArea(
            reported(0f, 0f, 1280f, 620f), 0f, 720f, compact = false
        )
        assertEquals(0f, zero.width, 0.01f)
        // Compact visible area dipping behind the AA bar is
        // intersected with the stable panel bottom.
        val compactHud = CarCompactMode.hudArea(
            reported(0f, 0f, 700f, 720f), 1280f, 720f, compact = true,
            stable = reported(0f, 0f, 700f, 620f)
        )
        assertEquals(620f, compactHud.bottom, 0.01f)
        assertEquals(700f, compactHud.right, 0.01f)
        // Degenerate intersection falls back to the usable panel.
        val fallback = CarCompactMode.hudArea(
            reported(0f, 0f, 400f, 620f), 1280f, 720f, compact = true,
            stable = reported(600f, 0f, 1280f, 620f)
        )
        assertEquals(600f, fallback.left, 0.01f)
        assertTrue(fallback.width > 0f && fallback.height > 0f)
    }
}

class SimplifiedLayoutMinTopTest {
    private fun reported(l: Float, t: Float, r: Float, b: Float) =
        CarVisibleArea(l, t, r, b, reported = true)
    @org.junit.Test fun minTopPushesPillAndRowBelowHostBar() {
        val hud = CarCompactMode.hudArea(
            reported(520f, 200f, 1280f, 620f), 1280f, 720f, compact = false)
        val rects = CarControlRail.rects(hud, navigating = true, minTop = 200f)
        org.junit.Assert.assertTrue(
            CarControlRail.statusPillRect(hud, minTop = 200f).top >= 208f)
        org.junit.Assert.assertTrue(rects.all { it.top >= 208f })
        org.junit.Assert.assertTrue(rects.all { it.right <= 520f })
        org.junit.Assert.assertTrue(rects.all { it.bottom <= hud.bottom + 0.01f })
    }
    @org.junit.Test fun phantomMinTopNearBottomStaysOnArea() {
        val hud = CarCompactMode.hudArea(
            reported(520f, 560f, 1280f, 620f), 1280f, 720f, compact = false)
        val rects = CarControlRail.rects(hud, navigating = true, minTop = 560f)
        org.junit.Assert.assertTrue(rects.all { it.bottom <= hud.bottom + 0.01f })
        org.junit.Assert.assertTrue(rects.all {
            it.right - it.left >= 10f })
    }
}
