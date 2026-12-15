package com.parampilot.auto

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Native M3 sheet for comma Bluetooth device management + Uniden radar
 * detector integration (Galaxy-parity gap #24).
 *
 * Polls GET /api/bluetooth/status every 2 s while open (portal cadence),
 * consumes fresh snapshots returned by POST /api/bluetooth/action, disables
 * actions while an action is in flight, surfaces server errors verbatim, and
 * never calls accept_pair (owned exclusively by [LanPairing]).
 */
object BluetoothDevicesDialog {

    private const val POLL_MS = 2000L

    fun show(activity: Activity, client: CommaClient?) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()

        val endpoint = client?.getEffectiveNavigationEndpoint() ?: NavStateManager.commaIp ?: "127.0.0.1"
        val sg = SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint))

        val (dialog, body, pal) = M3Sheet.create(
            activity, "Bluetooth devices", "Pair, connect & manage comma Bluetooth devices"
        )

        val statusTv = BluetoothPairingUi.labelView(activity, pal, "Loading Bluetooth status…", 14f, pal.textSecondary)
        val claimTv = BluetoothPairingUi.labelView(activity, pal, "", 12.5f, pal.textSecondary).apply { visibility = View.GONE }
        val errorTv = BluetoothPairingUi.labelView(activity, pal, "", 13f, HudOverlay.COLOR_ACCENT_RED).apply {
            setPadding(0, dp(4), 0, 0); visibility = View.GONE
        }
        val controlsBox = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, dp(6)) }
        val pairingBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val devicesBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val unidenBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(12), 0, 0) }
        body.addView(statusTv); body.addView(claimTv); body.addView(errorTv)
        body.addView(controlsBox); body.addView(pairingBox); body.addView(devicesBox); body.addView(unidenBox)

        var btStatus: BluetoothDevices.Status? = null
        var btActionError: String? = null
        var btPollError: String? = null
        var seenOrder: List<String> = emptyList()
        var actionInFlight = false
        var pollInFlight = false
        var stateSeq = 0L
        var isRendering = false

        val pairingUi = BluetoothPairingUi(activity, pal, pairingBox)
        lateinit var renderAll: () -> Unit
        val uniden = UnidenSectionUi(activity, pal, sg, dialog, unidenBox) {
            stateSeq++
            renderAll()
        }
        fun isBusy() = actionInFlight || uniden.isActionInFlight

        fun runBtAction(payload: JSONObject, onSuccess: (() -> Unit)? = null) {
            if (isBusy()) return
            actionInFlight = true
            stateSeq++
            btActionError = null
            renderAll()
            Thread {
                val (code, json) = sg.postBluetoothAction(payload)
                activity.runOnUiThread {
                    actionInFlight = false
                    if (!dialog.isShowing) return@runOnUiThread
                    stateSeq++
                    if (code in 200..299) {
                        val fresh = BluetoothDevices.parseStatus(json)
                        if (fresh != null) {
                            btStatus = fresh
                            btPollError = null
                            seenOrder = BluetoothDevices.mergeSeenOrder(seenOrder, fresh.devices)
                            onSuccess?.invoke()
                        } else {
                            btActionError = "Bluetooth status response was invalid."
                        }
                    } else {
                        btActionError = BluetoothDevices.describeHttpError(code, json)
                    }
                    renderAll()
                }
            }.start()
        }

        renderAll = {
            isRendering = true
            try {
                val st = btStatus
                val busy = isBusy()
                val pairingRunning = st?.pairing?.state == "pairing"
                if (st == null) {
                    claimTv.visibility = View.GONE
                } else {
                    val radioText = when {
                        !st.available -> BluetoothDevices.errorMessage(st.errorCode ?: "radio_unavailable", null)
                        st.errorCode != null -> BluetoothDevices.errorMessage(st.errorCode, null)
                        st.powered && st.discovering -> "Bluetooth ON · Scanning…"
                        st.powered -> "Bluetooth ON"
                        else -> "Bluetooth OFF"
                    }
                    val adapterInfo = listOfNotNull(
                        st.adapterName?.takeIf { it.isNotEmpty() },
                        st.adapterAddress?.takeIf { it.isNotEmpty() }
                    ).joinToString(" ")
                    val parkText = if (st.parked) "Parked" else "Not parked"
                    statusTv.text = listOfNotNull(radioText, adapterInfo.ifEmpty { null }, parkText).joinToString(" · ")
                    val cl = st.claim
                    if (cl != null && cl.open) {
                        val who = if (cl.claimed.isNotEmpty()) " · ${cl.claimed}" else ""
                        claimTv.text = "Phone claim window open (${cl.left}s left$who)"
                        claimTv.visibility = View.VISIBLE
                    } else {
                        claimTv.visibility = View.GONE
                    }
                }

                controlsBox.removeAllViews()
                if (st != null) {
                    val powerBtn = M3Sheet.tonalButton(activity, pal, if (st.powered) "Turn Off" else "Turn On") {
                        runBtAction(BluetoothDevices.powerPayload(!st.powered))
                    }
                    BluetoothPairingUi.setBtnEnabled(powerBtn, !busy && st.available && !pairingRunning)
                    val scanBtn = M3Sheet.tonalButton(activity, pal, if (st.discovering) "Scanning…" else "Scan") {
                        runBtAction(BluetoothDevices.scanPayload())
                    }
                    BluetoothPairingUi.setBtnEnabled(scanBtn, !busy && st.available && st.powered && !st.discovering && !pairingRunning)
                    val stopBtn = M3Sheet.tonalButton(activity, pal, "Stop") {
                        runBtAction(BluetoothDevices.stopScanPayload())
                    }
                    BluetoothPairingUi.setBtnEnabled(stopBtn, !busy && st.discovering)
                    controlsBox.addView(powerBtn); controlsBox.addView(BluetoothPairingUi.spacer(activity, dp(8)))
                    controlsBox.addView(scanBtn); controlsBox.addView(BluetoothPairingUi.spacer(activity, dp(8)))
                    controlsBox.addView(stopBtn)
                }

                pairingUi.render(
                    pairing = st?.pairing,
                    actionInFlight = busy,
                    currentPromptId = { btStatus?.pairing?.prompt?.id },
                    onValidationOrChangeError = { msg ->
                        btActionError = msg
                        if (!isRendering) renderAll()
                    },
                    onAction = { payload -> runBtAction(payload) }
                )

                val displayError = btActionError ?: btPollError
                if (st == null) {
                    statusTv.text = displayError ?: "Loading Bluetooth status…"
                    statusTv.setTextColor(if (!displayError.isNullOrBlank()) HudOverlay.COLOR_ACCENT_RED else pal.textSecondary)
                } else {
                    statusTv.setTextColor(pal.textSecondary)
                }
                val showErrorBanner = st != null && !displayError.isNullOrBlank()
                errorTv.text = if (showErrorBanner) displayError else ""
                errorTv.visibility = if (showErrorBanner) View.VISIBLE else View.GONE

                devicesBox.removeAllViews()
                if (st != null) {
                    val ordered = BluetoothDevices.orderDevices(st.devices, seenOrder)
                    if (ordered.isEmpty()) {
                        devicesBox.addView(BluetoothPairingUi.labelView(activity, pal, "No named Bluetooth devices found", 13f, pal.textSecondary))
                    } else {
                        for (dev in ordered) {
                            val row = LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                background = HudOverlay.makeCardBg(activity, pal.cardBg, 12, pal.border, 1)
                                setPadding(dp(12), dp(8), dp(12), dp(8))
                                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                    setMargins(0, dp(4), 0, dp(4))
                                }
                            }
                            val badges = listOfNotNull(
                                if (dev.paired) "Paired" else null,
                                if (dev.connected) "Connected" else null,
                                if (dev.trusted) "Trusted" else null
                            ).joinToString(" · ")
                            row.addView(BluetoothPairingUi.labelView(activity, pal, dev.name, 14f, pal.textPrimary, bold = true))
                            row.addView(BluetoothPairingUi.labelView(activity, pal, if (badges.isEmpty()) dev.address else "${dev.address} · $badges", 12f, pal.textSecondary))
                            val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, dp(6), 0, 0) }
                            val enabled = !busy && !pairingRunning
                            if (dev.paired) {
                                val connBtn = M3Sheet.tonalButton(activity, pal, if (dev.connected) "Disconnect" else "Connect") {
                                    runBtAction(if (dev.connected) BluetoothDevices.disconnectPayload(dev.address) else BluetoothDevices.connectPayload(dev.address))
                                }
                                BluetoothPairingUi.setBtnEnabled(connBtn, enabled)
                                val forgetBtn = M3Sheet.dangerButton(activity, pal, "Forget") {
                                    confirmForget(activity, dev) {
                                        runBtAction(BluetoothDevices.forgetPayload(dev.address)) { uniden.refreshLocks() }
                                    }
                                }
                                BluetoothPairingUi.setBtnEnabled(forgetBtn, enabled)
                                btnRow.addView(connBtn); btnRow.addView(BluetoothPairingUi.spacer(activity, dp(8))); btnRow.addView(forgetBtn)
                            } else {
                                val pairBtn = M3Sheet.primaryButton(activity, pal, "Pair") {
                                    runBtAction(BluetoothDevices.pairPayload(dev.address))
                                }
                                BluetoothPairingUi.setBtnEnabled(pairBtn, enabled)
                                btnRow.addView(pairBtn)
                            }
                            row.addView(btnRow)
                            devicesBox.addView(row)
                        }
                    }
                }
                uniden.render(st?.devices, busy, if (st == null) displayError else null)
            } finally {
                isRendering = false
            }
        }

        val handler = Handler(Looper.getMainLooper())
        val pollRunnable = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                val capturedSeq = stateSeq
                if (!isBusy()) {
                    if (!pollInFlight) {
                        pollInFlight = true
                        Thread {
                            val (code, json) = sg.fetchBluetoothStatus()
                            activity.runOnUiThread {
                                pollInFlight = false
                                if (!dialog.isShowing || capturedSeq != stateSeq || isBusy()) return@runOnUiThread
                                if (code in 200..299) {
                                    val parsed = BluetoothDevices.parseStatus(json)
                                    if (parsed != null) {
                                        btStatus = parsed
                                        btPollError = null
                                        seenOrder = BluetoothDevices.mergeSeenOrder(seenOrder, parsed.devices)
                                        uniden.maybeStartInitialPoll(parsed.devices, isBusy())
                                    } else {
                                        btStatus = null
                                        btPollError = "Bluetooth status response was invalid."
                                    }
                                } else {
                                    btPollError = BluetoothDevices.describeHttpError(code, json)
                                }
                                renderAll()
                            }
                        }.start()
                    }
                    btStatus?.let { uniden.pollStatus(it.devices, isBusy()) }
                }
                handler.postDelayed(this, POLL_MS)
            }
        }
        dialog.setOnDismissListener { handler.removeCallbacks(pollRunnable) }
        body.addView(M3Sheet.buttonRow(activity, M3Sheet.primaryButton(activity, pal, "Done") { dialog.dismiss() }))
        DialogRegistry.show(dialog)
        pollRunnable.run()
        uniden.refreshLocks()
    }

    private fun confirmForget(activity: Activity, dev: BluetoothDevices.Device, onConfirm: () -> Unit) {
        val (d, body, pal) = M3Sheet.create(activity, "Forget ${dev.name}?")
        body.addView(BluetoothPairingUi.labelView(activity, pal, "Removes pairing for ${dev.address} and clears any Uniden link.", 14f, pal.textPrimary))
        body.addView(M3Sheet.buttonRow(
            activity,
            M3Sheet.tonalButton(activity, pal, "Cancel") { d.dismiss() },
            M3Sheet.dangerButton(activity, pal, "Forget") { d.dismiss(); onConfirm() }
        ))
        DialogRegistry.show(d)
    }
}
