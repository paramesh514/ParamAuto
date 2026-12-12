package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IssueBatch20Test {

    // I-48 chunking
    @Test fun chunksStripInstructionAndPunctuation() {
        assertEquals(
            listOf("Tejas", "school"),
            VoiceChunkSearch.chunks("Navigate to Tejas school!")
        )
        assertEquals(
            listOf("Tejas", "school"),
            VoiceChunkSearch.chunks("take me to the Tejas school")
        )
        assertEquals(listOf("Home"), VoiceChunkSearch.chunks("go to Home"))
        assertTrue(VoiceChunkSearch.chunks("navigate to").isEmpty())
        assertTrue(VoiceChunkSearch.chunks("   ").isEmpty())
    }

    @Test fun chunksDedupeCaseInsensitively() {
        assertEquals(
            listOf("School", "ROAD"),
            VoiceChunkSearch.chunks("School school ROAD road")
        )
    }

    @Test fun progressiveQueriesChunksThenPairsThenFull() {
        assertEquals(
            listOf("Tejas", "school", "Tejas school"),
            VoiceChunkSearch.progressiveQueries("Tejas school")
        )
        assertEquals(
            listOf("a1", "b2", "c3", "a1 b2", "b2 c3", "a1 b2 c3"),
            VoiceChunkSearch.progressiveQueries("a1 b2 c3")
        )
        assertEquals(
            listOf("Home"),
            VoiceChunkSearch.progressiveQueries("Home")
        )
        assertTrue(VoiceChunkSearch.progressiveQueries("").isEmpty())
    }

    @Test fun fallbackQueriesExcludeFullPhraseAndSingleWord() {
        assertEquals(
            listOf("Tejas", "school"),
            VoiceChunkSearch.fallbackQueries("Tejas school")
        )
        assertTrue(VoiceChunkSearch.fallbackQueries("Home").isEmpty())
        assertTrue(VoiceChunkSearch.fallbackQueries("").isEmpty())
    }

    // I-48 favorites matching by chunks
    private fun place(name: String, placeName: String = "") = NavDestination(
        name = name,
        placeName = placeName,
        latitude = 33.0,
        longitude = -112.0,
        source = "comma"
    )

    @Test fun favoritesMatchAnyChunkRankedByCoverage() {
        val tejas = place("Tejas")
        val school = place("Riverside School")
        val both = place("Tejas School", "1 Main St")
        val unrelated = place("Airport")
        val matched = VoiceChunkSearch.matchFavorites(
            listOf(school, unrelated, tejas, both),
            "navigate to Tejas school"
        )
        // Whole-phrase name first, then single-chunk matches in
        // original order; unrelated excluded.
        assertEquals(listOf(both, school, tejas), matched)
    }

    @Test fun favoritesMatchPlaceTextAndEmptyInputs() {
        val byAddress = place("Gym", "Tejas Ave")
        assertEquals(
            listOf(byAddress),
            VoiceChunkSearch.matchFavorites(listOf(byAddress), "Tejas school")
        )
        assertTrue(
            VoiceChunkSearch.matchFavorites(listOf(byAddress), "").isEmpty()
        )
        assertTrue(
            VoiceChunkSearch.matchFavorites(emptyList(), "Tejas").isEmpty()
        )
    }

    // I-38 POI categories shared phone/car
    @Test fun poiCategoriesCoverGasCoffeeEvParking() {
        assertEquals(
            listOf("Gas", "Coffee", "EV", "Parking"),
            PoiCategories.all.map { it.label }
        )
        assertTrue(PoiCategories.all.all { it.query.isNotBlank() })
        assertEquals(
            "EV charging station",
            PoiCategories.all.first { it.label == "EV" }.query
        )
    }

    // I-43 ETA minutes derived from arrival clock
    @Test fun etaMinutesFromArrivalMinusNow() {
        val now = 1_700_000_000_000L
        assertEquals(0L, GuidanceMath.remainingMinutes(now, now))
        assertEquals(0L, GuidanceMath.remainingMinutes(now - 60_000L, now))
        assertEquals(1L, GuidanceMath.remainingMinutes(now + 1L, now))
        assertEquals(1L, GuidanceMath.remainingMinutes(now + 60_000L, now))
        assertEquals(2L, GuidanceMath.remainingMinutes(now + 60_001L, now))
        assertEquals(11L, GuidanceMath.remainingMinutes(now + 11 * 60_000L, now))
    }

    @Test fun durationMinRoundsUpPositiveDurations() {
        assertEquals(0, Units.durationMin(0.0))
        assertEquals(0, Units.durationMin(-5.0))
        assertEquals(1, Units.durationMin(30.0))
        assertEquals(1, Units.durationMin(60.0))
        assertEquals(2, Units.durationMin(61.0))
        assertEquals(11, Units.durationMin(630.0))
    }
}
