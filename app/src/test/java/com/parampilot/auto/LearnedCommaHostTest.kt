package com.parampilot.auto

import org.junit.Assert.*
import org.junit.Test

class LearnedCommaHostTest {

    @Test
    fun normalizeAcceptsPrivateLanCgnatAndHotspotGateway() {
        assertEquals("192.168.1.14", LearnedCommaHost.normalize("192.168.1.14"))
        assertEquals("192.168.1.14", LearnedCommaHost.normalize("  192.168.1.14  "))
        assertEquals("10.0.0.5", LearnedCommaHost.normalize("10.0.0.5"))
        assertEquals("172.31.254.1", LearnedCommaHost.normalize("172.31.254.1"))
        assertEquals("100.100.1.2", LearnedCommaHost.normalize("100.100.1.2"))
    }

    @Test
    fun normalizeRejectsPublicLoopbackAndLinkLocalIps() {
        assertNull(LearnedCommaHost.normalize("8.8.8.8"))
        assertNull(LearnedCommaHost.normalize("127.0.0.1"))
        assertNull(LearnedCommaHost.normalize("127.1.2.3"))
        assertNull(LearnedCommaHost.normalize("169.254.1.10"))
        assertNull(LearnedCommaHost.normalize("0.0.0.0"))
        assertNull(LearnedCommaHost.normalize("172.15.0.1"))
        assertNull(LearnedCommaHost.normalize("172.32.0.1"))
        assertNull(LearnedCommaHost.normalize("100.63.1.1"))
        assertNull(LearnedCommaHost.normalize("100.128.1.1"))
    }

    @Test
    fun normalizeRejectsCloudUrlsHostnamesBlankNullAndLeadingZeros() {
        assertNull(LearnedCommaHost.normalize("https://api.commadotai.com"))
        // Proven endpoints may carry scheme/port: bare host learned.
        assertEquals("192.168.1.14", LearnedCommaHost.normalize("http://192.168.1.14:8082/"))
        assertEquals("192.168.1.14", LearnedCommaHost.normalize("192.168.1.14:8082"))
        assertNull(LearnedCommaHost.normalize("https://galaxy.firestar.link/abc"))
        assertNull(LearnedCommaHost.normalize("comma.local"))
        assertNull(LearnedCommaHost.normalize(""))
        assertNull(LearnedCommaHost.normalize("   "))
        assertNull(LearnedCommaHost.normalize(null))
        assertNull(LearnedCommaHost.normalize("192.168.01.14"))
        assertNull(LearnedCommaHost.normalize("192.168.1.014"))
        assertNull(LearnedCommaHost.normalize("127.00.00.01"))
    }

    @Test
    fun decideFirstLearnReturnsLearnedWithoutPreviousHost() {
        val decision = LearnedCommaHost.decide(
            existing = null,
            rawHost = "192.168.1.14",
            source = LearnedCommaHost.Source.DISCOVERY,
            nowMs = 10_000L
        )
        assertTrue(decision is LearnedCommaHost.Decision.Learned)
        val learned = decision as LearnedCommaHost.Decision.Learned
        assertEquals(
            LearnedCommaHost.Record("192.168.1.14", LearnedCommaHost.Source.DISCOVERY, 10_000L),
            learned.record
        )
        assertNull(learned.previousHost)
    }

    @Test
    fun decideDhcpChangeOverwritesWithPreviousHostAndFormatsExactJournalLine() {
        val existing = LearnedCommaHost.Record(
            host = "192.168.1.14",
            source = LearnedCommaHost.Source.DISCOVERY,
            atMs = 10_000L
        )
        val decision = LearnedCommaHost.decide(
            existing = existing,
            rawHost = "192.168.1.25",
            source = LearnedCommaHost.Source.WATCHER,
            nowMs = 15_000L
        )
        assertTrue(decision is LearnedCommaHost.Decision.Learned)
        val learned = decision as LearnedCommaHost.Decision.Learned
        assertEquals(
            LearnedCommaHost.Record("192.168.1.25", LearnedCommaHost.Source.WATCHER, 15_000L),
            learned.record
        )
        assertEquals("192.168.1.14", learned.previousHost)
        assertEquals(
            "learned comma host 192.168.1.25 source=watcher (was 192.168.1.14)",
            LearnedCommaHost.journalLine(learned.record, learned.previousHost)
        )
    }

    @Test
    fun decideSameHostSameSourceFreshReturnsNone() {
        val existing = LearnedCommaHost.Record(
            host = "192.168.1.14",
            source = LearnedCommaHost.Source.WATCHER,
            atMs = 10_000L
        )
        assertEquals(
            LearnedCommaHost.Decision.None,
            LearnedCommaHost.decide(existing, "192.168.1.14", LearnedCommaHost.Source.WATCHER, 20_000L)
        )
        assertEquals(
            LearnedCommaHost.Decision.None,
            LearnedCommaHost.decide(
                existing,
                "192.168.1.14",
                LearnedCommaHost.Source.WATCHER,
                10_000L + LearnedCommaHost.REFRESH_MS - 1L
            )
        )
    }

    @Test
    fun decideSameHostSameSourceStaleReturnsRefresh() {
        val existing = LearnedCommaHost.Record(
            host = "192.168.1.14",
            source = LearnedCommaHost.Source.WATCHER,
            atMs = 10_000L
        )
        val atBoundary = 10_000L + LearnedCommaHost.REFRESH_MS
        val decision = LearnedCommaHost.decide(
            existing = existing,
            rawHost = "192.168.1.14",
            source = LearnedCommaHost.Source.WATCHER,
            nowMs = atBoundary
        )
        assertEquals(
            LearnedCommaHost.Decision.Refresh(
                LearnedCommaHost.Record("192.168.1.14", LearnedCommaHost.Source.WATCHER, atBoundary)
            ),
            decision
        )
    }

    @Test
    fun decideSameHostClockBackwardsHealsViaRefresh() {
        val existing = LearnedCommaHost.Record(
            host = "192.168.1.14",
            source = LearnedCommaHost.Source.WATCHER,
            atMs = 50_000L
        )
        val decision = LearnedCommaHost.decide(
            existing = existing,
            rawHost = "192.168.1.14",
            source = LearnedCommaHost.Source.WATCHER,
            nowMs = 40_000L
        )
        assertTrue(decision is LearnedCommaHost.Decision.Refresh)
        assertEquals(
            40_000L,
            (decision as LearnedCommaHost.Decision.Refresh).record.atMs)
    }

    @Test
    fun decideSameHostDifferentSourceThrottledThenRefreshes() {
        val existing = LearnedCommaHost.Record(
            host = "192.168.1.14",
            source = LearnedCommaHost.Source.DISCOVERY,
            atMs = 10_000L
        )
        val decision = LearnedCommaHost.decide(
            existing = existing,
            rawHost = "192.168.1.14",
            source = LearnedCommaHost.Source.GALAXY_LOCAL,
            nowMs = 15_000L
        )
        // Cross-source ping-pong must not bypass the throttle.
        assertEquals(LearnedCommaHost.Decision.None, decision)
        val afterWindow = LearnedCommaHost.decide(
            existing = existing,
            rawHost = "192.168.1.14",
            source = LearnedCommaHost.Source.GALAXY_LOCAL,
            nowMs = 10_000L + LearnedCommaHost.REFRESH_MS
        )
        assertTrue(afterWindow is LearnedCommaHost.Decision.Refresh)
        assertEquals(
            LearnedCommaHost.Source.GALAXY_LOCAL,
            (afterWindow as LearnedCommaHost.Decision.Refresh).record.source
        )
    }

    @Test
    fun decideInvalidHostNeverOverwritesExisting() {
        val existing = LearnedCommaHost.Record(
            host = "192.168.1.14",
            source = LearnedCommaHost.Source.BLE,
            atMs = 10_000L
        )
        val invalidHosts = listOf(
            null,
            "",
            "8.8.8.8",
            "127.0.0.1",
            "169.254.1.5",
            "https://api.commadotai.com",
            "comma.local",
            "192.168.01.14"
        )
        for (invalid in invalidHosts) {
            assertEquals(
                LearnedCommaHost.Decision.None,
                LearnedCommaHost.decide(existing, invalid, LearnedCommaHost.Source.WATCHER, 999_999L)
            )
        }
    }

    @Test
    fun decideTrimsWhitespaceBeforeComparingExistingHost() {
        val existing = LearnedCommaHost.Record(
            host = "192.168.1.14",
            source = LearnedCommaHost.Source.ATHENA,
            atMs = 10_000L
        )
        val decision = LearnedCommaHost.decide(
            existing = existing,
            rawHost = "  192.168.1.14  ",
            source = LearnedCommaHost.Source.ATHENA,
            nowMs = 15_000L
        )
        assertEquals(LearnedCommaHost.Decision.None, decision)
    }

    @Test
    fun orderPlacesLearnedFirstDeduplicatesAndFiltersInvalid() {
        val ordered = LearnedCommaHost.order(
            learnedHost = " 192.168.1.14 ",
            others = listOf(
                "192.168.1.20",
                "192.168.1.14",
                "8.8.8.8",
                "127.0.0.1",
                "169.254.1.5",
                "https://api.commadotai.com",
                null,
                "   ",
                "192.168.1.30",
                "192.168.1.20"
            )
        )
        assertEquals(
            listOf("192.168.1.14", "192.168.1.20", "192.168.1.30"),
            ordered
        )
    }

    @Test
    fun orderWithNullOrInvalidLearnedStillReturnsValidOthersInOrder() {
        assertEquals(
            listOf("192.168.1.20", "192.168.1.30"),
            LearnedCommaHost.order(null, listOf("192.168.1.20", "192.168.1.30"))
        )
        assertEquals(
            listOf("192.168.1.20", "192.168.1.30"),
            LearnedCommaHost.order("127.0.0.1", listOf("192.168.1.20", "192.168.1.30"))
        )
    }

    @Test
    fun dhcpMoveRelearnsAndOrderTriesNewHostFirst() {
        // Learned .8 stops answering; rediscovery proves .14.
        val stale = LearnedCommaHost.Record(
            "192.168.1.8", LearnedCommaHost.Source.WATCHER, 10_000L)
        val relearn = LearnedCommaHost.decide(
            stale, "192.168.1.14",
            LearnedCommaHost.Source.DISCOVERY, 20_000L)
        assertTrue(relearn is LearnedCommaHost.Decision.Learned)
        assertEquals(
            "192.168.1.8",
            (relearn as LearnedCommaHost.Decision.Learned).previousHost)
        assertEquals(
            listOf("192.168.1.14", "192.168.1.8"),
            LearnedCommaHost.order(
                relearn.record.host, listOf("192.168.1.8")))
    }

    @Test
    fun isCgnatOnlyForTailscaleRange() {
        assertTrue(LearnedCommaHost.isCgnat("100.100.1.2"))
        assertTrue(LearnedCommaHost.isCgnat("100.64.0.1"))
        assertFalse(LearnedCommaHost.isCgnat("192.168.1.14"))
        assertFalse(LearnedCommaHost.isCgnat("10.0.0.5"))
        assertFalse(LearnedCommaHost.isCgnat("100.63.1.1"))
        assertFalse(LearnedCommaHost.isCgnat(null))
        assertFalse(LearnedCommaHost.isCgnat("junk"))
    }

    @Test
    fun sourceFromLabelRoundTripsAllValuesAndRejectsUnknown() {
        for (source in LearnedCommaHost.Source.values()) {
            assertEquals(source, LearnedCommaHost.Source.fromLabel(source.label))
        }
        assertNull(LearnedCommaHost.Source.fromLabel(null))
        assertNull(LearnedCommaHost.Source.fromLabel(""))
        assertNull(LearnedCommaHost.Source.fromLabel("   "))
        assertNull(LearnedCommaHost.Source.fromLabel("unknown"))
        assertNull(LearnedCommaHost.Source.fromLabel("DISCOVERY"))
    }

    @Test
    fun journalLineOmitsPreviousWhenNullOrSameAsCurrentHost() {
        val record = LearnedCommaHost.Record(
            host = "192.168.1.14",
            source = LearnedCommaHost.Source.GALAXY_CLOUD,
            atMs = 10_000L
        )
        assertEquals(
            "learned comma host 192.168.1.14 source=galaxy-cloud",
            LearnedCommaHost.journalLine(record, null)
        )
        assertEquals(
            "learned comma host 192.168.1.14 source=galaxy-cloud",
            LearnedCommaHost.journalLine(record, "192.168.1.14")
        )
    }
}
