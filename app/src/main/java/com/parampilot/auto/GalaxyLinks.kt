package com.parampilot.auto

/**
 * Addendum 181 (Param, 2026-12-05): how the Galaxy web console's
 * address is CONSTRUCTED for each transport. The pre-fix build
 * derived the WebView's address from the active transport's
 * endpoint, which is a transport-internal value: on Bluetooth it
 * is the loopback pseudo-address the BLE bridge uses (127.0.0.1 —
 * the phone itself, where nothing listens), on Cloud it is the
 * tunnel URL, and the Local open preferred a manually saved IP
 * over the comma's current one, so all three opens broke in
 * their own way. The rule now: every open builds its URL from
 * the comma's CURRENT local IP (the transport layer's live Local
 * address, else the address learned from the comma itself);
 * Bluetooth differs only in that the page's API traffic rides
 * the BLE bridge after the shell loads from that local address.
 */
object GalaxyLinks {

    const val GALAXY_PORT = 8082

    /** The comma hotspot's gateway — the shell address when no
     *  local IP is known yet (the companion app's fallback). */
    const val HOTSPOT_GATEWAY = "172.31.254.1"

    /**
     * Whether [value] is a bare dotted-quad IPv4 address the
     * comma could actually be reached at: four ASCII numeric
     * octets with no leading zeros, not loopback (any 127.x),
     * not the unspecified range (any 0.x). URLs, hostnames and
     * the BLE bridge's 127.0.0.1 pseudo-endpoint are rejected.
     * (agy review of Addendum 181: leading zeros can read as
     * octal in some stacks — "127.00.00.01" must not slip past
     * the loopback rejection.)
     */
    fun isLanIpv4(value: String?): Boolean {
        val v = value?.trim().orEmpty()
        if (v.isEmpty() || v.contains("://") || v.contains("/")) return false
        val parts = v.split(".")
        if (parts.size != 4) return false
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part.startsWith("0")) return false
            if (!part.all { it in '0'..'9' }) return false
            val octet = part.toIntOrNull() ?: return false
            if (octet !in 0..255) return false
        }
        val first = parts[0].toInt()
        return first != 127 && first != 0
    }

    /** The Galaxy base URL for a comma at [ip], or null when [ip]
     *  is not a usable local address. */
    fun localUrl(ip: String?): String? =
        ip?.trim()?.takeIf { isLanIpv4(it) }?.let { "http://$it:$GALAXY_PORT/" }

    /**
     * The page-shell URL for a Bluetooth open: the comma's local
     * address when one is known (LAN or the comma's hotspot), the
     * hotspot gateway otherwise. The shell always loads over IP —
     * only the API traffic after load is BLE-bridged.
     */
    fun shellUrl(localIp: String?): String =
        localUrl(localIp) ?: "http://$HOTSPOT_GATEWAY:$GALAXY_PORT/"
}
