package com.parampilot.auto

import org.json.JSONObject

/**
 * Model Laboratory pair configuration (tracker idea #18,
 * 2026-12-19): one model drives lateral control, another drives
 * longitudinal, configured from the app instead of only the Galaxy
 * web UI.
 *
 * Contract verified at source against StarPilot
 * `openpilot/starpilot/models/laboratory.py` (testing) and the
 * Galaxy server routes:
 * - GET /api/models/laboratory -> snapshot {schemaVersion,
 *   chestnutReady, isOnroad, configuration {enabled, lateralModel,
 *   longitudinalModel}, configurationError, runtimeSupported,
 *   runtimeUnavailableReason, runtime {...}, download {model,
 *   progress, downloading, jobId, ...}, summary, models [...],
 *   capabilities {configure, download, delete, cancel, refresh}}.
 *   Each model row carries value/label/version/small plus
 *   modelLabEligible / modelLabChestnut /
 *   modelLabArtifactAvailable / modelLabArtifactInstalled /
 *   checking / modelLabStatus / modelLabReason / artifactSize.
 * - POST /api/models/laboratory with EXACTLY {enabled,
 *   lateralModel, longitudinalModel} saves the pair and answers
 *   the fresh snapshot plus "message". Enabling requires two
 *   different supported models, not both Big (external-GPU), at
 *   least one with a Chestnut variant, a supported runtime, a
 *   firmware-ready Chestnut, and both artifacts downloaded and
 *   verified. Saving a disabled pair only requires any named
 *   models to be supported. Any configure is refused while a
 *   model download is running.
 * - POST /api/models/laboratory/download with EXACTLY {model}
 *   downloads that model's laboratory artifact (parked only).
 *
 * This object is the pure layer: parsing, the client-side mirror
 * of the server's pair rules (so the sheet can say why Enable is
 * blocked before a round-trip; the server stays authoritative),
 * and payload building. Transport lives in
 * [ModelManagerRepository]; the sheet lives in SettingsDialogs.
 */
object ModelLaboratory {

    /** Server wording for the both-Big refusal, mirrored verbatim. */
    const val BIG_PAIR_UNAVAILABLE =
        "Two Big models cannot run together at the required speed. " +
            "Choose a Small model for one role."

    data class LabModel(
        val value: String,
        val label: String,
        val version: String,
        /** True unless the model needs the external GPU ("Big"). */
        val small: Boolean,
        val eligible: Boolean,
        /** Has a Chestnut (eGPU) variant the pair can run on. */
        val chestnut: Boolean,
        val artifactAvailable: Boolean,
        val artifactInstalled: Boolean,
        val checking: Boolean,
        val status: String,
        val reason: String,
        val artifactSizeBytes: Long
    ) {
        /** Downloaded and verified on the comma, ready to pair. */
        val ready: Boolean get() = eligible && artifactInstalled && !checking

        /** Picker/status suffix: size, Chestnut variant, artifact state. */
        fun stateLabel(): String {
            val size = if (small) "Small" else "Big"
            val variant = if (chestnut) "Chestnut" else "no Chestnut"
            val state = when {
                !eligible -> "not combinable"
                checking -> "checking download"
                artifactInstalled -> "ready"
                artifactAvailable -> "needs download"
                else -> "no artifact published"
            }
            return "$size · $variant · $state"
        }

        /** "123 MB" / "<1 MB" / "" when the size is unknown. */
        fun sizeLabel(): String = when {
            artifactSizeBytes <= 0L -> ""
            artifactSizeBytes < 1_000_000L -> "<1 MB"
            else -> "${(artifactSizeBytes + 500_000L) / 1_000_000L} MB"
        }
    }

    data class Snapshot(
        val enabled: Boolean,
        val lateralModel: String,
        val longitudinalModel: String,
        val configurationError: String,
        val runtimeSupported: Boolean,
        val runtimeUnavailableReason: String,
        val chestnutReady: Boolean,
        val isOnroad: Boolean,
        val runtimeActive: Boolean,
        val runtimeError: String,
        val downloading: Boolean,
        val downloadModel: String,
        val downloadProgress: String,
        /** download.jobId — names the job a cancel must cite. */
        val downloadJobId: String = "",
        /** capabilities.cancel; null when omitted by older builds. */
        val cancelAvailable: Boolean? = null,
        val models: List<LabModel>
    ) {
        private val byValue: Map<String, LabModel> =
            models.associateBy { it.value }

        fun model(value: String): LabModel? = byValue[value]

        /** Eligible models, ready ones first, then by label. */
        fun pickable(): List<LabModel> = models
            .filter { it.eligible }
            .sortedWith(
                compareByDescending<LabModel> { it.ready }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
            )

        /** A cancel button can actually be offered. */
        val canCancelDownload: Boolean
            get() = downloading && cancelAvailable != false &&
                downloadJobId.isNotBlank()

        fun labelFor(value: String): String =
            model(value)?.label?.ifEmpty { value } ?: value
    }

    /**
     * Null-safe text read: Android's optString returns the literal
     * string "null" for a JSON null value, which would corrupt
     * empty pair fields and fail 2xx replies carrying
     * "error": null. JSON null and absent both read as "".
     */
    fun optText(json: JSONObject?, key: String): String =
        if (json == null || json.isNull(key)) ""
        else json.optString(key, "").trim()

    /** The server's error words from a reply, or null when none. */
    fun serverError(json: JSONObject?): String? =
        optText(json, "error").ifEmpty { null }

    /**
     * Parses a laboratory snapshot. Returns null when the payload
     * is absent or carries neither a configuration nor a models
     * array — an older comma without the endpoint must read as
     * "unavailable", never as an invented disabled pair.
     */
    fun parse(json: JSONObject?): Snapshot? {
        if (json == null) return null
        val config = json.optJSONObject("configuration")
        val modelsArr = json.optJSONArray("models")
        if (config == null && modelsArr == null) return null
        val models = mutableListOf<LabModel>()
        val seen = HashSet<String>()
        if (modelsArr != null) {
            for (i in 0 until modelsArr.length()) {
                val m = modelsArr.optJSONObject(i) ?: continue
                val value = optText(m, "value")
                if (value.isEmpty() || !seen.add(value)) continue
                models.add(
                    LabModel(
                        value = value,
                        label = optText(m, "label").ifEmpty { value },
                        version = optText(m, "version"),
                        small = m.optBoolean("small", true),
                        eligible = m.optBoolean("modelLabEligible", false),
                        chestnut = m.optBoolean("modelLabChestnut", false),
                        artifactAvailable =
                            m.optBoolean("modelLabArtifactAvailable", false),
                        artifactInstalled =
                            m.optBoolean("modelLabArtifactInstalled", false),
                        checking = m.optBoolean("checking", false),
                        status = optText(m, "modelLabStatus"),
                        reason = optText(m, "modelLabReason"),
                        artifactSizeBytes = m.optLong("artifactSize", 0L).coerceAtLeast(0L)
                    )
                )
            }
        }
        val runtime = json.optJSONObject("runtime")
        val download = json.optJSONObject("download")
        return Snapshot(
            // Only a real JSON boolean counts as enabled; a
            // missing/stringly value never invents a live pair.
            enabled = config?.opt("enabled") as? Boolean ?: false,
            lateralModel = optText(config, "lateralModel"),
            longitudinalModel = optText(config, "longitudinalModel"),
            configurationError = optText(json, "configurationError"),
            runtimeSupported = json.optBoolean("runtimeSupported", false),
            runtimeUnavailableReason = optText(json, "runtimeUnavailableReason"),
            chestnutReady = json.optBoolean("chestnutReady", false),
            isOnroad = json.optBoolean("isOnroad", false),
            runtimeActive = runtime?.optBoolean("active", false) ?: false,
            runtimeError = optText(runtime, "error"),
            downloading = download?.optBoolean("downloading", false) ?: false,
            downloadModel = optText(download, "model"),
            downloadProgress = optText(download, "progress"),
            downloadJobId = optText(download, "jobId"),
            cancelAvailable =
                json.optJSONObject("capabilities")
                    ?.opt("cancel") as? Boolean,
            models = models
        )
    }

    /** The exact configure payload: three keys, nothing else. */
    fun configureBody(
        enabled: Boolean,
        lateralModel: String,
        longitudinalModel: String
    ): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("lateralModel", lateralModel.trim())
        .put("longitudinalModel", longitudinalModel.trim())

    /** The exact laboratory-download payload: one key. */
    fun downloadBody(model: String): JSONObject =
        JSONObject().put("model", model.trim())

    /** The one download-wait line, shared by blocker + sheet. */
    fun downloadWaitMessage(snapshot: Snapshot): String =
        if (snapshot.canCancelDownload) {
            "Wait for the model download to finish or cancel it, then tap Refresh"
        } else {
            "Wait for the model download to finish, then tap Refresh"
        }

    /**
     * Why this pair cannot be saved as requested, or null when it
     * can. Mirrors the server's order: supported models first,
     * then (for enabling) distinctness, the both-Big rule, the
     * Chestnut-variant rule, runtime, Chestnut readiness, and
     * verified artifacts. A running download blocks any configure.
     */
    fun configureBlocker(
        snapshot: Snapshot,
        enabled: Boolean,
        lateralModel: String,
        longitudinalModel: String
    ): String? {
        if (snapshot.downloading) {
            return downloadWaitMessage(snapshot)
        }
        val lateral = lateralModel.trim()
        val longitudinal = longitudinalModel.trim()
        for (value in listOf(lateral, longitudinal)) {
            if (value.isNotEmpty() && snapshot.model(value)?.eligible != true) {
                return "Choose supported models for the laboratory pair"
            }
        }
        if (!enabled) return null
        if (lateral.isEmpty() || longitudinal.isEmpty()) {
            return "Choose a lateral and a longitudinal model"
        }
        if (lateral == longitudinal) return "Choose two different models"
        val lat = snapshot.model(lateral)
            ?: return "Choose supported models for the laboratory pair"
        val lon = snapshot.model(longitudinal)
            ?: return "Choose supported models for the laboratory pair"
        if (!lat.small && !lon.small) return BIG_PAIR_UNAVAILABLE
        if (!lat.chestnut && !lon.chestnut) {
            return "Choose at least one model with a Chestnut variant"
        }
        if (!snapshot.runtimeSupported) {
            return snapshot.runtimeUnavailableReason.ifEmpty {
                "Pair inference is not available in this build yet."
            }
        }
        if (!snapshot.chestnutReady) {
            return "Connect a firmware-ready Chestnut to enable this pair"
        }
        val missing = listOf(lat, lon).filter { !it.ready }
        if (missing.isNotEmpty()) {
            // Name only the models in the blocking bucket, permanent
            // blockers before transient ones.
            val unpublished = missing.filter { !it.artifactAvailable }
            if (unpublished.isNotEmpty()) {
                return "No laboratory artifact is published for " +
                    unpublished.joinToString(" and ") { it.label } + " yet"
            }
            val checking = missing.filter { it.checking }
            if (checking.isNotEmpty()) {
                return "Still checking the downloaded artifact (" +
                    checking.joinToString(" and ") { it.label } +
                    ") — try again in a moment"
            }
            return "Download and verify " +
                missing.joinToString(" and ") { it.label } + " first"
        }
        return null
    }

    /**
     * Chosen models whose laboratory artifact still needs a
     * download before the pair can enable: eligible, published,
     * not installed, not already checking/downloading.
     */
    fun downloadable(
        snapshot: Snapshot,
        lateralModel: String,
        longitudinalModel: String
    ): List<LabModel> {
        if (snapshot.downloading) return emptyList()
        return listOf(lateralModel.trim(), longitudinalModel.trim())
            .distinct()
            .mapNotNull { snapshot.model(it) }
            .filter {
                it.eligible && it.artifactAvailable &&
                    !it.artifactInstalled && !it.checking
            }
    }

    /** True when [snapshot] already holds exactly this pair state. */
    fun matches(
        snapshot: Snapshot?,
        enabled: Boolean,
        lateralModel: String,
        longitudinalModel: String
    ): Boolean = snapshot != null &&
        snapshot.enabled == enabled &&
        snapshot.lateralModel == lateralModel.trim() &&
        snapshot.longitudinalModel == longitudinalModel.trim()

    /**
     * One-line pair summary for the Driving models sheet:
     * "Pair on: <lateral> + <longitudinal>",
     * "Pair saved (off): ...", or "No pair saved".
     */
    fun summaryLine(snapshot: Snapshot): String {
        val lat = snapshot.lateralModel
        val lon = snapshot.longitudinalModel
        if (lat.isEmpty() && lon.isEmpty()) return "No pair saved"
        val pair = when {
            lat.isNotEmpty() && lon.isNotEmpty() ->
                "${snapshot.labelFor(lat)} + ${snapshot.labelFor(lon)}"
            lat.isNotEmpty() -> "lateral ${snapshot.labelFor(lat)}"
            else -> "longitudinal ${snapshot.labelFor(lon)}"
        }
        return if (snapshot.enabled) "Pair on: $pair" else "Pair saved (off): $pair"
    }

    /**
     * The selection to send when turning the pair off: eligible
     * picks are kept, a pick that left the catalog or became
     * ineligible is cleared — the server rejects even a disabled
     * save naming an unsupported model, so keeping it would trap
     * the pair on with no way to disable it.
     */
    fun turnOffSelection(
        snapshot: Snapshot,
        lateralModel: String,
        longitudinalModel: String
    ): Pair<String, String> {
        fun keep(value: String): String =
            value.trim().takeIf { snapshot.model(it)?.eligible == true } ?: ""
        return keep(lateralModel) to keep(longitudinalModel)
    }

    /**
     * True when a fresh snapshot proves a laboratory download
     * actually started (or already landed) after an ambiguous or
     * 5xx download reply.
     */
    fun downloadReconciled(snapshot: Snapshot?, model: String): Boolean {
        if (snapshot == null) return false
        val value = model.trim()
        return (snapshot.downloading && snapshot.downloadModel == value) ||
            snapshot.model(value)?.artifactInstalled == true
    }

    /** Journal verification line for a confirmed pair write. */
    fun journalLine(
        enabled: Boolean,
        lateralModel: String,
        longitudinalModel: String
    ): String =
        "model laboratory pair saved: enabled=$enabled " +
            "lateral=${lateralModel.trim().ifEmpty { "-" }} " +
            "longitudinal=${longitudinalModel.trim().ifEmpty { "-" }}"
}
