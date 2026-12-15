package com.parampilot.auto

import java.net.URLDecoder

/**
 * What a share (Feature 11) resolved to: a text query to run through the
 * existing search path, a coordinate pair to send directly, a link the
 * phone must expand first (Feature 11 extension, 2026-11-18: short
 * links are followed on the PHONE and re-parsed — Param: "Don't want
 * risk comma side. Do in phone", so nothing is sent to the comma's
 * share resolver), or nothing readable at all.
 */
sealed class SharedTarget {
    data class Query(val text: String) : SharedTarget()
    data class Coords(val latitude: Double, val longitude: Double, val label: String?) : SharedTarget()
    data class Link(val url: String) : SharedTarget()
    /** Multi-stop trip (Google /dir/ with waypoints), in order. */
    data class MultiStop(val stops: List<WaypointQueue.Stop>) : SharedTarget()
    object Unreadable : SharedTarget()
}

/**
 * Pure parser for text shared into the app via ACTION_SEND (a place shared
 * from Maps, a browser, a message) and for VIEW intents (geo: URIs and
 * maps links from other apps). No I/O: Google place/directions, Apple
 * Maps and Waze links are read from their URL parameters directly, and
 * a bare short link is never guessed at — it comes back as
 * [SharedTarget.Link] so the caller can expand it on the phone
 * (LinkExpander) and parse the result again.
 */
object SharedTextParser {

    private val URL_REGEX = Regex("""https?://\S+""")
    private val COORD_REGEX = Regex("""(-?\d{1,3}\.\d+)\s*,\s*(-?\d{1,3}\.\d+)""")

    fun parse(text: String?): SharedTarget {
        var raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return SharedTarget.Unreadable
        if (raw.contains("bogala.in/paramauto", ignoreCase = true)) {
            val query = raw.substringAfter('?', "").substringBefore('#')
            val q = query.split('&').firstNotNullOfOrNull {
                if (it.startsWith("q=")) try {
                    java.net.URLDecoder.decode(it.substring(2), "UTF-8")
                } catch (_: Exception) { null } else null
            }
            return if (q.isNullOrBlank()) SharedTarget.Unreadable
            else parse(q)
        }

        val url = URL_REGEX.find(raw)?.value?.trimEnd('.', ',', ')')
        if (url != null) {
            when {
                isShortLink(url) -> {
                    // The surrounding text (if any) is usable locally;
                    // a bare short link comes back as Link so the
                    // caller expands it on the phone and re-parses.
                    val rest = raw.replace(url, "").trim()
                    if (rest.isEmpty()) return SharedTarget.Link(url)
                    raw = rest
                }
                isMapsUrl(url) -> {
                    mapsTargetFromUrl(url)?.let { return it }
                    val rest = raw.replace(url, "").trim()
                    if (rest.isEmpty()) return SharedTarget.Link(url)
                    raw = rest
                }
                isAppleMapsUrl(url) -> {
                    appleMapsTarget(url)?.let { return it }
                    val rest = raw.replace(url, "").trim()
                    if (rest.isEmpty()) return SharedTarget.Link(url)
                    raw = rest
                }
                isWazeUrl(url) -> {
                    wazeTarget(url)?.let { return it }
                    val rest = raw.replace(url, "").trim()
                    if (rest.isEmpty()) return SharedTarget.Link(url)
                    raw = rest
                }
            }
        }

        COORD_REGEX.find(raw)?.let { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lng = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lng != null && lat in -90.0..90.0 && lng in -180.0..180.0) {
                val label = raw.replace(m.value, "")
                    .replace(URL_REGEX, "")
                    .lines().map { it.trim().trim(',', '·', '-') }
                    .filter { it.isNotEmpty() }
                    .joinToString(", ")
                    .ifEmpty { null }
                return SharedTarget.Coords(lat, lng, label)
            }
        }

        // Plain text: join lines into one query, skipping any line that is
        // just a URL.
        val query = raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("http://") && !it.startsWith("https://") }
            .joinToString(", ")
        return if (query.isNotEmpty()) SharedTarget.Query(query) else SharedTarget.Unreadable
    }

    private fun isShortLink(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("goo.gl/") || lower.contains("maps.app.goo.gl") ||
            lower.contains("bit.ly/") || lower.contains("t.co/")
    }

    private fun isAppleMapsUrl(url: String): Boolean =
        url.lowercase().contains("maps.apple.com")

    private fun isWazeUrl(url: String): Boolean =
        url.lowercase().contains("waze.com/")

    /** Decoded query parameters of a URL, by key. */
    private fun queryParams(url: String): Map<String, String> {
        val queryPart = url.substringAfter('?', "")
        if (queryPart.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in queryPart.split('&')) {
            val key = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            if (key.isNotEmpty() && value.isNotEmpty()) out[key] = decode(value)
        }
        return out
    }

    /** A "lat,lng" text as Coords, or null when it isn't one. */
    private fun coordsFromText(text: String): SharedTarget.Coords? {
        val m = COORD_REGEX.find(text) ?: return null
        val lat = m.groupValues[1].toDoubleOrNull() ?: return null
        val lng = m.groupValues[2].toDoubleOrNull() ?: return null
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
        return SharedTarget.Coords(lat, lng, null)
    }

    /**
     * Apple Maps links (2026-11-18, read on the phone): daddr is a
     * directions destination, ll the map center, q a place or
     * coordinates, address a plain address.
     */
    private fun appleMapsTarget(url: String): SharedTarget? {
        val params = queryParams(url)
        params["daddr"]?.takeIf { it.isNotBlank() }?.let { dest ->
            return coordsFromText(dest) ?: SharedTarget.Query(dest)
        }
        params["ll"]?.let { ll ->
            coordsFromText(ll)?.let { return it }
        }
        params["q"]?.takeIf { it.isNotBlank() }?.let { q ->
            return coordsFromText(q) ?: SharedTarget.Query(q)
        }
        params["address"]?.takeIf { it.isNotBlank() }?.let {
            return SharedTarget.Query(it)
        }
        return null
    }

    /** Waze links (2026-11-18, read on the phone): ll or q. */
    private fun wazeTarget(url: String): SharedTarget? {
        val params = queryParams(url)
        params["ll"]?.let { ll ->
            coordsFromText(ll)?.let { return it }
        }
        params["q"]?.takeIf { it.isNotBlank() }?.let { q ->
            return coordsFromText(q) ?: SharedTarget.Query(q)
        }
        return null
    }

    /**
     * Parses a geo: URI from another app's "open location with"
     * (2026-11-18): geo:lat,lng, geo:lat,lng?q=<label>, and the
     * search form geo:0,0?q=<query>. A q that itself holds
     * coordinates wins as the destination.
     */
    /**
     * Navigation-intent URIs (NF-6): the URI forms other apps and
     * the Assistant use to hand an app a destination. geo: goes
     * through [parseGeoUri]; google.navigation: carries its
     * destination in the q= parameter — "lat,lng" or a place
     * query — which [parse] then reads as coordinates or a query.
     * Anything else is read as shared text.
     */
    fun parseNavigationUri(uri: String?): SharedTarget {
        val raw = uri?.trim().orEmpty()
        if (raw.isEmpty()) return SharedTarget.Unreadable
        if (raw.startsWith("https://bogala.in/paramauto", ignoreCase = true)) {
            val q = raw.substringAfter('?', "")
                .split('&').firstNotNullOfOrNull {
                    if (it.startsWith("q=")) try {
                        java.net.URLDecoder.decode(
                            it.substring(2).substringBefore('#'), "UTF-8"
                        )
                    } catch (_: Exception) { null } else null
                }
            return if (q.isNullOrBlank()) SharedTarget.Unreadable
            else parse(q)
        }
        if (raw.startsWith("geo.offline:", ignoreCase = true)) {
            return parseGeoUri("geo:" + raw.substringAfter(':'))
        }
        if (raw.startsWith("geo.action:", ignoreCase = true)) {
            return parseGeoUri("geo:" + raw.substringAfter(':'))
        }
        if (raw.startsWith("geo:", ignoreCase = true)) return parseGeoUri(raw)
        if (raw.startsWith("google.navigation:", ignoreCase = true)) {
            val params = raw.substringAfter(':').split('&')
                .mapNotNull { part ->
                    val eq = part.indexOf('=')
                    if (eq <= 0) null
                    else part.substring(0, eq) to decode(part.substring(eq + 1))
                }
                .toMap()
            // google.navigation carries the target as q= (a place
            // name or coordinates) or ll= (coordinates) — accept
            // both (Addendum 186; the ll= form used to fall to
            // Unreadable and the request died silently).
            val q = params["q"]?.trim().orEmpty()
                .ifEmpty { params["ll"]?.trim().orEmpty() }
            return if (q.isEmpty()) SharedTarget.Unreadable else parse(q)
        }
        return parse(raw)
    }

    fun parseGeoUri(uri: String?): SharedTarget {
        var raw = uri?.trim().orEmpty()
        if (!raw.startsWith("geo:", ignoreCase = true)) return SharedTarget.Unreadable
        raw = raw.substring(4)
        val coordPart = raw.substringBefore('?').substringBefore(';')
        val queryPart = raw.substringAfter('?', "")
        var label: String? = null
        if (queryPart.isNotEmpty()) {
            for (pair in queryPart.split('&')) {
                if (pair.substringBefore('=') == "q") {
                    label = decode(pair.substringAfter('=', ""))
                        .ifEmpty { null }
                    break
                }
            }
        }
        // A q holding coordinates is the destination itself.
        label?.let { text ->
            COORD_REGEX.find(text)?.let { m ->
                val lat = m.groupValues[1].toDoubleOrNull()
                val lng = m.groupValues[2].toDoubleOrNull()
                if (lat != null && lng != null &&
                    lat in -90.0..90.0 && lng in -180.0..180.0
                ) {
                    return SharedTarget.Coords(lat, lng, null)
                }
            }
        }
        val parts = coordPart.split(',')
        val lat = parts.getOrNull(0)?.toDoubleOrNull()
        val lng = parts.getOrNull(1)?.toDoubleOrNull()
        if (lat != null && lng != null && lat in -90.0..90.0 && lng in -180.0..180.0) {
            if (lat != 0.0 || lng != 0.0) {
                return SharedTarget.Coords(lat, lng, label)
            }
        }
        // geo:0,0?q=<place> — a pure search.
        return if (!label.isNullOrBlank()) {
            SharedTarget.Query(label)
        } else {
            SharedTarget.Unreadable
        }
    }

    private fun isMapsUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("google.com/maps") || lower.contains("maps.google.com") ||
            lower.contains("google.co") && lower.contains("/maps")
    }

    private val DATA_COORD_REGEX = Regex("""!3d(-?\d+\.\d+)!4d(-?\d+\.\d+)""")

    /**
     * Google Maps URL -> target: /dir/<origin>/<stop1>/<stop2>/...
     * (waypoints in order; !3d/!4d data pairs carry stop coords),
     * /place/<name>/...!3d..!4d.. (coords + name), else q= query.
     */
    fun mapsTargetFromUrl(url: String): SharedTarget? {
        val params = queryParams(url)
        params["destination"]?.takeIf { it.isNotBlank() }?.let { dest ->
            val waypoints = params["waypoints"]
                ?.split('|')?.map { cleanWaypoint(it) }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            val stops = (waypoints + dest).map { stopFromSegment(it, null) }
            return if (stops.size > 1) SharedTarget.MultiStop(stops)
                else singleStopTarget(stops.first())
        }
        val lower = url.lowercase()
        val dirIdx = lower.indexOf("/maps/dir/")
        if (dirIdx >= 0) {
            val path = url.substring(dirIdx + "/maps/dir/".length)
                .substringBefore('?')
            // dir//Stop1/... = empty origin ("Your location"): the
            // first segment is a STOP, not the origin.
            val emptyOrigin = path.startsWith("/")
            val segments = path.split('/')
                .map { decode(it) }
                .filter {
                    it.isNotBlank() && !it.startsWith("data=") &&
                        !it.startsWith("@")
                }
            if (segments.isNotEmpty()) {
                val stopSegments = if (!emptyOrigin && segments.size > 1) {
                    segments.drop(1)
                } else segments
                val stopPairs = dirStopPairs(url, segments.size, stopSegments.size, emptyOrigin)
                val stops = stopSegments.mapIndexed { i, seg ->
                    stopFromSegment(seg, stopPairs.getOrNull(i))
                }
                return if (stops.size > 1) SharedTarget.MultiStop(stops)
                    else singleStopTarget(stops.first())
            }
        }
        val placeIdx = lower.indexOf("/place/")
        if (placeIdx >= 0) {
            val name = decode(
                url.substring(placeIdx + "/place/".length)
                    .substringBefore('/').substringBefore('?')
            )
            val pair = validPair(DATA_COORD_REGEX.find(url))
            if (name.isNotBlank()) {
                return if (pair != null) {
                    SharedTarget.Coords(pair.first, pair.second, name)
                } else {
                    SharedTarget.Query(name)
                }
            }
        }
        return mapsQueryFromUrl(url)?.let { SharedTarget.Query(it) }
    }

    private fun cleanWaypoint(raw: String): String =
        raw.trim()
            .removePrefix("optimize:true|").removePrefix("optimize:true")
            .removePrefix("via:").trim()

    private fun validPair(m: MatchResult?): Pair<Double, Double>? {
        val lat = m?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: return null
        val lng = m.groupValues.getOrNull(2)?.toDoubleOrNull() ?: return null
        return if (lat in -90.0..90.0 && lng in -180.0..180.0) lat to lng else null
    }

    /**
     * !3d/!4d coords per stop. Prefer per-!1m-block parsing (each
     * waypoint block carries its own pair, or none); flat matching
     * only when counts align exactly, else no coords (never shift
     * a previous stop's coordinates onto the next stop).
     */
    private fun dirStopPairs(
        url: String, segmentCount: Int, stopCount: Int, emptyOrigin: Boolean
    ): List<Pair<Double, Double>?> {
        val data = url.substringAfter("data=", "")
        if (data.contains("!1m")) {
            val blocks = data.split("!1m").drop(1)
            val blockPairs = blocks.map { validPair(DATA_COORD_REGEX.find(it)) }
            val aligned = when {
                blockPairs.size == stopCount -> blockPairs
                !emptyOrigin && blockPairs.size == segmentCount -> blockPairs.drop(1)
                else -> null
            }
            if (aligned != null && aligned.any { it != null }) return aligned
        }
        val pairs = DATA_COORD_REGEX.findAll(url).mapNotNull { validPair(it) }.toList()
        return when {
            pairs.size == stopCount -> pairs
            !emptyOrigin && pairs.size == segmentCount -> pairs.drop(1)
            else -> emptyList()
        }
    }

    private fun stopFromSegment(
        segment: String,
        pair: Pair<Double, Double>?
    ): WaypointQueue.Stop {
        coordsFromText(segment)?.let {
            return WaypointQueue.Stop(segment, it.latitude, it.longitude)
        }
        return WaypointQueue.Stop(segment, pair?.first, pair?.second)
    }

    private fun singleStopTarget(stop: WaypointQueue.Stop): SharedTarget =
        if (stop.hasCoords) {
            SharedTarget.Coords(stop.latitude!!, stop.longitude!!, stop.name)
        } else {
            SharedTarget.Query(stop.name)
        }

    /**
     * q=/query= parameter first (a trip link's destination= counts —
     * it is the place the trip goes to), then the /place/<segment>/
     * path form.
     */
    private fun mapsQueryFromUrl(url: String): String? {
        val queryPart = url.substringAfter('?', "")
        if (queryPart.isNotEmpty()) {
            for (pair in queryPart.split('&')) {
                val key = pair.substringBefore('=')
                if (key == "q" || key == "query" || key == "destination") {
                    val value = pair.substringAfter('=', "")
                    val decoded = decode(value)
                    if (decoded.isNotBlank()) return decoded
                }
            }
        }
        val placeIdx = url.indexOf("/place/")
        if (placeIdx >= 0) {
            val segment = url.substring(placeIdx + "/place/".length)
                .substringBefore('/')
                .substringBefore('?')
            val decoded = decode(segment)
            if (decoded.isNotBlank()) return decoded
        }
        return null
    }

    private fun decode(value: String): String =
        try {
            URLDecoder.decode(value, "UTF-8").trim()
        } catch (e: Exception) {
            value.replace('+', ' ').trim()
        }
}
