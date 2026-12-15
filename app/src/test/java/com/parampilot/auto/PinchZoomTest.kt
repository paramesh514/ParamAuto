package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pinch in/out zoom, phone + car shared policy (2026-12-14). */
class PinchZoomTest {

    @Test fun pinchOutZoomsInProportionally() {
        // Fingers spread 1.41x = half a zoom level.
        assertEquals(16.5, PinchZoom.apply(16.0, 1.414f), 0.01)
    }

    @Test fun pinchInZoomsOutProportionally() {
        assertEquals(15.5, PinchZoom.apply(16.0, 0.707f), 0.01)
    }

    @Test fun stepClampedPerEvent() {
        assertEquals(16.5, PinchZoom.apply(16.0, 4f), 0.001)
        assertEquals(15.5, PinchZoom.apply(16.0, 0.25f), 0.001)
    }

    @Test fun zoomRangeClamped() {
        assertEquals(18.0, PinchZoom.apply(17.9, 2f), 0.001)
        assertEquals(10.0, PinchZoom.apply(10.1, 0.5f), 0.001)
        assertEquals(18.0, PinchZoom.clamp(99.0), 0.001)
        assertEquals(10.0, PinchZoom.clamp(1.0), 0.001)
    }

    @Test fun jitterIsNotPinch() {
        assertFalse(PinchZoom.isPinch(1.0f))
        assertTrue(PinchZoom.isPinch(1.005f)) // slow pinch frames accumulate
        assertFalse(PinchZoom.isPinch(0f))
        assertFalse(PinchZoom.isPinch(-2f))
        assertTrue(PinchZoom.isPinch(1.2f))
        assertTrue(PinchZoom.isPinch(0.8f))
        assertEquals(16.0, PinchZoom.apply(16.0, 1.0f), 0.001)
    }

    @Test fun nanAndInfiniteGuarded() {
        assertEquals(16.0, PinchZoom.clamp(Double.NaN), 0.001)
        assertEquals(16.5, PinchZoom.apply(Double.NaN, 2f), 0.001)
        assertEquals(18.0, PinchZoom.clamp(Double.POSITIVE_INFINITY), 0.001)
        assertEquals(10.0, PinchZoom.clamp(Double.NEGATIVE_INFINITY), 0.001)
    }

    @Test fun zoomOnlyGestureKeepsFollowing() {
        assertTrue(PinchZoom.isZoomOnlyGesture(16.0, 17.0, 50.0))
        assertTrue(PinchZoom.isZoomOnlyGesture(16.0, 15.0, 250.0))
        // Zoomed out, pinch focal drift is kilometres, still pinch.
        assertTrue(PinchZoom.isZoomOnlyGesture(11.0, 12.0, 3000.0))
        // Zoomed in, 200 m is a deliberate pan.
        assertFalse(PinchZoom.isZoomOnlyGesture(18.0, 17.5, 200.0))
        // Pan away = look-around, not pinch.
        assertFalse(PinchZoom.isZoomOnlyGesture(16.0, 17.0, 1000.0))
        // No zoom change = pan.
        assertFalse(PinchZoom.isZoomOnlyGesture(16.0, 16.05, 10.0))
        // Pinching further at a bound keeps following.
        assertTrue(PinchZoom.isZoomOnlyGesture(18.0, 18.0, 10.0))
        assertTrue(PinchZoom.isZoomOnlyGesture(10.0, 10.0, 100.0))
        // Near-bound pinch and pinch-out off-centre drift.
        assertTrue(PinchZoom.isZoomOnlyGesture(17.95, 18.0, 10.0))
        assertTrue(PinchZoom.isZoomOnlyGesture(18.0, 15.0, 380.0, 45.0))
        assertFalse(PinchZoom.isZoomOnlyGesture(16.0, 17.0, Double.NaN))
        // Single-finger pan at a bound is not a pinch.
        assertFalse(PinchZoom.isZoomOnlyGesture(10.0, 10.0, 100.0, 0.0, wasMultiTouch = false))
        assertFalse(PinchZoom.isPinch(Float.POSITIVE_INFINITY))
        assertFalse(PinchZoom.isZoomOnlyGesture(16.0, 17.0, 10.0, Double.NaN))
    }
}
