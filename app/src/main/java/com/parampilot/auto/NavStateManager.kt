package com.parampilot.auto

import org.json.JSONObject
import org.maplibre.android.geometry.LatLng
import kotlin.math.roundToInt

/**
 * Global singleton managing live synchronized navigation and telemetry state
 * between [MainActivity] (phone UI) and [NavScreen] (Android Auto car UI).
 *
 * Guarantees that both phone and car screens display the exact same:
 * - Speed (MPH)
 * - Speed Limit (MUTCD sign)
 * - Vehicle GPS & heading
 * - Battery Voltage (12V)
 * - Comma connection status
 * - Active destination, route polyline, and turn cues
 * - Mapbox token
 */
object NavStateManager {
    /** I-15: compound updates (route+dest, clear) under one lock. */
    private val stateLock = Any()
    fun <T> withStateLock(block: () -> T): T = synchronized(stateLock, block)
    /** I-21: shared phone/car map view state. */
    @Volatile var sharedZoom: Double = 15.0
    @Volatile var sharedNorthUp: Boolean = false

    /** Live ParamAuto AA sessions. Diagnostic only: session
     *  lifecycle onDestroy is not a reliable disconnect signal
     *  (a retained/leaked session kept count>0 with no AA in
     *  v104), so this NEVER gates the lockout by itself. */
    private val carSessionCount = java.util.concurrent.atomic.AtomicInteger(0)
    val carSessionActive: Boolean get() = carSessionCount.get() > 0
    /** ParamAuto foreground on car screen (session onStart/
     *  onStop): switching to Spotify/launcher unlocks phone. */
    private val carForegroundCount =
        java.util.concurrent.atomic.AtomicInteger(0)
    val carAppOpen: Boolean get() = carForegroundCount.get() > 0
    fun carAppForegroundChanged(foreground: Boolean) {
        carForegroundCount.updateAndGet {
            if (foreground) it + 1 else maxOf(0, it - 1)
        }
        refreshPhoneLockout()
        notifyChanged()
    }

    /** Authoritative head-unit connection (CarConnection):
     *  -1 unknown, 0 not connected, 1 native, 2 projection.
     *  Lockout requires 1/2; unknown/not-connected unlocks
     *  regardless of session count, Bluetooth, comma state,
     *  or speed. Not persisted: process restart starts
     *  unknown/unlocked until CarConnection positively
     *  reports a head unit. */
    @Volatile private var carConnectionType =
        AaQualityPolicy.AA_TYPE_UNKNOWN
    val aaConnectionType: Int get() = carConnectionType
    @Volatile private var carConnectionTypeSinceMs = -1L
    @Volatile private var cachedAppVersion: String? = null
    fun appVersion(): String {
        cachedAppVersion?.let { return it }
        val ctx = appContext ?: return "unknown"
        val v = try {
            val pkg = ctx.packageManager.getPackageInfo(
                ctx.packageName, 0)
            val code = if (android.os.Build.VERSION.SDK_INT >= 28)
                pkg.longVersionCode else
                @Suppress("DEPRECATION") pkg.versionCode.toLong()
            "${pkg.versionName ?: "?"}($code)"
        } catch (_: Exception) { "unknown" }
        if (v != "unknown") cachedAppVersion = v
        return v
    }
    @Volatile private var carConnectionMonitorStarted = false
    @Volatile private var carConnectionRef:
        androidx.car.app.connection.CarConnection? = null
    private val carConnectionObserver =
        androidx.lifecycle.Observer<Int> { type ->
            noteCarConnectionType(
                type ?: AaQualityPolicy.AA_TYPE_NOT_CONNECTED)
        }

    /** Observe CarConnection for the process lifetime.
     *  observeForever keeps its LiveData active, which is
     *  what makes it query + receive disconnect broadcasts. */
    fun startCarConnectionMonitor(context: android.content.Context) {
        synchronized(phoneLockoutLock) {
            if (carConnectionMonitorStarted) return
            try {
                val cc = androidx.car.app.connection.CarConnection(
                    context.applicationContext)
                carConnectionRef = cc
                if (android.os.Looper.myLooper() ==
                    android.os.Looper.getMainLooper()) {
                    cc.type.observeForever(carConnectionObserver)
                } else {
                    android.os.Handler(
                        android.os.Looper.getMainLooper()).post {
                        try {
                            cc.type.observeForever(carConnectionObserver)
                        } catch (e: Exception) {
                            synchronized(phoneLockoutLock) {
                                carConnectionMonitorStarted = false
                                carConnectionRef = null
                            }
                            ConnectionJournal.record(
                                ConnectionJournal.CAT_NAV,
                                "AA connection monitor failed: " +
                                    e.javaClass.simpleName)
                        }
                    }
                }
                carConnectionMonitorStarted = true
            } catch (e: Exception) {
                carConnectionMonitorStarted = false
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "AA connection monitor failed: " +
                        e.javaClass.simpleName)
                return
            }
        }
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "AA connection monitor started type=$carConnectionType " +
                "sessionCount=${carSessionCount.get()}")
    }

    private val lastAaReprobeMs =
        java.util.concurrent.atomic.AtomicLong(-5_000L)

    /** Re-query CarConnection provider (review r1): its
     *  LiveData queries on becoming active, then relies on
     *  broadcasts; a missed disconnect broadcast could stick
     *  at projection. Detach/reattach throttled 5 s. */
    fun reprobeCarConnection(reason: String) {
        val cc = carConnectionRef ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        val last = lastAaReprobeMs.get()
        // session-ended is urgent: never dropped by a recent
        // phone-resume reprobe (review r3).
        if (reason != "session-ended" && now - last < 5_000L) return
        if (!lastAaReprobeMs.compareAndSet(last, now) &&
            reason != "session-ended") return
        lastAaReprobeMs.set(now)
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "AA connection reprobe reason=$reason " +
                "type=$carConnectionType " +
                "sessionCount=${carSessionCount.get()}")
        val run = Runnable {
            try {
                cc.type.removeObserver(carConnectionObserver)
                cc.type.observeForever(carConnectionObserver)
            } catch (e: Exception) {
                synchronized(phoneLockoutLock) {
                    carConnectionMonitorStarted = false
                    carConnectionRef = null
                }
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "AA connection reprobe failed: " +
                        e.javaClass.simpleName)
            }
        }
        if (android.os.Looper.myLooper() ==
            android.os.Looper.getMainLooper()) run.run()
        else android.os.Handler(
            android.os.Looper.getMainLooper()).post(run)
    }

    fun noteCarConnectionType(type: Int) {
        synchronized(phoneLockoutLock) {
            val prev = carConnectionType
            carConnectionType = type
            if (prev == type) {
                if (carConnectionTypeSinceMs < 0L)
                    carConnectionTypeSinceMs =
                        android.os.SystemClock.elapsedRealtime()
                return
            }
            carConnectionTypeSinceMs =
                android.os.SystemClock.elapsedRealtime()
            val wasAa = AaQualityPolicy.aaConnected(prev)
            val isAa = AaQualityPolicy.aaConnected(type)
            var dropped = "none"
            if (wasAa != isAa) {
                // Connect: fresh >5 required after it.
                // Disconnect: unlock now, leaked session or not.
                val now = android.os.SystemClock.elapsedRealtime()
                fun desc(name: String, r: SpeedReading?) =
                    r?.let { "$name=${"%.3f".format(
                        java.util.Locale.US,
                        it.speedMs * Units.MS_TO_MPH)}mph" +
                        " ageMs=${now - it.monoAtMs}" }
                dropped = listOfNotNull(
                    desc("packet", packetLockoutSpeed),
                    desc("phone", phoneLockoutSpeed))
                    .joinToString(",").ifEmpty { "none" }
                packetLockoutSpeed = null
                phoneLockoutSpeed = null
                phoneLockoutCoordinator.reset()
            }
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "AA connection type $prev -> $type aa=$isAa " +
                    "sessionCount=${carSessionCount.get()} " +
                    "bluetooth=${BleBridgeClient.isSharedClientConnected()} " +
                    "commaState=${deviceState ?: "none"} " +
                    "droppedSpeeds=$dropped")
        }
        refreshPhoneLockout()
        notifyChanged()
    }
    fun carSessionStarted() {
        val count: Int
        // Bluetooth/AA connect alone must NEVER lock the
        // phone (Paramesh, 2026-12-17: lockout appeared on
        // Bluetooth connect at speed 0). On the FIRST session
        // drop every speed reading taken before it: lockout
        // requires a FRESH >5 mph reading after AA connect.
        // Overlapping sessions (count>1) keep live speeds so
        // a mid-drive reconnect cannot drop an active lock.
        synchronized(phoneLockoutLock) {
            count = carSessionCount.incrementAndGet()
            if (count == 1) {
                packetLockoutSpeed = null
                phoneLockoutSpeed = null
                phoneLockoutCoordinator.reset()
            }
        }
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "AA session started count=$count " +
                "lockoutSpeedsCleared=${count == 1}")
        refreshPhoneLockout()
        notifyChanged()
    }
    fun carSessionEnded() {
        val count = synchronized(phoneLockoutLock) {
            carSessionCount.updateAndGet { maxOf(0, it - 1) }
        }
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "AA session ended count=$count")
        // AA disconnect unlocks immediately + journals it, even
        // if the phone UI is not currently polling.
        if (count <= 0) reprobeCarConnection("session-ended")
        refreshPhoneLockout()
        notifyChanged()
    }

    /**
     * Phone Driving-mode lockout: only Android Auto connected
     * AND fresh speed strictly over 5 mph (Paramesh,
     * 2026-12-17). Shared coordinator adds lock-side
     * hysteresis; unlock at <=5 mph / AA disconnect is
     * immediate. Evaluated from every speed writer and the
     * AA ticker, so it stays current (and journals AA+speed
     * transitions once) even with the phone UI stopped.
     */
    private val phoneLockoutCoordinator = PhoneLockoutCoordinator()
    @Volatile private var packetLockoutSpeed: SpeedReading? = null
    @Volatile private var phoneLockoutSpeed: SpeedReading? = null

    /**
     * Phone fix that actually carries speed. Network-provider
     * and coarse fixes are rejected: a cell/Wi-Fi 0 mph must
     * not unlock at highway speed (review r4). Timestamp is
     * the fix's own monotonic time, not receipt time.
     */
    fun notePhoneSpeed(loc: android.location.Location) {
        val speedMs = if (loc.hasSpeed()) loc.speed.toDouble() else 0.0
        val hasSpeedAcc = android.os.Build.VERSION.SDK_INT >= 26 &&
            loc.hasSpeedAccuracy()
        if (!AaQualityPolicy.isAcceptablePhoneSpeedFix(
                provider = loc.provider,
                hasSpeed = loc.hasSpeed(), speedMs = speedMs,
                hasAccuracy = loc.hasAccuracy(),
                accuracyM = if (loc.hasAccuracy()) loc.accuracy else 0f,
                hasSpeedAccuracy = hasSpeedAcc,
                speedAccuracyMs = if (hasSpeedAcc)
                    loc.speedAccuracyMetersPerSecond else 0f)) return
        val monoAtMs = (loc.elapsedRealtimeNanos / 1_000_000L)
            .takeIf { it > 0L }
            ?: android.os.SystemClock.elapsedRealtime()
        synchronized(phoneLockoutLock) {
            val cur = phoneLockoutSpeed
            if (cur != null && monoAtMs < cur.monoAtMs) return
            phoneLockoutSpeed = SpeedReading(speedMs, monoAtMs)
        }
        refreshPhoneLockout()
    }

    /** Simulation stop: simulated speed must not keep lock. */
    fun resetPhoneLockoutSpeeds() {
        synchronized(phoneLockoutLock) {
            packetLockoutSpeed = null
            phoneLockoutSpeed = null
        }
        refreshPhoneLockout()
    }
    private val phoneLockoutLock = Any()

    fun refreshPhoneLockout(): Boolean =
        phoneLockoutSnapshot().locked

    /** Atomic deciding-input snapshot for overlay + journal:
     *  locked/reason/debug always from the same evaluation. */
    fun phoneLockoutSnapshot(): PhoneLockoutCoordinator.Result {
        val version = appVersion() // IPC outside the lock
        val result: PhoneLockoutCoordinator.Result
        synchronized(phoneLockoutLock) {
            // Capture stamp ONCE, before clock: two volatile
            // reads could pair old "parked" with fresh stamp.
            val stamp = deviceStateStamp
            val nowMonoMs = monoNowMs()
            result = phoneLockoutCoordinator.update(
                PhoneLockoutCoordinator.Sample(
                    carSessionActive = carAppOpen,
                    packet = packetLockoutSpeed,
                    phone = phoneLockoutSpeed,
                    commaState = stamp.state,
                    aaConnectionType = carConnectionType,
                    sessionCount = carForegroundCount.get(),
                    bluetoothConnected =
                        BleBridgeClient.isSharedClientConnected(),
                    aaTypeAgeMs = carConnectionTypeSinceMs
                        .takeIf { it >= 0L }
                        ?.let { nowMonoMs - it } ?: -1L,
                    appVersion = version,
                    commaStateAgeMs = stamp.monoAtMs
                        .takeIf { it >= 0L }
                        ?.let { (nowMonoMs - it)
                            .coerceAtLeast(0L) } ?: -1L
                ),
                nowMonoMs = nowMonoMs
            )
            // Journal inside lock: transition lines never
            // invert/double-fire. Guarded: a journal failure
            // must not strand gate vs overlay (review r3 F2).
            try {
                result.journalLine?.let {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV, it)
                }
            } catch (_: Exception) {}
        }
        if (result.journalLine != null) notifyChanged()
        return result
    }

    fun phoneLockoutActive(): Boolean = refreshPhoneLockout()

    /**
     * Fresh real comma speed exists (AA phone-GPS gating).
     * Own 6 s window, NOT the 3 s lockout window: parked SG
     * polls every 5 s, and reusing 3 s churned phone-GPS
     * subscribe/unsubscribe every cycle (review r1).
     */
    fun hasFreshCommaSpeed(): Boolean {
        val reading = packetLockoutSpeed ?: return false
        val age = android.os.SystemClock.elapsedRealtime() -
            reading.monoAtMs
        // Parked polls are 5 s (6 s window, no churn); driving
        // polls ~1 s, so use the 3 s lockout window there or
        // phone GPS stays unsubscribed through a stall (r2).
        val windowMs = if (reading.speedMs >
            AaQualityPolicy.LOCKOUT_SPEED_MS) {
            PhoneLockoutCoordinator.SPEED_FRESH_MS
        } else 6_000L
        return age in 0 until windowMs
    }

    @Volatile
    var appContext: android.content.Context? = null


    @Volatile
    private var activeDestinationBacking: NavDestination? = null

    /**
     * The live trip destination. Persisted on every change
     * ([ActiveTripStore]) so reopening the app — phone or Android
     * Auto, same process or after a restart — restores the
     * navigation screen instead of idle search while navigation
     * is running (Param, 2026-12-12). Cleared with the trip.
     */
    var activeDestination: NavDestination?
        get() = activeDestinationBacking
        set(value) {
            val previous = activeDestinationBacking
            activeDestinationBacking = value
            if (value != null && previous?.isSameAs(value) != true) {
                // Every nav start journaled, incl. direct
                // assignments (shared/multi-stop/adoption).
                synchronized(externalGateLock) {
                    externalCommaGate.onLocalDestinationStarted() }
                noteNavigationStart(when {
                    value.commaLabel == "home" -> NavStartSource.PHONE_HOME
                    value.commaLabel == "work" -> NavStartSource.PHONE_WORK
                    value.commaId != null -> NavStartSource.PHONE_FAVORITE
                    value.source == "simulation" -> NavStartSource.SIMULATION
                    value.source == "comma" -> NavStartSource.COMMA_SNAPSHOT
                    else -> NavStartSource.UNKNOWN
                }, value)
            }
            val ctx = appContext ?: return
            when {
                value == null -> ActiveTripStore.clear(ctx)
                // Simulation assigns a fake destination; persisting
                // it resurrects "Warehouse Store" as a real trip
                // after a kill during simulation (review HIGH).
                SimulationEngine.isSimulating || value.source == "simulation" -> Unit
                previous?.isSameAs(value) != true ->
                    ActiveTripStore.save(ctx, value, isPhoneOnlyNav)
            }
        }

    /**
     * Restore a persisted trip after a process restart. Returns
     * true when a destination was restored. Safe to call from
     * every entry point (Application, phone, car): a live trip or
     * a user-ended trip is never overwritten, and a stale record
     * is dropped.
     */
    fun restoreActiveDestination(context: android.content.Context): Boolean {
        if (appContext == null) appContext = context.applicationContext
        CommaLocationStore.load(context)
        val record = ActiveTripStore.load(context)
        if (!ActiveTripStore.shouldRestore(
                record, System.currentTimeMillis(),
                hasActiveDestination = activeDestinationBacking != null,
                clearedByUser = navClearedByUser
            )
        ) {
            if (record != null && activeDestinationBacking == null) {
                ActiveTripStore.clear(context)
            }
            return false
        }
        // Backing field directly: restoring must not refresh the
        // record's age, or a stale trip would live forever.
        activeDestinationBacking = record!!.destination
        // Backing directly: the setter would re-save and refresh age.
        isPhoneOnlyNavBacking = record.isPhoneOnlyNav
        if (activeTurnCue == null) {
            activeTurnCue = "Head toward ${record.destination.name}"
        }
        synchronized(externalGateLock) {
            externalCommaGate.onLocalDestinationStarted() }
        noteNavigationStart(NavStartSource.RESTORE, record.destination)
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "AA/app open: restored navigation to ${record.destination.name}"
        )
        notifyChanged()
        return true
    }

    @Volatile
    var destinationSelectedAtMs: Long = 0L

    /**
     * How long a selected destination counts as "pending" after the
     * last send activity (Addendum 155: widened from 15 s — the
     * timestamp is refreshed by selection, by every successful send
     * and by every offline-queue flush attempt, so the window
     * measures time since the last try, not since the tap; the
     * validated flicker had sends failing for ~6 minutes).
     */
    const val DESTINATION_PENDING_GRACE_MS = 60_000L

    fun isDestinationPendingGrace(): Boolean {
        val elapsed = System.currentTimeMillis() - destinationSelectedAtMs
        return activeDestination != null && elapsed in 0..DESTINATION_PENDING_GRACE_MS
    }

    /**
     * True once a snapshot (or a telemetry packet built from one)
     * has carried the current [activeDestination] — the comma
     * provably registered it (Addendum 155). Reset whenever a new
     * destination is selected and whenever the destination clears.
     */
    @Volatile
    var destinationSnapshotConfirmed: Boolean = false

    /**
     * Bare destination-less snapshot observations in a row since
     * the last observation that carried a destination (Addendum
     * 155 hysteresis; see [DestinationClearGuard]).
     */
    @Volatile
    var consecutiveEmptyDestinationSnapshots: Int = 0

    /**
     * I-68: host parked our navigation claim (another app owns
     * turn-by-turn). Lives here, not on NavScreen, so a recreated
     * screen cannot re-claim navigation it was ordered to release.
     */
    @Volatile
    var hostParkedNavigation: Boolean = false

    /** Bumped by every destination selection/adoption. A background
     *  comma clear captured at cancel time is skipped if this moved
     *  (new trip selected) — ABA guard for end-state settle. */
    private val destinationGenerationCounter =
        java.util.concurrent.atomic.AtomicLong(0L)
    val destinationGeneration: Long
        get() = destinationGenerationCounter.get()

    private val backgroundClearLock = Any()
    @Volatile private var backgroundClearLatch:
        java.util.concurrent.CountDownLatch? = null

    /** Arm the background-clear gate BEFORE local teardown/advance so
     *  a next-stop/new-destination send waits for (or skips) the
     *  unscoped comma clear instead of racing it. Returns the
     *  generation the clear belongs to. */
    fun beginBackgroundCommaClear():
        Pair<Long, java.util.concurrent.CountDownLatch> {
        val latch = java.util.concurrent.CountDownLatch(1)
        synchronized(backgroundClearLock) {
            backgroundClearLatch = latch
        }
        return destinationGeneration to latch
    }

    fun finishBackgroundCommaClear(
        latch: java.util.concurrent.CountDownLatch
    ) {
        synchronized(backgroundClearLock) {
            // Only the owning clear releases its gate; a stale
            // clear finishing late must not release a newer one.
            if (backgroundClearLatch === latch) {
                backgroundClearLatch = null
            }
            latch.countDown()
        }
    }

    /** Destination sends (already on background threads) wait here
     *  for an in-flight background clear, bounded so a hung clear
     *  cannot strand a new trip forever. */
    fun awaitBackgroundCommaClear() {
        val latch = backgroundClearLatch ?: return
        if (Thread.currentThread().name == "comma-background-clear") return
        val mainLooper = android.os.Looper.getMainLooper()
        if (mainLooper != null &&
            android.os.Looper.myLooper() === mainLooper) return
        val done = try {
            latch.await(20, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (!done) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "background comma clear still in flight after 20s; " +
                "destination send proceeding")
        }
    }

    /** Single thread serializes background comma clears so two
     *  cancels cannot overlap on the wire. */
    private val backgroundClearExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "comma-background-clear").apply { isDaemon = true }
        }

    fun executeBackgroundCommaClear(
        latch: java.util.concurrent.CountDownLatch,
        block: () -> Unit
    ) {
        backgroundClearExecutor.execute {
            try { block() } finally { finishBackgroundCommaClear(latch) }
        }
    }

    /** ABA-guarded settle of a background clear. Returns true
     *  when failure toast should show. Adoption of the cancelled
     *  destination is already blocked by the end-route latch
     *  armed in clear() (navClearedByUser). */
    fun settleBackgroundClear(generation: Long, confirmed: Boolean): Boolean {
        if (destinationGeneration != generation ||
            activeDestination != null) return false
        if (confirmed) {
            noteEndRouteActionConfirmed()
            return false
        }
        if (endRouteState == EndRouteConfidence.State.ENDING) {
            noteEndRouteFailed()
            return true
        }
        return false
    }


    enum class NavStartSource(val tag: String) {
        PHONE_SEARCH("phone-search"), PHONE_HOME("phone-home"),
        PHONE_WORK("phone-work"), PHONE_FAVORITE("phone-favorite"),
        PHONE_PIN("phone-pin"), PHONE_SHARED("phone-shared"),
        NOTIFICATION_CONFIRMED("notification-confirmed"),
        CAR_SEARCH("car-search"), CAR_HOME("car-home"),
        CAR_WORK("car-work"), CAR_FAVORITE("car-favorite"),
        COMMA_EXTERNAL_CONFIRMED("comma-external-confirmed"),
        COMMA_SNAPSHOT("comma-snapshot"), RESTORE("restore"),
        QUEUE_RESTORE("queue-restore"), MULTI_STOP("multi-stop"),
        SIMULATION("simulation"), UNKNOWN("unknown")
    }
    private val navStartLock = Any()
    @Volatile private var lastJournaledStartKey: String? = null
    @Volatile private var lastJournaledStartAtMs: Long = 0L

    /** Destination source journal at every nav start (bug 128). */
    fun noteNavigationStart(source: NavStartSource, destName: String,
        providerSource: String = "") {
        val clean = destName.ifBlank { "(unnamed)" }
        val key = "$clean|$connectionMode"
        val now = monoNowMs()
        synchronized(navStartLock) {
            if (key == lastJournaledStartKey &&
                now - lastJournaledStartAtMs < 3_000L) return
            lastJournaledStartKey = key
            lastJournaledStartAtMs = now
        }
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "nav start: source=${source.tag} name=\"$clean\" " +
            "provider=${providerSource.ifBlank { "-" }} mode=$connectionMode")
    }
    fun noteNavigationStart(source: NavStartSource, dest: NavDestination) =
        noteNavigationStart(source, dest.name, dest.source)

    private val externalGateLock = Any()
    private val externalCommaGate = ExternalCommaDestinationGate()

    fun commaConnectDisplayDecision(
        snap: AthenaNavSyncPolicy.Snapshot = AthenaNavSync.snapshot
    ): CommaConnectDisplayPolicy.Decision {
        val confirmed = synchronized(externalGateLock) {
            externalCommaGate.isConfirmed(snap) }
        return CommaConnectDisplayPolicy.decide(connectionMode, snap,
            activeDestination != null, athenaPresent,
            externalConfirmed = confirmed)
    }
    fun pendingExternalCommaOffer(): ExternalCommaDestinationGate.Offer? =
        if (!commaConnectMode || activeDestination != null) null
        else synchronized(externalGateLock) { externalCommaGate.pendingOffer }
    fun confirmExternalCommaDestination(sig: Int): Boolean {
        val snap = AthenaNavSync.snapshot
        val ok = synchronized(externalGateLock) {
            externalCommaGate.confirm(sig, snap.routeCoordinates.lastOrNull()) }
        if (ok) {
            synchronized(stateLock) { clearEndRouteLatch() }
            noteNewDestination()
            noteNavigationStart(NavStartSource.COMMA_EXTERNAL_CONFIRMED,
                snap.maneuverSecondaryText.ifBlank {
                    snap.maneuverText.ifBlank { "Comma destination" } },
                providerSource = "athena")
            setCommaConnectDisplay(snap)
            activeTurnCue = snap.cue(null)
            notifyChanged()
        }
        return ok
    }
    fun dismissExternalCommaDestination(sig: Int) {
        val snap = AthenaNavSync.snapshot
        synchronized(externalGateLock) {
            externalCommaGate.dismiss(sig, snap.distanceRemainingM) }
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "comma external dest: dismissed (Not now) sig=$sig")
        setCommaConnectDisplay(snap); notifyChanged()
    }
    fun beginClearExternalCommaDestination(sig: Int) {
        val snap = AthenaNavSync.snapshot
        synchronized(externalGateLock) {
            externalCommaGate.beginClear(sig, snap.distanceRemainingM) }
        setCommaConnectDisplay(snap); notifyChanged()
    }
    fun finishClearExternalCommaDestination(
        sig: Int, ok: Boolean, reason: String) {
        synchronized(externalGateLock) {
            externalCommaGate.finishClear(sig, ok) }
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "comma external dest: clear " +
            (if (ok) "ok" else "failed ($reason)") + " sig=$sig")
        notifyChanged()
    }
    fun hasConfirmedExternalCommaDestination(): Boolean =
        commaConnectMode && activeDestination == null &&
            commaConnectDisplayDecision().showBanner

    /** Shared external clear phone+car (review r1). */
    fun clearExternalCommaDestinationAsync(
        sig: Int, context: android.content.Context,
        onDone: (Boolean, String) -> Unit) {
        beginClearExternalCommaDestination(sig)
        val appCtx = context.applicationContext
        val (_, latch) = beginBackgroundCommaClear()
        executeBackgroundCommaClear(latch) {
            val res = try {
                AthenaNavSender.clear(appCtx)
            } catch (e: Exception) {
                AthenaNavClient.Result(false,
                    AthenaNavClient.METHOD_CLEAR, null,
                    e.javaClass.simpleName, 0L)
            }
            finishClearExternalCommaDestination(
                sig, res.ok, res.userMessage)
            onDone(res.ok, res.userMessage)
        }
    }

    /** ETA X / end route with no local destination but external
     *  comma routing: signature to clear, else null (bug 128). */
    fun externalCommaSignatureToClear(): Int? {
        if (!commaConnectMode || activeDestination != null) return null
        val snap = AthenaNavSync.snapshot
        if (snap.phase != AthenaNavSyncPolicy.Phase.ROUTING) return null
        return synchronized(externalGateLock) {
            externalCommaGate.effectiveSignature(snap) }
    }

    fun markDestinationSelected(dest: NavDestination,
        source: NavStartSource = NavStartSource.UNKNOWN) {
        destinationGenerationCounter.incrementAndGet()
        // Multi-stop queue lifetime (r4 HIGH): every destination
        // start clears a leftover waypoint queue unless it is the
        // multi-stop trip's own armed stop (WaypointQueue gate).
        // This is the funnel for phone/car search picks, Home/Work
        // and external intents; MainActivity's apply paths gate too.
        appContext?.let { WaypointQueue.onDestinationStart(it, dest.name) }
        hostParkedNavigation = false
        synchronized(externalGateLock) {
            externalCommaGate.onLocalDestinationStarted() }
        val inferred = if (source != NavStartSource.UNKNOWN) source
            else when {
                dest.commaLabel == "home" -> NavStartSource.PHONE_HOME
                dest.commaLabel == "work" -> NavStartSource.PHONE_WORK
                dest.commaId != null -> NavStartSource.PHONE_FAVORITE
                dest.source == "simulation" -> NavStartSource.SIMULATION
                else -> NavStartSource.PHONE_SEARCH
            }
        noteNavigationStart(inferred, dest)
        activeDestination = dest
        destinationSelectedAtMs = System.currentTimeMillis()
        destinationSnapshotConfirmed = false
        consecutiveEmptyDestinationSnapshots = 0
        synchronized(stateLock) { clearEndRouteLatch() }
        // A fresh selection supersedes any prior end state
        // (agy round-8 F1) — Android Auto starts trips here,
        // and they previously bypassed the reset entirely.
        noteNewDestination()
        // Addendum 162: a phone route fetched for a DIFFERENT
        // destination must never guide a new trip.
        if (phoneRouteDestination?.isSameAs(dest) != true) clearPhoneRoute()
        if (phoneTripDestination?.isSameAs(dest) != true) {
            phoneTripDestination = null
        }
        resetRouteSyncState()
    }

    /**
     * A snapshot carried the current destination: the comma has
     * registered it. Marks the destination snapshot-confirmed and
     * breaks any run of bare destination-less observations.
     */
    fun noteDestinationConfirmedBySnapshot() {
        synchronized(stateLock) {
            destinationSnapshotConfirmed = true
            consecutiveEmptyDestinationSnapshots = 0
            // Comma confirmed/adopted the trip: it is no longer
            // phone-only, so its arrived/cancelled snapshots must
            // be honoured again (review H3).
            if (isConnected) isPhoneOnlyNav = false
            // I-14: a confirmed destination breaks any bare-empty
            // run — the dedupe replay must not resurrect it.
            lastEndEvalDestKey = null
            lastEndEvalDecision = null
        }
    }

    /**
     * Send activity for [dest] — a successful send or an offline
     * queue flush attempt (Addendum 155): refreshes the pending
     * timestamp so the grace window runs from the last send effort.
     * Only the displayed or queued destination's own activity
     * counts; a send for some other place must not extend this
     * destination's window.
     */
    fun refreshDestinationPending(dest: NavDestination) {
        if (activeDestination?.isSameAs(dest) == true ||
            queuedDestination?.isSameAs(dest) == true
        ) {
            destinationSelectedAtMs = System.currentTimeMillis()
        }
    }

    /** The displayed destination is the one waiting in the offline queue. */
    fun isActiveDestinationQueued(): Boolean {
        val active = activeDestination ?: return false
        return queuedDestination?.isSameAs(active) == true
    }

    /**
     * THE destination-clear decision (Addendum 155), shared by
     * every snapshot writer so the paths cannot drift: CommaClient's
     * poll publish, NavigationManager's snapshot application and
     * MainActivity's telemetry-packet handler all ask here whether
     * an observation that carries no destination may clear the
     * displayed destination. [explicitEnded] is the observation's
     * own ended status ([SgSnapshot.ENDED_STATUSES]); a bare
     * destination-less observation passes false.
     *
     * Side effects: a bare observation against a displayed
     * destination extends the consecutive-empty run; a CLEAR
     * verdict resets the confirmation state (the destination is
     * about to be cleared by the caller).
     */
    // I-14 dedupe state: the same snapshot reaches this guard
    // through up to three writers (CommaClient poll publish,
    // NavigationManager snapshot application, MainActivity packet
    // handler) within milliseconds of each other. Counting each
    // writer's call as a separate bare-empty observation cleared
    // destinations after ~1-2 real snapshots instead of the
    // guard's intended EMPTY_SNAPSHOTS_TO_CLEAR. Identical bare
    // evaluations for the same destination inside
    // [END_EVAL_DEDUPE_MS] (well under the 1 s poll cadence, so
    // genuinely distinct polls still each count) replay the
    // previous decision without extending the run.
    @Volatile
    private var lastEndEvalAtMs: Long = 0L

    @Volatile
    private var lastEndEvalDestKey: String? = null

    @Volatile
    private var lastEndEvalDecision: DestinationClearGuard.Decision? = null

    private const val END_EVAL_DEDUPE_MS = 400L

    fun evaluateDestinationEnd(explicitEnded: Boolean): DestinationClearGuard.Decision =
        synchronized(stateLock) { evaluateDestinationEndLocked(explicitEnded) }

    private fun evaluateDestinationEndLocked(explicitEnded: Boolean): DestinationClearGuard.Decision {
        val destKey = activeDestination?.let {
            "${it.name}|${it.latitude}|${it.longitude}"
        }
        // Monotonic: a wall-clock step must not freeze dedupe.
        val nowMs = System.nanoTime() / 1_000_000L
        if (!explicitEnded && destKey != null &&
            destKey == lastEndEvalDestKey &&
            nowMs - lastEndEvalAtMs < END_EVAL_DEDUPE_MS
        ) {
            lastEndEvalDecision?.let { return it }
        }
        if (!explicitEnded && activeDestination != null) {
            consecutiveEmptyDestinationSnapshots++
        }
        val decision = DestinationClearGuard.decide(
            hasActiveDestination = activeDestination != null,
            confirmedBySnapshot = destinationSnapshotConfirmed,
            isQueued = isActiveDestinationQueued(),
            explicitEnded = explicitEnded,
            consecutiveEmptySnapshots = consecutiveEmptyDestinationSnapshots,
            inPendingGrace = isDestinationPendingGrace(),
            isPhoneOnly = isPhoneOnlyNav
        )
        if (decision == DestinationClearGuard.Decision.CLEAR) {
            destinationSnapshotConfirmed = false
            consecutiveEmptyDestinationSnapshots = 0
            lastEndEvalDestKey = null
            lastEndEvalDecision = null
        } else if (!explicitEnded && destKey != null) {
            lastEndEvalAtMs = nowMs
            lastEndEvalDestKey = destKey
            lastEndEvalDecision = decision
        }
        return decision
    }

    /**
     * I-14: THE shared route-end display cleanup. The poll writer
     * (CommaClient.applyPublishedRouteEnd) and the snapshot writer
     * (NavigationManager.applySnapshotRouteEnd) each cleared a
     * divergent subset — route signals/stops survived one path,
     * the street/limit-series the other — so what lingered on
     * screen depended on which writer saw the end first. Both now
     * call this; writer-specific state (user-clear latch,
     * sgRoutePublished, refresh-loop stop) stays with the writer.
     * Returns true when anything actually changed.
     */
    fun clearEndedTripDisplayState(): Boolean = synchronized(stateLock) {
        var changed = false
        if (activeRoutes.isNotEmpty()) {
            activeRoutes = emptyList()
            changed = true
        }
        if (selectedRouteId != 0) {
            selectedRouteId = 0
            changed = true
        }
        if (currentStreet != null) {
            currentStreet = null
            changed = true
        }
        if (activeTurnCue != null) {
            activeTurnCue = null
            changed = true
        }
        if (routeLimitSeries != null) {
            routeLimitSeries = null
            lastJournaledNoLimitKey = null
            changed = true
        }
        if (routeSignals.isNotEmpty()) {
            routeSignals = emptyList()
            changed = true
        }
        if (routeStops.isNotEmpty()) {
            routeStops = emptyList()
            changed = true
        }
        changed
    }

    // ---- Trip tracking for the arrival card (Feature 2) ----
    // Set when the comma CONFIRMS a destination (NavigationManager's
    // lastConfirmedDest sites). Totals start unknown (0) and are filled from
    // the comma's selected-route totals when a snapshot provides them; a
    // total the device never provides stays 0 and renders as "—".

    @Volatile
    var tripDestinationName: String? = null

    @Volatile
    var tripStartedAtMs: Long = 0L

    @Volatile
    var tripDurationMin: Int = 0

    @Volatile
    var tripDistanceMiles: Double = 0.0

    /** A completed arrival waiting to be shown by the phone UI (consume-once). */
    @Volatile
    var pendingArrival: ArrivalSummary? = null

    // Arrival sequence for the multi-stop advance claim (r4 HIGH):
    // pendingArrival is consume-once by the phone UI, which nulls
    // it BEFORE claiming — gating the claim on pendingArrival made
    // phone advance always fail. The claim keys on this sequence
    // instead, independent of who consumed the card.
    @Volatile private var arrivalSeq: Long = 0L
    @Volatile private var claimedArrivalSeq: Long = 0L

    /** Exactly one surface advances the multi-stop queue per arrival. */
    @Synchronized fun claimWaypointAdvance(): Boolean {
        if (arrivalSeq == 0L || arrivalSeq == claimedArrivalSeq) return false
        claimedArrivalSeq = arrivalSeq
        return true
    }

    /** Cheap O(1) gate for the AA 1s ticker: no prefs decode when
     *  no arrival is waiting to advance (r4 medium). */
    fun hasUnclaimedArrival(): Boolean =
        arrivalSeq != 0L && arrivalSeq != claimedArrivalSeq

    /** The claiming surface could not start the next stop (e.g. AA
     *  could not resolve a coordinate-less stop): hand the claim
     *  back so the other surface / a later retry can advance. */
    @Synchronized fun releaseWaypointAdvanceClaim() {
        if (arrivalSeq > 0L && claimedArrivalSeq == arrivalSeq) {
            claimedArrivalSeq = arrivalSeq - 1
        }
    }

    /**
     * The most recent arrival, retained after [pendingArrival] is
     * consumed so a display that was not focused at the moment of
     * arrival (e.g. the Android Auto surface) can still show the
     * arrival card briefly.
     */
    @Volatile
    var lastArrival: ArrivalSummary? = null

    @Volatile
    var lastArrivalAtMs: Long = 0L

    /**
     * The destination of the most recent arrival, with coordinates —
     * what [ArrivedResendGuard] compares a new send against so the
     * same place is not re-sent while the user is still there
     * (Param, 2026-12-05). Captured in [noteCommaArrival] before the
     * trip state clears; superseded (cleared) by [markTripStarted].
     */
    @Volatile
    var lastArrivedDestination: NavDestination? = null

    /**
     * End Route confidence (backlog #3): the comma-confirmed state of
     * the route the user just ended — what the nav header shows
     * (Ending… / Route ended ✓ / Comma still navigating) instead of
     * going silently blank. Same retained pattern as lastArrival /
     * lastDriveSummary: the phone consumes nothing; both displays read
     * these fields and the pure EndRouteConfidence rules decide what
     * shows. A live destination always wins over a stale end state
     * (see EndRouteConfidence.isVisible).
     */
    @Volatile
    var endRouteState: EndRouteConfidence.State = EndRouteConfidence.State.IDLE

    /** Destination name the current end state is about; null when idle. */
    @Volatile
    var endRouteDestName: String? = null

    /** When the current end state was entered (action confirmation for ENDED). */
    @Volatile
    var endRouteAtMs: Long = 0L

    /**
     * Whether the in-flight end attempt began as a STUCK retry.
     * Recorded at start because the attempt overwrites the state
     * with ENDING; a failed retry must land back on STUCK (agy
     * review, 2026-12-05).
     */
    @Volatile
    var endAttemptWasStuckRetry: Boolean = false

    /**
     * A route was ended LOCALLY while the comma was unreachable
     * (agy round-7 F1): no comma-confirmed end state exists, so
     * the reconnect STUCK check is armed — if a live packet or
     * snapshot still carries the cleared destination, the end
     * demonstrably never happened on the device. Call AFTER
     * clear() so clearedDestination holds the ended trip.
     */
    @Volatile
    var localEndAwaitingReconnect: Boolean = false
        private set

    fun noteLocalEndAwaitingReconnect() {
        localEndAwaitingReconnect = true
        // Unconditional (agy round-8 F1): clear() has just stored
        // the trip being ended — a previous trip's end-state
        // residue (a stale name, an ENDED state that never
        // reset) must not leak into this trip's STUCK check.
        // Exception (agy round-9 NEW-1): on a STUCK retry the
        // cleared record can already be null while the name
        // lives only in endRouteDestName — overwriting it with
        // null would disarm the very escalation being armed.
        val prevState = endRouteState
        endRouteDestName = clearedDestination?.name
            ?: endRouteDestName.takeIf {
                prevState == EndRouteConfidence.State.STUCK
            }
        if (endRouteState != EndRouteConfidence.State.IDLE) {
            endRouteState = EndRouteConfidence.State.IDLE
            endRouteAtMs = 0L
            endAttemptWasStuckRetry = false
            notifyChanged()
        }
    }

    /** The user tapped End Route; the clear action is in flight. */
    fun noteEndRouteStarted(destName: String?) {
        endAttemptWasStuckRetry =
            endRouteState == EndRouteConfidence.State.STUCK
        endRouteState = EndRouteConfidence.onEndRequested()
        endRouteDestName = destName
        endRouteAtMs = System.currentTimeMillis()
        notifyChanged()
    }

    /** The comma confirmed the clear action; the route is ended. */
    fun noteEndRouteActionConfirmed() {
        endAttemptWasStuckRetry = false
        endRouteState = EndRouteConfidence.onActionConfirmed(endRouteState)
        endRouteAtMs = System.currentTimeMillis()
        notifyChanged()
    }

    /** The clear action failed: the route is still live, so the header goes back to normal navigation. */
    fun noteEndRouteFailed() {
        val next = EndRouteConfidence.onEndFailed(
            endRouteState, endAttemptWasStuckRetry
        )
        endAttemptWasStuckRetry = false
        if (next != endRouteState) {
            endRouteState = next
            notifyChanged()
        }
    }

    /**
     * A snapshot with no destination confirms the end (also resolves
     * STUCK when the device finally lets go). No-op in any other state.
     */
    fun noteEndRouteSnapshotConfirmed(destinationAbsent: Boolean) {
        // Tracker idea #5: the observed gap is what proves a
        // later same-destination route is genuinely new, so
        // the adoption latch may release for it immediately
        // (see EndRouteFlow.latchRelease). The latch itself
        // stays set until such a candidate actually appears:
        // releasing here would also drop the STUCK bookkeeping
        // this same snapshot is resolving. An ended STATUS
        // still carrying a destination record is not a gap:
        // the comma may simply not have dropped it yet, and
        // treating it as one would resurrect the ended route
        // when the status clears (agy review, 2026-12-13).
        // Only an armed latch may learn from the gap (agy
        // review round 2, 2026-12-13): a normal trip end or
        // idle empty snapshot while unlatched must not prime
        // a future latch, or ending the NEXT trip would
        // release instantly and resurrect it. The poll keeps
        // running while latched, so a real gap is observed
        // again under the latch.
        // Read/clear of the local-end flag and the gap
        // record are one atomic step (agy review round 2,
        // GeminiMax): a concurrent adoption between them
        // must not let this snapshot prime the new trip.
        // A destination-less snapshot also resolves an armed
        // local end: the device let the destination go.
        synchronized(stateLock) {
            localEndAwaitingReconnect = false
            if (destinationAbsent && navClearedByUser) {
                endConfirmedByComma = true
            }
        }
        val next = EndRouteConfidence.onSnapshotNoDestination(endRouteState)
        if (next != endRouteState) {
            endRouteState = next
            endRouteAtMs = System.currentTimeMillis()
            notifyChanged()
        }
    }

    /**
     * A packet/snapshot still carrying a destination the user ended.
     * Only the destination this end state is about can prove the end
     * didn't stick — any other destination is a new trip (the adoption
     * paths reset the state via [noteNewDestination] instead).
     */
    fun noteEndRouteSnapshotStillHasDestination(
        candidate: NavDestination?,
        stampObservation: Boolean = true
    ) {
        if (candidate == null) return
        // Tracker idea #5: continuous observation of the ended
        // destination is the stuck-route signature — it keeps
        // the adoption latch's time box from expiring under a
        // route the user cancelled (EndRouteFlow.latchRelease).
        // Match and stamp are atomic under the latch lock
        // (agy review round 2, 2026-12-13): a concurrent
        // release must not leave a stamp on an unlatched
        // state. Callers that just ran the latch decision
        // already stamped this observation; they pass false.
        val matches = synchronized(stateLock) {
            val matched = navClearedByUser &&
                isSameAsEndedDestination(candidate)
            if (matched && stampObservation) {
                lastEndedDestSeenAtMs = latchClockMs()
            }
            matched
        }
        if (!matches) return
        // Armed by a LOCAL (disconnected) end (agy round-7 F1):
        // there is no ENDED state to escalate from — the comma
        // still holding the destination after reconnect IS the
        // stuck proof, so go straight to STUCK.
        if (localEndAwaitingReconnect &&
            endRouteState == EndRouteConfidence.State.IDLE &&
            candidate != null
        ) {
            localEndAwaitingReconnect = false
            endRouteState = EndRouteConfidence.State.STUCK
            if (endRouteDestName == null) {
                endRouteDestName = clearedDestination?.name ?: candidate.name
            }
            endRouteAtMs = System.currentTimeMillis()
            notifyChanged()
            return
        }
        val next = EndRouteConfidence.onSnapshotStillHasDestination(
            endRouteState, endRouteAtMs, System.currentTimeMillis()
        )
        if (next != endRouteState) {
            endRouteState = next
            notifyChanged()
        }
    }

    /** A destination the app accepts supersedes any end state. */
    fun noteNewDestination() {
        destinationGenerationCounter.incrementAndGet()
        // Tracker idea #5 (agy review round 2, 2026-12-13): a
        // comma-started trip reaches here without
        // markDestinationSelected, so this is the reset that
        // stops a previous trip's observed gap from priming
        // this trip's end latch.
        synchronized(stateLock) {
            endConfirmedByComma = false
            localEndAwaitingReconnect = false
        }
        // Unconditional (agy round-8 F1): any residue from a
        // previous trip's end — state, name, timestamp, an armed
        // local-end check — dies with the new destination,
        // whatever state the machine happened to be left in.
        endRouteState = EndRouteConfidence.onNewDestination()
        endRouteDestName = null
        endRouteAtMs = 0L
        endAttemptWasStuckRetry = false
    }

    fun markTripStarted(dest: NavDestination) {
        tripDestinationName = dest.name
        tripStartedAtMs = System.currentTimeMillis()
        tripDurationMin = 0
        tripDistanceMiles = 0.0
        pendingArrival = null
        // A new trip invalidates any unclaimed arrival advance:
        // the old trip's leftover stops must not fire later.
        claimedArrivalSeq = arrivalSeq
        // A new trip supersedes the last arrival record — the
        // arrived-resend guard only guards the gap between an
        // arrival and the next accepted send.
        lastArrivedDestination = null
        lastDriveSummary = null
        lastDriveSummaryAtMs = 0L
        // Drive summary (Day 3): start accumulating real fixes for this
        // trip. startIfNew — a re-confirm of the same destination mid-trip
        // must not reset the totals already accumulated.
        driveTracker.startIfNew(dest.name, System.currentTimeMillis())
    }

    /** Fills trip totals from the comma's route data; only ever fills gaps. */
    /**
     * Builds the pending arrival card from the tracked trip
     * (Feature 2), exactly once. Called by BOTH snapshot writers
     * when the comma reports "arrived" (bug fix, 2026-11-08): the
     * poll writer used to clear the destination and stop the
     * refresh loop before the refresh writer could build the
     * card, so the arrival was silently lost whenever the poll
     * ticked first. Totals the device never provided stay 0 and
     * render as "—".
     */
    fun noteCommaArrival() {
        if (pendingArrival != null) return
        val arrivedName = tripDestinationName ?: activeDestination?.name
        if (arrivedName != null) {
            val summary = ArrivalSummary(
                destinationName = arrivedName,
                durationMin = tripDurationMin,
                distanceMiles = tripDistanceMiles
            )
            pendingArrival = summary
            arrivalSeq++
            // Retained copy for displays that were not focused at
            // the moment of arrival (the AA surface).
            lastArrival = summary
            lastArrivalAtMs = System.currentTimeMillis()
            // The arrived destination itself (with coordinates), for
            // the arrived-resend guard; activeDestination is still
            // set at this point — the route-end branch clears it
            // after this call.
            activeDestination?.let { lastArrivedDestination = it }
        }
        clearTripTracking()
    }

    fun noteTripRouteTotals(durationMin: Int, distanceMiles: Double) {
        if (tripDestinationName == null) return
        if (tripDurationMin <= 0 && durationMin > 0) tripDurationMin = durationMin
        if (tripDistanceMiles <= 0.0 && distanceMiles > 0.0) tripDistanceMiles = distanceMiles
    }

    fun clearTripTracking() {
        // Drive summary (Day 3): finalize BEFORE the trip fields are
        // reset — this is the single finish point for arrival (snapshot
        // navEnded), user End Route (clear()), and comma-cleared routes.
        // A parked/never-moved trip finishes to null and shows no card.
        driveTracker.finish(System.currentTimeMillis())?.let {
            pendingDriveSummary = it
            // Retained copy for the Android Auto surface: the phone UI
            // consumes pendingDriveSummary once, but the car screen was
            // usually not focused at that moment — same pattern as
            // lastArrival, so the AA surface can still show it briefly.
            lastDriveSummary = it
            lastDriveSummaryAtMs = System.currentTimeMillis()
        }
        tripDestinationName = null
        tripStartedAtMs = 0L
        tripDurationMin = 0
        tripDistanceMiles = 0.0
    }

    /** Drive summary accumulated from real fixes on the current trip. */
    private val driveTracker = DriveSummaryTracker()

    /** A finished drive summary waiting to be shown by the phone UI (consume-once). */
    @Volatile
    var pendingDriveSummary: DriveSummary? = null

    /**
     * The most recent finished drive summary, retained after
     * [pendingDriveSummary] is consumed so the Android Auto surface can
     * show what was actually driven for a short window after the trip
     * ends (arrival or End Route) — the drive-summary counterpart of
     * [lastArrival].
     */
    @Volatile
    var lastDriveSummary: DriveSummary? = null

    @Volatile
    var lastDriveSummaryAtMs: Long = 0L

    /** Raw last /api/system/monitor payload from the comma (Feature 4). */
    @Volatile
    var lastSystemMonitor: JSONObject? = null

    val isNavigating: Boolean
        get() = activeDestination != null && !navClearedByUser

    /**
     * Set to true when the user explicitly ends navigation (taps ✕ End).
     * Prevents stale Comma telemetry packets from re-activating the route.
     *
     * Tracker idea #5 (2026-12-13): the latch is time-boxed and
     * gap-aware instead of lasting until app restart. It
     * releases for a different destination (existing rule), for
     * a same-destination route appearing after the comma was
     * observed destination-less ([endConfirmedByComma]), or
     * after [EndRouteFlow.LATCH_TIME_BOX_MS] with no observation
     * of the ended destination inside the box. Every adoption
     * path (telemetry packet, SG snapshot publish, snapshot
     * writer, phone packet sync) asks
     * [releaseEndRouteLatchIfAdoptable] so phone and car share
     * one decision.
     */
    @Volatile
    var navClearedByUser: Boolean = false
        private set

    @Volatile
    var clearedDestination: NavDestination? = null

    /** When the current latch was set; 0 when no latch is armed. */
    @Volatile
    var navClearedAtMs: Long = 0L
        private set

    /**
     * Last time the comma was observed still carrying the ended
     * destination. Continuous observation keeps the latch's
     * time box from expiring under a stuck route.
     */
    @Volatile
    var lastEndedDestSeenAtMs: Long = 0L
        private set

    /**
     * The comma was observed destination-less after the end
     * (see [noteEndRouteSnapshotConfirmed]): a same-destination
     * route appearing now started after the end.
     */
    @Volatile
    var endConfirmedByComma: Boolean = false
        private set

    /**
     * Monotonic clock for latch stamps (agy review,
     * 2026-12-13): elapsed-realtime advances across sleep, so
     * a parked car's latch still expires, and wall-clock/NTP
     * jumps can neither expire it early nor extend it.
     * Injectable so unit tests advance time deterministically.
     */
    internal var latchClockMs: () -> Long =
        { android.os.SystemClock.elapsedRealtime() }

    private fun resetEndRouteLatchMetadata() {
        navClearedAtMs = 0L
        lastEndedDestSeenAtMs = 0L
        endConfirmedByComma = false
    }

    /** Drops the latch and its record. Caller holds [stateLock]. */
    private fun clearEndRouteLatch() {
        navClearedByUser = false
        clearedDestination = null
        resetEndRouteLatchMetadata()
    }

    /**
     * Is [candidate] the destination the user ended? With a
     * cleared record, coordinates decide (two places sharing
     * a name are different trips). Without one (STUCK retry
     * cleared with no active destination) the retained
     * end-state name is the only identity left. One rule for
     * every latch consumer (agy review, 2026-12-13).
     */
    private fun isSameAsEndedDestination(candidate: NavDestination): Boolean {
        val cleared = clearedDestination
        return cleared?.isSameAs(candidate) == true ||
            // Still-displayed destination while latched is the
            // ended trip coming back (mirror clear had not
            // torn it down yet), even if the cleared record
            // is already gone. Only consulted while latched.
            activeDestination?.isSameAs(candidate) == true ||
            (cleared == null && candidate.name.isNotBlank() &&
                candidate.name == endRouteDestName)
    }

    /**
     * Arms the latch. Caller holds [stateLock]. With
     * [restamp] false only the transition stamps:
     * MainActivity sets the latch and then calls clear(),
     * which re-stamps — a repeated set must not extend the
     * box by itself. A fresh clear (STUCK retry) re-stamps:
     * the user just ended the route again.
     */
    private fun armEndRouteLatch(restamp: Boolean) {
        if (restamp || !navClearedByUser) {
            val now = latchClockMs()
            navClearedAtMs = now
            lastEndedDestSeenAtMs = now
        }
        navClearedByUser = true
    }

    fun setNavClearedByUser(cleared: Boolean) {
        synchronized(stateLock) {
            if (cleared) armEndRouteLatch(restamp = false)
            else clearEndRouteLatch()
        }
    }

    /**
     * May [candidate] (a destination the comma is now
     * reporting) be adopted despite the end-route latch?
     * Releases the latch — with a journal line naming the
     * reason, for field verification — when
     * [EndRouteFlow.latchRelease] allows it. When blocked,
     * stamps the observation so continuous stuck-route
     * presence keeps the time box from expiring. True when no
     * latch is set or the latch was just released.
     *
     * The decision and the state transition are atomic under
     * [stateLock] (agy review, 2026-12-13): a poll thread
     * releasing an old latch must not wipe a brand-new End
     * Route the user just tapped on another thread. The
     * journal write happens after the lock is released.
     */
    fun releaseEndRouteLatchIfAdoptable(
        candidate: NavDestination?,
        nowMs: Long? = null
    ): Boolean =
        releaseEndRouteLatch(candidate, nowMs) !=
            EndRouteFlow.LatchRelease.BLOCKED

    /**
     * [releaseEndRouteLatchIfAdoptable] with the outcome, for
     * callers that must know whether a latch was actually
     * released (vs never armed) without reading the flag
     * outside the lock (agy review round 2, 2026-12-13).
     */
    internal fun releaseEndRouteLatch(
        candidate: NavDestination?,
        nowMs: Long? = null
    ): EndRouteFlow.LatchRelease {
        var journalLine: String? = null
        val outcome = synchronized(stateLock) {
            // Clock read inside the lock (agy review round 2,
            // GeminiMax): a pre-lock stamp could predate a
            // latch armed while waiting for the lock.
            val effectiveNowMs = nowMs ?: latchClockMs()
            when {
                !navClearedByUser -> EndRouteFlow.LatchRelease.NOT_LATCHED
                candidate == null -> EndRouteFlow.LatchRelease.BLOCKED
                else -> {
                    val release = EndRouteFlow.latchRelease(
                        state = EndRouteFlow.LatchState(
                            endConfirmedByComma = endConfirmedByComma,
                            clearedAtMs = navClearedAtMs,
                            lastEndedDestSeenAtMs = lastEndedDestSeenAtMs
                        ),
                        sameAsCleared = isSameAsEndedDestination(candidate),
                        nowMs = effectiveNowMs
                    )
                    if (release == EndRouteFlow.LatchRelease.BLOCKED) {
                        lastEndedDestSeenAtMs = effectiveNowMs
                        release
                    } else {
                        journalLine = EndRouteFlow.latchReleaseJournalLine(
                            release, candidate.name, navClearedAtMs,
                            effectiveNowMs
                        )
                        clearEndRouteLatch()
                        // The candidate supersedes any armed
                        // local-end check; noteNewDestination()
                        // on the adoption path also does this,
                        // but a release whose adoption is
                        // deferred must not leave the STUCK
                        // check armed against the new trip.
                        localEndAwaitingReconnect = false
                        release
                    }
                }
            }
        }
        journalLine?.let {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV, it)
        }
        return outcome
    }

    @Volatile
    var activeRoutes: List<RouteOption> = emptyList()

    /** Which destination [activeRoutes] belongs to (agy round-3
     *  F1): routes are published per destination, and nothing
     *  cleared the set when the destination changed — a previous
     *  trip's routes could guide the next one. Set at every
     *  publish site; consumers read routes through
     *  [commaRoutesForActiveTrip], never the raw set. */
    @Volatile
    var activeRoutesDestination: NavDestination? = null

    @Volatile
    var selectedRouteId: Int = 0

    /** Comma Mapbox search budget from the latest snapshot (Feature 6); null while unknown. */
    @Volatile
    var mapboxUsage: MapboxUsage? = null

    /**
     * The comma's navigation provider state (Google update, Nov 2026):
     * map/route providers, whether a Google key is saved, and the
     * Google budgets/failures. Null until a snapshot carries the
     * provider fields — older commas never send them.
     */
    @Volatile
    var commaNavProviders: GoogleNav.State? = null

    /**
     * The comma's Galaxy Networks snapshot (Wi-Fi manager), read by
     * the Settings Wi-Fi page, refreshed by CommaClient's loop while
     * connected (Addendum 143) and on queue-flush failures. Null
     * until something hears from the comma — the endpoint only
     * exists on StarPilot builds with the Networks page.
     */
    @Volatile
    var commaNetworks: GalaxyNetworks? = null

    /**
     * Whether the PHONE currently has validated internet
     * (Addendum 143), maintained by CommaClient's network callback
     * from Android's own capability verdict. Defaults to true:
     * unknown reads as online, so no feature is ever gated on a
     * guess. The phone half of the [ConnectivityMatrix] scenario;
     * the comma half is [commaNetworks]' link.
     */
    @Volatile
    var phoneInternet: Boolean = true

    /** Comma internet state from its nav snapshot: online/offline/unknown. */
    @Volatile
    var commaNetwork: String? = null

    /** Active trip is phone-only (comma offline, not sent).
     *  Persisted with the trip: the flag is usually set AFTER the
     *  destination, so every change re-saves the record. */
    @Volatile
    private var isPhoneOnlyNavBacking: Boolean = false
    var isPhoneOnlyNav: Boolean
        get() = isPhoneOnlyNavBacking
        set(value) {
            if (isPhoneOnlyNavBacking == value) return
            isPhoneOnlyNavBacking = value
            val dest = activeDestinationBacking ?: return
            val ctx = appContext ?: return
            if (!SimulationEngine.isSimulating && dest.source != "simulation") {
                ActiveTripStore.save(ctx, dest, value)
            }
        }

    /** Destination whose full phone route the comma accepted via
     *  phone-trip (HTTP 200); null when none. RouteSync checks
     *  run while this names the active trip. */
    @Volatile
    var phoneTripDestination: NavDestination? = null

    /** RouteSync verdict: comma route still differs from the
     *  phone route after a resync attempt. Both surfaces draw
     *  both routes and show [routeSyncMessage] while true. */
    @Volatile
    var routeSyncOutOfSync: Boolean = false

    @Volatile
    var routeSyncMessage: String? = null

    @Volatile
    var lastRouteSyncCheckAtMs: Long = 0L

    /** Last resync actually dispatched + its destination; reset
     *  with every destination change/clear so a re-selected
     *  destination cannot inherit a stale 'resync tried'. */
    @Volatile
    var lastRouteSyncResyncAtMs: Long = 0L

    @Volatile
    var routeSyncResyncDestination: NavDestination? = null

    fun resetRouteSyncState() {
        lastRouteSyncCheckAtMs = 0L
        lastRouteSyncResyncAtMs = 0L
        routeSyncResyncDestination = null
        setRouteSync(false, null)
    }

    fun setRouteSync(outOfSync: Boolean, message: String?) {
        if (routeSyncOutOfSync == outOfSync && routeSyncMessage == message) return
        routeSyncOutOfSync = outOfSync
        routeSyncMessage = message
        notifyChanged()
    }

    /** The phone route for the active/queued trip, regardless of
     *  comma routes or comma guidance — the RouteSync compare
     *  and dual-route draw read this, not [phoneGuidanceRoute]
     *  (which stands down once the comma supplies routes). */
    fun phoneRouteForActiveTrip(): RouteOption? {
        val dest = activeDestination ?: queuedDestination ?: return null
        return phoneRoute?.takeIf { phoneRouteDestination?.isSameAs(dest) == true }
    }

    /** The comma's own recent destinations from the latest snapshot (Feature 8). */
    @Volatile
    var commaRecents: List<NavDestination> = emptyList()

    /** The comma's own favorite destinations from the latest snapshot
     *  (Feature 8), BEFORE pending offline changes: the raw list the
     *  snapshot writer replaces. Screens read [commaFavorites]. */
    @Volatile
    var commaSnapshotFavorites: List<NavDestination> = emptyList()

    /** Pending offline saved-place changes (Addendum 163), cached
     *  from the [PendingPlaces] outbox so the merged favorites view
     *  below needs no storage read. Maintained by PendingPlaces
     *  itself whenever the outbox changes. */
    @Volatile
    var pendingPlaceOps: List<PendingPlaces.Op> = emptyList()

    /** A parked place-name conflict awaiting the user's choice
     *  (Addendum 180); mirrored from [PendingPlaces] storage so
     *  the UI can observe it without a storage read. */
    @Volatile
    var pendingPlaceConflict: PendingPlaces.NameConflict? = null

    /**
     * The comma's favorite destinations as the user sees them
     * (Addendum 163): the latest snapshot with the pending offline
     * outbox applied on top — the ONE merged view both UIs read, so
     * a place saved with no comma connection shows as saved right
     * away (and syncs when the comma returns) instead of vanishing.
     */
    val commaFavorites: List<NavDestination>
        get() = PendingPlaces.mergeFavorites(commaSnapshotFavorites, pendingPlaceOps)

    /** Home (Addendum 158): the favorite labeled "home" in the
     *  merged view; null when there is none (or no snapshot has
     *  arrived). There is no phone-side Home store anymore. */
    val commaHome: NavDestination? get() = CommaPlaces.home(commaFavorites)

    /** Work (Addendum 158): the favorite labeled "work". */
    val commaWork: NavDestination? get() = CommaPlaces.work(commaFavorites)

    /** When the comma last rerouted the active destination (Feature 9); 0 = never. */
    @Volatile
    var reroutingAtMs: Long = 0L

    /** Destination waiting in the offline queue (Feature 10); null when the queue is empty. */
    @Volatile
    var queuedDestination: NavDestination? = null

    /**
     * Why the queued destination is waiting (Addendum 122): false =
     * the comma is unreachable, the entry flushes when it connects;
     * true = the comma was reached but did not accept the destination
     * (typically no Internet on the comma) — phone and comma are out
     * of sync, and the queued indicator asks the user to connect the
     * comma to the Internet so it can get navigation details.
     */
    @Volatile
    var queuedOutOfSync: Boolean = false

    /**
     * The phone-fetched route for the queued destination
     * (Addendum 162: phone-side routing restored, reversing the
     * 2026-10-31 removal). Fetched by MainActivity's phone-guidance
     * driver through the [PhoneSourceOrder] routing plan; consumed
     * through [phoneGuidanceRoute] only while phone guidance is the
     * navigator. Kept OUT of [activeRoutes]: the comma snapshot
     * owns that list, and the comma's routes replace this one the
     * moment the comma guides. Standby only — cleared when the
     * destination changes or navigation clears.
     */
    @Volatile
    var phoneRoute: RouteOption? = null

    /** The destination [phoneRoute] was fetched for. */
    @Volatile
    var phoneRouteDestination: NavDestination? = null

    /** Provider alternate routes for [phoneRoute] (gray map lines). */
    @Volatile
    var phoneAltRoutes: List<RouteOption> = emptyList()

    private val phoneTripExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "phone-trip-sync").apply { isDaemon = true }
        }

    @Volatile
    private var phoneDisplayRoutes: List<RouteOption> = emptyList()

    fun setPhoneRoute(
        route: RouteOption,
        dest: NavDestination,
        alternates: List<RouteOption> = emptyList()
    ) {
        withStateLock {
            phoneRoute = route
            phoneRouteDestination = dest
            phoneAltRoutes = alternates.filter { it.id != route.id }.take(2)
            phoneDisplayRoutes = listOf(route) + phoneAltRoutes
        }
        notifyChanged()
    }

    /** Selected + alternate routes to draw: comma routes when the
     *  comma supplies them, else phone route + its alternates.
     *  Shared by phone map and car renderer. Cached list identity
     *  keeps draw fast-paths working. */
    /** Comma Connect read-back route (athena navRoute), shared
     *  phone+car. Null when comma is not routing. */
    @Volatile var commaConnectRoute: RouteOption? = null
        private set

    fun setCommaConnectDisplay(
        snap: AthenaNavSyncPolicy.Snapshot
    ) {
        val gateLog = synchronized(externalGateLock) {
            externalCommaGate.onSnapshot(snap, activeDestination != null) }
        if (gateLog != null) ConnectionJournal.record(
            ConnectionJournal.CAT_NAV, gateLog)
        commaConnectRoute = if (
            commaConnectDisplayDecision(snap).showRoute
        ) {
            routeOptionFromApi(
                id = COMMA_CONNECT_ROUTE_ID,
                points = snap.routeCoordinates.map {
                    org.maplibre.android.geometry.LatLng(
                        it.latitude, it.longitude)
                },
                durationSec = snap.timeRemainingS ?: 0.0,
                distanceM = snap.distanceRemainingM ?: 0.0,
                summary = "Comma Connect"
            ).copy(steps = listOf(RouteStep(
                maneuverType = snap.maneuverType.ifBlank { "turn" },
                maneuverModifier = snap.maneuverModifier,
                street = snap.maneuverSecondaryText,
                instruction = snap.maneuverText,
                distanceM = snap.maneuverDistanceM ?: 0.0,
                durationSec = snap.timeRemainingS ?: 0.0
            )))
        } else null
    }
    const val COMMA_CONNECT_ROUTE_ID = -1002

    fun displayRoutes(): List<RouteOption> {
        // Comma Connect mode: comma route only, never phone.
        if (commaConnectMode) return listOfNotNull(commaConnectRoute)
        val comma = commaRoutesForActiveTrip()
        if (comma.isNotEmpty()) return comma
        val sel = phoneGuidanceRoute() ?: return emptyList()
        return withStateLock {
            val dest = activeDestination ?: queuedDestination
            if (phoneRouteDestination?.isSameAs(dest) != true) {
                listOf(sel)
            } else {
                phoneDisplayRoutes.takeIf {
                    it.firstOrNull()?.id == sel.id
                } ?: listOf(sel)
            }
        }
    }

    fun effectiveSelectedRouteId(): Int =
        commaSelectedRouteForActiveTrip()?.id
            ?: if (connectionMode == CommaClient.MODE_COMMA_CONNECT &&
                commaConnectRoute != null) COMMA_CONNECT_ROUTE_ID
            else phoneGuidanceRoute()?.id ?: selectedRouteId

    /** Serialized phone-trip post (latest route wins): all
     *  callers share one executor so posts cannot complete out
     *  of order and overwrite a newer alternate on the comma. */
    fun enqueuePhoneTrip(
        route: RouteOption,
        dest: NavDestination,
        label: String,
        onDone: (() -> Unit)? = null
    ) {
        if (!isSgGalaxy) { onDone?.invoke(); return }
        phoneTripExecutor.execute {
            awaitBackgroundCommaClear()
            try {
                val ip = commaIp
                val revision = sgRevision
                val destNow = activeDestination ?: queuedDestination
                if (ip == null || revision == null ||
                    destNow?.isSameAs(dest) != true ||
                    phoneRoute !== route
                ) return@execute
                val (code, resp) = SgGalaxyClient(
                    SgGalaxyClient.baseUrlFor(ip)
                ).postPhoneTrip(PhoneTrip.payload(route, dest, revision))
                resp?.let { SgSnapshot.revisionOf(it) }?.let { sgRevision = it }
                if (code in 200..299 &&
                    (activeDestination ?: queuedDestination)
                        ?.isSameAs(dest) == true &&
                    phoneRoute === route
                ) {
                    phoneTripDestination = dest
                    isPhoneOnlyNav = false
                }
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "phone-trip $label to comma: HTTP $code" +
                        (resp?.optString("error")?.let { " $it" } ?: "")
                )
            } catch (e: Exception) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "phone-trip $label failed: ${e.message}"
                )
            } finally {
                onDone?.invoke()
            }
        }
    }

    /** Tap-to-switch a phone alternate: it becomes the guidance
     *  route, previous route becomes an alternate. Atomic under
     *  the state lock; also re-posts the chosen route to an SG
     *  Galaxy comma so it guides the same road. */
    fun selectPhoneAlternate(id: Int): Boolean {
        if (routeSyncOutOfSync || id == RouteSync.PHONE_ROUTE_DISPLAY_ID) {
            return false
        }
        val chosen = withStateLock {
            if (commaRoutesForActiveTrip().isNotEmpty()) {
                return@withStateLock null
            }
            val dest = phoneRouteDestination ?: return@withStateLock null
            val active = activeDestination ?: queuedDestination
            if (active == null || !dest.isSameAs(active)) {
                return@withStateLock null
            }
            val current = phoneRoute ?: return@withStateLock null
            val pick = phoneAltRoutes.firstOrNull { it.id == id }
                ?: return@withStateLock null
            phoneAltRoutes = (listOf(current) +
                phoneAltRoutes.filter { it.id != id }).take(2)
            phoneRoute = pick
            phoneDisplayRoutes = listOf(pick) + phoneAltRoutes
            pick to dest
        } ?: return false
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "alternate route selected: ${chosen.first.durationMin} min"
        )
        enqueuePhoneTrip(chosen.first, chosen.second, "alternate")
        notifyChanged()
        return true
    }

    fun clearPhoneRoute() {
        withStateLock {
            phoneRoute = null
            phoneRouteDestination = null
            phoneAltRoutes = emptyList()
            phoneDisplayRoutes = emptyList()
        }
        // No phone route, nothing to be out of sync with.
        resetRouteSyncState()
    }

    /**
     * The phone route when phone guidance is the navigator right
     * now (comma not guiding fresh — destination queued, or
     * accepted but not guiding, Addendum 182 — and the route was
     * fetched for the active destination) — the route the
     * guidance derivation and both route displays should use;
     * null in every other state (see [PhoneGuidance.effectiveRoute]).
     */
    fun phoneGuidanceRoute(): RouteOption? {
        if (!phoneRoutingAllowed) return null
        // The comma's own routes outrank the phone route (agy
        // review of Addendum 182): while the snapshot carries
        // routes FOR THE ACTIVE TRIP, every surface derives from
        // them — the phone route only fills the state where the
        // comma supplied none. This matches the phone map's own
        // route choice in MainActivity's nav-state listener.
        if (commaRoutesForActiveTrip().isNotEmpty()) return null
        return PhoneGuidance.effectiveRoute(
            phoneRoute = phoneRoute,
            phoneRouteDestination = phoneRouteDestination,
            // Queued/restored trip may live only in the queue
            // while shared activeDestination is null (v72 live fail).
            activeDestination = activeDestination ?: queuedDestination,
            commaGuiding = PhoneGuidance.commaIsGuiding(
                lastPacketReceivedAtMs,
                latestPacket?.nav?.valid == true,
                System.currentTimeMillis()
            )
        )
    }

    /** Most recent drive from /api/drives/stats (Feature 13); null until polled. */
    @Volatile
    var lastDrive: LastDrive? = null

    /** True once a software-status poll has succeeded (Feature 14). */
    @Volatile
    var softwareChecked: Boolean = false

    /** True when the comma has a downloaded update staged (Feature 14). */
    @Volatile
    var softwareUpdateReady: Boolean = false

    /** Label for the staged update (branch, else installed version). */
    @Volatile
    var softwareUpdateLabel: String? = null

    /** True while a user-confirmed install is pending (Addendum 126). */
    @Volatile
    var softwareUpdatePending: Boolean = false

    /** One-shot note about a finished pending install; the UI toasts and clears it. */
    @Volatile
    var softwareUpdateCompletionNote: String? = null

    /**
     * StarPilot channel of the connected comma (Addendum 128).
     * UNKNOWN until a software status is read; capability checks
     * resolve UNKNOWN to STABLE (see CommaBranch.kt).
     */
    @Volatile
    var commaBranch: CommaBranch = CommaBranch.UNKNOWN

    /** True only when the comma is positively on the testing channel. */
    val testingFeaturesEnabled: Boolean
        get() = testingApiEnabled(commaBranch)

    /** Active driving model display name (Feature 15); null while unknown. */
    @Volatile
    var activeModelName: String? = null

    @Volatile
    var currentGps: GpsPosition? = null

    /** Last phone fix (for phone-vs-comma marker decision). */
    @Volatile
    var lastPhoneLocation: GpsPosition? = null

    @Volatile var lastPhoneLocationAtMs: Long = 0L

    fun notePhoneLocation(gps: GpsPosition) {
        if (gps.hasFix) {
            lastPhoneLocation = gps
            lastPhoneLocationAtMs = System.currentTimeMillis()
        }
    }

    @Volatile
    var activeTurnCue: String? = null

    @Volatile
    var currentStreet: String? = null

    @Volatile
    var latestPower: PowerState? = null

    @Volatile
    var speedMs: Double = 0.0

    @Volatile
    var speedLimitMph: Int = 0


    /**
     * Comma watcher limit (comma:8080, WatcherSpeedLimit): the
     * comma's own reading, applied only while fresh
     * (speed_limit_at age < 120 s, gps_fix true). While fresh it
     * outranks the phone route-derived limit — every other writer
     * of [speedLimitMph] checks [watcherSpeedLimitFresh] first —
     * and the packet source reads "param" (legacy "bogala") (SpeedLimitSource).
     * Stale/null clears back to route/--, never a stale value.
     *
     * One immutable holder (review r1): mph/atMs/road are read
     * and written atomically, so telemetry/route threads never
     * see a torn new-mph/old-stamp pair.
     */
    data class WatcherState(
        val mph: Int,
        val atMs: Long,
        val road: String?
    )

    @Volatile
    var watcherState: WatcherState? = null
        private set

    val watcherSpeedLimitMph: Int
        get() = watcherState?.mph ?: 0

    fun watcherSpeedLimitFresh(
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = freshWatcherMph(nowMs) != null

    /** Single-read fresh watcher mph (no TOCTOU, review r3). */
    fun freshWatcherMph(
        nowMs: Long = System.currentTimeMillis()
    ): Int? {
        val state = watcherState ?: return null
        return state.mph.takeIf {
            WatcherSpeedLimit.isFreshAt(state.mph, state.atMs, nowMs)
        }
    }

    /** Last live route-limit hit stamp (lane-suggestion
     *  limitFresh must not infer from packet source, r3). */
    @Volatile var routeLimitAtMs: Long = 0L
        private set

    /** The one watcher SpeedLimitInfo construction. */
    fun watcherSpeedLimitInfo(mph: Int): SpeedLimitInfo =
        SpeedLimitInfo(
            limitMs = mph / Units.MS_TO_MPH,
            offsetMs = getSlcOffsetMph(mph) / Units.MS_TO_MPH,
            source = WatcherSpeedLimit.SOURCE_LABEL
        )

    /**
     * Apply one watcher reading. Fresh: display it (journal on
     * change, value+age+road). Stale/null/no-fix: the watcher
     * positively reports unknown — clear to the route fallback
     * (or --) immediately. Returns true when the watcher limit
     * is the displayed one.
     */
    fun applyWatcherSpeedLimit(
        reading: WatcherSpeedLimit.Reading,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!WatcherSpeedLimit.isFresh(reading, nowMs)) {
            val ageSec = WatcherSpeedLimit.ageMs(reading, nowMs)
                ?.div(1000)
            clearWatcherSpeedLimit(
                "watcher reading not fresh (mph=${reading.mph} " +
                    "source=${reading.source} gps_fix=" +
                    "${reading.gpsFix} age=${ageSec}s)",
                nowMs
            )
            return false
        }
        val mph = reading.mph ?: return false
        val prev = watcherState
        val packetInfo = latestPacket?.speedLimit
        val changed = mph != prev?.mph ||
            reading.road != prev?.road ||
            speedLimitMph != mph ||
            !WatcherSpeedLimit.isWatcherSource(packetInfo?.source) ||
            packetInfo?.offsetMs !=
                getSlcOffsetMph(mph) / Units.MS_TO_MPH
        watcherState = WatcherState(
            mph, reading.atMs ?: nowMs, reading.road
        )
        speedLimitMph = mph
        lastKnownSpeedLimitMph = mph
        lastKnownSpeedLimitAtMs = nowMs
        if (changed) {
            // Packet copy only on change (review r1): an
            // unchanged 10 s poll must not allocate/notify.
            updateLatestPacket { cur ->
                cur.copy(speedLimit = watcherSpeedLimitInfo(mph))
            }
            val ageSec = (WatcherSpeedLimit.ageMs(reading, nowMs)
                ?: 0L) / 1000
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "speed limit: $mph mph source=${WatcherSpeedLimit.SOURCE_LABEL} (watcher 8080" +
                    (reading.source?.let { "/$it" } ?: "") +
                    ") road=${reading.road ?: "unknown"} " +
                    "age=${ageSec}s"
            )
            notifyChanged()
        }
        return true
    }

    /**
     * Drop the watcher limit and fall back to the existing route
     * logic at the current fix (or -- when no series/fix). No-op
     * (and no journal) when no watcher limit is applied, so
     * transition callers can invoke it unconditionally.
     */
    fun clearWatcherSpeedLimit(
        reason: String,
        nowMs: Long = System.currentTimeMillis(),
        fallbackToRoute: Boolean = true
    ) {
        val oldWatcherMph = watcherState?.mph ?: 0
        val packetWasBogala = WatcherSpeedLimit.isWatcherSource(
            latestPacket?.speedLimit?.source)
        val wasApplied = oldWatcherMph > 0 || packetWasBogala
        watcherState = null
        if (!wasApplied) return
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "speed limit: watcher cleared ($reason), " +
                "falling back to route/--"
        )
        // Zero the displayed value when it is the watcher's, even
        // if a later packet overwrote the packet source tag —
        // otherwise the stale watcher mph would linger with no
        // provenance. Same for the dimmed last-known copy
        // (review r1): expiry must show route/--, never a stale
        // dimmed watcher value.
        if (oldWatcherMph > 0 && speedLimitMph == oldWatcherMph) {
            speedLimitMph = 0
        }
        if (oldWatcherMph > 0 &&
            lastKnownSpeedLimitMph == oldWatcherMph
        ) {
            lastKnownSpeedLimitMph = 0
            lastKnownSpeedLimitAtMs = 0L
        }
        if (packetWasBogala) {
            val packetMph = latestPacket?.speedLimit?.limitMs?.let {
                kotlin.math.round(it * Units.MS_TO_MPH).toInt()
            }
            if (packetMph != null && packetMph > 0 &&
                speedLimitMph == packetMph
            ) {
                speedLimitMph = 0
            }
            updateLatestPacket { cur ->
                cur.copy(speedLimit = SpeedLimitInfo())
            }
        }
        // Existing route logic decides what shows next; with no
        // series or fix the sign honestly stays --. Skipped when
        // the caller IS updateSpeedLimitFromRoute (it runs the
        // route logic itself right after expiring).
        if (fallbackToRoute) {
            currentGps?.let {
                updateSpeedLimitFromRoute(it.latitude, it.longitude)
            }
        }
        notifyChanged()
    }

    /** Age-out check for poll/telemetry ticks. */
    fun expireWatcherSpeedLimit(
        nowMs: Long = System.currentTimeMillis(),
        fallbackToRoute: Boolean = true
    ) {
        val state = watcherState ?: return
        if (!WatcherSpeedLimit.isFreshAt(
                state.mph, state.atMs, nowMs
            )
        ) {
            val ageSec = (nowMs - state.atMs) / 1000
            clearWatcherSpeedLimit(
                "watcher reading expired age=${ageSec}s", nowMs,
                fallbackToRoute
            )
        }
    }

    /**
     * Param Connect (beta) (Phone data toggle, default OFF, persisted
     * by CommaClient): gates watcher driving state + lead-lane
     * suggestion only. The non-map car screen and its body state
     * are NOT gated by it (Paramesh, 2026-12-31). Speed limit
     * stays Local/Bluetooth ungated.
     */
    @Volatile var bogalaConnectEnabled: Boolean = false
    /** Parallel transports enabled set (all run together). */
    @Volatile var parallelTransports: Set<ParallelTransport> =
        ParallelTransport.entries.toSet()

    /**
     * User connection priority (Paramesh, 2026-12-31): drag order
     * in Connection mode. All enabled transports run in parallel;
     * when the same data can come over multiple transports, the
     * earliest in this order that can serve it wins.
     */
    @Volatile var parallelTransportOrder: List<ParallelTransport> =
        ParallelTransport.entries.toList()

    /** Cached enabled-Galaxy modes in priority order, published
     *  by CommaClient whenever order/enabled set changes, so
     *  arbitration never recomputes it per event. */
    @Volatile var galaxyPriorityModes: List<String> =
        TransportReadiness.DEFAULT_PRIORITY_MODES

    /** Lead-lane threshold mph (Phone data, default 5). */
    @Volatile var leadLaneThresholdMph: Int =
        LeadLaneSuggestion.DEFAULT_THRESHOLD_MPH

    /** Car type/fingerprint from comma data, when available;
     *  null = generic car image (never faked). */
    @Volatile var carType: String? = null
        private set

    fun updateCarType(raw: String?) {
        val cleaned = CarImagePolicy.clean(raw)
        if (carType != cleaned) {
            carType = cleaned
            notifyChanged()
        }
    }

    /** User-chosen car color (Settings), ARGB. */
    @Volatile var carColorArgb: Int = CarImagePolicy.DEFAULT_COLOR

    @Volatile
    var watcherDrivingState: WatcherSpeedLimit.DrivingState? = null
        private set

    /** My RAV4 body state for the always-on car screen. */
    @Volatile
    var watcherBodyState: WatcherBodyState.State? = null
        private set

    fun applyWatcherBodyState(state: WatcherBodyState.State) =
        synchronized(drivingLock) {
            applyWatcherBodyStateLocked(state)
        }

    private fun applyWatcherBodyStateLocked(
        state: WatcherBodyState.State
    ) {
        updateCarType(state.carType ?: carType)
        val prev = watcherBodyState
        watcherBodyState = state
        // captured_at ticks every poll; only notify on real
        // display-content change (popup age ticks separately).
        if (prev != null &&
            prev.copy(capturedAtMs = state.capturedAtMs) == state
        ) {
            return
        }
        // Cache AA fuel/DTE/PSI lines on real change only so
        // AA render frames do zero formatting (review r1/r2).
        cachedFuelDtePsiLines = CarScreenV7.fuelDtePsiLines(state)
        if (prev == null || prev.allClosed != state.allClosed ||
            prev.lockState != state.lockState ||
            prev.gear != state.gear ||
            prev.ignition != state.ignition
        ) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "watcher body: doorsClosed=${state.allClosed} " +
                    "lock=${state.lockState} gear=${state.gear} " +
                    "ignition=${state.ignition} " +
                    "odo=${state.odometerMiles} " +
                    "age=${state.ageLabel(System.currentTimeMillis())}"
            )
        }
        notifyChanged()
    }

    fun clearWatcherBodyState(reason: String) =
        synchronized(drivingLock) {
            clearWatcherBodyStateLocked(reason)
        }

    private fun clearWatcherBodyStateLocked(reason: String) {
        if (watcherBodyState != null) {
            watcherBodyState = null
            cachedFuelDtePsiLines = emptyList()
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "watcher body: cleared ($reason), top-down hidden"
            )
            notifyChanged()
        }
    }

    /** Car-screen body data: always, no Param Connect gate. */
    fun watcherBodyStateForDisplay(): WatcherBodyState.State? =
        watcherBodyState

    /** Serializes driving apply/clear/expire/evaluate so a
     *  toggle-off clear cannot interleave with a poller apply
     *  (review r2). */
    private val drivingLock = Any()

    /** Cached formatted label (render path must not format
     *  per frame, review r2). */
    @Volatile private var cachedDrivingLabel: String? = null
    @Volatile private var cachedFuelDtePsiLines: List<String> =
        emptyList()

    // Lead-lane suggestion state (shared phone+car decision).
    @Volatile var activeLaneSuggestion: String? = null
        private set
    @Volatile private var laneSuggestionUntilMs: Long = 0L
    @Volatile private var lastLaneSuggestionMs: Long = 0L
    @Volatile private var laneSuggestionArmed: Boolean = true
    /** Slow-lead condition start (sustained time gate; SSE
     *  events can arrive ms apart, count no longer means time). */
    @Volatile private var slowLeadSinceMs: Long = 0L
    @Volatile private var lastSuppressedReason: String? = null

    fun applyWatcherDrivingState(
        state: WatcherSpeedLimit.DrivingState,
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(drivingLock) { applyWatcherDrivingStateLocked(state, nowMs) }

    private fun applyWatcherDrivingStateLocked(
        state: WatcherSpeedLimit.DrivingState,
        nowMs: Long
    ) {
        if (!bogalaConnectEnabled) {
            clearWatcherDrivingStateLocked("Param Connect (beta) toggle off")
            return
        }
        if (!WatcherSpeedLimit.isDrivingFresh(state, nowMs)) {
            clearWatcherDrivingStateLocked(
                "driving state stale/null " +
                    "(driving_at age=" +
                    "${state.atMs?.let { (nowMs - it) / 1000 }}s)"
            )
            return
        }
        val prev = watcherDrivingState
        watcherDrivingState = state
        // Cache ungated; blinkerBsmState() enforces the
        // toggle, so toggle-on shows without waiting a poll.
        cachedBlinkerBsm = BlinkerBsm.from(
            state, bogalaConnectOn = true, nowMs
        )?.let { BlinkerCache(it, state.atMs) }
        cachedDrivingLabel =
            WatcherSpeedLimit.drivingLabel(state, nowMs)
        // Journal boolean transitions only; accel/lead-speed
        // values would spam every poll.
        fun transition(
            name: String, old: Boolean?, new: Boolean?
        ) {
            if (old != new) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "watcher driving: $name $old -> $new"
                )
            }
        }
        transition("indicator_left", prev?.indicatorLeft,
            state.indicatorLeft)
        transition("indicator_right", prev?.indicatorRight,
            state.indicatorRight)
        transition("blindspot_left", prev?.blindspotLeft,
            state.blindspotLeft)
        transition("blindspot_right", prev?.blindspotRight,
            state.blindspotRight)
        transition("lead_present", prev?.leadPresent,
            state.leadPresent)
        evaluateLaneSuggestion(nowMs)
        notifyChanged()
    }

    /** SSE dropped: sustained-lead timer must not carry over
     *  a disconnect gap (review r3). */
    fun onWatcherDisconnected() = synchronized(drivingLock) {
        slowLeadSinceMs = 0L
        lastSuppressedReason = null
    }

    fun clearWatcherDrivingState(reason: String) =
        synchronized(drivingLock) { clearWatcherDrivingStateLocked(reason) }

    private fun clearWatcherDrivingStateLocked(reason: String) {
        val had = watcherDrivingState != null ||
            activeLaneSuggestion != null
        watcherDrivingState = null
        cachedBlinkerBsm = null
        cachedDrivingLabel = null
        activeLaneSuggestion = null
        laneSuggestionUntilMs = 0L
        laneSuggestionArmed = true
        slowLeadSinceMs = 0L
        lastSuppressedReason = null
        if (had) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "watcher driving: cleared ($reason), " +
                    "showing unknown"
            )
            notifyChanged()
        }
    }

    fun expireWatcherDrivingState(
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(drivingLock) {
        val state = watcherDrivingState
        if (state != null &&
            !WatcherSpeedLimit.isDrivingFresh(state, nowMs)
        ) {
            clearWatcherDrivingStateLocked(
                "driving state expired age=" +
                    "${state.atMs?.let { (nowMs - it) / 1000 }}s"
            )
        }
    }

    /** Cached on apply/clear so render loops allocate
     *  nothing and take no lock (review r1). */
    private class BlinkerCache(
        val state: BlinkerBsm.State, val atMs: Long?
    )
    @Volatile private var cachedBlinkerBsm: BlinkerCache? = null

    /**
     * Shared phone+car blinker/BSM display state: Param Connect (beta)
     * Connect ON + fresh watcher driving state only, else
     * null (hidden, honest unknown). Indicator/blindspot
     * transitions are journaled in applyWatcherDrivingState.
     */
    fun blinkerBsmState(
        nowMs: Long = System.currentTimeMillis()
    ): BlinkerBsm.State? {
        if (!bogalaConnectEnabled) return null
        val c = cachedBlinkerBsm ?: return null
        if (!WatcherSpeedLimit.isStampFresh(
                c.atMs, nowMs,
                WatcherSpeedLimit.DRIVING_FRESH_MS
            )
        ) return null
        return c.state
    }

    /**
     * Shared phone+car driving label: fresh driving state plus
     * the active lane suggestion (second line) when present.
     * Null = unknown/stale/toggle-off, display nothing.
     */
    fun watcherDrivingLabel(
        nowMs: Long = System.currentTimeMillis()
    ): String? = synchronized(drivingLock) {
        if (!bogalaConnectEnabled) return null
        if (!WatcherSpeedLimit.isDrivingFresh(
                watcherDrivingState, nowMs
            )
        ) return null
        val base = cachedDrivingLabel ?: return null
        val suggestion = activeLaneSuggestion
            ?.takeIf { nowMs < laneSuggestionUntilMs }
        if (suggestion == null) base
            else "$base\n⚠ $suggestion"
    }

    /**
     * Param Connect (beta) map-screen pill (phone + car map):
     * gear while driving + destination-set only. Everything
     * else lives on the car screen ([watcherCarScreenLabel]).
     * OFF: legacy driving label, layout unchanged.
     */
    fun watcherMapLabel(
        nowMs: Long = System.currentTimeMillis()
    ): String? = ParamConnectLayout.mapLabel(
        paramConnectOn = bogalaConnectEnabled,
        gear = watcherBodyState?.takeUnless { it.isStale(nowMs) }?.gear,
        destinationSet = activeDestination != null,
        legacyLabel = if (bogalaConnectEnabled) null
            else watcherDrivingLabel(nowMs)
    )

    /** Car-screen label: full telemetry, preserved. */
    fun watcherCarScreenLabel(
        nowMs: Long = System.currentTimeMillis()
    ): String? = ParamConnectLayout.carScreenLabel(
        bogalaConnectEnabled,
        watcherBodyState?.takeUnless { it.isStale(nowMs) }?.gear,
        activeDestination != null, watcherDrivingLabel(nowMs)
    )

    /**
     * Automatic phone screen (comma gate, no Param Connect
     * gate): car screen when parked/non-driving + no
     * destination; map when No comma, driving/moving, or a
     * destination is set.
     * Shared decision; HudOverlay only renders it
     * and journals transitions. Re-evaluated on the existing
     * state-change events, never polled.
     */
    /** Comma gate for non-map UI: false in No comma mode. */
    fun hasComma(): Boolean = !PhoneOnlyNav.isNoComma(
        savedBranchOrSync(), connectionMode)

    fun paramConnectScreen(
        nowMs: Long = System.currentTimeMillis()
    ): ParamConnectLayout.Screen {
        val body = watcherBodyState
        return ParamConnectLayout.screen(
            hasComma = hasComma(),
            hasBodyState = body != null,
            gear = body?.gear,
            gearFresh = body != null && !body.isStale(nowMs),
            speedMs = speedMs,
            destinationSet = activeDestination != null
        )
    }

    fun watcherAaDrivingLabel(nowMs: Long = System.currentTimeMillis()): String? =
        if (paramConnectScreen(nowMs) == ParamConnectLayout.Screen.CAR)
            listOfNotNull(watcherBodySummary(nowMs), watcherCarScreenLabel(nowMs))
                .filter { it.isNotBlank() }.joinToString("\n").ifBlank { null }
        else watcherMapLabel(nowMs)

    /** Body summary lines for the auto car screen.
     *  Available data only (Paramesh, 2026-12-31): a field
     *  with no data is omitted, never "unknown"/"?". Null
     *  when nothing is available to show. */
    fun watcherBodySummary(
        nowMs: Long = System.currentTimeMillis()
    ): String? = synchronized(drivingLock) {
        // Pair read under lock: no torn state/cache (r2).
        val s = watcherBodyStateForDisplay() ?: return null
        val parts = mutableListOf<String>()
        when (s.allClosed) {
            true -> parts += "doors closed"
            false -> parts += "door/hatch OPEN"
            null -> Unit
        }
        CarImagePolicy.cleanLockState(s.lockState)?.let {
            parts += it
        }
        CarImagePolicy.clean(s.gear)?.let {
            parts += "gear $it"
        }
        s.odometerMiles?.takeIf { it >= 0 }?.let {
            parts += "%,d mi".format(java.util.Locale.US, it)
        }
        if (s.capturedAtMs != null) {
            parts += s.ageLabel(nowMs) +
                if (s.isStale(nowMs)) " · last known" else ""
        }
        // Fuel / DTE / PSI on the AA car screen too
        // (Paramesh, 2026-12-31), same shared formatting as
        // phone; own lines so the pill never ellipsizes them.
        val lines = mutableListOf<String>()
        parts.joinToString(" · ").takeIf { it.isNotBlank() }
            ?.let(lines::add)
        lines += cachedFuelDtePsiLines
        return lines.joinToString("\n").ifBlank { null }
    }

    /**
     * Lane evidence for the suggestion journal: maneuver lane
     * guidance only (count/active/source), explicitly NOT the
     * car's current lane — no proven current-lane source exists
     * in Galaxy/Mapbox payloads the app reads.
     */
    fun laneEvidence(): String {
        val nav = latestPacket?.nav
        val lanes = nav?.lanes.orEmpty()
        if (lanes.isEmpty()) {
            return "lane evidence: none (no maneuver lanes; " +
                "current lane unknown)"
        }
        val active = lanes.indices.filter { lanes[it].active }
        return "lane evidence: maneuver lanes count=${lanes.size} " +
            "active=$active source=${nav?.laneSource} " +
            "(guidance only, current lane unknown)"
    }

    /**
     * Lead-lane suggestion evaluation (LeadLaneSuggestion pure
     * policy): trigger/suppress journaled on transition,
     * cooldown + re-arm owned here.
     */
    fun evaluateLaneSuggestion(
        nowMs: Long = System.currentTimeMillis()
    ) = synchronized(drivingLock) { evaluateLaneSuggestionLocked(nowMs) }

    private fun evaluateLaneSuggestionLocked(nowMs: Long) {
        val state = watcherDrivingState
        // Fresh limit only: watcher fresh, or an active phone
        // route series. Stale "sg" PreviousSpeedLimit and
        // last-known dimmed values never qualify (review r2).
        val limitFresh = speedLimitMph > 0 && (
            watcherSpeedLimitFresh(nowMs) ||
                (usePhoneSpeedLimit && routeLimitSeries != null &&
                    routeLimitAtMs > 0L &&
                    nowMs - routeLimitAtMs <
                        WatcherSpeedLimit.DRIVING_FRESH_MS)
            )
        val decision = LeadLaneSuggestion.decide(
            LeadLaneSuggestion.Inputs(
                bogalaConnectOn = bogalaConnectEnabled,
                drivingFresh = WatcherSpeedLimit.isDrivingFresh(
                    state, nowMs
                ),
                leadPresent = state?.leadPresent,
                leadSpeedMps = state?.leadSpeedMps,
                limitMph = speedLimitMph,
                limitFresh = limitFresh,
                thresholdMph = leadLaneThresholdMph,
                blindspotLeft = state?.blindspotLeft,
                blindspotRight = state?.blindspotRight,
                indicatorLeft = state?.indicatorLeft,
                indicatorRight = state?.indicatorRight,
                laneEvidence = laneEvidence(),
                laneLeftExists = state?.laneLeftExists,
                laneRightExists = state?.laneRightExists,
                laneLeftProb = state?.laneLeftProb,
                laneRightProb = state?.laneRightProb,
                laneLeftWidthM = state?.laneLeftWidthM,
                laneRightWidthM = state?.laneRightWidthM,
                laneFresh = WatcherSpeedLimit.isStampFresh(
                    state?.laneAtMs, nowMs,
                    WatcherSpeedLimit.DRIVING_FRESH_MS
                ),
                sustained = slowLeadSinceMs > 0L &&
                    nowMs - slowLeadSinceMs >=
                    LeadLaneSuggestion.SUSTAINED_MS
            ),
            nowMs, lastLaneSuggestionMs, laneSuggestionArmed
        )
        // Sustained tracking: SUGGEST/SUPPRESSED both mean the
        // slow-lead condition holds; NONE clears the timer.
        if (decision.kind == LeadLaneSuggestion.Kind.NONE) {
            slowLeadSinceMs = 0L
            lastSuppressedReason = null
        } else if (slowLeadSinceMs == 0L) {
            slowLeadSinceMs = nowMs
        }
        when (decision.kind) {
            LeadLaneSuggestion.Kind.SUGGEST -> {
                lastSuppressedReason = null
                activeLaneSuggestion = decision.message
                laneSuggestionUntilMs =
                    nowMs + LeadLaneSuggestion.DISPLAY_MS
                lastLaneSuggestionMs = nowMs
                laneSuggestionArmed = false
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "lane suggestion: triggered (${decision.reason})"
                )
            }
            LeadLaneSuggestion.Kind.SUPPRESSED -> {
                if (!decision.keepActiveOnSuppress &&
                    activeLaneSuggestion != null
                ) {
                    activeLaneSuggestion = null
                    laneSuggestionUntilMs = 0L
                }
                // Journal suppressed transitions (SSE events
                // can repeat ms apart; identical reason deduped).
                if (decision.reason != lastSuppressedReason) {
                    lastSuppressedReason = decision.reason
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "lane suggestion: suppressed/wait " +
                            "(${decision.reason})"
                    )
                }
            }
            LeadLaneSuggestion.Kind.NONE -> {
                if (decision.rearm) laneSuggestionArmed = true
                // Condition cleared: suggestion goes with it,
                // never lingering past its reason.
                activeLaneSuggestion = null
                laneSuggestionUntilMs = 0L
            }
        }
    }

    /** Last known limit for dimmed+age display when current unknown. */
    @Volatile var lastKnownSpeedLimitMph: Int = 0
    @Volatile var lastKnownSpeedLimitAtMs: Long = 0L
    fun lastKnownAgeLabel(nowMs: Long = System.currentTimeMillis()): String? {
        if (lastKnownSpeedLimitMph <= 0 || lastKnownSpeedLimitAtMs <= 0L) return null
        if (nowMs - lastKnownSpeedLimitAtMs > 30 * 60_000L) return null // TTL 30m
        val sec = ((nowMs - lastKnownSpeedLimitAtMs) / 1000).coerceAtLeast(0)
        val age = if (sec < 60) "${sec}s" else if (sec < 3600) "${sec / 60}m" else "${sec / 3600}h"
        return "last · $age ago"
    }

    /**
     * Mapbox maxspeed annotation series for the comma's active route
     * ("Use phone speed limit"): fetched by CommaClient when a route
     * is adopted and the toggle + a saved token allow it; read each
     * poll to keep [speedLimitMph] on the segment the car is on.
     * Null whenever no fetched series backs the displayed limit.
     */
    @Volatile
    var routeLimitSeries: MaxspeedAnnotations.Series? = null

    /** Which phone provider produced [routeLimitSeries]: "google"
     *  (Roads API), "mapbox" (Directions maxspeed) or "osm"
     *  (OpenStreetMap maxspeed ways) — the maps source order of
     *  Addendum 161. Labels the displayed limit's source honestly
     *  (Param, 2026-11-18). */
    @Volatile
    var routeLimitSource: String = "" // I-16: unknown until a series is fetched

    /**
     * Route feature markers along the adopted route: traffic
     * signals + stop signs from OSM Overpass (free), each behind
     * its own Phone Data toggle, both default ON
     * (usePhoneSignals / usePhoneStops). Empty when the toggle is
     * off, the fetch failed, or no route is active — absence is
     * shown as absence, never filled in.
     */
    @Volatile
    var routeSignals: List<RouteFeatures.Marker> = emptyList()

    @Volatile
    var routeStops: List<RouteFeatures.Marker> = emptyList()

    @Volatile
    var mapboxToken: String? = null

    // PHONE DATA defaults are OFF (Param, 2026-11-02): the comma is the only
    // data source until the user turns a fallback on. Turning one on is also
    // the only moment its permission is requested (see PermissionFlow).
    @Volatile
    var usePhoneSpeed: Boolean = false

    @Volatile
    var usePhoneLocation: Boolean = false

    @Volatile
    var usePhoneLocationToComma: Boolean = false

    @Volatile
    var usePhoneMapboxKey: Boolean = false

    @Volatile
    var usePhoneSpeedLimit: Boolean = true

    /** Last journaled no-limit-near-segment key, so the "--"
     *  state journals once per series instead of every GPS fix. */
    @Volatile
    private var lastJournaledNoLimitKey: String? = null

    @Volatile
    var usePhoneRoute: Boolean = false

    @Volatile
    var usePhoneSearch: Boolean = false

    @Volatile
    var usePhone3d: Boolean = false

    @Volatile
    var usePhoneTraffic: Boolean = false

    @Volatile
    var usePhoneSignals: Boolean = true

    @Volatile
    var usePhoneStops: Boolean = true

    @Volatile
    var usePhoneVectorMap: Boolean = false

    /** The PHONE's own Google API key (Param, 2026-11-18), saved in
     *  the app exactly like the Mapbox token — not the comma's key. */
    @Volatile
    var googleApiKey: String? = null

    /** Gate for every phone-side Google use (maps, search, speed
     *  limit); default OFF like every Phone Data toggle. */
    @Volatile
    var usePhoneGoogleKey: Boolean = false

    /** Phone base-map preference from the Phone maps dropdown:
     *  PhoneGoogle.SOURCE_GOOGLE / SOURCE_MAPBOX / SOURCE_OSM. */
    @Volatile
    var phoneMapSource: String = PhoneGoogle.SOURCE_MAPBOX

    /** Phone directions providers checked in Providers sheet;
     *  priority Google -> Mapbox -> OSM, at least one. */
    @Volatile
    var phoneDirectionProviders: Set<PhoneSourceOrder.Source> =
        PhoneSourceOrder.ORDER.toSet()

    /** User drag-rearranged provider priority (all 3, most
     *  preferred first); drives phone directions + speed limit. */
    @Volatile
    var phoneProviderOrder: List<PhoneSourceOrder.Source> =
        PhoneSourceOrder.ORDER

    /** True while any of the comma's Google free limits is at/over
     *  the 95% switch threshold (Param, 2026-11-18): the phone then
     *  stops using its own Google key too and everything runs on
     *  Mapbox until the comma's counters reset. */
    @Volatile
    var googleBudgetExhausted: Boolean = false

    /** Live Google Map Tiles session (GoogleTiles.Session fields);
     *  refreshed in the background when the Google map is chosen. */
    @Volatile
    var googleTilesSession: String? = null

    @Volatile
    var googleTilesSessionExpirySec: Long = 0

    @Volatile
    var commaIp: String? = null

    @Volatile
    var commaFound: Boolean = false

    @Volatile
    var isGalaxyCloud: Boolean = false


    /** Last successful heartbeat contact per transport, epoch ms.
     *  Per-transport so a background Local/Cloud beat cannot lend
     *  freshness to a wedged Bluetooth link (and vice versa). */
    private val lastCommaContactAtMs = mutableMapOf<TransportType, Long>()

    @Volatile
    private var lastCommaPresent: Boolean = false

    private val presenceLock = Any()

    /** Athena (Comma Connect) contact: send/sync/getMessage
     *  success is fresh comma contact in comma_connect mode
     *  (Param, 2026-12-25: athena ok 200 but UI said standalone
     *  because presence was Galaxy-heartbeat only). */
    /** elapsedRealtime base: wall-clock/NTP jumps must not
     *  hold or drop athena presence (re-review LOW 5). */
    @Volatile private var lastAthenaContactElapsedMs = 0L
    /** Wall-clock ms of last successful athena contact (persisted
     *  throttled in AthenaNavStore; survives clearAthenaContact
     *  and process death so offline chip can report age). */
    @Volatile private var lastAthenaContactWallMs = 0L
    @Volatile private var lastAthenaPersistElapsedMs = 0L
    @Volatile private var persistedAthenaContactLoaded = false
    @Volatile private var cachedAthenaHistoryVersion =
        AthenaNavStore.contactHistoryVersion
    /** Nav-alpha RPC unsupported on this comma (methodNotFound =
     *  comma answered, so presence stays; separate from
     *  lastAthenaErrorReason which 404s overwrite). Cleared by a
     *  successful nav poll or credential change. */
    @Volatile var navMethodUnsupported: Boolean = false
        private set
    fun noteNavMethodUnsupported() {
        synchronized(presenceLock) {
            syncContactHistoryLocked()
            navMethodUnsupported = true
        }
    }
    fun clearNavMethodUnsupported() {
        synchronized(presenceLock) {
            syncContactHistoryLocked()
            navMethodUnsupported = false
        }
    }

    /** Comma answered but RPC unsupported: presence alive without
     *  stamping/persisting last-contact age, so nav N/A stays
     *  reachable and real prior age is preserved (review r3). */
    fun noteAthenaAliveWithoutAge() {
        synchronized(presenceLock) {
            syncContactHistoryLocked()
            lastAthenaContactElapsedMs = monoNowMs()
            lastAthenaErrorReason = null
        }
        if (connectionMode == CommaClient.MODE_COMMA_CONNECT) commaFound = true
        refreshCommaPresence()
    }

    /** Credential/dongle change invalidation, caller holds
     *  presenceLock. Must run before any path stamps new-version
     *  state, else stale nav-unsupported/auth-error leak (r2). */
    private fun syncContactHistoryLocked(): Long {
        val currentVersion = AthenaNavStore.contactHistoryVersion
        if (cachedAthenaHistoryVersion != currentVersion) {
            lastAthenaContactWallMs = 0L
            lastAthenaPersistElapsedMs = 0L
            lastAthenaErrorReason = null
            navMethodUnsupported = false
            cachedAthenaHistoryVersion = currentVersion
        }
        return currentVersion
    }
    fun noteAthenaContact() {
        val now = monoNowMs()
        val wallNow = System.currentTimeMillis()
        var wasStale = false
        var persistCtx: android.content.Context? = null
        var persistVersion = -1L
        synchronized(presenceLock) {
            val syncedVersion = syncContactHistoryLocked()
            lastAthenaErrorReason = null
            wasStale = lastAthenaContactElapsedMs == 0L ||
                now - lastAthenaContactElapsedMs > ATHENA_FRESH_MS
            lastAthenaContactElapsedMs = now
            lastAthenaContactWallMs = wallNow
            cachedAthenaHistoryVersion = syncedVersion
            persistedAthenaContactLoaded = true
            val ctx = appContext
            if (ctx != null && (wasStale || lastAthenaPersistElapsedMs == 0L ||
                now - lastAthenaPersistElapsedMs >= ATHENA_PERSIST_INTERVAL_MS)
            ) {
                lastAthenaPersistElapsedMs = now
                persistCtx = ctx
                persistVersion = cachedAthenaHistoryVersion
            }
        }
        if (connectionMode == CommaClient.MODE_COMMA_CONNECT) commaFound = true
        persistCtx?.let { ctx ->
            // Version-guarded: a credential change between lock
            // release and this write must not resurrect old age.
            AthenaNavStore.writeLastAthenaContactWallMs(
                ctx, wallNow, persistVersion)
        }
        if (wasStale) {
            ConnectionJournal.record(ConnectionJournal.CAT_TRANSPORT,
                "comma present: fresh contact source=athena")
        }
        refreshCommaPresence()
    }
    const val ATHENA_FRESH_MS = 180_000L
    const val ATHENA_PERSIST_INTERVAL_MS = 60_000L
    val athenaPresent: Boolean
        get() {
            val last = lastAthenaContactElapsedMs
            val ageMs = monoNowMs() - last
            return connectionMode == CommaClient.MODE_COMMA_CONNECT &&
                last > 0 && ageMs in 0..ATHENA_FRESH_MS
        }

    /** Routing authority: mode alone. Presence expiry inside
     *  Comma Connect must never resurrect phone routing. */
    val commaConnectMode: Boolean
        get() = CommaConnectRoutingPolicy.commaConnectMode(connectionMode)

    /** Status only (fresh athena contact); not authority. */
    val commaConnectOnline: Boolean
        get() = CommaConnectRoutingPolicy.commaConnectOnline(
            connectionMode, athenaPresent)

    val phoneRoutingAllowed: Boolean
        get() = CommaConnectRoutingPolicy.phoneRoutingAllowed(
            connectionMode)

    val commaConnectLive: Boolean
        get() = commaConnectDisplayDecision().carMarkerLive

    fun noteCommaContact(transport: TransportType) {
        stampCommaContact(transport)
        refreshCommaPresence()
    }

    /** Stamp contact only; caller folds presence into its notify. */
    fun stampCommaContact(transport: TransportType) {
        val wasStale = synchronized(presenceLock) {
            val now = System.currentTimeMillis()
            val prev = lastCommaContactAtMs[transport] ?: 0L
            val window = if (transport == TransportType.BLUETOOTH)
                CommaPresence.BLUETOOTH_FRESH_MS else CommaPresence.FRESH_MS
            val stale = prev == 0L || now - prev > window
            lastCommaContactAtMs[transport] = now
            stale
        }
        if (wasStale) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_TRANSPORT,
                "comma present: fresh heartbeat via $transport"
            )
        }
    }

    /** Revokes live athena presence immediately (freshness band
     *  will not read LIVE) while retaining last-contact wall-clock
     *  age so the offline chip can still report how long ago it
     *  was seen. */
    fun clearAthenaContact() {
        synchronized(presenceLock) { lastAthenaContactElapsedMs = 0L }
        refreshCommaPresence()
    }

    @Volatile private var lastJournaledCcOnline: Boolean? = null

    /** Journal Comma Connect online/offline gate flips once,
     *  including TTL expiry / mode switch when next evaluated. */
    /** Returns true when the gate actually flipped. */
    fun journalCcGateTransition(): Boolean {
        val online = synchronized(presenceLock) {
            val current = commaConnectOnline
            if (lastJournaledCcOnline == current) return false
            val first = lastJournaledCcOnline == null
            lastJournaledCcOnline = current
            if (first && !current) return false
            current
        }
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            if (online) "phone routing gate: comma connect online, " +
                "phone routing off (comma getMessage only)"
            else if (commaConnectMode)
                "phone routing gate: comma connect presence stale, " +
                    "phone routing still off (comma_connect mode) " +
                    "athenaAgeMs=${athenaContactAgeMs() ?: -1}"
            else "phone routing gate: not comma connect mode, " +
                "phone routing allowed")
        return true
    }
    fun clearCommaContact() {
        synchronized(presenceLock) {
            lastAthenaContactElapsedMs = 0L
            // Wall-clock last-contact age is preserved (same comma;
            // only credential/dongle change invalidates it, via
            // contactHistoryVersion) so in-process and post-restart
            // age agree (review r1).
            lastAthenaErrorReason = null
            navMethodUnsupported = false
            lastCommaContactAtMs.clear()
            clearCommaInternetReportsLocked()
        }
        journalCcGateTransition()
    }

    /** Monotonic connection epoch: bumped whenever internet
     *  reports are cleared (disconnect / endpoint switch), so an
     *  async networks fetch started for the old connection can
     *  never resurrect its link on the new one. */
    @Volatile
    var commaConnectionEpoch: Long = 0L
        private set

    /** Drop both comma-internet reports: a stale wifi/none link
     *  or online/offline snapshot word must not paint Net for
     *  the next connection before fresh reports arrive. */
    fun clearCommaInternetReports() {
        synchronized(presenceLock) { clearCommaInternetReportsLocked() }
    }

    private fun clearCommaInternetReportsLocked() {
        commaConnectionEpoch++
        commaNetwork = null
        commaNetworks = null
    }

    /** Atomically store a networks snapshot iff no disconnect /
     *  endpoint switch happened since [epoch] was captured. */
    fun storeCommaNetworks(state: GalaxyNetworks, epoch: Long): Boolean =
        synchronized(presenceLock) {
            if (epoch != commaConnectionEpoch) false
            else { commaNetworks = state; true }
        }

    /** Journals presence flips (called on contact + 1s ticker). */
    fun refreshCommaPresence(notify: Boolean = true): Boolean {
        evaluateFreshness()
        val ccFlipped = journalCcGateTransition()
        val (present, flipped) = synchronized(presenceLock) {
            val p = isConnected
            val f = p != lastCommaPresent
            if (f) {
                lastCommaPresent = p
                if (!p) clearCommaInternetReportsLocked()
            }
            p to f
        }
        if (flipped) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_TRANSPORT,
                if (present) "comma UI shown: comma connected (fresh contact)"
                else "comma UI hidden: standalone (no fresh comma contact)"
            )
            if (notify) notifyChanged()
        } else if (ccFlipped && notify) {
            // Gate flip (TTL expiry) with presence unchanged:
            // car/phone must switch routing source now.
            notifyChanged()
        }
        return present
    }

    /** Fresh presence, not a saved endpoint / stale found flag. */
    val isConnected: Boolean
        get() = athenaPresent || CommaPresence.isPresent(
            simulating = SimulationEngine.isSimulating,
            bleConnected = isBleConnected,
            hasEndpoint = !commaIp.isNullOrBlank(),
            lastContactAtMs = synchronized(presenceLock) {
                lastCommaContactAtMs[activeTransport] ?: 0L
            }, // heartbeat only, active transport only
            nowMs = System.currentTimeMillis(),
            isBluetooth = activeTransport == TransportType.BLUETOOTH
        )

    @Volatile
    var connectionMode: String = "auto"

    /** Saved comma software type, event-updated on every
     *  branch write (Onboarding) so phone/car status can hide
     *  connection-mode UI in No comma without prefs I/O on
     *  render paths (Param, 2026-12-30). */
    @Volatile
    var savedBranch: Onboarding.Branch? = null
        private set

    @Volatile
    private var branchSyncAttempted: Boolean = false
    private val branchLock = Any()

    fun noteSavedBranch(branch: Onboarding.Branch?) {
        val changed = synchronized(branchLock) {
            val diff = savedBranch != branch
            savedBranch = branch
            branchSyncAttempted = true
            diff
        }
        if (changed) notifyChanged()
    }

    /** Branch for render paths: lazy prefs sync at most once,
     *  under lock so a stale read never clobbers a concurrent
     *  branch write; no notify (caller is already drawing). */
    fun savedBranchOrSync(): Onboarding.Branch? {
        savedBranch?.let { return it }
        if (branchSyncAttempted) return savedBranch
        val ctx = appContext ?: return null
        return synchronized(branchLock) {
            if (!branchSyncAttempted) {
                savedBranch = Onboarding.savedBranch(ctx)
                branchSyncAttempted = true
            }
            savedBranch
        }
    }

    /** Forced offroad active (drive-state mode=offroad): center
     *  map clear button shows on phone + car. */
    @Volatile var forcedOffroad: Boolean = false

    enum class TransportType {
        BLUETOOTH, IP, CLOUD, NONE
    }

    @Volatile
    private var _activeTransport: TransportType = TransportType.NONE
    val activeTransport: TransportType
        get() = _activeTransport

    // I-09: arbiter bookkeeping — the transport we last left and
    // when, so promotion/event writers cannot flap straight back.
    @Volatile
    private var previousTransport: TransportType? = null

    @Volatile
    private var lastTransportChangeMs: Long = 0L

    /** Why the arbiter last rejected a transition (diagnostics). */
    @Volatile
    var lastTransportRejection: String? = null
        private set

    /**
     * The ONE writer of the active transport (I-09). Every caller
     * declares its [TransportArbiter.Source]; the arbiter accepts
     * authoritative transitions (manual/startup/heartbeat/failover)
     * and upward-only, dwell-gated promotions from the overlapping
     * AUTO systems. Returns true when [transport] is now active.
     */
    @Synchronized
    fun setActiveTransport(
        transport: TransportType,
        source: TransportArbiter.Source
    ): Boolean {
        if (_activeTransport == transport) return true
        val now = System.currentTimeMillis()
        val decision = TransportArbiter.decide(
            current = _activeTransport,
            proposed = transport,
            source = source,
            previous = previousTransport,
            lastChangeMs = lastTransportChangeMs,
            nowMs = now,
            priorityModes = galaxyPriorityModes
        )
        if (!decision.accept) {
            lastTransportRejection = decision.reason
            android.util.Log.i(
                "NavStateManager",
                "Transport transition rejected: ${decision.reason}"
            )
            return false
        }
        val previous = _activeTransport
        previousTransport = previous
        lastTransportChangeMs = now
        _activeTransport = transport
        // The journal's transport record (2026-11-19): this setter
        // is the ONE place the serving transport changes.
        ConnectionJournal.record(
            ConnectionJournal.CAT_TRANSPORT,
            "transport: $previous -> $transport ($source)"
        )
        // Presence reads contact for the ACTIVE transport (r4
        // HIGH): a heartbeat may have stamped the new transport
        // before this switch, so re-evaluate now instead of
        // waiting for the 1s ticker. notify=false: the
        // notifyChanged below is the single redraw.
        refreshCommaPresence(notify = false)
        // 8080 gate follows transport: re-evaluate now so a
        // Local->Cloud flip clears the watcher limit promptly.
        CommaClient.instance?.wakeWatcherSpeedLimitPoller()
        notifyChanged()
        return true
    }

    @Volatile
    private var _bleStatus: String = "Off"
    val bleStatus: String
        get() = _bleStatus

    val isBleConnected: Boolean
        get() = BleBridgeClient.isSharedClientConnected() ||
            _bleStatus.equals("Connected", ignoreCase = true) ||
            _bleStatus.startsWith("Connected", ignoreCase = true)

    fun setBleStatus(status: String) {
        _bleStatus = status
        notifyChanged()
    }

    /** Device state + heartbeat stamp as ONE volatile
     *  holder: lockout parked veto must never read a new
     *  "parked" with an old stamp (or vice versa) across
     *  poll/UI threads (review r1 HIGH). */
    private data class DeviceStateStamp(
        val state: String?, val monoAtMs: Long)
    @Volatile private var deviceStateStamp =
        DeviceStateStamp(null, -1L)
    val deviceState: String?
        get() = deviceStateStamp.state
    /** Monotonic now; nanoTime fallback for JVM unit tests
     *  where android.os.SystemClock is a stub. */
    private fun monoNowMs(): Long = try {
        android.os.SystemClock.elapsedRealtime()
            .takeIf { it > 0L }
            ?: (System.nanoTime() / 1_000_000L).coerceAtLeast(1L)
    } catch (_: RuntimeException) {
        (System.nanoTime() / 1_000_000L).coerceAtLeast(1L)
    }

    /** Single mutation path for device state. Blank/null
     *  clears stamp to -1 (no misleading age). Re-evaluates
     *  lockout on change AND on fresh "parked" refresh, so
     *  a resumed parked heartbeat unlocks immediately. */
    private val deviceStateLock = Any()
    private fun applyDeviceState(
        state: String?, notify: Boolean = true): Boolean {
        val clean = state?.trim()?.takeIf { it.isNotEmpty() }
        // Lock only the stamp read-modify-write; callbacks
        // (notify/refresh) run outside (review r3 HIGH).
        val prev = synchronized(deviceStateLock) {
            val p = deviceStateStamp.state
            deviceStateStamp = DeviceStateStamp(
                clean, if (clean == null) -1L else monoNowMs())
            p
        }
        if (notify && clean != prev) notifyChanged()
        if (clean != prev || clean.equals(
                "parked", ignoreCase = true)) {
            try { refreshPhoneLockout() } catch (e: Exception) {
                try { ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "lockout refresh on device state failed: " +
                        e.javaClass.simpleName)
                } catch (_: Exception) {}
            }
        }
        return clean != prev
    }

    fun setDeviceState(state: String?) {
        applyDeviceState(state)
    }

    fun updatePower(power: PowerState?, state: String?) {
        val prevPower = latestPower
        val prevPktPower = latestPacket?.power
        if (power != null) {
            latestPower = power
            updateLatestPacket { it.copy(power = power) }
        }
        // Heartbeat callers only: a missing/empty state clears a
        // stale "parked" to unknown (review r2).
        val stateChanged = applyDeviceState(
            state, notify = false)
        if (latestPower != prevPower || stateChanged ||
            latestPacket?.power != prevPktPower) {
            notifyChanged()
        }
    }

    // ---- SecretGoodStarPilot typed-API state (LAN/hotspot/BLE, or Cloud with Galaxy password sign-in) ----

    /** True when the connected comma serves the SG typed Galaxy APIs. */
    @Volatile
    private var _isSgGalaxy: Boolean = false
    val isSgGalaxy: Boolean
        get() = _isSgGalaxy

    fun setSgGalaxy(value: Boolean) {
        if (_isSgGalaxy != value) {
            _isSgGalaxy = value
            notifyChanged()
        }
    }

    /** Latest /api/navigation/status snapshot (raw), for fields the packet doesn't carry. */
    @Volatile
    var sgNavStatus: JSONObject? = null

    /** Revision token from the latest status snapshot; required by every navigation action. */
    @Volatile
    var sgRevision: String? = null

    /** Route key from the latest status snapshot; sent back to detect unchanged routes. */
    @Volatile
    var sgRouteKey: String? = null

    /**
     * SLC Offset1..7 (mph) parsed from /api/settings/pages/slc, or
     * null when unavailable. I-16: null until actually fetched —
     * the old hard-coded default table (0,2,3,3,4,4,5) invented
     * offsets the comma never reported, and every consumer
     * already treats null as "no offset known" (getSlcOffsetMph
     * returns 0, TelemetryPacket.fromSg applies none, the SLC
     * dialog fetches on demand).
     */
    @Volatile
    var sgOffsetsMph: DoubleArray? = null

    @Volatile
    var latestPlots: GalaxyPlotsLive? = null

    @Volatile
    var controlsActive: Boolean = false

    @Volatile
    var lateralControlActive: Boolean = false

    @Volatile
    var longitudinalControlActive: Boolean = false

    @Volatile
    var lateralPid: Double = 0.0

    /**
     * Computes SLC offset mph for the given road speed limit band
     * (Section 4.3). I-16: boundaries are the comma's own bands
     * (Galaxy's slc page labels: 0–25, 26–34, 35–43, 44–53,
     * 54–63, 64–74, 75–98 mph), matching TelemetryPacket's
     * m/s bandOffsetMs — the old <25/<35/<45… thresholds put
     * e.g. a 44 mph limit in a different band than the device
     * (and than the packet path) did. Above the top band the
     * device applies its zero-offset band, so return 0.
     */
    fun getSlcOffsetMph(limitMph: Int): Int {
        val offsets = sgOffsetsMph ?: return 0
        val idx = when {
            limitMph <= 25 -> 0
            limitMph <= 34 -> 1
            limitMph <= 43 -> 2
            limitMph <= 53 -> 3
            limitMph <= 63 -> 4
            limitMph <= 74 -> 5
            limitMph <= 98 -> 6
            else -> return 0
        }
        return offsets.getOrElse(idx) { 0.0 }.roundToInt()
    }

    @Volatile
    var latestPacket: TelemetryPacket? = null

    private val packetLock = Any()

    /**
     * The one synchronized read-modify-write for [latestPacket]
     * (audit finding 8): the poll, the nav-refresh, the route-limits
     * thread and the UI used to each read-copy-write the packet
     * unsynchronized, so two writers copying from the same stale
     * packet silently discarded each other's field updates (the
     * mechanism behind the lane flicker). Wholesale publishes
     * (applyPacket, the client's fresh packet) still assign directly;
     * every copy()-based update goes through here.
     */
    fun updateLatestPacket(transform: (TelemetryPacket) -> TelemetryPacket) {
        synchronized(packetLock) {
            val cur = latestPacket ?: return
            latestPacket = transform(cur)
        }
    }

    // Wall-clock time the last telemetry packet was received by this app; 0 = none yet.
    @Volatile
    var lastPacketReceivedAtMs: Long = 0L

    fun dataAgeMs(): Long? {
        val t = lastPacketReceivedAtMs
        return if (t == 0L) null else (System.currentTimeMillis() - t).coerceAtLeast(0L)
    }

    fun athenaContactAgeMs(nowMonoMs: Long = monoNowMs()): Long? {
        val last = lastAthenaContactElapsedMs
        if (last <= 0L) return null
        val age = nowMonoMs - last
        return if (age >= 0L) age else null
    }

    /** Wall-clock age since last successful athena contact (survives
     *  clearAthenaContact and process death; cached after one prefs read).
     *  Negative or >30d returns null (unknown). */
    fun lastKnownAthenaContactAgeMs(
        nowWallMs: Long = System.currentTimeMillis()
    ): Long? = synchronized(presenceLock) {
        readLastContactAgeLocked(nowWallMs)
    }

    /** Caller holds presenceLock. Syncs credential history,
     *  lazy-loads persisted stamp once, clamps age sanity. */
    private fun readLastContactAgeLocked(nowWallMs: Long): Long? {
        val version = syncContactHistoryLocked()
        if (!persistedAthenaContactLoaded) {
            appContext?.let { ctx ->
                // Direct prefs Long read: no Keystore/cipher
                // construction on UI/render thread.
                lastAthenaContactWallMs =
                    AthenaNavStore.readLastAthenaContactWallMs(ctx)
                cachedAthenaHistoryVersion = version
                persistedAthenaContactLoaded = true
            }
        }
        val wall = lastAthenaContactWallMs
        if (wall <= 0L) return null
        val age = nowWallMs - wall
        return if (age in 0L..CommaConnectOfflineChipPolicy.MAX_REPORTABLE_AGE_MS) age else null
    }

    /** Atomic offline-chip decision under presenceLock so
     *  phone/car never tear (review r5/r6). */
    fun commaConnectOfflineChip(
        nowWallMs: Long = System.currentTimeMillis()
    ): CommaConnectOfflineChipPolicy.Decision =
        synchronized(presenceLock) {
            CommaConnectOfflineChipPolicy.evaluate(
                connectionMode = connectionMode,
                athenaPresent = athenaPresent,
                lastContactAgeMs = readLastContactAgeLocked(nowWallMs),
                errorReason = lastAthenaErrorReason,
                navMethodUnsupported = navMethodUnsupported,
                savedNextPending = appContext?.let {
                    AthenaNavStore.create(it).savedNextPending()
                } ?: false
            )
        }

    data class FreshnessResult(
        val ageMs: Long?,
        val transport: StaleDataPolicy.Transport,
        val band: StaleDataPolicy.Band?,
        val source: String
    )
    @Volatile private var lastFreshnessJournalKey: String? = null
    @Volatile var lastAthenaErrorReason: String? = null
        private set
    fun noteAthenaError(reason: String?) {
        synchronized(presenceLock) {
            syncContactHistoryLocked()
            // A surviving poller's transient 404/timeout must not
            // erase the other poller's permanent auth signal (r2).
            val current = lastAthenaErrorReason
            if (CommaConnectOfflineChipPolicy.isAuthPermanentReason(current) &&
                !CommaConnectOfflineChipPolicy.isAuthPermanentReason(reason)
            ) return
            lastAthenaErrorReason = reason
        }
    }

    /** One freshness decision phone+car (bug 128 red dot: CC
     *  mode must grade athena contact, never Galaxy packet age). */
    fun evaluateFreshness(
        nowMonoMs: Long = monoNowMs()): FreshnessResult {
        val res = if (commaConnectMode) {
            val age = athenaContactAgeMs(nowMonoMs)
            FreshnessResult(age, StaleDataPolicy.Transport.ATHENA,
                age?.let { StaleDataPolicy.band(
                    it, StaleDataPolicy.Transport.ATHENA) }, "athena")
        } else {
            val isBt = activeTransport == TransportType.BLUETOOTH
            val transport = if (isBt) StaleDataPolicy.Transport.BLUETOOTH
                else StaleDataPolicy.Transport.GALAXY_LAN
            val age = dataAgeMs()
            FreshnessResult(age, transport,
                age?.let { StaleDataPolicy.band(it, transport) },
                "galaxy-${activeTransport.name.lowercase()}")
        }
        val key = "$connectionMode|${res.source}|${res.band ?: "NONE"}"
        val transition = synchronized(navStartLock) {
            if (key == lastFreshnessJournalKey) false
            else { lastFreshnessJournalKey = key; true }
        }
        if (transition) {
            ConnectionJournal.record(ConnectionJournal.CAT_TRANSPORT,
                "presence freshness: mode=$connectionMode " +
                "source=${res.source} band=${res.band ?: "NONE"} " +
                "ageMs=${res.ageMs ?: -1} athenaPresent=$athenaPresent " +
                "reason=${lastAthenaErrorReason ?: "none"} " +
                "pollersAlive=${AthenaNavSync.isRunning}/" +
                "${CommaConnectStatus.isRunning}")
        }
        return res
    }

    val selectedRoute: RouteOption?
        get() = activeRoutes.firstOrNull { it.id == selectedRouteId } ?: activeRoutes.firstOrNull()

    /**
     * The comma's routes FOR THE ACTIVE TRIP (agy round-3 F1):
     * empty while the active destination is queued (the comma has
     * accepted nothing, so any routes present belong to an
     * earlier trip) and empty when the routes' owner is a
     * different destination. Every guidance, map and ETA consumer
     * reads comma routes through here, so a stale route set can
     * never draw or guide the wrong trip.
     */
    fun commaRoutesForActiveTrip(): List<RouteOption> {
        val routes = activeRoutes
        if (routes.isEmpty()) return emptyList()
        val dest = activeDestination ?: return emptyList()
        if (isActiveDestinationQueued()) return emptyList()
        val owner = activeRoutesDestination ?: return emptyList()
        return if (owner.isSameAs(dest)) routes else emptyList()
    }

    /** [selectedRoute] restricted to the active trip. */
    fun commaSelectedRouteForActiveTrip(): RouteOption? {
        val routes = commaRoutesForActiveTrip()
        if (routes.isEmpty()) return null
        return routes.firstOrNull { it.id == selectedRouteId } ?: routes.firstOrNull()
    }

    /** Single displayed-route source for speed limits / route
     *  features (review r2): route-sync out of sync displays the
     *  phone route, otherwise comma-selected, else phone
     *  guidance. Fetch trigger and publish check must agree or
     *  they ping-pong the series to "--". */
    fun displayedRoute(): RouteOption? =
        if (connectionMode == CommaClient.MODE_COMMA_CONNECT)
            commaConnectRoute
                ?: if (phoneRoutingAllowed) phoneGuidanceRoute() else null
        else if (routeSyncOutOfSync) phoneRouteForActiveTrip()
            ?: commaSelectedRouteForActiveTrip()
        else commaSelectedRouteForActiveTrip() ?: phoneGuidanceRoute()

    fun displayedRouteForLimits(): RouteOption? = displayedRoute()

    private val listeners = mutableListOf<() -> Unit>()

    fun addListener(l: () -> Unit) {
        synchronized(listeners) { listeners.add(l) }
    }

    fun removeListener(l: () -> Unit) {
        synchronized(listeners) { listeners.remove(l) }
    }

    fun notifyChanged() {
        val copy = synchronized(listeners) { listeners.toList() }
        for (l in copy) {
            try { l.invoke() } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        }
    }

    fun updateTelemetry(
        pkt: TelemetryPacket,
        ip: String? = null,
        found: Boolean = true,
        isCloud: Boolean = false
    ) {
        // Change detection (review C2): snapshot everything this updater can
        // mutate, plus the packet fields listeners render from (nav maneuver,
        // destination, gps, speed limit — the packet timestamp is deliberately
        // excluded), and notify at the end only if something actually changed.
        val prevGps = currentGps
        val prevDest = activeDestination
        val prevCue = activeTurnCue
        val prevPower = latestPower
        val prevSpeedMs = speedMs
        val prevLimitMph = speedLimitMph
        val prevStreet = currentStreet
        val prevToken = mapboxToken
        val prevIp = commaIp
        val prevFound = commaFound
        val prevCloud = isGalaxyCloud
        val prevNav = latestPacket?.nav
        val prevPktDest = latestPacket?.destination
        val prevPktGps = latestPacket?.gps
        val prevPktLimit = latestPacket?.speedLimit
        val prevPresent = lastCommaPresent
        val prevControls = controlsActive
        val prevLateral = lateralControlActive
        latestPacket = pkt
        // Only a packet from a FOUND comma is fresh telemetry
        // (agy round-3 F4): the power-fallback path republishes
        // the last packet while disconnected, and stamping it
        // fresh kept commaIsGuiding true forever, defeating
        // every freshness gate downstream.
        if (found) {
            lastPacketReceivedAtMs = System.currentTimeMillis()
            val commaSpeed = pkt.commaSpeedMs
            if (commaSpeed != null && commaSpeed.isFinite() &&
                commaSpeed >= 0.0) {
                synchronized(phoneLockoutLock) {
                    packetLockoutSpeed = SpeedReading(
                        commaSpeed,
                        android.os.SystemClock.elapsedRealtime())
                }
            } else if (pkt.commaSpeedTransientMissing) {
                // Plots fetch skipped/failed this poll only:
                // keep the last reading; the 3 s freshness
                // window bridges one hiccup, then unlocks.
            } else {
                // Found comma but no real speed in this packet
                // (plots stale/unavailable, legacy params): the
                // previous >5 mph reading is NOT fresh anymore.
                // Clear it so it cannot hold the phone lockout
                // at speed 0; phone GPS speed still applies.
                synchronized(phoneLockoutLock) {
                    packetLockoutSpeed = null
                }
            }
            // Presence is heartbeat-only (Paramesh): telemetry
            // alone never stamps contact.
        } else {
            // Comma not found: its last speed is stale by
            // definition; never let it hold the lockout.
            synchronized(phoneLockoutLock) {
                packetLockoutSpeed = null
            }
        }
        pkt.plotsLive?.let { latestPlots = it }
        controlsActive = pkt.cruiseActive || pkt.plotsLive?.controlsActive == true
        lateralControlActive = pkt.lateralControlActive || pkt.plotsLive?.lateralControlActive == true
        longitudinalControlActive = pkt.longitudinalControlActive || pkt.plotsLive?.longitudinalControlActive == true
        lateralPid = pkt.lateralPid
        if (SimulationEngine.isSimulating) {
            if (pkt.gps != null) currentGps = pkt.gps
        } else if (pkt.gps != null) {
            currentGps = pkt.gps
            // Car-location recording lives in CommaClient, before
            // any phone-GPS substitution into pkt.gps.
            updateSpeedLimitFromRoute(pkt.gps.latitude, pkt.gps.longitude)
        }
        // Destination adoption/confirmation only from a FOUND
        // comma's packet (agy round-4 F5): the power-fallback
        // path republishes the last packet while disconnected —
        // its destination is pre-disconnect data and must not
        // re-adopt a stale trip over a newer local one.
        // Tracker idea #5: the shared latch decision — a
        // different destination, a same-destination route after
        // an observed destination-less gap, or one after the
        // time box all adopt here instead of waiting for an app
        // restart. A blocked candidate stamps the observation
        // inside the helper, keeping a stuck route latched.
        val latchOutcome = if (pkt.destination == null || !found) {
            EndRouteFlow.LatchRelease.NOT_LATCHED
        } else {
            releaseEndRouteLatch(pkt.destination)
        }
        val latchAdoptable =
            latchOutcome != EndRouteFlow.LatchRelease.BLOCKED
        if (pkt.destination != null && found && latchAdoptable) {
            if (activeDestination?.isSameAs(pkt.destination) != true) {
                activeDestination = pkt.destination
                // A destination the app accepts supersedes any end state.
                noteNewDestination()
            } else if (latchOutcome != EndRouteFlow.LatchRelease.NOT_LATCHED) {
                // Latch released for the destination already
                // displayed: supersede its end state too
                // (mirrors NavigationManager; agy review
                // round 2, GeminiMax).
                noteNewDestination()
            }
        }
        // Addendum 155: a packet carrying the displayed destination
        // is a snapshot confirmation (the SG packet is built from
        // the same status payload) — it marks the destination
        // confirmed and breaks any bare-empty run.
        if (pkt.destination != null && found && latchAdoptable &&
            activeDestination?.isSameAs(pkt.destination) == true) {
            noteDestinationConfirmedBySnapshot()
        }
        // End Route confidence (backlog #3): the comma still publishing
        // the destination the user ended — after the grace window — means
        // the clear didn't stick, and the header must say so. Adoption
        // above is already blocked by navClearedByUser, so a live
        // destination here can only be the ended one coming back.
        if (pkt.destination != null && found && navClearedByUser) {
            noteEndRouteSnapshotStillHasDestination(pkt.destination)
        }
        // Drive summary (Day 3): feed real comma fixes while a route is
        // active. Simulated trips never feed the tracker — simulation
        // publishes through this same path and its positions are not
        // driven miles. startIfNew also covers routes the comma started
        // on its own, where markTripStarted never ran.
        if (!SimulationEngine.isSimulating && activeDestination != null) {
            val fix = pkt.gps
            if (fix != null && fix.hasFix) {
                activeDestination?.let { driveTracker.startIfNew(it.name, System.currentTimeMillis()) }
                val spd = if (pkt.speedMs > 0.0) pkt.speedMs else fix.speed
                driveTracker.onFix(fix.latitude, fix.longitude, spd, System.currentTimeMillis())
            }
        }
        if (pkt.nav.valid) {
            val maneuver = pkt.nav
            activeTurnCue = if (maneuver.street.isNotEmpty()) {
                if (maneuver.type.isNotEmpty()) "${maneuver.type} on ${maneuver.street}" else maneuver.street
            } else null
            // I-16: a valid instruction with no street means the
            // previous street is stale — clear it instead of
            // leaving it on screen indefinitely.
            if (maneuver.street.isEmpty()) currentStreet = null
        } else if (found && activeDestination == null) {
            // I-16: no instruction and no trip — cue/street are
            // leftovers from an ended trip, not current data.
            activeTurnCue = null
            currentStreet = null
        }
        if (pkt.power != null) {
            latestPower = pkt.power
        } else if (latestPower != null) {
            latestPacket = pkt.copy(power = latestPower)
        }
        if (pkt.speedMs > 0.0 || (currentGps?.speed ?: 0.0) == 0.0) {
            speedMs = pkt.speedMs
        }
        expireWatcherSpeedLimit()
        val watcherNow = watcherState?.takeIf {
            WatcherSpeedLimit.isFreshAt(
                it.mph, it.atMs, System.currentTimeMillis()
            )
        }
        if (watcherNow != null) {
            // Watcher precedence (comma:8080): this packet replaced
            // latestPacket wholesale above, so re-stamp the watcher
            // limit + "param" provenance onto it; the packet's own
            // PreviousSpeedLimit/route value must not overwrite the
            // comma watcher's fresher reading every poll.
            speedLimitMph = watcherNow.mph
            updateLatestPacket { cur ->
                cur.copy(
                    speedLimit = watcherSpeedLimitInfo(watcherNow.mph)
                )
            }
        } else if (pkt.speedLimit.limitMs > 0.0 &&
            !WatcherSpeedLimit.isWatcherSource(pkt.speedLimit.source) &&
            !(usePhoneSpeedLimit && routeLimitSeries != null)) {
            // A param-tagged (legacy bogala) packet here is an expired watcher
            // reading stamped before expiry (review r1): never
            // re-apply it as a payload limit.
            // PreviousSpeedLimit is the comma SLC's LAST accepted
            // limit (stale, e.g. residential 25 all trip). When a
            // phone route series is active it is fresher and wins;
            // this packet value is only the fallback (2026-12-14:
            // route limit applied above was overwritten here every
            // packet, pinning the display at 25).
            speedLimitMph = (pkt.speedLimit.limitMs * Units.MS_TO_MPH).roundToInt()
        } else if (found && routeLimitSeries == null) {
            // I-16: a found comma reporting no limit (and no
            // phone route-limit series to derive one from) means
            // the displayed limit is stale — clear it rather than
            // showing the last road's limit forever. The series
            // guard keeps updateSpeedLimitFromRoute's fresher
            // value from being wiped by this same packet.
            speedLimitMph = 0
        }
        if (pkt.nav.street.isNotEmpty()) {
            currentStreet = pkt.nav.street
        }
        if (!pkt.mapboxToken.isNullOrBlank()) {
            mapboxToken = pkt.mapboxToken
        }
        if (ip != null) {
            commaIp = ip
        }
        commaFound = found
        isGalaxyCloud = isCloud
        refreshPhoneLockout()
        val presenceFlipped = refreshCommaPresence(notify = false) != prevPresent
        if (currentGps != prevGps || activeDestination != prevDest || activeTurnCue != prevCue ||
            latestPower != prevPower || speedMs != prevSpeedMs || speedLimitMph != prevLimitMph ||
            currentStreet != prevStreet || mapboxToken != prevToken || commaIp != prevIp ||
            commaFound != prevFound || isGalaxyCloud != prevCloud ||
            latestPacket?.nav != prevNav || latestPacket?.destination != prevPktDest ||
            latestPacket?.gps != prevPktGps || latestPacket?.speedLimit != prevPktLimit ||
            prevControls != controlsActive || prevLateral != lateralControlActive ||
            presenceFlipped
        ) {
            notifyChanged()
        }
    }

    fun updateSpeedLimitFromRoute(lat: Double, lng: Double) {
        // Watcher precedence: a fresh comma:8080 reading is the
        // comma's own and outranks the phone route series; an
        // expired one clears first so this call's route logic is
        // the fallback in the same tick.
        if (watcherSpeedLimitFresh()) return
        expireWatcherSpeedLimit(fallbackToRoute = false)
        if (!usePhoneSpeedLimit) return
        val series = routeLimitSeries ?: return
        val hit = MaxspeedAnnotations.limitHitAt(series, lat, lng)
        if (hit == null) {
            // No known limit near here: clear rather than keep a
            // stale limit from an earlier road. Journal once per
            // source/known-count even at trip start (both limits
            // already 0): v91 photo showed "--" with no journal
            // line at all, so the cause was undiagnosable.
            val known = series.knownCount
            val noHitKey = "$routeLimitSource/$known/${series.limitsMph.size}"
            if (noHitKey != lastJournaledNoLimitKey) {
                lastJournaledNoLimitKey = noHitKey
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "speed limit: none near segment (source=$routeLimitSource " +
                        "known=$known/${series.limitsMph.size}), showing " +
                        if (lastKnownSpeedLimitMph > 0) "last known dimmed" else "--"
                )
            }
            if (speedLimitMph != 0 || (latestPacket?.speedLimit?.limitMs ?: 0.0) > 0.0) {
                speedLimitMph = 0
                updateLatestPacket { cur -> cur.copy(speedLimit = SpeedLimitInfo()) }
                notifyChanged()
            }
            return
        }
        lastJournaledNoLimitKey = null
        routeLimitAtMs = System.currentTimeMillis()
        lastKnownSpeedLimitMph = hit.mph
        lastKnownSpeedLimitAtMs = System.currentTimeMillis()
        if (hit.mph != speedLimitMph || latestPacket?.speedLimit?.source != routeLimitSource.ifEmpty { "route" }) {
            speedLimitMph = hit.mph
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "speed limit: ${hit.mph} mph source=$routeLimitSource segment=${hit.segment}" +
                    if (hit.fallback) " (borrowed)" else ""
            )
            val slcOffset = getSlcOffsetMph(hit.mph)
            updateLatestPacket { cur ->
                cur.copy(
                    speedLimit = SpeedLimitInfo(
                        limitMs = hit.mph / Units.MS_TO_MPH,
                        offsetMs = slcOffset / Units.MS_TO_MPH,
                        source = routeLimitSource.ifEmpty { "route" }
                    )
                )
            }
            notifyChanged()
        }
    }

    fun updateGps(gps: GpsPosition) {
        updateSpeedLimitFromRoute(gps.latitude, gps.longitude)
        // If Comma is connected and providing valid GPS fixes, ignore phone GPS updates to prevent jitter/fighting
        if (commaFound && latestPacket?.gps?.hasFix == true) {
            return
        }
        val prevGps = currentGps
        val prevSpeedMs = speedMs
        currentGps = gps
        if (gps.speed > 0.0) {
            speedMs = gps.speed
        }
        // Drive summary (Day 3): phone GPS is the marker source only when
        // the comma provides no fix (this function already early-returns
        // when a comma fix exists), so this feed never double-counts with
        // the telemetry feed above.
        if (!SimulationEngine.isSimulating && activeDestination != null && gps.hasFix) {
            activeDestination?.let { driveTracker.startIfNew(it.name, System.currentTimeMillis()) }
            driveTracker.onFix(gps.latitude, gps.longitude, gps.speed, System.currentTimeMillis())
        }
        if (currentGps != prevGps || speedMs != prevSpeedMs) {
            notifyChanged()
        }
    }

    fun updatePower(power: PowerState) {
        // Change detection (review C2): PowerState is a data class, so an
        // identical repeat reading (same voltage/current/fan) does not notify.
        val changed = latestPower != power || latestPacket?.power != power
        latestPower = power
        updateLatestPacket { it.copy(power = power) }
        if (changed) notifyChanged()
    }

    fun updateConnection(ip: String?, found: Boolean, isCloud: Boolean, clearContactOnNotFound: Boolean = true) {
        if (ip != null) commaIp = ip
        commaFound = found
        // Discovery/link assignment is not live contact: presence
        // stamps only on heartbeat success.
        isGalaxyCloud = isCloud
        if (!found && clearContactOnNotFound) {
            clearCommaContact()
            applyDeviceState(null, notify = false)
            // A disconnected comma cannot be out of sync.
            if (routeSyncOutOfSync) setRouteSync(false, null)
        }
        refreshCommaPresence(notify = false)
        notifyChanged()
    }

    fun clear() {
        synchronized(externalGateLock) {
            externalCommaGate.onUserCleared(AthenaNavSync.snapshot) }
        commaConnectRoute = null
        lastKnownSpeedLimitMph = 0; lastKnownSpeedLimitAtMs = 0L
        lastJournaledNoLimitKey = null
        ManeuverStabilizer.reset()
        // Only a live destination replaces the cleared record: a
        // STUCK retry confirms with no active destination, and
        // wiping the record to null would disarm the
        // still-has-destination match (agy review, 2026-12-05).
        if (activeDestination != null) {
            clearedDestination = activeDestination
        }
        // A fresh clear supersedes any armed local-end check;
        // the LOCAL end paths re-arm after calling clear().
        localEndAwaitingReconnect = false
        destinationSelectedAtMs = 0L
        destinationSnapshotConfirmed = false
        consecutiveEmptyDestinationSnapshots = 0
        // Tracker idea #5: stamp the latch for its time box,
        // atomically with the flag (agy review, 2026-12-13).
        // A repeated clear (STUCK retry) re-stamps: the user
        // just ended the route again, so the box runs from
        // now. endConfirmedByComma is deliberately preserved:
        // it is reset by every destination selection/
        // acceptance, so a true value here can only mean this
        // trip's end was already observed destination-less —
        // exactly the gap that makes a later same-destination
        // route new.
        synchronized(stateLock) { armEndRouteLatch(restamp = true) }
        phoneTripDestination = null
        resetRouteSyncState()
        hostParkedNavigation = false
        // Destination first: the isPhoneOnlyNav setter re-saves the
        // persisted trip while a destination is active.
        activeDestination = null
        isPhoneOnlyNav = false
        activeRoutes = emptyList()
        activeRoutesDestination = null
        clearPhoneRoute()
        selectedRouteId = 0
        activeTurnCue = null
        clearTripTracking()
        updateLatestPacket { it.copy(destination = null, nav = NavManeuver(valid = false)) }
        sgNavStatus = null
        // Navigation ended (end route / ETA X / cancel): phone GPS
        // sharing stops with it unless a queued destination or armed
        // multi-stop remainder still needs it (2026-12-14).
        PhoneGpsFeeder.stopIfNothingNeedsSharing("navigation cleared")
        // Route end (2026-12-19 sequence: drive home, route
        // ended, comma parked 0, lockout stranded): speed
        // writers may stop at route end, so clear readings
        // and re-evaluate lockout NOW instead of waiting for
        // a speed packet/ticker that may never come. Fresh
        // >5 after this re-locks via the normal hold.
        resetPhoneLockoutSpeeds()
        notifyChanged()
    }

    /**
     * Derives the next real maneuver (turn / ramp / arrival) from the
     * selected route's steps ahead of the vehicle, skipping straight
     * and depart steps. Shared by every display through
     * [getEffectiveManeuver]: used when the comma's live instruction
     * is missing, and when it is only a pass-through step (Continue),
     * so the phone and the car screen show the same upcoming turn.
     */
    private fun deriveNextTurnFromSteps(
        dest: NavDestination?,
        chosenRoute: RouteOption?,
        car: GpsPosition?
    ): NavManeuver? {
        // Scan the route steps ahead of the vehicle
        if (chosenRoute != null && car != null && chosenRoute.points.isNotEmpty()) {
            val points = chosenRoute.points
            // Precomputed per-route geometry (review C1): cumulative distances,
            // per-step polyline indices, and the effective steps — derived at
            // most once per route instead of on every call.
            val geom = routeGeometryFor(chosenRoute, dest?.name ?: "Destination")
            val steps = geom.steps

            if (steps.isNotEmpty()) {
                // Find vehicle index along the route polyline (windowed around
                // the last known index; full scan when the window has no close point)
                val carIdx = locateCarIndex(geom, points, car)

                // Look ahead for the next upcoming turn or arrival
                var candidateStep: RouteStep? = null
                var candidateDistM = 0.0

                for (stepIndex in steps.indices) {
                    val step = steps[stepIndex]
                    val loc = step.location ?: continue
                    // Nearest polyline point for this step, precomputed once per route
                    val stepPtIdx = geom.stepPointIndex[stepIndex]
                    if (stepPtIdx < 0) continue

                    // Direct distance from car to step location
                    val directDist = GuidanceMath.haversineM(car.latitude, car.longitude, loc.latitude, loc.longitude)

                    // Skip steps that are clearly behind the vehicle (already executed)
                    if (stepPtIdx < carIdx - 1 && directDist > 40.0 && step.maneuverType != "arrive") {
                        continue
                    }

                    val mod = step.maneuverModifier.lowercase().trim()
                    val t = step.maneuverType.lowercase().trim()
                    val isTurn = mod.contains("left") || mod.contains("right") || mod.contains("uturn") ||
                        t in listOf("turn", "ramp", "on ramp", "off ramp", "fork", "roundabout", "rotary", "merge", "end of road")
                    val isArrive = t == "arrive" || mod == "arrive"

                    // If it's a straight or depart step, skip it in favor of the upcoming real turn
                    if (!isTurn && !isArrive) {
                        continue
                    }

                    // Distance along polyline from car to this step: the car's
                    // offset to its nearest point plus the precomputed cumulative
                    // distance between the two indices (the same segment sum the
                    // original loop accumulated point by point).
                    val dAlong = GuidanceMath.haversineM(car.latitude, car.longitude, points[carIdx].latitude, points[carIdx].longitude) +
                        kotlin.math.abs(geom.stepAlongDist[stepIndex] - geom.cumDist[carIdx])

                    // If vehicle is right on the turn (< 10m) and already passing it:
                    if (isTurn && directDist < 10.0 && stepPtIdx <= carIdx) {
                        continue
                    }

                    candidateStep = step
                    candidateDistM = kotlin.math.max(dAlong, directDist)
                    break
                }

                if (candidateStep != null) {
                    var targetStreet = candidateStep.street
                    if (targetStreet.isBlank() || targetStreet.equals("current road", ignoreCase = true)) {
                        val instr = candidateStep.instruction
                        if (instr.contains(" onto ")) {
                            targetStreet = instr.substringAfter(" onto ").trim()
                        } else {
                            val candidateIdxInList = steps.indexOf(candidateStep)
                            if (candidateIdxInList >= 0) {
                                for (k in candidateIdxInList until kotlin.math.min(steps.size, candidateIdxInList + 3)) {
                                    if (steps[k].street.isNotBlank() && !steps[k].street.equals("current road", ignoreCase = true)) {
                                        targetStreet = steps[k].street
                                        break
                                    }
                                }
                            }
                        }
                    }

                    val candLoc = candidateStep.location
                    if (targetStreet.isBlank() && candLoc != null) {
                        targetStreet = NavigationManager.resolveStepStreet(candLoc, appContext) ?: ""
                    }
                    if (targetStreet.isBlank()) {
                        targetStreet = dest?.placeName?.ifEmpty { dest.name } ?: dest?.name ?: "next street"
                    }

                    val actionType = candidateStep.maneuverType.ifEmpty { "turn" }
                    val actionMod = candidateStep.maneuverModifier.ifEmpty {
                        if (candidateStep.maneuverType == "arrive") "arrive" else "straight"
                    }

                    // Real lanes only: the maneuver passes through
                    // unchanged (the deleted attachLaneGuidance
                    // pass-through, audit finding 44).
                    return NavManeuver(
                            valid = true,
                            type = actionType,
                            modifier = actionMod,
                            distanceM = candidateDistM,
                            street = targetStreet,
                            laneCount = candidateStep.lanes.size,
                            activeLaneIndex = candidateStep.lanes.indexOfFirst { it.active },
                            lanes = candidateStep.lanes,
                            laneSource = if (candidateStep.lanes.isNotEmpty()) "mapbox" else "none"
                        )
                }
            }
        }
        return null
    }

    /**
     * Route lookahead for early exit prediction (Paramesh
     * 2026-12-31: blink alerts late): the first exit/fork step
     * ahead, even when continue/merge steps come first, so the
     * exit-lane warning can start by predicted time-to-exit
     * instead of waiting until the exit is the next maneuver.
     * Stops at a real turn/roundabout/arrival before the exit:
     * lane positioning for an exit beyond a turn is not yet
     * relevant. Null when no route/exit within 4 miles.
     */
    fun upcomingExitManeuver(car: GpsPosition): NavManeuver? {
        if (commaConnectMode) return null
        if (navClearedByUser && activeDestination == null) return null
        val dest = activeDestination ?: return null
        val chosenRoute = commaSelectedRouteForActiveTrip()
            ?: phoneGuidanceRoute() ?: return null
        val points = chosenRoute.points
        if (points.isEmpty()) return null
        val geom = routeGeometryFor(chosenRoute, dest.name)
        val steps = geom.steps
        if (steps.isEmpty()) return null
        val carIdx = locateCarIndex(geom, points, car)
        val carOffsetM = GuidanceMath.haversineM(
            car.latitude, car.longitude,
            points[carIdx].latitude, points[carIdx].longitude)
        for (stepIndex in steps.indices) {
            val step = steps[stepIndex]
            val loc = step.location ?: continue
            val stepPtIdx = geom.stepPointIndex[stepIndex]
            if (stepPtIdx < carIdx) continue
            val directDist = GuidanceMath.haversineM(
                car.latitude, car.longitude, loc.latitude, loc.longitude)
            if (stepPtIdx == carIdx && directDist < 10.0) continue
            val t = step.maneuverType.lowercase().trim()
            val mod = step.maneuverModifier.lowercase().trim()
            val isExit = !t.contains("roundabout") &&
                !t.contains("rotary") &&
                (t.contains("exit") || t.contains("off ramp") ||
                    t.contains("off-ramp") || t.contains("off_ramp") ||
                    t.contains("fork"))
            if (!isExit) {
                val isRealTurn = t == "turn" ||
                    t.contains("roundabout") || t.contains("rotary") ||
                    t == "arrive" || t == "end of road" ||
                    mod.contains("uturn") || mod.contains("u-turn")
                if (isRealTurn) return null
                continue
            }
            if (mod.contains("left") == mod.contains("right")) continue
            val aheadM = geom.stepAlongDist[stepIndex] - geom.cumDist[carIdx]
            if (aheadM < 0.0) continue
            val distM = kotlin.math.max(carOffsetM + aheadM, directDist)
            if (distM <= 0.0 || distM > 4.0 * Units.METERS_PER_MILE) {
                return null
            }
            return NavManeuver(
                valid = true,
                type = step.maneuverType.ifEmpty { "off ramp" },
                modifier = step.maneuverModifier,
                distanceM = distM,
                street = step.street,
                laneCount = step.lanes.size,
                activeLaneIndex = step.lanes.indexOfFirst { it.active },
                lanes = step.lanes,
                laneSource = if (step.lanes.isNotEmpty()) "mapbox" else "none",
            )
        }
        return null
    }

    fun getEffectiveManeuver(pkt: TelemetryPacket? = null): NavManeuver {
        val ccSnap = AthenaNavSync.snapshot
        if (!(navClearedByUser && activeDestination == null) &&
            commaConnectDisplayDecision(ccSnap).showBanner &&
            ccSnap.phase == AthenaNavSyncPolicy.Phase.ROUTING) {
            return NavManeuver(valid = true,
                type = ccSnap.maneuverType.ifBlank { "straight" },
                modifier = ccSnap.maneuverModifier,
                distanceM = ccSnap.maneuverDistanceM ?: 0.0,
                remainingDistanceM = ccSnap.distanceRemainingM ?: 0.0,
                remainingDurationSec = ccSnap.timeRemainingS ?: 0.0,
                street = ccSnap.maneuverSecondaryText.ifBlank { ccSnap.maneuverText })
        }
        if (navClearedByUser && activeDestination == null) {
            return NavManeuver(valid = false)
        }
        // Comma Connect mode: TBT only from comma getMessage
        // (ROUTING branch above). No phone-route derivation, no
        // straight-line fallback while waiting.
        if (commaConnectMode) return NavManeuver(valid = false)
        val dest = activeDestination ?: (if (!navClearedByUser) (pkt?.destination ?: latestPacket?.destination) else null)
        val car = currentGps ?: pkt?.gps ?: latestPacket?.gps
        // Route precedence (agy review of Addendum 182): the
        // comma's routes for this trip first — they are what the
        // map draws — and the phone-fetched route only when the
        // comma supplied none for it.
        val chosenRoute = commaSelectedRouteForActiveTrip() ?: phoneGuidanceRoute()

        // 1. The comma's live instruction is the source of truth for
        // real maneuvers: show it exactly as issued — but only
        // while it is FRESH (agy review of Addendum 182): a valid
        // maneuver from a packet that stopped arriving is stale,
        // and the phone surface already falls back to derivation
        // on the same bound, so both surfaces must agree.
        val pNav = pkt?.nav ?: latestPacket?.nav
        if (pNav != null && pNav.valid &&
            PhoneGuidance.commaIsGuiding(
                lastPacketReceivedAtMs, navValid = true,
                nowMs = System.currentTimeMillis()
            )
        ) {
            // A pass-through live step (Continue / straight / depart)
            // names no street and hides the upcoming turn behind the
            // destination's name. Derive the next real maneuver from
            // the route steps instead, so every display shows the
            // same turn (Param, 2026-11-03). Real maneuvers from the
            // comma (turns, ramps, merges, arrivals) are shown exactly
            // as issued.
            if (ManeuverLogic.isPassThrough(pNav.type, pNav.modifier)) {
                deriveNextTurnFromSteps(dest, chosenRoute, car)?.let {
                    return stabilized(it, ManeuverStabilizer.Source.DERIVED_TURN, dest, pNav, surfaceKey = "comma")
                }
                return stabilized(pNav, ManeuverStabilizer.Source.COMMA_PASS_THROUGH, dest, pNav, surfaceKey = "comma")
            }
            return stabilized(pNav, ManeuverStabilizer.Source.COMMA_TURN, dest, pNav, surfaceKey = "comma")
        }

        // 2 + 3. No live instruction: derive from the route itself.
        val (m, src) = deriveFromRoute(dest, chosenRoute, car)
        return stabilized(m, src, dest, pNav, surfaceKey = "comma")
    }

    /** Shared phone/car banner stabilization (2026-12-12 flicker):
     *  next-maneuver distance held against total/pass-through swaps;
     *  source transitions journaled. [surfaceKey] isolates the
     *  comma-telemetry surface ("comma", getEffectiveManeuver) from
     *  phone-only GPS guidance ("phone", phoneManeuver) so a held
     *  comma turn cannot leak into — or be released by — the phone
     *  surface (full-review fix). */
    private fun stabilized(
        m: NavManeuver,
        src: ManeuverStabilizer.Source,
        dest: NavDestination?,
        pNav: NavManeuver?,
        surfaceKey: String
    ): NavManeuver {
        val out = ManeuverStabilizer.stabilize(
            candidate = m, source = src,
            destKey = dest?.let { "${it.name}|${it.latitude}|${it.longitude}" },
            totalRemainingM = pNav?.remainingDistanceM ?: 0.0,
            speedMs = speedMs, nowMs = System.currentTimeMillis(),
            surfaceKey = surfaceKey
        )
        out.transition?.let { ConnectionJournal.record(ConnectionJournal.CAT_NAV, it) }
        return out.maneuver
    }

    /**
     * Phone-side guidance (Addendum 145): the maneuver derived from
     * the route itself for an explicit car position — never the
     * comma's live instruction. Used while a destination is queued
     * (the comma has not accepted it), when the phone is the only
     * navigator: MainActivity feeds it phone GPS fixes and renders
     * the result exactly like a comma maneuver.
     */
    fun phoneManeuver(car: GpsPosition): NavManeuver {
        if (!phoneRoutingAllowed) return NavManeuver(valid = false)
        if (navClearedByUser && activeDestination == null) {
            return NavManeuver(valid = false)
        }
        val dest = activeDestination ?: return NavManeuver(valid = false)
        // Same precedence as getEffectiveManeuver (agy review of
        // Addendum 182): the comma's routes for this trip first,
        // the phone-fetched route only when the comma supplied
        // none for it.
        val chosenRoute = commaSelectedRouteForActiveTrip() ?: phoneGuidanceRoute()
        val (m, src) = deriveFromRoute(dest, chosenRoute, car)
        return stabilized(m, src, dest, latestPacket?.nav, surfaceKey = "phone")
    }

    /**
     * Blink guidance maneuver: mandatory phone location
     * (Paramesh 2026-12-31: comma location is delayed, so blink
     * timing must not use comma live distance). Route steps +
     * phone GPS position only; never the comma instruction.
     */
    fun blinkManeuver(car: GpsPosition): NavManeuver {
        if (navClearedByUser && activeDestination == null) {
            return NavManeuver(valid = false)
        }
        val dest = activeDestination ?: return NavManeuver(valid = false)
        val chosenRoute = commaSelectedRouteForActiveTrip()
            ?: phoneGuidanceRoute()
        val (m, _) = deriveFromRoute(dest, chosenRoute, car)
        return m
    }

    /** Branches 2–3 of [getEffectiveManeuver], shared with
     *  [phoneManeuver]: next turn from the route steps, else the
     *  straight/arrive fallback toward the destination. */
    private fun deriveFromRoute(
        dest: NavDestination?,
        chosenRoute: RouteOption?,
        car: GpsPosition?
    ): Pair<NavManeuver, ManeuverStabilizer.Source> {
        // 2. Derive the upcoming maneuver from the route steps ahead
        // of the vehicle.
        deriveNextTurnFromSteps(dest, chosenRoute, car)?.let {
            return it to ManeuverStabilizer.Source.DERIVED_TURN
        }

        // 3. Fallback if destination is active

        if (dest != null) {
            val totalRouteDistM = (chosenRoute?.distanceMiles ?: 0.0) * Units.METERS_PER_MILE
            val d = if (chosenRoute != null && chosenRoute.points.isNotEmpty() && car != null) {
                val geom = routeGeometryFor(chosenRoute, dest.name)
                val carIdx = locateCarIndex(geom, chosenRoute.points, car)
                val remainingAlong = if (carIdx in geom.cumDist.indices && geom.cumDist.isNotEmpty()) {
                    val lastDist = geom.cumDist.last()
                    val distToEnd = lastDist - geom.cumDist[carIdx]
                    val distToPoint = GuidanceMath.haversineM(car.latitude, car.longitude, chosenRoute.points[carIdx].latitude, chosenRoute.points[carIdx].longitude)
                    (distToEnd + distToPoint).coerceAtLeast(0.0)
                } else {
                    totalRouteDistM
                }
                if (remainingAlong > 0.0) remainingAlong else totalRouteDistM
            } else if (totalRouteDistM > 0.0) {
                totalRouteDistM
            } else if (car != null && dest.hasCoordinates) {
                GuidanceMath.haversineM(car.latitude, car.longitude, dest.latitude, dest.longitude)
            } else {
                dest.distanceM ?: 0.0
            }

            if (d > 0.0 || (car != null && dest.hasCoordinates)) {
                val isArrive = d in 0.1..60.0
                // Straight fallback distance is the TOTAL remaining,
                // not a next maneuver — tagged so the stabilizer
                // never lets it displace a recent real turn.
                return NavManeuver(
                        valid = true,
                        type = if (isArrive) "arrive" else "straight",
                        modifier = if (isArrive) "arrive" else "straight",
                        distanceM = d,
                        street = dest.name
                    ) to if (isArrive) ManeuverStabilizer.Source.DERIVED_TURN
                         else ManeuverStabilizer.Source.TOTAL_FALLBACK
            }
        }

        return NavManeuver(valid = false) to ManeuverStabilizer.Source.NONE
    }

    // ---- Per-route geometry precompute (review C1) ----

    /**
     * Precomputed geometry for one route: cumulative along-route distance per
     * point index, each step's nearest polyline point index and its along-route
     * distance, and the effective step list (derived from the polyline once
     * when the route itself carries no steps). Built once per route and reused
     * by every [getEffectiveManeuver] call, which runs on render paths.
     */
    private class RouteGeometry(
        val routeId: Int,
        val points: List<LatLng>,
        val pointsSize: Int,
        val steps: List<RouteStep>,
        val cumDist: DoubleArray,
        val stepPointIndex: IntArray,
        val stepAlongDist: DoubleArray
    ) {
        /** Last polyline index the car was located at on this route (window hint). */
        @Volatile
        var lastCarIndex: Int = -1
    }

    private val routeGeomLock = Any()

    @Volatile
    private var routeGeometry: RouteGeometry? = null

    private fun routeGeometryFor(route: RouteOption, destName: String): RouteGeometry {
        val points = route.points
        routeGeometry?.let {
            if (it.points === points && it.pointsSize == points.size && it.routeId == route.id) return it
        }
        synchronized(routeGeomLock) {
            routeGeometry?.let {
                if (it.points === points && it.pointsSize == points.size && it.routeId == route.id) return it
            }
            val steps = if (NavStateManager.usePhoneRoute) {
                route.steps.ifEmpty {
                    NavigationManager.deriveStepsFromPolyline(points, destName)
                }
            } else {
                // Phone routing OFF: never invent steps from route geometry.
                route.steps
            }
            val cumDist = DoubleArray(points.size)
            for (i in 1 until points.size) {
                cumDist[i] = cumDist[i - 1] + GuidanceMath.haversineM(
                    points[i - 1].latitude, points[i - 1].longitude,
                    points[i].latitude, points[i].longitude
                )
            }
            val stepPointIndex = IntArray(steps.size) { -1 }
            val stepAlongDist = DoubleArray(steps.size)
            for (si in steps.indices) {
                val loc = steps[si].location ?: continue
                var bestIdx = 0
                var bestDist = Double.MAX_VALUE
                for (i in points.indices) {
                    val d = GuidanceMath.haversineM(loc.latitude, loc.longitude, points[i].latitude, points[i].longitude)
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = i
                    }
                }
                stepPointIndex[si] = bestIdx
                stepAlongDist[si] = cumDist[bestIdx]
            }
            val built = RouteGeometry(route.id, points, points.size, steps, cumDist, stepPointIndex, stepAlongDist)
            routeGeometry = built
            return built
        }
    }

    /**
     * Nearest polyline index for the car. Searches a window of ±250 indices
     * around the last known index first and accepts the best point there when
     * it is within 150 m; otherwise falls back to the full scan the original
     * implementation ran on every call.
     */
    private fun locateCarIndex(geom: RouteGeometry, points: List<LatLng>, car: GpsPosition): Int {
        val last = geom.lastCarIndex
        if (last in points.indices) {
            val from = kotlin.math.max(0, last - 250)
            val to = kotlin.math.min(points.size - 1, last + 250)
            var bestIdx = last
            var bestDist = Double.MAX_VALUE
            for (i in from..to) {
                val pt = points[i]
                val d = GuidanceMath.haversineM(car.latitude, car.longitude, pt.latitude, pt.longitude)
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            if (bestDist <= 150.0) {
                geom.lastCarIndex = bestIdx
                return bestIdx
            }
        }
        var carIdx = 0
        var minCarDist = Double.MAX_VALUE
        for (i in points.indices) {
            val pt = points[i]
            val d = GuidanceMath.haversineM(car.latitude, car.longitude, pt.latitude, pt.longitude)
            if (d < minCarDist) {
                minCarDist = d
                carIdx = i
            }
        }
        geom.lastCarIndex = carIdx
        return carIdx
    }


}

/**
 * 60 FPS hardware display interpolator (Section 7.3).
 * Smoothly glides vehicle marker between discrete 1 Hz coordinate updates.
 */
class VehicleMarkerAnimator(private val onFrame: (LatLng, Float) -> Unit) {
    private var startPos = LatLng(0.0, 0.0)
    private var targetPos = LatLng(0.0, 0.0)
    private var startBearing = 0f
    private var targetBearing = 0f
    private var currentPos = LatLng(0.0, 0.0)
    private var currentBearing = 0f
    private var initialized = false

    private val animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
        // Duration is set per glide in animateTo (MarkerGlide):
        // it matches the measured interval between fixes instead
        // of a fixed 1000 ms that left the marker frozen between
        // Bluetooth packets (field fix, 2026-11-06).
        duration = MarkerGlide.DEFAULT_GLIDE_MS
        interpolator = android.view.animation.LinearInterpolator()
        addUpdateListener { va ->
            val fraction = va.animatedFraction
            val curLat = startPos.latitude + (targetPos.latitude - startPos.latitude) * fraction
            val curLon = startPos.longitude + (targetPos.longitude - startPos.longitude) * fraction
            val curBrg = (startBearing + normalizeDegrees(targetBearing - startBearing) * fraction + 360f) % 360f
            currentPos = LatLng(curLat, curLon)
            currentBearing = curBrg
            onFrame(currentPos, currentBearing)
        }
    }

    /** Stops the underlying animator (audit finding 48): the AA
     *  session's onDestroy calls this so no frame callbacks can fire
     *  into a destroyed screen. */
    fun cancel() {
        animator.cancel()
    }

    private val smoothLocation = SmoothLocationTracker()

    fun animateTo(
        newPos: LatLng, newBearing: Float, speedMs: Double = 0.0,
        accuracyM: Double = 0.0
    ) {
        val now = android.os.SystemClock.uptimeMillis()
        // Business layer decides: glitch filter + speed/heading
        // prediction / dead-reckoning (shared with phone map).
        val display = smoothLocation.onFix(
            newPos.latitude, newPos.longitude, newBearing.toDouble(),
            speedMs, accuracyM, now
        )
        if (!initialized) {
            initialized = true
            startPos = LatLng(display.latitude, display.longitude)
            targetPos = startPos
            currentPos = startPos
            startBearing = display.bearingDeg.toFloat()
            targetBearing = startBearing
            currentBearing = startBearing
            onFrame(currentPos, currentBearing)
            return
        }
        startPos = currentPos
        targetPos = LatLng(display.latitude, display.longitude)
        startBearing = currentBearing
        targetBearing = display.bearingDeg.toFloat()
        animator.duration = display.glideMs
        animator.cancel()
        animator.start()
    }

    private fun normalizeDegrees(diff: Float): Float = ((diff + 180f) % 360f + 360f) % 360f - 180f
}

/**
 * Exponential Moving Average (EMA) smoother for digital speedometer readings (Section 7.3).
 */
object SpeedometerSmoother {
    private var smoothedMph = 0.0
    private const val ALPHA = 0.4

    fun filter(rawMph: Double): Int {
        smoothedMph = if (smoothedMph <= 0.0) rawMph else (smoothedMph * (1.0 - ALPHA) + rawMph * ALPHA)
        return smoothedMph.roundToInt().coerceAtLeast(0)
    }

    fun reset() {
        smoothedMph = 0.0
    }
}
