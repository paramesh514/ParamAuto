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
        val d = LocationMarkersPolicy.decide(phone, comma(33.6696, -112.0977, 1000), 2000)
        assertEquals(LocationMarkersPolicy.Mode.SINGLE_ARROW, d.mode)
        assertTrue(d.distanceM!! <= LocationMarkersPolicy.NEAR_M)
    }

    @Test fun `apart phone and comma is arrow plus car`() {
        val d = LocationMarkersPolicy.decide(phone, comma(33.6800, -112.0978, 1000), 2000)
        assertEquals(LocationMarkersPolicy.Mode.ARROW_PLUS_CAR, d.mode)
        assertTrue(d.distanceM!! > 1000)
    }

    @Test fun `only comma known is car only, expired is none`() {
        assertEquals(LocationMarkersPolicy.Mode.CAR_ONLY,
            LocationMarkersPolicy.decide(null, comma(33.68, -112.09, 1000), 2000).mode)
        assertEquals(LocationMarkersPolicy.Mode.NONE,
            LocationMarkersPolicy.decide(null,
                comma(33.68, -112.09, 0), CommaLocationStore.MAX_AGE_MS + 1).mode)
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
