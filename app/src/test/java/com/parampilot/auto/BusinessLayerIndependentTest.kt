package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Business layer alone: units, guidance, maneuvers, sharing, route choice. */
class BusinessLayerIndependentTest {
    private fun input(
        effValid: Boolean = false, effM: Double = 0.0,
        navValid: Boolean = false, navM: Double = 0.0,
        routeMiles: Double? = null, routeMin: Int? = null,
        speed: Double = 0.0, commaM: Double = 0.0, commaSec: Double = 0.0,
        progressM: Double? = null, progressFrac: Double? = null
    ) = GuidanceMath.Input(effValid, effM, navValid, navM, routeMiles, routeMin,
        null, false, 0.0, 0.0, null, null, speed, progressM, progressFrac, commaM, commaSec)

    @Test fun durationZero() = assertEquals(0, Units.durationMin(0.0))
    @Test fun durationRoundsUp() = assertEquals(2, Units.durationMin(61.0))
    @Test fun durationExactMinute() = assertEquals(1, Units.durationMin(60.0))
    @Test fun milesTenthsTruncates() = assertEquals(1.9, Units.milesTenths(Units.METERS_PER_MILE * 1.99), 0.001)
    @Test fun remainingMinutesCeil() = assertEquals(2L, GuidanceMath.remainingMinutes(61_000, 0))
    @Test fun remainingMinutesPast() = assertEquals(0L, GuidanceMath.remainingMinutes(0, 61_000))
    @Test fun haversineSamePoint() = assertEquals(0.0, GuidanceMath.haversineM(33.0, -112.0, 33.0, -112.0), 0.001)
    @Test fun haversineLatitudeDegree() = assertEquals(111_195.0, GuidanceMath.haversineM(0.0, 0.0, 1.0, 0.0), 50.0)
    @Test fun guidanceEmptyNoNumbers() {
        val r = GuidanceMath.compute(input())
        assertNull(r.stepDistanceM); assertNull(r.etaSeconds); assertNull(r.totalEtaSeconds)
    }
    @Test fun guidanceStepFromEffective() =
        assertEquals(500.0, GuidanceMath.compute(input(effValid = true, effM = 500.0)).stepDistanceM!!, 0.001)
    @Test fun guidanceEtaAtSpeed() =
        assertEquals(50L, GuidanceMath.compute(input(navValid = true, navM = 500.0, speed = 10.0)).etaSeconds)
    @Test fun guidanceEtaRouteWhenStopped() =
        assertEquals(1_200L, GuidanceMath.compute(input(routeMin = 20, speed = 0.0)).etaSeconds)
    @Test fun guidanceCommaTotalsWin() {
        val r = GuidanceMath.compute(input(routeMiles = 9.0, routeMin = 20, commaM = 3_000.0, commaSec = 300.0))
        assertEquals(3_000.0, r.totalDistanceM!!, 0.001); assertEquals(300L, r.totalEtaSeconds)
    }
    @Test fun guidanceProgressScalesEta() =
        assertEquals(600L, GuidanceMath.compute(input(routeMin = 20, progressM = 1_000.0, progressFrac = 0.5)).totalEtaSeconds)
    @Test fun guidanceStepDurationNeedsSpeed() =
        assertNull(GuidanceMath.compute(input(effValid = true, effM = 500.0, speed = 0.0)).stepDurationSeconds)
    @Test fun maneuverArrive() = assertEquals(ManeuverKind.ARRIVE, ManeuverLogic.classify("arrive", ""))
    @Test fun maneuverLeftTurn() = assertEquals(ManeuverKind.TURN, ManeuverLogic.classify("turn", "slight left"))
    @Test fun maneuverContinue() = assertTrue(ManeuverLogic.isPassThrough("continue", "straight"))
    @Test fun maneuverUnknown() = assertEquals(ManeuverKind.OTHER, ManeuverLogic.classify("teleport", ""))
    @Test fun maneuverUturn() = assertEquals(ManeuverKind.TURN, ManeuverLogic.classify("", "uturn"))
    @Test fun laneThresholdFloor() = assertEquals(ManeuverLogic.LANE_GUIDANCE_MIN_M, ManeuverLogic.laneGuidanceThresholdM(0.0), 0.001)
    @Test fun laneThresholdCap() = assertEquals(ManeuverLogic.LANE_GUIDANCE_MAX_M, ManeuverLogic.laneGuidanceThresholdM(100.0), 0.001)
    @Test fun laneGuidanceInside() = assertTrue(ManeuverLogic.shouldShowLaneGuidance(500.0, 0.0))
    @Test fun laneGuidanceZeroDistance() = assertFalse(ManeuverLogic.shouldShowLaneGuidance(0.0, 30.0))
    @Test fun sharingActiveDestination() = assertTrue(GpsSharingPolicy.navigationSharingNeeded(true, false, false, false))
    @Test fun sharingQueued() = assertTrue(GpsSharingPolicy.navigationSharingNeeded(false, true, false, false))
    @Test fun sharingPhoneOnlyActiveNotNeeded() =
        assertFalse(GpsSharingPolicy.navigationSharingNeeded(true, false, false, false, isPhoneOnlyNav = true))
    @Test fun sharingNone() = assertFalse(GpsSharingPolicy.navigationSharingNeeded(false, false, false, false))
    @Test fun speedSourceComma() = assertEquals("comma", SpeedLimitSource.label("sg", 65))
    @Test fun speedSourceLegacyBogala() = assertEquals("param", SpeedLimitSource.label("bogala", 65))
    @Test fun speedSourceMergedRoute() = assertEquals("route", SpeedLimitSource.label("mapbox+osm", 65))
    @Test fun speedSourceUnknown() = assertNull(SpeedLimitSource.label("guess", 65))
    @Test fun speedSourceNoLimit() = assertNull(SpeedLimitSource.label("sg", 0))
    @Test fun routeChoiceCycles() {
        val routes = listOf(RouteOption(1, emptyList(), 10, 2.0, "a"), RouteOption(2, emptyList(), 12, 3.0, "b"))
        assertEquals(2, RouteChoice.next(routes, 1)!!.id)
        assertEquals(1, RouteChoice.next(routes, 2)!!.id)
    }
    @Test fun routeChoiceSingleNull() =
        assertNull(RouteChoice.next(listOf(RouteOption(1, emptyList(), 10, 2.0, "a")), 1))
    @Test fun routeChoiceLabel() =
        assertEquals("24 min · 3.2 mi", RouteChoice.labelText(RouteOption(1, emptyList(), 24, 3.2, "a")))
    @Test fun mapLoadReadyWins() = assertEquals(MapLoadState.Kind.READY, MapLoadState.kind(true, true, true, false))
    @Test fun mapLoadWaitingGps() = assertEquals(MapLoadState.Kind.WAITING_FOR_GPS, MapLoadState.kind(false, true, false, false))
    @Test fun mapLoadFailed() = assertEquals(MapLoadState.Kind.UNAVAILABLE, MapLoadState.kind(false, false, true, true))
    @Test fun mapLoadRetryOnlyFailed() {
        assertTrue(MapLoadState.offersRetry(MapLoadState.Kind.UNAVAILABLE))
        assertFalse(MapLoadState.offersRetry(MapLoadState.Kind.LOADING))
    }
    @Test fun providerPanelNoKey() = assertEquals(ProviderGuide.Panel.INSTRUCTIONS, ProviderGuide.panelFor(false))
    @Test fun providerPanelKey() = assertEquals(ProviderGuide.Panel.USAGE, ProviderGuide.panelFor(true))
    @Test fun etaCloseAdvance() = assertEquals(EtaClosePolicy.Action.ADVANCE_TO_NEXT_STOP, EtaClosePolicy.decide(1))
    @Test fun etaCloseEnd() = assertEquals(EtaClosePolicy.Action.END_ROUTE, EtaClosePolicy.decide(0))
    @Test fun hostCueOneLine() = assertEquals("Main St", HostCardContent.cue(" Main\nSt "))
    @Test fun hostCueFallback() = assertEquals("Route", HostCardContent.cue("  "))

    @Test fun speedSourceParam() = assertEquals("param", SpeedLimitSource.label("param", 65))
    @Test fun speedSourceNull() = assertNull(SpeedLimitSource.label(null, 65))
    @Test fun routeChoiceUnknownCurrent() {
        val routes = listOf(RouteOption(1, emptyList(), 10, 2.0, "a"),
            RouteOption(2, emptyList(), 12, 3.0, "b"))
        assertEquals(1, RouteChoice.next(routes, -1)!!.id)
    }
    @Test fun mapLoadStatusText() {
        assertEquals("Loading map…", MapLoadState.statusText(MapLoadState.Kind.LOADING))
        assertNull(MapLoadState.statusText(MapLoadState.Kind.READY))
    }
}
