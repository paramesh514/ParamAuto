package com.parampilot.auto

/**
 * Shared phone-to-comma GPS sharing lifecycle (Paramesh, 2026-12-14:
 * satellite sharing stayed blue on the search screen after navigation
 * ended, parked). One policy for phone + car: a navigation sharing
 * session may run only while something actually needs it — an active
 * destination, a queued destination awaiting send, an armed
 * multi-stop remainder whose next stop is starting, or the brief
 * destination-pending grace after a send. Every end path (arrival,
 * ETA X / end route, cancel, comma-side clear) stops sharing through
 * [PhoneGpsFeeder.stop] with a journalled reason; this policy is the
 * backstop that stops a leaked session at the next fix.
 */
object GpsSharingPolicy {

    fun navigationSharingNeeded(
        hasActiveDestination: Boolean,
        hasQueuedDestination: Boolean,
        hasArmedWaypointRemainder: Boolean,
        destinationPendingGrace: Boolean,
        isPhoneOnlyNav: Boolean = false
    ): Boolean =
        hasQueuedDestination || hasArmedWaypointRemainder ||
            (!isPhoneOnlyNav &&
                (hasActiveDestination || destinationPendingGrace))
}
