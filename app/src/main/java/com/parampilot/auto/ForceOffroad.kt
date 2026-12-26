package com.parampilot.auto

import org.json.JSONObject

/**
 * Force offroad for parked-gated requests (Param, 2026-12-25):
 * user asks for something parked-only while comma state is
 * driving/onroad but speed <5 mph -> prompt; yes forces offroad
 * via Galaxy drive-state, waits confirmation, retries the
 * original request once. Center-map button clears force
 * offroad back to Auto.
 *
 * Verified Galaxy contract (StarPilot drive_state/control.py +
 * galaxy/batch_routes.py on device):
 * GET /api/drive-state/status ->
 *   {mode: auto|offroad|onroad, revision, available,
 *    effective: onroad|offroad|null, overrideAllowed, reason}
 * POST /api/drive-state/action {mode, revision} (revision is
 * the 32-char status revision); Galaxy change requires Park +
 * disengaged admission, 409 with reason otherwise.
 */
object ForceOffroadPolicy {
    const val MAX_SPEED_MPH = 5.0
    const val SPEED_FRESH_MS = 5_000L

    data class Status(
        val mode: String?,
        val revision: String?,
        val available: Boolean,
        val effective: String?,
        val overrideAllowed: Boolean,
        val reason: String?
    ) {
        val forcedOffroad: Boolean get() = mode == "offroad"
    }

    fun parseStatus(json: JSONObject?): Status? {
        if (json == null) return null
        fun str(key: String): String? =
            if (json.isNull(key)) null
            else json.optString(key).trim().ifEmpty { null }
                .takeIf { it != "null" }
        return Status(
            mode = str("mode"),
            revision = str("revision"),
            available = json.optBoolean("available", false),
            effective = str("effective"),
            overrideAllowed = json.optBoolean("overrideAllowed", false),
            reason = str("reason")
        )
    }

    fun actionPayload(mode: String, revision: String): JSONObject =
        JSONObject().put("mode", mode).put("revision", revision)

    /**
     * Prompt only when: effective onroad (or deviceState
     * driving), fresh speed <5 mph, and admission allows the
     * override (park + disengaged). Stale/unknown speed, >=5,
     * or admission refusal = no prompt, fail safe.
     */
    fun shouldPrompt(
        status: Status?,
        deviceState: String?,
        speedMph: Double?,
        speedAgeMs: Long?
    ): Boolean {
        if (status == null || !status.available) return false
        if (status.forcedOffroad) return false
        if (!status.overrideAllowed) return false
        val onroad = status.effective == "onroad" ||
            deviceState.equals("driving", ignoreCase = true)
        if (!onroad) return false
        if (speedMph == null || !speedMph.isFinite()) return false
        if (speedAgeMs == null || speedAgeMs < 0 ||
            speedAgeMs > SPEED_FRESH_MS) return false
        return speedMph < MAX_SPEED_MPH
    }

    fun promptText(actionName: String, speedMph: Double): String =
        "Car is onroad at ${"%.1f".format(speedMph)} mph. " +
            "Force offroad to do $actionName? " +
            "Park and disengage controls first."

    /** Clear button visible only while forced offroad. */
    fun clearButtonVisible(status: Status?): Boolean =
        status?.forcedOffroad == true
}

/**
 * Blocking force/clear flow over an SgGalaxyClient. Call off the
 * UI thread. Polls status until effective state confirms or
 * timeout; journals outcomes, never auto-forces.
 */
object ForceOffroadFlow {

    data class Outcome(val ok: Boolean, val message: String)

    fun forceOffroad(
        client: SgGalaxyClient, actionName: String,
        pollMs: Long = 500, timeoutMs: Long = 15_000,
        sleep: (Long) -> Unit = { Thread.sleep(it) }
    ): Outcome = changeMode(
        client, "offroad", "offroad", actionName, pollMs, timeoutMs, sleep
    )

    fun clearForceOffroad(
        client: SgGalaxyClient,
        pollMs: Long = 500, timeoutMs: Long = 15_000,
        sleep: (Long) -> Unit = { Thread.sleep(it) }
    ): Outcome = changeMode(
        client, "auto", null, "clear force offroad",
        pollMs, timeoutMs, sleep
    )

    private fun changeMode(
        client: SgGalaxyClient, mode: String,
        expectedEffective: String?, actionName: String,
        pollMs: Long, timeoutMs: Long, sleep: (Long) -> Unit
    ): Outcome {
        val status = ForceOffroadPolicy.parseStatus(
            client.fetchDriveStateStatus()
        ) ?: return Outcome(false, "Drive state unavailable")
        val revision = status.revision
            ?: return Outcome(false, "Drive state has no revision")
        val (code, body) = client.postDriveStateAction(
            ForceOffroadPolicy.actionPayload(mode, revision)
        )
        if (code !in 200..299) {
            val reason = body?.optString("error").orEmpty()
                .ifEmpty { "HTTP $code" }
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP,
                "force offroad mode=$mode action=$actionName " +
                    "result=fail reason=$reason"
            )
            return Outcome(false, reason)
        }
        val startMs = System.currentTimeMillis()
        while (true) {
            val now = ForceOffroadPolicy.parseStatus(
                client.fetchDriveStateStatus()
            )
            if (now != null) {
                NavStateManager.forcedOffroad =
                    ForceOffroadPolicy.clearButtonVisible(now)
            }
            val confirmed = if (mode == "offroad") {
                now?.forcedOffroad == true &&
                    now.effective == expectedEffective
            } else {
                now?.mode == "auto"
            }
            if (confirmed) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_APP,
                    "force offroad mode=$mode action=$actionName " +
                        "result=ok effective=${now?.effective}"
                )
                return Outcome(
                    true,
                    if (mode == "offroad") {
                        "Forced offroad — doing $actionName"
                    } else {
                        "Force offroad cleared — back to Auto"
                    }
                )
            }
            if (System.currentTimeMillis() - startMs >= timeoutMs) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_APP,
                    "force offroad mode=$mode action=$actionName " +
                        "result=timeout effective=${now?.effective}"
                )
                return Outcome(
                    false,
                    "Drive state did not confirm $mode in time"
                )
            }
            sleep(pollMs)
        }
    }
}
