package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Car drag-pan (2026-12-19: zoom worked, pan did not —
 *  onScroll/onFling were never overridden). */
class CarPanPolicyTest {

    @Test
    fun dragRightMovesMapRight_dragDownMovesMapDown() {
        // Host convention: finger right/down reports negative
        // distances; content follows the finger.
        val o = CarPanPolicy.applyScroll(
            CarPanPolicy.ZERO, distanceX = -120f, distanceY = -60f,
            surfaceW = 800f, surfaceH = 480f
        )
        assertEquals(120f, o.x, 0.01f)
        assertEquals(60f, o.y, 0.01f)
        assertTrue(o.isDeviated)
    }

    @Test
    fun dragLeftAndUpMoveMapLeftAndUp() {
        val o = CarPanPolicy.applyScroll(
            CarPanPolicy.ZERO, distanceX = 90f, distanceY = 45f,
            surfaceW = 800f, surfaceH = 480f
        )
        assertEquals(-90f, o.x, 0.01f)
        assertEquals(-45f, o.y, 0.01f)
    }

    @Test
    fun panClampsToFractionOfSurface() {
        val o = CarPanPolicy.applyScroll(
            CarPanPolicy.ZERO, distanceX = -10000f, distanceY = 10000f,
            surfaceW = 800f, surfaceH = 480f
        )
        assertEquals(800f * CarPanPolicy.MAX_FRACTION, o.x, 0.01f)
        assertEquals(-480f * CarPanPolicy.MAX_FRACTION, o.y, 0.01f)
    }

    @Test
    fun smallJitterIsNotDeviation() {
        val o = CarPanPolicy.applyScroll(
            CarPanPolicy.ZERO, distanceX = -3f, distanceY = 2f,
            surfaceW = 800f, surfaceH = 480f
        )
        assertFalse(o.isDeviated)
    }

    @Test
    fun nonFiniteDistancesIgnored() {
        val start = CarPanPolicy.Offset(10f, 20f)
        assertEquals(
            start,
            CarPanPolicy.applyScroll(
                start, Float.NaN, Float.POSITIVE_INFINITY, 800f, 480f
            )
        )
    }

    @Test
    fun zeroSurfaceResetsToCentre() {
        assertEquals(
            CarPanPolicy.ZERO,
            CarPanPolicy.clamp(CarPanPolicy.Offset(50f, 50f), 0f, 480f)
        )
    }

    @Test
    fun flingAdvancesAndDecays() {
        val step = CarPanPolicy.flingStep(
            CarPanPolicy.ZERO, velocityX = 1000f, velocityY = -500f,
            surfaceW = 800f, surfaceH = 480f
        )
        assertEquals(16f, step.offset.x, 0.01f)
        assertEquals(-8f, step.offset.y, 0.01f)
        assertEquals(920f, step.velocityX, 0.01f)
        assertTrue(CarPanPolicy.flingAlive(step.velocityX, step.velocityY))
        assertFalse(CarPanPolicy.flingAlive(10f, -10f))
    }

    @Test
    fun nanInputsNeverPropagate() {
        assertEquals(
            CarPanPolicy.ZERO,
            CarPanPolicy.clamp(CarPanPolicy.Offset(Float.NaN, 0f), 800f, 480f)
        )
        assertEquals(
            CarPanPolicy.ZERO,
            CarPanPolicy.clamp(CarPanPolicy.Offset(10f, 10f), Float.NaN, 480f)
        )
        val step = CarPanPolicy.flingStep(
            CarPanPolicy.ZERO, Float.NaN, 100f, 800f, 480f
        )
        assertEquals(0f, step.velocityX, 0.01f)
        assertEquals(0f, CarPanPolicy.clampVelocity(Float.NaN), 0.01f)
        assertEquals(
            CarPanPolicy.FLING_MAX_PX_PER_SEC,
            CarPanPolicy.clampVelocity(1e10f), 0.01f
        )
    }

    @Test
    fun deviationBoundaryAndDiagonalWall() {
        assertFalse(CarPanPolicy.Offset(8f, -8f).isDeviated)
        assertTrue(CarPanPolicy.Offset(8.01f, 0f).isDeviated)
        assertTrue(CarPanPolicy.Offset(-9f, 0f).isDeviated)
        // Diagonal: x pinned at wall, y keeps sliding.
        val step = CarPanPolicy.flingStep(
            CarPanPolicy.Offset(200f, 0f), velocityX = 1000f, velocityY = 1000f,
            surfaceW = 800f, surfaceH = 480f
        )
        assertEquals(0f, step.velocityX, 0.01f)
        assertTrue(step.velocityY > 0f)
        assertEquals(
            -CarPanPolicy.FLING_MAX_PX_PER_SEC,
            CarPanPolicy.clampVelocity(-1e10f), 0.01f
        )
    }

    @Test
    fun flingDecayScalesWithFrameTime() {
        val two = CarPanPolicy.flingStep(
            CarPanPolicy.ZERO, 1000f, 0f, 800f, 480f, frameMs = 32L)
        assertEquals(1000f * 0.92f * 0.92f, two.velocityX, 0.1f)
        val zero = CarPanPolicy.flingStep(
            CarPanPolicy.ZERO, 1000f, 0f, 800f, 480f, frameMs = 0L)
        assertEquals(0f, zero.velocityX, 0.01f)
        assertEquals(CarPanPolicy.ZERO, zero.offset)
    }

    @Test
    fun flingClampsAtEdge() {
        val step = CarPanPolicy.flingStep(
            CarPanPolicy.Offset(199f, 0f), velocityX = 5000f, velocityY = 0f,
            surfaceW = 800f, surfaceH = 480f
        )
        assertEquals(800f * CarPanPolicy.MAX_FRACTION, step.offset.x, 0.01f)
        // Next frame pinned at the wall: velocity dies.
        val pinned = CarPanPolicy.flingStep(
            step.offset, velocityX = step.velocityX, velocityY = 0f,
            surfaceW = 800f, surfaceH = 480f
        )
        assertEquals(0f, pinned.velocityX, 0.01f)
        assertFalse(CarPanPolicy.flingAlive(pinned.velocityX, pinned.velocityY))
    }
}
