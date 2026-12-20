package com.parampilot.auto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import java.net.HttpURLConnection
import java.net.URL

/**
 * Comma-primary map tile provider with cellular fallback (Section 3.1 & 3.4).
 *
 * Primary (Comma Local Storage):
 * - Fetches raster tiles directly from comma via GET /api/navigation/map/tiles/{z}/{x}/{y}.png?theme={theme}
 * - Zero cellular data cost, ultra-low latency (<15ms), works offline
 * - Skipped on BLE (TransportType.BLUETOOTH) because BLE returns 501 Not Implemented.
 *
 * Fallback (Cellular Network):
 * - If on BLE, comma disconnected, or comma returns 404/503/timeout (>600ms),
 *   falls back to OpenStreetMap standard raster tiles (tile.openstreetmap.org).
 *   CARTO basemaps used to serve here, but they now demand an API key and
 *   return watermarked "API KEY REQUIRED" tiles with HTTP 200 (field report,
 *   2026-11-03; re-verified live 2026-11-20: the voyager and dark_all tiles
 *   are byte-identical for every tile — 2,049 B / 2,513 B static watermark
 *   PNGs, not maps). A 200 that is not a map must never be accepted as one,
 *   so CARTO is gone from this path entirely: the fallback is OSM only.
 *   OSM needs no key, so the Android Auto map loads with no comma and no
 *   saved Mapbox/Google key (Google Play compliance, 2026-11-20: vc37 was
 *   flagged because the Auto map failed to load for a keyless reviewer).
 */
class MapTileProvider(
    private val getBaseUrl: () -> String? = {
        NavStateManager.commaIp?.let { SgGalaxyClient.baseUrlFor(it) }
    },
    // Byte-capped at 24 MB (audit finding 49; was 128 tiles by count).
    private val memoryCache: LruCache<String, Bitmap> =
        object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }
) {
    private val comma404Tiles = java.util.Collections.synchronizedSet(HashSet<String>())

    init { MemoryTrimPolicy.register(memoryCache) }

    companion object {
        private const val TAG = "MapTileProvider"

        /**
         * Key-free tile URL for the cellular fallback (OpenStreetMap
         * standard raster tiles). No key, no account, no session: this
         * is what the Android Auto map loads on when there is no comma
         * and no saved Mapbox/Google key (Google Play compliance,
         * 2026-11-20). Pure function so the no-key fallback is
         * unit-testable without network (OsmAutoMapTest).
         */
        fun osmTileUrl(z: Int, x: Int, y: Int): String =
            "https://tile.openstreetmap.org/$z/$x/$y.png"
    }

    /** One stitch = one provider (Paramesh, 2026-12-19: "Don't show
     *  half and half on the screen, show one map provider"). A tile
     *  request names its provider and NEVER falls back per-tile to
     *  the other one: per-tile fallback stitched comma tiles beside
     *  OSM tiles in one frame, split down the middle of the car
     *  screen. Fallback happens per-FRAME in the renderer's plan
     *  (MapSourceChoice.aaPlan): comma stitch, then OSM stitch. */
    enum class TileSource(val diskSource: String) {
        COMMA(CommaTileDiskCache.SOURCE_COMMA),
        OSM(CommaTileDiskCache.SOURCE_OSM)
    }

    data class TileResult(val bitmap: Bitmap, val isCommaLocal: Boolean)


    fun getTileResult(z: Int, x: Int, y: Int, isNight: Boolean, source: TileSource): TileResult? {
        // Memory cache first (provider-scoped key), then disk.
        val theme = if (isNight) "dark" else "light"
        val key = "$source/$z/$x/$y-$theme"
        memoryCache.get(key)?.takeIf { !it.isRecycled }?.let {
            return TileResult(it, isCommaLocal = source == TileSource.COMMA)
        }

        // Phone disk cache, scoped to this provider only.
        val diskBitmap = CommaTileDiskCache.getTileBitmap(z, x, y, theme, source.diskSource)
        if (diskBitmap != null && !diskBitmap.isRecycled) {
            memoryCache.put(key, diskBitmap)
            return TileResult(diskBitmap, isCommaLocal = source == TileSource.COMMA)
        }
        if (source == TileSource.OSM) {
            val fallback = fetchOsmTile(z, x, y, isNight) ?: return null
            memoryCache.put(key, fallback)
            return TileResult(fallback, isCommaLocal = false)
        }

        // COMMA source: fetch from comma on LAN/hotspot, cache scoped.
        val commaBaseUrl = getBaseUrl()
        val isCommaLan = NavStateManager.activeTransport != NavStateManager.TransportType.BLUETOOTH &&
            NavStateManager.commaFound && !commaBaseUrl.isNullOrBlank() && !comma404Tiles.contains(key)
        if (isCommaLan) {
            try {
                val tilePath = "$commaBaseUrl/api/navigation/map/tiles/$z/$x/$y.png?theme=$theme"
                val url = URL(tilePath)
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 1000
                    readTimeout = 1000
                    GalaxyCloudSession.currentLocalToken()?.let { token ->
                        setRequestProperty("Cookie", "${GalaxyCloudSession.COOKIE_NAME}=$token")
                    }
                }
                try {
                    val code = conn.responseCode
                    if (code == 200) {
                        val bytes = conn.inputStream.use { it.readBytes() }
                        // Save tile bytes to phone internal storage
                        CommaTileDiskCache.putTileBytes(
                            z, x, y, theme, bytes, source.diskSource)

                        val opts = BitmapFactory.Options().apply {
                            inPreferredConfig = Bitmap.Config.RGB_565
                        }
                        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                        if (bitmap != null) {
                            memoryCache.put(key, bitmap)
                            Log.d(TAG, "Comma local tile loaded and cached to phone: $z/$x/$y")
                            return TileResult(bitmap, isCommaLocal = true)
                        }
                    } else {
                        if (code == 404) { if (comma404Tiles.size < 2048) comma404Tiles.add(key) }
                        Log.w(TAG, "Comma tile HTTP $code for $z/$x/$y")
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                Log.d(TAG, "Comma tile fetch error ($z/$x/$y): ${e.message}")
                // Comma unavailable or tile not cached locally; fall through to cellular fallback
            }
        }

        // COMMA source with no comma tile: null. The frame-level
        // plan falls through to a whole OSM stitch; this tile is
        // never silently replaced by an OSM tile (one provider).
        return null
    }

    private fun fetchOsmTile(z: Int, x: Int, y: Int, isNight: Boolean): Bitmap? {
        // OSM standard tiles ONLY. CARTO was tried first here until
        // 2026-11-20 and poisoned the fallback: its basemaps now demand
        // an API key and answer every tile with HTTP 200 carrying the
        // same static "API KEY REQUIRED" watermark PNG, which this code
        // accepted as a valid tile — the stitch "succeeded" with blank
        // watermark tiles and OSM was never tried. That is the map a
        // keyless Play reviewer saw (vc37 compliance flag, 2026-11-20).
        // OSM is key-free, so it is the whole fallback now; there is no
        // second source to try when it fails.
        return fetchTileFromUrl(osmTileUrl(z, x, y), z, x, y, isNight)
    }

    private fun fetchTileFromUrl(urlStr: String, z: Int, x: Int, y: Int, isNight: Boolean): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            UsageCounters.count(UsageCounters.OSM_TILES)
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 3000
                setRequestProperty("User-Agent", "ParamAuto/1.0")
            }
            if (conn.responseCode == 200) {
                val bytes = conn.inputStream.use { it.readBytes() }
                val theme = if (isNight) "dark" else "light"
                // Cache tile permanently to phone disk so future loads are instantaneous (<1ms)
                CommaTileDiskCache.putTileBytes(
                    z, x, y, theme, bytes, TileSource.OSM.diskSource)
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            } else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun clearCache() {
        memoryCache.evictAll()
        comma404Tiles.clear()
    }
}

