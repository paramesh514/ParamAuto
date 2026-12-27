package com.parampilot.auto

import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** openpilot/sunnypilot Navigation (alpha) athena target
 *  (Param, 2026-12-25): policy, wire format, error mapping, store. */
class AthenaNavAlphaTest {

    // ---- NavTargetPolicy ----

    @Test fun autoPrefersFreshGalaxy() {
        assertEquals(NavTarget.GALAXY, NavTargetPolicy.resolve(
            NavTargetPreference.AUTO, galaxyFresh = true,
            athenaConfigured = true).target)
    }

    @Test fun autoFallsBackToAthenaWithoutGalaxy() {
        assertEquals(NavTarget.ATHENA, NavTargetPolicy.resolve(
            NavTargetPreference.AUTO, galaxyFresh = false,
            athenaConfigured = true).target)
    }

    @Test fun autoKeepsGalaxyFlowWhenAthenaNotSetUp() {
        assertEquals(NavTarget.GALAXY, NavTargetPolicy.resolve(
            NavTargetPreference.AUTO, galaxyFresh = false,
            athenaConfigured = false).target)
    }

    @Test fun manualAthenaWithoutSetupResolvesToNoTarget() {
        assertNull(NavTargetPolicy.resolve(
            NavTargetPreference.ATHENA, galaxyFresh = true,
            athenaConfigured = false).target)
    }

    @Test fun manualOverridesWin() {
        assertEquals(NavTarget.ATHENA, NavTargetPolicy.resolve(
            NavTargetPreference.ATHENA, galaxyFresh = true,
            athenaConfigured = true).target)
        assertEquals(NavTarget.GALAXY, NavTargetPolicy.resolve(
            NavTargetPreference.GALAXY, galaxyFresh = false,
            athenaConfigured = true).target)
    }

    @Test fun collapseNoteOnlyForMultiStop() {
        assertNull(NavTargetPolicy.collapseNote(0, null))
        val note = NavTargetPolicy.collapseNote(2, "Home")!!
        assertTrue(note.contains("final stop"))
        assertTrue(note.contains("Home"))
    }

    // ---- AthenaNavClient wire format ----

    private class FakeTransport(
        val response: AthenaNavClient.Response =
            AthenaNavClient.Response(200, """{"result":{"success":1}}"""),
        val failure: Exception? = null
    ) : AthenaNavClient.Transport {
        var url: String? = null
        var authorization: String? = null
        var body: String? = null
        override fun post(
            url: String, authorization: String, body: String
        ): AthenaNavClient.Response {
            this.url = url; this.authorization = authorization; this.body = body
            failure?.let { throw it }
            return response
        }
    }

    @Test fun setDestinationWireFormatLatLngOnly() {
        val transport = FakeTransport()
        var now = 1_000L
        val client = AthenaNavClient(transport) { now.also { now += 250 } }
        val result = client.setDestination(
            "0123456789abcdef", "jwt-secret", 33.4484, -112.0740)
        assertTrue(result.ok)
        assertEquals(250L, result.latencyMs)
        assertEquals(
            "https://athena.comma.ai/0123456789abcdef", transport.url)
        assertEquals("JWT jwt-secret", transport.authorization)
        val body = JSONObject(transport.body!!)
        assertEquals("2.0", body.getString("jsonrpc"))
        assertEquals("setNavDestination", body.getString("method"))
        val params = body.getJSONObject("params")
        assertEquals(2, params.length())
        assertEquals(33.4484, params.getDouble("latitude"), 0.0)
        assertEquals(-112.0740, params.getDouble("longitude"), 0.0)
        // Journal line: dongle suffix only, never the JWT.
        val line = result.journalLine("0123456789abcdef")
        assertTrue(line.contains("…cdef"))
        assertFalse(line.contains("jwt-secret"))
        assertFalse(line.contains("0123456789"))
    }

    @Test fun clearDestinationWireFormat() {
        val transport = FakeTransport()
        val result = AthenaNavClient(transport)
            .clearDestination("0123456789abcdef", "jwt")
        assertTrue(result.ok)
        val body = JSONObject(transport.body!!)
        assertEquals("clearNavDestination", body.getString("method"))
        assertEquals(0, body.getJSONObject("params").length())
    }

    @Test fun invalidInputsNeverHitNetwork() {
        val transport = FakeTransport()
        val client = AthenaNavClient(transport)
        assertFalse(client.setDestination(
            "bad/dongle", "jwt", 33.0, -112.0).ok)
        assertFalse(client.setDestination(
            "0123456789abcdef", " ", 33.0, -112.0).ok)
        assertFalse(client.setDestination(
            "0123456789abcdef", "jwt", 91.0, -112.0).ok)
        assertFalse(client.setDestination(
            "0123456789abcdef", "jwt", 0.0, 0.0).ok)
        assertNull(transport.url)
    }

    // ---- Error mapping ----

    private fun resultFor(code: Int, body: String) =
        AthenaNavClient(FakeTransport(AthenaNavClient.Response(code, body)))
            .setDestination("0123456789abcdef", "jwt", 33.0, -112.0)

    @Test fun authErrorsNameJwtFix() {
        for (code in listOf(401, 403)) {
            val r = resultFor(code, "{}")
            assertFalse(r.ok)
            assertTrue(r.userMessage.contains("jwt.comma.ai"))
        }
    }

    @Test fun unknownDongle404() {
        for (body in listOf("", "{}", "Not Found", """{"error":"device offline"}""")) {
            val r = resultFor(404, body)
            assertFalse(r.ok)
            assertEquals(404, r.httpCode)
            assertFalse(r.methodNotFound)
            assertFalse(AthenaNavSyncPolicy.isPermanentError(r.httpCode, r.methodNotFound))
            assertTrue(r.userMessage.contains("offline", ignoreCase = true))
            assertTrue(r.userMessage.contains("retry", ignoreCase = true))
            assertTrue(r.userMessage.contains("dongle", ignoreCase = true))
        }
    }

    @Test fun methodNotFoundNamesNavAlpha() {
        val r = resultFor(200,
            """{"error":{"code":-32601,"message":"Method not found"}}""")
        assertFalse(r.ok)
        assertTrue(r.userMessage.contains("Navigation (alpha)"))
    }

    @Test fun deviceRefusalSurfacesError() {
        val r = resultFor(200,
            """{"result":{"success":0,"error":"Invalid destination"}}""")
        assertFalse(r.ok)
        assertTrue(r.userMessage.contains("Invalid destination"))
    }

    @Test fun offlineIsPlain() {
        val r = AthenaNavClient(FakeTransport(failure = IOException("no route")))
            .setDestination("0123456789abcdef", "jwt", 33.0, -112.0)
        assertFalse(r.ok)
        assertNull(r.httpCode)
        assertTrue(r.userMessage.contains("unreachable"))
    }

    @Test fun successWarnsAbout403RoutingAndOffroadClear() {
        val r = resultFor(200, """{"result":{"success":1}}""")
        assertTrue(r.ok)
        // Toast stays short; full caveats live in detail/Settings.
        assertTrue(r.userMessage.length < 80)
        assertTrue(r.detail.contains("403"))
        assertTrue(r.detail.contains("401"))
        assertTrue(r.detail.contains("doesn't mean guidance"))
        assertTrue(r.detail.contains("offroad"))
    }

    @Test fun interpretFailsClosed() {
        assertFalse(resultFor(200, """{"error":"Device not online"}""").ok)
        assertFalse(resultFor(200, "{}").ok)
        assertFalse(resultFor(200, "").ok)
        assertFalse(resultFor(200, """{"result":true}""").ok)
        assertFalse(resultFor(200, """{"result":{"success":0}}""").ok)
        assertTrue(resultFor(200, """{"result":{"success":true}}""").ok)
        val offline = resultFor(200, """{"error":"Device offline"}""")
        assertTrue(offline.userMessage.contains("offline"))
    }

    @Test fun collapsePlanSendsFinalStop() {
        val dest = NavDestination("Stop1", "Stop1", 33.0, -112.0)
        val single = NavTargetPolicy.collapseDestination(dest, emptyList())
        assertEquals(dest, single.sendDest)
        assertNull(single.note)
        val plan = NavTargetPolicy.collapseDestination(dest, listOf(
            WaypointQueue.Stop("Home", 33.5, -112.5)
        ))
        assertEquals("Home", plan.sendDest.name)
        assertTrue(plan.note!!.contains("final stop"))
        val noCoords = NavTargetPolicy.collapseDestination(dest, listOf(
            WaypointQueue.Stop("Mystery")
        ))
        assertEquals(dest, noCoords.sendDest)
        assertTrue(noCoords.note != null)
    }

    @Test fun mapboxTokenPushWireAndGracefulStockRefusal() {
        val transport = FakeTransport()
        val ok = AthenaNavClient(transport).setMapboxToken(
            "0123456789abcdef", "jwt", "pk.test")
        assertTrue(ok.ok)
        val body = JSONObject(transport.body!!)
        assertEquals("setMapboxToken", body.getString("method"))
        assertEquals("pk.test",
            body.getJSONObject("params").getString("token"))
        // Stock build: method-not-found degrades with plain guidance.
        val stock = AthenaNavClient(FakeTransport(
            AthenaNavClient.Response(200,
                """{"error":{"code":-32601,"message":"Method not found"}}""")))
            .setMapboxToken("0123456789abcdef", "jwt", "pk.test")
        assertFalse(stock.ok)
        assertTrue(stock.userMessage.contains("no token API"))
        assertTrue(stock.userMessage.contains("prime"))
        // Non-pk token never hits network.
        val t2 = FakeTransport()
        assertFalse(AthenaNavClient(t2).setMapboxToken(
            "0123456789abcdef", "jwt", "sk.secret").ok)
        assertNull(t2.url)
    }

    // ---- AthenaNavStore ----

    private class FakePrefs : SharedPreferences {
        val map = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(k: String, d: String?) = map[k] as? String ?: d
        override fun getStringSet(k: String, d: MutableSet<String>?) = d
        override fun getInt(k: String, d: Int) = map[k] as? Int ?: d
        override fun getLong(k: String, d: Long) = map[k] as? Long ?: d
        override fun getFloat(k: String, d: Float) = map[k] as? Float ?: d
        override fun getBoolean(k: String, d: Boolean) = map[k] as? Boolean ?: d
        override fun contains(k: String) = map.containsKey(k)
        override fun edit(): SharedPreferences.Editor = FakeEditor()
        override fun registerOnSharedPreferenceChangeListener(
            l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(
            l: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        inner class FakeEditor : SharedPreferences.Editor {
            override fun putString(k: String, v: String?) =
                apply { map[k] = v }
            override fun putStringSet(k: String, v: MutableSet<String>?) =
                apply { map[k] = v }
            override fun putInt(k: String, v: Int) = apply { map[k] = v }
            override fun putLong(k: String, v: Long) = apply { map[k] = v }
            override fun putFloat(k: String, v: Float) = apply { map[k] = v }
            override fun putBoolean(k: String, v: Boolean) =
                apply { map[k] = v }
            override fun remove(k: String) = apply { map.remove(k) }
            override fun clear() = apply { map.clear() }
            override fun commit() = true
            override fun apply() {}
        }
    }

    private val reversingCipher = object : AthenaNavStore.SecretCipher {
        override fun encrypt(plain: String) = plain.reversed()
        override fun decrypt(cipherText: String) = cipherText.reversed()
    }

    @Test fun storeEncryptsJwtAndRoundTrips() {
        val prefs = FakePrefs()
        val store = AthenaNavStore(prefs, reversingCipher)
        assertFalse(store.isConfigured())
        store.setDongleId("0123456789abcdef")
        assertTrue(store.setJwt("jwt-secret"))
        assertTrue(store.isConfigured())
        assertEquals("jwt-secret", store.jwt())
        // Stored value is ciphertext, never the raw JWT.
        assertFalse(prefs.map.values.contains("jwt-secret"))
        store.setPreference(NavTargetPreference.ATHENA)
        assertEquals(NavTargetPreference.ATHENA, store.preference())
        assertTrue(store.setMapboxToken("pk.test"))
        assertEquals("pk.test", store.mapboxToken())
        assertFalse(prefs.map.values.contains("pk.test"))
        store.setSessionActive(true)
        assertTrue(store.sessionActive())
        store.clearAll()
        assertEquals(NavTargetPreference.AUTO, store.preference())
        assertFalse(store.sessionActive())
        assertFalse(store.isConfigured())
        assertNull(store.jwt())
        assertNull(store.dongleId())
    }

    @Test fun storeDefaultsToAuto() {
        val store = AthenaNavStore(FakePrefs(), reversingCipher)
        assertEquals(NavTargetPreference.AUTO, store.preference())
    }

    @Test fun journalLineCarriesSanitizedRpcMessage() {
        // Re-review LOW 5: HTTP-200 RPC failures must
        // journal rpc=..., sanitized (printable, capped).
        val result = AthenaNavClient.Result(
            ok = false, method = "setNavDestination",
            httpCode = 200, userMessage = "failed",
            latencyMs = 12,
            rpcMessage = "TimeoutError\u0001\u00e9 " +
                "x".repeat(200))
        val line = result.journalLine("0123456789abcdef")
        assertTrue(line.contains(" rpc=TimeoutError "))
        assertFalse(line.contains("\u0001"))
        assertFalse(line.contains("\u00e9"))
        assertTrue(result.sanitizedRpcMessage()!!.length <= 80)
        // No rpc message: no dangling rpc= token.
        val ok = result.copy(ok = true, rpcMessage = null)
        assertFalse(ok.journalLine("0123456789abcdef")
            .contains("rpc="))
    }
}
