package com.parampilot.auto

import org.json.JSONObject
import java.net.URLEncoder

/**
 * Per-segment recording surfaces (Galaxy-parity gap #13).
 *
 * Contract pinned from the StarPilot server source (galaxy/server.py,
 * galaxy/route_inventory.py, galaxy/segment_summary.py,
 * galaxy/drive_history.py delete_segment_videos; portal
 * web/js/recording-data.js + route-workspace.js):
 *
 * - GET /api/recordings/detail?routeId=<id> route.segments[]:
 *   {number, segmentName, files {rlog,qlog,fcamera,dcamera,
 *   ecamera,qcamera: bool}, logBytes {"rlog.zst": bytes, ...},
 *   logFiles [...]}; the route also carries logArchiveAvailable
 *   (bool, added by server.py). Local-only like every recordings
 *   read (403 {"code": "local_only"} through the tunnel).
 * - GET /api/recordings/segment-summary?segmentName=<name>:
 *   {schemaVersion: 1, source: "closed_local_rlog", segmentName,
 *   sourceSha256 (64 hex), observedCarSpanSeconds,
 *   estimatedDistanceMeters, observedLatActiveSeconds,
 *   observedLongActiveSeconds (each number >= 0 or null),
 *   gaps {carState, carControl: int >= 0},
 *   sampleCoverageComplete: bool}. 400 invalid selection,
 *   409 recording changed, 503 summary unavailable.
 * - GET /api/recordings/files/<segmentName>/<filename> streams one
 *   segment log; filename is exactly one of rlog.zst, rlog.bz2,
 *   qlog.zst, qlog.bz2 (400 otherwise, 404 when unavailable).
 * - GET /api/recordings/logs/<routeId> streams the route's log
 *   archive (application/x-tar); 404 when unavailable, in which
 *   case the server itself says to download individual logs.
 * - POST /api/recordings/delete-videos takes exactly
 *   {"segmentName": <name>} (settings-tier session; 409 unless
 *   parked, 404 gone, 409 still recording) and answers
 *   {segmentName, deleted: [camera kinds], freedBytes}. Only the
 *   segment's videos go; its logs stay on the device.
 *
 * This layer only parses what the comma reported. A metric the
 * comma sent as null renders "Unavailable", never a made-up zero,
 * and a summary that fails the portal's own validation parses to
 * null so the caller surfaces an error instead of numbers.
 */
object RecordingSegments {

    /** Portal cap: a route detail lists at most 512 segments. */
    const val MAX_SEGMENTS = 512

    val FILE_KINDS = listOf(
        "rlog", "qlog", "fcamera", "dcamera", "ecamera", "qcamera"
    )
    private val VIDEO_KINDS = listOf("fcamera", "dcamera", "ecamera", "qcamera")
    private val LABELS = mapOf(
        "rlog" to "Full log", "qlog" to "Quick log",
        "fcamera" to "Road video", "dcamera" to "Driver video",
        "ecamera" to "Wide video", "qcamera" to "Quick video"
    )

    /** The only filenames the files endpoint will serve. */
    val LOG_FILENAMES = listOf("rlog.zst", "rlog.bz2", "qlog.zst", "qlog.bz2")

    data class Segment(
        val number: Int,
        val segmentName: String,
        val files: Map<String, Boolean>,
        /** Actual log filename -> bytes, e.g. "rlog.zst" -> 12345. */
        val logBytes: Map<String, Long>,
        /** Log filenames the comma lists as present (logFiles). */
        val logFileNames: List<String> = emptyList()
    ) {
        val hasVideo: Boolean get() = VIDEO_KINDS.any { files[it] == true }

        /** Portal labels for the files this segment actually has. */
        fun presentLabels(): List<String> =
            FILE_KINDS.filter { files[it] == true }.mapNotNull { LABELS[it] }

        /**
         * Downloadable log filenames present, in portal order:
         * the comma's logFiles list, plus any filename it sized
         * in logBytes — a listed log stays downloadable even
         * when its byte count was not reported.
         */
        fun logFiles(): List<String> =
            LOG_FILENAMES.filter { it in logFileNames || it in logBytes }

        /** "Segment 3 · Road video · Quick video · Full log" */
        fun rowLabel(): String {
            val labels = presentLabels()
            return if (labels.isEmpty()) {
                "Segment $number · No files reported"
            } else {
                "Segment $number · " + labels.joinToString(" · ")
            }
        }

        /** "rlog.zst 12.4 MB · qlog.zst 0.8 MB", or null when unreported. */
        fun logSizesLabel(): String? {
            val parts = logFiles().mapNotNull { filename ->
                logBytes[filename]?.let {
                    "$filename ${RecordingEntry.formatBytes(it)}"
                }
            }
            return parts.ifEmpty { null }?.joinToString(" · ")
        }
    }

    /**
     * Segments of one detail route object, sorted by number.
     * Entries without a usable name/number are dropped, never
     * repaired; file flags keep only the six known kinds and log
     * sizes only the four servable filenames with sane values.
     */
    fun parseSegments(routeJson: JSONObject?): List<Segment> {
        val segments = routeJson?.optJSONArray("segments") ?: return emptyList()
        val out = mutableListOf<Segment>()
        val seen = mutableSetOf<Int>()
        for (i in 0 until minOf(segments.length(), MAX_SEGMENTS)) {
            val seg = segments.optJSONObject(i) ?: continue
            // opt() as? String, not optString: Android's org.json
            // coerces JSON null to the literal string "null".
            val name = (seg.opt("segmentName") as? String)?.trim() ?: continue
            val number = seg.opt("number") as? Number ?: continue
            if (name.isEmpty() || '/' in name) continue
            val nd = number.toDouble()
            if (!nd.isFinite() || nd % 1.0 != 0.0 ||
                nd < 0.0 || nd > 999_999.0
            ) continue
            val n = nd.toInt()
            if (!seen.add(n)) continue
            val filesJson = seg.optJSONObject("files")
            val files = FILE_KINDS.associateWith {
                filesJson?.opt(it) as? Boolean ?: false
            }
            val logJson = seg.optJSONObject("logBytes")
            val logBytes = mutableMapOf<String, Long>()
            if (logJson != null) {
                for (filename in LOG_FILENAMES) {
                    val v = logJson.opt(filename) as? Number ?: continue
                    val d = v.toDouble()
                    if (d.isFinite() && d >= 0.0 && d <= 9.0e18) {
                        logBytes[filename] = d.toLong()
                    }
                }
            }
            val logFilesJson = seg.optJSONArray("logFiles")
            val logFileNames = mutableListOf<String>()
            if (logFilesJson != null) {
                for (j in 0 until minOf(logFilesJson.length(), 16)) {
                    val filename = logFilesJson.opt(j) as? String
                        ?: continue
                    if (filename in LOG_FILENAMES &&
                        filename !in logFileNames
                    ) {
                        logFileNames.add(filename)
                    }
                }
            }
            out.add(Segment(n, name, files, logBytes, logFileNames))
        }
        return out.sortedBy { it.number }
    }

    /**
     * True only when the detail route explicitly reports the log
     * archive available; false when it reports it unavailable;
     * null when the field is absent (older comma) — the caller
     * must not offer a download the comma never vouched for.
     */
    fun logArchiveAvailable(routeJson: JSONObject?): Boolean? =
        routeJson?.opt("logArchiveAvailable") as? Boolean

    /** Exact POST /api/recordings/delete-videos body. */
    fun deleteVideosPayload(segmentName: String): JSONObject =
        JSONObject().put("segmentName", segmentName)

    fun segmentSummaryPath(segmentName: String): String =
        "/api/recordings/segment-summary?segmentName=" +
            URLEncoder.encode(segmentName, "UTF-8")

    /** Null when [filename] is not one the endpoint will serve. */
    fun logFilePath(segmentName: String, filename: String): String? {
        if (filename !in LOG_FILENAMES) return null
        return "/api/recordings/files/" +
            encodePathSegment(segmentName) + "/" + filename
    }

    fun logArchivePath(routeId: String): String =
        "/api/recordings/logs/" + encodePathSegment(routeId)

    /**
     * URLEncoder is form encoding (space -> '+'); in a URL path
     * the server's unquote keeps '+' literal, so spaces must be
     * %20. Query strings keep plain URLEncoder.
     */
    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /**
     * The message for a failed recordings call: the server's own
     * error text when it sent one (read via opt() as? String —
     * optString coerces JSON null to "null"), else a truthful
     * rendering of the transport code. -1 is no answer and
     * [SgGalaxyClient.CODE_AMBIGUOUS] means the comma may already
     * have executed the request; neither is an HTTP status.
     */
    fun errorText(json: JSONObject?, code: Int): String {
        val server = (json?.opt("error") as? String)?.trim()
        if (!server.isNullOrEmpty()) return server
        return when (code) {
            -1 -> "no answer from the comma"
            SgGalaxyClient.CODE_AMBIGUOUS ->
                "outcome unknown — the comma may already have " +
                    "done it; refresh to see the actual state"
            else -> "HTTP $code"
        }
    }

    /** Downloads-safe name for one segment log. */
    fun logDownloadFileName(segmentName: String, filename: String): String =
        sanitize(segmentName) + "-" + filename

    /** Downloads-safe name for the route log archive. */
    fun logArchiveFileName(displayName: String): String =
        sanitize(displayName) + "-logs.tar"

    private fun sanitize(name: String): String {
        val cleaned = name
            .replace(Regex("[^A-Za-z0-9._-]+"), "-")
            .trim('-', '.', ' ')
            .take(80)
            .trim('-', '.')
        return cleaned.ifEmpty { "recording" }
    }
}
