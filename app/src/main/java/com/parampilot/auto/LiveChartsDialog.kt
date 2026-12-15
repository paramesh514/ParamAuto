package com.parampilot.auto

import android.app.Activity
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Live plots & monitor charts (Galaxy-parity gap #17) — the native
 * version of the Galaxy portal's Plots & Analysis and System
 * Monitor pages. While the sheet is open it polls
 * GET /api/plots/live (portal cadence 750 ms) and
 * GET /api/system/monitor (portal cadence 2 s), each single-flight:
 * the next poll is scheduled only after the previous answer lands,
 * so a slow transport (Bluetooth/Cloud) throttles itself instead
 * of stacking requests. Pause stops both feeds; dismissing the
 * sheet stops everything.
 *
 * Honesty rules mirror the portal: stale/unavailable plot states
 * and server errors are shown in words, the last received sample
 * is labelled stale after a failure, and missing signals break
 * the chart line instead of plotting as zero.
 */
object LiveChartsDialog {

    fun show(activity: Activity, client: CommaClient?) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()
        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        val sg = SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1"))

        val (dialog, body, pal) = M3Sheet.create(
            activity, "Live plots & monitor",
            "Live control plots and system activity from the comma"
        )
        fun label(text: String, size: Float, color: Int, bold: Boolean = false) =
            TextView(activity).apply {
                this.text = text
                textSize = size
                typeface = Typeface.create(
                    if (bold) "sans-serif-medium" else "sans-serif",
                    Typeface.NORMAL
                )
                setTextColor(color)
            }
        fun chart(): ChartView = ChartView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(110)
            )
        }

        val status = label("Connecting…", 13f, pal.textSecondary)
        body.addView(status)
        var paused = false
        var showTerms = false
        lateinit var pauseBtn: TextView
        lateinit var termsBtn: TextView
        val toolbar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(2))
        }
        pauseBtn = label("Pause", 13f, pal.accentBlue, bold = true).apply {
            setPadding(0, dp(4), dp(20), dp(4))
        }
        termsBtn = label("Show controller terms", 13f, pal.accentBlue, bold = true)
            .apply { setPadding(0, dp(4), 0, dp(4)) }
        toolbar.addView(pauseBtn)
        toolbar.addView(termsBtn)
        body.addView(toolbar)

        fun section(title: String): Triple<TextView, ChartView, TextView> {
            val head = label(title, 15f, pal.textPrimary, bold = true)
                .apply { setPadding(0, dp(14), 0, dp(2)) }
            body.addView(head)
            val source = label("", 12f, pal.textSecondary)
            body.addView(source)
            val view = chart()
            body.addView(view)
            val readout = label("", 13f, pal.textPrimary)
            body.addView(readout)
            return Triple(source, view, readout)
        }

        val (latSource, latChart, latReadout) = section("Lateral acceleration")
        val latMatch = label("", 12f, pal.textSecondary)
        body.addView(latMatch)
        val (lonSource, lonChart, lonReadout) = section("Longitudinal acceleration")
        val lonMatch = label("", 12f, pal.textSecondary)
        body.addView(lonMatch)

        val termsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        body.addView(termsBox)
        fun termSection(title: String): Pair<TextView, ChartView> {
            val head = label(title, 15f, pal.textPrimary, bold = true)
                .apply { setPadding(0, dp(14), 0, dp(2)) }
            termsBox.addView(head)
            val source = label("", 12f, pal.textSecondary)
            termsBox.addView(source)
            val view = chart()
            termsBox.addView(view)
            return source to view
        }
        val (latTermsSource, latTermsChart) =
            termSection("Lateral controller terms (P / I / D / F)")
        val (lonTermsSource, lonTermsChart) =
            termSection("Longitudinal controller terms (P / I / F)")

        val (monSource, monChart, monReadout) = section("System monitor")
        val monProcesses = label("", 12f, pal.textSecondary)
        body.addView(monProcesses)
        val note = label(
            "Blue is target / CPU, orange is observed, green is memory. " +
                "Missing or stale sources are never plotted as zero.",
            12f, pal.textSecondary
        ).apply { setPadding(0, dp(10), 0, 0) }
        body.addView(note)
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.primaryButton(activity, pal, "Done") { dialog.dismiss() }
            )
        )

        val views = LiveChartsRender.Views(
            status, latSource, latChart, latReadout, latMatch,
            lonSource, lonChart, lonReadout, lonMatch,
            latTermsSource, latTermsChart, lonTermsSource, lonTermsChart,
            monSource, monChart, monReadout, monProcesses
        )
        var plotHistory: List<LivePlots.Sample> = emptyList()
        var lastPlot: LivePlots.Sample? = null
        var monitorHistory: List<SystemMonitor.Snapshot> = emptyList()
        var lastMonitor: SystemMonitor.Snapshot? = null
        fun staleSuffix(hasLast: Boolean) =
            if (hasLast) " · showing last received values" else ""

        val feeds = LiveChartsFeeds(
            activity, sg, { dialog.isShowing },
            onPlots = { code, json ->
                val sample = LivePlots.parse(json)
                when {
                    code in 200..299 && sample != null && sample.isCurrent -> {
                        plotHistory = LivePlots.append(
                            plotHistory, sample, System.currentTimeMillis()
                        )
                        lastPlot = sample
                        LiveChartsRender.plots(
                            views, pal, plotHistory, lastPlot,
                            if (sample.bootStabilizing) {
                                "Starting vehicle systems"
                            } else {
                                "Live"
                            }
                        )
                    }
                    code in 200..299 && sample != null -> {
                        // stale / unavailable: keep last values, say so.
                        LiveChartsRender.plots(
                            views, pal, plotHistory, lastPlot,
                            sample.error.ifBlank {
                                "Waiting for fresh control data"
                            } + staleSuffix(lastPlot != null)
                        )
                    }
                    code in 200..299 -> LiveChartsRender.plots(
                        views, pal, plotHistory, lastPlot,
                        "Invalid plot sample from the comma" +
                            staleSuffix(lastPlot != null)
                    )
                    else -> LiveChartsRender.plots(
                        views, pal, plotHistory, lastPlot,
                        LiveChartsFeeds.describeError(
                            code, json?.opt("error") as? String,
                            "Live plots are unavailable"
                        ) + staleSuffix(lastPlot != null)
                    )
                }
            },
            onMonitor = { code, json ->
                val snapshot = SystemMonitor.parse(json)
                when {
                    code in 200..299 && snapshot != null -> {
                        monitorHistory = SystemMonitor.append(
                            monitorHistory, snapshot,
                            System.currentTimeMillis()
                        )
                        lastMonitor = snapshot
                        // The heartbeat's health screen reads the same
                        // payload; keep it fresh too.
                        if (json != null) {
                            NavStateManager.lastSystemMonitor = json
                        }
                        LiveChartsRender.monitor(
                            views, pal, monitorHistory, lastMonitor,
                            "CPU / memory % · live"
                        )
                    }
                    code in 200..299 -> LiveChartsRender.monitor(
                        views, pal, monitorHistory, lastMonitor,
                        "Invalid system monitor sample from the comma" +
                            staleSuffix(lastMonitor != null)
                    )
                    else -> LiveChartsRender.monitor(
                        views, pal, monitorHistory, lastMonitor,
                        LiveChartsFeeds.describeError(
                            code, json?.opt("error") as? String,
                            "System telemetry is unavailable"
                        ) + staleSuffix(lastMonitor != null)
                    )
                }
            }
        )
        pauseBtn.setOnClickListener {
            paused = !paused
            pauseBtn.text = if (paused) "Resume" else "Pause"
            feeds.setPaused(paused)
            if (paused) {
                status.text = "Paused"
                monSource.text = "Paused"
            } else {
                status.text = "Reconnecting…"
                monSource.text = "Reconnecting…"
            }
        }
        termsBtn.setOnClickListener {
            showTerms = !showTerms
            termsBox.visibility = if (showTerms) View.VISIBLE else View.GONE
            termsBtn.text =
                if (showTerms) "Hide controller terms"
                else "Show controller terms"
        }
        dialog.setOnDismissListener { feeds.stop() }
        DialogRegistry.show(dialog)
        LiveChartsRender.plots(views, pal, plotHistory, lastPlot, "Connecting…")
        LiveChartsRender.monitor(
            views, pal, monitorHistory, lastMonitor,
            "Loading system activity…"
        )
        feeds.start()
    }
}
