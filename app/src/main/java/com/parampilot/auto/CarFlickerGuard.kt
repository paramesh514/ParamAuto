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

/**
 * True heading-up rotation for the car map (Paramesh,
 * 2026-12-15 photo: "North is up. Instead of true heading").
 *
 * The previous southbound label hold kept the raster map north-up
 * beyond 105° of rotation (labels readable, chevron rotated),
 * with hysteresis exiting below 85°. That hold stuck: after any
 * southbound stretch, turning east (~90°) stayed inside the
 * 85–105° band, so the map remained north-up with the puck
 * pointing sideways indefinitely. Heading-up is the default and
 * north-up is only the user's compass toggle, so the map now
 * always rotates by -bearing in heading-up mode — including
 * southbound, where baked stitch labels rotate with the map
 * (Mapbox frames are server-oriented and unaffected).
 */
object CarHeadingRotation {
    /** Canvas rotation that puts [bearingDeg] at the top of the
     *  screen, normalized to (-180, 180]. Non-finite bearing
     *  (no fix yet) leaves the map unrotated. */
    fun mapRotationDeg(bearingDeg: Float): Float {
        if (!bearingDeg.isFinite()) return 0f
        var r = -bearingDeg % 360f
        if (r > 180f) r -= 360f
        if (r <= -180f) r += 360f
        // Avoid -0.0 leaking into journal/cover math.
        return if (r == 0f) 0f else r
    }

    /** Chevron rotation: pointing up (0) whenever the map itself
     *  is heading-oriented; the raw bearing only in user-selected
     *  north-up, where the map does not rotate. */
    fun chevronRotationDeg(bearingDeg: Float, isNorthUp: Boolean): Float {
        if (!isNorthUp || !bearingDeg.isFinite()) return 0f
        val r = bearingDeg % 360f
        return if (r < 0f) r + 360f else if (r == 0f) 0f else r
    }

    /** Screen position of a north-up projected point under the
     *  heading-up canvas transform (rotate [mapRotationDeg] +
     *  scale [cover] about the vehicle anchor). Markers cull and
     *  draw in screen space so southbound/eastbound points ahead
     *  of the car are not dropped by north-up bounds. */
    fun screenPoint(
        x: Float, y: Float, anchorX: Float, anchorY: Float,
        mapRotationDeg: Float, cover: Float
    ): Pair<Float, Float> {
        val rad = Math.toRadians(mapRotationDeg.toDouble())
        val dx = (x - anchorX) * cover
        val dy = (y - anchorY) * cover
        return Pair(
            anchorX + (dx * kotlin.math.cos(rad) -
                dy * kotlin.math.sin(rad)).toFloat(),
            anchorY + (dx * kotlin.math.sin(rad) +
                dy * kotlin.math.cos(rad)).toFloat()
        )
    }

    /** Fetch-gate bypass after a compass toggle: pending toggle
     *  bypasses the cooldown; a frame fetched in the other mode
     *  (or unknown mode) bypasses the movement gate, so a failed
     *  toggle fetch recovers on the next frame. */
    fun orientationGateBypass(
        pendingToggle: Boolean, lastFetchNorthUp: Boolean?,
        isNorthUp: Boolean
    ): Boolean = pendingToggle || lastFetchNorthUp != isNorthUp

    /** 15° journal bucket in [0,24), wrap-safe across 0°/360°
     *  (359° and 1° share bucket 0-ish boundary behaviour via
     *  rounding, no per-frame flip-flop); -1 when non-finite. */
    fun journalBucket(deg: Double): Int =
        if (deg.isFinite())
            Math.floorMod(kotlin.math.round(deg / 15.0).toInt(), 24)
        else -1
}

