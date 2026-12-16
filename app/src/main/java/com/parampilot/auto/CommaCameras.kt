package com.parampilot.auto

import org.json.JSONObject

/**
 * Layer-2 facts behind the Comma cameras feature (Day 6, 2026-11-05):
 * POST /api/cameras/snapshot on the comma. Source-checked against
 * StarPilot's Galaxy server the same morning:
 *
 * - The request body is EXACTLY {"camera": "<id>"} — any extra key
 *   earns a 400 "Choose a camera".
 * - Camera ids are exactly "wide", "narrow", "cabin".
 * - The server answers only while the car is PARKED, with a fresh
 *   connection and a Galaxy identity: 409 when that doesn't hold,
 *   503 when no fresh frame exists, 400 for an unknown camera.
 * - Success is a raw JPEG (SOI FFD8 … EOI FFD9, ≤ 1 MB); capture can
 *   take up to ~12 s (24 s for the cabin camera).
 */
object CommaCameras {

    data class Camera(val id: String, val label: String)

    val ALL: List<Camera> = listOf(
        Camera("wide", "Road wide"),
        Camera("narrow", "Road narrow"),
        Camera("cabin", "Cabin")
    )

    /** The exact request body — one key, nothing else. */
    fun requestBody(cameraId: String): JSONObject =
        JSONObject().put("camera", cameraId)

    /** Same framing check the server applies to its own captures. */
    fun isJpeg(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size < 4) return false
        return bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
            bytes[bytes.size - 2] == 0xFF.toByte() && bytes[bytes.size - 1] == 0xD9.toByte()
    }

    /**
     * What the user reads when a snapshot fails: the comma's own
     * error text whenever it sent one (Param's error rule — failures
     * surface, never silently), a plain fallback per status otherwise.
     */
    fun errorMessage(code: Int, serverError: String?): String = when {
        !serverError.isNullOrBlank() -> serverError
        code == 400 -> "Choose a supported camera"
        code == 401 -> "Sign in to Galaxy first"
        code == 409 -> "Needs a fresh parked connection to the comma"
        code == 503 -> "No fresh camera frame — try taking a new snapshot"
        code == -1 -> "Couldn't reach the comma"
        else -> "Camera request failed (HTTP $code)"
    }

    // --- Cabin white balance (tracker idea #12, 2026-12-16) --------
    // POST /api/cameras/white-balance on the comma (Dom 2026-11-10,
    // commit 5ea75564b): an empty body {} reads the current state,
    // {"enabled": bool} sets the CabinWhiteBalance param; both answer
    // {"enabled": bool}. A Galaxy session is required. Unlike a
    // snapshot this is a tiny JSON call, so it may ride any transport
    // postJson already supports (local, cloud session, BLE bridge).

    /** Read body: exactly {} — no keys, so the server only reports. */
    fun whiteBalanceReadBody(): JSONObject = JSONObject()

    /** Write body: exactly {"enabled": <bool>}, nothing else. */
    fun whiteBalanceWriteBody(enabled: Boolean): JSONObject =
        JSONObject().put("enabled", enabled)

    /**
     * The reported state, or null when the answer does not carry a
     * real boolean — a missing/stringly "enabled" is never guessed
     * into a switch position (never invent data).
     */
    fun parseWhiteBalance(json: JSONObject?): Boolean? =
        json?.opt("enabled") as? Boolean

    /**
     * A write whose outcome is not proven unexecuted must be
     * reconciled with a read before showing any state: ambiguous
     * (-3), 5xx, or a 2xx that carried no parseable state may all
     * have flipped the param. Definite rejections (400/401/403/
     * 404/405) and never-sent (-1) prove it did not execute.
     */
    fun whiteBalanceNeedsReconcile(code: Int, isWrite: Boolean): Boolean =
        isWrite && code !in DEFINITE_NON_EXECUTION_CODES

    private val DEFINITE_NON_EXECUTION_CODES = setOf(400, 401, 403, 404, 405, -1)

    /** "on"/"off" phrasing shared by status text and journal lines. */
    fun whiteBalanceLabel(enabled: Boolean): String = if (enabled) "on" else "off"

    /** Server's own words first, plain fallback per status otherwise. */
    fun whiteBalanceErrorMessage(code: Int, serverError: String?): String = when {
        !serverError.isNullOrBlank() -> serverError
        code == 401 -> "Sign in to Galaxy first"
        code == 404 -> "This comma build has no cabin white-balance switch"
        // SgGalaxyClient.CODE_AMBIGUOUS: no answer, outcome unknown.
        code == -3 -> "No answer from the comma — outcome unknown"
        code == -1 -> "Couldn't reach the comma"
        else -> "White-balance request failed (HTTP $code)"
    }
}
