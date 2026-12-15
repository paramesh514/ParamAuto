package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommaLocationTest {
    private val phone = GpsPosition(33.6695, -112.0978, hasFix = true)
    private fun comma(lat: Double, lng: Double, atMs: Long) =
        CommaLocationStore.Record(GpsPosition(lat, lng, hasFix = true), atMs)

    @Test fun `near phone and comma is single arrow`() {
        val d = LocationMarkersPolicy.decide(phone, comma(33.6696, -112.0977, 1000), 2000, "parked", true)
        assertEquals(LocationMarkersPolicy.Mode.SINGLE_ARROW, d.mode)
        assertTrue(d.distanceM!! <= LocationMarkersPolicy.NEAR_M)
    }

    @Test fun `apart phone and comma is arrow plus car`() {
        val d = LocationMarkersPolicy.decide(phone, comma(33.6800, -112.0978, 1000), 2000, "parked", true)
        assertEquals(LocationMarkersPolicy.Mode.ARROW_PLUS_CAR, d.mode)
        assertTrue(d.distanceM!! > 1000)
    }

    @Test fun `only comma known is car only, expired parked is arrow`() {
        assertEquals(LocationMarkersPolicy.Mode.CAR_ONLY,
            LocationMarkersPolicy.decide(null, comma(33.68, -112.09, 1000), 2000, "parked", true).mode)
        assertEquals(LocationMarkersPolicy.Mode.ARROW_ONLY,
            LocationMarkersPolicy.decide(null,
                comma(33.68, -112.09, 0), CommaLocationStore.MAX_AGE_MS + 1, "parked", true).mode)
    }

    @Test fun `car marker only when parked with fresh contact`() {
        val apart = comma(33.6800, -112.0978, 1000)
        for (state in listOf("driving", "engaged", "standby", "offroad", "", null)) {
            val d = LocationMarkersPolicy.decide(phone, apart, 2000, state, true)
            assertEquals("state=$state", LocationMarkersPolicy.Mode.ARROW_ONLY, d.mode)
            assertFalse(d.carMarkerVisible)
        }
        // Stale parked (no fresh contact) hides too.
        val stale = LocationMarkersPolicy.decide(phone, apart, 2000, "parked", false)
        assertEquals(LocationMarkersPolicy.Mode.ARROW_ONLY, stale.mode)
        assertEquals("unknown", stale.commaState)
        assertFalse(stale.carMarkerVisible)
        // Parked (any case/whitespace) shows.
        val parked = LocationMarkersPolicy.decide(phone, apart, 2000, " Parked ", true)
        assertEquals(LocationMarkersPolicy.Mode.ARROW_PLUS_CAR, parked.mode)
        assertTrue(parked.carMarkerVisible)
        // No phone + driving: arrow only, never car-only.
        assertEquals(LocationMarkersPolicy.Mode.ARROW_ONLY,
            LocationMarkersPolicy.decide(null, apart, 2000, "driving", true).mode)
        // carMarkerVisible = actually drawn, not just the gate.
        assertFalse(LocationMarkersPolicy.decide(
            phone, comma(33.6696, -112.0977, 1000), 2000,
            "parked", true).carMarkerVisible) // SINGLE_ARROW near
        assertFalse(LocationMarkersPolicy.decide(
            phone, null, 2000, "parked", true).carMarkerVisible)
        assertFalse(LocationMarkersPolicy.decide(
            null, null, 2000, "parked", true).carMarkerVisible)
        assertEquals(LocationMarkersPolicy.Mode.ARROW_ONLY,
            LocationMarkersPolicy.decide(null, null, 2000, "parked", true).mode)
        assertEquals(LocationMarkersPolicy.Mode.NONE,
            LocationMarkersPolicy.decide(null, apart, 2000, null, false).mode)
        assertTrue(LocationMarkersPolicy.showCarMarker("parked", true))
        assertFalse(LocationMarkersPolicy.showCarMarker("parked", false))
        assertFalse(LocationMarkersPolicy.showCarMarker("engaged", true))
    }

    @Test fun `journal key buckets and line nulls`() {
        fun dec(dist: Double?) = LocationMarkersPolicy.Decision(
            LocationMarkersPolicy.Mode.ARROW_ONLY, dist, "driving", false)
        assertEquals(-1, LocationMarkersPolicy.journalKey(dec(null)).distBucket)
        assertEquals(0, LocationMarkersPolicy.journalKey(dec(50.0)).distBucket)
        assertEquals(1, LocationMarkersPolicy.journalKey(dec(150.0)).distBucket)
        val line = LocationMarkersPolicy.journalLine("car", dec(null), null, false)
        assertTrue(line.contains("commaState=driving"))
        assertTrue(line.contains("carMarker=hidden"))
        assertTrue(line.contains("phone-comma=none"))
        assertTrue(line.contains("commaAge=none"))
    }

    @Test fun `record only when bluetooth connected`() {
        // Live BLE link counts even when hotspot/WiFi is the active
        // transport; WiFi/cloud alone (no BLE) does not.
        assertTrue(CommaLocationStore.shouldRecord(bleConnected = true))
        assertFalse(CommaLocationStore.shouldRecord(bleConnected = false))
    }

    @Test fun `freshness tiers and age label`() {
        assertEquals(CommaLocationStore.Freshness.FRESH,
            CommaLocationStore.freshness(0, 10_000))
        assertEquals(CommaLocationStore.Freshness.LAST_KNOWN,
            CommaLocationStore.freshness(0, 3600_000))
        assertEquals("2 h ago", CommaLocationStore.ageLabel(0, 2 * 3600_000))
    }
}
