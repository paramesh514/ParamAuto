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
     * The full End Route decision (agy review, 2026-12-05;
     * disconnected case settled by Param's Addendum 176 ruling,
     * agy round-6 F1). The end is LOCAL whenever:
     * - the destination is still in the offline queue (the comma
     *   never accepted it), or
     * - the comma is not connected on ANY path — Param's rule:
     *   while disconnected, navigation actions are local, with no
     *   comma confirmation and no comma error. That holds even
     *   for a snapshot-confirmed or stuck destination: routing it
     *   to the confirmation flow while unreachable strands the
     *   trip on phone and car indefinitely (every attempt fails,
     *   nothing ever clears). The local clear sets
     *   navClearedByUser + clearedDestination, so a reconnect
     *   does not silently re-adopt the trip; if the comma still
     *   holds it, the STUCK state surfaces and the user can
     *   retry the device clear while connected.
     * Otherwise (some path is connected and the comma holds the
     * destination) the end goes through the confirmation flow,
     * which attempts the clear and surfaces a failure instead of
     * hiding the route.
     */
    fun decide(
        commaConnected: Boolean,
        isQueued: Boolean,
        snapshotConfirmed: Boolean,
        isStuck: Boolean = false
    ): Action =
        when {
            isQueued -> Action.LOCAL
            // commaConnected is fresh presence (isConnected),
            // which already counts proven ACTIVE Bluetooth;
            // background GATT must not override standalone.
            !commaConnected -> Action.LOCAL
            // Connected: always send the clear (review H2). A
            // snapshot may simply not have confirmed the start
            // yet (or quiet mode suppressed it); the clear is
            // idempotent, skipping it resurrects the route.
            else -> Action.CONFIRM
        }

    /** True when any attempted clear path was confirmed by the comma. */
    fun confirmed(attemptedSg: Boolean, sgOk: Boolean, legacyOk: Boolean): Boolean =
        if (attemptedSg) (sgOk || legacyOk) else legacyOk

    /** Toast text when the comma did not confirm the end of navigation. */
    fun failureMessage(lastError: String?): String =
        "End route NOT confirmed by the comma — ${lastError?.takeIf { it.isNotBlank() } ?: "no confirmation from the device"}"
}
