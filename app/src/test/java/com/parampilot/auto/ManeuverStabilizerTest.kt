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
        assertTrue(CarCompactMode.isCompact(CarVisibleArea(0f, 0f, 1280f, 400f, true), 1280f, 720f))
        // Unreported fallback never compact.
        assertFalse(CarCompactMode.isCompact(CarVisibleArea(0f, 0f, 700f, 720f, false), 1280f, 720f))
    }

    @Test fun compactContractHidesControlsKeepsEtaAndSpeeds() {
        // Compact: no host controls, no large host ETA card,
        // surface smaller ETA always drawn, no lane strip even
        // inside the speed-based lane window.
        assertFalse(CarCompactMode.hostControlsVisible(true))
        assertFalse(CarCompactMode.hostEtaCardVisible(true))
        assertTrue(CarCompactMode.surfaceEtaAlwaysDrawn(true))
        assertFalse(CarCompactMode.laneStripVisible(true, 100.0, 29.0))
        // Full: controls + host ETA card, ETA pill is fallback
        // only, lanes follow the speed-based window.
        assertTrue(CarCompactMode.hostControlsVisible(false))
        assertTrue(CarCompactMode.hostEtaCardVisible(false))
        assertFalse(CarCompactMode.surfaceEtaAlwaysDrawn(false))
        assertTrue(CarCompactMode.laneStripVisible(false, 100.0, 29.0))
        assertFalse(CarCompactMode.laneStripVisible(false, 3.0 * Units.METERS_PER_MILE, 29.0))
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
