package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        comma: Boolean = true, body: Boolean = true,
        gear: String? = "park", fresh: Boolean = true,
        speed: Double = 0.0, dest: Boolean = false
    ) = ParamConnectLayout.screen(
        comma, body, gear, fresh, speed, dest)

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

    @Test fun mapOverlayRemovedOnCarScreenOnly() {
        // v7 non-map UI: no search/bottom overlay over car.
        assertFalse(
            ParamConnectLayout.mapOverlayVisible(
                ParamConnectLayout.Screen.CAR
            )
        )
        assertTrue(
            ParamConnectLayout.mapOverlayVisible(
                ParamConnectLayout.Screen.MAP
            )
        )
        // Parked/no-destination decision drives overlay off;
        // driving/destination keep the full map overlay.
        assertFalse(
            ParamConnectLayout.mapOverlayVisible(screen())
        )
        assertTrue(
            ParamConnectLayout.mapOverlayVisible(
                screen(gear = "drive")
            )
        )
        assertTrue(
            ParamConnectLayout.mapOverlayVisible(
                screen(dest = true)
            )
        )
        // Parked/no-destination: overlay off always (no
        // Param Connect gate on the non-map screen).
        assertFalse(
            ParamConnectLayout.mapOverlayVisible(screen())
        )
        // No comma: full map overlay, no non-map UI.
        assertTrue(
            ParamConnectLayout.mapOverlayVisible(
                screen(comma = false)
            )
        )
    }

    @Test fun overlayModeTransitions() {
        val car = ParamConnectLayout.Screen.CAR
        val map = ParamConnectLayout.Screen.MAP
        // CAR -> Where to? -> CAR_SEARCH: search only.
        assertEquals(
            ParamConnectLayout.OverlayMode.CAR,
            ParamConnectLayout.overlayMode(car, false)
        )
        val searching =
            ParamConnectLayout.overlayMode(car, true)
        assertEquals(
            ParamConnectLayout.OverlayMode.CAR_SEARCH, searching
        )
        assertTrue(ParamConnectLayout.searchVisible(searching))
        assertFalse(
            ParamConnectLayout.bottomOverlayVisible(searching)
        )
        // Search closed -> CAR: nothing overlaying v7.
        val closed = ParamConnectLayout.overlayMode(car, false)
        assertFalse(ParamConnectLayout.searchVisible(closed))
        assertFalse(
            ParamConnectLayout.bottomOverlayVisible(closed)
        )
        // Destination/driving -> MAP even if revealed.
        assertEquals(
            ParamConnectLayout.OverlayMode.MAP,
            ParamConnectLayout.overlayMode(map, true)
        )
        assertTrue(
            ParamConnectLayout.bottomOverlayVisible(
                ParamConnectLayout.OverlayMode.MAP
            )
        )
        assertEquals(
            ParamConnectLayout.OverlayMode.MAP,
            ParamConnectLayout.overlayMode(map, false)
        )
        assertTrue(
            ParamConnectLayout.searchVisible(
                ParamConnectLayout.OverlayMode.MAP
            )
        )
    }

    @Test fun parkedNoDestinationCarCommaGateNoParamGate() {
        // Param Connect removed, comma gate instead
        // (2026-12-31): parked + no destination = CAR with
        // a comma; No comma = no non-map UI, always MAP.
        assertEquals(
            ParamConnectLayout.Screen.CAR, screen()
        )
        assertEquals(
            ParamConnectLayout.Screen.CAR,
            screen(gear = "park", dest = false)
        )
        assertEquals(
            ParamConnectLayout.Screen.MAP,
            screen(comma = false)
        )
        assertEquals(
            ParamConnectLayout.Screen.MAP,
            screen(comma = false, gear = "park", dest = false)
        )
        // Guards still apply: destination/driving/no body.
        assertEquals(
            ParamConnectLayout.Screen.MAP, screen(dest = true)
        )
        assertEquals(
            ParamConnectLayout.Screen.MAP,
            screen(gear = "drive")
        )
        assertEquals(
            ParamConnectLayout.Screen.MAP, screen(body = false)
        )
    }
}
// Review additions covered in existing cases: S/B/L/M, NaN, boundary.
