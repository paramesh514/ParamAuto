package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GpsPositionParseTest {
    @Test fun fullPayload() {
        val g = GpsPosition.fromJson(JSONObject(
            """{"latitude":33.6,"longitude":-112.1,"bearing":90,"validForMs":2000,"horizontalAccuracy":7,"source":"comma"}"""), 0.0)!!
        assertTrue(g.hasFix); assertEquals(7.0, g.accuracyM!!, 0.01); assertEquals("comma", g.sourceTag)
    }
    @Test fun nullFields() {
        val g = GpsPosition.fromJson(JSONObject(
            """{"latitude":33.6,"longitude":-112.1,"validForMs":null,"source":null}"""), 0.0)!!
        assertTrue(g.hasFix); assertNull(g.validForMs); assertEquals("", g.sourceTag)
    }
    @Test fun expiredValidFor_noFix() {
        val g = GpsPosition.fromJson(JSONObject(
            """{"latitude":33.6,"longitude":-112.1,"validForMs":0}"""), 0.0)!!
        assertFalse(g.hasFix)
    }
    @Test fun nullIslandAndOutOfRange_rejected() {
        assertNull(GpsPosition.fromJson(JSONObject("""{"latitude":0,"longitude":0}"""), 0.0))
        assertNull(GpsPosition.fromJson(JSONObject("""{"latitude":91,"longitude":0}"""), 0.0))
    }
    @Test fun defaultHasFixFalse_forParams() {
        val g = GpsPosition.fromJson(JSONObject("""{"latitude":33.6,"longitude":-112.1}"""), 0.0, defaultHasFix = false)!!
        assertFalse(g.hasFix)
    }
    @Test fun timestampAge() {
        val now = 1_800_000_000_000L
        val g = GpsPosition.fromJson(JSONObject(
            """{"latitude":33.6,"longitude":-112.1,"timestamp":${now - 1500}}"""), 0.0, nowMs = now)!!
        assertEquals(1500L, g.fixAgeMs)
    }
}
