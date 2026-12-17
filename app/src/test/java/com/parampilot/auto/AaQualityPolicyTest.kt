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

    @Test fun phoneLockoutOnlyAaAndOver5Mph() {
        val mph = Units.MPH_TO_MS
        // Boundary: exactly 5 mph usable, just over locks.
        assertFalse(AaQualityPolicy.phoneLockout(true, 5.0 * mph))
        assertFalse(AaQualityPolicy.phoneLockout(true, 4.9 * mph))
        assertTrue(AaQualityPolicy.phoneLockout(true, 5.1 * mph))
        assertTrue(AaQualityPolicy.phoneLockout(true, 10.0 * mph))
        // AA disconnected: usable at any speed.
        assertFalse(AaQualityPolicy.phoneLockout(false, 5.1 * mph))
        assertFalse(AaQualityPolicy.phoneLockout(false, 70.0 * mph))
        // AA connected stopped/slow: usable (no destination or
        // comma-state lock anymore).
        assertFalse(AaQualityPolicy.phoneLockout(true, 0.0))
        assertFalse(AaQualityPolicy.phoneLockout(true, Double.NaN))
        assertFalse(AaQualityPolicy.phoneLockout(
            true, Double.POSITIVE_INFINITY))
        assertFalse(AaQualityPolicy.phoneLockout(true, -10.0 * mph))
        assertFalse(AaQualityPolicy.phoneLockout(
            true, Double.NEGATIVE_INFINITY))
    }

    @Test fun phoneLockoutGateHysteresisNoFlicker() {
        val mph = Units.MPH_TO_MS
        val gate = PhoneLockoutGate(lockHoldMs = 1_000)
        // Brief >5 spike never locks.
        assertFalse(gate.update(true, 6.0 * mph, 0))
        assertFalse(gate.update(true, 6.0 * mph, 500))
        assertFalse(gate.update(true, 5.0 * mph, 600))
        // Sustained >5 locks after the hold.
        assertFalse(gate.update(true, 6.0 * mph, 1_000))
        assertFalse(gate.update(true, 6.0 * mph, 1_999))
        assertTrue(gate.update(true, 6.0 * mph, 2_000))
        assertTrue(gate.update(true, 70.0 * mph, 2_100))
        // Unlock is immediate at exactly 5 mph...
        assertFalse(gate.update(true, 5.0 * mph, 2_200))
        // ...and re-locking needs a fresh sustained >5, so
        // oscillating around 5 cannot flicker the overlay.
        assertFalse(gate.update(true, 5.1 * mph, 2_300))
        assertFalse(gate.update(true, 4.9 * mph, 2_400))
        assertFalse(gate.update(true, 5.1 * mph, 2_500))
        assertFalse(gate.update(true, 5.1 * mph, 3_499))
        assertTrue(gate.update(true, 5.1 * mph, 3_500))
        // AA disconnect unlocks immediately at any speed.
        assertFalse(gate.update(false, 70.0 * mph, 3_600))
        // Zero hold locks at once; backward clock restarts hold.
        val instant = PhoneLockoutGate(lockHoldMs = 0)
        assertTrue(instant.update(true, 6.0 * mph, 0))
        val back = PhoneLockoutGate(lockHoldMs = 1_000)
        assertFalse(back.update(true, 6.0 * mph, 5_000))
        assertFalse(back.update(true, 6.0 * mph, 4_000))
        assertFalse(back.update(true, 6.0 * mph, 4_999))
        assertTrue(back.update(true, 6.0 * mph, 5_000))
    }

    @Test fun phoneLockoutCoordinatorFreshestSourceWins() {
        val mph = Units.MPH_TO_MS
        fun sample(
            packet: SpeedReading?, phone: SpeedReading?,
            aa: Boolean = true
        ) = PhoneLockoutCoordinator.Sample(aa, packet, phone)
        val now = 100_000L
        // Live packet 0 mph beats older phone 70 mph: unlock.
        assertEquals(0.0, PhoneLockoutCoordinator.selectSpeedMs(
            sample(SpeedReading(0.0, now - 100),
                SpeedReading(70.0 * mph, now - 5_000)), now), 0.001)
        // Fresher phone speed wins when packet is older.
        assertEquals(70.0 * mph, PhoneLockoutCoordinator.selectSpeedMs(
            sample(SpeedReading(0.0, now - 5_000),
                SpeedReading(70.0 * mph, now - 100)), now), 0.001)
        // Tie: packet wins.
        assertEquals(0.0, PhoneLockoutCoordinator.selectSpeedMs(
            sample(SpeedReading(0.0, now - 100),
                SpeedReading(70.0 * mph, now - 100)), now), 0.001)
        // Freshness boundary: 2_999 ms counts, 3_000 does not
        // (stale >5 unlocks within 3 s at speed 0, 2026-12-17);
        // future timestamps never count.
        assertEquals(6.0 * mph, PhoneLockoutCoordinator.selectSpeedMs(
            sample(SpeedReading(6.0 * mph, now - 2_999), null), now), 0.001)
        assertEquals(0.0, PhoneLockoutCoordinator.selectSpeedMs(
            sample(SpeedReading(6.0 * mph, now - 3_000), null), now), 0.001)
        // Stale packet >5 + fresh phone 0: immediate unlock source.
        assertEquals(0.0, PhoneLockoutCoordinator.selectSpeedMs(
            sample(SpeedReading(6.0 * mph, now - 5_000),
                SpeedReading(0.0, now - 100)), now), 0.001)
        assertEquals(0.0, PhoneLockoutCoordinator.selectSpeedMs(
            sample(SpeedReading(6.0 * mph, now + 1), null), now), 0.001)
        // Invalid fresh reading falls back to older valid one.
        assertEquals(6.0 * mph, PhoneLockoutCoordinator.selectSpeedMs(
            sample(SpeedReading(Double.NaN, now - 100),
                SpeedReading(6.0 * mph, now - 200)), now), 0.001)
        // Transition journal fires once, with AA + speed.
        val coord = PhoneLockoutCoordinator(PhoneLockoutGate(0))
        val on = coord.update(
            sample(SpeedReading(6.0 * mph, now), null), now)
        assertTrue(on.locked)
        assertTrue(on.journalLine!!.contains("lockout: on"))
        assertTrue(on.journalLine!!.contains("aa=true"))
        assertTrue(on.journalLine!!.contains("speedMph=6.000"))
        assertNull(coord.update(
            sample(SpeedReading(6.0 * mph, now), null), now + 1).journalLine)
        val off = coord.update(
            sample(SpeedReading(6.0 * mph, now), null, aa = false), now + 2)
        assertFalse(off.locked)
        assertTrue(off.journalLine!!.contains("lockout: off"))
        assertTrue(off.journalLine!!.contains("aa=false"))
        assertTrue(off.journalLine!!.contains("reason=aa-off"))
        assertTrue(on.journalLine!!.contains("source=packet"))
        assertTrue(on.journalLine!!.contains("reason=aa+speed>5"))
        assertTrue(on.journalLine!!.contains("packetAgeMs=0"))
        assertTrue(on.journalLine!!.contains("phoneAgeMs=none"))
        // Fresh zero unlocks immediately, journaled with reason.
        val coord2 = PhoneLockoutCoordinator(PhoneLockoutGate(0))
        assertTrue(coord2.update(
            sample(SpeedReading(6.0 * mph, now), null), now).locked)
        val zero = coord2.update(
            sample(null, SpeedReading(0.0, now + 100)), now + 100)
        assertFalse(zero.locked)
        assertTrue(zero.journalLine!!.contains("reason=speed<=5"))
        assertTrue(zero.journalLine!!.contains("source=phone"))
        // No fresh speed at all unlocks, journaled as such.
        val coord3 = PhoneLockoutCoordinator(PhoneLockoutGate(0))
        assertTrue(coord3.update(
            sample(SpeedReading(6.0 * mph, now), null), now).locked)
        val stale = coord3.update(
            sample(SpeedReading(6.0 * mph, now), null), now + 3_000)
        assertFalse(stale.locked)
        assertTrue(stale.journalLine!!.contains("reason=no-fresh-speed"))
        assertTrue(stale.journalLine!!.contains("source=none"))
        // Real 1s gate: brief spike emits no journal line.
        val held = PhoneLockoutCoordinator()
        assertNull(held.update(
            sample(SpeedReading(6.0 * mph, now), null), now).journalLine)
        assertNull(held.update(
            sample(SpeedReading(0.0, now + 500), null), now + 500)
            .journalLine)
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
