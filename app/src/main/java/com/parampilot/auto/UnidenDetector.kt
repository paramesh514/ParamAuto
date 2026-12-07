package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure layer-2 model, config normalizer, and payload builder for
 * Uniden R8/R4 radar detector integration over Bluetooth (gap #24).
 *
 * Contract pinned from StarPilot server source (SPEC.md):
 * - POST /api/bluetooth/uniden {operation: status|configure|mute|lock|locks|unlock}
 */
object UnidenDetector {

    const val PATH = "/api/bluetooth/uniden"
    val VALID_MODELS = setOf("R8", "R4")

    val DETECTOR_NAME_REGEX = Regex(
        "(?:^|[^a-z0-9])r[48]w?(?=$|[^a-z0-9])",
        RegexOption.IGNORE_CASE
    )

    val CONNECTION_STATE_LABELS: Map<String, String> = mapOf(
        "radio_off" to "Bluetooth radio is off",
        "detector_pairing_required" to "Detector pairing required",
        "session_expired" to "Bluetooth session expired",
        "busy" to "Bluetooth is busy",
        "reconnecting" to "Reconnecting to detector…",
        "unavailable" to "Detector unavailable"
    )

    val DEFAULT_CONFIG_KEYS: Set<String> = setOf(
        "enabled", "address", "model", "auto_mute",
        "hide_filtered", "hide_below_limit", "hide_q_ride", "hide_mute_memory",
        "frequency_rules", "quiet_ride", "quiet_margin", "quiet_bands",
        "auto_learn", "learn_bands", "border_bands", "border_colors",
        "border_edge", "border_muted_percent", "timed_mute",
        "timed_mute_seconds", "timed_mute_strength", "timed_mute_bands",
        "timed_mute_settings"
    )

    /** Fresh deep copy of the server's pinned DEFAULT_CONFIG. */
    fun defaultConfigJson(): JSONObject = JSONObject().apply {
        put("enabled", false); put("address", ""); put("model", "R8"); put("auto_mute", false)
        put("hide_filtered", false); put("hide_below_limit", false)
        put("hide_q_ride", false); put("hide_mute_memory", false)
        put("frequency_rules", JSONArray())
        put("quiet_ride", false); put("quiet_margin", 0)
        put("quiet_bands", JSONArray().apply { put("X"); put("K") })
        put("auto_learn", false)
        put("learn_bands", JSONArray().apply { put("X"); put("K") })
        put("border_bands", JSONArray().apply { put("KA"); put("LASER") })
        put("border_colors", JSONObject().put("KA", "coral").put("K", "amber").put("LASER", "coral"))
        put("border_edge", JSONObject().apply {
            put("line", true); put("dashes", true)
            put("glow", false); put("veil", false); put("chevrons", true)
        })
        put("border_muted_percent", 50)
        put("timed_mute", false); put("timed_mute_seconds", 5); put("timed_mute_strength", 6)
        put("timed_mute_bands", JSONArray().apply { put("X"); put("K"); put("KA") })
        put("timed_mute_settings", JSONObject())
    }

    data class StatusContext(
        val lat: Double, val lon: Double, val heading: Double?,
        val speed: Double, val limit: Double?, val at: Double
    ) {
        fun toJson(): JSONObject {
            require(lat in -90.0..90.0 && lon in -180.0..180.0) { "Invalid coordinates" }
            require(speed in 0.0..120.0) { "Invalid speed" }
            require(at in 0.0..1e12) { "Invalid timestamp" }
            require(heading == null || heading in 0.0..360.0) { "Invalid heading" }
            require(limit == null || limit in 0.0..120.0) { "Invalid limit" }
            return JSONObject().apply {
                put("lat", lat); put("lon", lon)
                put("heading", heading ?: JSONObject.NULL)
                put("speed", speed)
                put("limit", limit ?: JSONObject.NULL)
                put("at", at)
            }
        }
    }

    data class Status(
        val config: JSONObject,
        val connected: Boolean,
        val alerts: JSONArray,
        val observedAt: Number?,
        val connectionState: String?,
        val error: String?
    ) {
        fun statusLine(): String = when {
            !config.optBoolean("enabled", false) -> "Disabled"
            connected -> "Connected (${config.optString("model", "R8")})"
            !connectionState.isNullOrBlank() -> connectionStateLabel(connectionState) ?: connectionState
            !error.isNullOrBlank() -> error
            else -> "Disconnected"
        }
    }

    data class Lockout(val id: String, val band: String?, val frequency: String?, val summary: String, val raw: JSONObject)
    data class LearningRow(val id: String, val band: String, val frequency: String, val count: Int, val need: Int, val misses: Int)
    data class LocksListing(val locks: List<Lockout>, val candidates: Int, val learning: List<LearningRow>, val metric: Boolean)

    fun isDetectorName(name: String?): Boolean = name != null && DETECTOR_NAME_REGEX.containsMatchIn(name)

    fun detectorDevices(devices: List<BluetoothDevices.Device>): List<BluetoothDevices.Device> =
        devices.filter { it.paired && isDetectorName(it.name) }

    fun inferModel(name: String?): String? {
        val m = name?.let { DETECTOR_NAME_REGEX.find(it)?.value } ?: return null
        return when {
            m.contains('4', ignoreCase = true) -> "R4"
            m.contains('8', ignoreCase = true) -> "R8"
            else -> null
        }
    }

    fun connectionStateLabel(state: String?): String? =
        if (state == null) null else CONNECTION_STATE_LABELS[state]

    /** Normalizes a Uniden config against DEFAULT_CONFIG_KEYS; rejects unknown keys. */
    fun normalizeConfig(raw: JSONObject?): JSONObject? {
        if (raw == null) return null
        val keys = raw.keys()
        while (keys.hasNext()) {
            if (keys.next() !in DEFAULT_CONFIG_KEYS) return null
        }
        val enabled = raw.opt("enabled") as? Boolean ?: return null
        val address = raw.opt("address") as? String ?: return null
        if (address.isNotEmpty() && !BluetoothDevices.isValidMac(address)) return null
        val model = raw.opt("model") as? String ?: return null
        if (model !in VALID_MODELS) return null

        val out = defaultConfigJson()
        val copyKeys = raw.keys()
        while (copyKeys.hasNext()) {
            val k = copyKeys.next()
            out.put(k, copyJsonValue(raw.opt(k)))
        }
        out.put("enabled", enabled).put("address", address).put("model", model)
        return out
    }

    /** Overlays [edits] onto server-returned [serverConfig]; rejects unknown keys. */
    fun mergeConfig(serverConfig: JSONObject?, edits: Map<String, Any?>): JSONObject? {
        if (serverConfig == null) return null
        for (k in edits.keys) {
            if (k !in DEFAULT_CONFIG_KEYS) return null
        }
        val base = normalizeConfig(serverConfig) ?: return null
        for ((k, v) in edits) base.put(k, copyJsonValue(v))
        return normalizeConfig(base)
    }

    fun parseStatus(json: JSONObject?): Status? {
        if (json == null) return null
        val config = normalizeConfig(json.opt("config") as? JSONObject) ?: return null
        val connected = json.opt("connected") as? Boolean ?: return null
        val alertsRaw = json.opt("alerts") as? JSONArray ?: return null
        val observedAt = (json.opt("observed_at") as? Number)?.takeIf { isFinite(it) }
        val connState = (json.opt("connection_state") as? String)?.takeIf { it.isNotEmpty() }
        val error = (json.opt("error") as? String)?.takeIf { it.isNotEmpty() }
        return Status(config, connected, JSONArray(alertsRaw.toString()), observedAt, connState, error)
    }

    fun parseLocks(json: JSONObject?): LocksListing? {
        if (json == null) return null
        val locksArr = json.opt("locks") as? JSONArray ?: return null
        val metric = json.opt("metric") as? Boolean ?: false
        val candidates = (json.opt("candidates") as? Number)?.toInt() ?: 0
        val locks = ArrayList<Lockout>(locksArr.length())
        for (i in 0 until locksArr.length()) {
            val obj = locksArr.opt(i) as? JSONObject ?: return null
            val id = obj.opt("id")?.takeIf { it !== JSONObject.NULL }?.toString()?.takeIf { it.isNotEmpty() } ?: return null
            val band = (obj.opt("band") as? String)?.takeIf { it.isNotEmpty() }
            val freq = obj.opt("frequency")?.takeIf { it !== JSONObject.NULL }?.toString()?.takeIf { it.isNotEmpty() }
            val summary = listOfNotNull(band, freq).joinToString(" · ").ifEmpty { id }
            locks.add(Lockout(id, band, freq, summary, JSONObject(obj.toString())))
        }
        val learning = ArrayList<LearningRow>()
        val learnArr = json.opt("learning") as? JSONArray
        if (learnArr != null) {
            for (i in 0 until learnArr.length()) {
                val obj = learnArr.opt(i) as? JSONObject ?: continue
                val id = obj.opt("id")?.takeIf { it !== JSONObject.NULL }?.toString().orEmpty()
                if (id.isEmpty()) continue
                learning.add(
                    LearningRow(
                        id = id,
                        band = (obj.opt("band") as? String).orEmpty(),
                        frequency = obj.opt("frequency")?.takeIf { it !== JSONObject.NULL }?.toString().orEmpty(),
                        count = (obj.opt("count") as? Number)?.toInt() ?: 0,
                        need = (obj.opt("need") as? Number)?.toInt() ?: 0,
                        misses = (obj.opt("misses") as? Number)?.toInt() ?: 0
                    )
                )
            }
        }
        return LocksListing(locks, candidates, learning, metric)
    }

    fun formatAlertsSummary(alerts: JSONArray): String {
        if (alerts.length() == 0) return ""
        val parts = ArrayList<String>(alerts.length())
        for (i in 0 until alerts.length()) {
            val a = alerts.optJSONObject(i)
            if (a == null) {
                parts.add(alerts.opt(i)?.toString().orEmpty())
                continue
            }
            val band = (a.opt("band") as? String)?.takeIf { it.isNotEmpty() }
            val freq = a.opt("frequency")?.takeIf { it !== JSONObject.NULL }?.toString()?.takeIf { it.isNotEmpty() }
            val strength = (a.opt("strength") as? Number)?.toInt()?.let { "S$it" }
            val muted = if (a.optBoolean("muted", false)) "muted" else null
            parts.add(listOfNotNull(band, freq, strength, muted).joinToString(" ").ifEmpty { "Active alert" })
        }
        return parts.joinToString(" · ")
    }

    fun statusPayload(context: StatusContext? = null): JSONObject = JSONObject().apply {
        put("operation", "status")
        if (context != null) put("context", context.toJson())
    }

    fun configurePayload(config: JSONObject): JSONObject {
        val normalized = normalizeConfig(config) ?: throw IllegalArgumentException("Invalid Uniden config")
        return JSONObject().put("operation", "configure").put("config", normalized)
    }

    fun mutePayload(address: String, observedAt: Number, alerts: JSONArray): JSONObject =
        alertActionPayload("mute", address, observedAt, alerts)

    fun lockPayload(address: String, observedAt: Number, alerts: JSONArray): JSONObject =
        alertActionPayload("lock", address, observedAt, alerts)

    private fun alertActionPayload(operation: String, address: String, observedAt: Number, alerts: JSONArray): JSONObject {
        val trimmed = address.trim()
        require(BluetoothDevices.isValidMac(trimmed)) { "Invalid detector MAC: $address" }
        return JSONObject()
            .put("operation", operation)
            .put("address", trimmed)
            .put("observed_at", observedAt)
            .put("alerts", JSONArray(alerts.toString()))
    }

    fun locksPayload(): JSONObject = JSONObject().put("operation", "locks")

    fun unlockPayload(id: String): JSONObject {
        require(id.isNotEmpty()) { "Invalid lockout id" }
        return JSONObject().put("operation", "unlock").put("id", id)
    }

    private fun copyJsonValue(value: Any?): Any? = when (value) {
        is JSONObject -> JSONObject(value.toString())
        is JSONArray -> JSONArray(value.toString())
        null -> JSONObject.NULL
        else -> value
    }

    private fun isFinite(v: Number): Boolean = when (v) {
        is Double -> v.isFinite()
        is Float -> v.isFinite()
        else -> true
    }
}
