package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarFlickerGuardTest {
    @Test fun firstValueAppliesImmediately() {
        val s = StableValue<Boolean>(1500)
        assertEquals(true, s.update(true, 0))
    }

    @Test fun rapidAlternationNeverFlipsShownValue() {
        val s = StableValue<Boolean>(1500)
        var t = 0L
        assertEquals(false, s.update(false, t))
        repeat(20) {
            t += 250
            assertEquals(false, s.update(it % 2 == 0, t))
        }
        assertTrue(s.suppressedFlips > 0)
    }

    @Test fun persistentChangeAppliesAfterHold() {
        val s = StableValue<String?>(2000)
        assertEquals("Comma has no Internet", s.update("Comma has no Internet", 0))
        assertEquals("Comma has no Internet", s.update(null, 1000))
        assertTrue(s.hasPendingChange())
        assertEquals(null, s.update(null, 3000))
        assertFalse(s.hasPendingChange())
    }

    @Test fun revertBeforeHoldCountsSuppressedFlip() {
        val s = StableValue<Boolean>(1500)
        s.update(false, 0); s.update(true, 500)
        assertEquals(false, s.update(false, 900))
        assertEquals(1, s.suppressedFlips)
    }
    @Test fun southboundLabelsStayUpright() {
        val r = MapLabelRotation()
        assertEquals(0f, r.mapRotationDeg(180f))
        assertEquals(180f, r.chevronRotationDeg(180f, 0f))
        assertEquals(-90f, MapLabelRotation().mapRotationDeg(90f))
        assertEquals(0f, MapLabelRotation().chevronRotationDeg(90f, -90f))
        assertEquals(0f, MapLabelRotation().mapRotationDeg(Float.NaN))
        // hysteresis: jitter at 100 does not snap back
        val h = MapLabelRotation(); h.mapRotationDeg(110f)
        assertEquals(0f, h.mapRotationDeg(100f))
        assertEquals(-80f, h.mapRotationDeg(80f))
    }

    @Test fun commaOutOfSyncHasNoNotice() {
        assertEquals(null, CarScreenNotice.navNotice(
            queued = null, outOfSync = true, networks = null,
            hasActiveRoute = false,
            scenario = ConnectivityMatrix.Scenario.COMMA_OUT_OF_SYNC))
    }
}
