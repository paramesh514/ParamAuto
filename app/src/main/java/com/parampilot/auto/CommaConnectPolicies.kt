package com.parampilot.auto

/**
 * Transport fallback + sticky Comma Connect policies
 * (Param 2026-12-27):
 *  - "After cloud try comma connect": Galaxy Cloud first, then
 *    Comma Connect.
 *  - "Once comma connected it never going to be not connected":
 *    sticky Comma Connect — offline reads waiting/retry, never
 *    not-connected, never phone route in Comma Connect mode.
 */
object TransportFallbackPolicy {

    enum class Step { GALAXY_CLOUD, COMMA_CONNECT, GALAXY_OTHER }

    data class Plan(val steps: List<Step>, val reason: String) {
        fun journalLine(): String =
            "transport fallback order=" +
                steps.joinToString(">") { it.name } +
                " reason=$reason"
    }

    /**
     * Destination-send fallback order. Forced Comma Connect mode
     * is Comma Connect only (never Galaxy, never phone route).
     * Galaxy Cloud transport tries Cloud first, then Comma
     * Connect when configured. Other Galaxy transports keep
     * their existing queue behavior (no silent engine switch),
     * except sticky Comma Connect in Auto after Cloud failure
     * is handled by the Cloud step above.
     */
    fun destinationOrder(
        mode: ConnectivityMode,
        activeTransport: NavStateManager.TransportType,
        commaConnectConfigured: Boolean
    ): Plan = when {
        mode == ConnectivityMode.COMMA_CONNECT -> Plan(
            listOf(Step.COMMA_CONNECT), "comma_connect mode sticky"
        )
        activeTransport == NavStateManager.TransportType.CLOUD &&
            commaConnectConfigured -> Plan(
            listOf(Step.GALAXY_CLOUD, Step.COMMA_CONNECT),
            "galaxy cloud first, then comma connect"
        )
        activeTransport == NavStateManager.TransportType.CLOUD -> Plan(
            listOf(Step.GALAXY_CLOUD),
            "galaxy cloud, comma connect not configured"
        )
        else -> Plan(
            listOf(Step.GALAXY_OTHER),
            "galaxy transport ${activeTransport.name.lowercase()}"
        )
    }

    fun shouldTryCommaConnectAfterCloud(
        mode: ConnectivityMode,
        activeTransport: NavStateManager.TransportType,
        commaConnectConfigured: Boolean,
        cloudSendOk: Boolean
    ): Boolean = !cloudSendOk &&
        destinationOrder(mode, activeTransport, commaConnectConfigured)
            .steps.contains(Step.COMMA_CONNECT) &&
        mode != ConnectivityMode.COMMA_CONNECT
}

object StickyCommaConnectPolicy {

    enum class Label { ONLINE, OFFLINE_WAITING, SAVED_NEXT_WAITING_BOOT, NEVER_CONNECTED }

    /**
     * Once connected (everConnected) or in Comma Connect mode,
     * the label never drops to not-connected: offline is
     * waiting/retry, saved_next is waiting-for-boot. Live data
     * still requires the comma online — [Label.ONLINE] only on
     * fresh athena contact.
     */
    fun label(
        mode: ConnectivityMode,
        everConnected: Boolean,
        athenaPresent: Boolean,
        savedNextPending: Boolean
    ): Label = when {
        athenaPresent -> Label.ONLINE
        savedNextPending -> Label.SAVED_NEXT_WAITING_BOOT
        mode == ConnectivityMode.COMMA_CONNECT || everConnected ->
            Label.OFFLINE_WAITING
        else -> Label.NEVER_CONNECTED
    }

    fun labelText(label: Label, lastContactAge: String?): String =
        when (label) {
            Label.ONLINE -> "Comma Connect"
            Label.SAVED_NEXT_WAITING_BOOT ->
                "Comma Connect · destination saved, waiting for comma to boot"
            Label.OFFLINE_WAITING ->
                "Comma Connect offline · waiting" +
                    (lastContactAge?.trim()?.takeIf { it.isNotEmpty() }?.let { " · last $it ago" } ?: "")
            Label.NEVER_CONNECTED -> "Comma Connect not connected"
        }

    /** Phone route is never allowed in Comma Connect mode, and
     *  a sticky saved_next/offline wait must not fall through to
     *  phone routing either. */
    fun phoneRouteAllowed(
        mode: ConnectivityMode,
        savedNextPending: Boolean
    ): Boolean =
        mode != ConnectivityMode.COMMA_CONNECT && !savedNextPending

    fun journalLine(
        mode: ConnectivityMode, everConnected: Boolean,
        athenaPresent: Boolean, savedNextPending: Boolean
    ): String =
        "sticky comma connect mode=${mode.stored} " +
            "everConnected=$everConnected present=$athenaPresent " +
            "savedNext=$savedNextPending label=" +
            label(mode, everConnected, athenaPresent, savedNextPending)
}
