package com.parampilot.auto

/**
 * Transactional alternate-route picking (2026-12-12 batch): a pick
 * is NOT applied locally — no selection, map redraw, or picker
 * dismissal — until the comma confirms it. While a pick is pending,
 * further picks are refused so two in-flight picks can't race; a
 * rejection rolls back to the pre-pick selection (which was never
 * left), so the display never shows a route the comma refused.
 *
 * Review fix: ONE shared instance ([RoutePickCoordinator]) for
 * phone + car, thread-safe, and a pending pick EXPIRES after
 * [TIMEOUT_MS] — a worker that dies without settling (exception,
 * destroyed activity, lost handler post) can no longer wedge every
 * later pick behind "already in progress" until app restart.
 */
class RoutePickTransaction(
    private val timeoutMs: Long = TIMEOUT_MS
) {
    /** Route id selected before the pending pick; null when idle. */
    var previousId: Int? = null
        private set

    /** Route id awaiting comma confirmation; null when idle. */
    var pendingId: Int? = null
        private set

    private var begunAtMs: Long = 0L

    val isPending: Boolean get() = pendingId != null

    /** Starts a pick; false when one is already in flight (and not
     *  expired). An expired pending pick is abandoned first. */
    @Synchronized
    fun begin(
        previousId: Int,
        chosenId: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (isPending && nowMs - begunAtMs < timeoutMs) return false
        this.previousId = previousId
        pendingId = chosenId
        begunAtMs = nowMs
        return true
    }

    /**
     * Settles the pending pick. Returns the selection that stands:
     * the chosen id on confirmation, the previous id on rejection.
     * Null when no pick was pending. Idempotent: a second settle
     * (finally-block safety net) is a no-op returning null.
     */
    @Synchronized
    fun settle(confirmed: Boolean): Int? {
        val previous = previousId ?: return null
        val pending = pendingId ?: return null
        previousId = null
        pendingId = null
        begunAtMs = 0L
        return if (confirmed) pending else previous
    }

    companion object {
        /** Comma select timeout + margin; after this a pending pick
         *  is presumed dead and a new pick may begin. */
        const val TIMEOUT_MS = 30_000L
    }
}

/**
 * The ONE route-pick transaction, shared by the phone picker and
 * the car screens (review H2): a phone tap and a car tap can no
 * longer both be in flight with competing selectRoute calls.
 */
object RoutePickCoordinator {
    val transaction = RoutePickTransaction()
}
