package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.android.geometry.LatLng

class OsmRouteFeaturesTest {

    private val route = listOf(
        LatLng(33.4484, -112.0740),
        LatLng(33.4584, -112.0740),
        LatLng(33.4684, -112.0740)
    )

    @Test
    fun parseOverpassSplitsKindsAndIgnoresOthers() {
        val body = JSONObject(
            """
            {"elements":[
              {"type":"node","lat":33.45,"lon":-112.074,"tags":{"highway":"traffic_signals"}},
              {"type":"node","lat":33.46,"lon":-112.074,"tags":{"highway":"stop"}},
              {"type":"node","lat":33.47,"lon":-112.074,"tags":{"highway":"give_way"}},
              {"type":"way","lat":33.45,"lon":-112.074,"tags":{"highway":"stop"}},
              {"type":"node","lat":999.0,"lon":-112.074,"tags":{"highway":"stop"}},
              {"type":"node","lat":33.45,"lon":-112.074}
            ]}
            """.trimIndent()
        )
        val found = RouteFeatures.parseOverpass(body)!!
        assertEquals(1, found.signals.size)
        assertEquals(1, found.stops.size)
    }

    @Test
    fun parseOverpassRemarkErrorIsFailureNotEmpty() {
        // Overpass overload: HTTP 200 + remark runtime error +
        // empty elements must not read as "no markers" (it would
        // be cached for 30 days).
        val timedOut = JSONObject(
            """{"elements":[],"remark":"runtime error: Query timed out in \"query\" at line 1 after 25 seconds."}"""
        )
        assertNull(RouteFeatures.parseOverpass(timedOut))
        // Partial elements with a remark error are also a failure.
        val partial = JSONObject(
            """{"elements":[{"type":"node","lat":33.45,"lon":-112.074,"tags":{"highway":"stop"}}],
               "remark":"runtime error: Query run out of memory"}"""
        )
        assertNull(RouteFeatures.parseOverpass(partial))
        // Missing elements is not an answer either.
        assertNull(RouteFeatures.parseOverpass(JSONObject("{}")))
        // A genuine empty answer (no remark) stays a valid empty.
        val empty = RouteFeatures.parseOverpass(JSONObject("""{"elements":[]}"""))!!
        assertTrue(empty.signals.isEmpty() && empty.stops.isEmpty())
    }

    @Test
    fun maneuverPointsDepartArriveOnlyFallsBackToDerivedTurns() {
        val bent = listOf(
            LatLng(33.4484, -112.0740),
            LatLng(33.4584, -112.0740),
            LatLng(33.4584, -112.0640)
        )
        // Exactly depart + arrive step locations: the intermediate
        // turn must still be derived.
        val pts = RouteFeatures.maneuverPoints(
            bent, listOf(bent.first(), bent.last())
        )
        assertEquals(3, pts.size) // depart + derived turn + destination
        assertTrue(pts.contains(bent[1]))
    }

    @Test
    fun overpassQueryWantedKindsOnly() {
        val maneuvers = RouteFeatures.maneuverPoints(route)
        val both = RouteFeatures.overpassQuery(maneuvers, true, true)!!
        assertTrue(both.contains("node[\"highway\"=\"traffic_signals\"]"))
        assertTrue(both.contains("node[\"highway\"=\"stop\"]"))
        assertTrue(both.contains("around:195"))
        assertTrue(both.startsWith("[out:json][timeout:25];"))
        val signals = RouteFeatures.overpassQuery(maneuvers, true, false)!!
        assertTrue(signals.contains("traffic_signals"))
        assertFalse(signals.contains("\"stop\""))
        val stops = RouteFeatures.overpassQuery(maneuvers, false, true)!!
        assertTrue(stops.contains("\"stop\""))
        assertNull(RouteFeatures.overpassQuery(maneuvers, false, false))
        assertNull(RouteFeatures.overpassQuery(emptyList(), true, true))
    }

    @Test
    fun maneuverPointsFromStepsAndDerivedTurns() {
        // Step locations win; off-route steps are dropped;
        // destination always included.
        val fromSteps = RouteFeatures.maneuverPoints(
            route,
            listOf(LatLng(33.4584, -112.0740), LatLng(34.0, -112.0740))
        )
        assertEquals(2, fromSteps.size)
        // No steps: a clear turn vertex is derived.
        val bent = listOf(
            LatLng(33.4484, -112.0740),
            LatLng(33.4584, -112.0740),
            LatLng(33.4584, -112.0640)
        )
        val derived = RouteFeatures.maneuverPoints(bent)
        assertEquals(2, derived.size) // turn + destination
        // Straight route: destination only.
        assertEquals(1, RouteFeatures.maneuverPoints(route).size)
    }

    @Test
    fun nearManeuversOnly() {
        val bent = listOf(
            LatLng(33.4484, -112.0740),
            LatLng(33.4584, -112.0740),
            LatLng(33.4584, -112.0640)
        )
        val maneuvers = RouteFeatures.maneuverPoints(bent)
        val along = RouteFeatures.maneuverAlongRouteM(bent, maneuvers)
        val candidates = listOf(
            LatLng(33.4584, -112.0740), // at the turn
            LatLng(33.4500, -112.0740), // mid-segment, far from maneuver
            LatLng(33.4584, -112.0645)  // near destination
        )
        val markers = RouteFeatures.nearManeuvers(
            RouteFeatures.alongRoute(bent, candidates, RouteFeatures.Kind.STOP),
            along
        )
        assertEquals(2, markers.size)
    }

    @Test
    fun alongRouteCorridorAndDedupe() {
        val candidates = listOf(
            LatLng(33.4534, -112.0740), // on route
            LatLng(33.4535, -112.0740), // same junction, merged
            LatLng(33.4634, -112.0700)  // ~370 m east: off corridor
        )
        val markers = RouteFeatures.alongRoute(
            route, candidates, RouteFeatures.Kind.SIGNAL
        )
        assertEquals(1, markers.size)
        assertEquals(RouteFeatures.Kind.SIGNAL, markers[0].kind)
    }

    @Test
    fun cacheRoundTripAndExpiry() {
        val markers = listOf(
            RouteFeatures.Marker(
                RouteFeatures.Kind.STOP, LatLng(33.45, -112.074), 123.0
            )
        )
        val decoded = RouteFeatureCache.decodeMarkers(
            RouteFeatureCache.encodeMarkers(markers), RouteFeatures.Kind.STOP
        )
        assertEquals(1, decoded.size)
        assertEquals(33.45, decoded[0].position.latitude, 1e-9)
        assertEquals(123.0, decoded[0].alongRouteM, 1e-9)
        // Corrupt rows are dropped, never crash.
        val corrupt = JSONArray("[[999,0,1],[33.4,-112.0,-5],[33.4,-112.0,10]]")
        assertEquals(
            1,
            RouteFeatureCache.decodeMarkers(corrupt, RouteFeatures.Kind.SIGNAL).size
        )
        val now = 1_000_000_000_000L
        assertFalse(RouteFeatureCache.isExpired(now, now))
        assertTrue(RouteFeatureCache.isExpired(now - RouteFeatureCache.TTL_MS - 1, now))
        assertTrue(RouteFeatureCache.isExpired(0L, now))
        assertEquals(
            "SIGNAL|abc",
            RouteFeatureCache.cacheKey("abc", RouteFeatures.Kind.SIGNAL)
        )
    }

    @Test
    fun overpassQueryThinningKeepsEnds() {
        val many = (0..300).map { LatLng(33.0 + it * 0.001, -112.0) }
        val q = RouteFeatures.overpassQuery(many, true, false)!!
        assertTrue(q.contains("33.000000,-112.000000"))
        assertTrue(q.contains("33.300000,-112.000000")) // destination kept
    }

    @Test
    fun duplicateVerticesNoPhantomTurn() {
        val dup = listOf(
            LatLng(33.4484, -112.0740), LatLng(33.4584, -112.0740),
            LatLng(33.4584, -112.0740), LatLng(33.4684, -112.0740)
        )
        assertEquals(1, RouteFeatures.maneuverPoints(dup).size) // dest only
        // Multi-vertex 90-degree curve still registers.
        val curve = listOf(
            LatLng(33.4484, -112.0740), LatLng(33.4584, -112.0740),
            LatLng(33.4587, -112.0737), LatLng(33.4587, -112.0637)
        )
        assertTrue(RouteFeatures.maneuverPoints(curve).size >= 2)
    }

    @Test
    fun cachePruneBoundsEntries() {
        val root = JSONObject()
        val now = 1_000_000_000_000L
        for (i in 0 until RouteFeatureCache.MAX_ENTRIES + 5) {
            root.put("k$i", JSONObject().put("ts", now - i * 1000L))
        }
        RouteFeatureCache.prune(root, now)
        assertEquals(RouteFeatureCache.MAX_ENTRIES, root.length())
        // Oldest evicted, newest kept.
        assertTrue(root.has("k0"))
        assertFalse(root.has("k${RouteFeatureCache.MAX_ENTRIES + 4}"))
    }

    @Test
    fun cachePruneEvictsToByteCap() {
        val root = JSONObject()
        val now = 1_000_000_000_000L
        val big = "x".repeat(60_000)
        for (i in 0 until 12) {
            root.put("k$i", JSONObject().put("ts", now - i * 1000L).put("blob", big))
        }
        RouteFeatureCache.prune(root, now)
        assertTrue(
            root.toString().toByteArray(Charsets.UTF_8).size <=
                RouteFeatureCache.MAX_BLOB_BYTES
        )
        assertTrue(root.has("k0")) // newest kept, oldest evicted
    }
}
