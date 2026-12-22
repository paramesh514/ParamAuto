package com.parampilot.auto

import android.app.Activity
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * "Spotify & Music Pipe" sheet (tracker idea #17, 2026-12-21):
 * the comma's Spotify / phone-audio routing natively, instead of
 * only in the Galaxy web UI — source (Spotify Connect on the
 * comma vs phone over Bluetooth), output (StarPort car speakers,
 * a paired Bluetooth audio sink, or silent test), the paired
 * phone for phone source, and the on/off switch.
 *
 * State is only ever what the comma reported (no optimistic
 * flips): every write answers with the fresh setup, an ambiguous
 * write is reconciled with one read, and each action journals
 * the comma-reported routing. Output/phone changes are
 * parked-only on the comma, so those rows disable with the
 * reason while driving. Installing Soloist / saving the API key
 * stay in Galaxy; the status line says so when that is the
 * blocker. Contract: [SpotifyMusicPipe].
 */
object SpotifyMusicPipeDialog {

    fun show(activity: Activity, client: CommaClient?) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()

        val endpoint = client?.getEffectiveNavigationEndpoint()
            ?: NavStateManager.commaIp ?: "127.0.0.1"
        val sg = SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint))

        val (dialog, body, pal) = M3Sheet.create(
            activity,
            "Spotify & Music Pipe",
            "Play Spotify on the comma, or send phone music through it to the car"
        )
        val status = TextView(activity).apply {
            text = "Reading music routing from the comma…"
            textSize = 13.5f
            setTextColor(pal.textSecondary)
            setPadding(0, dp(4), 0, dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        body.addView(status)
        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listBox)

        var setup: SpotifyMusicPipe.Setup? = null
        var busy = false
        // Set on dismiss: an in-flight request may still finish on
        // its thread (bounded by the client timeout), but it must
        // not touch a dismissed sheet or a finished activity.
        var dismissed = false
        // DialogRegistry deliberately sets no dismiss listener
        // (weak set), so this does not clobber registry cleanup.
        // Requests run on one dialog-scoped thread; dismissing
        // shuts it down so no new work starts for a dead sheet.
        val executor = java.util.concurrent.Executors
            .newSingleThreadExecutor()
        dialog.setOnDismissListener {
            dismissed = true
            executor.shutdownNow()
        }
        val mediumTypeface =
            Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val switchTrackTint = android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(pal.accentBlue, pal.divider)
        )
        val switchThumbTint = android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(android.graphics.Color.WHITE, pal.textSecondary)
        )

        fun sectionHeader(text: String) = TextView(activity).apply {
            this.text = text
            textSize = 12f
            typeface = mediumTypeface
            setTextColor(pal.textSecondary)
            setPadding(0, dp(14), 0, dp(2))
            // minSdk 28: setAccessibilityHeading is API 28+.
            setAccessibilityHeading(true)
        }

        fun note(text: String) = TextView(activity).apply {
            this.text = text
            textSize = 13f
            setTextColor(pal.textSecondary)
            setPadding(0, dp(6), 0, dp(6))
        }

        fun choiceRow(
            title: String,
            detail: String,
            current: Boolean,
            enabledRow: Boolean,
            disabledReason: String? = null,
            onTap: () -> Unit
        ): LinearLayout {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPadding(0, dp(10), 0, dp(10))
                isClickable = enabledRow && !busy
                // Stay focusable when disabled so TalkBack can land
                // on the row and hear why it is disabled.
                isFocusable = true
                alpha = if (enabledRow && !busy) 1f else 0.45f
                contentDescription = title +
                    (if (current) ", currently selected" else "") +
                    ". $detail" +
                    (if (!enabledRow && disabledReason != null) {
                        ". Disabled: $disabledReason"
                    } else {
                        ""
                    })
                if (enabledRow && !busy) setOnClickListener { onTap() }
            }
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            textCol.addView(TextView(activity).apply {
                text = title
                textSize = 15f
                typeface = mediumTypeface
                setTextColor(pal.textPrimary)
            })
            textCol.addView(TextView(activity).apply {
                text = detail
                textSize = 13f
                setTextColor(pal.textSecondary)
            })
            row.addView(textCol)
            if (current) {
                row.addView(TextView(activity).apply {
                    text = "✓"
                    textSize = 18f
                    setTextColor(pal.accentGreen)
                    setPadding(dp(8), 0, dp(4), 0)
                    importantForAccessibility =
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
            }
            return row
        }

        lateinit var render: () -> Unit
        lateinit var refreshButton: TextView
        lateinit var request: (
            String, Boolean, ((SpotifyMusicPipe.Setup) -> Boolean)?,
            String?, Boolean,
            () -> Pair<Int, org.json.JSONObject?>
        ) -> Unit

        render = {
            if (dialog.isShowing) {
                listBox.removeAllViews()
                val current = setup
                if (current == null) {
                    listBox.addView(
                        note(
                            if (busy) {
                                "Checking current routing with the comma…"
                            } else {
                                "No routing state from the comma yet — " +
                                    "tap Refresh to retry."
                            }
                        )
                    )
                } else {
                    // On/off — switch position is comma-reported only.
                    val switchRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(48)
                        setPadding(0, dp(10), 0, dp(10))
                        isClickable = !busy
                        isFocusable = !busy
                        alpha = if (busy) 0.45f else 1f
                        contentDescription =
                            (if (current.phoneSource) "Phone Audio" else "Spotify") +
                                (if (current.enabled) ", on" else ", off") +
                                ", tap to turn " +
                                (if (current.enabled) "off" else "on")
                        if (!busy) setOnClickListener {
                            val target = !current.enabled
                            request(
                                if (target) "enable" else "disable", true,
                                { it.enabled == target }, null, false
                            ) {
                                sg.postSpotifyEnable(
                                    SpotifyMusicPipe.enableBody(target)
                                )
                            }
                        }
                    }
                    val switchText = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                        )
                    }
                    switchText.addView(TextView(activity).apply {
                        text = if (current.phoneSource) "Phone Audio" else "Spotify"
                        textSize = 15f
                        typeface = mediumTypeface
                        setTextColor(pal.textPrimary)
                    })
                    switchText.addView(TextView(activity).apply {
                        text = if (current.enabled) {
                            "On — setup stays saved when turned off"
                        } else {
                            "Off — your setup stays saved"
                        }
                        textSize = 13f
                        setTextColor(pal.textSecondary)
                    })
                    switchRow.addView(switchText)
                    switchRow.addView(Switch(activity).apply {
                        isChecked = current.enabled
                        isEnabled = false
                        isClickable = false
                        isFocusable = false
                        importantForAccessibility =
                            View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        trackTintList = switchTrackTint
                        thumbTintList = switchThumbTint
                    })
                    listBox.addView(switchRow)

                    current.setupBlocker?.let { blocker ->
                        listBox.addView(note(blocker))
                    }

                    // Source — flipping it is not parked-gated.
                    listBox.addView(sectionHeader("PLAY MUSIC FROM"))
                    listBox.addView(
                        choiceRow(
                            "Spotify Connect on the comma",
                            "Spotify streams on the comma; control it in the Spotify app",
                            current = !current.phoneSource,
                            enabledRow = true
                        ) {
                            if (!current.phoneSource) return@choiceRow
                            request(
                                "source spotify", true,
                                { !it.phoneSource }, null, false
                            ) {
                                sg.postSpotifyPreferences(
                                    SpotifyMusicPipe.sourceBody(
                                        SpotifyMusicPipe.SOURCE_SPOTIFY
                                    )
                                )
                            }
                        }
                    )
                    listBox.addView(
                        choiceRow(
                            "Phone over Bluetooth",
                            "Your phone sends music to the comma; no Spotify install or key needed",
                            current = current.phoneSource,
                            enabledRow = true
                        ) {
                            if (current.phoneSource) return@choiceRow
                            request(
                                "source phone", true,
                                { it.phoneSource }, null, false
                            ) {
                                sg.postSpotifyPreferences(
                                    SpotifyMusicPipe.sourceBody(
                                        SpotifyMusicPipe.SOURCE_PHONE
                                    )
                                )
                            }
                        }
                    )

                    // Phone picker (phone source only) — parked-only.
                    if (current.phoneSource) {
                        listBox.addView(sectionHeader("PHONE"))
                        val blocker = SpotifyMusicPipe.parkedBlocker(current)
                        val phones = SpotifyMusicPipe.phoneChoices(current)
                        if (phones.isEmpty()) {
                            listBox.addView(
                                note(
                                    "No paired devices on the comma — pair your " +
                                        "phone in Bluetooth devices first, then " +
                                        "select the comma as its media output."
                                )
                            )
                        }
                        for (device in phones) {
                            listBox.addView(
                                choiceRow(
                                    device.name,
                                    if (device.connected) "Paired · connected"
                                    else "Paired · not connected",
                                    current = current.phoneAddress == device.address,
                                    enabledRow = blocker == null,
                                    disabledReason = blocker
                                ) {
                                    if (current.phoneAddress == device.address) {
                                        return@choiceRow
                                    }
                                    request(
                                        "phone ${device.address}", true,
                                        { it.phoneAddress == device.address }, null, false
                                    ) {
                                        sg.postSpotifyPreferences(
                                            SpotifyMusicPipe.phoneBody(device.address)
                                        )
                                    }
                                }
                            )
                        }
                        if (blocker != null) listBox.addView(note(blocker))
                    }

                    // Output — parked-only on the comma.
                    listBox.addView(sectionHeader("SEND AUDIO TO"))
                    val outBlocker = SpotifyMusicPipe.parkedBlocker(current)
                    for (choice in SpotifyMusicPipe.outputChoices(current)) {
                        listBox.addView(
                            choiceRow(
                                choice.label,
                                choice.detail,
                                current = SpotifyMusicPipe.isCurrentOutput(
                                    current, choice
                                ),
                                enabledRow = outBlocker == null,
                                disabledReason = outBlocker
                            ) {
                                if (SpotifyMusicPipe.isCurrentOutput(current, choice)) {
                                    return@choiceRow
                                }
                                request(
                                    "output ${choice.output}" +
                                        (if (choice.address.isNotEmpty()) {
                                            " ${choice.address}"
                                        } else {
                                            ""
                                        }),
                                    true,
                                    { SpotifyMusicPipe.isCurrentOutput(it, choice) }, null, false
                                ) {
                                    sg.postSpotifyPreferences(
                                        SpotifyMusicPipe.outputBody(choice)
                                    )
                                }
                            }
                        )
                    }
                    if (outBlocker != null) {
                        listBox.addView(note(outBlocker))
                    } else if (!SpotifyMusicPipe.hasAudioSink(current)) {
                        listBox.addView(
                            note(
                                "No paired Bluetooth audio outputs found — pair " +
                                    "your car stereo or speaker in Bluetooth " +
                                    "devices, or use StarPort."
                            )
                        )
                    }
                }
            }
        }

        request = { event, isWrite, expected, progressLabel, notifyOnError, call ->
            if (!busy) {
                busy = true
                refreshButton.isEnabled = false
                refreshButton.alpha = 0.45f
                status.text = progressLabel ?: if (isWrite) {
                    "Sending to the comma…"
                } else {
                    "Reading music routing from the comma…"
                }
                // No render() on the busy transition: rebuilding
                // the tree would drop accessibility focus; the
                // busy guard already blocks repeat taps.
                val work = Runnable {
                    // Any unexpected failure is outcome-unknown
                    // (-3): writes reconcile, reads report, and
                    // the sheet never wedges in busy=true.
                    var code = -3
                    var json: org.json.JSONObject? = null
                    var reported: SpotifyMusicPipe.Setup? = null
                    try {
                        val result = call()
                        code = result.first
                        json = result.second
                        reported = SpotifyMusicPipe.parseSetup(json)
                        try {
                            ConnectionJournal.record(
                                ConnectionJournal.CAT_APP,
                                SpotifyMusicPipe.journalLine(event, reported) +
                                    " -> " + sg.describeCode(code)
                            )
                        } catch (_: Exception) {
                            // A journal failure must not turn a
                            // proven answer into outcome-unknown.
                        }
                    } catch (_: Exception) {
                        code = -3
                        json = null
                        reported = null
                        try {
                            ConnectionJournal.record(
                                ConnectionJournal.CAT_APP,
                                SpotifyMusicPipe.journalLine(event, null) +
                                    " -> outcome unknown (request threw)"
                            )
                        } catch (_: Exception) {
                            // Journaling must never wedge the sheet.
                        }
                    }
                    activity.runOnUiThread {
                        busy = false
                        if (dismissed || activity.isFinishing ||
                            activity.isDestroyed || !dialog.isShowing
                        ) {
                            return@runOnUiThread
                        }
                        refreshButton.isEnabled = true
                        refreshButton.alpha = 1f
                        when {
                            code in 200..299 && reported != null -> {
                                setup = reported
                                status.text = when {
                                    expected == null || expected(reported) ->
                                        SpotifyMusicPipe.statusLine(reported)
                                    else ->
                                        "Change didn't apply — comma reports: " +
                                            SpotifyMusicPipe.statusLine(reported)
                                }
                                render()
                            }
                            SpotifyMusicPipe.needsReconcile(code, isWrite) -> {
                                // May have executed: clear the
                                // pre-write state so it can never be
                                // shown as current if the reconcile
                                // read also fails, then reconcile.
                                setup = null
                                request(
                                    "reconcile read", false, expected,
                                    "Not sure the change applied — checking " +
                                        "the comma's current routing…",
                                    true
                                ) {
                                    sg.fetchSpotifySetup()
                                }
                                // After request() sets busy=true, so
                                // the placeholder reads "Checking…",
                                // not "tap Refresh to retry".
                                render()
                            }
                            else -> {
                                val serverError =
                                    SpotifyMusicPipe.optText(json, "error")
                                        .takeIf { it.isNotBlank() }
                                val msg = if (code in 200..299) {
                                    "Comma answered without a music routing state"
                                } else {
                                    SpotifyMusicPipe.errorMessage(code, serverError)
                                }
                                status.text = setup?.let {
                                    "$msg · ${SpotifyMusicPipe.statusLine(it)}"
                                } ?: "$msg — tap Refresh to retry"
                                if (isWrite || notifyOnError) {
                                    Toast.makeText(
                                        activity, msg, Toast.LENGTH_LONG
                                    ).show()
                                }
                                // With a known setup, keep the
                                // existing rows and accessibility
                                // focus; with none, re-render so the
                                // placeholder stops saying
                                // "Checking…" and offers Refresh.
                                if (setup == null) render()
                            }
                        }
                    }
                }
                try {
                    executor.execute(work)
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    // Sheet dismissed before work started.
                    busy = false
                    refreshButton.isEnabled = true
                    refreshButton.alpha = 1f
                }
            }
        }

        refreshButton = M3Sheet.tonalButton(activity, pal, "Refresh") {
            request("read", false, null, null, false) {
                sg.fetchSpotifySetup()
            }
        }
        body.addView(
            M3Sheet.buttonRow(
                activity,
                refreshButton,
                M3Sheet.primaryButton(activity, pal, "Done") { dialog.dismiss() }
            )
        )
        // Lockout can engage between opening Settings and here:
        // DialogRegistry then refuses to show, the dismiss
        // listener never runs, and an ungated read would leak
        // the non-daemon executor thread + captured activity.
        if (!DialogRegistry.show(dialog)) {
            dismissed = true
            executor.shutdownNow()
            return
        }
        request("read", false, null, null, false) { sg.fetchSpotifySetup() }
    }
}
