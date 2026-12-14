package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SentryBatteryTest {
    private fun payload(event: String) = JSONObject(
        """{"schemaVersion":1,"source":"local","scanIncomplete":false,
        "capacity":512,"events":[$event],"storageBytes":0,
        "storageIncomplete":false}"""
    )
    private val battery = """{"eventId":"0123456789abcdef0123456789abcdef",
        "kind":"battery","systemTimeMs":1765000000000,
        "voltage":118,"cutoff":115,"images":[]}"""
    private val warning = """{"eventId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        "kind":"warning","systemTimeMs":1765000001000,"images":["wide"]}"""

    @Test fun batteryEventParsesAndLabels() {
        val snap = SentryEvents.parse(payload("$battery,$warning"))
        assertNotNull(snap)
        assertEquals(2, snap!!.events.size)
        val b = snap.events.first { it.kind == "battery" }
        assertEquals(118, b.voltageTenths)
        assertEquals(115, b.cutoffTenths)
        assertTrue(b.rowLabel().startsWith("Battery · 11.8V (cutoff 11.5V)"))
    }
    @Test fun invalidBatteryFieldsReject() {
        assertNull(SentryEvents.parse(payload(
            battery.replace("\"voltage\":118", "\"voltage\":0"))))
        assertNull(SentryEvents.parse(payload(
            battery.replace("\"voltage\":118", "\"voltage\":11.8"))))
        assertNull(SentryEvents.parse(payload(
            battery.replace(",\"cutoff\":115", ""))))
    }
    @Test fun boundariesAndTypes() {
        fun v(x: String) = SentryEvents.parse(payload(
            battery.replace("\"voltage\":118", "\"voltage\":$x")))
        assertNotNull(v("1")); assertNotNull(v("999"))
        assertNotNull(v("118.0"))
        assertNull(v("1000")); assertNull(v("-1")); assertNull(v("null"))
        assertNull(v("\"118\"")); assertNull(v("true"))
        assertNull(v("4294967414"))
        assertNull(SentryEvents.parse(payload(
            battery.replace("\"cutoff\":115", "\"cutoff\":0"))))
        val sim = SentryEvents.parse(payload(
            battery.replace("\"images\":[]",
                "\"simulated\":true,\"images\":[\"wide\",\"cabin\"]")))
        assertNotNull(sim)
        assertTrue(sim!!.events[0].rowLabel().endsWith("Simulated"))
    }
    @Test fun batteryFieldsOnWarningReject() {
        assertNull(SentryEvents.parse(payload(
            warning.replace("\"images\"", "\"voltage\":118,\"images\""))))
    }
}
