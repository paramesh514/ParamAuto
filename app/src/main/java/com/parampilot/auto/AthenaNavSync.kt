package com.parampilot.auto

import android.content.Context
import org.json.JSONObject

/**
 * Comma -> ParamAuto sync for stock openpilot/sunnypilot
 * Navigation (alpha) (Param, 2026-12-25).
 *
 * Athena destination send is one-way; the comma's live state comes
 * back by polling athena JSON-RPC getMessage(service, timeout),
 * which returns the latest cereal message as JSON
 * (ret.to_dict(): {"valid":…, "<service>": {…}}).
 *
 * Cereal schema verified against commaai/openpilot log.capnp:
 * NavInstruction { maneuverPrimaryText, maneuverSecondaryText,
 * maneuverDistance m, maneuverType, maneuverModifier,
 * distanceRemaining m, timeRemaining s, timeRemainingTypical s },
 * NavRoute { coordinates: [{latitude, longitude}] },
 * DeviceState { started, … }. Missing/older fields degrade to
 * waiting, never crash. Coordinates are never journaled.
 *
 * StarPilot Galaxy sync stays primary: this poller runs only for
 * an athena session (manual override / non-StarPilot auto).
 */
object AthenaNavSyncPolicy {

    enum class Phase { WAITING, ROUTING, CLEARED, OFFROAD, STOPPED }

    data class Snapshot(
        val phase: Phase = Phase.WAITING,
        val maneuverText: String = "",
        val maneuverModifier: String = "",
        val maneuverDistanceM: Double? = null,
        val distanceRemainingM: Double? = null,
        val timeRemainingS: Double? = null,
        val routePoints: Int = 0,
        val started: Boolean? = null,
        /** Internal reroute signature; never journaled raw. */
        val routeSignature: Int = 0,
        val gpsWarning: String? = null,
        val gpsSource: String? = null
    ) {
        val terminal: Boolean
            get() = phase == Phase.CLEARED || phase == Phase.OFFROAD ||
                phase == Phase.STOPPED

        /** Shared phone/car cue line. */
        fun cue(destinationName: String?): String = when (phase) {
            Phase.ROUTING -> {
                val turn = maneuverText.ifBlank { "Continue" }
                val dist = maneuverDistanceM?.let {
                    " in ${formatDistance(it)}"
                } ?: ""
                val eta = timeRemainingS?.takeIf { it > 0 }?.let {
                    " · ${formatDuration(it)} left"
                } ?: ""
                "$turn$dist$eta (comma)" +
                    (gpsWarning?.let { " · ⚠ $it" } ?: "")
            }
            Phase.WAITING ->
                "Sent to comma — waiting for guidance" +
                    (destinationName?.let { " to $it" } ?: "")
            Phase.CLEARED -> "Comma navigation ended"
            Phase.OFFROAD -> "Comma parked — navigation cleared"
            Phase.STOPPED -> "Comma sync stopped"
        }
    }

    data class Poll(
        val instructionValid: Boolean,
        val maneuverText: String = "",
        val maneuverModifier: String = "",
        val maneuverDistanceM: Double? = null,
        val distanceRemainingM: Double? = null,
        val timeRemainingS: Double? = null,
        val routePoints: Int = 0,
        val routeSignature: Int = 0,
        val started: Boolean? = null
    )

    data class Transition(
        val snapshot: Snapshot,
        /** Journal line when phase/reroute changed, else null. */
        val journal: String?,
        val rerouted: Boolean = false
    )

    /**
     * Pure reducer. [hadRouting] distinguishes arrival/cancel
     * (instruction+route empty AFTER routing) from waiting for the
     * comma to route at all (sent != guidance: 403/401/no-token
     * commas stay WAITING, never fake ROUTING).
     */
    fun reduce(prev: Snapshot, poll: Poll, hadRouting: Boolean): Transition {
        if (poll.started == false) {
            val next = prev.copy(
                phase = Phase.OFFROAD, started = false, routePoints = 0
            )
            return Transition(next,
                if (prev.phase != Phase.OFFROAD)
                    "athena sync: offroad, comma cleared destination"
                else null)
        }
        val routing = poll.instructionValid && poll.routePoints > 0 &&
            (poll.maneuverText.isNotBlank() ||
                (poll.distanceRemainingM ?: 0.0) > 0.0)
        if (routing) {
            val rerouted = hadRouting && (
                (prev.routeSignature != 0 && poll.routeSignature != 0 &&
                    prev.routeSignature != poll.routeSignature) ||
                ((poll.distanceRemainingM ?: 0.0) >
                    (prev.distanceRemainingM ?: 0.0) + 500.0 &&
                    prev.distanceRemainingM != null)
                )
            val next = Snapshot(
                phase = Phase.ROUTING,
                maneuverText = poll.maneuverText,
                maneuverModifier = poll.maneuverModifier,
                maneuverDistanceM = poll.maneuverDistanceM,
                distanceRemainingM = poll.distanceRemainingM,
                timeRemainingS = poll.timeRemainingS,
                routePoints = poll.routePoints,
                started = poll.started,
                routeSignature = poll.routeSignature
            )
            return Transition(next, when {
                prev.phase != Phase.ROUTING ->
                    "athena sync: comma routing " +
                        "remainingM=${poll.distanceRemainingM?.toInt() ?: -1} " +
                        "etaS=${poll.timeRemainingS?.toInt() ?: -1}"
                rerouted -> "athena sync: comma rerouted"
                else -> null
            }, rerouted = rerouted)
        }
        val bothEmpty = !poll.instructionValid &&
            poll.routePoints == 0
        if (hadRouting && !bothEmpty) {
            // Half-empty poll (one service timed out) is not
            // arrival/cancel: keep routing state. CLEARED only
            // when instruction AND route are both empty.
            return Transition(prev, null)
        }
        if (hadRouting) {
            val arrived = (prev.distanceRemainingM ?: Double.MAX_VALUE) <=
                ARRIVAL_REMAINING_M
            val next = prev.copy(phase = Phase.CLEARED, routePoints = 0)
            return Transition(next,
                if (prev.phase != Phase.CLEARED)
                    "athena sync: comma " +
                        if (arrived) "arrived, navigation ended"
                        else "cleared destination (cancel/restart)"
                else null)
        }
        val next = prev.copy(
            phase = Phase.WAITING, started = poll.started,
            routePoints = poll.routePoints
        )
        return Transition(next,
            if (prev.phase != Phase.WAITING)
                "athena sync: waiting for comma guidance (sent, no route yet)"
            else null)
    }

    /** Backoff: 5s base doubling to 60s cap on error streak. */
    fun pollDelayMs(errorStreak: Int): Long =
        if (errorStreak <= 0) BASE_POLL_MS
        else minOf(MAX_POLL_MS, BASE_POLL_MS shl minOf(errorStreak, 4))

    /** Auth/method errors never heal by polling: stop. */
    fun isPermanentError(httpCode: Int?, methodNotFound: Boolean): Boolean =
        methodNotFound || httpCode == 401 || httpCode == 403

    fun formatDistance(meters: Double): String =
        if (meters < 160) {
            "${maxOf(50, (meters * 3.28084 / 50).toInt() * 50)} ft"
        } else {
            "%.1f mi".format(java.util.Locale.US, meters / 1609.34)
        }

    fun formatDuration(seconds: Double): String {
        val min = maxOf(1, (seconds / 60).toInt())
        return if (min < 60) "$min min"
        else "${min / 60} h ${min % 60} min"
    }

    const val BASE_POLL_MS = 5_000L
    const val MAX_POLL_MS = 60_000L
    const val ARRIVAL_REMAINING_M = 300.0

    /** Parse one getMessage result envelope for [service]. */
    fun serviceObject(result: JSONObject?, service: String): JSONObject? {
        if (result == null) return null
        return result.optJSONObject(service)
            ?: result.optJSONObject("result")?.optJSONObject(service)
    }

    fun messageValid(result: JSONObject?): Boolean =
        result?.optBoolean("valid", false) == true ||
            result?.optJSONObject("result")?.optBoolean("valid", false) == true

    fun parsePoll(
        instruction: JSONObject?, route: JSONObject?,
        device: JSONObject?
    ): Poll {
        val ins = serviceObject(instruction, "navInstruction")
        val rte = serviceObject(route, "navRoute")
        val dev = serviceObject(device, "deviceState")
        val coords = rte?.optJSONArray("coordinates")
        val points = coords?.length() ?: 0
        // Signature from count + endpoints only; coordinates
        // themselves are never stored or journaled.
        // Destination fingerprint only: route shrinks from the
        // front while driving, so count/start must not signal
        // reroute. Reroute = destination change or remaining
        // distance jumping up (see reduce).
        var signature = 0
        if (coords != null && points > 0) {
            val last = coords.optJSONObject(points - 1)
            signature = ((last?.optDouble("latitude", 0.0) ?: 0.0) * 1e5).toInt()
            signature = 31 * signature +
                ((last?.optDouble("longitude", 0.0) ?: 0.0) * 1e5).toInt()
            if (signature == 0) signature = 1
        }
        fun num(obj: JSONObject?, key: String): Double? =
            obj?.takeIf { it.has(key) && !it.isNull(key) }
                ?.optDouble(key)?.takeIf { it.isFinite() }
        return Poll(
            instructionValid = messageValid(instruction) && ins != null,
            maneuverText = ins?.optString("maneuverPrimaryText").orEmpty(),
            maneuverModifier = ins?.optString("maneuverModifier").orEmpty(),
            maneuverDistanceM = num(ins, "maneuverDistance"),
            distanceRemainingM = num(ins, "distanceRemaining"),
            timeRemainingS = num(ins, "timeRemaining"),
            routePoints = points,
            routeSignature = if (points > 0) signature else 0,
            started = dev?.takeIf { it.has("started") }
                ?.optBoolean("started")
        )
    }
}


/**
 * Local best-source GPS while stock navigation is active.
 * Phone GPS does NOT feed navd (stock has no injection RPC);
 * it only drives ParamAuto map/ETA display and the mismatch
 * warning when comma GPS disagrees, meaning stock routing
 * origin may be wrong.
 */
object AthenaGpsSyncPolicy {
    const val MISMATCH_BASE_M = 150.0
    const val SUSTAINED_POLLS = 3
    const val COMMA_GOOD_ACCURACY_M = 50.0
    const val COMMA_STALE_MS = 10_000L

    data class Result(
        val best: GpsPosition?,
        val source: String?,
        val mismatchM: Double?,
        val warning: String?,
        val sustainedCount: Int,
        val journal: String?
    )

    fun distanceM(a: GpsPosition, b: GpsPosition): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(b.latitude - a.latitude)
        val dLng = Math.toRadians(b.longitude - a.longitude)
        val s = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(Math.toRadians(a.latitude)) *
            Math.cos(Math.toRadians(b.latitude)) *
            Math.sin(dLng / 2) * Math.sin(dLng / 2)
        return 2 * r * Math.asin(minOf(1.0, Math.sqrt(s)))
    }

    fun evaluate(
        comma: GpsPosition?, commaAgeMs: Long?,
        phone: GpsPosition?, phoneAgeMs: Long?,
        prevSustained: Int, prevWarning: Boolean
    ): Result {
        val commaGood = comma != null && comma.hasFix &&
            (commaAgeMs == null || commaAgeMs <= COMMA_STALE_MS) &&
            (comma.accuracyM == null ||
                comma.accuracyM <= COMMA_GOOD_ACCURACY_M)
        val phoneGood = phone != null && phone.hasFix &&
            (phoneAgeMs == null || phoneAgeMs <= COMMA_STALE_MS)
        val phoneBetter = phoneGood && (!commaGood ||
            ((phone!!.accuracyM ?: Double.MAX_VALUE) * 2 <
                (comma?.accuracyM ?: 0.0)))
        val best = when {
            phoneBetter -> phone
            commaGood -> comma
            phoneGood -> phone
            comma?.hasFix == true -> comma
            else -> phone?.takeIf { it.hasFix }
        }
        val source = when (best) {
            null -> null
            phone -> "phone"
            else -> "comma"
        }
        val mismatch = if (comma?.hasFix == true &&
            phone?.hasFix == true &&
            (phoneAgeMs == null || phoneAgeMs <= COMMA_STALE_MS)
        ) distanceM(comma, phone) else null
        val threshold = MISMATCH_BASE_M +
            (comma?.accuracyM ?: 0.0) + (phone?.accuracyM ?: 0.0)
        val staleComma = comma == null || !comma.hasFix ||
            (commaAgeMs != null && commaAgeMs > COMMA_STALE_MS)
        val bad = staleComma ||
            (mismatch != null && mismatch > threshold)
        val sustained = if (bad) prevSustained + 1 else 0
        val warning = if (sustained >= SUSTAINED_POLLS) {
            if (staleComma) {
                "comma GPS stale/no fix — stock routing origin may be wrong"
            } else {
                "phone/comma GPS differ ${mismatch?.toInt()} m — " +
                    "stock routing origin may be wrong"
            }
        } else null
        val journal = when {
            warning != null && !prevWarning ->
                "athena gps sync: mismatch warning " +
                    "distM=${mismatch?.toInt() ?: -1} " +
                    "commaAgeMs=${commaAgeMs ?: -1} " +
                    "phoneAgeMs=${phoneAgeMs ?: -1} " +
                    "commaAccM=${comma?.accuracyM?.toInt() ?: -1} " +
                    "phoneAccM=${phone?.accuracyM?.toInt() ?: -1} " +
                    "best=$source"
            warning == null && prevWarning ->
                "athena gps sync: back in sync best=$source"
            else -> null
        }
        return Result(best, source, mismatch, warning, sustained, journal)
    }

    fun parseCommaGps(payload: JSONObject?): GpsPosition? {
        val obj = AthenaNavSyncPolicy.serviceObject(
            payload, "gpsLocationExternal"
        ) ?: AthenaNavSyncPolicy.serviceObject(payload, "gpsLocation")
            ?: return null
        return GpsPosition.fromJson(
            obj, obj.optDouble("speed", 0.0),
            defaultHasFix = obj.optBoolean("hasFix", false)
        )?.copy(
            hasFix = obj.optBoolean("hasFix", false),
            sourceTag = "comma"
        )
    }
}

/**
 * Polling loop. Starts on athena send success, stops on
 * arrival/cancel/offroad/permanent error/local cancel. One
 * thread, generation-guarded so a superseded trip cannot write
 * state for the new one.
 */
object AthenaNavSync {

    @Volatile var snapshot: AthenaNavSyncPolicy.Snapshot =
        AthenaNavSyncPolicy.Snapshot(
            phase = AthenaNavSyncPolicy.Phase.STOPPED
        )
        private set

    private val lock = Any()
    @Volatile private var generation = 0L
    @Volatile private var thread: Thread? = null
    @Volatile private var lastPhoneGps: GpsPosition? = null
    @Volatile private var lastPhoneGpsAtMs = 0L

    fun start(context: Context) {
        val appContext = context.applicationContext
        val gen: Long
        val previous: Thread?
        synchronized(lock) {
            generation++
            gen = generation
            snapshot = AthenaNavSyncPolicy.Snapshot()
            lastPhoneGps = null
            lastPhoneGpsAtMs = 0L
            previous = thread
        }
        previous?.interrupt()
        val t = Thread({ loop(appContext, gen) }, "athena-nav-sync")
        t.isDaemon = true
        synchronized(lock) {
            if (generation != gen) return
            thread = t
        }
        t.start()
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV, "athena sync: polling started"
        )
    }

    fun stop(reason: String) {
        val toInterrupt: Thread?
        synchronized(lock) {
            generation++
            snapshot = snapshot.copy(
                phase = AthenaNavSyncPolicy.Phase.STOPPED
            )
            lastPhoneGps = null
            lastPhoneGpsAtMs = 0L
            toInterrupt = thread
            thread = null
        }
        toInterrupt?.interrupt()
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV, "athena sync: polling stopped ($reason)"
        )
    }

    private fun stopIfCurrent(gen: Long, reason: String): Boolean {
        val toInterrupt: Thread?
        synchronized(lock) {
            if (generation != gen) return false
            generation++
            snapshot = snapshot.copy(
                phase = AthenaNavSyncPolicy.Phase.STOPPED
            )
            lastPhoneGps = null
            lastPhoneGpsAtMs = 0L
            toInterrupt = thread
            thread = null
        }
        toInterrupt?.interrupt()
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "athena sync: polling stopped ($reason)"
        )
        return true
    }

    private fun loop(context: Context, gen: Long) {
        var hadRouting = false
        var errorStreak = 0
        var gpsSustained = 0
        while (gen == generation) {
            val store = AthenaNavStore.create(context)
            if (!store.sessionActive() || !store.isConfigured()) {
                stopIfCurrent(gen, "session ended")
                return
            }
            // Galaxy fresh = StarPilot primary owns navigation;
            // never double-drive with athena polling.
            if (AthenaNavSender.resolution(context).target !=
                NavTarget.ATHENA
            ) {
                stopIfCurrent(gen, "not athena engine")
                return
            }
            val dongle = store.dongleId().orEmpty()
            val jwt = store.jwt().orEmpty()
            val client = AthenaNavClient()
            val instruction = client.getMessage(
                dongle, jwt, "navInstruction", GET_MESSAGE_TIMEOUT_MS
            )
            if (gen != generation) return
            val failure = listOf(instruction).firstOrNull { !it.ok }
            if (failure != null) {
                if (AthenaNavSyncPolicy.isPermanentError(
                        failure.httpCode, failure.methodNotFound
                    )
                ) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "athena sync: permanent error " +
                            "http=${failure.httpCode ?: "-"} " +
                            "methodNotFound=${failure.methodNotFound}, stopping"
                    )
                    stopIfCurrent(gen, "permanent error")
                    return
                }
                errorStreak++
                if (errorStreak == 1) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "athena sync: poll failed http=" +
                            "${failure.httpCode ?: "-"}, backing off"
                    )
                }
                sleep(AthenaNavSyncPolicy.pollDelayMs(errorStreak))
                continue
            }
            val route = client.getMessage(
                dongle, jwt, "navRoute", GET_MESSAGE_TIMEOUT_MS
            )
            val device = client.getMessage(
                dongle, jwt, "deviceState", GET_MESSAGE_TIMEOUT_MS
            )
            var gps = client.getMessage(
                dongle, jwt, "gpsLocationExternal",
                GET_MESSAGE_TIMEOUT_MS
            )
            if (AthenaGpsSyncPolicy.parseCommaGps(gps.payload)
                    ?.hasFix != true
            ) {
                gps = client.getMessage(
                    dongle, jwt, "gpsLocation", GET_MESSAGE_TIMEOUT_MS
                )
            }
            if (gen != generation) return
            val partialFailure = listOf(route, device)
                .firstOrNull { !it.ok }
            if (partialFailure != null) {
                // Transient route/device blip must not read as
                // comma cleared the destination.
                if (AthenaNavSyncPolicy.isPermanentError(
                        partialFailure.httpCode,
                        partialFailure.methodNotFound
                    )
                ) {
                    stopIfCurrent(gen, "permanent error")
                    return
                }
                errorStreak++
                sleep(AthenaNavSyncPolicy.pollDelayMs(errorStreak))
                continue
            }
            errorStreak = 0
            NavStateManager.noteAthenaContact()
            val poll = AthenaNavSyncPolicy.parsePoll(
                instruction.payload, route.payload, device.payload
            )
            val transition = AthenaNavSyncPolicy.reduce(
                snapshot, poll, hadRouting
            )
            val commaGps = AthenaGpsSyncPolicy.parseCommaGps(gps.payload)
            val phoneGps = NavStateManager.currentGps
                ?.takeIf { it.sourceTag == "phone" } ?: lastPhoneGps
            if (phoneGps != null &&
                phoneGps !== lastPhoneGps
            ) {
                lastPhoneGps = phoneGps
                lastPhoneGpsAtMs = android.os.SystemClock.elapsedRealtime()
            }
            val phoneAgeMs = if (lastPhoneGpsAtMs > 0) {
                android.os.SystemClock.elapsedRealtime() -
                    lastPhoneGpsAtMs + (phoneGps?.fixAgeMs ?: 0L)
            } else phoneGps?.fixAgeMs
            val gpsResult = AthenaGpsSyncPolicy.evaluate(
                commaGps, commaGps?.fixAgeMs,
                phoneGps, phoneAgeMs,
                gpsSustained, snapshot.gpsWarning != null
            )
            gpsSustained = gpsResult.sustainedCount
            synchronized(lock) {
                if (generation != gen) return
                snapshot = transition.snapshot.copy(
                    gpsWarning = gpsResult.warning,
                    gpsSource = gpsResult.source
                )
                if (gpsResult.best != null) {
                    // Display only: phone GPS never feeds navd.
                    NavStateManager.currentGps = gpsResult.best
                }
            }
            gpsResult.journal?.let {
                ConnectionJournal.record(ConnectionJournal.CAT_NAV, it)
            }
            if (transition.snapshot.phase ==
                AthenaNavSyncPolicy.Phase.ROUTING
            ) hadRouting = true
            transition.journal?.let {
                ConnectionJournal.record(ConnectionJournal.CAT_NAV, it)
            }
            if (gen == generation) publish(context)
            if (transition.snapshot.terminal) {
                // Comma cleared/arrived/offroad: reconcile local
                // athena state, never resurrect/resend.
                synchronized(lock) {
                    if (generation == gen) {
                        AthenaNavStore.create(context)
                            .setSessionActive(false)
                    }
                }
                stopIfCurrent(
                    gen, transition.snapshot.phase.name.lowercase()
                )
                return
            }
            sleep(AthenaNavSyncPolicy.BASE_POLL_MS)
        }
    }

    private fun publish(context: Context) {
        val dest = NavStateManager.activeDestination
        NavStateManager.activeTurnCue = snapshot.cue(dest?.name)
        NavStateManager.notifyChanged()
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private const val GET_MESSAGE_TIMEOUT_MS = 2_000
}
