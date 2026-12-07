package com.parampilot.auto

import android.app.Activity
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Pairing prompt card and shared view helpers for [BluetoothDevicesDialog].
 */
internal class BluetoothPairingUi(
    private val activity: Activity,
    private val pal: M3Sheet.Palette,
    private val container: LinearLayout
) {
    private val den = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * den).roundToInt()

    private var renderedKey: String? = null
    private var renderedPromptId: String? = null
    private var promptDraft: String = ""
    private val actionButtons = mutableListOf<TextView>()

    fun render(
        pairing: BluetoothDevices.Pairing?,
        actionInFlight: Boolean,
        currentPromptId: () -> String?,
        onValidationOrChangeError: (String) -> Unit,
        onAction: (JSONObject) -> Unit
    ) {
        val newPromptId = pairing?.prompt?.id
        val newKey = if (pairing == null) null else "${pairing.state}:${newPromptId.orEmpty()}:${pairing.prompt?.value.orEmpty()}"
        if (renderedPromptId != null && pairing?.state == "pairing" && renderedPromptId != newPromptId) {
            // Update tracked prompt id before firing callback so re-entrant renders cannot loop.
            renderedPromptId = newPromptId
            promptDraft = ""
            onValidationOrChangeError("The pairing prompt changed.")
        }
        if (newKey == renderedKey && pairing?.state == "pairing") {
            for (btn in actionButtons) setBtnEnabled(btn, !actionInFlight)
            return
        }
        renderedKey = newKey
        renderedPromptId = if (pairing?.state == "pairing") newPromptId else null
        container.removeAllViews()
        actionButtons.clear()
        if (pairing == null) {
            promptDraft = ""
            return
        }
        if (pairing.state != "pairing") promptDraft = ""

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = HudOverlay.makeCardBg(activity, pal.cardBg, 14, pal.border, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(6), 0, dp(6)) }
        }
        val title = listOfNotNull(
            pairing.name?.takeIf { it.isNotEmpty() },
            pairing.address.takeIf { it.isNotEmpty() }
        ).joinToString(" · ").ifEmpty { "Bluetooth pairing" }
        card.addView(labelView(activity, pal, "$title — ${pairing.state}", 14f, pal.textPrimary, bold = true))

        val prompt = pairing.prompt
        if (pairing.state == "pairing" && prompt != null) {
            renderPrompt(card, prompt, currentPromptId, onValidationOrChangeError, onAction)
        } else if (pairing.state == "pairing") {
            val cancel = M3Sheet.dangerButton(activity, pal, "Cancel pairing") {
                onAction(BluetoothDevices.cancelPairPayload())
            }
            actionButtons.add(cancel)
            card.addView(M3Sheet.buttonRow(activity, cancel))
        }
        for (btn in actionButtons) setBtnEnabled(btn, !actionInFlight)
        container.addView(card)
    }

    private fun renderPrompt(
        card: LinearLayout,
        prompt: BluetoothDevices.PairingPrompt,
        currentPromptId: () -> String?,
        onError: (String) -> Unit,
        onAction: (JSONObject) -> Unit
    ) {
        var inputBox: EditText? = null
        when (prompt.kind) {
            "pin", "passkey" -> {
                val hintLabel = if (prompt.kind == "pin") "Enter PIN (1–16 printable ASCII)" else "Enter passkey (1–6 digits)"
                card.addView(labelView(activity, pal, hintLabel, 13f, pal.textSecondary))
                inputBox = EditText(activity).apply {
                    setText(promptDraft)
                    hint = if (prompt.kind == "pin") "PIN" else "Passkey"
                    setHintTextColor(pal.textSecondary)
                    setTextColor(pal.textPrimary)
                    background = HudOverlay.makeCardBg(activity, pal.inputBg, 10, pal.border, 1)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    inputType = if (prompt.kind == "passkey") InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT
                    setSingleLine(true)
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                        override fun afterTextChanged(s: Editable?) { promptDraft = s?.toString().orEmpty() }
                    })
                }
                card.addView(inputBox)
            }
            "confirmation", "authorization" -> {
                val msg = if (prompt.value.isNotEmpty()) "Confirm code: ${prompt.value}" else "Accept pairing request?"
                card.addView(labelView(activity, pal, msg, 14f, pal.accentBlue, bold = true))
            }
            "display_pin", "display_passkey" -> {
                card.addView(labelView(activity, pal, "Enter this code on the device: ${prompt.value}", 14f, pal.accentBlue, bold = true))
            }
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, dp(8), 0, 0)
        }
        if (!prompt.displayOnly && prompt.kind != "display_pin" && prompt.kind != "display_passkey") {
            val decline = M3Sheet.tonalButton(activity, pal, "Decline") {
                if (currentPromptId() != prompt.id) {
                    onError("The pairing prompt changed before your response was sent.")
                } else {
                    promptDraft = ""
                    onAction(BluetoothDevices.pairingResponsePayload(prompt.id, false))
                }
            }
            val acceptLabel = if (prompt.kind == "pin" || prompt.kind == "passkey") "Submit" else "Accept"
            val accept = M3Sheet.primaryButton(activity, pal, acceptLabel) {
                if (currentPromptId() != prompt.id) {
                    onError("The pairing prompt changed before your response was sent.")
                    return@primaryButton
                }
                val value = inputBox?.text?.toString()
                if (value != null) {
                    val err = BluetoothDevices.validatePairingInput(prompt.kind, value)
                    if (err != null) {
                        onError(err); return@primaryButton
                    }
                }
                promptDraft = ""
                onAction(BluetoothDevices.pairingResponsePayload(prompt.id, true, value))
            }
            actionButtons.add(decline); actionButtons.add(accept)
            row.addView(decline); row.addView(spacer(activity, dp(8))); row.addView(accept)
        }
        val cancel = M3Sheet.dangerButton(activity, pal, "Cancel") {
            onAction(BluetoothDevices.cancelPairPayload())
        }
        actionButtons.add(cancel)
        if (row.childCount > 0) row.addView(spacer(activity, dp(8)))
        row.addView(cancel)
        card.addView(row)
    }

    companion object {
        fun setBtnEnabled(btn: TextView, enabled: Boolean) {
            btn.isEnabled = enabled; btn.isClickable = enabled; btn.alpha = if (enabled) 1f else 0.4f
        }

        fun labelView(
            activity: Activity,
            pal: M3Sheet.Palette,
            text: String,
            sizeSp: Float,
            color: Int,
            bold: Boolean = false
        ): TextView = TextView(activity).apply {
            this.text = text; textSize = sizeSp
            typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            setTextColor(color)
        }

        fun spacer(activity: Activity, widthPx: Int): View =
            View(activity).apply { layoutParams = LinearLayout.LayoutParams(widthPx, 1) }
    }
}
