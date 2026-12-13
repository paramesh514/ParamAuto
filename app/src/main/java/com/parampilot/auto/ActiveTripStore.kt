package com.parampilot.auto

import android.content.Context
import org.json.JSONObject

/**
 * Active-trip persistence (Param, 2026-12-12: "navigation running,
 * app open shows search instead of navigation").
 *
 * The active destination lived only in [NavStateManager] memory.
 * Same-process reopen restored fine, but a process restart (phone
 * reboot, app update, Android killing the backgrounded app while
 * Android Auto kept the comma/phone guiding) reopened on the idle
 * search UI on both phone and car until/unless comma telemetry
 * re-adopted the trip — and a phone-only trip never re-adopted.
 *
 * The destination is persisted on every change and cleared when
 * navigation ends, so reopening restores the navigation screen
 * immediately. A record older than [MAX_AGE_MS] is stale (a trip
 * from yesterday must not resurrect) and is dropped.
 */
object ActiveTripStore {

    private const val PREFS_NAME = "active_trip"
    private const val KEY = "active_destination_json"

    /** Restore window: a same-day trip survives a restart; an
     *  overnight leftover does not. */
    const val MAX_AGE_MS = 12L * 60L * 60L * 1000L

    data class Record(
        val destination: NavDestination,
        val savedAtMs: Long,
        /** Phone-only trip (comma offline): must survive restart,
         *  else DestinationClearGuard clears it on the first
         *  comma "nodestination" snapshot (review HIGH). */
        val isPhoneOnlyNav: Boolean = false
    )

    // ---- Pure (de)serialization + decision (unit-tested) ----

    fun toJson(dest: NavDestination, atMs: Long, isPhoneOnlyNav: Boolean = false): JSONObject = JSONObject().apply {
        put("name", dest.name)
        put("placeName", dest.placeName)
        put("latitude", dest.latitude)
        put("longitude", dest.longitude)
        put("routeId", dest.routeId)
        dest.mapboxId?.let { put("mapboxId", it) }
        dest.googlePlaceId?.let { put("googlePlaceId", it) }
        dest.commaId?.let { put("commaId", it) }
        dest.commaLabel?.let { put("commaLabel", it) }
        put("source", dest.source)
        put("isPhoneOnlyNav", isPhoneOnlyNav)
        put("savedAtMs", atMs)
    }

    fun parse(json: JSONObject?): Record? {
        if (json == null) return null
        val name = json.optString("name", "")
        if (name.isBlank()) return null
        val lat = json.optDouble("latitude", 0.0)
        val lng = json.optDouble("longitude", 0.0)
        if (!lat.isFinite() || !lng.isFinite() ||
            lat !in -90.0..90.0 || lng !in -180.0..180.0
        ) return null
        // A simulated trip must never resurrect as a real one.
        if (json.optString("source", "") == "simulation") return null
        val savedAtMs = json.optLong("savedAtMs", 0L)
        if (savedAtMs <= 0L) return null
        return Record(
            destination = NavDestination(
                name = name,
                placeName = json.optString("placeName", "").ifEmpty { name },
                latitude = lat,
                longitude = lng,
                routeId = json.optString("routeId", "main").ifEmpty { "main" },
                mapboxId = json.optString("mapboxId", "").ifEmpty { null },
                googlePlaceId = json.optString("googlePlaceId", "").ifEmpty { null },
                commaId = json.optString("commaId", "").ifEmpty { null },
                commaLabel = json.optString("commaLabel", "").ifEmpty { null },
                source = json.optString("source", "")
            ),
            savedAtMs = savedAtMs,
            isPhoneOnlyNav = json.optBoolean("isPhoneOnlyNav", false)
        )
    }

    /** Restore only a fresh record, and never over a live trip or
     *  a trip the user explicitly ended. */
    fun shouldRestore(
        record: Record?,
        nowMs: Long,
        hasActiveDestination: Boolean,
        clearedByUser: Boolean
    ): Boolean {
        if (record == null || hasActiveDestination || clearedByUser) return false
        val age = nowMs - record.savedAtMs
        // Negative age = clock stepped backward (pre-NTP reboot);
        // deleting a live trip for that is worse than restoring it
        // (same guard as CommaPresence).
        return age <= MAX_AGE_MS
    }

    // ---- Persistence ----

    fun save(context: Context, dest: NavDestination, isPhoneOnlyNav: Boolean = false) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY, toJson(dest, System.currentTimeMillis(), isPhoneOnlyNav).toString())
                .apply()
        } catch (_: Exception) {
            // Persistence is best-effort; in-memory state still rules.
        }
    }

    fun load(context: Context): Record? = try {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY, null)
        if (raw.isNullOrBlank()) null else parse(JSONObject(raw))
    } catch (_: Exception) {
        null
    }

    fun clear(context: Context) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().remove(KEY).apply()
        } catch (_: Exception) {
        }
    }
}
