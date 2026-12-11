package com.parampilot.auto

import android.widget.TextView
import java.util.Locale

/**
 * Rendering for [LiveChartsDialog] (Galaxy-parity gap #17): turns
 * layer-2 history/samples into chart geometry and readout text.
 * Kept apart from the dialog's layout/polling so each file stays
 * small; all numbers come from [LivePlots]/[SystemMonitor] parses,
 * with "Unavailable"/"—" wherever the comma reported nothing.
 */
object LiveChartsRender {

    private val TERM_COLORS = listOf(
        0xFF1A73E8.toInt(), 0xFF188038.toInt(),
        0xFFF29900.toInt(), 0xFFD93025.toInt()
    )
    private const val ACTUAL_COLOR = 0xFFF29900.toInt()

    class Views(
        val status: TextView,
        val latSource: TextView,
        val latChart: ChartView,
        val latReadout: TextView,
        val latMatch: TextView,
        val lonSource: TextView,
        val lonChart: ChartView,
        val lonReadout: TextView,
        val lonMatch: TextView,
        val latTermsSource: TextView,
        val latTermsChart: ChartView,
        val lonTermsSource: TextView,
        val lonTermsChart: ChartView,
        val monSource: TextView,
        val monChart: ChartView,
        val monReadout: TextView,
        val monProcesses: TextView
    )

    private fun fmt(v: Double?, unit: String = " m/s²"): String =
        if (v == null) "Unavailable"
        else String.format(Locale.US, "%.2f", v) + unit

    private fun fmt1(v: Double?, unit: String): String =
        if (v == null) "—" else String.format(Locale.US, "%.1f", v) + unit

    fun plots(
        views: Views,
        pal: M3Sheet.Palette,
        history: List<LivePlots.Sample>,
        sample: LivePlots.Sample?,
        noteText: String
    ) {
        views.status.text = noteText
        val times = history.map { it.atMs }
        fun draw(view: ChartView, keys: List<String>, colors: List<Int>) {
            val geo = ChartGeometry.geometry(
                times, keys.map { k -> history.map { it.value(k) } }
            )
            view.setChart(geo, colors, pal.border, pal.textSecondary)
        }
        draw(
            views.latChart,
            listOf("desiredLateralAccel", "actualLateralAccel"),
            listOf(pal.accentBlue, ACTUAL_COLOR)
        )
        draw(
            views.lonChart,
            listOf("desiredLongitudinalAccel", "actualLongitudinalAccel"),
            listOf(pal.accentBlue, ACTUAL_COLOR)
        )
        draw(
            views.latTermsChart,
            listOf("lateralP", "lateralI", "lateralD", "lateralF"),
            TERM_COLORS
        )
        draw(
            views.lonTermsChart,
            listOf("longitudinalP", "longitudinalI", "longitudinalF"),
            TERM_COLORS
        )
        views.latSource.text = "Desired / actual · m/s² · " +
            LivePlots.sourceLabel(sample?.sources?.get("lateralSource"))
        views.lonSource.text = "Target / measured · m/s² · " +
            LivePlots.sourceLabel(sample?.sources?.get("longitudinalSource")) +
            "; measured from " +
            if (sample?.poseFresh == true) "device motion"
            else "unavailable motion source"
        views.latTermsSource.text = "Controller output units · " +
            LivePlots.sourceLabel(sample?.sources?.get("lateralTermsSource"))
        views.lonTermsSource.text = "m/s² · " +
            LivePlots.sourceLabel(sample?.sources?.get("longitudinalTermsSource"))
        views.latReadout.text =
            "Desired ${fmt(sample?.value("desiredLateralAccel"))}" +
                " · Actual ${fmt(sample?.value("actualLateralAccel"))}" +
                " · Speed ${fmt(sample?.value("speedMps"), " m/s")} (" +
                LivePlots.sourceLabel(sample?.sources?.get("speedSource")) + ")"
        views.lonReadout.text =
            "Target ${fmt(sample?.value("desiredLongitudinalAccel"))}" +
                " · Measured ${fmt(sample?.value("actualLongitudinalAccel"))}"
        fun matchText(lateral: Boolean): String {
            if (sample == null || sample.bootStabilizing) {
                return "30 s match: N/A · " +
                    if (sample?.bootStabilizing == true) {
                        "Waiting for startup to settle"
                    } else {
                        "Waiting for data"
                    }
            }
            val m = if (lateral) {
                LivePlots.matchQuality(
                    history, "desiredLateralAccel",
                    "actualLateralAccel", lateral = true
                )
            } else {
                LivePlots.matchQuality(
                    history, "desiredLongitudinalAccel",
                    "actualLongitudinalAccel", lateral = false
                )
            }
            return "30 s match: ${m.label} · ${m.detail}"
        }
        views.latMatch.text = matchText(lateral = true)
        views.lonMatch.text = matchText(lateral = false)
    }

    fun monitor(
        views: Views,
        pal: M3Sheet.Palette,
        history: List<SystemMonitor.Snapshot>,
        snap: SystemMonitor.Snapshot?,
        noteText: String
    ) {
        views.monSource.text = noteText
        val geo = ChartGeometry.geometry(
            history.map { it.atMs },
            listOf(
                history.map { it.cpuPercent },
                history.map { it.memoryPercent }
            ),
            gapMs = SystemMonitor.GAP_MS,
            fixedRange = 0.0 to 100.0
        )
        views.monChart.setChart(
            geo, listOf(pal.accentBlue, pal.accentGreen),
            pal.border, pal.textSecondary
        )
        if (snap == null) {
            views.monReadout.text = ""
            views.monProcesses.text = ""
            return
        }
        val uptime = snap.uptimeSeconds?.let {
            "${(it / 3600).toInt()}h ${((it / 60) % 60).toInt()}m"
        } ?: "—"
        views.monReadout.text =
            "CPU ${fmt1(snap.cpuPercent, "%")} (${snap.coreCount} cores)" +
                " · Memory ${fmt1(snap.memoryPercent, "%")}" +
                " (${fmt1(snap.memoryUsedMiB?.div(1024), "")}" +
                " / ${fmt1(snap.memoryTotalMiB?.div(1024), " GiB")})" +
                "\nStorage ${fmt1(snap.storageUsedGiB, "")}" +
                " / ${fmt1(snap.storageTotalGiB, " GiB")}" +
                " · CPU temp ${fmt1(snap.cpuTempC, " °C")}" +
                " · GPU temp ${fmt1(snap.gpuTempC, " °C")}" +
                "\nBattery ${fmt1(snap.batteryVoltage, " V")}" +
                " · Uptime $uptime" +
                " · Processes ${snap.processCount?.toString() ?: "—"}"
        views.monProcesses.text = snap.topProcesses().joinToString("\n") { p ->
            "${p.name} · CPU ${fmt1(p.cpuPercent, "%")}" +
                " · ${fmt1(p.memoryMiB, " MiB")}" +
                " · ${SystemMonitor.processStateLabel(p.state)}"
        }.ifEmpty { "No processes reported" }
    }
}
