package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * My RAV4 top-down body parse (Paramesh screenshot 2026-12-26):
 * live watcher frames decode to the screenshot values; TPMS /
 * non-driver belts stay unknown by construction (no fields).
 */
class WatcherBodyStateTest {

    // Live comma:8080/api snapshot 2026-12-26 (parked, locked).
    private val live = """
        {"captured_at":"2026-12-26T12:33:38.996455+00:00",
         "can_alive":false,"ignition":false,"gear":"park",
         "door_open":false,"seatbelt_unlatched":false,
         "parking_brake":false,"steering_deg":-0.5,
         "blindspot_left":null,"blindspot_right":null,
         "speed_mps":0.0,
         "odo_frame":"210000200000a64b",
         "lock_frame":"1300c000aa000000",
         "body_frame":"100000008000088a",
         "solar_frame":"0000030002000038",
         "ac_frame":"2727385b36001f00",
         "ac2_frame":"007b003800180000"}
    """.trimIndent()

    @Test fun liveFramesDecodeToScreenshot() {
        val s = WatcherBodyState.parse(live)!!
        assertEquals(true, s.allClosed)
        assertEquals("locked", s.lockState)
        assertEquals(42571, s.odometerMiles)
        assertEquals("park", s.gear)
        assertEquals(false, s.ignition)
        assertEquals(false, s.seatbeltFlUnlatched)
        assertEquals("70°F", s.acDriverLabel)
        assertEquals("70°F", s.acPassengerLabel)
        assertEquals("Mid (uncal.)", s.solarLabel)
        assertNull(s.blindspotLeft)
        assertTrue(s.isStale(System.currentTimeMillis()))
    }

    @Test fun openDoorAndUnlockedDecode() {
        // body byte5 hatch 0x02 set; lock byte2 0x1f unlocked.
        val s = WatcherBodyState.parse(
            live.replace("100000008000088a", "100000008002088a")
                .replace("1300c000aa000000", "13001f00aa000000")
        )!!
        assertEquals(true, s.doorHatch)
        assertEquals(false, s.allClosed)
        assertEquals("unlocked", s.lockState)
    }

    @Test fun missingFramesAreHonestUnknown() {
        val s = WatcherBodyState.parse(
            """{"gear":"drive","can_alive":true}"""
        )!!
        assertNull(s.allClosed)
        assertEquals("unknown", s.lockState)
        assertNull(s.odometerMiles)
        assertNull(s.acDriverLabel)
        assertNull(s.solarLabel)
        assertTrue(s.isStale(System.currentTimeMillis()))
    }

    @Test fun malformedIsNull() {
        assertNull(WatcherBodyState.parse("not json"))
        assertNull(WatcherBodyState.parse("""{"speed_limit_mph":45}"""))
    }

    @Test fun acLabelsLoHiOff() {
        fun ac(frame: String) = WatcherBodyState.parse(
            """{"gear":"park","ac_frame":"$frame"}"""
        )!!.acDriverLabel
        assertEquals("LO", ac("0000385b36001f00"))
        assertEquals("HI", ac("3737385b36001f00"))
        assertEquals("OFF", ac("3939385b36001f00"))
    }
}
