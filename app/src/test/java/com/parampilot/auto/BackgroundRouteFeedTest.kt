package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundRouteFeedTest {
    private fun decide(
        commaNetwork: String? = "offline",
        commaLink: String? = null,
        commaConnected: Boolean = true,
        commaHasRoute: Boolean = false,
        hasPhoneRoute: Boolean = false,
        phoneTripFed: Boolean = false,
        destinationAgeMs: Long = 60_000L,
        nowMs: Long = 1_000_000L,
        lastAttemptAtMs: Long = 0L,
        inFlight: Boolean = false,
        phoneInternet: Boolean = true,
        isSgGalaxy: Boolean = true,
        hasCommaIp: Boolean = true,
        hasRevision: Boolean = true,
        offRoute: Boolean = false
    ) = BackgroundRouteFeedPolicy.decide(
        hasDestination = true, destHasCoordinates = true,
        commaConnected = commaConnected, commaNetwork = commaNetwork,
        commaLink = commaLink,
        commaHasRoute = commaHasRoute, phoneInternet = phoneInternet,
        isSgGalaxy = isSgGalaxy, hasCommaIp = hasCommaIp,
        hasRevision = hasRevision, hasPhoneRoute = hasPhoneRoute,
        phoneTripFed = phoneTripFed, destinationAgeMs = destinationAgeMs,
        nowMs = nowMs, lastAttemptAtMs = lastAttemptAtMs,
        inFlight = inFlight, offRoute = offRoute
    )

    @Test fun commaOfflineNoRouteFetchesAndFeedsImmediately() {
        assertEquals(BackgroundRouteFeedPolicy.Action.FETCH_AND_FEED,
            decide(destinationAgeMs = 0L))
    }

    @Test fun existingPhoneRouteFeedsWithoutRefetch() {
        assertEquals(BackgroundRouteFeedPolicy.Action.FEED_EXISTING,
            decide(hasPhoneRoute = true))
    }

    @Test fun alreadyFedDoesNothing() {
        assertEquals(BackgroundRouteFeedPolicy.Action.NONE,
            decide(hasPhoneRoute = true, phoneTripFed = true))
    }

    @Test fun commaOnlineWithRouteDoesNothing() {
        assertEquals(BackgroundRouteFeedPolicy.Action.NONE,
            decide(commaNetwork = "wifi", commaHasRoute = true))
    }

    @Test fun commaOnlineGraceWindowBeforeTakeover() {
        assertEquals(BackgroundRouteFeedPolicy.Action.NONE,
            decide(commaNetwork = "wifi", destinationAgeMs = 5_000L))
        assertEquals(BackgroundRouteFeedPolicy.Action.FETCH_AND_FEED,
            decide(commaNetwork = "wifi", destinationAgeMs = 20_000L))
    }

    @Test fun backoffAndInFlightGate() {
        assertEquals(BackgroundRouteFeedPolicy.Action.NONE,
            decide(lastAttemptAtMs = 990_000L))
        assertEquals(BackgroundRouteFeedPolicy.Action.NONE,
            decide(inFlight = true))
    }

    @Test fun offRouteCommaOfflineRefetchesAndRefeeds() {
        assertEquals(BackgroundRouteFeedPolicy.Action.FETCH_AND_FEED,
            decide(hasPhoneRoute = true, phoneTripFed = true, offRoute = true))
    }

    @Test fun offRouteCommaOnlineLetsCommaReroute() {
        assertEquals(BackgroundRouteFeedPolicy.Action.NONE,
            decide(commaNetwork = "wifi", hasPhoneRoute = true,
                phoneTripFed = true, offRoute = true))
    }

    @Test fun linkNoneSnapshotUnknownFeedsImmediately() {
        assertEquals(BackgroundRouteFeedPolicy.Action.FETCH_AND_FEED,
            decide(commaNetwork = "unknown", commaLink = "none",
                destinationAgeMs = 0L))
    }
    @Test fun disconnectedCommaDoesNothing() {
        assertEquals(BackgroundRouteFeedPolicy.Action.NONE,
            decide(commaConnected = false))
    }

    @Test fun missingFeedTargetWaits() {
        assertEquals(BackgroundRouteFeedPolicy.Action.NONE,
            decide(hasRevision = false))
        assertEquals(BackgroundRouteFeedPolicy.Action.NONE,
            decide(hasCommaIp = false))
        assertEquals(BackgroundRouteFeedPolicy.Action.NONE,
            decide(phoneInternet = false))
    }
}
