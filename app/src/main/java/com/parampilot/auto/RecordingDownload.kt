package com.parampilot.auto

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Streams one comma file (a segment log or the route log archive)
 * into the phone's Downloads folder via MediaStore — no storage
 * permission needed — with a cancellable progress dialog. A failed
 * or cancelled download removes its partial file, and the server's
 * error text is shown verbatim instead of a bare HTTP code.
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
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()
        val resolver = activity.contentResolver
        val useMediaStore = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        var mediaUri: Uri? = null
        var legacyFile: File? = null
        if (useMediaStore) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            mediaUri = try {
                resolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                )
            } catch (_: Exception) {
                null
            }
        } else {
            val dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            if (dir != null && (dir.exists() || dir.mkdirs())) {
                legacyFile = File(dir, fileName)
            }
        }
        if (mediaUri == null && legacyFile == null) {
            inFlight.set(false)
            Toast.makeText(
                activity, "Couldn't open Downloads for saving",
                Toast.LENGTH_LONG
            ).show()
            return
        }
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
        DialogRegistry.show(progressDialog)
        Thread {
            val result = try {
                val stream = if (mediaUri != null) {
                    resolver.openOutputStream(mediaUri)
                } else {
                    FileOutputStream(legacyFile!!)
                }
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
            } catch (e: Exception) {
                if (cancelled.get()) -2 to "Cancelled"
                else -1 to (e.message ?: "Download failed")
            }
            // Finalize MediaStore HERE, on the background thread:
            // publish on success, delete the partial on failure —
            // regardless of whether the Activity is still alive.
            // A publish failure is a failure, never a silent
            // "Saved" over a file stuck IS_PENDING.
            var publishError: String? = null
            if (result.first == 200) {
                if (mediaUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        val updated = resolver.update(
                            mediaUri,
                            ContentValues().apply {
                                put(MediaStore.Downloads.IS_PENDING, 0)
                            },
                            null, null
                        )
                        if (updated <= 0) {
                            publishError = "couldn't publish the file " +
                                "in Downloads"
                        }
                    } catch (e: Exception) {
                        publishError = e.message
                            ?: "couldn't publish the file in Downloads"
                    }
                    if (publishError != null) {
                        try {
                            resolver.delete(mediaUri, null, null)
                        } catch (_: Exception) {
                        }
                    }
                }
            } else {
                if (mediaUri != null) {
                    try {
                        resolver.delete(mediaUri, null, null)
                    } catch (_: Exception) {
                    }
                } else {
                    try {
                        legacyFile?.delete()
                    } catch (_: Exception) {
                    }
                }
            }
            inFlight.set(false)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) {
                    return@runOnUiThread
                }
                if (progressDialog.isShowing) progressDialog.dismiss()
                when {
                    publishError != null -> Toast.makeText(
                        activity,
                        "Download failed — $publishError",
                        Toast.LENGTH_LONG
                    ).show()
                    result.first == 200 -> Toast.makeText(
                        activity, "Saved to Downloads: $fileName",
                        Toast.LENGTH_LONG
                    ).show()
                    result.first != -2 -> Toast.makeText(
                        activity,
                        "Download failed — " +
                            (result.second ?: "HTTP ${result.first}"),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }
}
