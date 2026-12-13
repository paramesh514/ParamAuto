package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleApiTest {

    @Test
    fun gateReasonNamesTheBlocker() {
        val oldToggle = NavStateManager.usePhoneGoogleKey
        val oldKey = NavStateManager.googleApiKey
        val oldBudget = NavStateManager.googleBudgetExhausted
        try {
            NavStateManager.usePhoneGoogleKey = false
            NavStateManager.googleApiKey = "AIzaSy12345678901234567890"
            NavStateManager.googleBudgetExhausted = false
            assertTrue(PhoneGoogle.gateReason()!!.contains("toggle"))
            assertNull(PhoneGoogle.effectiveGoogleKey())

            NavStateManager.usePhoneGoogleKey = true
            NavStateManager.googleApiKey = null
            assertTrue(PhoneGoogle.gateReason()!!.contains("no google key"))

            NavStateManager.googleApiKey = "bad key!"
            assertTrue(PhoneGoogle.gateReason()!!.contains("malformed"))

            NavStateManager.googleApiKey = "AIzaSy12345678901234567890"
            NavStateManager.googleBudgetExhausted = true
            assertTrue(PhoneGoogle.gateReason()!!.contains("budget"))

            NavStateManager.googleBudgetExhausted = false
            assertNull(PhoneGoogle.gateReason())
            assertEquals(
                "AIzaSy12345678901234567890",
                PhoneGoogle.effectiveGoogleKey()
            )
        } finally {
            NavStateManager.usePhoneGoogleKey = oldToggle
            NavStateManager.googleApiKey = oldKey
            NavStateManager.googleBudgetExhausted = oldBudget
        }
    }

    @Test
    fun errorReasonSurfacesGoogleStatus() {
        val body = """{"error":{"code":403,"message":"Requests from this """ +
            """Android client application are blocked.",""" +
            """"status":"PERMISSION_DENIED"}}"""
        val reason = GoogleApiIdentity.errorReason(body)
        assertTrue(reason.contains("PERMISSION_DENIED"))
        assertTrue(reason.contains("blocked"))
        assertEquals("no error body", GoogleApiIdentity.errorReason(null))
        assertTrue(GoogleApiIdentity.errorReason("plain").contains("plain"))
    }

    @Test
    fun certSha1HexFormat() {
        // SHA-1("") well-known digest, lowercase hex, no colons.
        assertEquals(
            "da39a3ee5e6b4b0d3255bfef95601890afd80709",
            GoogleApiIdentity.sha1Hex(ByteArray(0))
        )
    }

    @Test
    fun routesApiStepsParsed() {
        // Encoded polyline for two points near Phoenix.
        val polyline = NavigationManager.encodePolyline(
            listOf(
                org.maplibre.android.geometry.LatLng(33.45, -112.07),
                org.maplibre.android.geometry.LatLng(33.46, -112.06)
            )
        )
        val json = JSONObject(
            """
            {"routes":[{
              "duration":"600s","distanceMeters":5000,
              "polyline":{"encodedPolyline":"$polyline"},
              "legs":[{"steps":[
                {"distanceMeters":1000,"staticDuration":"120s",
                 "startLocation":{"latLng":{"latitude":33.45,"longitude":-112.07}},
                 "navigationInstruction":{"maneuver":"TURN_LEFT",
                   "instructions":"Turn left onto Main St"}},
                {"distanceMeters":4000,"staticDuration":"480s",
                 "startLocation":{"latLng":{"latitude":33.455,"longitude":-112.065}},
                 "navigationInstruction":{"maneuver":"RAMP_RIGHT",
                   "instructions":"Take the ramp onto I-10"}}
              ]}]
            }]}
            """.trimIndent()
        )
        val routes = PhoneRoutes.parseGoogleRoutesApi(json)
        assertEquals(1, routes.size)
        val steps = routes[0].steps
        assertEquals(3, steps.size) // 2 + synthesized arrive
        assertEquals("turn", steps[0].maneuverType)
        assertEquals("left", steps[0].maneuverModifier)
        assertEquals("Main St", steps[0].street)
        assertEquals("ramp", steps[1].maneuverType)
        assertEquals("right", steps[1].maneuverModifier)
        assertEquals("arrive", steps[2].maneuverType)
    }

    // Clearly-fake key material for redaction tests only.
    private val fakeKey = "AIza" + "FAKEfakeFAKEfake1234567890"

    @Test
    fun errorReasonRedactsKeysAndNewlines() {
        val body = "{\"error\":{\"code\":403,\"message\":" +
            "\"blocked for ?key=" + fakeKey + "&x=1\\nsecond line " +
            fakeKey + "\",\"status\":\"PERMISSION_DENIED\"}}"
        val reason = GoogleApiIdentity.errorReason(body)
        assertFalse(reason.contains(fakeKey))
        assertFalse(reason.contains("\n"))
        assertFalse(reason.contains("\r"))
        assertTrue(reason.contains("<redacted>"))
        assertTrue(reason.contains("PERMISSION_DENIED"))

        // Plain (non-JSON) proxy page echoing the request URL.
        val plain = GoogleApiIdentity.errorReason(
            "GET https://tile.googleapis.com/v1/2dtiles/1/2/3" +
                "?session=abc123&key=" + fakeKey + " failed\r\nretry"
        )
        assertFalse(plain.contains(fakeKey))
        assertFalse(plain.contains("abc123"))
        assertFalse(plain.contains("\n"))

        assertEquals("no error body", GoogleApiIdentity.errorReason(""))
        assertEquals("no error body", GoogleApiIdentity.errorReason("  "))
        // JSON without an "error" object falls back, still redacted.
        val noError = GoogleApiIdentity.errorReason(
            "{\"detail\":\"key=" + fakeKey + "\"}"
        )
        assertFalse(noError.contains(fakeKey))
        // Long messages truncate to the journal cap.
        val long = GoogleApiIdentity.errorReason(
            "{\"error\":{\"message\":\"" + "x".repeat(1000) +
                "\",\"status\":\"S\"}}"
        )
        assertTrue(long.length <= 300)
    }

    @Test
    fun sanitizeRedactsTokenParams() {
        val url = "https://example.test/t?access_token=tok123" +
            "&session=sess456&key=" + fakeKey
        val clean = GoogleApiIdentity.sanitize(url)
        assertFalse(clean.contains("tok123"))
        assertFalse(clean.contains("sess456"))
        assertFalse(clean.contains(fakeKey))
        assertEquals("", GoogleApiIdentity.sanitize(null))
        assertEquals("a b", GoogleApiIdentity.sanitize("a\r\nb"))
    }

    @Test
    fun identityHeadersAndTileHost() {
        assertEquals(
            mapOf(
                "X-Android-Package" to "com.example.app",
                "X-Android-Cert" to "abc123"
            ),
            GoogleApiIdentity.headersFor("com.example.app", "abc123")
        )
        assertTrue(
            GoogleApiIdentity.headersFor("com.example.app", null)
                .isEmpty()
        )
        assertTrue(GoogleApiIdentity.headersFor(null, "abc").isEmpty())
        assertTrue(GoogleApiIdentity.headersFor(" ", "abc").isEmpty())

        assertTrue(GoogleApiIdentity.isTileHost("tile.googleapis.com"))
        assertFalse(
            GoogleApiIdentity.isTileHost("tile.googleapis.com.evil.test")
        )
        assertFalse(GoogleApiIdentity.isTileHost("maps.googleapis.com"))
        assertFalse(GoogleApiIdentity.isTileHost(null))

        // OkHttp overload: no context -> no headers, no crash.
        val req = GoogleApiIdentity.apply(
            okhttp3.Request.Builder()
                .url("https://tile.googleapis.com/v1/2dtiles/1/2/3"),
            null
        ).build()
        assertNull(req.header("X-Android-Package"))
    }

    @Test
    fun routesManeuverEdgeCases() {
        assertEquals(
            "continue" to "straight",
            PhoneRoutes.googleRoutesManeuver(null)
        )
        assertEquals(
            "continue" to "straight",
            PhoneRoutes.googleRoutesManeuver("")
        )
        assertEquals(
            "continue" to "straight",
            PhoneRoutes.googleRoutesManeuver("MANEUVER_UNSPECIFIED")
        )
        assertEquals(
            "continue" to "straight",
            PhoneRoutes.googleRoutesManeuver("FERRY")
        )
        assertEquals(
            "continue" to "straight",
            PhoneRoutes.googleRoutesManeuver("FERRY_TRAIN")
        )
        assertEquals(
            "continue" to "straight",
            PhoneRoutes.googleRoutesManeuver("STRAIGHT")
        )
        assertEquals(
            "turn" to "sharp left",
            PhoneRoutes.googleRoutesManeuver("TURN_SHARP_LEFT")
        )
        assertEquals(
            "arrive" to "arrive",
            PhoneRoutes.googleRoutesManeuver("ARRIVE")
        )
    }

    @Test
    fun routesStreetExtraction() {
        assertEquals(
            "Main St",
            PhoneRoutes.googleRoutesStreet(
                "Turn left onto Main St\nPass by the park"
            )
        )
        assertEquals(
            "Oak St",
            PhoneRoutes.googleRoutesStreet(
                "Head north on Oak St toward Pine Ave"
            )
        )
        assertEquals(
            "I-10 E",
            PhoneRoutes.googleRoutesStreet(
                "Merge onto I-10 E toward Tucson\r\nKeep left"
            )
        )
        assertEquals(
            "",
            PhoneRoutes.googleRoutesStreet("Continue straight")
        )
        assertEquals(
            "",
            PhoneRoutes.googleRoutesStreet(
                "Destination will be on the right"
            )
        )
        assertEquals(
            "",
            PhoneRoutes.googleRoutesStreet(
                "Take the exit on the right toward Main St"
            )
        )
        assertEquals(
            "continue" to "straight",
            PhoneRoutes.googleRoutesManeuver("SOME_FUTURE_MANEUVER")
        )
        assertEquals(
            "boom",
            GoogleApiIdentity.errorReason(
                "{\"error\":{\"status\":null,\"message\":\"boom\"}}"
            )
        )
    }

    @Test
    fun routesApiMalformedStepsAndArriveFallback() {
        val polyline = NavigationManager.encodePolyline(
            listOf(
                org.maplibre.android.geometry.LatLng(33.45, -112.07),
                org.maplibre.android.geometry.LatLng(33.46, -112.06)
            )
        )
        val json = JSONObject(
            """
            {"routes":[{
              "duration":"61s","distanceMeters":5000,
              "polyline":{"encodedPolyline":"$polyline"},
              "legs":[{"steps":[
                {"distanceMeters":100,"staticDuration":"10s",
                 "startLocation":{"latLng":{"latitude":33.45}},
                 "navigationInstruction":{"maneuver":"TURN_LEFT",
                   "instructions":"Turn left onto Main St\nPass by x"}},
                {"distanceMeters":100,"staticDuration":"10s",
                 "navigationInstruction":
                   {"instructions":"Head north on Oak St toward Pine Ave"}},
                {"distanceMeters":100,"staticDuration":"10s",
                 "startLocation":{"latLng":{"latitude":33.455,
                   "longitude":-112.065}},
                 "navigationInstruction":{"maneuver":"FERRY_TRAIN",
                   "instructions":"Take the ferry train"}},
                {"distanceMeters":0,"staticDuration":"0s",
                 "navigationInstruction":{"maneuver":"ARRIVE",
                   "instructions":"Arrive at your destination"}}
              ]}]
            }]}
            """.trimIndent()
        )
        val route = PhoneRoutes.parseGoogleRoutesApi(json).single()
        // routeOptionFromApi conversions (ceil minutes, tenths).
        assertEquals(2, route.durationMin)
        assertEquals(3.1, route.distanceMiles, 0.001)
        val steps = route.steps
        assertEquals(4, steps.size)
        // Missing longitude -> null location, never NaN.
        assertNull(steps[0].location)
        assertEquals("Main St", steps[0].street)
        // Missing maneuver -> continue/straight, not a fake turn.
        assertEquals("continue", steps[1].maneuverType)
        assertEquals("straight", steps[1].maneuverModifier)
        assertEquals("Oak St", steps[1].street)
        assertNull(steps[1].location)
        assertEquals("continue", steps[2].maneuverType)
        // API arrive step without location -> route end fallback,
        // and no second synthesized arrive.
        assertEquals("arrive", steps[3].maneuverType)
        assertEquals(route.points.last(), steps[3].location)
        assertEquals(
            1, steps.count { it.maneuverType == "arrive" }
        )
        for (step in steps) {
            val loc = step.location ?: continue
            assertTrue(loc.latitude.isFinite())
            assertTrue(loc.longitude.isFinite())
        }
    }

    @Test
    fun routesApiZeroDuration() {
        val polyline = NavigationManager.encodePolyline(
            listOf(
                org.maplibre.android.geometry.LatLng(33.45, -112.07),
                org.maplibre.android.geometry.LatLng(33.46, -112.06)
            )
        )
        val json = JSONObject(
            "{\"routes\":[{\"duration\":\"0s\",\"distanceMeters\":0," +
                "\"polyline\":{\"encodedPolyline\":\"$polyline\"}}]}"
        )
        val route = PhoneRoutes.parseGoogleRoutesApi(json).single()
        assertEquals(0, route.durationMin)
        assertEquals(0.0, route.distanceMiles, 0.001)
        // No legs at all -> synthesized arrive at the route end.
        assertEquals("arrive", route.steps.single().maneuverType)
        assertEquals(route.points.last(), route.steps.single().location)
    }

    @Test
    fun migrationGateMatrix() {
        val valid = fakeKey
        // Valid saved key, untouched default off -> auto-enable.
        assertTrue(
            PhoneGoogle.migratedGateEnabled(valid, false, false)
        )
        // Explicit opt-out always wins over a valid key.
        assertFalse(
            PhoneGoogle.migratedGateEnabled(valid, false, true)
        )
        // Explicit on stays on; stored on without marker stays on.
        assertTrue(PhoneGoogle.migratedGateEnabled(valid, true, true))
        assertTrue(PhoneGoogle.migratedGateEnabled(null, true, false))
        // No/invalid/blank key never auto-enables.
        assertFalse(PhoneGoogle.migratedGateEnabled(null, false, false))
        assertFalse(PhoneGoogle.migratedGateEnabled("  ", false, false))
        assertFalse(
            PhoneGoogle.migratedGateEnabled("bad key!", false, false)
        )
    }

    @Test
    fun gateJournalCooldown() {
        val ctx = "test-" + System.nanoTime()
        assertFalse(PhoneGoogle.journalGateReason(ctx, null, 0L))
        assertTrue(
            PhoneGoogle.journalGateReason(ctx, "toggle off", 0L)
        )
        // Same context+reason inside the cooldown: suppressed.
        assertFalse(
            PhoneGoogle.journalGateReason(ctx, "toggle off", 30_000L)
        )
        // A different blocker records immediately.
        assertTrue(
            PhoneGoogle.journalGateReason(ctx, "budget", 30_000L)
        )
        // After the cooldown the same blocker records again.
        assertTrue(
            PhoneGoogle.journalGateReason(ctx, "budget", 120_000L)
        )
    }

    @Test
    fun whitespaceKeyIsNoKey() {
        val oldToggle = NavStateManager.usePhoneGoogleKey
        val oldKey = NavStateManager.googleApiKey
        val oldBudget = NavStateManager.googleBudgetExhausted
        try {
            NavStateManager.usePhoneGoogleKey = true
            NavStateManager.googleBudgetExhausted = false
            NavStateManager.googleApiKey = "   "
            val (key, reason) = PhoneGoogle.keyAndGateReason()
            assertNull(key)
            assertTrue(reason!!.contains("no google key"))
            assertNull(PhoneGoogle.effectiveGoogleKey())
            assertEquals(reason, PhoneGoogle.gateReason())
        } finally {
            NavStateManager.usePhoneGoogleKey = oldToggle
            NavStateManager.googleApiKey = oldKey
            NavStateManager.googleBudgetExhausted = oldBudget
        }
    }

    @Test
    fun errorPrefixReadTruncates() {
        val big = ByteArray(20_000) { 'x'.code.toByte() }
        val prefix = BoundedIo.readTextPrefix(
            java.io.ByteArrayInputStream(big)
        )
        assertEquals(BoundedIo.MAX_ERROR_PREFIX_BYTES, prefix.length)
        val small = BoundedIo.readTextPrefix(
            java.io.ByteArrayInputStream("hello".toByteArray())
        )
        assertEquals("hello", small)
    }
}
