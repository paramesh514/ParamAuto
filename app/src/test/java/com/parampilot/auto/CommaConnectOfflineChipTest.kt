package com.parampilot.auto

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommaConnectOfflineChipTest {

    private fun athenaResult(httpCode: Int, body: String): AthenaNavClient.Result {
        val client = AthenaNavClient(
            transport = { _, _, _ -> AthenaNavClient.Response(httpCode, body) },
            clockMs = { 1_000L }
        )
        return client.getMessage("0123456789abcdef", "eyJ.test.jwt", "deviceState", 2000)
    }

    @Test fun athena404AllBodiesAreTransientWithRetryAndDongleGuidance() {
        val bodies = listOf(
            """{"error":"Device is offline"}""",
            """{"error":"not online"}""",
            "",
            "{}",
            "Not Found"
        )
        for (body in bodies) {
            val r = athenaResult(404, body)
            assertFalse("404 must not be ok for body=$body", r.ok)
            assertEquals(404, r.httpCode)
            assertFalse(r.methodNotFound)
            assertFalse(
                "404 must be transient for body=$body",
                AthenaNavSyncPolicy.isPermanentError(r.httpCode, r.methodNotFound)
            )
            assertTrue(r.userMessage.contains("offline", ignoreCase = true))
            assertTrue(r.userMessage.contains("retry", ignoreCase = true))
            assertTrue(r.userMessage.contains("dongle", ignoreCase = true))
        }
    }

    @Test fun isPermanentErrorMatrix() {
        assertTrue(AthenaNavSyncPolicy.isPermanentError(401, false))
        assertTrue(AthenaNavSyncPolicy.isPermanentError(403, false))
        assertTrue(AthenaNavSyncPolicy.isPermanentError(200, true))
        assertTrue(AthenaNavSyncPolicy.isPermanentError(null, true))
        assertFalse(AthenaNavSyncPolicy.isPermanentError(404, false))
        assertFalse(AthenaNavSyncPolicy.isPermanentError(408, false))
        assertFalse(AthenaNavSyncPolicy.isPermanentError(429, false))
        assertFalse(AthenaNavSyncPolicy.isPermanentError(500, false))
        assertFalse(AthenaNavSyncPolicy.isPermanentError(502, false))
        assertFalse(AthenaNavSyncPolicy.isPermanentError(503, false))
        assertFalse(AthenaNavSyncPolicy.isPermanentError(200, false))
        assertFalse(AthenaNavSyncPolicy.isPermanentError(null, false))
    }

    @Test fun chipPolicyHiddenOutsideCommaConnectOrWhenPresent() {
        for (mode in listOf("auto", "local", "bluetooth", "cloud", "phone_only", "none", SunnyBle.MODE)) {
            val d = CommaConnectOfflineChipPolicy.evaluate(
                connectionMode = mode,
                athenaPresent = false,
                lastContactAgeMs = 12 * 3_600_000L,
                errorReason = "permanent_http_401"
            )
            assertFalse("mode=$mode must not show CC offline chip", d.show)
        }
        val online = CommaConnectOfflineChipPolicy.evaluate(
            connectionMode = CommaClient.MODE_COMMA_CONNECT,
            athenaPresent = true,
            lastContactAgeMs = 12 * 3_600_000L,
            errorReason = "permanent_http_401"
        )
        assertFalse(online.show)
    }

    @Test fun chipPolicyWaitingWhenAgeUnknownOrOutOfRange() {
        val invalidAges = listOf(
            null,
            -1L,
            -60_000L,
            CommaConnectOfflineChipPolicy.MAX_REPORTABLE_AGE_MS + 1L
        )
        for (age in invalidAges) {
            val d = CommaConnectOfflineChipPolicy.evaluate(
                connectionMode = CommaClient.MODE_COMMA_CONNECT,
                athenaPresent = false,
                lastContactAgeMs = age,
                errorReason = "http_404"
            )
            assertTrue(d.show)
            assertEquals("Comma Connect offline · waiting", d.phoneText)
            assertEquals("CC offline", d.carText)
        }
    }

    @Test fun chipPolicyFormatsAgeUnitsMinutesHoursDays() {
        val cases = listOf(
            0L to "<1m",
            45_000L to "<1m",
            3 * 60_000L to "3m",
            59 * 60_000L to "59m",
            60 * 60_000L to "1h",
            12 * 3_600_000L to "12h",
            23 * 3_600_000L to "23h",
            24 * 3_600_000L to "1d",
            2 * 86_400_000L to "2d",
            30L * 86_400_000L to "30d"
        )
        for ((ageMs, expected) in cases) {
            val d = CommaConnectOfflineChipPolicy.evaluate(
                connectionMode = CommaClient.MODE_COMMA_CONNECT,
                athenaPresent = false,
                lastContactAgeMs = ageMs,
                errorReason = null
            )
            assertTrue(d.show)
            assertEquals("Comma Connect offline · last $expected ago", d.phoneText)
            assertEquals("CC off · $expected", d.carText)
            assertFalse(d.phoneText.contains("720m"))
        }
    }

    @Test fun chipPolicyAuthPermanentOverridesAgeAndWaiting() {
        for (reason in listOf("permanent_http_401", "permanent_http_403")) {
            val d = CommaConnectOfflineChipPolicy.evaluate(
                connectionMode = CommaClient.MODE_COMMA_CONNECT,
                athenaPresent = false,
                lastContactAgeMs = 12 * 3_600_000L,
                errorReason = reason
            )
            assertTrue(d.show)
            assertEquals("Comma Connect offline · check JWT in Settings", d.phoneText)
            assertEquals("CC check JWT", d.carText)
        }
        // Age wins over nav-unsupported: asleep comma shows how long.
        val asleepUnsupported = CommaConnectOfflineChipPolicy.evaluate(
            connectionMode = CommaClient.MODE_COMMA_CONNECT,
            athenaPresent = false,
            lastContactAgeMs = 12 * 3_600_000L,
            errorReason = "http_404",
            navMethodUnsupported = true
        )
        assertEquals(
            "Comma Connect offline · last 12h ago",
            asleepUnsupported.phoneText)
        assertEquals("CC off · 12h", asleepUnsupported.carText)
        // Age unknown + unsupported: nav N/A, not waiting forever.
        val methodNotFound = CommaConnectOfflineChipPolicy.evaluate(
            connectionMode = CommaClient.MODE_COMMA_CONNECT,
            athenaPresent = false,
            lastContactAgeMs = null,
            errorReason = "http_404",
            navMethodUnsupported = true
        )
        assertEquals(
            "Comma Connect offline · comma nav not available",
            methodNotFound.phoneText)
        assertEquals("CC nav N/A", methodNotFound.carText)
    }

    @Test fun chipPolicyCollapsedAndExpandedPreserveOfflineText() {
        val offlineText = "Comma Connect offline · last 12h ago"
        assertEquals(offlineText, CommaChipPolicy.collapsed(offlineText))
        assertEquals(
            "$offlineText · Internet ? · Stale",
            CommaChipPolicy.expanded(
                offlineText,
                CommaInternetState.State.UNKNOWN,
                gpsSharing = false,
                freshnessText = "Stale"
            )
        )
    }

    @Test fun storeLastContactRoundTripAndClearedOnCredentialChange() {
        val prefs = InMemoryPrefs()
        val cipher = object : AthenaNavStore.SecretCipher {
            override fun encrypt(plain: String): String = "enc:$plain"
            override fun decrypt(cipherText: String): String? =
                cipherText.takeIf { it.startsWith("enc:") }?.removePrefix("enc:")
        }
        val store = AthenaNavStore(prefs, cipher)

        assertEquals(0L, store.lastAthenaContactWallMs())
        store.setDongleId("0123456789abcdef")
        assertTrue(store.setJwt("jwt-one"))

        val ts = 1_766_800_000_000L
        store.setLastAthenaContactWallMs(ts)
        assertEquals(ts, store.lastAthenaContactWallMs())

        // Re-saving unchanged dongle/JWT preserves last contact.
        store.setDongleId("0123456789abcdef")
        assertTrue(store.setJwt("jwt-one"))
        assertEquals(ts, store.lastAthenaContactWallMs())

        // Changing manual dongle clears last contact.
        store.setDongleId("fedcba9876543210")
        assertEquals(0L, store.lastAthenaContactWallMs())

        // Changing JWT clears last contact.
        store.setLastAthenaContactWallMs(ts)
        assertTrue(store.setJwt("jwt-two"))
        assertEquals(0L, store.lastAthenaContactWallMs())

        // Clearing JWT clears last contact.
        store.setLastAthenaContactWallMs(ts)
        assertTrue(store.setJwt(null))
        assertEquals(0L, store.lastAthenaContactWallMs())

        // Changing effective learned dongle (no manual dongle) clears last contact.
        store.setDongleId(null)
        store.setLearnedDongleId("0123456789abcdef")
        store.setLastAthenaContactWallMs(ts)
        store.setLearnedDongleId("fedcba9876543210")
        assertEquals(0L, store.lastAthenaContactWallMs())

        // clearAll clears last contact.
        store.setLastAthenaContactWallMs(ts)
        store.clearAll()
        assertEquals(0L, store.lastAthenaContactWallMs())

        // Failed JWT encryption must not wipe existing last contact.
        val failingStore = AthenaNavStore(prefs, object : AthenaNavStore.SecretCipher {
            override fun encrypt(plain: String): String = throw IllegalStateException("keystore busy")
            override fun decrypt(cipherText: String): String? = null
        })
        failingStore.setLastAthenaContactWallMs(ts)
        assertFalse(failingStore.setJwt("jwt-three"))
        assertEquals(ts, failingStore.lastAthenaContactWallMs())
    }

    @Test fun clearAthenaContactRevokesPresenceButRetainsLastContactAge() {
        val prevMode = NavStateManager.connectionMode
        try {
            NavStateManager.connectionMode = CommaClient.MODE_COMMA_CONNECT
            NavStateManager.clearCommaContact()

            NavStateManager.noteAthenaContact()
            assertTrue(NavStateManager.athenaPresent)
            assertNotNull(NavStateManager.lastKnownAthenaContactAgeMs())

            NavStateManager.clearAthenaContact()
            assertFalse(NavStateManager.athenaPresent)
            assertNull(NavStateManager.athenaContactAgeMs())
            assertNull(NavStateManager.evaluateFreshness().band)
            assertNotNull(NavStateManager.lastKnownAthenaContactAgeMs())

            // Sanity: negative or >30d age is treated as unknown.
            assertNull(NavStateManager.lastKnownAthenaContactAgeMs(nowWallMs = 1L))
            assertNull(
                NavStateManager.lastKnownAthenaContactAgeMs(
                    nowWallMs = System.currentTimeMillis() +
                        CommaConnectOfflineChipPolicy.MAX_REPORTABLE_AGE_MS + 60_000L
                )
            )

            // Endpoint switch preserves last-contact age (same
            // comma; only credential change invalidates it).
            NavStateManager.clearCommaContact()
            assertFalse(NavStateManager.athenaPresent)
            assertNotNull(NavStateManager.lastKnownAthenaContactAgeMs())
        } finally {
            NavStateManager.clearCommaContact()
            NavStateManager.connectionMode = prevMode
        }
    }

    @Test fun credentialChangeInvalidatesNavUnsupportedBeforeAgeRead() {
        val prevMode = NavStateManager.connectionMode
        try {
            NavStateManager.connectionMode = CommaClient.MODE_COMMA_CONNECT
            NavStateManager.noteAthenaContact()
            NavStateManager.noteNavMethodUnsupported()
            assertTrue(NavStateManager.navMethodUnsupported)
            // Credential change bumps history version (store side).
            AthenaNavStore(InMemoryPrefs(), object : AthenaNavStore.SecretCipher {
                override fun encrypt(plain: String) = plain
                override fun decrypt(cipherText: String) = cipherText
            }).clearAll()
            // Poller contact lands before any UI age read: stale
            // nav-unsupported must still be dropped (review r2).
            NavStateManager.noteAthenaContact()
            assertFalse(NavStateManager.navMethodUnsupported)
        } finally {
            NavStateManager.clearNavMethodUnsupported()
            NavStateManager.clearCommaContact()
            NavStateManager.connectionMode = prevMode
        }
    }

    @Test fun credentialChangeClearsStaleAuthErrorBeforeContact() {
        val prevMode = NavStateManager.connectionMode
        try {
            NavStateManager.connectionMode = CommaClient.MODE_COMMA_CONNECT
            NavStateManager.noteAthenaError("permanent_http_401")
            assertEquals(
                "permanent_http_401", NavStateManager.lastAthenaErrorReason)
            AthenaNavStore(InMemoryPrefs(), object : AthenaNavStore.SecretCipher {
                override fun encrypt(plain: String) = plain
                override fun decrypt(cipherText: String) = cipherText
            }).clearAll()
            // Restarted poller hits 404 before contact/age read:
            // stale auth error must not block it (review r3).
            NavStateManager.noteAthenaError("http_404")
            assertEquals("http_404", NavStateManager.lastAthenaErrorReason)
        } finally {
            NavStateManager.clearCommaContact()
            NavStateManager.connectionMode = prevMode
        }
    }

    private class InMemoryPrefs : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { if (k != null) pending[k] = v?.toSet() }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
            override fun remove(k: String?) = apply { if (k != null) pending[k] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) map.clear()
                for ((k, v) in pending) if (v == null) map.remove(k) else map[k] = v
                return true
            }
            override fun apply() { commit() }
        }
    }
}
