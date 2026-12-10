package com.parampilot.auto

import org.json.JSONObject
import java.util.Locale

/**
 * Closed-rlog segment summary model + portal-exact validation
 * (see [RecordingSegments] for the full recordings contract).
 * Split out to keep both files under the 200-300 line rule.
 */
object RecordingSegmentSummary {

    data class Summary(
        val segmentName: String,
        val observedCarSpanSeconds: Double?,
        val estimatedDistanceMeters: Double?,
        val observedLatActiveSeconds: Double?,
        val observedLongActiveSeconds: Double?,
        val carStateGaps: Int,
        val carControlGaps: Int,
        val sampleCoverageComplete: Boolean
    ) {
        /**
         * Human lines for the summary sheet. Null metrics stay
         * "Unavailable" — the comma measured nothing there, and a
         * zero would claim it did.
         */
        fun lines(): List<String> = listOf(
            "Observed span: " + seconds(observedCarSpanSeconds),
            "Estimated distance: " + distance(estimatedDistanceMeters),
            "Lateral active: " + seconds(observedLatActiveSeconds),
            "Longitudinal active: " + seconds(observedLongActiveSeconds),
            "Sample gaps: car state $carStateGaps · " +
                "car control $carControlGaps",
            if (sampleCoverageComplete) {
                "Sample coverage: complete"
            } else {
                "Sample coverage: incomplete — treat the numbers " +
                    "as partial"
            }
        )

        private fun seconds(v: Double?): String =
            if (v == null) "Unavailable"
            else String.format(Locale.US, "%.2f s", v)

        private fun distance(v: Double?): String =
            if (v == null) "Unavailable"
            else String.format(
                Locale.US, "%.1f m (%.2f mi)", v, v / 1609.344
            )
    }

    /**
     * Portal-exact summary validation (recording-data.js
     * validSegmentSummary): any failed check parses to null.
     */
    fun parse(json: JSONObject?, segmentName: String): Summary? {
        if (json == null) return null
        if ((json.opt("schemaVersion") as? Number)?.toDouble() != 1.0) {
            return null
        }
        if (json.opt("source") as? String != "closed_local_rlog") return null
        if (json.opt("segmentName") as? String != segmentName) return null
        val sha = json.opt("sourceSha256") as? String ?: return null
        if (!Regex("^[a-f0-9]{64}$").matches(sha)) return null
        // Metrics were shape-checked below before this is trusted:
        // each is present and either JSON null or a finite number
        // >= 0, so a plain read is exact.
        fun metric(key: String): Double? =
            (json.opt(key) as? Number)?.toDouble()
        for (key in listOf(
            "observedCarSpanSeconds", "estimatedDistanceMeters",
            "observedLatActiveSeconds", "observedLongActiveSeconds"
        )) {
            if (!json.has(key)) return null
            val v = json.opt(key)
            if (v != JSONObject.NULL) {
                val n = (v as? Number)?.toDouble() ?: return null
                if (!n.isFinite() || n < 0.0) return null
            }
        }
        val gaps = json.optJSONObject("gaps") ?: return null
        fun gap(key: String): Int? {
            val n = gaps.opt(key) as? Number ?: return null
            val d = n.toDouble()
            if (!d.isFinite() || d % 1.0 != 0.0 ||
                d < 0.0 || d > Int.MAX_VALUE.toDouble()
            ) return null
            return d.toInt()
        }
        val carStateGaps = gap("carState") ?: return null
        val carControlGaps = gap("carControl") ?: return null
        val coverage = json.opt("sampleCoverageComplete") as? Boolean
            ?: return null
        return Summary(
            segmentName = segmentName,
            observedCarSpanSeconds = metric("observedCarSpanSeconds"),
            estimatedDistanceMeters = metric("estimatedDistanceMeters"),
            observedLatActiveSeconds = metric("observedLatActiveSeconds"),
            observedLongActiveSeconds = metric("observedLongActiveSeconds"),
            carStateGaps = carStateGaps,
            carControlGaps = carControlGaps,
            sampleCoverageComplete = coverage
        )
    }
}
