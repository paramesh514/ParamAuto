package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionTest {
    @Test fun parkedUsesM3Tokens() {
        assertEquals(300L, Motion.durationMs(Motion.MEDIUM_MS, Motion.Mode.PARKED, false))
        assertEquals(400L, Motion.durationMs(Motion.SCREEN_MS, Motion.Mode.PARKED, false))
    }
    @Test fun drivingCapsAtMicroNoDecoration() {
        assertEquals(Motion.MICRO_MS,
            Motion.durationMs(Motion.SCREEN_MS, Motion.Mode.DRIVING, false))
        assertEquals(0L, Motion.staggerDelayMs(3, Motion.Mode.DRIVING, false))
    }
    @Test fun reducedMotionIsInstant() {
        assertEquals(0L, Motion.durationMs(Motion.MEDIUM_MS, Motion.Mode.PARKED, true))
        assertEquals(0L, Motion.staggerDelayMs(3, Motion.Mode.PARKED, true))
    }
    @Test fun staggerBounded() {
        assertEquals(40L, Motion.staggerDelayMs(1, Motion.Mode.PARKED, false))
        assertEquals((Motion.MAX_STAGGER_CHILDREN - 1) * Motion.STAGGER_MS,
            Motion.staggerDelayMs(99, Motion.Mode.PARKED, false))
        assertEquals(0L, Motion.staggerDelayMs(-1, Motion.Mode.PARKED, false))
        assertEquals(0L, Motion.durationMs(Motion.MEDIUM_MS, Motion.Mode.DRIVING, true))
    }
    @Test fun boundaries() {
        assertEquals(0L, Motion.durationMs(-10L, Motion.Mode.PARKED, false))
        assertEquals(100L, Motion.durationMs(100L, Motion.Mode.DRIVING, false))
        assertEquals(0L, Motion.staggerDelayMs(0, Motion.Mode.PARKED, false))
        assertEquals(280L, Motion.staggerDelayMs(
            Motion.MAX_STAGGER_CHILDREN - 1, Motion.Mode.PARKED, false))
    }
    @Test fun tapFeedbackUnderCarLimit() {
        // Android for Cars: tap response <= 250ms.
        assertTrue(Motion.MICRO_MS <= 250L)
    }
}
