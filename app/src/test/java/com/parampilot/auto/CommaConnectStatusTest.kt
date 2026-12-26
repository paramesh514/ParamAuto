package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommaConnectStatusTest {
    @Test fun parsesVoltageAndDeviceState() {
        val snap = CommaConnectStatusPolicy.parse(
            JSONObject("""{"valid":true,"deviceState":{"started":true,"networkType":"wifi","networkStrength":"good","networkMetered":false,"freeSpacePercent":62.0,"memoryUsagePercent":40,"gpuUsagePercent":10,"cpuUsagePercent":[20,40],"powerDrawW":8.5,"carBatteryCapacityUwh":600000000,"offroadPowerUsageUwh":1500000,"maxTempC":55.0,"thermalStatus":"ok","fanSpeedPercentDesired":30}}"""),
            JSONObject("""{"valid":true,"peripheralState":{"voltage":12600,"current":800}}"""),
            JSONObject("""{"valid":true,"selfdriveState":{"enabled":true}}"""),
            JSONObject("""{"valid":true,"gpsLocationExternal":{"hasFix":true,"accuracy":3.0}}"""),
            "ec34", 1000L
        )
        assertEquals(12.6, snap.voltageV!!, 0.001)
        assertEquals(true, snap.started); assertEquals(true, snap.engaged)
        assertEquals(30.0, snap.cpuPercent!!, 0.001)
        assertTrue(snap.chipText(nowElapsedMs = 6000).contains("12.6V"))
        assertTrue(snap.detailLines().any { it.contains("Voltage: 12.60 V") })
        assertTrue(snap.detailLines().any { it.contains("Free space: 62%") })
    }
    @Test fun gpuPillFromDeviceStateOrHidden() {
        // Live 125: pill was Galaxy-fed, showed "GPU —" in
        // Comma Connect mode. deviceState carries the real GPU.
        val snap = CommaConnectStatusPolicy.parse(
            JSONObject("""{"valid":true,"deviceState":{"gpuUsagePercent":17,"gpuTempC":[48.0,55.0]}}"""),
            null, null, null, "ec34", 1000L)
        assertEquals(17.0, snap.gpuPercent!!, 0.001)
        assertEquals(55.0, snap.gpuTempC!!, 0.001)
        assertEquals("GPU 17%",
            CommaConnectStatusPolicy.gpuPillText(snap))
        assertNull(CommaConnectStatusPolicy.gpuPillText(
            CommaConnectStatusPolicy.Snapshot()))
    }
    @Test fun gpuPillTempFallbackAndSubZero() {
        // Review 7/10: temp fallback carries °C; <=0C is real.
        val cold = CommaConnectStatusPolicy.parse(
            JSONObject("{\"valid\":true,\"deviceState\":{\"gpuTempC\":[-5.0,0.0]}}"),
            null, null, null, "ec34", 1000L)
        assertEquals(0.0, cold.gpuTempC!!, 0.001)
        assertEquals("GPU 0°C",
            CommaConnectStatusPolicy.gpuPillText(cold))
        val subZero = CommaConnectStatusPolicy.parse(
            JSONObject("{\"valid\":true,\"deviceState\":{\"gpuTempC\":[-12.0,-5.0]}}"),
            null, null, null, "ec34", 1000L)
        assertEquals(-5.0, subZero.gpuTempC!!, 0.001)
        assertEquals("GPU -5°C",
            CommaConnectStatusPolicy.gpuPillText(subZero))
    }
    @Test fun subPollNotPublishingPreservesFields() {
        // Review HIGH 2: transient peripheral/selfdrive/gps
        // timeout must not flicker cached fields to null.
        val prev = CommaConnectStatusPolicy.Snapshot(
            voltageV = 12.6, currentMa = 800.0, engaged = true,
            gpsFix = true, gpsAccuracyM = 3.0, gpuPercent = 17.0)
        val next = CommaConnectStatusPolicy.Snapshot(gpuPercent = 20.0)
        val merged = CommaConnectStatusPolicy.withPreserved(
            next, prev, peripheralStale = true,
            selfdriveStale = true, gpsStale = true)
        assertEquals(12.6, merged.voltageV!!, 0.001)
        assertEquals(true, merged.engaged)
        assertEquals(true, merged.gpsFix)
        assertEquals(20.0, merged.gpuPercent!!, 0.001)
        // Fresh sub-polls overwrite normally.
        val fresh = CommaConnectStatusPolicy.withPreserved(
            next.copy(voltageV = 12.4, engaged = false),
            prev, false, false, false)
        assertEquals(12.4, fresh.voltageV!!, 0.001)
        assertEquals(false, fresh.engaged)
    }
    @Test fun freshnessUsesElapsedWindow() {
        // Review 3: updatedAtMs is elapsedRealtime-based.
        val s = CommaConnectStatusPolicy.Snapshot(updatedAtMs = 1000L)
        assertTrue(s.isFresh(1000L + 180_000L, 180_000L))
        assertTrue(!s.isFresh(1000L + 180_001L, 180_000L))
        assertTrue(!s.isFresh(999L, 180_000L))
        assertTrue(!CommaConnectStatusPolicy.Snapshot()
            .isFresh(1000L, 180_000L))
    }
    @Test fun missingFieldsDegrade() {
        val snap = CommaConnectStatusPolicy.parse(null, null, null, null, null, 0)
        assertEquals(null, snap.voltageV)
        assertTrue(snap.detailLines().first().contains("No Comma Connect status"))
    }
    @Test fun mapTileHealthClassification() {
        assertEquals(MapTileHealth.Verdict.INVALID, MapTileHealth.classify(401))
        assertEquals(MapTileHealth.Verdict.INVALID, MapTileHealth.classify(403))
        assertEquals(MapTileHealth.Verdict.VALID, MapTileHealth.classify(200))
        assertEquals(MapTileHealth.Verdict.UNKNOWN, MapTileHealth.classify(500))
        assertEquals(MapTileHealth.Verdict.UNKNOWN, MapTileHealth.classify(null))
    }
    @Test fun phoneDirectionsUncheckedSkipped() {
        val plan = PhoneSourceOrder.routingPlan(false, true, true, true,
            setOf(PhoneSourceOrder.Source.OSM))
        assertEquals(listOf(PhoneSourceOrder.Source.OSM), plan)
        val plan2 = PhoneSourceOrder.routingPlan(false, true, true, true,
            setOf(PhoneSourceOrder.Source.MAPBOX, PhoneSourceOrder.Source.GOOGLE))
        assertEquals(listOf(PhoneSourceOrder.Source.GOOGLE, PhoneSourceOrder.Source.MAPBOX), plan2)
    }
    @Test fun invalidMapboxFallsBackToOsm() {
        // pref google, no session, token invalid (hasUsableToken=false) -> OSM whole screen
        val style = MapSourceChoice.phoneStyle(
            isLocalIpConnected = false, hasUsableToken = false,
            useVectorMap = true, phoneMapSource = PhoneGoogle.SOURCE_GOOGLE,
            hasGoogleSession = false)
        assertEquals(MapSourceChoice.PhoneStyle.OPEN_FREE_MAP, style)
    }

    @Test fun gpuNegativeZeroNeverPrintsMinusZero() {
        // Re-review LOW 6: -0.4C rounds to "-0" with %.0f.
        for (t in listOf(-0.4, -0.0, 0.0)) {
            assertEquals("GPU 0°C",
                CommaConnectStatusPolicy.gpuPillText(
                    CommaConnectStatusPolicy.Snapshot(
                        gpuTempC = t)))
        }
        assertEquals("GPU -5°C",
            CommaConnectStatusPolicy.gpuPillText(
                CommaConnectStatusPolicy.Snapshot(
                    gpuTempC = -5.0)))
        val detail = CommaConnectStatusPolicy.Snapshot(
            gpuTempC = -0.2, maxTempC = -0.2).detailLines()
        assertTrue(detail.any { it == "GPU temp: 0°C" })
        assertTrue(detail.any { it == "Max temp: 0°C" })
    }
}
