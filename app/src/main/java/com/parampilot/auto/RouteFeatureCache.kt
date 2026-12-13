package com.parampilot.auto

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.geometry.LatLng

/**
 * Persistent cache for OSM route-feature markers (stop signs +
 * traffic signals along a route), keyed by the route geometry
 * fingerprint + kind. Overpass is a free shared service: the same
 * route must never be re-queried on every app start / reroute
 * trigger, so a fetched marker set is reused for [TTL_MS] (signs
 * move rarely) and the store is bounded to [MAX_ENTRIES] route+kind entries
 * (40 routes x 2 kinds),
 * oldest evicted. An empty marker set is cached too — "OSM has
 * none along this route" is an answer, not a reason to re-ask.
 *
 * Pure encode/decode; prefs are the only Android touch.
 */
object RouteFeatureCache {

    private const val PREFS = "route_feature_cache"
    private const val KEY = "cache_json"

    const val TTL_MS = 30L * 24 * 60 * 60 * 1000
    const val MAX_ENTRIES = 80
    const val MAX_BLOB_BYTES = 512 * 1024

    fun cacheKey(routeFingerprint: String, kind: RouteFeatures.Kind): String =
        "${kind.name}|$routeFingerprint"

    fun isExpired(tsMs: Long, nowMs: Long): Boolean =
        tsMs <= 0L || nowMs - tsMs > TTL_MS || nowMs < tsMs - TTL_MS

    /** Markers JSON: [[lat, lon, alongRouteM], …]. */
    fun encodeMarkers(markers: List<RouteFeatures.Marker>): JSONArray {
        val arr = JSONArray()
        for (m in markers) {
            arr.put(
                JSONArray()
                    .put(m.position.latitude)
                    .put(m.position.longitude)
                    .put(m.alongRouteM)
            )
        }
        return arr
    }

    fun decodeMarkers(arr: JSONArray?, kind: RouteFeatures.Kind): List<RouteFeatures.Marker> {
        if (arr == null) return emptyList()
        val out = ArrayList<RouteFeatures.Marker>()
        for (i in 0 until arr.length()) {
            val row = arr.optJSONArray(i) ?: continue
            val lat = row.optDouble(0, Double.NaN)
            val lon = row.optDouble(1, Double.NaN)
            val along = row.optDouble(2, Double.NaN)
            if (!lat.isFinite() || !lon.isFinite() || !along.isFinite() ||
                lat !in -90.0..90.0 || lon !in -180.0..180.0 || along < 0.0
            ) continue
            out.add(RouteFeatures.Marker(kind, LatLng(lat, lon), along))
            if (out.size >= RouteFeatures.MAX_MARKERS) break
        }
        return out
    }

    /** Cached markers for this route+kind, or null on miss/expiry.
     *  A cached empty list is a real hit (returns empty, not null). */
    @Synchronized
    fun lookup(
        context: Context,
        routeFingerprint: String,
        kind: RouteFeatures.Kind,
        nowMs: Long = System.currentTimeMillis()
    ): List<RouteFeatures.Marker>? {
        val root = readRoot(context)
        val key = cacheKey(routeFingerprint, kind)
        val entry = root.optJSONObject(key) ?: return null
        if (isExpired(entry.optLong("ts", 0L), nowMs)) {
            root.remove(key)
            writeRoot(context, root)
            return null
        }
        return decodeMarkers(entry.optJSONArray("markers"), kind)
    }

    @Synchronized
    fun store(
        context: Context,
        routeFingerprint: String,
        kind: RouteFeatures.Kind,
        markers: List<RouteFeatures.Marker>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val root = readRoot(context)
        root.put(
            cacheKey(routeFingerprint, kind),
            JSONObject().put("ts", nowMs).put("markers", encodeMarkers(markers))
        )
        prune(root, nowMs)
        writeRoot(context, root)
    }

    /** Both kinds in one blob parse (null value = miss). */
    @Synchronized
    fun lookupBoth(
        context: Context,
        routeFingerprint: String,
        nowMs: Long = System.currentTimeMillis()
    ): Map<RouteFeatures.Kind, List<RouteFeatures.Marker>?> {
        val root = readRoot(context)
        var dirty = false
        val out = RouteFeatures.Kind.entries.associateWith { kind ->
            val key = cacheKey(routeFingerprint, kind)
            val entry = root.optJSONObject(key)
            when {
                entry == null -> null
                isExpired(entry.optLong("ts", 0L), nowMs) -> {
                    root.remove(key); dirty = true; null
                }
                else -> decodeMarkers(entry.optJSONArray("markers"), kind)
            }
        }
        if (dirty) writeRoot(context, root)
        return out
    }

    /** Both kinds in one blob serialize. */
    @Synchronized
    fun storeBoth(
        context: Context,
        routeFingerprint: String,
        byKind: Map<RouteFeatures.Kind, List<RouteFeatures.Marker>>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (byKind.isEmpty()) return
        val root = readRoot(context)
        for ((kind, markers) in byKind) {
            root.put(
                cacheKey(routeFingerprint, kind),
                JSONObject().put("ts", nowMs).put("markers", encodeMarkers(markers))
            )
        }
        prune(root, nowMs)
        writeRoot(context, root)
    }

    /** Drop expired entries, then oldest-first down to the entry
     *  cap AND the byte cap — eviction, never a silent write-drop
     *  once the blob is full. */
    fun prune(root: JSONObject, nowMs: Long) {
        // Sort once by age; evict expired, then oldest until both
        // caps fit. Byte size is UTF-8, matching prefs storage.
        val byAge = root.keys().asSequence().toList()
            .sortedBy { root.optJSONObject(it)?.optLong("ts", 0L) ?: 0L }
        var idx = 0
        while (idx < byAge.size &&
            isExpired(root.optJSONObject(byAge[idx])?.optLong("ts", 0L) ?: 0L, nowMs)
        ) {
            root.remove(byAge[idx]); idx++
        }
        while (root.length() > MAX_ENTRIES && idx < byAge.size) {
            root.remove(byAge[idx]); idx++
        }
        while (idx < byAge.size &&
            root.toString().toByteArray(Charsets.UTF_8).size > MAX_BLOB_BYTES
        ) {
            root.remove(byAge[idx]); idx++
        }
    }

    private fun readRoot(context: Context): JSONObject {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return JSONObject()
        // Oversized legacy blob: parse it anyway (prune evicts on
        // next write) instead of wiping every cached route.
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun writeRoot(context: Context, root: JSONObject) {
        prune(root, System.currentTimeMillis())
        val raw = root.toString()
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_BLOB_BYTES) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, raw).apply()
    }
}
