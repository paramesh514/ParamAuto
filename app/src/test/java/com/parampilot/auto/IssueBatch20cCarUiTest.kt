package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 20c car UI: every car-display control and status pill lives in
 * the left rail column (status/Bluetooth pill, GPS pill, zoom +/-,
 * re-centre, compass/north); only the speed-limit sign + current
 * speed sit on the right. Maneuver/ETA placement is untouched.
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
            val pills = CarControlRail.pillRects(area)
            val buttons = CarControlRail.rects(area)
            assertEquals(
                listOf(CarRailPill.STATUS, CarRailPill.GPS), pills.map { it.pill }
            )
            assertEquals(
                listOf(
                    CarRailButton.ZOOM_IN, CarRailButton.ZOOM_OUT,
                    CarRailButton.RECENTER, CarRailButton.COMPASS
                ),
                buttons.map { it.button }
            )
            // One column: same left edge, same width, stacked in
            // order with no overlap, entirely inside the visible
            // area and left of the reserved boundary cards start at.
            val slots = pills.map { Triple(it.left, it.top, it.bottom) } +
                buttons.map { Triple(it.left, it.top, it.bottom) }
            val lefts = pills.map { it.left } + buttons.map { it.left }
            val rights = pills.map { it.right } + buttons.map { it.right }
            assertTrue(lefts.all { it == area.left + CarControlRail.EDGE })
            assertTrue(rights.all { it == rights.first() })
            assertTrue(rights.all { it <= area.left + CarControlRail.RESERVED })
            for (i in 1 until slots.size) {
                assertTrue(
                    "slot $i overlaps previous in $area",
                    slots[i].second >= slots[i - 1].third
                )
            }
            assertTrue(slots.first().second >= area.top)
            assertTrue(slots.last().third <= area.bottom)
        }
    }

    @Test fun railScalesDownOnShortAreas() {
        val tall = CarControlRail.rects(reported(0f, 0f, 800f, 480f)).first()
        assertEquals(CarControlRail.BUTTON, tall.right - tall.left, 0.01f)
        val short = CarControlRail.rects(reported(0f, 0f, 800f, 240f)).first()
        assertTrue(short.right - short.left < CarControlRail.BUTTON)
        assertTrue(short.bottom - short.top < CarControlRail.BUTTON)
    }

    @Test fun unreportedColumnClearsHostButtonBand() {
        // Before the host reports a visible area, the legacy top
        // band (cardTop) keeps the column clear of host buttons.
        val area = CarVisibleArea.effective(null, 800f, 480f)
        val top = CarControlRail.pillRects(area).first().top
        assertTrue(top >= area.cardTop)
    }

    @Test fun hitTestingMatchesRailRects() {
        val area = reported(0f, 0f, 800f, 480f)
        for (rect in CarControlRail.rects(area)) {
            assertTrue(rect.contains((rect.left + rect.right) / 2f, (rect.top + rect.bottom) / 2f))
        }
        for (rect in CarControlRail.pillRects(area)) {
            assertTrue(rect.contains((rect.left + rect.right) / 2f, (rect.top + rect.bottom) / 2f))
        }
        // The old bottom-centre re-centre zone and the right edge
        // (speed cluster) hit no rail control.
        val centreBottom = 400f to 440f
        val rightEdge = 760f to 240f
        for ((x, y) in listOf(centreBottom, rightEdge)) {
            assertFalse(CarControlRail.rects(area).any { it.contains(x, y) })
            assertFalse(CarControlRail.pillRects(area).any { it.contains(x, y) })
        }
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
        // Host cards inset visible area; full HUD ignores them.
        val visible = reported(520f, 200f, 1280f, 620f)
        val hud = CarCompactMode.hudArea(visible, 1280f, 720f, compact = false)
        assertEquals(0f, hud.left, 0.01f); assertEquals(0f, hud.top, 0.01f)
        assertEquals(1280f, hud.right, 0.01f); assertEquals(620f, hud.bottom, 0.01f)
        assertEquals(CarControlRail.RESERVED, CarCompactMode.maneuverLeft(hud, false), 0.01f)
        assertEquals(8f, CarCompactMode.maneuverTop(hud), 0.01f)
        assertTrue(CarCompactMode.maneuverWidth(false) > CarCompactMode.maneuverWidth(true))
        assertTrue(CarCompactMode.maneuverHeight(false, false) > CarCompactMode.maneuverHeight(true, false))
        // Unreported: bottom reserves AA bar.
        val un = CarCompactMode.hudArea(CarVisibleArea.effective(null, 1280f, 720f), 1280f, 720f, false)
        assertEquals(720f - CarCompactMode.AA_BAR_RESERVE, un.bottom, 0.01f)
        // Compact: panel area unchanged, smaller banner at its left.
        val panel = reported(0f, 0f, 700f, 620f)
        assertEquals(panel, CarCompactMode.hudArea(panel, 1280f, 720f, compact = true))
        assertEquals(10f, CarCompactMode.maneuverLeft(panel, true), 0.01f)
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

    @Test fun hudAreaPreservesReported() {
        // Unreported fallback: reported stays false so cardTop
        // keeps the rail below the host button band.
        val un = CarCompactMode.hudArea(
            CarVisibleArea.effective(null, 1280f, 720f), 1280f, 720f, false
        )
        assertFalse(un.reported)
        assertEquals(120f, un.cardTop, 0.01f)
        assertTrue(CarControlRail.pillRects(un).first().top >= un.cardTop)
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
        assertEquals(10f, StatusPillPlacement.ribbonLeft(panel, compact = true), 0.01f)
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
