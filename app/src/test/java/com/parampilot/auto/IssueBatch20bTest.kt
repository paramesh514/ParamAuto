package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IssueBatch20bTest {
    // I-20/I-29 EndRouteFlow decision matrix
    @Test fun endRouteDecisions() {
        assertEquals(EndRouteFlow.Action.LOCAL,
            EndRouteFlow.decide(true, true, true))
        assertEquals(EndRouteFlow.Action.LOCAL,
            EndRouteFlow.decide(false, false, true))
        // H2: connected but unconfirmed still sends the clear.
        assertEquals(EndRouteFlow.Action.BACKGROUND,
            EndRouteFlow.decide(true, false, false))
        assertEquals(EndRouteFlow.Action.BACKGROUND,
            EndRouteFlow.decide(true, false, true))
        assertEquals(EndRouteFlow.Action.BACKGROUND,
            EndRouteFlow.decide(true, false, false, isStuck = true))
        // Background BLE does not override standalone presence.
        assertEquals(EndRouteFlow.Action.LOCAL,
            EndRouteFlow.decide(false, false, false))
    }
    // I-24 car geometry anchor
    @Test fun carGeometryAnchor() {
        val a = CarVisibleArea(0f, 0f, 1000f, 500f, true)
        assertEquals(500f, a.vehicleX, 0.01f)
        assertEquals(300f, a.vehicleY, 0.01f)
        assertEquals(12f, a.cardTop, 0.01f)
    }
    // H1: Samsung Galaxy gear must not match the comma bridge
    @Test fun commaDeviceMatcher() {
        assertTrue(CommaDeviceMatcher.isBridge("Galaxy"))
        assertTrue(CommaDeviceMatcher.isBridge("Galaxy Bridge"))
        assertTrue(CommaDeviceMatcher.isBridge("comma"))
        assertTrue(CommaDeviceMatcher.isBridge("StarPilot"))
        assertTrue(CommaDeviceMatcher.isBridge("anything", listOf(GalaxyBle.SERVICE_UUID)))
        assertFalse(CommaDeviceMatcher.isBridge("Galaxy Buds2 Pro"))
        assertFalse(CommaDeviceMatcher.isBridge("Galaxy Watch6"))
        assertFalse(CommaDeviceMatcher.isBridge("Galaxy Tab S9"))
        assertFalse(CommaDeviceMatcher.isBridge("Galaxy S24 Ultra"))
        assertFalse(CommaDeviceMatcher.isBridge(null))
        assertFalse(CommaDeviceMatcher.isBridge(""))
    }
}
