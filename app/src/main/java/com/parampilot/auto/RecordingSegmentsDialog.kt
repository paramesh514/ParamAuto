package com.parampilot.auto

import android.app.Activity
import android.graphics.Typeface
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Segments sheet for one recording route (Galaxy-parity gap #13):
 * the per-segment surfaces the Galaxy portal's route workspace
 * offers — segment inventory (which files each segment has, log
 * sizes), the closed-rlog segment summary, individual segment log
 * downloads, the route log archive download, and deleting one
 * segment's videos while its logs stay.
 *
 * Everything here is local-only on the comma (403 local_only
 * through the Galaxy tunnel); failures surface the server's own
 * error text. Deleting videos is confirm-gated here and parked-
 * gated on the comma (409 unless the vehicle is off) — the sheet
 * reloads from the comma after a delete instead of trusting its
 * own edit, and [onChanged] lets the route list do the same.
 */
object RecordingSegmentsDialog {

    fun show(
        activity: Activity,
        sg: SgGalaxyClient,
        entry: RecordingEntry,
        onChanged: () -> Unit
    ) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()
        val (dialog, body, pal) =
            M3Sheet.create(activity, "${entry.displayName} — segments")
        val status = TextView(activity).apply {
            text = "Loading segments…"
            textSize = 14f
            setTextColor(pal.textSecondary)
        }
        body.addView(status)
        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listBox)
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.primaryButton(activity, pal, "Done") {
                    dialog.dismiss()
                }
            )
        )
        DialogRegistry.show(dialog)

        fun actionButton(
            label: String,
            color: Int,
            onClick: () -> Unit
        ): TextView = TextView(activity).apply {
            text = label
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(color)
            setPadding(dp(10), dp(6), dp(2), dp(6))
            setOnClickListener { onClick() }
        }

        // Invalidates a superseded load (overlapping reloads
        // after deletes) so a stale response can never render.
        var generation = 0

        fun load() {
            if (!dialog.isShowing || activity.isFinishing ||
                activity.isDestroyed
            ) return
            val gen = ++generation
            status.text = "Loading segments…"
            Thread {
                val (code, json) = sg.fetchRecordingDetailWithCode(entry.routeId)
                activity.runOnUiThread {
                    if (!dialog.isShowing || gen != generation) {
                        return@runOnUiThread
                    }
                    listBox.removeAllViews()
                    if (json?.opt("code") as? String == "local_only") {
                        status.text =
                            "Segments are only visible on the local connection"
                        return@runOnUiThread
                    }
                    val route = RecordingDetail.routeOf(json)
                    if (code !in 200..299 || route == null) {
                        status.text = "Couldn't load segments — " +
                            RecordingSegments.errorText(json, code)
                        return@runOnUiThread
                    }
                    val segments = RecordingSegments.parseSegments(route)
                    status.text = when (segments.size) {
                        0 -> "No segments reported for this route"
                        1 -> "1 segment on the comma"
                        else -> "${segments.size} segments on the comma"
                    }
                    // Route log archive: offered only when the comma
                    // explicitly reports it available.
                    when (RecordingSegments.logArchiveAvailable(route)) {
                        true -> listBox.addView(
                            actionButton(
                                "Download route logs (.tar)",
                                pal.accentBlue
                            ) {
                                if (checkLocal(activity)) {
                                    RecordingDownload.download(
                                        activity, sg,
                                        RecordingSegments.logArchivePath(
                                            entry.routeId
                                        ),
                                        RecordingSegments.logArchiveFileName(
                                            entry.displayName
                                        ),
                                        "application/x-tar"
                                    )
                                }
                            }
                        )
                        false -> listBox.addView(TextView(activity).apply {
                            text = "Route log archive unavailable — " +
                                "download individual segment logs"
                            textSize = 13f
                            setTextColor(pal.textSecondary)
                            setPadding(0, dp(6), 0, dp(6))
                        })
                        null -> Unit // older comma: not reported, not offered
                    }
                    for (segment in segments) {
                        val label = TextView(activity).apply {
                            text = segment.rowLabel() +
                                (segment.logSizesLabel()
                                    ?.let { "\n$it" } ?: "")
                            textSize = 13.5f
                            setTextColor(pal.textPrimary)
                            setPadding(0, dp(8), 0, 0)
                        }
                        listBox.addView(label)
                        val actions = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            )
                        }
                        actions.addView(
                            actionButton("Summary", pal.accentBlue) {
                                if (checkLocal(activity)) {
                                    RecordingSegmentActions.showSummary(
                                        activity, sg, segment
                                    )
                                }
                            }
                        )
                        if (segment.logFiles().isNotEmpty()) {
                            actions.addView(
                                actionButton("Log", pal.textSecondary) {
                                    if (checkLocal(activity)) {
                                        RecordingSegmentActions.pickLogFile(
                                            activity, segment
                                        ) {
                                                filename ->
                                            val path =
                                                RecordingSegments.logFilePath(
                                                    segment.segmentName,
                                                    filename
                                                )
                                            if (path == null) {
                                                Toast.makeText(
                                                    activity,
                                                    "That log file can't " +
                                                        "be downloaded",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            } else {
                                                RecordingDownload.download(
                                                    activity, sg, path,
                                                    RecordingSegments
                                                        .logDownloadFileName(
                                                            segment.segmentName,
                                                            filename
                                                        ),
                                                    "application/octet-stream"
                                                )
                                            }
                                        }
                                    }
                                }
                            )
                        }
                        if (segment.hasVideo) {
                            actions.addView(
                                actionButton(
                                    "Delete videos",
                                    HudOverlay.COLOR_ACCENT_RED
                                ) {
                                    RecordingSegmentActions.confirmDeleteVideos(
                                        activity, sg, segment
                                    ) {
                                        load()
                                        onChanged()
                                    }
                                }
                            )
                        }
                        listBox.addView(actions)
                    }
                }
            }.start()
        }
        load()
    }

    /** Recordings are local-only; say so before the comma refuses. */
    private fun checkLocal(activity: Activity): Boolean {
        if (NavStateManager.activeTransport ==
            NavStateManager.TransportType.CLOUD
        ) {
            Toast.makeText(
                activity,
                "Recordings need a local connection to the comma — " +
                    "Cloud can't carry them",
                Toast.LENGTH_LONG
            ).show()
            return false
        }
        return true
    }
}
