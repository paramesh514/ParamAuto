package com.parampilot.auto

import android.util.Log
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * Repository for AI driving models, audio themes, and FLM driver monitoring (Section 6).
 * Enforces the vehicle Parked state safety gate for all state-sensitive mutations.
 */
class ModelManagerRepository(private val client: SgGalaxyClient) {

    companion object {
        private const val TAG = "ModelManagerRepo"
        private const val PATH_MODELS_DOWNLOAD = "/api/models/download"
        private const val PATH_MODELS_DELETE = "/api/models/delete"

        /**
         * Manager/laboratory snapshots can take well over the 3 s
         * local default on a busy comma (journal 2026-12-19 20:08:
         * both GETs "no answer" while heartbeat was fresh, sheet
         * showed no models). Read timeout only; connect stays short.
         */
        const val MODELS_READ_TIMEOUT_MS = 20_000

        /** Retry via Galaxy Cloud whenever a local read failed. */
        fun shouldRetryViaCloud(
            managerError: String?,
            baseIsCloud: Boolean,
            hasCloudBase: Boolean
        ): Boolean = !managerError.isNullOrEmpty() && !baseIsCloud && hasCloudBase

        const val NO_ANSWER = "no answer from comma"

        fun journalLine(
            transport: String,
            baseKind: String,
            installed: Int,
            latest: Int,
            laboratory: Boolean,
            error: String?
        ): String =
            "driving models: transport=$transport base=$baseKind " +
                "installed=$installed latest=$latest lab=$laboratory " +
                "error=${error ?: "none"}"

        /**
         * The training-results parse (Addendum 149; API audit
         * 2026-11-26). Current servers send
         * `current {status, fresh, ageSeconds, progress {samples,
         * blocks, requiredBlocks}}`; the older `training` object
         * and the flat shape stay accepted.
         */
        /**
         * Every model entry in a /api/models/manager payload: the
         * comma catalog (`models`) plus, on StarPilot builds from
         * 2026-12-19, the Jetson list (`jetsonModels`) — big models
         * Jetlink runs on a Jetson. Upstream moved Jetlink's big
         * pick to that list: catalog big models are no longer
         * selectable while Jetlink chooses the big model (the
         * server rejects them), and `activeBigModel` names a
         * `jetlink:<hash>` id that only exists in `jetsonModels`.
         * Merging both lists keeps the active badge, the pick list,
         * and activation working; older servers send no
         * `jetsonModels` and parse exactly as before. Duplicate ids
         * keep the catalog entry.
         */
        fun parseModels(json: JSONObject?): List<GalaxyModelItem> {
            if (json == null) return emptyList()
            val out = mutableListOf<GalaxyModelItem>()
            val seen = mutableSetOf<String>()
            for (key in ActiveModel.MODEL_ARRAY_KEYS) {
                val arr = json.optJSONArray(key) ?: continue
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i)
                        ?.let { parseModelItem(it, fromJetsonList = key == ActiveModel.KEY_JETSON_MODELS) }
                        ?: continue
                    if (seen.add(item.value)) out.add(item)
                }
            }
            return out
        }

        private fun parseModelItem(m: JSONObject, fromJetsonList: Boolean): GalaxyModelItem? {
            val value = ActiveModel.cleanString(m, "value")
            if (value.isEmpty()) return null
            val installed = m.optBoolean("installed", false)
            val jetsonOnly = fromJetsonList || m.optBoolean("jetsonOnly", false)
            val jetson = m.optJSONObject("jetson")
            val artifactSize = m.optLong("artifactSize", 0L)
            return GalaxyModelItem(
                value = value,
                label = ActiveModel.cleanString(m, "label"),
                version = ActiveModel.cleanString(m, "version"),
                series = ActiveModel.cleanString(m, "series"),
                installed = installed,
                // Servers that predate the field: an installed
                // model was selectable.
                selectable = if (m.has("selectable") && !m.isNull("selectable")) {
                    m.optBoolean("selectable", false)
                } else {
                    installed
                },
                downloadAvailable = m.optBoolean("downloadAvailable", false),
                unavailableReason = ActiveModel.cleanString(m, "unavailableReason")
                    .ifEmpty { null },
                released = ActiveModel.cleanString(m, "released"),
                builtin = m.optBoolean("builtin", false),
                // Jetson entries carry their size under jetson.size.
                artifactSizeBytes = (if (artifactSize > 0L) {
                    artifactSize
                } else {
                    jetson?.optLong("size", 0L) ?: 0L
                }).coerceAtLeast(0L),
                // A Jetson entry is always a big model, even if "small" is omitted or true.
                small = if (jetsonOnly) false else m.optBoolean("small", true),
                jetsonOnly = jetsonOnly,
                jetsonWhere = jetson?.let {
                    ActiveModel.cleanString(it, "where").ifEmpty { null }
                }
            )
        }

        /**
         * Most recently released comma models first; Jetson models
         * are excluded (not comma downloads, already in the pick
         * list while Jetlink can use them). Undated entries keep
         * device order after the dated ones.
         */
        /**
         * Driving-models pick list: installed/selectable rows plus
         * every Jetson row, so unselectable Jetson models stay
         * visible with their "Turn on Jetlink..." explanation
         * instead of being hidden entirely.
         */
        fun pickListModels(items: List<GalaxyModelItem>): List<GalaxyModelItem> =
            items.filter { it.installed || it.selectable || it.jetsonOnly }

        fun latestModels(items: List<GalaxyModelItem>, limit: Int = 5): List<GalaxyModelItem> {
            val dated = mutableListOf<Pair<GalaxyModelItem, LocalDate>>()
            val undated = mutableListOf<GalaxyModelItem>()
            for (item in items) {
                if (item.jetsonOnly) continue
                val text = item.released.trim()
                val date = if (text.isEmpty()) null else try {
                    LocalDate.parse(text, DateTimeFormatter.ISO_LOCAL_DATE)
                } catch (_: Exception) {
                    null
                }
                if (date != null) dated.add(item to date) else undated.add(item)
            }
            dated.sortByDescending { it.second }
            return (dated.map { it.first } + undated).take(limit.coerceAtLeast(0))
        }

        fun parseFlmStatus(json: JSONObject): GalaxyFlmStatus {
            val training = json.optJSONObject("training")
                ?: json.optJSONObject("current") ?: json
            val progress = training.optJSONObject("progress") ?: training
            return GalaxyFlmStatus(
                status = training.optString("status", "unknown"),
                fresh = training.optBoolean("fresh", false),
                ageSeconds = training.optLong("ageSeconds", 0L),
                samples = progress.optInt(
                    "samples", training.optInt("samples", 0)
                ),
                blocks = progress.optInt(
                    "blocks", training.optInt("blocks", 0)
                ),
                requiredBlocks = progress.optInt(
                    "requiredBlocks",
                    training.optInt("requiredBlocks", 8)
                )
            )
        }
    }

    /**
     * Verifies that the vehicle is in Parked state (state == "parked") before dispatching
     * safety-sensitive mutations. Checks explicit parameter, then NavStateManager, and falls
     * back to remote GET /api/device/state.
     */
    fun isVehicleParked(explicitState: String? = null): Boolean {
        val state = explicitState?.lowercase()?.trim()
            ?: NavStateManager.deviceState?.lowercase()?.trim()
            ?: fetchRemoteDeviceState()
        return state == "parked"
    }

    fun fetchRemoteDeviceState(): String? {
        return try {
            val json = client.fetchDeviceState()
            val s = json?.optString("state", "")?.ifEmpty { null }
            if (s != null) {
                NavStateManager.setDeviceState(s)
            }
            s?.lowercase()?.trim()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query remote device state: ${e.message}")
            null
        }
    }

    private data class ManagerSnapshot(
        val json: JSONObject?,
        val models: List<GalaxyModelItem>?,
        val error: String?
    )

    /** Atomic snapshot of the most recent /api/models/manager fetch. */
    @Volatile
    private var managerSnapshot = ManagerSnapshot(null, null, null)

    /** Why the last manager fetch produced nothing, if it did. */
    val managerError: String?
        get() = managerSnapshot.error

    /**
     * The manager snapshot's active-model pointers (active small pick,
     * active big pick, and the pick actually in effect), parsed from the
     * most recent manager fetch. All null when no fetch has succeeded.
     */
    fun getManagerActives(): ActiveModel.ManagerActives =
        ActiveModel.actives(managerSnapshot.json)

    /**
     * The model download currently running on the comma, from the most
     * recent manager fetch (Addendum 135); null when none is running.
     */
    fun getDownloadState(): ModelDownloadState? = ModelDownload.parse(managerSnapshot.json)

    /**
     * Fresh download gate for the three model mutations (Param,
     * 2026-12-11): while a model download is in progress the comma
     * cannot set, download, or delete a model. The UI disables the
     * actions, but a stale sheet / already-open confirm / download
     * started elsewhere must not bypass it, so every mutation
     * re-fetches the manager payload and refuses while downloading.
     * Returns the blocking state, or null when actions may proceed.
     */
    private fun downloadBlockingActions(): ModelDownloadState? {
        fetchAllModels(force = true)
        return getDownloadState()
    }

    private fun downloadInProgressFailure(action: String): Result<Boolean> =
        Result.failure(
            IllegalStateException(
                "Model download in progress — wait for it to finish before you $action a model."
            )
        )

    /**
     * Parses every model entry from /api/models/manager, keeping only entries
     * with a non-empty model id, in the device's own order.
     */
    /** Fetch + read the snapshot atomically (poll threads race). */
    private fun fetchManagerSnapshot(): ManagerSnapshot =
        synchronized(this) {
            fetchAllModels(force = true)
            managerSnapshot
        }

    @Synchronized
    private fun fetchAllModels(force: Boolean = false): List<GalaxyModelItem> {
        // One fetch per sheet: installed/latest/all used to each
        // re-GET the manager (3x timeouts on a slow comma).
        if (!force) managerSnapshot.models?.let { return it }
        val (code, json) = client.getJsonWithCode(
            SgGalaxyClient.PATH_MODELS_MANAGER, MODELS_READ_TIMEOUT_MS
        )
        if (json == null) {
            val error = when {
                code <= 0 -> NO_ANSWER
                code == 200 -> "comma sent invalid model data"
                else -> "comma answered HTTP $code"
            }
            managerSnapshot = ManagerSnapshot(null, null, error)
            return emptyList()
        }
        // Jetson payloads split the catalog across models +
        // jetsonModels; either list alone is a valid answer.
        if (ActiveModel.MODEL_ARRAY_KEYS.none {
                json.optJSONArray(it) != null
            }
        ) {
            managerSnapshot = ManagerSnapshot(null, null, "comma sent no model list")
            return emptyList()
        }
        val out = parseModels(json)
        managerSnapshot = ManagerSnapshot(json, out, null)
        return out
    }

    /**
     * Pick-list models from /api/models/manager: installed and
     * selectable rows, plus Jetson rows even when unselectable
     * (see [pickListModels]).
     */
    fun getInstalledModels(): List<GalaxyModelItem> =
        pickListModels(fetchAllModels())

    /**
     * Returns every neural driving model known to the device from /api/models/manager,
     * with no installed/selectable filtering.
     */
    fun getAllModels(force: Boolean = false): List<GalaxyModelItem> {
        return fetchAllModels(force)
    }

    /**
     * Returns the most recently released models from /api/models/manager.
     * Models with a parseable "released" date (yyyy-MM-dd) come first, newest
     * first; models with a missing or unparseable date keep their device order
     * after the dated ones.
     */
    fun getLatestModels(limit: Int = 5): List<GalaxyModelItem> =
        latestModels(getAllModels(), limit)


    /**
     * Returns the currently active driving model identifier and label from /api/models/status.
     */
    fun getActiveModel(readTimeoutMs: Int? = null): Pair<String, String>? {
        val json = client.getJson(
            SgGalaxyClient.PATH_MODELS_STATUS, readTimeoutMs) ?: return null
        val current = json.optJSONObject("current") ?: json
        val modelId = current.optString("model", "").ifEmpty {
            current.optString("active", "")
        }
        val label = current.optString("label", modelId)
        return if (modelId.isNotEmpty()) Pair(modelId, label) else null
    }

    /**
     * Activates a neural driving model via POST /api/models/active.
     * Strictly locked to vehicle Parked state (state == "parked") for driving safety.
     *
     * The comma's contract (Dom models/manager.py): the payload key
     * set must be exactly {"profile", "model"}, and the profile must
     * match the model's own size class — [small] models go in the
     * "small" slot, big (external-GPU) models in the "big" slot.
     * Sending {"model"} alone is rejected with HTTP 409 "Invalid
     * model selection" — which this function used to mask as
     * Result.success(false), so the UI claimed the change while the
     * comma kept the old pick (Param's report, 2026-11-20). A 2xx is
     * verified against a fresh manager read: the saved pick for the
     * profile must name [modelId]. The model itself loads on the
     * next drive — the server's own reply is "Model selected for
     * the next drive".
     */
    fun activateModel(modelId: String, small: Boolean, currentDeviceState: String? = null): Result<Boolean> {
        val state = currentDeviceState?.lowercase()?.trim()
            ?: fetchRemoteDeviceState()
            ?: NavStateManager.deviceState?.lowercase()?.trim()
        if (state != "parked") {
            return Result.failure(IllegalStateException("Vehicle must be parked to change driving models."))
        }
        if (downloadBlockingActions() != null) return downloadInProgressFailure("set")
        return try {
            val profile = ActiveModel.profileFor(small)
            val payload = JSONObject().put("profile", profile).put("model", modelId)
            val (code, response) = client.postJson(SgGalaxyClient.PATH_MODELS_ACTIVE, payload)
            val serverError = response?.optString("error", "")?.ifEmpty { null }
            if (code !in 200..299 || serverError != null) {
                Log.w(TAG, "Model activation '$modelId' rejected: code=$code, error=$serverError")
                return Result.failure(Exception(serverError ?: "Comma answered HTTP $code"))
            }
            fetchAllModels(force = true)
            val snap = managerSnapshot
            val actives = ActiveModel.actives(snap.json)
            val savedPick = if (small) actives.activeSmall else actives.activeBig
            if (savedPick != modelId) {
                val readErr = snap.error
                Log.w(TAG, "Model activation not confirmed: expected $modelId in $profile, found $savedPick (readError=$readErr)")
                val detail = if (readErr != null) {
                    "confirmation read failed ($readErr)"
                } else {
                    "it still has ${savedPick ?: "another model"} selected"
                }
                return Result.failure(
                    Exception("The comma didn't confirm the change — $detail")
                )
            }
            Log.i(TAG, "Model activation '$modelId' confirmed in profile $profile")
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP,
                "model selected: $modelId profile=$profile confirmed by manager re-read"
            )
            Result.success(true)
        } catch (e: Exception) {
            Log.w(TAG, "activateModel error: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Downloads a neural driving model via POST /api/models/download.
     * Strictly locked to vehicle Parked state.
     */
    fun downloadModel(modelId: String, currentDeviceState: String? = null): Result<Boolean> {
        if (!isVehicleParked(currentDeviceState)) {
            return Result.failure(IllegalStateException("Vehicle must be parked to download models."))
        }
        if (downloadBlockingActions() != null) return downloadInProgressFailure("download")
        return try {
            val payload = JSONObject().put("model", modelId)
            val (code, response) = client.postJson(PATH_MODELS_DOWNLOAD, payload)
            val success = code in 200..299 && response?.optBoolean("error", false) != true
            Log.i(TAG, "Model download '$modelId': code=$code, success=$success")
            if (success) {
                Result.success(true)
            } else {
                val err = response?.optString("error", "")?.ifEmpty { null }
                if (err != null) Result.failure(Exception(err)) else Result.success(false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "downloadModel error: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Deletes a downloaded neural driving model via POST /api/models/delete.
     * Strictly locked to vehicle Parked state.
     */
    fun deleteModel(modelId: String, currentDeviceState: String? = null): Result<Boolean> {
        if (!isVehicleParked(currentDeviceState)) {
            return Result.failure(IllegalStateException("Vehicle must be parked to delete models."))
        }
        if (downloadBlockingActions() != null) return downloadInProgressFailure("delete")
        return try {
            val payload = JSONObject().put("model", modelId)
            val (code, response) = client.postJson(PATH_MODELS_DELETE, payload)
            val success = code in 200..299 && response?.optBoolean("error", false) != true
            Log.i(TAG, "Model delete '$modelId': code=$code, success=$success")
            if (success) {
                Result.success(true)
            } else {
                val err = response?.optString("error", "")?.ifEmpty { null }
                if (err != null) Result.failure(Exception(err)) else Result.success(false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "deleteModel error: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Cancels the manager model download via
     * POST /api/models/cancel ({} + view token). Deliberately
     * NOT parked-gated: upstream allows cancel onroad, and a
     * download started parked must stay cancellable after
     * driving off. [expectedModel]/[expectedJobId] are what the
     * sheet showed the user; a fresh read that names a
     * different download refuses instead of cancelling the new
     * one, and one that shows nothing reports already-ended.
     * The fresh read is best-effort: if it fails the cancel is
     * still sent ({}), because a flaky link is exactly when the
     * user needs it. Decision logic: [ModelDownload.cancelOutcome].
     */
    fun cancelManagerDownload(
        expectedModel: String = "",
        expectedJobId: String = ""
    ): Result<String> {
        val snap = fetchManagerSnapshot()
        val state = ModelDownload.parse(snap.json)
        var view: String? = null
        if (snap.error == null) {
            if (state == null) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_APP,
                    "model download cancel: already ended"
                )
                return Result.success("Download already finished")
            }
            val changed = (
                expectedModel.isNotEmpty() &&
                    state.model.isNotEmpty() &&
                    state.model != expectedModel
                ) || (
                expectedJobId.isNotEmpty() &&
                    state.jobId.isNotEmpty() &&
                    state.jobId != expectedJobId
                )
            if (changed) {
                return Result.failure(
                    IllegalStateException(
                        "The download changed — reopen to cancel it"
                    )
                )
            }
            view = ModelDownload.text(snap.json, "view")
                .ifEmpty { null }
        }
        val targetModel =
            expectedModel.trim().ifEmpty { state?.model.orEmpty() }
        val targetJobId =
            expectedJobId.trim().ifEmpty { state?.jobId.orEmpty() }
        return cancelDownload(
            body = ModelDownload.cancelBody(null, view),
            label = targetModel,
            stillRunning = {
                val freshSnap = fetchManagerSnapshot()
                if (freshSnap.error != null) {
                    null
                } else {
                    val fresh = ModelDownload.parse(freshSnap.json)
                    when {
                        fresh == null -> false
                        targetJobId.isNotEmpty() &&
                            fresh.jobId.isNotEmpty() ->
                            fresh.jobId == targetJobId
                        else -> targetModel.isEmpty() ||
                            fresh.model.isEmpty() ||
                            fresh.model == targetModel
                    }
                }
            }
        )
    }

    /**
     * Cancels a laboratory artifact download via
     * POST /api/models/cancel {jobId}. The job id is required:
     * without it there is no safe way to name the job, and
     * falling back to the manager cancel could stop a
     * different download. Allowed onroad, like the manager
     * cancel.
     */
    fun cancelLaboratoryDownload(jobId: String): Result<String> {
        val job = jobId.trim()
        if (job.isEmpty()) {
            return Result.failure(
                IllegalStateException(
                    "This comma doesn't name the download job, " +
                        "so it can't be cancelled from the app"
                )
            )
        }
        return cancelDownload(
            body = ModelDownload.cancelBody(job, null),
            label = "lab:$job",
            stillRunning = {
                val fresh = getLaboratory()
                fresh?.let {
                    it.downloading && it.downloadJobId == job
                }
            }
        )
    }

    private fun cancelDownload(
        body: JSONObject,
        label: String,
        stillRunning: () -> Boolean?
    ): Result<String> {
        return try {
            val (code, response) = client.postJson(
                SgGalaxyClient.PATH_MODELS_CANCEL, body
            )
            val serverError = ModelLaboratory.serverError(response)
            // No re-read on an explicit rejection. The comma
            // may stop the job asynchronously, so a still-running
            // re-read gets a short bounded grace before it counts
            // as unconfirmed.
            var running: Boolean? = null
            if (code in 200..299 && serverError == null ||
                code == SgGalaxyClient.CODE_AMBIGUOUS ||
                code >= 500
            ) {
                running = stillRunning()
                var grace = 0
                while (running == true && grace < 3) {
                    try {
                        Thread.sleep(600L)
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    val next = stillRunning()
                    // A failed re-read after "still running"
                    // must not downgrade to accepted-unverified.
                    if (next != null) running = next
                    grace++
                }
            }
            val outcome = ModelDownload.cancelOutcome(
                code, serverError, running,
                SgGalaxyClient.CODE_AMBIGUOUS
            )
            val journalLabel =
                label.ifEmpty { null }?.let { ": $it" } ?: ""
            when (outcome) {
                ModelDownload.CancelOutcome.CONFIRMED -> {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_APP,
                        "model download cancelled$journalLabel " +
                            "confirmed by re-read"
                    )
                    Result.success("Download cancelled")
                }
                ModelDownload.CancelOutcome.ACCEPTED_UNVERIFIED -> {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_APP,
                        "model download cancel accepted$journalLabel " +
                            "(re-read failed)"
                    )
                    Result.success("Download cancelled")
                }
                else -> {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_APP,
                        "model download cancel failed$journalLabel " +
                            "code=$code outcome=$outcome"
                    )
                    Result.failure(
                        Exception(
                            serverError ?: when (code) {
                                SgGalaxyClient.CODE_AMBIGUOUS ->
                                    "No answer from the comma — " +
                                        "cancel unconfirmed"
                                404 -> "This comma build cannot " +
                                    "cancel downloads"
                                in 200..299 ->
                                    "The comma didn't confirm the " +
                                        "cancel — the download may " +
                                        "still be running"
                                else -> "Comma answered HTTP $code"
                            }
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "cancelDownload error: ${e.message}")
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP,
                "model download cancel failed: ${e.message}"
            )
            Result.failure(e)
        }
    }

    /**
     * The Model Laboratory pair snapshot from
     * GET /api/models/laboratory (tracker idea #18); null when the
     * comma build has no laboratory endpoint or cannot be read —
     * the sheet then simply omits the pair section.
     */
    fun getLaboratory(): ModelLaboratory.Snapshot? = runCatching {
        ModelLaboratory.parse(client.getJson(
            SgGalaxyClient.PATH_MODELS_LABORATORY, MODELS_READ_TIMEOUT_MS))
    }.getOrNull()

    /**
     * Fresh parked gate for laboratory mutations: remote device
     * state first (like activateModel), so a stale "parked" in
     * NavStateManager cannot authorize a change once moving.
     * Returns the refusal message, or null when parked.
     */
    private fun laboratoryParkedBlocker(
        action: String,
        currentDeviceState: String?
    ): String? {
        val state = (
            currentDeviceState?.trim()?.ifEmpty { null }
                ?: fetchRemoteDeviceState()
                ?: NavStateManager.deviceState
            )?.lowercase()?.trim()
        return if (state == "parked") null
        else "Vehicle must be parked to $action."
    }

    /**
     * Parked gate + fresh snapshot + onroad rejection, shared by
     * both laboratory mutations.
     */
    private fun requireParkedLaboratory(
        action: String,
        currentDeviceState: String?
    ): Result<ModelLaboratory.Snapshot> {
        laboratoryParkedBlocker(action, currentDeviceState)?.let {
            return Result.failure(IllegalStateException(it))
        }
        val fresh = getLaboratory() ?: return Result.failure(
            Exception("Couldn't read the Model Laboratory from the comma")
        )
        if (fresh.isOnroad) {
            return Result.failure(
                IllegalStateException("Vehicle must be parked to $action.")
            )
        }
        return Result.success(fresh)
    }

    /** Fresh snapshot when it already holds exactly this pair. */
    private fun reconciledLaboratory(
        enabled: Boolean,
        lateralModel: String,
        longitudinalModel: String
    ): ModelLaboratory.Snapshot? = getLaboratory()?.takeIf {
        ModelLaboratory.matches(it, enabled, lateralModel, longitudinalModel)
    }

    /**
     * Saves the Model Laboratory pair via
     * POST /api/models/laboratory. Parked-only in the app, like
     * every other driving-model mutation, even though the server
     * accepts configure onroad. The pair rules are checked
     * against a FRESH snapshot first (a stale sheet must not
     * enable a pair whose artifact was deleted or whose Chestnut
     * dropped), the server stays authoritative, and a 2xx is
     * verified against the returned snapshot's configuration —
     * an unproven write (ambiguous transport, 5xx, unparseable
     * reply) is reconciled with a fresh read before claiming
     * success. Journal-logged on confirmation.
     */
    fun configureLaboratory(
        enabled: Boolean,
        lateralModel: String,
        longitudinalModel: String,
        currentDeviceState: String? = null
    ): Result<ModelLaboratory.Snapshot> {
        val fresh = requireParkedLaboratory(
            "change the model pair", currentDeviceState
        ).getOrElse { return Result.failure(it) }
        ModelLaboratory.configureBlocker(
            fresh, enabled, lateralModel, longitudinalModel
        )?.let { return Result.failure(IllegalStateException(it)) }
        return try {
            val (code, response) = client.postJson(
                SgGalaxyClient.PATH_MODELS_LABORATORY,
                ModelLaboratory.configureBody(enabled, lateralModel, longitudinalModel)
            )
            val serverError = ModelLaboratory.serverError(response)
            if (code in 200..299 && serverError == null) {
                val confirmed = ModelLaboratory.parse(response)
                    ?.takeIf {
                        ModelLaboratory.matches(it, enabled, lateralModel, longitudinalModel)
                    }
                    ?: reconciledLaboratory(enabled, lateralModel, longitudinalModel)
                if (confirmed != null) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_APP,
                        ModelLaboratory.journalLine(enabled, lateralModel, longitudinalModel)
                    )
                    Result.success(confirmed)
                } else {
                    Result.failure(
                        Exception("The comma didn't confirm the pair change")
                    )
                }
            } else if (code == SgGalaxyClient.CODE_AMBIGUOUS || code >= 500) {
                // May have executed: reconcile before reporting.
                val reconciled =
                    reconciledLaboratory(enabled, lateralModel, longitudinalModel)
                if (reconciled != null) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_APP,
                        ModelLaboratory.journalLine(enabled, lateralModel, longitudinalModel) +
                            " (confirmed by re-read)"
                    )
                    Result.success(reconciled)
                } else {
                    Result.failure(
                        Exception(
                            serverError ?: when (code) {
                                SgGalaxyClient.CODE_AMBIGUOUS ->
                                    "No answer from the comma — pair change unconfirmed"
                                else -> "Comma answered HTTP $code"
                            }
                        )
                    )
                }
            } else {
                Log.w(TAG, "Laboratory configure rejected: code=$code, error=$serverError")
                Result.failure(
                    Exception(
                        serverError ?: when (code) {
                            404 -> "This comma build has no Model Laboratory"
                            else -> "Comma answered HTTP $code"
                        }
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "configureLaboratory error: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * Downloads one model's laboratory artifact via
     * POST /api/models/laboratory/download. Parked-only (the
     * server enforces it too); refused while any model download
     * is already running, per the fresh snapshot.
     */
    fun downloadLaboratoryModel(
        modelId: String,
        currentDeviceState: String? = null
    ): Result<Boolean> {
        val fresh = requireParkedLaboratory(
            "download models", currentDeviceState
        ).getOrElse { return Result.failure(it) }
        if (fresh.downloading) return downloadInProgressFailure("download")
        val model = fresh.model(modelId.trim())
        if (model == null || !model.eligible) {
            return Result.failure(
                IllegalStateException(
                    "This model is not supported for the laboratory pair"
                )
            )
        }
        if (!model.artifactAvailable) {
            return Result.failure(
                IllegalStateException("No laboratory artifact is published for this model")
            )
        }
        if (model.checking) {
            return Result.failure(
                IllegalStateException(
                    "Still checking the downloaded ${model.label} artifact — " +
                        "try again in a moment"
                )
            )
        }
        if (model.artifactInstalled) {
            return Result.failure(
                IllegalStateException("${model.label} is already downloaded and verified")
            )
        }
        return try {
            val (code, response) = client.postJson(
                SgGalaxyClient.PATH_MODELS_LABORATORY_DOWNLOAD,
                ModelLaboratory.downloadBody(modelId)
            )
            val serverError = ModelLaboratory.serverError(response)
            if (code in 200..299 && serverError == null) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_APP,
                    "model laboratory artifact download started: ${model.value}"
                )
                Result.success(true)
            } else if (
                (code == SgGalaxyClient.CODE_AMBIGUOUS || code >= 500) &&
                ModelLaboratory.downloadReconciled(getLaboratory(), model.value)
            ) {
                // The reply was lost but the download is running.
                ConnectionJournal.record(
                    ConnectionJournal.CAT_APP,
                    "model laboratory artifact download started: ${model.value}" +
                        " (confirmed by re-read)"
                )
                Result.success(true)
            } else {
                Result.failure(
                    Exception(
                        serverError ?: when (code) {
                            SgGalaxyClient.CODE_AMBIGUOUS ->
                                "No answer from the comma — download unconfirmed"
                            404 -> "This comma build has no Model Laboratory"
                            else -> "Comma answered HTTP $code"
                        }
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "downloadLaboratoryModel error: ${e.message}")
            Result.failure(e)
        }
    }

    /** The /api/sounds snapshot, or null when unreadable. */
    fun getSoundPacksSnapshot(): SoundPacks.Snapshot? =
        SoundPacks.parse(client.getJson(SgGalaxyClient.PATH_SOUNDS))

    /**
     * Parked gate for sound mutations/preview: an explicit state
     * wins (tests), otherwise the comma's fresh device state
     * first so a stale cached "parked" cannot authorize a
     * change once moving (same rule as laboratory mutations).
     */
    private fun freshParked(explicitState: String?): Boolean {
        val state = explicitState?.lowercase()?.trim()
            ?: fetchRemoteDeviceState()
            ?: NavStateManager.deviceState?.lowercase()?.trim()
        return state == "parked"
    }

    /**
     * Downloads a sound pack via POST /api/sounds/download.
     * Parked-only; the fresh snapshot must show the pack
     * uninstalled with no job running. Downloading does not
     * select the pack.
     */
    fun downloadSoundPack(packId: String, currentDeviceState: String? = null): Result<Boolean> =
        mutateSoundPack(
            packId, currentDeviceState, verb = "download",
            path = SgGalaxyClient.PATH_SOUNDS_DOWNLOAD,
            blocker = SoundPacks::downloadBlocker,
            verified = { after, id ->
                after.pack(id)?.installed == true ||
                    (after.job?.running == true &&
                        after.job.pack == id)
            }
        )

    /**
     * Deletes an installed sound pack via POST /api/sounds/delete
     * (Galaxy audit 2026-12-23). Parked-only, no job running;
     * deleting the selected pack is refused by the comma and
     * its message surfaces verbatim.
     */
    fun deleteSoundPack(packId: String, currentDeviceState: String? = null): Result<Boolean> =
        mutateSoundPack(
            packId, currentDeviceState, verb = "delete",
            path = SgGalaxyClient.PATH_SOUNDS_DELETE,
            blocker = SoundPacks::deleteBlocker,
            verified = { after, id ->
                // Absent counts as removed only when the catalog
                // itself is still listed (an empty packs array is
                // a read failure, not a delete confirmation).
                val pack = after.pack(id)
                if (pack != null) {
                    !pack.installed
                } else {
                    after.packs.isNotEmpty()
                }
            }
        )

    private fun mutateSoundPack(
        packId: String,
        currentDeviceState: String?,
        verb: String,
        path: String,
        blocker: (SoundPacks.Snapshot, String) -> String?,
        verified: (SoundPacks.Snapshot, String) -> Boolean
    ): Result<Boolean> {
        if (!freshParked(currentDeviceState)) {
            return Result.failure(
                IllegalStateException(
                    "Vehicle must be parked to $verb sound packs."
                )
            )
        }
        val snapshot = getSoundPacksSnapshot() ?: return Result.failure(
            Exception("Couldn't read the sound packs from the comma")
        )
        blocker(snapshot, packId)?.let {
            return Result.failure(IllegalStateException(it))
        }
        val id = packId.trim()
        return try {
            val (code, response) = client.postJson(
                path, SoundPacks.packBody(id)
            )
            val serverError = ModelLaboratory.serverError(response)
            val after = when {
                code in 200..299 && serverError == null ->
                    SoundPacks.parse(response)
                        ?: getSoundPacksSnapshot()
                code == SgGalaxyClient.CODE_AMBIGUOUS || code >= 500 ->
                    getSoundPacksSnapshot()
                else -> null
            }
            val outcome = SoundPacks.mutateOutcome(
                code, serverError,
                after?.let { verified(it, id) } == true,
                SgGalaxyClient.CODE_AMBIGUOUS
            )
            when (outcome) {
                SoundPacks.MutateOutcome.CONFIRMED -> {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_APP,
                        "sound pack $verb confirmed: $id"
                    )
                    Result.success(true)
                }
                else -> {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_APP,
                        "sound pack $verb failed: $id code=$code " +
                            "outcome=$outcome"
                    )
                    val jobError = after?.job
                        ?.takeIf {
                            verb == "download" && it.pack == id &&
                                it.state == "failed" &&
                                it.error.isNotEmpty()
                        }?.error
                    Result.failure(
                        Exception(
                            serverError ?: jobError ?: when (code) {
                                SgGalaxyClient.CODE_AMBIGUOUS ->
                                    "No answer from the comma — " +
                                        "$verb unconfirmed"
                                404 -> "This comma build cannot " +
                                    "$verb sound packs"
                                in 200..299 ->
                                    "The comma didn't confirm the $verb"
                                else -> "Comma answered HTTP $code"
                            }
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "mutateSoundPack $verb error: ${e.message}")
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP,
                "sound pack $verb failed: $id ${e.message}"
            )
            Result.failure(e)
        }
    }

    /**
     * Plays one alert sound on the comma at its saved volume via
     * POST /api/sounds/preview {key} — the Sounds page Test
     * alert. [key] is a settings row's previewSound, not a pack
     * id. Parked-only in the app (the comma enforces it too):
     * a test alert must never compete with a real one onroad.
     */
    fun previewSound(key: String, currentDeviceState: String? = null): Result<Boolean> {
        if (key.isBlank()) {
            return Result.failure(IllegalStateException("No alert sound to test"))
        }
        if (!freshParked(currentDeviceState)) {
            return Result.failure(
                IllegalStateException("Vehicle must be parked to test alert sounds.")
            )
        }
        return try {
            val (code, response) = client.postSoundPreview(key)
            val serverError = ModelLaboratory.serverError(response)
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP,
                "sound preview: key=${key.trim()} " +
                    when {
                        code in 200..299 && serverError == null ->
                            "result=ok"
                        code == SgGalaxyClient.CODE_AMBIGUOUS ->
                            "result=ambiguous"
                        else -> "result=http-$code"
                    }
            )
            if (code in 200..299 && serverError == null) {
                Result.success(true)
            } else {
                Result.failure(
                    Exception(
                        serverError ?: when (code) {
                            SgGalaxyClient.CODE_AMBIGUOUS ->
                                "No answer from the comma — preview unconfirmed"
                            404 -> "This comma build cannot preview alert sounds"
                            else -> "Comma answered HTTP $code"
                        }
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "previewSound error: ${e.message}")
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP,
                "sound preview: key=${key.trim()} " +
                    "result=error ${e.message}"
            )
            Result.failure(e)
        }
    }

    /**
     * Returns Driver Monitoring (FLM) neural network calibration status from GET /api/flm/training-results.
     */
    fun getFlmCalibration(): GalaxyFlmStatus? {
        val json = client.getJson(SgGalaxyClient.PATH_FLM) ?: return null
        return parseFlmStatus(json)
    }
}
