package com.parampilot.auto

import android.app.Activity
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Crash reports viewer (Galaxy-parity, gap #21).
 *
 * Lists the comma's stored crash reports from GET
 * /api/crash-reports, newest first, with the totals line from
 * [CrashReports.Snapshot.headerLine]. Tapping View fetches the
 * report's text (GET /api/crash-reports/<token>, 256 KiB cap
 * server-side) into a preview sheet; Delete and Delete all post
 * the source-pinned bodies to POST /api/crash-reports/delete
 * behind explicit confirms. Any failure surfaces the server's
 * error and the list is left as-is; a success reloads the list
 * from the comma.
 *
 * Like the Galaxy portal (crash-reports.js polls every 30 s), the
 * list quietly refreshes every [POLL_MS] while the viewer is open;
 * a failed background refresh keeps the shown list and only notes
 * the failure in the status line. The preview rides HTTP only —
 * 256 KiB does not ride the Bluetooth bridge (the settings-backup
 * rule), so over Bluetooth the View action says so instead of
 * failing obscurely.
 */
object CrashReportsDialog {

    private const val POLL_MS = 30_000L

    fun show(activity: Activity, client: CommaClient?) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()

        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        val sg = SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1"))
        val bluetooth = NavStateManager.activeTransport ==
            NavStateManager.TransportType.BLUETOOTH

        val (dialog, body, pal) = M3Sheet.create(
            activity,
            "Crash reports",
            "Crash logs stored on the comma — newest first"
        )
        val status = TextView(activity).apply {
            text = "Loading crash reports…"
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textSecondary)
        }
        body.addView(status)
        val warn = TextView(activity).apply {
            textSize = 13f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.accentAmber)
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        body.addView(warn)
        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listBox)

        var shownReports: List<CrashReports.Report> = emptyList()
        var shownTotal = 0
        lateinit var deleteAllBtn: TextView
        // Assigned once load() exists below; the render callbacks
        // reference it to reload after a delete.
        var loadInitial: () -> Unit = {}

        fun render(snapshot: CrashReports.Snapshot) {
            shownReports = snapshot.reports
            shownTotal = snapshot.reportCount
            listBox.removeAllViews()
            status.text = if (snapshot.reports.isEmpty()) {
                "No crash reports stored on the comma"
            } else {
                snapshot.headerLine()
            }
            val warnings = mutableListOf<String>()
            if (snapshot.scanIncomplete) {
                warnings.add("This scan was incomplete. More reports may exist.")
            }
            if (snapshot.listLimited) {
                warnings.add("Showing the newest ${CrashReports.MAX_LIST} reports.")
            }
            warn.text = warnings.joinToString("\n")
            warn.visibility = if (warnings.isEmpty()) View.GONE else View.VISIBLE
            deleteAllBtn.visibility =
                if (snapshot.reports.isEmpty()) View.GONE else View.VISIBLE
            for (report in snapshot.reports) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(10), 0, dp(10))
                }
                val headerRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                val label = TextView(activity).apply {
                    text = report.name
                    textSize = 14f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(pal.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                }
                headerRow.addView(label)
                val viewBtn = TextView(activity).apply {
                    text = "View"
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(pal.accentBlue)
                    setPadding(dp(12), dp(4), dp(4), dp(4))
                    setOnClickListener {
                        openPreview(activity, sg, report, bluetooth)
                    }
                }
                headerRow.addView(viewBtn)
                val deleteBtn = TextView(activity).apply {
                    text = "Delete"
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(HudOverlay.COLOR_ACCENT_RED)
                    setPadding(dp(12), dp(4), dp(4), dp(4))
                    setOnClickListener {
                        confirmDelete(activity, sg, report) { loadInitial() }
                    }
                }
                headerRow.addView(deleteBtn)
                card.addView(headerRow)
                val detail = TextView(activity).apply {
                    text = report.detailLine()
                    textSize = 12f
                    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    setTextColor(pal.textSecondary)
                    setPadding(0, dp(2), 0, 0)
                }
                card.addView(detail)
                listBox.addView(card)
            }
        }

        // The portal polls while its page is open; mirror that here.
        val handler = Handler(Looper.getMainLooper())
        lateinit var pollRunnable: Runnable
        fun load(background: Boolean) {
            Thread {
                val (code, json) = sg.fetchCrashReports()
                val snapshot = CrashReports.parse(json)
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    when {
                        code in 200..299 && snapshot != null -> render(snapshot)
                        background && shownReports.isNotEmpty() -> {
                            status.text = "Refresh failed — " +
                                describeError(code, json?.optString("error", ""))
                        }
                        code !in 200..299 || json == null -> {
                            listBox.removeAllViews()
                            warn.visibility = View.GONE
                            deleteAllBtn.visibility = View.GONE
                            status.text = "Couldn't load crash reports — " +
                                describeError(code, json?.optString("error", ""))
                        }
                        else -> {
                            listBox.removeAllViews()
                            warn.visibility = View.GONE
                            deleteAllBtn.visibility = View.GONE
                            status.text = "Crash reports are unavailable"
                        }
                    }
                }
            }.start()
        }
        loadInitial = { load(background = false) }
        pollRunnable = Runnable {
            if (dialog.isShowing) {
                load(background = true)
                handler.postDelayed(pollRunnable, POLL_MS)
            }
        }
        dialog.setOnDismissListener { handler.removeCallbacks(pollRunnable) }

        deleteAllBtn = M3Sheet.dangerButton(activity, pal, "Delete all") {
            confirmDeleteAll(activity, sg, shownTotal) { loadInitial() }
        }.apply { visibility = View.GONE }
        body.addView(
            M3Sheet.buttonRow(
                activity,
                deleteAllBtn,
                M3Sheet.primaryButton(activity, pal, "Done") { dialog.dismiss() }
            )
        )
        DialogRegistry.show(dialog)

        loadInitial()
        handler.postDelayed(pollRunnable, POLL_MS)
    }

    private fun openPreview(
        activity: Activity,
        sg: SgGalaxyClient,
        report: CrashReports.Report,
        bluetooth: Boolean
    ) {
        val (dialog, body, pal) = M3Sheet.create(activity, report.name, report.detailLine())
        val status = TextView(activity).apply {
            textSize = 13f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.accentAmber)
            visibility = View.GONE
        }
        body.addView(status)
        val textView = TextView(activity).apply {
            text = "Loading…"
            textSize = 12f
            typeface = Typeface.create("monospace", Typeface.NORMAL)
            setTextColor(pal.textPrimary)
            setTextIsSelectable(true)
        }
        body.addView(textView)
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.primaryButton(activity, pal, "Done") { dialog.dismiss() }
            )
        )
        DialogRegistry.show(dialog)
        if (bluetooth) {
            textView.text = "Report text needs a local or Cloud connection — " +
                "Bluetooth can't carry it."
            return
        }
        Thread {
            val (code, json) = sg.fetchCrashReportPreview(report.id)
            val preview = CrashReports.parsePreview(json, report.name)
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                when {
                    code in 200..299 && preview != null -> {
                        textView.text = preview.text
                        if (preview.truncated) {
                            status.text = "Showing the first 256 KB — the comma cut the rest."
                            status.visibility = View.VISIBLE
                        }
                    }
                    code !in 200..299 || json == null -> {
                        textView.text = "Couldn't load this report — " +
                            describeError(code, json?.optString("error", ""))
                    }
                    else -> {
                        textView.text = "This report changed since the list loaded — " +
                            "close and reopen the list to refresh it."
                    }
                }
            }
        }.start()
    }

    private fun describeError(
        code: Int,
        serverError: String?,
        unavailableText: String = "Crash reports are unavailable"
    ): String = when {
        !serverError.isNullOrBlank() -> serverError
        code == 401 -> "Sign in to Galaxy first"
        code == 503 -> unavailableText
        code == SgGalaxyClient.CODE_AMBIGUOUS -> "Outcome unknown"
        code == -1 -> "Couldn't reach the comma"
        else -> "HTTP $code"
    }

    private fun confirmDelete(
        activity: Activity,
        sg: SgGalaxyClient,
        report: CrashReports.Report,
        onDeleted: () -> Unit
    ) {
        val (dialog, body, pal) = M3Sheet.create(activity, "Delete crash report?")
        val msg = TextView(activity).apply {
            text = "${report.name}\n${report.detailLine()}\n\n" +
                "This removes the report from the comma. This cannot be undone."
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textPrimary)
        }
        body.addView(msg)
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Cancel") { dialog.dismiss() },
                M3Sheet.dangerButton(activity, pal, "Delete") {
                    dialog.dismiss()
                    delete(activity, sg, CrashReports.deletePayload(report.id)) {
                        Toast.makeText(
                            activity,
                            "Deleted ${report.name}",
                            Toast.LENGTH_SHORT
                        ).show()
                        onDeleted()
                    }
                }
            )
        )
        DialogRegistry.show(dialog)
    }

    private fun confirmDeleteAll(
        activity: Activity,
        sg: SgGalaxyClient,
        totalCount: Int,
        onDeleted: () -> Unit
    ) {
        val (dialog, body, pal) = M3Sheet.create(activity, "Delete all crash reports?")
        val msg = TextView(activity).apply {
            // The server's delete-all removes EVERY stored report,
            // not just the listed page — say the comma's own total.
            text = "This removes all $totalCount crash reports stored on the comma. " +
                "This cannot be undone."
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textPrimary)
        }
        body.addView(msg)
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Cancel") { dialog.dismiss() },
                M3Sheet.dangerButton(activity, pal, "Delete all") {
                    dialog.dismiss()
                    delete(activity, sg, CrashReports.deleteAllPayload()) {
                        Toast.makeText(
                            activity,
                            "Deleted all crash reports",
                            Toast.LENGTH_SHORT
                        ).show()
                        onDeleted()
                    }
                }
            )
        )
        DialogRegistry.show(dialog)
    }

    private fun delete(
        activity: Activity,
        sg: SgGalaxyClient,
        body: org.json.JSONObject,
        onDeleted: () -> Unit
    ) {
        Thread {
            val (code, resp) = sg.postCrashReportsDelete(body)
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                if (code in 200..299) {
                    onDeleted()
                } else {
                    val err = resp?.optString("error", "")?.ifEmpty { null }
                    val msg = when {
                        !err.isNullOrBlank() -> err
                        code == SgGalaxyClient.CODE_AMBIGUOUS ->
                            "Outcome unknown — the delete may have run; " +
                                "reopen the list to check"
                        code == -1 -> "Couldn't reach the comma"
                        else -> "HTTP $code"
                    }
                    Toast.makeText(
                        activity,
                        "Delete failed — $msg",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }
}
