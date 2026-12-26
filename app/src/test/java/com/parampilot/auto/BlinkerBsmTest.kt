package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Blinker/BSM shared state (Paramesh, 2026-12-26): Bogala
 * Connect gate, freshness, honest unknown per side.
 */
class BlinkerBsmTest {

    private val now = 1_800_000_000_000L

    private fun driving(
        indL: Boolean? = false, indR: Boolean? = false,
        bsmL: Boolean? = false, bsmR: Boolean? = false,
        atMs: Long? = now - 1_000L
    ) = WatcherSpeedLimit.DrivingState(
        indicatorLeft = indL, indicatorRight = indR,
        blindspotLeft = bsmL, blindspotRight = bsmR,
        accelerationMps2 = null, decelerationMps2 = null,
        leadPresent = null, leadSpeedMps = null, atMs = atMs
    )

    @Test fun toggleOffHidesEvenWhenFresh() {
        assertNull(
            BlinkerBsm.from(
                driving(indL = true), bogalaConnectOn = false, now
            )
        )
    }

    @Test fun staleOrMissingHides() {
        assertNull(BlinkerBsm.from(null, true, now))
        assertNull(
            BlinkerBsm.from(
                driving(atMs = now - 60_000L), true, now
            )
        )
        assertNull(
            BlinkerBsm.from(driving(atMs = null), true, now)
        )
    }

    @Test fun onOffUnknownPerSide() {
        val s = BlinkerBsm.from(
            driving(
                indL = true, indR = false,
                bsmL = null, bsmR = true
            ), true, now
        )!!
        assertEquals(BlinkerBsm.Side.ON, s.blinkerLeft)
        assertEquals(BlinkerBsm.Side.OFF, s.blinkerRight)
        assertEquals(BlinkerBsm.Side.UNKNOWN, s.bsmLeft)
        assertEquals(BlinkerBsm.Side.ON, s.bsmRight)
    }

    @Test fun hazardBothBlinkersOn() {
        val s = BlinkerBsm.from(
            driving(indL = true, indR = true), true, now
        )!!
        assertEquals(BlinkerBsm.Side.ON, s.blinkerLeft)
        assertEquals(BlinkerBsm.Side.ON, s.blinkerRight)
    }

    @Test fun allOffShowsRowNothingOn() {
        val s = BlinkerBsm.from(driving(), true, now)!!
        assertEquals(BlinkerBsm.Side.OFF, s.bsmLeft)
        assertEquals(BlinkerBsm.Side.OFF, s.blinkerRight)
    }

    @Test fun allUnknownHides() {
        assertNull(
            BlinkerBsm.from(
                driving(
                    indL = null, indR = null,
                    bsmL = null, bsmR = null
                ), true, now
            )
        )
    }

    @Test fun singleKnownFieldStillShows() {
        val s = BlinkerBsm.from(
            driving(
                indL = null, indR = null,
                bsmL = null, bsmR = true
            ), true, now
        )!!
        assertEquals(BlinkerBsm.Side.ON, s.bsmRight)
        assertEquals(BlinkerBsm.Side.UNKNOWN, s.blinkerLeft)
    }

    @Test fun freshnessBoundary() {
        val at = now - WatcherSpeedLimit.DRIVING_FRESH_MS
        assertNull(
            BlinkerBsm.from(driving(atMs = at), true, now)
        )
        assertTrue(
            BlinkerBsm.from(
                driving(atMs = at + 1L), true, now
            ) != null
        )
    }

    @Test fun describeNamesEverySide() {
        val s = BlinkerBsm.from(
            driving(indL = true, bsmR = null), true, now
        )!!
        val text = BlinkerBsm.describe(s)
        assertTrue(text, text.contains("Left blinker on"))
        assertTrue(text, text.contains("right blind spot unknown"))
    }
}
