package com.parampilot.auto

/**
 * Phone navigation sync policy (I-59, 2026-12-11): phone navigation
 * sometimes never came up while the car showed the same trip.
 *
 * Two cleared latches exist: the shared one in [NavStateManager]
 * (set by a clear/end from any surface, reset by every fresh
 * destination selection — car, search, phone — via
 * [NavStateManager.markDestinationSelected]) and a phone-local copy
 * in MainActivity. The phone sync used to gate on the LOCAL copy,
 * which no car/search send path resets. So a destination cleared on
 * the phone and later restarted from the car (e.g. Home) lived in
 * shared state and on the car screen forever, while the phone
 * refused to apply it until a different destination was chosen.
 *
 * The shared latch is the authority: a shared destination with the
 * shared latch reset is a live trip the phone must render, whatever
 * the phone-local latch still says. A shared destination WITH the
 * shared latch set is the stale trip the user ended — never apply
 * it. Layer 2: pure rules only; MainActivity holds the mirrors.
 */
object PhoneNavSyncPolicy {

    /**
     * Whether the phone must adopt the shared destination into its
     * mirror. The phone-local latch is deliberately not an input: it is a
     * stale copy once the shared latch has been reset by a fresh
     * selection on any surface.
     */
    fun shouldApplySharedDestination(
        sharedDestinationPresent: Boolean,
        sharedCleared: Boolean
    ): Boolean = sharedDestinationPresent && !sharedCleared
}
