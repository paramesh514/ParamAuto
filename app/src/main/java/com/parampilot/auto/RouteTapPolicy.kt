package com.parampilot.auto

import kotlin.math.cos
import kotlin.math.hypot

/**
 * I-56: tap-to-select an alternate route on the car map. Pure
 * geometry: nearest route polyline to the tapped coordinate,
 * within a threshold, excluding the already-active route.
 */
object RouteTapPolicy {
    /** Max tap distance from a route line, meters. */
    const val MAX_TAP_DISTANCE_M = 120.0

    fun nearestAlternate(
        routes: List<RouteOption>,
        activeRouteId: Int,
        tapLat: Double,
        tapLng: Double,
        maxDistanceM: Double = MAX_TAP_DISTANCE_M
    ): RouteOption? {
        var best: RouteOption? = null
        var bestDist = Double.MAX_VALUE
        var activeDist = Double.MAX_VALUE
        for (route in routes) {
            val pts = route.points
            if (pts.size < 2) continue
            for (i in 0 until pts.size - 1) {
                val d = segmentDistanceM(
                    tapLat, tapLng,
                    pts[i].latitude, pts[i].longitude,
                    pts[i + 1].latitude, pts[i + 1].longitude
                )
                if (route.id == activeRouteId) {
                    if (d < activeDist) activeDist = d
                } else if (d < bestDist) {
                    bestDist = d
                    best = route
                }
            }
        }
        return if (bestDist <= maxDistanceM && bestDist < activeDist) best else null
    }

    private fun segmentDistanceM(
        pLat: Double, pLng: Double,
        aLat: Double, aLng: Double,
        bLat: Double, bLng: Double
    ): Double {
        val kx = 111_320.0 * cos(Math.toRadians(pLat))
        val ky = 110_540.0
        val px = (pLng - aLng) * kx
        val py = (pLat - aLat) * ky
        val bx = (bLng - aLng) * kx
        val by = (bLat - aLat) * ky
        val len2 = bx * bx + by * by
        val t = if (len2 == 0.0) 0.0 else ((px * bx + py * by) / len2).coerceIn(0.0, 1.0)
        return hypot(px - t * bx, py - t * by)
    }
}
