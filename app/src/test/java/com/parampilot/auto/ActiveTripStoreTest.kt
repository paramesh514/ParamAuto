package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveTripStoreTest {

    private val dest = NavDestination(
        name = "Home", placeName = "123 Main St",
        latitude = 33.45, longitude = -112.07, source = "phone"
    )

    @Test fun roundTrip() {
        val record = ActiveTripStore.parse(ActiveTripStore.toJson(dest, 1_000L))
        assertEquals("Home", record!!.destination.name)
        assertEquals(33.45, record.destination.latitude, 0.0)
        assertEquals(1_000L, record.savedAtMs)
    }

    @Test fun restoreOnlyFreshAndNotOverLiveOrEndedTrip() {
        val now = 100_000_000L
        val fresh = ActiveTripStore.Record(dest, now - 60_000L)
        assertTrue(ActiveTripStore.shouldRestore(fresh, now, false, false))
        // Yesterday's trip must not resurrect on app open.
        val stale = ActiveTripStore.Record(dest, now - ActiveTripStore.MAX_AGE_MS - 1)
        assertFalse(ActiveTripStore.shouldRestore(stale, now, false, false))
        assertFalse(ActiveTripStore.shouldRestore(fresh, now, true, false))
        assertFalse(ActiveTripStore.shouldRestore(fresh, now, false, true))
        assertFalse(ActiveTripStore.shouldRestore(null, now, false, false))
    }

    @Test fun phoneOnlyFlagRoundTrips() {
        // Restored phone-only trips must keep the flag or
        // DestinationClearGuard wipes them on restart.
        val record = ActiveTripStore.parse(
            ActiveTripStore.toJson(dest, 1_000L, isPhoneOnlyNav = true)
        )
        assertTrue(record!!.isPhoneOnlyNav)
        val plain = ActiveTripStore.parse(ActiveTripStore.toJson(dest, 1_000L))
        assertFalse(plain!!.isPhoneOnlyNav)
    }

    @Test fun simulationTripNeverRestores() {
        assertNull(
            ActiveTripStore.parse(
                ActiveTripStore.toJson(dest.copy(source = "simulation"), 1_000L)
            )
        )
    }

    @Test fun backwardClockSkewStillRestores() {
        val now = 100_000_000L
        val record = ActiveTripStore.Record(dest, now + 3_600_000L)
        assertTrue(ActiveTripStore.shouldRestore(record, now, false, false))
    }

    @Test fun parseRejectsGarbage() {
        assertNull(ActiveTripStore.parse(null))
        assertNull(ActiveTripStore.parse(ActiveTripStore.toJson(dest.copy(name = ""), 1L)))
        assertNull(ActiveTripStore.parse(ActiveTripStore.toJson(dest.copy(latitude = 999.0), 1L)))
        assertNull(ActiveTripStore.parse(ActiveTripStore.toJson(dest, 0L)))
    }
}
