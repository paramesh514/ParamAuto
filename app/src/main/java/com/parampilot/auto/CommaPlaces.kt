package com.parampilot.auto

import org.json.JSONArray

/**
 * Parser + derivations for the comma's own place lists (Feature 8;
 * Addendum 158 made them the app's ONLY searched/saved places store —
 * the phone-side starred/recents memory is gone). The nav status
 * snapshot's "recents" and "favorites" arrays hold destination dicts
 * in the same shape as the snapshot's destination ({id, name, address,
 * latitude, longitude, label?}). Entries without a usable name or
 * valid coordinates can never be sent anywhere, so they are skipped;
 * each list is capped so the search UI stays a short, tappable list.
 *
 * Home and Work are not a separate system on the comma: they are
 * favorites carrying label "home" / "work" (at most one each — the
 * server moves the label), and the snapshot already sorts them first.
 */
object CommaPlaces {

    const val MAX_PLACES = 10

    const val LABEL_HOME = "home"
    const val LABEL_WORK = "work"

    fun parse(array: JSONArray?): List<NavDestination> {
        if (array == null) return emptyList()
        val out = ArrayList<NavDestination>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val name = obj.optString("name", "").trim()
            if (name.isEmpty()) continue
            val lat = obj.optDouble("latitude", obj.optDouble("lat", Double.NaN))
            val lng = obj.optDouble("longitude", obj.optDouble("lng", Double.NaN))
            if (lat.isNaN() || lng.isNaN()) continue
            if (lat == 0.0 && lng == 0.0) continue
            if (lat !in -90.0..90.0 || lng !in -180.0..180.0) continue
            val address = obj.optString("address", "")
                .ifEmpty { obj.optString("placeName", "") }
                .ifEmpty { name }
            out.add(
                NavDestination(
                    name = name,
                    placeName = address,
                    latitude = lat,
                    longitude = lng,
                    source = "comma",
                    commaId = obj.optString("id", "").takeIf { it.isNotEmpty() },
                    commaLabel = obj.optString("label", "")
                        .takeIf { it == LABEL_HOME || it == LABEL_WORK }
                )
            )
        }
        // Cap AFTER dedupe (agy finding F3): capping the raw list
        // first dropped unique places past the cap and hid stronger
        // duplicates that arrived later in the array.
        return dedupe(out).take(MAX_PLACES)
    }

    /**
     * Whether two places are the same LOCATION, ignoring names:
     * both carry coordinates within the [NavDestination.isSameAs]
     * tolerance. Name-blind on purpose (Addendum 180): the merge
     * must recognize "the same place under a different name" —
     * isSameAs would call those different places.
     */
    fun sameLocation(a: NavDestination, b: NavDestination): Boolean {
        if (!a.hasCoordinates || !b.hasCoordinates) return false
        return kotlin.math.abs(a.latitude - b.latitude) < 0.0003 &&
            kotlin.math.abs(a.longitude - b.longitude) < 0.0003
    }

    /**
     * One entry per location (Addendum 180, Param 2026-12-05:
     * "Comma and App should use same one. No duplicates"). The
     * comma's own lists can carry the same place more than once
     * (saved under two ids, or a labeled Home next to a plain
     * favorite of the same address); every consumer reads the
     * deduped list. The survivor is the strongest entry — a
     * labeled (home/work) one first, then one carrying a comma
     * id, then the first occurrence — kept at the first
     * occurrence's position.
     */
    fun dedupe(places: List<NavDestination>): List<NavDestination> {
        if (places.size < 2) return places
        val out = ArrayList<NavDestination>(places.size)
        for (place in places) {
            val idx = out.indexOfFirst { sameLocation(it, place) }
            if (idx < 0) {
                out.add(place)
            } else if (strength(place) > strength(out[idx])) {
                out[idx] = place
            }
        }
        return out
    }

    /** Label counts double, carrying a comma id adds one (agy F3). */
    private fun strength(place: NavDestination): Int =
        (if (place.commaLabel != null) 2 else 0) +
            (if (!place.commaId.isNullOrBlank()) 1 else 0)

    /** The favorite labeled Home, or null when the comma has none. */
    fun home(favorites: List<NavDestination>): NavDestination? =
        favorites.firstOrNull { it.commaLabel == LABEL_HOME }

    /** The favorite labeled Work, or null when the comma has none. */
    fun work(favorites: List<NavDestination>): NavDestination? =
        favorites.firstOrNull { it.commaLabel == LABEL_WORK }

    /** The saved favorite that is [dest]'s place, if it is saved. */
    fun favoriteFor(
        favorites: List<NavDestination>,
        dest: NavDestination
    ): NavDestination? = favorites.firstOrNull { it.isSameAs(dest) }

    /** Whether [dest]'s place is among the comma's saved favorites. */
    fun isFavorite(
        favorites: List<NavDestination>,
        dest: NavDestination
    ): Boolean = favoriteFor(favorites, dest) != null

    /**
     * Local text matches over comma places (favorites + recents) for a
     * typed query — the instant, zero-network rows shown while a search
     * runs. Replaces the old phone-side starred matches.
     */
    fun matches(places: List<NavDestination>, query: String): List<NavDestination> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return places.filter {
            it.name.contains(q, ignoreCase = true) ||
                it.placeName.contains(q, ignoreCase = true)
        }
    }

    /**
     * Picks the comma-search match for a place the phone could not
     * resolve itself (e.g. a cached Mapbox suggestion tapped while no
     * phone Mapbox token is set): an exact name match wins; otherwise
     * the comma's own first result — its ranking is the device's, not
     * a guess made here. Null only when the comma found nothing.
     */
    fun bestMatch(matches: List<NavDestination>, name: String): NavDestination? {
        if (matches.isEmpty()) return null
        val wanted = name.trim()
        return matches.firstOrNull { it.name.trim().equals(wanted, ignoreCase = true) }
            ?: matches.first()
    }
}
