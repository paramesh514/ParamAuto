package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Settings backup / restore / non-defaults (Galaxy-parity day 7,
 * gap #9).
 *
 * Contract pinned from the StarPilot server source (origin/testing
 * dbca3b79d, verified 2026-12-01; the same endpoints exist on
 * origin/stable 10463d6e, so no CommaBranch gate applies):
 *
 * - GET /api/settings/backup (Galaxy session required) answers
 *   the portable toggle backup built by
 *   galaxy/toggle_backup.py ToggleBackup.export:
 *   {"format": "galaxy-toggles", "version": 1,
 *    "createdAt": "<ISO-8601 UTC>", "metric": bool,
 *    "vehicle": "<car fingerprint>"|null,
 *    "settings": [{"page", "key", "value"}...] (<= 512),
 *    "layout": <on-road layout document>|null}.
 *   503 {"error": "Toggle backup is unavailable"} when it cannot
 *   be built. The whole document is <= 256 KiB.
 * - POST /api/settings/restore takes that document verbatim
 *   (max 256 KiB). The server validates every entry before the
 *   first write, requires the car parked and the same metric /
 *   imperial units as the backup, and answers
 *   {"complete": bool, "restored": n, "unchanged": n,
 *    "skipped": [<key>...], "error": "..."?}. A partial restore
 *   reports complete=false with the counts done so far and the
 *   reason it stopped. 400 "Invalid request" for a malformed
 *   document, 409 with the server's reason (e.g. "Park the
 *   vehicle before restoring toggles") when state changed.
 * - GET /api/settings/non-defaults (Galaxy session required)
 *   answers the recovery snapshot built by
 *   galaxy/defaults_recovery.py DefaultsRecovery.snapshot:
 *   {"view": "<24-char token>", "rows": [{"id", "page",
 *    "label", "current", "default", "modified": true,
 *    "available": bool, "reason": "...",
 *    "resetAvailable": bool}...] (<= 128),
 *    "count": n, "resettableCount": n,
 *    "scope": "Saved settings available for this vehicle.
 *    Runtime and hardware state are excluded."}.
 *   resetAvailable is false while driving (it folds in
 *   ctx.parked) and for rows with no resettable default.
 *   409 "Saved settings changed; refresh the page",
 *   503 "Saved settings are unavailable".
 * - POST /api/settings/recovery/preview takes exactly
 *   {"view", "selected": [<row id>...]} (1..128 ids) and answers
 *   {"intent": "<24-char token>",
 *    "question": "Reset N selected settings to their current
 *    StarPilot defaults?",
 *    "labels": ["<row label>"...], "count": N}.
 * - POST /api/settings/recovery/confirm takes exactly
 *   {"intent", "confirmed": true} and answers
 *   {"saved": bool, "applied": ["<label>"...],
 *    "refresh": true, "reason": "..."?}.
 *   The view and the intent both expire 60 s after they were
 *   issued (galaxy/settings.py TTL) and are bound to the session
 *   that created them — preview + confirm must run in one
 *   session, and the confirm needs the car parked and the same
 *   vehicle, or it answers saved=false with a reason.
 *
 * Deliberate v1 boundaries (not gaps):
 * - The legacy "starpilot-visual-layout" backup format is a
 *   layout-only document restored through /api/ui/layout — that
 *   is gap #20 (layout editors), a separate large feature. This
 *   dialog refuses it with an honest message instead of
 *   half-restoring it.
 * - The backup is shared as text (ACTION_SEND), like the
 *   connection log — the app writes no files to shared storage
 *   and asks for no storage permission. Restore picks a file
 *   through the system picker (ACTION_OPEN_DOCUMENT).
 * - Backup download and restore POST are HTTP-only (LAN or
 *   Cloud): a document of up to 256 KiB does not ride the BLE
 *   bridge, the same reason the camera snapshot and Sentry
 *   photos are HTTP-only. Non-defaults and the recovery
 *   preview/confirm are small JSON and ride any transport.
 */
object SettingsBackup {

    /** GET path for the portable toggle backup. */
    const val BACKUP_PATH = "/api/settings/backup"

    /** POST path for restoring a toggle backup verbatim. */
    const val RESTORE_PATH = "/api/settings/restore"

    /** GET path for the changed-settings snapshot. */
    const val NON_DEFAULTS_PATH = "/api/settings/non-defaults"

    /** POST path for the reset preview (view + selected ids). */
    const val RECOVERY_PREVIEW_PATH = "/api/settings/recovery/preview"

    /** POST path for the reset confirm (intent + confirmed). */
    const val RECOVERY_CONFIRM_PATH = "/api/settings/recovery/confirm"

    /** The only backup format this dialog writes or restores. */
    const val FORMAT = "galaxy-toggles"

    /** Layout-only legacy format (gap #20) — refused, not restored. */
    const val LEGACY_FORMAT = "starpilot-visual-layout"

    /** The only backup version the server writes or accepts. */
    const val BACKUP_VERSION = 1

    /** Server cap on the whole backup document (toggle_backup.py). */
    const val MAX_BYTES = 256 * 1024

    /** Server cap on settings entries in one backup. */
    const val MAX_SETTINGS = 512

    /** Server cap on rows in one non-defaults snapshot. */
    const val MAX_NON_DEFAULTS = 128

    /** Server TTL on recovery views and intents (settings.py TTL). */
    const val RECOVERY_TTL_SECONDS = 60

    /** One backed-up toggle: the page, the row key, its value. */
    data class BackupSetting(
        val page: String,
        val key: String,
        val value: String
    )

    /** A validated toggle backup; [raw] is the document itself, posted verbatim on restore. */
    data class Backup(
        val createdAt: String,
        val metric: Boolean,
        val vehicle: String?,
        val settings: List<BackupSetting>,
        val hasLayout: Boolean,
        val raw: JSONObject
    ) {
        /** "12 toggles backed up · RAV4 · Dec 1, 2026" — each part only when the comma reported it. */
        fun summaryLine(): String {
            val parts = mutableListOf(
                "${settings.size} ${if (settings.size == 1) "toggle" else "toggles"} backed up"
            )
            if (vehicle != null) parts.add(vehicle)
            formatBackupDate(createdAt)?.let { parts.add(it) }
            if (hasLayout) parts.add("layout included")
            return parts.joinToString(" · ")
        }

        /** "Backup from Dec 1, 2026 · 12 toggles · vehicle RAV4 · layout included" — the restore review line. */
        fun reviewLine(): String {
            val parts = mutableListOf<String>()
            formatBackupDate(createdAt)?.let { parts.add("Backup from $it") }
            parts.add("${settings.size} ${if (settings.size == 1) "toggle" else "toggles"}")
            if (vehicle != null) parts.add("vehicle $vehicle")
            parts.add(if (hasLayout) "layout included" else "no layout")
            parts.add(if (metric) "metric units" else "imperial units")
            return parts.joinToString(" · ")
        }
    }

    /** One changed setting from the non-defaults snapshot. */
    data class NonDefaultRow(
        val id: Int,
        val page: String,
        val label: String,
        val current: String,
        val default: String,
        val available: Boolean,
        val reason: String,
        val resetAvailable: Boolean
    ) {
        /** "Lane change speed — Current: 65 mph · Default: 60 mph". */
        fun rowLabel(): String = "$label — Current: $current · Default: $default"
    }

    /** A validated non-defaults snapshot. */
    data class NonDefaults(
        val view: String,
        val rows: List<NonDefaultRow>,
        val count: Int,
        val resettableCount: Int,
        val scope: String
    ) {
        /** "3 changed settings · 2 can be reset" — or the all-defaults line when empty. */
        fun headerLine(): String = if (count == 0) {
            "All available settings use their defaults."
        } else {
            "$count ${if (count == 1) "changed setting" else "changed settings"} · " +
                "$resettableCount can be reset"
        }
    }

    /** A validated recovery preview: the intent to confirm, the question, the labels it covers. */
    data class RecoveryPreview(
        val intent: String,
        val question: String,
        val labels: List<String>,
        val count: Int
    )

    /** A parsed restore answer — complete or partial, the server's error when it stopped early. */
    data class RestoreResult(
        val complete: Boolean,
        val restored: Int,
        val unchanged: Int,
        val skipped: List<String>,
        val error: String?
    ) {
        /** Portal wording: "3 toggles restored · 1 already matched · 2 unavailable settings skipped". */
        fun summaryLine(hasLayout: Boolean): String {
            val parts = mutableListOf(
                "$restored ${if (restored == 1) "toggle" else "toggles"} restored"
            )
            if (unchanged > 0) parts.add("$unchanged already matched")
            if (skipped.isNotEmpty()) {
                parts.add(
                    "${skipped.size} unavailable " +
                        "${if (skipped.size == 1) "setting" else "settings"} skipped"
                )
            }
            if (hasLayout) parts.add("Layout and colors restored")
            return parts.joinToString(" · ")
        }
    }

    /** A parsed recovery-confirm answer. */
    data class RecoveryResult(
        val saved: Boolean,
        val applied: List<String>,
        val refresh: Boolean,
        val reason: String?
    ) {
        /** "2 settings reset to default." — or the partial line the portal shows on saved=false. */
        fun summaryLine(): String = if (saved) {
            "${applied.size} ${if (applied.size == 1) "setting" else "settings"} reset to default."
        } else {
            "${applied.size} ${if (applied.size == 1) "setting" else "settings"} reset. " +
                (reason ?: "Review Toggles before retrying.")
        }
    }

    /**
     * Parses a GET /api/settings/backup payload. Null when the
     * payload fails any shape check — a malformed backup is
     * never presented as restorable. The returned [Backup.raw]
     * is the document itself, posted verbatim on restore.
     */
    fun parseBackup(json: JSONObject?): Backup? {
        if (json == null) return null
        if (!hasExactKeys(json, "format", "version", "createdAt", "metric", "vehicle", "settings", "layout")) {
            return null
        }
        val format = json.opt("format")
        if (format !is String || format != FORMAT) return null
        val version = json.opt("version")
        if (!isSafeInteger(version) || (version as Number).toInt() != BACKUP_VERSION) return null
        val createdAt = json.opt("createdAt")
        if (!isText(createdAt, 64)) return null
        val metric = json.opt("metric")
        if (metric !is Boolean) return null
        val vehicle = json.opt("vehicle")
        if (!isOptionalText(vehicle, 128)) return null
        val settingsJson = json.optJSONArray("settings") ?: return null
        if (settingsJson.length() > MAX_SETTINGS) return null
        val settings = ArrayList<BackupSetting>(settingsJson.length())
        val seenKeys = HashSet<String>()
        for (i in 0 until settingsJson.length()) {
            val entry = settingsJson.optJSONObject(i) ?: return null
            if (!hasExactKeys(entry, "page", "key", "value")) return null
            val page = entry.opt("page")
            val key = entry.opt("key")
            val value = entry.opt("value")
            if (!isText(page, 128) || !isText(key, 128) || !isText(value, 128)) return null
            val keyStr = key as String
            if (!seenKeys.add(keyStr)) return null
            settings.add(BackupSetting(page as String, keyStr, value as String))
        }
        val layout = json.opt("layout")
        if (!isJsonNull(layout) && layout !is JSONObject) return null
        return Backup(
            createdAt = createdAt as String,
            metric = metric,
            vehicle = textOrNull(json, "vehicle"),
            settings = settings,
            hasLayout = !isJsonNull(layout),
            raw = json
        )
    }

    /**
     * Validates backup file text picked by the user. Returns the
     * parsed backup, or null with the reason to show — mirroring
     * the portal's own messages ("Toggle backup is too large.",
     * "Choose a Galaxy toggle backup."). A layout-only legacy
     * backup is refused, not half-restored.
     */
    fun validateBackupText(text: String): Pair<Backup?, String?> {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            return null to "Toggle backup is too large."
        }
        val json = try {
            JSONObject(text)
        } catch (_: Exception) {
            return null to "Choose a Galaxy toggle backup."
        }
        if (json.opt("format") == LEGACY_FORMAT) {
            return null to "This is a layout-only backup — restore it from the Galaxy portal."
        }
        val backup = parseBackup(json)
        if (backup == null) return null to "Choose a Galaxy toggle backup."
        return backup to null
    }

    /**
     * Parses a GET /api/settings/non-defaults payload. Null when
     * the payload fails any structural check — a partial changed
     * list is never presented as the whole record. Current and
     * default values are JSON scalars by construction; a number
     * or boolean renders as its text, a container fails the row.
     */
    fun parseNonDefaults(json: JSONObject?): NonDefaults? {
        if (json == null) return null
        if (!hasExactKeys(json, "view", "rows", "count", "resettableCount", "scope")) return null
        val view = json.opt("view")
        if (!isText(view, 64)) return null
        val rowsJson = json.optJSONArray("rows") ?: return null
        if (rowsJson.length() > MAX_NON_DEFAULTS) return null
        val countRaw = json.opt("count")
        val resettableRaw = json.opt("resettableCount")
        if (!isSafeInteger(countRaw) || !isSafeInteger(resettableRaw)) return null
        val count = (countRaw as Number).toInt()
        val resettableCount = (resettableRaw as Number).toInt()
        if (rowsJson.length() != count) return null
        if (resettableCount > count) return null
        val scope = json.opt("scope")
        if (!isText(scope, 256)) return null
        val rows = ArrayList<NonDefaultRow>(rowsJson.length())
        val seenIds = HashSet<Int>()
        for (i in 0 until rowsJson.length()) {
            val row = rowsJson.optJSONObject(i) ?: return null
            if (!hasExactKeys(
                    row, "id", "page", "label", "current", "default",
                    "modified", "available", "reason", "resetAvailable"
                )
            ) {
                return null
            }
            val id = row.opt("id")
            if (!isSafeInteger(id)) return null
            val idInt = (id as Number).toInt()
            if (idInt >= MAX_NON_DEFAULTS || !seenIds.add(idInt)) return null
            val page = row.opt("page")
            val label = row.opt("label")
            if (!isText(page, 128) || !isText(label, 256)) return null
            val current = scalarText(row.opt("current")) ?: return null
            val default = scalarText(row.opt("default")) ?: return null
            val available = row.opt("available")
            if (available !is Boolean) return null
            val resetAvailable = row.opt("resetAvailable")
            if (resetAvailable !is Boolean) return null
            val reason = row.opt("reason")
            if (!isOptionalText(reason, 256)) return null
            rows.add(
                NonDefaultRow(
                    id = idInt,
                    page = page as String,
                    label = label as String,
                    current = current,
                    default = default,
                    available = available,
                    reason = textOrNull(row, "reason") ?: "",
                    resetAvailable = resetAvailable
                )
            )
        }
        return NonDefaults(
            view = view as String,
            rows = rows,
            count = count,
            resettableCount = resettableCount,
            scope = scope as String
        )
    }

    /** Parses a POST /api/settings/recovery/preview answer. */
    fun parseRecoveryPreview(json: JSONObject?): RecoveryPreview? {
        if (json == null) return null
        if (!hasExactKeys(json, "intent", "question", "labels", "count")) return null
        val intent = json.opt("intent")
        if (!isText(intent, 64)) return null
        val question = json.opt("question")
        if (!isText(question, 256)) return null
        val labelsJson = json.optJSONArray("labels") ?: return null
        val countRaw = json.opt("count")
        if (!isSafeInteger(countRaw)) return null
        val count = (countRaw as Number).toInt()
        if (labelsJson.length() != count) return null
        val labels = ArrayList<String>(labelsJson.length())
        for (i in 0 until labelsJson.length()) {
            val label = labelsJson.opt(i)
            if (!isText(label, 256)) return null
            labels.add(label as String)
        }
        return RecoveryPreview(
            intent = intent as String,
            question = question as String,
            labels = labels,
            count = count
        )
    }

    /** Parses a POST /api/settings/restore answer. */
    fun parseRestoreResult(json: JSONObject?): RestoreResult? {
        if (json == null) return null
        if (!hasExactKeys(json, "complete", "restored", "unchanged", "skipped") &&
            !hasExactKeys(json, "complete", "restored", "unchanged", "skipped", "error")
        ) {
            return null
        }
        val complete = json.opt("complete")
        if (complete !is Boolean) return null
        val restoredRaw = json.opt("restored")
        val unchangedRaw = json.opt("unchanged")
        if (!isSafeInteger(restoredRaw) || !isSafeInteger(unchangedRaw)) return null
        val skippedJson = json.optJSONArray("skipped") ?: return null
        val skipped = ArrayList<String>(skippedJson.length())
        for (i in 0 until skippedJson.length()) {
            val key = skippedJson.opt(i)
            if (!isText(key, 128)) return null
            skipped.add(key as String)
        }
        val error = json.opt("error")
        if (!isOptionalText(error, 512)) return null
        return RestoreResult(
            complete = complete,
            restored = (restoredRaw as Number).toInt(),
            unchanged = (unchangedRaw as Number).toInt(),
            skipped = skipped,
            error = textOrNull(json, "error")
        )
    }

    /** Parses a POST /api/settings/recovery/confirm answer. */
    fun parseRecoveryResult(json: JSONObject?): RecoveryResult? {
        if (json == null) return null
        if (!hasExactKeys(json, "saved", "applied", "refresh") &&
            !hasExactKeys(json, "saved", "applied", "refresh", "reason")
        ) {
            return null
        }
        val saved = json.opt("saved")
        if (saved !is Boolean) return null
        val appliedJson = json.optJSONArray("applied") ?: return null
        val applied = ArrayList<String>(appliedJson.length())
        for (i in 0 until appliedJson.length()) {
            val label = appliedJson.opt(i)
            if (!isText(label, 256)) return null
            applied.add(label as String)
        }
        val refresh = json.opt("refresh")
        if (refresh !is Boolean) return null
        val reason = json.opt("reason")
        if (!isOptionalText(reason, 512)) return null
        return RecoveryResult(
            saved = saved,
            applied = applied,
            refresh = refresh,
            reason = textOrNull(json, "reason")
        )
    }

    /** The exact POST /api/settings/recovery/preview body — no other keys. */
    fun recoveryPreviewPayload(view: String, selected: List<Int>): JSONObject {
        val ids = JSONArray()
        for (id in selected) ids.put(id)
        return JSONObject().apply {
            put("view", view)
            put("selected", ids)
        }
    }

    /** The exact POST /api/settings/recovery/confirm body — no other keys. */
    fun recoveryConfirmPayload(intent: String): JSONObject =
        JSONObject().apply {
            put("intent", intent)
            put("confirmed", true)
        }

    /** "Dec 1, 2026" for "2026-12-01T05:00:00+00:00" (the raw date part when unparsable). */
    fun formatBackupDate(createdAt: String): String? {
        val datePart = createdAt.substringBefore("T")
        if (!Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(datePart)) return null
        val parsed = try {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(datePart)
        } catch (e: Exception) {
            null
        } ?: return null
        return SimpleDateFormat("MMM d, yyyy", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(parsed)
    }

    private fun hasExactKeys(obj: JSONObject, vararg keys: String): Boolean {
        if (obj.length() != keys.size) return false
        return keys.all { obj.has(it) }
    }

    private fun isJsonNull(value: Any?): Boolean =
        value == null || value === JSONObject.NULL

    /** A finite number >= 0 (the portal's `number`). */
    private fun isValidNumber(value: Any?): Boolean =
        value is Number && value.toDouble().isFinite() && value.toDouble() >= 0.0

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

    /** A JSON scalar rendered as text, or null for a container (never a valid value here). */
    private fun scalarText(value: Any?): String? = when {
        value is String -> if (isText(value, 256)) value else null
        value is Number -> if (isValidNumber(value) || value.toDouble().isFinite()) value.toString() else null
        value is Boolean -> value.toString()
        else -> null
    }

    /** The string at [key], or null when JSON null / absent. */
    private fun textOrNull(obj: JSONObject, key: String): String? {
        val value = obj.opt(key)
        return if (value is String) value else null
    }
}
