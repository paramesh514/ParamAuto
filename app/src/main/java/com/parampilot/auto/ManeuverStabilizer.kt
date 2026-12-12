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
 */
object ManeuverStabilizer {

    enum class Source { COMMA_TURN, DERIVED_TURN, COMMA_PASS_THROUGH, TOTAL_FALLBACK, NONE }

    data class Outcome(val maneuver: NavManeuver, val source: Source, val transition: String?)

    /** How long a real next maneuver is held against total fallbacks. */
    const val HOLD_MS = 20_000L
    /** Same-maneuver distance may grow by at most this between updates. */
    const val UPWARD_TOLERANCE_M = 60.0

    private val lock = Any()
    private var held: NavManeuver? = null
    private var heldSource: Source = Source.NONE
    private var heldAtMs: Long = 0L
    private var heldDestKey: String? = null
    private var shownSource: Source = Source.NONE

    fun reset() = synchronized(lock) {
        held = null; heldSource = Source.NONE; heldAtMs = 0L
        heldDestKey = null; shownSource = Source.NONE
    }

    private fun identity(m: NavManeuver) =
        "${m.type.lowercase().trim()}|${m.modifier.lowercase().trim()}|${m.street.lowercase().trim()}"

    fun stabilize(
        candidate: NavManeuver,
        source: Source,
        destKey: String?,
        totalRemainingM: Double,
        speedMs: Double,
        nowMs: Long
    ): Outcome = synchronized(lock) {
        if (destKey != heldDestKey) {
            held = null; heldSource = Source.NONE; heldDestKey = destKey; shownSource = Source.NONE
        }
        // A pass-through whose distance spans (nearly) the whole
        // remaining trip is a total, whatever its source claims.
        val effectiveSource = when {
            source == Source.COMMA_PASS_THROUGH && totalRemainingM > 0 &&
                candidate.distanceM >= 0.9 * totalRemainingM -> Source.TOTAL_FALLBACK
            else -> source
        }
        val isTurn = effectiveSource == Source.COMMA_TURN || effectiveSource == Source.DERIVED_TURN
        val prev = held
        val prevAgeMs = nowMs - heldAtMs
        val projectedPrevM = if (prev != null) {
            (prev.distanceM - speedMs.coerceAtLeast(0.0) * (prevAgeMs.coerceAtLeast(0L) / 1000.0))
                .coerceAtLeast(0.0)
        } else 0.0

        val outcome: Pair<NavManeuver, Source> = when {
            !candidate.valid -> {
                if (prev != null && prevAgeMs <= HOLD_MS && projectedPrevM > 0.0) {
                    prev.copy(distanceM = projectedPrevM) to heldSource
                } else candidate to Source.NONE
            }
            isTurn -> {
                val m = if (prev != null && identity(prev) == identity(candidate) &&
                    prevAgeMs <= HOLD_MS && candidate.distanceM > projectedPrevM + UPWARD_TOLERANCE_M
                ) {
                    // Same maneuver, distance jumped up: source swap/glitch.
                    candidate.copy(distanceM = projectedPrevM + UPWARD_TOLERANCE_M)
                } else candidate
                held = m; heldSource = effectiveSource; heldAtMs = nowMs
                m to effectiveSource
            }
            // Pass-through / total fallback: never displace a recent
            // real next maneuver — that alternation was the flicker.
            prev != null && prevAgeMs <= HOLD_MS && projectedPrevM > 0.0 -> {
                prev.copy(distanceM = projectedPrevM) to heldSource
            }
            else -> candidate to effectiveSource
        }
        val transition = if (outcome.second != shownSource) {
            "maneuver source $shownSource -> ${outcome.second}" +
                " dist=${outcome.first.distanceM.toInt()}m type=${outcome.first.type}"
        } else null
        shownSource = outcome.second
        Outcome(outcome.first, outcome.second, transition)
    }
}
