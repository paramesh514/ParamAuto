package com.parampilot.auto

import android.app.Activity
import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/**
 * Polling feeds for [LiveChartsDialog] (Galaxy-parity gap #17).
 *
 * Portal cadences (plots.js POLL_MS 750, monitor-feed.js 2 s), each
 * single-flight: the next poll is scheduled only after the previous
 * answer lands on the UI thread, so a slow transport throttles
 * itself instead of stacking requests. Pause/stop bump a generation
 * counter so an answer already in flight can never render or
 * reschedule after the sheet paused or closed.
 */
class LiveChartsFeeds(
    private val activity: Activity,
    private val sg: SgGalaxyClient,
    private val isShowing: () -> Boolean,
    private val onPlots: (Int, JSONObject?) -> Unit,
    private val onMonitor: (Int, JSONObject?) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var generation = 0
    private var paused = false
    private var stopped = false
    private var plotsInFlight = false
    private var monitorInFlight = false

    private val pollPlots = Runnable {
        if (isShowing() && !paused && !stopped) fetchPlots(generation)
    }
    private val pollMonitor = Runnable {
        if (isShowing() && !paused && !stopped) fetchMonitor(generation)
    }

    /** Single-use: after [stop] the feeds never restart. */
    fun start() {
        if (stopped) return
        fetchPlots(generation)
        fetchMonitor(generation)
    }

    fun setPaused(value: Boolean) {
        if (stopped) return
        paused = value
        generation++
        handler.removeCallbacks(pollPlots)
        handler.removeCallbacks(pollMonitor)
        if (!value) start()
    }

    fun stop() {
        stopped = true
        generation++
        handler.removeCallbacks(pollPlots)
        handler.removeCallbacks(pollMonitor)
    }

    private fun fetchPlots(gen: Int) {
        if (plotsInFlight) return
        plotsInFlight = true
        Thread {
            // An unchecked escape from the client must not strand
            // the in-flight guard (and with it the whole feed).
            val (code, json) = try {
                sg.fetchPlotsWithCode()
            } catch (_: Exception) {
                -1 to null
            }
            activity.runOnUiThread {
                plotsInFlight = false
                if (!isShowing() || gen != generation) {
                    // Paused/resumed while in flight: keep the feed
                    // alive instead of stranding it on the guard.
                    if (!paused && !stopped && isShowing()) {
                        handler.postDelayed(pollPlots, PLOTS_POLL_MS)
                    }
                    return@runOnUiThread
                }
                onPlots(code, json)
                if (!paused && !stopped && isShowing() && gen == generation) {
                    handler.postDelayed(pollPlots, PLOTS_POLL_MS)
                }
            }
        }.start()
    }

    private fun fetchMonitor(gen: Int) {
        if (monitorInFlight) return
        monitorInFlight = true
        Thread {
            val (code, json) = try {
                sg.fetchSystemMonitorWithCode()
            } catch (_: Exception) {
                -1 to null
            }
            activity.runOnUiThread {
                monitorInFlight = false
                if (!isShowing() || gen != generation) {
                    if (!paused && !stopped && isShowing()) {
                        handler.postDelayed(pollMonitor, MONITOR_POLL_MS)
                    }
                    return@runOnUiThread
                }
                onMonitor(code, json)
                if (!paused && !stopped && isShowing() && gen == generation) {
                    handler.postDelayed(pollMonitor, MONITOR_POLL_MS)
                }
            }
        }.start()
    }

    companion object {
        const val PLOTS_POLL_MS = 750L
        const val MONITOR_POLL_MS = 2000L

        fun describeError(
            code: Int,
            serverError: String?,
            fallback: String
        ): String = when {
            !serverError.isNullOrBlank() -> serverError
            code == 401 -> "Sign in to Galaxy first"
            code == 503 -> fallback
            code == -1 -> "Couldn't reach the comma"
            else -> "HTTP $code"
        }
    }
}
