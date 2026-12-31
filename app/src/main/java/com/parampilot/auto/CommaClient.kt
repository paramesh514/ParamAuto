package com.parampilot.auto

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import org.maplibre.android.geometry.LatLng
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Communicates with the Comma 3 / 3X / StarPilot Galaxy HTTP API on port 8082.
 * Uses NetworkScanner for IP discovery and local Galaxy endpoints for telemetry.
 */
class CommaClient(private val context: Context) {

    fun interface PacketListener {
        fun onPacket(packet: TelemetryPacket)
    }

    fun interface DiagnosticListener {
        fun onDiagnostic(message: String)
    }

    private val packetListeners = java.util.concurrent.CopyOnWriteArrayList<PacketListener>()
    private var diagnosticListener: DiagnosticListener? = null

    /** Most recent connection diagnostic, kept for the health screen (Feature 4). */
    @Volatile
    var lastDiagnostic: String? = null
        private set

    @Volatile
    var lastDiagnosticAtMs: Long = 0L
        private set
    private val running = AtomicBoolean(false)

    /**
     * Poll-loop generation (bug fix, 2026-11-08): stop() can only
     * join the poll thread for 1 s, but one SG fetch cycle can run
     * several seconds, so a stopped thread can outlive the join.
     * Without a generation check, a later start() flipping
     * [running] back to true made the stale thread loop FOREVER
     * alongside the new one — two poll loops dueling over the
     * transport. start() and stop() both bump the generation; a
     * thread whose generation is stale exits at its loop head.
     */
    @Volatile private var loopGeneration = 0
    private var thread: Thread? = null

    // Tracked background workers (transport-mutating ones): stop()
    // interrupts them instead of leaving untracked threads to mutate
    // endpoint/transport state after detach. Most other Thread sites
    // are single-flight/cadence guarded; new transport work should
    // go through here.
    private val workers: MutableSet<Thread> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Thread, Boolean>())

    private fun launchWorker(name: String, block: () -> Unit): Boolean {
        if (workers.size >= 64) {
            Log.w(TAG, "Refusing worker '$name': ${workers.size} already running")
            return false
        }
        lateinit var t: Thread
        t = Thread({
            try {
                block()
            } finally {
                workers.remove(t)
            }
        }, name).apply { isDaemon = true }
        workers.add(t)
        t.start()
        return true
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeClients: Int = 0
    @Volatile private var failures = 0

    // Recovery-attempt backoff (audit finding 6, FailureBackoff):
    // failover / startup-sequence attempts from the poll's failure
    // path space out to a 60 s cap instead of re-firing every cycle
    // for hours while the comma sleeps.
    @Volatile private var recoveryAttempts = 0
    @Volatile private var lastRecoveryAttemptMs = 0L

    private fun recoveryBackoffAllows(): Boolean {
        val now = System.currentTimeMillis()
        return if (FailureBackoff.shouldAttempt(now, lastRecoveryAttemptMs, recoveryAttempts)) {
            recoveryAttempts++
            lastRecoveryAttemptMs = now
            true
        } else {
            false
        }
    }
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** Last Galaxy Networks refresh for the connectivity matrix (Addendum 143). */
    @Volatile private var lastNetworksRefreshMonoMs: Long = 0L
    @Volatile private var lastNetworksRefreshEndpoint: String? = null
    @Volatile private var lastNetworksRefreshEpoch: Long = -1L
    @Volatile private var lastCommaNetworkWord: String? = null
    @Volatile private var pendingFlipRefresh: Boolean = false
    private val networksRefreshInFlight =
        java.util.concurrent.atomic.AtomicBoolean(false)

    fun attach(): CommaClient {
        synchronized(this) {
            activeClients++
            start()
        }
        return this
    }

    fun detach() {
        synchronized(this) {
            activeClients = (activeClients - 1).coerceAtLeast(0)
            if (activeClients == 0) {
                stop()
            }
        }
    }

    private val scanner = NetworkScanner(
        context = context,
        isRunning = { running.get() },
        onDiagnostic = { notifyDiagnostic(it) }
    )

    /** Unified learned comma host (host+source+timestamp). */
    private val learnedStore: LearnedCommaHostStore
        get() = scanner.learnedStore

    /**
     * One proven-contact funnel (review): every source that
     * proves the comma at [rawHost] records the learned host
     * and, when the host moved (or a legacy slot is stale),
     * syncs lastLocalAccessIp + comma_ip/last_scanned +
     * per-scope last-known — whichever transport contacts the
     * new DHCP address first. Same-host steady state is
     * throttled inside the store and writes nothing here.
     */
    private fun onProvenLanHost(
        rawHost: String?, source: LearnedCommaHost.Source
    ) {
        val host = LearnedCommaHost.normalize(rawHost) ?: return
        val decision = learnedStore.record(host, source)
        if (decision is LearnedCommaHost.Decision.Learned ||
            host != lastLocalAccessIp || getSavedIp() != host
        ) {
            lastLocalAccessIp = host
            persistLearnedLocalIp(host)
            scanner.rememberLastKnown(host, source, recordLearned = false)
        }
    }

    private val simListener = SimulationEngine.SimListener { packet ->
        if (SimulationEngine.isSimulating) {
            commaFound = true
            // Simulation feeds shared state exactly like a live
            // comma packet, on the producer side (agy round-7
            // F2/F3): freshness, found state and destination
            // adoption all run here, before dispatch.
            NavStateManager.updateTelemetry(packet, commaIp, found = true, isCloud = false)
            mainHandler.post {
                for (l in packetListeners) {
                    try { l.onPacket(packet) } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                }
            }
        }
    }

    @Volatile
    var commaFound: Boolean = false
        private set

    @Volatile
    var commaIp: String? = null
        private set

    @Volatile
    var isGalaxyCloud: Boolean = false
        private set

    // Comma watcher speed limit (comma:8080, WatcherSpeedLimit):
    // Local/Bluetooth only, Bearer token pasted in Phone data.
    private val watcherTokenStore: WatcherTokenStore by lazy {
        WatcherTokenStore.create(context)
    }
    // Phone key relay (PhoneKeyRelay business layer +
    // ParamConnectHttpTransport fetch/auth): pairing learned
    // from the proven watcher 8080 host, registered with
    // bogala.in, relay status read with a Bearer JWT when the
    // watcher is unreachable. Param Connect opt-in only;
    // event-based, no polling of its own.
    private val phoneKeyRelayStore: PhoneKeyRelayStore by lazy {
        PhoneKeyRelayStore.create(context)
    }
    private val phoneKeyRelay: PhoneKeyRelayClient =
        PhoneKeyRelayClient(
            snapshot = {
                PhoneKeyRelayClient.Snapshot(
                    paramConnectOn =
                        NavStateManager.bogalaConnectEnabled &&
                        ParallelTransportPolicy.paramConnectEnabled(
                            NavStateManager.parallelTransports),
                    noComma = Onboarding.savedBranch(context) ==
                        Onboarding.Branch.NO_COMMA ||
                        getConnectionMode() == MODE_PHONE_ONLY
                )
            },
            // Lazy delegate: constructing CommaClient must not
            // touch prefs/Keystore until the relay first runs.
            store = object : PhoneKeyRelayPairingStore {
                override fun pairing() = phoneKeyRelayStore.pairing()
                override fun save(
                    pairing: PhoneKeyRelay.Pairing
                ) = phoneKeyRelayStore.save(pairing)
                override fun isRegistered(
                    pairing: PhoneKeyRelay.Pairing
                ) = phoneKeyRelayStore.isRegistered(pairing)
                override fun markRegistered(
                    pairing: PhoneKeyRelay.Pairing
                ) = phoneKeyRelayStore.markRegistered(pairing)
                override fun cachedToken(
                    pairing: PhoneKeyRelay.Pairing
                ) = phoneKeyRelayStore.cachedToken(pairing)
                override fun saveToken(
                    pairing: PhoneKeyRelay.Pairing,
                    token: PhoneKeyRelay.AccessToken,
                    refreshAtWallMs: Long
                ) = phoneKeyRelayStore.saveToken(
                    pairing, token, refreshAtWallMs
                )
                override fun clearToken() =
                    phoneKeyRelayStore.clearToken()
            },
            bearer = { watcherTokenStore.token() },
            applyStatus = { statusJson ->
                // Existing watcher state, same split as the 8080
                // poller in Cloud/Comma Connect: driving + body
                // only, speed-limit source unchanged. Both apply
                // paths re-check the Param Connect toggle + freshness.
                // Snapshot semantics: a relay payload is the
                // whole reading, so missing driving/body fields
                // are unknown and clear, never keep stale. The
                // driving apply re-checks driving_at freshness
                // against now, so an old stored reading cannot
                // pose as live.
                val now = System.currentTimeMillis()
                val driving =
                    WatcherSpeedLimit.parseDriving(statusJson)
                if (driving != null) {
                    NavStateManager.applyWatcherDrivingState(
                        driving, now
                    )
                } else {
                    NavStateManager.clearWatcherDrivingState(
                        "relay payload has no driving fields"
                    )
                }
                val bodyState = WatcherBodyState.parse(statusJson)
                if (bodyState != null) {
                    NavStateManager.applyWatcherBodyState(bodyState)
                } else {
                    NavStateManager.clearWatcherBodyState(
                        "relay payload has no body fields"
                    )
                }
            }
        )
    @Volatile private var lastWatcherRediscoverMs = 0L
    @Volatile private var watcherRediscoverBackoffMs = 60_000L
    private val watcherRediscoverInFlight =
        java.util.concurrent.atomic.AtomicBoolean(false)
    private val watcherSpeedLimitPoller: WatcherSpeedLimitPoller = WatcherSpeedLimitPoller(
        snapshot = {
            WatcherSpeedLimitPoller.Snapshot(
                mode = getConnectionMode(),
                transport = NavStateManager.activeTransport,
                noComma = Onboarding.savedBranch(context) ==
                    Onboarding.Branch.NO_COMMA,
                // Most-current first: learned-from-comma and live
                // endpoints first (bug 128: stale saved .8 was
                // phone after DHCP, comma moved to .14), then
                // GalaxyLinks.HOTSPOT_GATEWAY (172.31.254.1) before
                // stale saved/scanned fallbacks so driving away from
                // home on the comma hotspot reaches 8080 without
                // timing out on stale home-LAN fallbacks first (bug 129).
                learnedIps = WatcherSpeedLimit.watcherCandidateHosts(
                    learnedFirst = scanner.learnedFirstHost(),
                    liveAndLearned = listOf(
                        getLearnedLocalIp(),
                        NavStateManager.commaIp,
                        commaIp
                    ),
                    savedFallbacks = listOf(
                        getUserLocalIp(),
                        getLastScannedIp()
                    )
                ),
                watcher8080On = ParallelTransportPolicy
                    .paramLocalEnabled(
                        NavStateManager.parallelTransports),
                bogalaConnectOn =
                    NavStateManager.bogalaConnectEnabled
            )
        },
        token = { watcherTokenStore.token() },
        onHostSuccess = { host ->
            // Watcher 8080 proved this host.
            onProvenLanHost(host, LearnedCommaHost.Source.WATCHER)
        },
        onWatcherConnected = { host ->
            phoneKeyRelay.onWatcherConnected(host)
        },
        onWatcherDisconnected = { reason ->
            phoneKeyRelay.onWatcherDisconnected(reason)
        },
        onAllHostsFailed = {
            val now = android.os.SystemClock.elapsedRealtime()
            if ((lastWatcherRediscoverMs == 0L ||
                now - lastWatcherRediscoverMs >
                    watcherRediscoverBackoffMs) &&
                watcherRediscoverInFlight.compareAndSet(false, true)) {
                lastWatcherRediscoverMs = now
                Thread({
                    try {
                    val found = scanner.discover(getLastScannedIp())
                    if (found == null) {
                        watcherRediscoverBackoffMs = minOf(
                            watcherRediscoverBackoffMs * 2, 900_000L)
                    }
                    if (found != null) {
                        watcherRediscoverBackoffMs = 60_000L
                        lastLocalAccessIp = found
                        persistLearnedLocalIp(found)
                        ConnectionJournal.record(
                            ConnectionJournal.CAT_NAV,
                            "watcher rediscovery: comma LAN $found")
                        wakeWatcherSpeedLimitPoller()
                    }
                    } finally {
                        watcherRediscoverInFlight.set(false)
                    }
                }, "watcher-rediscover").apply {
                    isDaemon = true; start() }
            }
        }
    )

    /** Decrypt-valid check (cached): a corrupted blob must not
     *  claim "Token saved" forever (review r1). */
    fun hasWatcherSpeedLimitToken(): Boolean =
        watcherTokenStore.token() != null

    /** Transport/mode change: re-evaluate the 8080 gate now,
     *  not up to a poll later (review r1). */
    fun wakeWatcherSpeedLimitPoller() {
        watcherSpeedLimitPoller.wake()
        // Same transport/mode/network event refreshes the relay
        // (rate-limited inside; no-op while watcher-connected
        // with pairing verified, or Param Connect off).
        phoneKeyRelay.onWake("transport/mode change")
    }

    /**
     * Param Connect (beta) toggle (Phone data, default OFF, persisted):
     * gates watcher driving state + lead-lane suggestion only.
     * Speed limit stays Local/Bluetooth ungated.
     */
    fun setBogalaConnect(enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_BOGALA_CONNECT, enabled).apply()
        NavStateManager.bogalaConnectEnabled = enabled
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "Param Connect (beta) toggle " +
                if (enabled) {
                    "ON: watcher driving state + lane suggestion + " +
                        "My RAV4 top-down active on learned LAN 8080 + bogala.in JWT phone-status relay when comma unreachable"
                } else {
                    "OFF: driving state gated off (speed limit " +
                        "still Local/Bluetooth)"
                }
        )
        if (!enabled) {
            phoneKeyRelay.onParamConnectOff()
            NavStateManager.clearWatcherDrivingState(
                "Param Connect (beta) toggle off"
            )
            // Body/car screen ungated: kept on toggle off.
        }
        wakeWatcherSpeedLimitPoller()
        NavStateManager.notifyChanged()
    }

    /**
     * Primary Galaxy Route is gone (Paramesh, 2026-12-31):
     * parallel transports + drag priority govern serving. A
     * legacy pinned Galaxy mode (Local/Bluetooth/Cloud) would
     * strand the user with no UI back to Auto and priority
     * having no effect, so it migrates to Auto the first time
     * the connection list is used. Comma Connect / phone-only /
     * Sunny modes are software choices, untouched.
     */
    fun migratePinnedGalaxyModeToAuto(persistOnly: Boolean = false) {
        val mode = getConnectionMode()
        if (mode !in setOf(MODE_LOCAL, MODE_BLUETOOTH, MODE_CLOUD,
                SunnyBle.MODE, MODE_COMMA_CONNECT)) return
        val branch = Onboarding.savedBranch(context)
        val galaxyKnown = NavStateManager.isConnected ||
            BleBridgeClient.hasPairingKey(context) ||
            hasDedicatedGalaxyUrl()
        val athenaOnly = branch == null && !galaxyKnown &&
            AthenaNavStore.create(context).isConfigured()
        val starPilot = (branch == null && !athenaOnly) ||
            branch == Onboarding.Branch.STAR_PILOT
        val target = when {
            starPilot && mode in setOf(MODE_LOCAL, MODE_BLUETOOTH,
                MODE_CLOUD, SunnyBle.MODE, MODE_COMMA_CONNECT) ->
                MODE_AUTO
            !starPilot && mode in setOf(MODE_LOCAL, MODE_BLUETOOTH,
                MODE_CLOUD, SunnyBle.MODE) -> MODE_COMMA_CONNECT
            else -> null
        } ?: return
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "connection priority: legacy pinned mode " +
                mode + " migrated to " + target)
        if (persistOnly) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_CONNECTION_MODE, target)
                .apply()
            NavStateManager.connectionMode = target
            setCloudPinnedByUser(false)
            setManualIp("")
        } else {
            setConnectionMode(target)
        }
    }

    /** Toggle one parallel transport; others keep running. */
    @Synchronized fun toggleParallelTransport(transport: ParallelTransport) {
        migratePinnedGalaxyModeToAuto()
        val branch = Onboarding.savedBranch(context)
        val next = ParallelTransportPolicy.toggle(
            NavStateManager.parallelTransports, transport, branch)
        NavStateManager.parallelTransports = next
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(
                KEY_PARALLEL_TRANSPORTS,
                ParallelTransportPolicy.encode(next)).apply()
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            ParallelTransportPolicy.journalLine(next, branch))
        refreshGalaxyPriorityCache()
        if (transport == ParallelTransport.GALAXY_BLE) {
            if (transport !in next) {
                BleBridgeClient.stopMaintainer()
            } else if (BleBridgeClient.hasPairingKey(context)) {
                BleBridgeClient.startIfPaired(context)
            }
        }
        wakeWatcherSpeedLimitPoller()
        applyTransportSelection()
        NavStateManager.notifyChanged()
    }

    /**
     * Save the user's connection priority order (drag reorder in
     * Connection mode). All enabled transports keep running in
     * parallel; this order decides which transport serves data
     * that more than one transport can provide. [branch] is the
     * branch the UI resolved, so hidden transports are not
     * re-appended behind the user's back.
     */
    @Synchronized fun setParallelTransportOrder(
        order: List<ParallelTransport>,
        branch: Onboarding.Branch? = Onboarding.savedBranch(context)
    ) {
        migratePinnedGalaxyModeToAuto()
        val next = ParallelTransportPolicy.normalizeOrder(
            order, branch)
        NavStateManager.parallelTransportOrder = next
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(
                KEY_PARALLEL_TRANSPORT_ORDER,
                ParallelTransportPolicy.encodeOrder(next)).apply()
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "connection priority order=" +
                ParallelTransportPolicy.encodeOrder(next))
        refreshGalaxyPriorityCache()
        // Re-evaluate serving choice under the new priority now.
        applyTransportSelection()
        NavStateManager.notifyChanged()
    }

    // Cached Galaxy priority derivations (review r1/r2):
    // recomputed only when order/enabled set changes, never per
    // heartbeat. Single volatile holder: no torn pairs, and an
    // all-Off state is a non-null empty cache (no lock thrash).
    // Only ENABLED Galaxy transports are eligible to serve.
    private data class GalaxyPriorityCache(
        val paths: List<TransportHealth.Path>,
        val modes: List<String>
    )
    @Volatile private var galaxyPriorityCache:
        GalaxyPriorityCache? = null

    @Synchronized private fun refreshGalaxyPriorityCache():
        GalaxyPriorityCache {
        val enabledGalaxy = ParallelTransportPolicy
            .galaxyByPriority(NavStateManager.parallelTransportOrder)
            .filter { it in NavStateManager.parallelTransports }
        val cache = GalaxyPriorityCache(
            paths = enabledGalaxy.map { transport ->
                when (transport) {
                    ParallelTransport.GALAXY_LOCAL ->
                        TransportHealth.Path.LOCAL
                    ParallelTransport.GALAXY_BLE ->
                        TransportHealth.Path.BLUETOOTH
                    else -> TransportHealth.Path.CLOUD
                }
            },
            modes = enabledGalaxy.mapNotNull {
                ConnectionModeSelection.modeForTransport(it)
            }
        )
        galaxyPriorityCache = cache
        NavStateManager.galaxyPriorityModes = cache.modes
        return cache
    }

    private fun galaxyPriority(): GalaxyPriorityCache =
        galaxyPriorityCache ?: refreshGalaxyPriorityCache()

    /** Enabled Galaxy paths in user priority order. */
    private fun galaxyPriorityPaths(): List<TransportHealth.Path> =
        galaxyPriority().paths

    /** Enabled Galaxy modes in user priority order. */
    private fun galaxyPriorityModes(): List<String> =
        galaxyPriority().modes

    /** Car color (Settings): user picks, car screen paints it. */
    fun setCarColor(argb: Int) {
        if (CarImagePolicy.COLORS.none { it.second == argb }) {
            return
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_CAR_COLOR, argb).apply()
        NavStateManager.carColorArgb = argb
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "car color=${CarImagePolicy.colorName(argb)}"
        )
        NavStateManager.notifyChanged()
    }

    /** Lead-lane threshold mph (Phone data, default 5, 0..20). */
    fun setLeadLaneThresholdMph(mph: Int): Boolean {
        if (mph !in 0..20) return false
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_LEAD_LANE_THRESHOLD_MPH, mph).apply()
        NavStateManager.leadLaneThresholdMph = mph
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "lane suggestion threshold=${mph}mph below limit"
        )
        NavStateManager.notifyChanged()
        return true
    }

    /**
     * Save/clear the optional watcher Bearer token (Settings ->
     * Phone data). LAN endpoint needs no auth now; a saved token
     * is sent if the watcher re-enables auth. Never logged.
     */
    fun setWatcherSpeedLimitToken(token: String?): Boolean {
        val saved = watcherTokenStore.setToken(token)
        if (!saved) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "watcher speed limit: token NOT saved " +
                    "(encryption failed)"
            )
            return false
        }
        val present = watcherTokenStore.hasToken()
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            if (present) {
                "watcher: optional token saved, sent on 8080 polls"
            } else {
                "watcher: token cleared, 8080 polls unauthenticated " +
                    "(LAN no-auth)"
            }
        )
        watcherSpeedLimitPoller.wake()
        NavStateManager.notifyChanged()
        return true
    }

    // ---- Transport layer health table (Param, 2026-11-29) ----
    // The transport layer heartbeats each of the three transports
    // separately and records the outcomes in this layer-2 table;
    // sends and the per-cycle choice select by priority among the
    // healthy (see TransportHealth). The table persists across
    // restarts (warm start): app open reloads the last healthy
    // state + learned addresses and the beats re-verify them.
    private val transportTableLock = Any()

    @Volatile
    private var transportTable: TransportHealth.Table = TransportHealth.Table()

    /** The current transport health table (read-only snapshot). */
    fun transportSnapshot(): TransportHealth.Table = transportTable

    /** Applies a pure [TransportHealth] transition to the table and
     *  persists it when it actually changed. */
    @Volatile
    private var lastTransportTablePersistMs = 0L

    private fun updateTransportTable(transform: (TransportHealth.Table) -> TransportHealth.Table) {
        synchronized(transportTableLock) {
            val next = transform(transportTable)
            if (next == transportTable) return
            val now = System.currentTimeMillis()
            // I-10: a beat timestamp alone is not worth a prefs
            // write every poll cycle; persist on semantic change
            // (configured/address/healthy set) or every 30 s.
            val persist = !TransportHealth.sameSemantics(transportTable, next, now) ||
                now - lastTransportTablePersistMs >= 30_000L
            transportTable = next
            if (persist) {
                lastTransportTablePersistMs = now
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_TRANSPORT_TABLE, TransportHealth.encode(next)).apply()
            }
        }
    }

    /** Records one heartbeat outcome for [path] in the table. */
    private fun recordTransportBeat(path: TransportHealth.Path, ok: Boolean, reachedIp: String? = null) {
        val now = System.currentTimeMillis()
        updateTransportTable { TransportHealth.onBeat(it, path, ok, now, reachedIp) }
        if (ok) NavStateManager.noteCommaContact(
            when (path) {
                TransportHealth.Path.LOCAL -> NavStateManager.TransportType.IP
                TransportHealth.Path.BLUETOOTH -> NavStateManager.TransportType.BLUETOOTH
                TransportHealth.Path.CLOUD -> NavStateManager.TransportType.CLOUD
            }
        )
    }

    /** The health-table path the heartbeat-identified transport
     *  corresponds to, or null when none is identified yet. */
    private fun servingTransportPath(): TransportHealth.Path? =
        when (NavStateManager.activeTransport) {
            NavStateManager.TransportType.IP -> TransportHealth.Path.LOCAL
            NavStateManager.TransportType.BLUETOOTH -> TransportHealth.Path.BLUETOOTH
            NavStateManager.TransportType.CLOUD -> TransportHealth.Path.CLOUD
            else -> null
        }

    /** Serving path for a quiet heartbeat, inferring from the
     *  endpoint when no transport is identified yet. */
    private fun quietBeatPath(endpoint: String): TransportHealth.Path =
        servingTransportPath() ?: if (GalaxyCloudHost.isCloudEndpoint(endpoint)) {
            TransportHealth.Path.CLOUD
        } else {
            TransportHealth.Path.LOCAL
        }

    /**
     * Records a heartbeat served by [endpoint] (quiet poll / serving
     * fetch). Presence reads contact for the ACTIVE transport, so
     * when none is identified yet the inferred transport is adopted
     * BEFORE stamping (r4 HIGH) — otherwise the beat lands on a key
     * activeTransport does not point to and comma UI stays hidden
     * in standalone despite fresh contact.
     */
    private fun recordServingBeat(endpoint: String, ok: Boolean) {
        val path = quietBeatPath(endpoint)
        if (ok && NavStateManager.activeTransport ==
            NavStateManager.TransportType.NONE
        ) {
            NavStateManager.setActiveTransport(
                when (path) {
                    TransportHealth.Path.LOCAL -> NavStateManager.TransportType.IP
                    TransportHealth.Path.BLUETOOTH ->
                        NavStateManager.TransportType.BLUETOOTH
                    TransportHealth.Path.CLOUD -> NavStateManager.TransportType.CLOUD
                },
                TransportArbiter.Source.HEARTBEAT
            )
        }
        if (ok && path == TransportHealth.Path.LOCAL) {
            // Successful Galaxy-over-LAN contact relearns the
            // host (throttled inside the store).
            onProvenLanHost(
                endpoint, LearnedCommaHost.Source.GALAXY_LOCAL)
        }
        recordTransportBeat(
            path, ok,
            reachedIp = if (path == TransportHealth.Path.LOCAL) {
                endpoint.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
            } else {
                null
            }
        )
    }

    /**
     * Keeps the table's configured flags in step with setup state:
     * Local counts as configured when an address is known or the
     * LAN may be scanned; Bluetooth when its pairing key exists;
     * Cloud when link + password exist (TransportReadiness rules).
     */
    private fun refreshTransportConfigured() {
        val localKnown = transportTable.local.localIp != null || lastLocalAccessIp != null ||
            getSavedIp() != null || getLastScannedIp() != null || getUserLocalIp() != null
        val btReady = BleBridgeClient.hasPairingKey(context)
        val cloudReady = isCloudConfigured()
        val lanAllowed = scanner.lanScanAllowed()
        updateTransportTable { t ->
            var next = TransportHealth.onConfigured(
                t, TransportHealth.Path.LOCAL, localKnown || lanAllowed
            )
            next = TransportHealth.onConfigured(next, TransportHealth.Path.BLUETOOTH, btReady)
            next = TransportHealth.onConfigured(next, TransportHealth.Path.CLOUD, cloudReady)
            next
        }
    }

    // ---- Transport beats (Param, 2026-11-29) ----
    // The transport layer heartbeats EACH transport separately and
    // continuously, in parallel, so a healthy transport is always
    // ready before the application needs to send. The serving
    // path's beat is the telemetry fetch itself (recorded in the
    // poll loop); the beats below cover the non-serving paths.
    // Beat discipline: short per-path timeouts and a per-path
    // in-flight guard — a beat never piles up behind a slow one.

    /** I-10: last explicit beat launch per path (cadence gate). */
    private val lastBeatLaunchMs = java.util.concurrent.ConcurrentHashMap<TransportHealth.Path, Long>()

    private val localBeatInFlight = AtomicBoolean(false)
    private val btBeatInFlight = AtomicBoolean(false)
    private val cloudBeatInFlight = AtomicBoolean(false)

    private fun beatGuard(path: TransportHealth.Path): AtomicBoolean = when (path) {
        TransportHealth.Path.LOCAL -> localBeatInFlight
        TransportHealth.Path.BLUETOOTH -> btBeatInFlight
        TransportHealth.Path.CLOUD -> cloudBeatInFlight
    }

    /** Runs one heartbeat on [path] and records the outcome in the
     *  table. Returns the outcome. Callers own the threading; the
     *  per-path guard is the caller's to hold (see
     *  [launchTransportBeat]) or to respect (burst / race paths). */
    private fun beatPathOnce(path: TransportHealth.Path): Boolean =
        when (path) {
            TransportHealth.Path.LOCAL -> {
                val ip = beatLocalOnce()
                recordTransportBeat(path, ip != null, ip)
                ip != null
            }
            TransportHealth.Path.BLUETOOTH ->
                beatBluetoothOnce().also { recordTransportBeat(path, it) }
            TransportHealth.Path.CLOUD ->
                beatCloudOnce().also { recordTransportBeat(path, it) }
        }

    /** Fires one beat for [path] on its own thread, unless a beat
     *  for that path is already in flight (no pile-up). */
    private fun launchTransportBeat(path: TransportHealth.Path) {
        val guard = beatGuard(path)
        if (!guard.compareAndSet(false, true)) return
        lastBeatLaunchMs[path] = System.currentTimeMillis()
        launchWorker("comma-beat-$path") {
            var ok = false
            try {
                ok = beatPathOnce(path)
            } catch (e: Exception) {
                Log.w(TAG, "Transport beat for $path failed: ${e.message}")
            } finally {
                guard.set(false)
            }
            // Wake the poll loop when Bluetooth proof LANDS, not
            // when the beat launches (review H3): interrupting at
            // launch made the loop re-check before health updated
            // and wait a full extra cycle.
            if (ok && path == TransportHealth.Path.BLUETOOTH &&
                getConnectionMode() == MODE_AUTO
            ) {
                thread?.interrupt()
            }
        }
    }

    /**
     * The Local path's heartbeat: probe addresses in trust order —
     * the learned address first (the comma's own report), then the
     * saved ones — and only then the quick LAN check (saved/per-
     * scope addresses + gateway guesses). Returns the verified
     * comma address or null. The full-subnet discover() is a
     * startup/background fallback, never a beat.
     */
    private fun beatLocalOnce(): String? {
        if (!scanner.lanScanAllowed()) return null
        val plan = scanner.currentPlan()
        val candidates = LearnedCommaHost.order(
            scanner.learnedFirstHost(plan),
            listOf(
                transportTable.local.localIp,
                lastLocalAccessIp,
                getSavedIp(),
                getLastScannedIp(),
                getUserLocalIp()
            ).filter {
                it != null && (LanScanScope.scopeOf(it, plan) != null ||
                    LearnedCommaHost.isCgnat(it))
            }
        )
        for (candidate in candidates) {
            if (scanner.isPortOpen(candidate) && scanner.verifyComma(candidate)) {
                onProvenLanHost(
                    candidate, LearnedCommaHost.Source.GALAXY_LOCAL)
                return candidate
            }
        }
        return scanner.quickCheckLan(candidates.toSet())
    }

    /**
     * The Bluetooth path's heartbeat: a real device-state request
     * over the connected bridge, bounded by the beat timeout. A
     * disconnected bridge is simply a failed beat — (re)connecting
     * stays with the bridge maintainer, never with a beat.
     */
    private fun beatBluetoothOnce(): Boolean {
        val ble = BleBridgeClient.getConnectedClient() ?: return false
        return try {
            val resp = ble.request(
                method = "GET",
                path = "/api/device/state",
                headers = mapOf("Accept" to "application/json"),
                timeoutMs = TRANSPORT_BEAT_TIMEOUT_MS
            )
            resp.status == 200
        } catch (e: Exception) {
            Log.d(TAG, "Bluetooth transport beat failed: ${e.message}")
            false
        }
    }

    /**
     * I-10: Bluetooth counts as usable only when a device-state
     * request over the bridge has succeeded — GATT-connected alone
     * proves nothing about the comma answering. True when the
     * health table already holds a fresh Bluetooth success, or one
     * explicit beat now succeeds (cadence-gated so a dead bridge is
     * not re-beaten every poll cycle).
     */
    private fun bluetoothProven(): Boolean {
        if (!BleBridgeClient.isSharedClientConnected()) return false
        fun healthyNow() = TransportHealth.isHealthy(
            transportSnapshot(), TransportHealth.Path.BLUETOOTH,
            System.currentTimeMillis()
        )
        if (healthyNow()) return true
        // Review H3/H4: every Bluetooth beat runs under the same
        // in-flight guard. If a beat is already running (e.g. the
        // one onConnectionStateChanged just launched), WAIT for
        // it (bounded by the beat timeout) and read its result —
        // never start a second concurrent GATT request, and never
        // report "not proven" merely because proof is in flight.
        // Non-blocking: a beat in flight will land in the health
        // table and wake the poll loop; never stall polling here.
        if (btBeatInFlight.get()) return healthyNow()
        val now = System.currentTimeMillis()
        if (now - (lastBeatLaunchMs[TransportHealth.Path.BLUETOOTH] ?: 0L) <
            TransportHealth.beatIntervalMs(TransportHealth.Path.BLUETOOTH)
        ) return false
        if (!btBeatInFlight.compareAndSet(false, true)) {
            // Lost the race to a just-launched beat: its result
            // lands in the table; do not double-beat.
            return healthyNow()
        }
        lastBeatLaunchMs[TransportHealth.Path.BLUETOOTH] = now
        return try {
            beatPathOnce(TransportHealth.Path.BLUETOOTH)
        } finally {
            btBeatInFlight.set(false)
        }
    }

    /** Poll-thread-safe [bluetoothProven]: table lookup only; when
     * unproven, launches the cadence-gated beat in the background
     * (its landing wakes the poll loop) instead of blocking polling
     * behind BleBridgeClient.clientMutex for a maintainer connect. */
    private fun bluetoothProvenNonBlocking(): Boolean {
        if (!BleBridgeClient.isSharedClientConnected()) return false
        if (TransportHealth.isHealthy(
                transportSnapshot(), TransportHealth.Path.BLUETOOTH,
                System.currentTimeMillis()
            )
        ) return true
        val now = System.currentTimeMillis()
        if (now - (lastBeatLaunchMs[TransportHealth.Path.BLUETOOTH] ?: 0L) >=
            TransportHealth.beatIntervalMs(TransportHealth.Path.BLUETOOTH)
        ) {
            launchTransportBeat(TransportHealth.Path.BLUETOOTH)
        }
        return false
    }

    /** One GET /api/local-access over the Galaxy Cloud session with
     *  beat-sized timeouts. Returns (httpCode, reportedIps?). */
    private fun cloudLocalAccessBeatRequest(): Pair<Int, List<String>?> {
        val token = GalaxyCloudSession.currentToken()?.takeIf { it.isNotEmpty() }
            ?: return Pair(-1, null)
        val base = getGalaxyCloudBase().trimEnd('/')
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$base/api/local-access").openConnection() as HttpURLConnection).apply {
                connectTimeout = TRANSPORT_BEAT_TIMEOUT_MS.toInt()
                readTimeout = TRANSPORT_BEAT_TIMEOUT_MS.toInt()
                instanceFollowRedirects = false
                setRequestProperty("Cookie", "${GalaxyCloudSession.COOKIE_NAME}=$token")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            if (code != 200) return Pair(code, null)
            val body = BoundedIo.readText(conn.inputStream)
            Pair(200, BleFailover.parseLocalAccessIps(JSONObject(body)))
        } catch (e: Exception) {
            Log.d(TAG, "Cloud transport beat failed: ${e.message}")
            Pair(-1, null)
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * The Cloud path's heartbeat: the same local-access fetch the
     * IP learn uses — a 200 proves the path AND hands Local the
     * comma's current address (via [applyLearnedLocalIps], which
     * feeds the table's onLearnedIp). Robustness (Param,
     * 2026-11-29): on a 401 — or when no session token exists at
     * all — the beat renews the session itself (the App Key
     * re-pairs via the last local connection) and retries once,
     * instead of the silent skip the scan-time learn used to do.
     */
    private fun beatCloudOnce(): Boolean {
        if (!isCloudConfigured()) return false
        var (code, ips) = cloudLocalAccessBeatRequest()
        val needsRenewal = code == 401 ||
            (code == -1 && GalaxyCloudSession.currentToken() == null)
        if (needsRenewal && GalaxyCloudSession.relogin(getGalaxyCloudBase(), true)) {
            val retry = cloudLocalAccessBeatRequest()
            code = retry.first
            ips = retry.second
        }
        if (code == 200 && !ips.isNullOrEmpty()) {
            applyLearnedLocalIps(ips, LearnedCommaHost.Source.GALAXY_CLOUD)
        }
        return code == 200
    }

    /**
     * Per-cycle beat scheduler (AUTO only): Bluetooth and Cloud
     * are beaten whenever they are configured and not serving —
     * Local's non-serving beat is the background probe in
     * [trackLocalAvailability], which records into the same table.
     * Quiet-while-updating still applies: a pending software
     * update means heartbeat-only, so no extra beats run.
     */
    private fun runTransportBeats() {
        if (getConnectionMode() != MODE_AUTO) return
        refreshTransportConfigured()
        if (NavStateManager.softwareUpdatePending) return
        val serving = servingTransportPath()
        val table = transportSnapshot()
        val now = System.currentTimeMillis()
        // I-10: spaced beats, never the serving path (its poll fetch
        // is the heartbeat), never every poll cycle.
        for (path in galaxyPriorityPaths()) {
            if (path == TransportHealth.Path.LOCAL) continue
            if (TransportHealth.shouldBeat(
                    table, path, serving, lastBeatLaunchMs[path] ?: 0L, now
                )
            ) {
                launchTransportBeat(path)
            }
        }
    }

    /**
     * The per-cycle transport choice (Param, 2026-11-29): the
     * heartbeat-derived health table selects by priority
     * (Local > Bluetooth > Cloud) among the healthy, and an upward
     * move applies immediately — the same promotion-only contract
     * as the tracked-availability choice beside it (downward moves
     * stay failure-driven in the poll loop). This is what makes
     * the table the transport layer's identifier: availability is
     * proven by each path's own beats, not inferred at send time.
     */
    /**
     * Review H5: commit a transport switch ARBITER-FIRST. The
     * rejectable sources (PROMOTION/SELECTION/EVENT) go through
     * here: endpoint state (commaIp/isGalaxyCloud/KEY_IP via
     * [saveIp]), commaFound/failures and the "switched" diagnostic
     * are applied ONLY when the arbiter accepts — a rejected
     * promotion can no longer strand polls on the rejected
     * transport's endpoint while activeTransport stays put.
     * Authoritative sources (MANUAL/MODE_PIN/STARTUP/HEARTBEAT/
     * FAILOVER) cannot be rejected by construction (see
     * TransportArbiter.decide), so their call sites may set state
     * directly.
     */
    private fun commitTransportSwitch(
        transport: NavStateManager.TransportType,
        source: TransportArbiter.Source,
        endpoint: String? = null,
        saveEndpoint: Boolean = false,
        diagnostic: String? = null,
        apply: () -> Unit = {}
    ): Boolean {
        // Endpoint first, then transport commit, under one lock so
        // observers never see new transport + old endpoint; roll
        // the endpoint back if the arbiter rejects.
        synchronized(transportSwitchLock) {
            val prevIp = commaIp; val prevCloud = isGalaxyCloud
            if (endpoint != null) {
                commaIp = endpoint
                isGalaxyCloud = GalaxyCloudHost.isCloudEndpoint(endpoint)
            }
            if (!NavStateManager.setActiveTransport(transport, source)) {
                commaIp = prevIp; isGalaxyCloud = prevCloud
                Log.i(TAG, "Transport switch to $transport ($source) rejected: " +
                    NavStateManager.lastTransportRejection)
                return false
            }
            if (endpoint != null && saveEndpoint) saveIp(endpoint)
            commaFound = true
            failures = 0
            apply()
        }
        diagnostic?.let { notifyDiagnostic(it) }
        return true
    }

    /** Serving Galaxy transport toggled Off: tear down to NONE
     *  under the transport switch lock (review r3). */
    private fun tearDownIfCurrentDisabled() {
        val current = NavStateManager.activeTransport
        val currentMode = when (current) {
            NavStateManager.TransportType.IP -> MODE_LOCAL
            NavStateManager.TransportType.BLUETOOTH -> MODE_BLUETOOTH
            NavStateManager.TransportType.CLOUD -> MODE_CLOUD
            else -> null
        } ?: return
        if (currentMode in galaxyPriorityModes()) return
        synchronized(transportSwitchLock) {
            if (NavStateManager.activeTransport != current) return
            commaFound = false
            NavStateManager.commaFound = false
            isGalaxyCloud = false
            commaIp = null
            failures = 0
            NavStateManager.setActiveTransport(
                NavStateManager.TransportType.NONE,
                TransportArbiter.Source.FAILOVER)
        }
        notifyDiagnostic(
            "Transport layer: $current toggled off \u2014 " +
                "stopped serving on it")
    }

    private fun applyTransportSelection() {
        tryApplyTransportSelection()
        // Whatever the selection attempt did (no healthy path,
        // early return, rejected switch), a disabled serving
        // transport must not keep serving.
        tearDownIfCurrentDisabled()
    }

    private fun tryApplyTransportSelection() {
        if (getConnectionMode() != MODE_AUTO) return
        val priority = galaxyPriority()
        val selected = TransportHealth.select(transportSnapshot(), System.currentTimeMillis(), priority.paths)
        if (selected == null) return
        val selectedType = when (selected) {
            TransportHealth.Path.LOCAL -> NavStateManager.TransportType.IP
            TransportHealth.Path.BLUETOOTH -> NavStateManager.TransportType.BLUETOOTH
            TransportHealth.Path.CLOUD -> NavStateManager.TransportType.CLOUD
        }
        val current = NavStateManager.activeTransport
        if (selectedType == current) return
        if (!TransportReadiness.outranks(selectedType, current, priority.modes)) return
        when (selected) {
            TransportHealth.Path.LOCAL -> {
                val ip = transportSnapshot().local.localIp ?: lastProbedLocalIp ?: return
                commitTransportSwitch(
                    NavStateManager.TransportType.IP,
                    TransportArbiter.Source.SELECTION,
                    endpoint = ip, saveEndpoint = true,
                    diagnostic = "Transport layer: Local is healthy — switched to Local ($ip:8082)"
                ) { saveLastScannedIp(ip) }
            }
            TransportHealth.Path.BLUETOOTH -> {
                if (!BleBridgeClient.isSharedClientConnected()) return
                commitTransportSwitch(
                    NavStateManager.TransportType.BLUETOOTH,
                    TransportArbiter.Source.SELECTION,
                    diagnostic = "Transport layer: Bluetooth is healthy — switched to Bluetooth"
                ) {
                    if (isGalaxyCloud) {
                        isGalaxyCloud = false
                        commaIp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            .getString(KEY_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
                            ?: "127.0.0.1"
                    }
                    lastLocalAccessLearnMs = 0L; lastHeartbeatLearnMs = 0L
                }
            }
            TransportHealth.Path.CLOUD -> {
                val cloudUrl = getGalaxyCloudBase()
                commitTransportSwitch(
                    NavStateManager.TransportType.CLOUD,
                    TransportArbiter.Source.SELECTION,
                    endpoint = cloudUrl, saveEndpoint = true,
                    diagnostic = "Transport layer: Galaxy Cloud is healthy — switched to Galaxy Cloud"
                )
            }
        }
    }

    /**
     * Wake-up burst (Param, 2026-11-29): ONE immediate parallel
     * heartbeat round, fired by the transport layer when a send
     * finds nothing healthy — never an app-level multi-send. The
     * send then goes on whatever answered, or queues as before
     * when nothing did. A path whose beat is already in flight is
     * not re-beaten; the burst just runs the others and waits for
     * the round to settle.
     */
    private fun beatAllPathsNow() {
        refreshTransportConfigured()
        val paths = galaxyPriorityPaths()
        val latch = java.util.concurrent.CountDownLatch(paths.size)
        for (path in paths) {
            val guard = beatGuard(path)
            if (!guard.compareAndSet(false, true)) {
                latch.countDown()
                continue
            }
            lastBeatLaunchMs[path] = System.currentTimeMillis()
            Thread({
                try {
                    beatPathOnce(path)
                } catch (e: Exception) {
                    Log.w(TAG, "Wake-up burst beat for $path failed: ${e.message}")
                } finally {
                    guard.set(false)
                    latch.countDown()
                }
            }, "comma-burst-$path").apply { isDaemon = true }.start()
        }
        try {
            latch.await(STARTUP_BEAT_ROUND_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** The send base (SgGalaxyClient form) for a health-table path. */
    private fun endpointForSendPath(path: TransportHealth.Path): String? = when (path) {
        TransportHealth.Path.LOCAL -> {
            val ip = transportSnapshot().local.localIp ?: lastLocalAccessIp
                ?: getLastScannedIp() ?: getUserLocalIp()
            ip?.let { SgGalaxyClient.baseUrlFor(it) }
        }
        TransportHealth.Path.BLUETOOTH -> {
            // A Bluetooth send rides the bridge; its client base is
            // the comma's local base and the CHANNEL is carried
            // explicitly in the RescueTarget (I-03).
            val savedLocal = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
                ?: "127.0.0.1"
            SgGalaxyClient.baseUrlFor(savedLocal)
        }
        TransportHealth.Path.CLOUD -> getGalaxyCloudBase()
    }

    /**
     * The transport layer's send-rescue answer (Param, 2026-11-29):
     * a nav-action send to [failedBase] never arrived (-1), so
     * return the base of the next healthy transport — healthy
     * paths in priority order, skipping the failed one and any
     * whose base is the very base that just failed. When nothing
     * is healthy, fire the wake-up burst first and decide again.
     * Null means no rescue exists; the caller keeps its -1 and the
     * send queues as before.
     */
    fun nextHealthyEndpoint(
        failedBase: String,
        failedChannel: SgGalaxyClient.Channel
    ): RescueTarget? {
        // I-03: the failed path comes from the channel the attempt
        // actually used — a BLE send's base is a local URL and used
        // to be misread as a Local failure.
        val failedPath = RescueTarget.failedPath(
            failedChannel, failedBase, NavStateManager.activeTransport
        )
        var candidates = TransportHealth.healthyPaths(
            transportSnapshot(), System.currentTimeMillis(),
            galaxyPriorityPaths()
        ).filter { it != failedPath }
        if (candidates.isEmpty()) {
            beatAllPathsNow()
            candidates = TransportHealth.healthyPaths(
                transportSnapshot(), System.currentTimeMillis(),
                galaxyPriorityPaths()
            ).filter { it != failedPath }
        }
        for (path in candidates) {
            val endpoint = endpointForSendPath(path) ?: continue
            // Same base on a DIFFERENT channel is a real rescue
            // (e.g. HTTP to the local base failed, BLE to the same
            // base is a different path); same base + same channel
            // is not.
            val target = RescueTarget.forPath(path, endpoint)
            if (endpoint == failedBase && target.channel == failedChannel) continue
            notifyDiagnostic(
                "Transport layer: send never arrived — rescuing once via $path (${target.channel})"
            )
            return target
        }
        return null
    }

    @Volatile
    var mapboxToken: String? = null
        private set

    /** The phone's own Google API key (Param, 2026-11-18), mirroring [mapboxToken]. */
    @Volatile
    var googleApiKey: String? = null
        private set

    // ---- SecretGoodStarPilot typed-API mode ----
    // Mode is probed per endpoint (GET /api/navigation/status -> 200 means SG)
    // and cached. I-13: entries carry a timestamp and expire
    // (positive 10 min, negative 10 s — a legacy endpoint used to
    // be re-probed every poll, and a positive entry lived forever,
    // so DHCP reassigning the address to a different device
    // inherited the old comma's SG classification). Entries are
    // also evicted on fetch failure/disconnect and on stop(), so
    // rediscovery always re-probes. Galaxy Cloud endpoints count
    // as SG only when a Galaxy password is saved (session sign-in
    // via GalaxyCloudSession).
    private data class GalaxyModeEntry(val isSg: Boolean, val probedAtMs: Long)

    // ConcurrentHashMap + single volatile holder: stop()/unpair
    // run on caller threads while the poll loop reads/writes.
    private val galaxyModeCache = ConcurrentHashMap<String, GalaxyModeEntry>()

    private data class PendingProbe(
        val endpoint: String,
        val status: SgGalaxyClient.NavStatusResponse,
        val probedAtMs: Long
    )

    @Volatile
    private var pendingProbe: PendingProbe? = null

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    /** I-13: drop one endpoint's cached classification + probe snapshot. */
    private fun evictGalaxyMode(endpoint: String?) {
        if (endpoint != null) galaxyModeCache.remove(endpoint)
        if (pendingProbe?.endpoint == endpoint) pendingProbe = null
    }

    /** I-13: drop every cached classification (disconnect/stop). */
    private fun evictAllGalaxyModes() {
        galaxyModeCache.clear()
        pendingProbe = null
    }
    private var sgClient: SgGalaxyClient? = null
    private var sgClientBase: String? = null
    private var sgPollCount = 0
    private var lastSgDeviceStateFetchMs = 0L

    // Connection journal: heartbeat outage tracking (transitions
    // only — a lost beat and the recovery, never per-beat lines).
    private var heartbeatLostSinceMs = 0L
    private var heartbeatMissedBeats = 0
    private var lastSlcFetchMs = 0L
    private var lastSlowPollMs = 0L
    private var slcNullStreak = 0
    private var lastSgDeviceState: String? = null

    // I-12: set by fetchSgTelemetry when this poll was a
    // software-update quiet poll (heartbeat only, null packet by
    // design) so runLoop does not count it as a fetch failure /
    // trigger failover.
    @Volatile
    private var sgQuietPoll = false
    private var sgRoutePublished = false
    private var cloudSgNoticeShown = false
    private var cloudAuthNoticeShown = false

    init {
        GalaxyCloudSession.init(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        mapboxToken = prefs.getString(KEY_MAPBOX_TOKEN, null)
        googleApiKey = prefs.getString(KEY_GOOGLE_API_KEY, null)
        NavStateManager.googleApiKey = googleApiKey
        // Upgrade migration: a valid key saved before saving
        // auto-enabled the gate left the toggle at its default off
        // and Google silently never fired. Turn it on once —
        // unless the user has since made an explicit choice
        // (KEY_USE_PHONE_GOOGLE_KEY_EXPLICIT), which always wins,
        // so an explicit opt-out is never overridden. Persisting
        // the marker makes the migration one-shot.
        val storedGate = prefs.getBoolean(KEY_USE_PHONE_GOOGLE_KEY, false)
        val explicitGateChoice =
            prefs.getBoolean(KEY_USE_PHONE_GOOGLE_KEY_EXPLICIT, false)
        val migratedGate = PhoneGoogle.migratedGateEnabled(
            googleApiKey, storedGate, explicitGateChoice
        )
        NavStateManager.usePhoneGoogleKey = migratedGate
        if (migratedGate != storedGate ||
            (migratedGate && !explicitGateChoice)
        ) {
            prefs.edit()
                .putBoolean(KEY_USE_PHONE_GOOGLE_KEY, migratedGate)
                .putBoolean(KEY_USE_PHONE_GOOGLE_KEY_EXPLICIT, true)
                .apply()
            if (migratedGate && !storedGate) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_HTTP,
                    "google gate auto-enabled on upgrade: " +
                        "valid saved key, no explicit opt-out"
                )
            }
        }
        NavStateManager.phoneMapSource = PhoneGoogle.sanitizeMapSource(
            prefs.getString(KEY_PHONE_MAP_SOURCE, null)
        )
        NavStateManager.phoneDirectionProviders =
            (prefs.getStringSet(KEY_PHONE_DIRECTION_PROVIDERS, null)
                ?.mapNotNull { runCatching { PhoneSourceOrder.Source.valueOf(it) }.getOrNull() }
                ?.toSet()?.takeIf { it.isNotEmpty() }
                ?: PhoneSourceOrder.ORDER.toSet())
        NavStateManager.phoneProviderOrder = PhoneSourceOrder.sanitizeOrderNames(
            prefs.getString(KEY_PHONE_PROVIDER_ORDER, null)?.split(","))
        NavStateManager.usePhoneSpeed = prefs.getBoolean(KEY_USE_PHONE_SPEED, false)
        NavStateManager.usePhoneLocation = prefs.getBoolean(KEY_USE_PHONE_LOCATION, false)
        NavStateManager.usePhoneLocationToComma = prefs.getBoolean(KEY_USE_PHONE_LOCATION_TO_COMMA, false)
        NavStateManager.usePhoneMapboxKey = prefs.getBoolean(KEY_USE_PHONE_MAPBOX_KEY, false)
        // Default ON (2026-12-14): speed limit showed "--" because
        // this toggle defaulted off, unlike signals/stops. Only
        // affects installs that never set it; explicit off stays off.
        NavStateManager.usePhoneSpeedLimit =
            if (!prefs.getBoolean(KEY_SPEED_LIMIT_DEFAULT_ON_MIGRATED, false)) {
                // One-time: Mapbox gate may have persisted an
                // involuntary false; restore default ON once.
                prefs.edit()
                    .putBoolean(KEY_SPEED_LIMIT_DEFAULT_ON_MIGRATED, true)
                    .putBoolean(KEY_USE_PHONE_SPEED_LIMIT, true).apply()
                true
            } else {
                prefs.getBoolean(KEY_USE_PHONE_SPEED_LIMIT, true)
            }
        NavStateManager.usePhoneRoute = prefs.getBoolean(KEY_USE_PHONE_ROUTE, false)
        NavStateManager.usePhoneSearch = prefs.getBoolean(KEY_USE_PHONE_SEARCH, false)
        NavStateManager.usePhone3d = prefs.getBoolean(KEY_USE_PHONE_3D, false)
        NavStateManager.usePhoneTraffic = prefs.getBoolean(KEY_USE_PHONE_TRAFFIC, false)
        NavStateManager.usePhoneSignals = prefs.getBoolean(KEY_USE_PHONE_SIGNALS, true)
        NavStateManager.usePhoneStops = prefs.getBoolean(KEY_USE_PHONE_STOPS, true)
        NavStateManager.usePhoneVectorMap = prefs.getBoolean(KEY_USE_PHONE_VECTOR_MAP, false)
        NavStateManager.bogalaConnectEnabled =
            prefs.getBoolean(KEY_BOGALA_CONNECT, false)
        NavStateManager.carColorArgb = prefs.getInt(
            KEY_CAR_COLOR, CarImagePolicy.DEFAULT_COLOR)
            .takeIf { stored ->
                CarImagePolicy.COLORS.any { it.second == stored }
            } ?: CarImagePolicy.DEFAULT_COLOR
        NavStateManager.parallelTransports =
            ParallelTransportPolicy.decode(
                prefs.getString(KEY_PARALLEL_TRANSPORTS, null),
                Onboarding.savedBranch(context))
        NavStateManager.parallelTransportOrder =
            ParallelTransportPolicy.decodeOrder(
                prefs.getString(KEY_PARALLEL_TRANSPORT_ORDER, null),
                Onboarding.savedBranch(context))
        refreshGalaxyPriorityCache()
        migratePinnedGalaxyModeToAuto(persistOnly = true)
        NavStateManager.leadLaneThresholdMph =
            prefs.getInt(
                KEY_LEAD_LANE_THRESHOLD_MPH,
                LeadLaneSuggestion.DEFAULT_THRESHOLD_MPH
            ).coerceIn(0, 20)
        NavStateManager.connectionMode = getConnectionMode()
        Onboarding.migrateBranchIfUnknown(context)
        NavStateManager.noteSavedBranch(
            Onboarding.savedBranch(context))
        // Warm start (Param, 2026-11-29): reload the last transport
        // health table — configured flags, last outcomes and the
        // learned Local address — so this run starts from the last
        // known state; the beats re-verify it before any send
        // trusts it (freshness is time-based, so a remembered
        // success is never healthy until a new beat lands).
        transportTable = TransportHealth.decode(prefs.getString(KEY_TRANSPORT_TABLE, null))
        SimulationEngine.addListener(simListener)
    }

    @Volatile
    private var gpsSpeedMs: Double = 0.0

    @Volatile
    private var lastPhoneGps: GpsPosition? = null

    private var locationManager: LocationManager? = null

    @Volatile
    private var gpsRunning = false

    /**
     * Phone GPS is Phone Data (audit finding 7): this client's
     * listener may run ONLY while a phone-location toggle is on —
     * "Use phone location" (map position) or "Phone location ->
     * Comma" (the feed). Before the fix it registered 500 ms
     * updates on GPS+NETWORK+FUSED at every start, toggles or not,
     * and wrote every fix into shared state.
     */
    private fun phoneGpsAllowed(): Boolean =
        // GPS registration serves the phone's own navigation and
        // displays too, so the Cloud send-gate does not apply here
        // (Addendum 176): the feeder itself refuses to SEND on
        // Cloud (PhoneGpsFeeder's own phoneDataAllowed checks).
        (NavStateManager.usePhoneLocation || NavStateManager.usePhoneLocationToComma)

    private fun ensureGpsGate() {
        val want = phoneGpsAllowed()
        if (want && (!gpsRunning || locationManager == null)) {
            startGps()
            gpsRunning = true
        } else if (!want && gpsRunning) {
            try {
                locationManager?.removeUpdates(locationListener)
            } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
            gpsRunning = false
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (!phoneGpsAllowed()) return
            if (location.hasSpeed()) gpsSpeedMs = location.speed.toDouble()
            val gps = GpsPosition(
                latitude = location.latitude,
                longitude = location.longitude,
                bearing = if (location.hasBearing()) location.bearing.toDouble() else (lastPhoneGps?.bearing ?: 0.0),
                speed = if (location.hasSpeed()) location.speed.toDouble() else 0.0,
                hasFix = true
            )
            lastPhoneGps = gps
            NavStateManager.updateGps(gps)
        }

        @Deprecated("Deprecated in API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    fun setListener(listener: PacketListener?) {
        packetListeners.clear()
        if (listener != null) packetListeners.add(listener)
    }

    fun addListener(listener: PacketListener) {
        if (!packetListeners.contains(listener)) packetListeners.add(listener)
    }

    fun removeListener(listener: PacketListener) {
        packetListeners.remove(listener)
    }

    fun setDiagnosticListener(listener: DiagnosticListener?) {
        this.diagnosticListener = listener
    }

    fun setManualIp(ip: String) {
        val trimmed = ip.trim()
        val clean = if (GalaxyCloudHost.isCloudEndpoint(trimmed)) {
            // Galaxy links are device-specific: the slug path routes to one
            // comma. Keep the FULL URL — collapsing to the bare host loses
            // the device and the generic host cannot log in to it.
            val withScheme = if (trimmed.startsWith("http")) trimmed else "https://$trimmed"
            withScheme.removeSuffix("/")
        } else {
            trimmed.removePrefix("http://").removePrefix("https://").removeSuffix("/").split(":")[0]
        }
        Log.i(TAG, "Manual endpoint set to: $clean")
        setCloudPinnedByUser(GalaxyCloudHost.isCloudEndpoint(clean))
        if (GalaxyCloudHost.isCloudEndpoint(clean)) saveGalaxyCloudBase(clean)
        if (clean.isNotEmpty()) {
            saveIp(clean)
            if (GalaxyCloudHost.isCloudEndpoint(clean)) {
                // Saving an endpoint is not contact: presence waits
                // for a fresh heartbeat/packet (standalone hiding).
                NavStateManager.setActiveTransport(NavStateManager.TransportType.CLOUD, TransportArbiter.Source.MANUAL)
            } else {
                NavStateManager.setActiveTransport(NavStateManager.TransportType.IP, TransportArbiter.Source.MANUAL)
            }
        } else {
            commaIp = null
            setCloudPinnedByUser(false)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_IP).apply()
            NavStateManager.setActiveTransport(NavStateManager.TransportType.NONE, TransportArbiter.Source.MANUAL)
            triggerStartupConnectionSequence()
        }
        thread?.interrupt()
    }

    fun saveIp(ip: String) {
        if (ip != commaIp && ip != NavStateManager.commaIp) {
            // New endpoint inherits no proof: clear contact + found
            // so a dead manual/cloud endpoint cannot read connected
            // on the previous endpoint's heartbeat.
            NavStateManager.clearCommaContact()
            commaFound = false
            NavStateManager.commaFound = false
        }
        commaIp = ip
        isGalaxyCloud = GalaxyCloudHost.isCloudEndpoint(ip)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_IP, ip).apply()
        // Persisting an endpoint is NOT contact either: preserve the
        // current found state instead of claiming a connected comma
        // (that claim kept comma settings/pills visible standalone).
        NavStateManager.updateConnection(ip, NavStateManager.commaFound, isGalaxyCloud, clearContactOnNotFound = false)
        // I-09: persisting an endpoint is NOT a transport decision.
        // saveIp used to flip activeTransport as a side effect (an
        // unowned writer racing the AUTO systems); every caller that
        // means to switch transport now says so explicitly through
        // the arbiter with its source.
    }

    fun getSavedIp(): String? {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_IP, null)
    }

    fun getUserLocalIp(): String? {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_USER_LOCAL_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
    }

    fun saveUserLocalIp(ip: String?) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (ip.isNullOrBlank() || GalaxyCloudHost.isCloudEndpoint(ip)) {
            prefs.edit().remove(KEY_USER_LOCAL_IP).apply()
        } else {
            prefs.edit().putString(KEY_USER_LOCAL_IP, ip.trim()).apply()
        }
    }

    fun getLastScannedIp(): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LAST_SCANNED_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
            ?: prefs.getString(KEY_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
    }

    fun saveLastScannedIp(ip: String?) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!ip.isNullOrBlank() && !GalaxyCloudHost.isCloudEndpoint(ip)) {
            prefs.edit().putString(KEY_LAST_SCANNED_IP, ip.trim()).apply()
        }
    }

    /**
     * The Galaxy Cloud base URL for THIS comma. Firestar links are
     * device-specific (the slug path routes to a single comma), so this
     * returns the full stored URL — from the dedicated pref first, then a
     * firestar value saved as the endpoint — and only falls back to the
     * bare generic host when no device URL was ever entered.
     */
    fun getGalaxyCloudBase(): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val dedicated = prefs.getString(KEY_GALAXY_URL, null)
        if (!dedicated.isNullOrBlank() && GalaxyCloudHost.isCloudEndpoint(dedicated)) {
            return forceHttpsCloud(dedicated)
        }
        val saved = prefs.getString(KEY_IP, null)
        if (GalaxyCloudHost.isCloudEndpoint(saved)) {
            return forceHttpsCloud(saved!!)
        }
        return DEFAULT_GALAXY_URL
    }

    /**
     * I-30: the Galaxy Cloud tunnel is HTTPS-only (also enforced
     * by network_security_config's firestar.link domain-config).
     * A stored http:// spelling is upgraded instead of sending
     * the session cookie cleartext or failing the platform check.
     */
    private fun forceHttpsCloud(url: String): String {
        val trimmed = url.trim().removeSuffix("/")
        return when {
            trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("http://") ->
                "https://" + trimmed.removePrefix("http://")
            else -> "https://$trimmed"
        }
    }

    fun saveGalaxyCloudBase(fullUrl: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_GALAXY_URL, fullUrl.removeSuffix("/")).apply()
    }

    /**
     * True when a device-specific Galaxy link is stored — fetched from
     * the comma over a Local connection or entered by the user — as
     * opposed to the bare generic host [getGalaxyCloudBase] falls back
     * to when no link was ever configured.
     */
    fun hasDedicatedGalaxyUrl(): Boolean = getGalaxyCloudBase() != DEFAULT_GALAXY_URL

    /**
     * True when Galaxy Cloud may be attempted at all (Param,
     * 2026-11-04): the device link is configured AND the Galaxy
     * password is saved. Trying Cloud before that is no use.
     */
    fun isCloudConfigured(): Boolean =
        TransportReadiness.cloudReady(hasDedicatedGalaxyUrl(), GalaxyCloudSession.hasPassword())

    /**
     * "User can use scan to configure Galaxy" (Param, 2026-11-04):
     * scans the local network on a background thread; when a comma
     * answers, fetches its Galaxy link from it and saves it, so Cloud
     * becomes configured (the password is still the user's to add).
     * The callback fires on the main thread with (configured, message)
     * — the message states exactly what happened, success or not.
     */
    fun configureGalaxyFromScan(callback: (Boolean, String) -> Unit) {
        Thread({
            val savedIp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
            val found = scanner.discover(savedIp)
            val result: Pair<Boolean, String> = when {
                found == null -> false to
                    "No comma found on the local network — Galaxy could not be configured. " +
                    "Check the comma is awake and on this Wi-Fi, then scan again."
                else -> {
                    val url = try {
                        LanPairing.fetchGalaxyStatusUrl(found)
                    } catch (_: Exception) {
                        null
                    }
                    if (!url.isNullOrBlank()) {
                        saveGalaxyCloudBase(url)
                        true to "Galaxy configured from your comma at $found — link saved." +
                            if (!GalaxyCloudSession.hasPassword()) {
                                " Cloud pairs automatically the next time your phone is on the comma's local network."
                            } else {
                                ""
                            }
                    } else {
                        false to "Found your comma at $found, but it did not report a Galaxy link — Cloud stays unconfigured."
                    }
                }
            }
            mainHandler.post { callback(result.first, result.second) }
        }, "comma-galaxy-scan").start()
    }

    /**
     * True only when the user explicitly pinned the Galaxy Cloud endpoint
     * (Settings endpoint field or setManualIp). An auto-fallback save of the
     * cloud URL does NOT set this: Galaxy Cloud is a fallback, so a saved
     * cloud URL must never suppress LAN discovery on later launches.
     */
    fun isCloudPinnedByUser(): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_CLOUD_MANUAL, false)
    }

    private fun setCloudPinnedByUser(pinned: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_CLOUD_MANUAL, pinned).apply()
    }

    fun getConnectionMode(): String {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CONNECTION_MODE, null)
        return saved?.takeIf {
            it in setOf(MODE_AUTO, MODE_BLUETOOTH, MODE_LOCAL, MODE_CLOUD, MODE_COMMA_CONNECT, MODE_PHONE_ONLY, SunnyBle.MODE)
        } ?: MODE_AUTO
    }

    fun setConnectionMode(mode: String, customLocalIp: String? = null) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CONNECTION_MODE, mode).apply()
        val modeChanged = NavStateManager.connectionMode != mode
        NavStateManager.connectionMode = mode
        // Event-based redraw (car status pill shows/hides with
        // No comma) even when transport/presence don't flip.
        if (modeChanged) NavStateManager.notifyChanged()
        watcherSpeedLimitPoller.wake()
        ConnectionJournal.record(
            ConnectionJournal.CAT_APP,
            ConnectivityModePolicy.journalLine(
                ConnectivityMode.parse(mode),
                Onboarding.savedBranch(context)
            )
        )
        // Mode overrides target resolution only; the stored
        // Star/Stock preference is never mutated by a mode pick
        // (review r1: Auto->Comma Connect->Auto must not stick).
        if (mode == MODE_COMMA_CONNECT || mode == SunnyBle.MODE) {
            NavStateManager.forcedOffroad = false
        }

        if (mode in setOf(MODE_BLUETOOTH, MODE_LOCAL, MODE_CLOUD, SunnyBle.MODE)) {
            // Switching transport away from Comma Connect stops
            // athena polling/toasts now; comma destination kept.
            AthenaNavSync.stop("transport mode $mode")
            CommaConnectStatus.stop()
        }
        when (mode) {
            MODE_PHONE_ONLY -> {
                // No comma: every comma transport off, no scan/
                // poll/athena/Galaxy/BLE (Param, 2026-12-25).
                BleBridgeClient.stopMaintainer()
                AthenaNavSync.stop("phone-only mode")
                CommaConnectStatus.stop()
                isGalaxyCloud = false
                commaFound = false
                NavStateManager.commaFound = false
                NavStateManager.setActiveTransport(
                    NavStateManager.TransportType.NONE,
                    TransportArbiter.Source.MANUAL)
                thread?.interrupt()
            }
            MODE_AUTO -> {
                CommaConnectStatus.stop()
                setCloudPinnedByUser(false)
                setManualIp("")
                if (BleBridgeClient.hasPairingKey(context)) {
                    BleBridgeClient.startIfPaired(context)
                }
                triggerStartupConnectionSequence()
                thread?.interrupt()
            }
            MODE_BLUETOOTH -> {
                setCloudPinnedByUser(false)
                isGalaxyCloud = false
                commaIp = "127.0.0.1"
                NavStateManager.setActiveTransport(NavStateManager.TransportType.BLUETOOTH, TransportArbiter.Source.MANUAL)
                if (BleBridgeClient.hasPairingKey(context)) {
                    BleBridgeClient.startIfPaired(context)
                    Thread {
                        try {
                            val ble = BleBridgeClient.getSharedClient(context)
                            ble.connect(timeoutMs = 10000)
                            // I-10: found only on device-state proof.
                            commaFound = ble.isConnected() && bluetoothProven()
                        } catch (e: Exception) {
                            Log.w(TAG, "Bluetooth connect error: ${e.message}")
                            commaFound = false
                        }
                    }.start()
                } else {
                    commaFound = false
                }
                thread?.interrupt()
            }
            MODE_LOCAL -> {
                setCloudPinnedByUser(false)
                isGalaxyCloud = false
                BleBridgeClient.stopMaintainer()
                if (!customLocalIp.isNullOrBlank()) {
                    saveUserLocalIp(customLocalIp.trim())
                }
                val fallbackIp = customLocalIp?.trim()?.takeIf { it.isNotEmpty() }
                    ?: getUserLocalIp()
                    ?: getLastScannedIp()
                    ?: GalaxyLinks.HOTSPOT_GATEWAY
                saveIp(fallbackIp)
                NavStateManager.setActiveTransport(NavStateManager.TransportType.IP, TransportArbiter.Source.MANUAL)
                triggerStartupConnectionSequence()
                thread?.interrupt()
            }
            MODE_COMMA_CONNECT -> {
                // Comma Connect (athena) only: Galaxy transports off,
                // no silent fallback. Destination/sync via athena.
                BleBridgeClient.stopMaintainer()
                setCloudPinnedByUser(false)
                isGalaxyCloud = false
                commaFound = false
                NavStateManager.commaFound = false
                NavStateManager.setActiveTransport(
                    NavStateManager.TransportType.NONE,
                    TransportArbiter.Source.MANUAL)
                notifyDiagnostic(
                    "Comma Connect mode — Galaxy unavailable, " +
                        "destination/sync via comma connect"
                )
                CommaConnectStatus.start(context)
                AthenaNavSync.startIfCommaConnect(context)
                thread?.interrupt()
            }
            MODE_CLOUD -> {
                BleBridgeClient.stopMaintainer()
                val cloudUrl = getGalaxyCloudBase()
                saveIp(cloudUrl)
                setCloudPinnedByUser(true)
                NavStateManager.setActiveTransport(NavStateManager.TransportType.CLOUD, TransportArbiter.Source.MANUAL)
                thread?.interrupt()
            }
        }
    }

    fun getGalaxyCookie(): String {
        return GalaxyCloudSession.currentToken() ?: ""
    }


    /**
     * Saves (or clears) the user's Mapbox public token. On SecretGoodStarPilot
     * the typed API never returns the token (navigation status exposes only
     * hasKey), so after the legacy-era cached token is lost (e.g. an
     * uninstall wipes app prefs) the token can only come from the user
     * pasting it here once. Mirrors the packet-arrival persistence exactly:
     * prefs + NavStateManager + MapLibre API key, then notify so the phone
     * style can rebuild with it.
     */
    fun setMapboxToken(token: String?) {
        val clean = token?.trim()?.takeIf { it.isNotEmpty() }
        mapboxToken = clean
        NavStateManager.mapboxToken = clean
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (clean != null) {
            prefs.edit().putString(KEY_MAPBOX_TOKEN, clean).apply()
            try {
                org.maplibre.android.MapLibre.setApiKey(clean)
            } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        } else {
            prefs.edit().remove(KEY_MAPBOX_TOKEN).apply()
        }
        NavStateManager.notifyChanged()
    }

    fun setUsePhoneSpeed(enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_USE_PHONE_SPEED, enabled).apply()
        NavStateManager.usePhoneSpeed = enabled
    }

    fun setUsePhoneLocation(enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_USE_PHONE_LOCATION, enabled).apply()
        NavStateManager.usePhoneLocation = enabled
    }

    fun setUsePhoneLocationToComma(enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_USE_PHONE_LOCATION_TO_COMMA, enabled).apply()
        NavStateManager.usePhoneLocationToComma = enabled
        if (!enabled) PhoneGpsFeeder.stop("phone location to comma disabled")
    }

    fun setUsePhoneMapboxKey(enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_USE_PHONE_MAPBOX_KEY, enabled).apply()
        NavStateManager.usePhoneMapboxKey = enabled
    }

    /**
     * Saves (or clears) the phone's own Google API key, mirroring
     * [setMapboxToken]. Returns false — changing nothing — for a
     * malformed non-empty key: saving one used to force the gate
     * on and report success while every Google call silently
     * skipped the unusable key. Saving a valid key is the intent
     * to use it, so the gate turns on with it (it defaulted off
     * and lived in another settings screen, so a saved key
     * silently never fired — "Google API not working"); clearing
     * the key turns it back off. Either is an explicit choice the
     * startup migration must not override.
     */
    fun setGoogleApiKey(key: String?): Boolean {
        val clean = key?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null && !GoogleNav.isValidGoogleKey(clean)) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_HTTP,
                "google key rejected on phone: malformed, not saved"
            )
            return false
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
            .putBoolean(KEY_USE_PHONE_GOOGLE_KEY, clean != null)
            .putBoolean(KEY_USE_PHONE_GOOGLE_KEY_EXPLICIT, true)
        if (clean != null) {
            editor.putString(KEY_GOOGLE_API_KEY, clean)
        } else {
            editor.remove(KEY_GOOGLE_API_KEY)
        }
        editor.apply()
        // All in-memory state first, one notify at the end:
        // listeners must never observe the new key/gate with the
        // old tiles session still in place.
        googleApiKey = clean
        NavStateManager.googleApiKey = clean
        NavStateManager.usePhoneGoogleKey = clean != null
        // A new key invalidates any tiles session minted under the old one.
        NavStateManager.googleTilesSession = null
        NavStateManager.googleTilesSessionExpirySec = 0
        ConnectionJournal.record(
            ConnectionJournal.CAT_HTTP,
            if (clean != null) "google key saved on phone, gate on"
            else "google key cleared on phone, gate off"
        )
        NavStateManager.notifyChanged()
        return true
    }

    fun setUsePhoneGoogleKey(enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_USE_PHONE_GOOGLE_KEY, enabled)
            .putBoolean(KEY_USE_PHONE_GOOGLE_KEY_EXPLICIT, true)
            .apply()
        NavStateManager.usePhoneGoogleKey = enabled
        NavStateManager.notifyChanged()
    }

    /** Stores the Phone maps dropdown choice (Google / Mapbox / OSM). */
    fun setPhoneMapSource(source: String) {
        val clean = PhoneGoogle.sanitizeMapSource(source)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_PHONE_MAP_SOURCE, clean).apply()
        NavStateManager.phoneMapSource = clean
        NavStateManager.notifyChanged()
    }

    fun setPhoneDirectionProviders(providers: Set<PhoneSourceOrder.Source>) {
        val clean = providers.ifEmpty { PhoneSourceOrder.ORDER.toSet() }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_PHONE_DIRECTION_PROVIDERS, clean.map { it.name }.toSet()).apply()
        NavStateManager.phoneDirectionProviders = clean
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "phone directions providers=${NavStateManager.phoneProviderOrder.filter { it in clean }}")
        NavStateManager.notifyChanged()
    }

    /** Persists drag-rearranged provider priority (all 3). */
    fun setPhoneProviderOrder(order: List<PhoneSourceOrder.Source>) {
        val clean = PhoneSourceOrder.sanitizeOrder(order)
        if (clean == NavStateManager.phoneProviderOrder) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PHONE_PROVIDER_ORDER, clean.joinToString(",") { it.name })
            .apply()
        NavStateManager.phoneProviderOrder = clean
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "map provider priority=$clean")
        NavStateManager.notifyChanged()
    }

    fun setUsePhoneSpeedLimit(enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_USE_PHONE_SPEED_LIMIT, enabled).apply()
        NavStateManager.usePhoneSpeedLimit = enabled
        if (!enabled) {
            // The watcher (comma:8080) limit is the comma's own
            // reading, not phone data: like "sg" it survives this
            // phone toggle turning off.
            val watcherFresh = NavStateManager.watcherSpeedLimitFresh()
            NavStateManager.speedLimitMph =
                if (watcherFresh) NavStateManager.watcherSpeedLimitMph
                else 0
            NavStateManager.routeLimitSeries = null
            NavStateManager.routeLimitSource = ""
            if (!watcherFresh) {
                NavStateManager.lastKnownSpeedLimitMph = 0
                NavStateManager.lastKnownSpeedLimitAtMs = 0L
            }
            NavStateManager.updateLatestPacket { cur ->
                if (cur.speedLimit.source != "sg" &&
                    cur.speedLimit.source !=
                        WatcherSpeedLimit.SOURCE_LABEL
                ) {
                    cur.copy(speedLimit = SpeedLimitInfo())
                } else cur
            }
            lastRouteLimitKey = null
            lastRouteLimitFailure = null
            lastRouteLimitPublishedRef = null
            lastRouteLimitExhaustedRef = null
            lastRouteLimitExhaustedPlanMask = 0
            lastRouteLimitAttempt = null
            lastRouteLimitAttemptRef = null
            lastRouteLimitSucceeded = emptySet()
            lastRouteLimitSourceSeries = emptyMap()
        } else {
            val route = NavStateManager.commaSelectedRouteForActiveTrip()
                ?: NavStateManager.phoneGuidanceRoute()
            if (route != null) {
                maybeFetchRouteLimits(route)
            }
        }
        NavStateManager.notifyChanged()
    }


    fun setUsePhoneSignals(enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_USE_PHONE_SIGNALS, enabled).apply()
        NavStateManager.usePhoneSignals = enabled
        if (!enabled) {
            NavStateManager.routeSignals = emptyList()
            lastSignalKey = null
        } else {
            val route = NavStateManager.commaSelectedRouteForActiveTrip()
            if (route != null) {
                maybeFetchRouteFeatures(route)
            }
        }
        NavStateManager.notifyChanged()
    }

    fun setUsePhoneStops(enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_USE_PHONE_STOPS, enabled).apply()
        NavStateManager.usePhoneStops = enabled
        if (!enabled) {
            NavStateManager.routeStops = emptyList()
            lastStopKey = null
        } else {
            val route = NavStateManager.commaSelectedRouteForActiveTrip()
            if (route != null) {
                maybeFetchRouteFeatures(route)
            }
        }
        NavStateManager.notifyChanged()
    }

    fun setUsePhoneRoute(enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_USE_PHONE_ROUTE, enabled).apply()
        NavStateManager.usePhoneRoute = enabled
    }

    fun setUsePhoneSearch(enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_USE_PHONE_SEARCH, enabled).apply()
        NavStateManager.usePhoneSearch = enabled
    }

    fun setUsePhoneTraffic(enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_USE_PHONE_TRAFFIC, enabled).apply()
        NavStateManager.usePhoneTraffic = enabled
    }

    fun setUsePhoneVectorMap(enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_USE_PHONE_VECTOR_MAP, enabled).apply()
        NavStateManager.usePhoneVectorMap = enabled
        NavStateManager.notifyChanged()
    }

    fun isGalaxyPaired(): Boolean = GalaxyCloudSession.hasAppKey()

    fun unpairGalaxy() {
        GalaxyCloudSession.clearPairing()
        // Unpairing re-opens the Cloud SG question: drop the cached
        // probe result and the one-shot diagnostics, then wake the poll loop.
        galaxyModeCache.remove(NetworkScanner.GALAXY_URL)
        galaxyModeCache.remove(getGalaxyCloudBase())
        cloudSgNoticeShown = false
        cloudAuthNoticeShown = false
        thread?.interrupt()
    }

    /**
     * The endpoint navigation sends should target. I-18: with no
     * known comma address this falls back to the comma hotspot
     * gateway (the one address every comma serves when its
     * hotspot is up), never a hard-coded personal LAN address —
     * a wrong-LAN guess could send destinations to whatever
     * device DHCP later assigns that address to.
     */
    fun getEffectiveNavigationEndpoint(): String {
        val current = commaIp
        return if (!current.isNullOrEmpty()) {
            if (GalaxyCloudHost.isCloudEndpoint(current)) getGalaxyCloudBase() else current
        } else {
            if (isGalaxyCloud) getGalaxyCloudBase() else GalaxyLinks.HOTSPOT_GATEWAY
        }
    }

    private fun notifyDiagnostic(msg: String) {
        Log.i(TAG, "[Discovery] $msg")
        lastDiagnostic = msg
        lastDiagnosticAtMs = System.currentTimeMillis()
        val dl = diagnosticListener ?: return
        mainHandler.post { dl.onDiagnostic(msg) }
    }

    private val autoFailoverInFlight = AtomicBoolean(false)

    fun triggerImmediateAutoFailover() {
        if (getConnectionMode() != MODE_AUTO) return
        if (!autoFailoverInFlight.compareAndSet(false, true)) return
        launchWorker("auto-failover-thread") {
            try {
                // Priority 1: Check if Local is reachable
                val quickLan = scanner.quickCheckLan()
                if (quickLan != null) {
                    commitTransportSwitch(
                        NavStateManager.TransportType.IP, TransportArbiter.Source.FAILOVER,
                        endpoint = quickLan, saveEndpoint = true,
                        diagnostic = "Switched to Local comma ($quickLan:8082)"
                    ) { saveLastScannedIp(quickLan) }
                    thread?.interrupt()
                    return@launchWorker
                }

                // Priority 2: Check Bluetooth (device-state proven, I-10)
                if (bluetoothProven()) {
                    val savedLocal = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getString(KEY_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
                        ?: "127.0.0.1"
                    commitTransportSwitch(
                        NavStateManager.TransportType.BLUETOOTH, TransportArbiter.Source.FAILOVER,
                        endpoint = savedLocal, diagnostic = "Switched to Bluetooth"
                    )
                    thread?.interrupt()
                    return@launchWorker
                }

                // Priority 3: Fallback to Galaxy Cloud
                if (isCloudConfigured()) {
                    val cloudUrl = getGalaxyCloudBase()
                    commitTransportSwitch(
                        NavStateManager.TransportType.CLOUD, TransportArbiter.Source.FAILOVER,
                        endpoint = cloudUrl, saveEndpoint = true,
                        diagnostic = "Switched to Galaxy Cloud"
                    )
                    thread?.interrupt()
                    return@launchWorker
                }

                notifyDiagnostic("Auto failover: no configured fallback transport available")
            } catch (e: Exception) {
                Log.w(TAG, "Immediate auto failover error: ${e.message}")
            } finally {
                autoFailoverInFlight.set(false)
            }
        }
    }

    /**
     * Keeps [NavStateManager.phoneInternet] (Addendum 143) in step
     * with Android's own verdict: the default network must carry
     * INTERNET + VALIDATED. A null [caps] recomputes from the
     * ConnectivityManager (network swaps report lost/available
     * without capabilities). Notifies only on an actual flip.
     */
    private fun updatePhoneInternet(caps: NetworkCapabilities?) {
        val online = if (caps != null) {
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } else {
            PhoneConnectivity.hasInternet(context)
        }
        if (NavStateManager.phoneInternet != online) {
            NavStateManager.phoneInternet = online
            NavStateManager.notifyChanged()
        }
    }

    private fun registerNetworkCallback() {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            NavStateManager.phoneInternet = PhoneConnectivity.hasInternet(context)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    updatePhoneInternet(caps)
                }

                override fun onLost(network: Network) {
                    updatePhoneInternet(null)
                    if (getConnectionMode() == MODE_AUTO && NavStateManager.activeTransport == NavStateManager.TransportType.IP) {
                        Log.i(TAG, "Network lost on IP transport — triggering immediate failover")
                        triggerImmediateAutoFailover()
                    }
                }

                override fun onAvailable(network: Network) {
                    updatePhoneInternet(null)
                    watcherRediscoverBackoffMs = 60_000L
                    lastWatcherRediscoverMs = 0L
                    watcherSpeedLimitPoller.wake()
                    if (getConnectionMode() == MODE_AUTO && NavStateManager.activeTransport != NavStateManager.TransportType.IP) {
                        Log.i(TAG, "Network available — checking for Local comma")
                        Thread({
                            try {
                                Thread.sleep(300)
                                val found = scanner.quickCheckLan()
                                if (found != null && getConnectionMode() == MODE_AUTO) {
                                    if (commitTransportSwitch(
                                            NavStateManager.TransportType.IP,
                                            TransportArbiter.Source.PROMOTION,
                                            endpoint = found, saveEndpoint = true,
                                            diagnostic = "Network available — switched immediately to Local ($found:8082)"
                                        ) { saveLastScannedIp(found) }
                                    ) {
                                        thread?.interrupt()
                                    }
                                }
                            } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                        }, "network-available-check").start()
                    }
                }
            }
            networkCallback = callback
            cm.registerDefaultNetworkCallback(callback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            networkCallback?.let { cm?.unregisterNetworkCallback(it) }
        } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        networkCallback = null
    }

    fun start() {
        if (running.getAndSet(true)) return
        // Simulation listener (bug fix, 2026-11-09): stop() removes
        // simListener from SimulationEngine, but nothing ever added
        // it back — after one stop/start cycle (the client is
        // refcounted; AA sessions and the phone UI attach/detach
        // freely) simulated packets silently stopped reaching this
        // client for the rest of the process. addListener dedupes,
        // so re-adding on every start is safe.
        SimulationEngine.addListener(simListener)
        ensureGpsGate()

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val initialMode = getConnectionMode()
        NavStateManager.connectionMode = initialMode
        val saved = prefs.getString(KEY_IP, null)
        val isCloud = GalaxyCloudHost.isCloudEndpoint(saved)
        if (saved != null && (!isCloud || isCloudPinnedByUser())) {
            commaIp = saved
            isGalaxyCloud = isCloud
            NavStateManager.updateConnection(saved, false, isGalaxyCloud)
            when (initialMode) {
                MODE_BLUETOOTH -> NavStateManager.setActiveTransport(NavStateManager.TransportType.BLUETOOTH, TransportArbiter.Source.STARTUP)
                MODE_LOCAL -> NavStateManager.setActiveTransport(NavStateManager.TransportType.IP, TransportArbiter.Source.STARTUP)
                MODE_CLOUD -> NavStateManager.setActiveTransport(NavStateManager.TransportType.CLOUD, TransportArbiter.Source.STARTUP)
                else -> {
                    if (isGalaxyCloud) {
                        NavStateManager.setActiveTransport(NavStateManager.TransportType.CLOUD, TransportArbiter.Source.STARTUP)
                    } else {
                        NavStateManager.setActiveTransport(NavStateManager.TransportType.IP, TransportArbiter.Source.STARTUP)
                    }
                }
            }
        }
        val savedToken = prefs.getString(KEY_MAPBOX_TOKEN, null)
        if (!savedToken.isNullOrBlank()) {
            mapboxToken = savedToken
            NavStateManager.mapboxToken = savedToken
        }
        // Offline destination queue (Feature 10): restore an entry queued
        // by a previous run so its chip — and the reconnect flush — work
        // across restarts.
        DestinationQueue.loadEntry(context)?.let {
            NavStateManager.queuedDestination = it.displayDestination()
        }
        // Addendum 163: restore pending offline saved-place changes
        // so the merged favorites view shows them across restarts.
        PendingPlaces.refreshCache(context)
        // Addendum 173: hydrate the phone's synced copy of the
        // comma's places (Param, 2026-12-05 — they were not synced,
        // so a cold start with no comma connection showed no
        // favorites, no Home, no Work). The first snapshot of this
        // run replaces them; these are only the starting values.
        // Addendum 180: restore a parked name conflict so the
        // chooser can re-appear after a restart — but only while
        // its op is still queued (agy F4): an orphaned conflict
        // restored unconditionally would prompt for a choice that
        // can no longer change anything.
        if (NavStateManager.pendingPlaceConflict == null) {
            NavStateManager.pendingPlaceConflict =
                PendingPlaces.loadNameConflict(context)
        }
        PendingPlaces.clearConflictIfOrphaned(context)
        if (NavStateManager.commaSnapshotFavorites.isEmpty() &&
            NavStateManager.commaRecents.isEmpty()
        ) {
            val (cachedFavorites, cachedRecents) = CommaPlacesCache.load(context)
            if (cachedFavorites.isNotEmpty()) {
                NavStateManager.commaSnapshotFavorites = cachedFavorites
            }
            if (cachedRecents.isNotEmpty()) {
                NavStateManager.commaRecents = cachedRecents
            }
        }
        Log.i(TAG, "Starting CommaClient. Initial target: $commaIp (saved: $saved)")
        if (initialMode == MODE_AUTO || initialMode == MODE_BLUETOOTH) {
            if (BleBridgeClient.hasPairingKey(context)) {
                BleBridgeClient.startIfPaired(context)
            }
        }
        BleBridgeClient.onConnectionStateChanged = { isConnected ->
            // I-10: a GATT connect alone does NOT mark Bluetooth
            // healthy — only a device-state success does. A drop is
            // a failed beat; a connect triggers one explicit beat
            // (GET /api/device/state over the bridge) and health
            // follows its outcome.
            if (isConnected) {
                launchTransportBeat(TransportHealth.Path.BLUETOOTH)
            } else {
                recordTransportBeat(TransportHealth.Path.BLUETOOTH, false)
            }
            if (getConnectionMode() == MODE_AUTO) {
                if (isConnected) {
                    // I-09/I-10: no immediate switch on GATT connect.
                    // The beat above proves device-state; then
                    // applyTransportSelection promotes over Cloud and
                    // syncTransportForMode fails over from a failing
                    // Local — both through the arbiter, both proven.
                    notifyDiagnostic("Bluetooth connected — verifying device state")
                    // Poll wake happens on beat completion (see
                    // launchTransportBeat), not at launch.
                } else {
                    if (NavStateManager.activeTransport == NavStateManager.TransportType.BLUETOOTH) {
                        notifyDiagnostic("Bluetooth disconnected — triggering immediate failover")
                        triggerImmediateAutoFailover()
                    }
                }
            }
        }
        registerNetworkCallback()
        val gen = ++loopGeneration
        thread = Thread({ runLoop(gen) }, "comma-client").apply {
            isDaemon = true
            start()
        }
        refreshTransportConfigured()
        // Transport-layer send rescue (Param, 2026-11-29): nav
        // sends that never arrived retry once on the next healthy
        // transport; CommaClient answers where (see
        // nextHealthyEndpoint). Cleared in stop().
        NavigationManager.sendRescueProvider = { failedBase, failedChannel ->
            nextHealthyEndpoint(failedBase, failedChannel)
        }
        // Watcher poller (comma:8080): self-gating by transport;
        // no traffic in Cloud/Comma Connect/phone-only. LAN
        // no-auth; optional token sent when saved.
        // Relay first: the poller's first tick fires connected/
        // disconnected events the relay must not drop as
        // not-running.
        phoneKeyRelay.start()
        watcherSpeedLimitPoller.start()
        // No start wake: the poller's first tick proves the
        // watcher (pair) or fails/gates away (one relay fetch),
        // so app-open next to the comma pays no cloud fetch.
        triggerStartupConnectionSequence()
    }

    fun stop() {
        running.set(false)
        phoneKeyRelay.stop()
        watcherSpeedLimitPoller.stop()
        // I-13: a stopped client must not hand the next session a
        // stale endpoint classification.
        evictAllGalaxyModes()
        NavigationManager.sendRescueProvider = null
        loopGeneration++
        unregisterNetworkCallback()
        BleBridgeClient.onConnectionStateChanged = null
        BleBridgeClient.stopMaintainer()
        gpsRunning = false
        // Release the diagnostic listener (audit finding 33): it is
        // typically an Activity-capturing lambda, and nothing nulled
        // it, so a stopped client kept a destroyed screen alive.
        diagnosticListener = null
        SimulationEngine.removeListener(simListener)
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        locationManager = null
        // I-66: never join on the caller's (often main) thread —
        // the generation guard already makes a lingering poll
        // iteration harmless; interrupt and let it exit itself.
        thread?.interrupt()
        thread = null
        for (w in workers) w.interrupt()
        packetListeners.clear()
    }

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) return
        try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            locationManager = lm
            val providers = mutableListOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                providers.add(LocationManager.FUSED_PROVIDER)
            }
            for (provider in providers) {
                try {
                    if (lm.isProviderEnabled(provider)) {
                        lm.requestLocationUpdates(provider, 500L, 0f, locationListener, Looper.getMainLooper())
                    }
                } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
            }
        } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
    }

    private val isConnecting = AtomicBoolean(false)

    /**
     * Executes the connection flow:
     * 1. Try connecting Bluetooth.
     * 2. If Bluetooth key is not configured, connect local and fetch key and store it and Bluetooth again.
     * 3. Still fails -> fallback to local (searching both Wi-Fi and Hotspot subnets for port 8082).
     * 4. If local fails -> then use Cloud.
     */
    /** True while a startup connection sequence (including the LAN scan) is running. */
    fun isScanningNow(): Boolean = isConnecting.get()

    /**
     * @param preferLan AUTO only: run the Local discovery step BEFORE the
     * Bluetooth attempt. Used by the poll loop's failure path when the
     * BLE bridge is down, so recovery lands on the reachable LAN comma
     * immediately instead of spending 10 s retrying dead Bluetooth
     * first. When false the sequence order is exactly as before.
     */
    fun triggerStartupConnectionSequence(preferLan: Boolean = false, quickDiscovery: Boolean = false) {
        if (!isConnecting.compareAndSet(false, true)) {
            Log.d(TAG, "Startup connection sequence already running")
            return
        }
        launchWorker("comma-connect-sequence") {
            try {
                runStartupConnectionSequence(preferLan, quickDiscovery)
            } catch (e: Exception) {
                Log.e(TAG, "Error in connection sequence: ${e.message}", e)
            } finally {
                isConnecting.set(false)
            }
        }
    }

    private fun runStartupConnectionSequence(
        @Suppress("UNUSED_PARAMETER") preferLan: Boolean = false,
        quickDiscovery: Boolean = false
    ) {
        if (SimulationEngine.isSimulating) {
            commaFound = true
            return
        }

        val mode = getConnectionMode()
        NavStateManager.connectionMode = mode

        if (mode == MODE_COMMA_CONNECT || mode == SunnyBle.MODE) {
            BleBridgeClient.stopMaintainer()
            commaFound = false
            notifyDiagnostic(
                if (mode == SunnyBle.MODE) {
                    SunnyBle.PAIRING_PENDING_REASON
                } else {
                    "Comma Connect mode — Galaxy unavailable, " +
                        "destination/sync via comma connect"
                }
            )
            return
        }
        // Transport activation per software: non-StarPilot
        // software never scans/polls Galaxy transports.
        val branch = Onboarding.savedBranch(context)
        if (branch != null &&
            !TransportActivation.galaxyActive(branch)
        ) {
            BleBridgeClient.stopMaintainer()
            commaFound = false
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP,
                TransportActivation.journalLine(branch)
            )
            notifyDiagnostic(
                "Comma Connect — Galaxy transports off for " +
                    branch.name.lowercase() + " software"
            )
            return
        }

        if (mode == MODE_CLOUD || isCloudPinnedByUser()) {
            BleBridgeClient.stopMaintainer()
            // No use trying Cloud until it is configured: the device
            // Galaxy link fetched + the password saved (Param, 2026-11-04).
            if (!isCloudConfigured()) {
                val skip = TransportReadiness.autoSkipReason(
                    MODE_CLOUD, BleBridgeClient.hasPairingKey(context),
                    hasDedicatedGalaxyUrl(), GalaxyCloudSession.hasPassword()
                ) ?: "Galaxy Cloud skipped — not configured"
                notifyDiagnostic("$skip — Cloud was not tried. Configure it via Connection mode (Scan) or Galaxy Cloud & Web.")
                commaFound = false
                return
            }
            notifyDiagnostic("Galaxy Cloud selected — connecting to Cloud...")
            val cloudUrl = getGalaxyCloudBase()
            commaIp = cloudUrl
            isGalaxyCloud = true
            saveIp(cloudUrl)
            NavStateManager.setActiveTransport(NavStateManager.TransportType.CLOUD, TransportArbiter.Source.STARTUP)
            // Not found until a heartbeat answers (standalone hiding).
            commaFound = false
            return
        }

        if (mode == MODE_BLUETOOTH) {
            // No use trying Bluetooth until its pairing key has been
            // fetched (over a Local connection) and saved (Param, 2026-11-04).
            if (!BleBridgeClient.hasPairingKey(context)) {
                notifyDiagnostic("Bluetooth not tried — pairing key not configured. Connect over Local once and the app fetches it.")
                commaFound = false
                return
            }
            notifyDiagnostic("Bluetooth mode selected — connecting BLE...")
            NavStateManager.setActiveTransport(NavStateManager.TransportType.BLUETOOTH, TransportArbiter.Source.STARTUP)
            val hasKey = BleBridgeClient.hasPairingKey(context)
            val missingPermissions = BleBridgeClient.missingPermissions(context)
            val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
            val isBtEnabled = btManager?.adapter?.isEnabled == true
            if (hasKey && isBtEnabled && missingPermissions.isEmpty()) {
                try {
                    val ble = BleBridgeClient.getSharedClient(context)
                    ble.connect(timeoutMs = 10000)
                    if (ble.isConnected() && bluetoothProven()) {
                        BleBridgeClient.startIfPaired(context)
                        commaFound = true
                        commaIp = "127.0.0.1"
                        notifyDiagnostic("Connected via Bluetooth")
                    } else {
                        commaFound = false
                    }
                } catch (e: Exception) {
                    commaFound = false
                    Log.w(TAG, "Bluetooth connect attempt failed: ${e.message}")
                    notifyDiagnostic("Bluetooth connect attempt failed: ${e.message}")
                }
            } else {
                commaFound = false
                notifyDiagnostic(
                    when {
                        !isBtEnabled -> "Bluetooth skipped — Bluetooth is off"
                        missingPermissions.isNotEmpty() -> "Bluetooth skipped — Bluetooth permission missing"
                        else -> "Bluetooth skipped — not ready"
                    }
                )
            }
            return
        }

        if (mode == MODE_LOCAL) {
            BleBridgeClient.stopMaintainer()
            notifyDiagnostic("Local mode selected — scanning network for Comma...")
            NavStateManager.setActiveTransport(NavStateManager.TransportType.IP, TransportArbiter.Source.STARTUP)
            val userProvided = getUserLocalIp()
            val lastScanned = getLastScannedIp()
            val fallbackIp = userProvided ?: lastScanned ?: GalaxyLinks.HOTSPOT_GATEWAY

            val scannedIp = probeCloudReportedAddresses() ?: scanner.discover(userProvided ?: lastScanned)
            if (scannedIp != null) {
                commaIp = scannedIp
                isGalaxyCloud = false
                saveIp(scannedIp)
                saveLastScannedIp(scannedIp)
                commaFound = true
                notifyDiagnostic("Local comma found: $scannedIp:8082")
                Thread {
                    try {
                        val cloudUrl = LanPairing.fetchGalaxyStatusUrl(scannedIp)
                        if (!cloudUrl.isNullOrBlank()) saveGalaxyCloudBase(cloudUrl)
                    } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                }.start()
            } else {
                commaIp = fallbackIp
                isGalaxyCloud = false
                // Do NOT saveIp(fallbackIp) here: persisting the dead fallback
                // would re-pin it as the saved endpoint, so the next launch
                // would start from the stale IP again instead of scanning.
                commaFound = false
                notifyDiagnostic("No comma found — provided IP $fallbackIp not responding; will rescan")
            }
            return
        }

        // --- MODE_AUTO ONLY: priority Local -> Bluetooth -> Galaxy,
        // holding back any transport that is not configured yet ---
        var bluetoothConnected = false
        val hasKey = BleBridgeClient.hasPairingKey(context)
        val missingPermissions = BleBridgeClient.missingPermissions(context)
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        val isBtEnabled = btManager?.adapter?.isEnabled == true

        // Show what is going on: the order Auto will actually try,
        // given what is configured (Param, 2026-11-04).
        notifyDiagnostic(
            "Auto connection — trying: " +
                TransportReadiness.autoOrderText(hasKey, hasDedicatedGalaxyUrl(), GalaxyCloudSession.hasPassword(), galaxyPriorityModes())
                    .ifEmpty { "none (off or not set up)" }
        )

        // Transport layer (Param, 2026-11-29): before ANY sequential
        // step, beat all three paths IN PARALLEL and let the health
        // table decide — availability is proven concurrently, then
        // priority chooses among what is actually healthy. Only
        // when no path proves healthy in the round does the
        // sequential sequence below run (it owns the full
        // discover() scan and the serve-while-searching fallback).
        if (runAutoParallelBeatRound(quickDiscovery)) {
            return
        }

        // 1. Try Local first (Priority 1)
        if (tryAutoLocalDiscovery(isBtEnabled, missingPermissions, quickOnly = quickDiscovery)) {
            return
        }

        // 2. Local unavailable. Param's rule (2026-11-12): when Galaxy
        // Cloud is configured it serves NOW, while Bluetooth is
        // searched in the background — the app never sits unconnected
        // waiting on a Bluetooth attempt; when the bridge connects,
        // the connection-state callback promotes Bluetooth over Cloud
        // (Bluetooth still outranks Cloud). Only when Cloud is not
        // configured does this sequence block on Bluetooth itself.
        val cloudSkip = TransportReadiness.autoSkipReason(
            MODE_CLOUD, hasKey, hasDedicatedGalaxyUrl(), GalaxyCloudSession.hasPassword()
        )
        if (TransportReadiness.autoServeCloudWhileSearching(cloudSkip)) {
            val searching = hasKey && isBtEnabled && missingPermissions.isEmpty()
            if (searching) {
                BleBridgeClient.startIfPaired(context)
            }
            val cloudUrl = getGalaxyCloudBase()
            commaIp = cloudUrl
            isGalaxyCloud = true
            saveIp(cloudUrl)
            commaFound = true
            NavStateManager.setActiveTransport(NavStateManager.TransportType.CLOUD, TransportArbiter.Source.STARTUP)
            notifyDiagnostic(
                when {
                    searching -> "Using Galaxy Cloud while Bluetooth is searched — Bluetooth takes over when it connects"
                    !hasKey -> "Bluetooth not configured yet — using Galaxy Cloud"
                    !isBtEnabled -> "Bluetooth is off — using Galaxy Cloud"
                    else -> "Bluetooth permission missing — using Galaxy Cloud"
                }
            )
            return
        }

        // Cloud not configured: block on the Bluetooth attempt (Priority 2).
        notifyDiagnostic("Local network unavailable — fallback to Bluetooth...")
        if (hasKey && isBtEnabled && missingPermissions.isEmpty()) {
            notifyDiagnostic("Trying Bluetooth connection to Comma...")
            try {
                val ble = BleBridgeClient.getSharedClient(context)
                ble.connect(timeoutMs = 10000)
                if (ble.isConnected() && bluetoothProven()) {
                    bluetoothConnected = true
                    BleBridgeClient.startIfPaired(context)
                    NavStateManager.setActiveTransport(NavStateManager.TransportType.BLUETOOTH, TransportArbiter.Source.STARTUP)
                    notifyDiagnostic("Connected via Bluetooth")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Bluetooth connect attempt failed: ${e.message}")
                notifyDiagnostic("Bluetooth connect attempt failed: ${e.message}")
            }
        } else if (!hasKey) {
            notifyDiagnostic("Bluetooth skipped — pairing key not configured yet")
        } else {
            notifyDiagnostic(
                if (!isBtEnabled) "Bluetooth skipped — Bluetooth is off"
                else "Bluetooth skipped — Bluetooth permission missing"
            )
        }

        if (bluetoothConnected) {
            val savedLocal = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
                ?: "127.0.0.1"
            commaIp = savedLocal
            isGalaxyCloud = false
            commaFound = true
            NavStateManager.updateConnection(savedLocal, true, false)
            NavStateManager.setActiveTransport(NavStateManager.TransportType.BLUETOOTH, TransportArbiter.Source.STARTUP)
            return
        }

        // 3. Bluetooth unavailable too — and Cloud is not configured
        // this run (the configured case already returned above,
        // serving Cloud while Bluetooth is searched).
        notifyDiagnostic("Local network and Bluetooth unavailable. $cloudSkip — Auto will keep retrying Local.")
        commaFound = false
    }

    /**
     * The app-open parallel beat round (Param, 2026-11-29): all
     * three transports are heartbeated at once — Local (the comma's
     * Galaxy-reported addresses first, then the candidate set),
     * Bluetooth (the bridge search runs and its state is sampled
     * across the round) and Galaxy Cloud (which renews its own
     * session on a 401) — and when the round closes, the health
     * table's priority selection among the paths that proved
     * healthy is applied. Returns true when a transport was
     * applied; false leaves the caller to its sequential fallback.
     * A beat that lands after the round still records into the
     * table, so the poll cycle's selection can promote to it.
     */
    private fun runAutoParallelBeatRound(quickOnly: Boolean): Boolean {
        refreshTransportConfigured()
        val latch = java.util.concurrent.CountDownLatch(3)
        val localFound = java.util.concurrent.atomic.AtomicReference<String?>(null)

        Thread({
            try {
                val found = if (quickOnly) {
                    beatLocalOnce()
                } else {
                    probeCloudReportedAddresses() ?: beatLocalOnce()
                }
                localFound.set(found)
                recordTransportBeat(TransportHealth.Path.LOCAL, found != null, found)
            } catch (e: Exception) {
                Log.w(TAG, "Startup Local beat failed: ${e.message}")
            } finally {
                latch.countDown()
            }
        }, "comma-race-local").apply { isDaemon = true }.start()

        Thread({
            try {
                val ready = BleBridgeClient.hasPairingKey(context) &&
                    BleBridgeClient.missingPermissions(context).isEmpty()
                if (ready) {
                    BleBridgeClient.startIfPaired(context)
                    // The bridge connects asynchronously; sample
                    // across the round instead of only at its start.
                    val deadline = System.currentTimeMillis() + STARTUP_BEAT_ROUND_MS - 300L
                    while (!BleBridgeClient.isSharedClientConnected() &&
                        System.currentTimeMillis() < deadline
                    ) {
                        try { Thread.sleep(150) } catch (_: InterruptedException) { break }
                    }
                }
                val ok = ready && BleBridgeClient.isSharedClientConnected() && beatBluetoothOnce()
                recordTransportBeat(TransportHealth.Path.BLUETOOTH, ok)
            } catch (e: Exception) {
                Log.w(TAG, "Startup Bluetooth beat failed: ${e.message}")
            } finally {
                latch.countDown()
            }
        }, "comma-race-bluetooth").apply { isDaemon = true }.start()

        Thread({
            try {
                beatPathOnce(TransportHealth.Path.CLOUD)
            } catch (e: Exception) {
                Log.w(TAG, "Startup Cloud beat failed: ${e.message}")
            } finally {
                latch.countDown()
            }
        }, "comma-race-cloud").apply { isDaemon = true }.start()

        try {
            latch.await(STARTUP_BEAT_ROUND_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        val selected = TransportHealth.select(transportSnapshot(), System.currentTimeMillis(), galaxyPriorityPaths())
            ?: return false
        return when (selected) {
            TransportHealth.Path.LOCAL -> {
                val ip = localFound.get() ?: transportSnapshot().local.localIp ?: return false
                commaIp = ip
                isGalaxyCloud = false
                saveIp(ip)
                saveLastScannedIp(ip)
                commaFound = true
                failures = 0
                NavStateManager.setActiveTransport(NavStateManager.TransportType.IP, TransportArbiter.Source.STARTUP)
                notifyDiagnostic("Transport layer: parallel beats — Local is healthy ($ip:8082)")
                if (BleBridgeClient.hasPairingKey(context)) {
                    BleBridgeClient.startIfPaired(context)
                }
                true
            }
            TransportHealth.Path.BLUETOOTH -> {
                val savedLocal = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
                    ?: "127.0.0.1"
                commaIp = savedLocal
                isGalaxyCloud = false
                commaFound = true
                failures = 0
                NavStateManager.updateConnection(savedLocal, true, false)
                NavStateManager.setActiveTransport(NavStateManager.TransportType.BLUETOOTH, TransportArbiter.Source.STARTUP)
                notifyDiagnostic("Transport layer: parallel beats — Bluetooth is healthy")
                true
            }
            TransportHealth.Path.CLOUD -> {
                val cloudUrl = getGalaxyCloudBase()
                commaIp = cloudUrl
                isGalaxyCloud = true
                saveIp(cloudUrl)
                commaFound = true
                failures = 0
                NavStateManager.setActiveTransport(NavStateManager.TransportType.CLOUD, TransportArbiter.Source.STARTUP)
                notifyDiagnostic("Transport layer: parallel beats — Galaxy Cloud is healthy")
                true
            }
        }
    }

    /**
     * The AUTO sequence's Local discovery step: scans the local network &
     * hotspot for a comma on port 8082. On success the WiFi session is applied
     * (endpoint, saved IP, transport = IP).
     * Returns true when a comma was found and applied.
     */
    private fun tryAutoLocalDiscovery(
        isBtEnabled: Boolean,
        missingPermissions: List<String>,
        quickOnly: Boolean = false
    ): Boolean {
        notifyDiagnostic("Searching local network & hotspot for port 8082...")
        val savedIp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
        val foundLocal = if (quickOnly) {
            scanner.quickCheckLan()
        } else {
            probeCloudReportedAddresses() ?: scanner.discover(savedIp)
        } ?: return false
        notifyDiagnostic("Connected to local comma ($foundLocal:8082)")
        Thread {
            try {
                val cloudUrl = LanPairing.fetchGalaxyStatusUrl(foundLocal)
                if (!cloudUrl.isNullOrBlank()) saveGalaxyCloudBase(cloudUrl)
            } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        }.start()
        commitTransportSwitch(
            NavStateManager.TransportType.IP,
            TransportArbiter.Source.PROMOTION,
            endpoint = foundLocal, saveEndpoint = true
        ) { saveLastScannedIp(foundLocal) }
        // If Bluetooth key is ready, start maintainer so Bluetooth is standby
        if (BleBridgeClient.hasPairingKey(context) && isBtEnabled && missingPermissions.isEmpty()) {
            BleBridgeClient.startIfPaired(context)
        } else if (!BleBridgeClient.hasPairingKey(context) && isBtEnabled && missingPermissions.isEmpty()) {
            fetchBluetoothKeyInBackground(foundLocal)
        }
        return true
    }

    private fun fetchBluetoothKeyInBackground(foundIp: String) {
        Thread({
            try {
                notifyDiagnostic("Fetching Bluetooth key over Wi-Fi…")
                val keyHex = BleBridgeClient.fetchAndSaveKeyFromComma(context, foundIp)
                if (!keyHex.isNullOrBlank() || BleBridgeClient.hasPairingKey(context)) {
                    notifyDiagnostic("Bluetooth key saved — Bluetooth ready as fallback")
                    BleBridgeClient.startIfPaired(context)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Bluetooth key fetch failed: ${e.message}")
            }
        }, "comma-bt-key-fetch").start()
    }


    private fun dispatchPowerFallback() {
        val power = NavStateManager.latestPower
        if (power != null) {
            val cur = NavStateManager.latestPacket
            // Phone position/speed fill the telemetry the comma
            // didn't provide, on every transport (Addendum 176:
            // the Cloud rule gates only data SENT to the comma) —
            // but only under their own display toggles (agy
            // review, 2026-12-05): the feed-to-comma toggle alone
            // must not leak phone fixes into display telemetry, and
            // an absent phone speed must not clobber the comma's
            // last known speed with 0.
            val phoneGps = if (NavStateManager.usePhoneLocation) lastPhoneGps else null
            val liveGps = phoneGps ?: cur?.gps ?: NavStateManager.currentGps
            val liveSpeed = if (NavStateManager.usePhoneSpeed && gpsSpeedMs > 0.0) {
                gpsSpeedMs
            } else {
                cur?.speedMs ?: 0.0
            }
            val base = (cur ?: TelemetryPacket()).copy(
                power = power,
                gps = liveGps,
                speedMs = liveSpeed,
                commaSpeedMs = null,
                // agy round-3 F4: the fallback republishes the last
                // packet while DISCONNECTED — its maneuver is
                // pre-disconnect data and must not pose as live
                // comma guidance (it kept commaIsGuiding true
                // forever through the freshness stamp).
                nav = NavManeuver(valid = false),
                // agy round-4 F5: its destination is equally
                // pre-disconnect — carrying it would re-adopt the
                // old trip over a destination the user picked
                // while offline.
                destination = null,
                // agy round-6 F2: origin bound at dispatch — a
                // fallback packet stays non-live even if the
                // connection flag flips before delivery.
                fromLiveComma = false
            )
            NavStateManager.updateTelemetry(base, commaIp, false, isGalaxyCloud)
            mainHandler.post {
                for (l in packetListeners) {
                    try { l.onPacket(base) } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                }
            }
        }
    }

    private val bleFailoverInFlight = AtomicBoolean(false); private val lanQuickCheckInFlight = AtomicBoolean(false)

    @Volatile
    private var lastBleFailoverAttemptMs = 0L

    /**
     * AUTO-mode Bluetooth-offline failover: called from the poll loop's
     * transport-sync section when the BLE bridge is not connected. When
     * [BleFailover.shouldFailover] fires (transport still BLUETOOTH,
     * cooldown elapsed), ONE background thread looks for a LAN comma in
     * cheapest-first order (Param's rule — a scan is the last resort):
     *   1. direct probe of the address learned from the comma over
     *      Bluetooth (then the last saved LAN address),
     *   2. quick check of known addresses (quickCheckLan),
     *   3. full discovery scan (discover) only if 1 and 2 both fail.
     * A found comma is applied exactly like the other LAN-found paths
     * (endpoint, saved IPs, transport = IP), so the HUD immediately
     * shows the LAN address; the BLE maintainer keeps retrying in the
     * background and the poll loop promotes Bluetooth again when it
     * revives. When no LAN comma answers, state is left alone — the
     * poll loop's failure path (startup sequence / Cloud) stays the
     * fallback.
     */
    private fun maybeBleFailoverToLan() {
        val now = System.currentTimeMillis()
        if (!BleFailover.shouldFailover(
                modeIsAuto = getConnectionMode() == MODE_AUTO,
                transportIsBluetooth = NavStateManager.activeTransport == NavStateManager.TransportType.BLUETOOTH,
                bleConnected = BleBridgeClient.isSharedClientConnected(),
                nowMs = now,
                lastAttemptMs = lastBleFailoverAttemptMs
            )
        ) return
        if (!bleFailoverInFlight.compareAndSet(false, true)) return
        lastBleFailoverAttemptMs = now
        launchWorker("comma-ble-failover") {
            try {
                // 1. Direct probes — no scanning. The learned address
                // comes first: the comma reported it about itself, so
                // if it answers there is nothing left to look for.
                val learned = lastLocalAccessIp
                var ip: String? = null
                var fromLearned = false
                // Param (2026-11-12): Wi-Fi and Hotspot both off means
                // no LAN probing at all — go straight to Galaxy Cloud.
                if (scanner.lanScanAllowed()) {
                    for (candidate in BleFailover.candidateOrder(learned, getSavedIp())) {
                        if (scanner.isPortOpen(candidate) && scanner.verifyComma(candidate)) {
                            ip = candidate
                            fromLearned = candidate == learned
                            break
                        }
                    }
                    // 2. Known-address quick check, then 3. the full scan.
                    if (ip == null) ip = scanner.quickCheckLan()
                    if (ip == null) ip = scanner.discover(null)
                }
                if (ip != null) {
                    commitTransportSwitch(
                        NavStateManager.TransportType.IP, TransportArbiter.Source.FAILOVER,
                        endpoint = ip, saveEndpoint = true,
                        diagnostic = if (fromLearned) {
                            "Bluetooth offline — switched to LAN $ip (learned over Bluetooth)"
                        } else {
                            "Bluetooth offline — switched to LAN $ip"
                        }
                    ) { saveLastScannedIp(ip) }
                } else if (isCloudConfigured()) {
                    val cloudUrl = getGalaxyCloudBase()
                    commitTransportSwitch(
                        NavStateManager.TransportType.CLOUD, TransportArbiter.Source.FAILOVER,
                        endpoint = cloudUrl, saveEndpoint = true,
                        diagnostic = "Bluetooth offline and no LAN comma — switched to Galaxy Cloud"
                    )
                    thread?.interrupt()
                } else {
                    notifyDiagnostic("Bluetooth offline — no LAN comma found")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Bluetooth-offline failover scan failed: ${e.message}")
            } finally {
                bleFailoverInFlight.set(false)
            }
        }
    }

    /**
     * Addendum 123 (Param, 2026-11-21): before any subnet scan, ask
     * the comma itself which addresses it is listening on — GET
     * /api/local-access over the configured Galaxy Cloud session —
     * and probe just those addresses. Returns the first candidate
     * that verifies as the comma, or null when Cloud is not
     * configured, no session token is stored, LAN probing is not
     * allowed (Wi-Fi and hotspot both off), or no candidate answers;
     * callers then fall back to their scan exactly as before. Never
     * prompts: a missing or expired cloud session just skips the step.
     */
    /**
     * GET /api/local-access over the configured Galaxy Cloud session:
     * the LAN addresses the comma reports about itself, in payload
     * order, or null when Cloud is not configured, no session token
     * is stored, or the fetch fails. Shared by the scan-time probe
     * below and the per-heartbeat Cloud learn (Addendum 156) — one
     * request shape for both.
     */
    private fun fetchCloudLocalAccessIps(): List<String>? {
        if (!isCloudConfigured()) return null
        val token = GalaxyCloudSession.currentToken()?.takeIf { it.isNotEmpty() } ?: return null
        val base = getGalaxyCloudBase().trimEnd('/')
        var conn: HttpURLConnection? = null
        val body = try {
            conn = (URL("$base/api/local-access").openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                instanceFollowRedirects = false
                setRequestProperty("Cookie", "${GalaxyCloudSession.COOKIE_NAME}=$token")
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode != 200) {
                Log.d(TAG, "local-access over Cloud returned HTTP ${conn.responseCode}")
                return null
            }
            BoundedIo.readText(conn.inputStream)
        } catch (e: Exception) {
            Log.d(TAG, "local-access over Cloud failed: ${e.message}")
            return null
        } finally {
            conn?.disconnect()
        }
        // A 200 captive-portal/HTML page must not throw JSONException
        // out of the beat/failover callers.
        return try {
            BleFailover.parseLocalAccessIps(JSONObject(body))
        } catch (e: Exception) {
            Log.d(TAG, "local-access over Cloud was not JSON: ${e.message}")
            null
        }
    }

    private fun probeCloudReportedAddresses(): String? {
        if (!isCloudConfigured()) return null
        if (!scanner.lanScanAllowed()) return null
        val ips = fetchCloudLocalAccessIps() ?: return null
        for (candidate in ips) {
            if (scanner.isPortOpen(candidate) && scanner.verifyComma(candidate)) {
                notifyDiagnostic("Comma address from Galaxy ($candidate) — no scan needed")
                return candidate
            }
        }
        return null
    }

    private val localAccessLearnInFlight = AtomicBoolean(false)

    @Volatile
    private var lastLocalAccessLearnMs = 0L

    /**
     * The comma's LAN address as last reported by the comma itself via
     * GET /api/local-access over the serving session (BLE bridge or
     * Galaxy Cloud). Written by the learn threads below, read by the
     * failover thread (direct probe) and persisted so relaunches
     * inherit it.
     */
    @Volatile
    private var lastLocalAccessIp: String? = null

    /**
     * The comma's LAN address as last learned from the comma itself
     * (Addendum 156), for display in the connection surfaces
     * (Addendum 157). Read-only: learning stays with the heartbeat
     * and failover paths that write [lastLocalAccessIp].
     */
    fun getLearnedLocalIp(): String? =
        // Unified store first: a scanner relearn must not be
        // shadowed by a stale in-memory address.
        learnedStore.host() ?: lastLocalAccessIp

    /**
     * The comma's CURRENT local IP (Addendum 181): the address
     * the transport layer's Local path is beating on right now,
     * else the address last learned from the comma itself, else
     * the live endpoint when it is a LAN address. Saved/manual
     * addresses are deliberately NOT consulted here — they go
     * stale every time DHCP moves the comma, which is what broke
     * "Galaxy over Local network".
     */
    fun currentLocalIp(): String? {
        // The transport table's Local address is a persisted
        // PROBE TARGET, not proof of reachability (agy review of
        // Addendum 181): it survives restarts and failed beats,
        // so it is trusted only while the Local path is actually
        // healthy. Otherwise the live endpoint (when it is a LAN
        // address) and the address learned from the comma itself
        // outrank it.
        val table = transportSnapshot()
        val localHealthy = TransportHealth.Path.LOCAL in
            TransportHealth.healthyPaths(table, System.currentTimeMillis())
        if (localHealthy) {
            table.local.localIp?.takeIf { GalaxyLinks.isLanIpv4(it) }
                ?.let { return it }
        }
        return NavStateManager.commaIp?.takeIf { GalaxyLinks.isLanIpv4(it) }
            ?: lastLocalAccessIp?.takeIf { GalaxyLinks.isLanIpv4(it) }
    }

    /**
     * The STRICT local address for the Bluetooth Galaxy shell
     * (agy round-3 F3): only an address the transport layer has
     * PROVEN — the Local path is healthy right now, or the live
     * endpoint itself is the LAN address of a found comma.
     * [currentLocalIp]'s softer fallbacks (a persisted endpoint,
     * a previously learned address) can name a home-LAN address
     * that is unreachable from the car, and returning one would
     * shadow the hotspot-gateway fallback the shell needs when
     * the phone rides the comma's hotspot over Bluetooth.
     */
    fun verifiedLocalIp(): String? {
        val table = transportSnapshot()
        val localHealthy = TransportHealth.Path.LOCAL in
            TransportHealth.healthyPaths(table, System.currentTimeMillis())
        if (localHealthy) {
            table.local.localIp?.takeIf { GalaxyLinks.isLanIpv4(it) }
                ?.let { return it }
        }
        if (NavStateManager.activeTransport == NavStateManager.TransportType.IP &&
            (NavStateManager.commaFound || commaFound)
        ) {
            // agy round-4 F6: the client's own found flag is set
            // the moment Local connects; NavStateManager's copy
            // lags until the first poll lands, and the gateway
            // fallback must not win that brief window at home.
            return NavStateManager.commaIp?.takeIf { GalaxyLinks.isLanIpv4(it) }
                ?: commaIp?.takeIf { GalaxyLinks.isLanIpv4(it) }
        }
        return null
    }

    /**
     * Learns the comma's current LAN address while the BLE bridge is
     * healthy: GET /api/local-access is proxied by the bridge to the
     * comma's loopback Galaxy server, which answers with the addresses
     * the comma is actually listening on. Called from the poll loop's
     * transport-sync section; [BleFailover.shouldFetchLocalAccess]
     * gates it to the transport-flip pass and then at most once per
     * [BleFailover.LEARN_INTERVAL_MS]. The per-heartbeat learn
     * (Addendum 156) runs the same fetch without the cadence gate.
     * Learning ONLY: the result is persisted for the failover, for
     * the Local probe and for future launches, but the live
     * transport and endpoint never move while Bluetooth is up.
     * Failures are log-only — a missed learn just means the failover
     * falls back to its quick check / scan.
     */
    private fun maybeLearnLocalAccessOverBle() {
        val now = System.currentTimeMillis()
        if (!BleFailover.shouldFetchLocalAccess(
                bleConnected = true,
                nowMs = now,
                lastFetchMs = lastLocalAccessLearnMs
            )
        ) return
        learnLocalAccessOverBleNow()
    }

    /** The BLE local-access fetch itself, single-flight. */
    private fun learnLocalAccessOverBleNow() {
        val ble = BleBridgeClient.getConnectedClient() ?: return
        if (!localAccessLearnInFlight.compareAndSet(false, true)) return
        lastLocalAccessLearnMs = System.currentTimeMillis()
        Thread({
            try {
                val resp = ble.request(
                    method = "GET",
                    path = "/api/local-access",
                    headers = mapOf("Accept" to "application/json"),
                    timeoutMs = 6000
                )
                if (resp.status == 200) {
                    val ips = BleFailover.parseLocalAccessIps(JSONObject(resp.bodyText()))
                    if (ips.isNotEmpty()) {
                        applyLearnedLocalIps(ips, LearnedCommaHost.Source.BLE)
                    } else {
                        Log.d(TAG, "local-access over BLE reported no LAN address")
                    }
                } else {
                    Log.d(TAG, "local-access over BLE returned HTTP ${resp.status}")
                }
            } catch (e: Exception) {
                Log.d(TAG, "local-access learn over BLE failed: ${e.message}")
            } finally {
                localAccessLearnInFlight.set(false)
            }
        }, "comma-ble-local-access").start()
    }

    /**
     * Persists a learned LAN address WITHOUT touching live connection
     * state: [saveIp] also assigns commaIp and flips the active
     * transport to IP, which must not happen while the BLE bridge is
     * healthy. This writes exactly the prefs saveIp persists
     * (comma_ip, plus last_scanned_ip via [saveLastScannedIp]) so the
     * stored state is identical — quick checks, discovery and future
     * launches all inherit the learned address.
     */
    private fun persistLearnedLocalIp(ip: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_IP, ip).apply()
        saveLastScannedIp(ip)
    }

    /**
     * Records what a local-access learn (either serving transport)
     * reported: [HeartbeatLocalIp] decides the candidate — the first
     * reported address on the phone's own subnet, replacing the
     * saved one when the comma's address moved — and a real change
     * is written to every slot the Local side reads: the in-memory
     * learned address (the failover's direct probe), the saved
     * endpoint prefs ([persistLearnedLocalIp], which quickCheckLan
     * tries) and the per-scope last-known slot
     * ([NetworkScanner.rememberLastKnown], which re-checks the scope
     * itself). An address the comma reports about itself counts as
     * verified, so it may occupy the verified-finds slot. An
     * off-subnet report changes nothing — the old candidate stays.
     */
    private fun applyLearnedLocalIps(
        reportedIps: List<String>,
        source: LearnedCommaHost.Source
    ) {
        val candidate = HeartbeatLocalIp.candidate(
            reportedIps = reportedIps,
            plan = scanner.currentPlan(),
            savedIp = getLearnedLocalIp() ?: getSavedIp(),
            transport = NavStateManager.activeTransport
        )
        if (candidate == null) {
            // No slot change (already saved / off-subnet), but a
            // reported on-subnet address is still successful
            // contact: refresh learned source+timestamp.
            reportedIps.firstOrNull {
                LanScanScope.scopeOf(it, scanner.currentPlan()) != null
            }?.let { onProvenLanHost(it, source) }
                ?: reportedIps.firstOrNull {
                    // CGNAT/Tailscale only: routable off-subnet.
                    // An off-subnet RFC1918 report changes nothing.
                    LearnedCommaHost.isCgnat(it)
                }?.let { onProvenLanHost(it, source) }
            return
        }
        onProvenLanHost(candidate, source)
        // Transport table: the learned address is handed to the
        // Local transport (Param, 2026-11-29) — Local targets it on
        // its next beat and must prove it before it counts healthy.
        updateTransportTable { TransportHealth.onLearnedIp(it, candidate) }
        Log.i(TAG, "Learned comma LAN address from the comma itself: $candidate")
    }

    private val cloudLocalAccessLearnInFlight = AtomicBoolean(false)

    /**
     * The Cloud twin of the BLE learn: GET /api/local-access over
     * the Galaxy Cloud session (the same request the scan-time probe
     * uses), recorded by [applyLearnedLocalIps]. Single-flight;
     * fetch failures are log-only inside the fetch.
     */
    private fun learnLocalAccessOverCloudNow() {
        if (!cloudLocalAccessLearnInFlight.compareAndSet(false, true)) return
        Thread({
            try {
                val ips = fetchCloudLocalAccessIps()
                if (!ips.isNullOrEmpty()) {
                    applyLearnedLocalIps(
                        ips, LearnedCommaHost.Source.GALAXY_CLOUD)
                }
            } catch (e: Exception) {
                Log.d(TAG, "local-access learn over Cloud failed: ${e.message}")
            } finally {
                cloudLocalAccessLearnInFlight.set(false)
            }
        }, "comma-cloud-local-access").start()
    }

    /**
     * Addendum 156 (Param, 2026-11-27): "When comma connected. Fetch
     * local IP too in every heartbeat if transport is not local.
     * Then use same for connecting." Called once per poll cycle
     * after a successful heartbeat fetch: while Bluetooth or Galaxy
     * Cloud serves, the comma's current LAN address is learned from
     * the comma itself (GET /api/local-access over the serving
     * session) and recorded as the Local candidate, so the existing
     * Local probe and the per-heartbeat rank upgrade the session to
     * Local at the comma's CURRENT address — a moved DHCP address
     * replaces the stale saved one on the next heartbeat instead of
     * stranding the app on a dead address until a scan happens.
     * While Local serves there is nothing to learn: the heartbeat
     * already runs over the local address. Quiet-while-updating
     * still applies — a pending software update means
     * heartbeat-only, so no learn runs. Learning never moves the
     * live transport or endpoint; only the existing rank logic does.
     */
    private val transportSwitchLock = Any()
    @Volatile
    private var lastHeartbeatLearnMs = 0L

    private fun maybeLearnLocalIpOnHeartbeat() {
        if (NavStateManager.softwareUpdatePending) return
        // I-10: the local-access learn duplicated the Cloud beat /
        // BLE learn probe on every poll cycle; space it (a DHCP move
        // is still picked up within seconds, and the transport
        // beats keep health current in between).
        val transport = NavStateManager.activeTransport
        if (transport != NavStateManager.TransportType.BLUETOOTH &&
            transport != NavStateManager.TransportType.CLOUD) return
        val now = System.currentTimeMillis()
        if (now - lastHeartbeatLearnMs < 15_000L) return
        lastHeartbeatLearnMs = now
        when (transport) {
            NavStateManager.TransportType.BLUETOOTH -> learnLocalAccessOverBleNow()
            NavStateManager.TransportType.CLOUD -> learnLocalAccessOverCloudNow()
            else -> Unit
        }
    }

    private val queueFlushInFlight = AtomicBoolean(false)

    /**
     * Offline destination queue flush (Feature 10): called from the poll
     * loop whenever a telemetry fetch just succeeded, so an attempt
     * only ever runs while the comma is connected. Runs at most one
     * background flush at a time; the send itself is a normal
     * device-confirmed flow — the SG coordinate select for COORDS
     * entries, a re-search + selectPlace for COMMA_PLACE entries
     * (Fix B). On confirmation the queue clears; on failure the entry
     * stays queued and is retried every
     * [DestinationQueue.FLUSH_RETRY_INTERVAL_MS] (Param, 2026-11-21).
     */
    private fun maybeFlushQueuedDestination() {
        if (!NavStateManager.isSgGalaxy) return
        // Phone-only rule: comma offline + phone online — do not
        // send the queued destination to a comma that cannot route.
        if (PhoneOnlyNav.shouldUsePhoneOnly(
                NavStateManager.commaNetwork, NavStateManager.phoneInternet,
                NavStateManager.commaNetworks?.link
            )
        ) return
        // The two background replays never run at once: both drive
        // NavigationManager actions whose outcome is read back
        // through the shared lastSendCode/lastSendError, so an
        // interleaved post could hand one replay the other's
        // result. Both triggers fire sequentially on the poll
        // thread and each sets its flag before its worker starts,
        // so a plain check is enough; skipping costs nothing (no
        // failure is noted) and the next poll retries.
        if (placesSyncInFlight.get()) return
        val entry = DestinationQueue.loadEntry(context)
        if (!DestinationQueue.shouldFlush(commaFound = true, hasQueued = entry != null, lastFailureAtMs = DestinationQueue.lastFlushFailureAtMs)) return
        if (!queueFlushInFlight.compareAndSet(false, true)) return
        val queued = entry!!
        Thread({
            try {
                // Addendum 155: a flush attempt is send activity —
                // refresh the pending grace so the clear guard's
                // backstop measures from the last try, not the tap.
                NavStateManager.refreshDestinationPending(queued.displayDestination())
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "sending queued destination '${queued.name}' to the comma"
                )
                val endpoint = getEffectiveNavigationEndpoint()
                val baseUrl = SgGalaxyClient.baseUrlFor(endpoint)
                val coordsDest = if (queued.kind == DestinationQueue.Kind.COORDS) {
                    queued.coordsDestination()
                } else {
                    null
                }
                if (queued.kind == DestinationQueue.Kind.COORDS && coordsDest == null) {
                    // Malformed queued entry: drop it instead of
                    // NPE-crashing the flush every retry interval.
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "dropping malformed queued destination '${queued.name}' (no coordinates)"
                    )
                    DestinationQueue.clear(context)
                    NavStateManager.queuedDestination = null
                    NavStateManager.notifyChanged()
                    return@Thread
                }
                val ok = when (queued.kind) {
                    DestinationQueue.Kind.COORDS -> NavigationManager().sendToCommaSg(
                        baseUrl, coordsDest!!, NavStateManager.sgRevision
                    )
                    DestinationQueue.Kind.COMMA_PLACE -> flushQueuedCommaPlace(baseUrl, queued)
                }
                if (ok) {
                    DestinationQueue.clear(context)
                    DestinationQueue.noteFlushSuccess()
                    NavStateManager.queuedDestination = null
                    NavStateManager.queuedOutOfSync = false
                    NavStateManager.notifyChanged()
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "queued destination '${queued.name}' delivered — comma accepted it"
                    )
                    notifyDiagnostic("Queued destination sent to comma: ${queued.name}")
                } else {
                    DestinationQueue.noteFlushFailure()
                    // Out of sync only when the comma ANSWERED but
                    // still did not accept the destination (Addendum
                    // 122); a send that never arrived means the comma
                    // is not connected, and the indicator must say so
                    // (Addendum 146, Param 2026-11-25). Refresh the
                    // comma's network snapshot so the message can name
                    // the Wi-Fi it is on (Param, 2026-11-21), then
                    // notify either way: the Wi-Fi detail may have
                    // changed even when the sync flag did not.
                    NavStateManager.queuedOutOfSync =
                        DestinationQueue.sendWasAnswered(NavigationManager.lastSendCode)
                    try {
                        NavigationManager().fetchNetworksSg(baseUrl)
                    } catch (e: Exception) {
                        Log.d(TAG, "Networks refresh for the sync message failed: ${e.message}")
                    }
                    NavStateManager.notifyChanged()
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "queued destination '${queued.name}' not accepted — " +
                            if (DestinationQueue.sendWasAnswered(NavigationManager.lastSendCode)) {
                                "comma answered HTTP ${NavigationManager.lastSendCode}; will retry while connected"
                            } else {
                                "comma did not answer; will retry while connected"
                            }
                    )
                    notifyDiagnostic("Queued destination send failed — will retry in 15 seconds while the comma stays connected")
                }
            } catch (e: Exception) {
                DestinationQueue.noteFlushFailure()
                Log.w(TAG, "Queued destination flush failed: ${e.message}")
            } finally {
                queueFlushInFlight.set(false)
            }
        }, "comma-queue-flush").start()
    }

    private val placesSyncInFlight = AtomicBoolean(false)

    /**
     * Addendum 163: saved-place sync, the outbox twin of the
     * destination-queue flush above — called from the poll loop
     * whenever a telemetry fetch just succeeded, so a replay only
     * ever runs while the comma is connected. Single-flight; after a
     * transport failure the next attempt waits
     * [PendingPlaces.SYNC_RETRY_INTERVAL_MS].
     */
    private fun maybeSyncPendingPlaces() {
        if (!NavStateManager.isSgGalaxy) return
        // Never concurrent with the destination-queue flush (see
        // maybeFlushQueuedDestination): the shared lastSendCode
        // must belong to this replay alone, or a transport-dead
        // post could be misread as an answered refusal and the op
        // dropped. Skipping notes no failure; the next poll (1 s)
        // retries once the flush has finished.
        if (queueFlushInFlight.get()) return
        if (!PendingPlaces.shouldSync(
                hasPending = PendingPlaces.loadOps(context).isNotEmpty(),
                lastFailureAtMs = PendingPlaces.lastSyncFailureAtMs
            )
        ) return
        if (!placesSyncInFlight.compareAndSet(false, true)) return
        Thread({
            try {
                syncPendingPlaces()
            } catch (e: Exception) {
                PendingPlaces.noteSyncFailure()
                Log.w(TAG, "Pending places sync failed: ${e.message}")
            } finally {
                placesSyncInFlight.set(false)
            }
        }, "comma-places-sync").start()
    }

    /**
     * Replays the outbox in recorded order through the usual
     * NavigationManager place actions. Every answered action applies
     * its response snapshot, so each op is decided against the
     * FRESHEST comma state ([PendingPlaces.decide] over
     * [NavStateManager.commaSnapshotFavorites]). Per op: already
     * confirmed on the comma — dropped without posting; posted —
     * dropped on success; answered refusal — journaled with the
     * comma's reason, surfaced, and dropped (a hard refusal never
     * heals by retrying); transport failure — the replay halts and
     * this op and everything after it stay queued.
     */
    private fun syncPendingPlaces() {
        val baseUrl = SgGalaxyClient.baseUrlFor(getEffectiveNavigationEndpoint())
        val navManager = NavigationManager()
        var changed = false
        // agy round-2 F3: the try/finally guarantees EVERY exit —
        // the ASK_USER halt, the transport-failure halt, an
        // exception mid-loop — reconciles a possibly orphaned
        // parked conflict and delivers the change notification
        // for ops dropped along the way.
        try {
        for (op in PendingPlaces.loadOps(context)) {
            // One snapshot per op (agy round-2 F4): decide() and
            // every branch below read the SAME list, so a
            // concurrent snapshot update cannot make a branch act
            // on an entry decide() never saw.
            val snapshot = NavStateManager.commaSnapshotFavorites
            val plan = PendingPlaces.decide(op, snapshot)
            when (plan.decision) {
                PendingPlaces.SyncDecision.CONFIRMED_DROP -> {
                    PendingPlaces.dropOp(context, op)
                    changed = true
                }
                PendingPlaces.SyncDecision.DROP_MOOT -> {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_HTTP,
                        "Pending place label dropped — the place is no longer on the comma"
                    )
                    PendingPlaces.dropOp(context, op)
                    changed = true
                }
                PendingPlaces.SyncDecision.ASK_USER -> {
                    // Addendum 180: the same place exists on the
                    // comma under a different name. Park the op and
                    // let the user choose which name to keep; the
                    // replay halts here (this op and the rest stay
                    // queued). agy F2/F5/F6/F9b: the entry is matched
                    // from THIS pass's snapshot — by the comma id
                    // decide() targeted, or, when that id is null,
                    // by location against the op's own coordinates
                    // (matching a null id could pick the wrong entry
                    // or none at all). Parking is atomic with the op
                    // still being queued and carries both sides'
                    // labels so neither is lost; only a NEWLY parked
                    // conflict notifies listeners — a parked one
                    // re-decided on every poll must not spam them.
                    val entry = if (plan.targetId != null) {
                        snapshot.firstOrNull { it.commaId == plan.targetId }
                    } else {
                        val opPlace = NavDestination(
                            name = op.name ?: "",
                            placeName = op.address ?: op.name ?: "",
                            latitude = op.latitude,
                            longitude = op.longitude
                        )
                        snapshot.firstOrNull {
                            CommaPlaces.sameLocation(it, opPlace)
                        }
                    }
                    if (entry != null) {
                        // agy round-2 F1: refresh the parked
                        // conflict whenever the fresh one differs —
                        // the comma entry can be renamed or labeled
                        // while the choice sits parked, and the
                        // chooser must show (and resolve against)
                        // current data, not park-time data. An
                        // unchanged conflict writes nothing and
                        // notifies nobody (F9b preserved).
                        val fresh = PendingPlaces.NameConflict(
                            placeId = op.placeId,
                            commaId = entry.commaId,
                            commaName = entry.name,
                            phoneName = op.name ?: "",
                            address = entry.placeName,
                            latitude = entry.latitude,
                            longitude = entry.longitude,
                            label = op.label,
                            commaLabel = entry.commaLabel
                        )
                        val parked = PendingPlaces.loadNameConflict(context)
                        if (parked != fresh) {
                            val recorded = PendingPlaces
                                .noteNameConflictIfOpPresent(context, op, fresh)
                            if (recorded) {
                                ConnectionJournal.record(
                                    ConnectionJournal.CAT_HTTP,
                                    "Saved-place name conflict parked: comma " +
                                        "\"${entry.name}\" vs phone \"${op.name}\" " +
                                        "— waiting for the user to choose"
                                )
                                changed = true
                            }
                        }
                    }
                    return
                }
                PendingPlaces.SyncDecision.POST_SAVE,
                PendingPlaces.SyncDecision.POST_REMOVE,
                PendingPlaces.SyncDecision.POST_LABEL -> {
                    val ok = when (plan.decision) {
                        PendingPlaces.SyncDecision.POST_SAVE ->
                            navManager.favoriteCommaPlaceSg(
                                baseUrl,
                                NavDestination(
                                    name = op.name ?: "",
                                    placeName = op.address ?: op.name ?: "",
                                    latitude = op.latitude,
                                    longitude = op.longitude
                                ),
                                op.label
                            )
                        PendingPlaces.SyncDecision.POST_REMOVE ->
                            navManager.removeCommaFavoriteSg(
                                baseUrl,
                                snapshot
                                    .firstOrNull { it.commaId == op.placeId }
                                    ?: NavDestination(
                                        name = op.name ?: "",
                                        placeName = op.address ?: "",
                                        commaId = op.placeId
                                    )
                            )
                        else -> navManager.labelCommaFavoriteSg(
                            baseUrl,
                            NavDestination(
                                name = op.name ?: "",
                                placeName = op.address ?: "",
                                commaId = plan.targetId ?: op.placeId
                            ),
                            op.label
                        )
                    }
                    if (ok) {
                        PendingPlaces.dropOp(context, op)
                        changed = true
                    } else if (PendingPlaces.shouldQueue(NavigationManager.lastSendCode)) {
                        // The comma never answered: stop here and
                        // keep this op and everything after it.
                        PendingPlaces.noteSyncFailure()
                        return
                    } else {
                        val reason = NavigationManager.lastSendError
                            ?: "comma answered HTTP ${NavigationManager.lastSendCode}"
                        ConnectionJournal.record(
                            ConnectionJournal.CAT_HTTP,
                            "Pending place change refused by the comma: $reason"
                        )
                        notifyDiagnostic("Saved-place sync refused: $reason")
                        PendingPlaces.dropOp(context, op)
                        changed = true
                    }
                }
            }
        }
        PendingPlaces.noteSyncSuccess()
        } finally {
            // agy F4: ops resolved by any path above can orphan a
            // parked name conflict — never leave one behind.
            PendingPlaces.clearConflictIfOrphaned(context)
            if (changed) NavStateManager.notifyChanged()
        }
    }

    /**
     * Fix B: flushes a queued comma suggestion. Re-runs the recorded
     * comma search under a fresh session (the same function the UI
     * search uses, so the session + search-time revision bookkeeping is
     * identical), re-finds the place via [DestinationQueue.matchCommaPlace],
     * and sends it through the same confirmed flows a live tap uses —
     * the coordinate select when the fresh match carries coordinates,
     * selectPlace when it is still a temporary suggestion. Returns
     * false (one counted attempt) when the query is gone, the place no
     * longer appears, or the comma does not confirm.
     */
    private fun flushQueuedCommaPlace(baseUrl: String, entry: DestinationQueue.Entry): Boolean {
        val query = entry.query?.takeIf { it.isNotBlank() } ?: run {
            Log.w(TAG, "Queued comma place '${entry.name}' has no recorded query — cannot re-search")
            return false
        }
        val navManager = NavigationManager()
        NavigationManager.beginCommaSearchSession()
        val results = navManager.searchPlacesCommaSg(query, baseUrl)
        val match = DestinationQueue.matchCommaPlace(entry, results) ?: run {
            Log.w(TAG, "Queued comma place '${entry.name}' not found in a fresh search for '$query'")
            return false
        }
        return if (match.hasCoordinates) {
            navManager.sendToCommaSg(baseUrl, match, NavStateManager.sgRevision)
        } else {
            navManager.selectCommaPlaceSg(baseUrl, match, NavStateManager.sgRevision)
        }
    }

    /**
     * runLoop, transport sync (extracted 2026-11-08): holds
     * the active transport to the mode policy — Bluetooth
     * mode follows the BLE link; AUTO runs the Local ->
     * Bluetooth -> Galaxy priority with immediate switches
     * on failure; Local and Cloud pin their transport.
     * Mutates only client fields; the loop calls it once
     * per cycle before fetching.
     */
    private fun syncTransportForMode(): String {
        val curLoopMode = getConnectionMode()
        if (curLoopMode == MODE_BLUETOOTH) {
            if (BleBridgeClient.isSharedClientConnected()) {
                if (NavStateManager.activeTransport != NavStateManager.TransportType.BLUETOOTH) {
                    NavStateManager.setActiveTransport(NavStateManager.TransportType.BLUETOOTH, TransportArbiter.Source.MODE_PIN)
                    commaFound = true
                    if (isGalaxyCloud) {
                        isGalaxyCloud = false
                        commaIp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            .getString(KEY_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
                            ?: "127.0.0.1"
                    }
                    // Fresh Bluetooth transport: learn the comma's
                    // LAN address right away instead of waiting out
                    // the periodic learn interval.
                    lastLocalAccessLearnMs = 0L; lastHeartbeatLearnMs = 0L
                }
                // While Bluetooth is healthy, keep the learned LAN
                // address fresh (flip pass + at most once a minute)
                // so a later drop can fail over by direct probe.
                maybeLearnLocalAccessOverBle()
            }
        } else if (curLoopMode == MODE_AUTO) {
            // Priority in AUTO: Local (1) -> Bluetooth (2) -> Cloud (3)
            val curTransport = NavStateManager.activeTransport
            val bleConnected = BleBridgeClient.isSharedClientConnected()

            if (curTransport == NavStateManager.TransportType.IP) {
                // Local is Priority 1; stay on IP transport when working.
                // If Local is unreachable/failing, switch immediately to next available transport:
                if (!commaFound || failures > 0) {
                    // Non-blocking proof: this is the poll thread; a
                    // synchronous BLE beat can park behind the bridge
                    // mutex for a whole maintainer connect.
                    if (bluetoothProvenNonBlocking()) {
                        val savedLocal = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            .getString(KEY_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
                            ?: "127.0.0.1"
                        commitTransportSwitch(
                            NavStateManager.TransportType.BLUETOOTH, TransportArbiter.Source.FAILOVER,
                            endpoint = savedLocal,
                            diagnostic = "Local unreachable — switched immediately to Bluetooth"
                        ) { lastLocalAccessLearnMs = 0L; lastHeartbeatLearnMs = 0L }
                    } else if (failures >= 2 && isCloudConfigured()) {
                        val cloudUrl = getGalaxyCloudBase()
                        commitTransportSwitch(
                            NavStateManager.TransportType.CLOUD, TransportArbiter.Source.FAILOVER,
                            endpoint = cloudUrl, saveEndpoint = true,
                            diagnostic = "Local unreachable and Bluetooth not connected — switched immediately to Galaxy Cloud"
                        )
                    }
                }
            } else if (curTransport == NavStateManager.TransportType.BLUETOOTH) {
                if (bleConnected) {
                    maybeLearnLocalAccessOverBle()
                } else {
                    // Bluetooth dropped: background failover only —
                    // learned LAN address first, then quick check,
                    // scan, then Cloud (maybeBleFailoverToLan). The
                    // old synchronous quickCheckLan on the poll thread
                    // stalled telemetry and its immediate Cloud switch
                    // made the learned-address path dead code whenever
                    // Cloud was configured.
                    maybeBleFailoverToLan()
                }
            } else {
                // Currently on Cloud or unassigned: promote to Bluetooth
                // (Priority 2 over 3) once device-state proven (I-10).
                // Poll thread: table-only proof, beat runs in background.
                if (bluetoothProvenNonBlocking()) {
                    commitTransportSwitch(
                        NavStateManager.TransportType.BLUETOOTH,
                        TransportArbiter.Source.PROMOTION,
                        diagnostic = "Bluetooth connected — switched to Bluetooth"
                    ) {
                        if (isGalaxyCloud) {
                            isGalaxyCloud = false
                            commaIp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                                .getString(KEY_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
                                ?: "127.0.0.1"
                        }
                        lastLocalAccessLearnMs = 0L; lastHeartbeatLearnMs = 0L
                    }
                }
            }
        } else if (curLoopMode == MODE_LOCAL) {
            if (NavStateManager.activeTransport != NavStateManager.TransportType.IP) {
                NavStateManager.setActiveTransport(NavStateManager.TransportType.IP, TransportArbiter.Source.MODE_PIN)
            }
        } else if (curLoopMode == MODE_CLOUD) {
            if (NavStateManager.activeTransport != NavStateManager.TransportType.CLOUD) {
                NavStateManager.setActiveTransport(NavStateManager.TransportType.CLOUD, TransportArbiter.Source.MODE_PIN)
            }
        }
        return curLoopMode
    }

    /**
     * Keeps Local's tracked availability fresh (Param, 2026-11-12:
     * AUTO tracks all three transports always). Bluetooth's state
     * is read live and Cloud's is its configured state, so Local is
     * the only probe: it runs on its own thread (the poll thread
     * never blocks on the LAN), gated by
     * [TransportReadiness.shouldProbeLocal] — every cycle while a
     * lower-priority transport serves, single-flight so an
     * unanswered probe self-throttles. While Local itself serves,
     * the heartbeat records the serving path (see fetchSgTelemetry).
     */
    private fun trackLocalAvailability(curLoopMode: String) {
        if (curLoopMode == MODE_AUTO &&
            MODE_LOCAL !in galaxyPriorityModes()) return
        if (!TransportReadiness.shouldProbeLocal(
                curLoopMode,
                NavStateManager.activeTransport,
                scanner.lanScanAllowed(),
                localProbeInFlight.get()
            )
        ) return
        // I-10: spaced like the other non-serving beats instead of
        // probing the LAN on every poll cycle.
        val now = System.currentTimeMillis()
        if (now - (lastBeatLaunchMs[TransportHealth.Path.LOCAL] ?: 0L) <
            TransportHealth.beatIntervalMs(TransportHealth.Path.LOCAL)
        ) return
        if (!localProbeInFlight.compareAndSet(false, true)) return
        lastBeatLaunchMs[TransportHealth.Path.LOCAL] = now
        launchWorker("comma-local-probe") {
            try {
                val found = scanner.quickCheckLan()
                if (found != null) lastProbedLocalIp = found
                // Transport table: the probe is the Local path's
                // heartbeat while another transport serves.
                recordTransportBeat(TransportHealth.Path.LOCAL, found != null, found)
            } catch (e: Exception) {
                Log.w(TAG, "Local availability probe failed: ${e.message}")
            } finally {
                localProbeInFlight.set(false)
            }
        }
    }

    private fun runLoop(gen: Int) {
        var lanCooldown = 0
        while (running.get() && gen == loopGeneration) {
            if (SimulationEngine.isSimulating) {
                commaFound = true
                sleep(400)
                continue
            }

            // Per-software transport activation: Galaxy loop
            // fully off for non-StarPilot / Comma Connect /
            // Sunny BLE (review r2).
            val loopMode = getConnectionMode()
            val loopBranch = Onboarding.savedBranch(context)
            if (loopMode == MODE_COMMA_CONNECT ||
                loopMode == SunnyBle.MODE ||
                (loopMode == MODE_AUTO &&
                    galaxyPriorityModes().isEmpty()) ||
                (loopBranch != null &&
                    !TransportActivation.galaxyActive(loopBranch))
            ) {
                commaFound = false
                NavStateManager.forcedOffroad = false
                sleep(5000)
                continue
            }
            val curLoopMode = syncTransportForMode()
            trackLocalAvailability(curLoopMode)
            // Local promotion is owned by applyTransportSelection
            // below (health table; trackLocalAvailability records
            // the Local beat into it) — the old tracked-availability
            // applyAutoChoice duplicated that one move.
            // Transport layer (Param, 2026-11-29): beat the
            // non-serving paths in parallel and let the health
            // table's priority selection promote among the healthy.
            runTransportBeats()
            applyTransportSelection()

            // 1. Non-blocking Background Discovery: Check local LAN and Galaxy Cloud without freezing telemetry
            if (commaIp == null) {
                if (isConnecting.get()) {
                    dispatchPowerFallback()
                    sleep(500)
                    continue
                }
                val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_IP, null)
                if (GalaxyCloudHost.isCloudEndpoint(saved) && isCloudPinnedByUser()) {
                    commaIp = saved
                    isGalaxyCloud = true
                    NavStateManager.setActiveTransport(NavStateManager.TransportType.CLOUD, TransportArbiter.Source.STARTUP)
                } else {
                    triggerStartupConnectionSequence()
                    dispatchPowerFallback()
                    sleep(1000)
                    continue
                }
            } else {
                isGalaxyCloud = GalaxyCloudHost.isCloudEndpoint(commaIp)
            }

            val endpoint = commaIp ?: continue
            val started = System.currentTimeMillis()
            val sgMode = isSgEndpoint(endpoint, isGalaxyCloud)
            NavStateManager.setSgGalaxy(sgMode)
            if (isGalaxyCloud && !sgMode) {
                when {
                    GalaxyCloudSession.authFailed -> {
                        if (!cloudAuthNoticeShown) {
                            cloudAuthNoticeShown = true
                            notifyDiagnostic("Galaxy Cloud sign-in failed — reconnect to the comma locally to re-pair the App Key.")
                        }
                    }
                    !GalaxyCloudSession.hasPassword() -> {
                        if (!cloudSgNoticeShown) {
                            cloudSgNoticeShown = true
                            notifyDiagnostic("Galaxy Cloud on SG needs to pair — connect to the comma locally once (LAN or hotspot) and the App Key pairs automatically, or use LAN, hotspot, or Bluetooth.")
                        }
                    }
                }
            } else if (!isGalaxyCloud) {
                cloudSgNoticeShown = false
                cloudAuthNoticeShown = false
            }

            ensureGpsGate()

            // I-12: reset per cycle (fetchSgTelemetry also resets
            // it) so a stale quiet flag can never suppress a real
            // failure on the legacy path.
            sgQuietPoll = false
            val pkt = try {
                if (sgMode) {
                    fetchSgTelemetry(endpoint)
                } else if (NavStateManager.softwareUpdatePending) {
                    // I-12 quiet mode on the legacy path too:
                    // connectivity check only, no params fetch.
                    sgQuietPoll = true
                    if (!isGalaxyCloud) fetchDirectDeviceState(endpoint)
                    null
                } else {
                    if (!isGalaxyCloud) fetchDirectDeviceState(endpoint)
                    fetchParams(endpoint, isGalaxyCloud)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Fetch error from $endpoint: ${e.message}")
                // I-31: journal, don't just logcat (repeat-collapsed).
                ConnectionJournal.recordError(
                    ConnectionJournal.CAT_HTTP, "telemetry fetch from $endpoint", e
                )
                null
            }

            if (pkt != null) {
                failures = 0
                recoveryAttempts = 0
                commaFound = true
                // Transport table: the serving fetch IS this path's
                // heartbeat — record its outcome (Param, 2026-11-29).
                recordServingBeat(endpoint, ok = true)
                // Addendum 156: every heartbeat on a non-Local
                // transport also learns the comma's current LAN
                // address from the comma itself, so the Local probe
                // connects at the fresh address (see
                // maybeLearnLocalIpOnHeartbeat).
                maybeLearnLocalIpOnHeartbeat()
                // Phone GPS/speed only fill what the comma packet
                // lacks, on every transport (Addendum 176), and
                // only under their own display toggles (agy
                // review, 2026-12-05).
                // Last car location: comma's OWN fix only, only
                // while Bluetooth-connected (not WiFi/cloud alone).
                pkt.gps?.let { commaGps ->
                    if (CommaLocationStore.shouldRecord(
                            BleBridgeClient.isSharedClientConnected())
                    ) CommaLocationStore.record(
                        context, commaGps, System.currentTimeMillis())
                }
                val liveGps = pkt.gps
                    ?: if (NavStateManager.usePhoneLocation) lastPhoneGps else null
                val liveSpeed = if (pkt.speedMs > 0.0) pkt.speedMs
                    else if (NavStateManager.usePhoneSpeed) gpsSpeedMs
                    else pkt.speedMs
                val withPower = pkt.copy(
                    power = NavStateManager.latestPower,
                    gps = liveGps,
                    speedMs = liveSpeed,
                    // agy round-6 F2: this packet just arrived
                    // from the comma — bind that origin now, on
                    // the poll thread, not at UI delivery time.
                    fromLiveComma = true
                )
                NavStateManager.updateTelemetry(withPower, commaIp, withPower.fromLiveComma, isGalaxyCloud)
                // Addendum 143: keep the comma's network snapshot
                // fresh (its link is the positive half of the Net
                // verdict; snapshot never says online). One GET
                // every 30 s, immediately on a new endpoint, and
                // promptly when the snapshot word flips against
                // the link (offline<->unknown) so recovery does
                // not wait out the 30 s. Failed/absent endpoint
                // still obeys the cooldown — no 1 Hz storm over
                // BLE. After updateTelemetry so commaIp/presence
                // are current; epoch guard drops stale results.
                run {
                    val nowMono = android.os.SystemClock.elapsedRealtime()
                    val word = NavStateManager.commaNetwork
                    val link = NavStateManager.commaNetworks?.link
                    val flipped = lastCommaNetworkWord != null &&
                        ConnectivityMatrix.snapshotSaysOffline(lastCommaNetworkWord) !=
                            ConnectivityMatrix.snapshotSaysOffline(word) &&
                        ((ConnectivityMatrix.snapshotSaysOffline(word) &&
                            !ConnectivityMatrix.linkIsNone(link)) ||
                            (!ConnectivityMatrix.snapshotSaysOffline(word) &&
                                ConnectivityMatrix.linkIsNone(link)))
                    if (flipped) pendingFlipRefresh = true
                    lastCommaNetworkWord = word
                    val epochNow = NavStateManager.commaConnectionEpoch
                    val due = endpoint != lastNetworksRefreshEndpoint ||
                        epochNow != lastNetworksRefreshEpoch ||
                        nowMono - lastNetworksRefreshMonoMs >= 30_000L ||
                        (pendingFlipRefresh &&
                            nowMono - lastNetworksRefreshMonoMs >= 5_000L)
                    if (sgMode && !NavStateManager.softwareUpdatePending && due &&
                        networksRefreshInFlight.compareAndSet(false, true)
                    ) {
                        lastNetworksRefreshMonoMs = nowMono
                        lastNetworksRefreshEndpoint = endpoint
                        lastNetworksRefreshEpoch = epochNow
                        val epoch = epochNow
                        pendingFlipRefresh = false
                        try {
                        if (!launchWorker("comma-networks-refresh") {
                            try {
                                val linkBefore = NavStateManager.commaNetworks?.link
                                NavigationManager().fetchNetworksSg(
                                    SgGalaxyClient.baseUrlFor(endpoint), epoch)
                                if (NavStateManager.commaNetworks?.link != linkBefore) {
                                    NavStateManager.notifyChanged()
                                }
                            } catch (e: Exception) {
                                Log.d(TAG, "Networks refresh failed: ${e.message}")
                            } finally {
                                networksRefreshInFlight.set(false)
                            }
                        }) networksRefreshInFlight.set(false)
                        } catch (e: Exception) {
                            networksRefreshInFlight.set(false)
                            Log.d(TAG, "Networks refresh launch failed: ${e.message}")
                        }
                    }
                }
                mainHandler.post {
                    for (l in packetListeners) {
                        try { l.onPacket(withPower) } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                    }
                }

                // Offline destination queue (Feature 10): the comma just
                // answered — flush a queued destination if one is waiting.
                maybeFlushQueuedDestination()

                // Addendum 163: the comma just answered — sync any
                // saved-place changes made while it was unreachable.
                maybeSyncPendingPlaces()

                // When on local Wi-Fi, periodically ensure Galaxy Cloud URL is grabbed and saved
                if (!isGalaxyCloud && endpoint != "127.0.0.1" && sgPollCount % 60 == 5) {
                    Thread {
                        try {
                            val cloudUrl = LanPairing.fetchGalaxyStatusUrl(endpoint)
                            if (!cloudUrl.isNullOrBlank()) saveGalaxyCloudBase(cloudUrl)
                        } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                    }.start()
                }

                // If on Galaxy Cloud or on Bluetooth in AUTO mode, check for local Wi-Fi comma (Priority 1)
                // I-10: in AUTO the Local probe already runs in
                // trackLocalAvailability + applyTransportSelection;
                // this quick-check only remains for pinned-Cloud
                // sessions, so the LAN is not probed twice per cycle.
                val checkLan = curLoopMode != MODE_AUTO &&
                    isGalaxyCloud && !isCloudPinnedByUser()
                if (checkLan) {
                    lanCooldown++
                    if (lanCooldown >= 3) {
                        lanCooldown = 0
                        if (lanQuickCheckInFlight.compareAndSet(false, true)) Thread({
                            val lanCandidate = try { scanner.quickCheckLan() } finally { lanQuickCheckInFlight.set(false) }
                            if (lanCandidate != null) {
                                commitTransportSwitch(
                                    NavStateManager.TransportType.IP,
                                    TransportArbiter.Source.PROMOTION,
                                    endpoint = lanCandidate, saveEndpoint = true,
                                    diagnostic = "Local comma appeared! Switched to $lanCandidate:8082"
                                ) { saveLastScannedIp(lanCandidate) }
                            }
                        }, "comma-lan-quick-check").start()
                    }
                }
            } else if (sgQuietPoll) {
                // I-12: software-update quiet poll — null by design
                // (heartbeat only). Not a failure: no failure count,
                // no failover/rediscovery, no power fallback. The
                // comma rebooting mid-update must not look like a
                // disconnect to the transport layer.
                Log.d(TAG, "Quiet poll (software update pending) — heartbeat only")
            } else {
                failures++
                commaFound = false
                // I-13: sustained failure = disconnect; drop the
                // endpoint's cached SG classification so rediscovery
                // re-probes (DHCP may have moved the address). A
                // single blip keeps the cache.
                // H4: never evict a positive SG classification on
                // fetch failure — reprobing a healthy comma during
                // a blip demotes it to the legacy path.
                if (failures >= 2 && galaxyModeCache[endpoint]?.isSg != true) {
                    evictGalaxyMode(endpoint)
                }
                // Transport table: a failed serving fetch is this
                // path's failed heartbeat (Param, 2026-11-29).
                servingTransportPath()?.let { recordTransportBeat(it, ok = false) }
                Log.w(TAG, "Failed fetching params from $endpoint (failure $failures/$MAX_FAILURES)")

                // Seamless power fallback: feed live battery and drive state so display is NEVER blocked
                dispatchPowerFallback()

                if (curLoopMode == MODE_AUTO) {
                    if (NavStateManager.activeTransport == NavStateManager.TransportType.IP && bluetoothProven()) {
                        NavStateManager.setActiveTransport(NavStateManager.TransportType.BLUETOOTH, TransportArbiter.Source.FAILOVER)
                        commaFound = true
                        failures = 0
                        commaIp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                            .getString(KEY_IP, null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
                            ?: "127.0.0.1"
                        isGalaxyCloud = false
                        notifyDiagnostic("Local fetch failed — switched immediately to Bluetooth")
                    } else if (failures >= 2 && recoveryBackoffAllows()) {
                        triggerImmediateAutoFailover()
                    }
                } else if (failures >= MAX_FAILURES) {
                    failures = 0
                    if (getConnectionMode() == MODE_LOCAL) {
                        if (recoveryBackoffAllows()) {
                            Log.i(TAG, "Local mode offline, auto-scanning network for Comma...")
                            triggerStartupConnectionSequence()
                        }
                    } else {
                        Log.i(TAG, "Mode is ${getConnectionMode()}, keeping selected transport and retrying...")
                    }
                }
            }

            val elapsed = System.currentTimeMillis() - started
            val isNavigating = NavStateManager.activeDestination != null && !NavStateManager.navClearedByUser
            val baseDelay = when {
                isNavigating -> 1000L
                sgMode -> currentSgPollIntervalMs(POLL_MS)
                else -> POLL_MS
            }
            // While every fetch is failing, stretch the cadence
            // (PollBackoff): an offline comma must not cost a request
            // per second through the Cloud relay or on the LAN.
            val pollDelay = PollBackoff.effectiveDelayMs(baseDelay, failures)
            sleep((pollDelay - elapsed).coerceIn(50L, pollDelay))
        }
    }

    private fun sgClientFor(endpoint: String): SgGalaxyClient {
        val base = if (GalaxyCloudHost.isCloudEndpoint(endpoint)) {
            getGalaxyCloudBase()
        } else {
            "http://$endpoint:${NetworkScanner.PORT}"
        }
        if (sgClientBase != base) {
            sgClient = SgGalaxyClient(base)
            sgClientBase = base
        }
        return sgClient!!
    }

    /**
     * Probes (once per endpoint) whether the comma serves the SG typed APIs.
     * Cloud endpoints are probed only when a Galaxy password is saved — the
     * probe's first request signs in via [GalaxyCloudSession] on a 401.
     * Without a password, Cloud stays on the legacy path.
     */
    private fun isSgEndpoint(endpoint: String, isCloud: Boolean): Boolean {
        if (isCloud && !GalaxyCloudSession.hasPassword()) return false
        // I-12: quiet mode allows connectivity checks only — the
        // probe IS a nav-status fetch, so during a pending update
        // never probe. A pending update was started through the SG
        // path, so an uncached endpoint is treated as SG and the
        // quiet branch's heartbeat is the only traffic.
        if (NavStateManager.softwareUpdatePending) {
            return galaxyModeCache[endpoint]?.isSg ?: true
        }
        // I-13: TTL-checked cache (positive and negative). An
        // expired entry is dropped and re-probed, so an address
        // DHCP has since given to another device is reclassified
        // instead of inheriting the old comma's mode.
        val previous = galaxyModeCache[endpoint]
        previous?.let { entry ->
            val ttlMs = if (entry.isSg) SG_MODE_POSITIVE_TTL_MS else SG_MODE_NEGATIVE_TTL_MS
            if (monotonicMs() - entry.probedAtMs < ttlMs) {
                return entry.isSg
            }
        }
        val (probeCode, probeStatus) = sgClientFor(endpoint).probeWithCode()
        val sg = probeStatus != null
        if (sg) {
            galaxyModeCache[endpoint] = GalaxyModeEntry(true, monotonicMs())
        } else if (probeCode == 404 || probeCode == 405) {
            // Definitive "not SG" only (H4).
            galaxyModeCache[endpoint] = GalaxyModeEntry(false, monotonicMs())
        } else {
            // IO/timeout/5xx: keep any previous positive
            // classification; cache nothing negative.
            return previous?.isSg ?: false
        }
        if (sg && probeStatus != null) {
            learnDongleFromGalaxy(endpoint)
            // Stash the probe's nav-status snapshot so the first SG poll
            // reuses it instead of immediately refetching (review A7).
            pendingProbe = PendingProbe(
                endpoint,
                SgGalaxyClient.NavStatusResponse(
                    probeStatus,
                    probeStatus.optString("routeKey", "").ifEmpty { null }
                ),
                monotonicMs()
            )
            notifyDiagnostic(
                if (isCloud) {
                    "Galaxy Cloud signed in — polling the typed Galaxy API (SecretGoodStarPilot)"
                } else {
                    "Comma serves the typed Galaxy API (SecretGoodStarPilot) — polling /api/navigation/status"
                }
            )
        }
        return sg
    }

    /**
     * SLC-offset fetch interval: 60 s normally, stretched to 10 min after
     * [SLC_NULL_STREAK_FOR_BACKOFF] consecutive null results. Current SG
     * always returns null (its typed settings rows carry no key field), so
     * without the backoff this is one wasted request per minute forever.
     * Any non-null result resets the streak in [fetchSgTelemetry].
     */
    private fun currentSlcIntervalMs(): Long =
        if (slcNullStreak >= SLC_NULL_STREAK_FOR_BACKOFF) SLC_BACKOFF_MS else SLC_POLL_MS

    /**
     * Adaptive SG poll interval (review A7): while the most recent SG device
     * state says the comma is parked/standby/offroad, poll every 5 s; while
     * driving or when the state is unknown, keep the base interval
     * (1 s LAN / 1.2 s Galaxy Cloud). Legacy-params polling never calls this.
     */
    private fun currentSgPollIntervalMs(baseMs: Long): Long {
        val state = lastSgDeviceState?.lowercase()?.trim()
        return if (state != null && state in PARKED_DEVICE_STATES) SG_PARKED_POLL_MS else baseMs
    }

    /**
     * Journals heartbeat transitions (2026-11-19): lost, then
     * recovered with the outage length and missed beats. Shared
     * by the normal poll and the I-12 quiet poll so both paths
     * record the same evidence.
     */
    private fun noteHeartbeatTransition(deviceState: JSONObject?, nowState: Long) {
        if (deviceState == null) {
            if (heartbeatLostSinceMs == 0L) {
                heartbeatLostSinceMs = nowState
                heartbeatMissedBeats = 0
                ConnectionJournal.record(
                    ConnectionJournal.CAT_HEARTBEAT,
                    "heartbeat lost (the comma did not answer)"
                )
            }
            heartbeatMissedBeats++
        } else if (heartbeatLostSinceMs != 0L) {
            val lostSeconds = (nowState - heartbeatLostSinceMs) / 1000.0
            ConnectionJournal.record(
                ConnectionJournal.CAT_HEARTBEAT,
                "heartbeat recovered after " +
                    String.format(java.util.Locale.US, "%.1f", lostSeconds) +
                    "s ($heartbeatMissedBeats missed beats)"
            )
            heartbeatLostSinceMs = 0L
            heartbeatMissedBeats = 0
        }
    }

    @Volatile private var dongleLearnDone = false
    @Volatile private var lastDriveStateFetchMs = 0L

    /**
     * Dongle ID auto-population (Param, 2026-12-25): once per
     * process, while Galaxy answers, learn the dongle suffix
     * from the hotspot SSID and the full ID from recordings
     * routeIds when available. Same learn-once/persist/reuse
     * pattern as the Bluetooth key and comma IP. Best-effort:
     * failures retry next process, never block polling.
     */
    private fun learnDongleFromGalaxy(endpoint: String) {
        if (dongleLearnDone) return
        val store = AthenaNavStore.create(context)
        if (store.dongleId() != null &&
            store.learnedDongleSuffix() != null
        ) {
            dongleLearnDone = true
            return
        }
        dongleLearnDone = true
        Thread {
            try {
                val client = sgClientFor(endpoint)
                DongleLearn.learnSuffix(
                    context,
                    DongleLearn.suffixFromHotspot(client.fetchHotspot()),
                    "galaxy-hotspot"
                )
                if (AthenaNavStore.create(context).dongleId() == null) {
                    val (_, recordings) = client.fetchRecordingsLocal()
                    DongleLearn.learnFull(
                        context,
                        DongleLearn.dongleFromRecordings(recordings),
                        "galaxy-recordings"
                    )
                }
                // Empty hotspot/recordings must not latch forever
                // (review r1): retry on a later poll.
                val after = AthenaNavStore.create(context)
                if (after.dongleId() == null ||
                    after.learnedDongleSuffix() == null
                ) {
                    dongleLearnDone = false
                }
            } catch (_: Exception) {
                dongleLearnDone = false
            }
        }.start()
    }

    /**
     * One SG poll cycle (1 Hz / every second): navigation status every poll (with routeKey,
     * so unchanged routes omit geometry), plots every poll, device state
     * every poll, SLC offsets on connect and then per [currentSlcIntervalMs].
     * Returns null when the status fetch fails (drives the existing
     * failure/rediscovery logic).
     */
    private fun fetchSgTelemetry(endpoint: String): TelemetryPacket? {
        UsageCounters.count(UsageCounters.GALAXY_POLL)
        val client = sgClientFor(endpoint)
        // Forced-offroad detection for center clear button:
        // status every 15 s, cheap cached server-side.
        val nowDriveMs = System.currentTimeMillis()
        if (nowDriveMs - lastDriveStateFetchMs > 15_000) {
            lastDriveStateFetchMs = nowDriveMs
            Thread {
                try {
                    val status = ForceOffroadPolicy.parseStatus(
                        client.fetchDriveStateStatus()
                    )
                    if (status != null) {
                        NavStateManager.forcedOffroad =
                            ForceOffroadPolicy.clearButtonVisible(status)
                    }
                } catch (_: Exception) {}
            }.start()
        }
        sgQuietPoll = false
        // I-11: one budget for the whole poll cycle (see
        // SG_POLL_BUDGET_MS); optional fetches check it below.
        val pollStartedMs = System.currentTimeMillis()
        fun pollBudgetExceeded(): Boolean =
            System.currentTimeMillis() - pollStartedMs > SG_POLL_BUDGET_MS

        // I-12: software-update quiet mode is checked BEFORE any
        // nav/plots fetch. Previously the poll fetched nav status
        // and plots first and only consulted the pending flag
        // inside the heartbeat block (and only when a heartbeat
        // was due), violating Addendum 126's "connectivity checks
        // only" rule, then returned null into the failure/failover
        // path. Now: heartbeat only, on its cadence, and
        // sgQuietPoll tells runLoop this null is by design.
        if (NavStateManager.softwareUpdatePending) {
            sgQuietPoll = true
            val nowQuiet = System.currentTimeMillis()
            if (nowQuiet - lastSgDeviceStateFetchMs >= HEARTBEAT_MS) {
                lastSgDeviceStateFetchMs = nowQuiet
                val deviceState = client.fetchDeviceState()
                // Quiet heartbeat IS contact: stamp presence or it
                // expires mid-update and hides update UI.
                recordServingBeat(endpoint, ok = deviceState != null)
                noteHeartbeatTransition(deviceState, nowQuiet)
                val state = deviceState?.optString("state", "")?.ifEmpty { null }
                if (deviceState != null) {
                    lastSgDeviceState = state
                    NavStateManager.setDeviceState(state)
                }
                runPendingSoftwareInstall(client, deviceState)
            }
            return null
        }

        // The first poll after a successful probe reuses the probe's
        // nav-status snapshot instead of refetching it (review A7).
        // I-13: only while fresh — an aged probe snapshot is not
        // this poll's status.
        val probe = pendingProbe
        pendingProbe = null
        val probedStatus = if (probe != null && probe.endpoint == endpoint &&
            monotonicMs() - probe.probedAtMs <= PENDING_PROBE_MAX_AGE_MS
        ) {
            probe.status
        } else {
            null
        }
        val statusResp = probedStatus ?: client.fetchNavStatus(NavStateManager.sgRouteKey) ?: return null
        val status = statusResp.json

        // Captured BEFORE the store below overwrites the previous
        // snapshot: is this payload identical to the last one?
        val statusUnchanged = !NavStateManager.navClearedByUser &&
            NavStateManager.sgNavStatus?.toString() == status.toString()

        NavStateManager.sgNavStatus = status
        SgSnapshot.revisionOf(status)?.let { NavStateManager.sgRevision = it }
        statusResp.routeKey?.let { NavStateManager.sgRouteKey = it }

        // Provider + Google budget state rides every poll (Param,
        // 2026-11-18): refresh the comma's provider/budget snapshot,
        // and when any Google free limit reaches 95%, switch the
        // comma's Google providers to Mapbox. The phone side switches
        // itself through the same flag (PhoneGoogle's key gate).
        NavigationManager.applySnapshotMetadataOnly(status)
        maybeSwitchCommaProvidersOnBudget(
            SgGalaxyClient.baseUrlFor(getEffectiveNavigationEndpoint() ?: GalaxyLinks.HOTSPOT_GATEWAY)
        )

        // I-11: plots are optional telemetry; past the poll budget
        // publish without them rather than stacking another
        // per-request timeout onto an already-slow cycle.
        val plots = if (pollBudgetExceeded()) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_HTTP,
                "SG poll exceeded ${SG_POLL_BUDGET_MS}ms budget — skipping optional fetches"
            )
            null
        } else {
            client.fetchPlots()
        }

        sgPollCount++
        val nowState = System.currentTimeMillis()
        // Heartbeat: getting state (/api/device/state, with /api/system/monitor)
        // runs every second (Param, 2026-11-04) — i.e. on every poll cycle.
        if (nowState - lastSgDeviceStateFetchMs >= HEARTBEAT_MS) {
            lastSgDeviceStateFetchMs = nowState
            val deviceState = client.fetchDeviceState()
            noteHeartbeatTransition(deviceState, nowState)
            // The heartbeat identifies the transport for the whole app
            // (Param, 2026-11-04): adopt the channel this state fetch
            // was actually served over; every other part of the app
            // follows NavStateManager.activeTransport from here.
            val identifiedTransport = HeartbeatTransport.identified(
                client.lastHeartbeatTransport, NavStateManager.activeTransport
            )
            if (identifiedTransport != NavStateManager.activeTransport) {
                NavStateManager.setActiveTransport(identifiedTransport, TransportArbiter.Source.HEARTBEAT)
            }
            if (identifiedTransport == NavStateManager.TransportType.IP) {
                // Local is serving: its tracked availability is
                // proven by the heartbeat itself.
                commaIp?.let { lastProbedLocalIp = it }
            }
            val state = deviceState?.optString("state", "")?.ifEmpty { null }
            if (deviceState != null) {
                lastSgDeviceState = state
            }

            if (NavStateManager.softwareUpdatePending) {
                // Addendum 126 quiet mode (Param, 2026-11-21: "When
                // updating state active don't send any requests other
                // then connectivity checks"): the heartbeat above is
                // the only traffic while an install is pending. Keep
                // the device state fresh from it, run the install
                // engine off it, and skip everything else in this poll
                // (monitor, offsets, slow poll, route, telemetry).
                if (deviceState != null) {
                    NavStateManager.setDeviceState(state)
                }
                // I-12: pending flipped mid-poll — still a quiet
                // null, not a failure.
                sgQuietPoll = true
                recordServingBeat(endpoint, ok = deviceState != null)
                runPendingSoftwareInstall(client, deviceState)
                return null
            }

            // Extract battery voltage from /api/system/monitor (primary) and /api/device/state (fallback)
            // I-11: monitor is optional past the poll budget.
            val monitor = if (pollBudgetExceeded()) null else client.fetchSystemMonitor()
            // Keep the raw payload for the health screen (Feature 4): it
            // renders only the fields actually present, never guesses.
            if (monitor != null) {
                NavStateManager.lastSystemMonitor = monitor
            }
            val vMonitor = monitor?.optDouble("batteryVoltage", Double.NaN) ?: Double.NaN
            val vState = deviceState?.optDouble("batteryVoltage", deviceState.optDouble("voltage", Double.NaN)) ?: Double.NaN
            val volt = if (!vMonitor.isNaN() && vMonitor > 1.0) vMonitor else vState

            if (!volt.isNaN() && volt > 1.0) {
                // Failed state beat must not wipe parked (r3).
                if (deviceState != null)
                    NavStateManager.updatePower(PowerState(voltageV = volt), state)
                else NavStateManager.updatePower(PowerState(voltageV = volt))
            } else if (deviceState != null) {
                NavStateManager.setDeviceState(state)
            }
            Log.d(TAG, "SG device state: ${state ?: "unknown"}, volt: ${if (!volt.isNaN()) volt else "none"}")
        }

        val now = System.currentTimeMillis()
        // I-11: SLC offsets are optional past the poll budget;
        // lastSlcFetchMs is left unstamped so the next poll retries.
        if (!pollBudgetExceeded() &&
            (lastSlcFetchMs == 0L || now - lastSlcFetchMs > currentSlcIntervalMs())
        ) {
            lastSlcFetchMs = now
            val offsets = client.fetchSlcOffsets()
            if (offsets != null) {
                slcNullStreak = 0
                NavStateManager.sgOffsetsMph = offsets
                Log.i(TAG, "SG SLC offsets loaded: ${offsets.joinToString()}")
            } else {
                // Current SG always answers null (the typed settings rows
                // carry no key); repeated nulls stretch the fetch interval
                // from 60 s to 10 min (see currentSlcIntervalMs).
                slcNullStreak++
            }
        }

        // Slow device poll (Features 13–15): software status, drive stats
        // and the active model change rarely — refresh them on their own
        // thread every ~5 minutes so the 1 s telemetry loop never stalls.
        val nowSlow = System.currentTimeMillis()
        if (nowSlow - lastSlowPollMs >= SLOW_POLL_INTERVAL_MS) {
            lastSlowPollMs = nowSlow
            Thread({ runSlowDevicePoll(client) }, "comma-slow-poll").start()
        }

        // Route publication is the expensive downstream of this poll
        // (full snapshot parse + state writes + listener dispatch):
        // when the status payload is byte-identical to the last one
        // and no local clear is pending, republishing can only
        // reproduce the same state (audit finding 3, scoped). The
        // packet below is still built and published every cycle —
        // live speed and freshness depend on it.
        if (!statusUnchanged) {
            publishSgRoute(status)
        } else if (NavStateManager.activeDestination != null && !NavStateManager.navClearedByUser) {
            // Reopen continuity on the unchanged path (bug fix,
            // 2026-11-09): the publish skip above also skipped
            // publishSgRoute's continuity ensures. After a process
            // restart mid-trip the comma's payload is byte-identical
            // to the pre-kill one, so without this the nav-refresh
            // loop and the phone->comma location feed (Addendum 62)
            // never resume. Both ensures are idempotent and
            // self-gating (the feeder checks its Phone Data toggle).
            NavigationManager.startNavigationRefresh { getEffectiveNavigationEndpoint() }
            getEffectiveNavigationEndpoint().takeIf { it.isNotBlank() }?.let {
                PhoneGpsFeeder.startNavigationSession(it)
            }
        }
        applyRouteLimitSeries()
        val pkt = TelemetryPacket.fromSg(
            status, plots, NavStateManager.sgOffsetsMph,
            // The phone-speed fallback inside fromSg applies only
            // under its display toggle (agy review, 2026-12-05).
            if (NavStateManager.usePhoneSpeed) gpsSpeedMs else 0.0
        )
        // Speed-limit mirror (audit finding 17): the packet parser
        // used to write this global itself; the writer now lives
        // here, with the poll's other side-effects.
        if (pkt.speedLimit.limitMs > 0.0 && NavStateManager.speedLimitMph <= 0) {
            // Round, like every other mph conversion in the app
            // (bug fix, 2026-11-09): .toInt() truncated, so a
            // 29.6 mph limit mirrored as 29 while the packet path
            // showed 30.
            NavStateManager.speedLimitMph =
                (pkt.speedLimit.limitMs * Units.MS_TO_MPH).roundToInt()
        }
        return pkt
    }

    /** Background refresh of the slow-changing device facts (Features 13–15). */
    private fun runSlowDevicePoll(client: SgGalaxyClient) {
        try {
            CommaSoftwareUpdate(client).fetchStatus()?.let { st ->
                NavStateManager.softwareChecked = true
                NavStateManager.softwareUpdateReady = st.updateReady
                NavStateManager.softwareUpdateLabel =
                    st.targetBranch.ifEmpty { st.installedDisplayVersion }.ifEmpty { null }
                // Addendum 128: record the comma's channel from the
                // installed branch — testing-only functionality gates
                // on it. An unreadable branch never downgrades a
                // channel already known.
                val branch = parseCommaBranch(st.branch)
                if (branch != CommaBranch.UNKNOWN && branch != NavStateManager.commaBranch) {
                    NavStateManager.commaBranch = branch
                    CommaBranchStore.save(context, branch)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Slow poll software status failed: ${e.message}")
            ConnectionJournal.recordError(ConnectionJournal.CAT_HTTP, "slow poll software status", e)
        }
        try {
            val tz = java.net.URLEncoder.encode(java.util.TimeZone.getDefault().id, "UTF-8")
            client.getJson("/api/drives/stats?timezone=$tz")?.let { stats ->
                LastDrive.parse(stats)?.let { NavStateManager.lastDrive = it }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Slow poll drive stats failed: ${e.message}")
            ConnectionJournal.recordError(ConnectionJournal.CAT_HTTP, "slow poll drive stats", e)
        }
        try {
            val fromManager = ActiveModel.extract(client.getJson(SgGalaxyClient.PATH_MODELS_MANAGER))
            val name = fromManager ?: ModelManagerRepository(client).getActiveModel()?.second
            if (!name.isNullOrBlank()) {
                NavStateManager.activeModelName = name
            }
        } catch (e: Exception) {
            Log.w(TAG, "Slow poll active model failed: ${e.message}")
            ConnectionJournal.recordError(ConnectionJournal.CAT_HTTP, "slow poll active model", e)
        }
    }

    /**
     * Addendum 126: the pending-install engine, run once per heartbeat
     * from fetchSgTelemetry's quiet branch. Quiet mode allows no
     * requests beyond the connectivity check, so everything here is
     * driven by the heartbeat result alone: retry the install POST
     * while the comma answers and the car is parked; read completion
     * from the reboot cycle (accepted → heartbeat lost → heartbeat
     * back). The intent is persisted (SoftwareUpdateIntentStore), so
     * it survives app restarts; decisions are SoftwareUpdatePlan's.
     * Addendum 160 adds status reconciliation on the attempt cadence
     * (see attemptPendingSoftwareInstall) for the restarts this
     * heartbeat path cannot observe.
     */
    private fun runPendingSoftwareInstall(client: SgGalaxyClient, deviceState: JSONObject?) {
        try {
            var pending = SoftwareUpdateIntentStore.load(context)
            if (pending == null) {
                NavStateManager.softwareUpdatePending = false
                return
            }
            NavStateManager.softwareUpdatePending = true
            val heartbeatUp = deviceState != null
            val now = System.currentTimeMillis()
            // Record the comma going down while an update is pending:
            // per Param's rule (2026-11-22) the restart itself is the
            // completion signal — it does not depend on the install
            // POST's response, which a successful install usually
            // destroys by rebooting. Addendum 184: the latch now
            // needs a SUSTAINED down streak (trackDownStreak) — one
            // missed heartbeat is a busy comma mid-finalize, not a
            // restart, and latching on it completed installs that
            // had never run (field case 2026-12-08).
            val tracked = SoftwareUpdatePlan.trackDownStreak(pending, heartbeatUp, now)
            if (tracked != pending) {
                pending = tracked
                SoftwareUpdateIntentStore.save(context, pending)
            }
            val parked = deviceState?.optString("state", "")?.trim()
                ?.equals("parked", ignoreCase = true) == true
            when (SoftwareUpdatePlan.evaluate(pending, heartbeatUp, parked, now)) {
                SoftwareUpdatePlan.Decision.ATTEMPT ->
                    attemptPendingSoftwareInstall(client, pending, now)
                SoftwareUpdatePlan.Decision.COMPLETED -> {
                    // Addendum 184: a completion that rests only on
                    // the unconfirmed no-reboot window (no acceptance,
                    // no observed restart) must survive one status
                    // read first — if the comma is provably still
                    // sitting on the uninstalled update, the intent
                    // attempts or waits instead of completing.
                    val windowOnly = pending.attemptUnconfirmed &&
                        pending.acceptedAtMs == 0L && !pending.commaWentDown
                    if (!windowOnly || !settleUnconfirmedWindow(client, pending, now, parked)) {
                        // The reboot cycle or an acceptance proves
                        // the update ran; a no-reboot window after an
                        // unconfirmed attempt only proves the state
                        // is stale, so say so instead of claiming
                        // success.
                        finishPendingSoftwareInstall(
                            if (pending.acceptedAtMs > 0L || pending.commaWentDown) {
                                "Comma software updated"
                            } else {
                                "Update state cleared — reopen Comma software to check"
                            }
                        )
                    }
                }
                else -> Unit
            }
        } catch (e: Exception) {
            Log.w(TAG, "Pending software install failed: ${e.message}")
        }
    }

    /**
     * Addendum 184: the gate on a window-only completion (see
     * runPendingSoftwareInstall). Reads the software status once and
     * lets [SoftwareUpdatePlan.reconcile] settle the intent from the
     * comma's own facts: a moved commit or an empty updater finishes
     * it here, a busy updater converts it to the wait-on-status path,
     * and a still-ready update re-anchors its unconfirmed streak so
     * the cadence path retries it. Returns
     * true when the step was settled here; false when the status
     * could not be read at all — the case the no-reboot window
     * exists for (a restart the app never observed) — so the caller
     * completes the intent as before.
     */
    private fun settleUnconfirmedWindow(
        client: SgGalaxyClient,
        pending: SoftwareUpdatePending,
        now: Long,
        parked: Boolean
    ): Boolean {
        // Review fix (Addendum 184): installs are parked-only. While
        // the car is moving this gate defers — no status read, no
        // attempt — and the window stays open until a parked tick
        // settles it.
        if (!parked) return true
        val status = try {
            CommaSoftwareUpdate(client).fetchStatus()
        } catch (e: Exception) {
            Log.w(TAG, "Pending install window-gate status check failed: ${e.message}")
            null
        } ?: return false
        val facts = SoftwareUpdatePlan.StatusFacts(
            installedCommit = status.commitShort,
            updaterIdle = SoftwareUpdatePlan.isIdleUpdaterState(status.updaterState),
            requestPending = status.requestPending,
            finalizedReady = status.updateReady
        )
        return when (SoftwareUpdatePlan.reconcile(pending, facts)) {
            SoftwareUpdatePlan.Reconcile.COMPLETE_COMMIT_CHANGED -> {
                finishPendingSoftwareInstall("Comma software updated")
                true
            }
            SoftwareUpdatePlan.Reconcile.COMPLETE_NOTHING_LEFT -> {
                finishPendingSoftwareInstall(
                    "Update state cleared — reopen Comma software to check"
                )
                true
            }
            SoftwareUpdatePlan.Reconcile.WAIT -> {
                SoftwareUpdateIntentStore.save(
                    context,
                    pending.copy(
                        lastAttemptMs = now,
                        serverBusy = true,
                        attemptUnconfirmed = false,
                        unconfirmedSinceMs = 0L
                    )
                )
                true
            }
            SoftwareUpdatePlan.Reconcile.PROCEED -> {
                // Review fix (Addendum 184): do NOT attempt inline.
                // The status read just proved "not started, still
                // ready", so re-anchor the unconfirmed streak on
                // that proof and let the normal cadence path make
                // the attempt. Attempting here looped: the attempt's
                // own unconfirmed outcome preserved the expired
                // anchor, the next heartbeat re-entered this gate,
                // and the engine POSTed every second indefinitely.
                SoftwareUpdateIntentStore.save(
                    context,
                    pending.copy(
                        lastAttemptMs = now,
                        attemptUnconfirmed = true,
                        unconfirmedSinceMs = now
                    )
                )
                true
            }
        }
    }

    /** Clears a pending install intent and leaves the user the completion note. */
    private fun finishPendingSoftwareInstall(note: String) {
        SoftwareUpdateIntentStore.clear(context)
        NavStateManager.softwareUpdatePending = false
        NavStateManager.softwareUpdateCompletionNote = note
    }

    /**
     * Addendum 160: one attempt-cadence step of the pending-install
     * engine. The status is checked BEFORE any (re-)POST — the
     * previous blind retry loop is what wedged the state: the comma
     * refused the duplicate install with a 409 ("Updater is busy")
     * because its own updater already had the work, finished it and
     * rebooted, and no completion path ever fired (the reboot is
     * invisible to the commaWentDown latch — this engine only runs
     * after a successful nav-status fetch, and a reboot takes nav
     * status down with the heartbeat). Reconciling against the status
     * (SoftwareUpdatePlan.reconcile) closes the intent from what the
     * comma reports now: a moved installed commit, or an idle updater
     * with nothing pending and nothing left to install. While the
     * comma is busy the engine waits on status instead of POSTing;
     * after a no-answer POST the unconfirmed window (evaluate) owns
     * completion, and this step is never reached until it resolves.
     */
    private fun attemptPendingSoftwareInstall(
        client: SgGalaxyClient,
        pending: SoftwareUpdatePending,
        now: Long
    ) {
        val updater = CommaSoftwareUpdate(client)
        val status = try {
            updater.fetchStatus()
        } catch (e: Exception) {
            Log.w(TAG, "Pending install status check failed: ${e.message}")
            null
        }
        if (status != null) {
            val facts = SoftwareUpdatePlan.StatusFacts(
                installedCommit = status.commitShort,
                updaterIdle = SoftwareUpdatePlan.isIdleUpdaterState(status.updaterState),
                requestPending = status.requestPending,
                finalizedReady = status.updateReady
            )
            when (SoftwareUpdatePlan.reconcile(pending, facts)) {
                SoftwareUpdatePlan.Reconcile.COMPLETE_COMMIT_CHANGED -> {
                    finishPendingSoftwareInstall("Comma software updated")
                    return
                }
                SoftwareUpdatePlan.Reconcile.COMPLETE_NOTHING_LEFT -> {
                    finishPendingSoftwareInstall(
                        "Update state cleared — reopen Comma software to check"
                    )
                    return
                }
                SoftwareUpdatePlan.Reconcile.WAIT -> {
                    // The comma is already working on an update:
                    // don't POST into another refusal — re-check on
                    // the next cadence, and reconciliation clears the
                    // state when the comma's own work finishes.
                    SoftwareUpdateIntentStore.save(
                        context,
                        pending.copy(
                            lastAttemptMs = now,
                            serverBusy = true,
                            attemptUnconfirmed = false,
                            unconfirmedSinceMs = 0L
                        )
                    )
                    return
                }
                SoftwareUpdatePlan.Reconcile.PROCEED -> Unit
            }
        } else if (pending.serverBusy) {
            // The comma said its updater is busy and now the status
            // read itself failed: keep waiting on status rather than
            // blind-POSTing into another refusal.
            return
        }
        val (code, body) = updater.postAction("install", pending.branch.ifEmpty { null })
        // Addendum 134 + 160: classify the outcome. A 2xx is an
        // acceptance. NO answer at all (transport failure -1, or the
        // BLE ambiguous code) means the install may have started and
        // taken the comma down before the response arrived: mark the
        // attempt unconfirmed and let the reboot cycle (or the
        // no-reboot window) complete it. A refusal whose reason says
        // the updater is busy / a request is pending means the work
        // is already happening server-side: wait on status (above)
        // instead of re-arming the same POST. Any other answered
        // refusal keeps retrying on the normal cadence.
        val reason = body?.optString("error", "")?.ifEmpty { null }
        val attempted = when (SoftwareUpdatePlan.classifyAttempt(code, reason)) {
            SoftwareUpdatePlan.AttemptOutcome.ACCEPTED -> pending.copy(
                lastAttemptMs = now,
                acceptedAtMs = now,
                attemptUnconfirmed = false,
                unconfirmedSinceMs = 0L,
                serverBusy = false
            )
            SoftwareUpdatePlan.AttemptOutcome.UNCONFIRMED -> pending.copy(
                lastAttemptMs = now,
                attemptUnconfirmed = true,
                unconfirmedSinceMs = if (pending.unconfirmedSinceMs > 0L) {
                    pending.unconfirmedSinceMs
                } else {
                    now
                },
                serverBusy = false
            )
            SoftwareUpdatePlan.AttemptOutcome.BUSY_REFUSAL -> pending.copy(
                lastAttemptMs = now,
                attemptUnconfirmed = false,
                unconfirmedSinceMs = 0L,
                serverBusy = true
            )
            SoftwareUpdatePlan.AttemptOutcome.REFUSED -> pending.copy(
                lastAttemptMs = now,
                attemptUnconfirmed = false,
                unconfirmedSinceMs = 0L,
                serverBusy = false
            )
        }
        SoftwareUpdateIntentStore.save(context, attempted)
        if (attempted.attemptUnconfirmed) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP,
                "install POST unconfirmed (no answer) — status re-check and retry follow"
            )
        }
    }

    /**
     * Publishes the comma's own route into NavStateManager when it changes.
     * Polls with an unchanged route carry routeUnchanged=true and no geometry,
     * so the previously published route is kept. When the comma's destination
     * disappears after we published a route, the route is cleared.
     */
    private fun publishSgRoute(status: JSONObject) {
        // THE snapshot parse (layer 2, SgSnapshot) — shared with
        // NavigationManager's snapshot writer (audit findings 1/10);
        // this function now applies only its own side-effects.
        // Parsed once and reused by the latch branch below
        // (agy review, 2026-12-13).
        val parsed = SgSnapshot.parse(status)
        if (NavStateManager.navClearedByUser) {
            // Tracker idea #5: ask the shared latch decision
            // before treating this as the ended trip. A
            // different destination, a same-destination route
            // after an observed destination-less gap, or one
            // after the time box releases the latch and falls
            // through to normal adoption below; anything else
            // (including a destination-less snapshot, which is
            // the gap observation itself) stays on the user-end
            // branch. An ended status never adopts, whatever
            // destination record it still carries.
            val candidate = parsed.destination
            if (candidate == null || parsed.navEnded ||
                !NavStateManager.releaseEndRouteLatchIfAdoptable(candidate)
            ) {
                clearRouteForUserEnd(parsed)
                return
            }
        }
        val hasValidDest = parsed.hasValidDest
        val navEnded = parsed.navEnded
        val dName = parsed.destination?.name
            ?: (NavStateManager.activeDestination?.name ?: "Destination")

        seedCurrentGpsFromSnapshot(status)

        if (hasValidDest && !navEnded) {
            val newDest = checkNotNull(parsed.destination) {
                "snapshot reported a valid destination but parsed none"
            }
            if (NavStateManager.activeDestination?.isSameAs(newDest) != true) {
                NavStateManager.activeDestination = newDest
                // A destination the app accepts supersedes any
                // end state (agy round-9 NEW-3): without this,
                // the telemetry call that follows sees the
                // destination already set and skips the reset,
                // leaving a previous trip's end state in place.
                NavStateManager.noteNewDestination()
                NavStateManager.notifyChanged()
            }
            // Addendum 155: this snapshot carried the destination —
            // the comma has registered it.
            NavStateManager.noteDestinationConfirmedBySnapshot()
            NavigationManager.startNavigationRefresh { getEffectiveNavigationEndpoint() }
            // Reopen continuity (Param, 2026-11-06): a route the
            // comma already has — adopted here, e.g. after the app
            // process restarted mid-trip or the route was started
            // on the comma itself — must resume the phone->comma
            // location feed too. The send paths start the session
            // for app-chosen destinations; an adopted route has no
            // send path, so without this the feed silently never
            // resumes and the comma stops receiving phone location
            // mid-route. startNavigationSession self-gates on the
            // "Phone location -> Comma" toggle and is idempotent
            // per endpoint, so calling it on every publish is safe.
            getEffectiveNavigationEndpoint()?.takeIf { it.isNotBlank() }?.let {
                PhoneGpsFeeder.startNavigationSession(it)
            }
        } else if (navEnded) {
            if (applyPublishedRouteEnd(status, parsed)) return
        }

        val serverSelected = status.optInt("selectedRoute", NavStateManager.selectedRouteId)
        if (NavStateManager.selectedRouteId != serverSelected) {
            NavStateManager.selectedRouteId = serverSelected
            NavStateManager.notifyChanged()
        }

        if (parsed.routeUnchanged) {
            if (NavStateManager.usePhoneSpeedLimit && NavStateManager.routeLimitSeries == null) {
                val route = NavStateManager.commaSelectedRouteForActiveTrip()
                    ?: NavStateManager.phoneGuidanceRoute()
                if (route != null) {
                    maybeFetchRouteLimits(route)
                }
            }
            if (NavStateManager.usePhoneSignals || NavStateManager.usePhoneStops) {
                val route = NavStateManager.commaSelectedRouteForActiveTrip()
                if (route != null) {
                    maybeFetchRouteFeatures(route)
                }
            }
            return
        }

        if (!parsed.hasRouteGeometry) {
            // No route geometry and no destination: the comma has dropped the route.
            if (!hasValidDest || navEnded) {
                sgRoutePublished = false
                if (NavStateManager.activeRoutes.isNotEmpty()) {
                    NavStateManager.activeRoutes = emptyList()
                    NavStateManager.selectedRouteId = 0
                    NavStateManager.notifyChanged()
                }
            }
            return
        }

        val selectedIdx = parsed.selectedRouteIndex
        // Steps derived from geometry are a phone-side invention:
        // only when phone routing is on. With it off, comma routes
        // carry no invented steps. (Derivation was inlined in both
        // route constructions before the shared parse.)
        val routesList = parsed.routes.map { route ->
            if (NavStateManager.usePhoneRoute) {
                route.copy(
                    steps = NavigationManager.deriveStepsFromPolyline(route.points, dName)
                )
            } else {
                route
            }
        }

        if (routesList.isEmpty()) return

        // Never resurrect routes or fabricate a destination if navigation ended or was cleared
        if (navEnded || NavStateManager.navClearedByUser) {
            if (NavStateManager.activeRoutes.isNotEmpty()) {
                sgRoutePublished = false
                NavStateManager.activeRoutes = emptyList()
                NavStateManager.selectedRouteId = 0
                NavStateManager.notifyChanged()
            }
            return
        }

        if (NavStateManager.activeDestination == null) {
            // Adopt from the route itself when the snapshot's destination
            // record is missing or carries no coordinates: the comma IS
            // navigating (its route is on screen), so guidance (turn card,
            // ETA) must exist too (field report, 2026-11-03: route drawn on
            // the car screen with no turn-by-turn card). The navEnded and
            // navClearedByUser cases already returned above.
            val lastPt = routesList.first().points.last()
            NavStateManager.activeDestination = NavDestination(dName, "Car Destination", lastPt.latitude, lastPt.longitude)
            // Same supersede rule as the parsed-destination
            // adoption above (agy round-9 NEW-3).
            NavStateManager.noteNewDestination()
        }

        if (NavStateManager.activeDestination != null) {
            // Addendum 155: the comma is publishing a live route for
            // this destination — that is a snapshot confirmation too.
            NavStateManager.noteDestinationConfirmedBySnapshot()
            NavStateManager.activeRoutes = routesList
            NavStateManager.activeRoutesDestination = NavStateManager.activeDestination
            NavStateManager.selectedRouteId = selectedIdx
            sgRoutePublished = true
            NavStateManager.notifyChanged()
            // Markers + limits belong to the SELECTED route, not
            // whichever alternative happens to be listed first.
            val selRoute = routesList.firstOrNull { it.id == selectedIdx } ?: routesList.first()
            maybeFetchRouteLimits(selRoute)
            maybeFetchRouteFeatures(selRoute)
        }
    }

    /**
     * publishSgRoute, user-end latch branch (extracted 2026-11-08):
     * the user ended navigation — drop any local route state, and
     * when the comma finally drops the destination too, resolve
     * the End Route state.
     */
    private fun clearRouteForUserEnd(parsed: SgSnapshot.Parsed) {
        if (NavStateManager.activeRoutes.isNotEmpty() || NavStateManager.activeDestination != null) {
            sgRoutePublished = false
            NavStateManager.activeRoutes = emptyList()
            NavStateManager.activeDestination = null
            NavStateManager.selectedRouteId = 0
            NavigationManager.stopNavigationRefresh()
            NavStateManager.notifyChanged()
        }
        PhoneGpsFeeder.stopIfNothingNeedsSharing("comma route cleared after user end")
        // End Route confidence (bug fix, 2026-11-08): when the
        // comma finally drops the destination, resolve STUCK
        // here. This poll writer is the only one still running
        // after an End — the nav-refresh writer was stopped by
        // the teardown and self-stops with no destination — so
        // without this the "Comma still navigating" banner
        // latched forever even after the device let go.
        if (parsed.navEnded) {
            NavStateManager.noteEndRouteSnapshotConfirmed(
                destinationAbsent = parsed.destination == null
            )
        } else {
            // Still carrying a destination: feed the end-state
            // machine (STUCK escalation, tracker idea #5).
            // This poll writer previously skipped it and
            // relied on the telemetry packet arriving
            // afterwards. The latch decision in publishSgRoute
            // already stamped this observation.
            NavStateManager.noteEndRouteSnapshotStillHasDestination(
                parsed.destination, stampObservation = false
            )
        }
    }

    /**
     * publishSgRoute, position seed (extracted 2026-11-08): until
     * the telemetry packet lands, the snapshot's location seeds
     * the shared current position so the map has somewhere real
     * to sit.
     */
    private fun seedCurrentGpsFromSnapshot(status: JSONObject) {
        val loc = status.optJSONObject("location")
        val sLat = loc?.optDouble("latitude", Double.NaN) ?: Double.NaN
        val sLng = loc?.optDouble("longitude", Double.NaN) ?: Double.NaN
        if (!sLat.isNaN() && !sLng.isNaN() && NavStateManager.currentGps == null) {
            NavStateManager.currentGps = loc?.let { GpsPosition.fromJson(it, 0.0) }
        }
    }

    /**
     * publishSgRoute, route-ended branch (extracted 2026-11-08).
     * Returns true when the end was applied and the caller must
     * stop; false while the destination-clear guard keeps the
     * destination (the caller then continues with the rest of the
     * publish).
     */
    private fun applyPublishedRouteEnd(
        status: JSONObject,
        parsed: SgSnapshot.Parsed
    ): Boolean {
        // Addendum 155: the clear decision is centralized in
        // NavStateManager (DestinationClearGuard) — a bare
        // destination-less snapshot no longer clears a destination
        // the comma has not snapshot-confirmed yet, one that is
        // queued, or (until 3 bare empties in a row) one it had
        // confirmed; an explicit ended status still clears at once.
        val explicitEnded =
            status.optString("status", "").lowercase() in SgSnapshot.ENDED_STATUSES
        if (NavStateManager.evaluateDestinationEnd(explicitEnded) ==
            DestinationClearGuard.Decision.KEEP
        ) return false
        // Same device-confirmation note the refresh writer
        // makes (bug fix, 2026-11-08): whichever writer sees
        // the end first resolves the End Route state.
        NavStateManager.noteEndRouteSnapshotConfirmed(
            destinationAbsent = parsed.destination == null
        )
        // Arrival (bug fix, 2026-11-08): build the card via
        // the shared note BEFORE clearing — this writer
        // used to clear the destination and stop the
        // refresh loop first, so the arrival was lost
        // whenever the poll ticked before the loop.
        if (status.optString("status", "").lowercase() == "arrived") {
            NavStateManager.noteCommaArrival()
        }
        sgRoutePublished = false
        // I-14: shared route-end display cleanup (routes, street,
        // cue, limit series, signals, stops) — the same subset the
        // snapshot writer clears, so nothing lingers depending on
        // which writer saw the end first. The last street text
        // otherwise outlives the trip on the car screen ("Your
        // destination will be on the right" after arrival,
        // 2026-11-04).
        var changed = NavStateManager.clearEndedTripDisplayState()
        lastRouteLimitKey = null
        clearRouteFeatures()
        if (NavStateManager.activeDestination != null) {
            NavStateManager.activeDestination = null
            changed = true
        }
        NavigationManager.stopNavigationRefresh()
        PhoneGpsFeeder.stopIfNothingNeedsSharing("comma reported route ended/arrived")
        if (changed) {
            NavStateManager.notifyChanged()
        }
        return true
    }

    /** Key of the route the limit series was last fetched for (destination + shape). */
    @Volatile
    private var lastRouteLimitKey: String? = null
    /** Last fetch attempt (key + elapsedRealtime) for the
     *  incomplete-coverage refill throttle. */
    @Volatile private var lastRouteLimitAttempt: RouteLimitStamp? = null
    /** Route ref of the last attempt: cheap main-thread throttle
     *  gate before any fingerprint work (review r1). */
    @Volatile private var lastRouteLimitAttemptRef: RouteOption? = null
    /** Route ref the on-screen series was published for. */
    @Volatile private var lastRouteLimitPublishedRef: RouteOption? = null
    /** Sources that already succeeded for [lastRouteLimitKey]:
     *  static route data must not re-hit billed Google/Mapbox
     *  APIs on every incomplete-coverage refill (review r1);
     *  only failed sources retry. */
    @Volatile private var lastRouteLimitSucceeded:
        Set<PhoneSourceOrder.Source> = emptySet()
    /** Route ref whose sources are all exhausted: cheap gate
     *  so ticks never fingerprint again for it (review r2). */
    @Volatile private var lastRouteLimitExhaustedRef: RouteOption? = null
    /** Plan bitmask when exhausted latched: a newly enabled
     *  Google/Mapbox key grows the plan and unlatches (r3 F4). */
    @Volatile private var lastRouteLimitExhaustedPlanMask: Int = 0
    /** Per-source series cache for [lastRouteLimitKey] (max 3):
     *  refill re-merges in source-priority order instead of
     *  fresh-over-current inversion (review r3 F2). */
    @Volatile private var lastRouteLimitSourceSeries:
        Map<PhoneSourceOrder.Source, MaxspeedAnnotations.Series> = emptyMap()
    private data class RouteLimitStamp(val key: String, val atMs: Long)
    @Volatile private var lastRouteLimitFailure: RouteLimitStamp? = null

    /**
     * "Use phone speed limit" data fetch: the comma's payload carries
     * no speed limit anywhere, so with the toggle on the adopted
     * route's limit series is fetched from the phone sources in the
     * maps order (Addendum 161): Google Roads, then Mapbox
     * Directions maxspeed annotations, then OpenStreetMap maxspeed
     * ways — each only when usable under its own key gate, OSM
     * key-free last. Failures leave the series unset — the sign
     * simply shows no limit, never an invented one.
     */
    @Volatile
    private var googleBudgetSwitchInFlight = false

    @Volatile
    private var googleBudgetSwitchDone = false

    @Volatile
    private var lastGoogleBudgetSwitchAttemptMs = 0L

    /**
     * The comma half of the 95% Google budget rule (Param,
     * 2026-11-18): when the comma's own snapshot shows any Google
     * free limit at/over 95% and a provider is still set to Google,
     * write that provider back to Mapbox through the navigation
     * configure action (provider-only patches need no parked car).
     * One successful switch per budget period — the done flag
     * re-arms when the reported usage drops back under the
     * threshold (the comma's counters reset monthly/daily). A
     * failed write retries on a later poll, spaced a minute apart.
     */
    internal fun maybeSwitchCommaProvidersOnBudget(baseUrl: String) {
        val state = NavStateManager.commaNavProviders ?: return
        if (!state.budgetSwitchDue()) {
            googleBudgetSwitchDone = false
            return
        }
        if (googleBudgetSwitchDone) return
        // Addendum 168: never write nav settings while a destination
        // is active, pending or queued. A search-picked destination
        // lives only in the comma's temporary slot, and a configure
        // write can delete it (the 2026-11-30→12-02 auto-cancels) —
        // the switch is a background optimization, so it defers and
        // retries on later polls once no route is up.
        if (NavStateManager.activeDestination != null ||
            NavStateManager.queuedDestination != null ||
            NavStateManager.isDestinationPendingGrace()
        ) {
            return
        }
        val mapTarget = if (state.mapProvider == GoogleNav.GOOGLE) {
            GoogleNav.MAPBOX
        } else {
            null
        }
        val routeTarget = if (state.routeProvider == GoogleNav.GOOGLE) {
            GoogleNav.MAPBOX
        } else {
            null
        }
        if (mapTarget == null && routeTarget == null) {
            // Nothing left on Google — the switch is already effective.
            googleBudgetSwitchDone = true
            return
        }
        val now = System.currentTimeMillis()
        if (googleBudgetSwitchInFlight ||
            now - lastGoogleBudgetSwitchAttemptMs < 60_000
        ) {
            return
        }
        googleBudgetSwitchInFlight = true
        lastGoogleBudgetSwitchAttemptMs = now
        Thread({
            try {
                val (code, _) = NavigationManager().configureNavSettingsSg(
                    baseUrl,
                    GoogleNav.providerPatch(
                        mapProvider = mapTarget, routeProvider = routeTarget
                    )
                )
                if (code == 200) googleBudgetSwitchDone = true
            } finally {
                googleBudgetSwitchInFlight = false
            }
        }, "google-budget-switch").start()
    }

    @Volatile private var lastLimitGateJournaled: String? = null
    private fun journalLimitGate(reason: String) {
        if (reason == lastLimitGateJournaled) return
        lastLimitGateJournaled = reason
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "speed limits: fetch gated ($reason)")
    }

    internal fun maybeFetchRouteLimits(route: RouteOption) {
        if (!NavStateManager.usePhoneSpeedLimit) { journalLimitGate("toggle-off"); return }
        // No transport gate (Addendum 176): the phone speed limit
        // is the phone's own display data — the Cloud rule gates
        // only what is sent TO the comma.
        // Matrix gate (Addendum 143, scenarios 2 and 4): with no
        // phone internet there are no phone data fetches — the
        // comma's own limit (or none) is what shows.
        if (!NavStateManager.phoneInternet) { journalLimitGate("no-phone-internet"); return }
        // Cheap ref gates first (review r1): BackgroundRouteFeed
        // ticks on the main thread; fingerprinting the whole
        // route every tick while coverage is incomplete is waste.
        val onScreen = NavStateManager.routeLimitSeries
        if (route === lastRouteLimitPublishedRef && onScreen?.isComplete == true) return
        if (route === lastRouteLimitExhaustedRef &&
            (onScreen != null || lastRouteLimitSourceSeries.isEmpty())) {
            val mask = (if (PhoneGoogle.keyAndGateReason().first != null) 1 else 0) or
                (if (MapSourceChoice.effectiveMapboxToken(mapboxToken) != null) 2 else 0) or 4
            if (mask and lastRouteLimitExhaustedPlanMask.inv() == 0) return
            lastRouteLimitExhaustedRef = null // plan grew: retry
            lastRouteLimitAttempt = null
            lastRouteLimitAttemptRef = null
        }
        // No series on screen + recent failure: O(1) backoff
        // instead of fingerprinting every tick (review r4).
        val failStamp = lastRouteLimitFailure
        if (onScreen == null && route === lastRouteLimitAttemptRef &&
            failStamp != null &&
            android.os.SystemClock.elapsedRealtime() - failStamp.atMs < 60_000L) return
        val lastAttempt = lastRouteLimitAttempt
        if (route === lastRouteLimitAttemptRef && lastAttempt != null &&
            android.os.SystemClock.elapsedRealtime() - lastAttempt.atMs < 300_000L &&
            onScreen != null && !onScreen.isComplete) return
        // Mid-fetch route switch: publish is guarded by
        // isStillSelectedRoute, and limitAt returns null
        // off-route, so the old series cannot drive the sign
        // on the new route; clearing here reopened the "--"
        // ping-pong (review r2).
        if (routeLimitsInFlight.get()) return
        // Only the displayed route's limits may fetch/clear the
        // series (review r3): other callers passing comma/phone
        // route while out of sync ping-ponged "--".
        val displayed = NavStateManager.displayedRouteForLimits()
        // PR #100 edge fix: no displayed route -> a stale caller
        // route must not fetch and clear/replace the series (the
        // "--" ping-pong class). BackgroundRouteFeed re-ticks and
        // triggers once a route is displayed, so nothing is lost.
        if (displayed == null) { journalLimitGate("no-displayed-route"); return }
        if (displayed !== route &&
            RouteFeatures.fingerprint(displayed.points) !=
                RouteFeatures.fingerprint(route.points)) {
            journalLimitGate("stale-route"); return
        }
        val dest = NavStateManager.activeDestination ?: NavStateManager.queuedDestination
            ?: run { journalLimitGate("no-destination"); return }
        if (!dest.hasCoordinates || route.points.size < 2) {
            journalLimitGate("dest-no-coords-or-route-short"); return
        }
        lastLimitGateJournaled = null // all gates passed; re-arm
        val origin = route.points.first()
        // The key carries the route GEOMETRY fingerprint too (same
        // fix as the feature markers, 2026-11-10): alternatives
        // share endpoints + often the point count, and the old key
        // then kept the previous route's limits.
        val fp = RouteFeatures.fingerprint(route.points)
        val key = String.format(
            java.util.Locale.US, "%.4f,%.4f>%.4f,%.4f#%d",
            origin.latitude, origin.longitude, dest.latitude, dest.longitude, route.points.size
        ) + "@" + fp
        // The source order is the maps order (Addendum 161, Param
        // 2026-11-28): Google, then Mapbox, then OpenStreetMap —
        // decided in layer 2 (PhoneSourceOrder) from each source's
        // existing usability gate (Google: PhoneGoogle's key gate;
        // Mapbox: the key toggle + token via MapSourceChoice). OSM
        // is key-free, so the plan always has a last resort.
        val (googleKey, googleGateReason) =
            PhoneGoogle.keyAndGateReason()
        if (googleKey == null) {
            PhoneGoogle.journalGateReason(
                "speed limits", googleGateReason
            )
        }
        val token = MapSourceChoice.effectiveMapboxToken(mapboxToken)
        val plan = PhoneSourceOrder.plan(
            googleUsable = googleKey != null,
            mapboxUsable = token != null,
            phoneDataAllowed = true,
            order = NavStateManager.phoneProviderOrder
        )
        // Same staleness rule as the feature markers (2026-11-12): a
        // series fetched for another route's geometry must not drive
        // the limit on this one — drop it; the fetch below replaces it.
        if (key != lastRouteLimitKey && NavStateManager.routeLimitSeries != null) {
            NavStateManager.routeLimitSeries = null
        }
        // A complete series for this route needs no refetch. An
        // INCOMPLETE one (highway stretch unknown, "--" at speed)
        // refills at most every 5 min — the old unconditional
        // return pinned the first sparse series for the whole trip.
        val existing = NavStateManager.routeLimitSeries
        if (key == lastRouteLimitKey && existing != null) {
            if (existing.isComplete) return
            val attempt = lastRouteLimitAttempt
            if (attempt?.key == key &&
                android.os.SystemClock.elapsedRealtime() - attempt.atMs < 300_000L
            ) return
        }
        // Refill retries only sources that have not already
        // succeeded for this route (static data, billed APIs).
        val succeeded = if (key == lastRouteLimitKey)
            lastRouteLimitSucceeded else emptySet()
        // Series cleared (trip restart) but per-source cache for
        // this exact route survives: republish from cache, no
        // billed re-query (review r3 F3).
        if (existing == null && key == lastRouteLimitKey &&
            lastRouteLimitSourceSeries.isNotEmpty()) {
            val orderSnap = NavStateManager.phoneProviderOrder
            val bySourceSnap = lastRouteLimitSourceSeries
            val cached = MaxspeedAnnotations.mergeOntoRoute(
                route.points,
                orderSnap.mapNotNull { bySourceSnap[it] })
            if (cached != null) {
                NavStateManager.routeLimitSeries = cached
                NavStateManager.routeLimitSource = orderSnap
                    .filter { it in bySourceSnap }
                    .joinToString("+") {
                        PhoneSourceOrder.limitSourceLabel(it) }
                lastRouteLimitPublishedRef = route
                applyRouteLimitSeries()
                NavStateManager.notifyChanged()
                if (cached.isComplete) return
            }
        }
        val fetchPlan = plan.filter { it !in succeeded }
        if (fetchPlan.isEmpty()) {
            lastRouteLimitExhaustedRef = route
            lastRouteLimitExhaustedPlanMask =
                (if (googleKey != null) 1 else 0) or
                    (if (token != null) 2 else 0) or 4
            journalLimitGate("all-sources-exhausted")
            return
        }
        // Failure backoff: all sources failing must not refetch on
        // every 1s poll / notify (Overpass 429 + journal flood).
        val failure = lastRouteLimitFailure
        if (failure?.key == key &&
            android.os.SystemClock.elapsedRealtime() - failure.atMs < 60_000L
        ) return
        if (!routeLimitsInFlight.compareAndSet(false, true)) return
        lastRouteLimitAttempt = RouteLimitStamp(
            key, android.os.SystemClock.elapsedRealtime())
        lastRouteLimitAttemptRef = route
        lastRouteLimitExhaustedRef = null
        Thread(Runnable {
            try {
                // Try the planned sources in the maps order
                // (Addendum 161), MERGING onto the displayed route:
                // earlier sources win per segment, later sources
                // fill unknown segments. First-non-null-wins
                // stopped at a sparse Mapbox series and never
                // asked OSM for the highway stretch ("--" at
                // 71 mph, 2026-12-17). Stop early only when the
                // merged coverage is complete. Every source
                // failing leaves no series — never invented.
                var series: MaxspeedAnnotations.Series? = null
                val contributing = LinkedHashSet<String>()
                val newlyDefinitive = HashSet<PhoneSourceOrder.Source>()
                val freshBySource =
                    HashMap<PhoneSourceOrder.Source, MaxspeedAnnotations.Series>()
                for (source in fetchPlan) {
                    val result = when (source) {
                        PhoneSourceOrder.Source.GOOGLE ->
                            NavigationManager().fetchGoogleRouteLimits(route.points, googleKey!!)
                        PhoneSourceOrder.Source.MAPBOX ->
                            NavigationManager().fetchMapboxRouteLimits(
                                origin.latitude, origin.longitude,
                                dest.latitude, dest.longitude, token!!
                            )
                        PhoneSourceOrder.Source.OSM ->
                            NavigationManager().fetchOsmRouteLimits(route.points)
                    }
                    val fetched = result.series
                    // Definitive = answered (data or no-data):
                    // committed to the succeeded set only at
                    // publish, so a discarded fetch cannot poison
                    // another route's refill plan (review r2).
                    if (result.definitive) newlyDefinitive.add(source)
                    val label = PhoneSourceOrder.limitSourceLabel(source)
                    ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                        if (fetched != null)
                            "speed limits: $label ${fetched.knownCount}/" +
                                "${fetched.limitsMph.size} segments coverage=" +
                                "${(fetched.knownCoverage * 100).toInt()}%"
                        else "speed limits: $label produced no series" +
                            if (result.definitive) " (definitive)" else " (error)")
                    if (fetched != null) {
                        freshBySource[source] = fetched
                        val merged = MaxspeedAnnotations.mergeOntoRoute(
                            route.points,
                            listOfNotNull(series, fetched))
                        if (merged != null &&
                            (series == null ||
                                merged.knownCoverage > series.knownCoverage)) {
                            series = merged
                            contributing.add(label)
                        }
                        if (series?.isComplete == true) break
                    }
                }
                // Refill preservation (review r1/r2): merge fresh
                // over the on-screen series so a flaked source
                // never wipes known segments and a newly filled
                // stretch is never discarded. Nothing fresh:
                // keep current untouched, no republish.
                val currentSeries = NavStateManager.routeLimitSeries
                val isRefill = key == lastRouteLimitKey && currentSeries != null
                // Commit definitive sources + per-source cache
                // keyed to this route even when nothing publishes
                // (review r3 F3): no-data answers are static and
                // must never re-bill. Only for the selected route.
                if (NavStateManager.usePhoneSpeedLimit &&
                    isStillSelectedRoute(fp)) {
                    val baseCache = if (key == lastRouteLimitKey)
                        lastRouteLimitSourceSeries else emptyMap()
                    lastRouteLimitSourceSeries = baseCache + freshBySource
                    lastRouteLimitSucceeded =
                        (if (key == lastRouteLimitKey)
                            lastRouteLimitSucceeded else emptySet()) +
                            newlyDefinitive
                    lastRouteLimitKey = key
                }
                if (series == null && isRefill) {
                    ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                        "speed limits: refill produced nothing, keeping " +
                            "${NavStateManager.routeLimitSource} series")
                    lastRouteLimitFailure = RouteLimitStamp(
                        key, android.os.SystemClock.elapsedRealtime())
                    return@Runnable
                }
                if (isRefill) {
                    // Priority-ordered re-merge of every cached
                    // source (review r3 F2): fresh OSM never
                    // overwrites known Google/Mapbox segments.
                    val bySource = lastRouteLimitSourceSeries
                    val orderSnap = NavStateManager.phoneProviderOrder
                    val withCurrent = MaxspeedAnnotations.mergeOntoRoute(
                        route.points,
                        orderSnap.mapNotNull { bySource[it] })
                    if (withCurrent != null) {
                        orderSnap
                            .filter { it in bySource }
                            .forEach {
                                contributing.add(
                                    PhoneSourceOrder.limitSourceLabel(it))
                            }
                        series = withCurrent
                    }
                }
                // Provenance in source-priority order, computed
                // AFTER preservation (review r2).
                val provOrder = NavStateManager.phoneProviderOrder
                val seriesSource = provOrder
                    .map { PhoneSourceOrder.limitSourceLabel(it) }
                    .filter { it in contributing }
                    .joinToString("+")
                    .ifEmpty { PhoneSourceOrder.limitSourceLabel(
                        PhoneSourceOrder.Source.OSM) }
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    if (series != null) {
                        "speed limits: merged $seriesSource " +
                            "${series.knownCount}/${series.limitsMph.size} segments " +
                            "coverage=${(series.knownCoverage * 100).toInt()}%"
                    } else {
                        "speed limits: no source produced limits " +
                            "(plan=${plan.joinToString(",")})"
                    }
                )
                if (series == null) {
                    lastRouteLimitFailure = RouteLimitStamp(
                        key, android.os.SystemClock.elapsedRealtime()
                    )
                }
                if (series != null && NavStateManager.usePhoneSpeedLimit) {
                    if (isStillSelectedRoute(fp)) {
                        lastRouteLimitFailure = null
                        lastRouteLimitKey = key
                        lastRouteLimitPublishedRef = route
                        NavStateManager.routeLimitSeries = series
                        NavStateManager.routeLimitSource = seriesSource
                        applyRouteLimitSeries()
                        NavStateManager.notifyChanged()
                    } else {
                        ConnectionJournal.record(
                            ConnectionJournal.CAT_NAV,
                            "speed limits: fetched $seriesSource series discarded, " +
                                "not the selected route"
                        )
                    }
                }
            } finally {
                routeLimitsInFlight.set(false)
            }
        }, "route-limits").start()
    }

    /**
     * Keeps the displayed limit on the route segment the car is
     * currently on. The limit application itself lives in
     * NavStateManager.updateSpeedLimitFromRoute (audit finding 12:
     * this class used to carry a verbatim second copy).
     */
    internal fun applyRouteLimitSeries() {
        val gps = NavStateManager.currentGps
            ?: NavStateManager.latestPacket?.gps
            ?: lastPhoneGps
            ?: return
        NavStateManager.updateSpeedLimitFromRoute(gps.latitude, gps.longitude)
    }


    /** Route keys the feature markers were last fetched for (per kind). */
    @Volatile
    private var lastSignalKey: String? = null

    @Volatile
    private var lastStopKey: String? = null

    /**
     * Route-feature work runs on two background lanes — never the
     * UI thread (settings toggles) and never the 1 s poll thread:
     * a fast STATE lane (geometry, cache JSON, clearing stale
     * markers) and a NETWORK lane for the blocking Overpass query
     * (up to ~40 s). One lane for both meant a route switch or
     * toggle during a query was dropped and the previous route's
     * markers stayed on screen until it timed out (review
     * 2026-12-13). Triggers are last-writer-wins: the newest route
     * is kept in [pendingRouteFeatures] / [pendingRouteFeaturesNetwork]
     * and always gets its pass.
     */
    private val routeFeaturesStateExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "route-features-state").apply { isDaemon = true }
        }
    private val routeFeaturesNetworkExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "route-features-network").apply { isDaemon = true }
        }

    /** Guards the pending/scheduled/in-flight/generation fields. */
    private val routeFeaturesLock = Any()
    private var pendingRouteFeatures: Pair<RouteOption, String>? = null
    private var routeFeaturesStateScheduled = false
    private var routeFeaturesNetworkInFlight = false
    private var pendingRouteFeaturesNetwork: Pair<RouteOption, String>? = null

    /** Bumped whenever the feature route/maneuver set changes (or
     *  markers are cleared): a network result captured under an
     *  older generation must not publish. */
    private var routeFeaturesGeneration = 0L
    private var currentFeatureCacheKey: String? = null

    /** Memoized maneuver plan: geometry is O(maneuvers x points)
     *  and must not recompute on every poll tick for the same
     *  route+steps. */
    @Volatile private var planMemoKey: String? = null
    @Volatile private var planMemoPts: List<org.maplibre.android.geometry.LatLng> = emptyList()
    @Volatile private var planMemoAlong: List<Double> = emptyList()
    @Volatile private var planMemoCacheKey: String = ""

    /** Monotonic (elapsedRealtime) earliest next attempt per kind;
     *  wall-clock jumps must not stretch or erase a backoff. */
    @Volatile
    private var nextSignalAttemptElapsedMs = 0L

    @Volatile
    private var nextStopAttemptElapsedMs = 0L

    private val routeLimitsInFlight = AtomicBoolean(false)
    private val localProbeInFlight = AtomicBoolean(false)
    @Volatile private var lastProbedLocalIp: String? = null

    /** Pause before re-attempting a failed feature fetch. */
    private val FEATURE_RETRY_MS = 30_000L

    /** Longer pause after Overpass throttling (HTTP 429/503). */
    private val FEATURE_THROTTLE_MS = 300_000L

    /** Drops both route-feature marker sets (route ended/cleared).
     *  Pending triggers are dropped and the generation bumped, so
     *  an in-flight network pass cannot repopulate cleared state. */
    internal fun clearRouteFeatures() {
        synchronized(routeFeaturesLock) {
            pendingRouteFeatures = null
            pendingRouteFeaturesNetwork = null
            currentFeatureCacheKey = null
            routeFeaturesGeneration++
        }
        if (NavStateManager.routeSignals.isNotEmpty()) NavStateManager.routeSignals = emptyList()
        if (NavStateManager.routeStops.isNotEmpty()) NavStateManager.routeStops = emptyList()
        lastSignalKey = null
        lastStopKey = null
        planMemoKey = null
        planMemoPts = emptyList()
        planMemoAlong = emptyList()
        planMemoCacheKey = ""
    }

    /**
     * Route feature markers fetch: traffic signals + stop signs
     * from OSM Overpass (free, no key; toggles default on), once
     * per route per kind, cached 30 d. Failures leave that kind's
     * markers unset — nothing is drawn rather than invented.
     */
    /**
     * Whether [routeKey] (a RouteFeatures fingerprint) still names
     * the route the app currently treats as selected — the same
     * selection (with the same first-route fallback) the feature and
     * limit fetch call sites use. A fetch that lands after the
     * selection moved on must not publish its results.
     */
    private fun isStillSelectedRoute(routeKey: String): Boolean {
        // Phone-only guidance has no comma route; its route is the
        // selected one for limit purposes (review r1 critical).
        // Candidates: comma-selected, phone guidance, and the
        // active-trip phone route (2026-12-15): a series fetched
        // for the phone route before the comma supplied its own
        // (different-geometry) route was discarded here, leaving
        // "--" despite a successful fetch. phoneRouteForActiveTrip
        // is destination-checked, so a stale trip cannot publish.
        // Review r1: phone route only while route-sync is out
        // of sync (phone route is what's displayed); otherwise
        // a stale phone-route fetch could publish signals/limits
        // for a route the comma has superseded. BackgroundRouteFeed
        // fetches limits for the comma route when it arrives.
        val sel = NavStateManager.displayedRouteForLimits() ?: return false
        return sel.points.size >= 2 &&
            RouteFeatures.fingerprint(sel.points) == routeKey
    }

    internal fun maybeFetchRouteFeatures(route: RouteOption) {
        if (route.points.size < 2) return
        if (!NavStateManager.usePhoneSignals && !NavStateManager.usePhoneStops) return
        // Markers fetched for a different route geometry come off
        // NOW, synchronously — wrong markers are never better than
        // none, and they must not wait out an in-flight Overpass
        // query for the old route. (Same geometry, changed steps:
        // the fast state lane clears by cache key below.)
        val routeKey = RouteFeatures.fingerprint(route.points)
        var clearedStale = false
        if (NavStateManager.usePhoneSignals &&
            NavStateManager.routeSignals.isNotEmpty() &&
            lastSignalKey?.startsWith("$routeKey@m") != true
        ) {
            NavStateManager.routeSignals = emptyList()
            lastSignalKey = null
            clearedStale = true
        }
        if (NavStateManager.usePhoneStops &&
            NavStateManager.routeStops.isNotEmpty() &&
            lastStopKey?.startsWith("$routeKey@m") != true
        ) {
            NavStateManager.routeStops = emptyList()
            lastStopKey = null
            clearedStale = true
        }
        if (clearedStale) NavStateManager.notifyChanged()
        // Coalesce 1 s poll triggers, last-writer-wins: the newest
        // route is always kept, never dropped behind a running
        // pass (route switch / toggle during a query).
        synchronized(routeFeaturesLock) {
            pendingRouteFeatures = route to routeKey
            if (routeFeaturesStateScheduled) return
            routeFeaturesStateScheduled = true
        }
        routeFeaturesStateExecutor.execute { drainRouteFeatureState() }
    }

    /** Fast-lane loop: one state pass per newest pending route. */
    private fun drainRouteFeatureState() {
        while (true) {
            val (route, routeKey) = synchronized(routeFeaturesLock) {
                val next = pendingRouteFeatures
                pendingRouteFeatures = null
                if (next == null) routeFeaturesStateScheduled = false
                next
            } ?: return
            try {
                maybeFetchRouteFeaturesBg(route, routeKey)
            } catch (e: Exception) {
                Log.w(TAG, "route features state pass failed: ${e.message}")
            }
        }
    }

    private fun maybeFetchRouteFeaturesBg(route: RouteOption, routeKey: String) {
        if (route.points.size < 2) return
        val wantSignals = NavStateManager.usePhoneSignals
        val wantStops = NavStateManager.usePhoneStops
        if (!wantSignals && !wantStops) return
        // Matrix gate (Addendum 143, scenarios 2 and 4): signals and
        // stops are phone-internet fetches — with no phone internet
        // they are not attempted (already-shown markers for this
        // route stay; they are fetched facts, not a live feed).
        if (!NavStateManager.phoneInternet) return
        // Identity is the route GEOMETRY (fingerprint, computed by
        // the trigger), not just endpoints + point count:
        // alternative routes share the endpoints and often the
        // count, and the old key then skipped the refetch (field
        // report, 2026-11-10: lights not refetched when an
        // alternative route was selected).
        // Maneuver plan, memoized per route+steps: the poll tick
        // must not redo O(maneuvers x points) geometry or cache
        // JSON once markers are loaded.
        val stepsKey = routeKey + "#" + route.steps.size + "#" +
            route.steps.mapNotNull { it.location }
                .joinToString(",") {
                    "${(it.latitude * 1e5).toInt()}:${(it.longitude * 1e5).toInt()}"
                }.hashCode()
        val maneuverPts: List<org.maplibre.android.geometry.LatLng>
        val maneuverAlong: List<Double>
        val cacheRouteKey: String
        if (stepsKey == planMemoKey) {
            maneuverPts = planMemoPts
            maneuverAlong = planMemoAlong
            cacheRouteKey = planMemoCacheKey
        } else {
            maneuverPts = RouteFeatures.maneuverPoints(
                route.points, route.steps.mapNotNull { it.location }
            )
            maneuverAlong = RouteFeatures.maneuverAlongRouteM(route.points, maneuverPts)
            // Cache identity includes the maneuver set (SHA-256
            // prefix, not 32-bit hashCode): same geometry with
            // different steps must not serve stale markers.
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(
                    maneuverAlong.joinToString(",") { (it / 10.0).toInt().toString() }
                        .toByteArray(Charsets.UTF_8)
                )
            cacheRouteKey = routeKey + "@m" + digest.take(8)
                .joinToString("") { "%02x".format(it) }
            planMemoKey = stepsKey
            planMemoPts = maneuverPts
            planMemoAlong = maneuverAlong
            planMemoCacheKey = cacheRouteKey
        }
        // A new route/maneuver set invalidates any network result
        // still in flight for the old one.
        val generation = synchronized(routeFeaturesLock) {
            if (currentFeatureCacheKey != cacheRouteKey) {
                currentFeatureCacheKey = cacheRouteKey
                routeFeaturesGeneration++
            }
            routeFeaturesGeneration
        }
        // Markers for a different route/maneuver set come off NOW.
        if (wantSignals && RouteFeatures.markersStale(lastSignalKey, cacheRouteKey, NavStateManager.routeSignals.isNotEmpty())) {
            NavStateManager.routeSignals = emptyList()
            lastSignalKey = null
            NavStateManager.notifyChanged()
        }
        if (wantStops && RouteFeatures.markersStale(lastStopKey, cacheRouteKey, NavStateManager.routeStops.isNotEmpty())) {
            NavStateManager.routeStops = emptyList()
            lastStopKey = null
            NavStateManager.notifyChanged()
        }
        var needSignals = wantSignals && cacheRouteKey != lastSignalKey
        var needStops = wantStops && cacheRouteKey != lastStopKey
        if (!needSignals && !needStops) return
        val ctx = NavStateManager.appContext
        var updatedFromCache = false
        if (ctx != null) {
            val cached = RouteFeatureCache.lookupBoth(ctx, cacheRouteKey)
            if (needSignals) cached[RouteFeatures.Kind.SIGNAL]?.let {
                lastSignalKey = cacheRouteKey
                NavStateManager.routeSignals = it
                needSignals = false
                updatedFromCache = true
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "osm signals cache hit: ${it.size} markers"
                )
            }
            if (needStops) cached[RouteFeatures.Kind.STOP]?.let {
                lastStopKey = cacheRouteKey
                NavStateManager.routeStops = it
                needStops = false
                updatedFromCache = true
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "osm stops cache hit: ${it.size} markers"
                )
            }
            if (!needSignals && !needStops) {
                NavStateManager.notifyChanged()
                return
            }
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        val doSignals = needSignals && nowElapsed >= nextSignalAttemptElapsedMs
        val doStops = needStops && nowElapsed >= nextStopAttemptElapsedMs
        if (!doSignals && !doStops) {
            // Partial cache hit: the cached kind must still reach
            // the map even while the other kind backs off.
            if (updatedFromCache) NavStateManager.notifyChanged()
            return
        }
        // Blocking network I/O goes to its own lane. If a query is
        // already in flight, keep this route as the pending one
        // (last-writer-wins) instead of dropping the trigger.
        val dispatch = synchronized(routeFeaturesLock) {
            if (routeFeaturesNetworkInFlight) {
                pendingRouteFeaturesNetwork = route to routeKey
                false
            } else {
                routeFeaturesNetworkInFlight = true
                true
            }
        }
        if (updatedFromCache) NavStateManager.notifyChanged()
        if (!dispatch) return
        if (doSignals) nextSignalAttemptElapsedMs = nowElapsed + FEATURE_RETRY_MS
        if (doStops) nextStopAttemptElapsedMs = nowElapsed + FEATURE_RETRY_MS
        routeFeaturesNetworkExecutor.execute {
            fetchRouteFeaturesNetwork(
                route, routeKey, cacheRouteKey, maneuverPts, maneuverAlong,
                doSignals, doStops, generation, ctx
            )
        }
    }

    /** Network lane: one Overpass query for both wanted kinds. */
    private fun fetchRouteFeaturesNetwork(
        route: RouteOption,
        routeKey: String,
        cacheRouteKey: String,
        maneuverPts: List<org.maplibre.android.geometry.LatLng>,
        maneuverAlong: List<Double>,
        doSignals: Boolean,
        doStops: Boolean,
        generation: Long,
        ctx: Context?
    ) {
        try {
            when (val result = NavigationManager()
                .fetchOsmRouteFeatures(maneuverPts, doSignals, doStops)) {
                is NavigationManager.OsmFetchResult.Error -> {
                    if (result.httpCode == 429 || result.httpCode == 503) {
                        // Overpass throttling: back off 5 min, not 30 s.
                        val until = SystemClock.elapsedRealtime() + FEATURE_THROTTLE_MS
                        if (doSignals) nextSignalAttemptElapsedMs = until
                        if (doStops) nextStopAttemptElapsedMs = until
                        ConnectionJournal.record(
                            ConnectionJournal.CAT_NAV,
                            "osm route features throttled HTTP ${result.httpCode}, backoff 5m"
                        )
                    }
                }
                is NavigationManager.OsmFetchResult.Ok -> {
                    val candidates = result.candidates
                    val stillCurrent = synchronized(routeFeaturesLock) {
                        generation == routeFeaturesGeneration
                    }
                    if (stillCurrent && isStillSelectedRoute(routeKey)) {
                        val points = route.points
                        val toStore = mutableMapOf<RouteFeatures.Kind, List<RouteFeatures.Marker>>()
                        if (doSignals && NavStateManager.usePhoneSignals) {
                            val markers = RouteFeatures.nearManeuvers(
                                RouteFeatures.alongRoute(
                                    points, candidates.signals, RouteFeatures.Kind.SIGNAL
                                ), maneuverAlong
                            )
                            lastSignalKey = cacheRouteKey
                            NavStateManager.routeSignals = markers
                            toStore[RouteFeatures.Kind.SIGNAL] = markers
                            ConnectionJournal.record(
                                ConnectionJournal.CAT_NAV,
                                "osm signals near maneuvers: ${markers.size} " +
                                    "(${candidates.signals.size} candidates)"
                            )
                        }
                        if (doStops && NavStateManager.usePhoneStops) {
                            val markers = RouteFeatures.nearManeuvers(
                                RouteFeatures.alongRoute(
                                    points, candidates.stops, RouteFeatures.Kind.STOP
                                ), maneuverAlong
                            )
                            lastStopKey = cacheRouteKey
                            NavStateManager.routeStops = markers
                            toStore[RouteFeatures.Kind.STOP] = markers
                            ConnectionJournal.record(
                                ConnectionJournal.CAT_NAV,
                                "osm stops near maneuvers: ${markers.size} " +
                                    "(${candidates.stops.size} candidates)"
                            )
                        }
                        if (toStore.isNotEmpty()) {
                            ctx?.let { RouteFeatureCache.storeBoth(it, cacheRouteKey, toStore) }
                        }
                        NavStateManager.notifyChanged()
                    } else {
                        // The route/maneuver set changed mid-query:
                        // drop these markers and let the pending /
                        // next trigger fetch for the route actually
                        // being navigated, without a retry penalty.
                        if (doSignals) nextSignalAttemptElapsedMs = 0L
                        if (doStops) nextStopAttemptElapsedMs = 0L
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "route features network pass failed: ${e.message}")
        } finally {
            val pending = synchronized(routeFeaturesLock) {
                routeFeaturesNetworkInFlight = false
                val next = pendingRouteFeaturesNetwork
                pendingRouteFeaturesNetwork = null
                next
            }
            if (pending != null) maybeFetchRouteFeatures(pending.first)
        }
    }

    private var lastDirectStateFetchMs = 0L

    private fun fetchDirectDeviceState(endpoint: String) {
        val now = System.currentTimeMillis()
        // Heartbeat cadence also applies to the direct (non-SG) state fetch.
        if (now - lastDirectStateFetchMs < HEARTBEAT_MS) return
        lastDirectStateFetchMs = now
        val ble = BleBridgeClient.getConnectedClient()
        if (ble != null) {
            try {
                val resp = ble.request(
                    method = "GET",
                    path = "/api/device/state",
                    headers = mapOf("Accept" to "application/json"),
                    timeoutMs = 4000
                )
                if (resp.status == 200) {
                    // Direct heartbeat served over BLE: this identifies
                    // the app transport (Param, 2026-11-04). Adopt it
                    // BEFORE stamping presence (r4 HIGH): presence
                    // reads the active transport's contact.
                    NavStateManager.setActiveTransport(NavStateManager.TransportType.BLUETOOTH, TransportArbiter.Source.HEARTBEAT)
                    recordTransportBeat(TransportHealth.Path.BLUETOOTH, ok = true)
                    val body = resp.bodyText()
                    val json = JSONObject(body)
                    val state = json.optString("state", "").ifEmpty { null }
                    val volt = json.optDouble("batteryVoltage", json.optDouble("voltage", Double.NaN))
                    if (!volt.isNaN() && volt > 1.0) {
                        NavStateManager.updatePower(PowerState(voltageV = volt), state)
                    } else {
                        NavStateManager.setDeviceState(state)
                    }
                    return
                }
            } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        }
        var conn: HttpURLConnection? = null
        try {
            val url = URL("http://$endpoint:${NetworkScanner.PORT}/api/device/state")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 1500
                useCaches = false
                val token = GalaxyCloudSession.currentLocalToken()
                if (!token.isNullOrEmpty()) {
                    setRequestProperty("Cookie", "${GalaxyCloudSession.COOKIE_NAME}=$token")
                }
            }
            if (conn.responseCode == 200) {
                // Direct heartbeat served over LAN: this identifies
                // the app transport (Param, 2026-11-04). Adopt it
                // BEFORE stamping presence (r4 HIGH).
                NavStateManager.setActiveTransport(NavStateManager.TransportType.IP, TransportArbiter.Source.HEARTBEAT)
                recordTransportBeat(TransportHealth.Path.LOCAL, ok = true, reachedIp = endpoint)
                val body = BoundedIo.readText(conn.inputStream)
                val json = JSONObject(body)
                val state = json.optString("state", "").ifEmpty { null }
                val volt = json.optDouble("batteryVoltage", json.optDouble("voltage", Double.NaN))
                if (!volt.isNaN() && volt > 1.0) {
                    NavStateManager.updatePower(PowerState(voltageV = volt), state)
                } else {
                    NavStateManager.setDeviceState(state)
                }
            }
        } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") } finally {
            conn?.disconnect()
        }
    }

    private fun fetchParams(target: String, isCloud: Boolean, isRetry: Boolean = false): TelemetryPacket? {
        // Channel follows the heartbeat-identified transport
        // (HeartbeatTransport): the direct heartbeat runs first each
        // poll and identifies it; this fetch never flips it.
        val ble = if (HeartbeatTransport.useBle(NavStateManager.activeTransport, NavStateManager.connectionMode)) {
            BleBridgeClient.getConnectedClient()
        } else {
            null
        }
        if (ble != null && !isCloud) {
            try {
                val resp = ble.request(
                    method = "GET",
                    path = "/api/params/all",
                    headers = mapOf("Accept" to "application/json"),
                    timeoutMs = 8000
                )
                if (resp.status == 200) {
                    val body = resp.bodyText()
                    val pkt = TelemetryPacket.fromParams(body, gpsSpeedMs)
                    val newMbToken = pkt?.mapboxToken
                    if (!newMbToken.isNullOrBlank() && newMbToken != mapboxToken) {
                        setMapboxToken(newMbToken)
                    }
                    return pkt
                }
            } catch (e: Exception) {
                Log.w(TAG, "fetchParams over BLE failed: ${e.message}")
            }
        }
        var conn: HttpURLConnection? = null
        return try {
            val url = if (isCloud) {
                val base = if (target.startsWith("http")) target else "https://$target"
                URL("$base/api/params/all")
            } else {
                URL("http://$target:${NetworkScanner.PORT}/api/params/all")
            }
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = if (isCloud) 5000 else 2500
                readTimeout = if (isCloud) 8000 else 5000
                useCaches = false
                val token = if (isCloud) GalaxyCloudSession.currentToken() else GalaxyCloudSession.currentLocalToken()
                if (!token.isNullOrEmpty()) {
                    setRequestProperty("Cookie", "${GalaxyCloudSession.COOKIE_NAME}=$token")
                }
                if (isCloud) {
                    setRequestProperty("Origin", NetworkScanner.GALAXY_URL)
                    setRequestProperty("Referer", "${NetworkScanner.GALAXY_URL}/")
                    setRequestProperty("User-Agent", NetworkScanner.GALAXY_USER_AGENT)
                }
            }
            if (conn.responseCode == 401) {
                conn.disconnect()
                if (isRetry) return null
                val refreshed = if (isCloud) {
                    val base = if (target.startsWith("http")) target else "https://$target"
                    GalaxyCloudSession.login(base)
                } else {
                    GalaxyCloudSession.refreshLocalSession("http://$target:${NetworkScanner.PORT}")
                }
                if (refreshed) {
                    return fetchParams(target, isCloud, isRetry = true)
                }
                return null
            }
            if (conn.responseCode != 200) return null
            val body = BoundedIo.readText(conn.inputStream)

            val pkt = TelemetryPacket.fromParams(body, gpsSpeedMs)
            val newMbToken = pkt?.mapboxToken
            if (!newMbToken.isNullOrBlank() && newMbToken != mapboxToken) {
                mapboxToken = newMbToken
                NavStateManager.mapboxToken = newMbToken
                NavStateManager.notifyChanged()
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_MAPBOX_TOKEN, newMbToken).apply()
                try {
                    org.maplibre.android.MapLibre.setApiKey(newMbToken)
                } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
            }
            pkt
        } catch (e: Exception) {
            Log.e(TAG, "fetchParams error connecting to $target: ${e.message}")
            if (!isCloud && NavStateManager.connectionMode == MODE_AUTO) {
                val fallbackBle = BleBridgeClient.getConnectedClient()
                if (fallbackBle != null) {
                    try {
                        val resp = fallbackBle.request(
                            method = "GET",
                            path = "/api/params/all",
                            headers = mapOf("Accept" to "application/json"),
                            timeoutMs = 4000
                        )
                        if (resp.status == 200) {
                            NavStateManager.setActiveTransport(NavStateManager.TransportType.BLUETOOTH, TransportArbiter.Source.HEARTBEAT)
                            val body = resp.bodyText()
                            return TelemetryPacket.fromParams(body, gpsSpeedMs)
                        }
                    } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                }
            }
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    companion object {
        private const val SLOW_POLL_INTERVAL_MS = 300_000L
        private const val TAG = "CommaClient"
        private const val POLL_MS = 1000L

        // I-13 SG endpoint classification TTLs (see galaxyModeCache).
        private const val SG_MODE_POSITIVE_TTL_MS = 10 * 60 * 1000L
        private const val SG_MODE_NEGATIVE_TTL_MS = 10 * 1000L

        // I-13: a probe snapshot older than this is not reused as
        // the first poll's status.
        private const val PENDING_PROBE_MAX_AGE_MS = 10 * 1000L

        // I-11: total budget for one SG poll cycle's optional
        // fetches (plots/monitor/SLC). The nav-status fetch itself
        // is never skipped; past this budget the poll publishes
        // what it has instead of stacking per-request timeouts.
        private const val SG_POLL_BUDGET_MS = 6000L
        /** Heartbeat interval: getting state (/api/device/state) every second (Param, 2026-11-04). */
        private const val HEARTBEAT_MS = 1000L
        private const val GALAXY_POLL_MS = 1200L
        /** SG poll interval while the comma reports a parked-style state. */
        private const val SG_PARKED_POLL_MS = 5000L
        private const val SLC_POLL_MS = 60_000L
        /** SLC-offset fetch interval once the null streak hits the threshold. */
        private const val SLC_BACKOFF_MS = 600_000L
        private const val SLC_NULL_STREAK_FOR_BACKOFF = 3
        /** Device-state strings (from SG /api/device/state) that mean "not driving". */
        private val PARKED_DEVICE_STATES = setOf("parked", "standby", "offroad", "off-road")
        private const val MAX_FAILURES = 3
        private const val PREFS = "comma_client"
        private const val KEY_IP = "comma_ip"
        const val KEY_USER_LOCAL_IP = "user_local_ip"
        const val KEY_LAST_SCANNED_IP = "last_scanned_ip"
        private const val KEY_CLOUD_MANUAL = "cloud_manual"
        private const val KEY_GALAXY_URL = "galaxy_url"
        private const val KEY_MAPBOX_TOKEN = "mapbox_token"
        const val KEY_GALAXY_COOKIE = "galaxy_cookie"
        const val KEY_CONNECTION_MODE = "connection_mode"

        /** Persist mode + publish state when no client exists
         *  (switch-back must survive restart). */
        fun savedConnectionMode(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_CONNECTION_MODE, null) ?: MODE_AUTO

        fun saveConnectionMode(context: Context, mode: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_CONNECTION_MODE, mode).apply()
            val changed = NavStateManager.connectionMode != mode
            NavStateManager.connectionMode = mode
            if (changed) NavStateManager.notifyChanged()
        }
        private const val KEY_USE_PHONE_SPEED = "use_phone_speed"
        private const val KEY_USE_PHONE_LOCATION = "use_phone_location"
        private const val KEY_USE_PHONE_LOCATION_TO_COMMA = "use_phone_location_to_comma"
        private const val KEY_USE_PHONE_MAPBOX_KEY = "use_phone_mapbox_key"
        private const val KEY_USE_PHONE_SPEED_LIMIT = "use_phone_speed_limit"
        private const val KEY_SPEED_LIMIT_DEFAULT_ON_MIGRATED =
            "speed_limit_default_on_migrated"
        private const val KEY_USE_PHONE_ROUTE = "use_phone_route"
        private const val KEY_USE_PHONE_SEARCH = "use_phone_search"
        private const val KEY_USE_PHONE_3D = "use_phone_3d"
        private const val KEY_USE_PHONE_TRAFFIC = "use_phone_traffic"
        private const val KEY_USE_PHONE_SIGNALS = "use_phone_signals"
        private const val KEY_USE_PHONE_STOPS = "use_phone_stops"
        private const val KEY_USE_PHONE_VECTOR_MAP = "use_phone_vector_map"
        private const val KEY_BOGALA_CONNECT = "bogala_connect"
        private const val KEY_CAR_COLOR = "car_color_argb"
        private const val KEY_PARALLEL_TRANSPORTS = "parallel_transports"
        private const val KEY_PARALLEL_TRANSPORT_ORDER =
            "parallel_transport_order"
        private const val KEY_LEAD_LANE_THRESHOLD_MPH =
            "lead_lane_threshold_mph"
        private const val KEY_GOOGLE_API_KEY = "google_api_key"
        private const val KEY_USE_PHONE_GOOGLE_KEY = "use_phone_google_key"
        /** Set once the user (or the one-shot upgrade migration)
         *  has explicitly chosen the gate state; absent means the
         *  stored gate may still be the untouched default. */
        private const val KEY_USE_PHONE_GOOGLE_KEY_EXPLICIT =
            "use_phone_google_key_explicit"
        private const val KEY_PHONE_MAP_SOURCE = "phone_map_source"
        private const val KEY_PHONE_DIRECTION_PROVIDERS = "phone_direction_providers"
        private const val KEY_PHONE_PROVIDER_ORDER = "phone_provider_order"
        /** Warm start: the persisted TransportHealth table (Param, 2026-11-29). */
        private const val KEY_TRANSPORT_TABLE = "transport_table"
        /** Per-path transport beat timeout: a dying path must fail
         *  fast, never hold the table hostage (Param, 2026-11-29). */
        private const val TRANSPORT_BEAT_TIMEOUT_MS = 2000L
        /** How long the app-open parallel beat round waits for the
         *  three paths to prove themselves before priority decides
         *  (Param, 2026-11-29). */
        private const val STARTUP_BEAT_ROUND_MS = 2500L

        const val MODE_AUTO = "auto"
        const val MODE_BLUETOOTH = "bluetooth"
        const val MODE_LOCAL = "local"
        const val MODE_CLOUD = "cloud"
        const val MODE_COMMA_CONNECT = "comma_connect"
        const val MODE_PHONE_ONLY = "phone_only"
        const val DEFAULT_GALAXY_URL = NetworkScanner.GALAXY_URL
        const val DEFAULT_GALAXY_COOKIE =
            ""

        @Volatile
        internal var instance: CommaClient? = null

        fun getInstance(context: Context): CommaClient {
            return instance ?: synchronized(this) {
                instance ?: CommaClient(context.applicationContext).also { instance = it }
            }
        }
    }
}
