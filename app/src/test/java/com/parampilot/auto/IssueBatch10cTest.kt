package com.parampilot.auto

import org.maplibre.android.geometry.LatLng

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IssueBatch10cTest {
    @Test fun laneSynthesisFromModifier() {
        val left = LaneSynthesis.synthesize("turn-left")
        assertEquals(2, left.size); assertTrue(left[0].active)
        val right = LaneSynthesis.synthesize("slight right")
        assertTrue(right.last().active)
        assertTrue(LaneSynthesis.synthesize(null).isEmpty())
        assertTrue(LaneSynthesis.synthesize("arrive").isEmpty())
    }

    @Test fun nearestAlternateRoute() {
        val active = RouteOption(1, listOf(LatLng(33.0, -112.0), LatLng(33.01, -112.0)), 10, 1.0, "a")
        val alt = RouteOption(2, listOf(LatLng(33.0, -111.99), LatLng(33.01, -111.99)), 12, 1.0, "b")
        assertEquals(2, RouteTapPolicy.nearestAlternate(listOf(active, alt), 1, 33.005, -111.9901)?.id)
        assertNull(RouteTapPolicy.nearestAlternate(listOf(active, alt), 1, 34.0, -110.0))
    }
}
