package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure model/parser/payload layer for StarPort's guided setup
 * ladder (tracker idea #157, follow-up to #13).
 *
 * Contract pinned from StarPilot source (galaxy/server.py +
 * galaxy/web/js/starport-guided.js, checked 2026-12-18):
 * - GET /api/starport/pairing/status answers
 *   {pairing, selectedReceiver, runtime}; runtime carries
 *   state/running/label/detail/hangups, setup_ladder
 *   {current, learned, exhausted, passes, max_passes, successes,
 *   steps[{id,label,state,description,tries,reason}]}, and
 *   fix_suggestion {rule, detail} (advice only — nothing is
 *   switched on from the suggestion itself).
 * - POST /api/starport/control takes exactly
 *   {"action":"continue_ladder"} or
 *   {"action":"dismiss_fix_suggestion","rule":"<rule>"} and
 *   answers 200 {"status": <fresh runtime>}; refusals carry the
 *   comma's own {"error"} text (409 enable/pairing first, 401
 *   sign in, 503 unavailable).
 *
 * Portal semantics mirrored: the handshake steps are worth
 * showing once an option was tried, failed, worked, or is
 * remembered for this car; "Round N of M" shows only while the
 * options are still being worked through; Continue is offered
 * only in the dongle_restart state, where the portal shows it.
 */
object StarPortGuided {

    const val PAGE_ID = "starport_options"
    const val STATE_DONGLE_RESTART = "dongle_restart"
    const val STATUS_PATH = "/api/starport/pairing/status"
    const val CONTROL_PATH = "/api/starport/control"

    const val MAX_STEPS = 32
    const val MAX_RULE_LEN = 64
    const val MAX_LABEL_LEN = 120
    const val MAX_DETAIL_LEN = 400
    const val MAX_COUNTER = 999

    const val EXHAUSTED_NOTICE =
        "We tried every option we have this drive. We keep what " +
            "works best and will try again the next time the car starts."
    const val RESTART_TITLE = "Your dongle keeps hanging up"
    const val RESTART_DETAIL =
        "Unplug it for 10 seconds, plug it back in and keep the " +
            "car on. We carry on by ourselves when it comes back, " +
            "or tap Continue."

    data class LadderStep(
        val id: String,
        val label: String,
        val state: String,
        val description: String,
        val tries: Int,
        val reason: String
    )

    data class Ladder(
        val current: String,
        val learned: Boolean,
        val exhausted: Boolean,
        val passes: Int,
        val maxPasses: Int,
        val successes: Int,
        val steps: List<LadderStep>
    ) {
        /** Portal handshakeSteps: only interesting ladders show. */
        val visibleSteps: List<LadderStep>
            get() = if (learned || steps.any {
                    it.state == "failed" || it.state == "worked" ||
                        it.tries > 0
                }
            ) steps else emptyList()

        /** Portal ladderRound: "" once learned or used up. */
        val roundLabel: String
            get() = if (learned || exhausted || maxPasses <= 0) ""
            else "Round ${minOf(passes + 1, maxPasses)} of $maxPasses"
    }

    data class FixSuggestion(val rule: String, val detail: String)

    data class Runtime(
        val state: String,
        val running: Boolean,
        val detail: String,
        val hangups: Int,
        val ladder: Ladder?,
        val suggestion: FixSuggestion?
    ) {
        /** Portal offers Continue only while a dongle restart waits. */
        val canContinue: Boolean get() = state == STATE_DONGLE_RESTART

        /** Anything worth a guided card above the settings rows. */
        val hasGuidance: Boolean
            get() = canContinue || suggestion != null ||
                ladder?.exhausted == true ||
                ladder?.visibleSteps?.isNotEmpty() == true
    }

    /** Runtime out of a GET pairing/status answer, or null. */
    fun parseStatusResponse(json: JSONObject?): Runtime? =
        parseRuntime(json?.opt("runtime") as? JSONObject)

    /** Runtime out of a POST control answer {"status": ...}. */
    fun parseControlResponse(json: JSONObject?): Runtime? =
        parseRuntime(json?.opt("status") as? JSONObject)

    /**
     * Defensive parse: a malformed ladder/suggestion drops that
     * piece only — the rest of the runtime still renders, like
     * the portal's tolerant readers. Null only when there is no
     * runtime object at all (older comma / service down).
     */
    fun parseRuntime(json: JSONObject?): Runtime? {
        if (json == null) return null
        return Runtime(
            state = cappedString(json, "state", MAX_LABEL_LEN),
            running = json.opt("running") as? Boolean ?: false,
            detail = cappedString(json, "detail", MAX_DETAIL_LEN),
            hangups = boundedInt(json, "hangups"),
            ladder = parseLadder(json.opt("setup_ladder") as? JSONObject),
            suggestion = parseSuggestion(
                json.opt("fix_suggestion") as? JSONObject
            )
        )
    }

    private fun parseLadder(json: JSONObject?): Ladder? {
        if (json == null) return null
        val stepsJson = json.opt("steps") as? JSONArray
        val steps = ArrayList<LadderStep>()
        if (stepsJson != null) {
            for (i in 0 until minOf(stepsJson.length(), MAX_STEPS)) {
                val step = stepsJson.opt(i) as? JSONObject ?: continue
                val label = cappedString(step, "label", MAX_LABEL_LEN)
                if (label.isBlank()) continue
                steps.add(
                    LadderStep(
                        id = cappedString(step, "id", MAX_RULE_LEN),
                        label = label,
                        state = cappedString(step, "state", MAX_RULE_LEN),
                        description = cappedString(
                            step, "description", MAX_DETAIL_LEN
                        ),
                        tries = boundedInt(step, "tries"),
                        reason = cappedString(
                            step, "reason", MAX_DETAIL_LEN
                        )
                    )
                )
            }
        }
        return Ladder(
            current = cappedString(json, "current", MAX_RULE_LEN),
            learned = json.opt("learned") as? Boolean ?: false,
            exhausted = json.opt("exhausted") as? Boolean ?: false,
            passes = boundedInt(json, "passes"),
            maxPasses = boundedInt(json, "max_passes"),
            successes = boundedInt(json, "successes"),
            steps = steps
        )
    }

    private fun parseSuggestion(json: JSONObject?): FixSuggestion? {
        if (json == null) return null
        val rule = json.opt("rule") as? String ?: return null
        val detail = json.opt("detail") as? String ?: return null
        if (rule.isBlank() || rule.length > MAX_RULE_LEN) return null
        if (detail.isBlank()) return null
        return FixSuggestion(rule, detail.trim().take(MAX_DETAIL_LEN))
    }

    /** Exact POST body: {"action":"continue_ladder"} — no other keys. */
    fun continuePayload(): JSONObject =
        JSONObject().put("action", "continue_ladder")

    /**
     * Exact POST body for dismissing one suggestion. The server
     * truncates rule to 64 chars; we refuse longer/blank rules
     * instead of silently dismissing a different rule.
     */
    fun dismissPayload(rule: String): JSONObject {
        require(rule.isNotBlank() && rule.length <= MAX_RULE_LEN) {
            "Invalid fix-suggestion rule"
        }
        return JSONObject()
            .put("action", "dismiss_fix_suggestion")
            .put("rule", rule)
    }

    /** One journal line per guided-card load/action outcome. */
    fun journalLine(event: String, runtime: Runtime?): String {
        if (runtime == null) return "starport guided $event: no runtime"
        val ladder = runtime.ladder
        return "starport guided $event: state=${runtime.state} " +
            "running=${runtime.running} hangups=${runtime.hangups} " +
            "ladder=${ladder?.current ?: "none"} " +
            "learned=${ladder?.learned ?: false} " +
            "exhausted=${ladder?.exhausted ?: false} " +
            "steps=${ladder?.visibleSteps?.size ?: 0} " +
            "suggestion=${runtime.suggestion?.rule ?: "none"} " +
            "canContinue=${runtime.canContinue}"
    }

    /** Server error text wins; else a plain per-code message. */
    fun errorMessage(code: Int, json: JSONObject?): String {
        val server = (json?.opt("error") as? String)
            ?.trim()?.take(MAX_DETAIL_LEN)?.ifEmpty { null }
        if (server != null) return server
        return when (code) {
            401 -> "Sign in to Galaxy — StarPort guidance needs a " +
                "local or Bluetooth connection"
            409 -> "StarPort refused — finish or cancel pairing first"
            503 -> "StarPort service is unavailable"
            200 -> "Unexpected response from comma — refreshing"
            SgGalaxyClient.CODE_AMBIGUOUS ->
                "Outcome unknown — check the card before retrying"
            -1, 0 -> "The comma didn't answer — check the connection"
            else -> "Comma answered HTTP $code"
        }
    }

    /** Card title, mirroring the portal guided header. */
    fun cardTitle(runtime: Runtime): String {
        val round = runtime.ladder?.roundLabel.orEmpty()
        return when {
            runtime.canContinue -> RESTART_TITLE
            round.isNotEmpty() -> "StarPort setup · $round"
            else -> "StarPort setup"
        }
    }

    /** One step row title with its state mark. */
    fun stepTitle(step: LadderStep): String =
        "${stepMark(step.state)} ${step.label}"

    /** Step state mark for the card, mirroring the portal icons. */
    fun stepMark(state: String): String = when (state) {
        "worked" -> "✓"
        "failed" -> "✕"
        "skipped" -> "–"
        "current" -> "…"
        else -> "○"
    }

    /** Secondary line under a step label, or "" when nothing to add. */
    fun stepDetail(step: LadderStep): String {
        val parts = ArrayList<String>(3)
        if (step.description.isNotBlank()) parts.add(step.description)
        if (step.tries > 0) {
            parts.add(if (step.tries == 1) "1 try" else "${step.tries} tries")
        }
        if (step.reason.isNotBlank()) parts.add("last: ${step.reason}")
        return parts.joinToString(" · ")
    }

    private fun cappedString(
        json: JSONObject, key: String, maxLen: Int
    ): String =
        (json.opt(key) as? String)?.trim()?.take(maxLen) ?: ""

    private fun boundedInt(json: JSONObject, key: String): Int {
        val value = (json.opt(key) as? Number)?.toLong() ?: return 0
        return value.coerceIn(0, MAX_COUNTER.toLong()).toInt()
    }
}
