package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleAutoConnectTest {

    @Test fun backoffIsFastThenBounded() {
        assertEquals(2_000L, BleAutoConnect.maintainerBackoffMs(1))
        assertEquals(5_000L, BleAutoConnect.maintainerBackoffMs(2))
        assertEquals(10_000L, BleAutoConnect.maintainerBackoffMs(3))
        assertEquals(20_000L, BleAutoConnect.maintainerBackoffMs(4))
        assertEquals(30_000L, BleAutoConnect.maintainerBackoffMs(5))
        assertEquals(60_000L, BleAutoConnect.maintainerBackoffMs(6))
        // Never unbounded, never zero/negative hammering.
        assertEquals(60_000L, BleAutoConnect.maintainerBackoffMs(10_000))
        assertTrue(BleAutoConnect.maintainerBackoffMs(0) >= 2_000L)
        assertTrue(BleAutoConnect.maintainerBackoffMs(-3) >= 2_000L)
    }

    @Test fun cachedAddressValidation() {
        assertTrue(BleAutoConnect.isValidAddress("AA:BB:CC:DD:EE:FF"))
        assertTrue(BleAutoConnect.isValidAddress("aa:bb:cc:dd:ee:ff"))
        assertFalse(BleAutoConnect.isValidAddress(null))
        assertFalse(BleAutoConnect.isValidAddress(""))
        assertFalse(BleAutoConnect.isValidAddress("Galaxy"))
        assertFalse(BleAutoConnect.isValidAddress("AA:BB:CC:DD:EE"))
        assertFalse(BleAutoConnect.isValidAddress("AA:BB:CC:DD:EE:FF:00"))
        assertFalse(BleAutoConnect.isValidAddress("GG:BB:CC:DD:EE:FF"))
        assertEquals("AA:BB:CC:DD:EE:FF",
            BleAutoConnect.normalizeAddress(" aa:bb:cc:dd:ee:ff "))
        assertNull(BleAutoConnect.normalizeAddress("not-an-address"))
        assertNull(BleAutoConnect.normalizeAddress(null))
    }

    @Test fun cachedAttemptBudgetLeavesScanFallback() {
        val now = 100_000L
        val total = now + BleAutoConnect.MAINTAINER_CONNECT_TIMEOUT_MS
        val cachedDeadline = BleAutoConnect.cachedAttemptDeadlineMs(now, total)
        assertEquals(now + BleAutoConnect.CACHED_ATTEMPT_CAP_MS, cachedDeadline)
        // A full cached attempt still leaves scan + GATT budget:
        // 30s - 10s cached - 8s scan = 12s for GATT/handshake.
        assertTrue(BleAutoConnect.shouldScanAfterCachedFailure(total - cachedDeadline))
        assertTrue(total - cachedDeadline - BleAutoConnect.SCAN_WINDOW_MS >= 12_000L)
        // Short caller budgets: monotonic 10s cap, never exceeded,
        // no cliff at 12s (review r3).
        assertEquals(now + 10_000L,
            BleAutoConnect.cachedAttemptDeadlineMs(now, now + 15_000L))
        assertEquals(now + 10_000L,
            BleAutoConnect.cachedAttemptDeadlineMs(now, now + 11_999L))
        assertEquals(now + 10_000L,
            BleAutoConnect.cachedAttemptDeadlineMs(now, now + 12_000L))
        assertEquals(now + 5_000L,
            BleAutoConnect.cachedAttemptDeadlineMs(now, now + 5_000L))
        // Boundary monotonicity (review r2): 20s and 23.999s
        // budgets never cap the cached attempt above 10s.
        assertEquals(now + 10_000L,
            BleAutoConnect.cachedAttemptDeadlineMs(now, now + 20_000L))
        assertEquals(now + 10_000L,
            BleAutoConnect.cachedAttemptDeadlineMs(now, now + 23_999L))
        assertEquals(now + 10_000L,
            BleAutoConnect.cachedAttemptDeadlineMs(now, now + 24_000L))
        assertFalse(BleAutoConnect.shouldScanAfterCachedFailure(5_000L))
        assertFalse(BleAutoConnect.shouldScanAfterCachedFailure(0L))
        assertFalse(BleAutoConnect.shouldScanAfterCachedFailure(-1L))
        assertTrue(BleAutoConnect.shouldScanAfterCachedFailure(
            BleAutoConnect.SCAN_FALLBACK_MIN_REMAINING_MS))
    }

    @Test fun failureJournalingIsSampledAfterBackoffCaps() {
        for (n in 1..6) assertTrue(BleAutoConnect.shouldJournalFailure(n))
        assertFalse(BleAutoConnect.shouldJournalFailure(7))
        assertFalse(BleAutoConnect.shouldJournalFailure(9))
        assertTrue(BleAutoConnect.shouldJournalFailure(10))
        assertTrue(BleAutoConnect.shouldJournalFailure(60))
        assertFalse(BleAutoConnect.shouldJournalFailure(0))
    }

    @Test fun maintainerBudgetFitsScanPlusGattPlusHandshake() {
        // The 2026-12-19 failure: 15 s total could not fit an
        // 8 s scan + 15 s GATT wait + discovery/handshake.
        assertTrue(BleAutoConnect.MAINTAINER_CONNECT_TIMEOUT_MS >
            BleAutoConnect.SCAN_WINDOW_MS + BleAutoConnect.GATT_CONNECT_WAIT_MS)
    }
}
