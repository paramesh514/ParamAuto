package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IssueBatch20cFeaturesTest {

    // Deferred refactor: ManeuverKind extraction keeps semantics.
    @Test fun maneuverKindClassification() {
        assertEquals(ManeuverKind.PASS_THROUGH, ManeuverLogic.classify("continue", ""))
        assertEquals(ManeuverKind.PASS_THROUGH, ManeuverLogic.classify("depart", "straight"))
        assertEquals(ManeuverKind.PASS_THROUGH, ManeuverLogic.classify("", "straight"))
        assertEquals(ManeuverKind.TURN, ManeuverLogic.classify("turn", "left"))
        assertEquals(ManeuverKind.TURN, ManeuverLogic.classify("continue", "slight right"))
        assertEquals(ManeuverKind.TURN, ManeuverLogic.classify("ramp", ""))
        assertEquals(ManeuverKind.TURN, ManeuverLogic.classify("", "uturn"))
        assertEquals(ManeuverKind.ARRIVE, ManeuverLogic.classify("arrive", ""))
        assertEquals(ManeuverKind.OTHER, ManeuverLogic.classify("notification", ""))
        assertTrue(ManeuverLogic.isPassThrough("straight", ""))
        assertFalse(ManeuverLogic.isPassThrough("turn", "left"))
        assertFalse(ManeuverLogic.isPassThrough("arrive", "straight"))
    }

    // Routes picker: no local apply until comma confirms; rollback.
    @Test fun routePickTransaction() {
        val tx = RoutePickTransaction()
        assertNull(tx.settle(confirmed = true))
        assertTrue(tx.begin(previousId = 0, chosenId = 2))
        assertTrue(tx.isPending)
        // A second pick while one is in flight is refused.
        assertFalse(tx.begin(previousId = 0, chosenId = 1))
        // Rejection: previous selection stands.
        assertEquals(0, tx.settle(confirmed = false))
        assertFalse(tx.isPending)
        // Confirmation: chosen selection stands.
        assertTrue(tx.begin(previousId = 0, chosenId = 2))
        assertEquals(2, tx.settle(confirmed = true))
        // Settle is idempotent (finally safety net).
        assertNull(tx.settle(confirmed = false))
    }

    // Review H1: a pending pick whose worker died expires instead
    // of wedging every later pick.
    @Test fun routePickExpires() {
        val tx = RoutePickTransaction(timeoutMs = 1_000)
        assertTrue(tx.begin(previousId = 0, chosenId = 2, nowMs = 10_000))
        assertFalse(tx.begin(previousId = 0, chosenId = 1, nowMs = 10_500))
        assertTrue(tx.begin(previousId = 0, chosenId = 1, nowMs = 11_001))
        assertEquals(1, tx.settle(confirmed = true))
    }

    // Review H4: comma cache scope is transport-independent.
    @Test fun commaScopeStable() {
        assertEquals(
            "comma:abc123",
            SearchCache.commaScope("https://galaxy.firestar.link/abc123")
        )
        assertEquals(
            "comma:abc123",
            SearchCache.commaScope("https://galaxy.firestar.link/abc123/")
        )
        assertEquals("comma:paired", SearchCache.commaScope(null))
        assertEquals("comma:paired", SearchCache.commaScope("192.168.1.5"))
        assertEquals("comma:paired", SearchCache.commaScope("127.0.0.1"))
        assertEquals(
            "comma:paired",
            SearchCache.commaScope("https://galaxy.firestar.link")
        )
    }

    private fun row(
        label: String,
        value: String,
        min: Double = 0.0,
        max: Double = 0.0,
        unit: String = ""
    ) = GalaxySettings.Row(
        label = label, value = value, choices = emptyList(),
        step = 0.0, minimum = min, maximum = max, unit = unit,
        available = true, reason = "", page = "", action = false,
        confirm = false, repairValue = null, defaultValue = null,
        resetAvailable = false, displayScale = null, revision = null
    )

    // Force Stop ON + stop distance +15 ft surfaces.
    @Test fun forceStopTargets() {
        val on = row("Force Stops", "Off")
        assertTrue(RecommendedSettings.matches(
            RecommendedSettings.Item.FORCE_STOP_ON, on.label))
        assertFalse(RecommendedSettings.matches(
            RecommendedSettings.Item.FORCE_STOP_ON, "Force Stop Distance Offset"))
        assertEquals("On", RecommendedSettings.targetValue(
            RecommendedSettings.Item.FORCE_STOP_ON, on))
        assertFalse(RecommendedSettings.isAtTarget(
            RecommendedSettings.Item.FORCE_STOP_ON, on))
        assertTrue(RecommendedSettings.isAtTarget(
            RecommendedSettings.Item.FORCE_STOP_ON, row("Force Stops", "On")))

        // Offset row: +15 ft is the value itself.
        val offset = row("Force Stop Distance Offset", "0", -50.0, 50.0, "ft")
        assertEquals(15.0, RecommendedSettings.targetValue(
            RecommendedSettings.Item.FORCE_STOP_DISTANCE, offset))
        // Absolute-distance row: current + 15 ft, clamped to bounds.
        val absolute = row("Force Stop Distance", "100", 0.0, 110.0, "ft")
        assertEquals(110.0, RecommendedSettings.targetValue(
            RecommendedSettings.Item.FORCE_STOP_DISTANCE, absolute))
    }

    // Restore SLC offsets table (0,3,4,6,7,9,9).
    @Test fun slcTable() {
        assertEquals(
            listOf(0.0, 3.0, 4.0, 6.0, 7.0, 9.0, 9.0),
            RecommendedSettings.SLC_TABLE.toList()
        )
        assertTrue(RecommendedSettings.slcAtTarget(
            doubleArrayOf(0.0, 3.0, 4.0, 6.0, 7.0, 9.0, 9.0)))
        assertFalse(RecommendedSettings.slcAtTarget(
            doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)))
        assertFalse(RecommendedSettings.slcAtTarget(null))
    }

    // Model stop time 9.0 s surface.
    @Test fun modelStopTimeTarget() {
        val stop = row("Conditional Model Stop Time", "7.7", 0.0, 9.0, "s")
        assertTrue(RecommendedSettings.matches(
            RecommendedSettings.Item.MODEL_STOP_TIME, stop.label))
        assertEquals(9.0, RecommendedSettings.targetValue(
            RecommendedSettings.Item.MODEL_STOP_TIME, stop))
        assertFalse(RecommendedSettings.isAtTarget(
            RecommendedSettings.Item.MODEL_STOP_TIME, stop))
        assertTrue(RecommendedSettings.isAtTarget(
            RecommendedSettings.Item.MODEL_STOP_TIME,
            row("Stop Time", "9", 0.0, 9.0, "s")))
        // A comma capping lower clamps instead of overshooting.
        assertEquals(8.0, RecommendedSettings.targetValue(
            RecommendedSettings.Item.MODEL_STOP_TIME,
            row("Stop Time", "7.7", 0.0, 8.0, "s")))
    }
}
