package com.parampilot.auto

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Remaining stops of a multi-destination trip (Google Maps /dir/
 * link with waypoints). Persisted so a restart mid-trip keeps the
 * queue; the next stop starts on arrival (phone or Android Auto).
 *
 * Queue lifetime (r4 HIGH, shotgun-surgery fix): every destination
 * start funnels through [onDestinationStart] — via
 * NavStateManager.markDestinationSelected (search picks on phone
 * and car, Home/Work, external intents) and MainActivity's apply
 * paths (shared links, saved places). A start that is NOT the
 * multi-stop trip's own next/first stop clears any leftover queue,
 * so an old trip's stops can never hijack a new trip's arrival.
 * The multi-stop flow itself [armRemainder]s the stops after the
 * one being started; the gate then persists exactly that remainder
 * when the stop actually starts — if the user cancels the search
 * picker for a coordinate-less stop, nothing was persisted and no
 * orphan queue remains.
 */
object WaypointQueue {
    private const val PREFS = "waypoint_queue"
    private const val KEY_STOPS = "stops"
    private const val MAX_STOPS = 50

    /** How long an armed remainder waits for its stop to start
     *  (search-picker time for a coordinate-less stop). */
    const val ARM_WINDOW_MS = 10 * 60_000L

    /** Same-start double gate calls (markDestinationSelected then
     *  applyDestination, possibly after an async resolve that
     *  renames the place) must not clear the just-saved remainder. */
    const val SAME_START_WINDOW_MS = 5 * 60_000L
    const val SAME_START_RENAME_MS = 15_000L

    data class Stop(
        val name: String,
        val latitude: Double? = null,
        val longitude: Double? = null
    ) {
        val hasCoords: Boolean get() = latitude != null && longitude != null
    }

    // JSON (r4 HIGH): names with newlines/pipes/quotes round-trip;
    // the old length-prefixed lines format corrupted newline names
    // and crashed decode on a negative length.
    fun encode(stops: List<Stop>): String {
        val arr = JSONArray()
        for (stop in stops.take(MAX_STOPS)) {
            val obj = JSONObject()
            obj.put("name", stop.name)
            stop.latitude?.let { obj.put("lat", it) }
            stop.longitude?.let { obj.put("lng", it) }
            arr.put(obj)
        }
        return arr.toString()
    }

    /** Never throws: corrupt persisted data reads as no queue. */
    fun decode(raw: String?): List<Stop> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        return try {
            if (text.startsWith("[")) decodeJson(text) else decodeLegacy(text)
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun validLat(v: Double?): Double? =
        v?.takeIf { it.isFinite() && it in -90.0..90.0 }

    private fun validLng(v: Double?): Double? =
        v?.takeIf { it.isFinite() && it in -180.0..180.0 }

    private fun decodeJson(text: String): List<Stop> {
        val arr = JSONArray(text)
        val stops = mutableListOf<Stop>()
        for (i in 0 until minOf(arr.length(), MAX_STOPS)) {
            val obj = arr.optJSONObject(i) ?: continue
            val name = obj.optString("name").takeIf { it.isNotBlank() }
                ?: continue
            stops += Stop(
                name,
                if (obj.has("lat")) validLat(obj.optDouble("lat", Double.NaN)) else null,
                if (obj.has("lng")) validLng(obj.optDouble("lng", Double.NaN)) else null
            )
        }
        return stops
    }

    /**
     * Pre-JSON formats, parsed sequentially by offset (never
     * lines()-split first, which corrupted newline names):
     * length-prefixed `len:name|lat|lng` records, and the older
     * `name|lat|lng` lines with `\p` pipe escaping. A negative or
     * overflowing length skips that record instead of crashing.
     */
    private fun decodeLegacy(text: String): List<Stop> {
        val stops = mutableListOf<Stop>()
        var pos = 0
        while (pos < text.length && stops.size < MAX_STOPS) {
            // Skip record separators / blank lines.
            while (pos < text.length && (text[pos] == '\n' || text[pos] == '\r')) pos++
            if (pos >= text.length) break
            val colon = text.indexOf(':', pos)
            val lineEnd = text.indexOf('\n', pos).let { if (it < 0) text.length else it }
            val len = if (colon in (pos + 1) until lineEnd) {
                text.substring(pos, colon).toIntOrNull()
            } else {
                null
            }
            if (len != null && len > 0 && colon + 1 + len <= text.length) {
                val name = text.substring(colon + 1, colon + 1 + len)
                var end = colon + 1 + len
                var lat: Double? = null
                var lng: Double? = null
                if (end < text.length && text[end] == '|') {
                    val recEnd = text.indexOf('\n', end)
                        .let { if (it < 0) text.length else it }
                    val parts = text.substring(end + 1, recEnd).split('|')
                    lat = validLat(parts.getOrNull(0)?.toDoubleOrNull())
                    lng = validLng(parts.getOrNull(1)?.toDoubleOrNull())
                    end = recEnd
                }
                if (name.isNotBlank()) stops += Stop(name, lat, lng)
                pos = end
            } else if (colon in (pos + 1) until lineEnd &&
                text.substring(pos, colon).matches(Regex("-?\\d+"))
            ) {
                // Corrupt length-prefixed record (negative/overflow
                // length): skip it, never crash, never treat the
                // raw record as a stop name (r4 HIGH).
                pos = lineEnd
            } else {
                // Legacy |/\p line.
                val parts = text.substring(pos, lineEnd).split('|')
                val name = unescape(parts.getOrNull(0).orEmpty())
                if (name.isNotBlank()) {
                    stops += Stop(
                        name,
                        validLat(parts.getOrNull(1)?.toDoubleOrNull()),
                        validLng(parts.getOrNull(2)?.toDoubleOrNull())
                    )
                }
                pos = lineEnd
            }
        }
        return stops
    }

    @Volatile private var cachedHasRemaining: Boolean? = null

    @Synchronized fun save(context: Context, stops: List<Stop>) {
        if (stops.isEmpty()) { clear(context); return }
        cachedHasRemaining = true
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_STOPS, encode(stops)).apply()
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "waypoint queue: ${stops.size} stop(s) queued: " +
                stops.joinToString(" -> ") { it.name }
        )
    }

    @Synchronized fun peek(context: Context): List<Stop> {
        val stops = decode(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_STOPS, null)
        )
        cachedHasRemaining = stops.isNotEmpty()
        return stops
    }

    /** Cheap remaining check for 1 Hz template builds: cached
     *  on save/clear/peek, no JSON parse per call. */
    fun hasRemaining(context: Context): Boolean =
        cachedHasRemaining ?: peek(context).isNotEmpty()

    /** Removes and returns the next stop, persisting the rest. */
    @Synchronized fun popNext(context: Context): Stop? {
        val stops = peek(context)
        val next = stops.firstOrNull() ?: return null
        save(context, stops.drop(1))
        return next
    }

    @Synchronized fun clear(context: Context) {
        cachedHasRemaining = false
        disarm()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_STOPS).apply()
    }

    // ---- Destination-start gate (r4 HIGH) ----

    private var armedRemainder: List<Stop>? = null
    private var armedStopName: String? = null
    private var armedUntilMs: Long = 0L
    private var lastKeptStartName: String? = null
    private var lastKeptStartAtMs: Long = 0L

    enum class GateDecision { KEEP_ARMED, KEEP_SAME_START, CLEAR }

    /**
     * The multi-stop flow is about to start [stopName] (first stop
     * of a confirmed trip, or the next stop on arrival); [remainder]
     * is what must be queued once that stop actually starts.
     */
    @Synchronized
    fun armRemainder(
        remainder: List<Stop>,
        stopName: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        armedRemainder = remainder
        armedStopName = stopName
        armedUntilMs = nowMs + ARM_WINDOW_MS
    }

    @Synchronized fun disarm() {
        armedRemainder = null
        armedStopName = null
        armedUntilMs = 0L
    }

    /** Name of the stop an armed remainder is waiting on, if any. */
    @Synchronized fun armedStopName(): String? =
        if (armedRemainder != null &&
            System.currentTimeMillis() <= armedUntilMs
        ) armedStopName else null

    /**
     * Pure gate decision for a destination start, mutating only
     * gate state. KEEP_ARMED carries the remainder to persist.
     */
    @Synchronized
    fun gateDecision(
        destName: String?,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<GateDecision, List<Stop>> {
        val remainder = armedRemainder
        if (remainder != null) {
            if (nowMs <= armedUntilMs) {
                armedRemainder = null
                armedStopName = null
                armedUntilMs = 0L
                lastKeptStartName = destName?.lowercase()
                lastKeptStartAtMs = nowMs
                return GateDecision.KEEP_ARMED to remainder
            }
            disarm() // expired: picker was abandoned
        }
        val sameName = destName != null &&
            destName.equals(lastKeptStartName, ignoreCase = true)
        if (lastKeptStartAtMs > 0L &&
            ((sameName && nowMs - lastKeptStartAtMs <= SAME_START_WINDOW_MS) ||
                nowMs - lastKeptStartAtMs <= SAME_START_RENAME_MS)
        ) {
            return GateDecision.KEEP_SAME_START to emptyList()
        }
        return GateDecision.CLEAR to emptyList()
    }

    /**
     * THE destination-start hook: call on every user destination
     * start. Persists an armed multi-stop remainder, keeps the
     * queue for a same-start repeat call, and clears any leftover
     * queue for every other (new-trip) start.
     */
    fun onDestinationStart(context: Context, destName: String?) {
        val (decision, remainder) = gateDecision(destName)
        when (decision) {
            GateDecision.KEEP_ARMED -> save(context, remainder)
            GateDecision.KEEP_SAME_START -> Unit
            GateDecision.CLEAR -> {
                if (peek(context).isNotEmpty()) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "waypoint queue cleared: new destination " +
                            "'${destName.orEmpty()}' supersedes leftover stops"
                    )
                }
                clear(context)
            }
        }
    }

    @Synchronized fun resetGateForTest() {
        disarm()
        lastKeptStartName = null
        lastKeptStartAtMs = 0L
    }

    private fun unescape(s: String): String =
        s.replace("\\p", "|").replace("\\\\", "\\")
}
