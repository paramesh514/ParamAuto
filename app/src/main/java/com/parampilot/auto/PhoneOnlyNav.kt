package com.parampilot.auto

/**
 * Comma-offline / phone-online navigation (Param, 2026-12-12):
 * when the comma reports no internet but the phone is online, the
 * phone navigates alone — the destination is NOT sent to the
 * comma (it cannot route), no out-of-sync queue chip, and phone
 * guidance + phone-fetched route/ETA carry the trip.
 */
object PhoneOnlyNav {
    fun shouldUsePhoneOnly(commaNetwork: String?, phoneInternet: Boolean): Boolean =
        phoneInternet && commaNetwork?.lowercase() == "offline"

    /**
     * Standalone (Param, 2026-12-12): the app works fully without
     * a comma — search, navigation and settings are phone-only
     * whenever no comma is connected, whatever the comma-network
     * word says. A connected comma with no Internet is the
     * existing phone-only case above. Simulation keeps its own
     * send path, so it never counts as standalone.
     */
    fun shouldNavigateStandalone(
        commaConnected: Boolean,
        commaNetwork: String?,
        phoneInternet: Boolean,
        simulating: Boolean = false
    ): Boolean = !simulating && phoneInternet &&
        (!commaConnected || commaNetwork?.lowercase() == "offline")

    /**
     * Comma-specific settings sections show only while a comma
     * is connected (Param, 2026-12-12). Connection setup itself
     * (connection mode) is NOT comma settings — it stays visible
     * so a comma can be connected in the first place.
     */
    fun commaSettingsVisible(commaConnected: Boolean): Boolean = commaConnected

    /** Settings-search ids that are comma-specific. */
    val COMMA_SETTING_IDS: Set<String> = setOf(
        "wifi_networks", "bluetooth_devices", "speed_limit",
        "comma_settings", "personality", "models_audio", "software",
        "health", "recordings", "cameras", "sentry", "crash_reports",
        "drive_history", "live_charts", "backup", "speed_limit_maps",
        "recommended_settings"
    )

    fun settingVisible(id: String, commaConnected: Boolean): Boolean =
        commaConnected || id !in COMMA_SETTING_IDS
}
