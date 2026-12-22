package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tracker idea #7: AA surfaces for search budget + voice search.
 * Budget shows on the car only as a low/exhausted warning (the
 * always-on meter row stays gone, Addendum 154 A4); voice
 * instructions are stripped before the primary car search.
 */
class AaSearchBudgetVoiceTest {

    // ---- Budget warning (MapboxUsage) ----

    @Test fun healthyBudgetStaysSilentOnCar() {
        val usage = MapboxUsage(searchUsed = 100, searchLimit = 495)
        assertNull(usage.warning())
        assertNull(MapboxUsage.warningFor(usage))
        assertNull(MapboxUsage.warningFor(null))
    }

    @Test fun warningOnlyWhenCommaMapboxSearchActive() {
        // Release-118 review: snapshot survives disconnect, so
        // standalone / phone-search / comma-Google must not warn.
        val exhausted = MapboxUsage(searchUsed = 495, searchLimit = 495)
        assertTrue(
            MapboxUsage.warningForActiveSearch(
                exhausted, commaSearchActive = true,
                commaUsesGoogle = false
            ) != null
        )
        assertNull(
            MapboxUsage.warningForActiveSearch(
                exhausted, commaSearchActive = false,
                commaUsesGoogle = false
            )
        )
        assertNull(
            MapboxUsage.warningForActiveSearch(
                exhausted, commaSearchActive = true,
                commaUsesGoogle = true
            )
        )
    }

    @Test fun lowBudgetWarnsWithRemainingCount() {
        // Boundary: exactly at the low threshold warns, one above does not.
        val atThreshold = MapboxUsage(
            searchUsed = 495 - MapboxUsage.LOW_REMAINING_THRESHOLD,
            searchLimit = 495
        )
        assertEquals(
            "Comma searches: only ${MapboxUsage.LOW_REMAINING_THRESHOLD} left this month",
            atThreshold.warning()!!.title
        )
        assertEquals(
            MapboxUsage.LOW_REMAINING_THRESHOLD,
            atThreshold.warning()!!.remaining
        )
        assertTrue(atThreshold.warning()!!.detail.contains("don't use searches"))
        val aboveThreshold = MapboxUsage(
            searchUsed = 495 - MapboxUsage.LOW_REMAINING_THRESHOLD - 1,
            searchLimit = 495
        )
        assertNull(aboveThreshold.warning())
    }

    @Test fun exhaustedBudgetSaysNoneLeft() {
        val exhausted = MapboxUsage(searchUsed = 495, searchLimit = 495)
        assertEquals(
            "Comma searches: none left this month",
            exhausted.warning()!!.title
        )
        assertTrue(exhausted.warning()!!.detail.contains("saved places"))
        // Over-reported use never goes negative.
        val over = MapboxUsage(searchUsed = 600, searchLimit = 495)
        assertEquals(0, over.searchesRemaining())
        assertEquals(exhausted.warning(), over.warning())
    }

    @Test fun malformedBudgetParsesAsUnknownNotExhausted() {
        fun usageJson(used: Int, limit: Int) = JSONObject(
            """{"searchSessions":{"used":$used,"limit":$limit}}"""
        )
        assertNull(MapboxUsage.parse(null))
        assertNull(MapboxUsage.parse(JSONObject("{}")))
        assertNull(MapboxUsage.parse(usageJson(used = 0, limit = 0)))
        assertNull(MapboxUsage.parse(usageJson(used = -1, limit = 495)))
        val ok = MapboxUsage.parse(usageJson(used = 490, limit = 495))
        assertEquals(5, ok!!.searchesRemaining())
        assertEquals(
            "Comma searches: only 5 left this month",
            ok.warning()!!.title
        )
    }

    // ---- Voice destination phrase ----

    @Test fun destinationPhraseStripsVoiceInstruction() {
        assertEquals(
            "Tejas school",
            VoiceChunkSearch.destinationPhrase("Navigate to Tejas school!")
        )
        assertEquals(
            "the airport",
            VoiceChunkSearch.destinationPhrase("take me to the airport")
        )
        assertEquals(
            "Coffee",
            VoiceChunkSearch.destinationPhrase("search for Coffee")
        )
        assertEquals(
            "Home",
            VoiceChunkSearch.destinationPhrase("go to Home")
        )
    }

    @Test fun destinationPhraseLeavesTypedTextAlone() {
        assertEquals(
            "123 Main St, Phoenix",
            VoiceChunkSearch.destinationPhrase("  123 Main St, Phoenix  ")
        )
        // No space after the prefix word: not an instruction.
        assertEquals(
            "Findlay Toyota",
            VoiceChunkSearch.destinationPhrase("Findlay Toyota")
        )
        assertEquals(
            "Searchlight, NV",
            VoiceChunkSearch.destinationPhrase("Searchlight, NV")
        )
        // Only one prefix strips; the place name survives.
        assertEquals(
            "Go To Pizza",
            VoiceChunkSearch.destinationPhrase("Find Go To Pizza")
        )
        // Bare instruction: unchanged, never an empty search.
        assertEquals(
            "navigate to",
            VoiceChunkSearch.destinationPhrase("navigate to")
        )
        assertEquals("", VoiceChunkSearch.destinationPhrase("   "))
    }

    // ---- Full-phrase arrival (voice/paste journal) ----

    @Test fun arrivedAsFullPhraseDetectsVoiceDelivery() {
        assertTrue(
            VoiceChunkSearch.arrivedAsFullPhrase("", "Tejas school")
        )
        assertTrue(
            VoiceChunkSearch.arrivedAsFullPhrase(
                "cof", "navigate to Tejas school"
            )
        )
    }

    @Test fun arrivedAsFullPhraseIgnoresTyping() {
        // Typing grows the previous text as a prefix.
        assertFalse(
            VoiceChunkSearch.arrivedAsFullPhrase("Tejas", "Tejas school")
        )
        assertFalse(
            VoiceChunkSearch.arrivedAsFullPhrase("Tejas schoo", "Tejas school")
        )
        // Single word, deletion, and no-change are not voice phrases.
        assertFalse(VoiceChunkSearch.arrivedAsFullPhrase("", "Home"))
        assertFalse(
            VoiceChunkSearch.arrivedAsFullPhrase("Tejas school", "Tejas")
        )
        assertFalse(
            VoiceChunkSearch.arrivedAsFullPhrase("Tejas school", "Tejas school")
        )
        assertFalse(VoiceChunkSearch.arrivedAsFullPhrase("Tejas", ""))
    }

    @Test fun staleBudgetSnapshotDoesNotWarn() {
        val now = System.currentTimeMillis()
        val fresh = MapboxUsage(495, 495).apply { fetchedAtMs = now }
        assertTrue(fresh.warning(now) != null)
        // Older than the max age: suppressed even within the month.
        val old = MapboxUsage(495, 495).apply {
            fetchedAtMs = now - MapboxUsage.WARNING_MAX_AGE_MS - 1
        }
        assertNull(old.warning(now))
        // Previous month (monthly reset): suppressed. Build both
        // stamps from Calendar so the test is date-independent.
        val cal = java.util.Calendar.getInstance()
        cal.set(2026, java.util.Calendar.DECEMBER, 31, 23, 0, 0)
        val december = MapboxUsage(495, 495).apply { fetchedAtMs = cal.timeInMillis }
        cal.set(2027, java.util.Calendar.JANUARY, 1, 1, 0, 0)
        assertNull(december.warning(cal.timeInMillis))
        // Unstamped snapshots are treated as fresh.
        assertTrue(MapboxUsage(495, 495).warning(now) != null)
    }

    @Test fun destinationPhraseToleratesTranscriberPunctuation() {
        assertEquals(
            "Tejas school",
            VoiceChunkSearch.destinationPhrase("NAVIGATE TO Tejas school")
        )
        assertEquals(
            "Tejas school",
            VoiceChunkSearch.destinationPhrase("Navigate to, Tejas school")
        )
        assertEquals(
            "Tejas school",
            VoiceChunkSearch.destinationPhrase("Navigate  to   Tejas school")
        )
        // Bare instruction with punctuation: unchanged, not "to".
        assertEquals(
            "navigate to!",
            VoiceChunkSearch.destinationPhrase("navigate to!")
        )
    }

    @Test fun wordCountCountsWithoutAllocating() {
        assertEquals(0, VoiceChunkSearch.wordCount(""))
        assertEquals(0, VoiceChunkSearch.wordCount("   "))
        assertEquals(1, VoiceChunkSearch.wordCount("Home"))
        assertEquals(3, VoiceChunkSearch.wordCount("  Tejas   school  run "))
    }

    @Test fun arrivedAsFullPhraseIgnoresBackspacing() {
        // Multi-word backspace: new text is a prefix of previous.
        assertFalse(
            VoiceChunkSearch.arrivedAsFullPhrase("Tejas school", "Tejas schoo")
        )
        assertFalse(
            VoiceChunkSearch.arrivedAsFullPhrase("Tejas school run", "Tejas school")
        )
        // Whitespace-only previous still counts as a fresh arrival.
        assertTrue(
            VoiceChunkSearch.arrivedAsFullPhrase("   ", "Tejas school")
        )
    }

    @Test fun nextVoiceArrivalTracksVoiceOrigin() {
        // Voice delivery sets it; editing the phrase keeps it.
        assertTrue(
            VoiceChunkSearch.nextVoiceArrival(false, "", "navigate to Tejas school")
        )
        assertTrue(
            VoiceChunkSearch.nextVoiceArrival(
                true, "navigate to Tejas school", "navigate to Tejas schoo"
            )
        )
        // Typing from scratch never sets it (typed place names
        // starting with instruction words stay verbatim).
        assertFalse(
            VoiceChunkSearch.nextVoiceArrival(false, "Find Wine", "Find Wine Bar")
        )
        // Clearing or replacing the text clears it.
        assertFalse(
            VoiceChunkSearch.nextVoiceArrival(true, "navigate to Tejas school", "")
        )
        assertFalse(
            VoiceChunkSearch.nextVoiceArrival(
                true, "navigate to Tejas school", "coffee"
            )
        )
    }
}
