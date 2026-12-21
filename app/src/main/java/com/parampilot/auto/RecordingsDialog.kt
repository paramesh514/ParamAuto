package com.parampilot.auto

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import kotlin.math.roundToInt

/**
 * Recordings & storage manager (Feature 17).
 *
 * Lists the routes stored on the comma from GET /api/recordings/local,
 * newest first, with the totals line from [RecordingEntry]. The endpoint
 * is LOCAL-ONLY — through the Galaxy tunnel it answers 403
 * {"code": "local_only"}, and the dialog says exactly that instead of
 * showing an empty list that would read as "no recordings".
 *
 * Deleting a route posts the source-pinned body
 * {"action": "delete", "routeId", "confirmed": true} to
 * /api/recordings/action, behind an explicit confirm that names the
 * route. The server itself refuses unless the vehicle is off (409);
 * any failure surfaces the server's error and the list is left as-is.
 *
 * Video sizes (Fix C): the list payload carries only log bytes, so
 * right after the list renders, the dialog background-fetches
 * /api/recordings/detail for the listed routes (capped at
 * [MAX_DETAIL_ROUTES]) and folds each route's real video size into its
 * row as it arrives. The totals line keeps showing logs only until
 * every fetch has settled; then it adds the summed video bytes and
 * calls out any route whose video size stayed unavailable.
 *
 * Play / Download (Param, 2026-11-20): each row can stream one
 * camera's whole-route video in an in-app player, or download it
 * into the phone's Downloads folder — see [RecordingMedia] for the
 * contract. Both are local-connection features: over Galaxy Cloud
 * the comma refuses recordings, and the row says so up front.
 *
 * Segments (Galaxy-parity gap #13): each row also opens
 * [RecordingSegmentsDialog] — per-segment inventory, segment
 * summary, segment/route log downloads, delete segment videos.
 */
object RecordingsDialog {

    /** Detail fetches per list render — bounds the background work. */
    private const val MAX_DETAIL_ROUTES = 20

    /** One video download at a time — no stacked duplicates. */
    private val inFlight =
        java.util.concurrent.atomic.AtomicBoolean(false)

    fun show(activity: Activity, client: CommaClient?) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()

        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        val sg = SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1"))

        // Addendum 132: an M3 sheet (M3Sheet), like the Settings screens.
        val (dialog, body, pal) = M3Sheet.create(activity, "Recordings on comma")
        val status = TextView(activity).apply {
            text = "Loading recordings…"
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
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
                M3Sheet.primaryButton(activity, pal, "Done") { dialog.dismiss() }
            )
        )
        DialogRegistry.show(dialog)

        // Per-render detail state (Fix C). [generation] invalidates the
        // detail thread of a superseded render (e.g. after a delete
        // reload) so it can never write into the new list.
        var generation = 0
        var shownEntries: List<RecordingEntry> = emptyList()
        val videoBytesByRoute = mutableMapOf<String, Long>()
        val camerasByRoute =
            mutableMapOf<String, List<RecordingMedia.Camera>>()
        var detailsPending = 0
        val rowLabels = mutableMapOf<String, TextView>()

        fun updateTotals() {
            status.text = if (shownEntries.isEmpty()) {
                "No recordings on the comma"
            } else {
                RecordingEntry.totalsLine(
                    shownEntries, videoBytesByRoute, detailsPending == 0
                ) + " on the comma"
            }
        }

        fun loadDetails(gen: Int, entries: List<RecordingEntry>) {
            Thread {
                for (entry in entries.take(MAX_DETAIL_ROUTES)) {
                    var routeJson: org.json.JSONObject? = null
                    val bytes = try {
                        routeJson = RecordingDetail.routeOf(
                            sg.fetchRecordingDetail(entry.routeId)
                        )
                        routeJson?.let { RecordingDetail.totalVideoBytes(it) }
                    } catch (_: Exception) {
                        null
                    }
                    val cameras = RecordingMedia.camerasFromDetail(routeJson)
                    activity.runOnUiThread {
                        if (!dialog.isShowing || gen != generation) {
                            return@runOnUiThread
                        }
                        if (bytes != null) {
                            videoBytesByRoute[entry.routeId] = bytes
                            rowLabels[entry.routeId]?.text = entry.rowLabel(bytes)
                        }
                        if (cameras != null) {
                            camerasByRoute[entry.routeId] = cameras
                        }
                        detailsPending--
                        if (detailsPending == 0) updateTotals()
                    }
                }
            }.start()
        }

        fun render(entries: List<RecordingEntry>) {
            generation++
            shownEntries = entries
            videoBytesByRoute.clear()
            camerasByRoute.clear()
            rowLabels.clear()
            detailsPending = entries.take(MAX_DETAIL_ROUTES).size
            listBox.removeAllViews()
            updateTotals()
            for (entry in entries) {
                // Label on top, actions underneath: four inline
                // buttons would crush the label in a portrait sheet.
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(8), 0, dp(8))
                }
                val label = TextView(activity).apply {
                    text = entry.rowLabel()
                    textSize = 13.5f
                    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    setTextColor(pal.textPrimary)
                }
                rowLabels[entry.routeId] = label
                row.addView(label)
                val actionRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                row.addView(actionRow)
                val segmentsBtn = TextView(activity).apply {
                    text = "Segments"
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(pal.accentBlue)
                    setPadding(dp(8), dp(4), dp(2), dp(4))
                    setOnClickListener {
                        RecordingSegmentsDialog.show(activity, sg, entry) {
                            load(activity, sg, dialog, status, listBox, ::render)
                        }
                    }
                }
                actionRow.addView(segmentsBtn)
                val playBtn = TextView(activity).apply {
                    text = "Play"
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(pal.accentBlue)
                    setPadding(dp(12), dp(4), dp(2), dp(4))
                    setOnClickListener {
                        if (!checkLocalForVideo(activity)) {
                            return@setOnClickListener
                        }
                        pickCamera(
                            activity,
                            camerasByRoute[entry.routeId]
                                ?: RecordingMedia.CAMERAS,
                            "Play — pick a camera"
                        ) { camera ->
                            playVideo(activity, sg, entry, camera)
                        }
                    }
                }
                actionRow.addView(playBtn)
                val downloadBtn = TextView(activity).apply {
                    text = "Download"
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(pal.textSecondary)
                    setPadding(dp(10), dp(4), dp(2), dp(4))
                    setOnClickListener {
                        if (!checkLocalForVideo(activity)) {
                            return@setOnClickListener
                        }
                        pickCamera(
                            activity,
                            camerasByRoute[entry.routeId]
                                ?: RecordingMedia.CAMERAS,
                            "Download — pick a camera"
                        ) { camera ->
                            downloadVideo(activity, sg, entry, camera)
                        }
                    }
                }
                actionRow.addView(downloadBtn)
                val deleteBtn = TextView(activity).apply {
                    text = "Delete"
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(HudOverlay.COLOR_ACCENT_RED)
                    setPadding(dp(12), dp(4), dp(4), dp(4))
                    setOnClickListener {
                        confirmDelete(activity, sg, entry) {
                            load(activity, sg, dialog, status, listBox, ::render)
                        }
                    }
                }
                actionRow.addView(deleteBtn)
                listBox.addView(row)
            }
            if (detailsPending > 0) loadDetails(generation, entries)
        }

        load(activity, sg, dialog, status, listBox, ::render)
    }

    private fun load(
        activity: Activity,
        sg: SgGalaxyClient,
        dialog: android.app.Dialog,
        status: TextView,
        listBox: LinearLayout,
        render: (List<RecordingEntry>) -> Unit
    ) {
        Thread {
            val (code, json) = sg.fetchRecordingsLocal()
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                when {
                    json?.optString("code") == "local_only" -> {
                        listBox.removeAllViews()
                        status.text =
                            "Recordings are only visible on the local connection"
                    }
                    code !in 200..299 || json == null -> {
                        listBox.removeAllViews()
                        val err = json?.optString("error", "")?.ifEmpty { null }
                        status.text = "Couldn't load recordings — ${err ?: "HTTP $code"}"
                    }
                    else -> render(RecordingEntry.parseList(json))
                }
            }
        }.start()
    }

    /**
     * Recordings video is local-only on the comma (403 local_only
     * through the tunnel). Over Cloud, say so before offering a
     * camera the comma will only refuse.
     */
    private fun checkLocalForVideo(activity: Activity): Boolean {
        if (NavStateManager.activeTransport ==
            NavStateManager.TransportType.CLOUD
        ) {
            Toast.makeText(
                activity,
                "Video needs a local connection to the comma — " +
                    "Cloud can't carry recordings",
                Toast.LENGTH_LONG
            ).show()
            return false
        }
        return true
    }

    private fun pickCamera(
        activity: Activity,
        cameras: List<RecordingMedia.Camera>,
        title: String,
        onPick: (RecordingMedia.Camera) -> Unit
    ) {
        // Addendum 132: an M3 sheet with tappable rows, not a list dialog.
        val (dialog, body, pal) = M3Sheet.create(activity, title)
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()
        for (camera in cameras) {
            val row = TextView(activity).apply {
                text = if (camera.hint.isEmpty()) {
                    camera.label
                } else {
                    "${camera.label} · ${camera.hint}"
                }
                textSize = 15f
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setTextColor(pal.textPrimary)
                setPadding(dp(4), dp(13), dp(4), dp(13))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    onPick(camera)
                }
            }
            body.addView(row)
        }
        DialogRegistry.show(dialog)
    }

    /**
     * Streams one camera's whole-route video in a simple player.
     * The comma supports Range requests, so seeking works; the
     * first play can take a while because the comma prepares the
     * combined video before the stream starts — the spinner stays
     * up until the player is actually ready.
     */
    private fun playVideo(
        activity: Activity,
        sg: SgGalaxyClient,
        entry: RecordingEntry,
        camera: RecordingMedia.Camera
    ) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()
        Toast.makeText(activity, "Loading video…", Toast.LENGTH_SHORT).show()
        Thread {
            val cookie = sg.mediaCookieHeader()
            val url = sg.mediaUrl(
                RecordingMedia.routeVideoPath(entry.routeId, camera.id)
            )
            activity.runOnUiThread {
                if (activity.isFinishing) return@runOnUiThread
                val frame = FrameLayout(activity)
                val video = VideoView(activity).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(260)
                    )
                }
                frame.addView(video)
                val spinner = ProgressBar(activity).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER
                    )
                }
                frame.addView(spinner)
                val controller = MediaController(activity)
                controller.setAnchorView(video)
                video.setMediaController(controller)
                val playerDialog = AlertDialog.Builder(activity)
                    .setTitle("${entry.displayName} · ${camera.label}")
                    .setView(frame)
                    .setPositiveButton("Close", null)
                    .create()
                playerDialog.setOnDismissListener {
                    try {
                        video.stopPlayback()
                    } catch (_: Exception) {
                    }
                }
                video.setOnPreparedListener {
                    spinner.visibility = View.GONE
                    video.start()
                }
                video.setOnErrorListener { _, _, _ ->
                    Toast.makeText(
                        activity,
                        "Couldn't play this video — the comma may be " +
                            "unreachable or still preparing it",
                        Toast.LENGTH_LONG
                    ).show()
                    playerDialog.dismiss()
                    true
                }
                val headers = if (cookie != null) {
                    mapOf("Cookie" to cookie)
                } else {
                    emptyMap()
                }
                video.setVideoURI(Uri.parse(url), headers)
                DialogRegistry.show(playerDialog)
            }
        }.start()
    }

    /**
     * Downloads one camera's whole-route video into the phone's
     * Downloads folder (MediaStore, so no storage permission is
     * needed), with a cancellable progress dialog. A failed or
     * cancelled download removes its partial file.
     */
    private fun downloadVideo(
        activity: Activity,
        sg: SgGalaxyClient,
        entry: RecordingEntry,
        camera: RecordingMedia.Camera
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
            val fileName = RecordingMedia.downloadFileName(
                entry.displayName, camera.id
            )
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
                .setTitle("Downloading ${camera.label}")
                .setView(box)
                .setNegativeButton("Cancel") { _, _ -> cancelled.set(true) }
                .create()
            progressDialog.setOnCancelListener { cancelled.set(true) }
            shownDialog = progressDialog
            DialogRegistry.show(progressDialog)
            val path = RecordingMedia.routeVideoPath(entry.routeId, camera.id)
            val appContext = activity.applicationContext
            Thread {
                var savedTarget: DownloadTarget? = null
                var result: Pair<Int, String?> = -2 to "Cancelled"
                var publishError: String? = null
                var createFailed = false
                try {
                    if (!cancelled.get()) {
                        val target = DownloadTarget.create(appContext, fileName, "video/mp4")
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
                                            sg.downloadMedia(path, out, { cancelled.get() }) {
                                                    downloaded, total ->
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
                            // Finalize the download target on the background thread so
                            // finishing/destroying the Activity cannot skip publish or
                            // partial-file cleanup.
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

    private fun confirmDelete(
        activity: Activity,
        sg: SgGalaxyClient,
        entry: RecordingEntry,
        onDeleted: () -> Unit
    ) {
        // Addendum 132: an M3 sheet with a danger button.
        val (dialog, body, pal) = M3Sheet.create(activity, "Delete recording?")
        val msg = TextView(activity).apply {
            text = "${entry.displayName}\n\nThis removes the whole route and its " +
                "videos from the comma. This cannot be undone."
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textPrimary)
        }
        body.addView(msg)
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Cancel") { dialog.dismiss() },
                M3Sheet.dangerButton(activity, pal, "Delete") {
                    dialog.dismiss()
                    Thread {
                        val (code, resp) = sg.postRecordingsAction(
                            RecordingEntry.deletePayload(entry.routeId)
                        )
                        val saved = code in 200..299 && resp?.optBoolean("saved", false) == true
                        activity.runOnUiThread {
                            if (activity.isFinishing) return@runOnUiThread
                            if (saved) {
                                Toast.makeText(
                                    activity,
                                    "Deleted ${entry.displayName}",
                                    Toast.LENGTH_SHORT
                                ).show()
                                onDeleted()
                            } else {
                                val err = resp?.optString("error", "")?.ifEmpty { null }
                                Toast.makeText(
                                    activity,
                                    "Delete failed — ${err ?: "HTTP $code"}",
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
