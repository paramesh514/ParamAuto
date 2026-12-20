package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exact simplified-layout policy (Param, 2026-12-19 diagram). */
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

    @Test fun noControlsOnRightSide() {
        // Gap column reserve clears Recenter/Mute/More.
        assertEquals(CarControlRail.EDGE + CarControlRail.BUTTON + 8f,
            CarControlRail.RESERVED, 0.01f)
        assertEquals(CarControlRail.RESERVED,
            CarCompactMode.leftReserve(compact = false), 0.01f)
        // Host-card HUD (1280 surface, cards inset to 520):
        // every control + pill + expanded panel stays in the
        // left half of the HUD; right half route + speeds.
        val hud = CarCompactMode.hudArea(
            CarVisibleArea(520f, 200f, 1280f, 620f, true),
            1280f, 720f, compact = false)
        val mid = hud.left + hud.width / 2f
        assertTrue(CarControlRail.rects(
            hud, navigating = true, moreExpanded = true)
            .all { it.right <= mid })
        assertTrue(CarControlRail.statusPillRect(hud).right <= mid)
        assertTrue(CarControlRail.morePanelRect(
            hud, navigating = true).right <= mid)
        // Speed cluster is the right-side exception.
        assertTrue(SpeedHudPlacement.anchor(hud).startX > mid)
    }

    @Test fun narrowHudAndMinTopPanelStayLeftHalf() {
        // 800x480 with host cards: HUD 360..800, mid 580.
        val hud = CarVisibleArea(360f, 0f, 800f, 480f, true)
        val mid = hud.left + hud.width / 2f
        assertTrue(CarControlRail.statusPillRect(hud).right <= mid)
        assertTrue(CarControlRail.morePanelRect(
            hud, navigating = true).right <= mid)
        assertTrue(CarControlRail.rects(
            hud, navigating = true, moreExpanded = true)
            .all { it.right <= mid })
        // Realistic minTop (host top inset): panel full size
        // when no fallback ETA, smaller only when it shows.
        val docked = CarCompactMode.hudArea(
            CarVisibleArea(520f, 200f, 1280f, 620f, true),
            1280f, 720f, compact = false)
        val full = CarControlRail.morePanelRect(
            docked, navigating = true, minTop = 200f)
        assertEquals(CarControlRail.panelNaturalWidth(),
            full.width, 0.01f)
        val reserved = CarControlRail.morePanelRect(
            docked, navigating = true, minTop = 200f,
            etaFallbackVisible = true)
        assertTrue(reserved.bottom <= 620f -
            CarEtaPill.BOTTOM_MARGIN - CarEtaPill.FULL_FALLBACK_H)
        assertTrue(reserved.width < full.width)
    }
}
