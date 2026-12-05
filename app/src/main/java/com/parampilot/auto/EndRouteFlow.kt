package com.parampilot.auto

/**
 * Device-confirmed End Route discipline (Feature 3).
 *
 * Ending navigation follows the same rule as starting it ("Destination is
 * only accept in app if it is accepted by device"): local state and UI are
 * cleared only after the comma confirms the clear action. On an SG comma the
 * clear is attempted via the typed API first, with the legacy clear as a
 * fallback — mirroring the fallback the old fire-and-forget flow used.
 *
 * Pure decision + message helpers shared by the phone UI (MainActivity) and
 * the Android Auto screen (NavScreen).
 */
object EndRouteFlow {

    /**
     * Whether ending the route needs the comma's confirmation at
     * all (Param, 2026-12-05: "Don't throw comma errors if it is
     * not connected. Consider it as local navigation"). When the
     * comma is not connected there is nothing to confirm against:
     * the end is a purely local clear and no comma error is shown.
     */
    fun confirmWithComma(commaConnected: Boolean): Boolean = commaConnected

    /** How an End Route tap proceeds. */
    enum class Action { LOCAL, CONFIRM }

    /**
     * The full End Route decision (agy review, 2026-12-05). The
     * pure-local shortcut is only safe when the comma holds nothing
     * to clear:
     * - the destination is still in the offline queue (the comma
     *   never accepted it), or
     * - the comma is not connected on any path AND no comma snapshot
     *   ever confirmed this destination.
     * A destination a snapshot DID confirm lives on the comma: a
     * single failed poll flips commaFound for a second, and ending
     * such a route locally would leave the comma navigating while
     * the phone and car UI claim it ended — so it goes through the
     * confirmation flow (which attempts the clear and surfaces a
     * failure instead of hiding the route). A stuck route (the
     * comma kept the destination after a confirmed clear) always
     * takes the confirmation path via [isStuck]: the clear that
     * produced the stuck state already reset the snapshot flag, so
     * the other inputs alone would misread it as local.
     */
    fun decide(
        commaConnected: Boolean,
        isQueued: Boolean,
        bleConnected: Boolean,
        snapshotConfirmed: Boolean,
        isStuck: Boolean = false
    ): Action =
        if (!isStuck &&
            (isQueued || (!commaConnected && !bleConnected && !snapshotConfirmed))
        ) {
            Action.LOCAL
        } else {
            Action.CONFIRM
        }

    /** True when any attempted clear path was confirmed by the comma. */
    fun confirmed(attemptedSg: Boolean, sgOk: Boolean, legacyOk: Boolean): Boolean =
        if (attemptedSg) (sgOk || legacyOk) else legacyOk

    /** Toast text when the comma did not confirm the end of navigation. */
    fun failureMessage(lastError: String?): String =
        "End route NOT confirmed by the comma — ${lastError?.takeIf { it.isNotBlank() } ?: "no confirmation from the device"}"
}
