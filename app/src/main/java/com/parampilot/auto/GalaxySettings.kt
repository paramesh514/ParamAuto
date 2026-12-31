package com.parampilot.auto

import org.json.JSONObject
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The comma's Galaxy settings pages, as a pure model (Param,
 * 2026-11-20: bring the comma settings into the app).
 *
 * Contract pinned from Dom source (galaxy/settings.py `_projection`,
 * galaxy/server.py preview/confirm handlers, web/js/settings.js +
 * galaxy-setting-row.js — the web UI's own behavior):
 *
 * GET /api/settings/pages/<page> returns
 *   {page, title, subtitle, parked, vehicleIdentified, view,
 *    level, levels, settingsMode,
 *    rows: [{label, value (always a string), choices: [str],
 *            step, minimum, maximum, unit, available,
 *            reason (the row's description text), page (subpage id
 *            or ""), action, confirm, confirmOn, repairValue, defaultValue,
 *            resetAvailable, displayScale, revision, level,
 *            id, heading, collapsed, previewSound?}]}
 * A heading row starts a section card: the rows after it belong
 * to it until the next heading. A heading the server marks
 * collapsed starts closed — its rows stay hidden until the user
 * opens the heading (the portal's rowCards/openCards behavior).
 * Servers without headings omit the fields; every row then shows
 * exactly as before.
 * Simple/Advanced (the comma's own classification, galaxy/
 * settings_mode.py + settings.py): every row and page carries a
 * level — "simple" (the default) or "advanced" — and every page
 * response carries the comma's current settingsMode. In simple
 * mode the portal hides advanced rows and advanced-only pages.
 * The mode lives on the comma (param SettingsAdvanced, default
 * simple): GET /api/settings/mode -> {mode}; POST the same path
 * with {"mode": ...} (settings-tier session) flips it. Servers
 * without the mode (older builds) omit every level field — the
 * app then shows everything, exactly as before.
 * A row is edited in two phases inside ONE Galaxy session (a preview
 * intent is bound to the session that created it):
 *   POST /api/settings/preview {view, row, value}   — value edits
 *   POST /api/settings/preview {view, row, direction} — actions
 *     -> {intent, question, proposed}
 *   POST /api/settings/confirm {intent, confirmed: true, page}
 *     -> {saved: true, page: <the fresh page state>}
 *   POST /api/settings/reset-default {view, row} -> {intent, ...}
 * Views and intents live 60 seconds on the comma; a stale one is a
 * 409 ("Saved settings changed; refresh the page").
 *
 * Value edits (switch / select / slider) are previewed and confirmed
 * immediately, exactly like the web UI; action rows show the server's
 * own question first. The control each row gets mirrors the web UI's
 * settingControl() decision, in the same order.
 */
object GalaxySettings {

    data class Row(
        val label: String,
        val value: String,
        val choices: List<String>,
        val step: Double,
        val minimum: Double,
        val maximum: Double,
        val unit: String,
        val available: Boolean,
        val reason: String,
        val page: String,
        val action: Boolean,
        val confirm: Boolean,
        val repairValue: String?,
        val defaultValue: String?,
        val resetAvailable: Boolean,
        val displayScale: String?,
        val revision: String?,
        /** "simple" or "advanced" — the comma's own level for this row. */
        val level: String = "simple",
        /** The server's row key ("heading:experiments"); "" on old servers. */
        val id: String = "",
        /** True when this row is a section heading, not a setting. */
        val heading: Boolean = false,
        /** True when a heading's section starts closed. */
        val collapsed: Boolean = false,
        /**
         * Alert-preview key for sound-volume rows (server adds
         * `previewSound` only for those); null elsewhere. The
         * Sounds page's Test alert posts it to
         * POST /api/sounds/preview {key} — see [SoundPacks].
         */
        val previewSound: String? = null,
        /**
         * True when the server wants its question shown before
         * this switch turns On (StarPilot testing 610d03a,
         * 2026-12-30: StarPortUploads qlog uploads, whose
         * warning is that StarPort may stutter). Galaxy web
         * emits review instead of committing On; turning Off
         * commits directly. Absent on older servers.
         */
        val confirmOn: Boolean = false
    )

    data class Page(
        val page: String,
        val title: String,
        val subtitle: String,
        val parked: Boolean,
        val vehicleIdentified: Boolean,
        val view: String,
        val rows: List<Row>,
        /** The page's own level ("simple" default). */
        val level: String = "simple",
        /** Levels present among the page's rows (server-computed). */
        val levels: List<String> = emptyList(),
        /** The comma's current settings mode: "simple" / "advanced" / "" (unknown). */
        val settingsMode: String = ""
    )

    enum class Control { HEADING, GROUP, ACTION, SWITCH, SLIDER, SELECT, READOUT }

    data class PageEntry(val id: String, val title: String, val blurb: String)

    /**
     * The Galaxy settings pages in the menu, grouped for the list.
     * The first two sections are the pages Param asked for
     * (2026-11-20); Addendum 147 (2026-11-26, Galaxy-parity mandate)
     * added every remaining top-level Galaxy page so nothing the
     * portal offers is missing here, and Addendum 150 (2026-11-27)
     * added the personality family (profiles + personalities) the
     * same way. Page ids are the server's own PAGES registry
     * (galaxy/settings.py) — [GALAXY_PAGES] pins the full set and a
     * test keeps the two from drifting apart. Pages NOT in the menu: slc (the
     * Speed limit assist sheet) and hub (the portal home, not a
     * settings page). Tracker idea #13 (2026-12-17): the
     * starport_options page joins the menu — its rows carry
     * StarPort's car-specific fix suggestions ("Try experimental
     * fixes" plus the per-rule experiment switches), and the
     * generic page editor already renders switch/action/confirm
     * rows with the comma's own question, so no new protocol is
     * invented here. The guided-ladder control actions
     * (continue_ladder / dismiss_fix_suggestion) are not settings
     * rows and stay unclaimed until their endpoint contract is
     * verified against Dom source. The four profile pages
     * (traffic, aggressive, standard, relaxed) open through
     * drill-in rows on the personalities page, and their twelve
     * acceleration/braking/following sub-pages render inline on the
     * parent profile page, exactly as the portal shows them.
     * Other sub-pages (torque/developer, profiles/developer, tuning,
     * per-sound editors) open through drill-in rows on their parent
     * pages.
     */
    val SECTIONS: List<Pair<String, List<PageEntry>>> = listOf(
        "DRIVING" to listOf(
            PageEntry("lane", "Lane", "Centering, strength & lane behavior"),
            PageEntry("lane_change", "Lane Change", "Lane change assist & timing"),
            PageEntry("curve", "Curve Speed", "Slowing for curves"),
            PageEntry("torque", "Torque", "Steering torque tuning"),
            PageEntry("torque/bluepilot", "Torque · BluePilot", "BluePilot torque style"),
            PageEntry("aol", "Always-On Lateral", "Lateral control while disengaged")
        ),
        "PERSONALITY" to listOf(
            PageEntry("profiles", "Long Planner", "Planner, force stops, stop lights & model stop time"),
            PageEntry("personalities", "Driving Personalities", "Tune Aggressive, Standard, Relaxed & Traffic")
        ),
        "CONTROLS & COMMA" to listOf(
            PageEntry("wheel", "Wheel Controls", "Steering-wheel button actions"),
            PageEntry("appearance", "Appearance", "On-road look & widgets"),
            PageEntry("display", "Display", "Brightness & display behavior"),
            PageEntry("power", "Power", "Power & shutdown behavior"),
            PageEntry("data", "Data", "Data & uploads"),
            PageEntry("localization", "Localization", "Language, units & formats"),
            PageEntry("vehicle", "Vehicle", "Vehicle selection & configuration")
        ),
        // Own single-page section (agy review 2026-12-17): the
        // menu row reads "StarPort" directly instead of burying
        // it as the 8th page of CONTROLS & COMMA, opening it
        // fetches only its page, and the classic editor stays
        // reachable as the single-page footer.
        "STARPORT" to listOf(
            PageEntry(
                "starport_options", "StarPort",
                "StarPort head-unit options"
            )
        ),
        "DEVICE" to listOf(
            PageEntry("sounds", "Sounds", "Alert sounds & sound packs"),
            PageEntry(
                "recording", "Recording & Uploads",
                "Microphone & cabin camera recording"
            ),
            PageEntry("sentry", "Sentry", "Sentry mode & event recording"),
            PageEntry("pip", "Picture-in-Picture", "Projection window & layout rows"),
            PageEntry("vasm", "VASM", "On-screen annotation rows")
        ),
        "ADVANCED" to listOf(
            PageEntry("developer", "Developer", "Developer & debugging options")
        )
    )

    /**
     * Every page id in the Galaxy server's PAGES registry
     * (openpilot/starpilot/galaxy/settings.py), verified against
     * StarPilot testing 463bf89 on 2026-12-16 (the conditional /
     * conditional/cem driving-mode pages were retired upstream;
     * their stop rows moved to the profiles page). The
     * completeness test classifies each id: in [SECTIONS], served by
     * a dedicated surface, a drill-in sub-page, or not a settings
     * page — so a future upstream page addition fails the suite
     * until it is classified here.
     */
    val GALAXY_PAGES: Set<String> = setOf(
        "hub", "developer", "localization", "starport_options", "vehicle",
        "slc", "lane", "lane_change", "profiles", "profiles/developer",
        "personalities", "traffic", "aggressive", "standard", "relaxed",
        "curve", "torque", "torque/developer", "tuning", "torque/bluepilot",
        "aol", "wheel", "appearance", "display", "data", "recording", "power", "sounds",
        "pip", "sentry", "vasm"
    ) + setOf("traffic", "aggressive", "standard", "relaxed")
        .flatMap { name -> listOf("acceleration", "braking", "following").map { "$name/$it" } }
        .toSet()

    fun parsePage(json: JSONObject?): Page? {
        if (json == null) return null
        val view = json.optString("view", "")
        if (view.isEmpty()) return null
        val rowsJson = json.optJSONArray("rows") ?: return null
        val rows = ArrayList<Row>(rowsJson.length())
        for (i in 0 until rowsJson.length()) {
            val r = rowsJson.optJSONObject(i) ?: continue
            val choices = ArrayList<String>()
            val choicesJson = r.optJSONArray("choices")
            if (choicesJson != null) {
                for (j in 0 until choicesJson.length()) {
                    choices.add(choicesJson.optString(j, ""))
                }
            }
            rows.add(
                Row(
                    label = r.optString("label", ""),
                    value = valueString(r.opt("value")),
                    choices = choices,
                    step = r.optDouble("step", 0.0),
                    minimum = r.optDouble("minimum", 0.0),
                    maximum = r.optDouble("maximum", 0.0),
                    unit = r.optString("unit", ""),
                    available = r.optBoolean("available", false),
                    reason = r.optString("reason", ""),
                    page = r.optString("page", ""),
                    action = r.optBoolean("action", false),
                    confirm = r.optBoolean("confirm", false),
                    repairValue = r.optString("repairValue", "")
                        .ifEmpty { null },
                    defaultValue = if (r.has("defaultValue") &&
                        !r.isNull("defaultValue")
                    ) {
                        valueString(r.opt("defaultValue"))
                    } else {
                        null
                    },
                    resetAvailable = r.optBoolean("resetAvailable", false),
                    displayScale = r.optString("displayScale", "")
                        .ifEmpty { null },
                    revision = r.optString("revision", "").ifEmpty { null },
                    level = r.optString("level", "simple")
                        .ifEmpty { "simple" },
                    id = if (r.isNull("id")) "" else r.optString("id", ""),
                    heading = r.optBoolean("heading", false),
                    collapsed = r.optBoolean("collapsed", false),
                    confirmOn = r.optBoolean("confirmOn", false),
                    previewSound = if (r.isNull("previewSound")) {
                        null
                    } else {
                        r.optString("previewSound", "")
                            .trim().ifEmpty { null }
                    }
                )
            )
        }
        val levels = ArrayList<String>()
        val levelsJson = json.optJSONArray("levels")
        if (levelsJson != null) {
            for (i in 0 until levelsJson.length()) {
                levels.add(levelsJson.optString(i, ""))
            }
        }
        return Page(
            page = json.optString("page", ""),
            title = json.optString("title", ""),
            subtitle = json.optString("subtitle", ""),
            parked = json.optBoolean("parked", false),
            vehicleIdentified = json.optBoolean("vehicleIdentified", false),
            view = view,
            rows = rows,
            level = json.optString("level", "simple").ifEmpty { "simple" },
            levels = levels,
            settingsMode = json.optString("settingsMode", "")
        )
    }

    // ---- Simple / Advanced mode (the comma's own, via Galaxy) ----

    /**
     * Whether a row shows under [mode]: advanced rows hide only in
     * simple mode. An unknown mode ("" — a server without the
     * feature) shows everything.
     */
    fun rowVisible(level: String, mode: String): Boolean =
        mode != "simple" || level != "advanced"

    /** Stable key for a heading's open/closed state. */
    fun headingKey(row: Row): String = row.id.ifEmpty { row.label }

    /** True when [row] is a collapsed heading the user has opened. */
    fun headingOpen(row: Row, openHeadings: Set<String>): Boolean =
        !row.collapsed || headingKey(row) in openHeadings

    /**
     * Indices of the rows to render, in page order, under [mode]
     * and the user's [openHeadings]: level-hidden rows drop out,
     * a closed collapsed heading hides the rows under it (until
     * the next heading), and a heading with no visible rows under
     * it is suppressed rather than shown as an empty section. A
     * heading hidden by level never hides its rows — the user
     * could not open it. Indices stay the page's own, so edits
     * still address the right row.
     */
    fun visibleRowIndices(
        rows: List<Row>,
        mode: String,
        openHeadings: Set<String>
    ): List<Int> {
        val out = ArrayList<Int>(rows.size)
        var sectionOpen = true
        var pendingHeading = -1
        fun flushHeading() {
            if (pendingHeading >= 0) {
                out.add(pendingHeading)
                pendingHeading = -1
            }
        }
        for ((index, row) in rows.withIndex()) {
            if (row.heading) {
                pendingHeading = -1
                sectionOpen = true
                if (rowVisible(row.level, mode)) {
                    pendingHeading = index
                    sectionOpen = headingOpen(row, openHeadings)
                }
                continue
            }
            if (!rowVisible(row.level, mode)) continue
            // A closed heading still shows (that is how the user
            // opens it); only its rows stay hidden.
            flushHeading()
            if (sectionOpen) out.add(index)
        }
        return out
    }

    /**
     * True when Simple mode hides every actual setting on [page]
     * (headings don't count — a simple heading over advanced
     * rows still means everything is Advanced).
     */
    fun simpleHidesAll(page: Page): Boolean =
        page.settingsMode == "simple" &&
            page.rows.any { !it.heading } &&
            page.rows.none {
                !it.heading && rowVisible(it.level, page.settingsMode)
            }

    /** True when the "no settings to show" note should render. */
    fun showEmptyPageNote(page: Page, visibleIndices: List<Int>): Boolean =
        visibleIndices.isEmpty() && !simpleHidesAll(page)

    /** Whether a page shows under [mode], from its server-sent levels. */
    fun pageVisible(levels: List<String>, mode: String): Boolean =
        mode != "simple" || levels.isEmpty() || levels.contains("simple")

    /**
     * Tracker idea #13 verification: how many StarPort fix rows a
     * starport_options page carries — the "Try experimental fixes"
     * master switch and the per-rule experiment switches (server
     * row ids StarPortHeadUnitExperiments / StarPortExperiment:*,
     * labels mentioning experiments). Journaled on page load so a
     * live check can tell "page served, no fix rows on this comma"
     * from "fix rows present" without guessing.
     */
    fun starportFixRowCount(page: Page): Int = page.rows.count { row ->
        val control = control(row)
        (control == Control.SWITCH || control == Control.ACTION) && (
            row.id.startsWith("StarPortExperiment") ||
                row.id == "StarPortHeadUnitExperiments" ||
                (control == Control.SWITCH &&
                    row.label.contains(
                        "experimental fix", ignoreCase = true
                    ))
            )
    }

    /**
     * Whether the StarPort menu entry shows. When the hub served
     * a pageLevels map that omits starport_options, this comma
     * build has no such page — hide the entry instead of opening
     * onto an HTTP 404 (agy review 2026-12-17). No map at all
     * (older hub) keeps the entry; the page load then journals
     * its outcome. Simple/Advanced follows [pageVisible].
     */
    fun starportEntryVisible(
        pageLevels: Map<String, List<String>>,
        mode: String
    ): Boolean {
        if (pageLevels.isNotEmpty() &&
            "starport_options" !in pageLevels
        ) {
            return false
        }
        return pageVisible(
            pageLevels["starport_options"] ?: emptyList(), mode
        )
    }

    /**
     * True when Simple mode hides some (not all) rows of [page] —
     * the mixed page where experimental-fix rows would otherwise
     * vanish with no hint (agy review 2026-12-17).
     */
    fun simpleHidesSome(page: Page): Boolean =
        page.settingsMode == "simple" && !simpleHidesAll(page) &&
            page.rows.any {
                !it.heading && !rowVisible(it.level, page.settingsMode)
            }

    /**
     * The one journal line for a starport_options load attempt,
     * success or failure, or null for any other page. Shared by
     * both page dialogs so the verification log cannot end up in
     * a loader the menu never reaches (agy review 2026-12-17).
     */
    fun starportJournalLine(
        pageId: String,
        code: Int,
        page: Page?
    ): String? {
        if (pageId != "starport_options") return null
        return when {
            code == 200 && page != null ->
                "starport_options loaded: ${page.rows.size} rows, " +
                    "${starportFixRowCount(page)} " +
                    "experimental-fix rows"
            code == 200 ->
                "starport_options unparseable response: HTTP 200"
            code <= 0 -> "starport_options unavailable: no response"
            else -> "starport_options unavailable: HTTP $code"
        }
    }

    /** Pages added upstream after older commas shipped. */
    private val OPTIONAL_UPSTREAM_PAGES =
        setOf("starport_options", "recording")

    /** Menu visibility for any page entry. */
    fun entryVisible(
        pageId: String,
        pageLevels: Map<String, List<String>>,
        mode: String
    ): Boolean {
        // When the hub served a pageLevels map that omits an
        // optional page, this comma has no such page — hide the
        // entry instead of opening onto an HTTP 404.
        if (pageId in OPTIONAL_UPSTREAM_PAGES &&
            pageLevels.isNotEmpty() && pageId !in pageLevels
        ) {
            return false
        }
        return pageVisible(pageLevels[pageId] ?: emptyList(), mode)
    }

    /**
     * The note under a settings page for its Simple/Advanced
     * state, or null. [includeMixedHint] is false in multi-page
     * sections, where the mixed hint would repeat under every
     * page (agy review 2026-12-17).
     */
    fun visibilityNote(
        page: Page,
        visibleIndices: List<Int>,
        includeMixedHint: Boolean
    ): String? = when {
        showEmptyPageNote(page, visibleIndices) ->
            "This page has no settings to show."
        simpleHidesAll(page) ->
            "Everything here is an Advanced setting. " +
                "Switch Settings mode to Advanced in " +
                "Comma settings to see it."
        includeMixedHint && simpleHidesSome(page) ->
            "Some Advanced settings are hidden in " +
                "Simple mode. Switch Settings mode " +
                "to Advanced in Comma settings to see them."
        else -> null
    }

    /** The hub page's pageLevels map: page id -> levels present on it. */
    fun parsePageLevels(json: JSONObject?): Map<String, List<String>> {
        if (json == null) return emptyMap()
        val obj = json.optJSONObject("pageLevels") ?: return emptyMap()
        val out = LinkedHashMap<String, List<String>>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val arr = obj.optJSONArray(key) ?: continue
            val levels = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) levels.add(arr.optString(i, ""))
            out[key] = levels
        }
        return out
    }

    /** GET /api/settings/mode's answer, or null when it isn't one. */
    fun parseMode(json: JSONObject?): String? =
        when (json?.optString("mode", "")) {
            "simple", "advanced" -> json.optString("mode", "")
            else -> null
        }

    /** POST /api/settings/mode body — exactly {"mode": ...}. */
    fun modeBody(mode: String): JSONObject = JSONObject().put("mode", mode)

    private fun valueString(raw: Any?): String = when (raw) {
        null, JSONObject.NULL -> ""
        is String -> raw
        is Boolean -> if (raw) "On" else "Off"
        is Double -> formatNumber(raw)
        is Number -> formatNumber(raw.toDouble())
        else -> raw.toString()
    }

    /** JS-style number formatting: no trailing ".0", no float noise. */
    fun formatNumber(value: Double): String {
        if (!value.isFinite()) return ""
        if (value == floor(value) && Math.abs(value) < 1e15) {
            return value.toLong().toString()
        }
        return String.format(java.util.Locale.US, "%.8f", value)
            .trimEnd('0').trimEnd('.')
    }

    /** The web UI's settingControl(), in its own decision order. */
    fun control(row: Row): Control {
        if (row.heading) return Control.HEADING
        if (row.page.isNotEmpty()) return Control.GROUP
        if (row.confirm || row.repairValue != null) return Control.ACTION
        if (row.choices.size == 2 && row.choices.contains("Off") &&
            row.choices.contains("On") && row.choices.contains(row.value)
        ) {
            return Control.SWITCH
        }
        if (numericBounds(row) != null &&
            ((row.value.isNotEmpty() && row.value.toDoubleOrNull() != null) ||
                (row.value == "Auto" && row.choices.contains("Auto")))
        ) {
            return Control.SLIDER
        }
        if (row.choices.isNotEmpty() && row.choices.contains(row.value)) {
            return Control.SELECT
        }
        return Control.READOUT
    }

    /**
     * True when committing [value] must first show the server's
     * preview question instead of auto-confirming: a confirmOn
     * row turning On. Every other value (including Off) keeps
     * the immediate preview+confirm flow.
     */
    fun needsConfirmOn(row: Row?, value: Any): Boolean =
        row?.confirmOn == true && (value == "On" || value == true)

    /**
     * The question to show for a confirmOn row: the server's
     * own warning, or a plain fallback when it sent none
     * (blank or the JSON-null string) — never a blank dialog,
     * and never silently auto-confirming instead.
     */
    fun confirmOnQuestion(raw: String?): String =
        raw?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
            ?: "The comma asks you to confirm turning this On."

    /** (min, max, step) when the row is a bounded numeric, else null. */
    fun numericBounds(row: Row): Triple<Double, Double, Double>? {
        val min = row.minimum
        val max = row.maximum
        val step = row.step
        return if (min.isFinite() && max.isFinite() && step.isFinite() &&
            max > min && step > 0
        ) {
            Triple(min, max, step)
        } else {
            null
        }
    }

    /** The web UI's snapNumeric(): clamp to the step grid. */
    fun snapNumeric(value: Double, min: Double, max: Double, step: Double): Double {
        var lastStep = floor((max - min) / step + 1e-9).toInt()
        if (round8(min + lastStep * step) > max) lastStep--
        val index = ((value - min) / step).roundToInt()
            .coerceIn(0, lastStep)
        return round8(min + index * step)
    }

    private fun round8(value: Double): Double =
        (value * 1e8).roundToLong() / 1e8

    // ---- Lane-centering strength scale (displayScale "lane-strength") ----

    /** Raw value -> the 1–10 display scale (5 is normal). */
    fun laneStrengthDisplay(value: Double, min: Double, max: Double): Double {
        if (!value.isFinite() || min >= 100 || max <= 100) return value
        val display = if (value <= 100) {
            1 + (value - min) * 4 / (100 - min)
        } else {
            5 + (value - 100) * 5 / (max - 100)
        }
        return (display * 100).roundToLong() / 100.0
    }

    /** The 1–10 display scale -> the raw value to save, or null. */
    fun laneStrengthSaved(display: Double, min: Double, max: Double): Int? {
        if (!display.isFinite() || display < 1 || display > 10) return null
        return if (display <= 5) {
            (min + (display - 1) * (100 - min) / 4).roundToInt()
        } else {
            (100 + (display - 5) * (max - 100) / 5).roundToInt()
        }
    }

    /**
     * The row as the web UI presents it: the lane-strength row is
     * shown on its 1–10 scale with the explanatory reason.
     */
    fun presented(row: Row): Row {
        if (row.displayScale != "lane-strength") return row
        val rawValue = row.value.toDoubleOrNull() ?: return row
        return row.copy(
            value = formatNumber(
                laneStrengthDisplay(rawValue, row.minimum, row.maximum)
            ),
            defaultValue = row.defaultValue?.toDoubleOrNull()?.let {
                formatNumber(laneStrengthDisplay(it, row.minimum, row.maximum))
            },
            minimum = 1.0,
            maximum = 10.0,
            step = if (row.step > 0) 1.0 else 0.0,
            unit = "",
            reason = if (row.available) {
                "1–10; 5 is normal. Lower values reduce centering " +
                    "and higher values strengthen it"
            } else {
                row.reason
            }
        )
    }

    /** True when the row still sits at its default (web showDefault). */
    fun isAtDefault(row: Row): Boolean {
        val initial = row.defaultValue ?: return false
        val current = row.value.toDoubleOrNull()
        val target = initial.toDoubleOrNull()
        return if (current != null && target != null) {
            current == target
        } else {
            row.value == initial
        }
    }

    /** "45" + unit "mph" -> "45 mph"; "Auto" stays "Auto". */
    fun valueWithUnit(row: Row): String =
        if (row.unit.isEmpty()) row.value else "${row.value} ${row.unit}"

    /** The action button's label, as the web UI words it. */
    fun actionLabel(row: Row): String {
        val repair = row.repairValue
        return when {
            repair == "Reset" ||
                row.label.contains("reset", ignoreCase = true) ||
                row.label.contains("default", ignoreCase = true) -> "Reset"
            repair != null -> "Set $repair"
            else -> row.label
        }
    }

    /**
     * Addendum 139: the slc page's rows OTHER than the band offsets
     * and their status lines — the settings the "Speed limit assist"
     * sheet adds under its band card (the controller toggle, sign
     * display, confirmation policy, adopt-early and pedal-override
     * choices, the source pickers, the reset action). The band
     * offsets classify as SLIDERs and the policy / zero-offset
     * lines as READOUTs; everything else the driver can change on
     * the page is a SWITCH, SELECT or ACTION. Returns (page row
     * index, row) pairs — the settings protocol addresses rows by
     * index.
     */
    fun slcAssistExtras(page: Page): List<Pair<Int, Row>> =
        page.rows.mapIndexedNotNull { index, row ->
            if (!rowVisible(row.level, page.settingsMode)) {
                null
            } else {
                when (control(row)) {
                    Control.SWITCH, Control.SELECT, Control.ACTION ->
                        index to row
                    else -> null
                }
            }
        }

    // ---- request bodies (exact key sets; the server rejects extras) ----

    fun previewValueBody(view: String, row: Int, value: Any): JSONObject {
        val body = JSONObject()
            .put("view", view)
            .put("row", row)
        when (value) {
            is String -> body.put("value", value)
            is Double -> if (value == floor(value) && value.isFinite()) {
                body.put("value", value.toLong())
            } else {
                body.put("value", value)
            }
            is Number -> body.put("value", value)
            else -> body.put("value", value.toString())
        }
        return body
    }

    fun previewDirectionBody(view: String, row: Int, direction: Int): JSONObject =
        JSONObject()
            .put("view", view)
            .put("row", row)
            .put("direction", direction)

    fun confirmBody(intent: String, page: String): JSONObject =
        JSONObject()
            .put("intent", intent)
            .put("confirmed", true)
            .put("page", page)

    fun resetDefaultBody(view: String, row: Int): JSONObject =
        JSONObject()
            .put("view", view)
            .put("row", row)
}
