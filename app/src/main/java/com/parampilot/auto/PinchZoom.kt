package com.parampilot.auto

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.pow

/**
 * Shared pinch-zoom policy for phone + car maps (Paramesh
 * 2026-12-14: "add touch controls for zoom in and zoom out
 * pinch in, pinch out").
 *
 * The step is proportional to the gesture: the scale factor in
 * octaves (a doubling pinch is one full zoom level), clamped
 * to ±[MAX_STEP] per event so a fast fling cannot jump the map
 * several levels in one event. Sub-[NOISE] scale factors are
 * finger jitter, not a pinch, and change nothing.
 */
object PinchZoom {

    const val MAX_STEP = 0.5
    const val MIN_ZOOM = 10.0
    const val MAX_ZOOM = 18.0
    const val DEFAULT_ZOOM = 16.0
    const val MIN_ZOOM_DELTA = 0.15

    /**
     * Per-frame scale deltas are tiny (a smooth 1.5x pinch over
     * 1s is ~1.007/frame) and must accumulate, so the deadzone
     * is effectively zero — only exact no-ops are dropped.
     */
    const val NOISE = 0.0001f

    fun isPinch(scaleFactor: Float): Boolean =
        scaleFactor.isFinite() && scaleFactor > 0f && abs(scaleFactor - 1f) > NOISE

    fun step(scaleFactor: Float): Double {
        if (!isPinch(scaleFactor)) return 0.0
        val raw = log2(scaleFactor.toDouble())
        return raw.coerceIn(-MAX_STEP, MAX_STEP)
    }

    /** New zoom after one pinch event, clamped to the map range. */
    fun apply(currentZoom: Double, scaleFactor: Float): Double =
        clamp(clamp(currentZoom) + step(scaleFactor))

    fun clamp(zoom: Double): Double =
        if (zoom.isNaN()) DEFAULT_ZOOM else zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)

    /** Centre drift a pinch focal point may cause, ~120 px at [zoom]. */
    fun allowedDriftMeters(zoom: Double, latitude: Double): Double {
        val mpp = 156543.03 * cos(Math.toRadians(latitude.coerceIn(-85.0, 85.0))) /
            2.0.pow(clamp(zoom))
        return 120.0 * mpp
    }

    /**
     * Phone: a pinch that changed zoom without panning the centre
     * away is a zoom, not a look-around — keep following the
     * vehicle at the new zoom instead of breaking tracking and
     * snapping back to the default zoom seconds later.
     */
    fun isZoomOnlyGesture(
        startZoom: Double,
        endZoom: Double,
        centreMovedMeters: Double,
        latitude: Double = 0.0,
        wasMultiTouch: Boolean = true
    ): Boolean {
        if (!centreMovedMeters.isFinite() || centreMovedMeters < 0.0 ||
            !startZoom.isFinite() || !endZoom.isFinite() || !latitude.isFinite()) return false
        if (centreMovedMeters >= allowedDriftMeters(minOf(startZoom, endZoom), latitude)) return false
        if (abs(endZoom - startZoom) > MIN_ZOOM_DELTA) return true
        // Pinching further at a zoom bound changes nothing but is
        // still a pinch, not a pan — keep following.
        val atBound = (startZoom <= MIN_ZOOM + MIN_ZOOM_DELTA && endZoom <= MIN_ZOOM + 0.01) ||
            (startZoom >= MAX_ZOOM - MIN_ZOOM_DELTA && endZoom >= MAX_ZOOM - 0.01)
        return atBound && wasMultiTouch
    }
}
