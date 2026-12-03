package com.parampilot.auto

/**
 * Destination drop heal (Addendum 168): decides whether a destination
 * the comma confirmed and then silently dropped gets ONE automatic
 * re-send — the fix for the auto-cancelling destinations Param hit on
 * 2026-11-30, 2026-12-01 and 2026-12-02 (journals: destination
 * accepted with HTTP 200, comma status confirms it, then a status
 * snapshot ~6 s later shows no destination, with nobody ending the
 * route).
 *
 * The mechanism, pinned from the StarPilot server source: a place
 * picked from comma search (the app's selectPlace) is stored by the
 * comma ONLY in a revision-keyed temporary slot — the durable
 * navigation document's destination stays empty. On the comma build
 * live during the incidents (7.0.3 @ 3272a31f), ANY later
 * navigation-settings write (a "configure" action) ran without
 * preserving that slot, so the write silently deleted the
 * destination; the next status poll then reported none. The app's
 * only automatic configure is the Google budget provider switch in
 * CommaClient (now also gated on no active route — see
 * maybeSwitchCommaProvidersOnBudget), and its racing attempts are
 * the HTTP 409s in those journals. The comma's newer build
 * (1bc5b7c7) preserves the slot for SOME patch keys (providers,
 * googleKey) but not others (the Mapbox token), and other sessions
 * (Galaxy web) can write too — so the app also heals: when the
 * dropped destination is the one this app sent moments ago, the app
 * re-sends it once as a durable select. The server forbids promoting
 * the still-active temporary place, but after a drop the slot is
 * empty, so the re-send is accepted.
 *
 * Layer 2: pure rules only. NavigationManager holds the send
 * bookkeeping (last sent destination / target / time, and which send
 * was already healed) and executes the re-send; this object only
 * decides.
 */
object DestinationDropHeal {

    /**
     * How long after the send a silent drop still counts as the
     * auto-cancel signature. The observed drops landed ~6 s after
     * acceptance; two minutes leaves generous room for slow
     * transports while staying far inside any real drive, so a
     * genuine end-of-trip can never be mistaken for a drop.
     */
    const val HEAL_WINDOW_MS = 120_000L

    /** Snapshot statuses that mean the trip legitimately ended. */
    private val TERMINAL_STATUSES = setOf("arrived", "cancelled", "disabled")

    /** The traced-destination key format, shared with the snapshot observer. */
    fun keyOf(dest: NavDestination): String =
        String.format(java.util.Locale.US, "%.5f,%.5f", dest.latitude, dest.longitude)

    /**
     * @param droppedKey the observer's traced key of the destination
     *   that just vanished (null when nothing was traced).
     * @param sentDest the destination this app last sent, if any.
     * @param sentTarget the base URL that send went to.
     * @param sentAtMs when that send completed.
     * @param healedForSentAtMs the send timestamp already healed, if
     *   any — a send is healed at most once.
     * @param clearedByUser the user ended the route in the app.
     * @param status the drop snapshot's status string.
     */
    fun decide(
        droppedKey: String?,
        sentDest: NavDestination?,
        sentTarget: String?,
        sentAtMs: Long,
        healedForSentAtMs: Long,
        clearedByUser: Boolean,
        status: String,
        nowMs: Long
    ): Boolean {
        if (droppedKey == null || sentDest == null || sentTarget == null) return false
        if (clearedByUser) return false
        if (status.lowercase() in TERMINAL_STATUSES) return false
        if (sentAtMs <= 0L || healedForSentAtMs == sentAtMs) return false
        if (nowMs - sentAtMs !in 0..HEAL_WINDOW_MS) return false
        if (sentDest.latitude.isNaN() || sentDest.longitude.isNaN()) return false
        if (sentDest.latitude == 0.0 && sentDest.longitude == 0.0) return false
        return keyOf(sentDest) == droppedKey
    }
}
