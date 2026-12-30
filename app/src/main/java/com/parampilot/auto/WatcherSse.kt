package com.parampilot.auto

import java.io.Reader

/**
 * Watcher SSE push (Paramesh, 2026-12-30): BSM + lane indicator
 * must be immediate, not 2-3 s poll delay. The comma watcher
 * serves `GET http://<comma-ip>:8080/api/events`
 * (text/event-stream): an initial full snapshot, then a full
 * snapshot event whenever indicator/blindspot/lead changes,
 * heartbeat comments every 15 s. Payload contract is identical
 * to `/api`, so events apply through the exact poll path.
 *
 * No polling anywhere (Paramesh, 2026-12-30): the watcher
 * also pushes a full snapshot refresh every 10 s on the same
 * stream (speed limit/body/accel), and reconnect/health is
 * the only retry. SSE runs whenever the 8080 decision allows
 * the learned LAN host (Local/Bluetooth speed limit stays
 * ungated; driving/body apply stays Bogala-gated in the
 * shared apply path) — same private-host/token rules.
 */
object WatcherSse {

    const val PATH = "/api/events"

    /** Heartbeat is 15 s; 25 s read timeout = dead stream. */
    const val READ_TIMEOUT_MS = 25_000
    const val CONNECT_TIMEOUT_MS = 2_000

    /** One event payload cap, same bound as a poll response. */
    const val MAX_EVENT_BYTES = 256 * 1024

    fun urlFor(host: String): String =
        if (host.contains(':')) {
            "http://[$host]:${WatcherSpeedLimit.PORT}$PATH"
        } else {
            "http://$host:${WatcherSpeedLimit.PORT}$PATH"
        }

    /** Event stream whenever 8080 is allowed; Bogala gate
     *  still applies to driving/body at apply time. */
    fun eligible(
        decision: WatcherSpeedLimit.Decision
    ): Boolean =
        decision.endpoint == WatcherSpeedLimit.Endpoint.COMMA_8080

    /** Reconnect backoff: 1 s doubling to 30 s cap. */
    fun backoffMs(failureStreak: Int): Long =
        minOf(1_000L shl minOf(maxOf(failureStreak - 1, 0), 5),
            30_000L)

    /**
     * Incremental SSE line parser (pure, unit-tested). Feed raw
     * lines; returns the joined `data:` payload on the blank
     * line that ends an event, else null. Comments (`: hb`),
     * `event:`/`id:`/`retry:` lines are ignored. An event over
     * [MAX_EVENT_BYTES] is dropped whole, never truncated into
     * a half-JSON apply.
     */
    class Parser {
        private val data = StringBuilder()
        private var oversized = false

        fun feed(line: String): String? {
            if (line.isEmpty()) {
                val payload = if (oversized || data.isEmpty()) {
                    null
                } else {
                    data.toString()
                }
                data.setLength(0)
                oversized = false
                return payload
            }
            if (line.startsWith(":")) return null // heartbeat
            if (!line.startsWith("data:")) return null
            if (oversized) return null
            var start = 5
            if (line.length > 5 && line[5] == ' ') start = 6
            val chunkLen = line.length - start
            val sep = if (data.isEmpty()) 0 else 1
            if (data.length + sep + chunkLen > MAX_EVENT_BYTES) {
                oversized = true
                data.setLength(0)
                return null
            }
            if (sep == 1) data.append('\n')
            data.append(line, start, line.length)
            return null
        }
    }
    /**
     * Read one line with a hard cap: null on EOF with no data,
     * throws past [maxChars] without buffering the rest.
     */
    fun readBoundedLine(reader: Reader, maxChars: Int): String? {
        val sb = StringBuilder(256)
        while (true) {
            val c = reader.read()
            if (c < 0) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (c == '\n'.code) {
                if (sb.isNotEmpty() &&
                    sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(c.toChar())
            if (sb.length > maxChars) {
                throw IllegalStateException("oversized sse line")
            }
        }
    }
}
