package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Param Connect transport layer: fetch + auth only.
 * Contract (Paramesh, 2026-12-30):
 *   POST /api/mycar/register {dongle_id, watcher_secret}
 *   POST /api/mycar/token {dongle_id, watcher_secret, scope:"read"}
 *     -> {access_token, expires_in}
 *   GET /api/mycar/phone-status Authorization: Bearer <JWT>
 *     (no X-Dongle-Id / X-Watcher-Secret headers)
 * Secret only in POST bodies; JWT cached in the store until
 * near expiry, refreshed once on 401. Fake credentials only —
 * public repo, no real secret/JWT in code or logs.
 */
class ParamConnectTransportTest {

    private val secret = "fake-watcher-secret-0123456789"
    private val dongle = "abc123dongle"
    private val pairing = PhoneKeyRelay.Pairing(dongle, secret)
    private val jwt1 = "fake-jwt-one-0123456789abcdef"
    private val jwt2 = "fake-jwt-two-0123456789abcdef"

    private class FakeStore : PhoneKeyRelayPairingStore {
        var stored: PhoneKeyRelay.Pairing? = null
        var registeredDongle: String? = null
        var token: PhoneKeyRelay.CachedAccessToken? = null
        var tokenDongle: String? = null
        override fun pairing() = stored
        override fun save(
            pairing: PhoneKeyRelay.Pairing
        ): Boolean {
            if (stored != pairing) {
                registeredDongle = null
                token = null
                tokenDongle = null
            }
            stored = pairing
            return true
        }
        override fun isRegistered(
            pairing: PhoneKeyRelay.Pairing
        ) = registeredDongle == pairing.dongleId
        override fun markRegistered(
            pairing: PhoneKeyRelay.Pairing
        ): Boolean {
            if (stored != pairing) return false
            registeredDongle = pairing.dongleId
            return true
        }
        override fun cachedToken(
            pairing: PhoneKeyRelay.Pairing
        ) = token.takeIf { tokenDongle == pairing.dongleId }
        override fun saveToken(
            pairing: PhoneKeyRelay.Pairing,
            token: PhoneKeyRelay.AccessToken,
            refreshAtWallMs: Long
        ): Boolean {
            if (stored != pairing) return false
            this.token = PhoneKeyRelay.CachedAccessToken(
                token.value, refreshAtWallMs
            )
            tokenDongle = pairing.dongleId
            return true
        }
        override fun clearToken() {
            token = null
            tokenDongle = null
        }
    }

    private class FakeHttp :
        ParamConnectHttpTransport.HttpExecutor {
        val requests =
            mutableListOf<ParamConnectHttpTransport.Request>()
        val responses =
            ArrayDeque<ParamConnectHttpTransport.Response>()
        override fun execute(
            request: ParamConnectHttpTransport.Request
        ): ParamConnectHttpTransport.Response {
            requests.add(request)
            if (responses.isEmpty()) {
                fail("unexpected request: $request")
            }
            return responses.removeFirst()
        }
        fun enqueue(code: Int, body: String = "") {
            responses.add(
                ParamConnectHttpTransport.Response(code, body)
            )
        }
        fun urls() = requests.map { "${it.method} ${it.url}" }
    }

    private class Harness {
        val store = FakeStore()
        val http = FakeHttp()
        var wallNow = 1_700_000_000_000L
        val transport = ParamConnectHttpTransport(
            store = store,
            wallNowMs = { wallNow },
            http = http
        )
    }

    private fun tokenBody(jwt: String, expiresIn: Long) =
        """{"access_token":"$jwt","expires_in":$expiresIn}"""

    private fun assertNoSecretInHeadersOrUrl(
        http: FakeHttp
    ) {
        for (r in http.requests) {
            assertFalse(r.url.contains(secret))
            assertFalse(
                r.headers.keys.any {
                    it.equals("X-Watcher-Secret", true) ||
                        it.equals("X-Dongle-Id", true)
                }
            )
            assertFalse(
                r.headers.values.any { it.contains(secret) }
            )
            assertFalse(r.toString().contains(secret))
            assertFalse(r.toString().contains(jwt1))
            assertFalse(r.toString().contains(jwt2))
        }
    }

    @Test fun registerTokenThenBearerStatusContract() {
        val h = Harness()
        h.store.stored = pairing
        h.http.enqueue(201, """{"ok":true}""") // register
        h.http.enqueue(200, tokenBody(jwt1, 3600)) // token
        h.http.enqueue(200, """{"reading":null}""") // status
        val body = h.transport.fetchPhoneStatus(pairing)
        assertEquals("""{"reading":null}""", body)
        assertEquals(
            listOf(
                "POST https://bogala.in/api/mycar/register",
                "POST https://bogala.in/api/mycar/token",
                "GET https://bogala.in/api/mycar/phone-status"
            ),
            h.http.urls()
        )
        val register = JSONObject(h.http.requests[0].body!!)
        assertEquals(dongle, register.getString("dongle_id"))
        assertEquals(secret, register.getString("watcher_secret"))
        assertEquals(2, register.length())
        val token = JSONObject(h.http.requests[1].body!!)
        assertEquals(dongle, token.getString("dongle_id"))
        assertEquals(secret, token.getString("watcher_secret"))
        assertEquals("read", token.getString("scope"))
        assertEquals(3, token.length())
        val status = h.http.requests[2]
        assertEquals(
            mapOf("Authorization" to "Bearer $jwt1"),
            status.headers
        )
        assertNull(status.body)
        assertNoSecretInHeadersOrUrl(h.http)
        // Auth state cached for the next fetch event.
        assertTrue(h.store.isRegistered(pairing))
        assertEquals(jwt1, h.store.cachedToken(pairing)?.value)
    }

    @Test fun cachedJwtReusedUntilNearExpiry() {
        val h = Harness()
        h.store.stored = pairing
        h.store.registeredDongle = dongle
        h.http.enqueue(200, tokenBody(jwt1, 3600))
        h.http.enqueue(200, """{"reading":null}""")
        h.transport.fetchPhoneStatus(pairing)
        // Refresh deadline = +3600s TTL - 60s margin.
        val refreshAt = h.wallNow + 3_600_000L - 60_000L
        assertEquals(
            refreshAt,
            h.store.cachedToken(pairing)?.refreshAtWallMs
        )
        // Just before deadline: one GET, no token round-trip.
        h.wallNow = refreshAt - 1
        h.http.enqueue(200, """{"reading":null}""")
        h.transport.fetchPhoneStatus(pairing)
        assertEquals(3, h.http.requests.size)
        assertEquals("GET", h.http.requests[2].method)
        // At deadline (near expiry): refresh first, then GET.
        h.wallNow = refreshAt
        h.http.enqueue(200, tokenBody(jwt2, 3600))
        h.http.enqueue(200, """{"reading":null}""")
        h.transport.fetchPhoneStatus(pairing)
        assertEquals(
            listOf(
                "POST https://bogala.in/api/mycar/token",
                "GET https://bogala.in/api/mycar/phone-status"
            ),
            h.http.urls().takeLast(2)
        )
        assertEquals(
            "Bearer $jwt2",
            h.http.requests.last().headers["Authorization"]
        )
        assertNoSecretInHeadersOrUrl(h.http)
    }

    @Test fun status401RefreshesJwtOnceAndRetries() {
        val h = Harness()
        h.store.stored = pairing
        h.store.registeredDongle = dongle
        h.http.enqueue(200, tokenBody(jwt1, 3600))
        h.http.enqueue(401) // status: JWT rejected
        h.http.enqueue(200, tokenBody(jwt2, 3600))
        h.http.enqueue(200, """{"reading":null}""")
        val body = h.transport.fetchPhoneStatus(pairing)
        assertEquals("""{"reading":null}""", body)
        assertEquals(
            listOf(
                "POST https://bogala.in/api/mycar/token",
                "GET https://bogala.in/api/mycar/phone-status",
                "POST https://bogala.in/api/mycar/token",
                "GET https://bogala.in/api/mycar/phone-status"
            ),
            h.http.urls()
        )
        assertEquals(jwt2, h.store.cachedToken(pairing)?.value)
    }

    @Test fun second401PropagatesWithoutLoop() {
        val h = Harness()
        h.store.stored = pairing
        h.store.registeredDongle = dongle
        h.http.enqueue(200, tokenBody(jwt1, 3600))
        h.http.enqueue(401)
        h.http.enqueue(200, tokenBody(jwt2, 3600))
        h.http.enqueue(401)
        try {
            h.transport.fetchPhoneStatus(pairing)
            fail("expected FetchException")
        } catch (e: PhoneKeyRelay.FetchException) {
            assertEquals(401, e.httpCode)
            assertFalse(e.message!!.contains(secret))
            assertFalse(e.message!!.contains(jwt1))
            assertFalse(e.message!!.contains(jwt2))
        }
        // Exactly one refresh + one retry, never a loop.
        assertEquals(4, h.http.requests.size)
        // Rejected retry JWT cleared, not cached.
        assertNull(h.store.cachedToken(pairing))
    }

    @Test fun tokenUnknownRegistrationReregistersOnce() {
        val h = Harness()
        h.store.stored = pairing
        h.store.registeredDongle = dongle
        h.http.enqueue(404) // token: registration unknown
        h.http.enqueue(200, """{"ok":true}""") // re-register
        h.http.enqueue(200, tokenBody(jwt1, 3600))
        h.http.enqueue(200, """{"reading":null}""")
        h.transport.fetchPhoneStatus(pairing)
        assertEquals(
            listOf(
                "POST https://bogala.in/api/mycar/token",
                "POST https://bogala.in/api/mycar/register",
                "POST https://bogala.in/api/mycar/token",
                "GET https://bogala.in/api/mycar/phone-status"
            ),
            h.http.urls()
        )
    }

    @Test fun pending403DoesNotReregisterOrLoop() {
        val h = Harness()
        h.store.stored = pairing
        h.store.registeredDongle = dongle
        h.http.enqueue(403) // token: device pending approval
        try {
            h.transport.fetchPhoneStatus(pairing)
            fail("expected FetchException")
        } catch (e: PhoneKeyRelay.FetchException) {
            assertEquals(403, e.httpCode)
        }
        assertEquals(1, h.http.requests.size)
    }

    @Test fun registerNoOpsWhenRegisteredAnd409IsOk() {
        val h = Harness()
        h.store.stored = pairing
        h.http.enqueue(409) // already registered server-side
        h.transport.register(pairing)
        assertTrue(h.store.isRegistered(pairing))
        // Second call: no traffic at all.
        h.transport.register(pairing)
        assertEquals(1, h.http.requests.size)
        assertNoSecretInHeadersOrUrl(h.http)
    }

    @Test fun pairingKeyFetchUsesWatcherBearerOnly() {
        val h = Harness()
        h.http.enqueue(
            200,
            """{"dongle_id":"$dongle","watcher_secret":"$secret"}"""
        )
        val body = h.transport.fetchPairingKey(
            "192.168.1.14", "fake-watcher-token-0123456789"
        )
        assertTrue(body.contains(dongle))
        val r = h.http.requests.single()
        assertEquals(
            "GET http://192.168.1.14:8080/api/pairing-key",
            "${r.method} ${r.url}"
        )
        assertEquals(
            "Bearer fake-watcher-token-0123456789",
            r.headers["Authorization"]
        )
        assertNull(r.body)
    }

    @Test fun pairingKeyRefusesPublicHost() {
        // Defense in depth: even if a future caller forgets the
        // business-layer gate, the watcher bearer must never be
        // sent to a non-LAN host.
        val h = Harness()
        try {
            h.transport.fetchPairingKey(
                "8.8.8.8", "fake-watcher-token-0123456789"
            )
            fail("expected FetchException")
        } catch (e: PhoneKeyRelay.FetchException) {
            assertFalse(
                e.message!!.contains("fake-watcher-token")
            )
        }
        assertEquals(0, h.http.requests.size)
    }

    @Test fun tokenParsingAndRefreshMargin() {
        val parse: (String) -> PhoneKeyRelay.AccessToken? =
            { ParamConnectHttpTransport.parseAccessToken(it) }
        assertEquals(jwt1, parse(tokenBody(jwt1, 3600))?.value)
        assertEquals(
            3600L, parse(tokenBody(jwt1, 3600))?.expiresInSeconds
        )
        // Numeric-string TTL tolerated; missing TTL = no cache.
        assertEquals(
            60L,
            parse(
                """{"access_token":"$jwt1","expires_in":"60"}"""
            )?.expiresInSeconds
        )
        assertEquals(
            0L,
            parse("""{"access_token":"$jwt1"}""")
                ?.expiresInSeconds
        )
        // Bad tokens refused, never guessed.
        assertNull(parse("not json"))
        assertNull(parse("""{"expires_in":3600}"""))
        assertNull(
            parse("""{"access_token":123,"expires_in":3600}""")
        )
        assertNull(
            parse(
                """{"access_token":"has space in jwt value",""" +
                    """"expires_in":3600}"""
            )
        )
        assertNull(
            parse("""{"access_token":"short","expires_in":3600}""")
        )
        val refresh: (Long, Long) -> Long? =
            { now, ttl ->
                ParamConnectHttpTransport.refreshAtWallMs(now, ttl)
            }
        assertNull(refresh(1_000L, 0L))
        assertNull(refresh(1_000L, -5L))
        // 60s TTL: margin = 10% = 6s.
        assertEquals(1_000L + 54_000L, refresh(1_000L, 60L))
        // 3600s TTL: margin capped at 60s.
        assertEquals(
            1_000L + 3_540_000L, refresh(1_000L, 3600L)
        )
        // Absurd TTL clamped to 7 days, no overflow.
        assertEquals(
            1_000L + 7L * 86_400_000L - 60_000L,
            refresh(1_000L, Long.MAX_VALUE)
        )
    }

    @Test fun unrecognizedTokenPayloadFailsClean() {
        val h = Harness()
        h.store.stored = pairing
        h.store.registeredDongle = dongle
        h.http.enqueue(200, """{"nope":true}""")
        try {
            h.transport.fetchPhoneStatus(pairing)
            fail("expected FetchException")
        } catch (e: PhoneKeyRelay.FetchException) {
            assertFalse(e.message!!.contains(secret))
        }
        assertEquals(1, h.http.requests.size)
        assertNull(h.store.cachedToken(pairing))
    }

    @Test fun cancelledGateStopsBeforeAnyRequest() {
        val h = Harness()
        h.store.stored = pairing
        try {
            h.transport.fetchPhoneStatus(pairing) { false }
            fail("expected cancellation")
        } catch (e: PhoneKeyRelay.FetchException) {
            assertEquals(-1, e.httpCode)
        }
        assertEquals(0, h.http.requests.size)
    }

    @Test fun cancelledMidChainSendsNoFurtherSecret() {
        val h = Harness()
        h.store.stored = pairing
        h.store.registeredDongle = dongle
        h.http.enqueue(401) // token rejected
        var calls = 0
        try {
            // Allow token POST, cancel before re-register.
            h.transport.fetchPhoneStatus(pairing) { ++calls <= 1 }
            fail("expected cancellation")
        } catch (e: PhoneKeyRelay.FetchException) {
            assertEquals(-1, e.httpCode)
        }
        assertEquals(1, h.http.requests.size)
    }

    @Test fun crlfBearerDroppedNotSent() {
        val h = Harness()
        h.http.enqueue(200, "{}")
        h.transport.fetchPairingKey(
            "192.168.1.14", "bad\r\nInjected: x"
        )
        assertTrue(h.http.requests[0].headers.isEmpty())
    }
}
