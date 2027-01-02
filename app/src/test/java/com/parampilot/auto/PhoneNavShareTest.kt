package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Galaxy-style phone nav sharing (Paramesh, 2027-01-01). */
class PhoneNavShareTest {
    private val gmaps = "com.google.android.apps.maps"

    @Before fun setUp() = ExternalMapNav.resetForTest()
    @After fun tearDown() = ExternalMapNav.resetForTest()
    private fun parsed(dest: String?, instruction: String? = null) =
        MapNotificationParser.Parsed(dest, instruction, null)

    @Test fun turnOnlyNeverDestination() {
        for (turn in listOf("Turn left onto Chapel Rd",
            "0.5 mi · Turn right", "Exit 214")) {
            assertFalse(ExternalMapNav.note(
                parsed(null, turn), gmaps, 1_000L, "s@1", true))
        }
        assertNull(ExternalMapNav.peekOffer())
        // Destination later in same session shares once stable.
        assertTrue(ExternalMapNav.note(
            parsed("Airport", "Turn left"), gmaps, 2_000L, "s@1", true))
        assertFalse(ExternalMapNav.peekOffer()!!.readyToShare)
        assertFalse(ExternalMapNav.note(
            parsed("Airport", "Turn right"), gmaps, 3_000L, "s@1", true))
        assertTrue(ExternalMapNav.peekOffer()!!.readyToShare)
    }

    @Test fun flickerResetsStability() {
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", true)
        ExternalMapNav.note(parsed("Home"), gmaps, 2_000L, "s@1", true)
        assertEquals("Home", ExternalMapNav.peekOffer()?.destination)
        assertFalse(ExternalMapNav.peekOffer()!!.readyToShare)
    }

    @Test fun sharedSameDestinationNoResendDestChangeShares() {
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", true)
        ExternalMapNav.note(parsed("Airport"), gmaps, 2_000L, "s@1", true)
        val offer = ExternalMapNav.peekOffer()!!
        assertTrue(ExternalMapNav.commitAutoShare(offer))
        assertFalse(ExternalMapNav.note(
            parsed("Airport", "Turn left"), gmaps, 3_000L, "s@1", true))
        assertNull(ExternalMapNav.peekOffer())
        // Destination change in same session is new intent.
        assertTrue(ExternalMapNav.note(
            parsed("Home"), gmaps, 4_000L, "s@1", true))
    }

    @Test fun otherAppCannotHijackLiveSession() {
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", true)
        assertFalse(ExternalMapNav.note(
            parsed("Home"), "com.waze", 2_000L, "w@1", false))
        assertEquals("Airport", ExternalMapNav.peekOffer()?.destination)
        // After Google session ends, Waze may offer.
        assertTrue(ExternalMapNav.clearPendingFromPackage(gmaps, "s@1"))
        assertTrue(ExternalMapNav.note(
            parsed("Home"), "com.waze", 3_000L, "w@1", false))
    }

    @Test fun endedThenNewSessionSameDestinationReoffers() {
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", true)
        ExternalMapNav.note(parsed("Airport"), gmaps, 2_000L, "s@1", true)
        assertTrue(ExternalMapNav.commitAutoShare(ExternalMapNav.peekOffer()!!))
        // Removal from another session keeps shared tracking.
        assertFalse(ExternalMapNav.clearPendingFromPackage(gmaps, "s@9"))
        assertEquals("Airport", ExternalMapNav.sharedDestination())
        assertTrue(ExternalMapNav.clearPendingFromPackage(gmaps, "s@1"))
        assertNull(ExternalMapNav.sharedDestination())
        assertTrue(ExternalMapNav.note(
            parsed("Airport"), gmaps, 3_000L, "s@2", true))
    }

    @Test fun dismissSessionScopedDestChangeReoffers() {
        ExternalMapNav.note(parsed("Airport"), "com.waze", 1_000L, "w@1")
        ExternalMapNav.dismiss("Airport", 1_500L, "com.waze", "w@1")
        assertFalse(ExternalMapNav.note(
            parsed("Airport"), "com.waze", 2_000L, "w@1"))
        assertTrue(ExternalMapNav.note(
            parsed("Home"), "com.waze", 3_000L, "w@1"))
    }

    @Test fun arrivedIsTerminal() {
        val arrived = MapNotificationParser.parse(
            gmaps, "You have arrived", "12 min", "Airport")
        assertTrue(arrived!!.arrived)
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", true)
        assertFalse(ExternalMapNav.note(arrived, gmaps, 2_000L, "s@1", true))
        assertNull(ExternalMapNav.peekOffer())
    }

    @Test fun commitAutoShareRejectsStaleOffer() {
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", true)
        ExternalMapNav.note(parsed("Airport"), gmaps, 2_000L, "s@1", true)
        val armed = ExternalMapNav.peekOffer()!!
        // Destination changes mid-search: stale commit fails,
        // new pending offer survives.
        ExternalMapNav.note(parsed("Home"), gmaps, 3_000L, "s@1", true)
        assertFalse(ExternalMapNav.commitAutoShare(armed))
        assertEquals("Home", ExternalMapNav.peekOffer()?.destination)
        assertNull(ExternalMapNav.sharedDestination())
        // Session ends mid-search: commit fails, nothing shared.
        ExternalMapNav.note(parsed("Home"), gmaps, 4_000L, "s@1", true)
        val armed2 = ExternalMapNav.peekOffer()!!
        ExternalMapNav.clearPendingFromPackage(gmaps, "s@1")
        assertFalse(ExternalMapNav.commitAutoShare(armed2))
        assertNull(ExternalMapNav.sharedDestination())
    }

    @Test fun unrelatedRemovalKeepsLastOfferedSuppression() {
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", true)
        ExternalMapNav.consumeOffer()
        // Unrelated notification removal must not re-offer.
        ExternalMapNav.clearPendingFromPackage("com.waze", "w@9")
        assertFalse(ExternalMapNav.note(
            parsed("Airport"), gmaps, 2_000L, "s@1", true))
        // Its own session ending clears suppression: new trip
        // to same place (reused key) re-offers.
        ExternalMapNav.clearPendingFromPackage(gmaps, "s@1")
        assertTrue(ExternalMapNav.note(
            parsed("Airport"), gmaps, 3_000L, "s@1", true))
    }

    @Test fun autoShareToggleAdoptedOnRepost() {
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", false)
        assertFalse(ExternalMapNav.peekOffer()!!.autoShare)
        ExternalMapNav.note(parsed("Airport"), gmaps, 2_000L, "s@1", true)
        assertTrue(ExternalMapNav.peekOffer()!!.readyToShare)
        ExternalMapNav.note(parsed("Airport"), gmaps, 3_000L, "s@1", false)
        assertFalse(ExternalMapNav.peekOffer()!!.autoShare)
    }

    @Test fun crossPackageCooldownDoesNotSuppress() {
        ExternalMapNav.note(parsed("Airport"), "com.waze", 1_000L, "w@1")
        ExternalMapNav.consumeOffer()
        assertTrue(ExternalMapNav.note(
            parsed("Airport"), gmaps, 2_000L, "s@1", true))
    }

    @Test fun dismissAfterSessionEndDoesNotPoison() {
        ExternalMapNav.note(parsed("Airport"), "com.waze", 1_000L, "w@1")
        ExternalMapNav.clearPendingFromPackage("com.waze", "w@1")
        ExternalMapNav.dismiss("Airport", 1_500L, "com.waze", "w@1")
        assertTrue(ExternalMapNav.note(
            parsed("Airport"), "com.waze", 2_000L, "w@1"))
    }

    @Test fun sharedRevertClearsPendingStability() {
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", true)
        ExternalMapNav.note(parsed("Airport"), gmaps, 2_000L, "s@1", true)
        assertTrue(ExternalMapNav.commitAutoShare(
            ExternalMapNav.peekOffer()!!))
        ExternalMapNav.note(parsed("Home"), gmaps, 3_000L, "s@1", true)
        assertEquals("Home", ExternalMapNav.peekOffer()?.destination)
        // Revert is a new destination again: stability
        // restarts, shared tracking was superseded by Home.
        assertTrue(ExternalMapNav.note(
            parsed("Airport"), gmaps, 4_000L, "s@1", true))
        assertFalse(ExternalMapNav.peekOffer()!!.readyToShare)
        assertNull(ExternalMapNav.sharedDestination())
    }

    @Test fun clearedSharedSessionBlocksOnlyThatSession() {
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", true)
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", true)
        val offer = ExternalMapNav.peekOffer()!!
        assertTrue(ExternalMapNav.commitAutoShare(offer))
        ExternalMapNav.noteClearedSharedDestination("Airport")
        assertTrue(ExternalMapNav.isClearedSession("s@1"))
        assertFalse(ExternalMapNav.isClearedSession("s@2"))
        ExternalMapNav.clearPendingFromPackage(gmaps, "s@1")
        assertFalse(ExternalMapNav.isClearedSession("s@1"))
    }

    @Test fun clearedDispatchedGeocodedNameBlocksOnlyThatDest() {
        ExternalMapNav.note(parsed("Costco"), gmaps, 1_000L, "s@1", true)
        ExternalMapNav.note(parsed("Costco"), gmaps, 2_000L, "s@1", true)
        val offer = ExternalMapNav.peekOffer()!!
        assertTrue(ExternalMapNav.commitAutoShare(
            offer,
            dispatchedName = "Costco Wholesale, 10401 Research Blvd",
            dispatchedPlaceName = "Costco Wholesale"
        ))
        assertTrue(ExternalMapNav.noteClearedSharedDestination(
            "Costco Wholesale, 10401 Research Blvd"
        ))
        // Redundant calls on subsequent ticks are no-ops.
        assertFalse(ExternalMapNav.noteClearedSharedDestination(
            "Costco Wholesale, 10401 Research Blvd"
        ))
        assertTrue(ExternalMapNav.isClearedSession("s@1", "Costco"))
        // Same-session destination change is new intent, not blocked.
        assertFalse(ExternalMapNav.isClearedSession("s@1", "Home"))
        assertFalse(ExternalMapNav.isClearedSession("s@2", "Costco"))

        // Also match via dispatchedPlaceName alone.
        ExternalMapNav.resetForTest()
        ExternalMapNav.note(parsed("Costco"), gmaps, 1_000L, "s@3", true)
        ExternalMapNav.note(parsed("Costco"), gmaps, 2_000L, "s@3", true)
        assertTrue(ExternalMapNav.commitAutoShare(
            ExternalMapNav.peekOffer()!!,
            dispatchedName = "10401 Research Blvd",
            dispatchedPlaceName = "Costco Wholesale"
        ))
        assertTrue(ExternalMapNav.noteClearedSharedDestination(
            "Unrelated Name", "Costco Wholesale"
        ))
        assertTrue(ExternalMapNav.isClearedSession("s@3", "Costco"))
    }

    @Test fun listenerDisconnectPreservesAndReconnectReconciles() {
        // Shared + cleared state survives transient disconnect/reconnect.
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", true)
        ExternalMapNav.note(parsed("Airport"), gmaps, 2_000L, "s@1", true)
        assertTrue(ExternalMapNav.commitAutoShare(ExternalMapNav.peekOffer()!!))
        assertTrue(ExternalMapNav.noteClearedSharedDestination("Airport"))
        assertFalse(ExternalMapNav.clearPendingOnDisconnect())
        assertEquals("Airport", ExternalMapNav.sharedDestination())
        assertTrue(ExternalMapNav.isClearedSession("s@1", "Airport"))
        assertFalse(ExternalMapNav.reconcileActiveSessions(setOf(gmaps to "s@1")))
        assertEquals("Airport", ExternalMapNav.sharedDestination())
        // When session ended while disconnected, reconnect purges it.
        assertTrue(ExternalMapNav.reconcileActiveSessions(emptySet()))
        assertNull(ExternalMapNav.sharedDestination())
        assertFalse(ExternalMapNav.isClearedSession("s@1", "Airport"))

        // Unconsumed pending offer drops on disconnect, re-ingests on reconnect.
        assertTrue(ExternalMapNav.note(
            parsed("Home"), gmaps, 3_000L, "s@2", true))
        assertTrue(ExternalMapNav.clearPendingOnDisconnect())
        assertNull(ExternalMapNav.peekOffer())
        assertTrue(ExternalMapNav.note(
            parsed("Home"), gmaps, 4_000L, "s@2", true))

        // Dismissed session survives transient disconnect, purges when gone.
        ExternalMapNav.resetForTest()
        ExternalMapNav.note(parsed("Airport"), "com.waze", 1_000L, "w@1")
        ExternalMapNav.dismiss("Airport", 1_500L, "com.waze", "w@1")
        assertFalse(ExternalMapNav.clearPendingOnDisconnect())
        assertFalse(ExternalMapNav.reconcileActiveSessions(setOf("com.waze" to "w@1")))
        assertFalse(ExternalMapNav.note(
            parsed("Airport"), "com.waze", 2_000L, "w@1"))
        assertTrue(ExternalMapNav.reconcileActiveSessions(emptySet()))
        assertTrue(ExternalMapNav.note(
            parsed("Airport"), "com.waze", 3_000L, "w@1"))
    }

    @Test fun sharedOfferDifferingSessionKeyReoffers() {
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", true)
        ExternalMapNav.note(parsed("Airport"), gmaps, 2_000L, "s@1", true)
        assertTrue(ExternalMapNav.commitAutoShare(ExternalMapNav.peekOffer()!!))
        // New session for same destination posted before s@1 removed.
        assertTrue(ExternalMapNav.note(
            parsed("Airport"), gmaps, 3_000L, "s@2", true))
        assertEquals("s@2", ExternalMapNav.peekOffer()?.sessionKey)
        assertNull(ExternalMapNav.sharedDestination())
        // Delayed removal of s@1 must not drop s@2.
        assertFalse(ExternalMapNav.clearPendingFromPackage(gmaps, "s@1"))
        assertEquals("s@2", ExternalMapNav.peekOffer()?.sessionKey)
    }

    @Test fun arrivedInTextOrBigTextTerminalWithoutFalsePositives() {
        val inText = MapNotificationParser.parse(
            gmaps, "Airport", "You have arrived", null)
        assertTrue(inText!!.arrived)
        val inBigText = MapNotificationParser.parse(
            gmaps, "Airport", "0 min", null, bigText = "You have arrived")
        assertTrue(inBigText!!.arrived)
        val etaLine = MapNotificationParser.parse(
            gmaps, "Turn left", "5 min · 1.2 mi · Arrive 11:23 AM", "Airport")
        assertFalse(etaLine!!.arrived)
        assertEquals("Airport", etaLine.destination)
        val arrivingSoon = MapNotificationParser.parse(
            gmaps, "Turn left", "Arriving soon", "Airport")
        assertFalse(arrivingSoon!!.arrived)
    }

    @Test fun stableCountCappedAndSameIdentityIgnoresStableCount() {
        ExternalMapNav.note(parsed("Airport"), gmaps, 1_000L, "s@1", false)
        val first = ExternalMapNav.peekOffer()!!
        for (i in 2..6) {
            ExternalMapNav.note(
                parsed("Airport"), gmaps, i * 1_000L, "s@1", true)
        }
        val latest = ExternalMapNav.peekOffer()!!
        assertEquals(ExternalMapNav.AUTO_SHARE_STABLE, latest.stableCount)
        assertTrue(ExternalMapNav.sameIdentity(first, latest))
    }

    @Test fun pipeDelimitedAndroidSessionKeysStayIsolated() {
        val k1 = "0|com.waze|123|null|10123"
        val k2 = "0|com.waze|1234|null|10123"
        ExternalMapNav.note(parsed("Airport"), "com.waze", 1_000L, k1)
        ExternalMapNav.dismiss("Airport", 1_500L, "com.waze", k1)
        assertFalse(ExternalMapNav.note(
            parsed("Airport"), "com.waze", 2_000L, k1))
        assertTrue(ExternalMapNav.note(
            parsed("Airport"), "com.waze", 2_500L, k2))
        ExternalMapNav.dismiss("Airport", 3_000L, "com.waze", k2)
        // Clearing k1 must not remove k2's dismissal despite prefix overlap.
        ExternalMapNav.clearPendingFromPackage("com.waze", k1)
        assertFalse(ExternalMapNav.note(
            parsed("Airport"), "com.waze", 3_500L, k2))
        assertTrue(ExternalMapNav.note(
            parsed("Airport"), "com.waze", 4_000L, k1))
    }

    @Test fun dismissedSessionsBoundedAt64EvictsOldest() {
        for (i in 0..64) {
            val key = "w@$i"
            val dest = "Place $i"
            assertTrue(ExternalMapNav.note(
                parsed(dest), "com.waze", (i + 1) * 1_000L, key))
            ExternalMapNav.dismiss(
                dest, (i + 1) * 1_000L + 100L, "com.waze", key)
        }
        assertFalse(ExternalMapNav.note(
            parsed("Place 64"), "com.waze", 70_000L, "w@64"))
        assertFalse(ExternalMapNav.note(
            parsed("Place 1"), "com.waze", 71_000L, "w@1"))
        // Oldest entry (w@0) was evicted at cap 64.
        assertTrue(ExternalMapNav.note(
            parsed("Place 0"), "com.waze", 72_000L, "w@0"))
    }
}
