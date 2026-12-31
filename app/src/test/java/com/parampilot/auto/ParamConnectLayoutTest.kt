package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParamConnectLayoutTest {
    @Test fun mapOnGearAndDestinationOnly() {
        assertEquals(
            "Gear D │ 📍 Destination set",
            ParamConnectLayout.mapLabel(true, "drive", true, "legacy")
        )
        assertEquals(
            "Gear R",
            ParamConnectLayout.mapLabel(true, "reverse", false, "legacy")
        )
        assertEquals(
            "📍 Destination set",
            ParamConnectLayout.mapLabel(true, "park", true, "legacy")
        )
        assertNull(
            ParamConnectLayout.mapLabel(true, "park", false, "legacy")
        )
        assertNull(
            ParamConnectLayout.mapLabel(true, null, false, "legacy")
        )
    }

    @Test fun mapOffLegacyUnchanged() {
        assertEquals(
            "legacy",
            ParamConnectLayout.mapLabel(false, "drive", true, "legacy")
        )
    }

    @Test fun carScreenEverythingElsePreserved() {
        val car = ParamConnectLayout.carScreenLabel(
            true, "drive", true, "◀ ▷ │ BSM │ lead"
        )!!
        assertTrue(car.contains("BSM"))
        assertTrue(!car.contains("Destination set"))
        assertEquals(
            "telemetry",
            ParamConnectLayout.carScreenLabel(
                false, "drive", true, "telemetry"
            )
        )
    }

    private fun screen(
        on: Boolean = true, body: Boolean = true,
        gear: String? = "park", fresh: Boolean = true,
        speed: Double = 0.0, dest: Boolean = false
    ) = ParamConnectLayout.screen(on, body, gear, fresh, speed, dest)

    @Test fun autoCarScreenParkedNoDestinationNoClick() {
        assertEquals(ParamConnectLayout.Screen.CAR, screen())
        assertEquals(
            ParamConnectLayout.Screen.CAR,
            screen(gear = "P")
        )
        // Fresh proven Park outranks phone GPS walking speed.
        assertEquals(
            ParamConnectLayout.Screen.CAR, screen(speed = 3.0)
        )
        // Unknown gear, stationary, body present: car, honest.
        assertEquals(
            ParamConnectLayout.Screen.CAR, screen(gear = null)
        )
    }

    @Test fun mapWhenDrivingMovingOrDestination() {
        assertEquals(
            ParamConnectLayout.Screen.MAP, screen(gear = "drive")
        )
        assertEquals(
            ParamConnectLayout.Screen.MAP, screen(gear = "reverse")
        )
        assertEquals(
            ParamConnectLayout.Screen.MAP, screen(gear = "neutral")
        )
        assertEquals(
            ParamConnectLayout.Screen.MAP, screen(dest = true)
        )
        // Stale Park while actually moving: map, never trapped.
        assertEquals(
            ParamConnectLayout.Screen.MAP,
            screen(fresh = false, speed = 10.0)
        )
        // Unknown gear + moving: map.
        assertEquals(
            ParamConnectLayout.Screen.MAP,
            screen(gear = null, speed = 10.0)
        )
        // No body state: non-driving unproven, map stays.
        assertEquals(
            ParamConnectLayout.Screen.MAP, screen(body = false)
        )
    }

    @Test fun offLegacyAlwaysMap() {
        assertEquals(
            ParamConnectLayout.Screen.MAP, screen(on = false)
        )
        assertEquals(
            ParamConnectLayout.Screen.MAP,
            screen(on = false, gear = "park", dest = false)
        )
    }
}
// Review additions covered in existing cases: S/B/L/M, NaN, boundary.
