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
        ) = PhoneLockoutCoordinator.Sample(aa, packet, phone,
            aaConnectionType = if (aa)
                AaQualityPolicy.AA_TYPE_PROJECTION
            else AaQualityPolicy.AA_TYPE_NOT_CONNECTED)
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
        assertTrue(on.journalLine!!.contains("reason=aa+session+speed>5"))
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
        // Real 2s gate: brief spike emits no journal line.
        val held = PhoneLockoutCoordinator()
        assertNull(held.update(
            sample(SpeedReading(6.0 * mph, now), null), now).journalLine)
        assertNull(held.update(
            sample(SpeedReading(0.0, now + 500), null), now + 500)
            .journalLine)
    }

    @Test fun bluetoothAaConnectAtSpeedZeroNeverLocks() {
        val mph = Units.MPH_TO_MS
        val now = 200_000L
        fun sample(packet: SpeedReading?, phone: SpeedReading?) =
            PhoneLockoutCoordinator.Sample(true, packet, phone,
                aaConnectionType = AaQualityPolicy.AA_TYPE_PROJECTION)
        // AA just connected, no speed source yet: usable.
        val coord = PhoneLockoutCoordinator(PhoneLockoutGate(0))
        assertFalse(coord.update(sample(null, null), now).locked)
        // Fresh packet 0 beats phone spike: usable.
        assertFalse(coord.update(
            sample(SpeedReading(0.0, now - 100),
                SpeedReading(8.0 * mph, now - 200)), now).locked)
        // Default 2 s hold: spike <2 s never locks, sustained
        // fresh >5 locks at exactly 2 s, journal names state.
        val held = PhoneLockoutCoordinator()
        assertFalse(held.update(
            PhoneLockoutCoordinator.Sample(true,
                SpeedReading(8.0 * mph, now), null, "driving",
                AaQualityPolicy.AA_TYPE_PROJECTION),
            now).locked)
        assertFalse(held.update(
            PhoneLockoutCoordinator.Sample(true,
                SpeedReading(8.0 * mph, now + 1_999), null, "driving",
                AaQualityPolicy.AA_TYPE_PROJECTION),
            now + 1_999).locked)
        val on = held.update(
            PhoneLockoutCoordinator.Sample(true,
                SpeedReading(8.0 * mph, now + 2_000), null, "driving",
                AaQualityPolicy.AA_TYPE_PROJECTION),
            now + 2_000)
        assertTrue(on.locked)
        assertTrue(on.journalLine!!.contains("commaState=driving"))
        assertTrue(on.journalLine!!.contains("source=packet"))
        assertTrue(on.journalLine!!.contains("reason=aa+session+speed>5"))
        // Comma state "driving" alone never locks: speed 0
        // with AA on, and any speed with AA off, stay usable.
        val driving = PhoneLockoutCoordinator(PhoneLockoutGate(0))
        assertFalse(driving.update(
            PhoneLockoutCoordinator.Sample(true,
                SpeedReading(0.0, now), null, "driving",
                AaQualityPolicy.AA_TYPE_PROJECTION), now).locked)
        assertFalse(driving.update(
            PhoneLockoutCoordinator.Sample(false,
                SpeedReading(30.0 * mph, now), null, "driving",
                AaQualityPolicy.AA_TYPE_NOT_CONNECTED),
            now).locked)
        // Single spike then silence: same reading re-evaluated
        // by the 1 Hz ticker at +2 s must NOT lock.
        val spike = PhoneLockoutCoordinator()
        assertFalse(spike.update(
            sample(SpeedReading(8.0 * mph, now), null), now).locked)
        assertFalse(spike.update(
            sample(SpeedReading(8.0 * mph, now), null),
            now + 2_000).locked)
        // Reset (AA reconnect) clears a held lock immediately.
        val coord2 = PhoneLockoutCoordinator(PhoneLockoutGate(0))
        assertTrue(coord2.update(
            sample(SpeedReading(30.0 * mph, now), null), now).locked)
        coord2.reset()
        val resetOff = coord2.update(sample(null, null), now + 100)
        assertFalse(resetOff.locked)
        assertTrue(resetOff.journalLine!!.contains("lockout: off"))
    }

    @Test fun noAaUnlocksDespiteLeakedSessionBluetoothStateSpeed() {
        val mph = Units.MPH_TO_MS
        val now = 200_000L
        // v104 live fail: no Android Auto, speed 0, lockout.
        // Leaked session count + Bluetooth + comma "driving"
        // + even 70 mph must unlock when CarConnection says
        // not-connected or unknown (process restart).
        for (type in listOf(
            AaQualityPolicy.AA_TYPE_NOT_CONNECTED,
            AaQualityPolicy.AA_TYPE_UNKNOWN, 99)) {
            val c = PhoneLockoutCoordinator(PhoneLockoutGate(0))
            val r = c.update(
                PhoneLockoutCoordinator.Sample(
                    carSessionActive = true,
                    packet = SpeedReading(70.0 * mph, now),
                    phone = SpeedReading(70.0 * mph, now),
                    commaState = "driving",
                    aaConnectionType = type,
                    sessionCount = 3,
                    bluetoothConnected = true), now)
            assertFalse("type=$type", r.locked)
        }
        // Locked on projection, then AA disconnect unlocks
        // immediately even though session count stays leaked.
        val c = PhoneLockoutCoordinator(PhoneLockoutGate(0))
        fun sample(type: Int, at: Long) =
            PhoneLockoutCoordinator.Sample(
                carSessionActive = true,
                packet = SpeedReading(30.0 * mph, at),
                phone = null, commaState = "driving",
                aaConnectionType = type, sessionCount = 3,
                bluetoothConnected = true)
        assertTrue(c.update(
            sample(AaQualityPolicy.AA_TYPE_PROJECTION, now), now).locked)
        val off = c.update(
            sample(AaQualityPolicy.AA_TYPE_NOT_CONNECTED, now + 1),
            now + 1)
        assertFalse(off.locked)
        assertTrue(off.journalLine!!.contains("aa=false"))
        assertTrue(off.journalLine!!.contains("aaType=0"))
        assertTrue(off.journalLine!!.contains("sessionCount=3"))
        assertTrue(off.journalLine!!.contains("bluetooth=true"))
        assertTrue(off.journalLine!!.contains("reason=aa-off"))
        // Native head unit is a real AA connection too.
        assertTrue(AaQualityPolicy.aaConnected(
            AaQualityPolicy.AA_TYPE_NATIVE))
        assertFalse(AaQualityPolicy.aaConnected(
            AaQualityPolicy.AA_TYPE_UNKNOWN))
        // Default Sample type is unknown/unlocked even with
        // carSessionActive=true (review r1 dangerous default).
        assertFalse(PhoneLockoutCoordinator(PhoneLockoutGate(0))
            .update(PhoneLockoutCoordinator.Sample(
                true, SpeedReading(70.0 * mph, now), null), now)
            .locked)
        // Native locks; projection -> unknown unlocks.
        val n = PhoneLockoutCoordinator(PhoneLockoutGate(0))
        assertTrue(n.update(sample(
            AaQualityPolicy.AA_TYPE_NATIVE, now), now).locked)
        assertFalse(n.update(sample(
            AaQualityPolicy.AA_TYPE_UNKNOWN, now + 1), now + 1)
            .locked)
    }

    @Test fun staleProjectionWithoutSessionNeverLocksDebugShown() {
        val mph = Units.MPH_TO_MS
        val now = 300_000L
        // v106 live fail: AA not connected, speed 0, lockout.
        // CarConnection stale/background projection (aaType=2)
        // with NO live ParamAuto session must fail open even
        // AT SPEED (30 mph packet, no phone zero to save it).
        val c = PhoneLockoutCoordinator(PhoneLockoutGate(0))
        fun sample(active: Boolean, count: Int, at: Long,
                   packetMph: Double = 30.0) =
            PhoneLockoutCoordinator.Sample(
                carSessionActive = active,
                packet = SpeedReading(packetMph * mph, at),
                phone = null, commaState = "driving",
                aaConnectionType =
                    AaQualityPolicy.AA_TYPE_PROJECTION,
                sessionCount = count, bluetoothConnected = true,
                aaTypeAgeMs = 3_600_000L,
                appVersion = "0.1.0(106)")
        val r = c.update(sample(false, 0, now), now)
        assertFalse(r.locked)
        assertEquals("aa-no-session", r.reason)
        assertEquals(30.0 * mph, r.speedMs, 0.001)
        // Inconsistent session signals also fail open.
        for ((active, count) in listOf(
            true to 0, false to 1, true to -1))
            assertFalse("$active/$count",
                c.update(sample(active, count, now), now).locked)
        // Session live + projection + fresh >5: locks; screen
        // display + journal carry same prominent reason/debug.
        val on = c.update(sample(true, 1, now + 1), now + 1)
        assertTrue(on.locked)
        assertEquals("aa+session+speed>5", on.reason)
        for (part in listOf(
            "version=0.1.0(106)", "aaType=2",
            "aaTypeAgeMs=3600000", "sessionCount=1",
            "sessionActive=true", "speedMph=30.000",
            "source=packet", "packetAgeMs=0", "phoneAgeMs=none",
            "locked=true", "reason=aa+session+speed>5"))
            assertTrue(part, on.debugLine.contains(part))
        assertTrue(on.journalLine!!.contains(on.debugLine))
        assertTrue(on.displayLine.startsWith(
            "REASON aa+session+speed>5\nAA type=2 session=1/true " +
                "speed=30.000 mph"))
        // Session ends, CarConnection still projection, speed
        // 0: immediate unlock, debug names session-off + 0.
        val off = c.update(
            sample(false, 0, now + 2, packetMph = 0.0), now + 2)
        assertFalse(off.locked)
        assertTrue(off.journalLine!!.contains("reason=session-off"))
        assertTrue(off.debugLine.contains("speedMph=0.000"))
        assertTrue(off.displayLine.contains("REASON session-off"))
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

    @Test fun aaParkedExactSequenceFailOpenWithReason() {
        // v107/108 live fail (2026-12-19): AA connected,
        // parked, Driving mode shown with NO reason line.
        // Exact sequence: AA connect parked 0 -> drive >5
        // sustained -> park (fresh comma "parked", erroneous
        // >5 phone speed) -> unlock, reason always present.
        val mph = Units.MPH_TO_MS
        val c = PhoneLockoutCoordinator() // real 2 s hold
        fun sample(at: Long, packetMph: Double?,
                   phoneMph: Double?, state: String?,
                   stateAge: Long = 500L) =
            PhoneLockoutCoordinator.Sample(
                carSessionActive = true,
                packet = packetMph?.let {
                    SpeedReading(it * mph, at) },
                phone = phoneMph?.let {
                    SpeedReading(it * mph, at) },
                commaState = state,
                aaConnectionType =
                    AaQualityPolicy.AA_TYPE_PROJECTION,
                sessionCount = 1, bluetoothConnected = true,
                aaTypeAgeMs = 60_000L,
                appVersion = "0.1.0(108)",
                commaStateAgeMs = stateAge)
        var t = 1_000_000L
        // 1) AA connects parked, speed 0: usable, reason +
        //    display non-empty from the very first update.
        val parked0 = c.update(sample(t, 0.0, 0.0, "parked"), t)
        assertFalse(parked0.locked)
        assertEquals("speed<=5", parked0.reason)
        assertTrue(parked0.displayLine
            .startsWith("REASON speed<=5"))
        // 2) Drive: >5 sustained past hold locks with reason.
        t += 1_000
        assertFalse(c.update(
            sample(t, 30.0, 30.0, "driving"), t).locked)
        t += 2_500
        val driving = c.update(
            sample(t, 30.0, 30.0, "driving"), t)
        assertTrue(driving.locked)
        assertEquals("aa+session+speed>5", driving.reason)
        assertTrue(driving.displayLine
            .startsWith("REASON aa+session+speed>5"))
        assertTrue(driving.journalLine!!
            .contains("reason=aa+session+speed>5"))
        // 3) Park: fresh "parked" vetoes even erroneous
        //    >5 phone GPS + stale packet speed. Immediate.
        t += 1_000
        // Phone fix newer than packet 0: freshest (12 mph
        // glitch) is picked, parked veto suppresses it.
        val parked = c.update(
            sample(t, 0.0, 12.0, "parked").copy(
                packet = SpeedReading(0.0, t - 500)), t)
        assertFalse(parked.locked)
        assertEquals("comma-parked", parked.reason)
        assertTrue(parked.displayLine
            .startsWith("REASON comma-parked"))
        assertTrue(parked.journalLine!!
            .contains("reason=comma-parked"))
        assertTrue(parked.debugLine.contains("parkedVeto=true"))
        // 4) Stale parked must NOT veto driving lockout.
        t += 1_000
        val stale = c.update(sample(t, 30.0, 30.0, "parked",
            stateAge = PhoneLockoutCoordinator
                .PARKED_VETO_MS + 1), t)
        assertFalse(stale.debugLine.contains("parkedVeto=true"))
        t += 2_500
        assertTrue(c.update(sample(t, 30.0, 30.0, "parked",
            stateAge = PhoneLockoutCoordinator
                .PARKED_VETO_MS + 1), t).locked)
        // 5) AA parked, no comma, speed 0: usable + reason.
        val c2 = PhoneLockoutCoordinator(PhoneLockoutGate(0))
        val noComma = c2.update(
            sample(t, 0.0, 0.0, null, stateAge = -1L), t)
        assertFalse(noComma.locked)
        assertEquals("speed<=5", noComma.reason)
        assertTrue(noComma.displayLine.isNotBlank())

        // 6) Parked-veto boundaries + case/whitespace.
        for ((age, veto) in listOf(
            0L to true,
            PhoneLockoutCoordinator.PARKED_VETO_MS - 1 to true,
            PhoneLockoutCoordinator.PARKED_VETO_MS to false,
            -1L to false)) {
            val cc = PhoneLockoutCoordinator(
                PhoneLockoutGate(0))
            val r = cc.update(sample(t, 0.0, 12.0,
                " Parked ", stateAge = age).copy(
                packet = SpeedReading(0.0, t - 500)), t)
            assertEquals("age=$age", veto, !r.locked)
            if (veto) assertEquals("comma-parked", r.reason)
        }
        // Route end: readings cleared, parked, no fresh
        // speed -> unlock with reason, never stranded.
        val routeEnd = c.update(
            sample(t + 1_000, null, null, "parked"), t + 1_000)
        assertFalse(routeEnd.locked)
        assertEquals("no-fresh-speed", routeEnd.reason)
        assertTrue(routeEnd.displayLine
            .startsWith("REASON no-fresh-speed"))
        // Contradictory parked at highway speed, comma
        // packet corroborating moving: veto must NOT unlock.
        val hw = PhoneLockoutCoordinator(PhoneLockoutGate(0))
            .update(sample(t, 30.0, 30.0, "parked"), t)
        assertTrue(hw.locked)
        assertEquals("aa+session+speed>5", hw.reason)
        // Packet corroboration below ceiling: fresh comma
        // 10 mph overrides parked heartbeat.
        assertTrue(PhoneLockoutCoordinator(
            PhoneLockoutGate(0)).update(
            sample(t, 10.0, 10.0, "parked"), t).locked)
        // Ceiling boundary, phone-only glitch.
        assertFalse(PhoneLockoutCoordinator(
            PhoneLockoutGate(0)).update(
            sample(t, null, 19.9, "parked"), t).locked)
        assertTrue(PhoneLockoutCoordinator(
            PhoneLockoutGate(0)).update(
            sample(t, null, 20.1, "parked"), t).locked)
    }
}
