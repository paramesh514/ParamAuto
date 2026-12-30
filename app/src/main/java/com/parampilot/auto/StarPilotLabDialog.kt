package com.parampilot.auto

import android.app.Activity
import android.graphics.Typeface
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * StarPilot lab sheet (2026-12-29): read-only view of testing's
 * newest Galaxy endpoints — experimental navigation, home-link
 * status, ZeroG appearance. Sections fetch concurrently on open
 * (plus Refresh); a missing endpoint on an older build says so
 * in its own section and never blanks the others. No writes.
 */
object StarPilotLabDialog {

    fun show(activity: Activity, client: CommaClient?) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()

        fun clientForLoad(): SgGalaxyClient {
            val endpoint = client?.getEffectiveNavigationEndpoint()
                ?.takeIf { it.isNotBlank() }
                ?: NavStateManager.commaIp?.takeIf { it.isNotBlank() }
                ?: GalaxyLinks.HOTSPOT_GATEWAY
            return SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint))
        }
        val mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val normalTypeface = Typeface.create("sans-serif", Typeface.NORMAL)

        val (dialog, body, pal) = M3Sheet.create(
            activity,
            "StarPilot lab",
            "Experimental nav · home link · ZeroG — read-only, from Galaxy"
        )
        val status = TextView(activity).apply {
            text = "Loading from the comma…"
            textSize = 14f
            typeface = normalTypeface
            setTextColor(pal.textSecondary)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        body.addView(status)
        val sectionsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(sectionsBox)

        val generation = AtomicInteger(0)
        var dismissed = false
        val pool = Executors.newFixedThreadPool(3)
        lateinit var refreshBtn: TextView
        dialog.setOnDismissListener {
            dismissed = true
            pool.shutdownNow()
        }

        fun render(sections: List<StarPilotLab.Section>, anyLoaded: Boolean) {
            sectionsBox.removeAllViews()
            status.text = if (anyLoaded) {
                "Read-only · refreshed just now"
            } else {
                "Read-only · nothing loaded — see sections below"
            }
            for (section in sections) {
                sectionsBox.addView(TextView(activity).apply {
                    text = section.title
                    textSize = 15f
                    typeface = mediumTypeface
                    setTextColor(pal.textPrimary)
                    setPadding(0, dp(14), 0, dp(2))
                    isAccessibilityHeading = true
                })
                for (line in section.lines) {
                    sectionsBox.addView(TextView(activity).apply {
                        text = line
                        textSize = 13f
                        typeface = normalTypeface
                        setTextColor(pal.textSecondary)
                        setPadding(0, dp(1), 0, dp(1))
                    })
                }
            }
        }

        fun load() {
            if (pool.isShutdown) return
            val requestGeneration = generation.incrementAndGet()
            status.text = "Loading from the comma…"
            refreshBtn.isEnabled = false
            refreshBtn.alpha = 0.5f
            Thread {
                try {
                    val sg = clientForLoad()
                    val experimental = pool.submit(Callable { sg.fetchExperimentalNav() })
                    val home = pool.submit(Callable { sg.fetchHomeStatus() })
                    val zeroG = pool.submit(Callable { sg.fetchZeroGAppearance() })
                    val (expCode, exp) = experimental.get()
                    val (homeCode, homeStatus) = home.get()
                    val (zeroCode, zero) = zeroG.get()
                    val sections = listOf(
                        StarPilotLab.section(
                            "Experimental navigation", expCode, exp?.lines()
                        ),
                        StarPilotLab.section(
                            "Home link", homeCode, homeStatus?.lines()
                        ),
                        StarPilotLab.section("ZeroG", zeroCode, zero?.lines())
                    )
                    val anyLoaded = exp != null || homeStatus != null || zero != null
                    activity.runOnUiThread {
                        if (dismissed || activity.isFinishing ||
                            activity.isDestroyed || !dialog.isShowing ||
                            generation.get() != requestGeneration
                        ) {
                            return@runOnUiThread
                        }
                        refreshBtn.isEnabled = true
                        refreshBtn.alpha = 1f
                        render(sections, anyLoaded)
                    }
                } catch (e: Exception) {
                    Log.w("StarPilotLabDialog", "load failed", e)
                    activity.runOnUiThread {
                        if (dismissed || activity.isFinishing ||
                            activity.isDestroyed || !dialog.isShowing ||
                            generation.get() != requestGeneration
                        ) {
                            return@runOnUiThread
                        }
                        refreshBtn.isEnabled = true
                        refreshBtn.alpha = 1f
                        sectionsBox.removeAllViews()
                        status.text = "Read-only · load failed — tap Refresh"
                    }
                }
            }.start()
        }

        refreshBtn = M3Sheet.tonalButton(activity, pal, "Refresh") { load() }
        body.addView(
            M3Sheet.buttonRow(
                activity,
                refreshBtn,
                M3Sheet.primaryButton(activity, pal, "Close") { dialog.dismiss() }
            )
        )
        if (!DialogRegistry.show(dialog)) {
            pool.shutdownNow()
            return
        }
        load()
    }
}
