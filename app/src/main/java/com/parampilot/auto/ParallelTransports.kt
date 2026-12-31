package com.parampilot.auto

/**
 * Parallel transports (Paramesh, 2026-12-30): "All transport are
 * not exclusive, all they run parallely" — his comma has Comma
 * Connect, Galaxy BLE, Galaxy Local, Galaxy Cloud, Param BLE,
 * Param Local, Param Connect. Toggling one never deselects or
 * stops another; each feeds the business layer independently.
 * No comma: none shown, none run.
 */
enum class ParallelTransport(val stored: String, val label: String) {
    COMMA_CONNECT("comma_connect", "Comma Connect"),
    GALAXY_BLE("galaxy_ble", "Galaxy BLE"),
    GALAXY_LOCAL("galaxy_local", "Galaxy Local"),
    GALAXY_CLOUD("galaxy_cloud", "Galaxy Cloud"),
    PARAM_BLE("param_ble", "Param BLE"),
    PARAM_LOCAL("param_local", "Param Local"),
    PARAM_CONNECT("param_connect", "Param Connect");

    val isGalaxy get() = this in GALAXY
    val isParam get() = this in PARAM
    companion object {
        val GALAXY = setOf(GALAXY_BLE, GALAXY_LOCAL, GALAXY_CLOUD)
        val PARAM = setOf(PARAM_BLE, PARAM_LOCAL, PARAM_CONNECT)
        fun parse(stored: String?) = entries.firstOrNull { it.stored == stored }
    }
}

object ParallelTransportPolicy {
    /** Transports a software type can run, all in parallel. */
    fun available(branch: Onboarding.Branch?): List<ParallelTransport> =
        when (branch) {
            Onboarding.Branch.STAR_PILOT -> ParallelTransport.entries
            Onboarding.Branch.SUNNYPILOT,
            Onboarding.Branch.OPENPILOT,
            Onboarding.Branch.OTHER,
            Onboarding.Branch.NON_STAR_PILOT -> listOf(
                ParallelTransport.COMMA_CONNECT,
                ParallelTransport.PARAM_BLE,
                ParallelTransport.PARAM_LOCAL,
                ParallelTransport.PARAM_CONNECT
            )
            Onboarding.Branch.NO_COMMA -> emptyList()
            null -> ParallelTransport.entries
        }

    /** Default: every available transport on (parallel). */
    fun defaults(branch: Onboarding.Branch?): Set<ParallelTransport> =
        available(branch).toSet()

    /** Toggle one; others untouched — never exclusive. */
    fun toggle(
        enabled: Set<ParallelTransport>,
        transport: ParallelTransport,
        branch: Onboarding.Branch?
    ): Set<ParallelTransport> {
        if (branch != null && transport !in available(branch)) return enabled
        return if (transport in enabled) enabled - transport
        else enabled + transport
    }

    /** Stored CSV -> enabled set, intersected with availability.
     *  Null (never saved) = defaults; empty string = all off. */
    fun decode(
        stored: String?, branch: Onboarding.Branch?
    ): Set<ParallelTransport> {
        if (stored == null) return if (branch == null)
            ParallelTransport.entries.toSet() else defaults(branch)
        val avail = if (branch == null) ParallelTransport.entries.toSet()
            else available(branch).toSet()
        return stored.split(',').mapNotNull {
            ParallelTransport.parse(it.trim())
        }.filter { it in avail }.toSet()
    }

    fun encode(enabled: Set<ParallelTransport>): String =
        ParallelTransport.entries.filter { it in enabled }
            .joinToString(",") { it.stored }

    // ---- User priority order (Paramesh, 2026-12-31) ----
    // Dragging a connection up/down sets its priority. All enabled
    // transports still run in parallel; whenever the SAME data can
    // come over more than one transport, the highest-priority
    // (earliest in this order) transport that can serve it wins.

    /** Default priority = the order Paramesh listed them. */
    fun defaultOrder(branch: Onboarding.Branch?): List<ParallelTransport> =
        available(branch)

    /**
     * Stored CSV -> priority order for [branch]: known, available,
     * de-duplicated entries keep their stored position; any
     * available transport missing from storage (new transport,
     * software switch) appends in default order. Null = default.
     */
    fun decodeOrder(
        stored: String?, branch: Onboarding.Branch?
    ): List<ParallelTransport> {
        if (stored == null) return available(branch)
        return normalizeOrder(
            stored.split(',').mapNotNull {
                ParallelTransport.parse(it.trim())
            }, branch)
    }

    fun encodeOrder(order: List<ParallelTransport>): String =
        order.distinct().joinToString(",") { it.stored }

    /** [order] normalized for [branch]: available, de-duplicated,
     *  missing available transports appended in default order. */
    fun normalizeOrder(
        order: List<ParallelTransport>,
        branch: Onboarding.Branch?
    ): List<ParallelTransport> {
        val avail = available(branch)
        val seen = LinkedHashSet<ParallelTransport>()
        order.forEach { if (it in avail) seen.add(it) }
        avail.forEach { seen.add(it) }
        return seen.toList()
    }

    /** Move the entry at [from] to [to] (both clamped); pure. */
    fun move(
        order: List<ParallelTransport>, from: Int, to: Int
    ): List<ParallelTransport> {
        if (order.isEmpty()) return order
        val f = from.coerceIn(order.indices)
        val t = to.coerceIn(order.indices)
        if (f == t) return order
        val next = order.toMutableList()
        next.add(t, next.removeAt(f))
        return next
    }

    /**
     * The one resolver every multi-transport data choice goes
     * through: earliest in [order] among [candidates], or null
     * when no candidate can serve. Candidates missing from
     * [order] rank after every ordered transport, in enum order,
     * so a stale order can never hide a working transport.
     */
    fun highestPriority(
        order: List<ParallelTransport>,
        candidates: Collection<ParallelTransport>
    ): ParallelTransport? =
        order.firstOrNull { it in candidates }
            ?: ParallelTransport.entries.firstOrNull { it in candidates }

    /** [candidates] sorted highest-priority first. */
    fun byPriority(
        order: List<ParallelTransport>,
        candidates: Collection<ParallelTransport>
    ): List<ParallelTransport> {
        val ranked = order.distinct()
            .filter { it in candidates }
        val rest = ParallelTransport.entries
            .filter { it in candidates && it !in ranked }
        return ranked + rest
    }

    /** Galaxy transports in user priority order (Auto routing). */
    fun galaxyByPriority(
        order: List<ParallelTransport>
    ): List<ParallelTransport> =
        byPriority(order, ParallelTransport.GALAXY)

    fun galaxyEnabled(enabled: Set<ParallelTransport>) =
        enabled.any { it.isGalaxy }
    fun commaConnectEnabled(enabled: Set<ParallelTransport>) =
        ParallelTransport.COMMA_CONNECT in enabled
    fun paramLocalEnabled(enabled: Set<ParallelTransport>) =
        ParallelTransport.PARAM_LOCAL in enabled
    fun paramConnectEnabled(enabled: Set<ParallelTransport>) =
        ParallelTransport.PARAM_CONNECT in enabled

    /**
     * Athena gate under parallel transports: Comma Connect runs
     * alongside Galaxy/Param — a Galaxy transport being on never
     * blocks it. Only its own toggle (or No comma) stops it.
     */
    fun athenaGate(
        enabled: Set<ParallelTransport>,
        branch: Onboarding.Branch?,
        explicitTest: Boolean = false
    ): ConnectivityModePolicy.AthenaGate = when {
        branch == Onboarding.Branch.NO_COMMA ->
            ConnectivityModePolicy.AthenaGate(
                false, "no comma selected (phone-only)")
        explicitTest -> ConnectivityModePolicy.AthenaGate(
            true, "explicit Settings test")
        commaConnectEnabled(enabled) ->
            ConnectivityModePolicy.AthenaGate(
                true, "comma connect transport on (parallel)")
        else -> ConnectivityModePolicy.AthenaGate(
            false, "comma connect transport toggled off")
    }

    fun journalLine(
        enabled: Set<ParallelTransport>, branch: Onboarding.Branch?
    ): String = "parallel transports software=" +
        "${branch?.name ?: "unknown"} enabled=" +
        encode(enabled).ifEmpty { "none" }
}
