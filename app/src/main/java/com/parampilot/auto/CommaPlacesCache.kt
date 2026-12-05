package com.parampilot.auto

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The phone's synced copy of the comma's places (Addendum 173;
 * Param, 2026-12-05: the comma's Home/Office and favorites were
 * NOT synced to the phone — with no comma connection the app
 * showed no favorites at all, because the lists lived only in
 * memory from the latest nav snapshot).
 *
 * The comma stays the source of truth. Every snapshot that
 * carries favorites/recents replaces this copy; at app start the
 * copy hydrates [NavStateManager] so Home, Work, favorites and
 * recents — and phone search/navigation over them — work with no
 * comma connection at all. The first snapshot after a reconnect
 * overwrites it, so a place changed or removed on the comma (or
 * in Galaxy) self-heals on the next connection; offline edits go
 * through the [PendingPlaces] outbox as before and merge on top.
 *
 * Storage: one JSON object in the "comma_client" SharedPreferences
 * (the [PendingPlaces] file), the lists serialized in the
 * snapshot's own shape so [CommaPlaces.parse] reads them back
 * unchanged — id, label (Home/Work) included.
 */
object CommaPlacesCache {

    private const val PREFS_NAME = "comma_client"
    private const val KEY_PLACES = "comma_places_cache_json"

    /** Serializes the two lists into the stored document. */
    fun toJson(
        favorites: List<NavDestination>,
        recents: List<NavDestination>
    ): JSONObject = JSONObject().apply {
        put("favorites", placesArray(favorites))
        put("recents", placesArray(recents))
    }

    /** Parses a stored document back into (favorites, recents); corrupt → empty. */
    fun parse(raw: String?): Pair<List<NavDestination>, List<NavDestination>> {
        if (raw.isNullOrEmpty()) return emptyList<NavDestination>() to emptyList()
        val json = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return emptyList<NavDestination>() to emptyList()
        }
        return CommaPlaces.parse(json.optJSONArray("favorites")) to
            CommaPlaces.parse(json.optJSONArray("recents"))
    }

    /** Persists the comma's latest lists as the phone's synced copy. */
    fun save(
        context: Context,
        favorites: List<NavDestination>,
        recents: List<NavDestination>
    ) {
        prefs(context).edit()
            .putString(KEY_PLACES, toJson(favorites, recents).toString())
            .apply()
    }

    /** The synced copy from the last connected session, if any. */
    fun load(context: Context): Pair<List<NavDestination>, List<NavDestination>> =
        parse(prefs(context).getString(KEY_PLACES, null))

    private fun placesArray(places: List<NavDestination>): JSONArray {
        val array = JSONArray()
        for (place in places) {
            array.put(JSONObject().apply {
                place.commaId?.let { put("id", it) }
                put("name", place.name)
                put("address", place.placeName)
                put("latitude", place.latitude)
                put("longitude", place.longitude)
                place.commaLabel?.let { put("label", it) }
            })
        }
        return array
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
