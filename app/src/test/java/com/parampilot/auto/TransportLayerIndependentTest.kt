package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Transport layer alone: host trust, backoff, staleness, bridge identity. */
class TransportLayerIndependentTest {
    @Test fun private10() = assertTrue(PrivateHostPolicy.isPrivateLanHost("10.0.0.5"))
    @Test fun privateLoopback() = assertTrue(PrivateHostPolicy.isPrivateLanHost("127.0.0.1"))
    @Test fun privateCgnatLow() = assertTrue(PrivateHostPolicy.isPrivateLanHost("100.64.0.1"))
    @Test fun publicCgnatHigh() = assertFalse(PrivateHostPolicy.isPrivateLanHost("100.128.0.1"))
    @Test fun privateLinkLocal() = assertTrue(PrivateHostPolicy.isPrivateLanHost("169.254.1.2"))
    @Test fun private172Low() = assertTrue(PrivateHostPolicy.isPrivateLanHost("172.16.0.1"))
    @Test fun public172High() = assertFalse(PrivateHostPolicy.isPrivateLanHost("172.32.0.1"))
    @Test fun private192168() = assertTrue(PrivateHostPolicy.isPrivateLanHost("192.168.68.14"))
    @Test fun public192169() = assertFalse(PrivateHostPolicy.isPrivateLanHost("192.169.0.1"))
    @Test fun leadingZeroRejected() = assertFalse(PrivateHostPolicy.isPrivateLanHost("010.0.0.1"))
    @Test fun localhostAllowed() = assertTrue(PrivateHostPolicy.isPrivateLanHost(" LOCALHOST "))
    @Test fun ipv6LoopbackBracketed() = assertTrue(PrivateHostPolicy.isPrivateLanHost("[::1]"))
    @Test fun nullHostRejected() = assertFalse(PrivateHostPolicy.isPrivateLanHost(null))
    @Test fun octetOverflowRejected() = assertFalse(PrivateHostPolicy.isPrivateLanHost("192.168.1.256"))
    @Test fun galaxyBridgeExact() = assertTrue(PrivateHostPolicy.isGalaxyBridgeHostAllowed("galaxy.firestar.link"))
    @Test fun galaxyBridgeSubdomainRejected() = assertFalse(PrivateHostPolicy.isGalaxyBridgeHostAllowed("evil.firestar.link"))
    @Test fun galaxyNavHttpPrivate() = assertTrue(PrivateHostPolicy.isGalaxyNavigationAllowed("http", "192.168.1.9"))
    @Test fun galaxyNavHttpsTunnel() = assertTrue(PrivateHostPolicy.isGalaxyNavigationAllowed("https", "x.firestar.link"))
    @Test fun galaxyNavHttpTunnelRejected() = assertFalse(PrivateHostPolicy.isGalaxyNavigationAllowed("http", "x.firestar.link"))
    @Test fun galaxyNavLookalikeRejected() = assertFalse(PrivateHostPolicy.isGalaxyNavigationAllowed("https", "notfirestar.link"))
    @Test fun failureBackoffFirst() = assertEquals(5_000L, FailureBackoff.delayMs(0))
    @Test fun failureBackoffSecond() = assertEquals(15_000L, FailureBackoff.delayMs(2))
    @Test fun failureBackoffThird() = assertEquals(30_000L, FailureBackoff.delayMs(3))
    @Test fun failureBackoffCap() = assertEquals(60_000L, FailureBackoff.delayMs(99))
    @Test fun failureAttemptBoundary() = assertTrue(FailureBackoff.shouldAttempt(10_000, 5_000, 1))
    @Test fun failureAttemptTooSoon() = assertFalse(FailureBackoff.shouldAttempt(9_999, 5_000, 1))
    @Test fun pollBelowThreshold() = assertEquals(1_000L, PollBackoff.effectiveDelayMs(1_000, 2))
    @Test fun pollAtThreshold() = assertEquals(5_000L, PollBackoff.effectiveDelayMs(1_000, 3))
    @Test fun pollNeverShortens() = assertEquals(9_000L, PollBackoff.effectiveDelayMs(9_000, 10))
    @Test fun staleLanBoundary() = assertTrue(StaleDataPolicy.isStale(5_000, false))
    @Test fun freshBluetooth() = assertFalse(StaleDataPolicy.isStale(5_000, true))
    @Test fun staleNullAge() = assertFalse(StaleDataPolicy.isStale(null, false))
    @Test fun bandLiveNow() = assertEquals(StaleDataPolicy.Band.LIVE_NOW, StaleDataPolicy.band(100, false))
    @Test fun bandStale() = assertEquals(StaleDataPolicy.Band.STALE, StaleDataPolicy.band(6_000, false))
    @Test fun bandOffline() = assertEquals(StaleDataPolicy.Band.OFFLINE, StaleDataPolicy.band(15_000, false))
    @Test fun bandAthenaLive() = assertEquals(StaleDataPolicy.Band.LIVE, StaleDataPolicy.band(10_000, StaleDataPolicy.Transport.ATHENA))
    @Test fun ageTextSeconds() = assertEquals("12s", StaleDataPolicy.ageText(12_900))
    @Test fun ageTextMinutes() = assertEquals("2m 5s", StaleDataPolicy.ageText(125_000))
    @Test fun bridgeExactGalaxy() = assertTrue(CommaDeviceMatcher.isBridge("Galaxy"))
    @Test fun samsungGalaxyRejected() = assertFalse(CommaDeviceMatcher.isBridge("Galaxy Buds"))
    @Test fun bridgeByUuid() = assertTrue(CommaDeviceMatcher.isBridge("anything", listOf(GalaxyBle.SERVICE_UUID.uppercase())))
    @Test fun bridgeByCommaName() = assertTrue(CommaDeviceMatcher.isBridge("my comma"))
    @Test fun badTileKnown() = assertTrue(KnownBadTiles.isBad(2049))
    @Test fun badTileNormal() = assertFalse(KnownBadTiles.isBad(2050))
    @Test fun mapboxGateOnNoKey() = assertTrue(MapboxKeyGate.mustSwitchBack(true, false))
    @Test fun mapboxGateOnWithKey() = assertFalse(MapboxKeyGate.mustSwitchBack(true, true))

    @Test fun badTileAllKnownLengths() {
        assertTrue(KnownBadTiles.isBad(2513L))
        assertTrue(KnownBadTiles.isBad(337892L))
        assertFalse(KnownBadTiles.isBad(0L))
        assertFalse(KnownBadTiles.isBad(-1L))
    }
    @Test fun failureBackoffClockRollback() =
        assertFalse(FailureBackoff.shouldAttempt(1_000, 5_000, 1))
    @Test fun staleAthenaBoundary() =
        assertTrue(StaleDataPolicy.isStale(30_000, StaleDataPolicy.Transport.ATHENA))
}
