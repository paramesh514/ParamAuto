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
        assertTrue(snap.chipText(6000).contains("12.6V"))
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
}
