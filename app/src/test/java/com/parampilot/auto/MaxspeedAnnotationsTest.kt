package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.maplibre.android.geometry.LatLng

class MaxspeedAnnotationsTest {

    @Test
    fun testParseDirectionsRouteMph() {
        val jsonStr = """
        {
            "routes": [
                {
                    "geometry": {
                        "coordinates": [
                            [-112.0, 33.5],
                            [-112.001, 33.501],
                            [-112.002, 33.502],
                            [-112.003, 33.503]
                        ]
                    },
                    "legs": [
                        {
                            "annotation": {
                                "maxspeed": [
                                    {"speed": 45, "unit": "mph"},
                                    {"unknown": true},
                                    {"speed": 65, "unit": "mph"}
                                ]
                            }
                        }
                    ]
                }
            ]
        }
        """.trimIndent()

        val routeObj = JSONObject(jsonStr).getJSONArray("routes").getJSONObject(0)
        val series = MaxspeedAnnotations.parseDirectionsRoute(routeObj)
        assertNotNull(series)
        assertEquals(4, series!!.points.size)
        assertEquals(3, series.limitsMph.size)
        assertEquals(45, series.limitsMph[0])
        assertNull(series.limitsMph[1])
        assertEquals(65, series.limitsMph[2])
    }

    @Test
    fun testParseDirectionsRouteKmhConversion() {
        val jsonStr = """
        {
            "geometry": {
                "coordinates": [
                    [-112.0, 33.5],
                    [-112.001, 33.501]
                ]
            },
            "legs": [
                {
                    "annotations": {
                        "maxspeed": [
                            {"speed": 100, "unit": "km/h"}
                        ]
                    }
                }
            ]
        }
        """.trimIndent()

        val series = MaxspeedAnnotations.parseDirectionsRoute(JSONObject(jsonStr))
        assertNotNull(series)
        // 100 km/h = ~62.137 mph -> 62 mph
        assertEquals(62, series!!.limitsMph[0])
    }

    @Test
    fun testLimitAtWithDirectMatch() {
        val points = listOf(
            LatLng(33.500, -112.000),
            LatLng(33.501, -112.001),
            LatLng(33.502, -112.002)
        )
        val limits = listOf(35, 45)
        val series = MaxspeedAnnotations.Series(points, limits)

        val limitNearStart = MaxspeedAnnotations.limitAt(series, 33.5001, -112.0001)
        assertEquals(35, limitNearStart)

        val limitNearSecond = MaxspeedAnnotations.limitAt(series, 33.5011, -112.0011)
        assertEquals(45, limitNearSecond)
    }

    @Test
    fun testLimitAtFallbackWhenSegmentIsUnknown() {
        // Segment 0 is unknown (driveway/intersection), Segment 1 has 55 mph
        val points = listOf(
            LatLng(33.500, -112.000),
            LatLng(33.501, -112.001),
            LatLng(33.502, -112.002)
        )
        val limits = listOf<Int?>(null, 55)
        val series = MaxspeedAnnotations.Series(points, limits)

        // Car is at point 0 (where limit is null)
        val limit = MaxspeedAnnotations.limitAt(series, 33.500, -112.000)
        // Should fall back to 55 from adjacent segment ahead
        assertEquals(55, limit)
    }

    @Test
    fun testUpdateSpeedLimitFromRouteIntegration() {
        NavStateManager.speedLimitMph = 0
        NavStateManager.usePhoneSpeedLimit = true

        val points = listOf(
            LatLng(33.500, -112.000),
            LatLng(33.501, -112.001)
        )
        val limits = listOf(40)
        NavStateManager.routeLimitSeries = MaxspeedAnnotations.Series(points, limits)

        // Simulate GPS update
        NavStateManager.updateSpeedLimitFromRoute(33.5001, -112.0001)

        assertEquals(40, NavStateManager.speedLimitMph)
        val pkt = NavStateManager.latestPacket
        if (pkt != null) {
            assertEquals("mapbox", pkt.speedLimit.source)
        }
    }
}
// appended tests in separate class below
class SpeedLimitAlways25Test {
    @org.junit.Test fun unknownFarFromKnownDoesNotBorrow25() {
        // 25 at start, then long unknown stretch (~2km), car in middle
        val pts = (0..20).map { LatLng(33.5 + it * 0.001, -112.0) }
        val limits = listOf<Int?>(25) + List(19) { null }
        val s = MaxspeedAnnotations.Series(pts, limits)
        org.junit.Assert.assertNull(MaxspeedAnnotations.limitAt(s, 33.515, -112.0))
    }
    @org.junit.Test fun osmCrossStreet25Rejected() {
        val route = listOf(LatLng(33.500, -112.000), LatLng(33.502, -112.000)) // northbound arterial
        val arterial = OsmMaxspeed.Way(listOf(LatLng(33.499,-112.0001), LatLng(33.503,-112.0001)), 45)
        val cross = OsmMaxspeed.Way(listOf(LatLng(33.501,-112.002), LatLng(33.501,-111.998)), 25)
        val s = OsmMaxspeed.buildSeries(route, listOf(cross, arterial))
        org.junit.Assert.assertEquals(45, s!!.limitsMph[0])
    }
}

class SpeedLimitMergeTest {
    // Route: residential start then long highway stretch north.
    private val route = (0..10).map { LatLng(33.5 + it * 0.01, -112.0) }

    @org.junit.Test fun sparseFirstSourceFilledBySecond() {
        // Mapbox-like: only first segment known (25), highway unknown.
        val sparse = MaxspeedAnnotations.Series(route,
            listOf(25) + List(9) { null })
        // OSM-like: highway 65 known, start unknown.
        val osm = MaxspeedAnnotations.Series(route,
            listOf(null) + List(9) { 65 })
        val merged = MaxspeedAnnotations.mergeOntoRoute(route, listOf(sparse, osm))!!
        org.junit.Assert.assertEquals(25, merged.limitsMph[0])
        org.junit.Assert.assertEquals(65, merged.limitsMph[5])
        org.junit.Assert.assertTrue(merged.isComplete)
        // Highway position now resolves instead of "--".
        org.junit.Assert.assertEquals(65,
            MaxspeedAnnotations.limitAt(merged, 33.555, -112.0))
    }

    @org.junit.Test fun earlierSourceWinsPerSegment() {
        val a = MaxspeedAnnotations.Series(route, List(10) { 45 })
        val b = MaxspeedAnnotations.Series(route, List(10) { 65 })
        val merged = MaxspeedAnnotations.mergeOntoRoute(route, listOf(a, b))!!
        org.junit.Assert.assertTrue(merged.limitsMph.all { it == 45 })
    }

    @org.junit.Test fun coverageIsDistanceWeighted() {
        // 1 of 10 equal segments known = 10% coverage, incomplete.
        val s = MaxspeedAnnotations.Series(route,
            listOf(25) + List(9) { null })
        org.junit.Assert.assertEquals(0.1, s.knownCoverage, 0.01)
        org.junit.Assert.assertFalse(s.isComplete)
    }

    @org.junit.Test fun mergeNullWhenNoSourceKnowsRoute() {
        val far = MaxspeedAnnotations.Series(
            listOf(LatLng(34.5, -111.0), LatLng(34.51, -111.0)), listOf(65))
        org.junit.Assert.assertNull(
            MaxspeedAnnotations.mergeOntoRoute(route, listOf(far)))
    }
}

class SpeedLimitMergeR1Test {
    @org.junit.Test fun nonUniformCoverageDistanceWeighted() {
        // 9 tiny known segments + 1 long unknown highway segment:
        // count coverage 90% but distance coverage far lower.
        val pts = ArrayList<LatLng>()
        for (i in 0..9) pts.add(LatLng(33.5 + i * 0.0001, -112.0))
        pts.add(LatLng(33.6, -112.0))
        val s = MaxspeedAnnotations.Series(pts, List(9) { 25 } + listOf(null))
        org.junit.Assert.assertTrue(s.knownCoverage < 0.1)
        org.junit.Assert.assertFalse(s.isComplete)
    }
    @org.junit.Test fun crossGeometrySparseSourceMerges() {
        val route = (0..10).map { LatLng(33.5 + it * 0.01, -112.0) }
        // Sparse source: 2 long chords offset slightly east.
        val sparse = MaxspeedAnnotations.Series(
            listOf(LatLng(33.5, -111.9999), LatLng(33.55, -111.9999),
                LatLng(33.6, -111.9999)),
            listOf(65, 65))
        val merged = MaxspeedAnnotations.mergeOntoRoute(route, listOf(sparse))!!
        org.junit.Assert.assertTrue(merged.limitsMph.all { it == 65 })
    }
    @org.junit.Test fun mergedSourceLabel() {
        org.junit.Assert.assertEquals("route",
            SpeedLimitSource.label("mapbox+osm", 65))
        org.junit.Assert.assertEquals("route",
            SpeedLimitSource.label("google+mapbox+osm", 65))
        org.junit.Assert.assertNull(SpeedLimitSource.label("err+1", 65))
        org.junit.Assert.assertNull(SpeedLimitSource.label("+", 65))
    }
}
