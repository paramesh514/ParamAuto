package com.parampilot.auto

/**
 * Comma status chip + auto re-center (Param, 2026-12-14).
 *
 * Chip collapsed shows transport only (Bluetooth / Local / Cloud /
 * Offline) — the old "192.168.x.x · LIVE · GPS" text truncated.
 * Tap expands internet / GPS-sharing / heartbeat freshness.
 *
 * Auto re-center: ~10 s after the user pans/zooms away from the
 * vehicle (phone gesture, car zoom/north deviation), return to
 * the vehicle unless an overview/route-picker is deliberately up.
 */
object CommaChipPolicy {

    private val IP_LIKE = Regex("""\d{1,3}(\.\d{1,3}){3}.*""")

    /** Transport-only label for the collapsed chip. */
    fun collapsed(connectionText: String): String {
        val t = connectionText.trim()
        val stock = if (t.contains("· Stock nav")) " · Stock nav" else ""
        return stock.let { suffix -> when {
            t.isEmpty() -> "Offline"
            IP_LIKE.matches(t) -> if (t.contains("Offline")) "Local (Offline)" else "Local"
            t.startsWith("Comma Connect") -> if (t.contains("Offline")) "Comma Connect (Offline)" else "Comma Connect"
            t.startsWith("Bluetooth") -> if (t.contains("Offline")) "Bluetooth (Offline)" else "Bluetooth"
            t.startsWith("Phone only") -> "Phone only"
            t.contains("Config Error") -> "Galaxy Cloud (Config Error)"
            t.startsWith("Galaxy Cloud") || t.startsWith("Cloud") ->
                if (t.contains("Offline")) "Galaxy Cloud (Offline)" else "Galaxy Cloud"
            t.startsWith("Local") || t.startsWith("Connected") ->
                if (t.contains("Offline")) "Local (Offline)" else "Local"
            else -> t.substringBefore(" ·").substringBefore(" (")
        } + suffix }
    }

    /** Expanded detail: transport · internet · GPS · heartbeat. */
    fun expanded(
        connectionText: String,
        internet: CommaInternetState.State,
        gpsSharing: Boolean,
        freshnessText: String
    ): String {
        val parts = mutableListOf(collapsed(connectionText))
        parts += when (internet) {
            CommaInternetState.State.ONLINE -> "Internet"
            CommaInternetState.State.OFFLINE -> "No internet"
            CommaInternetState.State.UNKNOWN -> "Internet ?"
        }
        if (gpsSharing) parts += "GPS → Comma"
        if (freshnessText.isNotBlank()) parts += freshnessText
        return parts.joinToString(" · ")
    }
}

object AutoRecenterPolicy {
    const val DELAY_MS = 10_000L

    /**
     * Fire only if the deviation is at least [DELAY_MS] old, the
     * user is still not tracking the vehicle, and no deliberate
     * overview is showing. A newer pan resets [deviatedAtMs], so
     * this naturally debounces continuous gestures.
     */
    fun shouldFire(
        deviatedAtMs: Long,
        nowMs: Long,
        isTracking: Boolean,
        overviewActive: Boolean
    ): Boolean =
        deviatedAtMs > 0L && !isTracking && !overviewActive &&
            nowMs >= deviatedAtMs && nowMs - deviatedAtMs >= DELAY_MS
}
