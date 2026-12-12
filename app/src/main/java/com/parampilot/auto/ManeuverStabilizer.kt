package com.parampilot.auto

/**
 * Business-layer stabilizer for the turn-by-turn banner distance,
 * shared by phone and car (both read [NavStateManager.getEffectiveManeuver]).
 *
 * Live bug 2026-12-12: the banner flickered between the full
 * distance to the destination ("59 mi · Continue") and the distance
 * to the next maneuver. Root cause: the effective maneuver was
 * recomputed statelessly per render from whichever source answered
 * that instant — comma live instruction (a pass-through "Continue"
 * whose maneuverDistance spans to the destination), route-step
 * derivation (next real turn), or the straight/total fallback —
 * so packet freshness / derivation success toggling alternated the
 * displayed distance between total and next-turn.
 *
 * Rules: a real next maneuver (comma turn or derived turn) wins and
 * is held: a total/pass-through candidate cannot replace it while
 * it is recent, its distance only counts down (projected by speed),
 * and same-maneuver upward jumps are clamped. A total fallback is
 * shown only when no next maneuver has been seen recently.
 *
 * Full-review fixes (2026-12-12, Gemini H1 / Claude H1):
 * - The held distance is projected INCREMENTALLY (dt since the last
 *   tick, clamped) instead of recomputed from the hold start with
 *   the current instantaneous speed — slowing to a stop no longer
 *   jumps the distance back up to where the hold began.
 * - Identity is only type|modifier|street, so consecutive identical
 *   (often unnamed) turns collide: the upward clamp is skipped once
 *   the held turn has been reached (projected <= tolerance), and a
 *   large jump to a plausible next maneuver (well under the total
 *   remaining) is accepted as the next turn / a reroute instead of
 *   being clamped to the previous turn. A jump to ~the whole trip
 *   is still the total-glitch the clamp exists for.
 * - A pass-through/total candidate releases the held turn once the
 *   projection is exhausted, instead of showing a passed turn for
 *   the rest of the hold window.
 * - A backward wall-clock step rebases the hold instead of making
 *   the age negative and freezing the held turn indefinitely.
 * - State is keyed by [surfaceKey] so independent guidance surfaces
 *   (comma telemetry vs phone-only GPS) can be isolated; callers
 *   that pass no key share the default bucket, as before.
 */
object ManeuverStabilizer {

    enum class Source { COMMA_TURN, DERIVED_TURN, COMMA_PASS_THROUGH, TOTAL_FALLBACK, NONE }

    data class Outcome(val maneuver: NavManeuver, val source: Source, val transition: String?)

    /** How long a real next maneuver is held against total fallbacks. */
    const val HOLD_MS = 20_000L
    /** Same-maneuver distance may grow by at most this between updates. */
    const val UPWARD_TOLERANCE_M = 60.0
    /** A same-identity jump larger than this to a distance well under
     *  the trip total is the NEXT turn (or a reroute), not a glitch. */
    const val NEXT_TURN_JUMP_M = 200.0
    /** Projection integrates at most this much time per tick, so a
     *  long render gap cannot project the turn past the driver. */
    const val MAX_PROJECTION_DT_MS = 2_000L

    private class State {
        var held: NavManeuver? = null
        var heldSource: Source = Source.NONE
        /** When the held turn was last confirmed by a real candidate. */
        var heldAtMs: Long = 0L
        /** Last tick the projection was advanced to. */
        var lastTickMs: Long = 0L
        /** Incrementally projected remaining distance to [held]. */
        var projectedM: Double = 0.0
        var destKey: String? = null
        var shownSource: Source = Source.NONE
    }

    private val lock = Any()
    private val states = HashMap<String, State>()

    fun reset() = synchronized(lock) { states.clear() }

    private fun identity(m: NavManeuver) =
        "${m.type.lowercase().trim()}|${m.modifier.lowercase().trim()}|${m.street.lowercase().trim()}"

    fun stabilize(
        candidate: NavManeuver,
        source: Source,
        destKey: String?,
        totalRemainingM: Double,
        speedMs: Double,
        nowMs: Long,
        surfaceKey: String = ""
    ): Outcome = synchronized(lock) {
        val st = states.getOrPut(surfaceKey) { State() }
        if (destKey != st.destKey) {
            st.held = null; st.heldSource = Source.NONE; st.destKey = destKey
            st.shownSource = Source.NONE; st.projectedM = 0.0
        }
        // Backward clock step: rebase rather than freeze the hold
        // (negative age would satisfy `age <= HOLD_MS` until the
        // clock caught up, however long that took).
        if (st.held != null && nowMs < st.heldAtMs) {
            st.heldAtMs = nowMs
            st.lastTickMs = nowMs
        }
        // Advance the held projection incrementally to now. Speed
        // changes affect only future ticks — the shown distance
        // never jumps back up when the driver slows or stops.
        val prev = st.held
        if (prev != null) {
            val dtMs = (nowMs - st.lastTickMs).coerceIn(0L, MAX_PROJECTION_DT_MS)
            val speed = if (speedMs.isFinite()) speedMs.coerceAtLeast(0.0) else 0.0
            st.projectedM = (st.projectedM - speed * (dtMs / 1000.0)).coerceAtLeast(0.0)
            if (nowMs > st.lastTickMs) st.lastTickMs = nowMs
        }
        val prevAgeMs = nowMs - st.heldAtMs
        val projectedPrevM = if (prev != null) st.projectedM else 0.0
        // Reached (for clamp purposes) vs exhausted (for release):
        // at <= tolerance the next identical turn may take over,
        // but the held turn still beats a total until its
        // projection actually runs out — the final metres are
        // exactly where the banner must not flip to the total.
        val prevReached = prev != null && projectedPrevM <= UPWARD_TOLERANCE_M
        val prevExhausted = prev != null && projectedPrevM <= 0.0

        // A pass-through whose distance spans (nearly) the whole
        // remaining trip is a total, whatever its source claims.
        val effectiveSource = when {
            source == Source.COMMA_PASS_THROUGH && totalRemainingM > 0 &&
                candidate.distanceM >= 0.9 * totalRemainingM -> Source.TOTAL_FALLBACK
            else -> source
        }
        val isTurn = effectiveSource == Source.COMMA_TURN || effectiveSource == Source.DERIVED_TURN
        val candidateUsable = candidate.valid && candidate.distanceM.isFinite()

        val outcome: Pair<NavManeuver, Source> = when {
            !candidateUsable -> {
                if (prev != null && prevAgeMs <= HOLD_MS && !prevExhausted) {
                    prev.copy(distanceM = projectedPrevM) to st.heldSource
                } else candidate to Source.NONE
            }
            isTurn -> {
                val sameIdentity = prev != null && identity(prev) == identity(candidate)
                val plausibleNextTurn = totalRemainingM > 0 &&
                    candidate.distanceM < 0.9 * totalRemainingM &&
                    candidate.distanceM > projectedPrevM + NEXT_TURN_JUMP_M
                val m = if (sameIdentity && !prevReached && !plausibleNextTurn &&
                    prevAgeMs <= HOLD_MS &&
                    candidate.distanceM > projectedPrevM + UPWARD_TOLERANCE_M
                ) {
                    // Same maneuver, distance jumped up: source swap/glitch.
                    candidate.copy(distanceM = projectedPrevM + UPWARD_TOLERANCE_M)
                } else candidate
                st.held = m; st.heldSource = effectiveSource; st.heldAtMs = nowMs
                st.lastTickMs = nowMs; st.projectedM = m.distanceM.coerceAtLeast(0.0)
                m to effectiveSource
            }
            // Pass-through / total fallback: never displace a recent
            // real next maneuver — that alternation was the flicker.
            // Once the held turn's projection is exhausted the
            // driver has taken it and the pass-through is the truth.
            prev != null && prevAgeMs <= HOLD_MS && !prevExhausted -> {
                prev.copy(distanceM = projectedPrevM) to st.heldSource
            }
            else -> {
                if (prevExhausted) {
                    st.held = null; st.heldSource = Source.NONE; st.projectedM = 0.0
                }
                candidate to effectiveSource
            }
        }
        val transition = if (outcome.second != st.shownSource) {
            "maneuver source ${st.shownSource} -> ${outcome.second}" +
                " dist=${outcome.first.distanceM.toInt()}m type=${outcome.first.type}"
        } else null
        st.shownSource = outcome.second
        Outcome(outcome.first, outcome.second, transition)
    }
}
