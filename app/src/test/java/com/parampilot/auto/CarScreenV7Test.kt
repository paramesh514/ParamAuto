package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarScreenV7Test {
    private fun state(
        capturedAtMs: Long? = 1_000_000L,
        canAlive: Boolean? = false,
        ignition: Boolean? = false,
        gear: String? = "park",
        lockState: String = "locked",
        doorsClosed: Boolean? = true,
        odometerMiles: Int? = 43280,
        acDriver: String? = "74°F",
        acPassenger: String? = "74°F",
        solar: String? = "High (uncal.)",
        steering: Double? = 34.2
    ) = WatcherBodyState.State(
        capturedAtMs = capturedAtMs,
        canAlive = canAlive,
        ignition = ignition,
        gear = gear,
        steeringDeg = steering,
        parkingBrake = false,
        doorFl = doorsClosed?.let { !it },
        doorFr = doorsClosed?.let { !it },
        doorRl = doorsClosed?.let { !it },
        doorRr = doorsClosed?.let { !it },
        doorHatch = doorsClosed?.let { !it },
        lockState = lockState,
        odometerMiles = odometerMiles,
        seatbeltFlUnlatched = false,
        blindspotLeft = null,
        blindspotRight = null,
        acDriverLabel = acDriver,
        acPassengerLabel = acPassenger,
        solarLabel = solar
    )

    @Test fun parkedLockedHeadlineAndSubline() {
        val s = state()
        assertEquals("Parked · Locked", CarScreenV7.headline(s))
        // 77m later, CAN dead: honest last-known age + odo.
        val now = 1_000_000L + 77 * 60_000L
        assertEquals(
            "Updated 77m ago · last known · 43,280 mi",
            CarScreenV7.subline(s, now))
    }

    @Test fun freshSublineNoLastKnown() {
        val s = state(canAlive = true)
        assertEquals(
            "Updated 12s ago · 43,280 mi",
            CarScreenV7.subline(s, 1_012_000L))
    }

    @Test fun actionsAvailableOnly() {
        val actions = CarScreenV7.actions(state())
        assertEquals(
            listOf(CarIconId.CLIMATE, CarIconId.LOCK, CarIconId.DOORS, CarIconId.REFRESH),
            actions.map { it.id })
        assertEquals("Off · 74°F", actions[0].sub)
        assertEquals("Locked", actions[1].sub)
        assertEquals("Closed", actions[2].sub)
        assertEquals("Sync", actions[3].sub)
    }

    @Test fun noDataHiddenNeverUnknown() {
        val s = state(
            capturedAtMs = null, ignition = null, gear = null,
            lockState = "unknown", doorsClosed = null,
            odometerMiles = null, acDriver = null,
            acPassenger = null, solar = null, steering = null)
        assertNull(CarScreenV7.headline(s))
        assertNull(CarScreenV7.subline(s, 2_000_000L))
        assertEquals(
            listOf(CarIconId.REFRESH),
            CarScreenV7.actions(s).map { it.id })
        assertTrue(CarScreenV7.rows(s).isEmpty())
        val all = (CarScreenV7.actions(s) + CarScreenV7.rows(s))
            .joinToString()
        assertFalse(all.contains("unknown", ignoreCase = true))
        assertFalse(all.contains("Unavailable"))
        assertFalse(all.contains("?"))
    }

    @Test fun doorOpenAndUnlocked() {
        val s = state(lockState = "unlocked", doorsClosed = false)
        assertEquals(
            "Parked · Unlocked · Door open",
            CarScreenV7.headline(s))
        assertEquals(
            "5 open",
            CarScreenV7.actions(s).first { it.id == CarIconId.DOORS }.sub)
    }

    @Test fun rowsTelemetryOnlyOdoNotDuplicated() {
        val rows = CarScreenV7.rows(state())
        assertEquals(listOf(CarIconId.TELEMETRY), rows.map { it.id })
        assertEquals(
            "Solar High (uncal.) · Steering 34°", rows[0].sub)
        // Clock skew: age omitted, never "Updated clock skew".
        val skewed = state(capturedAtMs = 10_000_000L)
        assertEquals(
            "last known · 43,280 mi",
            CarScreenV7.subline(skewed, 1_000_000L))
    }

    @Test fun fuelDtePsiAvailableOnly() {
        val with = state().copy(
            fuelPercent = 73.2, dteMiles = 439.0,
            psiFl = 32.0, psiFr = 32.0, psiRl = 31.0, psiRr = 32.0)
        val rows = CarScreenV7.rows(with)
        assertEquals(
            listOf(CarIconId.FUEL, CarIconId.RANGE,
                CarIconId.TIRES, CarIconId.TELEMETRY),
            rows.map { it.id })
        assertEquals("73%", rows[0].sub)
        assertEquals("439 mi", rows[1].sub)
        assertEquals("FL 32 · FR 32 · RL 31 · RR 32 psi", rows[2].sub)
        // No data: rows hidden, never unknown/?.
        val none = CarScreenV7.rows(state(solar = null, steering = null))
        assertTrue(none.isEmpty())
        // Implausible values hidden.
        val bad = state(solar = null, steering = null).copy(
            fuelPercent = 140.0, dteMiles = -1.0, psiFl = 0.0)
        assertTrue(CarScreenV7.rows(bad).isEmpty())
        // Partial psi: only available corners.
        val partial = CarScreenV7.rows(
            state(solar = null, steering = null).copy(psiFl = 33.0))
        assertEquals("FL 33 psi", partial[0].sub)
    }

    @Test fun fuelDtePsiCarLines() {
        // AA car screen: same values as phone rows, short
        // lines the pill cannot ellipsize away.
        val with = state().copy(
            fuelPercent = 73.2, dteMiles = 439.0,
            psiFl = 32.0, psiFr = 32.0, psiRl = 31.0, psiRr = 32.0)
        assertEquals(
            listOf(
                "Fuel 73% · Range 439 mi",
                "PSI FL 32 · FR 32 · RL 31 · RR 32"),
            CarScreenV7.fuelDtePsiLines(with))
        // No data / implausible: no lines, never unknown/?.
        assertTrue(CarScreenV7.fuelDtePsiLines(state()).isEmpty())
        val bad = state().copy(
            fuelPercent = Double.NaN, dteMiles = 5000.0, psiFl = 0.0)
        assertTrue(CarScreenV7.fuelDtePsiLines(bad).isEmpty())
        // Partial: only what exists, one line.
        assertEquals(
            listOf("Fuel 50%"),
            CarScreenV7.fuelDtePsiLines(state().copy(fuelPercent = 50.0)))
        assertEquals(
            listOf("PSI FL 33"),
            CarScreenV7.fuelDtePsiLines(state().copy(psiFl = 33.0)))
    }

    @Test fun parseFuelDtePsi() {
        // Telemetry-only payload (no CAN frames) parses.
        val s = WatcherBodyState.parse(
            """{"fuel_percent":50,"fuel_dte_miles":300,""" +
            """"tpms_psi_fl":32}""")!!
        assertEquals(50.0, s.fuelPercent!!, 0.001)
        assertEquals(300.0, s.dteMiles!!, 0.001)
        assertEquals(32.0, s.psiFl!!, 0.001)
        // JSON nulls never create an all-unknown state.
        assertNull(WatcherBodyState.parse(
            """{"fuel_est_percent":null,"fuel_percent":null,""" +
            """"tpms_psi":null,"gear":null}"""))
        assertNull(WatcherBodyState.parse("""{"tpms_psi":{}}"""))
        // Priority + calibrated/superseded precedence.
        val prio = WatcherBodyState.parse(
            """{"gear":"park","fuel_est_percent":73,""" +
            """"fuel_percent_corrected":70,"fuel_percent":60,""" +
            """"fuel_dte_remaining_miles":439,""" +
            """"fuel_dte_manual_remaining":400}""")!!
        assertEquals(73.0, prio.fuelPercent!!, 0.001)
        assertEquals(439.0, prio.dteMiles!!, 0.001)
        val cal = WatcherBodyState.parse(
            """{"gear":"park","fuel_calibrated":true,""" +
            """"fuel_percent_corrected":70,"fuel_percent":60,""" +
            """"fuel_dte_manual_superseded":true,""" +
            """"fuel_dte_manual_remaining":400,""" +
            """"fuel_dte_miles":380}""")!!
        assertEquals(60.0, cal.fuelPercent!!, 0.001)
        assertEquals(380.0, cal.dteMiles!!, 0.001)
        // Nested out-of-range must not shadow valid flat psi.
        val psi = WatcherBodyState.parse(
            """{"tpms_psi":{"fl":0,"fr":31},"tpms_psi_fl":32}""")!!
        assertEquals(32.0, psi.psiFl!!, 0.001)
        assertEquals(31.0, psi.psiFr!!, 0.001)
        // phone-status reading envelope unwraps.
        val env = WatcherBodyState.parse(
            """{"reading":{"gear":"park","fuel_percent":55},""" +
            """"age_seconds":10}""")!!
        assertEquals(55.0, env.fuelPercent!!, 0.001)
        assertNull(WatcherBodyState.parse("""{"reading":null}"""))
    }

    @Test fun edgeCases() {
        // Partial lock, uppercase gear, negative odo hidden,
        // NaN steering hidden, placeholder solar hidden.
        val s = state(
            gear = "PARK", lockState = "partial",
            odometerMiles = -5, solar = "?", steering = Double.NaN)
        assertEquals("Parked · Partly locked", CarScreenV7.headline(s))
        assertTrue(CarScreenV7.rows(s).isEmpty())
        assertEquals(
            "Partly locked",
            CarScreenV7.actions(s).first { it.id == CarIconId.LOCK }.sub)
        // Single open door named; hatch named.
        val fl = state().copy(
            doorFl = true, doorFr = false, doorRl = false,
            doorRr = false, doorHatch = false)
        assertEquals(
            "FL open",
            CarScreenV7.actions(fl).first { it.id == CarIconId.DOORS }.sub)
        val hatch = state().copy(
            doorFl = false, doorFr = false, doorRl = false,
            doorRr = false, doorHatch = true)
        assertEquals(
            "Hatch open",
            CarScreenV7.actions(hatch)
                .first { it.id == CarIconId.DOORS }.sub)
        // No captured time but odo present: odo only.
        assertEquals(
            "43,280 mi",
            CarScreenV7.subline(state(capturedAtMs = null), 9_999_999L))
        // Passenger-only climate, ignition unknown.
        assertEquals(
            "72°F",
            CarScreenV7.actions(state(
                ignition = null, acDriver = null,
                acPassenger = "72°F"))[0].sub)
    }

    @Test fun acCodesAndGearLetters() {
        assertEquals("Parked · Locked",
            CarScreenV7.headline(state(gear = "P")))
        // OFF code + ignition off collapses, never "Off · OFF".
        assertEquals("Off", CarScreenV7.actions(state(
            acDriver = "OFF", acPassenger = "OFF"))[0].sub)
        assertEquals("Off", CarScreenV7.actions(state(
            ignition = true, acDriver = "OFF",
            acPassenger = null))[0].sub)
        // LO/HI codes never gain a degree sign.
        assertEquals("Off · LO/72°", CarScreenV7.actions(state(
            acDriver = "LO", acPassenger = "72°F"))[0].sub)
        assertEquals("HI", CarScreenV7.actions(state(
            ignition = true, acDriver = "HI",
            acPassenger = "HI"))[0].sub)
        // Door open with no individual flags: generic Open.
        val unknownDoors = state().copy(
            doorFl = true, doorFr = null, doorRl = null,
            doorRr = null, doorHatch = null)
        assertEquals("FL open", CarScreenV7.actions(unknownDoors)
            .first { it.id == CarIconId.DOORS }.sub)
    }

    @Test fun climateNoTelemetryHidden() {
        // Ignition on, no AC data: no invented "On".
        val on = CarScreenV7.actions(state(
            ignition = true, acDriver = null, acPassenger = null))
        assertTrue(on.none { it.id == CarIconId.CLIMATE })
        // Passenger-only OFF reads Off.
        assertEquals("Off", CarScreenV7.actions(state(
            ignition = true, acDriver = null,
            acPassenger = "OFF"))[0].sub)
        // Internal code strings never shown.
        assertTrue(CarScreenV7.actions(state(
            ignition = true, acDriver = "code 58",
            acPassenger = null)).none { it.id == CarIconId.CLIMATE })
    }

    @Test fun climateTempsDedupedAndSplit() {
        assertEquals(
            "74°F",
            CarScreenV7.actions(state(ignition = true))[0].sub)
        assertEquals(
            "Off · 74°/72°",
            CarScreenV7.actions(state(acPassenger = "72°F"))[0].sub)
    }
}
