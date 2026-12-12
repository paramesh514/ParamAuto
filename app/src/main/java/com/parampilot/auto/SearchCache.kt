package com.parampilot.auto

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.floor

/**
 * Persistent cache for destination search results (I-08 identity).
 *
 * A cached answer is only valid for the context that produced it, so
 * the key carries all of it: normalized query + scope (phone search
 * vs a specific comma — results, ranking and temporary suggestion
 * ids differ) + a proximity bucket (~11 km grid; "coffee" near home
 * and "coffee" across the state are different searches). Legacy
 * query-only entries have unknown identity and are pruned, never
 * served.
 *
 * Bounds/TTL: query entries live [QUERY_TTL_MS], resolved places
 * [RESOLVED_TTL_MS]; at most [MAX_ENTRIES] queries and
 * [MAX_RESOLVED] resolved places (oldest evicted, resolved records
 * included — they used to be exempt and grew forever), at most
 * [MAX_RESULTS_PER_ENTRY] rows each, and the whole blob is capped
 * at [MAX_BLOB_BYTES].
 *
 * Temporary identities are never persisted: session tokens and
 * comma search-suggestion ids are bound to a live search session,
 * so caching them only produced stale, unselectable rows.
 * Coordinate resolution is keyed by stable place id only — the old
 * same-name fill could hand a chain location the coordinates of a
 * different branch with the same name.
 */
object SearchCache {

    private const val PREFS = "search_cache"
    private const val KEY_CACHE = "cache_json"
    private const val QUERY_PREFIX = "q|"
    private const val RESOLVED_PREFIX = "resolved:"

    const val MAX_ENTRIES = 200
    const val MAX_RESOLVED = 200
    const val MAX_RESULTS_PER_ENTRY = 20
    const val MAX_BLOB_BYTES = 512 * 1024
    const val QUERY_TTL_MS = 7L * 24 * 60 * 60 * 1000
    const val RESOLVED_TTL_MS = 30L * 24 * 60 * 60 * 1000

    @Volatile
    private var memoryRoot: JSONObject? = null

    fun normalize(query: String): String =
        query.trim().lowercase().replace(Regex("\\s+"), " ")

    /**
     * Stable comma scope (review H4): keyed by the comma's Galaxy
     * device slug when known — the SAME comma keeps one scope
     * across Local/Bluetooth/Cloud, and different commas don't
     * collide on "127.0.0.1" (Bluetooth) or a DHCP address. With
     * no device link known, the single paired comma is
     * "comma:paired" (still transport-independent).
     */
    fun commaScope(galaxyUrl: String?): String {
        val url = galaxyUrl?.trim()?.lowercase().orEmpty()
        if (!GalaxyCloudHost.isCloudEndpoint(url)) return "comma:paired"
        val slug = url.substringAfter("galaxy.firestar.link")
            .trim('/').substringBefore('/').substringBefore('?')
        return if (slug.isEmpty()) "comma:paired" else "comma:$slug"
    }

    /** [commaScope] from the stored device link, if any. */
    fun commaScopeForContext(context: Context?): String {
        val prefs = context?.getSharedPreferences("comma_client", Context.MODE_PRIVATE)
            ?: return commaScope(null)
        val dedicated = prefs.getString("galaxy_url", null)
        if (!dedicated.isNullOrBlank()) return commaScope(dedicated)
        val saved = prefs.getString("comma_ip", null)
        return commaScope(saved?.takeIf { GalaxyCloudHost.isCloudEndpoint(it) })
    }

    /** Scope identity: "phone" or "comma:<device>" (sanitized). */
    fun sanitizeScope(scope: String): String =
        scope.trim().lowercase().replace(Regex("[^a-z0-9:./_-]"), "_")
            .ifEmpty { "phone" }

    /** ~11 km proximity bucket, or "none" without a fix. */
    fun proximityBucket(lat: Double?, lng: Double?): String {
        if (lat == null || lng == null || lat.isNaN() || lng.isNaN()) return "none"
        return "${floor(lat * 10).toInt()},${floor(lng * 10).toInt()}"
    }

    /** The full cache identity for one search context. Pure. */
    fun cacheKey(
        query: String,
        scope: String = "phone",
        lat: Double? = null,
        lng: Double? = null
    ): String =
        QUERY_PREFIX + sanitizeScope(scope) + "|" +
            proximityBucket(lat, lng) + "|" + normalize(query)

    fun isExpired(tsMs: Long, nowMs: Long, ttlMs: Long): Boolean =
        tsMs <= 0L || nowMs - tsMs > ttlMs

    /** Exact-context lookup. Returns null on a miss or stale entry. */
    @Synchronized
    fun lookup(
        context: Context,
        query: String,
        lat: Double? = null,
        lng: Double? = null,
        scope: String = "phone"
    ): List<NavDestination>? {
        if (normalize(query).isEmpty()) return null
        val root = readRoot(context)
        val key = cacheKey(query, scope, lat, lng)
        val entry = root.optJSONObject(key) ?: return null
        if (isExpired(entry.optLong("ts", 0L), System.currentTimeMillis(), QUERY_TTL_MS)) {
            root.remove(key)
            writeRoot(context, root)
            return null
        }
        val rows = parseResults(entry.optJSONArray("results"))
            ?.map { applyResolved(root, it) }
            // A cached comma suggestion without coordinates or a
            // live session id can never be selected; serving it
            // only produces a dead row. Treat as a miss instead.
            ?.filter { it.hasCoordinates || it.source != "comma" }
        return rows?.takeIf { it.isNotEmpty() }
    }

    /** Stores a successful network search under its full identity. */
    @Synchronized
    fun put(
        context: Context,
        query: String,
        results: List<NavDestination>,
        source: String = "comma",
        lat: Double? = null,
        lng: Double? = null,
        scope: String = "phone"
    ) {
        if (normalize(query).isEmpty() || results.isEmpty()) return
        val root = readRoot(context)
        val arr = JSONArray()
        for (d in results.take(MAX_RESULTS_PER_ENTRY)) {
            arr.put(JSONObject().apply {
                put("name", d.name)
                put("placeName", d.placeName)
                put("latitude", d.latitude)
                put("longitude", d.longitude)
                put("source", source)
                // Stable ids only: never a session token, and never
                // a comma suggestion id (temporary, session-bound).
                if (d.mapboxId != null && !(source == "comma" && !d.hasCoordinates)) {
                    put("mapboxId", d.mapboxId)
                }
                if (d.googlePlaceId != null) put("googlePlaceId", d.googlePlaceId)
                if (d.distanceM != null) put("distanceM", d.distanceM)
            })
        }
        root.put(cacheKey(query, scope, lat, lng), JSONObject().apply {
            put("ts", System.currentTimeMillis())
            put("results", arr)
        })
        prune(root)
        writeRoot(context, root)
    }

    /**
     * Local-only filtering over cached entries in [scope] (null =
     * any scope), for while-typing display. No network work.
     */
    @Synchronized
    fun filterCached(
        context: Context,
        query: String,
        limit: Int = 6,
        scope: String? = null
    ): List<NavDestination> {
        val key = normalize(query)
        if (key.length < 2) return emptyList()
        val root = readRoot(context)
        val now = System.currentTimeMillis()
        val scopePrefix = scope?.let { QUERY_PREFIX + sanitizeScope(it) + "|" }
        val exact = mutableListOf<NavDestination>()
        val partial = mutableListOf<NavDestination>()
        val seen = mutableSetOf<String>()

        fun consider(dest: NavDestination, bucket: MutableList<NavDestination>) {
            val id = "${dest.name.lowercase()}|${dest.latitude}|${dest.longitude}"
            if (seen.add(id)) bucket.add(dest)
        }

        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!k.startsWith(QUERY_PREFIX)) continue
            if (scopePrefix != null && !k.startsWith(scopePrefix)) continue
            val entryQuery = k.substringAfterLast("|")
            val entry = root.optJSONObject(k) ?: continue
            if (isExpired(entry.optLong("ts", 0L), now, QUERY_TTL_MS)) continue
            val results = parseResults(entry.optJSONArray("results"))
                ?.map { applyResolved(root, it) }
                ?.filter { it.hasCoordinates || it.source != "comma" }
                ?: continue
            when {
                entryQuery == key -> results.forEach { consider(it, exact) }
                entryQuery.contains(key) -> results.forEach { consider(it, partial) }
                else -> results.forEach { d ->
                    if (d.name.lowercase().contains(key) ||
                        d.placeName.lowercase().contains(key)
                    ) {
                        consider(d, partial)
                    }
                }
            }
        }
        return (exact + partial).take(limit)
    }

    /** Stable resolution id for a place, or null when it has none. */
    fun stableId(dest: NavDestination): String? =
        dest.mapboxId?.takeIf { it.isNotBlank() }
            ?: dest.googlePlaceId?.takeIf { it.isNotBlank() }?.let { "g:$it" }

    /**
     * Persists resolved coordinates under the place's stable id
     * only (I-08: no same-name record, no same-name fill — chains
     * share names across locations). No-op without a stable id.
     */
    @Synchronized
    fun putResolved(context: Context, dest: NavDestination) {
        if (!dest.hasCoordinates) return
        val id = stableId(dest) ?: return
        val root = readRoot(context)
        root.put(RESOLVED_PREFIX + id, JSONObject().apply {
            put("ts", System.currentTimeMillis())
            put("name", dest.name)
            put("placeName", dest.placeName)
            put("latitude", dest.latitude)
            put("longitude", dest.longitude)
            if (!dest.mapboxId.isNullOrBlank()) put("mapboxId", dest.mapboxId)
            if (!dest.googlePlaceId.isNullOrBlank()) {
                put("googlePlaceId", dest.googlePlaceId)
            }
        })
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!k.startsWith(QUERY_PREFIX)) continue
            val arr = root.optJSONObject(k)?.optJSONArray("results") ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rowId = o.optString("mapboxId", "").ifEmpty { null }
                    ?: o.optString("googlePlaceId", "").ifEmpty { null }
                        ?.let { "g:$it" }
                if (rowId != null && rowId == id) {
                    o.put("latitude", dest.latitude)
                    o.put("longitude", dest.longitude)
                }
            }
        }
        prune(root)
        writeRoot(context, root)
    }

    @Synchronized
    fun resolvedPlaceCount(context: Context): Int =
        countDistinctResolved(readRoot(context))

    fun countDistinctResolved(root: JSONObject): Int {
        val seen = HashSet<String>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!k.startsWith(RESOLVED_PREFIX)) continue
            val rec = root.optJSONObject(k) ?: continue
            val lat = rec.optDouble("latitude", 0.0)
            val lng = rec.optDouble("longitude", 0.0)
            if (lat == 0.0 && lng == 0.0) continue
            seen.add("${rec.optString("name", "")}|$lat,$lng")
        }
        return seen.size
    }

    /**
     * Resolved destination for a stable place [id] (Mapbox id, or
     * "g:<googlePlaceId>"), or null. Names are not identities.
     */
    @Synchronized
    fun findResolved(context: Context, id: String): NavDestination? {
        if (id.isBlank()) return null
        val root = readRoot(context)
        val rec = root.optJSONObject(RESOLVED_PREFIX + id)
        if (rec != null &&
            !isExpired(rec.optLong("ts", 0L), System.currentTimeMillis(), RESOLVED_TTL_MS)
        ) {
            val lat = rec.optDouble("latitude", 0.0)
            val lng = rec.optDouble("longitude", 0.0)
            if (lat != 0.0 || lng != 0.0) {
                return NavDestination(
                    name = rec.optString("name", ""),
                    placeName = rec.optString("placeName", ""),
                    latitude = lat,
                    longitude = lng,
                    mapboxId = rec.optString("mapboxId", "").takeIf { it.isNotEmpty() },
                    googlePlaceId = rec.optString("googlePlaceId", "")
                        .takeIf { it.isNotEmpty() }
                )
            }
        }
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!k.startsWith(QUERY_PREFIX)) continue
            val entry = root.optJSONObject(k) ?: continue
            val results = parseResults(entry.optJSONArray("results")) ?: continue
            for (d in results) {
                if (stableId(d) == id && d.hasCoordinates) return d
            }
        }
        return null
    }

    fun findResolved(context: Context, dest: NavDestination): NavDestination? =
        stableId(dest)?.let { findResolved(context, it) }

    @Synchronized
    fun applyResolved(dest: NavDestination): NavDestination {
        if (dest.hasCoordinates) return dest
        val root = memoryRoot ?: return dest
        return applyResolved(root, dest)
    }

    @Synchronized
    fun applyResolved(context: Context, dest: NavDestination): NavDestination {
        if (dest.hasCoordinates) return dest
        return applyResolved(readRoot(context), dest)
    }

    /** Fills coordinates from the stable-id resolved record only. */
    fun applyResolved(root: JSONObject, dest: NavDestination): NavDestination {
        if (dest.hasCoordinates) return dest
        val id = stableId(dest) ?: return dest
        val rec = root.optJSONObject(RESOLVED_PREFIX + id) ?: return dest
        if (isExpired(rec.optLong("ts", 0L), System.currentTimeMillis(), RESOLVED_TTL_MS)) {
            return dest
        }
        val lat = rec.optDouble("latitude", 0.0)
        val lng = rec.optDouble("longitude", 0.0)
        if (lat == 0.0 && lng == 0.0) return dest
        val addr = rec.optString("placeName", "")
        return dest.copy(
            latitude = lat,
            longitude = lng,
            placeName = if (dest.placeName.isNotBlank() && dest.placeName != dest.name) {
                dest.placeName
            } else {
                addr.ifEmpty { dest.placeName }
            }
        )
    }

    private fun parseResults(arr: JSONArray?): List<NavDestination>? {
        if (arr == null) return null
        val out = ArrayList<NavDestination>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                NavDestination(
                    name = o.optString("name", ""),
                    placeName = o.optString("placeName", ""),
                    latitude = o.optDouble("latitude", 0.0),
                    longitude = o.optDouble("longitude", 0.0),
                    mapboxId = if (o.has("mapboxId")) o.optString("mapboxId") else null,
                    googlePlaceId = if (o.has("googlePlaceId")) {
                        o.optString("googlePlaceId")
                    } else {
                        null
                    },
                    // Session tokens are never read back (I-08).
                    sessionToken = null,
                    distanceM = if (o.has("distanceM")) o.optDouble("distanceM") else null,
                    source = o.optString("source", "")
                )
            )
        }
        return out
    }

    /**
     * Eviction (I-08): expired entries of BOTH kinds, legacy
     * identity-less keys, per-kind caps (oldest first), and the
     * whole-blob byte cap.
     */
    private fun prune(root: JSONObject) {
        val now = System.currentTimeMillis()
        val queries = mutableListOf<Pair<String, Long>>()
        val resolved = mutableListOf<Pair<String, Long>>()
        val keysList = mutableListOf<String>()
        val keys = root.keys()
        while (keys.hasNext()) keysList.add(keys.next())
        for (k in keysList) {
            val ts = root.optJSONObject(k)?.optLong("ts", 0L) ?: 0L
            when {
                k.startsWith(QUERY_PREFIX) ->
                    if (isExpired(ts, now, QUERY_TTL_MS)) root.remove(k)
                    else queries.add(k to ts)
                k.startsWith(RESOLVED_PREFIX) ->
                    if (isExpired(ts, now, RESOLVED_TTL_MS)) root.remove(k)
                    else resolved.add(k to ts)
                else -> root.remove(k) // legacy query-only identity
            }
        }
        fun cap(entries: MutableList<Pair<String, Long>>, max: Int) {
            if (entries.size > max) {
                entries.sortBy { it.second }
                for (i in 0 until entries.size - max) root.remove(entries[i].first)
            }
        }
        cap(queries, MAX_ENTRIES)
        cap(resolved, MAX_RESOLVED)
        // Blob cap: evict oldest (either kind) until under budget.
        var guard = 0
        while (root.toString().length > MAX_BLOB_BYTES && guard++ < 1000) {
            val all = (queries + resolved)
                .filter { root.has(it.first) }
                .minByOrNull { it.second } ?: break
            root.remove(all.first)
        }
    }

    private fun readRoot(context: Context): JSONObject {
        memoryRoot?.let { return it }
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CACHE, null)
        val parsed = if (raw.isNullOrEmpty()) {
            JSONObject()
        } else {
            try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
        }
        memoryRoot = parsed
        return parsed
    }

    private fun writeRoot(context: Context, root: JSONObject) {
        memoryRoot = root
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_CACHE, root.toString()).apply()
    }
}
