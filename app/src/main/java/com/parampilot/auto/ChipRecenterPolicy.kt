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
            t.startsWith("Comma Connect offline") -> t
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

/**
 * Shared phone + car policy for the honest Comma Connect offline chip:
 * shows only in Comma Connect mode while [athenaPresent] is false so
 * an asleep/unreachable comma never renders as a silent blank HUD.
 */
object CommaConnectOfflineChipPolicy {
    const val MAX_REPORTABLE_AGE_MS = 30L * 24 * 60 * 60 * 1000L

    data class Decision(
        val show: Boolean,
        val phoneText: String = "",
        val carText: String = ""
    )

    private val HIDDEN = Decision(show = false)
    private val WAITING = Decision(
        show = true,
        phoneText = "Comma Connect offline · waiting",
        carText = "CC offline"
    )
    private val AUTH_ERROR = Decision(
        show = true,
        phoneText = "Comma Connect offline · check JWT in Settings",
        carText = "CC check JWT"
    )
    private val METHOD_NOT_FOUND = Decision(
        show = true,
        phoneText = "Comma Connect offline · comma nav not available",
        carText = "CC nav N/A"
    )

    fun isAuthPermanentReason(errorReason: String?): Boolean {
        val r = errorReason?.trim() ?: return false
        return r == "permanent_http_401" || r == "permanent_http_403"
    }

    /** Compact age label (m / h / d; never "720m"). Negative or >30d -> null. */
    fun formatAge(ageMs: Long?): String? {
        if (ageMs == null || ageMs < 0L || ageMs > MAX_REPORTABLE_AGE_MS) return null
        val minutes = ageMs / 60_000L
        return when {
            minutes < 1L -> "<1m"
            minutes < 60L -> "${minutes}m"
            minutes < 24L * 60L -> "${minutes / 60L}h"
            else -> "${minutes / (24L * 60L)}d"
        }
    }

    fun evaluate(
        connectionMode: String,
        athenaPresent: Boolean,
        lastContactAgeMs: Long?,
        errorReason: String?,
        navMethodUnsupported: Boolean = false,
        savedNextPending: Boolean = false
    ): Decision {
        if (connectionMode != CommaClient.MODE_COMMA_CONNECT || athenaPresent) {
            return HIDDEN
        }
        if (savedNextPending) {
            return Decision(
                show = true,
                phoneText = "Destination saved · waiting for " +
                    "comma to boot",
                carText = "Saved · boot wait"
            )
        }
        if (isAuthPermanentReason(errorReason)) {
            return AUTH_ERROR
        }
        // Age first: asleep comma shows how long, even when nav
        // RPC unsupported. Nav N/A only when age unknown (r2).
        // Separate flag, not errorReason: 404s overwrite that.
        val age = formatAge(lastContactAgeMs)
            ?: return if (navMethodUnsupported) METHOD_NOT_FOUND else WAITING
        return Decision(
            show = true,
            phoneText = "Comma Connect offline · last $age ago",
            carText = "CC off · $age"
        )
    }
}
