package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Left-gap layout policy (Param, 2026-12-19 v109 photo). */
class SimplifiedCarLayoutTest {

    @Test fun hostCardsSmallerContent() {
        // Turn cue: one line, road only.
        assertEquals("W Thunderbird Rd",
            HostCardContent.cue("W Thunderbird Rd"))
        assertEquals("W Thunderbird Rd",
            HostCardContent.cue("W Thunderbird\nRd"))
        assertEquals("Route", HostCardContent.cue("  "))
        assertEquals("Route", HostCardContent.cue(null))
        assertEquals("Destination",
            HostCardContent.cue("", "Destination"))
        // No extra road line, no destination/Home ETA title.
        assertNull(HostCardContent.roadLine())
        assertNull(HostCardContent.tripText())
    }

    @Test fun labelsMatchDiagram() {
        assertEquals("Recenter",
            CarControlRail.label(CarRailButton.RECENTER))
        assertEquals("Mute", CarControlRail.label(CarRailButton.MUTE))
        assertEquals("More", CarControlRail.label(CarRailButton.MORE))
        assertEquals("Alt routes",
            CarControlRail.label(CarRailButton.ALTERNATE_ROUTES))
        assertEquals("Search",
            CarControlRail.label(CarRailButton.SEARCH))
        assertEquals("Pin", CarControlRail.label(CarRailButton.PIN))
        assertEquals("Zoom +",
            CarControlRail.label(CarRailButton.ZOOM_IN))
        assertEquals("Zoom −",
            CarControlRail.label(CarRailButton.ZOOM_OUT))
        assertEquals("North",
            CarControlRail.label(CarRailButton.COMPASS))
    }

    @Test fun everyExistingControlPreserved() {
        val visible = CarControlRail.PRIMARY_BUTTONS.toSet() +
            CarControlRail.MORE_BUTTONS_NAV.toSet() +
            CarControlRail.STATUS_BUTTONS.toSet()
        // All pre-simplification rail buttons still exist
        // somewhere: primary, More panel, or status pill.
        assertEquals(CarRailButton.values().toSet(), visible)
        // Repeat-tap controls keep the panel open; the rest
        // collapse it after acting.
        assertTrue(CarControlRail.keepsPanelOpen(CarRailButton.ZOOM_IN))
        assertTrue(CarControlRail.keepsPanelOpen(CarRailButton.ZOOM_OUT))
        assertTrue(CarControlRail.keepsPanelOpen(CarRailButton.COMPASS))
        assertFalse(CarControlRail.keepsPanelOpen(
            CarRailButton.ALTERNATE_ROUTES))
        // GPS/Net once only: status pill, never More panel.
        assertFalse(CarRailButton.SATELLITE in
            CarControlRail.MORE_BUTTONS_NAV)
        assertFalse(CarRailButton.GLOBE in
            CarControlRail.MORE_BUTTONS_NAV)
        assertTrue(CarRailButton.SATELLITE in
            CarControlRail.STATUS_BUTTONS)
        assertTrue(CarRailButton.GLOBE in
            CarControlRail.STATUS_BUTTONS)
    }

    @Test fun compactPreservesSkipStopAndSpeeds() {
        // Compact host strip: APP_ICON + End/Skip-stop action.
        assertEquals(
            listOf(CarHostAction.APP_ICON, CarHostAction.END),
            CarCompactMode.hostActions(compact = true, hasNav = true))
        // Speed cluster extreme bottom-right in compact too.
        val panel = CarVisibleArea(0f, 0f, 700f, 620f, true)
        assertEquals(700f - CarControlRail.EDGE,
            SpeedHudPlacement.anchor(panel, compact = true).startX +
                SpeedHudPlacement.CLUSTER_W, 0.01f)
        // Lanes only near maneuver (speed-based rule intact).
        assertTrue(ManeuverLogic.shouldShowLaneGuidance(100.0, 29.0))
        assertFalse(ManeuverLogic.shouldShowLaneGuidance(
            3.0 * Units.METERS_PER_MILE, 29.0))
    }

    @Test fun controlsInLeftGapNotMiddleOrRight() {
        assertEquals(CarControlRail.EDGE,
            CarControlRail.RESERVED, 0.01f)
        // v109 photo geometry: 800x480 surface, host cards
        // inset visible area to x~364, top~120, HUD bottom
        // ~400. Controls must sit LEFT of the inset, between
        // turn card bottom (~148) and ETA bar top (~296) —
        // not at the inset (middle, the v109 bug).
        val hud = CarCompactMode.hudArea(
            CarVisibleArea(364f, 120f, 800f, 400f, true),
            800f, 480f, compact = false)
        val gap = CarControlRail.gapRect(hud, minTop = 120f)
        assertTrue(gap.left <= CarControlRail.EDGE + 0.01f)
        assertTrue(gap.right <= 364f)
        assertTrue(gap.top >= 140f && gap.bottom <= 300f)
        val rects = CarControlRail.rects(
            hud, navigating = true, minTop = 120f)
        assertEquals(CarControlRail.PRIMARY_BUTTONS,
            rects.map { it.button })
        assertTrue(rects.all {
            it.left >= gap.left && it.right <= gap.right &&
                it.top >= gap.top && it.bottom <= gap.bottom })
        // Row, left-to-right, full-size buttons.
        assertTrue(rects[0].left < rects[1].left &&
            rects[1].left < rects[2].left)
        assertEquals(CarControlRail.BUTTON,
            rects[0].right - rects[0].left, 0.01f)
        val pill = CarControlRail.statusPillRect(hud, minTop = 120f)
        assertTrue(pill.left >= gap.left && pill.right <= gap.right &&
            pill.top >= gap.top && pill.bottom <= rects[0].top)
        // Status segments tile the pill: BT / Net / GPS once.
        val segs = CarControlRail.statusRects(hud, minTop = 120f)
        assertEquals(CarControlRail.STATUS_BUTTONS,
            segs.map { it.button })
        assertEquals(pill.left, segs.first().left, 0.01f)
        assertEquals(pill.right, segs.last().right, 0.01f)
        // Expanded More panel fills the same gap; More close
        // + preserved actions, no GPS/Net duplicates.
        val panel = CarControlRail.morePanelRect(
            hud, navigating = true, minTop = 120f)
        assertTrue(panel.left >= gap.left && panel.right <= gap.right &&
            panel.top >= gap.top && panel.bottom <= gap.bottom)
        val expanded = CarControlRail.rects(
            hud, navigating = true, minTop = 120f,
            moreExpanded = true)
        assertEquals(listOf(CarRailButton.MORE) +
            CarControlRail.MORE_BUTTONS_NAV,
            expanded.map { it.button })
        assertTrue(expanded.all {
            it.left >= panel.left && it.right <= panel.right &&
                it.top >= panel.top && it.bottom <= panel.bottom })
        assertTrue(expanded.none {
            it.button == CarRailButton.SATELLITE ||
                it.button == CarRailButton.GLOBE })
        // No overlapping rects expanded, idle or navigating
        // (idle More close must not cover Compass).
        for (nav in listOf(false, true)) {
            val rs = CarControlRail.rects(
                hud, navigating = nav, minTop = 120f,
                moreExpanded = true)
            for (i in rs.indices) for (j in i + 1 until rs.size) {
                val a = rs[i]; val b = rs[j]
                assertTrue(a.right <= b.left || b.right <= a.left ||
                    a.bottom <= b.top || b.bottom <= a.top)
            }
        }
        // Both warning ribbons fit inside the gap on 800x480.
        for (idx in 0..1) {
            val ribbon = CarControlRail.ribbonRect(hud, idx, 120f)
            assertTrue(ribbon.left >= gap.left &&
                ribbon.right <= gap.right &&
                ribbon.top >= gap.top &&
                ribbon.bottom <= gap.bottom + 0.01f)
        }
        // Status segments near 48dp touch height.
        assertTrue(segs.all { it.bottom - it.top >= 48f })
        // Speed cluster is the right-side exception.
        assertTrue(SpeedHudPlacement.anchor(hud).startX > 400f)
        // Fallback ETA pill: same place as host ETA bar,
        // bottom-left at the surface edge.
        val fallback = CarEtaPill.layout(
            hud, compact = false, clusterW = 132f,
            clusterEdge = 14f)!!
        assertEquals(CarControlRail.EDGE, fallback.pill.left, 0.01f)
        assertEquals(hud.bottom - CarEtaPill.BOTTOM_MARGIN,
            fallback.pill.bottom, 0.01f)
        assertTrue(fallback.pill.right <= 400f)
        assertTrue(fallback.pill.top >= gap.bottom)
    }

    @Test fun narrowAndWideHudStayInLeftGap() {
        // Wide 1280 HUD, host inset 520: gap left of inset,
        // everything left of surface midline.
        val hud = CarCompactMode.hudArea(
            CarVisibleArea(520f, 200f, 1280f, 620f, true),
            1280f, 720f, compact = false)
        val gap = CarControlRail.gapRect(hud, minTop = 200f)
        assertTrue(gap.right <= 520f)
        assertTrue(CarControlRail.rects(
            hud, navigating = true, minTop = 200f,
            moreExpanded = true).all { it.right <= gap.right })
        assertTrue(CarControlRail.statusPillRect(
            hud, minTop = 200f).right <= gap.right)
        assertTrue(CarControlRail.morePanelRect(
            hud, navigating = true, minTop = 200f)
            .right <= gap.right)
        // No-inset surface: gap is left band, never middle.
        val plain = CarVisibleArea(0f, 0f, 800f, 480f, true)
        val plainGap = CarControlRail.gapRect(plain)
        assertTrue(plainGap.right <= 420f)
        assertTrue(CarControlRail.rects(plain, navigating = true)
            .all { it.right <= plainGap.right })
        // Idle More: no nav-only, panel in gap.
        val idle = CarControlRail.rects(
            hud, minTop = 200f, moreExpanded = true)
        assertEquals(listOf(CarRailButton.MORE) +
            CarControlRail.MORE_BUTTONS_IDLE,
            idle.map { it.button })
    }
}
