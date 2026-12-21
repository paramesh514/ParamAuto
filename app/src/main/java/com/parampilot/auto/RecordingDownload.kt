package com.parampilot.auto

import android.app.Activity
import android.app.AlertDialog
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Streams one comma file (a segment log or the route log archive)
 * into a [DownloadTarget] — no storage permission needed — with a
 * cancellable progress dialog. A failed or cancelled download
 * removes its partial file, and the server's error text is shown
 * verbatim instead of a bare HTTP code.
 *
 * The byte stream itself is [SgGalaxyClient.downloadMedia] (plain
 * HTTP with the Galaxy session cookie, never the BLE bridge);
 * recordings are local-only on the comma, so callers check the
 * transport before offering the download.
 */
object RecordingDownload {

    /** One log/archive download at a time — no stacked duplicates. */
    private val inFlight =
        java.util.concurrent.atomic.AtomicBoolean(false)

    fun download(
        activity: Activity,
        sg: SgGalaxyClient,
        path: String,
        fileName: String,
        mimeType: String
    ) {
        if (!inFlight.compareAndSet(false, true)) {
            Toast.makeText(
                activity, "A download is already in progress",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        var shownDialog: AlertDialog? = null
        try {
            val den = activity.resources.displayMetrics.density
            fun dp(v: Int) = (v * den).roundToInt()
            val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), 0)
            }
            val bar = ProgressBar(
                activity, null, android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 100
                isIndeterminate = true
            }
            box.addView(bar)
            val progressText = TextView(activity).apply {
                text = "Starting…"
                textSize = 13f
                setTextColor(HudOverlay.COLOR_TEXT_MUTED)
                setPadding(0, dp(8), 0, 0)
            }
            box.addView(progressText)
            val progressDialog = AlertDialog.Builder(activity)
                .setTitle("Downloading $fileName")
                .setView(box)
                .setNegativeButton("Cancel") { _, _ -> cancelled.set(true) }
                .create()
            progressDialog.setOnCancelListener { cancelled.set(true) }
            shownDialog = progressDialog
            DialogRegistry.show(progressDialog)
            val appContext = activity.applicationContext
            Thread {
                var savedTarget: DownloadTarget? = null
                var result: Pair<Int, String?> = -2 to "Cancelled"
                var publishError: String? = null
                var createFailed = false
                try {
                    if (!cancelled.get()) {
                        val target = DownloadTarget.create(appContext, fileName, mimeType)
                        if (target == null) {
                            createFailed = true
                        } else {
                            savedTarget = target
                            result = try {
                                if (cancelled.get()) {
                                    -2 to "Cancelled"
                                } else {
                                    val stream = target.openOutputStream()
                                    if (stream == null) {
                                        -1 to "Couldn't open the file"
                                    } else {
                                        stream.use { out ->
                                            sg.downloadMedia(
                                                path, out, { cancelled.get() },
                                                accept = "$mimeType, application/json"
                                            ) { downloaded, total ->
                                                activity.runOnUiThread {
                                                    if (!progressDialog.isShowing) {
                                                        return@runOnUiThread
                                                    }
                                                    if (total > 0) {
                                                        bar.isIndeterminate = false
                                                        bar.progress =
                                                            (downloaded * 100 / total).toInt()
                                                        progressText.text =
                                                            "${RecordingEntry.formatBytes(downloaded)} of " +
                                                                RecordingEntry.formatBytes(total)
                                                    } else {
                                                        progressText.text =
                                                            "${RecordingEntry.formatBytes(downloaded)} downloaded"
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                if (cancelled.get()) -2 to "Cancelled"
                                else -1 to (e.message ?: "Download failed")
                            }
                            // Finalize the download target HERE, on the background thread:
                            // publish on success, discard the partial on failure —
                            // regardless of whether the Activity is still alive.
                            // A publish failure is a failure, never a silent
                            // "Saved" over a file stuck IS_PENDING.
                            publishError = if (result.first == 200) {
                                target.publish().also { err ->
                                    if (err != null) target.discard()
                                }
                            } else {
                                target.discard()
                                null
                            }
                        }
                    }
                } finally {
                    inFlight.set(false)
                }
                val finalTarget = savedTarget
                val finalResult = result
                val finalPublishError = publishError
                val didCreateFail = createFailed
                activity.runOnUiThread {
                    if (!activity.isDestroyed && progressDialog.isShowing) {
                        progressDialog.dismiss()
                    }
                    if (activity.isFinishing || activity.isDestroyed) {
                        return@runOnUiThread
                    }
                    when {
                        didCreateFail -> if (!cancelled.get()) {
                            Toast.makeText(
                                activity, "Couldn't open storage for saving",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        finalPublishError != null -> Toast.makeText(
                            activity,
                            "Download failed — $finalPublishError",
                            Toast.LENGTH_LONG
                        ).show()
                        finalResult.first == 200 && finalTarget != null -> Toast.makeText(
                            activity, finalTarget.savedMessage(),
                            Toast.LENGTH_LONG
                        ).show()
                        finalResult.first != -2 -> Toast.makeText(
                            activity,
                            "Download failed — " +
                                (finalResult.second ?: "HTTP ${finalResult.first}"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.start()
        } catch (t: Throwable) {
            inFlight.set(false)
            try {
                val dialog = shownDialog
                if (dialog != null && !activity.isDestroyed && dialog.isShowing) {
                    dialog.dismiss()
                }
            } catch (_: Throwable) {
            }
            throw t
        }
    }
}
