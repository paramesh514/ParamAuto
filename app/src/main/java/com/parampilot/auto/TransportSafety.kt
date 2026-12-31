package com.parampilot.auto

/**
 * Pure safety policies for issue batch 20c (I-02..I-05, I-09, I-10).
 * Shared business layer: phone and car both consume these decisions;
 * the views/transport runners only execute them.
 */

/**
 * I-09: the single-writer gate for [NavStateManager.activeTransport].
 *
 * Three overlapping AUTO systems (health-table selection, tracked
 * availability, failure failover) plus network/BLE callbacks all used
 * to write the active transport directly, so transitions flapped and
 * ownership was unclear. Every writer now declares its [Source] and
 * this arbiter is the one place that accepts or rejects a transition:
 *
 * - MANUAL (user mode pin), STARTUP (connection sequence), HEARTBEAT
 *   (a device-state fetch actually served over that channel) and
 *   FAILOVER (the serving path just failed) are authoritative.
 * - PROMOTION / SELECTION / EVENT writers may only move UP the
 *   priority ladder (Local > Bluetooth > Cloud) or out of NONE.
 *   A downward move from them is rejected — going down must be
 *   justified by a failure, a heartbeat proof, or the user.
 * - Anti-flap dwell: a promotion/event writer may not flip straight
 *   back to the transport we just left within [FLAP_DWELL_MS]; the
 *   next poll cycle re-evaluates, so a real recovery is delayed by
 *   at most the dwell, never lost.
 */
/** Exact Galaxy Cloud host check: substring matching accepted
 * lookalikes (evil-galaxy.firestar.link, ?galaxy.firestar.link)
 * and could send the App Key cookie to a non-Galaxy host. Parses
 * the authority of a URL or bare host[:port][/slug] value. */
object GalaxyCloudHost {
    const val HOST = "galaxy.firestar.link"
    fun isCloudEndpoint(value: String?): Boolean {
        var v = value?.trim()?.lowercase() ?: return false
        if (v.isEmpty()) return false
        v = v.substringAfter("://", v)
        var authority = v.substringBefore('/').substringBefore('?').substringBefore('#')
        authority = authority.substringAfterLast('@')
        val host = if (authority.startsWith("[")) {
            authority.substringBefore(']').trim('[', ']')
        } else {
            authority.substringBefore(':')
        }
        return host == HOST
    }
}

object TransportArbiter {

    /**
     * MANUAL = explicit user action; MODE_PIN = user-selected
     * connection mode being enforced by the poll loop (authoritative
     * by the user's mode choice, not a flap source); STARTUP =
     * startup sequence; HEARTBEAT/FAILOVER = failure-driven.
     * Those five are authoritative. PROMOTION/SELECTION/EVENT are
     * the overlapping AUTO systems: upward-only + anti-flap dwell,
     * and their callers must honor a rejection (commitTransportSwitch).
     */
    enum class Source { MANUAL, MODE_PIN, STARTUP, HEARTBEAT, FAILOVER, PROMOTION, SELECTION, EVENT }

    const val FLAP_DWELL_MS = 3_000L

    data class Decision(val accept: Boolean, val reason: String)

    fun decide(
        current: NavStateManager.TransportType,
        proposed: NavStateManager.TransportType,
        source: Source,
        previous: NavStateManager.TransportType?,
        lastChangeMs: Long,
        nowMs: Long,
        priorityModes: List<String> =
            TransportReadiness.DEFAULT_PRIORITY_MODES
    ): Decision {
        if (proposed == current) return Decision(true, "no change")
        // A Galaxy transport toggled Off never (re)activates via
        // heartbeat/startup/promotion writers; only an explicit
        // manual/mode-pin choice or teardown to NONE may pass.
        val proposedGalaxy = when (proposed) {
            NavStateManager.TransportType.IP,
            NavStateManager.TransportType.BLUETOOTH,
            NavStateManager.TransportType.CLOUD -> true
            else -> false
        }
        if (proposedGalaxy &&
            TransportReadiness.rank(proposed, priorityModes) == 0 &&
            source != Source.MANUAL && source != Source.MODE_PIN) {
            return Decision(false,
                "$proposed is toggled off (not in priority list)")
        }
        return when (source) {
            Source.MANUAL, Source.MODE_PIN, Source.STARTUP, Source.HEARTBEAT, Source.FAILOVER ->
                Decision(true, "$source is authoritative")
            Source.PROMOTION, Source.SELECTION, Source.EVENT -> {
                // Up = toward the user's highest-priority
                // connection (drag order), not a fixed ladder.
                val eligible = TransportReadiness.rank(
                    proposed, priorityModes) > 0
                val up = eligible && (
                    TransportReadiness.outranks(
                        proposed, current, priorityModes
                    ) || current ==
                        NavStateManager.TransportType.NONE)
                when {
                    !up -> Decision(
                        false,
                        "$source may not move down $current -> $proposed; " +
                            "downward moves need failover/heartbeat/manual"
                    )
                    proposed == previous &&
                        TransportReadiness.rank(
                            current, priorityModes) > 0 &&
                        nowMs - lastChangeMs < FLAP_DWELL_MS ->
                        Decision(
                            false,
                            "anti-flap dwell: $current was just left for $previous"
                        )
                    else -> Decision(true, "$source promotion $current -> $proposed")
                }
            }
        }
    }
}

/**
 * I-04: when a state-changing POST may be re-sent.
 *
 * HTTP -1 used to mean both "connect never completed" and "read
 * timed out after the comma executed the POST", and the rescue path
 * treated it as proof of non-arrival — a retry could double-execute
 * select/clear/favorite/config. The transport now distinguishes:
 *
 * - [CODE_NEVER_SENT] (-1): the request provably never left / never
 *   connected. Only this outcome may be rescued/retried.
 * - [SgGalaxyClient.CODE_AMBIGUOUS] (-3): the request was sent and
 *   the outcome is unknown. NEVER re-send a non-idempotent POST.
 * - An answered HTTP status is definitive for that attempt; a
 *   cross-channel re-send is allowed only for statuses that prove
 *   non-execution (auth/endpoint rejection), never for 5xx, which
 *   can follow execution.
 */
object PostRetryPolicy {

    const val CODE_NEVER_SENT = -1

    /** Phase of a failed POST attempt, for outcome classification. */
    enum class Phase { BEFORE_SEND, AFTER_SEND }

    /** Result code for a POST that failed in [phase]. */
    fun codeForFailure(phase: Phase): Int = when (phase) {
        Phase.BEFORE_SEND -> CODE_NEVER_SENT
        Phase.AFTER_SEND -> SgGalaxyClient.CODE_AMBIGUOUS
    }

    /** True only when re-sending cannot double-execute. */
    fun mayResend(code: Int): Boolean = code == CODE_NEVER_SENT

    /** Answered statuses that prove the action did not execute, so a
     *  fallback channel may still try. 5xx is excluded on purpose. */
    fun answeredProvesNotExecuted(code: Int): Boolean =
        code in setOf(401, 403, 404, 405)
}

/**
 * I-03: a rescue target carries its CHANNEL explicitly. Returning
 * only a base URL conflated the two: a Bluetooth rescue produced a
 * local base URL while channel selection read activeTransport, so
 * the "Bluetooth rescue" could retry over HTTP (and vice versa).
 */
data class RescueTarget(
    val baseUrl: String,
    val channel: SgGalaxyClient.Channel,
    val path: TransportHealth.Path
) {
    companion object {
        fun forPath(path: TransportHealth.Path, baseUrl: String): RescueTarget =
            RescueTarget(
                baseUrl = baseUrl,
                channel = if (path == TransportHealth.Path.BLUETOOTH) {
                    SgGalaxyClient.Channel.BLE
                } else {
                    SgGalaxyClient.Channel.HTTP
                },
                path = path
            )

        /** The health-table path a failed attempt was actually on,
         *  from its explicit channel — never guessed from the URL
         *  alone (a BLE send's base is a local URL). */
        fun failedPath(
            channel: SgGalaxyClient.Channel,
            baseUrl: String,
            activeTransport: NavStateManager.TransportType
        ): TransportHealth.Path = when (channel) {
            SgGalaxyClient.Channel.BLE -> TransportHealth.Path.BLUETOOTH
            SgGalaxyClient.Channel.HTTP ->
                if (GalaxyCloudHost.isCloudEndpoint(baseUrl)) {
                    TransportHealth.Path.CLOUD
                } else {
                    TransportHealth.Path.LOCAL
                }
            SgGalaxyClient.Channel.AUTO_HEARTBEAT -> when (activeTransport) {
                NavStateManager.TransportType.BLUETOOTH -> TransportHealth.Path.BLUETOOTH
                NavStateManager.TransportType.CLOUD -> TransportHealth.Path.CLOUD
                else -> TransportHealth.Path.LOCAL
            }
        }
    }
}

/**
 * I-05: "device-confirmed" means the comma's own snapshot contains
 * the destination we sent — an HTTP 200 alone is not confirmation.
 */
object DestinationConfirmation {

    /** How far the snapshot destination may sit from the sent one
     *  (the comma may snap/round); beyond this it is a different
     *  place and the send is not confirmed. */
    const val MATCH_RADIUS_M = 500.0

    fun confirms(
        snapshotDestination: NavDestination?,
        navEnded: Boolean,
        sent: NavDestination
    ): Boolean {
        if (navEnded || snapshotDestination == null) return false
        if (!snapshotDestination.hasCoordinates) return false
        if (!sent.hasCoordinates) {
            // selectPlace: the suggestion had no coordinates of its
            // own, so a live snapshot destination is the confirmation;
            // a name mismatch means a different place was selected.
            return sent.name.isBlank() || snapshotDestination.name.isBlank() ||
                snapshotDestination.name.equals(sent.name, ignoreCase = true)
        }
        return GuidanceMath.haversineM(
            sent.latitude, sent.longitude,
            snapshotDestination.latitude, snapshotDestination.longitude
        ) <= MATCH_RADIUS_M
    }
}

/**
 * I-02: browsable map/geo links (and shared coordinates) must not
 * auto-navigate. An external destination always needs an in-app
 * confirmation; while moving the warning is explicit and Cancel is
 * the safe default.
 */
object ExternalNavGate {

    /** ~5 mph: above this the vehicle counts as moving. */
    const val MOVING_SPEED_MS = 2.2

    enum class Decision { CONFIRM, CONFIRM_MOVING_WARNING }

    fun decide(speedMs: Double, navigating: Boolean): Decision =
        if (speedMs > MOVING_SPEED_MS || navigating && speedMs > 0.5) {
            Decision.CONFIRM_MOVING_WARNING
        } else {
            Decision.CONFIRM
        }

    fun isMoving(speedMs: Double): Boolean = speedMs > MOVING_SPEED_MS
}
