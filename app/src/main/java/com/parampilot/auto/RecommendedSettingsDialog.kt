package com.parampilot.auto

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * "Recommended comma settings" sheet (2026-12-12 batch): Force Stop
 * ON, force stop distance +15 ft, restore the SLC offsets table
 * (0, 3, 4, 6, 7, 9, 9), and model stop time 9.0 s.
 *
 * Each row shows the comma's current value next to the target and
 * an Apply button. Applying needs an explicit confirmation and a
 * parked car ([RecommendedSettings.apply] enforces both the parked
 * gate and a verify-by-reread); opening this sheet writes nothing.
 */
object RecommendedSettingsDialog {

    fun show(activity: Activity, client: CommaClient?) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()

        val endpoint = client?.getEffectiveNavigationEndpoint()
            ?: client?.commaIp ?: NavStateManager.commaIp
        val sg = SgGalaxyClient(
            SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1")
        )

        val (dialog, body, pal) = M3Sheet.create(
            activity,
            "Recommended comma settings",
            "Parked only — each change asks first, then verifies on the comma"
        )
        val status = TextView(activity).apply {
            text = "Reading current values from the comma…"
            textSize = 13.5f
            setTextColor(pal.textSecondary)
            setPadding(0, dp(4), 0, dp(8))
        }
        body.addView(status)
        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listBox)
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.primaryButton(activity, pal, "Done") { dialog.dismiss() }
            )
        )
        DialogRegistry.show(dialog)

        fun render(current: Map<RecommendedSettings.Item, String>) {
            if (!dialog.isShowing) return
            listBox.removeAllViews()
            status.text =
                "Current values from the comma. Apply writes only that one setting."
            for (item in RecommendedSettings.Item.values()) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(10), 0, dp(10))
                }
                val textCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                }
                textCol.addView(TextView(activity).apply {
                    text = item.title
                    textSize = 15f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(pal.textPrimary)
                })
                textCol.addView(TextView(activity).apply {
                    text = "Now: ${current[item] ?: "unknown"} · Target: ${item.targetLabel}"
                    textSize = 13f
                    setTextColor(pal.textSecondary)
                })
                row.addView(textCol)
                row.addView(
                    M3Sheet.tonalButton(activity, pal, "Apply") {
                        confirmApply(activity, sg, item) { message ->
                            status.text = message
                            load(activity, sg, dialog, status, ::render)
                        }
                    }
                )
                listBox.addView(row)
            }
        }

        load(activity, sg, dialog, status, ::render)
    }

    private fun load(
        activity: Activity,
        sg: SgGalaxyClient,
        dialog: android.app.Dialog,
        status: TextView,
        render: (Map<RecommendedSettings.Item, String>) -> Unit
    ) {
        Thread {
            val current = mutableMapOf<RecommendedSettings.Item, String>()
            for (item in RecommendedSettings.Item.values()) {
                current[item] = if (item == RecommendedSettings.Item.SLC_OFFSETS) {
                    sg.fetchSlcOffsets()
                        ?.joinToString(", ") { it.roundToInt().toString() }
                        ?: "unknown"
                } else {
                    RecommendedSettings.locate(sg, item)?.row?.let { row ->
                        GalaxySettings.valueWithUnit(row).ifEmpty { "unknown" }
                    } ?: "not found on comma"
                }
            }
            activity.runOnUiThread {
                if (dialog.isShowing) render(current)
            }
        }.start()
    }

    private fun confirmApply(
        activity: Activity,
        sg: SgGalaxyClient,
        item: RecommendedSettings.Item,
        onDone: (String) -> Unit
    ) {
        AlertDialog.Builder(activity)
            .setTitle("Apply ${item.title}?")
            .setMessage(
                "Set ${item.title} to ${item.targetLabel} on the comma? " +
                    "The car must be parked; the new value is verified " +
                    "by re-reading it from the comma."
            )
            .setPositiveButton("Apply") { _, _ ->
                Thread {
                    val result = RecommendedSettings.apply(sg, item)
                    val message = result.fold(
                        onSuccess = { it },
                        onFailure = { it.message ?: "Couldn't apply ${item.title}" }
                    )
                    activity.runOnUiThread {
                        Toast.makeText(
                            activity, message, Toast.LENGTH_LONG
                        ).show()
                        onDone(message)
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .create().also { DialogRegistry.show(it) }
    }
}
