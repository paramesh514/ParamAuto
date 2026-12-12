package com.parampilot.auto

import kotlin.math.max
import kotlin.math.min

/**
 * Layer 2: normalized line-chart geometry for the live plots /
 * monitor charts (Galaxy-parity gap #17), ported from the portal's
 * chartGeometry (web/js/plots.js): the y-range always includes
 * zero, x spans the history window, and missing values or time
 * gaps split a series into separate segments — never a line
 * through invented zeros. Isolated single points are emitted as
 * one-point segments (the view draws a dot): over a transport
 * slower than the gap threshold every sample is isolated, and
 * dropping them would blank a live chart. Points are normalized (x, y in 0..1,
 * y up) so the Canvas view stays a thin renderer.
 */
object ChartGeometry {

    /** One plotted point, normalized: x and y in 0..1 (y up). */
    data class Pt(val x: Float, val y: Float)

    data class Geometry(
        /** Per-series line segments; gaps/missing values split them. */
        val segments: List<List<List<Pt>>>,
        val valid: Boolean,
        val top: Double,
        val bottom: Double,
        val zeroY: Float,
        val durationSeconds: Double
    )

    /**
     * Portal chartGeometry, normalized for a Canvas: y-range always
     * includes zero; x spans the history window. [fixedRange] pins
     * the y-range (monitor percents use 0..100).
     */
    fun geometry(
        timesMs: List<Long>,
        series: List<List<Double?>>,
        gapMs: Long = LivePlots.GAP_MS,
        fixedRange: Pair<Double, Double>? = null
    ): Geometry {
        var lo = fixedRange?.first ?: 0.0
        var hi = fixedRange?.second ?: 0.0
        var validSamples = 0
        for (i in timesMs.indices) {
            var has = false
            for (s in series) {
                val v = s.getOrNull(i) ?: continue
                if (!v.isFinite()) continue
                has = true
                if (fixedRange == null) {
                    lo = min(lo, v)
                    hi = max(hi, v)
                }
            }
            if (has) validSamples++
        }
        val span = max(0.01, hi - lo)
        val first = timesMs.firstOrNull() ?: 0L
        val elapsed = max(1L, (timesMs.lastOrNull() ?: first) - first)
        fun y(v: Double) = ((v - lo) / span).toFloat()
        val duration = if (validSamples > 1) {
            max(0.0, ((timesMs.lastOrNull() ?: first) - first) / 1000.0)
        } else {
            0.0
        }
        val segments = series.map { s ->
            val out = mutableListOf<List<Pt>>()
            var points = mutableListOf<Pt>()
            var previousAt: Long? = null
            for (i in timesMs.indices) {
                val at = timesMs[i]
                if (previousAt != null && at - previousAt > gapMs) {
                    if (points.isNotEmpty()) out.add(points)
                    points = mutableListOf()
                }
                previousAt = at
                val v = s.getOrNull(i)
                if (v == null || !v.isFinite()) {
                    if (points.isNotEmpty()) out.add(points)
                    points = mutableListOf()
                    continue
                }
                val x = ((at - first).toDouble() / elapsed).toFloat()
                    .coerceIn(0f, 1f)
                points.add(Pt(x, y(v.coerceIn(lo, hi))))
            }
            if (points.isNotEmpty()) out.add(points)
            out
        }
        return Geometry(segments, validSamples > 0, hi, lo, y(0.0), duration)
    }
}
