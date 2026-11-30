package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Software versions & rollback (Galaxy-parity day 6, gap #10).
 *
 * The Galaxy portal's Software & Updates page lists the versions the
 * comma knows about — the installed build, the previous build, and the
 * recent builds on the installed branch — and lets the user download
 * one specific version or roll back to the previous one. The app's
 * Comma Software dialog had none of that: check / download-latest /
 * install / reboot only.
 *
 * Contract pinned from the StarPilot server source (both branches —
 * origin/testing dbca3b79d and origin/stable 10463d6e agree):
 * - GET /api/software/status returns operations.history when the
 *   request carries no ?history=0: {installed: [{hash, date,
 *   subject}], downloaded: [...], recent: {branch, head, entries:
 *   [{hash, date, subject}]}, previous: {hash, date, subject,
 *   branch}, downloadedCommits: [hash], currentReleaseNotes,
 *   downloadedReleaseNotes} (galaxy/software_operations.py
 *   _history_snapshot; row shape from software/history.py
 *   commit_history — full 40-hex hash, ISO date, subject).
 * - POST /api/software/action {"action": "versions", "branch": B}
 *   refreshes the version metadata for B (a metadata action: the
 *   response carries no history — re-GET status to see the list).
 * - POST {"action": "download-version", "branch": B,
 *   "expectedCommit": <installed full commit>, "selectedCommit":
 *   <chosen full commit>} stages exactly that version; the server
 *   accepts only a hash from recent.entries (when recent.branch ==
 *   B) or from the installed rows (when B == installed branch), and
 *   only when expectedCommit is still the installed commit.
 * - POST {"action": "rollback", "branch": <installed branch>}
 *   restores the previous installed version and restarts; allowed
 *   only when operations.canRollback is true.
 * - After a download-version completes, the staged version is the
 *   finalized update, so the dialog's existing Install button
 *   installs it — no pinned-install plumbing was added (the pending-
 *   install retry engine posts branch-only installs; see
 *   SoftwareUpdatePlan).
 *
 * Everything here is pure: parsing, list merging, selectability,
 * display strings and request bodies. No Android, no I/O.
 */
object SoftwareVersions {

    /** One version row, exactly as the server's history reports it. */
    data class VersionRow(
        val hash: String,
        val date: String,
        val subject: String,
        val branch: String? = null
    )

    /** What the list badge on a row means. */
    enum class Badge { INSTALLED, DOWNLOADED, PREVIOUS, NONE }

    /** A row as shown, with its badge. */
    data class VersionEntry(val row: VersionRow, val badge: Badge)

    /** The operations.history object, or null when the comma reports none. */
    data class SoftwareHistory(
        val recentBranch: String,
        val recent: List<VersionRow>,
        val installed: List<VersionRow>,
        val downloaded: List<VersionRow>,
        val previous: VersionRow?,
        val downloadedCommits: Set<String>,
        val currentReleaseNotes: String?,
        val downloadedReleaseNotes: String?
    )

    private val COMMIT_40 = Regex("^[0-9a-f]{40}$")

    /** A history row parses only with a full 40-hex hash; anything else is not a version. */
    fun parseRow(json: JSONObject?): VersionRow? {
        if (json == null) return null
        val hash = json.optString("hash", "").orEmpty()
        if (!COMMIT_40.matches(hash)) return null
        return VersionRow(
            hash = hash,
            date = json.optString("date", "").orEmpty(),
            subject = json.optString("subject", "").orEmpty(),
            branch = optText(json, "branch")
        )
    }

    /** Parses operations.history; null when the status carries no history object. */
    fun parseHistory(operations: JSONObject?): SoftwareHistory? {
        val history = operations?.optJSONObject("history") ?: return null
        val recent = history.optJSONObject("recent")
        return SoftwareHistory(
            recentBranch = recent?.optString("branch", "").orEmpty(),
            recent = rows(recent?.optJSONArray("entries")),
            installed = rows(history.optJSONArray("installed")),
            downloaded = rows(history.optJSONArray("downloaded")),
            previous = parseRow(history.optJSONObject("previous")),
            downloadedCommits = strings(history.optJSONArray("downloadedCommits")).toSet(),
            currentReleaseNotes = optText(history, "currentReleaseNotes"),
            downloadedReleaseNotes = optText(history, "downloadedReleaseNotes")
        )
    }

    private fun rows(array: JSONArray?): List<VersionRow> {
        if (array == null) return emptyList()
        val out = ArrayList<VersionRow>()
        for (i in 0 until array.length()) {
            parseRow(array.optJSONObject(i))?.let { out.add(it) }
        }
        return out
    }

    private fun strings(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until array.length()) {
            val s = array.optString(i, "").orEmpty()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    /**
     * The portal's versionEntries order (galaxy/web/js/software-status.js):
     * recent entries for this branch, then the downloaded rows (first only,
     * when [downloadedReady]), then the installed rows, then the previous
     * version — deduped by hash, first occurrence wins. The installed
     * commit is appended as an "Installed version" row when no list
     * mentions it, so the list always names what is running.
     */
    fun mergedEntries(
        history: SoftwareHistory,
        installedCommit: String,
        branch: String,
        downloadedReady: Boolean
    ): List<VersionEntry> {
        val byHash = LinkedHashMap<String, VersionEntry>()
        fun add(row: VersionRow) {
            if (!byHash.containsKey(row.hash)) {
                byHash[row.hash] = VersionEntry(row, badgeFor(row.hash, history, installedCommit))
            }
        }
        if (history.recentBranch == branch) {
            for (row in history.recent) add(row)
        }
        if (downloadedReady) {
            history.downloaded.firstOrNull()?.let { add(it) }
        }
        for (row in history.installed) add(row)
        history.previous?.let { add(it) }
        if (installedCommit.isNotEmpty() && !byHash.containsKey(installedCommit)) {
            byHash[installedCommit] = VersionEntry(
                VersionRow(installedCommit, "", "Installed version"),
                Badge.INSTALLED
            )
        }
        return byHash.values.toList()
    }

    private fun badgeFor(hash: String, history: SoftwareHistory, installedCommit: String): Badge =
        when {
            hash == installedCommit -> Badge.INSTALLED
            history.downloadedCommits.contains(hash) -> Badge.DOWNLOADED
            history.previous?.hash == hash -> Badge.PREVIOUS
            else -> Badge.NONE
        }

    /**
     * The server's own selectability rule (software_operations.action):
     * the hash must be in recent.entries for this branch, or in the
     * installed rows when the branch is the installed branch. The
     * dialog pre-checks this so it never sends a POST the server
     * must refuse with 409; the server remains the authority.
     */
    fun isSelectable(
        row: VersionRow,
        history: SoftwareHistory,
        branch: String,
        installedBranch: String
    ): Boolean {
        if (history.recentBranch == branch && history.recent.any { it.hash == row.hash }) return true
        if (branch == installedBranch && history.installed.any { it.hash == row.hash }) return true
        return false
    }

    /** First 8 of a full commit hash, as the portal and the dialog show it. */
    fun shortHash(hash: String): String = hash.take(8)

    /**
     * "Nov 29, 2026" from the server's ISO date; the raw value when it
     * does not start with a yyyy-MM-dd date, "—" when there is none.
     * Day precision only — the list never needs the time.
     */
    fun displayDate(iso: String): String {
        if (iso.isBlank()) return "—"
        return try {
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(iso.take(10))
                ?: return iso
            SimpleDateFormat("MMM d, yyyy", Locale.US).format(day)
        } catch (_: Exception) {
            iso
        }
    }

    /** The row's title: the commit subject, or its short hash when the server sent none. */
    fun displayLine(row: VersionRow): String =
        row.subject.ifBlank { shortHash(row.hash) }

    /** "abc12345 · Nov 29, 2026" under the title. */
    fun detailLine(row: VersionRow): String {
        val date = displayDate(row.date)
        return if (date == "—") shortHash(row.hash) else "${shortHash(row.hash)} · $date"
    }

    // -- Request bodies (exact key sets the server validates) ----------

    /** POST /api/software/action {"action": "versions", "branch": B}. */
    fun versionsBody(branch: String): JSONObject =
        JSONObject().put("action", "versions").put("branch", branch)

    /** POST {"action": "download-version", "branch", "expectedCommit", "selectedCommit"}. */
    fun downloadVersionBody(branch: String, expectedCommit: String, selectedCommit: String): JSONObject =
        JSONObject()
            .put("action", "download-version")
            .put("branch", branch)
            .put("expectedCommit", expectedCommit)
            .put("selectedCommit", selectedCommit)

    /** POST {"action": "rollback", "branch": <installed branch>}. */
    fun rollbackBody(branch: String): JSONObject =
        JSONObject().put("action", "rollback").put("branch", branch)

    /**
     * org.json's optString returns the literal string "null" for a JSON
     * null value; map it back to absent.
     */
    private fun optText(json: JSONObject, key: String): String? {
        if (json.isNull(key)) return null
        return json.optString(key, "").orEmpty().ifEmpty { null }
    }
}
