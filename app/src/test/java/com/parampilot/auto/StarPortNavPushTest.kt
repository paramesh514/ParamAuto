package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.android.geometry.LatLng
import java.util.Base64

/**
 * StarPort disconnects when ParamAuto pushes navigation
 * (2026-12-18): the phone-trip route crossed BLE uncompressed
 * and base64-inflated at up to 4000 geometry points. These tests
 * pin the slimmed wire: compressed BLE envelope (bridge codec
 * 1/2) and shape-preserved geometry capped at 1000 points.
 */
class StarPortNavPushTest {

    private val key = ByteArray(32) { it.toByte() }

    private fun routeJson(points: Int): String {
        val coords = (0 until points).joinToString(",") { i ->
            "[-112.${100000 + i},33.${600000 + i}]"
        }
        return """{"revision":"r","destination":{"name":"X","latitude":33.7,"longitude":-112.1},""" +
            """"phoneRoute":{"version":1,"route":{"geometry":{"type":"LineString","coordinates":[$coords]},""" +
            """"legs":[{"steps":[]}],"distance":1000.0,"duration":60.0}}}"""
    }

    @Test
    fun largeBleRequestCompressesAndRoundTrips() {
        val body = routeJson(1000)
        val request = GalaxyBle.buildRequest(
            "id1", "session", 1L, "/api/navigation/phone-trip", "POST",
            mapOf("Content-Type" to "application/json"),
            body.toByteArray(Charsets.UTF_8)
        )
        val frame = GalaxyBle.sealRequest(request, key, nonce = ByteArray(12))
        // Uncompressed+base64 would be ~33 KB; compressed raw body
        // must be a small fraction of that.
        assertTrue("frame ${frame.size} bytes", frame.size < body.length / 2)
        val opened = GalaxyBle.openResponse(
            frame.copyOfRange(4, frame.size), key, direction = "request"
        )
        assertEquals("/api/navigation/phone-trip", opened.getString("path"))
        val roundTripped = String(
            Base64.getDecoder().decode(opened.getString("body")), Charsets.UTF_8
        )
        assertEquals(body, roundTripped)
    }

    @Test
    fun smallBleRequestStillRoundTrips() {
        val request = GalaxyBle.buildRequest(
            "id2", "session", 2L, "/api/navigation/action", "POST",
            emptyMap(), """{"action":"select"}""".toByteArray(Charsets.UTF_8)
        )
        val frame = GalaxyBle.sealRequest(request, key, nonce = ByteArray(12))
        val opened = GalaxyBle.openResponse(
            frame.copyOfRange(4, frame.size), key, direction = "request"
        )
        assertEquals("id2", opened.getString("id"))
        assertEquals(
            """{"action":"select"}""",
            String(Base64.getDecoder().decode(opened.getString("body")), Charsets.UTF_8)
        )
    }

    @Test
    fun simplifyCapsPointsKeepsEndpointsAndCorner() {
        // Long straight run east, one sharp corner north at index
        // 2000, then straight again: the corner must survive.
        val points = (0 until 4000).map { i ->
            if (i < 2000) LatLng(33.6, -112.1 + i * 0.0001)
            else LatLng(33.6 + (i - 2000) * 0.0001, -111.9)
        }
        val kept = PhoneTrip.simplifyIndices(points)
        assertEquals(PhoneTrip.MAX_POINTS, kept.size)
        assertEquals(0, kept.first())
        assertEquals(3999, kept.last())
        assertTrue("corner kept", kept.contains(2000))
        assertEquals(kept.sorted(), kept)
    }

    @Test
    fun simplifyLeavesShortRoutesAlone() {
        val points = (0 until 50).map { LatLng(33.6 + it * 0.001, -112.1) }
        assertEquals(points.indices.toList(), PhoneTrip.simplifyIndices(points))
        assertEquals(emptyList<Int>(), PhoneTrip.simplifyIndices(emptyList()))
    }

    @Test
    fun payloadGeometryCappedAndEndsAtDestination() {
        val points = (0 until 4000).map { i ->
            LatLng(33.6 + i * 0.00005, -112.1 + i * 0.00005)
        }
        val route = RouteOption(
            id = 0, points = points, durationMin = 30,
            distanceMiles = 20.0, summary = "test"
        )
        val dest = NavDestination(
            name = "Dest", placeName = "", latitude = 33.8, longitude = -111.9
        )
        val payload: JSONObject = PhoneTrip.payload(route, dest, "rev")
        val coords = payload.getJSONObject("phoneRoute").getJSONObject("route")
            .getJSONObject("geometry").getJSONArray("coordinates")
        // MAX_POINTS simplified + appended destination.
        assertEquals(PhoneTrip.MAX_POINTS + 1, coords.length())
        val last = coords.getJSONArray(coords.length() - 1)
        assertEquals(-111.9, last.getDouble(0), 1e-9)
        assertEquals(33.8, last.getDouble(1), 1e-9)
    }

    @Test
    fun largeBleRequestWithoutBodyCompressesCodec1() {
        val request = JSONObject()
            .put("id", "id3").put("path", "/api/navigation/status")
            .put("pad", "x".repeat(4000))
        val frame = GalaxyBle.sealRequest(request, key, nonce = ByteArray(12))
        assertTrue("frame ${frame.size}", frame.size < 1000)
        val opened = GalaxyBle.openResponse(
            frame.copyOfRange(4, frame.size), key, direction = "request"
        )
        assertEquals(4000, opened.getString("pad").length)
    }

    @Test
    fun simplifyLimitBoundaries() {
        val points = (0 until 10).map { LatLng(33.6 + it * 0.001, -112.1) }
        assertEquals(emptyList<Int>(), PhoneTrip.simplifyIndices(points, 0))
        assertEquals(listOf(0), PhoneTrip.simplifyIndices(points, 1))
        assertEquals(listOf(0, 9), PhoneTrip.simplifyIndices(points, 2))
        assertEquals(emptyList<Int>(), PhoneTrip.simplifyIndices(emptyList(), 0))
        assertEquals(listOf(0), PhoneTrip.simplifyIndices(points.take(1), 1000))
    }

    @Test
    fun navPushPacketCountBounded() {
        // End-to-end wire size: 4000-point route -> payload ->
        // BLE request -> packets at MTU 517. Was ~253+ packets.
        val points = (0 until 4000).map { i ->
            LatLng(33.6 + i * 0.00005, -112.1 + i * 0.00005)
        }
        val route = RouteOption(0, points, 30, 20.0, "test")
        val dest = NavDestination("Dest", "", 33.8, -111.9)
        val body = PhoneTrip.payload(route, dest, "rev").toString()
        val request = GalaxyBle.buildRequest(
            "id4", "session", 4L, "/api/navigation/phone-trip", "POST",
            emptyMap(), body.toByteArray(Charsets.UTF_8)
        )
        val frame = GalaxyBle.sealRequest(request, key, nonce = ByteArray(12))
        val packets = GalaxyBle.packets(frame, 517)
        assertTrue("packets=${packets.size} frame=${frame.size}", packets.size < 30)
    }
}
