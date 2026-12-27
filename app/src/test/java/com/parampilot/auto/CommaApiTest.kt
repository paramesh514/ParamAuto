package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** Every documented api.comma.ai endpoint: method/URL/auth/body,
 *  parsing, error taxonomy, journal redaction (Param 2026-12-27). */
class CommaApiTest {
    private data class Req(
        val method: String, val url: String,
        val auth: String?, val body: String?,
        val contentType: String?
    )

    private val reqs = ArrayList<Req>()
    private val journal = ArrayList<String>()
    private var response = CommaApiClient.Response(200, "{}")
    private var failure: Exception? = null

    private fun client() = CommaApiClient(
        transport = { m, u, a, b, c ->
            reqs.add(Req(m, u, a, b, c))
            failure?.let { throw it }
            response
        },
        journal = { journal.add(it) },
        clockMs = { 0L }
    )

    private val jwt = "test.jwt.token"
    private val dongle = "0123456789abcdef"
    private val deviceJson = """{"dongle_id":"$dongle","alias":"RAV4",""" +
        """"prime":true,"is_owner":true,""" +
        """"openpilot_version":"0.9","last_athena_ping":1700000000,""" +
        """"last_gps_lat":33.4,"last_gps_lng":-112.0,""" +
        """"last_gps_time":1700000000000}"""

    private fun last() = reqs.last()

    @Test fun profileAndDevices() {
        response = CommaApiClient.Response(
            200, """{"email":"a@b.c","username":"param","points":42}"""
        )
        val p = client().profile(jwt)
        assertTrue(p.ok)
        assertEquals("param", p.value?.username)
        assertEquals(42L, p.value?.points)
        assertEquals("GET", last().method)
        assertEquals(
            "https://api.commadotai.com/v1/me/", last().url
        )
        assertEquals("JWT $jwt", last().auth)

        response = CommaApiClient.Response(200, "[$deviceJson]")
        val d = client().myDevices(jwt)
        assertEquals(1, d.value?.size)
        assertEquals("RAV4", d.value?.first()?.alias)
        assertTrue(last().url.endsWith("/v1/me/devices/"))
    }

    @Test fun deviceAliasLocation() {
        response = CommaApiClient.Response(200, deviceJson)
        val d = client().device(jwt, dongle)
        assertEquals(33.4, d.value!!.lastGpsLat!!, 0.001)
        assertTrue(last().url.contains("/v1.1/devices/$dongle/"))

        client().updateDeviceAlias(jwt, dongle, "Car")
        assertEquals("PATCH", last().method)
        assertTrue(last().body!!.contains("\"alias\":\"Car\""))

        response = CommaApiClient.Response(
            200, """{"dongle_id":"$dongle","lat":1.0,"lng":2.0,""" +
                """"time":123,"accuracy":5.0}"""
        )
        val loc = client().deviceLocation(jwt, dongle)
        assertEquals(1.0, loc.value!!.lat!!, 0.001)
        assertTrue(last().url.endsWith("/location"))
    }

    @Test fun pairUnpairUsers() {
        response = CommaApiClient.Response(200, """{"success":true}""")
        assertTrue(client().pilotPair(jwt, "pair.secret").ok)
        assertEquals("POST", last().method)
        assertTrue(last().url.endsWith("/v2/pilotpair/"))
        assertEquals(
            "application/x-www-form-urlencoded", last().contentType
        )
        assertTrue(last().body!!.startsWith("pair_token="))

        client().unpairDevice(jwt, dongle)
        assertTrue(last().url.endsWith("/unpair"))

        client().addDeviceUser(jwt, dongle, "x@y.z")
        assertTrue(last().url.endsWith("/add_user"))
        assertTrue(last().body!!.contains("x@y.z"))

        client().removeDeviceUser(jwt, dongle, "x@y.z")
        assertTrue(last().url.endsWith("/del_user"))

        response = CommaApiClient.Response(
            200, """[{"email":"x@y.z","permission":"read"}]"""
        )
        val users = client().deviceUsers(jwt, dongle)
        assertEquals("read", users.value?.first()?.permission)
    }

    @Test fun statsLogsQueue() {
        response = CommaApiClient.Response(
            200,
            """{"all":{"distance":100.5,"minutes":600,"routes":9},""" +
                """"week":{"distance":10.0,"minutes":60,"routes":1}}"""
        )
        val s = client().deviceStats(jwt, dongle)
        assertEquals(100.5, s.value!!.all!!.distanceMiles!!, 0.001)
        assertTrue(last().url.contains("/v1.1/devices/$dongle/stats"))

        response = CommaApiClient.Response(
            200, """["https://signed.example/a?sig=secret"]"""
        )
        assertEquals(1, client().bootlogs(jwt, dongle).value?.size)
        assertTrue(last().url.endsWith("/bootlogs"))
        client().crashlogs(jwt, dongle)
        assertTrue(last().url.endsWith("/crashlogs"))

        response = CommaApiClient.Response(200, """[{"method":"x"}]""")
        assertEquals(
            1, client().athenaOfflineQueue(jwt, dongle).value?.size
        )
        assertTrue(last().url.endsWith("/athena_offline_queue"))
    }

    @Test fun segmentsRouteFiles() {
        val seg = """{"canonical_name":"$dongle|2026-12-27--1--0",""" +
            """"canonical_route_name":"$dongle|2026-12-27--1",""" +
            """"number":0,"length":1.5,""" +
            """"url":"https://data.example/$dongle/2026-12-27--1/0/"}"""
        response = CommaApiClient.Response(200, "[$seg]")
        val segs = client().segments(jwt, dongle, 1000L, 2000L)
        assertEquals(1, segs.value?.size)
        assertTrue(last().url.contains("segments?from=1000&to=2000"))

        response = CommaApiClient.Response(
            200, """{"fullname":"$dongle|2026-12-27--1",""" +
                """"platform":"TOYOTA","length":12.0}"""
        )
        val route = client().route(jwt, "$dongle|2026-12-27--1")
        assertEquals("TOYOTA", route.value?.platform)
        assertTrue(last().url.contains("%7C"))

        response = CommaApiClient.Response(200, "[$seg]")
        client().routeSegments(jwt, "$dongle|2026-12-27--1")
        assertTrue(last().url.endsWith("/segments"))

        response = CommaApiClient.Response(
            200, """{"cameras":["a"],"logs":["b","c"]}"""
        )
        val files = client().routeFiles(jwt, "$dongle|2026-12-27--1")
        assertEquals(2, files.value?.logs?.size)
        assertTrue(last().url.endsWith("/files"))
    }

    @Test fun deviceKeyEndpoints() {
        response = CommaApiClient.Response(
            200, """{"dongle_id":"$dongle","access_token":"secret"}"""
        )
        val auth = client().pilotAuth("imei", "serial", "pub", "reg")
        assertEquals(dongle, auth.value?.dongleId)
        assertNull(last().auth)
        assertTrue(last().url.contains("/v2/pilotauth/?imei=imei"))

        response = CommaApiClient.Response(
            200, """{"url":"https://up.example/x"}"""
        )
        client().uploadUrl("device.jwt", dongle, "a/b", 7)
        assertEquals("JWT device.jwt", last().auth)
        assertTrue(last().url.contains("/v1.4/$dongle/upload_url/"))
        assertTrue(last().url.contains("expiry_days=7"))

        response = CommaApiClient.Response(
            200, """[{"url":"https://up.example/1"}]"""
        )
        val urls = client().uploadUrls(
            "device.jwt", dongle, listOf("a"), 1
        )
        assertEquals(1, urls.value?.size)
        assertTrue(last().url.contains("/v1/$dongle/upload_urls/"))

        assertFalse(
            client().uploadUrl("device.jwt", dongle, "a", 31).ok
        )
        // Invalid dongle / card number: Result, no network.
        val beforeReqs = reqs.size
        assertFalse(client().device(jwt, "bad!").ok)
        assertFalse(
            client().activateSubscription(
                jwt, dongle, null, "4242424242424242"
            ).ok
        )
        assertEquals(beforeReqs, reqs.size)
    }

    @Test fun billing() {
        response = CommaApiClient.Response(
            200, """{"amount":2400,"trial_claimable":true}"""
        )
        val sub = client().subscription(jwt, dongle)
        assertEquals(2400L, sub.value?.amountCents)
        assertTrue(last().url.startsWith("https://billing.comma.ai"))
        assertTrue(last().url.contains("dongle_id=$dongle"))

        response = CommaApiClient.Response(200, """{"success":true}""")
        client().activateSubscription(jwt, dongle, null, "tok_x")
        assertTrue(last().url.endsWith("/v1/prime/pay"))
        assertTrue(last().body!!.contains("tok_x"))
        assertTrue(last().body!!.contains("\"sim_id\":null"))

        response = CommaApiClient.Response(
            200, """{"brand":"visa","last4":"4242",""" +
                """"exp_month":1,"exp_year":2030}"""
        )
        assertEquals(
            "4242", client().paymentSource(jwt).value?.last4
        )
        client().setPaymentSource(jwt, "tok_y")
        assertEquals("POST", last().method)
        assertTrue(last().url.endsWith("/v1/prime/payment_source"))

        response = CommaApiClient.Response(200, """{"success":true}""")
        client().cancelSubscription(jwt, dongle)
        assertTrue(last().url.endsWith("/v1/prime/cancel"))
    }

    @Test fun navigationSavedNextAndLocations() {
        response = CommaApiClient.Response(
            200, """{"success":true,"saved_next":true}"""
        )
        val sent = client().setDestination(
            jwt, dongle, "Home", "123 Main", 33.4, -112.0
        )
        assertTrue(sent.ok)
        assertTrue(sent.value!!.savedNext)
        assertTrue(last().url.endsWith("/set_destination"))
        assertTrue(last().body!!.contains("\"place_name\":\"Home\""))

        response = CommaApiClient.Response(
            200, """{"success":true,"saved_next":false}"""
        )
        assertFalse(
            client().setDestination(
                jwt, dongle, "Home", "123", 33.4, -112.0
            ).value!!.savedNext
        )

        // Invalid coordinates never hit the network.
        val before = reqs.size
        assertFalse(
            client().setDestination(
                jwt, dongle, "X", "Y", 999.0, 0.0
            ).ok
        )
        assertEquals(before, reqs.size)

        response = CommaApiClient.Response(
            200, """{"id":7,"place_name":"Home",""" +
                """"place_details":"123","latitude":33.4,""" +
                """"longitude":-112.0,"save_type":"next"}"""
        )
        val next = client().nextDestination(jwt, dongle)
        assertEquals("Home", next.value?.placeName)
        assertTrue(last().url.endsWith("/next"))

        response = CommaApiClient.Response(200, "null")
        assertNull(client().nextDestination(jwt, dongle).value)

        response = CommaApiClient.Response(
            200, """[{"id":7,"place_name":"Home",""" +
                """"place_details":"123","latitude":33.4,""" +
                """"longitude":-112.0,"save_type":"favorite",""" +
                """"label":"home"}]"""
        )
        val places = client().navLocations(jwt, dongle)
        assertEquals("home", places.value?.first()?.label)

        response = CommaApiClient.Response(200, """{"success":true}""")
        client().saveNavLocation(jwt, dongle, places.value!!.first())
        assertEquals("PUT", last().method)
        client().updateNavLocation(jwt, dongle, 7L, "favorite", "work")
        assertEquals("PATCH", last().method)
        client().deleteNavLocation(jwt, dongle, 7L, "favorite", null)
        assertEquals("DELETE", last().method)
    }

    @Test fun errorsAndRedaction() {
        for (code in listOf(400, 401, 403, 404, 409, 429, 500)) {
            response = CommaApiClient.Response(code, """{"error":"x"}""")
            val r = client().profile(jwt)
            assertFalse("code $code", r.ok)
            assertEquals(code, r.httpCode)
        }
        failure = IOException("down")
        val io = client().profile(jwt)
        assertFalse(io.ok)
        assertNull(io.httpCode)
        failure = null

        response = CommaApiClient.Response(200, "not json")
        assertFalse(client().profile(jwt).ok)

        // Journal never carries secrets/coords/emails.
        response = CommaApiClient.Response(
            200, """{"success":true,"saved_next":true}"""
        )
        client().setDestination(
            jwt, dongle, "Home", "123", 33.4567, -112.7654
        )
        client().activateSubscription(jwt, dongle, null, "tok_secret")
        client().pilotPair(jwt, "pair_secret")
        client().addDeviceUser(jwt, dongle, "person@example.com")
        val all = journal.joinToString("\n")
        for (secret in listOf(
            jwt, "tok_secret", "pair_secret",
            "person@example.com", "33.4567", "-112.7654", dongle
        )) {
            assertFalse("journal leaked $secret", all.contains(secret))
        }
        assertTrue(all.contains("set_destination"))
    }

    @Test fun urlBuilders() {
        assertEquals(
            "https://video.comma.ai/hls/$dongle/sig/index.m3u8",
            CommaApiClient.rearCameraHlsUrl(dongle, "sig")
        )
        assertEquals(
            "https://video.comma.ai/hls/$dongle/sig/dcamera/index.m3u8",
            CommaApiClient.frontCameraHlsUrl(dongle, "sig")
        )
        assertEquals(
            "wss://athena.comma.ai:8765/$dongle",
            CommaApiClient.athenaWebSocketUrl(dongle)
        )
        val segUrl = "https://data.example/$dongle/2026-12-27--1/0/"
        assertEquals(
            "2026-12-27--1", CommaApiClient.routeSignature(segUrl)
        )
        assertTrue(
            CommaApiClient.gpsPathUrl(segUrl)!!.endsWith("route.coords")
        )
        assertTrue(
            CommaApiClient.frameUrl(segUrl, 3)!!.endsWith("sec3.jpg")
        )
        assertTrue(
            CommaApiClient.eventsUrl(segUrl)!!.endsWith("events.json")
        )
        assertEquals(
            "/v1/devices/:dongle_id/stats",
            CommaApiClient.pathTemplate(
                "/v1/devices/$dongle/stats?x=1"
            )
        )
    }

    @Test fun cloudThenCommaConnectOrder() {
        assertEquals(
            listOf(
                TransportFallbackPolicy.Step.GALAXY_CLOUD,
                TransportFallbackPolicy.Step.COMMA_CONNECT
            ),
            TransportFallbackPolicy.destinationOrder(
                ConnectivityMode.AUTO,
                NavStateManager.TransportType.CLOUD,
                commaConnectConfigured = true
            ).steps
        )
        assertEquals(
            listOf(TransportFallbackPolicy.Step.COMMA_CONNECT),
            TransportFallbackPolicy.destinationOrder(
                ConnectivityMode.COMMA_CONNECT,
                NavStateManager.TransportType.CLOUD,
                commaConnectConfigured = true
            ).steps
        )
        assertEquals(
            listOf(TransportFallbackPolicy.Step.GALAXY_CLOUD),
            TransportFallbackPolicy.destinationOrder(
                ConnectivityMode.AUTO,
                NavStateManager.TransportType.CLOUD,
                commaConnectConfigured = false
            ).steps
        )
        assertTrue(
            TransportFallbackPolicy.shouldTryCommaConnectAfterCloud(
                ConnectivityMode.AUTO,
                NavStateManager.TransportType.CLOUD,
                commaConnectConfigured = true,
                cloudSendOk = false
            )
        )
        assertFalse(
            TransportFallbackPolicy.shouldTryCommaConnectAfterCloud(
                ConnectivityMode.AUTO,
                NavStateManager.TransportType.CLOUD,
                commaConnectConfigured = true,
                cloudSendOk = true
            )
        )
        val line = TransportFallbackPolicy.destinationOrder(
            ConnectivityMode.AUTO,
            NavStateManager.TransportType.CLOUD,
            commaConnectConfigured = true
        ).journalLine()
        assertTrue(line.contains("GALAXY_CLOUD>COMMA_CONNECT"))
    }

    @Test fun stickyCommaConnect() {
        val mode = ConnectivityMode.COMMA_CONNECT
        assertEquals(
            StickyCommaConnectPolicy.Label.ONLINE,
            StickyCommaConnectPolicy.label(
                mode, everConnected = true,
                athenaPresent = true, savedNextPending = false
            )
        )
        // Once connected, offline is waiting — never not-connected.
        assertEquals(
            StickyCommaConnectPolicy.Label.OFFLINE_WAITING,
            StickyCommaConnectPolicy.label(
                mode, everConnected = true,
                athenaPresent = false, savedNextPending = false
            )
        )
        assertEquals(
            StickyCommaConnectPolicy.Label.SAVED_NEXT_WAITING_BOOT,
            StickyCommaConnectPolicy.label(
                mode, everConnected = false,
                athenaPresent = false, savedNextPending = true
            )
        )
        assertFalse(
            StickyCommaConnectPolicy.phoneRouteAllowed(
                mode, savedNextPending = false
            )
        )
        assertFalse(
            StickyCommaConnectPolicy.phoneRouteAllowed(
                ConnectivityMode.AUTO, savedNextPending = true
            )
        )
    }

    @Test fun savedNextChip() {
        val d = CommaConnectOfflineChipPolicy.evaluate(
            connectionMode = CommaClient.MODE_COMMA_CONNECT,
            athenaPresent = false,
            lastContactAgeMs = 3_600_000L,
            errorReason = "http_404",
            savedNextPending = true
        )
        assertTrue(d.show)
        assertTrue(d.phoneText.contains("waiting for comma to boot"))
        assertTrue(d.carText.contains("boot wait"))
    }
}
