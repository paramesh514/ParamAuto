package com.parampilot.auto

/**
 * Layer 2 (business logic): the transport layer's health table.
 *
 * Param's transport-layer redesign (2026-11-29): the transport layer
 * owns three parallel transports — Local, Bluetooth, Galaxy Cloud —
 * and heartbeats EACH of them separately, continuously marking which
 * ones are healthy. The application never hunts for a transport: when
 * it sends data, the transport layer selects by priority
 * (Local > Bluetooth > Cloud) among the transports that are healthy
 * right now, so there is always a running transport to send on.
 *
 * This object is the pure core: per-path heartbeat outcomes go in,
 * health and the priority selection come out. The threads, sockets
 * and BLE calls that produce the outcomes live in the transport
 * layer's runner (CommaClient); the state itself is shared,
 * display-independent data.
 *
 * Health semantics (carried over from the Auto tracking rules,
 * Param 2026-11-12): a path turns healthy on ONE successful
 * heartbeat (upward moves apply immediately) and turns unhealthy the
 * moment a heartbeat fails after the last success (downward moves are
 * failure-driven) — or when its last success ages out of the
 * freshness window, so a path whose beats simply stop is never
 * trusted for long.
 */
object TransportHealth {

    private val DEFAULT_PRIORITY: List<Path> = Path.values().toList()

    /** The three transports, in send priority order. */
    enum class Path { LOCAL, BLUETOOTH, CLOUD }

    /** How long a successful heartbeat keeps a path healthy (I-10).
     *  The serving path is proven by the 1 s poll itself; non-serving
     *  paths are beaten on [beatIntervalMs] cadence, so freshness
     *  spans two missed non-serving beats instead of forcing a probe
     *  of every path on every poll cycle. A recorded failure still
     *  marks a path unhealthy immediately, fresh window or not. */
    const val FRESH_MS = 12_000L

    /** I-10: minimum spacing between explicit beats of a non-serving
     *  path. Local probes are cheap LAN checks; Bluetooth/Cloud beats
     *  cost a bridge request / relay round-trip. */
    fun beatIntervalMs(path: Path): Long = when (path) {
        Path.LOCAL -> 3_000L
        Path.BLUETOOTH, Path.CLOUD -> 5_000L
    }

    /**
     * I-10: whether an explicit beat of [path] should run now. The
     * serving path is never beaten separately (the poll fetch is its
     * heartbeat — beating it again duplicates the probe), an
     * unconfigured path is never beaten, and beats are spaced by
     * [beatIntervalMs] instead of firing every poll cycle.
     */
    fun shouldBeat(
        table: Table,
        path: Path,
        serving: Path?,
        lastBeatMs: Long,
        nowMs: Long
    ): Boolean {
        if (path == serving) return false
        if (!table.health(path).configured) return false
        return nowMs - lastBeatMs >= beatIntervalMs(path)
    }

    /** True when two tables agree on everything a reader can act on
     *  (configured flags, learned address, healthy set) — used to
     *  avoid persisting the table on every beat timestamp (I-10). */
    fun sameSemantics(a: Table, b: Table, nowMs: Long): Boolean =
        Path.values().all { path ->
            val ha = a.health(path); val hb = b.health(path)
            ha.configured == hb.configured && ha.localIp == hb.localIp &&
                isHealthy(ha, nowMs) == isHealthy(hb, nowMs)
        }

    /** One transport's health record. */
    data class Health(
        /** The path is set up at all (Local: an address is known or
         *  scannable; Bluetooth: paired + ready; Cloud: link +
         *  password saved). An unconfigured path is never healthy. */
        val configured: Boolean = false,
        /** When this path's heartbeat last succeeded (epoch ms). */
        val lastOkMs: Long? = null,
        /** When this path's heartbeat last failed (epoch ms). */
        val lastFailMs: Long? = null,
        /** LOCAL only: the comma address this path currently reaches,
         *  learned from the comma itself (its /api/local-access
         *  report) or verified by a probe. */
        val localIp: String? = null
    )

    /** The full table: one record per transport. */
    data class Table(
        val local: Health = Health(),
        val bluetooth: Health = Health(),
        val cloud: Health = Health()
    ) {
        fun health(path: Path): Health = when (path) {
            Path.LOCAL -> local
            Path.BLUETOOTH -> bluetooth
            Path.CLOUD -> cloud
        }

        fun with(path: Path, health: Health): Table = when (path) {
            Path.LOCAL -> copy(local = health)
            Path.BLUETOOTH -> copy(bluetooth = health)
            Path.CLOUD -> copy(cloud = health)
        }
    }

    /** Record one heartbeat outcome on [path]. A success also carries
     *  the address it reached (LOCAL), so the table always holds the
     *  freshest learned IP. Pure: returns the new table. */
    fun onBeat(table: Table, path: Path, ok: Boolean, nowMs: Long, reachedIp: String? = null): Table {
        val h = table.health(path)
        val next = if (ok) {
            h.copy(
                lastOkMs = nowMs,
                localIp = reachedIp ?: h.localIp
            )
        } else {
            h.copy(lastFailMs = nowMs)
        }
        return table.with(path, next)
    }

    /** Mark whether a path is configured (setup completed). */
    fun onConfigured(table: Table, path: Path, configured: Boolean): Table =
        table.with(path, table.health(path).copy(configured = configured))

    /**
     * A healthy Bluetooth or Cloud transport fetched the comma's own
     * report of its local address and hands it to the Local transport
     * (Param, 2026-11-29) — Local never has to scan blind when another
     * path can simply tell it where the comma is.
     *
     * Learning is not health: the record gains the address (and Local
     * counts as configured — it now has somewhere to beat), but Local
     * turns healthy only when its own heartbeat succeeds at that
     * address. A CHANGED address resets Local's beat record: health
     * earned at the old address proves nothing about the new one, so
     * it must be re-earned. Re-learning the same address changes
     * nothing.
     */
    fun onLearnedIp(table: Table, ip: String): Table {
        val h = table.local
        if (h.localIp == ip) return table
        return table.with(
            Path.LOCAL,
            h.copy(configured = true, lastOkMs = null, lastFailMs = null, localIp = ip)
        )
    }

    /** True when [h] is healthy at [nowMs]: configured, has succeeded,
     *  no failure since that success, and the success is fresh. */
    fun isHealthy(h: Health, nowMs: Long): Boolean {
        if (!h.configured) return false
        val ok = h.lastOkMs ?: return false
        val fail = h.lastFailMs
        if (fail != null && fail >= ok) return false
        return nowMs - ok <= FRESH_MS
    }

    fun isHealthy(table: Table, path: Path, nowMs: Long): Boolean =
        isHealthy(table.health(path), nowMs)

    /**
     * The paths healthy at [nowMs], in priority order. [priority]
     * is the user's connection priority (Paramesh, 2026-12-31:
     * same data over multiple transports -> highest priority
     * wins) AND the eligible set: a path toggled Off is absent
     * from [priority] and never serves. Default is the
     * historical Local > Bluetooth > Cloud, all eligible.
     */
    fun healthyPaths(
        table: Table,
        nowMs: Long,
        priority: List<Path> = DEFAULT_PRIORITY
    ): List<Path> = priority.distinct()
        .filter { isHealthy(table, it, nowMs) }

    /**
     * The transport a send must use at [nowMs]: the highest-priority
     * healthy path, or null when none is healthy — the application
     * then queues instead of firing at a dead address.
     */
    fun select(
        table: Table,
        nowMs: Long,
        priority: List<Path> = DEFAULT_PRIORITY
    ): Path? = priority.firstOrNull {
        isHealthy(table, it, nowMs)
    }

    /** The endpoint a send on [path] targets: the learned comma
     *  address for LOCAL; null for the channel-based paths
     *  (Bluetooth rides the bridge, Cloud its saved base). */
    fun endpointFor(table: Table, path: Path): String? = when (path) {
        Path.LOCAL -> table.local.localIp
        else -> null
    }

    /**
     * Send rescue (Param, 2026-11-29): when a send on [failed]
     * provably never arrived, the transport layer retries it once
     * on the next healthy path — the highest-priority healthy path
     * other than the one that just failed. Null when no other path
     * is healthy (the caller then bursts or queues). Answered
     * outcomes are never rescued — this is only ever consulted for
     * a never-arrived result, so the double-execution guard holds.
     */
    fun rescuePath(
        table: Table,
        failed: Path,
        nowMs: Long,
        priority: List<Path> = DEFAULT_PRIORITY
    ): Path? = priority.firstOrNull {
        it != failed && isHealthy(table, it, nowMs)
    }

    /**
     * Warm start (Param, 2026-11-29): the table persists across
     * restarts so app open starts from the last healthy state and
     * the last learned addresses instead of from zero — the beats
     * then re-verify what was remembered (a remembered success is
     * old, so freshness still has to be re-earned before any send
     * trusts it). Compact text form, one record per path in enum
     * order: `configured,lastOkMs,lastFailMs,localIp` joined by
     * `;`, `-` for an absent value. Pure and total: [decode] of
     * anything malformed yields defaults for the bad record, so a
     * corrupt pref can never wedge startup.
     */
    fun encode(table: Table): String =
        Path.values().joinToString(";") { path ->
            val h = table.health(path)
            listOf(
                if (h.configured) "1" else "0",
                h.lastOkMs?.toString() ?: "-",
                h.lastFailMs?.toString() ?: "-",
                h.localIp ?: "-"
            ).joinToString(",")
        }

    /** The inverse of [encode]; null or malformed input is safe. */
    fun decode(text: String?): Table {
        if (text.isNullOrBlank()) return Table()
        val records = text.split(";")
        if (records.size != Path.values().size) return Table()
        var table = Table()
        for ((index, path) in Path.values().withIndex()) {
            val fields = records[index].split(",")
            if (fields.size != 4) continue
            val health = Health(
                configured = fields[0] == "1",
                lastOkMs = fields[1].toLongOrNull(),
                lastFailMs = fields[2].toLongOrNull(),
                localIp = fields[3].takeIf { it != "-" && it.isNotEmpty() }
            )
            table = table.with(path, health)
        }
        return table
    }
}
