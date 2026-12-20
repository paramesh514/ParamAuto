package com.parampilot.auto

/**
 * Locked car layout decisions (Param, 2026-12-13 diagram approval):
 * pure layer-2 policy shared by the car renderer, NavScreen hit
 * testing, and the phone ETA close, so both surfaces agree.
 */
object CarVehicleAnchor {
    /** Full: puck centred in the RIGHT half (75% width), 3/4 down,
     *  so the left half carries banner/ETA/rail and the route ahead
     *  fills the right. Compact: puck middle of the panel, a bit
     *  up from 3/4 (~2/3 down). */
    fun anchor(area: CarVisibleArea, compact: Boolean): Pair<Float, Float> =
        if (compact) {
            area.centerX to area.top + area.height * 0.66f
        } else if (area.left > 0f) {
            // Host cards already own the left of the surface and
            // hudArea starts right of them: centre in that area,
            // else 75% again crams puck into speed cluster.
            area.centerX to area.top + area.height * 0.75f
        } else {
            area.left + area.width * 0.75f to area.top + area.height * 0.75f
        }
}

/** Comma internet for the globe / Net pill: green = internet,
 *  red slash / red dot = no internet, gray = unknown yet.
 *  Shared by car and
 *  phone so both surfaces agree. The verdict combines the nav
 *  snapshot word with the Galaxy Networks link word — see
 *  [ConnectivityMatrix.commaHasInternet] for why neither alone
 *  is enough (snapshot never says online; link refreshes only
 *  every 30 s). */
object CommaInternetState {
    enum class State { ONLINE, OFFLINE, UNKNOWN }

    fun resolve(
        commaConnected: Boolean,
        commaNetwork: String?,
        commaLink: String?
    ): State {
        if (!commaConnected) return State.OFFLINE
        return when (ConnectivityMatrix.commaHasInternet(commaLink, commaNetwork)) {
            true -> State.ONLINE
            false -> State.OFFLINE
            null -> State.UNKNOWN
        }
    }

    /** Verdict for the app's current shared state (car + phone). */
    fun current(): State = resolve(
        NavStateManager.isConnected,
        NavStateManager.commaNetwork,
        NavStateManager.commaNetworks?.link
    )
}

/** ETA X (Param, 2026-12-13): cancels ONLY the next destination
 *  in a multi-destination trip and continues to the following
 *  stop; with no stops left it ends the route. */
object EtaClosePolicy {
    enum class Action { ADVANCE_TO_NEXT_STOP, END_ROUTE }

    fun decide(remainingStops: Int): Action =
        if (remainingStops > 0) Action.ADVANCE_TO_NEXT_STOP else Action.END_ROUTE
}

/** Smaller host cards (Param, 2026-12-19): the host direction
 *  card carries ONE cue line (the road) and no extra road/
 *  place line; the host ETA card carries no destination/Home
 *  title line. Both are optional Step/TravelEstimate fields,
 *  so omitting them shrinks the host cards without dropping
 *  guidance: destination/stops stay behind More + fallback. */
object HostCardContent {
    private val WHITESPACE = Regex("\\s+")
    /** One line only: collapse any embedded newlines/runs of
     *  whitespace so the cue can never wrap to a second line
     *  of our making; blank falls back to a neutral cue. */
    fun cue(raw: String?, fallback: String = "Route"): String {
        val oneLine = raw?.replace(WHITESPACE, " ")?.trim()
        return if (oneLine.isNullOrEmpty()) fallback else oneLine
    }
    /** Extra Step road line: never sent (smaller turn card). */
    fun roadLine(): String? = null
    /** TravelEstimate trip/destination title: never sent
     *  (smaller ETA card, no "Home" title line). */
    fun tripText(): String? = null
}
