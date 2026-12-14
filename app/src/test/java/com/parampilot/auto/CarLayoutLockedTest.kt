package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Test

/** Locked car layout policy (Param, 2026-12-13 diagrams). */
class CarLayoutLockedTest {

    @Test fun fullPuckRightHalfThreeQuarter() {
        val area = CarVisibleArea(0f, 0f, 1600f, 810f, true)
        val (x, y) = CarVehicleAnchor.anchor(area, compact = false)
        assertEquals(1200f, x, 0.01f) // centre of right half
        assertEquals(607.5f, y, 0.01f) // 3/4 vertical
    }

    @Test fun compactPuckMiddleBitUp() {
        val panel = CarVisibleArea(0f, 0f, 800f, 810f, true)
        val (x, y) = CarVehicleAnchor.anchor(panel, compact = true)
        assertEquals(400f, x, 0.01f)
        assertEquals(810f * 0.66f, y, 0.01f)
    }

    @Test fun commaInternetStates() {
        assertEquals(
            CommaInternetState.State.ONLINE,
            CommaInternetState.resolve(true, "online")
        )
        assertEquals(
            CommaInternetState.State.OFFLINE,
            CommaInternetState.resolve(true, "offline")
        )
        assertEquals(
            CommaInternetState.State.OFFLINE,
            CommaInternetState.resolve(false, "online")
        )
        assertEquals(
            CommaInternetState.State.UNKNOWN,
            CommaInternetState.resolve(true, null)
        )
    }

    @Test fun rotationCoverSouthBearingLockedAnchor() {
        // 1280x620, anchor (960,465), driving south: cover must
        // exceed the old 1.8 cap or corners go blank (r2 high).
        val cover = RotationCover.coverScale(
            1280f, 620f, 960f, 465f, 180f,
            960f - 640f, 465f - 372f, 960f + 640f, 465f + 248f
        )
        org.junit.Assert.assertTrue(cover > 1.8f)
        org.junit.Assert.assertTrue(cover <= RotationCover.MAX_SCALE)
    }

    @Test fun etaCloseCancelsOnlyNextDestination() {
        assertEquals(
            EtaClosePolicy.Action.END_ROUTE, EtaClosePolicy.decide(0)
        )
        assertEquals(
            EtaClosePolicy.Action.ADVANCE_TO_NEXT_STOP,
            EtaClosePolicy.decide(1)
        )
        assertEquals(
            EtaClosePolicy.Action.ADVANCE_TO_NEXT_STOP,
            EtaClosePolicy.decide(3)
        )
    }
}
