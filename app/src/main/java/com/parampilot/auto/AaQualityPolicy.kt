package com.parampilot.auto

/** Pure decisions for Play Car App Quality VI-1 / NF-2..NF-5. */
object AaQualityPolicy {
    const val SAFE_PHONE_SUFFIX = "Only look at your phone when it is safe to do so."

    fun phoneActionMessage(action: String): String =
        "${action.trim().trimEnd('.')}. $SAFE_PHONE_SUFFIX"

    fun locationPermissionMessage(): String =
        phoneActionMessage("Location permission is needed on your phone")

    fun nextStopPhoneMessage(name: String): String =
        "Next stop: $name could not be resolved. Pick it once parked."

    /** NF-2: host template owns TBT/lanes/ETA in every mode. */
    fun hostRoutingInfoVisible(hasDestination: Boolean, hasStepDistance: Boolean): Boolean =
        hasDestination && hasStepDistance

    fun hostEtaVisible(hasDestination: Boolean, hasEstimate: Boolean): Boolean =
        hasDestination && hasEstimate

    /**
     * Host step distance (2026-12-16 v95 photo: direction card
     * missing entirely, only surface fallback ETA shown). A
     * loading-only RoutingInfo renders as NO card on the head
     * unit, so while a destination is active the host step must
     * carry a real distance whenever any honest distance exists:
     * next-maneuver first, else trip-total remaining (cue names
     * the destination then — never a fabricated turn). Null only
     * when nothing real backs a number.
     */
    fun hostStepDistanceM(
        stepM: Double?, stepMiles: Double?,
        totalM: Double?, totalMiles: Double?
    ): Double? {
        fun ok(v: Double?) = v?.takeIf { it.isFinite() && it > 0.0 }
        return ok(stepM)
            ?: ok(stepMiles)?.times(Units.METERS_PER_MILE)
            ?: ok(totalM)
            ?: ok(totalMiles)?.times(Units.METERS_PER_MILE)
    }

    /** True when [hostStepDistanceM] fell back to trip total. */
    fun hostStepIsTotalFallback(stepM: Double?, stepMiles: Double?): Boolean =
        !(stepM != null && stepM.isFinite() && stepM > 0.0) &&
            !(stepMiles != null && stepMiles.isFinite() && stepMiles > 0.0)

    /** NF-3/NF-5: TBT notification only while we are guiding. */
    fun tbtNotificationVisible(
        hasDestination: Boolean,
        hostStopped: Boolean,
        hasCue: Boolean = true
    ): Boolean = hasDestination && !hostStopped

    fun notificationTitle(distanceText: String?, cue: String): String =
        listOfNotNull(distanceText?.takeIf { it.isNotBlank() }, cue.takeIf { it.isNotBlank() })
            .joinToString(" · ").ifBlank { "Navigation" }

    fun notificationText(destination: String, etaText: String?): String =
        listOfNotNull(
            destination.takeIf { it.isNotBlank() }?.let { "To $it" },
            etaText?.takeIf { it.isNotBlank() }
        ).joinToString(" · ").ifBlank { "Turn-by-turn navigation" }

    /**
     * Phone Driving-mode lockout (Paramesh, 2026-12-17):
     * ONLY while Android Auto is connected AND speed is
     * strictly more than 5 mph. At or below 5 mph, or with
     * Android Auto disconnected, phone controls stay usable —
     * comma driving/engaged state and an active destination
     * alone never lock the phone.
     */
    const val LOCKOUT_SPEED_MPH = 5.0
    const val LOCKOUT_SPEED_MS = LOCKOUT_SPEED_MPH * Units.MPH_TO_MS

    fun phoneLockout(aaConnected: Boolean, speedMs: Double): Boolean =
        aaConnected && speedMs.isFinite() &&
            speedMs > LOCKOUT_SPEED_MS

    // Mirrors androidx.car.app.connection.CarConnection types.
    // This is the ONLY Android Auto input to the lockout: a
    // leaked/retained ParamAuto Session count, Bluetooth, or
    // comma state can never substitute for a real head-unit
    // connection (live fail v104, 2026-12-18: no AA, speed 0,
    // lockout shown). Unknown (-1, before first query) and
    // NOT_CONNECTED (0) both unlock.
    const val AA_TYPE_UNKNOWN = -1
    const val AA_TYPE_NOT_CONNECTED = 0
    const val AA_TYPE_NATIVE = 1
    const val AA_TYPE_PROJECTION = 2
    fun aaConnected(connectionType: Int): Boolean =
        connectionType == AA_TYPE_NATIVE ||
            connectionType == AA_TYPE_PROJECTION

    /** Pure phone-fix gate: GPS only, tight accuracy. */
    fun isAcceptablePhoneSpeedFix(
        provider: String?, hasSpeed: Boolean, speedMs: Double,
        hasAccuracy: Boolean, accuracyM: Float,
        hasSpeedAccuracy: Boolean, speedAccuracyMs: Float
    ): Boolean =
        provider == "gps" && hasSpeed &&
            speedMs.isFinite() && speedMs >= 0.0 &&
            hasAccuracy && accuracyM in 0f..30f &&
            (!hasSpeedAccuracy || speedAccuracyMs in 0f..1.5f)

    const val LOCKOUT_TITLE = "Driving mode"
    const val LOCKOUT_MESSAGE =
        "Phone controls are disabled while driving. " +
            "Use Android Auto. Only look at your phone when it is safe to do so."

    /** Bucket distance so 1 Hz template rebuilds do not spam notify(). */
    fun distanceBucketMeters(meters: Double?): Long? = when {
        meters == null || !meters.isFinite() || meters < 0 -> null
        meters < 200 -> (meters / 10).toLong() * 10
        meters < 1000 -> (meters / 50).toLong() * 50
        else -> (meters / 100).toLong() * 100
    }
}

/**
 * Anti-flicker gate around [AaQualityPolicy.phoneLockout]
 * (shared phone/car business layer; clock-injected for tests).
 *
 * Locking requires the AA-connected + >5 mph condition to
 * persist for [lockHoldMs], so a brief speed spike across the
 * boundary never flashes the lockout. Unlocking is immediate:
 * the moment Android Auto disconnects or speed falls to
 * <=5 mph the phone is usable again, exactly as specified —
 * hysteresis therefore delays only locking, never unlocking.
 */
class PhoneLockoutGate(
    private val lockHoldMs: Long = LOCK_HOLD_MS
) {
    init { require(lockHoldMs >= 0) }
    private var locked = false
    private var pendingSinceMs = 0L
    private var pendingFirstReadingMs = 0L
    private var hasPending = false

    @Synchronized
    fun update(
        carSessionActive: Boolean,
        speedMs: Double,
        nowMs: Long,
        readingMonoAtMs: Long = nowMs
    ): Boolean {
        if (!AaQualityPolicy.phoneLockout(carSessionActive, speedMs)) {
            locked = false
            hasPending = false
            return false
        }
        if (locked) return true
        if (!hasPending || nowMs < pendingSinceMs ||
            readingMonoAtMs < pendingFirstReadingMs) {
            pendingSinceMs = nowMs
            pendingFirstReadingMs = readingMonoAtMs
            hasPending = true
            if (lockHoldMs == 0L) {
                locked = true
                hasPending = false
            }
            return locked
        }
        // Both wall time AND reading timestamps must span the
        // hold: one spike then silence stays "fresh" 3 s and
        // the 1 Hz ticker would otherwise lock at 2 s from
        // that single reading (review r2 HIGH).
        if (nowMs - pendingSinceMs >= lockHoldMs &&
            readingMonoAtMs - pendingFirstReadingMs >= lockHoldMs) {
            locked = true
            hasPending = false
            return true
        }
        return false
    }

    @Synchronized
    fun reset() {
        locked = false
        hasPending = false
    }

    companion object {
        /**
         * >5 mph must persist this long before locking. 2 s
         * (was 1 s): a Bluetooth/AA connect at speed 0 must
         * never flash lockout from a brief GPS speed spike
         * (Paramesh, 2026-12-17).
         */
        const val LOCK_HOLD_MS = 2_000L
    }
}

/**
 * One known-speed measurement with a monotonic timestamp.
 * Unknown speed (e.g. a Location without hasSpeed) is never
 * recorded as a reading, so it cannot unlock at highway
 * speed or flicker the overlay (review r2 HIGH).
 */
data class SpeedReading(val speedMs: Double, val monoAtMs: Long)

/**
 * Shared-layer coordinator: freshest-source speed selection +
 * [PhoneLockoutGate] + once-per-transition journal line.
 * Pure and clock-injected; [NavStateManager] only supplies
 * live readings and records the returned line.
 *
 * Speed arbitration is by freshest monotonic timestamp,
 * never maxOf: a live source reporting <=5 mph unlocks
 * immediately even if another source holds an older >5
 * reading inside the freshness window (review r1 HIGH).
 * Sources are only the comma packet speed and phone fixes
 * that actually carry speed — derived/display GPS state
 * (speedless network fixes, usePhoneSpeed-off zeroing,
 * cached last-known locations) never feeds the lockout.
 */
class PhoneLockoutCoordinator(
    private val gate: PhoneLockoutGate = PhoneLockoutGate()
) {
    data class Sample(
        val carSessionActive: Boolean,
        val packet: SpeedReading?,
        val phone: SpeedReading?,
        // Journal only, NEVER a lockout input: comma state
        // "driving" at speed 0 must not lock (Paramesh,
        // 2026-12-17). Only AA + fresh speed >5 mph locks.
        val commaState: String? = null,
        // Authoritative AA connection type (CarConnection).
        // Lock requires this AND a live session (fail open if
        // either is stale/absent); bluetooth never locks.
        // Default unknown/unlocked: omitting the type can
        // never resurrect a leaked session as AA (review r1).
        val aaConnectionType: Int = AaQualityPolicy.AA_TYPE_UNKNOWN,
        val sessionCount: Int = if (carSessionActive) 1 else 0,
        val bluetoothConnected: Boolean = false,
        // Debug provenance (Paramesh, 2026-12-18: show both
        // AA and speed on the Driving screen). aaTypeAgeMs is
        // time since last observed type change in THIS
        // process (-1 = never observed); it does not prove
        // the OS connection itself is fresh.
        val aaTypeAgeMs: Long = -1L,
        val appVersion: String = "unknown",
        // Age of commaState heartbeat stamp; -1 = unknown.
        // Only a FRESH "parked" vetoes lockout (fail open
        // parked, v107/108 live fail 2026-12-19: AA connected,
        // parked, lockout with no reason line).
        val commaStateAgeMs: Long = -1L
    )
    data class Result(
        val locked: Boolean,
        val speedMs: Double,
        val journalLine: String?,
        // One-line deciding inputs, journaled on every
        // transition and overlay show/hide.
        val debugLine: String,
        val reason: String,
        // Structured multi-line form for the Driving screen:
        // REASON + AA/speed header first, then every input.
        val displayLine: String = debugLine
    )

    private var lastLocked = false
    private var lastDebugLine = ""
    private var lastDisplayLine = ""
    private var lastReason = ""

    /** AA transition: clear gate only. lastLocked is kept so
     *  the next update() journals the real transition with
     *  actual aa/aaType/session/bluetooth/speed inputs. */
    @Synchronized
    fun reset() {
        gate.reset()
    }

    @Synchronized
    fun update(sample: Sample, nowMonoMs: Long): Result {
        val picked = pick(sample, nowMonoMs)
        val speedMs = picked?.first?.speedMs ?: 0.0
        val aa = AaQualityPolicy.aaConnected(sample.aaConnectionType)
        // Fail open (v106 live fail, 2026-12-18: no AA, speed
        // 0, lockout): lock ONLY when CarConnection reports a
        // head unit AND a ParamAuto car session is live. Either
        // signal alone can be stale — CarConnection can report
        // background/stale projection with no ParamAuto session,
        // and a session count can leak after AA is gone — so
        // neither alone locks. Bluetooth/comma state never lock.
        val sessionLive = sample.carSessionActive &&
            sample.sessionCount > 0
        // Fail open parked: a fresh comma "parked" heartbeat
        // vetoes lockout even if a speed source erroneously
        // reports >5 mph parked (GPS multipath / stale packet
        // re-stamped at receipt). Comma state still never
        // LOCKS; "parked" only unlocks. Stale parked (age
        // unknown or past window) does not veto, so a lost
        // heartbeat cannot disable lockout while driving.
        // Veto is bounded (review r4 H1): never at highway
        // speed, and never when the comma's own fresh packet
        // speed corroborates moving >5 mph — a contradictory
        // "parked" heartbeat must not unlock driving. It
        // covers the parked glitch: packet 0/absent, phone
        // GPS multipath >5 mph.
        val packetFresh = pickFresher(
            null, sample.packet, nowMonoMs)
        val parkedVeto = sample.commaState?.trim()
            ?.equals("parked", ignoreCase = true) == true &&
            sample.commaStateAgeMs in 0 until PARKED_VETO_MS &&
            speedMs <= PARKED_VETO_MAX_MS &&
            (packetFresh == null || packetFresh.speedMs <=
                AaQualityPolicy.LOCKOUT_SPEED_MS)
        val locked = gate.update(
            aa && sessionLive && !parkedVeto, speedMs, nowMonoMs,
            readingMonoAtMs = picked?.first?.monoAtMs ?: nowMonoMs)
        val reason = when {
            locked -> "aa+session+speed>5"
            !aa -> "aa-off"
            // Only when veto actually suppressed a would-be
            // lock; parked at 0 mph reports speed<=5 (r4 H2).
            parkedVeto && sessionLive && speedMs >
                AaQualityPolicy.LOCKOUT_SPEED_MS ->
                "comma-parked"
            !sessionLive && speedMs >
                AaQualityPolicy.LOCKOUT_SPEED_MS -> "aa-no-session"
            !sessionLive -> "session-off"
            picked == null -> "no-fresh-speed"
            speedMs <= AaQualityPolicy.LOCKOUT_SPEED_MS ->
                "speed<=5"
            else -> "pending-lock"
        }
        val transition = locked != lastLocked
        // Unlocked steady state: no formatting hot path;
        // return last transition debug so overlay-hide
        // journal still names deciding inputs (r4 #2/#3).
        // Reason change must rebuild debug/display: returning
        // last transition debug with a new reason would show
        // a reason that contradicts its own inputs.
        if (!locked && !transition &&
            lastDisplayLine.isNotEmpty() &&
            reason == lastReason)
            return Result(false, speedMs, null,
                lastDebugLine, reason, lastDisplayLine)
        fun age(r: SpeedReading?) =
            r?.let { nowMonoMs - it.monoAtMs }?.toString() ?: "none"
        val speedMph = "%.3f".format(java.util.Locale.US,
            speedMs * Units.MS_TO_MPH)
        val debug = "version=${sample.appVersion.replace(" ", "_")} " +
            "aa=$aa aaType=${sample.aaConnectionType} " +
            "aaTypeAgeMs=${sample.aaTypeAgeMs} " +
            "sessionCount=${sample.sessionCount} " +
            "sessionActive=${sample.carSessionActive} " +
            "bluetooth=${sample.bluetoothConnected} " +
            "speedMph=$speedMph " +
            "thresholdMph=${AaQualityPolicy.LOCKOUT_SPEED_MPH} " +
            "source=${picked?.second ?: "none"} " +
            "packetAgeMs=${age(sample.packet)} " +
            "phoneAgeMs=${age(sample.phone)} " +
            "commaState=${sample.commaState?.trim()
                ?.replace(WHITESPACE_REGEX, "_")
                ?.takeIf { it.isNotEmpty() } ?: "none"} " +
            "commaStateAgeMs=${sample.commaStateAgeMs} " +
            "parkedVeto=$parkedVeto " +
            "locked=$locked reason=$reason"
        val display = "REASON $reason\n" +
            "AA type=${sample.aaConnectionType} " +
            "session=${sample.sessionCount}/${sample.carSessionActive} " +
            "speed=$speedMph mph\n" +
            debug.replace(" ", "\n")
        val prevReason = lastReason
        lastDebugLine = debug
        lastDisplayLine = display
        lastReason = reason
        val vetoOverride = reason == "comma-parked" &&
            prevReason != "comma-parked"
        val line = when {
            transition -> {
                lastLocked = locked
                "driving-mode phone lockout: " +
                    "${if (locked) "on" else "off"} ($debug)"
            }
            // Evidence for root cause (r4 H2): journal every
            // veto that suppresses a fresh >5 mph speed.
            vetoOverride ->
                "driving-mode lockout vetoed parked ($debug)"
            else -> null
        }
        return Result(locked, speedMs, line, debug, reason,
            display)
    }

    companion object {
        /**
         * A reading older than this is stale and cannot lock.
         * 3 s (was 10 s): sources report ~1 Hz, so when speed
         * stops arriving (comma off, GPS stationary with no
         * speed fix) a stale >5 mph reading unlocks within
         * 3 s instead of holding the lockout at speed 0 for
         * 10 s (Paramesh photo, 2026-12-17).
         */
        const val SPEED_FRESH_MS = 3_000L

        /** Fresh "parked" heartbeat veto window. Heartbeat
         *  is ~1 Hz; 15 s tolerates poll gaps while a lost
         *  heartbeat still expires the veto promptly. */
        const val PARKED_VETO_MS = 15_000L
        /** Veto ceiling: above this, speed wins over a
         *  contradictory parked heartbeat. */
        const val PARKED_VETO_MAX_MS = 20.0 * Units.MPH_TO_MS
        private val WHITESPACE_REGEX = Regex("\\s+")

        /** Freshest fresh reading wins; packet wins ties. */
        fun selectSpeedMs(sample: Sample, nowMonoMs: Long): Double =
            pick(sample, nowMonoMs)?.first?.speedMs ?: 0.0

        /** Winning reading + its source name, for the journal. */
        fun pick(
            sample: Sample, nowMonoMs: Long
        ): Pair<SpeedReading, String>? {
            val phone = pickFresher(null, sample.phone, nowMonoMs)
            val best = pickFresher(phone, sample.packet, nowMonoMs)
                ?: return null
            return best to if (best === sample.packet) "packet" else "phone"
        }

        private fun pickFresher(
            best: SpeedReading?, candidate: SpeedReading?,
            nowMonoMs: Long
        ): SpeedReading? {
            if (candidate == null) return best
            val speed = candidate.speedMs
            if (!speed.isFinite() || speed < 0.0) return best
            val age = nowMonoMs - candidate.monoAtMs
            if (age < 0L || age >= SPEED_FRESH_MS) return best
            return if (best == null ||
                candidate.monoAtMs >= best.monoAtMs) candidate else best
        }
    }
}
