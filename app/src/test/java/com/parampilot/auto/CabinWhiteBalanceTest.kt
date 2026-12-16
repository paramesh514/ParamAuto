package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cabin white-balance toggle (tracker idea #12, 2026-12-16):
 * POST /api/cameras/white-balance — {} reads, {"enabled": bool}
 * writes, both answer {"enabled": bool}.
 */
class CabinWhiteBalanceTest {

    @Test fun readBodyIsExactlyEmpty() {
        assertEquals(0, CommaCameras.whiteBalanceReadBody().length())
    }

    @Test fun writeBodyCarriesOnlyEnabled() {
        val on = CommaCameras.whiteBalanceWriteBody(true)
        assertEquals(1, on.length())
        assertTrue(on.getBoolean("enabled"))
        val off = CommaCameras.whiteBalanceWriteBody(false)
        assertEquals(1, off.length())
        assertFalse(off.getBoolean("enabled"))
    }

    @Test fun parseAcceptsOnlyRealBooleans() {
        assertEquals(true, CommaCameras.parseWhiteBalance(JSONObject("""{"enabled":true}""")))
        assertEquals(false, CommaCameras.parseWhiteBalance(JSONObject("""{"enabled":false}""")))
        // Never invent a switch position from a missing/stringly value.
        assertNull(CommaCameras.parseWhiteBalance(null))
        assertNull(CommaCameras.parseWhiteBalance(JSONObject("{}")))
        assertNull(CommaCameras.parseWhiteBalance(JSONObject("""{"enabled":null}""")))
        assertNull(CommaCameras.parseWhiteBalance(JSONObject("""{"enabled":"true"}""")))
        assertNull(CommaCameras.parseWhiteBalance(JSONObject("""{"enabled":1}""")))
    }

    @Test fun errorMessagePrefersServerWords() {
        assertEquals(
            "Galaxy session required",
            CommaCameras.whiteBalanceErrorMessage(401, "Galaxy session required")
        )
        assertEquals(
            "Sign in to Galaxy first",
            CommaCameras.whiteBalanceErrorMessage(401, null)
        )
        assertEquals(
            "This comma build has no cabin white-balance switch",
            CommaCameras.whiteBalanceErrorMessage(404, "")
        )
        assertEquals(
            "Couldn't reach the comma",
            CommaCameras.whiteBalanceErrorMessage(-1, null)
        )
        assertEquals(
            "White-balance request failed (HTTP 500)",
            CommaCameras.whiteBalanceErrorMessage(500, null)
        )
        // CODE_AMBIGUOUS (-3): never surface a bare "HTTP -3".
        assertEquals(
            "No answer from the comma — outcome unknown",
            CommaCameras.whiteBalanceErrorMessage(-3, null)
        )
    }

    @Test fun reconcileOnlyForUnprovenWrites() {
        // May have executed: reconcile.
        assertTrue(CommaCameras.whiteBalanceNeedsReconcile(-3, true))
        assertTrue(CommaCameras.whiteBalanceNeedsReconcile(500, true))
        assertTrue(CommaCameras.whiteBalanceNeedsReconcile(200, true))
        // Proven not executed / reads: no reconcile.
        assertFalse(CommaCameras.whiteBalanceNeedsReconcile(400, true))
        assertFalse(CommaCameras.whiteBalanceNeedsReconcile(401, true))
        assertFalse(CommaCameras.whiteBalanceNeedsReconcile(404, true))
        assertFalse(CommaCameras.whiteBalanceNeedsReconcile(-1, true))
        assertFalse(CommaCameras.whiteBalanceNeedsReconcile(-3, false))
        assertFalse(CommaCameras.whiteBalanceNeedsReconcile(500, false))
    }

    @Test fun labelPhrasing() {
        assertEquals("on", CommaCameras.whiteBalanceLabel(true))
        assertEquals("off", CommaCameras.whiteBalanceLabel(false))
    }
}
