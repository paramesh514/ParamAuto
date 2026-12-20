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
            CommaInternetState.resolve(true, "online", null)
        )
        assertEquals(
            CommaInternetState.State.OFFLINE,
            CommaInternetState.resolve(true, "offline", null)
        )
        assertEquals(
            CommaInternetState.State.OFFLINE,
            CommaInternetState.resolve(false, "online", null)
        )
        assertEquals(
            CommaInternetState.State.UNKNOWN,
            CommaInternetState.resolve(true, null, null)
        )
    }

    @Test fun commaInternetFromGalaxyLinkWhenSnapshotUnknown() {
        // 2026-12-19 live case: comma on internet, snapshot
        // network=unknown (StarPilot never says online), Net
        // grey. Galaxy link wifi/cellular must paint it green.
        assertEquals(
            CommaInternetState.State.ONLINE,
            CommaInternetState.resolve(true, "unknown", "wifi")
        )
        assertEquals(
            CommaInternetState.State.ONLINE,
            CommaInternetState.resolve(true, "unknown", "cellular")
        )
        assertEquals(
            CommaInternetState.State.ONLINE,
            CommaInternetState.resolve(true, null, "WiFi")
        )
        assertEquals(
            CommaInternetState.State.OFFLINE,
            CommaInternetState.resolve(true, "unknown", "none")
        )
        assertEquals(
            CommaInternetState.State.UNKNOWN,
            CommaInternetState.resolve(true, "unknown", "other")
        )
        assertEquals(
            CommaInternetState.State.UNKNOWN,
            CommaInternetState.resolve(true, "unknown", null)
        )
        // Explicit negative vetoes a stale positive either way.
        assertEquals(
            CommaInternetState.State.OFFLINE,
            CommaInternetState.resolve(true, "offline", "wifi")
        )
        assertEquals(
            CommaInternetState.State.OFFLINE,
            CommaInternetState.resolve(true, "online", "none")
        )
        // Disconnected comma is offline whatever the stale link says.
        assertEquals(
            CommaInternetState.State.OFFLINE,
            CommaInternetState.resolve(false, "unknown", "wifi")
        )
        // Matrix agrees with the pill on the live case.
        assertEquals(
            ConnectivityMatrix.Scenario.NORMAL,
            ConnectivityMatrix.scenario(
                commaConnected = true, commaLink = "wifi",
                phoneInternet = true, commaNetwork = "unknown")
        )
        assertEquals(
            CommaInternetState.State.ONLINE,
            CommaInternetState.resolve(true, " unknown ", " wifi ")
        )
        assertEquals(
            ConnectivityMatrix.Scenario.NO_INTERNET,
            ConnectivityMatrix.scenario(
                commaConnected = true, commaLink = "none",
                phoneInternet = false, commaNetwork = "online")
        )
        assertEquals(
            ConnectivityMatrix.Scenario.COMMA_OUT_OF_SYNC,
            ConnectivityMatrix.scenario(
                commaConnected = true, commaLink = "wifi",
                phoneInternet = true, commaNetwork = "offline")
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
