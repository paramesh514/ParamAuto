package com.parampilot.auto

import android.content.Context
import org.json.JSONObject

/**
 * Sunnypilot Local Connect BLE (dev only, Param 2026-12-25).
 *
 * Verified against sunnypilot dev 672a0fc2:
 * - GATT service 6530b12c-c8cc-4b5c-a767-5b842c630dfa, RX
 *   a8b19254-6b8c-4074-8846-40b50f7f9583 write/no-response, TX
 *   936a1543-21ef-40a0-9318-201db2f992f7 notify. No OS bonding,
 *   app-layer auth, advertisement carries service UUID only.
 * - Pairing: Connect Phone window 120 s, QR
 *   SLC<suite>:base64url(code u32be + sha256(identity) + nonce),
 *   CPace PAKE, per-phone grants, resume sessions.
 * - Encrypted session (Noise) message types DECISION 0x30,
 *   DEVICE_KEYS 0x31, PHONE_KEYS 0x32, GRANT_RESULT 0x33,
 *   RPC 0x40, STREAM 0x50, TELEMETRY 0x60; JSON-RPC methods
 *   status.get / params.get|set|metadata / hotspot.* /
 *   phones.* / telemetry.subscribe|unsubscribe.
 * - params.set refuses BLOCKED_PARAMS + SunnylinkLocal*;
 *   NavDestination is not blocked, so destination is
 *   params.set NavDestination {latitude, longitude}.
 *
 * Exact gap: the CPace + Noise encrypted-session client is not
 * implemented in this PR (large, security-critical, needs
 * on-device dev-branch validation). This file ships the dev
 * gate, mode visibility, payload builders and dongle learning
 * so the mode appears only when dev capability is proven and
 * never fakes a connection: selecting it without a proven
 * session reports the pairing requirement.
 */
object SunnyBle {
    const val SERVICE_UUID = "6530b12c-c8cc-4b5c-a767-5b842c630dfa"
    const val RX_UUID = "a8b19254-6b8c-4074-8846-40b50f7f9583"
    const val TX_UUID = "936a1543-21ef-40a0-9318-201db2f992f7"
    const val MODE = "sunny_ble"
    const val DISABLED_REASON =
        "Requires sunnypilot dev (Local Connect BLE) — not detected"

    private const val PREFS = "sunny_ble_gate"
    private const val KEY_LAST_SEEN_MS = "last_seen_ms"
    private const val KEY_VERSION = "version"
    private const val KEY_ADDRESS = "address"

    /** Dev proven only by service UUID sighting or a status.get
     *  version naming sunnypilot dev. Release sunnypilot,
     *  StarPilot and openpilot never prove it. */
    fun devProven(
        serviceUuidSeen: Boolean, statusVersion: String?
    ): Boolean = serviceUuidSeen ||
        (statusVersion?.contains("sunnypilot", ignoreCase = true) == true &&
            statusVersion.contains("dev", ignoreCase = true))

    fun recordSeen(context: Context, address: String?, version: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_SEEN_MS, System.currentTimeMillis())
            .putString(KEY_ADDRESS, address)
            .putString(KEY_VERSION, version)
            .apply()
        ConnectionJournal.record(
            ConnectionJournal.CAT_APP,
            "sunny ble dev gate: proven version=${version ?: "unknown"}"
        )
    }

    fun clearSeen(context: Context, reason: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().clear().apply()
        ConnectionJournal.record(
            ConnectionJournal.CAT_APP,
            "sunny ble dev gate: cleared ($reason), " +
                "Auto falls back to Comma Connect"
        )
    }

    fun lastSeenMs(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_SEEN_MS, 0L)

    fun gateOpen(context: Context): Boolean = lastSeenMs(context) > 0L

    /** params.set destination payload; never a blocked param. */
    fun destinationPayload(lat: Double, lng: Double): JSONObject =
        JSONObject()
            .put("method", "params.set")
            .put(
                "params", JSONObject().put(
                    "values", JSONObject().put(
                        "NavDestination",
                        JSONObject()
                            .put("latitude", lat)
                            .put("longitude", lng)
                    )
                )
            )

    fun clearDestinationPayload(): JSONObject =
        JSONObject()
            .put("method", "params.set")
            .put(
                "params", JSONObject().put(
                    "values", JSONObject().put(
                        "NavDestination", JSONObject.NULL
                    )
                )
            )

    val BLOCKED_NEVER_SEND = setOf(
        "DongleId", "SshKeys", "GithubUsername", "GithubSshKeys"
    )

    fun paramAllowed(key: String): Boolean =
        key !in BLOCKED_NEVER_SEND &&
            !key.startsWith("SunnylinkLocal")

    /** Dongle from status.get, learned-identity rules apply. */
    fun dongleFromStatus(status: JSONObject?): String? {
        if (status == null || status.isNull("dongle_id")) return null
        return status.optString("dongle_id").trim()
            .takeIf { AthenaNavClient.validDongleId(it) }
    }
}
