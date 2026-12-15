package com.parampilot.auto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpsSharingPolicyTest {

    @Test fun `navigation sharing stops when nothing needs it`() {
        assertFalse(GpsSharingPolicy.navigationSharingNeeded(
            hasActiveDestination = false, hasQueuedDestination = false,
            hasArmedWaypointRemainder = false, destinationPendingGrace = false))
    }

    @Test fun `active destination keeps sharing`() {
        assertTrue(GpsSharingPolicy.navigationSharingNeeded(
            hasActiveDestination = true, hasQueuedDestination = false,
            hasArmedWaypointRemainder = false, destinationPendingGrace = false))
    }

    @Test fun `queued destination keeps sharing`() {
        assertTrue(GpsSharingPolicy.navigationSharingNeeded(
            hasActiveDestination = false, hasQueuedDestination = true,
            hasArmedWaypointRemainder = false, destinationPendingGrace = false))
    }

    @Test fun `armed waypoint remainder keeps sharing`() {
        assertTrue(GpsSharingPolicy.navigationSharingNeeded(
            hasActiveDestination = false, hasQueuedDestination = false,
            hasArmedWaypointRemainder = true, destinationPendingGrace = false))
    }

    @Test fun `phone only nav does not need sharing`() {
        assertFalse(GpsSharingPolicy.navigationSharingNeeded(
            hasActiveDestination = true, hasQueuedDestination = false,
            hasArmedWaypointRemainder = false, destinationPendingGrace = true,
            isPhoneOnlyNav = true))
        assertTrue(GpsSharingPolicy.navigationSharingNeeded(
            hasActiveDestination = true, hasQueuedDestination = true,
            hasArmedWaypointRemainder = false, destinationPendingGrace = false,
            isPhoneOnlyNav = true))
    }

    @Test fun `pending grace keeps sharing`() {
        assertTrue(GpsSharingPolicy.navigationSharingNeeded(
            hasActiveDestination = false, hasQueuedDestination = false,
            hasArmedWaypointRemainder = false, destinationPendingGrace = true))
    }
}
