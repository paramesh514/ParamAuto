package com.parampilot.auto

import org.json.JSONObject

/**
 * Saved settings waiting for a restart (Galaxy restart-needs,
 * StarPilot testing Dec 2026): GET /api/settings/restart-needs
 * answers {items: [{kind: "car"|"comma", key, label}], carOn:
 * bool|null}. The web banner (galaxy/web/js/restart-needs.js)
 * groups them into "Restart car to apply settings:" /
 * "Restart comma to apply settings:" lines, offers Restart comma
 * (POST /api/software/action {action:"restart", confirmed:true})
 * only when the car is confirmed off (carOn == false), and polls
 * every 15 s while shown. This is the same model, native: the
 * banner shows at the top of Comma settings and of each settings
 * page, refreshes after every save, and clears itself once the
 * restart happened. Older commas without the endpoint answer
 * 404 — no banner, exactly as before.
 */
object RestartNeeds {

    data class Item(val kind: String, val key: String, val label: String)

    data class State(val items: List<Item>, val carOn: Boolean?)

    data class Line(val kind: String, val title: String, val items: List<Item>)

    const val POLL_MS = 15_000L
    const val RESTART_WAIT_MS = 90_000L
    const val ALPHA_KEY = "AlphaLongitudinalEnabled"

    /** Parse the endpoint answer; null when it isn't one. */
    fun parse(json: JSONObject?): State? {
        val arr = json?.optJSONArray("items") ?: return null
        val items = ArrayList<Item>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val kind = o.opt("kind") as? String ?: ""
            val label = (o.opt("label") as? String ?: "").trim()
            if ((kind != "car" && kind != "comma") || label.isEmpty()) continue
            items.add(Item(kind, o.opt("key") as? String ?: "", label))
        }
        val carOn = json.opt("carOn") as? Boolean
        return State(items, carOn)
    }

    /**
     * The banner lines, mirroring the web restartLines(): car
     * items show while the car is on; while parked only the
     * Alpha-longitudinal change stays visible (the controls still
     * reflect the last car start), titled "Applies at the next
     * car start". Comma items always show.
     */
    fun lines(state: State): List<Line> {
        val car = state.items.filter { it.kind == "car" }
        val comma = state.items.filter { it.kind == "comma" }
        val pending = if (state.carOn == true) {
            car
        } else {
            car.filter { it.key == ALPHA_KEY }
        }
        val out = ArrayList<Line>(2)
        if (pending.isNotEmpty()) {
            out.add(
                Line(
                    "car",
                    if (state.carOn == true) {
                        "Restart car to apply settings:"
                    } else {
                        "Applies at the next car start"
                    },
                    pending
                )
            )
        }
        if (comma.isNotEmpty()) {
            out.add(Line("comma", "Restart comma to apply settings:", comma))
        }
        return out
    }

    fun hasComma(state: State): Boolean =
        state.items.any { it.kind == "comma" }

    /** Restart is offered only with the car confirmed off. */
    fun canRestart(state: State): Boolean =
        hasComma(state) && state.carOn == false

    /** The note under the comma line, or null (web wording). */
    fun commaNote(state: State): String? = when {
        !hasComma(state) -> null
        state.carOn == true ->
            "Park and switch the comma to Offroad to restart it."
        state.carOn == null ->
            "Waiting for the comma to confirm Offroad status…"
        else -> null
    }

    /** POST /api/software/action restart body — exact key set. */
    fun restartBody(): JSONObject = JSONObject()
        .put("action", "restart")
        .put("confirmed", true)

    /** Restart failure wording by HTTP outcome (web wording). */
    fun errorMessage(code: Int, json: JSONObject?): String {
        val server = (json?.opt("error") as? String)?.trim()
            ?.ifEmpty { null }
        return when {
            code == 401 ->
                "Sign in to Galaxy again to restart the comma."
            server != null -> server
            code == 200 ->
                "The comma did not accept the restart. Try again."
            code > 0 -> "The comma refused the restart (HTTP $code)."
            else ->
                "Galaxy lost the connection. Check whether the " +
                    "comma is restarting before trying again."
        }
    }

    /** True when the restart answer confirms the request. */
    fun restartAccepted(json: JSONObject?): Boolean =
        json?.optBoolean("restartRequested", false) == true

    /**
     * One journal line per refresh that changes what the banner
     * shows (counts + carOn only — labels are the user's settings,
     * kept out of the journal).
     */
    fun journalLine(state: State): String {
        val shown = lines(state)
        val car = shown.firstOrNull { it.kind == "car" }?.items?.size ?: 0
        val comma = shown.firstOrNull { it.kind == "comma" }?.items?.size ?: 0
        return "restart-needs: car=$car comma=$comma carOn=${state.carOn}"
    }
}
