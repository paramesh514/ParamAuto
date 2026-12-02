package com.parampilot.auto

import org.json.JSONObject
import java.util.Locale

/**
 * Offline speed-limit maps (Galaxy-parity day 8, gap #29).
 *
 * Contract pinned from the StarPilot server source (origin/testing
 * dbca3b79d, verified 2026-12-02; the same endpoints exist on
 * origin/stable, so no CommaBranch gate applies):
 *
 * - GET /api/maps/setup answers the owner projection from
 *   galaxy/map_operations.py MapOperations.request('setup'):
 *   {"schemaVersion": 1, "packageReady": bool,
 *    "packageState": "ready"|"missing_binary"|"missing_manifest"|
 *    "invalid_package", "snapshotReady": bool,
 *    "selectedGeneration": ""|64-hex, "parked": bool,
 *    "freeDiskBytes": int, "maxTransferBytes": int,
 *    "maxNewDiskBytes": int}. packageReady is true exactly when
 *   packageState is "ready"; snapshotReady exactly when a
 *   generation is selected.
 * - GET /api/maps/catalog answers the same owner with op
 *   'catalog': {"regions": [{token, name, available, groups,
 *   bounds, unavailable}], "maxGroups": int>=1,
 *   "maxTransferBytes": int, "maxNewDiskBytes": int,
 *   "selectedGeneration": ""|64-hex}. A region token is
 *   "nation|us_state|ca_province|ru_district.<id>"; an available
 *   region carries a [lat0, lon0, lat1, lon1] bounds rectangle
 *   and no unavailable reason; an unavailable one carries
 *   "invalid_bounds"|"date_line_bounds"|"too_large" and no
 *   bounds. At most 500 regions, tokens unique.
 * - GET /api/maps/operation answers the live operation
 *   (op 'status'): {"schemaVersion": 1, "state":
 *   "idle"|"transferring"|"validating"|"selecting"|"completed"|
 *   "canceled"|"failed"|"interrupted"|"unavailable",
 *   "ownerSession": string, "operationId": string|null,
 *   "regionToken": string|null, "bounds": [4 numbers]|null,
 *   "completedGroups": int, "totalGroups": int,
 *   "transferredBytes": int, "transferBudgetBytes": int,
 *   "preparedGeneration": string|null,
 *   "selectedGeneration": ""|64-hex, "errorCode": string|null,
 *   "selectedForNextShadowStart": bool,
 *   "selectedSnapshot": null|{"generation", "storedBytes",
 *   "tileCount", "bounds"}}. A selected snapshot's generation
 *   is the selected generation with positive bytes and tiles
 *   and a real bounds rectangle; selectedForNextShadowStart is
 *   true only for a completed operation with such a snapshot.
 * - POST /api/maps/start takes exactly {"regionToken",
 *   "maxTransferBytes", "maxNewDiskBytes",
 *   "expectedCurrentGeneration"} (server-side
 *   galaxy/map_operations.py validate_action: regionToken a
 *   1-128-char string, budgets 0 < transfer <= 8 GiB and
 *   0 < disk <= 16 GiB, generation "" or 64-hex) and answers
 *   the fresh operation. The portal sends the catalog's own
 *   budgets verbatim and the operation's selected generation
 *   as the expected generation.
 * - POST /api/maps/cancel takes exactly {"operationId"}
 *   (1-80 chars of [a-zA-Z0-9_:-]) and answers the fresh
 *   operation.
 *
 * All five routes need a Galaxy session (401 "Sign in to
 * Galaxy" otherwise) and answer no-store. Owner refusals stay
 * distinct: 400 invalid_request/invalid_region/invalid_budget,
 * 409 busy/selection_changed/not_parked/operation_changed,
 * 503 package_unavailable/owner_unavailable and the rest.
 *
 * Validation mirrors the portal's validators
 * (galaxy/web/js/map-operations.js validSetup / validCatalog /
 * validOperation): a payload that fails any check parses to
 * null, and the dialog says the maps are unavailable instead
 * of showing a partial catalog that would read as the truth.
 *
 * GET /api/maps/status is NOT part of this surface: it is the
 * live mapd observation (schemaVersion 1, qualification
 * "unqualified", state, candidateSpeedMps, roadStatus, GPS
 * source/age, tileLoaded, producer restarts) shown only on the
 * portal's Navigation & Maps page in local mode — a live
 * observation, not the download manager.
 */
object OfflineMaps {

    /** GET path for the map-service setup projection. */
    const val SETUP_PATH = "/api/maps/setup"

    /** GET path for the downloadable-region catalog. */
    const val CATALOG_PATH = "/api/maps/catalog"

    /** GET path for the live map-operation state. */
    const val OPERATION_PATH = "/api/maps/operation"

    /** POST path to start a region download. */
    const val START_PATH = "/api/maps/start"

    /** POST path to cancel the running operation. */
    const val CANCEL_PATH = "/api/maps/cancel"

    /** Operation states the portal polls as "running". */
    val RUNNING_STATES = setOf("transferring", "validating", "selecting")

    /** States from which a new download may start. */
    val STARTABLE_STATES =
        setOf("idle", "completed", "canceled", "failed", "interrupted")

    private val GENERATION_REGEX = Regex("^(?:|[0-9a-f]{64})$")
    private val TOKEN_REGEX =
        Regex("^(?:nation|us_state|ca_province|ru_district)\\.[A-Za-z0-9_-]+$")
    private val OPERATION_ID_REGEX = Regex("^[a-zA-Z0-9_:-]{1,80}$")
    private val STATES = setOf(
        "idle", "transferring", "validating", "selecting", "completed",
        "canceled", "failed", "interrupted", "unavailable"
    )
    private val PACKAGE_STATES = setOf(
        "ready", "missing_binary", "missing_manifest", "invalid_package"
    )
    private val UNAVAILABLE_REASONS = setOf(
        "invalid_bounds", "date_line_bounds", "too_large"
    )
    private const val MAX_REGIONS = 500

    /** The map service's readiness, disk headroom and budgets. */
    data class Setup(
        val packageReady: Boolean,
        val packageState: String,
        val snapshotReady: Boolean,
        val selectedGeneration: String,
        val parked: Boolean,
        val freeDiskBytes: Long,
        val maxTransferBytes: Long,
        val maxNewDiskBytes: Long
    ) {
        /**
         * The portal's setup lines, in order: the readiness
         * sentence, the "what's next" sentence, and the storage
         * / parked sentence. The not-ready line is the portal's
         * own wording.
         */
        fun statusLines(): List<String> {
            val lines = mutableListOf(
                (if (packageReady) "Map service ready."
                else "Map service setup required.") + " " +
                    if (snapshotReady) {
                        "An offline map database is saved and selected " +
                            "for the next Maps service start."
                    } else if (packageReady) {
                        "Choose a region to download its maps."
                    } else {
                        "Update device software to set up offline maps."
                    }
            )
            if (!packageReady) {
                lines.add(
                    "The offline map service is unavailable. Update " +
                        "device software, then retry maps. Your saved " +
                        "map selection is retained."
                )
            }
            lines.add(
                "${formatBytes(freeDiskBytes)} available storage. " +
                    if (parked) "Parked downloads available."
                    else "Park to download maps."
            )
            return lines
        }
    }

    /** One downloadable map region from the catalog. */
    data class Region(
        val token: String,
        val name: String,
        val available: Boolean,
        val groups: Long,
        val bounds: List<Double>?,
        val unavailable: String?
    ) {
        /** The portal special-cases the whole-Canada region. */
        fun displayName(): String =
            if (token == "nation.CA") "Canada — All Canada" else name

        /** "Unavailable: too large" in the portal's words. */
        fun unavailableLine(): String? =
            unavailable?.let { "Unavailable: ${it.replace('_', ' ')}" }

        /** "us_state.Iowa · 12 groups", the row's second line. */
        fun detailLine(): String =
            "$token · $groups " + if (groups == 1L) "group" else "groups"

        fun isCanadian(): Boolean = token.startsWith("ca_province.")
        fun isRussian(): Boolean = token.startsWith("ru_district.")

        /**
         * The portal's region search: "Canada " prefixes
         * Canadian names, then name + token, case-insensitive
         * substring; a blank query matches everything.
         */
        fun matchesQuery(query: String): Boolean {
            val needle = query.trim().lowercase()
            if (needle.isEmpty()) return true
            val haystack =
                (if (isCanadian()) "Canada " else "") + "$name $token"
            return haystack.lowercase().contains(needle)
        }
    }

    /** The downloadable-region catalog with its budgets. */
    data class Catalog(
        val regions: List<Region>,
        val maxGroups: Long,
        val maxTransferBytes: Long,
        val maxNewDiskBytes: Long,
        val selectedGeneration: String
    ) {
        /** "<N> regions shown · Up to <X> transfer · <Y> new storage." */
        fun summaryLine(shown: Int): String =
            "$shown regions shown · Up to " +
                "${formatBytes(maxTransferBytes)} transfer · " +
                "${formatBytes(maxNewDiskBytes)} new storage."

        /** The catalog's available region with this token, if any. */
        fun availableRegion(token: String): Region? =
            regions.firstOrNull { it.token == token && it.available }
    }

    /** The saved offline map database behind a selection. */
    data class SelectedSnapshot(
        val generation: String,
        val storedBytes: Long,
        val tileCount: Long,
        val bounds: List<Double>
    ) {
        /** "<bytes> · <tiles> tiles" for the details list. */
        fun detailLine(): String =
            "${formatBytes(storedBytes)} · " +
                "${tileCount.toLong()} " +
                if (tileCount == 1L) "tile" else "tiles"
    }

    /** The live map operation the portal polls every 2.5 s. */
    data class Operation(
        val state: String,
        val ownerSession: String,
        val operationId: String?,
        val regionToken: String?,
        val bounds: List<Double>?,
        val completedGroups: Long,
        val totalGroups: Long,
        val transferredBytes: Long,
        val transferBudgetBytes: Long,
        val preparedGeneration: String?,
        val selectedGeneration: String,
        val errorCode: String?,
        val selectedForNextShadowStart: Boolean,
        val selectedSnapshot: SelectedSnapshot?
    ) {
        fun isRunning(): Boolean = state in RUNNING_STATES
        fun canStart(): Boolean = state in STARTABLE_STATES
        fun canCancel(): Boolean =
            operationId != null && state in RUNNING_STATES

        /** "Transferring" — the portal shows the raw state. */
        fun stateLabel(): String =
            state.replaceFirstChar { it.uppercaseChar() }

        /** The portal's operation details, in display order. */
        fun detailLines(): List<String> {
            val lines = mutableListOf("Operation: ${stateLabel()}")
            lines.add(
                "Selected map: " +
                    if (selectedGeneration.isNotEmpty()) "Saved selection"
                    else "None"
            )
            regionToken?.let { lines.add("Region: $it") }
            if (isRunning()) {
                lines.add(
                    "Progress: $completedGroups of $totalGroups " +
                        "areas prepared"
                )
                lines.add(
                    "Transferred: ${formatBytes(transferredBytes)} of " +
                        "${formatBytes(transferBudgetBytes)} cap"
                )
            }
            return lines
        }

        /** The portal's note once a download is saved on the comma. */
        fun savedNote(): String? =
            if (selectedForNextShadowStart) {
                "Download complete and saved on this comma. The map " +
                    "database is selected for the next Maps service start."
            } else if (selectedGeneration.isNotEmpty()) {
                "An offline map database is saved and selected for " +
                    "the next Maps service start."
            } else {
                null
            }
    }

    /** The exact POST /api/maps/start body — no other keys. */
    fun startPayload(
        regionToken: String,
        maxTransferBytes: Long,
        maxNewDiskBytes: Long,
        expectedCurrentGeneration: String
    ): JSONObject = JSONObject().apply {
        put("regionToken", regionToken)
        put("maxTransferBytes", maxTransferBytes)
        put("maxNewDiskBytes", maxNewDiskBytes)
        put("expectedCurrentGeneration", expectedCurrentGeneration)
    }

    /** The exact POST /api/maps/cancel body — no other keys. */
    fun cancelPayload(operationId: String): JSONObject =
        JSONObject().apply { put("operationId", operationId) }

    /**
     * The portal's start guard: the operation must be idle
     * enough to start, the region must be available and listed
     * in the catalog. The busy flag and the selection check live
     * with the caller (see [selectionMatches]).
     */
    fun canStartRegion(
        operation: Operation?,
        catalog: Catalog?,
        region: Region?
    ): Boolean {
        if (operation == null || catalog == null || region == null) {
            return false
        }
        if (!operation.canStart()) return false
        if (!region.available) return false
        return catalog.regions.any {
            it.token == region.token && it.available
        }
    }

    /**
     * The portal re-checks the review-time selection before
     * starting: the operation's selected generation and owner
     * session must still be the ones the review was opened
     * against, or the map selection changed under the user.
     */
    fun selectionMatches(
        operation: Operation,
        selectedGeneration: String,
        ownerSession: String
    ): Boolean =
        operation.selectedGeneration == selectedGeneration &&
            operation.ownerSession == ownerSession

    /**
     * The portal's formatBytes (map-operations.js): "Unavailable"
     * for a non-integer, otherwise B / KiB / MiB / GiB with one
     * decimal above bytes.
     */
    fun formatBytes(value: Long?): String {
        if (value == null || value < 0) return "Unavailable"
        return when {
            value < 1024 -> "$value B"
            value < 1024L * 1024 ->
                String.format(Locale.US, "%.1f KiB", value / 1024.0)
            value < 1024L * 1024 * 1024 ->
                String.format(Locale.US, "%.1f MiB", value / (1024.0 * 1024.0))
            else -> String.format(
                Locale.US, "%.1f GiB",
                value / (1024.0 * 1024.0 * 1024.0)
            )
        }
    }

    /**
     * "latitude 33°–49°, longitude -125°–-66°", or "extent
     * unavailable" when there is no bounds rectangle.
     */
    fun formatBounds(bounds: List<Double>?): String =
        if (bounds != null && isBounds(bounds)) {
            "latitude ${trimDouble(bounds[0])}°–${trimDouble(bounds[2])}°, " +
                "longitude ${trimDouble(bounds[1])}°–${trimDouble(bounds[3])}°"
        } else {
            "extent unavailable"
        }

    /** The portal's review text for a region, budgets filled in. */
    fun reviewText(region: Region, catalog: Catalog): String {
        val groupWord = if (region.groups == 1L) "group" else "groups"
        return "${region.displayName()} covers an approximate rectangle " +
            "(${formatBounds(region.bounds)}), ${region.groups} " +
            "$groupWord. This can transfer up to " +
            "${formatBytes(catalog.maxTransferBytes)} and use up to " +
            "${formatBytes(catalog.maxNewDiskBytes)} of new disk " +
            "space. Existing regions are kept; overlapping areas " +
            "are refreshed. The combined map is selected for the " +
            "next map service start."
    }

    /**
     * The portal's operation error label (ERROR_LABELS); anything
     * unlisted reads as "Review this operation in Galaxy".
     */
    fun errorLabel(code: String?): String = when (code) {
        "canceled" -> "Canceled"
        "interrupted" -> "Interrupted"
        "selection_changed" -> "The saved selection changed"
        "not_parked" -> "Parked availability was lost"
        "package_unavailable" -> "The map package is unavailable"
        "process_failed" -> "Map preparation failed"
        "unavailable" -> "Map manager unavailable"
        else -> "Review this operation in Galaxy"
    }

    /**
     * The portal's 409 action errors (ACTION_ERRORS): the
     * message for a refused start/cancel, or null when the
     * server's own error text should be shown instead.
     */
    fun actionError(code: String?): String? = when (code) {
        "busy" -> "Another map download is running. " +
            "Check its progress below."
        "selection_changed" -> "The selected map changed. " +
            "Refresh and review the region again."
        "not_parked" -> "Map downloads need a fresh parked " +
            "status. Refresh and try again."
        "operation_changed" -> "This map download changed. " +
            "Refresh its status before trying again."
        else -> null
    }

    /**
     * Parses a GET /api/maps/setup payload. Null when the
     * payload fails any of the portal's validity checks.
     */
    fun parseSetup(json: JSONObject?): Setup? {
        if (json == null) return null
        if (!isInt(json.opt("schemaVersion")) ||
            (json.opt("schemaVersion") as Number).toInt() != 1
        ) return null
        val packageReady = json.opt("packageReady")
        if (packageReady !is Boolean) return null
        val packageState = json.opt("packageState")
        if (packageState !is String ||
            packageState !in PACKAGE_STATES
        ) return null
        if (packageReady != (packageState == "ready")) return null
        val snapshotReady = json.opt("snapshotReady")
        if (snapshotReady !is Boolean) return null
        val generation = json.opt("selectedGeneration")
        if (generation !is String || !GENERATION_REGEX.matches(generation)) {
            return null
        }
        if (snapshotReady != generation.isNotEmpty()) return null
        val parked = json.opt("parked")
        if (parked !is Boolean) return null
        val freeDisk = json.opt("freeDiskBytes")
        val maxTransfer = json.opt("maxTransferBytes")
        val maxDisk = json.opt("maxNewDiskBytes")
        if (!isSafeInteger(freeDisk) || !isSafeInteger(maxTransfer) ||
            !isSafeInteger(maxDisk)
        ) return null
        return Setup(
            packageReady = packageReady,
            packageState = packageState,
            snapshotReady = snapshotReady,
            selectedGeneration = generation,
            parked = parked,
            freeDiskBytes = (freeDisk as Number).toLong(),
            maxTransferBytes = (maxTransfer as Number).toLong(),
            maxNewDiskBytes = (maxDisk as Number).toLong()
        )
    }

    /**
     * Parses a GET /api/maps/catalog payload. Null when the
     * payload fails any of the portal's validity checks.
     */
    fun parseCatalog(json: JSONObject?): Catalog? {
        if (json == null) return null
        val regionsJson = json.optJSONArray("regions") ?: return null
        if (regionsJson.length() > MAX_REGIONS) return null
        val maxGroups = json.opt("maxGroups")
        if (!isSafeInteger(maxGroups) || (maxGroups as Number).toLong() < 1) {
            return null
        }
        val maxTransfer = json.opt("maxTransferBytes")
        val maxDisk = json.opt("maxNewDiskBytes")
        if (!isSafeInteger(maxTransfer) || !isSafeInteger(maxDisk)) {
            return null
        }
        val generation = json.opt("selectedGeneration")
        if (generation !is String || !GENERATION_REGEX.matches(generation)) {
            return null
        }
        val regions = ArrayList<Region>(regionsJson.length())
        val seenTokens = HashSet<String>()
        for (i in 0 until regionsJson.length()) {
            val region = parseRegion(regionsJson.optJSONObject(i))
                ?: return null
            if (!seenTokens.add(region.token)) return null
            if (region.available && region.groups > (maxGroups as Number).toLong()) {
                return null
            }
            regions.add(region)
        }
        return Catalog(
            regions = regions,
            maxGroups = (maxGroups as Number).toLong(),
            maxTransferBytes = (maxTransfer as Number).toLong(),
            maxNewDiskBytes = (maxDisk as Number).toLong(),
            selectedGeneration = generation
        )
    }

    private fun parseRegion(obj: JSONObject?): Region? {
        if (obj == null) return null
        val token = obj.opt("token")
        if (token !is String || token.length > 73 ||
            !TOKEN_REGEX.matches(token)
        ) return null
        val name = obj.opt("name")
        if (name !is String || name.trim().isEmpty() || name.length > 128) {
            return null
        }
        val available = obj.opt("available")
        if (available !is Boolean) return null
        val groups = obj.opt("groups")
        if (!isSafeInteger(groups)) return null
        val unavailable = obj.opt("unavailable")
        if (available) {
            if (!obj.has("bounds")) return null
            val bounds = parseBounds(obj.opt("bounds")) ?: return null
            if (unavailable != null && unavailable !== JSONObject.NULL) {
                return null
            }
            return Region(
                token = token,
                name = name,
                available = true,
                groups = (groups as Number).toLong(),
                bounds = bounds,
                unavailable = null
            )
        }
        if (unavailable !is String || unavailable !in UNAVAILABLE_REASONS) {
            return null
        }
        return Region(
            token = token,
            name = name,
            available = false,
            groups = (groups as Number).toLong(),
            bounds = null,
            unavailable = unavailable
        )
    }

    /**
     * Parses a GET /api/maps/operation payload. Null when the
     * payload fails any of the portal's validity checks.
     */
    fun parseOperation(json: JSONObject?): Operation? {
        if (json == null) return null
        if (!isInt(json.opt("schemaVersion")) ||
            (json.opt("schemaVersion") as Number).toInt() != 1
        ) return null
        val state = json.opt("state")
        if (state !is String || state !in STATES) return null
        val ownerSession = json.opt("ownerSession")
        if (ownerSession !is String || ownerSession.length > 128) return null
        val operationId = json.opt("operationId")
        if (!isNullableText(operationId, 128)) return null
        val regionToken = json.opt("regionToken")
        if (!isNullableText(regionToken, 128)) return null
        val bounds = if (json.isNull("bounds")) {
            null
        } else {
            parseBounds(json.opt("bounds")) ?: return null
        }
        val completed = json.opt("completedGroups")
        val total = json.opt("totalGroups")
        if (!isSafeInteger(completed) || !isSafeInteger(total)) return null
        if ((completed as Number).toLong() > (total as Number).toLong()) {
            return null
        }
        val transferred = json.opt("transferredBytes")
        val budget = json.opt("transferBudgetBytes")
        if (!isSafeInteger(transferred) || !isSafeInteger(budget)) {
            return null
        }
        val prepared = json.opt("preparedGeneration")
        if (!isNullableText(prepared, 128)) return null
        val generation = json.opt("selectedGeneration")
        if (generation !is String || !GENERATION_REGEX.matches(generation)) {
            return null
        }
        val errorCode = json.opt("errorCode")
        if (!isNullableText(errorCode, 128)) return null
        val selectedForNext = json.opt("selectedForNextShadowStart")
        if (selectedForNext !is Boolean) return null
        val snapshotJson = if (json.isNull("selectedSnapshot")) {
            null
        } else {
            json.optJSONObject("selectedSnapshot") ?: return null
        }
        val snapshot = if (snapshotJson == null) {
            null
        } else {
            parseSnapshot(snapshotJson, generation) ?: return null
        }
        if (selectedForNext &&
            (state != "completed" || snapshot == null)
        ) return null
        return Operation(
            state = state,
            ownerSession = ownerSession,
            operationId = textOrNull(operationId),
            regionToken = textOrNull(regionToken),
            bounds = bounds,
            completedGroups = (completed as Number).toLong(),
            totalGroups = (total as Number).toLong(),
            transferredBytes = (transferred as Number).toLong(),
            transferBudgetBytes = (budget as Number).toLong(),
            preparedGeneration = textOrNull(prepared),
            selectedGeneration = generation,
            errorCode = textOrNull(errorCode),
            selectedForNextShadowStart = selectedForNext,
            selectedSnapshot = snapshot
        )
    }

    private fun parseSnapshot(obj: JSONObject, generation: String): SelectedSnapshot? {
        val snapshotGeneration = obj.opt("generation")
        if (snapshotGeneration !is String ||
            snapshotGeneration != generation
        ) return null
        val stored = obj.opt("storedBytes")
        val tiles = obj.opt("tileCount")
        if (!isSafeInteger(stored) || (stored as Number).toLong() <= 0) {
            return null
        }
        if (!isSafeInteger(tiles) || (tiles as Number).toLong() <= 0) {
            return null
        }
        val bounds = parseBounds(obj.opt("bounds")) ?: return null
        return SelectedSnapshot(
            generation = snapshotGeneration,
            storedBytes = (stored as Number).toLong(),
            tileCount = (tiles as Number).toLong(),
            bounds = bounds
        )
    }

    /**
     * The portal's bounds: null, or [lat0, lon0, lat1, lon1]
     * with lat0 >= -90, lat1 <= 90, lon0 >= -180, lon1 <= 180,
     * lat0 < lat1 and lon0 < lon1.
     */
    private fun parseBounds(value: Any?): List<Double>? {
        val array = when (value) {
            is org.json.JSONArray -> value
            else -> return null
        }
        if (array.length() != 4) return null
        val numbers = ArrayList<Double>(4)
        for (i in 0 until 4) {
            val n = array.opt(i)
            if (n !is Number || !n.toDouble().isFinite()) return null
            numbers.add(n.toDouble())
        }
        return if (isBounds(numbers)) numbers else null
    }

    private fun isBounds(bounds: List<Double>): Boolean =
        bounds.size == 4 &&
            bounds[0] >= -90.0 && bounds[2] <= 90.0 &&
            bounds[1] >= -180.0 && bounds[3] <= 180.0 &&
            bounds[0] < bounds[2] && bounds[1] < bounds[3]

    /** A safe integer >= 0 (the portal's `integer`). */
    private fun isSafeInteger(value: Any?): Boolean =
        value is Number && value.toDouble().isFinite() &&
            value.toDouble() >= 0.0 &&
            value.toDouble() % 1.0 == 0.0 &&
            value.toDouble() <= 9007199254740991.0

    /** An integer-valued number (schemaVersion is exactly 1). */
    private fun isInt(value: Any?): Boolean =
        value is Number && value.toDouble().isFinite() &&
            value.toDouble() % 1.0 == 0.0

    /** Null, or a string within [limit] (the portal's `nullableText`). */
    private fun isNullableText(value: Any?, limit: Int): Boolean =
        value == null || value === JSONObject.NULL ||
            (value is String && value.length <= limit)

    private fun textOrNull(value: Any?): String? =
        if (value is String) value else null

    /** "33" for 33.0, "33.5" for 33.5 — bounds never read "33.0°". */
    private fun trimDouble(value: Double): String =
        if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
}
