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

    @Test fun phoneLockoutGoogleMapsBehavior() {
        // AA off usable; AA on + car app closed usable;
        // AA on + car app open locked (parked or moving:
        // speed is not an input anymore).
        assertFalse(AaQualityPolicy.phoneLockout(false, false))
        assertFalse(AaQualityPolicy.phoneLockout(false, true))
        assertFalse(AaQualityPolicy.phoneLockout(true, false))
        assertTrue(AaQualityPolicy.phoneLockout(true, true))
    }

    @Test fun lockoutTransitionsExact() {
        val mph = Units.MPH_TO_MS
        val now = 100_000L
        fun sample(aaType: Int, session: Boolean, count: Int,
                   packetMph: Double?, at: Long = now) =
            PhoneLockoutCoordinator.Sample(
                carSessionActive = session,
                packet = packetMph?.let { SpeedReading(it * mph, at) },
                phone = null, commaState = "parked",
                aaConnectionType = aaType, sessionCount = count,
                bluetoothConnected = true, commaStateAgeMs = 100)
        val c = PhoneLockoutCoordinator()
        // AA off, car app session leaked, moving: usable.
        assertFalse(c.update(sample(
            AaQualityPolicy.AA_TYPE_NOT_CONNECTED, true, 1, 30.0),
            now).locked)
        // AA on, ParamAuto not open on car, moving: usable.
        val closed = c.update(sample(
            AaQualityPolicy.AA_TYPE_PROJECTION, false, 0, 30.0), now)
        assertFalse(closed.locked)
        assertEquals("car-app-closed", closed.reason)
        // AA on + open on car, parked 0 mph: locked.
        val parked = c.update(sample(
            AaQualityPolicy.AA_TYPE_PROJECTION, true, 1, 0.0), now)
        assertTrue(parked.locked)
        assertEquals("aa+car-app-open", parked.reason)
        assertTrue(parked.displayLine
            .startsWith("REASON aa+car-app-open"))
        assertTrue(parked.journalLine!!.contains("speedMph=0.000"))
        // Still locked moving, no duplicate journal.
        val moving = c.update(sample(
            AaQualityPolicy.AA_TYPE_PROJECTION, true, 1, 30.0), now)
        assertTrue(moving.locked)
        assertNull(moving.journalLine)
        // Car app close unlocks.
        val closeUnlock = c.update(sample(
            AaQualityPolicy.AA_TYPE_PROJECTION, false, 0, 30.0), now)
        assertFalse(closeUnlock.locked)
        assertTrue(closeUnlock.journalLine!!
            .contains("reason=car-app-closed"))
        // Reopen locks, AA disconnect unlocks.
        assertTrue(c.update(sample(
            AaQualityPolicy.AA_TYPE_PROJECTION, true, 1, 0.0),
            now).locked)
        val disconnect = c.update(sample(
            AaQualityPolicy.AA_TYPE_NOT_CONNECTED, true, 1, 0.0), now)
        assertFalse(disconnect.locked)
        assertEquals("aa-off", disconnect.reason)
        // Unknown AA fails open; inconsistent session fails open.
        assertFalse(c.update(sample(
            AaQualityPolicy.AA_TYPE_UNKNOWN, true, 1, 0.0), now).locked)
        assertFalse(c.update(sample(
            AaQualityPolicy.AA_TYPE_PROJECTION, true, 0, 0.0), now).locked)
        assertFalse(c.update(sample(
            AaQualityPolicy.AA_TYPE_PROJECTION, false, 1, 0.0), now).locked)
        // Native head unit + open locks too.
        assertTrue(c.update(sample(
            AaQualityPolicy.AA_TYPE_NATIVE, true, 1, null), now).locked)
    }

    @Test fun speedSelectionStillJournaled() {
        val mph = Units.MPH_TO_MS
        val now = 100_000L
        fun sample(packet: SpeedReading?, phone: SpeedReading?) =
            PhoneLockoutCoordinator.Sample(true, packet, phone,
                aaConnectionType =
                    AaQualityPolicy.AA_TYPE_PROJECTION)
        assertEquals(0.0, PhoneLockoutCoordinator.selectSpeedMs(
            sample(SpeedReading(0.0, now - 100),
                SpeedReading(70.0 * mph, now - 5_000)), now), 0.001)
        assertEquals(70.0 * mph,
            PhoneLockoutCoordinator.selectSpeedMs(
                sample(SpeedReading(0.0, now - 5_000),
                    SpeedReading(70.0 * mph, now - 100)), now), 0.001)
        assertEquals(0.0, PhoneLockoutCoordinator.selectSpeedMs(
            sample(SpeedReading(6.0 * mph, now - 3_000), null),
            now), 0.001)
    }

    @Test fun phoneSpeedFixGateGpsOnlyTightAccuracy() {
        fun ok(provider: String? = "gps", acc: Float = 10f,
               sacc: Float = 0.5f, hasAcc: Boolean = true,
               hasSacc: Boolean = true) =
            AaQualityPolicy.isAcceptablePhoneSpeedFix(
                provider, true, 10.0, hasAcc, acc, hasSacc, sacc)
        assertTrue(ok())
        assertFalse(ok(provider = "fused"))
        assertFalse(ok(provider = "network"))
        assertFalse(ok(provider = null))
        assertFalse(ok(acc = 31f))
        assertFalse(ok(acc = Float.NaN))
        assertFalse(ok(hasAcc = false))
        assertFalse(ok(sacc = 1.6f))
        assertFalse(ok(sacc = Float.NaN))
        assertTrue(ok(hasSacc = false, sacc = Float.NaN))
    }

    @Test fun commaSpeedMsOnlyFromRealCommaSpeed() {
        // Legacy params publish no vehicle speed: phone GPS
        // fallback in speedMs must not pose as comma speed.
        val params = TelemetryPacket.fromParams("{}", 20.0)
        assertEquals(20.0, params!!.speedMs, 0.001)
        assertNull(params.commaSpeedMs)
        // SG plots speed is real comma speed.
        val sg = TelemetryPacket.fromSg(
            org.json.JSONObject("{}"),
            org.json.JSONObject(
                "{\"values\":{\"speedMps\":12.5}}"),
            null, 20.0)
        assertEquals(12.5, sg.commaSpeedMs!!, 0.001)
        // SG without plots speed: null, not phone fallback.
        val sgNoSpeed = TelemetryPacket.fromSg(
            org.json.JSONObject("{}"), null, null, 20.0)
        assertEquals(20.0, sgNoSpeed.speedMs, 0.001)
        assertNull(sgNoSpeed.commaSpeedMs)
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
