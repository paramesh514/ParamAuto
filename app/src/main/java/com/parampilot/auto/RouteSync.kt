package com.parampilot.auto

import org.maplibre.android.geometry.LatLng
import kotlin.math.max

/**
 * Comma-vs-phone route sync (Param, 2026-12-12): when the comma
 * has no Internet and navigation was fed through the phone
 * (phone route / phone-trip), periodically compare the comma's
 * route with the phone's. On mismatch the caller re-posts the
 * phone-trip (resync); if the next check still mismatches, both
 * routes are drawn — phone in its existing blue, comma in
 * [COMMA_ROUTE_COLOR] — with an out-of-sync message.
 *
 * Pure: callers gather state, this decides.
 */
object RouteSync {

    /** How often MainActivity re-checks while phone-fed. */
    const val CHECK_INTERVAL_MS = 30_000L

    /** Display id for the phone route in the dual-route draw, so
     *  it can never collide with a comma route id (both are 0). */
    const val PHONE_ROUTE_DISPLAY_ID = -1001

    /** Phone route: the existing Google-blue. */
    const val PHONE_ROUTE_COLOR = 0xFF4285F4.toInt()
    const val PHONE_ROUTE_CASING = 0xFF174EA6.toInt()

    /** Comma route in the dual draw: magenta — distinct from the
     *  phone blue, the grey alternates and every congestion
     *  colour (amber/orange/red). */
    const val COMMA_ROUTE_COLOR = 0xFFD81B60.toInt()
    const val COMMA_ROUTE_CASING = 0xFF880E4F.toInt()

    /** Route ends / destinations this close are the same place
     *  (matches the phone-trip server's 300 m end rule). */
    const val ENDPOINT_TOLERANCE_M = 300.0

    /** Sampled geometry farther than this from the other route
     *  is a different road, not GPS/decimation jitter. */
    const val GEOMETRY_TOLERANCE_M = 500.0

    enum class Status { IN_SYNC, MISMATCH, NO_COMMA_ROUTE }

    data class Result(val status: Status, val reason: String)

    /**
     * Should a sync check run now? Only while a phone route is
     * feeding a trip the comma cannot route itself: comma
     * connected (there is something to compare/resync with),
     * comma offline or phone-only or a phone-trip was accepted,
     * and the interval has elapsed.
     */
    fun shouldCheck(
        nowMs: Long,
        lastCheckAtMs: Long,
        commaConnected: Boolean,
        commaNetwork: String?,
        commaLink: String?,
        isPhoneOnlyNav: Boolean,
        phoneTripFed: Boolean,
        hasPhoneRoute: Boolean,
        hasDestination: Boolean
    ): Boolean {
        if (!commaConnected || !hasPhoneRoute || !hasDestination) return false
        val phoneFed = isPhoneOnlyNav || phoneTripFed ||
            ConnectivityMatrix.isCommaOffline(commaLink, commaNetwork)
        if (!phoneFed) return false
        return lastCheckAtMs <= 0L || nowMs - lastCheckAtMs >= CHECK_INTERVAL_MS
    }

    /**
     * Compare the phone route with the comma's selected route.
     * Destination and route-end are strict; totals use a wide
     * relative band (providers round differently, and the comma
     * may report remaining vs the phone's total late in a trip);
     * sampled geometry catches a genuinely different road with
     * similar totals. The route START is not compared: the
     * comma trims its polyline to remaining progress while the
     * phone keeps the full route, so starts legitimately differ.
     */
    fun compare(
        phoneRoute: RouteOption,
        phoneDestination: NavDestination?,
        commaRoute: RouteOption?,
        commaDestination: NavDestination?
    ): Result {
        if (commaRoute == null || commaRoute.points.size < 2) {
            return Result(Status.NO_COMMA_ROUTE, "comma has no route")
        }
        if (phoneDestination != null && commaDestination != null &&
            phoneDestination.hasCoordinates && commaDestination.hasCoordinates
        ) {
            val d = GuidanceMath.haversineM(
                phoneDestination.latitude, phoneDestination.longitude,
                commaDestination.latitude, commaDestination.longitude
            )
            if (d > ENDPOINT_TOLERANCE_M) {
                return Result(
                    Status.MISMATCH,
                    "destination differs by ${d.toInt()}m"
                )
            }
        }
        val phoneEnd = phoneRoute.points.lastOrNull()
        val commaEnd = commaRoute.points.lastOrNull()
        if (phoneEnd != null && commaEnd != null) {
            val d = GuidanceMath.haversineM(
                phoneEnd.latitude, phoneEnd.longitude,
                commaEnd.latitude, commaEnd.longitude
            )
            if (d > ENDPOINT_TOLERANCE_M) {
                return Result(Status.MISMATCH, "route end differs by ${d.toInt()}m")
            }
        }
        // Totals: comma reports REMAINING, phone the full route,
        // so comma smaller is trimming, not mismatch. Only a
        // comma total larger than the phone's whole route (past
        // tolerance) is a different/longer route.
        if (phoneRoute.distanceMiles > 0.5 && commaRoute.distanceMiles > 0.5) {
            val diff = commaRoute.distanceMiles - phoneRoute.distanceMiles
            if (diff > max(1.0, phoneRoute.distanceMiles * 0.30)) {
                return Result(
                    Status.MISMATCH,
                    "distance phone ${phoneRoute.distanceMiles}mi vs comma ${commaRoute.distanceMiles}mi"
                )
            }
        }
        if (phoneRoute.durationMin > 5 && commaRoute.durationMin > 5) {
            val diff = commaRoute.durationMin - phoneRoute.durationMin
            if (diff > max(5.0, phoneRoute.durationMin * 0.30)) {
                return Result(
                    Status.MISMATCH,
                    "duration phone ${phoneRoute.durationMin}min vs comma ${commaRoute.durationMin}min"
                )
            }
        }
        val geometryOffM = sampledGeometryDeviationM(phoneRoute.points, commaRoute.points)
        if (geometryOffM > GEOMETRY_TOLERANCE_M) {
            return Result(
                Status.MISMATCH,
                "geometry differs by ${geometryOffM.toInt()}m"
            )
        }
        return Result(Status.IN_SYNC, "routes match")
    }

    /**
     * 75th-percentile distance from sampled COMMA-route points (the
     * remaining/overlapping geometry) to the nearest SEGMENT of
     * the phone polyline. Sampling the comma side means a
     * trimmed comma route mid-trip still lies on the phone's
     * full route; point-to-segment (not vertex) means sparse
     * highway vertices on identical roads read ~0.
     */
    fun sampledGeometryDeviationM(
        phonePoints: List<LatLng>,
        commaPoints: List<LatLng>
    ): Double {
        if (phonePoints.size < 2 || commaPoints.size < 2) return 0.0
        val deviations = listOf(0.0, 0.25, 0.5, 0.75, 1.0).map { fraction ->
            val idx = ((commaPoints.size - 1) * fraction).toInt()
                .coerceIn(0, commaPoints.size - 1)
            pointToPolylineM(commaPoints[idx], phonePoints)
        }.sorted()
        // 75th percentile: one stray point cannot fail it, but a
        // genuinely different road (most samples off) does.
        return deviations[(deviations.size * 3) / 4]
    }

    /** Point-to-segment distance in metres (local equirect). */
    fun pointToPolylineM(p: LatLng, line: List<LatLng>): Double {
        if (line.isEmpty()) return Double.MAX_VALUE
        if (line.size == 1) return GuidanceMath.haversineM(
            p.latitude, p.longitude, line[0].latitude, line[0].longitude
        )
        val latRad = Math.toRadians(p.latitude)
        val kx = 111_320.0 * kotlin.math.cos(latRad)
        val ky = 110_574.0
        fun x(q: LatLng) = (q.longitude - p.longitude) * kx
        fun y(q: LatLng) = (q.latitude - p.latitude) * ky
        var best = Double.MAX_VALUE
        for (i in 0 until line.size - 1) {
            val ax = x(line[i]); val ay = y(line[i])
            val bx = x(line[i + 1]); val by = y(line[i + 1])
            val dx = bx - ax; val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 == 0.0) 0.0 else
                (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
            val cx = ax + t * dx; val cy = ay + t * dy
            val d = kotlin.math.hypot(cx, cy)
            if (d < best) best = d
        }
        return best
    }

    /** Distinct wording when comma has no route at all. */
    fun noCommaRouteMessage(destinationName: String): String =
        "Out of sync: comma has no route to $destinationName — retrying"

    /** The user-facing out-of-sync words, shared phone + car. */
    fun outOfSyncMessage(destinationName: String): String =
        "Out of sync: comma route differs from phone route to " +
            "$destinationName — blue is phone, pink is comma"
}
