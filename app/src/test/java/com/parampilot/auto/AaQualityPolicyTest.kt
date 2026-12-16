package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AaQualityPolicyTest {
    @Test fun vi1PhoneMessagesSayOnlyWhenSafe() {
        assertTrue(AaQualityPolicy.locationPermissionMessage()
            .endsWith("Only look at your phone when it is safe to do so."))
        assertTrue(AaQualityPolicy.nextStopPhoneMessage("Airport")
            .contains("Airport"))
        assertTrue(AaQualityPolicy.nextStopPhoneMessage("Airport")
            .endsWith("Pick it once parked."))
    }

    @Test fun vi1DrivingModePhoneLockout() {
        // AA live + moving: locked. AA parked: free.
        assertTrue(AaQualityPolicy.phoneLockout(true, null, 10.0))
        assertFalse(AaQualityPolicy.phoneLockout(true, null, 0.0))
        assertFalse(AaQualityPolicy.phoneLockout(true, "parked", 0.0))
        // Comma driving/engaged locks even at a stop.
        assertTrue(AaQualityPolicy.phoneLockout(false, "driving", 0.0))
        assertTrue(AaQualityPolicy.phoneLockout(false, "engaged", 0.0))
        assertTrue(AaQualityPolicy.phoneLockout(false, "started", 10.0))
        assertFalse(AaQualityPolicy.phoneLockout(false, "started", 0.0))
        // Phone alone moving (passenger/no AA) is not driving mode.
        assertFalse(AaQualityPolicy.phoneLockout(false, null, 20.0))
        assertFalse(AaQualityPolicy.phoneLockout(true, null, Double.NaN))
        // AA guiding without comma speed still locks (reviewer).
        assertTrue(AaQualityPolicy.phoneLockout(
            true, null, 0.0, hasActiveDestination = true))
        assertFalse(AaQualityPolicy.phoneLockout(
            true, "parked", 0.0, hasActiveDestination = true))
    }

    @Test fun nf2TemplateOwnsRoutingAndEta() {
        assertTrue(AaQualityPolicy.hostRoutingInfoVisible(true, true))
        assertFalse(AaQualityPolicy.hostRoutingInfoVisible(true, false))
        assertFalse(AaQualityPolicy.hostRoutingInfoVisible(false, true))
        assertTrue(AaQualityPolicy.hostEtaVisible(true, true))
        assertFalse(AaQualityPolicy.hostEtaVisible(true, false))
        // Surface fallback only when host estimate absent.
        assertTrue(CarCompactMode.surfaceEtaFallbackVisible(false))
        assertFalse(CarCompactMode.surfaceEtaFallbackVisible(true))
    }

    @Test fun hostStepDistanceNeverLoadingWhenTotalExists() {
        // v95 photo: loading-only RoutingInfo = no direction card.
        assertEquals(500.0, AaQualityPolicy.hostStepDistanceM(
            500.0, null, 1400.0, null)!!, 0.001)
        assertEquals(1400.0, AaQualityPolicy.hostStepDistanceM(
            null, null, 1400.0, null)!!, 0.001)
        assertEquals(0.9 * Units.METERS_PER_MILE,
            AaQualityPolicy.hostStepDistanceM(
                0.0, null, null, 0.9)!!, 0.001)
        assertNull(AaQualityPolicy.hostStepDistanceM(
            null, null, null, null))
        assertNull(AaQualityPolicy.hostStepDistanceM(
            Double.NaN, -1.0, 0.0, Double.POSITIVE_INFINITY))
        assertTrue(AaQualityPolicy.hostStepIsTotalFallback(null, null))
        assertFalse(AaQualityPolicy.hostStepIsTotalFallback(500.0, null))
    }

    @Test fun nf3NotificationOnlyWhileWeGuide() {
        assertTrue(AaQualityPolicy.tbtNotificationVisible(true, false, true))
        assertFalse(AaQualityPolicy.tbtNotificationVisible(true, true, true)) // NF-5
        assertFalse(AaQualityPolicy.tbtNotificationVisible(false, false, true))
        assertTrue(AaQualityPolicy.tbtNotificationVisible(true, false, false))
    }

    @Test fun notificationTextAndDistanceBuckets() {
        assertEquals("0.5 mi · Main St",
            AaQualityPolicy.notificationTitle("0.5 mi", "Main St"))
        assertEquals("Navigation", AaQualityPolicy.notificationTitle(null, ""))
        assertEquals("To Airport · 12 min",
            AaQualityPolicy.notificationText("Airport", "12 min"))
        assertEquals(120L, AaQualityPolicy.distanceBucketMeters(123.0))
        assertEquals(450L, AaQualityPolicy.distanceBucketMeters(499.0))
        assertEquals(1200L, AaQualityPolicy.distanceBucketMeters(1299.0))
        assertNull(AaQualityPolicy.distanceBucketMeters(null))
        assertNull(AaQualityPolicy.distanceBucketMeters(Double.NaN))
    }
}
