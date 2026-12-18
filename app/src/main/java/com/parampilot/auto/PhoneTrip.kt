package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.geometry.LatLng
import kotlin.math.cos
import kotlin.math.hypot

/** StarPilot phone-trip payload: phone sends full route, comma guides offline. */
object PhoneTrip {

    /**
     * Geometry points sent to the comma. Was 4000 by blind stride:
     * ~96 KB of coordinate JSON per push (130 KB base64 over BLE),
     * re-posted on route install, background feed, and every
     * route-sync resync — a sustained radio burst on the comma's
     * shared Bluetooth/Wi-Fi while StarPort streams to the car,
     * which disconnected StarPort on navigation push
     * (2026-12-18). 1000 shape-preserved points (corners survive,
     * straight runs thin out — same ranking StarPilot's own
     * 512-point route preview uses) keeps guidance geometry
     * faithful at a quarter of the bytes; steps are unchanged.
     */
    const val MAX_POINTS = 1000

    /**
     * Indices of the [limit] points that best keep the line's
     * shape (Douglas-Peucker importance ranking, mirroring
     * StarPilot route_engine.simplify): endpoints always survive,
     * then the largest-deviation corners. Pure; unit-tested.
     */
    fun simplifyIndices(points: List<LatLng>, limit: Int = MAX_POINTS): List<Int> {
        val count = points.size
        if (limit <= 0 || count == 0) return emptyList()
        if (limit == 1) return listOf(0)
        if (count <= limit) return points.indices.toList()
        // Local equirectangular metres around the first point.
        val scale = 111_320.0
        var latSum = 0.0
        for (pt in points) latSum += pt.latitude
        val kx = scale * cos(Math.toRadians(latSum / count))
        val x = DoubleArray(count) {
            var dlon = points[it].longitude - points[0].longitude
            if (dlon > 180.0) dlon -= 360.0 else if (dlon < -180.0) dlon += 360.0
            dlon * kx
        }
        val y = DoubleArray(count) { (points[it].latitude - points[0].latitude) * scale }
        val importance = DoubleArray(count)
        importance[0] = Double.POSITIVE_INFINITY
        importance[count - 1] = Double.POSITIVE_INFINITY
        val stack = ArrayDeque<Triple<Int, Int, Double>>()
        stack.addLast(Triple(0, count - 1, Double.POSITIVE_INFINITY))
        while (stack.isNotEmpty()) {
            val (first, last, parentImportance) = stack.removeLast()
            if (last - first < 2) continue
            val dx = x[last] - x[first]
            val dy = y[last] - y[first]
            val length = hypot(dx, dy)
            var split = -1
            var bestSq = 0.0
            val lengthSq = length * length
            for (i in first + 1 until last) {
                val deviationSq = if (length < 1e-9) {
                    val ex = x[i] - x[first]; val ey = y[i] - y[first]
                    ex * ex + ey * ey
                } else {
                    val fraction = (((x[i] - x[first]) * dx + (y[i] - y[first]) * dy) /
                        lengthSq).coerceIn(0.0, 1.0)
                    val ex = x[i] - (x[first] + fraction * dx)
                    val ey = y[i] - (y[first] + fraction * dy)
                    ex * ex + ey * ey
                }
                if (deviationSq > bestSq) {
                    bestSq = deviationSq
                    split = i
                }
            }
            if (split < 0) continue
            // Cap by parent so a child corner never outranks the
            // split that revealed it (DP tree cut stays connected).
            val best = minOf(kotlin.math.sqrt(bestSq), parentImportance)
            importance[split] = best
            stack.addLast(Triple(first, split, best))
            stack.addLast(Triple(split, last, best))
        }
        return points.indices
            .sortedByDescending { importance[it] }
            .take(limit)
            .sorted()
    }

    fun payload(route: RouteOption, dest: NavDestination, revision: String?): JSONObject {
        val coords = JSONArray()
        // Cap size (256 KB server limit): shape-preserved simplify
        // to <=MAX_POINTS, round to 6dp, append destination so
        // route end == dest.
        val pts = route.points
        for (i in simplifyIndices(pts)) {
            val pt = pts[i]
            coords.put(JSONArray()
                .put(Math.round(pt.longitude * 1e6) / 1e6)
                .put(Math.round(pt.latitude * 1e6) / 1e6))
        }
        coords.put(JSONArray().put(dest.longitude).put(dest.latitude))
        val steps = JSONArray()
        val srcSteps = route.steps.ifEmpty {
            listOf(RouteStep(distanceM = route.distanceMiles * 1609.344,
                durationSec = route.durationMin * 60.0, instruction = dest.name))
        }
        srcSteps.forEach { s ->
            steps.put(JSONObject()
                .put("distance", s.distanceM)
                .put("duration", s.durationSec)
                .put("maneuver", JSONObject()
                    .put("type", s.maneuverType.ifBlank { "turn" })
                    .put("modifier", s.maneuverModifier.ifBlank { "straight" })
                    .put("instruction", s.instruction.ifBlank { s.street })))
        }
        val routeJson = JSONObject()
            .put("geometry", JSONObject().put("type", "LineString").put("coordinates", coords))
            .put("legs", JSONArray().put(JSONObject().put("steps", steps)))
            .put("distance", route.distanceMiles * 1609.344)
            .put("duration", route.durationMin * 60.0)
        val body = JSONObject()
            .put("revision", revision ?: "")
            .put("destination", JSONObject()
                .put("name", dest.name)
                .put("latitude", dest.latitude)
                .put("longitude", dest.longitude))
            .put("phoneRoute", JSONObject().put("version", 1).put("route", routeJson))
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "phone-trip payload: points=${pts.size}->${coords.length()} " +
                "steps=${steps.length()}"
        )
        return body
    }
}
