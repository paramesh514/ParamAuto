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

    /** One source fetch outcome. [definitive] = the source
     *  answered (series, or authoritatively no data for this
     *  route): static data, never re-query on refill — billed
     *  Google/Mapbox APIs must not re-hit every 5 min for a
     *  route they already answered (review r2). Non-definitive
     *  = transport/HTTP/remark error: retry on refill. */
    data class FetchResult(val series: Series?, val definitive: Boolean)

    /** The fetched series: geometry points + per-segment limits (mph, null = unknown). */
    data class Series(val points: List<LatLng>, val limitsMph: List<Int?>) {
        /** Cached once: journaling "--" must not rescan per GPS fix. */
        val knownCount: Int = limitsMph.count { it != null && it > 0 }

        /** Distance-weighted known coverage 0..1. Count alone
         *  lies: dense residential points can make a series look
         *  complete while the long highway segments are unknown
         *  (v96/97 photo: "--" at 71 mph). */
        val knownCoverage: Double = run {
            var known = 0.0; var total = 0.0
            val n = minOf(points.size - 1, limitsMph.size)
            for (i in 0 until n) {
                val len = segLenM(points[i], points[i + 1])
                if (!len.isFinite()) continue
                total += len
                if ((limitsMph[i] ?: 0) > 0) known += len
            }
            if (total > 0.0) known / total else 0.0
        }

        /** Complete enough that no other source need fill gaps. */
        val isComplete: Boolean get() = knownCoverage >= COMPLETE_COVERAGE
    }

    /** Coverage at/above which a series needs no gap filling. */
    const val COMPLETE_COVERAGE = 0.90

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
     * Merge source series onto the displayed route's own
     * segments, earlier sources winning per segment. The old
     * first-non-null-wins chain stopped at a sparse Google/
     * Mapbox series (some known segments) and never asked OSM
     * to fill the unknown highway stretch, so the sign stayed
     * "--" at highway speed. Canonicalising on the displayed
     * route also means limitAt projects on the geometry the
     * driver actually sees. Null when no source knows any
     * segment of this route.
     */
    fun mergeOntoRoute(
        routePoints: List<LatLng>,
        sources: List<Series>
    ): Series? {
        if (routePoints.size < 2 || sources.isEmpty()) return null
        // Grid-index each non-canonical source's segments by
        // stepping ALONG the segment (not filling its bounding
        // box: a long diagonal chord would allocate O(area)
        // cells). Canonical sources (points === routePoints,
        // e.g. OSM series and the already-merged series) take
        // the 1:1 fast path in the loop below, no grid at all.
        val indexes = sources.map { src ->
            if (src.points === routePoints) return@map null
            val grid = HashMap<Long, MutableList<Int>>()
            val n = minOf(src.points.size - 1, src.limitsMph.size)
            for (i in 0 until n) {
                val a = src.points[i]; val b = src.points[i + 1]
                if (a.latitude !in -90.0..90.0 || a.longitude !in -180.0..180.0 ||
                    b.latitude !in -90.0..90.0 || b.longitude !in -180.0..180.0) continue
                val dLat = b.latitude - a.latitude
                val dLng = b.longitude - a.longitude
                // Impossible single road segment (corrupt data):
                // skip rather than step across a continent.
                if (maxOf(kotlin.math.abs(dLat),
                        kotlin.math.abs(dLng)) > 0.5) continue
                val steps = maxOf(1, kotlin.math.ceil(
                    maxOf(kotlin.math.abs(dLat), kotlin.math.abs(dLng)) /
                        (CELL_DEG / 2)).toInt())
                var lastKey = Long.MIN_VALUE
                for (step in 0..steps) {
                    val lat = a.latitude + dLat * step / steps
                    val lng = a.longitude + dLng * step / steps
                    val la = kotlin.math.floor(lat / CELL_DEG).toInt()
                    val ln = kotlin.math.floor(lng / CELL_DEG).toInt()
                    // 75 m match radius < one cell: neighbour ring.
                    for (dla in -1..1) for (dln in -1..1) {
                        val key = ((la + dla).toLong() shl 32) or
                            ((ln + dln).toLong() and 0xffffffffL)
                        if (key == lastKey) continue
                        val cell = grid.getOrPut(key) { ArrayList(2) }
                        if (cell.lastOrNull() != i) cell.add(i)
                    }
                    lastKey = (la.toLong() shl 32) or
                        (ln.toLong() and 0xffffffffL)
                }
            }
            grid
        }
        val limits = ArrayList<Int?>(routePoints.size - 1)
        var any = false
        for (i in 0 until routePoints.size - 1) {
            if (routePoints[i].latitude !in -90.0..90.0 ||
                routePoints[i].longitude !in -180.0..180.0 ||
                routePoints[i + 1].latitude !in -90.0..90.0 ||
                routePoints[i + 1].longitude !in -180.0..180.0) {
                limits.add(null); continue
            }
            val midLat = (routePoints[i].latitude + routePoints[i + 1].latitude) / 2
            val midLng = (routePoints[i].longitude + routePoints[i + 1].longitude) / 2
            var limit: Int? = null
            for ((si, src) in sources.withIndex()) {
                val grid = indexes[si]
                limit = if (grid == null) {
                    // Canonical geometry: segment i is segment i.
                    src.limitsMph.getOrNull(i)?.takeIf { it > 0 }
                } else directLimitIndexed(src, grid, midLat, midLng)
                if (limit != null) break
            }
            if (limit != null) any = true
            limits.add(limit)
        }
        return if (any) Series(routePoints, limits) else null
    }

    private const val CELL_DEG = 0.002

    /** Nearest-segment direct limit via the merge grid index;
     *  same semantics as [directLimitAt] (nearest segment wins,
     *  unknown nearest = null, >75 m = null). */
    private fun directLimitIndexed(
        series: Series, grid: Map<Long, List<Int>>,
        lat: Double, lng: Double
    ): Int? {
        val la = kotlin.math.floor(lat / CELL_DEG).toInt()
        val ln = kotlin.math.floor(lng / CELL_DEG).toInt()
        val candidates = grid[(la.toLong() shl 32) or
            (ln.toLong() and 0xffffffffL)] ?: return null
        val kx = 111139.0 * kotlin.math.cos(Math.toRadians(lat))
        var nearest = -1
        var best = Double.MAX_VALUE
        for (i in candidates) {
            val ax = (series.points[i].longitude - lng) * kx
            val ay = (series.points[i].latitude - lat) * 111139.0
            val bx = (series.points[i + 1].longitude - lng) * kx
            val by = (series.points[i + 1].latitude - lat) * 111139.0
            val dx = bx - ax; val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 <= 0.0) 0.0 else
                (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
            val px = ax + t * dx; val py = ay + t * dy
            val d = px * px + py * py
            if (d < best) { best = d; nearest = i }
        }
        if (nearest < 0 || best > 75.0 * 75.0) return null
        return series.limitsMph[nearest]?.takeIf { it > 0 }
    }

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
