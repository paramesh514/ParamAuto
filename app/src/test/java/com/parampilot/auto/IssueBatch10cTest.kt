package com.parampilot.auto

import org.maplibre.android.geometry.LatLng

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IssueBatch10cTest {
    @Test fun laneSynthesisRemovedRealOnly() {
        // 2026-12-14: always-2-lanes was fabricated synthesis.
        assertTrue(LaneGuidance.lanesToShow(NavManeuver(modifier="left", laneCount=2, activeLaneIndex=0)).isEmpty())
        val real = NavManeuver(lanes=listOf(LaneInfo(listOf("straight"),false),LaneInfo(listOf("straight"),false),LaneInfo(listOf("right"),true)), laneSource="mapbox")
        assertEquals(3, LaneGuidance.lanesToShow(real).size)
        assertTrue(LaneGuidance.journalLine(real).contains("count=3"))
        assertTrue(LaneGuidance.journalLine(real).contains("selected=[2]"))
        assertTrue(LaneGuidance.journalLine(real).contains("source=mapbox"))
        assertTrue(LaneGuidance.journalLine(NavManeuver()).contains("hidden"))
    }
    @Test fun mapboxLanesParsed() {
        val step = org.json.JSONObject("""{"intersections":[{"lanes":[{"indications":["straight"],"active":false},{"valid_indications":["slight right"],"active":true}]}]}""")
        val lanes = PhoneRoutes.mapboxLanes(step)
        assertEquals(2, lanes.size); assertTrue(lanes[1].active)
        assertEquals("slightright", lanes[1].directions[0])
        val inter = org.json.JSONObject("""{"intersections":[{"lanes":[{"valid_indications":["left"],"active":true}]}]}""")
        assertEquals(1, PhoneRoutes.mapboxLanes(inter).size)
        assertTrue(PhoneRoutes.mapboxLanes(org.json.JSONObject("{}")).isEmpty())
    }

    @Test fun nearestAlternateRoute() {
        val active = RouteOption(1, listOf(LatLng(33.0, -112.0), LatLng(33.01, -112.0)), 10, 1.0, "a")
        val alt = RouteOption(2, listOf(LatLng(33.0, -111.99), LatLng(33.01, -111.99)), 12, 1.0, "b")
        assertEquals(2, RouteTapPolicy.nearestAlternate(listOf(active, alt), 1, 33.005, -111.9901)?.id)
        assertNull(RouteTapPolicy.nearestAlternate(listOf(active, alt), 1, 34.0, -110.0))
    }
}
