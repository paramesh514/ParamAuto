package com.parampilot.auto

import android.app.Activity
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Drive history & statistics viewer (Galaxy-parity day 5,
 * gap #15).
 *
 * Shows the comma's analyzed drive history from
 * GET /api/drives/stats — the same snapshot the Galaxy portal's
 * drive-stats page renders: totals, this week, last drive,
 * recent drives, personal records, per-model totals, analysis
 * state and failures, and the coverage line that says how much
 * history the snapshot actually covers. Units follow the
 * snapshot's isMetric flag.
 *
 * Each recent drive can be ignored (or included again) through
 * POST /api/drives/ignore, behind a confirm that names the
 * drive — ignoring removes it from every total, record and
 * model sum on the comma. A success reloads the snapshot from
 * the comma, like the portal; a failure surfaces the server's
 * error and leaves the list exactly as it was.
 *
 * The payload is small JSON, so — unlike Sentry photos — this
 * loads over any transport, Bluetooth included.
 */
object DriveHistoryDialog {

    fun show(activity: Activity, client: CommaClient?) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()

        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        val sg = SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1"))

        val (dialog, body, pal) = M3Sheet.create(
            activity,
            "Drive history",
            "Analyzed drives from the comma — totals count complete drives that are not ignored"
        )
        val status = TextView(activity).apply {
            text = "Loading drive history…"
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textSecondary)
        }
        body.addView(status)
        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listBox)

        fun render(stats: DriveHistory.Stats) {
            listBox.removeAllViews()
            status.text = stats.totals.headerLine(stats.isMetric)
            stats.totals.aolLine()?.let { line ->
                listBox.addView(detailText(activity, pal, line))
            }
            stats.analysis.summaryLine()?.let { line ->
                listBox.addView(detailText(activity, pal, line))
            }
            stats.coverage?.let { coverage ->
                listBox.addView(detailText(activity, pal, coverage.summaryLine()))
            }

            listBox.addView(sectionHeader(activity, pal, "This week"))
            listBox.addView(detailText(activity, pal, stats.week.headerLine(stats.isMetric)))
            stats.week.aolLine()?.let { line ->
                listBox.addView(detailText(activity, pal, line))
            }
            for (day in stats.week.days) {
                listBox.addView(rowText(activity, pal, day.rowLabel(stats.isMetric)))
            }

            stats.lastDrive?.let { drive ->
                listBox.addView(sectionHeader(activity, pal, "Last drive"))
                listBox.addView(rowText(activity, pal, drive.rowLabel(stats.isMetric)))
                listBox.addView(detailText(activity, pal, drive.detailLine()))
            }

            if (stats.recentDrives.isNotEmpty()) {
                listBox.addView(sectionHeader(activity, pal, "Recent drives"))
                for (drive in stats.recentDrives) {
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, dp(6), 0, dp(6))
                    }
                    val headerRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    val label = TextView(activity).apply {
                        text = drive.rowLabel(stats.isMetric)
                        textSize = 14f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(pal.textPrimary)
                        layoutParams = LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                        )
                    }
                    headerRow.addView(label)
                    val toggleBtn = TextView(activity).apply {
                        text = if (drive.ignored) "Include" else "Ignore"
                        textSize = 13f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(pal.accentBlue)
                        setPadding(dp(12), dp(4), dp(4), dp(4))
                        setOnClickListener {
                            confirmToggle(activity, sg, drive, stats.isMetric) {
                                load(activity, sg, dialog, status, listBox, ::render)
                            }
                        }
                    }
                    headerRow.addView(toggleBtn)
                    card.addView(headerRow)
                    card.addView(detailText(activity, pal, drive.detailLine()))
                    listBox.addView(card)
                }
            }

            if (stats.records.isNotEmpty()) {
                listBox.addView(sectionHeader(activity, pal, "Personal records"))
                for (record in stats.records) {
                    listBox.addView(rowText(activity, pal, record.rowLabel(stats.isMetric)))
                }
            }

            if (stats.models.isNotEmpty()) {
                listBox.addView(sectionHeader(activity, pal, "By driving model"))
                for (model in stats.models) {
                    listBox.addView(rowText(activity, pal, model.rowLabel(stats.isMetric)))
                }
            }

            if (stats.analysis.failures.isNotEmpty()) {
                listBox.addView(sectionHeader(activity, pal, "Analysis failures"))
                for (failure in stats.analysis.failures) {
                    val text = StringBuilder(failure.routeId)
                    text.append(" — ").append(failure.reason)
                    text.append(" · ").append(failure.attempts)
                        .append(if (failure.attempts == 1) " attempt" else " attempts")
                    if (failure.retryStopped) text.append(" · retries stopped")
                    listBox.addView(rowText(activity, pal, text.toString()))
                }
            }
        }

        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Refresh") {
                    status.text = "Loading drive history…"
                    listBox.removeAllViews()
                    load(activity, sg, dialog, status, listBox, ::render)
                },
                M3Sheet.primaryButton(activity, pal, "Done") { dialog.dismiss() }
            )
        )
        DialogRegistry.show(dialog)

        load(activity, sg, dialog, status, listBox, ::render)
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

    private fun load(
        activity: Activity,
        sg: SgGalaxyClient,
        dialog: android.app.Dialog,
        status: TextView,
        listBox: LinearLayout,
        render: (DriveHistory.Stats) -> Unit
    ) {
        Thread {
            val (code, json) = sg.fetchDriveStats()
            val stats = DriveHistory.parse(json)
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                when {
                    code !in 200..299 || json == null -> {
                        listBox.removeAllViews()
                        status.text = "Couldn't load drive history — " +
                            describeError(code, json?.optString("error", ""))
                    }
                    stats == null -> {
                        listBox.removeAllViews()
                        status.text = "Driving history is unavailable"
                    }
                    else -> render(stats)
                }
            }
        }.start()
    }

    private fun describeError(code: Int, serverError: String?): String = when {
        !serverError.isNullOrBlank() -> serverError
        code == 401 -> "Sign in to Galaxy first"
        code == 503 -> "Driving history is unavailable"
        code == SgGalaxyClient.CODE_AMBIGUOUS -> "Outcome unknown"
        code == -1 -> "Couldn't reach the comma"
        else -> "HTTP $code"
    }

    private fun confirmToggle(
        activity: Activity,
        sg: SgGalaxyClient,
        drive: DriveHistory.Drive,
        metric: Boolean,
        onDone: () -> Unit
    ) {
        val ignoring = !drive.ignored
        val (dialog, body, pal) = M3Sheet.create(
            activity,
            if (ignoring) "Ignore this drive?" else "Include this drive?"
        )
        val msg = TextView(activity).apply {
            text = drive.rowLabel(metric) + "\n\n" +
                if (ignoring) {
                    "It stops counting toward totals, personal records " +
                        "and model stats on the comma. You can include " +
                        "it again from this list."
                } else {
                    "It counts toward totals, personal records and " +
                        "model stats on the comma again."
                }
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textPrimary)
        }
        body.addView(msg)
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Cancel") { dialog.dismiss() },
                M3Sheet.primaryButton(
                    activity, pal, if (ignoring) "Ignore" else "Include"
                ) {
                    dialog.dismiss()
                    postToggle(activity, sg, drive, ignoring, onDone)
                }
            )
        )
        DialogRegistry.show(dialog)
    }

    private fun postToggle(
        activity: Activity,
        sg: SgGalaxyClient,
        drive: DriveHistory.Drive,
        ignored: Boolean,
        onDone: () -> Unit
    ) {
        Thread {
            val (code, resp) = sg.postDriveIgnore(
                DriveHistory.ignorePayload(drive.routeId, ignored)
            )
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                if (code in 200..299) {
                    Toast.makeText(
                        activity,
                        if (ignored) "Drive ignored" else "Drive included",
                        Toast.LENGTH_SHORT
                    ).show()
                    onDone()
                } else {
                    val err = resp?.optString("error", "")?.ifEmpty { null }
                    val msg = when {
                        !err.isNullOrBlank() -> err
                        code == SgGalaxyClient.CODE_AMBIGUOUS ->
                            "Outcome unknown — the change may have run; " +
                                "reopen the list to check"
                        code == -1 -> "Couldn't reach the comma"
                        else -> "HTTP $code"
                    }
                    Toast.makeText(
                        activity,
                        (if (ignored) "Ignore failed — " else "Include failed — ") + msg,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }
}
