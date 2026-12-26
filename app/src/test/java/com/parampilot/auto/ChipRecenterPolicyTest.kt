package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Comma chip + auto re-center (Param, 2026-12-14). */
class ChipRecenterPolicyTest {

    @Test fun collapsedTransportOnly() {
        assertEquals("Local", CommaChipPolicy.collapsed("192.168.68.14"))
        assertEquals("Local (Offline)", CommaChipPolicy.collapsed("192.168.68.14 (Offline)"))
        assertEquals("Bluetooth", CommaChipPolicy.collapsed("Bluetooth"))
        assertEquals("Bluetooth (Offline)", CommaChipPolicy.collapsed("Bluetooth (Offline)"))
        assertEquals("Galaxy Cloud", CommaChipPolicy.collapsed("Cloud"))
        assertEquals("Local", CommaChipPolicy.collapsed("Local"))
        assertEquals("Offline", CommaChipPolicy.collapsed(""))
        assertEquals("Galaxy Cloud (Config Error)", CommaChipPolicy.collapsed("Cloud (Config Error)"))
        assertEquals("Scanning…", CommaChipPolicy.collapsed("Scanning…"))
    }

    @Test fun expandedShowsInternetGpsHeartbeat() {
        assertEquals(
            "Bluetooth · No internet · GPS → Comma · LIVE · 2s",
            CommaChipPolicy.expanded(
                "Bluetooth", CommaInternetState.State.OFFLINE, true, "LIVE · 2s"
            )
        )
        assertEquals(
            "Local · Internet",
            CommaChipPolicy.expanded(
                "192.168.68.14", CommaInternetState.State.ONLINE, false, ""
            )
        )
    }

    @Test fun autoRecenterAfterTenSeconds() {
        val t0 = 100_000L
        assertFalse(AutoRecenterPolicy.shouldFire(t0, t0 + 9_999, false, false))
        assertTrue(AutoRecenterPolicy.shouldFire(t0, t0 + 10_000, false, false))
        // Tracking again / deliberate overview: never yank back.
        assertFalse(AutoRecenterPolicy.shouldFire(t0, t0 + 60_000, true, false))
        assertFalse(AutoRecenterPolicy.shouldFire(t0, t0 + 60_000, false, true))
        assertFalse(AutoRecenterPolicy.shouldFire(0L, t0 + 60_000, false, false))
        assertFalse(AutoRecenterPolicy.shouldFire(t0, t0 - 60_000, false, false))
    }

    @Test fun carRailHasRecenter() {
        val area = CarVisibleArea(0f, 0f, 1280f, 720f, true)
        val buttons = CarControlRail.rects(area).map { it.button }
        // Simplified layout: Recenter is first in the only
        // always-visible column; zoom is behind More.
        assertEquals(CarRailButton.RECENTER, buttons.first())
        assertFalse(CarRailButton.ZOOM_IN in buttons)
    }
}
