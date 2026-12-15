package com.parampilot.auto

/**
 * Best-GPS-source choice (Paramesh, 2026-12-14): compare comma vs phone
 * GPS; if the comma's own fix is good, use it and do NOT send phone
 * location to the comma; if the phone fix is better, send phone location.
 *
 * Pure shared-layer policy (phone + car read the same decision through
 * [PhoneGpsFeeder]). Hysteresis: a switch needs [SWITCH_VOTES] consecutive
 * wins and [MIN_DWELL_MS] in the current choice, except when the current
 * source is lost (no fix / stale / unusable accuracy), which switches
 * immediately. No accuracy is shown in UI; values go to the journal only.
 */
object GpsSourcePolicy {

    enum class Source { COMMA, PHONE }

    /** One GPS sample. accuracyM/ageMs null = not reported by that source. */
    data class Sample(
        val hasFix: Boolean,
        val accuracyM: Double? = null,
        val ageMs: Long? = null,
        /** Comma payload source tag; "phone"/"companion" = our own fed fix echoed back. */
        val sourceTag: String = "",
    )

    data class Decision(val chosen: Source, val reason: String, val changed: Boolean)

    const val SWITCH_VOTES = 3
    const val MIN_DWELL_MS = 10_000L
    /** Comma fix older than this is stale. */
    const val COMMA_MAX_AGE_MS = 3_000L
    /** Phone fix older than this cannot be posted (server age limit 2 s). */
    const val PHONE_MAX_AGE_MS = 2_000L
    /** Accuracy worse than this is unusable for navigation. */
    const val MAX_USABLE_ACCURACY_M = 100.0
    /** Comma accuracy at/below this counts as good. */
    const val COMMA_GOOD_ACCURACY_M = 25.0
    /** Phone must beat a known comma accuracy by this factor to take over. */
    const val PHONE_WIN_FACTOR = 0.6

    class State {
        var chosen: Source = Source.PHONE
        var chosenSinceMs: Long = 0L
        var pendingVotes: Int = 0
        var started: Boolean = false
        fun reset() { chosen = Source.PHONE; chosenSinceMs = 0L; pendingVotes = 0; started = false }
    }

    /** True when the comma sample is our own phone fix echoed back. */
    fun isPhoneEcho(comma: Sample): Boolean {
        val tag = comma.sourceTag.lowercase().trim()
        return tag == "phone" || tag == "companion" ||
            tag.startsWith("phone_") || tag.startsWith("phone-") ||
            tag.startsWith("companion_") || tag.startsWith("companion-")
    }

    /** Comma native fix usable at all (present, fresh, not our echo). */
    fun commaUsable(comma: Sample): Boolean =
        comma.hasFix && !isPhoneEcho(comma) &&
            (comma.ageMs == null || comma.ageMs in 0L..COMMA_MAX_AGE_MS) &&
            (comma.accuracyM == null || comma.accuracyM.isFinite() && comma.accuracyM in 0.0..MAX_USABLE_ACCURACY_M)

    fun phoneUsable(phone: Sample): Boolean =
        phone.hasFix &&
            (phone.ageMs == null || phone.ageMs in 0L..PHONE_MAX_AGE_MS) &&
            phone.accuracyM != null && phone.accuracyM.isFinite() && phone.accuracyM in 0.0..MAX_USABLE_ACCURACY_M

    /**
     * Instantaneous winner without hysteresis.
     * Unknown comma accuracy + fresh fix = good (native receiver); phone
     * only takes over from a good comma when its accuracy is known and
     * clearly better than a known comma accuracy.
     */
    fun instantWinner(comma: Sample, phone: Sample): Pair<Source, String> {
        val cOk = commaUsable(comma)
        val pOk = phoneUsable(phone)
        if (!cOk && !pOk) return Source.PHONE to "neither usable; phone feed kept ready"
        if (!cOk) return Source.PHONE to when {
            isPhoneEcho(comma) -> "comma location is phone-fed echo; native fix unproven"
            !comma.hasFix -> "comma has no fix"
            comma.ageMs != null && comma.ageMs > COMMA_MAX_AGE_MS -> "comma fix stale"
            else -> "comma accuracy unusable"
        }
        if (!pOk) return Source.COMMA to "phone fix unusable, comma good"
        val cAcc = comma.accuracyM
        val pAcc = phone.accuracyM!!
        if (cAcc == null) return Source.COMMA to "comma fresh fix (accuracy unreported)"
        if (cAcc <= COMMA_GOOD_ACCURACY_M && pAcc >= cAcc * PHONE_WIN_FACTOR) {
            return Source.COMMA to "comma accuracy good"
        }
        if (pAcc < cAcc * PHONE_WIN_FACTOR) return Source.PHONE to "phone accuracy clearly better"
        if (cAcc > COMMA_GOOD_ACCURACY_M && pAcc < cAcc) return Source.PHONE to "comma accuracy poor, phone better"
        return Source.COMMA to "comma accuracy acceptable"
    }

    /** Current source lost outright: switch without votes/dwell. */
    private fun currentLost(state: State, comma: Sample, phone: Sample): Boolean =
        if (state.chosen == Source.COMMA) !commaUsable(comma) else !phoneUsable(phone) && commaUsable(comma)

    fun decide(state: State, comma: Sample, phone: Sample, nowMs: Long): Decision {
        val (winner, reason) = instantWinner(comma, phone)
        if (!state.started) {
            state.started = true
            state.chosen = winner
            state.chosenSinceMs = nowMs
            state.pendingVotes = 0
            return Decision(winner, reason, changed = true)
        }
        if (winner == state.chosen) {
            state.pendingVotes = 0
            return Decision(state.chosen, reason, changed = false)
        }
        if (currentLost(state, comma, phone)) {
            state.chosen = winner
            state.chosenSinceMs = nowMs
            state.pendingVotes = 0
            return Decision(winner, "$reason (current source lost, immediate)", changed = true)
        }
        state.pendingVotes++
        if (state.pendingVotes >= SWITCH_VOTES && nowMs - state.chosenSinceMs >= MIN_DWELL_MS) {
            state.chosen = winner
            state.chosenSinceMs = nowMs
            state.pendingVotes = 0
            return Decision(winner, reason, changed = true)
        }
        return Decision(state.chosen, "holding ${state.chosen} (hysteresis votes=${state.pendingVotes})", changed = false)
    }

    fun describe(comma: Sample, phone: Sample): String =
        "comma[fix=${comma.hasFix} acc=${comma.accuracyM?.takeIf { it.isFinite() }?.let { "${kotlin.math.round(it).toInt()}m" } ?: "?"} " +
            "age=${comma.ageMs?.let { "${it}ms" } ?: "?"} src=${comma.sourceTag.ifEmpty { "?" }}] " +
            "phone[fix=${phone.hasFix} acc=${phone.accuracyM?.takeIf { it.isFinite() }?.let { "${kotlin.math.round(it).toInt()}m" } ?: "?"} " +
            "age=${phone.ageMs?.let { "${it}ms" } ?: "?"}]"
}
