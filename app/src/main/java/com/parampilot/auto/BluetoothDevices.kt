package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure layer-2 model, validator, and payload builder for Galaxy
 * Bluetooth device management (gap #24).
 *
 * Contract pinned from StarPilot server source (SPEC.md):
 * - GET /api/bluetooth/status
 * - POST /api/bluetooth/action
 *
 * Never includes accept_pair: that operation opens the BLE-bridge
 * claim window owned by [LanPairing] and must not be called here.
 */
object BluetoothDevices {

    const val STATUS_PATH = "/api/bluetooth/status"
    const val ACTION_PATH = "/api/bluetooth/action"
    const val MAX_DEVICES = 64
    const val MAX_NAME_LEN = 80
    const val MAX_PROMPT_VALUE_LEN = 16
    const val MAX_CLAIM_LEFT = 600

    private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
    private val MAC_OR_SEP_REGEX = Regex("^([0-9A-Fa-f]{2}[:_-]){5}[0-9A-Fa-f]{2}$")
    private val HEX_ONLY_NAME_REGEX = Regex("^(?:0[xX])?[0-9A-Fa-f]{6,}$")
    private val PROMPT_ID_REGEX = Regex("^[0-9a-f]{32}$")
    private val PIN_REGEX = Regex("^[\\x20-\\x7E]{1,16}$")
    private val PASSKEY_REGEX = Regex("^\\d{1,6}$")

    val VALID_ERROR_CODES = setOf(
        "radio_unavailable", "adapter_unavailable",
        "service_unavailable", "radio_preference_unavailable"
    )
    val VALID_PAIRING_STATES = setOf("pairing", "paired", "failed", "canceled")
    val VALID_PROMPT_KINDS = setOf(
        "pin", "passkey", "confirmation", "authorization", "display_pin", "display_passkey"
    )

    val ERROR_MESSAGES: Map<String, String> = mapOf(
        "busy" to "Another Bluetooth operation is already in progress.",
        "park_required" to "Park the car before changing Bluetooth power or pairing.",
        "projection_active" to "StarPort is using this device.",
        "session_expired" to "Your Bluetooth pairing session expired. Try again.",
        "changed" to "The pairing prompt changed. Check the current prompt and try again.",
        "unreachable" to "Couldn't reach that Bluetooth device.",
        "service_unavailable" to "Bluetooth service is unavailable.",
        "adapter_unavailable" to "Bluetooth adapter is unavailable.",
        "radio_unavailable" to "Bluetooth radio is unavailable.",
        "radio_preference_unavailable" to "Bluetooth radio preference is unavailable.",
        "unavailable" to "Bluetooth is unavailable."
    )

    data class Claim(val open: Boolean, val left: Int, val claimed: String, val paired: Boolean)
    data class PairingPrompt(val id: String, val kind: String, val value: String, val displayOnly: Boolean)
    data class Pairing(val address: String, val name: String?, val state: String, val prompt: PairingPrompt?, val incoming: Boolean)
    data class Device(val address: String, val name: String, val paired: Boolean, val connected: Boolean, val trusted: Boolean)
    data class Status(
        val version: Int,
        val available: Boolean,
        val parked: Boolean,
        val powered: Boolean,
        val discovering: Boolean,
        val errorCode: String?,
        val adapterAddress: String?,
        val adapterName: String?,
        val claim: Claim?,
        val pairing: Pairing?,
        val devices: List<Device>
    )

    fun isValidMac(address: String?): Boolean = address != null && MAC_REGEX.matches(address)

    /** Portal's hasBluetoothName rule: hides blank names and MAC/hex-only names. */
    fun hasBluetoothName(name: String?): Boolean {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        if (MAC_OR_SEP_REGEX.matches(trimmed)) return false
        if (HEX_ONLY_NAME_REGEX.matches(trimmed)) return false
        return true
    }

    /** Appends newly seen device addresses while preserving prior first-seen order. */
    fun mergeSeenOrder(current: List<String>, devices: List<Device>): List<String> {
        if (devices.isEmpty()) return current
        val out = current.toMutableList()
        val seen = current.toMutableSet()
        for (device in devices) {
            val key = device.address.uppercase()
            if (seen.add(key)) out.add(key)
        }
        return out
    }

    /** Hides unnamed rows, puts paired devices first, and preserves first-seen order. */
    fun orderDevices(devices: List<Device>, seenOrder: List<String> = emptyList()): List<Device> {
        val order = mergeSeenOrder(seenOrder, devices)
        val rank = HashMap<String, Int>(order.size)
        for (i in order.indices) rank[order[i]] = i
        return devices
            .filter { hasBluetoothName(it.name) }
            .sortedWith(compareBy<Device>({ !it.paired }, { rank[it.address.uppercase()] ?: Int.MAX_VALUE }))
    }

    /** Parses and validates GET /api/bluetooth/status mirroring validBluetoothStatus. */
    fun parseStatus(json: JSONObject?): Status? {
        if (json == null) return null
        if (strictInt(json, "version") != 1) return null
        val available = strictBool(json, "available") ?: return null
        val parked = strictBool(json, "parked") ?: return null
        val powered = strictBool(json, "powered") ?: return null
        val discovering = strictBool(json, "discovering") ?: return null

        val errorCode = (optionalString(json, "errorCode", MAX_NAME_LEN) ?: return null).value
        if (errorCode != null && errorCode !in VALID_ERROR_CODES) return null
        val adapterAddress = (optionalString(json, "adapterAddress", MAX_NAME_LEN) ?: return null).value
        val adapterName = (optionalString(json, "adapterName", MAX_NAME_LEN) ?: return null).value
        val claim = parseClaim(json) ?: return null
        val pairing = parsePairing(json) ?: return null
        val devices = parseDevices(json) ?: return null

        return Status(
            version = 1, available = available, parked = parked,
            powered = powered, discovering = discovering, errorCode = errorCode,
            adapterAddress = adapterAddress, adapterName = adapterName,
            claim = claim.value, pairing = pairing.value, devices = devices
        )
    }

    private class Opt<T>(val value: T?)

    private fun parseClaim(json: JSONObject): Opt<Claim>? {
        if (!json.has("claim") || json.isNull("claim")) return Opt(null)
        val obj = json.opt("claim") as? JSONObject ?: return null
        val open = strictBool(obj, "open") ?: return null
        val left = strictInt(obj, "left") ?: return null
        if (left !in 0..MAX_CLAIM_LEFT) return null
        val claimed = strictString(obj, "claimed", MAX_NAME_LEN) ?: return null
        val paired = strictBool(obj, "paired") ?: return null
        return Opt(Claim(open, left, claimed, paired))
    }

    private fun parsePairing(json: JSONObject): Opt<Pairing>? {
        if (!json.has("pairing") || json.isNull("pairing")) return Opt(null)
        val obj = json.opt("pairing") as? JSONObject ?: return null
        val address = strictString(obj, "address", MAX_NAME_LEN) ?: return null
        if (address.isNotEmpty() && !isValidMac(address)) return null
        val name = (optionalString(obj, "name", MAX_NAME_LEN) ?: return null).value
        val state = strictString(obj, "state", MAX_NAME_LEN) ?: return null
        if (state !in VALID_PAIRING_STATES) return null
        val prompt = parsePrompt(obj) ?: return null
        val incoming = if (!obj.has("incoming") || obj.isNull("incoming")) false
        else (strictBool(obj, "incoming") ?: return null)
        return Opt(Pairing(address, name, state, prompt.value, incoming))
    }

    private fun parsePrompt(pairingObj: JSONObject): Opt<PairingPrompt>? {
        if (!pairingObj.has("prompt") || pairingObj.isNull("prompt")) return Opt(null)
        val obj = pairingObj.opt("prompt") as? JSONObject ?: return null
        val id = strictString(obj, "id", 32) ?: return null
        if (!PROMPT_ID_REGEX.matches(id)) return null
        val kind = strictString(obj, "kind", 32) ?: return null
        if (kind !in VALID_PROMPT_KINDS) return null
        val value = strictString(obj, "value", MAX_PROMPT_VALUE_LEN) ?: return null
        val displayOnly = strictBool(obj, "displayOnly") ?: return null
        return Opt(PairingPrompt(id, kind, value, displayOnly))
    }

    private fun parseDevices(json: JSONObject): List<Device>? {
        val arr = json.opt("devices") as? JSONArray ?: return null
        if (arr.length() > MAX_DEVICES) return null
        val out = ArrayList<Device>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.opt(i) as? JSONObject ?: return null
            val address = strictString(obj, "address", 32) ?: return null
            if (!isValidMac(address)) return null
            val name = strictString(obj, "name", MAX_NAME_LEN) ?: return null
            val paired = strictBool(obj, "paired") ?: return null
            val connected = strictBool(obj, "connected") ?: return null
            val trusted = strictBool(obj, "trusted") ?: return null
            out.add(Device(address, name, paired, connected, trusted))
        }
        return out
    }

    /** Validates user input for pin/passkey prompts; returns null if valid. */
    fun validatePairingInput(kind: String, input: String): String? = when (kind) {
        "pin" -> if (PIN_REGEX.matches(input)) null else "PIN must be 1–16 printable ASCII characters."
        "passkey" -> if (PASSKEY_REGEX.matches(input)) null else "Passkey must be 1–6 digits."
        else -> null
    }

    fun powerPayload(enabled: Boolean): JSONObject =
        JSONObject().put("operation", "power").put("enabled", enabled)

    fun scanPayload(): JSONObject = JSONObject().put("operation", "scan")

    fun stopScanPayload(): JSONObject = JSONObject().put("operation", "stop_scan")

    fun connectPayload(address: String): JSONObject = addressPayload("connect", address)

    fun disconnectPayload(address: String): JSONObject = addressPayload("disconnect", address)

    fun forgetPayload(address: String): JSONObject = addressPayload("forget", address)

    fun pairPayload(address: String): JSONObject = addressPayload("pair", address)

    private fun addressPayload(operation: String, address: String): JSONObject {
        val trimmed = address.trim()
        require(isValidMac(trimmed)) { "Invalid Bluetooth MAC address: $address" }
        return JSONObject().put("operation", operation).put("address", trimmed)
    }

    fun pairingResponsePayload(promptId: String, accepted: Boolean, value: String? = null): JSONObject {
        require(PROMPT_ID_REGEX.matches(promptId)) { "Invalid promptId" }
        return JSONObject().apply {
            put("operation", "pairing_response")
            put("promptId", promptId)
            put("accepted", accepted)
            if (value != null) {
                require(value.length <= MAX_PROMPT_VALUE_LEN) { "Pairing value exceeds $MAX_PROMPT_VALUE_LEN characters" }
                put("value", value)
            }
        }
    }

    fun cancelPairPayload(): JSONObject = JSONObject().put("operation", "cancel_pair")

    /** Server error text wins verbatim; falls back to the portal code map. */
    fun errorMessage(code: String?, serverError: String?): String? = when {
        !serverError.isNullOrBlank() -> serverError
        !code.isNullOrBlank() -> ERROR_MESSAGES[code] ?: code
        else -> null
    }

    fun describeHttpError(httpCode: Int, json: JSONObject?): String {
        val serverErr = (json?.opt("error") as? String)?.takeIf { it.isNotBlank() }
        val code = (json?.opt("code") as? String)?.takeIf { it.isNotBlank() }
        return errorMessage(code, serverErr) ?: when (httpCode) {
            401 -> "Sign in to Galaxy"
            503 -> "Bluetooth is unavailable"
            -3 -> "Outcome unknown"
            -1 -> "Couldn't reach the comma"
            else -> "HTTP $httpCode"
        }
    }

    private fun strictBool(obj: JSONObject, key: String): Boolean? = obj.opt(key) as? Boolean

    private fun strictInt(obj: JSONObject, key: String): Int? {
        val v = obj.opt(key)
        if (v !is Int && v !is Long) return null
        val l = (v as Number).toLong()
        return if (l in Int.MIN_VALUE..Int.MAX_VALUE) l.toInt() else null
    }

    private fun strictString(obj: JSONObject, key: String, maxLen: Int): String? {
        val v = obj.opt(key) as? String ?: return null
        return if (v.length <= maxLen) v else null
    }

    private fun optionalString(obj: JSONObject, key: String, maxLen: Int): Opt<String>? {
        if (!obj.has(key) || obj.isNull(key)) return Opt(null)
        return Opt(strictString(obj, key, maxLen) ?: return null)
    }
}
