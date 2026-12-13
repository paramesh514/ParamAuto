package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tracker idea #5: end-route lock time-boxing. Ending a route
 * in-app must not block a genuinely new comma route to the
 * SAME destination until the app restarts, and must never
 * resurrect the ended route while the comma continuously
 * carries it (the stuck-route signature).
 */
class EndRouteLatchTest {

    private val box = EndRouteFlow.LATCH_TIME_BOX_MS
    private val t0 = 1_800_000_000_000L

    // ---- Pure policy (EndRouteFlow.latchRelease) ----

    @Test
    fun differentDestinationAlwaysReleases() {
        assertEquals(
            EndRouteFlow.LatchRelease.DIFFERENT_DESTINATION,
            EndRouteFlow.latchRelease(
                EndRouteFlow.LatchState(false, t0, t0),
                sameAsCleared = false,
                nowMs = t0 + 1_000L
            )
        )
    }

    @Test
    fun sameDestinationAfterObservedGapReleasesImmediately() {
        // End confirmed destination-less, new route to the same
        // place 30 s later: genuinely new, adopt now.
        assertEquals(
            EndRouteFlow.LatchRelease.END_CONFIRMED,
            EndRouteFlow.latchRelease(
                EndRouteFlow.LatchState(true, t0, t0),
                sameAsCleared = true,
                nowMs = t0 + 30_000L
            )
        )
    }

    @Test
    fun sameDestinationWithoutGapStaysBlockedInsideBox() {
        assertEquals(
            EndRouteFlow.LatchRelease.BLOCKED,
            EndRouteFlow.latchRelease(
                EndRouteFlow.LatchState(false, t0, t0),
                sameAsCleared = true,
                nowMs = t0 + box - 1L
            )
        )
    }

    @Test
    fun sameDestinationReleasesAfterQuietTimeBox() {
        // Offline end, no observation since, reconnect after
        // the box carrying the same destination: adopt.
        assertEquals(
            EndRouteFlow.LatchRelease.TIME_BOX_EXPIRED,
            EndRouteFlow.latchRelease(
                EndRouteFlow.LatchState(false, t0, t0),
                sameAsCleared = true,
                nowMs = t0 + box
            )
        )
    }

    @Test
    fun continuousObservationNeverExpires() {
        // Stuck route: observed a minute ago, however old the
        // latch is. Expiring here would resurrect a cancelled
        // route mid-drive.
        assertEquals(
            EndRouteFlow.LatchRelease.BLOCKED,
            EndRouteFlow.latchRelease(
                EndRouteFlow.LatchState(false, t0, t0 + 4L * box),
                sameAsCleared = true,
                nowMs = t0 + 4L * box + 60_000L
            )
        )
        // ...but once observations stop for a full box, the
        // next appearance is a new route.
        assertEquals(
            EndRouteFlow.LatchRelease.TIME_BOX_EXPIRED,
            EndRouteFlow.latchRelease(
                EndRouteFlow.LatchState(false, t0, t0 + 4L * box),
                sameAsCleared = true,
                nowMs = t0 + 5L * box
            )
        )
    }

    @Test
    fun unknownStampAndBackwardsClockNeverExpire() {
        assertEquals(
            EndRouteFlow.LatchRelease.BLOCKED,
            EndRouteFlow.latchRelease(
                EndRouteFlow.LatchState(false, 0L, 0L),
                sameAsCleared = true,
                nowMs = t0 + 10L * box
            )
        )
        assertEquals(
            EndRouteFlow.LatchRelease.BLOCKED,
            EndRouteFlow.latchRelease(
                EndRouteFlow.LatchState(false, t0, t0),
                sameAsCleared = true,
                nowMs = t0 - box
            )
        )
    }

    @Test
    fun journalLineNamesReasonAndAge() {
        val line = EndRouteFlow.latchReleaseJournalLine(
            EndRouteFlow.LatchRelease.END_CONFIRMED, "Home", t0, t0 + 5L * 60_000L
        )
        assertTrue(line.contains("comma confirmed end"))
        assertTrue(line.contains("Home"))
        assertTrue(line.contains("after 5m"))
    }

    // ---- Shared-state integration (NavStateManager) ----

    private var fakeNowMs = t0

    private fun installFakeClock() {
        fakeNowMs = t0
        NavStateManager.latchClockMs = { fakeNowMs }
    }

    private fun resetSharedState() {
        NavStateManager.clear()
        NavStateManager.setNavClearedByUser(false)
        NavStateManager.noteNewDestination()
        NavStateManager.latchClockMs =
            { android.os.SystemClock.elapsedRealtime() }
    }

    @Test
    fun gapThenSameDestinationReleasesLatch() {
        val home = NavDestination("Home", "Home", 33.6, -112.1)
        installFakeClock()
        try {
            NavStateManager.markDestinationSelected(home)
            NavStateManager.clear()
            assertTrue(NavStateManager.navClearedByUser)
            // Comma still carrying it right after the end: blocked.
            assertFalse(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    home, NavStateManager.navClearedAtMs + 10_000L
                )
            )
            assertTrue(NavStateManager.navClearedByUser)
            // Comma observed destination-less, then a new route
            // to Home: released, latch fully reset.
            NavStateManager.noteEndRouteSnapshotConfirmed(destinationAbsent = true)
            assertTrue(NavStateManager.endConfirmedByComma)
            assertTrue(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    home, NavStateManager.navClearedAtMs + 60_000L
                )
            )
            assertFalse(NavStateManager.navClearedByUser)
            assertEquals(null, NavStateManager.clearedDestination)
            assertEquals(0L, NavStateManager.navClearedAtMs)
            assertFalse(NavStateManager.endConfirmedByComma)
        } finally {
            resetSharedState()
        }
    }

    @Test
    fun timeBoxReleasesOnlyAfterQuietPeriod() {
        val home = NavDestination("Home", "Home", 33.6, -112.1)
        installFakeClock()
        try {
            NavStateManager.markDestinationSelected(home)
            NavStateManager.clear()
            val clearedAt = NavStateManager.navClearedAtMs
            assertTrue(clearedAt > 0L)
            // Observed again just before the box expires: that
            // observation restarts the quiet period.
            assertFalse(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    home, clearedAt + box - 1L
                )
            )
            assertFalse(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    home, clearedAt + box + 60_000L
                )
            )
            // A full quiet box after the last observation
            // (the blocked check above stamped it again).
            assertTrue(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    home, clearedAt + box + 60_000L + box
                )
            )
            assertFalse(NavStateManager.navClearedByUser)
        } finally {
            resetSharedState()
        }
    }

    @Test
    fun differentPlaceWithSameNameIsNotBlocked() {
        // Coordinates decide when a cleared record exists: a
        // different "Home" across town is a new trip.
        val home = NavDestination("Home", "Home", 33.6, -112.1)
        val otherHome = NavDestination("Home", "Home", 34.6, -112.1)
        installFakeClock()
        try {
            NavStateManager.markDestinationSelected(home)
            NavStateManager.clear()
            assertTrue(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    otherHome, NavStateManager.navClearedAtMs + 1_000L
                )
            )
            assertFalse(NavStateManager.navClearedByUser)
        } finally {
            resetSharedState()
        }
    }

    @Test
    fun selectionResetsLatchMetadata() {
        val home = NavDestination("Home", "Home", 33.6, -112.1)
        installFakeClock()
        try {
            NavStateManager.markDestinationSelected(home)
            NavStateManager.clear()
            NavStateManager.noteEndRouteSnapshotConfirmed(destinationAbsent = true)
            assertTrue(NavStateManager.endConfirmedByComma)
            // Picking a destination in-app starts clean: the
            // previous trip's confirmed gap must not release
            // this trip's latch later.
            NavStateManager.markDestinationSelected(home)
            assertFalse(NavStateManager.navClearedByUser)
            assertFalse(NavStateManager.endConfirmedByComma)
            assertEquals(0L, NavStateManager.navClearedAtMs)
            NavStateManager.clear()
            assertFalse(NavStateManager.endConfirmedByComma)
            assertFalse(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    home, NavStateManager.navClearedAtMs + 60_000L
                )
            )
        } finally {
            resetSharedState()
        }
    }

    @Test
    fun stillHasObservationExtendsQuietWindow() {
        val home = NavDestination("Home", "Home", 33.6, -112.1)
        installFakeClock()
        try {
            NavStateManager.markDestinationSelected(home)
            NavStateManager.clear()
            // Comma still carrying Home just before expiry.
            fakeNowMs = t0 + box - 1L
            NavStateManager.noteEndRouteSnapshotStillHasDestination(home)
            assertEquals(t0 + box - 1L, NavStateManager.lastEndedDestSeenAtMs)
            assertFalse(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    home, t0 + box + 60_000L
                )
            )
        } finally {
            resetSharedState()
        }
    }

    @Test
    fun clearPreservesObservedGapAndRestamps() {
        val home = NavDestination("Home", "Home", 33.6, -112.1)
        installFakeClock()
        try {
            NavStateManager.markDestinationSelected(home)
            NavStateManager.clear()
            // Comma observed destination-less under the latch,
            // then a retry clear lands: gap preserved, box
            // re-stamped from the retry.
            NavStateManager.noteEndRouteSnapshotConfirmed(
                destinationAbsent = true
            )
            fakeNowMs = t0 + 120_000L
            NavStateManager.clear()
            assertTrue(NavStateManager.endConfirmedByComma)
            assertEquals(t0 + 120_000L, NavStateManager.navClearedAtMs)
            assertTrue(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    home, t0 + 180_000L
                )
            )
        } finally {
            resetSharedState()
        }
    }

    @Test
    fun endedStatusWithDestinationIsNotAGap() {
        val home = NavDestination("Home", "Home", 33.6, -112.1)
        installFakeClock()
        try {
            NavStateManager.markDestinationSelected(home)
            NavStateManager.clear()
            // Ended status still carrying the destination
            // record: not proof the comma dropped it.
            NavStateManager.noteEndRouteSnapshotConfirmed(
                destinationAbsent = false
            )
            assertFalse(NavStateManager.endConfirmedByComma)
            assertFalse(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    home, t0 + 60_000L
                )
            )
        } finally {
            resetSharedState()
        }
    }

    @Test
    fun nameFallbackWhenClearedRecordGone() {
        val home = NavDestination("Home", "Home", 33.6, -112.1)
        val work = NavDestination("Work", "Work", 33.7, -112.2)
        installFakeClock()
        try {
            NavStateManager.markDestinationSelected(home)
            NavStateManager.clear()
            NavStateManager.noteLocalEndAwaitingReconnect()
            // STUCK-retry shape: record gone, name retained.
            NavStateManager.clearedDestination = null
            assertFalse(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    home, t0 + 60_000L
                )
            )
            assertTrue(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    work, t0 + 61_000L
                )
            )
        } finally {
            resetSharedState()
        }
    }

    @Test
    fun unlockingClearsRecordAndStamps() {
        val home = NavDestination("Home", "Home", 33.6, -112.1)
        installFakeClock()
        try {
            NavStateManager.markDestinationSelected(home)
            NavStateManager.clear()
            assertEquals(home, NavStateManager.clearedDestination)
            NavStateManager.setNavClearedByUser(false)
            assertFalse(NavStateManager.navClearedByUser)
            assertEquals(null, NavStateManager.clearedDestination)
            assertEquals(0L, NavStateManager.navClearedAtMs)
            assertEquals(0L, NavStateManager.lastEndedDestSeenAtMs)
        } finally {
            resetSharedState()
        }
    }

    @Test
    fun commaStartedTripDoesNotInheritPreviousGap() {
        // Agy review round 2 regression: normal trip end while
        // unlatched must not prime the latch, and a
        // comma-started next trip (noteNewDestination, no
        // markDestinationSelected) must start clean — ending
        // it must not instantly resurrect it.
        val home = NavDestination("Home", "Home", 33.6, -112.1)
        installFakeClock()
        try {
            NavStateManager.markDestinationSelected(home)
            // Normal arrival/end: destination-less snapshot
            // while unlatched, then shared state clears.
            NavStateManager.noteEndRouteSnapshotConfirmed(
                destinationAbsent = true
            )
            assertFalse(NavStateManager.endConfirmedByComma)
            NavStateManager.setNavClearedByUser(false)
            // Comma starts a new route to Home; adoption path
            // calls noteNewDestination.
            NavStateManager.activeDestination = home
            NavStateManager.noteNewDestination()
            assertFalse(NavStateManager.endConfirmedByComma)
            // User ends this trip: latch must hold against the
            // stale packet that follows.
            NavStateManager.clear()
            assertFalse(NavStateManager.endConfirmedByComma)
            assertFalse(
                NavStateManager.releaseEndRouteLatchIfAdoptable(
                    home, t0 + 60_000L
                )
            )
            assertTrue(NavStateManager.navClearedByUser)
        } finally {
            resetSharedState()
        }
    }
}
