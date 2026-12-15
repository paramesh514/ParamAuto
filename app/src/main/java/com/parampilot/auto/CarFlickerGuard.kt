package com.parampilot.auto

/**
 * Anti-flicker stabilizer (Param video, 2026-12-14): the idle car
 * screen alternated ~2x/second between the left control rail and
 * the host "Comma has no Internet" card. The host card insets the
 * visible area, which can read as a split (compact: rail hidden);
 * rebuilding the template without the strip expands the area back
 * to full, the notice returns, and the loop repeats. Connectivity
 * state flapping at the heartbeat edge drives the same loop from
 * the other side.
 *
 * Rule: a candidate value must persist for [holdMs] before it
 * replaces the shown value; the first value applies immediately.
 * Shorter excursions are suppressed (counted for the journal).
 * Pure + clock-injected so the rule is unit-testable.
 */
class StableValue<T>(private val holdMs: Long) {
    init { require(holdMs >= 0) }
    private var shown: T? = null
    private var hasShown = false
    private var pending: T? = null
    private var hasPending = false
    private var pendingSinceMs = 0L

    /** Excursions that reverted before [holdMs] (journal proof). */
    @Volatile var suppressedFlips = 0
        private set

    @Suppress("UNCHECKED_CAST")
    @Synchronized
    fun update(candidate: T, nowMs: Long): T {
        if (!hasShown) {
            shown = candidate; hasShown = true
            return candidate
        }
        if (candidate == shown) {
            if (hasPending) { suppressedFlips++; clearPending() }
            return shown as T
        }
        if (!hasPending || candidate != pending) {
            pending = candidate; hasPending = true; pendingSinceMs = nowMs
            return shown as T
        }
        if (nowMs - pendingSinceMs >= holdMs) {
            shown = candidate; clearPending()
            return candidate
        }
        return shown as T
    }

    /** True while a different candidate is waiting out [holdMs]. */
    @Synchronized
    fun hasPendingChange(): Boolean = hasPending

    private fun clearPending() { pending = null; hasPending = false }

    companion object {
        /** Compact/full flips must persist this long (real split
         *  changes are user/host actions, not sub-second events). */
        const val MODE_HOLD_MS = 1_500L
        /** Notice show/hide must persist this long (heartbeat-edge
         *  connectivity flaps are shorter). */
        const val NOTICE_HOLD_MS = 2_000L
    }
}

/** Raster stitch labels are baked in: rotating the bitmap for a
 *  southbound heading turns every label upside-down (2026-12-14
 *  photos). Beyond this rotation the map stays north-up and the
 *  chevron rotates instead, so labels stay readable. */
class MapLabelRotation {
    private var northUpHold = false
    /** Hysteresis: enter north-up hold above 105, leave below 85,
     *  so bearing jitter at the boundary cannot snap the map. */
    @Synchronized
    fun mapRotationDeg(bearingDeg: Float): Float {
        if (!bearingDeg.isFinite()) return 0f
        var r = -bearingDeg % 360f
        if (r > 180f) r -= 360f
        if (r < -180f) r += 360f
        val a = kotlin.math.abs(r)
        northUpHold = if (northUpHold) a >= EXIT_DEG else a > ENTER_DEG
        return if (northUpHold) 0f else r
    }
    /** Pure: chevron rotates only when map did not. */
    fun chevronRotationDeg(bearingDeg: Float, mapRotationDeg: Float): Float =
        if (bearingDeg.isFinite() && mapRotationDeg == 0f) bearingDeg else 0f
    companion object {
        const val ENTER_DEG = 105f
        const val EXIT_DEG = 85f
    }
}

