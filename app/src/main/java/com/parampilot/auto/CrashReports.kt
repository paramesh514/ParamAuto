package com.parampilot.auto

import org.json.JSONObject
import java.net.URLEncoder

/**
 * Crash reports stored on the comma (Galaxy-parity, gap #21).
 *
 * Contract pinned from the StarPilot server source (origin/testing
 * tip 0850a5c0d, verified 2026-12-05; galaxy/crash_reports.py +
 * galaxy/server.py + galaxy/batch_routes.py, portal validation in
 * galaxy/web/js/crash-reports.js):
 *
 * - GET /api/crash-reports (Galaxy session required) answers
 *   {"schemaVersion": 1, "reports": [{"id": "<opaque token>",
 *    "name": "<file name>", "size": <bytes>, "modifiedAt": <epoch
 *    seconds>}...], "scanIncomplete": bool, "listLimited": bool,
 *    "reportCount": int, "storageBytes": int, "storageIncomplete":
 *    bool} — newest first, at most 200 listed. 503 {"error":
 *    "Crash reports are unavailable"} when the store cannot be
 *    read; a missing crash directory is NOT an error (empty list).
 * - GET /api/crash-reports/<token> answers {"schemaVersion": 1,
 *   "name": ..., "text": ..., "truncated": bool} with the text
 *   capped at 256 KiB server-side. 404 when the report is gone,
 *   409 {"error": "Crash report changed; refresh the list"} when
 *   it changed since the list was read.
 * - POST /api/crash-reports/delete takes exactly {"id": "<token>"}
 *   or exactly {"all": true, "confirmed": true} — any other key
 *   set is a 400. The 200 response is the fresh list merged with
 *   {"more": bool}; the app re-fetches the list after a delete
 *   instead of trusting that merge (the Sentry events pattern).
 *   401 when the Galaxy session is gone, 409 when the report
 *   changed, 503 when the delete could not complete.
 *
 * Validation mirrors the portal's validCrashReports exactly: a
 * payload that fails any check parses to null, and the dialog says
 * the records are unavailable instead of showing a partial list
 * that would read as the truth. The id token is opaque — the app
 * never decodes or constructs one.
 */
object CrashReports {

    const val LIST_PATH = "/api/crash-reports"
    const val DELETE_PATH = "/api/crash-reports/delete"
    const val MAX_LIST = 200

    /** One stored crash report from GET /api/crash-reports. */
    data class Report(
        val id: String,
        val name: String,
        val sizeBytes: Long,
        /** Device-clock mtime, epoch seconds (may be fractional). */
        val modifiedAtSec: Double
    ) {
        /** "Dec 3, 4:12 PM · 12.4 KB" — the device's own timestamps, never adjusted. */
        fun detailLine(): String =
            "${RecordingEntry.formatDate(modifiedAtSec)} · ${RecordingEntry.formatBytes(sizeBytes)}"
    }

    /** The parsed list plus the snapshot's honesty flags. */
    data class Snapshot(
        val reports: List<Report>,
        val scanIncomplete: Boolean,
        val listLimited: Boolean,
        /** Total reports the comma counted (may exceed [reports] when [listLimited]). */
        val reportCount: Int,
        val storageBytes: Long?,
        val storageIncomplete: Boolean
    ) {
        /**
         * "3 reports · 1.2 MB stored"; "Showing 200 of 342 reports"
         * when the list was capped; "At least" prefixes the size
         * when the storage tally itself is incomplete, so no figure
         * silently passes as exact.
         */
        fun headerLine(): String {
            val count = when {
                listLimited || reportCount > reports.size ->
                    "Showing ${reports.size} of $reportCount reports"
                reports.size == 1 -> "1 report"
                else -> "${reports.size} reports"
            }
            val size = storageBytes?.let {
                (if (storageIncomplete) "At least " else "") +
                    "${RecordingEntry.formatBytes(it)} stored"
            }
            return if (size != null) "$count · $size" else count
        }
    }

    /** One report's text from GET /api/crash-reports/<token>. */
    data class Preview(
        val name: String,
        val text: String,
        /** True when the server cut the text at its 256 KiB cap. */
        val truncated: Boolean
    )

    /**
     * Parses a GET /api/crash-reports payload. Null when the
     * payload fails any of the portal's validity checks.
     */
    fun parse(json: JSONObject?): Snapshot? {
        if (json == null) return null
        if (json.optInt("schemaVersion", -1) != 1) return null
        val scanIncomplete = json.opt("scanIncomplete")
        if (scanIncomplete !is Boolean) return null
        val listLimited = json.opt("listLimited")
        if (listLimited !is Boolean) return null
        val reportsJson = json.optJSONArray("reports") ?: return null
        if (reportsJson.length() > MAX_LIST) return null
        val reportCount = if (json.has("reportCount")) {
            val v = json.opt("reportCount")
            if (v !is Number || v.toLong() < 0) return null
            v.toInt()
        } else {
            reportsJson.length()
        }
        val storageBytes = if (json.has("storageBytes")) {
            val v = json.opt("storageBytes")
            if (v !is Number || v.toLong() < 0) return null
            v.toLong()
        } else {
            null
        }
        val storageIncomplete = if (json.has("storageIncomplete")) {
            val v = json.opt("storageIncomplete")
            if (v !is Boolean) return null
            v
        } else {
            false
        }
        val reports = ArrayList<Report>(reportsJson.length())
        for (i in 0 until reportsJson.length()) {
            val item = reportsJson.optJSONObject(i) ?: return null
            val id = item.opt("id")
            if (id !is String || id.isEmpty()) return null
            val name = item.opt("name")
            if (name !is String || name.isEmpty()) return null
            val size = item.opt("size")
            if (size !is Number || !isFinite(size) || size.toDouble() < 0.0) return null
            val modifiedAt = item.opt("modifiedAt")
            if (modifiedAt !is Number || !isFinite(modifiedAt)) return null
            reports.add(
                Report(
                    id = id,
                    name = name,
                    sizeBytes = size.toLong(),
                    modifiedAtSec = modifiedAt.toDouble()
                )
            )
        }
        return Snapshot(
            reports = reports,
            scanIncomplete = scanIncomplete,
            listLimited = listLimited,
            reportCount = reportCount,
            storageBytes = storageBytes,
            storageIncomplete = storageIncomplete
        )
    }

    /**
     * Parses a GET /api/crash-reports/<token> payload, with the
     * portal's check that the previewed name is the listed name —
     * a mismatch means the report changed under the list. Null on
     * any failed check.
     */
    fun parsePreview(json: JSONObject?, expectedName: String): Preview? {
        if (json == null) return null
        if (json.optInt("schemaVersion", -1) != 1) return null
        val name = json.opt("name")
        if (name !is String || name != expectedName) return null
        val text = json.opt("text")
        if (text !is String) return null
        val truncated = json.opt("truncated")
        if (truncated !is Boolean) return null
        return Preview(name = name, text = text, truncated = truncated)
    }

    /** GET path for one report's preview; the token is URL-safe, encoded anyway. */
    fun previewPath(id: String): String =
        "$LIST_PATH/${URLEncoder.encode(id, "UTF-8")}"

    /** The exact POST /api/crash-reports/delete body for one report. */
    fun deletePayload(id: String): JSONObject = JSONObject().apply {
        put("id", id)
    }

    /** The exact POST /api/crash-reports/delete body for all reports. */
    fun deleteAllPayload(): JSONObject = JSONObject().apply {
        put("all", true)
        put("confirmed", true)
    }

    private fun isFinite(v: Number): Boolean = when (v) {
        is Double -> v.isFinite()
        is Float -> v.isFinite()
        else -> true
    }
}
