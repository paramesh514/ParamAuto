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

/** Comma internet for the globe icon: green globe = internet,
 *  gray globe + red slash = no internet, gray = unknown yet. */
object CommaInternetState {
    enum class State { ONLINE, OFFLINE, UNKNOWN }

    fun resolve(commaConnected: Boolean, commaNetwork: String?): State = when {
        !commaConnected -> State.OFFLINE
        commaNetwork.equals("offline", ignoreCase = true) -> State.OFFLINE
        commaNetwork.equals("online", ignoreCase = true) -> State.ONLINE
        else -> State.UNKNOWN
    }
}

/** ETA X (Param, 2026-12-13): cancels ONLY the next destination
 *  in a multi-destination trip and continues to the following
 *  stop; with no stops left it ends the route. */
object EtaClosePolicy {
    enum class Action { ADVANCE_TO_NEXT_STOP, END_ROUTE }

    fun decide(remainingStops: Int): Action =
        if (remainingStops > 0) Action.ADVANCE_TO_NEXT_STOP else Action.END_ROUTE
}
