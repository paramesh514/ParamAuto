package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locked car layout (2026-12-13): left rail = Home, Globe,
 * Satellite, Mute, North, Zoom pill; only speed-limit sign +
 * current speed on the right.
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

    @Test fun railColumnOrderAndAlignment() {
        for (area in areas) {
            val buttons = CarControlRail.rects(area)
            assertEquals(
                listOf(
                    CarRailButton.HOME, CarRailButton.GLOBE,
                    CarRailButton.SATELLITE, CarRailButton.MUTE,
                    CarRailButton.COMPASS, CarRailButton.RECENTER, CarRailButton.ZOOM_IN,
                    CarRailButton.ZOOM_OUT
                ),
                buttons.map { it.button }
            )
            assertTrue(buttons.all { it.left == area.left + CarControlRail.EDGE })
            assertTrue(buttons.all { it.right <= area.left + CarControlRail.RESERVED })
            for (i in 1 until buttons.size) {
                assertTrue(buttons[i].top >= buttons[i - 1].bottom)
            }
            // Zoom halves adjacent (one pill), circles gapped.
            val zoomIn = buttons.first { it.button == CarRailButton.ZOOM_IN }
            val zoomOut = buttons.first { it.button == CarRailButton.ZOOM_OUT }
            assertEquals(zoomIn.bottom, zoomOut.top, 0.01f)
            assertTrue(buttons.first().top >= area.top)
            assertTrue(buttons.last().bottom <= area.bottom)
        }
    }

    @Test fun railScalesDownOnShortAreas() {
        val tall = CarControlRail.rects(reported(0f, 0f, 800f, 620f)).first()
        assertEquals(CarControlRail.BUTTON, tall.right - tall.left, 0.01f)
        val short = CarControlRail.rects(reported(0f, 0f, 800f, 240f)).first()
        assertTrue(short.right - short.left < CarControlRail.BUTTON)
    }

    @Test fun unreportedColumnClearsHostButtonBand() {
        val area = CarVisibleArea.effective(null, 800f, 480f)
        assertTrue(CarControlRail.rects(area).first().top >= area.cardTop)
    }

    @Test fun hitTestingMatchesRailRects() {
        val area = reported(0f, 0f, 800f, 620f)
        for (rect in CarControlRail.rects(area)) {
            assertTrue(rect.contains((rect.left + rect.right) / 2f, (rect.top + rect.bottom) / 2f))
        }
        assertFalse(CarControlRail.rects(area).any { it.contains(760f, 240f) })
    }

    @Test fun onlySpeedClusterOnRight() {
        for (area in areas) {
            for (nav in listOf(false, true)) { // nav state no longer moves cluster
                val anchor = SpeedHudPlacement.anchor(area)
                // Right-anchored, clear of the rail column.
                assertEquals(
                    area.right - SpeedHudPlacement.EDGE,
                    anchor.startX + SpeedHudPlacement.CLUSTER_W, 0.01f
                )
                assertTrue(anchor.startX >= area.left + CarControlRail.RESERVED)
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

    @Test fun transientStatusPillsLeftUnderManeuverCard() {
        for (area in areas) {
            assertEquals(
                area.left + CarControlRail.RESERVED,
                StatusPillPlacement.transientLeft(area), 0.01f
            )
            val maneuverTop = CarCompactMode.maneuverTop(area)
            for (hasLanes in listOf(false, true)) {
                val cardH = StatusPillPlacement.maneuverCardHeight(hasLanes)
                val slot0 = StatusPillPlacement.transientTop(area, cardH, slot = 0)
                val slot1 = StatusPillPlacement.transientTop(area, cardH, slot = 1)
                // Below the maneuver card, slots stacked, no overlap.
                assertTrue(slot0 >= maneuverTop + cardH)
                assertTrue(slot1 >= slot0 + StatusPillPlacement.PILL_H)
            }
        }
    }

    @Test fun fullHudAnchoredLeftTopBottomAboveBar() {
        // Host cards inset visible area; full HUD anchors inside
        // it so rail is right of cards, not behind them (v91).
        val visible = reported(520f, 200f, 1280f, 620f)
        val hud = CarCompactMode.hudArea(visible, 1280f, 720f, compact = false)
        assertEquals(520f, hud.left, 0.01f); assertEquals(0f, hud.top, 0.01f)
        assertEquals(1280f, hud.right, 0.01f); assertEquals(620f, hud.bottom, 0.01f)
        assertEquals(520f + CarControlRail.RESERVED, CarCompactMode.maneuverLeft(hud, false), 0.01f)
        // Small dock inset (<15%) still anchors at surface edge.
        val dock = CarCompactMode.hudArea(reported(96f, 56f, 1280f, 620f), 1280f, 720f, false)
        assertEquals(0f, dock.left, 0.01f)
        assertEquals(8f, CarCompactMode.maneuverTop(hud), 0.01f)
        assertTrue(CarCompactMode.maneuverWidth(false) > CarCompactMode.maneuverWidth(true))
        assertTrue(CarCompactMode.maneuverHeight(false, false) > CarCompactMode.maneuverHeight(true, false))
        // Unreported: bottom reserves AA bar.
        val un = CarCompactMode.hudArea(CarVisibleArea.effective(null, 1280f, 720f), 1280f, 720f, false)
        assertEquals(720f - CarCompactMode.AA_BAR_RESERVE, un.bottom, 0.01f)
        // Compact: panel area unchanged, smaller banner at its left.
        val panel = reported(0f, 0f, 700f, 620f)
        assertEquals(panel, CarCompactMode.hudArea(panel, 1280f, 720f, compact = true))
        assertEquals(8f, CarCompactMode.maneuverLeft(panel, true), 0.01f)
    }

    @Test fun maneuverTopHonorsPanelTop() {
        // Compact bottom-split panel: banner at panel top + 8,
        // not hardcoded 8 behind the host bar above the panel.
        val panel = reported(0f, 380f, 1280f, 720f)
        assertEquals(388f, CarCompactMode.maneuverTop(panel), 0.01f)
        val cardH = StatusPillPlacement.maneuverCardHeight(hasLanes = false)
        assertTrue(
            StatusPillPlacement.transientTop(panel, cardH, slot = 0) >=
                388f + cardH
        )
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
        val bannerLeft = CarCompactMode.maneuverLeft(hud, compact = false)
        assertEquals(520f + CarControlRail.RESERVED, bannerLeft, 0.01f)
        assertTrue(CarControlRail.rects(hud).all { it.right < bannerLeft })
        // Unreported (before first host callback): same extreme top.
        val un = CarCompactMode.hudArea(
            CarVisibleArea.effective(null, 1280f, 720f), 1280f, 720f, false
        )
        assertEquals(8f, CarCompactMode.maneuverTop(un), 0.01f)
        assertEquals(CarControlRail.RESERVED, CarCompactMode.maneuverLeft(un, false), 0.01f)
        // Compact: smaller banner at the panel's own top-left,
        // even when the panel is offset (bottom/right split).
        val panel = reported(640f, 380f, 1280f, 720f)
        val compactHud = CarCompactMode.hudArea(panel, 1280f, 720f, compact = true)
        assertEquals(388f, CarCompactMode.maneuverTop(compactHud), 0.01f)
        assertEquals(648f, CarCompactMode.maneuverLeft(compactHud, true), 0.01f)
        assertTrue(
            CarCompactMode.maneuverWidth(true) < CarCompactMode.maneuverWidth(false)
        )
    }

    @Test fun hudAreaPreservesReported() {
        // Unreported fallback: reported stays false so cardTop
        // keeps the rail below the host button band.
        val un = CarCompactMode.hudArea(
            CarVisibleArea.effective(null, 1280f, 720f), 1280f, 720f, false
        )
        assertFalse(un.reported)
        assertEquals(120f, un.cardTop, 0.01f)
        assertTrue(CarControlRail.rects(un).first().top >= un.cardTop)
        // Reported full: reported stays true, cardTop at edge+12.
        val rep = CarCompactMode.hudArea(
            reported(520f, 200f, 1280f, 620f), 1280f, 720f, false
        )
        assertTrue(rep.reported)
        assertEquals(12f, rep.cardTop, 0.01f)
    }

    @Test fun warningRibbonsClearCardRailAndTransientPills() {
        val area = reported(0f, 0f, 1280f, 620f)
        val left = StatusPillPlacement.ribbonLeft(area)
        assertTrue(left >= area.left + CarControlRail.RESERVED)
        // Below maneuver card (tallest, with lanes) and both
        // transient slots (rerouting 0, ending 1).
        val slot1Bottom = StatusPillPlacement.transientTop(
            area, StatusPillPlacement.maneuverCardHeight(true), slot = 1
        ) + StatusPillPlacement.PILL_H
        val staleTop = StatusPillPlacement.ribbonTop(area, index = 0)
        val syncTop = StatusPillPlacement.ribbonTop(area, index = 1)
        assertTrue(staleTop >= slot1Bottom)
        assertTrue(syncTop >= staleTop + StatusPillPlacement.RIBBON_H)
        assertTrue(syncTop + StatusPillPlacement.RIBBON_H <= area.bottom)
        // Width cap clears the speed cluster.
        assertTrue(
            left + StatusPillPlacement.ribbonMaxWidth(area) <=
                area.right - SpeedHudPlacement.CLUSTER_W - SpeedHudPlacement.EDGE
        )
        // Single source for maneuver card height.
        for (hasLanes in listOf(false, true)) {
            assertEquals(
                CarCompactMode.maneuverHeight(false, hasLanes),
                StatusPillPlacement.maneuverCardHeight(hasLanes), 0.01f
            )
        }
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
            CarCompactMode.maneuverHeight(compact = true, hasLanes = false)
        assertTrue(staleTop >= bannerBottom)
        assertTrue(syncTop >= staleTop + StatusPillPlacement.RIBBON_H)
        assertTrue(syncTop + StatusPillPlacement.RIBBON_H <= panel.bottom)
        assertTrue(
            StatusPillPlacement.ribbonLeft(panel, compact = true) +
                StatusPillPlacement.ribbonMaxWidth(panel, compact = true) <=
                panel.right - SpeedHudPlacement.CLUSTER_W - SpeedHudPlacement.EDGE
        )
        // Full placement unchanged (right of rail, below pills).
        assertTrue(
            StatusPillPlacement.ribbonTop(panel, index = 0) > syncTop
        )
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
