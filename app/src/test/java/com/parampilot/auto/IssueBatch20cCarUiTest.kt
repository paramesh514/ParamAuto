package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Car layout (2026-12-15 approved diagram): gap column vertical
 * North, recenter, Zoom +/- at extreme left; status column
 * transport, Globe, Satellite, Mute at extreme right; speed
 * cluster bottom-right left of the status column.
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
                CarControlRail.LEFT_BUTTONS + CarControlRail.RIGHT_BUTTONS,
                buttons.map { it.button }
            )
            val left = buttons.take(4); val right = buttons.drop(4)
            // Gap column extreme left, one x; status extreme right.
            assertTrue(left.all { it.left == left.first().left })
            assertTrue(left.all { it.right <= area.left + CarControlRail.RESERVED })
            assertTrue(right.all { it.right == area.right - CarControlRail.EDGE })
            for (col in listOf(left, right)) {
                for (i in 1 until col.size) {
                    assertTrue(col[i].top >= col[i - 1].bottom)
                }
            }
            // North top of gap column, zoom pill last + adjacent.
            assertEquals(CarRailButton.COMPASS, left.first().button)
            val zoomIn = buttons.first { it.button == CarRailButton.ZOOM_IN }
            val zoomOut = buttons.first { it.button == CarRailButton.ZOOM_OUT }
            assertEquals(zoomIn.bottom, zoomOut.top, 0.01f)
            assertTrue(buttons.all { it.top >= area.top && it.bottom <= area.bottom })
        }
    }

    @Test fun gapColumnRightOfHostCardInsetWhenCardsInsetHud() {
        // Navigating: host cards inset HUD left 520/1280; gap
        // column immediately right of that actual visible inset
        // (never at the surface edge behind the direction/ETA
        // cards — v96/97 photo), vertically centred; status
        // column extreme right. Every rect inside the HUD area.
        val hud = CarCompactMode.hudArea(
            reported(520f, 200f, 1280f, 620f), 1280f, 720f, compact = false)
        val rects = CarControlRail.rects(hud, navigating = true)
        val left = rects.take(4); val right = rects.drop(4).take(4)
        assertTrue(left.all { it.left == hud.left + CarControlRail.EDGE })
        assertTrue(rects.all { it.left >= hud.left && it.right <= hud.right })
        val mid = (left.first().top + left.last().bottom) / 2f
        assertEquals(hud.centerY, mid, 1f)
        assertTrue(right.all { it.right == 1280f - CarControlRail.EDGE })
        // Status column starts below the host car icon.
        assertTrue(right.first().top >= hud.top + CarControlRail.BUTTON)
        assertEquals(
            listOf(CarRailButton.HOME, CarRailButton.GLOBE,
                CarRailButton.SATELLITE, CarRailButton.MUTE),
            right.map { it.button })
    }

    @Test fun etaButtonsBelowStatusOnRightWhileNavigating() {
        val hud = CarCompactMode.hudArea(
            reported(520f, 200f, 1280f, 620f), 1280f, 720f, compact = false)
        val rects = CarControlRail.rects(hud, navigating = true)
        val right = rects.drop(4)
        assertEquals(
            CarControlRail.RIGHT_BUTTONS + CarControlRail.ETA_BUTTONS,
            right.map { it.button })
        assertTrue(right.all { it.right == 1280f - CarControlRail.EDGE })
        assertTrue(right.all { it.top >= hud.top && it.bottom <= hud.bottom })
        for (i in 1 until right.size) {
            assertTrue(right[i].top >= right[i - 1].bottom)
        }
        // Group gap between mute (status) and alternate routes.
        val mute = right.first { it.button == CarRailButton.MUTE }
        val alt = right.first { it.button == CarRailButton.ALTERNATE_ROUTES }
        assertTrue(alt.top - mute.bottom > CarControlRail.GAP)
        // Idle: no ETA buttons.
        assertTrue(CarControlRail.rects(hud)
            .none { it.button in CarControlRail.ETA_BUTTONS })
    }

    @Test fun railScalesDownOnShortAreas() {
        val tall = CarControlRail.rects(reported(0f, 0f, 800f, 620f)).first()
        assertEquals(CarControlRail.BUTTON, tall.right - tall.left, 0.01f)
        // Right column scales; gap column scales independently
        // and stays full-size when it fits (review r1).
        val shortRects = CarControlRail.rects(reported(0f, 0f, 800f, 240f))
        val shortRight = shortRects[4]
        assertTrue(shortRight.right - shortRight.left < CarControlRail.BUTTON)
    }

    @Test fun gapColumnStaysOnAreaOnShortHud() {
        // Short HUD area: gap column scales and stays inside,
        // right of the host-card inset.
        val hud = CarCompactMode.hudArea(
            reported(520f, 560f, 1280f, 620f), 1280f, 720f, compact = false)
        val rects = CarControlRail.rects(hud, navigating = true)
        assertTrue(rects.take(4).all { it.left == hud.left + CarControlRail.EDGE })
        assertTrue(rects.all { it.bottom <= hud.bottom + 0.01f })
    }

    @Test fun unreportedColumnClearsHostButtonBand() {
        val area = CarVisibleArea.effective(null, 800f, 480f)
        assertTrue(CarControlRail.rects(area).all { it.top >= area.cardTop })
    }

    @Test fun hitTestingMatchesRailRects() {
        val area = reported(0f, 0f, 800f, 620f)
        for (rect in CarControlRail.rects(area)) {
            assertTrue(rect.contains((rect.left + rect.right) / 2f, (rect.top + rect.bottom) / 2f))
        }
        assertFalse(CarControlRail.rects(area).any { it.contains(400f, 240f) })
    }

    @Test fun speedClusterLeftOfStatusColumn() {
        for (area in areas) {
            for (nav in listOf(false, true)) { // nav state no longer moves cluster
                val anchor = SpeedHudPlacement.anchor(area)
                // Bottom-right, left of extreme-right status column.
                assertEquals(
                    area.right - CarControlRail.EDGE - CarControlRail.BUTTON -
                        CarControlRail.GAP - SpeedHudPlacement.EDGE,
                    anchor.startX + SpeedHudPlacement.CLUSTER_W, 0.01f
                )
                // Compact: no status column, cluster extreme right.
                assertEquals(
                    area.right - SpeedHudPlacement.EDGE,
                    SpeedHudPlacement.anchor(area, compact = true).startX +
                        SpeedHudPlacement.CLUSTER_W, 0.01f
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

    @Test fun transientStatusPillsAtHudTopStacked() {
        for (area in areas) {
            assertEquals(
                area.left + CarControlRail.RESERVED,
                StatusPillPlacement.transientLeft(area), 0.01f
            )
            val slot0 = StatusPillPlacement.transientTop(area, slot = 0)
            val slot1 = StatusPillPlacement.transientTop(area, slot = 1)
            // HUD top (host cards own left), slots stacked.
            assertEquals(area.top + 8f, slot0, 0.01f)
            assertTrue(slot1 >= slot0 + StatusPillPlacement.PILL_H)
            // Ribbons below transient slots, clear of fallback
            // ETA pill top on 800x480 (bottom 396, pill 276).
            val syncBottom = StatusPillPlacement.ribbonTop(area, 1) +
                StatusPillPlacement.RIBBON_H
            if (area.bottom >= 396f) assertTrue(syncBottom <= 276f)
        }
    }

    @Test fun fullHudAnchoredLeftTopBottomAboveBar() {
        // Host cards inset visible area; full HUD anchors inside
        // it so rail is right of cards, not behind them (v91).
        val visible = reported(520f, 200f, 1280f, 620f)
        val hud = CarCompactMode.hudArea(visible, 1280f, 720f, compact = false)
        assertEquals(520f, hud.left, 0.01f); assertEquals(0f, hud.top, 0.01f)
        assertEquals(1280f, hud.right, 0.01f); assertEquals(620f, hud.bottom, 0.01f)
        assertEquals(520f + CarControlRail.RESERVED, hud.left + CarCompactMode.leftReserve(false), 0.01f)
        // Small dock inset (<15%) still anchors at surface edge.
        val dock = CarCompactMode.hudArea(reported(96f, 56f, 1280f, 620f), 1280f, 720f, false)
        assertEquals(0f, dock.left, 0.01f)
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
        assertEquals(388f, StatusPillPlacement.transientTop(panel, slot = 0), 0.01f)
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
        val bannerLeft = hud.left + CarCompactMode.leftReserve(false)
        assertEquals(520f + CarControlRail.RESERVED, bannerLeft, 0.01f)
        assertTrue(CarControlRail.rects(hud, navigating = true).take(4).all { it.right < bannerLeft })
        // Unreported (before first host callback): same extreme top.
        val un = CarCompactMode.hudArea(
            CarVisibleArea.effective(null, 1280f, 720f), 1280f, 720f, false
        )
        assertEquals(8f, CarCompactMode.maneuverTop(un), 0.01f)
        assertEquals(CarControlRail.RESERVED, un.left + CarCompactMode.leftReserve(false), 0.01f)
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

    @Test fun warningRibbonsClearCardRailAndTransientPills() {
        val area = reported(0f, 0f, 1280f, 620f)
        val left = StatusPillPlacement.ribbonLeft(area)
        assertTrue(left >= area.left + CarControlRail.RESERVED)
        // Below both transient slots (rerouting 0, ending 1).
        val slot1Bottom = StatusPillPlacement.transientTop(area, slot = 1) +
            StatusPillPlacement.PILL_H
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
        // Full ribbons anchor at HUD top slots (no phantom
        // surface maneuver-card offset).
        assertEquals(
            StatusPillPlacement.transientTop(panel, slot = 2),
            StatusPillPlacement.ribbonTop(panel, index = 0), 0.01f)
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

class GapColumnMinTopTest {
    private fun reported(l: Float, t: Float, r: Float, b: Float) =
        CarVisibleArea(l, t, r, b, reported = true)
    @org.junit.Test fun minTopClampsLeftOnlyNotRight() {
        val hud = CarCompactMode.hudArea(
            reported(520f, 200f, 1280f, 620f), 1280f, 720f, compact = false)
        val rects = CarControlRail.rects(hud, navigating = true, minTop = 200f)
        val left = rects.take(4); val right = rects.drop(4)
        org.junit.Assert.assertTrue(left.all { it.top >= 208f })
        // Right column unshrunk, starts near top below car icon.
        org.junit.Assert.assertTrue(right.first().top < 120f)
        org.junit.Assert.assertTrue(rects.all { it.bottom <= hud.bottom + 0.01f })
    }
    @org.junit.Test fun phantomMinTopNearBottomStaysOnArea() {
        val hud = CarCompactMode.hudArea(
            reported(520f, 560f, 1280f, 620f), 1280f, 720f, compact = false)
        val rects = CarControlRail.rects(hud, navigating = true, minTop = 560f)
        org.junit.Assert.assertTrue(rects.all { it.bottom <= hud.bottom + 0.01f })
        org.junit.Assert.assertTrue(rects.take(4).all {
            it.right - it.left >= 20f })
    }
}
