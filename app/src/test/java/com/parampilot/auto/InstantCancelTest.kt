package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Instant cancel (Param, 2026-12-19): X clears locally now,
 *  comma clear in background; host ETA X = phone X path. */
class InstantCancelTest {
    @Test fun connectedCancelIsBackgroundNotBlocking() {
        assertEquals(EndRouteFlow.Action.BACKGROUND,
            EndRouteFlow.decide(true, false, true))
        assertEquals(EndRouteFlow.Action.LOCAL,
            EndRouteFlow.decide(false, false, true))
        assertEquals(EndRouteFlow.Action.LOCAL,
            EndRouteFlow.decide(true, true, true))
    }

    @Test fun hostStopOnlyUserCancelWhenForeground() {
        // Host ETA X while ParamAuto foreground navigating.
        assertTrue(EndRouteFlow.hostStopIsUserCancel(true, true, true, false))
        // Another app took turn-by-turn: screen backgrounded.
        assertFalse(EndRouteFlow.hostStopIsUserCancel(false, true, true, false))
        // No destination / not navigating / already parked.
        assertFalse(EndRouteFlow.hostStopIsUserCancel(true, false, true, false))
        assertFalse(EndRouteFlow.hostStopIsUserCancel(true, true, false, false))
        assertFalse(EndRouteFlow.hostStopIsUserCancel(true, true, true, true))
    }

    @Test fun backgroundFailureLandsStuckNotResurrected() {
        assertEquals(EndRouteConfidence.State.STUCK,
            EndRouteConfidence.onEndFailed(EndRouteConfidence.State.ENDING))
        assertEquals(EndRouteConfidence.State.STUCK,
            EndRouteConfidence.onEndFailed(
                EndRouteConfidence.State.ENDING, wasStuckRetry = true))
        // Snapshot already confirmed end: failure must not undo it.
        assertEquals(EndRouteConfidence.State.ENDED,
            EndRouteConfidence.onEndFailed(EndRouteConfidence.State.ENDED))
    }

    @Test fun endingCardHiddenRouteAlreadyGone() {
        assertFalse(EndRouteConfidence.isVisible(
            EndRouteConfidence.State.ENDING, false, 1_000L, 1_100L, true))
        assertTrue(EndRouteConfidence.isVisible(
            EndRouteConfidence.State.STUCK, false, 1_000L, 1_100L, true))
        // STUCK retry keeps feedback while retry runs.
        assertTrue(EndRouteConfidence.isVisible(
            EndRouteConfidence.State.ENDING, false, 1_000L, 1_100L, true,
            wasStuckRetry = true))
    }
}
