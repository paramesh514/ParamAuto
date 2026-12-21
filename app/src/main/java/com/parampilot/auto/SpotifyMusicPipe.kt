package com.parampilot.auto

import org.json.JSONObject

/**
 * Layer-2 facts behind the StarPort Music Pipe / Spotify audio
 * routing sheet (tracker idea #17, 2026-12-21). Contract verified
 * against StarPilot testing 10b4b464b (2026-12-20):
 * galaxy/spotify_setup.py + soloist/preferences.py + the Galaxy
 * web page (web/js/spotify.js), which this mirrors:
 *
 * - GET /api/spotify/setup -> {enabled, parked, keyPresent,
 *   audioReady, release{installed,expired,...}, preferences{...},
 *   devices[{address,name,connected,audioSink}], service, ...}.
 *   Needs a Galaxy session (401 otherwise).
 * - POST /api/spotify/enable {"enabled": bool} -> fresh setup.
 * - POST /api/spotify/preferences with a non-empty subset of the
 *   preference keys -> fresh setup. Changing the output (or its
 *   Bluetooth address) and changing the phone require Park /
 *   offroad on the comma; flipping the source alone does not.
 * - Output is "starport" (car speakers via StarPort/Android Auto),
 *   "bluetooth" + outputAddress (a paired device the comma flags
 *   audioSink), or "test" (silent). Source is "spotify" (Spotify
 *   Connect on the comma) or "phone" (phone music over Bluetooth
 *   through the comma — the Music Pipe).
 *
 * Installing Soloist and saving the Spotify API key stay in the
 * Galaxy web UI (file upload / secret entry); this sheet surfaces
 * the routing state and controls, and says plainly when setup is
 * incomplete instead of guessing.
 */
object SpotifyMusicPipe {

    const val SETUP_PATH = "/api/spotify/setup"
    const val ENABLE_PATH = "/api/spotify/enable"
    const val PREFERENCES_PATH = "/api/spotify/preferences"

    const val SOURCE_SPOTIFY = "spotify"
    const val SOURCE_PHONE = "phone"
    const val OUTPUT_STARPORT = "starport"
    const val OUTPUT_BLUETOOTH = "bluetooth"
    const val OUTPUT_TEST = "test"

    private val ADDRESS = Regex("^(?:[0-9A-F]{2}:){5}[0-9A-F]{2}$")

    /**
     * Null-safe text: org.json optString returns the literal
     * "null" for a JSON-null value (Python None), which must
     * never reach the UI or a comparison.
     */
    fun optText(json: JSONObject?, key: String): String =
        if (json == null || json.isNull(key)) ""
        else json.optString(key, "").trim()

    data class Device(
        val address: String,
        val name: String,
        val connected: Boolean,
        val audioSink: Boolean
    )

    data class Setup(
        val enabled: Boolean,
        val parked: Boolean,
        val keyPresent: Boolean,
        val audioReady: Boolean,
        val installed: Boolean,
        val releaseExpired: Boolean,
        val deviceName: String,
        val source: String,
        val output: String,
        val outputAddress: String,
        val outputName: String,
        val phoneAddress: String,
        val phoneName: String,
        val devices: List<Device>,
        val serviceState: String,
        val serviceMessage: String
    ) {
        val phoneSource: Boolean get() = source == SOURCE_PHONE

        /** An output the comma can actually play to is chosen. */
        val outputChosen: Boolean
            get() = output == OUTPUT_STARPORT || output == OUTPUT_TEST ||
                (output == OUTPUT_BLUETOOTH && ADDRESS.matches(outputAddress))

        /**
         * Why music cannot play yet, in the user's words, or null
         * when routing is complete. Mirrors the Galaxy page's
         * setupDone rule: phone source needs a phone + output;
         * Spotify source needs Soloist installed (unexpired), the
         * API key, and an output.
         */
        val setupBlocker: String?
            get() = when {
                !audioReady ->
                    "This comma build is missing Spotify's audio component"
                phoneSource && !ADDRESS.matches(phoneAddress) ->
                    "Choose your paired phone below"
                !phoneSource && !installed ->
                    "Install Spotify Soloist in Galaxy (Spotify page) to finish setup"
                !phoneSource && releaseExpired ->
                    "This Soloist build expired — install the newest one in Galaxy"
                !phoneSource && !keyPresent ->
                    "Add your Spotify API key in Galaxy (Spotify page) to finish setup"
                !outputChosen -> "Choose where music plays below"
                else -> null
            }
    }

    /**
     * Parse a setup answer, or null when it does not carry the
     * core shape (real booleans, a preferences object, a devices
     * array) — a changed/partial answer is never guessed into a
     * routing state (never invent data). Optional blocks
     * (release/service) degrade to "unknown", not invented.
     */
    fun parseSetup(json: JSONObject?): Setup? {
        if (json == null) return null
        val enabled = json.opt("enabled") as? Boolean ?: return null
        val parked = json.opt("parked") as? Boolean ?: return null
        val keyPresent = json.opt("keyPresent") as? Boolean ?: return null
        val audioReady = json.opt("audioReady") as? Boolean ?: return null
        val prefs = json.optJSONObject("preferences") ?: return null
        val devicesJson = json.optJSONArray("devices") ?: return null
        val devices = ArrayList<Device>(devicesJson.length())
        val seenAddresses = HashSet<String>()
        for (i in 0 until devicesJson.length()) {
            val d = devicesJson.optJSONObject(i) ?: continue
            val address = optText(d, "address").uppercase()
            if (!ADDRESS.matches(address)) continue
            if (!seenAddresses.add(address)) continue
            devices.add(
                Device(
                    address = address,
                    name = optText(d, "name").ifBlank { address },
                    connected = d.opt("connected") as? Boolean ?: false,
                    audioSink = d.opt("audioSink") as? Boolean ?: false
                )
            )
        }
        // An unrecognized source is a changed contract, never
        // guessed into "spotify".
        val source = optText(prefs, "source")
        if (source != SOURCE_SPOTIFY && source != SOURCE_PHONE) return null
        val release = json.optJSONObject("release")
        val service = json.optJSONObject("service")
        return Setup(
            enabled = enabled,
            parked = parked,
            keyPresent = keyPresent,
            audioReady = audioReady,
            installed = release?.opt("installed") as? Boolean ?: false,
            releaseExpired = release?.opt("expired") as? Boolean ?: false,
            deviceName = optText(prefs, "deviceName").ifBlank { "StarPilot" },
            source = source,
            output = optText(prefs, "output"),
            outputAddress = optText(prefs, "outputAddress").uppercase(),
            outputName = optText(prefs, "outputName"),
            phoneAddress = optText(prefs, "phoneAddress").uppercase(),
            phoneName = optText(prefs, "phoneName"),
            devices = devices,
            serviceState = optText(service, "state"),
            serviceMessage = optText(service, "message")
        )
    }

    /** One tappable output row: StarPort, a Bluetooth sink, or silent test. */
    data class OutputChoice(
        val output: String,
        val address: String,
        val label: String,
        val detail: String
    )

    /**
     * Output rows in Galaxy order: StarPort first, then paired
     * Bluetooth audio sinks (audioSink only — a paired phone or
     * headset that cannot receive music is not an output), then
     * the silent test sink. The currently chosen Bluetooth device
     * stays listed even if it dropped out of the paired list, so
     * the current state is always visible and re-tappable.
     */
    fun outputChoices(setup: Setup): List<OutputChoice> {
        val choices = mutableListOf(
            OutputChoice(
                OUTPUT_STARPORT, "",
                "Car speakers via StarPort",
                "Through Android Auto on the car display"
            )
        )
        val sinks = setup.devices.filter { it.audioSink }
        for (device in sinks) {
            choices.add(
                OutputChoice(
                    OUTPUT_BLUETOOTH, device.address, device.name,
                    if (device.connected) "Bluetooth · connected"
                    else "Bluetooth · not connected"
                )
            )
        }
        if (setup.output == OUTPUT_BLUETOOTH &&
            ADDRESS.matches(setup.outputAddress) &&
            sinks.none { it.address == setup.outputAddress }
        ) {
            choices.add(
                OutputChoice(
                    OUTPUT_BLUETOOTH, setup.outputAddress,
                    setup.outputName.ifBlank { setup.outputAddress },
                    if (setup.devices.any { it.address == setup.outputAddress }) {
                        "Bluetooth · currently chosen, not an audio output"
                    } else {
                        "Bluetooth · currently chosen, not in paired list"
                    }
                )
            )
        }
        choices.add(
            OutputChoice(
                OUTPUT_TEST, "",
                "Silent test (no speaker)", "Checks routing without sound"
            )
        )
        return choices
    }

    /**
     * Phone rows for phone source: every paired device (Galaxy
     * parity), plus the currently chosen phone even if it dropped
     * out of the paired list, so the configured phone is always
     * visible and checked.
     */
    fun phoneChoices(setup: Setup): List<Device> {
        if (!ADDRESS.matches(setup.phoneAddress) ||
            setup.devices.any { it.address == setup.phoneAddress }
        ) {
            return setup.devices
        }
        return setup.devices + Device(
            address = setup.phoneAddress,
            name = setup.phoneName.ifBlank { setup.phoneAddress },
            connected = false,
            audioSink = false
        )
    }

    fun hasAudioSink(setup: Setup): Boolean =
        setup.devices.any { it.audioSink }

    fun isCurrentOutput(setup: Setup, choice: OutputChoice): Boolean =
        setup.output == choice.output &&
            (choice.output != OUTPUT_BLUETOOTH ||
                setup.outputAddress == choice.address)

    /** Human label for where music plays now. */
    fun outputLabel(setup: Setup): String = when (setup.output) {
        OUTPUT_STARPORT -> "Car speakers via StarPort"
        OUTPUT_TEST -> "Silent test (no speaker)"
        OUTPUT_BLUETOOTH ->
            if (!ADDRESS.matches(setup.outputAddress)) "Not chosen"
            else setup.outputName
                .ifBlank { deviceNameFor(setup, setup.outputAddress) }
                .ifBlank { setup.outputAddress }
        else -> "Not chosen"
    }

    /** Friendly paired-device name for an address, if known. */
    private fun deviceNameFor(setup: Setup, address: String): String =
        setup.devices.firstOrNull { it.address == address }?.name.orEmpty()

    fun sourceLabel(setup: Setup): String =
        if (setup.phoneSource) {
            val phone =
                if (!ADDRESS.matches(setup.phoneAddress)) ""
                else setup.phoneName
                    .ifBlank { deviceNameFor(setup, setup.phoneAddress) }
                    .ifBlank { setup.phoneAddress }
            if (phone.isBlank()) "Phone over Bluetooth"
            else "Phone over Bluetooth ($phone)"
        } else {
            "Spotify Connect on the comma (${setup.deviceName})"
        }

    /**
     * One status line for the sheet header: off / setup blocker /
     * the service's own state word, plus source -> output so the
     * routing is readable at a glance.
     */
    fun statusLine(setup: Setup): String {
        val routing = "${sourceLabel(setup)} → ${outputLabel(setup)}"
        val blocker = setup.setupBlocker
        return when {
            !setup.enabled && blocker != null ->
                "Off · $blocker · $routing"
            !setup.enabled -> "Off · $routing"
            blocker != null -> "$blocker · $routing"
            setup.serviceState == "playing" -> "Playing · $routing"
            setup.serviceState == "ready" -> "Ready · $routing"
            setup.serviceState in TRANSIENT_STATES ->
                "${setup.serviceState.replaceFirstChar { it.uppercase() }}… · $routing"
            setup.serviceMessage.isNotBlank() ->
                "${setup.serviceMessage} · $routing"
            setup.serviceState.isNotBlank() ->
                "${setup.serviceState.replaceFirstChar { it.uppercase() }} · $routing"
            else -> "On · $routing"
        }
    }

    // --- Exact request bodies (server rejects unknown keys) ----

    fun enableBody(enabled: Boolean): JSONObject =
        JSONObject().put("enabled", enabled)

    fun sourceBody(source: String): JSONObject =
        JSONObject().put("source", source)

    fun outputBody(choice: OutputChoice): JSONObject =
        JSONObject()
            .put("output", choice.output)
            .put("outputAddress", choice.address.uppercase())

    fun phoneBody(address: String): JSONObject =
        JSONObject().put("phoneAddress", address.uppercase())

    /**
     * Output and phone changes are parked-only on the comma;
     * source flips and on/off are not. The sheet disables the
     * parked-only rows with this reason instead of sending a
     * request the comma will refuse.
     */
    fun parkedBlocker(setup: Setup): String? =
        if (setup.parked) null
        else "Put the car in Park or use offroad mode to change this"

    /**
     * A write whose outcome is not proven unexecuted must be
     * reconciled with a read before showing any state (same rule
     * as cabin white balance): ambiguous (-3), 5xx, or a 2xx with
     * no parseable setup may all have applied. Definite refusals
     * (400/401/403/404/405/409) and never-sent (-1) prove it did
     * not execute.
     */
    fun needsReconcile(code: Int, isWrite: Boolean): Boolean =
        isWrite && code !in DEFINITE_NON_EXECUTION_CODES

    private val DEFINITE_NON_EXECUTION_CODES =
        setOf(400, 401, 403, 404, 405, 409, 422, -1)

    private val TRANSIENT_STATES = setOf("waiting", "connecting", "starting")

    /** Server's own words first, plain fallback per status otherwise. */
    fun errorMessage(code: Int, serverError: String?): String = when {
        !serverError.isNullOrBlank() -> serverError
        code == 401 -> "Sign in to Galaxy first"
        code == 404 -> "This comma build has no Spotify / Music Pipe page"
        code == -3 -> "No answer from the comma — outcome unknown"
        code == -1 -> "Couldn't reach the comma"
        else -> "Music Pipe request failed (HTTP $code)"
    }

    /** Journal line proving what the comma reported after an action. */
    fun journalLine(event: String, setup: Setup?): String =
        "music pipe $event" + (setup?.let {
            ": enabled=${it.enabled} source=${it.source} " +
                "output=${it.output}" +
                (if (it.outputAddress.isNotEmpty()) "(${it.outputAddress})" else "") +
                " parked=${it.parked}"
        } ?: ": no setup reported")
}
