package com.parampilot.auto

import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Drive history & statistics (Galaxy-parity day 5, gap #15).
 *
 * Contract pinned from the StarPilot server source (origin/testing
 * c880136da, verified 2026-11-29; the same endpoints exist on
 * origin/stable, so no CommaBranch gate applies):
 *
 * - GET /api/drives/stats?timezone=<IANA zone> (Galaxy session
 *   required) answers the analyzed-history snapshot built by
 *   galaxy/drive_stats.py DriveStatsOwner.snapshot:
 *   {"schemaVersion": 1, "isMetric": bool,
 *    "analysis": {"running", "pending", "state", "failed",
 *    "quarantined", "failures": [{"routeId", "reason", "attempts",
 *    "retryStopped"}], "scanIncomplete"},
 *    "totals": {distanceMeters, durationSeconds, engagedSeconds,
 *    drives, aolSeconds, aolPercent, aolDurationSeconds, aolDrives},
 *    "week": {days: [{date, distanceMeters}] x7 Monday-first,
 *    distanceMeters, durationSeconds, engagedPercent, drives,
 *    timezone, aol*}, "lastDrive": <drive>|null,
 *    "recentDrives": [<drive>, ...] (newest first),
 *    "records": [{"id", "label", "value", "unit"}],
 *    "models": [{"name", distanceMeters, durationSeconds, drives}],
 *    "coverage": {"scope": "analyzedLocalRoutes", ...}}.
 *   A drive is {"routeId", "startTime", "endTime",
 *   "distanceMeters", "durationSeconds", "engagedSeconds",
 *   "engagedPercent", "aolSeconds"?, "aolPercent"?, "model",
 *   "distractedMoments", "unresponsiveMoments", "complete",
 *   "reason", "segmentCount", "ignored"} with epoch-second times
 *   and null for anything the recording did not capture.
 *   400 {"error": "Invalid timezone"} for a bad zone;
 *   503 {"error": "Driving history is unavailable"} when the
 *   snapshot cannot be built.
 * - POST /api/drives/ignore with exactly {"routeId", "ignored"}
 *   excludes a drive from (or returns it to) every total, record
 *   and model sum, and answers the fresh snapshot. 400
 *   {"error": "Invalid drive selection"}; 503 {"error": "Driving
 *   history could not be saved"}.
 * - There is NO standalone GET /api/drives/ endpoint: the history
 *   list is the snapshot's recentDrives / lastDrive.
 *
 * Validation mirrors the portal's validDriveStats
 * (galaxy/web/js/drive-stats.js): a payload that fails any check
 * parses to null, and the dialog says the history is unavailable
 * instead of showing partial numbers that would read as the
 * truth. Two deliberate deviations, both forced by how the data
 * is used:
 * - The totals' distance / duration / engaged fields may be
 *   ABSENT (an older or partially analyzed store): they read as
 *   omitted, never zero-filled. Everywhere else presence is
 *   required exactly as the portal requires it.
 * - The analysis failures and the coverage block are parsed
 *   leniently (the portal does not validate them at all): a
 *   malformed failure entry is skipped, never fatal.
 *
 * Formatting honors the snapshot's own isMetric flag — the
 * comma decides the units, the app never overrides them.
 */
object DriveHistory {

    /** One analyzed drive from the snapshot. */
    data class Drive(
        val routeId: String,
        val startTime: Double?,
        val endTime: Double?,
        val distanceMeters: Double?,
        val durationSeconds: Double?,
        val engagedSeconds: Double?,
        val engagedPercent: Double?,
        val aolSeconds: Double?,
        val aolPercent: Double?,
        val model: String?,
        val distractedMoments: Double?,
        val unresponsiveMoments: Double?,
        val complete: Boolean,
        val reason: String?,
        val segmentCount: Int,
        val ignored: Boolean
    ) {
        /**
         * "Nov 29, 9:00 AM · 15.5 mi · 30 min · 83.3% engaged ·
         * StarPilot 7.0.3" — each part appears only when the comma
         * reported it; an unrecorded start reads "Date unknown".
         */
        fun rowLabel(metric: Boolean): String {
            val parts = mutableListOf(
                startTime?.let { RecordingEntry.formatDate(it) } ?: "Date unknown"
            )
            if (distanceMeters != null) parts.add(formatDistance(distanceMeters, metric))
            if (durationSeconds != null) parts.add(formatDuration(durationSeconds))
            if (engagedPercent != null) parts.add("${formatPercent(engagedPercent)} engaged")
            if (model != null) parts.add(model)
            return parts.joinToString(" · ")
        }

        /**
         * "Complete · 0 distracted moments · 0 unresponsive
         * moments · 12 segments"; an incomplete drive leads with
         * its reason, an ignored one says it is out of the totals.
         */
        fun detailLine(): String {
            val parts = mutableListOf<String>()
            if (complete) {
                parts.add("Complete")
            } else {
                parts.add("Incomplete" + (reason?.let { " — $it" } ?: ""))
            }
            if (ignored) parts.add("Ignored — excluded from totals")
            if (distractedMoments != null) {
                parts.add(
                    "${wholeText(distractedMoments)} distracted " +
                        if (distractedMoments == 1.0) "moment" else "moments"
                )
            }
            if (unresponsiveMoments != null) {
                parts.add(
                    "${wholeText(unresponsiveMoments)} unresponsive " +
                        if (unresponsiveMoments == 1.0) "moment" else "moments"
                )
            }
            parts.add("$segmentCount " + if (segmentCount == 1) "segment" else "segments")
            return parts.joinToString(" · ")
        }
    }

    /** All-time sums over complete, non-ignored drives. */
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
        /** "3 drives · 31.1 mi · 2 h 0 min · 83.3% engaged". */
        fun headerLine(metric: Boolean): String = aggregateParts(
            drives, distanceMeters, durationSeconds,
            if (engagedSeconds != null && durationSeconds != null && durationSeconds > 0) {
                engagedSeconds / durationSeconds * 100.0
            } else {
                null
            },
            metric
        ).joinToString(" · ")

        /** The always-on-lateral line, or null when unobserved. */
        fun aolLine(): String? = aolText(aolSeconds, aolPercent, aolDurationSeconds)
    }

    /** One day of the snapshot's Monday-first week. */
    data class WeekDay(
        val date: String,
        val distanceMeters: Double?
    ) {
        /** "Mon, Nov 23 · 3.1 mi". */
        fun rowLabel(metric: Boolean): String {
            val label = formatDayLabel(date)
            return if (distanceMeters != null) {
                "$label · ${formatDistance(distanceMeters, metric)}"
            } else {
                label
            }
        }
    }

    /** The current week's sums and its seven days. */
    data class Week(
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
        /** "This week · 2 drives · 12.4 mi · 1 h 0 min · 80% engaged". */
        fun headerLine(metric: Boolean): String =
            "This week · " + aggregateParts(
                drives, distanceMeters, durationSeconds, engagedPercent, metric
            ).joinToString(" · ")

        /** The always-on-lateral line, or null when unobserved. */
        fun aolLine(): String? = aolText(aolSeconds, aolPercent, aolDurationSeconds)
    }

    /** One personal best; [value] is a Double, a String, or null. */
    data class Record(
        val id: String,
        val label: String,
        val value: Any?,
        val unit: String?
    ) {
        /** "Longest drive — 15.5 mi"; a record not yet set reads "—". */
        fun rowLabel(metric: Boolean): String {
            val rendered = when (val v = value) {
                null -> "—"
                is String -> v
                is Number -> renderValue(v.toDouble(), unit, metric)
                else -> "—"
            }
            return "$label — $rendered"
        }

        private fun renderValue(value: Double, unit: String?, metric: Boolean): String =
            when (unit) {
                "m" -> formatDistance(value, metric)
                "%" -> formatPercent(value)
                "s" -> formatDuration(value)
                "days" -> "${wholeText(value)} " + if (value == 1.0) "day" else "days"
                "drives" -> "${wholeText(value)} " + if (value == 1.0) "drive" else "drives"
                null -> wholeOrDecimal(value)
                else -> "${wholeOrDecimal(value)} $unit"
            }
    }

    /** Per-driving-model sums over complete, non-ignored drives. */
    data class Model(
        val name: String,
        val distanceMeters: Double?,
        val durationSeconds: Double?,
        val drives: Int
    ) {
        /** "StarPilot 7.0.3 · 31.1 mi · 2 h 0 min · 3 drives". */
        fun rowLabel(metric: Boolean): String {
            val parts = mutableListOf(name)
            if (distanceMeters != null) parts.add(formatDistance(distanceMeters, metric))
            if (durationSeconds != null) parts.add(formatDuration(durationSeconds))
            parts.add(if (drives == 1) "1 drive" else "$drives drives")
            return parts.joinToString(" · ")
        }
    }

    /** One drive the analyzer could not process. */
    data class Failure(
        val routeId: String,
        val reason: String,
        val attempts: Int,
        val retryStopped: Boolean
    )

    /** The background analysis state (failures parsed leniently). */
    data class Analysis(
        val running: Boolean,
        val pending: Int,
        val state: String,
        val failed: Int,
        val quarantined: Int,
        val failures: List<Failure>,
        val scanIncomplete: Boolean
    ) {
        /**
         * "Analyzing drives · 2 pending · 1 failed · 1
         * quarantined", or null when there is nothing to report —
         * a quiet analyzer adds no line to the dialog.
         */
        fun summaryLine(): String? {
            val parts = mutableListOf<String>()
            if (running) parts.add("Analyzing drives")
            if (pending > 0) parts.add("$pending pending")
            if (failed > 0) parts.add("$failed failed")
            if (quarantined > 0) parts.add("$quarantined quarantined")
            return if (parts.isEmpty()) null else parts.joinToString(" · ")
        }
    }

    /** What the snapshot covers (parsed leniently). */
    data class Coverage(
        val scope: String,
        val timezone: String?,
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
         * "Analyzed local routes · 3 cached · 2 complete · 1
         * incomplete · 1 ignored", with an honesty clause for each
         * coverage flag the comma raised.
         */
        fun summaryLine(): String {
            val parts = mutableListOf(
                when (scope) {
                    "analyzedLocalRoutes" -> "Analyzed local routes"
                    else -> scope
                }
            )
            parts.add("$cachedRoutes cached")
            parts.add("$completeRoutes complete")
            parts.add("$incompleteRoutes incomplete")
            parts.add("$ignoredRoutes ignored")
            if (scanIncomplete) parts.add("scan incomplete")
            if (truncated) parts.add("oldest routes dropped")
            if (cacheCorrupt) parts.add("stored history was unreadable")
            return parts.joinToString(" · ")
        }
    }

    /** A validated GET /api/drives/stats snapshot. */
    data class Stats(
        val isMetric: Boolean,
        val analysis: Analysis,
        val totals: Totals,
        val week: Week,
        val lastDrive: Drive?,
        val recentDrives: List<Drive>,
        val records: List<Record>,
        val models: List<Model>,
        val coverage: Coverage?
    )

    /** POST path for [ignorePayload]. */
    const val IGNORE_PATH = "/api/drives/ignore"

    private val ROUTE_REGEX = Regex("^[a-zA-Z0-9_+|.-]{1,128}$")
    private val DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private const val MAX_SEGMENTS = 10_000

    /** Cap on collected analysis failures: the failures block is
     *  parsed leniently (never fatal), but it is still bounded like
     *  every other list in the payload — the dialog renders one row
     *  per failure, so an unbounded list from a corrupt or runaway
     *  analysis store could hang the UI. */
    private const val MAX_FAILURES = 100

    /** GET path for the stats snapshot in the phone's timezone. */
    fun statsPath(timezone: String): String =
        "/api/drives/stats?timezone=" + URLEncoder.encode(timezone, "UTF-8")

    /** The exact POST /api/drives/ignore body — no other keys. */
    fun ignorePayload(routeId: String, ignored: Boolean): JSONObject =
        JSONObject().apply {
            put("routeId", routeId)
            put("ignored", ignored)
        }

    /** "2 h 0 min" / "30 min" / "<1 min" (seconds rounded to minutes). */
    fun formatDuration(seconds: Double): String {
        val totalMinutes = Math.round(seconds / 60.0)
        if (totalMinutes <= 0L) return "<1 min"
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return if (hours > 0) "$hours h $minutes min" else "$minutes min"
    }

    /** "83.3%" — whole percents render without a decimal point. */
    fun formatPercent(percent: Double): String =
        if (percent % 1.0 == 0.0) {
            "${percent.toLong()}%"
        } else {
            String.format(Locale.US, "%.1f", percent) + "%"
        }

    /** "31.1 mi" imperial, "50.0 km" metric, always one decimal. */
    fun formatDistance(meters: Double, metric: Boolean): String =
        if (metric) {
            String.format(Locale.US, "%.1f", meters / 1000.0) + " km"
        } else {
            String.format(Locale.US, "%.1f", meters / 1609.344) + " mi"
        }

    /**
     * Parses a GET /api/drives/stats payload. Null when the
     * payload fails any of the portal's validity checks — a
     * partial history is never presented as the whole record.
     */
    fun parse(json: JSONObject?): Stats? {
        if (json == null) return null
        val version = json.opt("schemaVersion")
        if (version !is Number || version.toDouble() != 1.0) return null
        val metric = json.opt("isMetric")
        if (metric !is Boolean) return null
        val analysisJson = json.optJSONObject("analysis") ?: return null
        val totalsJson = json.optJSONObject("totals") ?: return null
        val weekJson = json.optJSONObject("week") ?: return null
        if (!json.has("lastDrive")) return null
        val recentJson = json.optJSONArray("recentDrives") ?: return null
        if (recentJson.length() > 100) return null
        val recordsJson = json.optJSONArray("records") ?: return null
        if (recordsJson.length() > 24) return null
        val modelsJson = json.optJSONArray("models") ?: return null
        if (modelsJson.length() > 100) return null

        val analysis = parseAnalysis(analysisJson) ?: return null
        val totals = parseTotals(totalsJson) ?: return null
        val week = parseWeek(weekJson) ?: return null
        val lastDrive = if (json.isNull("lastDrive")) {
            null
        } else {
            parseDrive(json.optJSONObject("lastDrive")) ?: return null
        }
        val recentDrives = ArrayList<Drive>(recentJson.length())
        val seenRoutes = HashSet<String>()
        for (i in 0 until recentJson.length()) {
            val drive = parseDrive(recentJson.optJSONObject(i)) ?: return null
            if (!seenRoutes.add(drive.routeId)) return null
            recentDrives.add(drive)
        }
        val records = ArrayList<Record>(recordsJson.length())
        val seenRecordIds = HashSet<String>()
        for (i in 0 until recordsJson.length()) {
            val record = parseRecord(recordsJson.optJSONObject(i)) ?: return null
            if (!seenRecordIds.add(record.id)) return null
            records.add(record)
        }
        val models = ArrayList<Model>(modelsJson.length())
        val seenModelNames = HashSet<String>()
        for (i in 0 until modelsJson.length()) {
            val model = parseModel(modelsJson.optJSONObject(i)) ?: return null
            if (!seenModelNames.add(model.name)) return null
            models.add(model)
        }
        return Stats(
            isMetric = metric,
            analysis = analysis,
            totals = totals,
            week = week,
            lastDrive = lastDrive,
            recentDrives = recentDrives,
            records = records,
            models = models,
            coverage = parseCoverage(json.optJSONObject("coverage"))
        )
    }

    private fun parseDrive(obj: JSONObject?): Drive? {
        if (obj == null) return null
        val required = listOf(
            "routeId", "startTime", "endTime", "distanceMeters",
            "durationSeconds", "engagedSeconds", "engagedPercent",
            "model", "distractedMoments", "unresponsiveMoments",
            "reason", "complete", "ignored", "segmentCount"
        )
        if (required.any { !obj.has(it) }) return null
        val routeId = obj.opt("routeId")
        if (routeId !is String || !ROUTE_REGEX.matches(routeId)) return null
        for (key in listOf(
            "startTime", "endTime", "distanceMeters", "durationSeconds",
            "engagedSeconds", "engagedPercent", "distractedMoments",
            "unresponsiveMoments"
        )) {
            if (!isOptionalNumber(obj.opt(key))) return null
        }
        if (!isOptionalText(obj.opt("model"), 128)) return null
        if (!isOptionalText(obj.opt("reason"), 256)) return null
        val complete = obj.opt("complete")
        if (complete !is Boolean) return null
        val ignored = obj.opt("ignored")
        if (ignored !is Boolean) return null
        val segments = obj.opt("segmentCount")
        if (!isSafeInteger(segments) || (segments as Number).toDouble() > MAX_SEGMENTS) {
            return null
        }
        val engagedPercent = numOrNull(obj, "engagedPercent")
        if (engagedPercent != null && engagedPercent > 100.0) return null
        if (!validAol(obj, aggregate = false, drives = 0)) return null
        return Drive(
            routeId = routeId,
            startTime = numOrNull(obj, "startTime"),
            endTime = numOrNull(obj, "endTime"),
            distanceMeters = numOrNull(obj, "distanceMeters"),
            durationSeconds = numOrNull(obj, "durationSeconds"),
            engagedSeconds = numOrNull(obj, "engagedSeconds"),
            engagedPercent = engagedPercent,
            aolSeconds = numOrNull(obj, "aolSeconds"),
            aolPercent = numOrNull(obj, "aolPercent"),
            model = textOrNull(obj, "model"),
            distractedMoments = numOrNull(obj, "distractedMoments"),
            unresponsiveMoments = numOrNull(obj, "unresponsiveMoments"),
            complete = complete,
            reason = textOrNull(obj, "reason"),
            segmentCount = (segments as Number).toInt(),
            ignored = ignored
        )
    }

    private fun parseTotals(obj: JSONObject): Totals? {
        // Absent reads as omitted for these three (see class doc);
        // a present value must still be a valid optional number.
        for (key in listOf("distanceMeters", "durationSeconds", "engagedSeconds")) {
            if (obj.has(key) && !isOptionalNumber(obj.opt(key))) return null
        }
        val drivesRaw = obj.opt("drives")
        if (!isSafeInteger(drivesRaw)) return null
        val drives = (drivesRaw as Number).toInt()
        if (!validAol(obj, aggregate = true, drives = drives)) return null
        return Totals(
            distanceMeters = numOrNull(obj, "distanceMeters"),
            durationSeconds = numOrNull(obj, "durationSeconds"),
            engagedSeconds = numOrNull(obj, "engagedSeconds"),
            drives = drives,
            aolSeconds = numOrNull(obj, "aolSeconds"),
            aolPercent = numOrNull(obj, "aolPercent"),
            aolDurationSeconds = numOrNull(obj, "aolDurationSeconds"),
            aolDrives = intOrNull(obj, "aolDrives")
        )
    }

    private fun parseWeek(obj: JSONObject): Week? {
        for (key in listOf("distanceMeters", "durationSeconds", "engagedPercent")) {
            if (!obj.has(key) || !isOptionalNumber(obj.opt(key))) return null
        }
        val engagedPercent = numOrNull(obj, "engagedPercent")
        if (engagedPercent != null && engagedPercent > 100.0) return null
        val drivesRaw = obj.opt("drives")
        if (!isSafeInteger(drivesRaw)) return null
        val drives = (drivesRaw as Number).toInt()
        if (obj.has("timezone") && !isText(obj.opt("timezone"), 128)) return null
        val daysJson = obj.optJSONArray("days") ?: return null
        if (daysJson.length() != 7) return null
        val days = ArrayList<WeekDay>(7)
        for (i in 0 until daysJson.length()) {
            val day = daysJson.optJSONObject(i) ?: return null
            val date = day.opt("date")
            if (date !is String || !DATE_REGEX.matches(date) || !isRealDate(date)) {
                return null
            }
            if (!day.has("distanceMeters") ||
                !isOptionalNumber(day.opt("distanceMeters"))
            ) {
                return null
            }
            days.add(WeekDay(date, numOrNull(day, "distanceMeters")))
        }
        if (!validAol(obj, aggregate = true, drives = drives)) return null
        return Week(
            days = days,
            distanceMeters = numOrNull(obj, "distanceMeters"),
            durationSeconds = numOrNull(obj, "durationSeconds"),
            engagedPercent = engagedPercent,
            drives = drives,
            timezone = textOrNull(obj, "timezone"),
            aolSeconds = numOrNull(obj, "aolSeconds"),
            aolPercent = numOrNull(obj, "aolPercent"),
            aolDurationSeconds = numOrNull(obj, "aolDurationSeconds"),
            aolDrives = intOrNull(obj, "aolDrives")
        )
    }

    private fun parseRecord(obj: JSONObject?): Record? {
        if (obj == null) return null
        for (key in listOf("id", "label", "value", "unit")) {
            if (!obj.has(key)) return null
        }
        val id = obj.opt("id")
        if (!isText(id, 128)) return null
        val label = obj.opt("label")
        if (!isText(label, 128)) return null
        val rawValue = obj.opt("value")
        val value: Any? = when {
            isJsonNull(rawValue) -> null
            rawValue is Number -> {
                if (!isValidNumber(rawValue)) return null
                rawValue.toDouble()
            }
            rawValue is String -> {
                if (!isText(rawValue, 128)) return null
                rawValue
            }
            else -> return null
        }
        if (!isOptionalText(obj.opt("unit"), 32)) return null
        return Record(
            id = id as String,
            label = label as String,
            value = value,
            unit = textOrNull(obj, "unit")
        )
    }

    private fun parseModel(obj: JSONObject?): Model? {
        if (obj == null) return null
        for (key in listOf("name", "distanceMeters", "durationSeconds", "drives")) {
            if (!obj.has(key)) return null
        }
        val name = obj.opt("name")
        if (!isText(name, 128)) return null
        if (!isOptionalNumber(obj.opt("distanceMeters"))) return null
        if (!isOptionalNumber(obj.opt("durationSeconds"))) return null
        val drivesRaw = obj.opt("drives")
        if (!isSafeInteger(drivesRaw)) return null
        return Model(
            name = name as String,
            distanceMeters = numOrNull(obj, "distanceMeters"),
            durationSeconds = numOrNull(obj, "durationSeconds"),
            drives = (drivesRaw as Number).toInt()
        )
    }

    private fun parseAnalysis(obj: JSONObject): Analysis? {
        val running = obj.opt("running")
        if (running !is Boolean) return null
        val pending = obj.opt("pending")
        if (!isSafeInteger(pending)) return null
        val failed = obj.opt("failed")
        if (!isSafeInteger(failed)) return null
        val scanIncomplete = obj.opt("scanIncomplete")
        if (scanIncomplete !is Boolean) return null
        // state / quarantined / failures are not validated by the
        // portal; read them leniently (see class doc).
        val failures = ArrayList<Failure>()
        val failuresJson = obj.optJSONArray("failures")
        if (failuresJson != null) {
            for (i in 0 until failuresJson.length()) {
                if (failures.size >= MAX_FAILURES) break
                val entry = failuresJson.optJSONObject(i) ?: continue
                val routeId = entry.opt("routeId")
                val reason = entry.opt("reason")
                val attempts = entry.opt("attempts")
                val retryStopped = entry.opt("retryStopped")
                if (routeId !is String || !ROUTE_REGEX.matches(routeId)) continue
                if (reason !is String) continue
                if (!isSafeInteger(attempts)) continue
                if (retryStopped !is Boolean) continue
                failures.add(
                    Failure(
                        routeId, reason,
                        (attempts as Number).toInt(), retryStopped
                    )
                )
            }
        }
        return Analysis(
            running = running,
            pending = (pending as Number).toInt(),
            state = obj.optString("state", ""),
            failed = (failed as Number).toInt(),
            quarantined = intOrNull(obj, "quarantined") ?: 0,
            failures = failures,
            scanIncomplete = scanIncomplete
        )
    }

    private fun parseCoverage(obj: JSONObject?): Coverage? {
        if (obj == null) return null
        return Coverage(
            scope = obj.optString("scope", ""),
            timezone = obj.optString("timezone", "").ifEmpty { null },
            partialHistory = obj.optBoolean("partialHistory", false),
            scanIncomplete = obj.optBoolean("scanIncomplete", false),
            scanned = obj.optBoolean("scanned", false),
            cachedRoutes = obj.optInt("cachedRoutes", 0),
            completeRoutes = obj.optInt("completeRoutes", 0),
            incompleteRoutes = obj.optInt("incompleteRoutes", 0),
            ignoredRoutes = obj.optInt("ignoredRoutes", 0),
            truncated = obj.optBoolean("truncated", false),
            cacheCorrupt = obj.optBoolean("cacheCorrupt", false)
        )
    }

    /**
     * The portal's validAol: the seconds/percent pair is either
     * both absent, or both present with matching nullness, percent
     * within 100, and seconds never beyond the observed duration.
     * Aggregates (totals / week) additionally require the AOL
     * duration and drive count, with the count inside the total.
     */
    private fun validAol(obj: JSONObject, aggregate: Boolean, drives: Int): Boolean {
        val hasSeconds = obj.has("aolSeconds")
        val hasPercent = obj.has("aolPercent")
        if (!hasSeconds && !hasPercent) return true
        if (!hasSeconds || !hasPercent) return false
        val seconds = obj.opt("aolSeconds")
        val percent = obj.opt("aolPercent")
        if (!isOptionalNumber(seconds) || !isOptionalNumber(percent)) return false
        val secondsNull = isJsonNull(seconds)
        if (secondsNull != isJsonNull(percent)) return false
        if (!secondsNull && (percent as Number).toDouble() > 100.0) return false
        val duration = obj.opt(if (aggregate) "aolDurationSeconds" else "durationSeconds")
        if (!secondsNull) {
            if (!isValidNumber(duration)) return false
            if ((seconds as Number).toDouble() > (duration as Number).toDouble()) {
                return false
            }
        }
        if (aggregate) {
            if (!isValidNumber(duration)) return false
            val aolDrives = obj.opt("aolDrives")
            if (!isSafeInteger(aolDrives)) return false
            if ((aolDrives as Number).toDouble() > drives) return false
        }
        return true
    }

    private fun aggregateParts(
        drives: Int,
        distanceMeters: Double?,
        durationSeconds: Double?,
        engagedPercent: Double?,
        metric: Boolean
    ): List<String> {
        val parts = mutableListOf(if (drives == 1) "1 drive" else "$drives drives")
        if (distanceMeters != null) parts.add(formatDistance(distanceMeters, metric))
        if (durationSeconds != null) parts.add(formatDuration(durationSeconds))
        if (engagedPercent != null) parts.add("${formatPercent(engagedPercent)} engaged")
        return parts
    }

    private fun aolText(
        aolSeconds: Double?,
        aolPercent: Double?,
        aolDurationSeconds: Double?
    ): String? =
        if (aolSeconds != null && aolPercent != null && aolDurationSeconds != null) {
            "Always-on lateral ${formatPercent(aolPercent)} of " +
                "${formatDuration(aolDurationSeconds)} observed"
        } else {
            null
        }

    /** "Mon, Nov 23" for "2026-11-23" (the raw string if unparsable). */
    private fun formatDayLabel(date: String): String {
        val parsed = try {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(date)
        } catch (e: Exception) {
            null
        } ?: return date
        return SimpleDateFormat("EEE, MMM d", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(parsed)
    }

    private fun isRealDate(date: String): Boolean = try {
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("UTC")
        }.parse(date) != null
    } catch (e: Exception) {
        false
    }

    private fun isJsonNull(value: Any?): Boolean =
        value == null || value === JSONObject.NULL

    /** A finite number >= 0 (the portal's `number`). */
    private fun isValidNumber(value: Any?): Boolean =
        value is Number && value.toDouble().isFinite() && value.toDouble() >= 0.0

    /** Null, or a finite number >= 0 (the portal's `optionalNumber`). */
    private fun isOptionalNumber(value: Any?): Boolean =
        isJsonNull(value) || isValidNumber(value)

    /** A safe integer >= 0 (the portal's `integer`). */
    private fun isSafeInteger(value: Any?): Boolean =
        value is Number && value.toDouble().isFinite() &&
            value.toDouble() >= 0.0 &&
            value.toDouble() % 1.0 == 0.0 &&
            value.toDouble() <= 9007199254740991.0

    /** A string within [limit] with no control characters (the portal's `text`). */
    private fun isText(value: Any?, limit: Int): Boolean =
        value is String && value.length <= limit &&
            value.none { it.code in 0x00..0x1F || it.code == 0x7F }

    private fun isOptionalText(value: Any?, limit: Int): Boolean =
        isJsonNull(value) || isText(value, limit)

    /** The number at [key] as a Double, or null when JSON null / absent. */
    private fun numOrNull(obj: JSONObject, key: String): Double? {
        val value = obj.opt(key)
        return if (value is Number) value.toDouble() else null
    }

    /** The number at [key] as an Int, or null when JSON null / absent. */
    private fun intOrNull(obj: JSONObject, key: String): Int? {
        val value = obj.opt(key)
        return if (value is Number) value.toInt() else null
    }

    /** The string at [key], or null when JSON null / absent. */
    private fun textOrNull(obj: JSONObject, key: String): String? {
        val value = obj.opt(key)
        return if (value is String) value else null
    }

    /** "5" for 5.0, "2.5" for 2.5 — counts never render as "5.0". */
    private fun wholeText(value: Double): String =
        if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()

    private fun wholeOrDecimal(value: Double): String =
        if (value % 1.0 == 0.0) {
            value.toLong().toString()
        } else {
            String.format(Locale.US, "%.1f", value)
        }
}
