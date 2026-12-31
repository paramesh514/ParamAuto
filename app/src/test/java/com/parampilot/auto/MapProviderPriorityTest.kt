package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Test

class MapProviderPriorityTest {
    private val g = PhoneSourceOrder.Source.GOOGLE
    private val m = PhoneSourceOrder.Source.MAPBOX
    private val o = PhoneSourceOrder.Source.OSM

    @Test fun sanitizeAlwaysAllThree() {
        assertEquals(listOf(g, m, o), PhoneSourceOrder.sanitizeOrderNames(null))
        assertEquals(listOf(o, g, m),
            PhoneSourceOrder.sanitizeOrderNames(listOf(" osm ", "OSM", "bogus", "google")))
        assertEquals(listOf(m, o, g),
            PhoneSourceOrder.sanitizeOrder(listOf(m, o)))
    }

    @Test fun moveRearrangesAndClamps() {
        assertEquals(listOf(m, g, o), PhoneSourceOrder.move(listOf(g, m, o), 0, 1))
        assertEquals(listOf(o, g, m), PhoneSourceOrder.move(listOf(g, m, o), 2, 0))
        assertEquals(listOf(g, m, o), PhoneSourceOrder.move(listOf(g, m, o), 0, 9))
        assertEquals(listOf(g, m, o), PhoneSourceOrder.move(listOf(g, m, o), -1, 1))
    }

    @Test fun planFollowsUserPriority() {
        assertEquals(listOf(o, m, g), PhoneSourceOrder.plan(
            googleUsable = true, mapboxUsable = true,
            phoneDataAllowed = true, order = listOf(o, m, g)))
        // Disabled + unusable skipped, order kept among rest.
        assertEquals(listOf(o), PhoneSourceOrder.plan(
            googleUsable = true, mapboxUsable = false,
            phoneDataAllowed = true, enabled = setOf(o, m),
            order = listOf(m, o, g)))
        assertEquals(emptyList<PhoneSourceOrder.Source>(),
            PhoneSourceOrder.routingPlan(commaGuiding = true,
                googleUsable = true, mapboxUsable = true,
                phoneDataAllowed = true, order = listOf(o, m, g)))
    }

    @Test fun planEdgeCases() {
        assertEquals(listOf(o, m, g), PhoneSourceOrder.plan(
            true, true, true, enabled = emptySet(), order = listOf(o, m, g)))
        assertEquals(emptyList<PhoneSourceOrder.Source>(),
            PhoneSourceOrder.plan(true, true, false, order = listOf(o, m, g)))
        assertEquals(listOf(g, m, o), PhoneSourceOrder.move(listOf(g, m, o), 1, 1))
        assertEquals(listOf(g, m, o), PhoneSourceOrder.sanitizeOrder(emptyList()))
    }

    @Test fun defaultOrderUnchanged() {
        assertEquals(listOf(g, m, o), PhoneSourceOrder.plan(
            googleUsable = true, mapboxUsable = true, phoneDataAllowed = true))
    }
}
