package com.parampilot.auto

import org.json.JSONObject
import org.maplibre.android.geometry.LatLng
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Route feature markers — traffic signals and stop signs ALONG the
 * active route (Param's ask, 2026-11-10: "Add signals and stop signs
 * to map. On both phone and auto", "Along the route").
 *
 * Source (phone-side; the comma's payloads carry neither —
 * source-checked 2026-11-10: the Galaxy live sample is a fixed
 * allowlist with no sign data, and the comma's vision stop signs
 * exist only as camera-frame pixel boxes with no position):
 * OpenStreetMap nodes via the free Overpass API —
 * highway=traffic_signals and highway=stop (Paramesh,
 * 2026-12-13: no Google/Mapbox billing for this). Static
 * locations only — OSM has no live signal state, so a marker
 * never claims a color. Coverage is community-mapped and
 * patchy: a missing marker never proves there is no sign.
 *
 * Each kind has its OWN Phone Data toggle ("Don't merge
 * settings"): usePhoneSignals / usePhoneStops, both default ON.
 * Toggle off = that kind is never fetched and nothing of it is
 * drawn. One Overpass query serves both kinds when both are on.
 * Markers show ONLY at/near maneuvers (Paramesh, 2026-12-13),
 * never all along the route: the query itself only searches
 * around maneuver points.
 *
 * Pure: JSON in, values out; the network calls live in
 * NavigationManager, the state in NavStateManager, the drawing in
 * MainActivity / CarMapRenderer.
 */
object RouteFeatures {

    enum class Kind { SIGNAL, STOP }

    /** One marker to draw: its kind, its real position, and how far
     *  along the route it sits (for ordering and caps). */
    data class Marker(val kind: Kind, val position: LatLng, val alongRouteM: Double)

    /** A candidate farther than this from every route segment is
     *  not "along the route" (it belongs to a side/cross street). */
    const val CORRIDOR_M = 45.0

    /** Two candidates of the same kind closer than this are the
     *  same junction reported twice (tile overlap / OSM splits). */
    const val MERGE_RADIUS_M = 25.0

    /** Sample spacing along the route (maxspeed sweep). */
    const val SAMPLE_SPACING_M = 300.0

    /** Bounds per-route sample calls on very long routes. */
    const val MAX_SAMPLES = 90

    const val MAX_MARKERS = 400

    private const val METERS_PER_DEG_LAT = 111139.0

    /** Candidates from one Overpass response, split by kind. */
    data class Candidates(val signals: List<LatLng>, val stops: List<LatLng>)

    /**
     * Stop/signal points from one Overpass response: node elements
     * whose tags.highway is "stop" or "traffic_signals". Anything
     * else (ways, untagged nodes, other highway values) is ignored,
     * so a response can never invent a marker kind it did not ask
     * for. Coordinates are lat/lon fields.
     *
     * Null on a failed/partial answer: Overpass returns HTTP 200
     * with a "remark" runtime error (timeout / memory limit) and
     * empty or partial elements when overloaded — that must never
     * be read (or cached for 30 days) as "no markers on this
     * route". A missing elements array is likewise not an answer.
     */
    fun parseOverpass(body: JSONObject): Candidates? {
        val remark = body.optString("remark")
        if (remark.contains("error", ignoreCase = true)) return null
        val elements = body.optJSONArray("elements") ?: return null
        val signals = ArrayList<LatLng>()
        val stops = ArrayList<LatLng>()
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            if (el.optString("type") != "node") continue
            val lat = el.optDouble("lat", Double.NaN)
            val lon = el.optDouble("lon", Double.NaN)
            if (!lat.isFinite() || !lon.isFinite() ||
                lat !in -90.0..90.0 || lon !in -180.0..180.0
            ) continue
            when (el.optJSONObject("tags")?.optString("highway")) {
                "traffic_signals" -> signals.add(LatLng(lat, lon))
                "stop" -> stops.add(LatLng(lat, lon))
            }
        }
        return Candidates(signals, stops)
    }

    /** A marker shows only within this along-route distance of a
     *  maneuver (at the turn, or just before/after it). */
    const val MANEUVER_NEAR_M = 150.0

    /** Maneuver sample cap: bounds one Overpass query's size/cost
     *  (usage policy — one query per route, then cached). */
    const val MAX_MANEUVER_SAMPLES = 250

    /** Heading change at a route vertex that counts as a maneuver
     *  when the route carries no step locations (comma routes). */
    const val MANEUVER_TURN_DEG = 35.0

    /**
     * Maneuver points for a route: the steps' own locations when
     * the provider gave them (phone routes), else significant
     * heading-change vertices of the route geometry (comma
     * routes carry no step locations). The destination is always
     * a maneuver (arrival). Points farther than 100 m from the
     * route line are dropped (bad step data must not pull markers
     * off-route), and near-duplicates merge.
     */
    fun maneuverPoints(
        routePoints: List<LatLng>,
        stepLocations: List<LatLng> = emptyList()
    ): List<LatLng> {
        if (routePoints.size < 2) return emptyList()
        val fromSteps = stepLocations.filter {
            it.latitude.isFinite() && it.longitude.isFinite() &&
                distanceToRouteM(routePoints, it) <= 100.0
        }
        // Only depart/arrive step locations is not a maneuver set:
        // fall back to geometry-derived turns as well. Interior
        // step locations (away from both ends) are a real set.
        val first = routePoints.first()
        val last = routePoints.last()
        val hasInteriorStep = fromSteps.any { pt ->
            GuidanceMath.haversineM(
                pt.latitude, pt.longitude, first.latitude, first.longitude
            ) > MERGE_RADIUS_M &&
                GuidanceMath.haversineM(
                    pt.latitude, pt.longitude, last.latitude, last.longitude
                ) > MERGE_RADIUS_M
        }
        val raw = if (hasInteriorStep) fromSteps
            else fromSteps + derivedTurnPoints(routePoints)
        val dest = routePoints.last().takeIf {
            it.latitude.isFinite() && it.longitude.isFinite()
        }
        val out = ArrayList<LatLng>()
        for (pt in raw + listOfNotNull(dest)) {
            if (out.none {
                    GuidanceMath.haversineM(
                        it.latitude, it.longitude, pt.latitude, pt.longitude
                    ) <= MERGE_RADIUS_M
                }
            ) out.add(pt)
        }
        return out
    }

    private fun derivedTurnPoints(routePoints: List<LatLng>): List<LatLng> {
        // ~25 m lookback/lookahead window: duplicate vertices
        // (segment joins) have no bearing and must not invent a
        // turn, and a curve spread over several vertices still
        // registers its total heading change.
        val cum = DoubleArray(routePoints.size)
        for (i in 1 until routePoints.size) {
            cum[i] = cum[i - 1] + GuidanceMath.haversineM(
                routePoints[i - 1].latitude, routePoints[i - 1].longitude,
                routePoints[i].latitude, routePoints[i].longitude
            )
        }
        val out = ArrayList<LatLng>()
        var lastAlong = -80.0
        for (i in 1 until routePoints.size - 1) {
            var back = i - 1
            while (back > 0 && cum[i] - cum[back] < 25.0) back--
            var fwd = i + 1
            while (fwd < routePoints.size - 1 && cum[fwd] - cum[i] < 25.0) fwd++
            if (cum[i] - cum[back] < 5.0 || cum[fwd] - cum[i] < 5.0) continue
            val inBearing = bearingDeg(routePoints[back], routePoints[i])
            val outBearing = bearingDeg(routePoints[i], routePoints[fwd])
            var turn = kotlin.math.abs(outBearing - inBearing) % 360.0
            if (turn > 180.0) turn = 360.0 - turn
            if (turn >= MANEUVER_TURN_DEG && cum[i] - lastAlong >= 80.0) {
                out.add(routePoints[i])
                lastAlong = cum[i]
            }
        }
        return out
    }

    private fun bearingDeg(a: LatLng, b: LatLng): Double {
        val kx = cos(Math.toRadians(a.latitude))
        val dx = (b.longitude - a.longitude) * kx
        val dy = b.latitude - a.latitude
        return Math.toDegrees(kotlin.math.atan2(dx, dy))
    }

    /** Shortest distance from [p] to the route polyline, meters. */
    fun distanceToRouteM(routePoints: List<LatLng>, p: LatLng): Double {
        var best = Double.MAX_VALUE
        for (i in 1 until routePoints.size) {
            val a = routePoints[i - 1]
            val b = routePoints[i]
            val kx = METERS_PER_DEG_LAT * cos(Math.toRadians(a.latitude))
            val bx = (b.longitude - a.longitude) * kx
            val by = (b.latitude - a.latitude) * METERS_PER_DEG_LAT
            val cx = (p.longitude - a.longitude) * kx
            val cy = (p.latitude - a.latitude) * METERS_PER_DEG_LAT
            val len2 = bx * bx + by * by
            val t = if (len2 <= 0.0) 0.0 else ((cx * bx + cy * by) / len2).coerceIn(0.0, 1.0)
            val dx = cx - t * bx
            val dy = cy - t * by
            best = minOf(best, sqrt(dx * dx + dy * dy))
        }
        return best
    }

    /** Along-route distance of each maneuver point (nearest segment). */
    fun maneuverAlongRouteM(
        routePoints: List<LatLng>,
        maneuverPoints: List<LatLng>
    ): List<Double> {
        if (routePoints.size < 2) return emptyList()
        val cum = DoubleArray(routePoints.size)
        for (i in 1 until routePoints.size) {
            cum[i] = cum[i - 1] + GuidanceMath.haversineM(
                routePoints[i - 1].latitude, routePoints[i - 1].longitude,
                routePoints[i].latitude, routePoints[i].longitude
            )
        }
        return maneuverPoints.map { p ->
            var bestDist = Double.MAX_VALUE
            var bestAlong = 0.0
            for (i in 1 until routePoints.size) {
                val a = routePoints[i - 1]
                val b = routePoints[i]
                val kx = METERS_PER_DEG_LAT * cos(Math.toRadians(a.latitude))
                val bx = (b.longitude - a.longitude) * kx
                val by = (b.latitude - a.latitude) * METERS_PER_DEG_LAT
                val cx = (p.longitude - a.longitude) * kx
                val cy = (p.latitude - a.latitude) * METERS_PER_DEG_LAT
                val len2 = bx * bx + by * by
                val t = if (len2 <= 0.0) 0.0 else ((cx * bx + cy * by) / len2).coerceIn(0.0, 1.0)
                val dx = cx - t * bx
                val dy = cy - t * by
                val d = dx * dx + dy * dy
                if (d < bestDist) {
                    bestDist = d
                    bestAlong = cum[i - 1] + t * (cum[i] - cum[i - 1])
                }
            }
            bestAlong
        }
    }

    /**
     * Only markers at/near a maneuver survive (Paramesh,
     * 2026-12-13: "Show only at maneuver and near maneuver, not
     * all along route").
     */
    fun nearManeuvers(
        markers: List<Marker>,
        maneuverAlongM: List<Double>,
        nearM: Double = MANEUVER_NEAR_M
    ): List<Marker> {
        if (markers.isEmpty() || maneuverAlongM.isEmpty()) return emptyList()
        return markers.filter { m ->
            maneuverAlongM.any { kotlin.math.abs(m.alongRouteM - it) <= nearM }
        }
    }

    /**
     * One Overpass QL query for the wanted kinds around the
     * route's MANEUVER points only, or null when nothing is
     * wanted / no maneuvers. Radius covers [MANEUVER_NEAR_M] plus
     * the route corridor, so every marker [nearManeuvers] could
     * keep is in the candidate net, while [alongRoute] still
     * drops candidates farther than [CORRIDOR_M] from the route
     * line. A single small query (not a whole-route sweep)
     * respects Overpass usage; results are cached per route.
     */
    fun overpassQuery(
        maneuverPoints: List<LatLng>,
        wantSignals: Boolean,
        wantStops: Boolean
    ): String? {
        if (maneuverPoints.isEmpty() || (!wantSignals && !wantStops)) return null
        val samples = if (maneuverPoints.size <= MAX_MANEUVER_SAMPLES) {
            maneuverPoints
        } else {
            // Evenly thin an extreme maneuver count, keeping ends.
            val step = (maneuverPoints.size - 1).toDouble() / (MAX_MANEUVER_SAMPLES - 1)
            (0 until MAX_MANEUVER_SAMPLES).map {
                maneuverPoints[(it * step).roundToInt()]
            }
        }
        val radius = (MANEUVER_NEAR_M + CORRIDOR_M).roundToInt()
        val coords = samples.joinToString(",") {
            String.format(java.util.Locale.US, "%.6f,%.6f", it.latitude, it.longitude)
        }
        // Exact tag equality uses the Overpass tag index (regex
        // matching scans); union when both kinds are wanted.
        val clauses = buildList {
            if (wantSignals) add("node[\"highway\"=\"traffic_signals\"](around:$radius,$coords);")
            if (wantStops) add("node[\"highway\"=\"stop\"](around:$radius,$coords);")
        }.joinToString("")
        return "[out:json][timeout:25];($clauses);out body;"
    }

    /**
     * Evenly spaced sample points along the route for the
     * maxspeed sweep: the first point, one every [spacingM] (widened on long
     * routes so the count stays under [MAX_SAMPLES]), and the last
     * point.
     */
    fun samplePoints(routePoints: List<LatLng>, spacingM: Double = SAMPLE_SPACING_M): List<LatLng> {
        if (routePoints.isEmpty()) return emptyList()
        if (routePoints.size == 1) return listOf(routePoints.first())
        var total = 0.0
        for (i in 1 until routePoints.size) {
            total += GuidanceMath.haversineM(
                routePoints[i - 1].latitude, routePoints[i - 1].longitude,
                routePoints[i].latitude, routePoints[i].longitude
            )
        }
        if (total <= 0.0) return listOf(routePoints.first(), routePoints.last())
        val spacing = maxOf(spacingM, total / MAX_SAMPLES)
        val out = ArrayList<LatLng>()
        out.add(routePoints.first())
        var covered = 0.0
        var nextAt = spacing
        for (i in 1 until routePoints.size) {
            val a = routePoints[i - 1]
            val b = routePoints[i]
            val segLen = GuidanceMath.haversineM(a.latitude, a.longitude, b.latitude, b.longitude)
            if (segLen <= 0.0) continue
            while (covered + segLen >= nextAt) {
                val t = (nextAt - covered) / segLen
                out.add(
                    LatLng(
                        a.latitude + (b.latitude - a.latitude) * t,
                        a.longitude + (b.longitude - a.longitude) * t
                    )
                )
                nextAt += spacing
            }
            covered += segLen
        }
        if (out.last() != routePoints.last()) out.add(routePoints.last())
        return out
    }

    /**
     * A cheap identity for a route's GEOMETRY: total length, point
     * count, and the middle point. Two alternative routes between
     * the same endpoints share the endpoints (and often the point
     * count) but differ in length or middle in practice — the old
     * endpoints+count key could not tell them apart (field report,
     * 2026-11-10: markers were not refetched when an alternative
     * route was selected).
     */
    fun fingerprint(routePoints: List<LatLng>): String {
        if (routePoints.isEmpty()) return "empty"
        var total = 0.0
        for (i in 1 until routePoints.size) {
            total += GuidanceMath.haversineM(
                routePoints[i - 1].latitude, routePoints[i - 1].longitude,
                routePoints[i].latitude, routePoints[i].longitude
            )
        }
        val mid = routePoints[routePoints.size / 2]
        return String.format(
            java.util.Locale.US, "%.4f,%.4f#%d@%d@%.4f,%.4f",
            routePoints.first().latitude, routePoints.first().longitude,
            routePoints.size, total.roundToInt(), mid.latitude, mid.longitude
        )
    }

    /** Max emoji markers baked into one Mapbox static frame (URL budget). */
    const val MAX_STATIC_MARKERS = 24

    /** Twemoji PNGs (72×72) for the AA static-frame markers. */
    private const val EMOJI_BASE =
        "https://cdn.jsdelivr.net/npm/twemoji@14.0.2/assets/72x72"
    const val SIGNAL_EMOJI_URL = "$EMOJI_BASE/1f6a6.png"
    const val STOP_EMOJI_URL = "$EMOJI_BASE/1f6d1.png"

    /** Length budget for the baked overlay segment of the static
     *  URL, so markers alone can never push the request toward
     *  Mapbox's URL limit (the caller also guards the total). */
    const val MAX_STATIC_OVERLAY_CHARS = 2_800

    /** Markers this far behind the vehicle still bake (they can
     *  be inside the pitched viewport's near edge). */
    const val STATIC_BEHIND_GRACE_M = 50.0

    /**
     * Mapbox Static Images emoji overlays for the route feature
     * markers (Param, 2026-11-18: "Convert pins to traffic 🚦 on
     * auto"). On AA the Mapbox base is a static image rendered with
     * bearing + pitch, a projection the canvas cannot reproduce — so
     * the markers are baked into the image request itself, the same
     * mechanism that already bakes the route path, and Mapbox places
     * them in its own projection at any pitch. Mapbox cannot draw an
     * emoji, so each marker is a `url-` overlay: Mapbox fetches the
     * Twemoji PNG (🚦 for signals, 🛑 for stop signs) and composites
     * it at the coordinate. Returns "" when there is nothing to bake.
     *
     * Full-review fix (Gemini H8 / Claude M16): signals and stops
     * are MERGED by along-route distance before the
     * [MAX_STATIC_MARKERS] budget is spent (signals-first meant
     * >= 24 lights showed zero stop signs), and markers behind
     * [aheadFromM] (the vehicle's along-route position) are
     * dropped so the budget goes to markers the driver has yet to
     * reach instead of ones miles behind. Callers that know the
     * vehicle position must pass it — and include a progress
     * bucket in their frame cache key, or a cached frame keeps
     * the old marker window.
     */
    fun staticEmojiOverlay(
        signals: List<Marker>,
        stops: List<Marker>,
        aheadFromM: Double = Double.NEGATIVE_INFINITY
    ): String {
        val floor = if (aheadFromM.isFinite()) {
            aheadFromM - STATIC_BEHIND_GRACE_M
        } else {
            Double.NEGATIVE_INFINITY
        }
        val merged = (signals + stops)
            .filter { it.alongRouteM.isFinite() && it.alongRouteM >= floor }
            .sortedBy { it.alongRouteM }
        val parts = ArrayList<String>()
        var chars = 0
        for (m in merged) {
            if (parts.size >= MAX_STATIC_MARKERS) break
            val part = emojiMarker(
                if (m.kind == Kind.SIGNAL) SIGNAL_EMOJI_URL else STOP_EMOJI_URL,
                m.position
            )
            if (chars + part.length + 1 > MAX_STATIC_OVERLAY_CHARS) break
            chars += part.length + 1
            parts.add(part)
        }
        return parts.joinToString(",")
    }

    private fun emojiMarker(imageUrl: String, p: LatLng): String =
        String.format(
            java.util.Locale.US, "url-%s(%.5f,%.5f)",
            java.net.URLEncoder.encode(imageUrl, "UTF-8"), p.longitude, p.latitude
        )

    /** Identity of a marker set, for static-frame cache keys. */
    fun markerSetKey(signals: List<Marker>, stops: List<Marker>): String {
        fun h(list: List<Marker>): Int {
            var x = list.size
            for (m in list) {
                x = x * 31 + (m.position.latitude * 100000).toInt()
                x = x * 31 + (m.position.longitude * 100000).toInt()
            }
            return x
        }
        return "s${h(signals)}t${h(stops)}"
    }

    /**
     * Whether markers fetched for [markerKey] are stale while
     * [currentKey] is the selected route's key: markers exist and
     * were fetched for a DIFFERENT route geometry. Stale markers are
     * wrong data on the map — they come off immediately, and the
     * fetch for the current route replaces them when it lands
     * (field report, 2026-11-12: traffic signals painted along the
     * alternative route after the navigated route changed).
     */
    fun markersStale(markerKey: String?, currentKey: String, hasMarkers: Boolean): Boolean =
        hasMarkers && markerKey != currentKey

    /**
     * Keeps the candidates that lie along the route (within
     * [corridorM] of some segment), tags each with its along-route
     * distance, sorts by it, and merges duplicates of the same
     * junction. The marker keeps the candidate's OWN coordinates —
     * positions are never snapped or invented.
     */
    fun alongRoute(
        routePoints: List<LatLng>,
        candidates: List<LatLng>,
        kind: Kind,
        corridorM: Double = CORRIDOR_M
    ): List<Marker> {
        if (routePoints.size < 2 || candidates.isEmpty()) return emptyList()
        val cum = DoubleArray(routePoints.size)
        for (i in 1 until routePoints.size) {
            cum[i] = cum[i - 1] + GuidanceMath.haversineM(
                routePoints[i - 1].latitude, routePoints[i - 1].longitude,
                routePoints[i].latitude, routePoints[i].longitude
            )
        }
        val found = ArrayList<Marker>()
        for (c in candidates) {
            var bestDist = Double.MAX_VALUE
            var bestAlong = 0.0
            for (i in 1 until routePoints.size) {
                val a = routePoints[i - 1]
                val b = routePoints[i]
                val kx = METERS_PER_DEG_LAT * cos(Math.toRadians(a.latitude))
                val bx = (b.longitude - a.longitude) * kx
                val by = (b.latitude - a.latitude) * METERS_PER_DEG_LAT
                val cx = (c.longitude - a.longitude) * kx
                val cy = (c.latitude - a.latitude) * METERS_PER_DEG_LAT
                val len2 = bx * bx + by * by
                val t = if (len2 <= 0.0) 0.0 else ((cx * bx + cy * by) / len2).coerceIn(0.0, 1.0)
                val dx = cx - t * bx
                val dy = cy - t * by
                val d = sqrt(dx * dx + dy * dy)
                if (d < bestDist) {
                    bestDist = d
                    bestAlong = cum[i - 1] + t * (cum[i] - cum[i - 1])
                }
            }
            if (bestDist <= corridorM) {
                found.add(Marker(kind, c, bestAlong))
            }
        }
        found.sortBy { it.alongRouteM }
        val out = ArrayList<Marker>()
        for (m in found) {
            val last = out.lastOrNull()
            if (last == null ||
                GuidanceMath.haversineM(
                    last.position.latitude, last.position.longitude,
                    m.position.latitude, m.position.longitude
                ) > MERGE_RADIUS_M
            ) {
                out.add(m)
            }
            if (out.size >= MAX_MARKERS) break
        }
        return out
    }
}
