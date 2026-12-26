package com.parampilot.auto

import android.content.Context
import org.json.JSONObject

/**
 * Dongle ID auto-population from Galaxy (Param, 2026-12-25),
 * same learned-identity pattern as the Bluetooth key and comma
 * IP: learn while Galaxy is connected, persist, reuse offline
 * for Comma Connect mode.
 *
 * Verified Galaxy sources (StarPilot galaxy code): no endpoint
 * exposes the full DongleId directly. Two verified carriers:
 * - GET /api/galaxy/hotspot config.ssid = "TheGalaxy-<last4>"
 *   (hotspot.py hotspot_name) — learns the dongle suffix.
 * - GET /api/recordings/local routes[].routeId =
 *   "<dongle>|<route name>" — learns the full dongle ID.
 * A learned suffix uniquely matching a comma-connect account
 * device also populates the full ID (discovery validation).
 *
 * Precedence: learned fills an empty field; a user-entered
 * different dongle is never silently overwritten — conflict is
 * journaled (suffix only) and the user value kept.
 */
object DongleLearn {
    private val HOTSPOT_SSID_REGEX =
        Regex("""^TheGalaxy-([0-9a-fA-F]{4})$""")

    enum class Outcome { POPULATED, ALREADY_KNOWN, CONFLICT_KEPT_USER, INVALID }

    /** Full dongle from a recordings routeId, or null. */
    fun dongleFromRouteId(routeId: String?): String? {
        val head = routeId?.substringBefore('|')?.trim().orEmpty()
        return head.takeIf { AthenaNavClient.validDongleId(it) }
    }

    /** Dongle suffix from a Galaxy hotspot SSID, or null. */
    fun suffixFromHotspotSsid(ssid: String?): String? {
        val match = HOTSPOT_SSID_REGEX
            .matchEntire(ssid?.trim().orEmpty()) ?: return null
        return match.groupValues[1].lowercase()
    }

    fun suffixFromHotspot(json: JSONObject?): String? =
        suffixFromHotspotSsid(
            HotspotState.parse(json)?.ssid
        )

    fun dongleFromRecordings(json: JSONObject?): String? {
        val routes = json?.optJSONArray("routes") ?: return null
        for (i in 0 until routes.length()) {
            val routeId = routes.optJSONObject(i)
                ?.optString("routeId")
            dongleFromRouteId(routeId)?.let { return it }
        }
        return null
    }

    /**
     * Pure precedence decision. [userDongle] is the manually
     * entered value, [learned] the Galaxy-learned full ID.
     */
    fun decide(
        userDongle: String?, learned: String?,
        knownSuffix: String? = null,
        existingLearned: String? = null
    ): Outcome = when {
        learned == null || !AthenaNavClient.validDongleId(learned) ->
            Outcome.INVALID
        // A full ID whose suffix disagrees with the hotspot-
        // learned suffix is a different comma (e.g. imported
        // recordings): never let it become the athena dongle —
        // that is exactly how a 404 unknown-dongle happens.
        knownSuffix != null &&
            !learned.takeLast(4).equals(knownSuffix, ignoreCase = true) ->
            Outcome.CONFLICT_KEPT_USER
        userDongle.isNullOrBlank() &&
            !existingLearned.isNullOrBlank() &&
            !existingLearned.equals(learned, ignoreCase = true) &&
            knownSuffix == null ->
            // Replacing one learned ID with another unverified
            // one: keep existing until suffix/discovery proves it.
            Outcome.CONFLICT_KEPT_USER
        userDongle.isNullOrBlank() -> Outcome.POPULATED
        userDongle.equals(learned, ignoreCase = true) ->
            Outcome.ALREADY_KNOWN
        else -> Outcome.CONFLICT_KEPT_USER
    }

    /** Unique discovery device matching a learned suffix. */
    fun matchBySuffix(
        devices: List<CommaConnectClient.Device>, suffix: String?
    ): CommaConnectClient.Device? {
        val clean = suffix?.trim()?.lowercase()
            ?.takeIf { it.length == 4 } ?: return null
        return devices.filter {
            it.dongleId.takeLast(4).lowercase() == clean
        }.singleOrNull()
    }

    /** Learn a full dongle ID; persists + journals suffix only. */
    fun learnFull(context: Context, learned: String?, source: String): Outcome {
        val store = AthenaNavStore.create(context)
        val outcome = decide(store.manualDongleId(), learned,
            store.learnedDongleSuffix(), store.learnedDongleId())
        when (outcome) {
            Outcome.POPULATED, Outcome.ALREADY_KNOWN -> {
                store.setLearnedDongleId(learned)
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "dongle learned source=$source " +
                        "dongle=…${learned!!.takeLast(4)} outcome=$outcome"
                )
            }
            Outcome.CONFLICT_KEPT_USER -> ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "dongle learn conflict source=$source " +
                    "learned=…${learned!!.takeLast(4)} " +
                    "kept user dongle"
            )
            Outcome.INVALID -> Unit
        }
        return outcome
    }

    /** Learn only the suffix (hotspot SSID); full ID follows via
     *  recordings or a unique comma-connect discovery match. */
    fun learnSuffix(context: Context, suffix: String?, source: String) {
        val clean = suffix?.trim()?.lowercase()
            ?.takeIf { it.length == 4 } ?: return
        val store = AthenaNavStore.create(context)
        val existing = store.learnedDongleSuffix()
            ?: store.manualDongleId()?.takeLast(4)?.lowercase()
            ?: store.learnedDongleId()?.takeLast(4)?.lowercase()
        if (existing == clean) return
        if (existing != null) {
            // Different comma's hotspot must not retarget athena.
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "dongle suffix conflict source=$source " +
                    "suffix=…$clean kept existing"
            )
            return
        }
        store.setLearnedDongleSuffix(clean)
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "dongle suffix learned source=$source suffix=…$clean"
        )
    }
}
