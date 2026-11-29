package com.parampilot.auto

import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import org.json.JSONObject

/**
 * Drive history & statistics (Galaxy-parity day 5, gap #15).
 *
 * Contract pinned from the StarPilot server source (origin/testing
 * @ c880136da, verified 2026-11-29; the same endpoints exist on
 * origin/stable, so no CommaBranch gate applies):
 *
 * - GET /api/drives/stats?timezone=<IANA> (Galaxy session
 *   required; the only permitted query key is "timezone") answers
 *   DriveStatsOwner.snapshot (galaxy/drive_stats.py):
 *   {"schemaVersion": 1, "isMetric": bool,
 *    "analysis": {"running": bool, "pending": int,
 *      "state": "analyzing"|"waitingParked"|"queued"|"retrying"|
 *      "failed"|"ready", "failed": int, "quarantined": int,
 *      "failures": [{"routeId", "reason", "attempts",
 *      "retryStopped"}], "scanIncomplete": bool},
 *    "totals": {"distanceMeters", "durationSeconds",
 *      "engagedSeconds", "drives", "aolSeconds"|null,
 *      "aolPercent"|null, "aolDurationSeconds", "aolDrives"},
 *    "week": {"days": [{"date": "YYYY-MM-DD",
 *      "distanceMeters"} x 7, Monday-first],
 *      "distanceMeters", "durationSeconds", "engagedPercent"|null,
 *      "drives", "timezone", "aolSeconds"|null,
 *      "aolPercent"|null, "aolDurationSeconds", "aolDrives"},
 *    "lastDrive": <drive record>|null (most recent non-ignored),
 *    "recentDrives": [<drive record> x <= 5, newest first],
 *    "records": [{"id", "label", "value", "unit"}],
 *    "models": [{"name", "distanceMeters", "durationSeconds",
 *      "drives"}],
 *    "coverage": {"scope": "analyzedLocalRoutes", "timezone",
 *      "partialHistory": true, "scanIncomplete", "scanned",
 *      "cachedRoutes", "completeRoutes", "incompleteRoutes",
 *      "ignoredRoutes", "truncated", "cacheCorrupt"}}
 *   A drive record holds routeId, startTime/endTime (epoch
 *   SECONDS, nullable when the route is incomplete),
 *   distanceMeters/durationSeconds/engagedSeconds (nullable when
 *   incomplete), engagedPercent, aolSeconds/aolPercent (both null
 *   when unobserved), model, distractedMoments,
 *   unresponsiveMoments, complete, reason, segmentCount, ignored.
 *   400 {"error": "Invalid timezone"} on a bad zone; 503
 *   {"error": "Driving history is unavailable"} when the store
 *   cannot be read.
 * - POST /api/drives/ignore takes exactly {"routeId": str,
 *   "ignored": bool} (galaxy/server.py) and answers the fresh
 *   snapshot; 400 {"error": "Invalid drive selection"} on a bad
 *   payload or an unknown route, 503 {"error": "Driving history
 *   could not be saved"} when the store cannot be written. There
 *   is no parked gate on this endpoint. The portal re-fetches the
 *   stats after an ignore instead of trusting the POST body, and
 *   this app does the same.
 *
 * Validation mirrors the portal's validDriveStats
 * (galaxy/web/js/drive-stats.js) exactly: a payload that fails
 * any check parses to null, and the dialog says the history is
 * unavailable instead of showing a partial list that would read
 * as the truth. The analysis "state" / "quarantined" / "failures"
 * fields and the "coverage" block are ones the portal does not
 * validate at all; they parse leniently (malformed entries
 * dropped, defaults elsewhere), so a diagnostics quirk can never
 * hide the drives themselves.
 *
 * Units follow the snapshot's isMetric flag: the comma reports
 * its own unit preference, so distances render in km when it
 * says metric and miles otherwise — never a silently converted
 * guess. AOL is "Always On Lateral" (steering assistance
 * independent of cruise control).
 */
object DriveHistory {

    /** One analyzed drive from the stats snapshot. */
    data class DriveRecord(
        val routeId: String,
        val startTimeSec: Double?,
        val endTimeSec: Double?,
        val distanceMeters: Double?,
        val durationSeconds: Double?,
        val engagedSeconds: Double?,
        val engagedPercent: Double?,
        val aolSeconds: Double?,
        val aolPercent: Double?,
        val model: String?,
        val distractedMoments: Int?,
        val unresponsiveMoments: Int?,
        val complete: Boolean,
        val reason: String?,
        val segmentCount: Int,
        val ignored: Boolean
    ) {
        /** "Nov 28, 9:12 AM · 12.4 mi · 26 min · 81% engaged". */
        fun rowLabel(isMetric: Boolean): String {
            val whenText = startTimeSec?.let { RecordingEntry.formatDate(it) }
                ?: endTimeSec?.let { RecordingEntry.formatDate(it) }
                ?: "Date unknown"
            val parts = mutableListOf(whenText)
            distanceMeters?.let { parts.add(formatDistance(it, isMetric)) }
            durationSeconds?.let { parts.add(formatDuration(it)) }
            engagedPercent?.let { parts.add("${formatPercent(it)} engaged") }
            if (!model.isNullOrBlank()) parts.add(model)
            return parts.joinToString(" · ")
        }

        /**
         * Second line: moments + completeness. Incomplete drives
         * name the server's reason ("End of route was not
         * recorded") instead of a bare "incomplete"; ignored
         * drives say so, because the totals exclude them.
         */
        fun detailLine(): String {
            val parts = mutableListOf<String>()
            if (complete) {
                parts.add("Complete")
            } else {
                parts.add(if (reason.isNullOrBlank()) "Incomplete" else "Incomplete — $reason")
            }
            distractedMoments?.let {
                parts.add(if (it == 1) "1 distracted moment" else "$it distracted moments")
            }
            unresponsiveMoments?.let {
                parts.add(if (it == 1) "1 unresponsive moment" else "$it unresponsive moments")
            }
            if (ignored) parts.add("Ignored — excluded from totals")
            parts.add("$segmentCount segments")
            return parts.joinToString(" · ")
        }
    }

    /** One analysis failure from the snapshot's analysis block. */
    data class AnalysisFailure(
        val routeId: String,
        val reason: String,
        val attempts: Int,
        val retryStopped: Boolean
    )

    /** The analysis state block (running / queued / ready / …). */
    data class AnalysisState(
        val running: Boolean,
        val pending: Int,
        val state: String?,
        val failed: Int,
        val quarantined: Int,
        val failures: List<AnalysisFailure>,
        val scanIncomplete: Boolean
    ) {
        /**
         * "Analyzing — 2 drives queued" / "Ready" / "3 failed
         * analyses". Shown only when the state is not plain ready,
         * so a healthy comma shows no noise.
         */
        fun summaryLine(): String? {
            if (state == "ready" && failed == 0 && pending == 0) return null
            val label = when (state) {
                "analyzing" -> "Analyzing drives"
                "waitingParked" -> "Waiting for the car to park"
                "queued" -> "Drives queued for analysis"
                "retrying" -> "Retrying failed analyses"
                "failed" -> "Drive analysis failed"
                "ready" -> "Analysis ready"
                else -> state ?: "Analysis state unknown"
            }
            val parts = mutableListOf(label)
            if (pending > 0) parts.add(if (pending == 1) "1 pending" else "$pending pending")
            if (failed > 0) parts.add(if (failed == 1) "1 failed" else "$failed failed")
            if (quarantined > 0) parts.add("$quarantined quarantined")
            return parts.joinToString(" · ")
        }
    }

    /** All-time totals from the snapshot. */
    data class Totals(
        val distanceMeters: Double?,
        val durationSeconds: Double?,
        val engagedSeconds: Double?,
        val drives: Int,
        val aolSeconds: Double?,
        val aolPercent: Double?,
        val aolDurationSeconds: Double?,
        val aolDrives: Int?
    ) {
        /**
         * "42 drives · 1,234.5 mi · 38 h 12 min · 81% engaged".
         * Any quantity the comma did not report is omitted, never
         * zero-filled: a missing distance is not a 0-mile total.
         */
        fun headerLine(isMetric: Boolean): String {
            val parts = mutableListOf<String>()
            parts.add(if (drives == 1) "1 drive" else "$drives drives")
            distanceMeters?.let { parts.add(formatDistance(it, isMetric)) }
            durationSeconds?.let { parts.add(formatDuration(it)) }
            if (engagedSeconds != null && durationSeconds != null && durationSeconds > 0) {
                parts.add("${formatPercent(100.0 * engagedSeconds / durationSeconds)} engaged")
            }
            return parts.joinToString(" · ")
        }

        /** "Always-on lateral 12% of observed driving" — null when unobserved. */
        fun aolLine(): String? {
            if (aolSeconds == null || aolPercent == null) return null
            val observed = aolDurationSeconds?.let { formatDuration(it) }
            val tail = if (observed != null) " of $observed observed" else ""
            return "Always-on lateral ${formatPercent(aolPercent)}$tail"
        }
    }

    /** One day of the snapshot's Monday-first week. */
    data class WeekDay(val date: String, val distanceMeters: Double?) {
        /** "Mon, Nov 23 · 12.4 mi" (distance omitted when unreported). */
        fun rowLabel(isMetric: Boolean): String {
            val day = formatWeekDate(date)
            return if (distanceMeters != null) {
                "$day · ${formatDistance(distanceMeters, isMetric)}"
            } else {
                day
            }
        }
    }

    /** The snapshot's week block (7 days, Monday-first). */
    data class WeekTotals(
        val days: List<WeekDay>,
        val distanceMeters: Double?,
        val durationSeconds: Double?,
        val engagedPercent: Double?,
        val drives: Int,
        val timezone: String?,
        val aolSeconds: Double?,
        val aolPercent: Double?,
        val aolDurationSeconds: Double?,
        val aolDrives: Int?
    ) {
        /** "This week: 5 drives · 84.2 mi · 2 h 5 min · 79% engaged". */
        fun headerLine(isMetric: Boolean): String {
            val parts = mutableListOf("This week")
            parts.add(if (drives == 1) "1 drive" else "$drives drives")
            distanceMeters?.let { parts.add(formatDistance(it, isMetric)) }
            durationSeconds?.let { parts.add(formatDuration(it)) }
            engagedPercent?.let { parts.add("${formatPercent(it)} engaged") }
            return parts.joinToString(" · ")
        }
    }

    /** One personal best from the snapshot's records list. */
    data class PersonalRecord(
        val id: String,
        val label: String,
        val value: Any?,
        val unit: String?
    ) {
        /**
         * "Longest drive — 12.4 mi". The value renders by its
         * unit ('m' distance, '%' percent, 'days' days, 's'
         * duration, 'drives' count); a null value renders "—",
         * never 0 — the comma has no record yet.
         */
        fun rowLabel(isMetric: Boolean): String {
            val rendered = when {
                value == null -> "—"
                value is Number && unit == "m" -> formatDistance(value.toDouble(), isMetric)
                value is Number && unit == "%" -> formatPercent(value.toDouble())
                value is Number && unit == "days" ->
                    if (value.toInt() == 1) "1 day" else "${value.toInt()} days"
                value is Number && unit == "s" -> formatDuration(value.toDouble())
                value is Number && unit == "drives" ->
                    if (value.toInt() == 1) "1 drive" else "${value.toInt()} drives"
                value is Number -> formatNumber(value.toDouble())
                else -> value.toString()
            }
            return "$label — $rendered"
        }
    }

    /** One driving model's totals from the snapshot. */
    data class ModelTotal(
        val name: String,
        val distanceMeters: Double?,
        val durationSeconds: Double?,
        val drives: Int
    ) {
        /** "StarPilot 7.0.3 — 1,234.5 mi · 38 h 12 min · 42 drives". */
        fun rowLabel(isMetric: Boolean): String {
            val parts = mutableListOf(name)
            distanceMeters?.let { parts.add(formatDistance(it, isMetric)) }
            durationSeconds?.let { parts.add(formatDuration(it)) }
            parts.add(if (drives == 1) "1 drive" else "$drives drives")
            return parts.joinToString(" · ")
        }
    }

    /** The snapshot's coverage block (what the analysis saw). */
    data class Coverage(
        val scope: String,
        val timezone: String,
        val partialHistory: Boolean,
        val scanIncomplete: Boolean,
        val scanned: Boolean,
        val cachedRoutes: Int,
        val completeRoutes: Int,
        val incompleteRoutes: Int,
        val ignoredRoutes: Int,
        val truncated: Boolean,
        val cacheCorrupt: Boolean
    ) {
        /**
         * "Analyzed local routes · 128 cached · 120 complete ·
         * 5 incomplete · 3 ignored". Flags ride along when set:
         * the history is partial by design (only analyzed local
         * routes), and a truncated or corrupt cache is said
         * outright instead of presenting short totals as full.
         */
        fun summaryLine(): String {
            val parts = mutableListOf<String>()
            parts.add("Analyzed local routes")
            parts.add(if (cachedRoutes == 1) "1 cached" else "$cachedRoutes cached")
            parts.add("$completeRoutes complete")
            if (incompleteRoutes > 0) parts.add("$incompleteRoutes incomplete")
            if (ignoredRoutes > 0) parts.add("$ignoredRoutes ignored")
            if (scanIncomplete) parts.add("scan incomplete")
            if (truncated) parts.add("oldest routes dropped")
            if (cacheCorrupt) parts.add("stored history was unreadable")
            if (!scanned) parts.add("no scan yet")
            return parts.joinToString(" · ")
        }
    }

    /** The full GET /api/drives/stats snapshot. */
    data class DriveStats(
        val isMetric: Boolean,
        val analysis: AnalysisState,
        val totals: Totals,
        val week: WeekTotals,
        val lastDrive: DriveRecord?,
        val recentDrives: List<DriveRecord>,
        val records: List<PersonalRecord>,
        val models: List<ModelTotal>,
        val coverage: Coverage?
    )

    private val ROUTE_ID_REGEX = Regex("^[a-zA-Z0-9_+|.-]{1,128}$")
    private val DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val CONTROL_CHARS = Regex("[\\u0000-\\u001f\\u007f]")

    /** A payload that fails any check throws this; parse() maps it to null. */
    private class Invalid : Exception()

    /**
     * Parses a GET /api/drives/stats payload. Null when the
     * payload fails any of the portal's validity checks — a
     * partial history is never presented as the full record.
     * Recent drives keep the server's newest-first order.
     */
    fun parse(json: JSONObject?): DriveStats? {
        if (json == null) return null
        return try {
            parseStrict(json)
        } catch (_: Invalid) {
            null
        }
    }

    private fun parseStrict(json: JSONObject): DriveStats {
        if (json.optInt("schemaVersion", -1) != 1) throw Invalid()
        if (json.opt("isMetric") !is Boolean) throw Invalid()
        val isMetric = json.optBoolean("isMetric")
        val analysisJson = json.optJSONObject("analysis") ?: throw Invalid()
        val totalsJson = json.optJSONObject("totals") ?: throw Invalid()
        val weekJson = json.optJSONObject("week") ?: throw Invalid()
        val recentJson = json.optJSONArray("recentDrives") ?: throw Invalid()
        if (recentJson.length() > 100) throw Invalid()
        val recordsJson = json.optJSONArray("records") ?: throw Invalid()
        if (recordsJson.length() > 24) throw Invalid()
        val modelsJson = json.optJSONArray("models") ?: throw Invalid()
        if (modelsJson.length() > 100) throw Invalid()

        val analysis = parseAnalysis(analysisJson)
        val totals = parseTotals(totalsJson)
        val week = parseWeek(weekJson)
        val lastDrive = if (json.isNull("lastDrive")) null else {
            json.optJSONObject("lastDrive")?.let { parseDrive(it) }
                ?: if (json.has("lastDrive")) throw Invalid() else null
        }
        val seenRoutes = mutableSetOf<String>()
        val recent = ArrayList<DriveRecord>(recentJson.length())
        for (i in 0 until recentJson.length()) {
            val drive = parseDrive(recentJson.optJSONObject(i) ?: throw Invalid())
            if (!seenRoutes.add(drive.routeId)) throw Invalid()
            recent.add(drive)
        }
        val seenRecordIds = mutableSetOf<String>()
        val records = ArrayList<PersonalRecord>(recordsJson.length())
        for (i in 0 until recordsJson.length()) {
            val record = recordsJson.optJSONObject(i) ?: throw Invalid()
            val id = reqText(record, "id", 128)
            val label = reqText(record, "label", 128)
            if (!seenRecordIds.add(id)) throw Invalid()
            val value = when (val v = record.opt("value")) {
                null, JSONObject.NULL -> null
                is Number -> {
                    if (!v.toDouble().isFinite() || v.toDouble() < 0) throw Invalid()
                    v
                }
                is String -> {
                    if (!isText(v, 128)) throw Invalid()
                    v
                }
                else -> throw Invalid()
            }
            val unit = optText(record, "unit", 32)
            records.add(PersonalRecord(id, label, value, unit))
        }
        val seenModels = mutableSetOf<String>()
        val models = ArrayList<ModelTotal>(modelsJson.length())
        for (i in 0 until modelsJson.length()) {
            val model = modelsJson.optJSONObject(i) ?: throw Invalid()
            val name = reqText(model, "name", 128)
            if (!seenModels.add(name)) throw Invalid()
            models.add(
                ModelTotal(
                    name = name,
                    distanceMeters = optNumber(model, "distanceMeters"),
                    durationSeconds = optNumber(model, "durationSeconds"),
                    drives = reqInt(model, "drives")
                )
            )
        }
        val coverage = json.optJSONObject("coverage")?.let { parseCoverage(it) }
        return DriveStats(
            isMetric = isMetric,
            analysis = analysis,
            totals = totals,
            week = week,
            lastDrive = lastDrive,
            recentDrives = recent,
            records = records,
            models = models,
            coverage = coverage
        )
    }

    private fun parseAnalysis(json: JSONObject): AnalysisState {
        if (json.opt("running") !is Boolean) throw Invalid()
        if (json.opt("scanIncomplete") !is Boolean) throw Invalid()
        val failures = ArrayList<AnalysisFailure>()
        val failuresJson = json.optJSONArray("failures")
        if (failuresJson != null) {
            for (i in 0 until failuresJson.length()) {
                val failure = failuresJson.optJSONObject(i) ?: continue
                val routeId = failure.optString("routeId", "")
                val reason = failure.optString("reason", "")
                val attempts = failure.opt("attempts")
                val retryStopped = failure.opt("retryStopped")
                if (routeId.isEmpty() || reason.isEmpty() ||
                    attempts !is Number || attempts.toDouble() % 1.0 != 0.0 ||
                    attempts.toDouble() < 0 || retryStopped !is Boolean
                ) {
                    continue
                }
                failures.add(
                    AnalysisFailure(routeId, reason, attempts.toInt(), retryStopped)
                )
            }
        }
        return AnalysisState(
            running = json.optBoolean("running"),
            pending = reqInt(json, "pending"),
            // The portal does not validate "state" or
            // "quarantined": a non-string state reads as unknown
            // and a malformed count as 0, so a diagnostics quirk
            // never hides the drives.
            state = when (val s = json.opt("state")) {
                null, JSONObject.NULL -> null
                is String -> s
                else -> null
            },
            failed = reqInt(json, "failed"),
            quarantined = when (val q = json.opt("quarantined")) {
                null, JSONObject.NULL -> 0
                is Number -> {
                    val d = q.toDouble()
                    if (d.isFinite() && d >= 0 && d % 1.0 == 0.0 && d <= Int.MAX_VALUE) d.toInt() else 0
                }
                else -> 0
            },
            failures = failures,
            scanIncomplete = json.optBoolean("scanIncomplete")
        )
    }

    private fun parseTotals(json: JSONObject): Totals {
        checkAol(json, aggregate = true)
        return Totals(
            distanceMeters = optNumber(json, "distanceMeters"),
            durationSeconds = optNumber(json, "durationSeconds"),
            engagedSeconds = optNumber(json, "engagedSeconds"),
            drives = reqInt(json, "drives"),
            aolSeconds = optNumber(json, "aolSeconds"),
            aolPercent = optNumber(json, "aolPercent"),
            aolDurationSeconds = optNumber(json, "aolDurationSeconds"),
            aolDrives = optInt(json, "aolDrives")
        )
    }

    private fun parseWeek(json: JSONObject): WeekTotals {
        checkAol(json, aggregate = true)
        val daysJson = json.optJSONArray("days") ?: throw Invalid()
        if (daysJson.length() != 7) throw Invalid()
        val days = ArrayList<WeekDay>(7)
        for (i in 0 until daysJson.length()) {
            val day = daysJson.optJSONObject(i) ?: throw Invalid()
            val date = day.optString("date", "")
            if (!isValidDate(date)) throw Invalid()
            days.add(WeekDay(date, optNumber(day, "distanceMeters")))
        }
        val timezone = optText(json, "timezone", 128)
        return WeekTotals(
            days = days,
            distanceMeters = optNumber(json, "distanceMeters"),
            durationSeconds = optNumber(json, "durationSeconds"),
            engagedPercent = optNumber(json, "engagedPercent")?.also {
                if (it > 100) throw Invalid()
            },
            drives = reqInt(json, "drives"),
            timezone = timezone,
            aolSeconds = optNumber(json, "aolSeconds"),
            aolPercent = optNumber(json, "aolPercent"),
            aolDurationSeconds = optNumber(json, "aolDurationSeconds"),
            aolDrives = optInt(json, "aolDrives")
        )
    }

    private fun parseDrive(json: JSONObject): DriveRecord {
        val routeId = reqText(json, "routeId", 128)
        if (!ROUTE_ID_REGEX.matches(routeId)) throw Invalid()
        checkAol(json, aggregate = false)
        val engagedPercent = optNumber(json, "engagedPercent")?.also {
            if (it > 100) throw Invalid()
        }
        return DriveRecord(
            routeId = routeId,
            startTimeSec = optNumber(json, "startTime"),
            endTimeSec = optNumber(json, "endTime"),
            distanceMeters = optNumber(json, "distanceMeters"),
            durationSeconds = optNumber(json, "durationSeconds"),
            engagedSeconds = optNumber(json, "engagedSeconds"),
            engagedPercent = engagedPercent,
            aolSeconds = optNumber(json, "aolSeconds"),
            aolPercent = optNumber(json, "aolPercent"),
            model = optText(json, "model", 128),
            distractedMoments = optInt(json, "distractedMoments"),
            unresponsiveMoments = optInt(json, "unresponsiveMoments"),
            complete = reqBool(json, "complete"),
            reason = optText(json, "reason", 256),
            segmentCount = reqInt(json, "segmentCount").also {
                if (it > 10000) throw Invalid()
            },
            ignored = reqBool(json, "ignored")
        )
    }

    /**
     * The portal's validAol rule: when neither AOL key is present
     * the block is absent and unchecked; when either is present
     * both must be null-or-number with matching null-ness and
     * aolPercent <= 100, and a non-null aolSeconds must fit inside
     * the observed duration (aolDurationSeconds for aggregates,
     * durationSeconds for a drive) with aolDrives counted for
     * aggregates.
     */
    private fun checkAol(json: JSONObject, aggregate: Boolean) {
        if (!json.has("aolSeconds") && !json.has("aolPercent")) return
        val seconds = optNumber(json, "aolSeconds")
        val percent = optNumber(json, "aolPercent")
        if ((seconds == null) != (percent == null)) throw Invalid()
        if (percent != null && percent > 100) throw Invalid()
        if (seconds != null) {
            val durationKey = if (aggregate) "aolDurationSeconds" else "durationSeconds"
            val duration = optNumber(json, durationKey) ?: throw Invalid()
            if (seconds > duration) throw Invalid()
            if (aggregate) {
                val drives = optInt(json, "aolDrives") ?: throw Invalid()
                val total = reqInt(json, "drives")
                if (drives > total) throw Invalid()
            }
        }
    }

    private fun parseCoverage(json: JSONObject): Coverage {
        return Coverage(
            scope = json.optString("scope", ""),
            timezone = json.optString("timezone", ""),
            partialHistory = json.optBoolean("partialHistory", false),
            scanIncomplete = json.optBoolean("scanIncomplete", false),
            scanned = json.optBoolean("scanned", false),
            cachedRoutes = json.optInt("cachedRoutes", 0).coerceAtLeast(0),
            completeRoutes = json.optInt("completeRoutes", 0).coerceAtLeast(0),
            incompleteRoutes = json.optInt("incompleteRoutes", 0).coerceAtLeast(0),
            ignoredRoutes = json.optInt("ignoredRoutes", 0).coerceAtLeast(0),
            truncated = json.optBoolean("truncated", false),
            cacheCorrupt = json.optBoolean("cacheCorrupt", false)
        )
    }

    /** The exact POST /api/drives/ignore body for one drive. */
    fun ignorePayload(routeId: String, ignored: Boolean): JSONObject = JSONObject().apply {
        put("routeId", routeId)
        put("ignored", ignored)
    }

    /** GET path for the stats snapshot in the phone's timezone. */
    fun statsPath(timezoneId: String): String =
        "/api/drives/stats?timezone=" + URLEncoder.encode(timezoneId, "UTF-8")

    /** POST path for ignoring / including a drive. */
    const val IGNORE_PATH = "/api/drives/ignore"

    /** Miles (1 decimal) or km (1 decimal), per the snapshot's isMetric. */
    fun formatDistance(meters: Double, isMetric: Boolean): String =
        if (isMetric) {
            String.format(Locale.US, "%,.1f km", meters / 1000.0)
        } else {
            String.format(Locale.US, "%,.1f mi", meters * Units.METERS_TO_MILES)
        }

    /** "3 h 12 min" / "26 min" / "<1 min" (same shape as LastDrive). */
    fun formatDuration(seconds: Double): String {
        val totalMin = Math.round(seconds / 60.0).toInt()
        return when {
            totalMin >= 60 -> "${totalMin / 60} h ${totalMin % 60} min"
            totalMin > 0 -> "$totalMin min"
            else -> "<1 min"
        }
    }

    /** "81%" when whole, "81.2%" otherwise — the server rounds to 1 decimal. */
    fun formatPercent(value: Double): String {
        val rounded = Math.round(value * 10.0) / 10.0
        return if (rounded == Math.floor(rounded)) {
            "${rounded.toInt()}%"
        } else {
            String.format(Locale.US, "%.1f%%", rounded)
        }
    }

    private fun formatNumber(value: Double): String =
        String.format(Locale.US, "%,.1f", value)

    /** "Mon, Nov 23" for a snapshot week date (YYYY-MM-DD). */
    fun formatWeekDate(date: String): String {
        return try {
            val parts = date.split("-")
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                set(Calendar.YEAR, parts[0].toInt())
                set(Calendar.MONTH, parts[1].toInt() - 1)
                set(Calendar.DAY_OF_MONTH, parts[2].toInt())
            }
            SimpleDateFormat("EEE, MMM d", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(cal.time)
        } catch (_: Exception) {
            date
        }
    }

    private fun isValidDate(date: String): Boolean {
        if (!DATE_REGEX.matches(date)) return false
        val parts = date.split("-").mapNotNull { it.toIntOrNull() }
        if (parts.size != 3) return false
        val (year, month, day) = parts
        if (month !in 1..12 || day !in 1..31) return false
        val leap = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0
        val daysInMonth = when (month) {
            2 -> if (leap) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }
        return day <= daysInMonth
    }

    private fun isText(value: String, limit: Int): Boolean =
        value.length <= limit && !CONTROL_CHARS.containsMatchIn(value)

    // -- strict field readers: absent/null where the server may omit
    // a value returns null; a present value of the wrong type (or
    // out of range) throws Invalid, failing the whole snapshot.

    private fun optNumber(json: JSONObject, key: String): Double? {
        if (!json.has(key) || json.isNull(key)) return null
        val v = json.opt(key)
        if (v !is Number) throw Invalid()
        val d = v.toDouble()
        if (!d.isFinite() || d < 0) throw Invalid()
        return d
    }

    private fun reqInt(json: JSONObject, key: String): Int {
        val v = json.opt(key) ?: throw Invalid()
        return asInt(v)
    }

    private fun optInt(json: JSONObject, key: String): Int? {
        if (!json.has(key) || json.isNull(key)) return null
        return asInt(json.opt(key))
    }

    private fun asInt(v: Any?): Int {
        if (v !is Number) throw Invalid()
        val d = v.toDouble()
        if (!d.isFinite() || d < 0 || d % 1.0 != 0.0 || d > Int.MAX_VALUE) throw Invalid()
        return d.toInt()
    }

    private fun reqBool(json: JSONObject, key: String): Boolean {
        val v = json.opt(key) ?: throw Invalid()
        if (v !is Boolean) throw Invalid()
        return v
    }

    private fun reqText(json: JSONObject, key: String, limit: Int): String {
        val v = json.opt(key) ?: throw Invalid()
        if (v !is String || !isText(v, limit)) throw Invalid()
        return v
    }

    private fun optText(json: JSONObject, key: String, limit: Int): String? {
        if (!json.has(key) || json.isNull(key)) return null
        val v = json.opt(key)
        if (v !is String || !isText(v, limit)) throw Invalid()
        return v
    }
}
