package com.parampilot.auto

/**
 * Device-confirmed End Route discipline (Feature 3).
 *
 * Ending navigation follows the same rule as starting it ("Destination is
 * only accept in app if it is accepted by device"): local state and UI are
 * cleared only after the comma confirms the clear action. On an SG comma the
 * clear is attempted via the typed API first, with the legacy clear as a
 * fallback — mirroring the fallback the old fire-and-forget flow used.
 *
 * Pure decision + message helpers shared by the phone UI (MainActivity) and
 * the Android Auto screen (NavScreen).
 */
object EndRouteFlow {

    /**
     * Whether ending the route needs the comma's confirmation at
     * all (Param, 2026-12-05: "Don't throw comma errors if it is
     * not connected. Consider it as local navigation"). When the
     * comma is not connected there is nothing to confirm against:
     * the end is a purely local clear and no comma error is shown.
     */
    fun confirmWithComma(commaConnected: Boolean): Boolean = commaConnected

    /** How an End Route tap proceeds. */
    enum class Action { LOCAL, CONFIRM }

    /**
     * The full End Route decision (agy review, 2026-12-05;
     * disconnected case settled by Param's Addendum 176 ruling,
     * agy round-6 F1). The end is LOCAL whenever:
     * - the destination is still in the offline queue (the comma
     *   never accepted it), or
     * - the comma is not connected on ANY path — Param's rule:
     *   while disconnected, navigation actions are local, with no
     *   comma confirmation and no comma error. That holds even
     *   for a snapshot-confirmed or stuck destination: routing it
     *   to the confirmation flow while unreachable strands the
     *   trip on phone and car indefinitely (every attempt fails,
     *   nothing ever clears). The local clear sets
     *   navClearedByUser + clearedDestination, so a reconnect
     *   does not silently re-adopt the trip; if the comma still
     *   holds it, the STUCK state surfaces and the user can
     *   retry the device clear while connected.
     * Otherwise (some path is connected and the comma holds the
     * destination) the end goes through the confirmation flow,
     * which attempts the clear and surfaces a failure instead of
     * hiding the route.
     */
    fun decide(
        commaConnected: Boolean,
        isQueued: Boolean,
        snapshotConfirmed: Boolean,
        isStuck: Boolean = false
    ): Action =
        when {
            isQueued -> Action.LOCAL
            // commaConnected is fresh presence (isConnected),
            // which already counts proven ACTIVE Bluetooth;
            // background GATT must not override standalone.
            !commaConnected -> Action.LOCAL
            // Connected: always send the clear (review H2). A
            // snapshot may simply not have confirmed the start
            // yet (or quiet mode suppressed it); the clear is
            // idempotent, skipping it resurrects the route.
            else -> Action.CONFIRM
        }

    /** True when any attempted clear path was confirmed by the comma. */
    fun confirmed(attemptedSg: Boolean, sgOk: Boolean, legacyOk: Boolean): Boolean =
        if (attemptedSg) (sgOk || legacyOk) else legacyOk

    /** Toast text when the comma did not confirm the end of navigation. */
    fun failureMessage(lastError: String?): String =
        "End route NOT confirmed by the comma — ${lastError?.takeIf { it.isNotBlank() } ?: "no confirmation from the device"}"

    /**
     * How long the end-route adoption latch may block a comma
     * route to the SAME destination the user just ended, when no
     * destination-less snapshot was ever observed in between
     * (tracker idea #5, 2026-12-13). Thirty minutes is long
     * enough that a stale route the comma never dropped is still
     * recognised as the ended trip on a same-drive reconnect,
     * and short enough that a genuinely new route started on the
     * comma later the same day is adopted without restarting
     * the app. The latch never expires while the ended
     * destination keeps being observed — see [latchRelease].
     */
    const val LATCH_TIME_BOX_MS = 30L * 60L * 1_000L

    /** Why a comma destination may (or may not) supersede the latch. */
    enum class LatchRelease {
        /** No latch was armed; nothing was released. */
        NOT_LATCHED,
        /** The ended trip is still the best explanation: do not adopt. */
        BLOCKED,
        /** A different destination is always a new trip. */
        DIFFERENT_DESTINATION,
        /**
         * The comma was observed with no destination after the
         * end, so a same-destination route appearing now is a
         * genuinely new route, however soon it appears.
         */
        END_CONFIRMED,
        /**
         * The time box expired with no observation of the ended
         * destination inside it (offline end, later reconnect).
         */
        TIME_BOX_EXPIRED
    }

    /**
     * Immutable snapshot of the adoption latch. All stamps are
     * monotonic milliseconds (elapsed-realtime in production):
     * a wall-clock jump must neither expire the latch early
     * nor extend it.
     */
    data class LatchState(
        val endConfirmedByComma: Boolean,
        val clearedAtMs: Long,
        val lastEndedDestSeenAtMs: Long
    )

    /**
     * The end-route adoption-latch decision (tracker idea #5).
     *
     * The latch exists so stale comma telemetry cannot resurrect
     * a trip the user ended. It must not, however, block a
     * genuinely new comma route to the same destination until
     * the app restarts. A candidate is adoptable when:
     * - it is a different destination (existing rule), or
     * - the comma was observed destination-less after the end
     *   ([LatchState.endConfirmedByComma]) — the gap proves
     *   the route now appearing started after the end, or
     * - the latch is older than [LATCH_TIME_BOX_MS] AND the
     *   ended destination has not been observed inside the box.
     *   Continuous observation is the stuck-route signature:
     *   expiring under it would resurrect a cancelled route
     *   mid-drive, so each observation restarts the quiet
     *   period the box measures.
     *
     * Unknown/zero stamps never expire the latch: only
     * positive evidence releases it.
     */
    fun latchRelease(
        state: LatchState,
        sameAsCleared: Boolean,
        nowMs: Long
    ): LatchRelease = when {
        !sameAsCleared -> LatchRelease.DIFFERENT_DESTINATION
        state.endConfirmedByComma -> LatchRelease.END_CONFIRMED
        state.clearedAtMs > 0L &&
            nowMs - state.clearedAtMs >= LATCH_TIME_BOX_MS &&
            nowMs - maxOf(state.lastEndedDestSeenAtMs, state.clearedAtMs) >=
                LATCH_TIME_BOX_MS ->
            LatchRelease.TIME_BOX_EXPIRED
        else -> LatchRelease.BLOCKED
    }

    /** Journal line for a latch release (verification logging). */
    fun latchReleaseJournalLine(
        release: LatchRelease,
        destName: String?,
        clearedAtMs: Long,
        nowMs: Long
    ): String {
        val ageMin = if (clearedAtMs > 0L && nowMs >= clearedAtMs) {
            (nowMs - clearedAtMs) / 60_000L
        } else {
            -1L
        }
        val reason = when (release) {
            LatchRelease.DIFFERENT_DESTINATION -> "different destination"
            LatchRelease.END_CONFIRMED -> "comma confirmed end, new route to same destination"
            LatchRelease.TIME_BOX_EXPIRED -> "time box expired, new route to same destination"
            LatchRelease.BLOCKED -> "blocked"
            LatchRelease.NOT_LATCHED -> "not latched"
        }
        return "end-route latch released ($reason): " +
            "${destName?.takeIf { it.isNotBlank() } ?: "destination"}" +
            if (ageMin >= 0L) " after ${ageMin}m" else ""
    }
}
