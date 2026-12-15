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
    @Test fun trueHeadingUpAtEveryBearing() {
        // 2026-12-15 photo: eastbound puck sideways on a north-up
        // map after the old southbound hold (enter >105, exit
        // <85) stuck inside its hysteresis band at ~90°.
        assertEquals(-90f, CarHeadingRotation.mapRotationDeg(90f))
        assertEquals(90f, CarHeadingRotation.mapRotationDeg(270f))
        assertEquals(180f, CarHeadingRotation.mapRotationDeg(180f))
        assertEquals(0f, CarHeadingRotation.mapRotationDeg(0f))
        assertEquals(0f, CarHeadingRotation.mapRotationDeg(360f))
        assertEquals(-45f, CarHeadingRotation.mapRotationDeg(405f))
        assertEquals(45f, CarHeadingRotation.mapRotationDeg(-45f))
        assertEquals(0f, CarHeadingRotation.mapRotationDeg(Float.NaN))
        assertEquals(0f, CarHeadingRotation.mapRotationDeg(
            Float.POSITIVE_INFINITY))
        // Exact regression sequence: southbound then eastbound
        // must rotate -90, never hold north-up.
        CarHeadingRotation.mapRotationDeg(180f)
        CarHeadingRotation.mapRotationDeg(135f)
        assertEquals(-90f, CarHeadingRotation.mapRotationDeg(90f))
        assertEquals(-100f, CarHeadingRotation.mapRotationDeg(100f))
    }

    @Test fun chevronUpUnlessUserNorthUp() {
        assertEquals(0f, CarHeadingRotation.chevronRotationDeg(90f, false))
        assertEquals(0f, CarHeadingRotation.chevronRotationDeg(180f, false))
        assertEquals(90f, CarHeadingRotation.chevronRotationDeg(90f, true))
        assertEquals(0f, CarHeadingRotation.chevronRotationDeg(
            Float.NaN, true))
        assertEquals(315f, CarHeadingRotation.chevronRotationDeg(-45f, true))
        assertEquals(45f, CarHeadingRotation.chevronRotationDeg(405f, true))
    }

    @Test fun headingEdgeCasesAndJournalBuckets() {
        assertEquals(180f, CarHeadingRotation.mapRotationDeg(-180f))
        assertEquals(180f, CarHeadingRotation.mapRotationDeg(540f))
        assertEquals(0f, CarHeadingRotation.mapRotationDeg(
            Float.NEGATIVE_INFINITY))
        // +0.0, never -0.0
        assertEquals(0, java.lang.Float.floatToRawIntBits(
            CarHeadingRotation.mapRotationDeg(360f)))
        // Wrap-safe buckets: 359 and 1 share a bucket.
        assertEquals(CarHeadingRotation.journalBucket(359.0),
            CarHeadingRotation.journalBucket(1.0))
        assertEquals(-1, CarHeadingRotation.journalBucket(Double.NaN))
    }

    @Test fun southboundMarkerAheadRetainedInScreenSpace() {
        // Anchor (0.75w, 0.75h) on 800x480; a marker ahead of a
        // southbound car projects below the surface in north-up
        // space (y=600) but lands on screen after 180° rotation.
        val (sx, sy) = CarHeadingRotation.screenPoint(
            600f, 600f, 600f, 360f, 180f, 1f)
        assertEquals(600f, sx); assertEquals(120f, sy)
        // Eastbound: ahead projects right of the surface.
        val (ex, ey) = CarHeadingRotation.screenPoint(
            900f, 360f, 600f, 360f, -90f, 1f)
        assertEquals(600f, ex); assertEquals(60f, ey)
    }

    @Test fun orientationGateBypassAfterToggle() {
        // Pending toggle bypasses; frame from other/unknown mode
        // bypasses (failed toggle fetch recovers); same mode gated.
        assertTrue(CarHeadingRotation.orientationGateBypass(true, true, true))
        assertTrue(CarHeadingRotation.orientationGateBypass(false, false, true))
        assertTrue(CarHeadingRotation.orientationGateBypass(false, null, false))
        assertFalse(CarHeadingRotation.orientationGateBypass(false, true, true))
        assertFalse(CarHeadingRotation.orientationGateBypass(false, false, false))
    }

    @Test fun commaOutOfSyncHasNoNotice() {
        assertEquals(null, CarScreenNotice.navNotice(
            queued = null, outOfSync = true, networks = null,
            hasActiveRoute = false,
            scenario = ConnectivityMatrix.Scenario.COMMA_OUT_OF_SYNC))
    }
}
