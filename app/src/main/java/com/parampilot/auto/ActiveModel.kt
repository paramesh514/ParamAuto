package com.parampilot.auto

import org.json.JSONObject

/**
 * Active driving model extraction (Feature 15) from the
 * GET /api/models/manager payload. The manager's per-model entries carry
 * value/label plus state flags; different Dom builds mark the active
 * entry with "active", "selected", or "current", and some expose a
 * top-level pointer instead. All spellings are tried; when none is
 * present the caller falls back to ModelManagerRepository.getActiveModel()
 * (/api/models/status). Returns the display label, else the model id.
 *
 * The current Dom manager snapshot carries the authoritative actives as
 * top-level fields (models/manager.py snapshot()): "activeSmallModel"
 * and "activeBigModel" are the two profile picks (the comma keeps one
 * active small model and one active big model), and "currentModel" is
 * the pick actually in effect (the big one when an external GPU is
 * present and a big model is chosen, otherwise the small one). Each
 * model entry also carries "small" (true unless the model requires the
 * external GPU). [actives], [badgeFor] and [sizeClass] surface those on
 * the Driving models page (Param, 2026-11-20).
 */
object ActiveModel {

    internal const val KEY_MODELS = "models"
    internal const val KEY_JETSON_MODELS = "jetsonModels"

    /** Manager payload arrays carrying model entries, catalog first. */
    internal val MODEL_ARRAY_KEYS = listOf(KEY_MODELS, KEY_JETSON_MODELS)

    /** optString that treats an explicit JSON null as absent (org.json returns "null"). */
    fun cleanString(json: JSONObject, key: String): String =
        if (json.isNull(key)) "" else json.optString(key, "").trim()

    fun extract(managerJson: JSONObject?): String? {
        if (managerJson == null) return null

        // Top-level pointers first.
        for (key in listOf("activeModel", "active", "currentModel")) {
            val v = cleanString(managerJson, key)
            if (v.isNotEmpty()) {
                // "currentModel" is a model id, not a display name:
                // resolve it to the entry's label when the payload
                // carries the models array too.
                if (key == "currentModel") {
                    labelForValue(managerJson, v)?.let { return it }
                }
                return v
            }
        }
        managerJson.optJSONObject("current")?.let { current ->
            val label = cleanString(current, "label")
                .ifEmpty { cleanString(current, "model") }
                .ifEmpty { cleanString(current, "active") }
            if (label.isNotEmpty()) return label
        }

        for (key in MODEL_ARRAY_KEYS) {
            val models = managerJson.optJSONArray(key) ?: continue
            for (i in 0 until models.length()) {
                val m = models.optJSONObject(i) ?: continue
                val marked = m.optBoolean("active", false) ||
                    m.optBoolean("selected", false) ||
                    m.optBoolean("current", false)
                if (!marked) continue
                val name = cleanString(m, "label")
                    .ifEmpty { cleanString(m, "value") }
                if (name.isNotEmpty()) return name
            }
        }
        return null
    }

    /** The label of the model entry whose value is [value], or null. */
    fun labelForValue(managerJson: JSONObject?, value: String): String? {
        if (managerJson == null || value.isEmpty()) return null
        // Jetson big models live in their own list (StarPilot
        // 2026-12-19); an active Jetlink pick names one of those.
        for (key in MODEL_ARRAY_KEYS) {
            val models = managerJson.optJSONArray(key) ?: continue
            for (i in 0 until models.length()) {
                val m = models.optJSONObject(i) ?: continue
                if (cleanString(m, "value") == value) {
                    val label = cleanString(m, "label")
                    if (label.isNotEmpty()) return label
                }
            }
        }
        return null
    }

    /** The manager snapshot's three active-model pointers (ids). */
    data class ManagerActives(
        val activeSmall: String?,
        val activeBig: String?,
        val current: String?,
        /** Jetlink (not Chestnut) chooses the big model right now. */
        val jetlinkBig: Boolean = false
    )

    fun actives(managerJson: JSONObject?): ManagerActives {
        if (managerJson == null) return ManagerActives(null, null, null)
        fun pointer(key: String): String? =
            cleanString(managerJson, key).ifEmpty { null }
        return ManagerActives(
            activeSmall = pointer("activeSmallModel"),
            activeBig = pointer("activeBigModel"),
            current = pointer("currentModel"),
            jetlinkBig = managerJson.optBoolean("jetlinkBig", false)
        )
    }

    /**
     * The badge for a model row: "Active" for the model actually in
     * effect, otherwise "Active Big" / "Active Small" for the profile
     * pick that is not in effect, or null when the model is not an
     * active pick at all.
     */
    fun badgeFor(value: String, actives: ManagerActives): String? = when {
        value.isEmpty() -> null
        value == actives.current -> "Active"
        value == actives.activeBig -> "Active Big"
        value == actives.activeSmall -> "Active Small"
        else -> null
    }

    /** The comma's own size class for a model: small unless it needs the external GPU. */
    fun sizeClass(small: Boolean): String = if (small) "Small" else "Big"

    /**
     * The /api/models/active profile slot a model belongs to: the
     * comma requires the payload's profile to match the model's own
     * size class (Dom models/manager.py) — small models activate in
     * the "small" slot, big (external-GPU) models in "big".
     */
    fun profileFor(small: Boolean): String = if (small) "small" else "big"

    /** Where a Jetson model's ONNX is, in the sheet's words; null when unknown. */
    fun jetsonWhereText(where: String?): String? = when (where) {
        "jetson" -> "Built on the Jetson"
        "comma" -> "Already on the comma"
        "download" -> "Jetson downloads it if needed"
        else -> null
    }

    /** Row subtitle on the Driving models sheet. */
    fun subtitleFor(item: GalaxyModelItem, jetlinkBig: Boolean = false): String {
        val base = if (item.jetsonOnly) {
            val where = jetsonWhereText(item.jetsonWhere)
            if (where != null) "Big · Jetson · $where" else "Big · Jetson"
        } else {
            "${item.value} · ${sizeClass(item.small)}"
        }
        if (item.selectable) return base
        val note = item.unavailableReason?.takeIf { it.isNotBlank() }
            ?: if (!item.jetsonOnly && !item.small && jetlinkBig) {
                "Not selectable while Jetlink chooses Big"
            } else {
                "Not selectable"
            }
        return "$base · $note"
    }

    /**
     * Why tapping this row cannot select it, or null when it can.
     * StarPilot 2026-12-19: while Jetlink chooses the big model,
     * catalog (Chestnut) big models come back selectable=false and
     * the server rejects picking one — explain instead of firing a
     * doomed activation. A Jetson row is selectable only in that
     * same Jetlink mode.
     */
    fun notSelectableReason(item: GalaxyModelItem, jetlinkBig: Boolean = false): String? {
        if (item.selectable) return null
        item.unavailableReason?.takeIf { it.isNotBlank() }?.let { return it }
        return when {
            item.jetsonOnly && jetlinkBig ->
                "This Jetson model cannot be selected right now"
            item.jetsonOnly -> "Turn on Jetlink to use this Jetson model"
            !item.small && jetlinkBig ->
                "Jetlink chooses the big model — pick a Jetson model instead"
            else -> "This model cannot be selected right now"
        }
    }
}
