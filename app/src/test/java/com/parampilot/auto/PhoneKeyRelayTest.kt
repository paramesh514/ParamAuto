package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phone key relay: pairing parse/store guards, relay status
 * unwrap, and the event client's dedupe/backoff/drop rules.
 * The secret must never appear in a journal line or toString.
 */
class PhoneKeyRelayTest {

    private val secret = "watcher-secret-0123456789abcdef"
    private val dongle = "abc123dongle"

    // ---- parsePairing ----

    @Test fun parsesPairingSpellingsAndWrapper() {
        val a = PhoneKeyRelay.parsePairing(
            """{"dongle_id":"$dongle","watcher_secret":"$secret"}"""
        )!!
        assertEquals(dongle, a.dongleId)
        assertEquals(secret, a.secret)
        val b = PhoneKeyRelay.parsePairing(
            """{"pairing":{"dongleId":"$dongle","key":"$secret"}}"""
        )!!
        assertEquals(a, b)
        val c = PhoneKeyRelay.parsePairing(
            """{"dongle":"$dongle","pairing_key":"$secret"}"""
        )!!
        assertEquals(a, c)
    }

    @Test fun rejectsBadPairingPayloads() {
        assertNull(PhoneKeyRelay.parsePairing("not json"))
        assertNull(PhoneKeyRelay.parsePairing("{}"))
        // Short/trivial secret, whitespace secret, bad dongle.
        assertNull(
            PhoneKeyRelay.parsePairing(
                """{"dongle_id":"$dongle","secret":"short"}"""
            )
        )
        assertNull(
            PhoneKeyRelay.parsePairing(
                """{"dongle_id":"$dongle","secret":"has space in it ok"}"""
            )
        )
        assertNull(
            PhoneKeyRelay.parsePairing(
                """{"dongle_id":"bad dongle!","secret":"$secret"}"""
            )
        )
        assertNull(
            PhoneKeyRelay.parsePairing(
                """{"dongle_id":null,"secret":"$secret"}"""
            )
        )
    }

    @Test fun pairingToStringRedactsSecret() {
        val p = PhoneKeyRelay.Pairing(dongle, secret)
        assertFalse(p.toString().contains(secret))
        assertFalse(p.toString().contains(dongle))
    }

    // ---- unwrapStatus ----

    private val statusJson =
        """{"driving_at":"2026-12-30T00:00:00Z",""" +
            """"indicator_left":true,"body_frame":"000000000000"}"""

    @Test fun unwrapsTopLevelAndWrappedStatus() {
        assertNotNull(PhoneKeyRelay.unwrapStatus(statusJson, dongle))
        val wrapped = """{"ok":true,"status":$statusJson}"""
        val inner = PhoneKeyRelay.unwrapStatus(wrapped, dongle)!!
        assertNotNull(WatcherSpeedLimit.parseDriving(inner))
        assertNotNull(WatcherBodyState.parse(inner))
    }

    @Test fun unwrapRejectsWrongDongleAndFieldless() {
        val wrong =
            """{"dongle_id":"otherdongle1","status":$statusJson}"""
        assertNull(PhoneKeyRelay.unwrapStatus(wrong, dongle))
        val wrongInner =
            """{"status":{"dongle_id":"otherdongle1",""" +
                """"driving_at":"2026-12-30T00:00:00Z"}}"""
        assertNull(PhoneKeyRelay.unwrapStatus(wrongInner, dongle))
        val right =
            """{"dongle_id":"$dongle","status":$statusJson}"""
        assertNotNull(PhoneKeyRelay.unwrapStatus(right, dongle))
        assertNull(
            PhoneKeyRelay.unwrapStatus("""{"ok":true}""", dongle)
        )
        assertNull(PhoneKeyRelay.unwrapStatus("nope", dongle))
    }

    // ---- client harness ----

    private class FakeStore : PhoneKeyRelayPairingStore {
        var stored: PhoneKeyRelay.Pairing? = null
        var saves = 0
        override fun pairing() = stored
        override fun save(pairing: PhoneKeyRelay.Pairing): Boolean {
            stored = pairing
            saves++
            return true
        }
    }

    private class Harness(
        var bogalaOn: Boolean = true,
        var noComma: Boolean = false
    ) {
        val store = FakeStore()
        val journal = mutableListOf<String>()
        val applied = mutableListOf<String>()
        var now = 1_000_000L
        var pairingFetches = 0
        var phoneFetches = 0
        var pairingBody =
            """{"dongle_id":"abc123dongle",""" +
                """"watcher_secret":"watcher-secret-0123456789abcdef"}"""
        var phoneBody: String? = null
        var pairingError: Exception? = null
        var phoneError: Exception? = null
        var onFetchPairing: (() -> Unit)? = null
        var onFetchPhone: (() -> Unit)? = null
        lateinit var client: PhoneKeyRelayClient

        fun build(): PhoneKeyRelayClient {
            client = PhoneKeyRelayClient(
                snapshot = {
                    PhoneKeyRelayClient.Snapshot(bogalaOn, noComma)
                },
                store = store,
                applyStatus = { applied.add(it) },
                journal = { journal.add(it) },
                fetchPairing = { _, _ ->
                    pairingFetches++
                    onFetchPairing?.invoke()
                    pairingError?.let { throw it }
                    pairingBody
                },
                fetchPhoneStatus = { pairing ->
                    phoneFetches++
                    onFetchPhone?.invoke()
                    phoneError?.let { throw it }
                    phoneBody
                        ?: """{"dongle_id":"${pairing.dongleId}",""" +
                            """"driving_at":"2026-12-30T00:00:00Z",""" +
                            """"indicator_left":false}"""
                },
                launch = { it() },
                nowMs = { now }
            )
            client.start()
            return client
        }

        fun assertSecretNeverJournaled() {
            assertTrue(
                journal.none {
                    it.contains("watcher-secret") ||
                        it.contains("abc123dongle")
                }
            )
        }
    }

    @Test fun pairingFetchedOncePerHostRefetchedOnHostChange() {
        val h = Harness()
        val c = h.build()
        c.onWatcherConnected("192.168.1.14")
        c.onWatcherConnected("192.168.1.14")
        c.onWake("again")
        assertEquals(1, h.pairingFetches)
        assertEquals(1, h.store.saves)
        assertEquals("abc123dongle", h.store.stored?.dongleId)
        // DHCP move / different comma: verify once at new host.
        c.onWatcherConnected("192.168.1.20")
        assertEquals(2, h.pairingFetches)
        // Same pairing re-verified: no redundant save.
        assertEquals(1, h.store.saves)
        h.assertSecretNeverJournaled()
    }

    @Test fun noTrafficWhenBogalaOffOrNoComma() {
        val off = Harness(bogalaOn = false)
        val c1 = off.build()
        off.store.stored =
            PhoneKeyRelay.Pairing(dongle, secret)
        c1.onWatcherConnected("192.168.1.14")
        c1.onWatcherDisconnected("gone")
        c1.onWake("start")
        assertEquals(0, off.pairingFetches)
        assertEquals(0, off.phoneFetches)

        val noComma = Harness(noComma = true)
        val c2 = noComma.build()
        noComma.store.stored =
            PhoneKeyRelay.Pairing(dongle, secret)
        c2.onWatcherConnected("192.168.1.14")
        c2.onWatcherDisconnected("gone")
        c2.onWake("start")
        assertEquals(0, noComma.pairingFetches)
        assertEquals(0, noComma.phoneFetches)
    }

    @Test fun publicHostNeverPairingFetched() {
        val h = Harness()
        val c = h.build()
        c.onWatcherConnected("8.8.8.8")
        c.onWatcherConnected("bogala.in")
        assertEquals(0, h.pairingFetches)
    }

    @Test fun phoneStatusOncePerEpisodeWakeRefreshRateLimited() {
        val h = Harness()
        val c = h.build()
        h.store.stored = PhoneKeyRelay.Pairing(dongle, secret)
        c.onWatcherDisconnected("8080 failed")
        c.onWatcherDisconnected("8080 failed")
        c.onWatcherDisconnected("still failed")
        assertEquals(1, h.phoneFetches)
        assertEquals(1, h.applied.size)
        // Wake spam inside the min interval: no fetch.
        c.onWake("network")
        assertEquals(1, h.phoneFetches)
        // Wake after the interval: one refresh.
        h.now += PhoneKeyRelayClient.MIN_PHONE_INTERVAL_MS + 1
        c.onWake("network")
        assertEquals(2, h.phoneFetches)
        // Reconnect re-arms the episode.
        c.onWatcherConnected("192.168.1.14")
        h.now += PhoneKeyRelayClient.MIN_PHONE_INTERVAL_MS + 1
        c.onWatcherDisconnected("gone again")
        assertEquals(3, h.phoneFetches)
        h.assertSecretNeverJournaled()
    }

    @Test fun noPairingNoCloudFetch() {
        val h = Harness()
        val c = h.build()
        c.onWatcherDisconnected("gone")
        c.onWake("start")
        assertEquals(0, h.phoneFetches)
        assertTrue(h.journal.any { it.contains("no stored pairing") })
    }

    @Test fun bogalaOffMidFlightDropsRelayResult() {
        val h = Harness()
        val c = h.build()
        h.store.stored = PhoneKeyRelay.Pairing(dongle, secret)
        h.onFetchPhone = {
            h.bogalaOn = false
            c.onBogalaOff()
        }
        c.onWatcherDisconnected("gone")
        assertEquals(1, h.phoneFetches)
        assertTrue(h.applied.isEmpty())
    }

    @Test fun reconnectMidFlightDropsRelayResult() {
        val h = Harness()
        val c = h.build()
        h.store.stored = PhoneKeyRelay.Pairing(dongle, secret)
        h.onFetchPhone = { c.onWatcherConnected("192.168.1.14") }
        c.onWatcherDisconnected("gone")
        assertTrue(h.applied.isEmpty())
        assertTrue(
            h.journal.any { it.contains("8080 wins") }
        )
    }

    @Test fun authRejectionStopsRetryUntilRepaired() {
        val h = Harness()
        val c = h.build()
        h.store.stored = PhoneKeyRelay.Pairing(dongle, secret)
        h.phoneError =
            PhoneKeyRelayClient.FetchException("HTTP 401", 401)
        c.onWatcherDisconnected("gone")
        assertEquals(1, h.phoneFetches)
        h.now += 3_600_000L
        c.onWake("later")
        assertEquals(1, h.phoneFetches)
        // Re-pairing (watcher connection) clears the rejection;
        // the next disconnect may relay again.
        h.phoneError = null
        c.onWatcherConnected("192.168.1.14")
        h.now += PhoneKeyRelayClient.MIN_PHONE_INTERVAL_MS + 1
        c.onWatcherDisconnected("gone again")
        assertEquals(2, h.phoneFetches)
        assertEquals(1, h.applied.size)
        h.assertSecretNeverJournaled()
    }

    @Test fun pairingFailureBacksOff() {
        val h = Harness()
        val c = h.build()
        h.pairingError =
            PhoneKeyRelayClient.FetchException("HTTP 404", 404)
        c.onWatcherConnected("192.168.1.14")
        c.onWatcherConnected("192.168.1.14")
        assertEquals(1, h.pairingFetches)
        h.now += 61_000L
        h.pairingError = null
        c.onWatcherConnected("192.168.1.14")
        assertEquals(2, h.pairingFetches)
        assertNotNull(h.store.stored)
    }

    @Test fun phoneFailureBacksOffWakeRetriesAfter() {
        val h = Harness()
        val c = h.build()
        h.store.stored = PhoneKeyRelay.Pairing(dongle, secret)
        h.phoneError =
            PhoneKeyRelayClient.FetchException("HTTP 503", 503)
        c.onWatcherDisconnected("gone")
        h.now += PhoneKeyRelayClient.MIN_PHONE_INTERVAL_MS + 1
        c.onWake("too soon")
        assertEquals(1, h.phoneFetches)
        h.now += 61_000L
        h.phoneError = null
        c.onWake("later")
        assertEquals(2, h.phoneFetches)
        assertEquals(1, h.applied.size)
    }

    @Test fun exactContractShapesAndEmptyReading() {
        // Watcher pairing-key + bogala phone-status contracts.
        val pairing = PhoneKeyRelay.parsePairing(
            "{\"dongle_id\":\"eac975435989ec34\"," +
                "\"watcher_secret\":\"$secret\"}"
        )!!
        assertEquals("eac975435989ec34", pairing.dongleId)
        val body = "{\"reading\":$statusJson," +
            "\"served_from\":\"postgres\",\"age_seconds\":5}"
        val inner = PhoneKeyRelay.unwrapStatus(
            body, "eac975435989ec34"
        )!!
        assertNotNull(WatcherSpeedLimit.parseDriving(inner))
        assertTrue(
            PhoneKeyRelay.isEmptyStatus(
                "{\"reading\":null,\"served_from\":\"none\"}"
            )
        )
        assertFalse(PhoneKeyRelay.isEmptyStatus(body))
    }

    @Test fun pending403RetriesAfterBackoff() {
        val h = Harness()
        val c = h.build()
        h.store.stored = PhoneKeyRelay.Pairing(dongle, secret)
        h.phoneError =
            PhoneKeyRelayClient.FetchException("HTTP 403", 403)
        c.onWatcherDisconnected("gone")
        assertEquals(1, h.phoneFetches)
        // Approved while away: a later wake retries and applies.
        h.phoneError = null
        h.now += 61_000L
        c.onWake("later")
        assertEquals(2, h.phoneFetches)
        assertEquals(1, h.applied.size)
    }

    @Test fun emptyReadingIsNotFailure() {
        val h = Harness()
        val c = h.build()
        h.store.stored = PhoneKeyRelay.Pairing(dongle, secret)
        h.phoneBody = "{\"reading\":null}"
        c.onWatcherDisconnected("gone")
        assertEquals(1, h.phoneFetches)
        // Snapshot clear signal for previously applied state.
        assertEquals(listOf("{}"), h.applied)
        assertTrue(
            h.journal.any { it.contains("no reading") }
        )
        // No failure backoff: wake after min interval refetches.
        h.now += PhoneKeyRelayClient.MIN_PHONE_INTERVAL_MS + 1
        c.onWake("later")
        assertEquals(2, h.phoneFetches)
    }

    @Test fun sameHostReconnectRepairsAfter401() {
        val h = Harness()
        val c = h.build()
        c.onWatcherConnected("192.168.1.14")
        assertEquals(1, h.pairingFetches)
        h.phoneError =
            PhoneKeyRelayClient.FetchException("HTTP 401", 401)
        h.now += PhoneKeyRelayClient.MIN_PHONE_INTERVAL_MS + 1
        c.onWatcherDisconnected("gone")
        assertEquals(1, h.phoneFetches)
        // Back home, same IP: must re-fetch pairing-key.
        h.phoneError = null
        c.onWatcherConnected("192.168.1.14")
        assertEquals(2, h.pairingFetches)
        h.now += PhoneKeyRelayClient.MIN_PHONE_INTERVAL_MS + 1
        c.onWatcherDisconnected("gone again")
        assertEquals(2, h.phoneFetches)
        assertEquals(1, h.applied.size)
    }

    @Test fun failureAfterBogalaOffMutatesNothing() {
        val h = Harness()
        val c = h.build()
        h.store.stored = PhoneKeyRelay.Pairing(dongle, secret)
        h.phoneError =
            PhoneKeyRelayClient.FetchException("HTTP 401", 401)
        h.onFetchPhone = {
            h.bogalaOn = false
            c.onBogalaOff()
        }
        c.onWatcherDisconnected("gone")
        assertEquals(1, h.phoneFetches)
        // Stale 401 must not auth-reject: toggle back on, wake,
        // relay works without re-pairing.
        h.onFetchPhone = null
        h.phoneError = null
        h.bogalaOn = true
        h.now += PhoneKeyRelayClient.MIN_PHONE_INTERVAL_MS + 1
        c.onWake("toggle on")
        assertEquals(2, h.phoneFetches)
        assertEquals(1, h.applied.size)
    }

    @Test fun reconnectDuringPhoneFetchPairsAfter() {
        // Queued launch: events interleave with in-flight work.
        val store = FakeStore()
        store.stored = PhoneKeyRelay.Pairing(dongle, secret)
        val queue = ArrayDeque<() -> Unit>()
        var pairingFetches = 0
        var phoneFetches = 0
        val applied = mutableListOf<String>()
        val client = PhoneKeyRelayClient(
            snapshot = {
                PhoneKeyRelayClient.Snapshot(true, false)
            },
            store = store,
            applyStatus = { applied.add(it) },
            journal = {},
            fetchPairing = { _, _ ->
                pairingFetches++
                "{\"dongle_id\":\"$dongle\"," +
                    "\"watcher_secret\":\"$secret\"}"
            },
            fetchPhoneStatus = {
                phoneFetches++
                "{\"reading\":$statusJson}"
            },
            launch = { queue.add(it) },
            nowMs = { 1_000_000L }
        )
        client.start()
        client.onWatcherDisconnected("gone")
        assertEquals(1, queue.size)
        // Reconnect while relay fetch is queued/in flight.
        client.onWatcherConnected("192.168.1.14")
        while (queue.isNotEmpty()) queue.removeFirst()()
        assertEquals(1, phoneFetches)
        assertEquals(1, pairingFetches)
        // Relay result dropped (8080 wins), pairing stored.
        assertTrue(applied.isEmpty())
    }

    @Test fun negativeClockStillAttempts() {
        val h = Harness()
        h.now = -5_000_000L
        val c = h.build()
        c.onWatcherConnected("192.168.1.14")
        assertEquals(1, h.pairingFetches)
    }

    @Test fun malformedDongleInStatusRejected() {
        val bad = "{\"dongle_id\":\"bad dongle!\"," +
            "\"reading\":$statusJson}"
        assertNull(PhoneKeyRelay.unwrapStatus(bad, dongle))
        assertFalse(
            PhoneKeyRelay.isEmptyStatus(
                "{\"dongle_id\":\"otherdongle1\"," +
                    "\"reading\":null}",
                dongle
            )
        )
        // Non-ASCII secret refused.
        assertNull(
            PhoneKeyRelay.parsePairing(
                "{\"dongle_id\":\"$dongle\"," +
                    "\"watcher_secret\":\"sécret-0123456789\"}"
            )
        )
    }

    @Test fun stopDropsInFlightAndBlocksEvents() {
        val h = Harness()
        val c = h.build()
        h.store.stored = PhoneKeyRelay.Pairing(dongle, secret)
        h.onFetchPhone = { c.stop() }
        c.onWatcherDisconnected("gone")
        assertTrue(h.applied.isEmpty())
        h.onFetchPhone = null
        h.now += 3_600_000L
        c.onWake("after stop")
        assertEquals(1, h.phoneFetches)
    }

    @Test fun conflictingDongleKeysRejected() {
        val conflict = "{\"dongle_id\":\"$dongle\"," +
            "\"dongleId\":\"otherdongle1\"," +
            "\"reading\":$statusJson}"
        assertNull(PhoneKeyRelay.unwrapStatus(conflict, dongle))
    }

    @Test fun bogalaToggleOffOnClearsBackoff() {
        val h = Harness()
        val c = h.build()
        h.store.stored = PhoneKeyRelay.Pairing(dongle, secret)
        h.phoneError =
            PhoneKeyRelayClient.FetchException("HTTP 503", 503)
        c.onWatcherDisconnected("gone")
        assertEquals(1, h.phoneFetches)
        // Toggle OFF then ON inside backoff+rate-limit: the
        // explicit user action refetches immediately.
        h.phoneError = null
        h.bogalaOn = false
        c.onBogalaOff()
        h.bogalaOn = true
        c.onWake("toggle on")
        assertEquals(2, h.phoneFetches)
        assertEquals(1, h.applied.size)
    }

    @Test fun toggleOffOnDuringInFlightPhoneFetchRefetches() {
        val store = FakeStore()
        store.stored = PhoneKeyRelay.Pairing(dongle, secret)
        val queue = ArrayDeque<() -> Unit>()
        var phoneFetches = 0
        val applied = mutableListOf<String>()
        var bogalaOn = true
        val client = PhoneKeyRelayClient(
            snapshot = {
                PhoneKeyRelayClient.Snapshot(bogalaOn, false)
            },
            store = store,
            applyStatus = { applied.add(it) },
            journal = {},
            fetchPairing = { _, _ -> "{}" },
            fetchPhoneStatus = {
                phoneFetches++
                "{\"reading\":$statusJson}"
            },
            launch = { queue.add(it) },
            nowMs = { 1_000_000L }
        )
        client.start()
        client.onWatcherDisconnected("gone")
        assertEquals(1, queue.size)
        // Toggle OFF->ON while the fetch is still in flight:
        // its result will drop as stale, so the wake must
        // queue a fresh fetch behind it, not claim its episode.
        bogalaOn = false
        client.onBogalaOff()
        bogalaOn = true
        client.onWake("toggle on")
        while (queue.isNotEmpty()) queue.removeFirst()()
        assertEquals(2, phoneFetches)
        assertEquals(1, applied.size)
    }

    @Test fun storeWipesCorruptAndKeepsTransient() {
        val prefsMap = mutableMapOf<String, Any?>(
            "dongle_id" to dongle,
            "secret_encrypted" to "ciphertext"
        )
        val prefs = fakePrefs(prefsMap)
        // Decrypts to an invalid secret: definite loss, wiped.
        val corrupt = PhoneKeyRelayStore(prefs, fakeCipher {
            "short"
        })
        assertNull(corrupt.pairing())
        assertTrue(prefsMap.isEmpty())
        // Transient Keystore error: ciphertext kept.
        prefsMap["dongle_id"] = dongle
        prefsMap["secret_encrypted"] = "ciphertext"
        val transient = PhoneKeyRelayStore(prefs, fakeCipher {
            throw RuntimeException("keystore busy")
        })
        assertNull(transient.pairing())
        assertEquals(2, prefsMap.size)
        // Valid round-trip caches.
        val ok = PhoneKeyRelayStore(prefs, fakeCipher { secret })
        assertEquals(secret, ok.pairing()?.secret)
        assertEquals(secret, ok.pairing()?.secret)
    }

    private fun fakeCipher(
        decrypt: (String) -> String
    ): AthenaNavStore.SecretCipher =
        object : AthenaNavStore.SecretCipher {
            override fun encrypt(plain: String) = "enc:$plain"
            override fun decrypt(stored: String) = decrypt(stored)
        }

    private fun fakePrefs(
        map: MutableMap<String, Any?>
    ): android.content.SharedPreferences {
        val chainingEditor =
            java.lang.reflect.Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(
                    android.content.SharedPreferences.Editor::class.java
                )
            ) { proxy, method, args ->
                when (method.name) {
                    "putString" ->
                        map[args[0] as String] = args[1]
                    "remove" -> map.remove(args[0] as String)
                    "clear" -> map.clear()
                    "apply" -> return@newProxyInstance null
                    "commit" -> return@newProxyInstance true
                }
                proxy
            } as android.content.SharedPreferences.Editor
        return java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(android.content.SharedPreferences::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getString" -> map[args[0] as String] ?: args[1]
                "edit" -> chainingEditor
                "contains" -> map.containsKey(args[0] as String)
                else -> null
            }
        } as android.content.SharedPreferences
    }
}
