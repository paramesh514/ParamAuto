package com.parampilot.auto

import org.json.JSONObject
import kotlin.math.abs

/**
 * The three Galaxy setting surfaces Paramesh asked to have in-app
 * (2026-12-12 batch): Force Stop ON + stop distance +15 ft, restore
 * the SLC offsets table (0,3,4,6,7,9,9), and model stop
 * time 9.0 s (on the Long Planner page since StarPilot retired
 * the conditional driving-mode pages, 2026-12-16).
 *
 * Nothing here writes on its own: [apply] runs only from an explicit
 * tap + confirmation in [RecommendedSettingsDialog], refuses unless
 * the comma reports parked, goes through Galaxy's own
 * preview -> confirm flow in one session, and re-reads the row
 * afterwards so "applied" means the comma now reports the target.
 */
object RecommendedSettings {

    /** Param's confirmed SLC offset table (mph, bands 1..7). */
    val SLC_TABLE = doubleArrayOf(0.0, 3.0, 4.0, 6.0, 7.0, 9.0, 9.0)

    const val FORCE_STOP_DISTANCE_FT = 15.0
    const val MODEL_STOP_TIME_S = 9.0

    enum class Item(val title: String, val targetLabel: String) {
        FORCE_STOP_ON("Force Stop", "On"),
        FORCE_STOP_DISTANCE("Force stop distance", "+15 ft"),
        SLC_OFFSETS("SLC speed offsets", "0, 3, 4, 6, 7, 9, 9 mph"),
        MODEL_STOP_TIME("Model stop time", "9.0 s")
    }

    // Retired upstream 2026-12-16; kept only as fallbacks for
    // older commas (locate skips their 404).
    private val RETIRED_CONDITIONAL_PAGES =
        listOf("conditional/cem", "conditional")

    private val FORCE_STOP_PAGES =
        listOf("profiles", "personalities") + RETIRED_CONDITIONAL_PAGES
    // Profiles first: current StarPilot serves "Model stop time"
    // there.
    private val MODEL_STOP_PAGES =
        listOf("profiles") + RETIRED_CONDITIONAL_PAGES
    private val SLC_PAGES = listOf("slc")

    /** Galaxy pages that may carry each row, most likely first. */
    fun candidatePages(item: Item): List<String> = when (item) {
        Item.FORCE_STOP_ON, Item.FORCE_STOP_DISTANCE -> FORCE_STOP_PAGES
        Item.MODEL_STOP_TIME -> MODEL_STOP_PAGES
        Item.SLC_OFFSETS -> SLC_PAGES
    }

    /** Row control [item] edits; guards against label lookalikes. */
    internal fun expectedControl(item: Item): GalaxySettings.Control? =
        when (item) {
            Item.FORCE_STOP_DISTANCE, Item.MODEL_STOP_TIME ->
                GalaxySettings.Control.SLIDER
            // Switch choice format varies by server build; the
            // label match alone has proven reliable for this row.
            Item.FORCE_STOP_ON, Item.SLC_OFFSETS -> null
        }

    /** True when [label] is the row [item] edits. */
    fun matches(item: Item, label: String): Boolean {
        val l = label.lowercase()
        return when (item) {
            Item.FORCE_STOP_ON ->
                "force stop" in l && "distance" !in l && "offset" !in l
            Item.FORCE_STOP_DISTANCE ->
                "force stop" in l && ("distance" in l || "offset" in l)
            Item.MODEL_STOP_TIME ->
                "stop time" in l ||
                    ("stop" in l && ("conditional" in l || "cem" in l || "model" in l))
            Item.SLC_OFFSETS -> false // handled via the SLC offsets path
        }
    }

    /**
     * The value to preview for [item] on [row]: "On" for the switch;
     * for the distance, an offset row takes +15 ft as its value while
     * an absolute-distance row moves +15 ft from its current value
     * (clamped to the row's bounds); stop time is 9.0 s, clamped to
     * the row maximum when the comma caps it lower.
     */
    fun targetValue(item: Item, row: GalaxySettings.Row): Any = when (item) {
        Item.FORCE_STOP_ON -> "On"
        Item.FORCE_STOP_DISTANCE -> {
            val current = row.value.toDoubleOrNull() ?: 0.0
            val raw = if ("offset" in row.label.lowercase()) {
                FORCE_STOP_DISTANCE_FT
            } else {
                current + FORCE_STOP_DISTANCE_FT
            }
            clampToRow(raw, row)
        }
        Item.MODEL_STOP_TIME -> clampToRow(MODEL_STOP_TIME_S, row)
        Item.SLC_OFFSETS -> SLC_TABLE.joinToString(", ") { it.toInt().toString() }
    }

    private fun clampToRow(value: Double, row: GalaxySettings.Row): Double {
        var v = value
        if (row.maximum > row.minimum) {
            v = v.coerceIn(row.minimum, row.maximum)
        }
        return v
    }

    /** True when [row] already reports [item]'s target. */
    fun isAtTarget(item: Item, row: GalaxySettings.Row): Boolean =
        when (val target = targetValue(item, row)) {
            is String -> row.value.equals(target, ignoreCase = true)
            is Double -> row.value.toDoubleOrNull()
                ?.let { abs(it - target) < 0.001 } == true
            else -> false
        }

    fun slcAtTarget(offsets: DoubleArray?): Boolean =
        offsets != null && offsets.size >= SLC_TABLE.size &&
            SLC_TABLE.indices.all { abs(offsets[it] - SLC_TABLE[it]) < 0.001 }

    /** A located row: its page, index within the page, and the row. */
    data class Located(
        val pageId: String,
        val page: GalaxySettings.Page,
        val index: Int,
        val row: GalaxySettings.Row
    )

    /** Finds [item]'s row across its candidate pages, or null. */
    fun locate(sg: SgGalaxyClient, item: Item): Located? =
        locateWith(item) { pageId ->
            val (code, resp) = sg.fetchSettingsPage(pageId)
            code to if (code == 200) GalaxySettings.parsePage(resp)
                    else null
        }

    /**
     * [locate] core with the page fetch injected (unit-tested).
     * Auth/transport failures abort instead of probing fallbacks;
     * a 404 (retired page on a current comma) skips to the next.
     * Journaled only when a fallback page carries the row, so
     * verification can tell old commas from current ones without
     * flooding the journal on every dialog open.
     */
    internal fun locateWith(
        item: Item,
        fetch: (String) -> Pair<Int, GalaxySettings.Page?>
    ): Located? {
        val candidates = candidatePages(item)
        for (pageId in candidates) {
            val (code, page) = fetch(pageId)
            if (code == 401 || code == 403 || code <= 0) return null
            if (code != 200 || page == null) continue
            val expected = expectedControl(item)
            val index = page.rows.indexOfFirst {
                val control = GalaxySettings.control(it)
                control != GalaxySettings.Control.HEADING &&
                    control != GalaxySettings.Control.GROUP &&
                    matches(item, it.label) &&
                    (expected == null || control == expected)
            }
            if (index >= 0) {
                if (pageId != candidates.first()) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_APP,
                        "recommended ${item.name} row on fallback " +
                            "page $pageId"
                    )
                }
                return Located(pageId, page, index, page.rows[index])
            }
        }
        return null
    }

    /**
     * Applies [item] on the comma. Parked-only: the located page
     * must report parked (SLC goes through [SettingsRepository]'s
     * own parked gate). Returns a user-facing result line; failure
     * carries the comma's own error where it gave one.
     */
    fun apply(sg: SgGalaxyClient, item: Item): Result<String> {
        if (item == Item.SLC_OFFSETS) return applySlc(sg)
        val located = locate(sg, item)
            ?: return Result.failure(
                IllegalStateException(
                    "Couldn't find the ${item.title} setting on the comma"
                )
            )
        if (!located.page.parked) {
            return Result.failure(
                IllegalStateException("Park before changing this setting")
            )
        }
        if (!located.row.available) {
            return Result.failure(
                IllegalStateException(
                    located.row.reason.ifEmpty {
                        "${item.title} is unavailable on the comma"
                    }
                )
            )
        }
        if (isAtTarget(item, located.row)) {
            return Result.success("${item.title} is already ${item.targetLabel}")
        }
        val target = targetValue(item, located.row)
        val (previewCode, preview) = sg.postSettingsPreview(
            GalaxySettings.previewValueBody(located.page.view, located.index, target)
        )
        val intent = preview?.optString("intent", "")?.ifEmpty { null }
        if (previewCode != 200 || intent == null) {
            return Result.failure(
                IllegalStateException(errorText(preview, previewCode))
            )
        }
        val (confirmCode, confirm) = sg.postSettingsConfirm(
            GalaxySettings.confirmBody(intent, located.pageId)
        )
        if (confirmCode != 200) {
            return Result.failure(
                IllegalStateException(errorText(confirm, confirmCode))
            )
        }
        // Verify by re-reading: only claim success when the comma
        // now reports the target value.
        val after = locate(sg, item)
        return if (after != null && isAtTarget(item, after.row)) {
            Result.success("${item.title} set to ${item.targetLabel} — verified on the comma")
        } else {
            Result.failure(
                IllegalStateException(
                    "The comma accepted the change but now reports " +
                        (after?.row?.value?.ifEmpty { "no value" } ?: "no value") +
                        " for ${item.title} — check it in Comma settings"
                )
            )
        }
    }

    private fun applySlc(sg: SgGalaxyClient): Result<String> {
        if (slcAtTarget(sg.fetchSlcOffsets())) {
            return Result.success("SLC offsets already match 0, 3, 4, 6, 7, 9, 9")
        }
        val repo = SettingsRepository(sg)
        val parked = repo.isVehicleParked(
            NavStateManager.deviceState?.lowercase()?.trim()
        )
        if (!parked) {
            return Result.failure(
                IllegalStateException("Park before changing SLC offsets")
            )
        }
        val res = repo.updateSlcOffsets(SLC_TABLE.copyOf(), null)
        if (res.isFailure) {
            return Result.failure(
                res.exceptionOrNull()
                    ?: IllegalStateException("SLC offset write failed")
            )
        }
        return if (slcAtTarget(sg.fetchSlcOffsets())) {
            Result.success("SLC offsets restored to 0, 3, 4, 6, 7, 9, 9 — verified")
        } else {
            Result.failure(
                IllegalStateException(
                    "The comma accepted the SLC offsets but re-reading " +
                        "them doesn't match the table — check Speed limit assist"
                )
            )
        }
    }

    private fun errorText(resp: JSONObject?, code: Int): String {
        val server = resp?.optString("error", "")?.ifEmpty { null }
        return when {
            server != null -> server
            code == 401 -> "Sign in to Galaxy — settings need a local or Bluetooth connection"
            code == -1 || code == 0 -> "The comma didn't answer — check the connection"
            else -> "Comma answered HTTP $code"
        }
    }
}
