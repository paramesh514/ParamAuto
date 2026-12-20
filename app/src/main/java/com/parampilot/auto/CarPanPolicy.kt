package com.parampilot.auto

/**
 * Car map drag-pan policy (2026-12-19 field report: "zoom
 * works, pan drag left right up down not").
 *
 * Root cause: NavScreen implemented SurfaceCallback.onScale
 * (pinch zoom) and onClick, and the template carries
 * Action.PAN so the host forwards gestures — but onScroll /
 * onFling were never overridden, so the interface defaults
 * silently dropped every drag. This policy is the pure math
 * behind the new overrides so it is unit-testable.
 *
 * Sign convention (AndroidX navigation sample): onScroll
 * distances are last-touch minus current-touch, so dragging
 * the finger right reports a negative distanceX and the map
 * content must move right: offset -= distance.
 */
object CarPanPolicy {
    /** Pan clamp as a fraction of the surface dimension.
     *  CarMapRenderer bakes this constant margin into the
     *  stitch overscan target, so stitch frames cover the
     *  full pan range with no refetch during a drag; a
     *  fixed-size Mapbox static frame may show background at
     *  the extreme edge until auto re-center. */
    const val MAX_FRACTION = 0.25f

    /** Below this the view counts as centred (no deviation). */
    const val DEVIATION_EPS_PX = 8f

    /** Fling inertia: velocity retained per 16 ms frame. */
    const val FLING_DECAY = 0.92f

    /** Fling stops below this speed (px/s). */
    const val FLING_MIN_PX_PER_SEC = 50f

    /** Host fling velocities are capped: an extreme finite
     *  value must not spin the inertia loop for seconds. */
    const val FLING_MAX_PX_PER_SEC = 8000f

    fun clampVelocity(v: Float): Float =
        if (v.isFinite()) v.coerceIn(-FLING_MAX_PX_PER_SEC, FLING_MAX_PX_PER_SEC)
        else 0f

    data class Offset(val x: Float, val y: Float) {
        val isDeviated: Boolean
            get() = kotlin.math.abs(x) > DEVIATION_EPS_PX ||
                kotlin.math.abs(y) > DEVIATION_EPS_PX
    }

    val ZERO = Offset(0f, 0f)

    fun clamp(offset: Offset, surfaceW: Float, surfaceH: Float): Offset {
        if (!surfaceW.isFinite() || !surfaceH.isFinite() ||
            surfaceW <= 0f || surfaceH <= 0f ||
            !offset.x.isFinite() || !offset.y.isFinite()
        ) return ZERO
        val maxX = surfaceW * MAX_FRACTION
        val maxY = surfaceH * MAX_FRACTION
        return Offset(
            offset.x.coerceIn(-maxX, maxX),
            offset.y.coerceIn(-maxY, maxY)
        )
    }

    /** One onScroll event applied to the current offset. */
    fun applyScroll(
        current: Offset,
        distanceX: Float,
        distanceY: Float,
        surfaceW: Float,
        surfaceH: Float
    ): Offset {
        if (!distanceX.isFinite() || !distanceY.isFinite()) return current
        val next = clamp(
            Offset(current.x - distanceX, current.y - distanceY),
            surfaceW, surfaceH
        )
        return if (next == current) current else next
    }

    /** One fling-inertia frame: advance by velocity, decay it.
     *  Returns the new offset and the decayed velocity; the
     *  caller stops when both axes fall below the minimum. */
    data class FlingStep(
        val offset: Offset,
        val velocityX: Float,
        val velocityY: Float
    )

    fun flingStep(
        current: Offset,
        velocityX: Float,
        velocityY: Float,
        surfaceW: Float,
        surfaceH: Float,
        frameMs: Long = 16L
    ): FlingStep {
        if (!velocityX.isFinite() || !velocityY.isFinite() || frameMs <= 0L) {
            return FlingStep(current, 0f, 0f)
        }
        val dt = frameMs / 1000f
        val next = clamp(
            Offset(current.x + velocityX * dt, current.y + velocityY * dt),
            surfaceW, surfaceH
        )
        // Axis pinned at the clamp wall: kill its velocity so
        // the inertia loop ends instead of redrawing in place.
        val decay = Math.pow(FLING_DECAY.toDouble(), frameMs / 16.0).toFloat()
        val vx = if (next.x == current.x && velocityX != 0f) 0f
            else velocityX * decay
        val vy = if (next.y == current.y && velocityY != 0f) 0f
            else velocityY * decay
        return FlingStep(next, vx, vy)
    }

    fun flingAlive(velocityX: Float, velocityY: Float): Boolean =
        kotlin.math.abs(velocityX) >= FLING_MIN_PX_PER_SEC ||
            kotlin.math.abs(velocityY) >= FLING_MIN_PX_PER_SEC
}
