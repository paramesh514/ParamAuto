package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.geometry.LatLng
import kotlin.math.roundToInt

/**
 * Mapbox Directions `annotations=maxspeed` parsing + lookup — the
 * data behind the "Use phone speed limit" toggle.
 *
 * Why this exists: StarPilot's payload carries no speed limit
 * anywhere (source-checked 2026-11-04: the nav status snapshot,
 * the instruction object and /api/plots/live have no limit field,
 * and the comma's route geometry carries no annotations). The
 * comma's own route came from Mapbox Directions, so the phone
 * re-asks Mapbox Directions for the same origin/destination WITH
 * maxspeed annotations and reads the limit for the segment the car
 * is on. The result is labeled source "route" (never "comma").
 *
 * The annotation array aligns with the response geometry's
 * coordinates: entry i is the segment from coordinate i to i+1.
 * Entries are {"speed": n, "unit": "mph"|"km/h"} or
 * {"unknown": true}. Unknown/unparseable entries stay null — a
 * missing limit is shown as no limit, never invented.
 *
 * Pure: JSON in, values out; the network call lives in
 * NavigationManager.
 */
object MaxspeedAnnotations {

    /** The fetched series: geometry points + per-segment limits (mph, null = unknown). */
    data class Series(val points: List<LatLng>, val limitsMph: List<Int?>) {
        /** Cached once: journaling "--" must not rescan per GPS fix. */
        val knownCount: Int = limitsMph.count { it != null }
    }

    /** Parses one leg's `annotation.maxspeed` array into per-segment mph values. */
    fun parseMaxspeed(annotation: JSONArray?): List<Int?> {
        if (annotation == null) return emptyList()
        val out = ArrayList<Int?>(annotation.length())
        for (i in 0 until annotation.length()) {
            out.add(parseEntry(annotation.optJSONObject(i)))
        }
        return out
    }

    private fun parseEntry(entry: JSONObject?): Int? {
        if (entry == null) return null
        if (entry.optBoolean("unknown", false)) return null
        if (!entry.has("speed") || entry.isNull("speed")) return null
        val speed = entry.optDouble("speed", Double.NaN)
        if (speed.isNaN() || speed <= 0.0) return null
        val unit = entry.optString("unit", "mph").lowercase()
        val mph = when {
            unit.contains("km") || unit.contains("kph") -> speed / 1.60934
            else -> speed
        }
        return mph.roundToInt().takeIf { it > 0 }
    }

    /** Parses a full Directions response (routes[0]) into a [Series], or null when it carries none. */
    fun parseDirectionsRoute(route: JSONObject?): Series? {
        if (route == null) return null
        val coords = route.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return null
        if (coords.length() < 2) return null
        val points = ArrayList<LatLng>(coords.length())
        for (i in 0 until coords.length()) {
            val pair = coords.optJSONArray(i) ?: return null
            if (pair.length() < 2) return null
            val lng = pair.optDouble(0, Double.NaN)
            val lat = pair.optDouble(1, Double.NaN)
            if (lat.isNaN() || lng.isNaN()) return null
            points.add(LatLng(lat, lng))
        }
        val legs = route.optJSONArray("legs") ?: return null
        if (legs.length() == 0) return null
        val limits = ArrayList<Int?>()
        for (i in 0 until legs.length()) {
            val leg = legs.optJSONObject(i) ?: continue
            val ann = leg.optJSONObject("annotation")?.optJSONArray("maxspeed")
                ?: leg.optJSONObject("annotations")?.optJSONArray("maxspeed")
            limits.addAll(parseMaxspeed(ann))
        }
        if (limits.isEmpty() || limits.all { it == null }) return null
        return Series(points, limits)
    }

    /** Detailed lookup: limit + segment index + whether fallback was used. */
    data class LimitHit(val mph: Int, val segment: Int, val fallback: Boolean)

    /** Max along-route distance (m) an unknown segment may borrow a
     *  neighbour's limit from. Unbounded borrowing pinned the first
     *  residential 25 mph segment onto the whole trip (2026-12-14). */
    const val FALLBACK_MAX_M = 400.0

    private fun segLenM(a: LatLng, b: LatLng): Double {
        val kx = 111139.0 * kotlin.math.cos(Math.toRadians(a.latitude))
        val dx = (b.longitude - a.longitude) * kx
        val dy = (b.latitude - a.latitude) * 111139.0
        return kotlin.math.hypot(dx, dy)
    }

    fun limitAt(series: Series, lat: Double, lng: Double): Int? =
        limitHitAt(series, lat, lng)?.mph

    /**
     * Limit for the segment the car is on, by projection onto route
     * segments (nearest point was wrong on long segments / parallel
     * streets). Unknown segment: borrow nearest known limit only
     * within [FALLBACK_MAX_M] along the route, else null (no limit
     * shown rather than a stale residential 25).
     */
    fun limitHitAt(series: Series, lat: Double, lng: Double): LimitHit? {
        val points = series.points
        if (points.size < 2 || series.limitsMph.isEmpty()) return null
        val kx = 111139.0 * kotlin.math.cos(Math.toRadians(lat))
        var nearestSeg = 0
        var bestT = 0.0
        var bestSegLen = 0.0
        var best = Double.MAX_VALUE
        val segCount = minOf(points.size - 1, series.limitsMph.size)
        for (i in 0 until segCount) {
            val ax = (points[i].longitude - lng) * kx
            val ay = (points[i].latitude - lat) * 111139.0
            val bx = (points[i + 1].longitude - lng) * kx
            val by = (points[i + 1].latitude - lat) * 111139.0
            val dx = bx - ax; val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 <= 0.0) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
            val px = ax + t * dx; val py = ay + t * dy
            val d = px * px + py * py
            if (d < best) { best = d; nearestSeg = i; bestT = t; bestSegLen = kotlin.math.sqrt(len2) }
        }
        if (best > 75.0 * 75.0) return null // off-route: no limit from old route
        val direct = series.limitsMph[nearestSeg]
        if (direct != null && direct > 0) return LimitHit(direct, nearestSeg, false)
        // Borrow nearest known within FALLBACK_MAX_M along route.
        var distBack = bestT * bestSegLen
        var back: LimitHit? = null
        for (i in nearestSeg - 1 downTo 0) {
            if (distBack > FALLBACK_MAX_M) break
            val lim = series.limitsMph[i]
            if (lim != null && lim > 0) { back = LimitHit(lim, i, true); break }
            distBack += segLenM(points[i], points[i + 1])
        }
        var distFwd = (1.0 - bestT) * bestSegLen
        var fwd: LimitHit? = null
        for (i in nearestSeg + 1 until segCount) {
            if (distFwd > FALLBACK_MAX_M) break
            val lim = series.limitsMph[i]
            if (lim != null && lim > 0) { fwd = LimitHit(lim, i, true); break }
            distFwd += segLenM(points[i], points[i + 1])
        }
        return when {
            back != null && fwd != null -> if (distBack <= distFwd) back else fwd
            else -> back ?: fwd
        }
    }
}
