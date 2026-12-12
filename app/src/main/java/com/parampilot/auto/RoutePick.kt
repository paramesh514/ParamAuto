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
 *
 * Full-review fix (2026-12-12, Gemini H2 / Claude M1): expiry made
 * an ABA race possible — pick A's worker stalls past the timeout,
 * pick B begins, then A's late settle() settled B. [beginTicket]
 * returns an ownership token and [settle] with that token only
 * settles its own pick; a stale token is a no-op. The legacy
 * token-less [begin]/[settle] pair remains for existing callers
 * but cannot distinguish a late settle from the current pick's —
 * callers should migrate to the ticket pair.
 */
class RoutePickTransaction(
    private val timeoutMs: Long = TIMEOUT_MS
) {
    /** Route id selected before the pending pick; null when idle. */
    @Volatile
    var previousId: Int? = null
        private set

    /** Route id awaiting comma confirmation; null when idle. */
    @Volatile
    var pendingId: Int? = null
        private set

    private var begunAtMs: Long = 0L
    private var nextToken: Long = 0L
    private var activeToken: Long = NO_TOKEN

    /** True while a pick is in flight and not expired. */
    val isPending: Boolean
        get() = synchronized(this) {
            pendingId != null &&
                System.currentTimeMillis() - begunAtMs < timeoutMs
        }

    /**
     * Starts a pick and returns its ownership token, or null when
     * one is already in flight (and not expired). An expired
     * pending pick is abandoned first; its token goes stale, so
     * its worker's late settle can no longer touch the new pick.
     */
    @Synchronized
    fun beginTicket(
        previousId: Int,
        chosenId: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Long? {
        if (pendingId != null && nowMs - begunAtMs < timeoutMs) return null
        this.previousId = previousId
        pendingId = chosenId
        begunAtMs = nowMs
        activeToken = ++nextToken
        return activeToken
    }

    /** Starts a pick; false when one is already in flight (and not
     *  expired). Prefer [beginTicket] + token [settle]. */
    fun begin(
        previousId: Int,
        chosenId: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = beginTicket(previousId, chosenId, nowMs) != null

    /**
     * Settles the pick owned by [token]. Returns the selection
     * that stands: the chosen id on confirmation, the previous id
     * on rejection. Null when [token] is stale (its pick expired
     * and was replaced, or already settled) — a stale settle never
     * disturbs the pick currently in flight.
     */
    @Synchronized
    fun settle(token: Long, confirmed: Boolean): Int? {
        if (token == NO_TOKEN || token != activeToken) return null
        val previous = previousId ?: return null
        val pending = pendingId ?: return null
        previousId = null
        pendingId = null
        begunAtMs = 0L
        activeToken = NO_TOKEN
        return if (confirmed) pending else previous
    }

    /**
     * Legacy token-less settle: settles whatever pick is current.
     * Idempotent (a second settle is a no-op returning null), but
     * a worker that outlives the timeout can settle a later pick —
     * prefer the token overload.
     */
    @Synchronized
    fun settle(confirmed: Boolean): Int? {
        val token = activeToken
        if (token == NO_TOKEN) return null
        // Re-enter via the token path; @Synchronized is reentrant.
        return settle(token, confirmed)
    }

    companion object {
        /** Comma select timeout + margin; after this a pending pick
         *  is presumed dead and a new pick may begin. */
        const val TIMEOUT_MS = 30_000L
        private const val NO_TOKEN = 0L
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
