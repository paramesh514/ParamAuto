package com.parampilot.auto

/**
 * Business-layer smooth location (Param, 2026-12-12): ONE
 * shared component feeding both phone map and car display.
 * Glitch-filters each fix ([LocationGlitchFilter]); accepted
 * fixes aim the display one glide ahead along heading at
 * current speed (predict between GPS updates); rejected
 * spikes dead-reckon from the displayed position instead of
 * jumping. Surfaces only animate toward [Display].
 */
class SmoothLocationTracker {
    data class Display(
        val latitude: Double,
        val longitude: Double,
        val bearingDeg: Double,
        val accepted: Boolean,
        val glideMs: Long
    )

    private val filter = LocationGlitchFilter()
    private var initialized = false
    private var curLat = 0.0
    private var curLng = 0.0
    private var curBearing = 0.0
    private var lastFixAtMs = 0L

    @Synchronized
    fun onFix(
        lat: Double, lng: Double, bearingDeg: Double,
        speedMs: Double, accuracyM: Double = 0.0, nowMs: Long
    ): Display {
        if (!initialized) {
            if (!filter.accept(lat, lng, accuracyM, speedMs, nowMs)) {
                return Display(lat, lng, bearingDeg, false,
                    MarkerGlide.DEFAULT_GLIDE_MS)
            }
            initialized = true
            curLat = lat; curLng = lng; curBearing = bearingDeg
            lastFixAtMs = nowMs
            return Display(lat, lng, bearingDeg, true,
                MarkerGlide.DEFAULT_GLIDE_MS)
        }
        val intervalMs = if (lastFixAtMs > 0L) nowMs - lastFixAtMs else 0L
        lastFixAtMs = nowMs
        val glideMs = MarkerGlide.durationMs(intervalMs)
        val projM = MarkerGlide.projectionM(speedMs, glideMs)
        val accepted = filter.accept(lat, lng, accuracyM, speedMs, nowMs)
        if (accepted) {
            // GPS bearing is noise at standstill; hold heading.
            if (speedMs >= MarkerGlide.MIN_PROJECT_SPEED_MS) {
                curBearing = bearingDeg
            }
            val (tLat, tLng) = MarkerGlide.project(
                lat, lng, curBearing, projM
            )
            curLat = tLat; curLng = tLng
        } else if (projM > 0.0) {
            val (tLat, tLng) = MarkerGlide.project(
                curLat, curLng, curBearing, projM
            )
            curLat = tLat; curLng = tLng
        }
        return Display(curLat, curLng, curBearing, accepted, glideMs)
    }

    @Synchronized
    fun reset() {
        initialized = false
        lastFixAtMs = 0L
        filter.reset()
    }
}
