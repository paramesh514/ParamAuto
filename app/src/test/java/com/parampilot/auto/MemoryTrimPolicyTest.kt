package com.parampilot.auto

import android.content.ComponentCallbacks2
import org.junit.Assert.assertEquals
import org.junit.Test

@Suppress("DEPRECATION")
class MemoryTrimPolicyTest {
    @Test fun backgroundReleasesAll() {
        assertEquals(0.0, MemoryTrimPolicy.retainFraction(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND), 0.0)
        assertEquals(0.0, MemoryTrimPolicy.retainFraction(ComponentCallbacks2.TRIM_MEMORY_COMPLETE), 0.0)
        assertEquals(0, MemoryTrimPolicy.targetBytes(24 * 1024 * 1024, ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
    }
    @Test fun uiHiddenKeepsHalfForAutoProjection() {
        assertEquals(0.5, MemoryTrimPolicy.retainFraction(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN), 0.0)
    }
    @Test fun runningLevelsStepDown() {
        assertEquals(0.5, MemoryTrimPolicy.retainFraction(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW), 0.0)
        assertEquals(0.25, MemoryTrimPolicy.retainFraction(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL), 0.0)
        assertEquals(1.0, MemoryTrimPolicy.retainFraction(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE), 0.0)
        assertEquals(1.0, MemoryTrimPolicy.retainFraction(-1), 0.0)
    }
    @Test fun targetBytesBoundaries() {
        assertEquals(0, MemoryTrimPolicy.targetBytes(0, ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertEquals(0, MemoryTrimPolicy.targetBytes(-1, ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertEquals(100, MemoryTrimPolicy.targetBytes(100, 0))
        assertEquals(0, MemoryTrimPolicy.targetBytes(1, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
    }
}
