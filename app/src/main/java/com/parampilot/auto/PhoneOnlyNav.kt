package com.parampilot.auto

/**
 * Comma-offline / phone-online navigation (Param, 2026-12-12):
 * when the comma reports no internet but the phone is online, the
 * phone navigates alone — the destination is NOT sent to the
 * comma (it cannot route), no out-of-sync queue chip, and phone
 * guidance + phone-fetched route/ETA carry the trip.
 */
object PhoneOnlyNav {
    fun shouldUsePhoneOnly(
        commaNetwork: String?,
        phoneInternet: Boolean,
        commaLink: String?
    ): Boolean = phoneInternet &&
        ConnectivityMatrix.isCommaOffline(commaLink, commaNetwork)

    /**
     * Standalone (Param, 2026-12-12): the app works fully without
     * a comma — search, navigation and settings are phone-only
     * whenever no comma is connected, whatever the comma-network
     * word says. A connected comma with no Internet is the
     * existing phone-only case above. Simulation keeps its own
     * send path, so it never counts as standalone.
     */
    fun shouldNavigateStandalone(
        connectionMode: String,
        commaConnected: Boolean,
        commaNetwork: String?,
        commaLink: String?,
        phoneInternet: Boolean,
        simulating: Boolean = false
    ): Boolean =
        // The one Comma Connect gate: never phone-route in
        // comma_connect mode, whatever presence says.
        CommaConnectRoutingPolicy.phoneRoutingAllowed(connectionMode) &&
        !simulating && phoneInternet &&
        (!commaConnected ||
            ConnectivityMatrix.isCommaOffline(commaLink, commaNetwork))

    /**
     * No comma selected (Param, 2026-12-30): connection mode is
     * comma-related, so its UI/labels hide everywhere — Settings
     * rows/search and phone/car status. The comma software type
     * row itself stays, so the user can switch back. Either
     * signal counts: the saved branch, or the phone-only mode it
     * sets (covers a stale branch read during the switch).
     */
    fun isNoComma(
        branch: Onboarding.Branch?,
        connectionMode: String?
    ): Boolean = branch == Onboarding.Branch.NO_COMMA ||
        connectionMode == CommaClient.MODE_PHONE_ONLY ||
        connectionMode == "none"

    fun connectionModeUiVisible(
        branch: Onboarding.Branch?,
        connectionMode: String?
    ): Boolean = !isNoComma(branch, connectionMode)

    /**
     * Comma-specific settings sections show only while a comma
     * is connected (Param, 2026-12-12). Connection setup itself
     * (connection mode) stays visible for comma software so a
     * comma can be connected in the first place — but never in
     * No comma mode (above).
     */
    fun commaSettingsVisible(
        commaConnected: Boolean,
        noComma: Boolean = false
    ): Boolean = !noComma && commaConnected

    /** Settings-search ids that are comma-specific. */
    val COMMA_SETTING_IDS: Set<String> = setOf(
        "wifi_networks", "bluetooth_devices", "speed_limit",
        "comma_settings", "personality", "models_audio", "software",
        "health", "recordings", "cameras", "sentry", "crash_reports",
        "drive_history", "live_charts", "backup", "speed_limit_maps",
        "recommended_settings", "spotify_music_pipe", "starpilot_lab"
    )

    /** Settings-search ids that are connection-mode UI. */
    val CONNECTION_MODE_SETTING_IDS: Set<String> = setOf(
        "connection_mode"
    )

    fun settingVisible(
        id: String,
        commaConnected: Boolean,
        noComma: Boolean = false
    ): Boolean =
        !(noComma && (id in CONNECTION_MODE_SETTING_IDS ||
            id in COMMA_SETTING_IDS)) &&
            (commaConnected || id !in COMMA_SETTING_IDS)
}

/**
 * Fresh comma presence (Param, 2026-12-12): a saved endpoint or a
 * stale found-flag is NOT a connected comma. Presence requires a
 * live link claim (found+endpoint, or BLE session) AND fresh
 * contact — a successful heartbeat inside the
 * transport's window. Cloud-offline/waiting therefore reads as
 * standalone and every comma surface hides.
 */
object CommaPresence {
    const val FRESH_MS: Long = 20_000L
    const val BLUETOOTH_FRESH_MS: Long = 45_000L

    fun isPresent(
        simulating: Boolean,
        bleConnected: Boolean,
        hasEndpoint: Boolean,
        lastContactAtMs: Long,
        nowMs: Long,
        isBluetooth: Boolean
    ): Boolean {
        if (simulating) return true
        // Background BLE (AUTO maintainer) is not presence: only
        // the ACTIVE Bluetooth transport may claim via BLE or use
        // its wider window, else a dropped Local/Cloud link stays
        // "connected" 45s on a stale non-BT contact.
        // Deliberately NOT gated on commaFound: a single failed
        // poll flips it false (dispatchPowerFallback), which would
        // bypass the freshness window and flicker comma UI off on
        // a 1s blip. Fresh per-transport heartbeat contact (below)
        // is the hysteresis; explicit disconnect clears contact.
        // Bluetooth transport: only a live BLE session counts. A
        // saved LAN/Cloud endpoint must not keep a disconnected
        // Bluetooth comma "present" for the 45s window (r4 HIGH).
        val link = if (isBluetooth) bleConnected else hasEndpoint
        if (!link) return false
        if (lastContactAtMs <= 0L) return false
        val window = if (isBluetooth) BLUETOOTH_FRESH_MS else FRESH_MS
        // Backward clock step: contact timestamped in the future
        // is fresh, not stale.
        return nowMs < lastContactAtMs || nowMs - lastContactAtMs <= window
    }
}
