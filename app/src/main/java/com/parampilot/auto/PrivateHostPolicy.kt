package com.parampilot.auto

/**
 * Private-LAN host policy (I-07): which hosts may receive Galaxy
 * credentials / the BLE JS bridge. The old prefix checks accepted
 * every `172.*` host, but only 172.16.0.0/12 is private —
 * 172.32–172.255 are public internet addresses. Pure rules only.
 */
object PrivateHostPolicy {

    /**
     * True for loopback / RFC1918 / CGNAT (Tailscale) / link-local
     * IPv4 hosts and localhost. Octets must be plain decimal with
     * no sign and no leading zeros: browsers parse leading-zero
     * octets as octal, so "010.0.0.1" is really public 8.0.0.1
     * (agy review).
     */
    fun isPrivateLanHost(host: String?): Boolean {
        val h = host?.lowercase()?.trim()?.trim('[', ']') ?: return false
        if (h == "localhost" || h == "::1") return true
        val parts = h.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { part ->
            if (part.length !in 1..3 || !part.all { it in '0'..'9' }) return false
            if (part.length > 1 && part[0] == '0') return false
            part.toInt()
        }
        if (octets.any { it !in 0..255 }) return false
        return when (octets[0]) {
            10, 127 -> true
            100 -> octets[1] in 64..127
            169 -> octets[1] == 254
            172 -> octets[1] in 16..31
            192 -> octets[1] == 168
            else -> false
        }
    }

    /**
     * Hosts that may use the BLE JS bridge: the exact Galaxy tunnel
     * host or the private LAN — never arbitrary firestar subdomains.
     */
    fun isGalaxyBridgeHostAllowed(host: String?): Boolean {
        val h = host?.lowercase()?.trim() ?: return false
        return h == "galaxy.firestar.link" || isPrivateLanHost(h)
    }

    /**
     * URLs the Galaxy WebView may navigate to: private LAN over
     * http/https, the firestar tunnel over HTTPS only (the session
     * cookie and bridge must never ride cleartext to a public host).
     */
    fun isGalaxyNavigationAllowed(scheme: String?, host: String?): Boolean {
        val s = scheme?.lowercase() ?: return false
        val h = host?.lowercase()?.trim() ?: return false
        if (isPrivateLanHost(h)) return s == "http" || s == "https"
        if (s != "https") return false
        return h == "firestar.link" || h.endsWith(".firestar.link")
    }
}
