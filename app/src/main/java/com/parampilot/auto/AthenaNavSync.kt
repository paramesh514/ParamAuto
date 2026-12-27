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
/** Display authority in Comma Connect mode (live bug 123,
 *  2026-12-25): athena routing drives route/banner/marker even
 *  when a local destination exists and the phone route was
 *  discarded. Local destination presence must not gate it. */
object CommaConnectDisplayPolicy {
    data class Decision(val showRoute: Boolean, val showBanner: Boolean, val carMarkerLive: Boolean)
    fun decide(mode: String, snap: AthenaNavSyncPolicy.Snapshot, hasLocalDestination: Boolean, athenaPresent: Boolean, externalConfirmed: Boolean = false): Decision {
        val cc = mode == CommaClient.MODE_COMMA_CONNECT
        val routing = snap.phase == AthenaNavSyncPolicy.Phase.ROUTING
        // Bug 128: comma routing with no local destination is
        // external/stale until user confirms; never auto-guide.
        val guidanceAllowed = hasLocalDestination || externalConfirmed
        return Decision(
            showRoute = cc && routing && guidanceAllowed && snap.routeCoordinates.size >= 2,
            // Live bug 124 (2026-12-26): WAITING/IDLE must never
            // raise the maneuver banner. It anchored at the same
            // top offset as search and covered the search bar +
            // Home/Work chips on phone, and on car it flipped the
            // template to navigating, hiding Search/Home/Work.
            // Waiting is compact status (chip/pill), not a banner;
            // only real ROUTING guidance earns the banner.
            showBanner = cc && routing && guidanceAllowed,
            carMarkerLive = cc && athenaPresent && (snap.gpsFix || routing || snap.commaGps != null)
        )
    }

    /** Banner top margin (px): below the measured search stack
     *  (search + chips + any open results) when search is on
     *  screen, else the default top offset. Search stays
     *  reachable even for an external comma destination where
     *  no local destination hides the search bar. */
    fun bannerTopOffsetPx(searchBottomPx: Int, defaultPx: Int, gapPx: Int): Int =
        if (searchBottomPx > 0) searchBottomPx + gapPx else defaultPx
}

/** Confirmation gate for comma destinations not started by
 *  ParamAuto (bug 128: stale comma destination auto-guided,
 *  ETA X could not clear it). Pure; owner lock in NavStateManager. */
class ExternalCommaDestinationGate {
    data class Offer(val signature: Int, val distanceRemainingM: Double?,
        val timeRemainingS: Double?, val maneuverText: String) {
        fun summaryText(): String {
            val parts = buildList {
                distanceRemainingM?.takeIf { it.isFinite() && it >= 0.0 }?.let {
                    add("${AthenaNavSyncPolicy.formatDistance(it)} left") }
                timeRemainingS?.takeIf { it.isFinite() && it > 0.0 }?.let {
                    add(AthenaNavSyncPolicy.formatDuration(it)) }
            }
            return if (parts.isEmpty()) "active route" else parts.joinToString(", ")
        }
    }
    var pendingOffer: Offer? = null; private set
    var confirmedSignature: Int? = null; private set
    private var confirmedEndpoint: GpsPosition? = null
    var dismissedSignature: Int? = null; private set
    private var dismissedRemainingM: Double? = null
    var clearInFlight: Boolean = false; private set

    fun effectiveSignature(snap: AthenaNavSyncPolicy.Snapshot): Int {
        if (snap.routeSignature != 0) return snap.routeSignature
        val h = "${snap.maneuverText}|${snap.maneuverSecondaryText}".hashCode()
        return if (h != 0) h else -1
    }
    fun isConfirmed(snap: AthenaNavSyncPolicy.Snapshot): Boolean {
        if (snap.phase != AthenaNavSyncPolicy.Phase.ROUTING) return false
        val c = confirmedSignature ?: return false
        if (effectiveSignature(snap) == c) return true
        val a = confirmedEndpoint; val b = snap.routeCoordinates.lastOrNull()
        return a != null && b != null &&
            AthenaGpsSyncPolicy.distanceM(a, b) <= SAME_ENDPOINT_TOLERANCE_M
    }
    fun onSnapshot(snap: AthenaNavSyncPolicy.Snapshot,
        hasLocalDestination: Boolean): String? {
        if (snap.phase != AthenaNavSyncPolicy.Phase.ROUTING) {
            val had = pendingOffer != null || confirmedSignature != null ||
                dismissedSignature != null
            pendingOffer = null; confirmedSignature = null; confirmedEndpoint = null
            // STOPPED is local poller lifecycle, not comma
            // clearance: preserve dismissed (review r3).
            if (!clearInFlight &&
                snap.phase != AthenaNavSyncPolicy.Phase.STOPPED) {
                dismissedSignature = null; dismissedRemainingM = null }
            return if (had) "comma external dest: reset (phase=${snap.phase})" else null
        }
        if (hasLocalDestination) { pendingOffer = null; return null }
        val sig = effectiveSignature(snap)
        if (isConfirmed(snap)) {
            confirmedSignature = sig
            snap.routeCoordinates.lastOrNull()?.let { confirmedEndpoint = it }
            pendingOffer = null; return null
        }
        if (dismissedSignature == sig && !clearInFlight) {
            val prev = dismissedRemainingM; val cur = snap.distanceRemainingM
            if (prev != null && cur != null && cur > prev + NEW_TRIP_JUMP_M) {
                dismissedSignature = null; dismissedRemainingM = null
            } else {
                if (cur != null && (prev == null || cur < prev)) dismissedRemainingM = cur
                pendingOffer = null; return null
            }
        }
        if (dismissedSignature == sig) { pendingOffer = null; return null }
        val prevSig = pendingOffer?.signature
        pendingOffer = Offer(sig, snap.distanceRemainingM,
            snap.timeRemainingS, snap.maneuverText)
        return if (prevSig != sig)
            "comma external dest: suppressed pending confirmation sig=$sig " +
            "remainingM=${snap.distanceRemainingM?.toInt() ?: -1} source=comma-external"
        else null
    }
    fun confirm(sig: Int, endpoint: GpsPosition?): Boolean {
        if (pendingOffer?.signature != sig && confirmedSignature != sig) return false
        confirmedSignature = sig; confirmedEndpoint = endpoint
        dismissedSignature = null; dismissedRemainingM = null; pendingOffer = null
        return true
    }
    fun dismiss(sig: Int, remainingM: Double?) {
        if (pendingOffer?.signature == sig) pendingOffer = null
        if (confirmedSignature == sig) { confirmedSignature = null; confirmedEndpoint = null }
        dismissedSignature = sig; dismissedRemainingM = remainingM
    }
    fun beginClear(sig: Int, remainingM: Double?) {
        clearInFlight = true; dismiss(sig, remainingM)
    }
    fun finishClear(sig: Int, ok: Boolean) {
        clearInFlight = false
        // Keep dismissed until comma-observed non-ROUTING
        // (onSnapshot resets) or remaining jump: lagging
        // ROUTING poll must not re-offer just-cleared trip.
        if (dismissedSignature == null) dismissedSignature = sig
    }
    fun onLocalDestinationStarted() {
        pendingOffer = null; confirmedSignature = null; confirmedEndpoint = null
        dismissedSignature = null; dismissedRemainingM = null
    }
    fun onUserCleared(snap: AthenaNavSyncPolicy.Snapshot) {
        if (clearInFlight) return
        pendingOffer = null; confirmedSignature = null; confirmedEndpoint = null
        if (snap.phase == AthenaNavSyncPolicy.Phase.ROUTING) {
            dismissedSignature = effectiveSignature(snap)
            dismissedRemainingM = snap.distanceRemainingM
        } else { dismissedSignature = null; dismissedRemainingM = null }
    }
    companion object {
        const val SAME_ENDPOINT_TOLERANCE_M = 50.0
        const val NEW_TRIP_JUMP_M = 500.0
    }
}

/** Paramesh rules (2026-12-26): "If comma connect is online
 *  don't use phone routing. Because we can't push from phone
 *  to comma." Strengthened same day: "No phone route until
 *  comma connect works" — in Comma Connect MODE, never phone
 *  route, even when athena presence expires / offline flap
 *  (live 125: app backgrounded, 180s TTL expired, resume
 *  fetched a phone route 2s before athena contact returned,
 *  then ETA/TBT vanished). Destination goes only via athena;
 *  route/TBT/ETA only from comma getMessage. Phone routing
 *  only after an explicit mode change away from Comma
 *  Connect (phone-only / no comma / other transport). */
object CommaConnectRoutingPolicy {
    fun commaConnectMode(mode: String): Boolean =
        mode == CommaClient.MODE_COMMA_CONNECT

    /** Status only: fresh athena contact right now. Never a
     *  routing-authority input. */
    fun commaConnectOnline(mode: String, athenaPresent: Boolean): Boolean =
        commaConnectMode(mode) && athenaPresent

    fun phoneRoutingAllowed(mode: String): Boolean =
        !commaConnectMode(mode)
}

object AthenaNavSyncPolicy {

    enum class Phase { IDLE, WAITING, ROUTING, CLEARED, OFFROAD, STOPPED }

    data class Snapshot(
        val phase: Phase = Phase.WAITING,
        val maneuverText: String = "",
        val maneuverSecondaryText: String = "",
        val maneuverType: String = "",
        val maneuverModifier: String = "",
        val maneuverDistanceM: Double? = null,
        val distanceRemainingM: Double? = null,
        val timeRemainingS: Double? = null,
        val routePoints: Int = 0,
        val started: Boolean? = null,
        /** Internal reroute signature; never journaled raw. */
        val routeSignature: Int = 0,
        val gpsWarning: String? = null,
        val gpsSource: String? = null,
        /** Comma route polyline (internal only, never journaled). */
        val routeCoordinates: List<GpsPosition> = emptyList(),
        /** Latest comma GPS; last-known kept when fix is lost. */
        val commaGps: GpsPosition? = null,
        val gpsFix: Boolean = false,
        val updatedAtMs: Long = 0L
    ) {
        val terminal: Boolean
            get() = phase == Phase.CLEARED || phase == Phase.OFFROAD ||
                phase == Phase.STOPPED

        /** Banner line 1 (ROUTING only): maneuver + distance.
         *  Structured lines wrap instead of truncating the old
         *  single cue line to "Comma Connect — wa…" (124). */
        fun bannerTitle(): String {
            val turn = maneuverText.ifBlank { "Continue" }
            val dist = maneuverDistanceM?.takeIf { it > 0 }?.let {
                " in ${formatDistance(it)}"
            } ?: ""
            return "$turn$dist"
        }

        /** Banner line 2 (ROUTING only): road · remaining · ETA. */
        fun bannerSubtitle(): String? {
            val parts = mutableListOf<String>()
            // Warning first: 2-line ellipsize must not hide it.
            gpsWarning?.takeIf { it.isNotBlank() }
                ?.let { parts += "⚠ $it" }
            maneuverSecondaryText.takeIf { it.isNotBlank() }
                ?.let { parts += it }
            distanceRemainingM?.takeIf { it > 0 }?.let {
                parts += "${formatDistance(it)} remaining"
            }
            timeRemainingS?.takeIf { it > 0 }?.let {
                parts += "${formatDuration(it)} left"
            }
            return parts.takeIf { it.isNotEmpty() }
                ?.joinToString(" · ")
        }

        /** Honest ETA-bar text while comma guidance is not
         *  ROUTING yet (live 125: "Arrival time unavailable"
         *  hid that the comma was simply parked / navd off).
         *  Never a fabricated ETA, never phone ETA in
         *  Comma Connect mode. */
        fun etaWaitingText(
            hasDestination: Boolean,
            athenaOnline: Boolean
        ): Pair<String, String> {
            // A just-tapped destination must never read "no
            // destination" / "GPS no fix" while the first poll
            // is still out, the prior trip is CLEARED, or the
            // comma is offline/unconfigured (review HIGH 1).
            // Comma-originated trip: no local destination,
            // but WAITING/ROUTING proves one exists on the
            // comma — offline must not read as GPS/route
            // not ready (re-review MED 2).
            if (!athenaOnline && (hasDestination ||
                    phase == Phase.WAITING ||
                    phase == Phase.ROUTING))
                return "Waiting for comma" to
                    "Comma offline or not yet responding"
            if (hasDestination &&
                (phase == Phase.IDLE || phase == Phase.CLEARED))
                return "Waiting for comma guidance" to
                    "Sending destination to comma…"
            return when (phase) {
                Phase.OFFROAD -> "Waiting for comma guidance" to
                    "Comma parked — guidance starts when driving"
                Phase.WAITING -> "Waiting for comma guidance" to
                    if (!gpsFix) "Comma GPS no fix yet"
                    else "Comma route not ready yet"
                Phase.IDLE -> "Comma Connect" to
                    if (gpsFix) "Location live, no destination"
                    else "Comma GPS no fix yet"
                Phase.CLEARED -> "Comma navigation ended" to
                    "Destination cleared on comma"
                Phase.STOPPED -> "Comma Connect" to "Sync stopped"
                Phase.ROUTING -> "Waiting for comma guidance" to
                    "Comma route not ready yet"
            }
        }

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
                val remain = distanceRemainingM?.takeIf { it > 0 }?.let {
                    " · ${formatDistance(it)} remaining"
                } ?: ""
                val road = maneuverSecondaryText.takeIf { it.isNotBlank() }
                    ?.let { " · $it" } ?: ""
                "$turn$dist$road$remain$eta (Comma Connect)" +
                    (gpsWarning?.let { " · ⚠ $it" } ?: "")
            }
            Phase.IDLE -> if (gpsFix)
                "Comma Connect — location live, no destination"
            else "Comma Connect — comma GPS no fix, waiting"
            Phase.WAITING ->
                "Comma Connect — waiting for guidance" +
                    (destinationName?.let { " to $it" } ?: "") +
                    if (!gpsFix) " · comma GPS no fix" else ""
            Phase.CLEARED -> "Comma navigation ended"
            Phase.OFFROAD -> "Comma parked — navigation cleared"
            Phase.STOPPED -> "Comma sync stopped"
        }
    }

    data class Poll(
        val instructionValid: Boolean,
        val maneuverText: String = "",
        val maneuverSecondaryText: String = "",
        val maneuverType: String = "",
        val maneuverModifier: String = "",
        val maneuverDistanceM: Double? = null,
        val distanceRemainingM: Double? = null,
        val timeRemainingS: Double? = null,
        val routePoints: Int = 0,
        val routeSignature: Int = 0,
        val started: Boolean? = null,
        val routeCoordinates: List<GpsPosition> = emptyList(),
        val commaGps: GpsPosition? = null,
        val sessionActive: Boolean = true,
        val nowMs: Long = 0L,
        /** navRoute answered TimeoutError (not publishing):
         *  payload is absent, NOT an empty route — preserve
         *  the previous polyline (re-review MED 3). */
        val routeStale: Boolean = false,
        /** deviceState not publishing: preserve previous
         *  started instead of reading unknown/offroad. */
        val deviceStale: Boolean = false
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
        // Not-publishing sub-polls preserve, never clear:
        // deviceState timeout keeps prior started (no fake
        // OFFROAD), navRoute timeout keeps prior polyline
        // (no flicker / fake arrival).
        val effectiveStarted =
            if (poll.deviceStale) prev.started else poll.started
        if (effectiveStarted == false) {
            val next = prev.copy(
                maneuverText = "", maneuverSecondaryText = "",
                maneuverType = "", maneuverModifier = "",
                maneuverDistanceM = null, distanceRemainingM = null,
                timeRemainingS = null, routeSignature = 0,
                gpsWarning = null,
                phase = Phase.OFFROAD, started = false, routePoints = 0,
                routeCoordinates = emptyList(),
                commaGps = poll.commaGps?.takeIf { it.hasFix } ?: prev.commaGps,
                gpsFix = poll.commaGps?.hasFix == true,
                updatedAtMs = poll.nowMs
            )
            return Transition(next,
                if (prev.phase != Phase.OFFROAD)
                    "athena sync: offroad, comma cleared destination"
                else null)
        }
        val effectiveRoutePoints = if (poll.routeStale)
            prev.routePoints else poll.routePoints
        val routing = poll.instructionValid &&
            effectiveRoutePoints > 0 &&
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
                maneuverSecondaryText = poll.maneuverSecondaryText,
                maneuverType = poll.maneuverType,
                maneuverModifier = poll.maneuverModifier,
                maneuverDistanceM = poll.maneuverDistanceM,
                distanceRemainingM = poll.distanceRemainingM,
                timeRemainingS = poll.timeRemainingS,
                routePoints = effectiveRoutePoints,
                started = effectiveStarted,
                routeSignature = if (poll.routeStale)
                    prev.routeSignature else poll.routeSignature,
                routeCoordinates = if (poll.routeStale)
                    prev.routeCoordinates else poll.routeCoordinates,
                commaGps = poll.commaGps?.takeIf { it.hasFix } ?: prev.commaGps,
                gpsFix = poll.commaGps?.hasFix == true,
                updatedAtMs = poll.nowMs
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
        // A stale (not-publishing) route is unknown, not
        // empty: it cannot prove arrival/cancel.
        val bothEmpty = !poll.instructionValid &&
            !poll.routeStale && poll.routePoints == 0
        if (hadRouting && !bothEmpty) {
            // Half-empty poll (one service timed out) is not
            // arrival/cancel: keep routing state. CLEARED only
            // when instruction AND route are both empty.
            return Transition(prev, null)
        }
        if (hadRouting) {
            val arrived = (prev.distanceRemainingM ?: Double.MAX_VALUE) <=
                ARRIVAL_REMAINING_M
            val next = prev.copy(
                maneuverText = "", maneuverSecondaryText = "",
                maneuverType = "", maneuverModifier = "",
                maneuverDistanceM = null, distanceRemainingM = null,
                timeRemainingS = null, routeSignature = 0,
                gpsWarning = null,
                phase = Phase.CLEARED, routePoints = 0,
                routeCoordinates = emptyList(),
                commaGps = poll.commaGps?.takeIf { it.hasFix } ?: prev.commaGps,
                gpsFix = poll.commaGps?.hasFix == true,
                updatedAtMs = poll.nowMs
            )
            return Transition(next,
                if (prev.phase != Phase.CLEARED)
                    "athena sync: comma " +
                        if (arrived) "arrived, navigation ended"
                        else "cleared destination (cancel/restart)"
                else null)
        }
        val phase = if (poll.sessionActive) Phase.WAITING else Phase.IDLE
        val next = prev.copy(
            maneuverText = "", maneuverSecondaryText = "",
            maneuverType = "", maneuverModifier = "",
            maneuverDistanceM = null, distanceRemainingM = null,
            timeRemainingS = null,
            routeSignature = if (poll.routeStale)
                prev.routeSignature else 0,
            gpsWarning = null,
            phase = phase, started = effectiveStarted,
            routePoints = effectiveRoutePoints,
            routeCoordinates = if (poll.routeStale)
                prev.routeCoordinates else poll.routeCoordinates,
            commaGps = poll.commaGps?.takeIf { it.hasFix } ?: prev.commaGps,
            gpsFix = poll.commaGps?.hasFix == true,
            updatedAtMs = poll.nowMs
        )
        return Transition(next,
            if (prev.phase != phase)
                "athena sync: ${phase.name.lowercase()} " +
                    "gpsFix=${next.gpsFix} routePoints=${poll.routePoints}"
            else null)
    }

    /** Backoff: 5s base doubling to 60s cap on error streak. */
    fun pollDelayMs(errorStreak: Int): Long =
        if (errorStreak <= 0) BASE_POLL_MS
        else minOf(MAX_POLL_MS, BASE_POLL_MS shl minOf(errorStreak, 4))

    /** Only proven auth (401/403) or JSON-RPC method-not-found
     *  never heal by polling: stop. 404 (comma offline/asleep)
     *  is transient and retries with backoff. */
    fun isPermanentError(
        httpCode: Int?, methodNotFound: Boolean
    ): Boolean =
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
        device: JSONObject?, gps: JSONObject? = null,
        sessionActive: Boolean = true, nowMs: Long = 0L,
        routeStale: Boolean = false,
        deviceStale: Boolean = false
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
        // Decimate to a bounded polyline: navRoute can carry
        // thousands of points; 1000 is plenty to draw.
        val routeCoordinates = if (coords == null || points == 0) {
            emptyList()
        } else {
            val step = maxOf(1, (points + 999) / 1000)
            buildList {
                var i = 0
                while (i < points) {
                    coords.optJSONObject(i)?.let { c ->
                        GpsPosition.fromJson(c, 0.0)?.let { add(it) }
                    }
                    i += step
                }
                if ((points - 1) % step != 0) {
                    coords.optJSONObject(points - 1)?.let { c ->
                        GpsPosition.fromJson(c, 0.0)?.let { add(it) }
                    }
                }
            }
        }
        fun num(obj: JSONObject?, key: String): Double? =
            obj?.takeIf { it.has(key) && !it.isNull(key) }
                ?.optDouble(key)?.takeIf { it.isFinite() }
        return Poll(
            instructionValid = messageValid(instruction) && ins != null,
            maneuverText = ins?.optString("maneuverPrimaryText").orEmpty(),
            maneuverSecondaryText =
                ins?.optString("maneuverSecondaryText").orEmpty(),
            maneuverType = ins?.optString("maneuverType").orEmpty(),
            maneuverModifier = ins?.optString("maneuverModifier").orEmpty(),
            maneuverDistanceM = num(ins, "maneuverDistance"),
            distanceRemainingM = num(ins, "distanceRemaining"),
            timeRemainingS = num(ins, "timeRemaining"),
            routePoints = points,
            routeSignature = if (points > 0) signature else 0,
            started = dev?.takeIf { it.has("started") }
                ?.optBoolean("started"),
            routeCoordinates = routeCoordinates,
            commaGps = gps?.let { AthenaGpsSyncPolicy.parseCommaGps(it) },
            sessionActive = sessionActive,
            nowMs = nowMs,
            routeStale = routeStale,
            deviceStale = deviceStale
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
    val isRunning: Boolean get() = thread?.isAlive == true
    @Volatile private var lastPhoneGps: GpsPosition? = null
    @Volatile private var lastPhoneGpsAtMs = 0L

    /** Always-on read-back in Comma Connect mode (Param,
     *  2026-12-25): location + directions display even when the
     *  destination was set on the comma / connect app, not by
     *  ParamAuto. Idempotent. */
    fun startIfCommaConnect(context: Context) {
        if (NavStateManager.connectionMode !=
            CommaClient.MODE_COMMA_CONNECT) return
        if (Onboarding.savedBranch(context) ==
            Onboarding.Branch.NO_COMMA) return
        if (!AthenaNavStore.create(context).isConfigured()) return
        start(context)
    }

    fun start(context: Context) {
        val gate = AthenaNavSender.gate(context)
        if (!gate.allowed) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "athena sync: not starting (${gate.reason})"
            )
            return
        }
        synchronized(lock) { if (thread?.isAlive == true) return }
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
            snapshot = AthenaNavSyncPolicy.Snapshot(
                phase = AthenaNavSyncPolicy.Phase.STOPPED)
            NavStateManager.setCommaConnectDisplay(snapshot)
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
            snapshot = AthenaNavSyncPolicy.Snapshot(
                phase = AthenaNavSyncPolicy.Phase.STOPPED)
            NavStateManager.setCommaConnectDisplay(snapshot)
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
        var journaledNotPublishing = false
        var journaledSubPollStale = false
        var gpsSustained = 0
        while (gen == generation) {
            val store = AthenaNavStore.create(context)
            val commaConnectMode = NavStateManager.connectionMode ==
                CommaClient.MODE_COMMA_CONNECT
            if (!store.isConfigured() ||
                Onboarding.savedBranch(context) ==
                Onboarding.Branch.NO_COMMA ||
                (!store.sessionActive() && !commaConnectMode)) {
                stopIfCurrent(gen, "session ended")
                return
            }
            // Galaxy fresh = StarPilot primary owns navigation;
            // never double-drive with athena polling. Comma
            // Connect mode is athena by definition.
            val gate = AthenaNavSender.gate(context)
            if (!gate.allowed) {
                // Transport switch (e.g. to Bluetooth) stops
                // athena polling immediately; destination on the
                // comma is left untouched, only polling/toast end.
                stopIfCurrent(gen, "athena gated: ${gate.reason}")
                return
            }
            if (!commaConnectMode &&
                AthenaNavSender.resolution(context).target !=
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
            val failure = if (!instruction.ok) instruction else null
            if (failure != null) {
                errorStreak = onPollFailure(gen, failure, errorStreak)
                if (errorStreak < 0) return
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
                errorStreak = onPollFailure(gen, partialFailure, errorStreak)
                if (errorStreak < 0) return
                sleep(AthenaNavSyncPolicy.pollDelayMs(errorStreak))
                continue
            }
            errorStreak = 0
            NavStateManager.clearNavMethodUnsupported()
            if (instruction.serviceNotPublishing) {
                if (!journaledNotPublishing) {
                    journaledNotPublishing = true
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "athena sync: navInstruction not publishing " +
                            "(comma parked/navd off), waiting for " +
                            "comma guidance")
                }
            } else {
                journaledNotPublishing = false
            }
            if (route.serviceNotPublishing ||
                device.serviceNotPublishing) {
                if (!journaledSubPollStale) {
                    journaledSubPollStale = true
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "athena sync: sub-poll not publishing " +
                            "route=${route.serviceNotPublishing} " +
                            "device=${device.serviceNotPublishing}, " +
                            "preserving previous route/started")
                }
            } else {
                journaledSubPollStale = false
            }
            NavStateManager.noteAthenaContact()
            val poll = AthenaNavSyncPolicy.parsePoll(
                instruction.payload, route.payload, device.payload,
                gps.payload, sessionActive = store.sessionActive(),
                nowMs = System.currentTimeMillis(),
                routeStale = route.serviceNotPublishing,
                deviceStale = device.serviceNotPublishing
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
                // Shared phone+car: comma route polyline +
                // location for map/marker even with phone data
                // removed. No coordinates journaled.
                NavStateManager.setCommaConnectDisplay(snapshot)
                snapshot.commaGps?.takeIf { snapshot.gpsFix && it.hasFix }?.let {
                    CommaLocationStore.record(context, it,
                        System.currentTimeMillis())
                    if (NavStateManager.lastPhoneLocation == null) {
                        NavStateManager.currentGps = it
                    }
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
                if (NavStateManager.connectionMode !=
                    CommaClient.MODE_COMMA_CONNECT) {
                    stopIfCurrent(
                        gen, transition.snapshot.phase.name.lowercase()
                    )
                    return
                }
                // Comma Connect read-back stays on: next
                // destination set anywhere must appear, parked
                // location keeps updating.
                hadRouting = false
            }
            sleep(AthenaNavSyncPolicy.BASE_POLL_MS)
        }
    }

    /** Permanent (auth/method) stops polling: returns -1.
     *  Transient (incl. 404 comma asleep) backs off: returns the
     *  new error streak. methodNotFound means the comma ANSWERED
     *  (nav-alpha RPC unsupported): presence stays, never flap to
     *  offline (review r1). Generation claimed before mutating
     *  shared state so a stale poller cannot clobber a newer one. */
    private fun onPollFailure(
        gen: Long, failure: AthenaNavClient.Result, errorStreak: Int
    ): Int {
        if (AthenaNavSyncPolicy.isPermanentError(
                failure.httpCode, failure.methodNotFound)
        ) {
            if (!stopIfCurrent(gen, "permanent error")) return -1
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "athena sync: permanent error " +
                    "http=${failure.httpCode ?: "-"} " +
                    "methodNotFound=${failure.methodNotFound}, stopping"
            )
            if (failure.methodNotFound) {
                NavStateManager.noteNavMethodUnsupported()
                NavStateManager.noteAthenaAliveWithoutAge()
            } else {
                NavStateManager.noteAthenaError(
                    "permanent_http_${failure.httpCode ?: "-"}")
                NavStateManager.clearAthenaContact()
            }
            NavStateManager.notifyChanged()
            return -1
        }
        if (gen != generation) return -1
        val streak = errorStreak + 1
        NavStateManager.noteAthenaError(
            "http_${failure.httpCode ?: "-"}")
        if (streak == 1) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "athena sync: poll failed http=" +
                    "${failure.httpCode ?: "-"} rpc=" +
                    "${failure.sanitizedRpcMessage() ?: "-"} " +
                    "reason=${failure.userMessage}, backing off")
        }
        // Notify on first failure and on every backoff tick while
        // presence has expired, so chip age/state stays honest
        // without waiting for an unrelated tick (review r1).
        if (streak == 1 || !NavStateManager.athenaPresent) {
            NavStateManager.notifyChanged()
        }
        return streak
    }

    private fun publish(context: Context) {
        val dest = NavStateManager.activeDestination
        val allowed = NavStateManager
            .commaConnectDisplayDecision(snapshot).showBanner
        NavStateManager.activeTurnCue = when {
            allowed -> snapshot.cue(dest?.name)
            dest == null -> null
            else -> NavStateManager.activeTurnCue
        }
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
