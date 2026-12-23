package com.parampilot.auto

import org.json.JSONObject

/**
 * Sound packs + alert preview (Galaxy audit 2026-12-23: the app
 * could download a pack but not delete one, and the Sounds page's
 * "Test alert" preview was web-only).
 *
 * Contract verified against StarPilot Galaxy source + web client:
 * - GET /api/sounds -> {packs: [{id, name, installed}], parked,
 *   job: null | {id, pack, state, bytes, total, error}} where a
 *   running job's state is "downloading" or "verifying"
 *   (galaxy/web/js/sound-packs.js).
 * - POST /api/sounds/download {pack} and POST /api/sounds/delete
 *   {pack} answer the fresh snapshot; both are parked-only, delete
 *   is refused while a job runs and while the pack is the selected
 *   SoundPack (galaxy/tests/test_sound_downloads.py).
 * - POST /api/sounds/preview {key} plays one alert sound on the
 *   comma at its saved volume. The key is a settings row's
 *   `previewSound` field (galaxy/settings.py adds it for sound
 *   volume rows; web/js/settings.js testAlert posts exactly
 *   {key} with a 10 s timeout). It is NOT a pack id.
 *
 * Pure parsing / payload / blocker logic; transport lives in
 * [ModelManagerRepository] and [SgGalaxyClient], sheets in
 * SettingsDialogs.
 */
object SoundPacks {

    data class Job(
        val id: String,
        val pack: String,
        val state: String,
        val bytes: Long,
        val total: Long,
        val error: String
    ) {
        val running: Boolean
            get() = state == "downloading" || state == "verifying"

        /** Whole-percent downloaded; null when totals aren't usable. */
        val percent: Int?
            get() = if (total > 0L && bytes >= 0L) {
                (bytes * 100L / total).toInt().coerceIn(0, 100)
            } else {
                null
            }
    }

    data class Snapshot(
        val packs: List<GalaxySoundPack>,
        /** Null when an older comma doesn't report it. */
        val parked: Boolean?,
        val job: Job?
    ) {
        fun pack(id: String): GalaxySoundPack? =
            packs.firstOrNull { it.id == id }
    }

    /**
     * Parses a /api/sounds snapshot (also the download/delete
     * reply shape). Null when the payload carries no packs array —
     * an older/error reply must read as unavailable, never as an
     * empty catalog. Duplicate/blank pack ids are dropped; a
     * job without a state is not a job.
     */
    fun parse(json: JSONObject?): Snapshot? {
        val packsArr = json?.optJSONArray("packs") ?: return null
        val packs = mutableListOf<GalaxySoundPack>()
        val seen = HashSet<String>()
        for (i in 0 until packsArr.length()) {
            val p = packsArr.optJSONObject(i) ?: continue
            val id = text(p, "id")
            if (id.isEmpty() || !seen.add(id)) continue
            packs.add(
                GalaxySoundPack(
                    id = id,
                    name = text(p, "name").ifEmpty { id },
                    installed = p.optBoolean("installed", false)
                )
            )
        }
        val jobJson = json.optJSONObject("job")
        val job = jobJson?.let {
            val state = text(it, "state")
            if (state.isEmpty()) {
                null
            } else {
                Job(
                    id = text(it, "id"),
                    pack = text(it, "pack"),
                    state = state,
                    bytes = it.optLong("bytes", 0L).coerceAtLeast(0L),
                    total = it.optLong("total", 0L).coerceAtLeast(0L),
                    error = text(it, "error")
                )
            }
        }
        return Snapshot(
            packs = packs,
            // Only a real JSON boolean counts; absent stays
            // unknown so older commas keep working behind the
            // app's own parked gate + the server's refusal.
            parked = json.opt("parked") as? Boolean,
            job = job
        )
    }

    /** Null-safe text: JSON null/absent read as "", never "null". */
    fun text(json: JSONObject?, key: String): String =
        if (json == null || json.isNull(key)) ""
        else json.optString(key, "").trim()

    /** The exact download/delete payload: one key. */
    fun packBody(packId: String): JSONObject =
        JSONObject().put("pack", packId.trim())

    /** The exact alert-preview payload: one key. */
    fun previewBody(key: String): JSONObject =
        JSONObject().put("key", key.trim())

    private fun commonBlocker(
        snapshot: Snapshot,
        packId: String,
        verb: String
    ): Pair<GalaxySoundPack?, String?> {
        val pack = snapshot.pack(packId.trim())
            ?: return null to
                "That sound pack is no longer in the comma's catalog"
        if (snapshot.parked == false) {
            return null to "Vehicle must be parked to $verb sound packs."
        }
        if (snapshot.job?.running == true) {
            return null to if (verb == "download") {
                "A sound pack download is already running"
            } else {
                "A sound pack download is running — wait for it to finish"
            }
        }
        return pack to null
    }

    /**
     * Why [packId] cannot be deleted from this snapshot, or null
     * when it can. Mirrors the web client's canRemove + the
     * server's parked/running refusals; the selected-pack refusal
     * stays server-side (the snapshot doesn't name the selection)
     * and its message is surfaced verbatim.
     */
    fun deleteBlocker(snapshot: Snapshot, packId: String): String? {
        val (pack, blocker) = commonBlocker(snapshot, packId, "delete")
        if (blocker != null) return blocker
        return if (pack?.installed == true) {
            null
        } else {
            "${pack?.name} is not installed"
        }
    }

    /** Why [packId] cannot be downloaded, or null when it can. */
    fun downloadBlocker(snapshot: Snapshot, packId: String): String? {
        val (pack, blocker) =
            commonBlocker(snapshot, packId, "download")
        if (blocker != null) return blocker
        return if (pack?.installed == true) {
            "${pack.name} is already installed"
        } else {
            null
        }
    }

    enum class MutateOutcome { CONFIRMED, REJECTED, UNCONFIRMED }

    /**
     * Pure download/delete decision (review 2026-12-23): the
     * reply snapshot only counts on a clean 2xx, or as the
     * re-read after an ambiguous/5xx reply. A 4xx carrying a
     * packs array is still a rejection, never a success.
     * [verified] is the snapshot check (job running/installed
     * for download, not-installed-or-absent for delete).
     */
    fun mutateOutcome(
        code: Int,
        serverError: String?,
        verified: Boolean,
        ambiguousCode: Int
    ): MutateOutcome = when {
        code in 200..299 && serverError == null ->
            if (verified) {
                MutateOutcome.CONFIRMED
            } else {
                MutateOutcome.UNCONFIRMED
            }
        code == ambiguousCode || code >= 500 ->
            if (verified) {
                MutateOutcome.CONFIRMED
            } else {
                MutateOutcome.UNCONFIRMED
            }
        else -> MutateOutcome.REJECTED
    }

    /** One line for the Audio themes sheet's job banner. */
    fun jobLine(snapshot: Snapshot): String? {
        val job = snapshot.job ?: return null
        val name = snapshot.pack(job.pack)?.name ?: "sound pack"
        return when (job.state) {
            "downloading" -> "Downloading $name" +
                (job.percent?.let { " · $it%" } ?: "")
            "verifying" -> "Verifying $name"
            "complete" -> "$name installed"
            "cancelled" -> "Download cancelled"
            "failed" -> "Download failed" +
                (job.error.ifEmpty { null }?.let { ": $it" } ?: "")
            else -> null
        }
    }
}
