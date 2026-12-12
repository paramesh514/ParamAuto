package com.parampilot.auto

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/**
 * Layer 2: the comma's live control plots (Galaxy-parity gap #17).
 *
 * Contract pinned from StarPilot testing source (galaxy/server.py
 * GET /api/plots/live + web/js/plots.js validatePlotPayload /
 * appendPlotSample / matchQuality / chartGeometry, 2026-12-11).
 * Parsing mirrors the portal's validator: anything off-contract is
 * rejected whole (null) so the UI shows an error instead of plotting
 * invented values. Missing or stale signals are never plotted as
 * zero — nulls and >1.5 s gaps break the line, like the portal.
 */
object LivePlots {

    const val MAX_POINTS = 240
    const val GAP_MS = 1500L

    val SIGNALS = listOf(
        "desiredLateralAccel", "actualLateralAccel",
        "desiredLongitudinalAccel", "actualLongitudinalAccel",
        "lateralP", "lateralI", "lateralD", "lateralF",
        "longitudinalP", "longitudinalI", "longitudinalF", "speedMps"
    )

    private val SOURCES = mapOf(
        "lateralSource" to setOf("unavailable", "torqueState", "curvature"),
        "longitudinalSource" to setOf("unavailable", "aTarget", "pidSum"),
        "lateralTermsSource" to setOf("unavailable", "torqueState", "pidState"),
        "longitudinalTermsSource" to setOf("unavailable", "controlsState"),
        "speedSource" to setOf("unavailable", "deviceMotion", "carState")
    )

    data class Sample(
        val sessionId: String,
        val state: String,
        val sampleIndex: Long,
        val sampleAgeSeconds: Double?,
        val error: String,
        val bootStabilizing: Boolean,
        val values: Map<String, Double?>?,
        val sources: Map<String, String>,
        val controlsActive: Boolean,
        val lateralControlActive: Boolean,
        val longitudinalControlActive: Boolean,
        val poseFresh: Boolean,
        /** Client observation time; set when appended to history. */
        val atMs: Long = 0L
    ) {
        fun value(key: String): Double? = values?.get(key)
        val isCurrent: Boolean get() = state == "current" && values != null
    }

    private fun optFinite(obj: JSONObject, key: String): Double? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.opt(key) as? Number ?: return Double.NaN
        val d = v.toDouble()
        return if (d.isFinite()) d else Double.NaN
    }

    /** Strict portal-shaped parse; null on any contract violation. */
    fun parse(json: JSONObject?): Sample? {
        if (json == null) return null
        val schema = json.opt("schemaVersion") as? Number ?: return null
        if (schema.toDouble() != 1.0) return null
        val sessionId = json.opt("sessionId") as? String ?: return null
        if (!Regex("^[0-9a-f]{16}$").matches(sessionId)) return null
        val state = json.opt("state") as? String ?: return null
        if (state !in setOf("current", "stale", "unavailable")) return null
        if (!json.has("sampleIndex")) return null
        val sampleIndex = (json.opt("sampleIndex") as? Number)?.toLong() ?: return null
        if (sampleIndex < 0 ||
            (json.opt("sampleIndex") as Number).toDouble() != sampleIndex.toDouble()
        ) return null
        val age: Double? = if (!json.has("sampleAgeSeconds") ||
            json.isNull("sampleAgeSeconds")
        ) {
            null
        } else {
            optFinite(json, "sampleAgeSeconds")?.takeIf { it >= 0 } ?: return null
        }
        if (!json.has("error")) return null
        val error = json.opt("error") as? String ?: return null
        if (error.length > 80) return null
        if (!json.has("bootStabilizing")) return null
        val bootStabilizing = json.opt("bootStabilizing") as? Boolean ?: return null
        val rawValues = if (json.has("values") && !json.isNull("values")) {
            json.optJSONObject("values") ?: return null
        } else {
            null
        }
        if (state != "current") {
            if (rawValues != null) return null
            return Sample(
                sessionId, state, sampleIndex, age, error, bootStabilizing,
                null, emptyMap(), false, false, false, false
            )
        }
        if (rawValues == null || age == null || age > 1.5) return null
        if (rawValues.opt("controlsFresh") != true) return null
        fun bool(key: String): Boolean? = rawValues.opt(key) as? Boolean
        val poseFresh = bool("poseFresh") ?: return null
        val controlsActive = bool("controlsActive") ?: return null
        val lateralActive = bool("lateralControlActive") ?: return null
        val longitudinalActive = bool("longitudinalControlActive") ?: return null
        val values = LinkedHashMap<String, Double?>()
        for (key in SIGNALS) {
            if (!rawValues.has(key)) return null
            val v = optFinite(rawValues, key)
            if (v != null && v.isNaN()) return null
            values[key] = v
        }
        val sources = LinkedHashMap<String, String>()
        for ((key, allowed) in SOURCES) {
            val v = rawValues.opt(key) as? String ?: return null
            if (v !in allowed) return null
            sources[key] = v
        }
        if (sources["lateralSource"] == "unavailable" &&
            (values["desiredLateralAccel"] != null ||
                values["actualLateralAccel"] != null)
        ) return null
        if (sources["longitudinalSource"] == "unavailable" &&
            values["desiredLongitudinalAccel"] != null
        ) return null
        if (!poseFresh && values["actualLongitudinalAccel"] != null) return null
        if (sources["speedSource"] == "unavailable" &&
            values["speedMps"] != null
        ) return null
        return Sample(
            sessionId, state, sampleIndex, age, error, bootStabilizing,
            values, sources, controlsActive, lateralActive,
            longitudinalActive, poseFresh
        )
    }

    /**
     * Portal appendPlotSample: only current samples enter history; a
     * new session or a regressed index clears it; a duplicate index
     * is ignored; history is capped at [MAX_POINTS].
     */
    fun append(history: List<Sample>, sample: Sample, observedAtMs: Long): List<Sample> {
        if (!sample.isCurrent) return history
        var base = history
        val last = base.lastOrNull()
        if (last != null && last.sessionId != sample.sessionId) base = emptyList()
        val lastIndex = base.lastOrNull()?.sampleIndex ?: 0L
        if (base.isNotEmpty() && sample.sampleIndex == lastIndex) return base
        if (sample.sampleIndex < lastIndex) base = emptyList()
        return (base + sample.copy(atMs = observedAtMs)).takeLast(MAX_POINTS)
    }

    data class Match(val label: String, val detail: String)

    /**
     * Portal matchQuality: robust desired-vs-actual error over the
     * last 30 s of active driving samples. Diagnostic only.
     */
    fun matchQuality(
        history: List<Sample>,
        desired: String,
        actual: String,
        lateral: Boolean
    ): Match {
        val latest = history.lastOrNull()?.atMs ?: return Match("N/A", "Waiting for data")
        val minSpeed = if (lateral) 0.5 else 0.0
        val minDemand = if (lateral) 0.008 else 0.05
        val great = if (lateral) 0.15 else 0.32
        val good = if (lateral) 0.30 else 0.52
        val fair = if (lateral) 0.50 else 0.78
        val warnError = if (lateral) null else 0.52
        val severeError = if (lateral) null else 0.90
        val errors = history.filter { s ->
            val active = if (lateral) s.lateralControlActive
            else s.longitudinalControlActive
            val d = s.value(desired)
            val a = s.value(actual)
            s.atMs >= latest - 30_000 && active && d != null && a != null &&
                (s.value("speedMps") ?: 0.0) >= minSpeed &&
                max(abs(d), abs(a)) >= minDemand
        }.map { abs(it.value(desired)!! - it.value(actual)!!) }.sorted()
        if (errors.size < 8) {
            return Match("N/A", "${errors.size} of 8 valid driving samples")
        }
        fun percentile(p: Double): Double {
            val i = (errors.size - 1) * p
            val lo = floor(i).toInt()
            return errors[lo] + (errors[ceil(i).toInt()] - errors[lo]) * (i - lo)
        }
        val value = 0.7 * percentile(0.5) + 0.3 * percentile(0.9)
        val warnFraction = if (warnError == null) 0.0
        else errors.count { it > warnError }.toDouble() / errors.size
        val severeFraction = if (severeError == null) 0.0
        else errors.count { it > severeError }.toDouble() / errors.size
        fun pass(limit: Double, maxWarn: Double, maxSevere: Double) =
            value <= limit && warnFraction <= maxWarn && severeFraction <= maxSevere
        val label = when {
            pass(great, 0.18, 0.05) -> "Great"
            pass(good, 0.34, 0.12) -> "Good"
            pass(fair, 0.55, 0.24) -> "Fair"
            else -> "Poor"
        }
        return Match(
            label,
            "${errors.size} samples / 30 s · robust error " +
                String.format(java.util.Locale.US, "%.2f", value) + " m/s²"
        )
    }

    fun sourceLabel(kind: String?): String = when (kind) {
        "torqueState" -> "Steering torque controller"
        "curvature" -> "Curvature × speed² estimate"
        "aTarget" -> "Planner target acceleration"
        "pidSum" -> "PID term sum"
        "pidState" -> "Steering PID"
        "controlsState" -> "Longitudinal controller"
        "deviceMotion" -> "Device motion"
        "carState" -> "Vehicle speed"
        else -> "Unavailable"
    }
}
