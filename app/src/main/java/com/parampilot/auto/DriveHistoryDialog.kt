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
 * Drive history & statistics viewer (Galaxy-parity day 5, gap #15).
 *
 * Shows the comma's analyzed drive history from
 * GET /api/drives/stats — all-time totals, the Monday-first week,
 * the last drive, the recent drives (newest first), personal
 * records and per-model totals — with the analysis state and the
 * coverage line the snapshot carries. Each recent drive can be
 * ignored or included again (POST /api/drives/ignore); ignored
 * drives are excluded from the totals and records server-side,
 * and the list reloads from the comma after every change, like
 * the Galaxy portal does.
 *
 * Nothing here is a placeholder: a quantity the comma did not
 * report is omitted (never zero-filled), an incomplete drive
 * names the server's reason, and a payload that fails the
 * portal's validity checks reads as "history unavailable"
 * instead of a partial list. The snapshot is small JSON, so —
 * unlike Sentry photos — it loads over any transport, Bluetooth
 * included.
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
            "Totals, recent drives & personal records from the comma"
        )
        val status = TextView(activity).apply {
            text = "Loading drive history…"
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textSecondary)
        }
        body.addView(status)
        val analysisLine = TextView(activity).apply {
            textSize = 13f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.accentAmber)
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        body.addView(analysisLine)
        val coverageLine = TextView(activity).apply {
            textSize = 13f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textSecondary)
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        body.addView(coverageLine)
        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listBox)

        fun sectionHeader(text: String): TextView = TextView(activity).apply {
            this.text = text
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(pal.textSecondary)
            setPadding(0, dp(14), 0, dp(2))
        }

        fun bodyLine(text: String, sizeSp: Float = 14f, primary: Boolean = false): TextView =
            TextView(activity).apply {
                this.text = text
                textSize = sizeSp
                typeface = Typeface.create(
                    if (primary) "sans-serif-medium" else "sans-serif",
                    Typeface.NORMAL
                )
                setTextColor(if (primary) pal.textPrimary else pal.textSecondary)
                setPadding(0, dp(2), 0, dp(2))
            }

        fun divider(): View = View(activity).apply {
            setBackgroundColor(pal.border)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (1 * den).roundToInt()
            ).apply { setMargins(0, dp(8), 0, dp(8)) }
        }

        fun render(stats: DriveHistory.DriveStats) {
            val isMetric = stats.isMetric
            listBox.removeAllViews()
            status.text = stats.totals.headerLine(isMetric)
            val analysisText = stats.analysis.summaryLine()
            analysisLine.visibility = if (analysisText != null) View.VISIBLE else View.GONE
            analysisLine.text = analysisText ?: ""
            val coverage = stats.coverage
            coverageLine.visibility = if (coverage != null) View.VISIBLE else View.GONE
            coverageLine.text = coverage?.summaryLine() ?: ""
            stats.totals.aolLine()?.let { listBox.addView(bodyLine(it, 13f)) }

            listBox.addView(sectionHeader("THIS WEEK"))
            listBox.addView(bodyLine(stats.week.headerLine(isMetric), 14f, primary = true))
            for (day in stats.week.days) {
                listBox.addView(bodyLine(day.rowLabel(isMetric), 13f))
            }

            stats.lastDrive?.let { last ->
                listBox.addView(sectionHeader("LAST DRIVE"))
                listBox.addView(bodyLine(last.rowLabel(isMetric), 14f, primary = true))
                listBox.addView(bodyLine(last.detailLine(), 13f))
            }

            if (stats.recentDrives.isNotEmpty()) {
                listBox.addView(sectionHeader("RECENT DRIVES"))
                for (drive in stats.recentDrives) {
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, dp(8), 0, dp(8))
                    }
                    val headerRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    val label = TextView(activity).apply {
                        text = drive.rowLabel(isMetric)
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
                            confirmIgnore(activity, sg, drive, isMetric) {
                                load(activity, sg, dialog, status, analysisLine, coverageLine, listBox, ::render)
                            }
                        }
                    }
                    headerRow.addView(toggleBtn)
                    card.addView(headerRow)
                    card.addView(bodyLine(drive.detailLine(), 13f))
                    val routeView = TextView(activity).apply {
                        text = "Route: ${drive.routeId}"
                        textSize = 12f
                        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                        setTextColor(pal.textSecondary)
                        setPadding(0, dp(2), 0, 0)
                    }
                    card.addView(routeView)
                    listBox.addView(card)
                }
            }

            if (stats.records.isNotEmpty()) {
                listBox.addView(sectionHeader("PERSONAL RECORDS"))
                for (record in stats.records) {
                    listBox.addView(bodyLine(record.rowLabel(isMetric), 14f, primary = true))
                }
            }

            if (stats.models.isNotEmpty()) {
                listBox.addView(sectionHeader("BY DRIVING MODEL"))
                for (model in stats.models) {
                    listBox.addView(bodyLine(model.rowLabel(isMetric), 14f, primary = true))
                }
            }

            if (stats.analysis.failures.isNotEmpty()) {
                listBox.addView(sectionHeader("ANALYSIS FAILURES"))
                for (failure in stats.analysis.failures) {
                    val tail = if (failure.retryStopped) " — no more retries" else ""
                    listBox.addView(
                        bodyLine(
                            "${failure.routeId}: ${failure.reason} (${failure.attempts} attempts)$tail",
                            13f
                        )
                    )
                }
            }
            listBox.addView(divider())
        }

        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Refresh") {
                    load(activity, sg, dialog, status, analysisLine, coverageLine, listBox, ::render)
                },
                M3Sheet.primaryButton(activity, pal, "Done") { dialog.dismiss() }
            )
        )
        dialog.show()

        load(activity, sg, dialog, status, analysisLine, coverageLine, listBox, ::render)
    }

    private fun load(
        activity: Activity,
        sg: SgGalaxyClient,
        dialog: android.app.Dialog,
        status: TextView,
        analysisLine: TextView,
        coverageLine: TextView,
        listBox: LinearLayout,
        render: (DriveHistory.DriveStats) -> Unit
    ) {
        Thread {
            val (code, json) = sg.fetchDriveStats()
            val snapshot = DriveHistory.parse(json)
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                when {
                    code !in 200..299 || json == null -> {
                        listBox.removeAllViews()
                        analysisLine.visibility = View.GONE
                        coverageLine.visibility = View.GONE
                        status.text = "Couldn't load drive history — " +
                            describeError(code, json?.optString("error", ""))
                    }
                    snapshot == null -> {
                        listBox.removeAllViews()
                        analysisLine.visibility = View.GONE
                        coverageLine.visibility = View.GONE
                        status.text = "Driving history is unavailable"
                    }
                    else -> render(snapshot)
                }
            }
        }.start()
    }

    private fun describeError(
        code: Int,
        serverError: String?,
        unavailableText: String = "Driving history is unavailable"
    ): String = when {
        !serverError.isNullOrBlank() -> serverError
        code == 401 -> "Sign in to Galaxy first"
        code == 503 -> unavailableText
        code == SgGalaxyClient.CODE_AMBIGUOUS -> "Outcome unknown"
        code == -1 -> "Couldn't reach the comma"
        else -> "HTTP $code"
    }

    private fun confirmIgnore(
        activity: Activity,
        sg: SgGalaxyClient,
        drive: DriveHistory.DriveRecord,
        isMetric: Boolean,
        onChanged: () -> Unit
    ) {
        val ignoring = !drive.ignored
        val (dialog, body, pal) = M3Sheet.create(
            activity,
            if (ignoring) "Ignore this drive?" else "Include this drive?"
        )
        val msg = TextView(activity).apply {
            text = drive.rowLabel(isMetric) + "\n\n" + if (ignoring) {
                "This drive will be excluded from the totals, the " +
                    "week and the personal records. It stays stored " +
                    "on the comma — you can include it again later."
            } else {
                "This drive will count towards the totals, the week " +
                    "and the personal records again."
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
                M3Sheet.primaryButton(activity, pal, if (ignoring) "Ignore" else "Include") {
                    dialog.dismiss()
                    ignore(activity, sg, drive, ignoring, onChanged)
                }
            )
        )
        dialog.show()
    }

    private fun ignore(
        activity: Activity,
        sg: SgGalaxyClient,
        drive: DriveHistory.DriveRecord,
        ignored: Boolean,
        onChanged: () -> Unit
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
                    onChanged()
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
                        "Couldn't change the drive — $msg",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }
}
