package com.parampilot.auto

import org.json.JSONObject

/**
 * A model download running on the comma, parsed from the top level of
 * the /api/models/manager payload (Addendum 135). The comma reports
 * the state all along — `downloading`, `modelToDownload`, the
 * human-readable `progress` line and the structured `downloadProgress`
 * counters — but the app only ever read the per-model entries, so a
 * download in progress was invisible in the app: the model just sat
 * there looking not-installed while the device was mid-download.
 * Pure parsing; ModelManagerRepository keeps the latest payload.
 */
data class ModelDownloadState(
    /** Model id being downloaded ("" when the payload doesn't name one). */
    val model: String,
    /** The comma's own progress line, e.g. "Fairy Tale V1.1: 46%". */
    val progressText: String,
    /** received/total as a whole percent; null when not reported. */
    val percent: Int?,
    /** downloadProgress.phase, e.g. "downloading". */
    val phase: String,
    /** downloadProgress.error; empty when there is none. */
    val error: String,
    /**
     * downloadProgress.jobId / download.jobId when reported.
     * The laboratory cancel names its job; the manager cancel
     * sends no job (web/js/models.js), so this stays "" there.
     */
    val jobId: String = "",
    /** capabilities.cancel; null when an older comma omits it. */
    val cancelAvailable: Boolean? = null
) {
    /** The single line the UI shows for this download. */
    fun displayText(): String = when {
        error.isNotEmpty() -> error
        progressText.isNotEmpty() -> progressText
        percent != null -> "Downloading… $percent%"
        else -> "Downloading…"
    }
}

object ModelDownload {

    /**
     * The active download in a manager payload, or null when the comma
     * is not downloading. `downloading` is the master flag: when it
     * clears, the download is over (installed or gone) and the model
     * entries say the rest.
     */
    fun parse(manager: JSONObject?): ModelDownloadState? {
        if (manager == null) return null
        if (!manager.optBoolean("downloading", false)) return null
        val progress = manager.optJSONObject("downloadProgress")
        val model = manager.optString("modelToDownload", "")
            .ifEmpty { progress?.optString("model", "").orEmpty() }
        val received = progress?.optLong("received", 0L) ?: 0L
        val total = progress?.optLong("total", 0L) ?: 0L
        return ModelDownloadState(
            model = model,
            progressText = manager.optString("progress", ""),
            percent = percent(received, total),
            phase = progress?.optString("phase", "").orEmpty(),
            error = progress?.optString("error", "").orEmpty(),
            jobId = text(progress, "jobId")
                .ifEmpty { text(manager, "downloadJobId") },
            cancelAvailable =
                manager.optJSONObject("capabilities")
                    ?.opt("cancel") as? Boolean
        )
    }

    /** Whole-percent downloaded; null when the totals aren't usable. */
    fun percent(received: Long, total: Long): Int? =
        if (total > 0L && received >= 0L) {
            (received * 100L / total).toInt().coerceIn(0, 100)
        } else {
            null
        }

    /** Null-safe text: JSON null/absent read as "", never "null". */
    fun text(json: JSONObject?, key: String): String =
        if (json == null || json.isNull(key)) ""
        else json.optString(key, "").trim()

    /**
     * The exact POST /api/models/cancel payload. The manager
     * cancel names no job — {} plus the manager payload's `view`
     * token when the server sent one (web/js/models.js action());
     * the laboratory cancel names its job as {jobId} and nothing
     * else. Cancel is allowed onroad upstream (it is in
     * modelActionAllowed's onroad exceptions): a download started
     * parked must stay cancellable after driving off.
     */
    enum class CancelOutcome {
        /** Server accepted (or ambiguous reply) and re-read confirms gone. */
        CONFIRMED,
        /** Server accepted but the re-read could not verify. */
        ACCEPTED_UNVERIFIED,
        /** Explicit rejection: never reconciled as success. */
        REJECTED,
        /** Reply lost and re-read still shows it / cannot verify. */
        UNCONFIRMED
    }

    /**
     * Pure cancel decision (review 2026-12-23): a 4xx or
     * never-sent reply is a rejection even if the download
     * coincidentally ended; only a 2xx or an ambiguous/5xx
     * reply may be confirmed by re-read. [stillRunning] is
     * null when the re-read itself failed.
     */
    fun cancelOutcome(
        code: Int,
        serverError: String?,
        stillRunning: Boolean?,
        ambiguousCode: Int
    ): CancelOutcome = when {
        code in 200..299 && serverError == null -> when (stillRunning) {
            false -> CancelOutcome.CONFIRMED
            true -> CancelOutcome.UNCONFIRMED
            null -> CancelOutcome.ACCEPTED_UNVERIFIED
        }
        code == ambiguousCode || code >= 500 ->
            if (stillRunning == false) {
                CancelOutcome.CONFIRMED
            } else {
                CancelOutcome.UNCONFIRMED
            }
        else -> CancelOutcome.REJECTED
    }

    fun cancelBody(jobId: String?, view: String?): JSONObject {
        val job = jobId?.trim().orEmpty()
        if (job.isNotEmpty()) return JSONObject().put("jobId", job)
        val body = JSONObject()
        view?.trim()?.ifEmpty { null }?.let { body.put("view", it) }
        return body
    }
}
