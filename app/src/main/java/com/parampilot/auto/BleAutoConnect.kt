package com.parampilot.auto

/**
 * Pure auto-connect policy for the Galaxy BLE bridge
 * (2026-12-19: in the car, AA connected, transport Cloud,
 * journal showed "BLE disconnected" every exactly 20 s —
 * the maintainer's 15 s connect deadline expiring plus its
 * fixed 5 s sleep. Every attempt rescanned from scratch in a
 * radio-contended car (StarPort classic BT + Wi-Fi + AA),
 * the GATT/handshake phase never finished inside the budget,
 * and the failure reason went only to Log.w, which the
 * release journal never shows — so bt=false with no cause).
 *
 * Fixes encoded here: remember the bridge address from the
 * last discovery/connect and direct-connect to it first (no
 * scan in the car), give the maintainer a budget that fits
 * scan + GATT + handshake, and back off between failures
 * instead of hammering the shared radio every 20 s.
 */
object BleAutoConnect {

    /** Maintainer connect budget: scan (8 s) + GATT connect +
     *  discovery + MTU/descriptor + INFO handshake cannot fit
     *  the old 15 s when the car radio is contended. */
    const val MAINTAINER_CONNECT_TIMEOUT_MS = 30_000L

    /** Cap for the cached-address direct attempt inside one
     *  connect call, so a stale address still leaves budget
     *  for a scan fallback in the same call. */
    const val CACHED_ATTEMPT_CAP_MS = 10_000L

    /** Minimum remaining budget worth spending on the scan
     *  fallback after a cached-address attempt fails
     *  (scan window + a minimal GATT connect). */
    const val SCAN_FALLBACK_MIN_REMAINING_MS = 14_000L

    const val SCAN_WINDOW_MS = 8_000L
    const val CONNECTED_POLL_MS = 5_000L
    const val WAITING_POLL_MS = 5_000L
    const val GATT_CONNECT_WAIT_MS = 15_000L

    private val ADDRESS = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

    /** A cached address is only ever one this phone itself
     *  discovered/connected to (never hard-coded, I-18);
     *  reject anything malformed before handing it to
     *  BluetoothAdapter.getRemoteDevice, which throws on
     *  invalid input. */
    fun isValidAddress(address: String?): Boolean =
        address != null && ADDRESS.matches(address.trim())

    fun normalizeAddress(address: String?): String? =
        address?.trim()?.uppercase(java.util.Locale.ROOT)
            ?.takeIf { isValidAddress(it) }

    /** Sleep after [consecutiveFailures] failed maintainer
     *  attempts (1-based). Fast at first — getting into the
     *  car should connect within seconds — then backing off
     *  so a comma that is off/absent is not scan-hammered
     *  against StarPort/AA radio time forever. */
    fun maintainerBackoffMs(consecutiveFailures: Int): Long = when {
        consecutiveFailures <= 1 -> 2_000L
        consecutiveFailures == 2 -> 5_000L
        consecutiveFailures == 3 -> 10_000L
        consecutiveFailures == 4 -> 20_000L
        consecutiveFailures == 5 -> 30_000L
        else -> 60_000L
    }

    /** Deadline for the cached-address attempt: monotonic
     *  cap of [CACHED_ATTEMPT_CAP_MS], never past the caller's
     *  total deadline, so a stale address cannot starve the
     *  scan fallback of a large budget. */
    fun cachedAttemptDeadlineMs(nowMs: Long, totalDeadlineMs: Long): Long {
        val totalMs = (totalDeadlineMs - nowMs).coerceAtLeast(0L)
        // Monotonic cap (review r3): never above 10 s, never
        // above the caller's budget. A fast cached failure
        // (e.g. GATT 133 in 1 s) still leaves scan budget via
        // shouldScanAfterCachedFailure on actual remaining.
        val capMs = minOf(CACHED_ATTEMPT_CAP_MS, totalMs)
        return minOf(totalDeadlineMs, nowMs + capMs)
    }

    /** Journal the first failures in full, then sample: a
     *  comma off all day must not crowd the bounded journal
     *  with identical 60 s-backoff failures (review r1). */
    fun shouldJournalFailure(consecutiveFailures: Int): Boolean =
        consecutiveFailures > 0 &&
            (consecutiveFailures <= 6 || consecutiveFailures % 10 == 0)

    /** After a cached-address failure, is a scan fallback in
     *  the same connect call worthwhile? Only with enough
     *  budget left; otherwise the maintainer's next attempt
     *  (after backoff) rescans. */
    fun shouldScanAfterCachedFailure(remainingMs: Long): Boolean =
        remainingMs >= SCAN_FALLBACK_MIN_REMAINING_MS
}
