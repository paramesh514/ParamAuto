package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader

/**
 * Watcher SSE push (Paramesh, 2026-12-30): immediate BSM /
 * lane-indicator events from comma:8080/api/events, no
 * polling. Parser + gate + backoff are pure.
 */
class WatcherSseTest {

    @Test fun parsesDrivingEvent() {
        val p = WatcherSse.Parser()
        assertNull(p.feed("id: 7"))
        assertNull(p.feed("event: driving"))
        assertNull(p.feed(
            "data: {\"indicator_left\":true," +
                "\"blindspot_right\":false}"))
        assertEquals(
            "{\"indicator_left\":true,\"blindspot_right\":false}",
            p.feed(""))
    }

    @Test fun heartbeatAndUnknownLinesIgnored() {
        val p = WatcherSse.Parser()
        assertNull(p.feed(": hb"))
        assertNull(p.feed(""))
        assertNull(p.feed("retry: 1000"))
        assertNull(p.feed("data:{\"a\":1}"))
        assertEquals("{\"a\":1}", p.feed(""))
    }

    @Test fun multiLineDataJoined() {
        val p = WatcherSse.Parser()
        assertNull(p.feed("data: {\"a\":"))
        assertNull(p.feed("data: 1}"))
        assertEquals("{\"a\":\n1}", p.feed(""))
    }

    @Test fun oversizedEventDroppedWholeThenRecovers() {
        val p = WatcherSse.Parser()
        val big = "data: " + "x".repeat(
            WatcherSse.MAX_EVENT_BYTES + 1)
        assertNull(p.feed(big))
        assertNull(p.feed(""))
        assertNull(p.feed("data: {\"ok\":true}"))
        assertEquals("{\"ok\":true}", p.feed(""))
    }

    @Test fun eligibleWhenever8080DecisionAllows() {
        // Local speed limit is ungated: stream runs Bogala-off
        // too; driving apply remains Bogala-gated downstream.
        val local = WatcherSpeedLimit.decide(
            CommaClient.MODE_LOCAL,
            NavStateManager.TransportType.IP, false,
            bogalaConnectOn = false)
        assertTrue(WatcherSse.eligible(local))
        val cloudOff = WatcherSpeedLimit.decide(
            CommaClient.MODE_CLOUD,
            NavStateManager.TransportType.CLOUD, false,
            bogalaConnectOn = false)
        assertFalse(WatcherSse.eligible(cloudOff))
        val cloudOn = WatcherSpeedLimit.decide(
            CommaClient.MODE_CLOUD,
            NavStateManager.TransportType.CLOUD, false,
            bogalaConnectOn = true)
        assertTrue(WatcherSse.eligible(cloudOn))
    }

    @Test fun backoffDoublesToCap() {
        assertEquals(1_000L, WatcherSse.backoffMs(1))
        assertEquals(2_000L, WatcherSse.backoffMs(2))
        assertEquals(16_000L, WatcherSse.backoffMs(5))
        assertEquals(30_000L, WatcherSse.backoffMs(6))
        assertEquals(30_000L, WatcherSse.backoffMs(100))
    }

    @Test fun boundedLineReader() {
        val r = StringReader("abc\r\ndef\npartial")
        assertEquals("abc", WatcherSse.readBoundedLine(r, 10))
        assertEquals("def", WatcherSse.readBoundedLine(r, 10))
        assertEquals("partial", WatcherSse.readBoundedLine(r, 10))
        assertNull(WatcherSse.readBoundedLine(r, 10))
        try {
            WatcherSse.readBoundedLine(
                StringReader("x".repeat(100)), 10)
            throw AssertionError("expected oversized throw")
        } catch (_: IllegalStateException) {
        }
    }

    @Test fun urlForHost() {
        assertEquals(
            "http://192.168.1.5:8080/api/events",
            WatcherSse.urlFor("192.168.1.5"))
        assertEquals(
            "http://172.31.254.1:8080/api/events",
            WatcherSse.urlFor("172.31.254.1"))
        assertEquals(
            "http://[::1]:8080/api/events",
            WatcherSse.urlFor("::1"))
    }
}
