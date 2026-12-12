package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.maplibre.android.geometry.LatLng

/**
 * Regression tests for the 2026-12-12 full-code-review HIGH
 * findings in the nav area (Gemini + Claude nav reviews).
 */
class NavFullReviewFixesTest {
    @Before fun setUp() = ManeuverStabilizer.reset()

    private fun turn(dist: Double, street: String = "") =
        NavManeuver(valid = true, type = "turn", modifier = "slight right", distanceM = dist, street = street)
    private fun total(dist: Double) =
        NavManeuver(valid = true, type = "continue", modifier = "straight", distanceM = dist, street = "Dest")

    // Gemini/Claude H1: slowing to a stop must not jump the held
    // distance back up (projection is incremental, not recomputed
    // from hold start at current speed).
    @Test fun heldDistanceDoesNotJumpUpWhenStopping() {
        ManeuverStabilizer.stabilize(turn(800.0), ManeuverStabilizer.Source.COMMA_TURN, "d", 96_000.0, 25.0, 0L)
        val moving = ManeuverStabilizer.stabilize(total(96_000.0), ManeuverStabilizer.Source.COMMA_PASS_THROUGH, "d", 96_000.0, 25.0, 2_000L)
        assertEquals(750.0, moving.maneuver.distanceM, 0.01)
        val stopped = ManeuverStabilizer.stabilize(total(95_950.0), ManeuverStabilizer.Source.COMMA_PASS_THROUGH, "d", 95_950.0, 0.0, 12_000L)
        assertEquals(750.0, stopped.maneuver.distanceM, 0.01)
    }

    // Claude H1: two consecutive identical unnamed turns — the
    // second must not be clamped to the first once it is reached.
    @Test fun secondIdenticalTurnNotClampedAfterFirstReached() {
        ManeuverStabilizer.stabilize(turn(100.0), ManeuverStabilizer.Source.DERIVED_TURN, "d", 96_000.0, 10.0, 0L)
        // 5 s at 10 m/s in 2 s-clamped ticks: projection exhausts.
        ManeuverStabilizer.stabilize(total(96_000.0), ManeuverStabilizer.Source.COMMA_PASS_THROUGH, "d", 96_000.0, 10.0, 2_000L)
        ManeuverStabilizer.stabilize(total(96_000.0), ManeuverStabilizer.Source.COMMA_PASS_THROUGH, "d", 96_000.0, 10.0, 4_000L)
        val next = ManeuverStabilizer.stabilize(turn(800.0), ManeuverStabilizer.Source.DERIVED_TURN, "d", 95_000.0, 10.0, 5_000L)
        assertEquals(800.0, next.maneuver.distanceM, 0.01)
    }

    // Same identity, large jump to a plausible next maneuver
    // (reroute / next turn) is accepted; jump to ~the whole trip
    // is still clamped as the total glitch.
    @Test fun plausibleNextTurnJumpAcceptedTotalJumpClamped() {
        ManeuverStabilizer.stabilize(turn(300.0), ManeuverStabilizer.Source.COMMA_TURN, "d", 96_000.0, 0.0, 0L)
        val rerouted = ManeuverStabilizer.stabilize(turn(800.0), ManeuverStabilizer.Source.COMMA_TURN, "d", 96_000.0, 0.0, 1_000L)
        assertEquals(800.0, rerouted.maneuver.distanceM, 0.01)
        val glitch = ManeuverStabilizer.stabilize(turn(96_000.0), ManeuverStabilizer.Source.DERIVED_TURN, "d", 96_000.0, 0.0, 2_000L)
        assertEquals(860.0, glitch.maneuver.distanceM, 0.01)
    }

    // Post-turn pass-through releases the held turn once the
    // projection is exhausted instead of sticking for HOLD_MS.
    @Test fun passThroughReleasesExhaustedHeldTurn() {
        ManeuverStabilizer.stabilize(turn(40.0), ManeuverStabilizer.Source.COMMA_TURN, "d", 96_000.0, 10.0, 0L)
        ManeuverStabilizer.stabilize(total(95_500.0), ManeuverStabilizer.Source.COMMA_PASS_THROUGH, "d", 95_500.0, 10.0, 2_000L)
        val after = ManeuverStabilizer.stabilize(total(95_000.0), ManeuverStabilizer.Source.COMMA_PASS_THROUGH, "d", 95_000.0, 10.0, 4_000L)
        assertEquals(95_000.0, after.maneuver.distanceM, 0.01)
    }

    // Backward clock step rebases instead of freezing the hold.
    @Test fun backwardClockDoesNotFreezeHold() {
        ManeuverStabilizer.stabilize(turn(800.0), ManeuverStabilizer.Source.COMMA_TURN, "d", 96_000.0, 0.0, 100_000L)
        // Clock steps back an hour; 30 s later (new clock) the hold
        // must have expired, not still be frozen by negative age.
        ManeuverStabilizer.stabilize(total(96_000.0), ManeuverStabilizer.Source.TOTAL_FALLBACK, "d", 96_000.0, 0.0, 40_000L)
        val later = ManeuverStabilizer.stabilize(total(90_000.0), ManeuverStabilizer.Source.TOTAL_FALLBACK, "d", 90_000.0, 0.0, 71_000L)
        assertEquals(90_000.0, later.maneuver.distanceM, 0.01)
    }

    @Test fun surfacesAreIsolated() {
        ManeuverStabilizer.stabilize(turn(800.0), ManeuverStabilizer.Source.COMMA_TURN, "d", 96_000.0, 0.0, 0L, surfaceKey = "comma")
        val phone = ManeuverStabilizer.stabilize(total(96_000.0), ManeuverStabilizer.Source.TOTAL_FALLBACK, "d", 96_000.0, 0.0, 1_000L, surfaceKey = "phone")
        assertEquals(96_000.0, phone.maneuver.distanceM, 0.01)
        val comma = ManeuverStabilizer.stabilize(total(96_000.0), ManeuverStabilizer.Source.TOTAL_FALLBACK, "d", 96_000.0, 0.0, 1_000L, surfaceKey = "comma")
        assertEquals(800.0, comma.maneuver.distanceM, 0.01)
    }

    // Gemini H2: expired pick's late settle cannot settle the
    // pick that replaced it (ownership token).
    @Test fun routePickStaleTokenCannotSettleReplacement() {
        val tx = RoutePickTransaction(timeoutMs = 1_000)
        val a = tx.beginTicket(previousId = 0, chosenId = 2, nowMs = 10_000)!!
        val b = tx.beginTicket(previousId = 0, chosenId = 1, nowMs = 11_001)!!
        assertNull(tx.settle(a, confirmed = true))
        assertEquals(1, tx.pendingId)
        assertEquals(1, tx.settle(b, confirmed = true))
        assertNull(tx.settle(b, confirmed = true))
    }

    // Gemini H3: destination switch with no routeKey yet, then a
    // first real key, is not a reroute; a later change is.
    @Test fun routeChangeTrackerDestinationSwitch() {
        val t = RouteChangeTracker()
        assertFalse(t.onSnapshot("A", "rA"))
        assertFalse(t.onSnapshot("B", null))
        assertFalse(t.onSnapshot("B", "rB"))
        assertFalse(t.onSnapshot("B", null))
        assertTrue(t.onSnapshot("B", "rB2"))
        assertFalse(t.onSnapshot(null, null))
        assertFalse(t.onSnapshot("B", "rB3"))
    }

    // Gemini H6 / Claude H4: total ETA never falls back to the
    // next-turn speed ETA.
    @Test fun totalEtaNeverUsesNextTurnDistance() {
        fun input(speed: Double, durationMin: Int?) = GuidanceMath.Input(
            effNavValid = true, effNavDistanceM = 1_000.0,
            navValid = true, navDistanceM = 1_000.0,
            routeDistanceMiles = 59.9, routeDurationMin = durationMin,
            destDistanceM = null, destHasCoordinates = false,
            destLat = 0.0, destLng = 0.0, gpsLat = null, gpsLng = null,
            rawSpeedMs = speed, progressRemainingM = null,
            progressFractionRemaining = null
        )
        // Moving, no trip-level data: no total ETA (not 1000/25=40 s).
        assertNull(GuidanceMath.compute(input(25.0, null)).totalEtaSeconds)
        // Route duration present: same total moving or stopped.
        assertEquals(2_700L, GuidanceMath.compute(input(25.0, 45)).totalEtaSeconds)
        assertEquals(2_700L, GuidanceMath.compute(input(0.0, 45)).totalEtaSeconds)
        // Step duration is step-level only.
        assertEquals(40L, GuidanceMath.compute(input(25.0, 45)).stepDurationSeconds)
        assertNull(GuidanceMath.compute(input(0.0, 45)).stepDurationSeconds)
    }

    // Gemini H7: truncated/malformed polylines do not throw.
    @Test fun decodePolylineTruncated() {
        val pts = listOf(LatLng(33.0, -112.0), LatLng(33.01, -112.01), LatLng(33.02, -112.0))
        val encoded = NavigationManager.encodePolyline(pts)
        assertEquals(3, NavigationManager.decodePolyline(encoded).size)
        // Every truncation decodes to a prefix without throwing.
        for (i in 0..encoded.length) {
            val decoded = NavigationManager.decodePolyline(encoded.substring(0, i))
            assertTrue(decoded.size <= 3)
        }
        assertTrue(NavigationManager.decodePolyline("~~~~~~").isEmpty() ||
            NavigationManager.decodePolyline("~~~~~~").size <= 1)
        assertTrue(NavigationManager.decodePolyline("").isEmpty())
    }

    // Gemini H8: stops are not starved by signals; markers behind
    // the vehicle do not spend the budget.
    @Test fun staticOverlayMergesAndFiltersBehind() {
        fun marker(kind: RouteFeatures.Kind, along: Double) =
            RouteFeatures.Marker(kind, LatLng(33.0 + along / 1e6, -112.0), along)
        val signals = (0 until 30).map { marker(RouteFeatures.Kind.SIGNAL, it * 100.0) }
        val stops = listOf(marker(RouteFeatures.Kind.STOP, 150.0))
        val overlay = RouteFeatures.staticEmojiOverlay(signals, stops)
        assertTrue(overlay.contains("1f6d1")) // stop sign present
        val ahead = RouteFeatures.staticEmojiOverlay(signals, stops, aheadFromM = 2_000.0)
        // Only markers >= 1950 m: signals at 2000..2900 (10), no stop.
        assertEquals(10, ahead.split("url-").size - 1)
        assertFalse(ahead.contains("1f6d1"))
    }

    // Claude H2: cloud classification.
    @Test fun cloudTargetClassification() {
        val nav = NavigationManager()
        assertFalse(nav.isCloudTarget("http://192.168.1.5"))
        assertFalse(nav.isCloudTarget("http://192.168.1.5:8082"))
        assertFalse(nav.isCloudTarget("192.168.1.5"))
        assertTrue(nav.isCloudTarget("https://galaxy.firestar.link/abc123"))
        assertTrue(nav.isCloudTarget("galaxy.firestar.link/abc123"))
        assertFalse(nav.isCloudTarget("http://galaxy.firestar.link.evil.example"))
        // A custom https Galaxy base (dedicated URL setting) is cloud.
        assertTrue(nav.isCloudTarget("https://galaxy.example.com/abc123"))
    }

    // Gemini H5: host list cap keeps the selected route.
    @Test fun routesScreenCapKeepsSelected() {
        val routes = (0..9).map { RouteOption(it, emptyList(), 10 + it, 1.0, "r$it") }
        assertEquals(listOf(0, 1, 2, 3, 4, 5),
            RoutesScreen.cappedRoutes(routes, selectedId = 2, limit = 6).map { it.id })
        assertEquals(listOf(0, 1, 2, 3, 4, 9),
            RoutesScreen.cappedRoutes(routes, selectedId = 9, limit = 6).map { it.id })
        assertEquals(10, RoutesScreen.cappedRoutes(routes, 9, 20).size)
    }
}
