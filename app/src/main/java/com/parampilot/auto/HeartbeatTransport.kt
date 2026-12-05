package com.parampilot.auto

/**
 * Heartbeat transport rule (Param, 2026-11-04): "Heartbeat identified
 * transport and same will be used by all app."
 *
 * The heartbeat — getting state, GET /api/device/state every second —
 * is the ONE place that identifies which transport the app is talking
 * over (Bluetooth bridge, LAN IP, or Galaxy Cloud). The identified
 * transport lives in [NavStateManager.activeTransport] and every other
 * part of the app follows it: feature requests never pick a channel of
 * their own and never flip the identified transport.
 *
 * These are the pure decisions behind that rule:
 * - a request may use the BLE bridge only when the heartbeat-identified
 *   transport is BLUETOOTH (and the connection mode allows Bluetooth);
 * - an HTTP request's transport is fixed by its base: Galaxy Cloud host
 *   means CLOUD, anything else means LAN IP;
 * - the heartbeat adopts the transport its state fetch was actually
 *   served over; a failed fetch (null) identifies nothing and leaves
 *   the current transport untouched.
 */
object HeartbeatTransport {

    /** True when a non-cloud request must go over the BLE bridge. */
    fun useBle(
        identified: NavStateManager.TransportType,
        connectionMode: String
    ): Boolean =
        identified == NavStateManager.TransportType.BLUETOOTH &&
            (connectionMode == CommaClient.MODE_AUTO ||
                connectionMode == CommaClient.MODE_BLUETOOTH)

    /** The transport an HTTP base represents: Cloud host or LAN IP. */
    fun httpTransport(isCloudBase: Boolean): NavStateManager.TransportType =
        if (isCloudBase) {
            NavStateManager.TransportType.CLOUD
        } else {
            NavStateManager.TransportType.IP
        }

    /**
     * What the heartbeat identifies after a state fetch: the transport
     * the fetch was served over, or the current transport when the
     * fetch failed and identified nothing.
     */
    fun identified(
        served: NavStateManager.TransportType?,
        current: NavStateManager.TransportType
    ): NavStateManager.TransportType = served ?: current

    /**
     * Phone-data-to-the-comma gate (Param, 2026-11-12; scope
     * clarified by Param, 2026-12-05: "No phone data on comma means
     * don't send to comma. That doesn't mean phone can't perform
     * Navigation non comma mode."). While the heartbeat-identified
     * transport is CLOUD, phone-sourced data is not SENT to the
     * comma — the phone GPS feeder is this gate's consumer. The
     * gate says nothing about the phone's own work: phone-side
     * navigation (routing, guidance, position/speed/limit from
     * phone sources) runs on every transport under its own Phone
     * Data toggles, with the comma staying primary through the
     * destination queue. Display and navigation paths must NOT
     * consult this gate (Addendum 176 removed it from them).
     */
    fun phoneDataAllowed(identified: NavStateManager.TransportType): Boolean =
        identified != NavStateManager.TransportType.CLOUD
}
