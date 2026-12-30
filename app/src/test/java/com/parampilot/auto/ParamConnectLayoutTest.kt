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
}
