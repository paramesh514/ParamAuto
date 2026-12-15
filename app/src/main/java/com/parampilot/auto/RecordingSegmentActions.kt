package com.parampilot.auto

import android.app.Activity
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Per-segment actions for [RecordingSegmentsDialog]: log-file
 * picker, closed-rlog summary sheet, and the confirm-gated
 * delete-videos flow. Split out to keep both files under the
 * 200-300 line rule; all contract logic stays in
 * [RecordingSegments], transport in [SgGalaxyClient].
 */
object RecordingSegmentActions {

    /** Segments with a delete-videos POST in flight (double-tap guard). */
    private val deletesInFlight =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun pickLogFile(
        activity: Activity,
        segment: RecordingSegments.Segment,
        onPick: (String) -> Unit
    ) {
        val files = segment.logFiles()
        if (files.size == 1) {
            onPick(files[0])
            return
        }
        val (dialog, body, pal) =
            M3Sheet.create(activity, "Segment ${segment.number} — pick a log")
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()
        for (filename in files) {
            val size = segment.logBytes[filename]
            body.addView(TextView(activity).apply {
                text = if (size != null) {
                    "$filename · ${RecordingEntry.formatBytes(size)}"
                } else {
                    filename
                }
                textSize = 15f
                setTextColor(pal.textPrimary)
                setPadding(dp(4), dp(13), dp(4), dp(13))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    onPick(filename)
                }
            })
        }
        DialogRegistry.show(dialog)
    }

    fun showSummary(
        activity: Activity,
        sg: SgGalaxyClient,
        segment: RecordingSegments.Segment
    ) {
        val (dialog, body, pal) = M3Sheet.create(
            activity, "Segment ${segment.number} summary"
        )
        val status = TextView(activity).apply {
            text = "Reading the segment log on the comma…"
            textSize = 14f
            setTextColor(pal.textSecondary)
        }
        body.addView(status)
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.primaryButton(activity, pal, "Done") {
                    dialog.dismiss()
                }
            )
        )
        DialogRegistry.show(dialog)
        Thread {
            val (code, json) = sg.fetchSegmentSummary(segment.segmentName)
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                val summary = if (code in 200..299) {
                    RecordingSegmentSummary.parse(json, segment.segmentName)
                } else {
                    null
                }
                status.text = when {
                    summary != null -> summary.lines().joinToString("\n")
                    code in 200..299 ->
                        "The comma's summary didn't match the expected " +
                            "shape — not showing numbers from it"
                    else -> "Summary unavailable — " +
                        RecordingSegments.errorText(json, code)
                }
            }
        }.start()
    }

    fun confirmDeleteVideos(
        activity: Activity,
        sg: SgGalaxyClient,
        segment: RecordingSegments.Segment,
        onDeleted: () -> Unit
    ) {
        val (dialog, body, pal) =
            M3Sheet.create(activity, "Delete segment videos?")
        body.addView(TextView(activity).apply {
            text = "Delete the videos for segment ${segment.number}? " +
                "Its logs stay on the device. This cannot be undone."
            textSize = 14f
            setTextColor(pal.textPrimary)
        })
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Cancel") {
                    dialog.dismiss()
                },
                M3Sheet.dangerButton(activity, pal, "Delete videos") {
                    dialog.dismiss()
                    if (!deletesInFlight.add(segment.segmentName)) {
                        Toast.makeText(
                            activity,
                            "Segment ${segment.number} delete already " +
                                "in progress",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@dangerButton
                    }
                    Thread {
                        val (code, resp) = try {
                            sg.postDeleteSegmentVideos(
                                RecordingSegments.deleteVideosPayload(
                                    segment.segmentName
                                )
                            )
                        } finally {
                            deletesInFlight.remove(segment.segmentName)
                        }
                        activity.runOnUiThread {
                            if (activity.isFinishing ||
                                activity.isDestroyed
                            ) {
                                return@runOnUiThread
                            }
                            if (code in 200..299 && resp != null &&
                                resp.opt("segmentName") as? String ==
                                segment.segmentName
                            ) {
                                val freed = (resp.opt("freedBytes")
                                    as? Number)?.toLong()
                                Toast.makeText(
                                    activity,
                                    "Segment ${segment.number} videos " +
                                        "deleted" + (freed?.let {
                                            " — freed " +
                                                RecordingEntry
                                                    .formatBytes(it)
                                        } ?: ""),
                                    Toast.LENGTH_SHORT
                                ).show()
                                onDeleted()
                            } else if (code ==
                                SgGalaxyClient.CODE_AMBIGUOUS
                            ) {
                                // No answer, but the comma may have
                                // executed it: say so and reload
                                // from the comma instead of claiming
                                // failure over stale rows.
                                Toast.makeText(
                                    activity,
                                    "Delete outcome unknown — " +
                                        RecordingSegments.errorText(
                                            resp, code
                                        ),
                                    Toast.LENGTH_LONG
                                ).show()
                                onDeleted()
                            } else {
                                Toast.makeText(
                                    activity,
                                    "Delete failed — " +
                                        RecordingSegments.errorText(
                                            resp, code
                                        ),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }.start()
                }
            )
        )
        DialogRegistry.show(dialog)
    }
}
