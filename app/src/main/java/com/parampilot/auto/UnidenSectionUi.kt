package com.parampilot.auto

import android.app.Activity
import android.app.Dialog
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Uniden R8/R4 detector sub-panel inside [BluetoothDevicesDialog].
 *
 * Uses POST /api/bluetooth/uniden for status, configure (always starting
 * from the server-returned config object), mute, lock, locks, and unlock.
 */
internal class UnidenSectionUi(
    private val activity: Activity,
    private val pal: M3Sheet.Palette,
    private val sg: SgGalaxyClient,
    private val dialog: Dialog,
    private val container: LinearLayout,
    private val onActionBusyChanged: () -> Unit
) {
    private val den = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * den).roundToInt()

    private var status: UnidenDetector.Status? = null
    private var actionError: String? = null
    private var pollError: String? = null
    private var locks: UnidenDetector.LocksListing? = null
    private var locksError: String? = null
    private var actionInFlight = false
    private var pollInFlight = false
    private var locksInFlight = false
    private var stateSeq = 0L
    private var initialPollStarted = false
    private var lastDevices: List<BluetoothDevices.Device>? = null
    private var lastBtBusy = false
    private var lastBtError: String? = null

    val isActionInFlight: Boolean get() = actionInFlight

    fun maybeStartInitialPoll(devices: List<BluetoothDevices.Device>, btBusy: Boolean) {
        if (!initialPollStarted) {
            initialPollStarted = true
            pollStatus(devices, btBusy)
        }
    }

    fun pollStatus(devices: List<BluetoothDevices.Device>, btBusy: Boolean) {
        lastDevices = devices; lastBtBusy = btBusy
        if (pollInFlight || actionInFlight || btBusy || !dialog.isShowing) return
        pollInFlight = true
        val capturedSeq = stateSeq
        Thread {
            val (code, json) = sg.fetchUniden(UnidenDetector.statusPayload())
            activity.runOnUiThread {
                pollInFlight = false
                if (!dialog.isShowing || capturedSeq != stateSeq || actionInFlight) return@runOnUiThread
                if (code in 200..299) {
                    val parsed = UnidenDetector.parseStatus(json)
                    if (parsed != null) { status = parsed; pollError = null }
                    else pollError = "Uniden status response was invalid."
                } else {
                    pollError = BluetoothDevices.describeHttpError(code, json)
                }
                render(lastDevices, lastBtBusy, lastBtError)
            }
        }.start()
    }

    fun refreshLocks() {
        if (locksInFlight || !dialog.isShowing) return
        locksInFlight = true
        render(lastDevices, lastBtBusy, lastBtError)
        Thread {
            val (code, json) = sg.fetchUniden(UnidenDetector.locksPayload())
            activity.runOnUiThread {
                locksInFlight = false
                if (!dialog.isShowing) return@runOnUiThread
                if (code in 200..299) {
                    val parsed = UnidenDetector.parseLocks(json)
                    if (parsed != null) { locks = parsed; locksError = null }
                    else locksError = "Lockouts response was invalid."
                } else {
                    locksError = BluetoothDevices.describeHttpError(code, json)
                }
                render(lastDevices, lastBtBusy, lastBtError)
            }
        }.start()
    }

    private fun runAction(payload: JSONObject, onSuccess: (JSONObject) -> Unit) {
        if (actionInFlight || lastBtBusy) return
        actionInFlight = true; stateSeq++; actionError = null; onActionBusyChanged()
        Thread {
            val (code, json) = sg.fetchUniden(payload)
            activity.runOnUiThread {
                actionInFlight = false
                if (!dialog.isShowing) return@runOnUiThread
                stateSeq++
                if (code in 200..299 && json != null) onSuccess(json)
                else actionError = BluetoothDevices.describeHttpError(code, json)
                onActionBusyChanged()
            }
        }.start()
    }

    private fun applyConfigEdits(edits: Map<String, Any?>) {
        val currentCfg = status?.config ?: return
        val merged = UnidenDetector.mergeConfig(currentCfg, edits)
        if (merged == null) {
            actionError = "Invalid Uniden configuration change."
            render(lastDevices, lastBtBusy, lastBtError)
            return
        }
        runAction(UnidenDetector.configurePayload(merged)) { json ->
            val fresh = UnidenDetector.parseStatus(json)
            if (fresh != null) { status = fresh; pollError = null }
            else actionError = "Invalid configure response."
        }
    }

    fun render(devices: List<BluetoothDevices.Device>?, btBusy: Boolean, btError: String? = null) {
        lastDevices = devices; lastBtBusy = btBusy; lastBtError = btError
        val busy = actionInFlight || btBusy
        container.removeAllViews()

        container.addView(BluetoothPairingUi.labelView(activity, pal, "UNIDEN RADAR DETECTOR", 12f, pal.accentBlue, bold = true))
        if (devices == null) {
            val msg = if (btError != null) "Uniden unavailable while Bluetooth status is unavailable." else "Loading Uniden status…"
            val color = if (btError != null) pal.textSecondary else pal.textPrimary
            container.addView(BluetoothPairingUi.labelView(activity, pal, msg, 13.5f, color).apply { setPadding(0, dp(4), 0, dp(4)) })
            return
        }
        val st = status
        val displayError = actionError ?: pollError
        val statusText = st?.statusLine() ?: (displayError ?: "Loading Uniden status…")
        val statusColor = if (st == null && displayError != null) HudOverlay.COLOR_ACCENT_RED else pal.textPrimary
        container.addView(BluetoothPairingUi.labelView(activity, pal, statusText, 13.5f, statusColor).apply {
            setPadding(0, dp(4), 0, dp(4))
        })
        if (displayError != null && st != null) {
            container.addView(BluetoothPairingUi.labelView(activity, pal, displayError, 13f, HudOverlay.COLOR_ACCENT_RED))
        }
        if (st != null) renderConfigCard(st, devices, busy)
        renderLocks(busy)
    }

    private fun renderConfigCard(st: UnidenDetector.Status, devices: List<BluetoothDevices.Device>, busy: Boolean) {
        val cfg = st.config
        val enabled = cfg.optBoolean("enabled", false)
        val cfgAddr = cfg.optString("address", "")
        val model = cfg.optString("model", "R8")
        val autoMute = cfg.optBoolean("auto_mute", false)
        val detectorName = devices.firstOrNull { it.address.equals(cfgAddr, ignoreCase = true) }?.name
        val selectedLabel = when {
            cfgAddr.isEmpty() -> "Detector: None selected"
            detectorName != null -> "Detector: $detectorName ($cfgAddr)"
            else -> "Detector: $cfgAddr"
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = HudOverlay.makeCardBg(activity, pal.cardBg, 12, pal.border, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, dp(4), 0, dp(8))
            }
        }
        card.addView(BluetoothPairingUi.labelView(activity, pal, selectedLabel, 13f, pal.textSecondary))

        val row1 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        val pickBtn = M3Sheet.tonalButton(activity, pal, "Select detector") { showDetectorPicker(devices, cfgAddr, model) }
        val enableBtn = M3Sheet.primaryButton(activity, pal, if (enabled) "Disable" else "Enable") {
            applyConfigEdits(mapOf("enabled" to !enabled))
        }
        BluetoothPairingUi.setBtnEnabled(pickBtn, !busy); BluetoothPairingUi.setBtnEnabled(enableBtn, !busy)
        row1.addView(pickBtn); row1.addView(BluetoothPairingUi.spacer(activity, dp(8))); row1.addView(enableBtn)
        card.addView(row1)

        val row2 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        val modelBtn = M3Sheet.tonalButton(activity, pal, "Model: $model") {
            applyConfigEdits(mapOf("model" to if (model == "R8") "R4" else "R8"))
        }
        val autoMuteBtn = M3Sheet.tonalButton(activity, pal, if (autoMute) "Auto-mute: ON" else "Auto-mute: OFF") {
            applyConfigEdits(mapOf("auto_mute" to !autoMute))
        }
        BluetoothPairingUi.setBtnEnabled(modelBtn, !busy); BluetoothPairingUi.setBtnEnabled(autoMuteBtn, !busy)
        row2.addView(modelBtn); row2.addView(BluetoothPairingUi.spacer(activity, dp(8))); row2.addView(autoMuteBtn)
        card.addView(row2)

        if (st.alerts.length() > 0) {
            card.addView(BluetoothPairingUi.labelView(
                activity, pal, "Alert: ${UnidenDetector.formatAlertsSummary(st.alerts)}", 13.5f, pal.accentAmber, bold = true
            ).apply { setPadding(0, dp(10), 0, dp(4)) })
            val canAlertAction = !busy && st.observedAt != null && BluetoothDevices.isValidMac(cfgAddr)
            val alertRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val muteBtn = M3Sheet.primaryButton(activity, pal, "Mute") {
                val obs = st.observedAt ?: return@primaryButton
                runAction(UnidenDetector.mutePayload(cfgAddr, obs, st.alerts)) { }
            }
            val lockBtn = M3Sheet.tonalButton(activity, pal, "Lock out") {
                val obs = st.observedAt ?: return@tonalButton
                runAction(UnidenDetector.lockPayload(cfgAddr, obs, st.alerts)) { refreshLocks() }
            }
            BluetoothPairingUi.setBtnEnabled(muteBtn, canAlertAction); BluetoothPairingUi.setBtnEnabled(lockBtn, canAlertAction)
            alertRow.addView(muteBtn); alertRow.addView(BluetoothPairingUi.spacer(activity, dp(8))); alertRow.addView(lockBtn)
            card.addView(alertRow)
        }
        container.addView(card)
    }

    private fun renderLocks(busy: Boolean) {
        val listing = locks
        val lockCountText = if (listing == null) "Lockouts" else buildString {
            append("Lockouts (${listing.locks.size})")
            if (listing.candidates > 0) append(" · ${listing.candidates} candidates")
            if (listing.learning.isNotEmpty()) append(" · ${listing.learning.size} learning")
        }
        val locksHeader = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        locksHeader.addView(BluetoothPairingUi.labelView(activity, pal, lockCountText, 13.5f, pal.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val refreshLocksBtn = M3Sheet.tonalButton(activity, pal, "Refresh") { refreshLocks() }
        BluetoothPairingUi.setBtnEnabled(refreshLocksBtn, !busy && !locksInFlight)
        locksHeader.addView(refreshLocksBtn)
        container.addView(locksHeader)

        if (locksError != null) {
            container.addView(BluetoothPairingUi.labelView(activity, pal, locksError!!, 13f, HudOverlay.COLOR_ACCENT_RED))
        }
        if (listing != null && listing.locks.isEmpty()) {
            container.addView(BluetoothPairingUi.labelView(activity, pal, "No lockouts saved", 12.5f, pal.textSecondary))
        }
        for (lock in listing?.locks.orEmpty()) {
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
            row.addView(BluetoothPairingUi.labelView(activity, pal, lock.summary, 13f, pal.textPrimary).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val unlockBtn = M3Sheet.dangerButton(activity, pal, "Unlock") { confirmUnlock(lock) }
            BluetoothPairingUi.setBtnEnabled(unlockBtn, !busy && !locksInFlight)
            row.addView(unlockBtn)
            container.addView(row)
        }
    }

    private fun showDetectorPicker(devices: List<BluetoothDevices.Device>, currentAddr: String, currentModel: String) {
        val candidates = UnidenDetector.detectorDevices(devices)
        val (d, body, pickerPal) = M3Sheet.create(activity, "Select Uniden detector", "Paired Uniden R8/R4 devices")
        if (candidates.isEmpty()) {
            body.addView(BluetoothPairingUi.labelView(activity, pickerPal, "No paired Uniden R8/R4 device found. Pair one above first.", 14f, pickerPal.textSecondary))
            body.addView(M3Sheet.buttonRow(activity, M3Sheet.primaryButton(activity, pickerPal, "Done") { d.dismiss() }))
        } else {
            for (dev in candidates) {
                val btn = M3Sheet.tonalButton(activity, pickerPal, "${dev.name} (${dev.address})") {
                    d.dismiss()
                    val inferred = UnidenDetector.inferModel(dev.name) ?: currentModel
                    applyConfigEdits(mapOf("address" to dev.address, "model" to inferred))
                }
                btn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(0, dp(4), 0, dp(4))
                }
                body.addView(btn)
            }
            if (currentAddr.isNotEmpty()) {
                val clearBtn = M3Sheet.dangerButton(activity, pickerPal, "Clear detector") {
                    d.dismiss()
                    applyConfigEdits(mapOf("address" to "", "enabled" to false))
                }
                body.addView(M3Sheet.buttonRow(activity, clearBtn, M3Sheet.tonalButton(activity, pickerPal, "Cancel") { d.dismiss() }))
            }
        }
        DialogRegistry.show(d)
    }

    private fun confirmUnlock(lock: UnidenDetector.Lockout) {
        val (d, body, confirmPal) = M3Sheet.create(activity, "Remove lockout?")
        body.addView(BluetoothPairingUi.labelView(activity, confirmPal, "Unlock ${lock.summary}?", 14f, confirmPal.textPrimary))
        body.addView(M3Sheet.buttonRow(
            activity,
            M3Sheet.tonalButton(activity, confirmPal, "Cancel") { d.dismiss() },
            M3Sheet.dangerButton(activity, confirmPal, "Unlock") {
                d.dismiss()
                runAction(UnidenDetector.unlockPayload(lock.id)) { json ->
                    val fresh = UnidenDetector.parseLocks(json)
                    if (fresh != null) { locks = fresh; locksError = null }
                    else locksError = "Lockouts response was invalid."
                }
            }
        ))
        DialogRegistry.show(d)
    }
}
