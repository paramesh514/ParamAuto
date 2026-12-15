package com.parampilot.auto

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlin.math.roundToInt

/**
 * Settings backup & restore + changed settings (Galaxy-parity
 * day 7, gap #9).
 *
 * Mirrors the two Galaxy portal surfaces for the same job —
 * the ToggleBackup maintenance group (download a portable
 * "galaxy-toggles" backup, restore one from a file) and the
 * "Show Non-Default Values" recovery page (list every setting
 * changed from its StarPilot default, reset the chosen ones).
 *
 * - Backup: GET /api/settings/backup, then Share sends the
 *   JSON as a cacheDir file via FileProvider (EXTRA_STREAM) so
 *   Param can keep it wherever he keeps files — a 256 KiB backup
 *   pretty-printed into EXTRA_TEXT can exceed the Binder
 *   transaction buffer and crash with TransactionTooLargeException.
 *   The app writes no files to shared storage and asks for no
 *   storage permission.
 * - Restore: the system file picker (ACTION_OPEN_DOCUMENT)
 *   reads a backup, the dialog reviews it (date, toggle count,
 *   vehicle, layout, units) and POSTs it verbatim to
 *   /api/settings/restore. The comma validates every entry
 *   before the first write and reports what it restored,
 *   skipped, or left unchanged.
 * - Changed settings: GET /api/settings/non-defaults lists
 *   every changed setting with its current and default value;
 *   Reset selected / Reset all runs the recovery preview +
 *   confirm in one session (the preview expires after 60 s,
 *   so the confirm dialog says so). A success reloads the
 *   list from the comma, like the portal; a failure surfaces
 *   the server's error and leaves the list as it was.
 *
 * Backup download and restore are HTTP-only (LAN or Cloud):
 * a document of up to 256 KiB does not ride the BLE bridge,
 * the same reason the camera snapshot and Sentry photos are
 * HTTP-only. The changed-settings list and the reset flow are
 * small JSON and work over any transport.
 */
object SettingsBackupDialog {

    /** File-picker round-trip for the restore file (MainActivity dispatches to [handleActivityResult]). */
    const val REQ_PICK_BACKUP = 4212

    /** The pending restore-file callback, set by [pickBackupFile] and consumed exactly once. */
    var pendingPick: ((Uri?) -> Unit)? = null

    /**
     * A picked restore Uri whose sheet/activity was gone when the
     * picker returned (recreation/process death). Uri only — no
     * Activity/Dialog reference — consumed by the next [show].
     */
    private var pendingRestoreUri: Uri? = null

    /**
     * MainActivity's onActivityResult hands the picker result
     * here. True when this request code was ours (handled or
     * not); false so the caller can try the next handler.
     */
    fun handleActivityResult(
        activity: Activity,
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ): Boolean {
        if (requestCode != REQ_PICK_BACKUP) return false
        val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
        val callback = pendingPick
        pendingPick = null
        if (callback != null) {
            callback(uri)
        } else if (uri != null) {
            // Sheet/activity was recreated while the picker was
            // open: keep the Uri (with a persistable grant when the
            // picker offered one) instead of dropping it silently.
            try {
                activity.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) { /* temporary grant may still work */ }
            pendingRestoreUri = uri
            Toast.makeText(
                activity,
                "Backup file picked — reopen Settings backup & restore to review it",
                Toast.LENGTH_LONG
            ).show()
        }
        return true
    }

    fun show(activity: Activity, client: CommaClient?) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()

        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        val sg = SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1"))

        val (dialog, body, pal) = M3Sheet.create(
            activity,
            "Settings backup & restore",
            "Back up the comma's toggles, restore a backup, or reset changed settings to their defaults. " +
                "Backup & restore need Wi-Fi or Cloud — changed settings work over any connection."
        )

        // Dialog state. The views are built below; the helpers
        // are declared first (Kotlin local functions cannot be
        // called before their declaration) and read them once
        // assigned.
        var downloaded: org.json.JSONObject? = null
        var picked: SettingsBackup.Backup? = null
        var snapshot: SettingsBackup.NonDefaults? = null
        val selected = mutableSetOf<Int>()
        var busy = false
        lateinit var backupStatus: TextView
        lateinit var shareBtn: TextView
        lateinit var restoreStatus: TextView
        lateinit var restoreBtn: TextView
        lateinit var ndStatus: TextView
        lateinit var listBox: LinearLayout

        fun renderNonDefaults(snap: SettingsBackup.NonDefaults) {
            listBox.removeAllViews()
            ndStatus.text = snap.headerLine()
            if (snap.count == 0) return
            listBox.addView(detailText(activity, pal, snap.scope))
            if (snap.resettableCount < snap.count) {
                listBox.addView(
                    detailText(
                        activity, pal,
                        "Some settings are unavailable for this vehicle. " +
                            "Their saved values remain unchanged."
                    )
                )
            }
            for (row in snap.rows) {
                val rowBox = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                val check = CheckBox(activity).apply {
                    isEnabled = row.resetAvailable
                    isChecked = selected.contains(row.id)
                    setOnCheckedChangeListener { _, isChecked ->
                        if (isChecked) selected.add(row.id) else selected.remove(row.id)
                    }
                }
                rowBox.addView(check)
                val texts = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                }
                texts.addView(
                    TextView(activity).apply {
                        text = row.label
                        textSize = 14f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(pal.textPrimary)
                    }
                )
                texts.addView(
                    detailText(activity, pal, "Current: ${row.current} · Default: ${row.default}")
                )
                if (!row.available && row.reason.isNotBlank()) {
                    texts.addView(detailText(activity, pal, row.reason))
                }
                rowBox.addView(texts)
                listBox.addView(rowBox)
            }
        }

        fun loadNonDefaults() {
            ndStatus.text = "Loading changed settings…"
            listBox.removeAllViews()
            selected.clear()
            Thread {
                val (code, json) = sg.fetchNonDefaults()
                val snap = SettingsBackup.parseNonDefaults(json)
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    when {
                        code !in 200..299 || json == null -> {
                            ndStatus.text = "Couldn't load changed settings — " +
                                describeError(code, json?.optString("error", ""))
                        }
                        snap == null -> {
                            ndStatus.text = "Changed settings are unavailable"
                        }
                        else -> {
                            snapshot = snap
                            renderNonDefaults(snap)
                        }
                    }
                }
            }.start()
        }

        fun doConfirmReset(intent: String) {
            if (busy) return
            busy = true
            ndStatus.text = "Resetting…"
            Thread {
                val (code, json) = sg.postRecoveryConfirm(
                    SettingsBackup.recoveryConfirmPayload(intent)
                )
                val result = SettingsBackup.parseRecoveryResult(json)
                activity.runOnUiThread {
                    busy = false
                    if (!dialog.isShowing) return@runOnUiThread
                    when {
                        code == SgGalaxyClient.CODE_AMBIGUOUS -> {
                            ndStatus.text = "Outcome unknown — the reset " +
                                "may have run. Reopen Changed settings " +
                                "to check what applied."
                            loadNonDefaults()
                        }
                        code == -1 -> {
                            ndStatus.text = "Couldn't reach the comma — " +
                                "outcome unknown. Reopen Changed settings " +
                                "to check what applied."
                        }
                        code !in 200..299 || json == null -> {
                            ndStatus.text = "Reset failed — " +
                                describeError(code, json?.optString("error", ""))
                            if (code == 409) loadNonDefaults()
                        }
                        result == null -> {
                            ndStatus.text =
                                "The comma's reset answer could not be read"
                        }
                        else -> {
                            ndStatus.text = result.summaryLine()
                            loadNonDefaults()
                        }
                    }
                }
            }.start()
        }

        fun confirmReset(preview: SettingsBackup.RecoveryPreview) {
            val (cdialog, cbody, cpal) = M3Sheet.create(
                activity,
                "Reset ${preview.count} settings?",
                "Confirm within a minute — the preview expires"
            )
            val question = TextView(activity).apply {
                text = preview.question
                textSize = 14f
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setTextColor(cpal.textPrimary)
            }
            cbody.addView(question)
            for (label in preview.labels) {
                cbody.addView(rowText(activity, cpal, label))
            }
            cbody.addView(
                M3Sheet.buttonRow(
                    activity,
                    M3Sheet.tonalButton(activity, cpal, "Cancel") {
                        cdialog.dismiss()
                    },
                    M3Sheet.primaryButton(activity, cpal, "Reset settings") {
                        cdialog.dismiss()
                        doConfirmReset(preview.intent)
                    }
                )
            )
            if (!activity.isFinishing && !activity.isDestroyed) DialogRegistry.show(cdialog)
        }

        fun reviewSelected(ids: List<Int>) {
            val snap = snapshot ?: return
            if (ids.isEmpty()) {
                Toast.makeText(
                    activity,
                    if (snap.resettableCount == 0) {
                        "Nothing can be reset right now — " +
                            "park the vehicle and refresh"
                    } else {
                        "Select at least one setting to reset"
                    },
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            if (busy) return
            busy = true
            ndStatus.text = "Preparing reset…"
            Thread {
                val (code, json) = sg.postRecoveryPreview(
                    SettingsBackup.recoveryPreviewPayload(snap.view, ids)
                )
                val preview = SettingsBackup.parseRecoveryPreview(json)
                activity.runOnUiThread {
                    busy = false
                    if (!dialog.isShowing) return@runOnUiThread
                    when {
                        code !in 200..299 || json == null -> {
                            ndStatus.text = "Couldn't prepare the reset — " +
                                describeError(code, json?.optString("error", ""))
                            if (code == 409) loadNonDefaults()
                        }
                        preview == null -> {
                            ndStatus.text =
                                "The comma's reset preview could not be read"
                        }
                        else -> confirmReset(preview)
                    }
                }
            }.start()
        }

        fun downloadBackup() {
            if (busy) return
            busy = true
            backupStatus.text = "Downloading backup…"
            Thread {
                val (code, json) = sg.fetchSettingsBackup()
                val backup = SettingsBackup.parseBackup(json)
                activity.runOnUiThread {
                    busy = false
                    if (!dialog.isShowing) return@runOnUiThread
                    when {
                        code !in 200..299 || json == null -> {
                            backupStatus.text = "Couldn't download the backup — " +
                                describeError(code, json?.optString("error", ""))
                        }
                        backup == null -> {
                            backupStatus.text =
                                "The comma's backup could not be read"
                        }
                        else -> {
                            downloaded = backup.raw
                            backupStatus.text = backup.summaryLine()
                            shareBtn.isEnabled = true
                        }
                    }
                }
            }.start()
        }

        fun shareBackup() {
            val backup = downloaded ?: return
            try {
                val dir = File(activity.cacheDir, "shared").apply { mkdirs() }
                val file = File(dir, "paramauto-settings-backup.json")
                file.writeText(backup.toString(2))
                val uri = FileProvider.getUriForFile(
                    activity, "${activity.packageName}.fileprovider", file
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(Intent.EXTRA_SUBJECT, "ParamAuto settings backup")
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newUri(
                        activity.contentResolver, "ParamAuto settings backup", uri
                    )
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.startActivity(
                    Intent.createChooser(intent, "Share settings backup")
                )
            } catch (e: Exception) {
                Toast.makeText(
                    activity,
                    "Couldn't share the backup: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        fun restorePicked() {
            val backup = picked ?: return
            if (busy) return
            busy = true
            restoreStatus.text = "Restoring ${backup.settings.size} toggles…"
            Thread {
                val (code, json) = sg.postSettingsRestore(backup.raw)
                val result = SettingsBackup.parseRestoreResult(json)
                activity.runOnUiThread {
                    busy = false
                    if (!dialog.isShowing) return@runOnUiThread
                    when {
                        code == -1 -> {
                            restoreStatus.text = "Couldn't reach the comma — " +
                                "outcome unknown. Reopen Changed settings " +
                                "to check what applied."
                            loadNonDefaults()
                        }
                        code !in 200..299 || json == null -> {
                            restoreStatus.text = "Restore failed — " +
                                describeError(code, json?.optString("error", ""))
                        }
                        result == null -> {
                            restoreStatus.text =
                                "The comma's restore answer could not be read"
                        }
                        result.complete -> {
                            restoreStatus.text =
                                result.summaryLine(backup.hasLayout)
                            picked = null
                            restoreBtn.isEnabled = false
                            loadNonDefaults()
                        }
                        else -> {
                            restoreStatus.text =
                                (result.error ?: "Restore stopped early.") +
                                    " · " + result.summaryLine(backup.hasLayout)
                            loadNonDefaults()
                        }
                    }
                }
            }.start()
        }

        fun readPickedFile(uri: Uri) {
            restoreStatus.text = "Reading backup file…"
            Thread {
                val (backup, error) = readBackupFile(activity, uri)
                activity.runOnUiThread {
                    if (!dialog.isShowing) {
                        // Sheet closed while reading: keep the Uri
                        // for the next open instead of dropping it.
                        pendingRestoreUri = uri
                        return@runOnUiThread
                    }
                    if (error != null) {
                        picked = null
                        restoreBtn.isEnabled = false
                        restoreStatus.text = error
                    } else if (backup != null) {
                        picked = backup
                        restoreBtn.isEnabled = true
                        restoreStatus.text = backup.reviewLine()
                    } else {
                        picked = null
                        restoreBtn.isEnabled = false
                        restoreStatus.text = "Choose a Galaxy toggle backup."
                    }
                }
            }.start()
        }

        // --- Backup ---
        body.addView(sectionHeader(activity, pal, "Backup"))
        backupStatus = TextView(activity).apply {
            text = "No backup downloaded yet."
            textSize = 13f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textSecondary)
        }
        body.addView(backupStatus)
        shareBtn = M3Sheet.tonalButton(activity, pal, "Share backup") {
            shareBackup()
        }.apply { isEnabled = false }
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Download backup") {
                    downloadBackup()
                },
                shareBtn
            )
        )

        // --- Restore ---
        body.addView(sectionHeader(activity, pal, "Restore"))
        restoreStatus = TextView(activity).apply {
            text = "Pick a backup file to review it before restoring."
            textSize = 13f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textSecondary)
        }
        body.addView(restoreStatus)
        restoreBtn = M3Sheet.primaryButton(activity, pal, "Restore") {
            restorePicked()
        }.apply { isEnabled = false }
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Choose backup file…") {
                    val onPicked: (Uri?) -> Unit = { uri ->
                        if (uri != null) readPickedFile(uri)
                    }
                    // Dismissing the sheet (incl. activity destroy
                    // while the picker is open) must not leave a
                    // static closure over this Activity/Dialog.
                    dialog.setOnDismissListener {
                        if (pendingPick === onPicked) pendingPick = null
                    }
                    pickBackupFile(activity, onPicked)
                },
                restoreBtn
            )
        )

        // --- Changed settings ---
        body.addView(sectionHeader(activity, pal, "Changed settings"))
        ndStatus = TextView(activity).apply {
            text = "Loading changed settings…"
            textSize = 13f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textSecondary)
        }
        body.addView(ndStatus)
        listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listBox)
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Reset selected") {
                    if (snapshot == null) {
                        Toast.makeText(
                            activity, "Changed settings are still loading",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@tonalButton
                    }
                    reviewSelected(selected.toList())
                },
                M3Sheet.tonalButton(activity, pal, "Reset all") {
                    val snap = snapshot
                    if (snap == null) {
                        Toast.makeText(
                            activity, "Changed settings are still loading",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@tonalButton
                    }
                    reviewSelected(
                        snap.rows.filter { it.resetAvailable }.map { it.id }
                    )
                }
            )
        )
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Refresh") {
                    loadNonDefaults()
                },
                M3Sheet.primaryButton(activity, pal, "Done") { dialog.dismiss() }
            )
        )
        if (activity.isFinishing || activity.isDestroyed) return
        DialogRegistry.show(dialog)

        loadNonDefaults()
        pendingRestoreUri?.let { uri ->
            pendingRestoreUri = null
            readPickedFile(uri)
        }
    }

    /** Opens the system picker for a backup JSON file; [onPicked] runs with the chosen Uri, or null. */
    private fun pickBackupFile(activity: Activity, onPicked: (Uri?) -> Unit) {
        if (activity !is MainActivity) {
            Toast.makeText(
                activity,
                "Restore needs the phone app's Settings screen",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        pendingPick = onPicked
        try {
            @Suppress("DEPRECATION")
            activity.startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                },
                REQ_PICK_BACKUP
            )
        } catch (_: Exception) {
            pendingPick = null
            Toast.makeText(
                activity,
                "No file picker is available on this phone",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /**
     * Reads a picked backup file with a hard size cap — a file
     * larger than the server's 256 KiB backup limit is rejected
     * before it is parsed, never read whole into memory.
     */
    private fun readBackupFile(
        activity: Activity,
        uri: Uri
    ): Pair<SettingsBackup.Backup?, String?> {
        val bytes = try {
            activity.contentResolver.openInputStream(uri)?.use { stream ->
                readCapped(stream, SettingsBackup.MAX_BYTES + 1)
            } ?: return null to "Could not read the backup file."
        } catch (_: Exception) {
            return null to "Could not read the backup file."
        }
        if (bytes == null) return null to "Toggle backup is too large."
        return SettingsBackup.validateBackupText(bytes.toString(Charsets.UTF_8))
    }

    private fun readCapped(stream: InputStream, cap: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > cap) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun describeError(code: Int, serverError: String?): String = when {
        !serverError.isNullOrBlank() -> serverError
        code == 401 -> "Sign in to Galaxy first"
        code == 503 -> "Settings are unavailable"
        code == SgGalaxyClient.CODE_AMBIGUOUS -> "Outcome unknown"
        code == -1 -> "Couldn't reach the comma"
        else -> "HTTP $code"
    }

    private fun sectionHeader(
        activity: Activity,
        pal: M3Sheet.Palette,
        text: String
    ): TextView {
        val den = activity.resources.displayMetrics.density
        return TextView(activity).apply {
            this.text = text
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(pal.accentBlue)
            setPadding(0, (14 * den).roundToInt(), 0, (2 * den).roundToInt())
        }
    }

    private fun rowText(
        activity: Activity,
        pal: M3Sheet.Palette,
        text: String
    ): TextView = TextView(activity).apply {
        this.text = text
        textSize = 14f
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        setTextColor(pal.textPrimary)
        val den = activity.resources.displayMetrics.density
        setPadding(0, (3 * den).roundToInt(), 0, (3 * den).roundToInt())
    }

    private fun detailText(
        activity: Activity,
        pal: M3Sheet.Palette,
        text: String
    ): TextView = TextView(activity).apply {
        this.text = text
        textSize = 13f
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        setTextColor(pal.textSecondary)
        val den = activity.resources.displayMetrics.density
        setPadding(0, (2 * den).roundToInt(), 0, (2 * den).roundToInt())
    }
}
