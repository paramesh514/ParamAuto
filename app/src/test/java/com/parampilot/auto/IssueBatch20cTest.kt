package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IssueBatch20cTest {

    private val ip = NavStateManager.TransportType.IP
    private val bt = NavStateManager.TransportType.BLUETOOTH
    private val cloud = NavStateManager.TransportType.CLOUD
    private val none = NavStateManager.TransportType.NONE

    // I-09 arbiter: promotion/event writers move up only.
    @Test fun arbiterPromotionUpOnly() {
        assertTrue(
            TransportArbiter.decide(
                cloud, bt, TransportArbiter.Source.PROMOTION, null, 0, 10_000
            ).accept
        )
        assertFalse(
            TransportArbiter.decide(
                ip, bt, TransportArbiter.Source.PROMOTION, null, 0, 10_000
            ).accept
        )
        assertFalse(
            TransportArbiter.decide(
                bt, cloud, TransportArbiter.Source.EVENT, null, 0, 10_000
            ).accept
        )
        assertTrue(
            TransportArbiter.decide(
                none, cloud, TransportArbiter.Source.SELECTION, null, 0, 10_000
            ).accept
        )
    }

    // I-09 arbiter: authoritative sources may move down; flap dwell.
    @Test fun arbiterAuthoritativeAndDwell() {
        for (source in listOf(
            TransportArbiter.Source.MANUAL,
            TransportArbiter.Source.STARTUP,
            TransportArbiter.Source.HEARTBEAT,
            TransportArbiter.Source.FAILOVER
        )) {
            assertTrue(
                TransportArbiter.decide(ip, cloud, source, null, 0, 10_000).accept
            )
        }
        // Just left IP for BT: flipping straight back is dwell-gated.
        assertFalse(
            TransportArbiter.decide(
                bt, ip, TransportArbiter.Source.PROMOTION,
                previous = ip, lastChangeMs = 9_000, nowMs = 10_000
            ).accept
        )
        assertTrue(
            TransportArbiter.decide(
                bt, ip, TransportArbiter.Source.PROMOTION,
                previous = ip, lastChangeMs = 0, nowMs = 10_000
            ).accept
        )
    }

    // I-10: beats are spaced, serving/unconfigured never beaten.
    @Test fun beatCadence() {
        var table = TransportHealth.Table()
        table = TransportHealth.onConfigured(table, TransportHealth.Path.BLUETOOTH, true)
        table = TransportHealth.onConfigured(table, TransportHealth.Path.CLOUD, true)
        // Serving path: poll fetch is its heartbeat.
        assertFalse(
            TransportHealth.shouldBeat(
                table, TransportHealth.Path.BLUETOOTH,
                TransportHealth.Path.BLUETOOTH, 0, 100_000
            )
        )
        // Unconfigured Local never beaten.
        assertFalse(
            TransportHealth.shouldBeat(
                table, TransportHealth.Path.LOCAL,
                TransportHealth.Path.BLUETOOTH, 0, 100_000
            )
        )
        // Inside the interval: no beat. After it: beat.
        assertFalse(
            TransportHealth.shouldBeat(
                table, TransportHealth.Path.CLOUD,
                TransportHealth.Path.BLUETOOTH, 100_000, 102_000
            )
        )
        assertTrue(
            TransportHealth.shouldBeat(
                table, TransportHealth.Path.CLOUD,
                TransportHealth.Path.BLUETOOTH, 100_000, 106_000
            )
        )
    }

    // I-10: connect alone is not health — only a recorded beat
    // success is; a failure marks unhealthy immediately.
    @Test fun bluetoothHealthNeedsBeatSuccess() {
        var table = TransportHealth.Table()
        table = TransportHealth.onConfigured(table, TransportHealth.Path.BLUETOOTH, true)
        assertFalse(
            TransportHealth.isHealthy(table, TransportHealth.Path.BLUETOOTH, 1_000)
        )
        table = TransportHealth.onBeat(table, TransportHealth.Path.BLUETOOTH, true, 1_000)
        assertTrue(
            TransportHealth.isHealthy(table, TransportHealth.Path.BLUETOOTH, 2_000)
        )
        table = TransportHealth.onBeat(table, TransportHealth.Path.BLUETOOTH, false, 3_000)
        assertFalse(
            TransportHealth.isHealthy(table, TransportHealth.Path.BLUETOOTH, 3_500)
        )
    }

    // I-04: only provably-never-sent may be re-sent.
    @Test fun postRetryPolicy() {
        assertEquals(
            PostRetryPolicy.CODE_NEVER_SENT,
            PostRetryPolicy.codeForFailure(PostRetryPolicy.Phase.BEFORE_SEND)
        )
        assertEquals(
            SgGalaxyClient.CODE_AMBIGUOUS,
            PostRetryPolicy.codeForFailure(PostRetryPolicy.Phase.AFTER_SEND)
        )
        assertTrue(PostRetryPolicy.mayResend(-1))
        assertFalse(PostRetryPolicy.mayResend(SgGalaxyClient.CODE_AMBIGUOUS))
        assertFalse(PostRetryPolicy.mayResend(200))
        assertFalse(PostRetryPolicy.mayResend(500))
        assertTrue(PostRetryPolicy.answeredProvesNotExecuted(401))
        assertTrue(PostRetryPolicy.answeredProvesNotExecuted(404))
        assertFalse(PostRetryPolicy.answeredProvesNotExecuted(500))
        assertFalse(PostRetryPolicy.answeredProvesNotExecuted(409))
    }

    // I-03: rescue target carries channel; failed path from channel.
    @Test fun rescueChannelExplicit() {
        val btTarget = RescueTarget.forPath(
            TransportHealth.Path.BLUETOOTH, "http://192.168.1.5:8082"
        )
        assertEquals(SgGalaxyClient.Channel.BLE, btTarget.channel)
        val localTarget = RescueTarget.forPath(
            TransportHealth.Path.LOCAL, "http://192.168.1.5:8082"
        )
        assertEquals(SgGalaxyClient.Channel.HTTP, localTarget.channel)
        // A BLE failure's local base URL is a Bluetooth failure,
        // not a Local one.
        assertEquals(
            TransportHealth.Path.BLUETOOTH,
            RescueTarget.failedPath(
                SgGalaxyClient.Channel.BLE, "http://192.168.1.5:8082", bt
            )
        )
        assertEquals(
            TransportHealth.Path.LOCAL,
            RescueTarget.failedPath(
                SgGalaxyClient.Channel.HTTP, "http://192.168.1.5:8082", bt
            )
        )
        assertEquals(
            TransportHealth.Path.CLOUD,
            RescueTarget.failedPath(
                SgGalaxyClient.Channel.HTTP,
                "https://galaxy.firestar.link/x", ip
            )
        )
    }

    // I-05: snapshot must contain the sent destination.
    @Test fun destinationConfirmation() {
        val sent = NavDestination("Home", "1 Main St", 33.45, -112.07)
        assertTrue(
            DestinationConfirmation.confirms(
                NavDestination("Home", "1 Main St", 33.4501, -112.0701),
                navEnded = false, sent = sent
            )
        )
        assertFalse(
            DestinationConfirmation.confirms(null, navEnded = false, sent = sent)
        )
        assertFalse(
            DestinationConfirmation.confirms(
                NavDestination("Elsewhere", "", 34.0, -112.0),
                navEnded = false, sent = sent
            )
        )
        assertFalse(
            DestinationConfirmation.confirms(sent, navEnded = true, sent = sent)
        )
        // selectPlace suggestion (no coords): live snapshot dest with
        // matching name confirms; a different place does not.
        val suggestion = NavDestination("Costco", "Phoenix", 0.0, 0.0)
        assertTrue(
            DestinationConfirmation.confirms(
                NavDestination("Costco", "Phoenix", 33.5, -112.1),
                navEnded = false, sent = suggestion
            )
        )
        assertFalse(
            DestinationConfirmation.confirms(
                NavDestination("Walmart", "Phoenix", 33.5, -112.1),
                navEnded = false, sent = suggestion
            )
        )
    }

    // I-08: cache identity separates scope and proximity.
    @Test fun searchCacheIdentity() {
        val base = SearchCache.cacheKey("Coffee", "phone", 33.45, -112.07)
        assertEquals(base, SearchCache.cacheKey(" coffee ", "phone", 33.46, -112.08))
        assertNotEquals(base, SearchCache.cacheKey("coffee", "comma:http://1.2.3.4:8082", 33.45, -112.07))
        assertNotEquals(base, SearchCache.cacheKey("coffee", "phone", 40.0, -74.0))
        assertNotEquals(base, SearchCache.cacheKey("coffee", "phone", null, null))
        assertEquals("none", SearchCache.proximityBucket(null, -112.0))
        assertTrue(SearchCache.isExpired(0, 1_000, SearchCache.QUERY_TTL_MS))
        assertTrue(
            SearchCache.isExpired(
                1_000, 1_000 + SearchCache.QUERY_TTL_MS + 1, SearchCache.QUERY_TTL_MS
            )
        )
        assertFalse(SearchCache.isExpired(1_000, 2_000, SearchCache.QUERY_TTL_MS))
        // Stable id only: a name is not an identity.
        assertEquals(
            null,
            SearchCache.stableId(NavDestination("Costco", "Phoenix", 33.5, -112.1))
        )
        assertEquals(
            "abc",
            SearchCache.stableId(
                NavDestination("Costco", "Phoenix", 33.5, -112.1, mapboxId = "abc")
            )
        )
    }

    // I-08 ordering: known-distance suggestions interleave.
    @Test fun searchOrderingInterleavesSuggestions() {
        val far = NavDestination("Far", "", 34.45, -112.07) // ~111 km
        val nearSuggestion = NavDestination(
            "Near", "", 0.0, 0.0, distanceM = 500.0
        )
        val ordered = SearchOrdering.sortByDistance(
            listOf(far, nearSuggestion), 33.45, -112.07
        )
        assertEquals("Near", ordered[0].name)
    }

    // I-02: external destinations always confirm; moving warns.
    @Test fun externalNavGate() {
        assertEquals(
            ExternalNavGate.Decision.CONFIRM,
            ExternalNavGate.decide(speedMs = 0.0, navigating = false)
        )
        assertEquals(
            ExternalNavGate.Decision.CONFIRM_MOVING_WARNING,
            ExternalNavGate.decide(speedMs = 10.0, navigating = false)
        )
        assertEquals(
            ExternalNavGate.Decision.CONFIRM_MOVING_WARNING,
            ExternalNavGate.decide(speedMs = 1.0, navigating = true)
        )
        assertTrue(ExternalNavGate.isMoving(3.0))
        assertFalse(ExternalNavGate.isMoving(1.0))
    }
}
