package com.parampilot.auto

/**
 * Where a destination is sent (Param, 2026-12-25: openpilot/sunnypilot
 * Navigation-alpha support).
 *
 * [GALAXY] is the existing StarPilot path: exact phone route,
 * multi-stop, offline/BLE/LAN/cloud. [ATHENA] is stock
 * openpilot/sunnypilot: destination-only lat/lng over comma athena,
 * comma routes itself, guidance onroad only, destination clears
 * offroad. Phone and car share this policy — no duplicated logic.
 */
enum class NavTarget { GALAXY, ATHENA }

/** User override in Settings → Connectivity. */
enum class NavTargetPreference(val label: String) {
    AUTO("Auto (Star on StarPilot)"),
    GALAXY("Star navigation (Galaxy)"),
    ATHENA("Stock navigation (athena)");

    companion object {
        fun parse(raw: String?): NavTargetPreference =
            entries.firstOrNull { it.name == raw } ?: AUTO
    }
}

object NavTargetPolicy {

    data class Resolution(val target: NavTarget?, val reason: String)

    /**
     * AUTO prefers a fresh StarPilot Galaxy presence (heartbeat is
     * the presence source of truth), falls back to athena when it is
     * configured and no Galaxy is present (stock fork), and otherwise
     * keeps the existing Galaxy/standalone/queue flow. A manual
     * athena pick without setup resolves to no target so the caller
     * surfaces the setup error instead of silently sending elsewhere.
     */
    fun resolve(
        preference: NavTargetPreference,
        galaxyFresh: Boolean,
        athenaConfigured: Boolean,
        // StarPilot: Galaxy primary incl. offline queue; AUTO
        // must not intercept a disconnected send with athena.
        starPilotGalaxyPrimary: Boolean = false
    ): Resolution = when (preference) {
        NavTargetPreference.GALAXY ->
            Resolution(NavTarget.GALAXY, "manual Galaxy")
        NavTargetPreference.ATHENA ->
            if (athenaConfigured) {
                Resolution(NavTarget.ATHENA, "manual athena")
            } else {
                Resolution(null, "athena picked but JWT/dongle not set up")
            }
        NavTargetPreference.AUTO -> when {
            galaxyFresh -> Resolution(NavTarget.GALAXY, "auto: Galaxy present")
            athenaConfigured && !starPilotGalaxyPrimary ->
                Resolution(NavTarget.ATHENA, "auto: no Galaxy, athena set up")
            else -> Resolution(NavTarget.GALAXY, "auto: athena not set up")
        }
    }

    /**
     * Athena takes one destination: a multi-stop trip collapses to
     * its FINAL stop. [remainingStops] are the stops queued AFTER
     * the current destination, so any remaining stop means collapse.
     * Returns the note to show the user, or null for single-stop.
     */
    fun collapseNote(remainingStops: Int, finalStopName: String?): String? =
        if (remainingStops <= 0) null else
            "openpilot takes one destination — sending final stop" +
                (finalStopName?.let { " '$it'" } ?: "") +
                "; earlier stops stay on the phone only"

    data class CollapsePlan(val sendDest: NavDestination, val note: String?)

    /** Shared phone/car collapse: final queued stop with coords
     *  wins; without coords the current destination is sent and the
     *  note still says remaining stops stay phone-only. */
    fun collapseDestination(
        dest: NavDestination, remaining: List<WaypointQueue.Stop>
    ): CollapsePlan {
        val finalStop = remaining.lastOrNull { it.hasCoords }
        val sendDest = if (finalStop != null) {
            NavDestination(
                finalStop.name, finalStop.name,
                finalStop.latitude!!, finalStop.longitude!!
            )
        } else dest
        val note = when {
            remaining.isEmpty() -> null
            finalStop != null -> collapseNote(remaining.size, finalStop.name)
            else -> "openpilot takes one destination — sending " +
                "'${dest.name}'; queued stops without coordinates " +
                "stay on the phone only"
        }
        return CollapsePlan(sendDest, note)
    }
}
