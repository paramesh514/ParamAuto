package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ManeuverStabilizerTest {
    @Before fun setUp() = ManeuverStabilizer.reset()

    private fun turn(dist: Double, street: String = "Chapel Rd") =
        NavManeuver(valid = true, type = "turn", modifier = "right", distanceM = dist, street = street)
    private fun total(dist: Double) =
        NavManeuver(valid = true, type = "continue", modifier = "straight", distanceM = dist, street = "780 Chapel Rd")

    @Test fun totalFallbackDoesNotDisplaceRecentTurn() {
        val a = ManeuverStabilizer.stabilize(turn(800.0), ManeuverStabilizer.Source.DERIVED_TURN, "d", 96_000.0, 10.0, 0L)
        assertEquals(800.0, a.maneuver.distanceM, 0.01)
        // 2s later pass-through total arrives: held turn counts down.
        val b = ManeuverStabilizer.stabilize(total(96_000.0), ManeuverStabilizer.Source.COMMA_PASS_THROUGH, "d", 96_000.0, 10.0, 2_000L)
        assertEquals(780.0, b.maneuver.distanceM, 0.01)
        assertEquals("Chapel Rd", b.maneuver.street)
        // Alternating back to derived turn: no flicker.
        val c = ManeuverStabilizer.stabilize(turn(770.0), ManeuverStabilizer.Source.DERIVED_TURN, "d", 95_900.0, 10.0, 3_000L)
        assertEquals(770.0, c.maneuver.distanceM, 0.01)
    }

    @Test fun totalShownWhenNoRecentTurn() {
        val a = ManeuverStabilizer.stabilize(total(96_000.0), ManeuverStabilizer.Source.TOTAL_FALLBACK, "d", 96_000.0, 0.0, 0L)
        assertEquals(96_000.0, a.maneuver.distanceM, 0.01)
        ManeuverStabilizer.stabilize(turn(500.0), ManeuverStabilizer.Source.COMMA_TURN, "d", 96_000.0, 0.0, 1_000L)
        val stale = ManeuverStabilizer.stabilize(total(90_000.0), ManeuverStabilizer.Source.TOTAL_FALLBACK, "d", 90_000.0, 0.0, 30_000L)
        assertEquals(90_000.0, stale.maneuver.distanceM, 0.01)
    }

    @Test fun sameManeuverUpwardJumpClamped() {
        ManeuverStabilizer.stabilize(turn(800.0), ManeuverStabilizer.Source.COMMA_TURN, "d", 96_000.0, 10.0, 0L)
        val b = ManeuverStabilizer.stabilize(turn(96_000.0), ManeuverStabilizer.Source.DERIVED_TURN, "d", 96_000.0, 10.0, 1_000L)
        assertEquals(850.0, b.maneuver.distanceM, 0.01)
    }

    @Test fun newManeuverAndDestinationResetAccepted() {
        ManeuverStabilizer.stabilize(turn(800.0), ManeuverStabilizer.Source.COMMA_TURN, "d", 96_000.0, 0.0, 0L)
        val b = ManeuverStabilizer.stabilize(turn(5_000.0, "Other Rd"), ManeuverStabilizer.Source.COMMA_TURN, "d", 96_000.0, 0.0, 1_000L)
        assertEquals(5_000.0, b.maneuver.distanceM, 0.01)
        val c = ManeuverStabilizer.stabilize(total(50_000.0), ManeuverStabilizer.Source.TOTAL_FALLBACK, "other", 50_000.0, 0.0, 2_000L)
        assertEquals(50_000.0, c.maneuver.distanceM, 0.01)
    }

    @Test fun transitionJournaledOnlyOnSourceChange() {
        val a = ManeuverStabilizer.stabilize(turn(800.0), ManeuverStabilizer.Source.COMMA_TURN, "d", 0.0, 0.0, 0L)
        assertNotNull(a.transition)
        val b = ManeuverStabilizer.stabilize(turn(790.0), ManeuverStabilizer.Source.COMMA_TURN, "d", 0.0, 0.0, 1_000L)
        assertNull(b.transition)
    }

    @Test fun laneGuidanceOnlyWithinTwoMiles() {
        assertFalse(ManeuverLogic.shouldShowLaneGuidance(0.0))
        assertTrue(ManeuverLogic.shouldShowLaneGuidance(100.0))
        // Highway speed: 2-mile lead. Local speed: near only.
        assertTrue(ManeuverLogic.shouldShowLaneGuidance(2.0 * Units.METERS_PER_MILE, 29.0))
        assertFalse(ManeuverLogic.shouldShowLaneGuidance(2.0 * Units.METERS_PER_MILE + 1.0, 29.0))
        assertFalse(ManeuverLogic.shouldShowLaneGuidance(1.5 * Units.METERS_PER_MILE, 11.0))
        assertTrue(ManeuverLogic.shouldShowLaneGuidance(0.4 * Units.METERS_PER_MILE, 11.0))
        assertFalse(ManeuverLogic.shouldShowLaneGuidance(59.0 * Units.METERS_PER_MILE))
    }

    @Test fun compactModeDetection() {
        // Full surface: not compact. Split (music panel): compact.
        assertFalse(CarCompactMode.isCompact(CarVisibleArea(0f, 0f, 1280f, 720f, true), 1280f, 720f))
        assertTrue(CarCompactMode.isCompact(CarVisibleArea(0f, 0f, 700f, 720f, true), 1280f, 720f))
        assertTrue(CarCompactMode.isCompact(CarVisibleArea(0f, 0f, 1280f, 340f, true), 1280f, 720f))
        // Full screenshot 2026-12-12: host cards inset left/top,
        // AA bar inset bottom -> FULL, not compact.
        assertFalse(CarCompactMode.isCompact(CarVisibleArea(520f, 200f, 1280f, 620f, true), 1280f, 720f))
        // Small square / 3:4 portrait full-screen head units are
        // FULL (area fills surface) — never compact by size alone.
        assertFalse(CarCompactMode.isCompact(CarVisibleArea(0f, 0f, 720f, 620f, true), 720f, 720f))
        assertFalse(CarCompactMode.isCompact(CarVisibleArea(0f, 0f, 600f, 700f, true), 600f, 800f))
        // Unreported fallback never compact.
        assertFalse(CarCompactMode.isCompact(CarVisibleArea(0f, 0f, 700f, 720f, false), 1280f, 720f))
        // Portrait full-screen head unit stays FULL (controls
        // visible), even though aspect is well under 1.05.
        assertFalse(CarCompactMode.isCompact(CarVisibleArea(0f, 0f, 720f, 1180f, true), 720f, 1280f))
        // Wide near-square full display stays FULL.
        assertFalse(CarCompactMode.isCompact(CarVisibleArea(0f, 0f, 1024f, 1024f, true), 1024f, 1024f))
        // Left inset is NOT compact (2026-12-15 v91 photo): host
        // NavigationTemplate maneuver/ETA cards occupy the left
        // ~47% persistently, insetting the stable area exactly
        // like a left split panel; treating it as compact hid
        // the whole control rail in full view. Rail stays.
        val leftPanel = CarVisibleArea(580f, 0f, 1280f, 620f, true)
        assertFalse(CarCompactMode.isCompact(leftPanel, 1280f, 720f))
        assertFalse(CarCompactMode.isCompact(
            CarVisibleArea(520f, 200f, 1280f, 620f, true), 1280f, 720f,
            stable = CarVisibleArea(600f, 0f, 1280f, 620f, true)))
        assertEquals(
            leftPanel,
            CarCompactMode.hudArea(leftPanel, 1280f, 720f, compact = true)
        )
        // Widescreen right split panel (1152 of 1920) -> compact
        // via right-edge fraction despite wide aspect.
        assertTrue(CarCompactMode.isCompact(CarVisibleArea(0f, 0f, 1152f, 620f, true), 1920f, 720f))
        // Left inset at any top stays FULL (host cards, above).
        assertFalse(CarCompactMode.isCompact(
            CarVisibleArea(700f, 80f, 1920f, 1000f, true), 1920f, 1080f))
        assertFalse(CarCompactMode.isCompact(
            CarVisibleArea(700f, 200f, 1920f, 1000f, true), 1920f, 1080f,
            stable = CarVisibleArea(700f, 80f, 1920f, 1000f, true)))
        // Host card left/top inset but stable area full -> FULL.
        assertFalse(CarCompactMode.isCompact(
            CarVisibleArea(520f, 200f, 1280f, 620f, true), 1280f, 720f,
            stable = CarVisibleArea(0f, 0f, 1280f, 620f, true)))
        // Widescreen 80% map / 20% right panel: FULL controls, but
        // HUD right stays left of the panel (speeds not under it).
        val wide = CarVisibleArea(0f, 0f, 1536f, 640f, true)
        assertFalse(CarCompactMode.isCompact(wide, 1920f, 720f))
        assertEquals(1536f,
            CarCompactMode.hudArea(wide, 1920f, 720f, compact = false).right, 0.01f)
        // Full HUD top anchors to surface top; left anchors
        // inside the visible area when host cards inset it
        // >=15% (2026-12-15: gap column at x=12 sits between
        // host maneuver/ETA cards, per approved diagram).
        val docked = CarCompactMode.hudArea(
            CarVisibleArea(520f, 200f, 1280f, 620f, true), 1280f, 720f,
            compact = false,
            stable = CarVisibleArea(96f, 56f, 1280f, 620f, true))
        assertEquals(520f, docked.left, 0.01f)
        assertEquals(0f, docked.top, 0.01f)
        assertEquals(1280f, docked.right, 0.01f)
        assertEquals(620f, docked.bottom, 0.01f)
        assertEquals(8f, CarCompactMode.maneuverTop(docked), 0.01f)
        assertEquals(CarControlRail.EDGE,
            CarCompactMode.leftReserve(false), 0.01f)
        // Left-gap layout: primary row left of host inset,
        // between turn card and ETA bar; nothing middle/right.
        val rail = CarControlRail.rects(docked, navigating = true)
        assertEquals(CarControlRail.PRIMARY_BUTTONS, rail.map { it.button })
        val gap = CarControlRail.gapRect(docked)
        assertTrue(rail.all {
            it.left >= gap.left && it.right <= gap.right &&
                it.top >= gap.top && it.bottom <= gap.bottom })
        assertTrue(rail.all { it.right <= 520f })
    }

    @Test fun compactContractHidesControlsKeepsEtaAndSpeeds() {
        // Compact: no host controls, host ETA card present (NF-2),
        // surface ETA fallback only when host estimate absent,
        // no lane strip even inside the speed-based lane window.
        assertFalse(CarCompactMode.hostControlsVisible(true))
        assertTrue(CarCompactMode.surfaceEtaFallbackVisible(false))
        assertFalse(CarCompactMode.surfaceEtaFallbackVisible(true))
        assertFalse(ManeuverLogic.shouldShowLaneGuidance(3.0 * Units.METERS_PER_MILE, 29.0))
        // Full: controls, host ETA card present per NF-2 with
        // surface fallback only when it cannot exist, lanes
        // follow the speed-based window.
        assertTrue(CarCompactMode.hostControlsVisible(false))
        // Locked layout: navigating full mode has no host strip
        // (extra top-right buttons); idle full keeps it.
        assertFalse(CarCompactMode.hostControlsVisible(false, hasNav = true))
        assertTrue(CarCompactMode.hostControlsVisible(false, hasNav = false))
        // No hanging Search while navigating (Param,
        // 2026-12-14): nav strip APP_ICON only (template
        // requires a strip), idle keeps Search/Home/Work.
        assertEquals(
            listOf(CarHostAction.SEARCH, CarHostAction.HOME,
                CarHostAction.WORK),
            CarCompactMode.idleHostActions())
        assertEquals(
            listOf(CarHostAction.APP_ICON),
            CarCompactMode.navHostActions())
        // ACTIONS_CONSTRAINTS_NAVIGATION max 4 incl. Dismiss.
        assertTrue(CarCompactMode.idleHostActions().size + 1 <= 4)
        assertTrue(CarCompactMode.navHostActions().isNotEmpty())
        assertEquals(CarCompactMode.idleHostActions(),
            CarCompactMode.hostActions(compact = false, hasNav = false))
        assertEquals(CarCompactMode.navHostActions(),
            CarCompactMode.hostActions(compact = false, hasNav = true))
        // Compact navigating: APP_ICON + host End (no surface
        // controls in compact); full navigating APP_ICON only.
        assertEquals(
            listOf(CarHostAction.APP_ICON, CarHostAction.END),
            CarCompactMode.hostActions(compact = true, hasNav = true))
        assertEquals(listOf(CarHostAction.APP_ICON),
            CarCompactMode.hostActions(compact = true, hasNav = false))
        assertTrue(CarCompactMode.surfaceEtaFallbackVisible(false))
        assertFalse(CarCompactMode.surfaceEtaFallbackVisible(true))
        // Host Step lanes follow the speed-based window.
        assertTrue(ManeuverLogic.shouldShowLaneGuidance(100.0, 29.0))
        assertFalse(ManeuverLogic.shouldShowLaneGuidance(3.0 * Units.METERS_PER_MILE, 29.0))
    }

    @Test fun etaCardLockedLayout() {
        val area = CarVisibleArea(0f, 0f, 1280f, 620f, true)
        // Full fallback: smaller card, NO our-X (host X only).
        val full = CarEtaPill.layout(area, compact = false,
            clusterW = 132f, clusterEdge = 14f)!!
        assertEquals(CarControlRail.RESERVED, full.pill.left, 0.01f)
        assertEquals(620f - CarEtaPill.BOTTOM_MARGIN, full.pill.bottom, 0.01f)
        assertEquals(16f, CarEtaPill.textLeftInset(full), 0.01f)
        assertEquals(88f, full.pill.height, 0.01f)
        // Compact: reduced-height card, still no our-X.
        val compact = CarEtaPill.layout(area, compact = true,
            clusterW = 132f, clusterEdge = 14f)!!
        assertTrue(compact.pill.height < full.pill.height)
        assertTrue(CarEtaPill.layout(
            CarVisibleArea(0f, 0f, 200f, 620f, true), compact = false,
            clusterW = 132f, clusterEdge = 14f) == null)
        // Full fallback (host estimate absent): same place
        // as host ETA bar, bottom-left at surface edge.
        val fallback = CarEtaPill.layout(
            CarCompactMode.hudArea(
                CarVisibleArea(520f, 0f, 1280f, 620f, true),
                1280f, 720f, compact = false),
            compact = false, clusterW = 180f, clusterEdge = 20f,
            leftReserve = CarCompactMode.leftReserve(false))!!
        assertEquals(CarEtaPill.FULL_FALLBACK_H, fallback.pill.height, 0.01f)
        assertEquals(CarControlRail.EDGE, fallback.pill.left, 0.01f)
        assertTrue(fallback.pill.right <= 1280f - 180f)
    }

    @Test fun laneThresholdSpeedBasedValues() {
        // Highway ~65 mph: capped at 2 mi. Local ~25 mph: ~0.78 mi.
        // Slow/stopped: 0.5 mi floor (as near as practical).
        assertEquals(2.0 * Units.METERS_PER_MILE, ManeuverLogic.laneGuidanceThresholdM(29.0), 0.01)
        assertEquals(11.0 * 112.0, ManeuverLogic.laneGuidanceThresholdM(11.0), 0.01)
        assertEquals(0.5 * Units.METERS_PER_MILE, ManeuverLogic.laneGuidanceThresholdM(0.0), 0.01)
    }

    @Test fun guidanceStepIsNeverTotal() {
        val r = GuidanceMath.compute(
            GuidanceMath.Input(
                effNavValid = false, effNavDistanceM = 0.0,
                navValid = false, navDistanceM = 0.0,
                routeDistanceMiles = 59.9, routeDurationMin = 65,
                destDistanceM = null, destHasCoordinates = false,
                destLat = 0.0, destLng = 0.0, gpsLat = null, gpsLng = null,
                rawSpeedMs = 0.0, progressRemainingM = null, progressFractionRemaining = null
            )
        )
        assertNull(r.stepDistanceM); assertNull(r.stepDistanceMiles)
        assertEquals(59.9, r.totalDistanceMiles!!, 0.01)
    }
}
