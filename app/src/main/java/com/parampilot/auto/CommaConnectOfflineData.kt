package com.parampilot.auto

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Comma Connect offline data (Param 2026-12-27: "All data fetch
 * from Comma Connect. Call all endpoints get data when comma
 * not connected… show last-known honest age, never blank").
 *
 * Fetches every read endpoint that is safe to call unattended
 * and caches a summary snapshot (no signed URLs, no secrets,
 * no emails) with fetch time. Deliberately NOT auto-called:
 *  - GET navigation/next (removes the saved destination from
 *    comma's DB — would eat the queued boot destination),
 *  - destructive/payment/device-key endpoints.
 * Live location queries athena, so offline it fails and the
 * device-info last GPS (with its timestamp) is shown instead.
 * Route files are rate limited (5/min): one call per fetch,
 * fetches throttled to [MIN_INTERVAL_MS] unless forced.
 */
object CommaConnectOfflineData {

    const val MIN_INTERVAL_MS = 5 * 60_000L
    private val inFlight = AtomicBoolean(false)
    private val listeners =
        java.util.concurrent.CopyOnWriteArrayList<
            (Snapshot?) -> Unit>()
    @Volatile private var lastFetchWallMs = 0L

    data class Snapshot(
        val fetchedAtWallMs: Long,
        val summary: JSONObject
    ) {
        fun ageText(nowWallMs: Long): String =
            formatAge(nowWallMs - fetchedAtWallMs)

        fun displayLines(nowWallMs: Long): List<String> {
            val lines = ArrayList<String>()
            lines.add(
                "Comma Connect data · fetched ${ageText(nowWallMs)} ago"
            )
            summary.optString("deviceLabel").takeIf { it.isNotEmpty() }
                ?.let { lines.add("Device: $it") }
            summary.optString("openpilotVersion")
                .takeIf { it.isNotEmpty() }
                ?.let { lines.add("openpilot: $it") }
            val lastPing = summary.optLong("lastAthenaPingSec", 0L)
            if (lastPing > 0L) {
                lines.add(
                    "Last athena ping: " +
                        formatAge(nowWallMs - lastPing * 1000L) + " ago"
                )
            }
            val gpsAt = summary.optLong("lastGpsTimeMs", 0L)
            if (gpsAt > 0L && summary.has("lastGpsLat")) {
                lines.add(
                    "Last GPS: ${formatAge(nowWallMs - gpsAt)} ago" +
                        " (comma offline, last known)"
                )
            }
            fun statsLine(label: String, key: String) {
                summary.optJSONObject(key)?.let { s ->
                    val miles = if (s.isNull("distanceMiles")) null
                    else s.optDouble("distanceMiles")
                        .takeIf { it.isFinite() }
                    val routes = if (s.isNull("routes")) null
                    else s.optLong("routes")
                    if (miles != null || routes != null) {
                        lines.add(
                            "$label: " +
                                (miles?.let {
                                    "%.1f mi".format(
                                        java.util.Locale.US, it
                                    )
                                } ?: "? mi") +
                                ", ${routes ?: "?"} routes"
                        )
                    }
                }
            }
            statsLine("Driving all-time", "statsAll")
            statsLine("Driving this week", "statsWeek")
            val places = summary.optJSONArray("navPlaces")
            if (places != null && places.length() > 0) {
                lines.add("Saved places: ${places.length()}")
                for (i in 0 until minOf(places.length(), 5)) {
                    places.optJSONObject(i)?.let { p ->
                        lines.add(
                            "• ${p.optString("placeName")}" +
                                (p.optString("label")
                                    .takeIf { it.isNotEmpty() }
                                    ?.let { " ($it)" } ?: "")
                        )
                    }
                }
            }
            if (summary.optBoolean("savedNextPending", false)) {
                lines.add(
                    "Destination saved in comma cloud, " +
                        "waiting for comma to boot"
                )
            }
            summary.optString("latestRoute")
                .takeIf { it.isNotEmpty() }
                ?.let { lines.add("Latest route: $it") }
            val counts = summary.optJSONObject("counts")
            if (counts != null) {
                lines.add(
                    "Segments(7d) ${counts.optInt("segments")} · " +
                        "bootlogs ${counts.optInt("bootlogs")} · " +
                        "crashlogs ${counts.optInt("crashlogs")} · " +
                        "offline queue ${counts.optInt("offlineQueue")}"
                )
            }
            summary.optJSONObject("subscription")?.let { s ->
                lines.add(
                    "Prime: " +
                        if (s.optBoolean("active", false)) "active"
                        else "not active / unknown"
                )
            }
            summary.optString("paymentSource")
                .takeIf { it.isNotEmpty() }
                ?.let { lines.add("Payment: $it") }
            val errors = summary.optJSONArray("endpointErrors")
            if (errors != null && errors.length() > 0) {
                lines.add(
                    "Unavailable: " +
                        (0 until errors.length()).joinToString(", ") {
                            errors.optString(it)
                        }
                )
            }
            return lines
        }
    }

    fun cached(context: Context): Snapshot? {
        val (json, at) = AthenaNavStore.create(context)
            .offlineSnapshot() ?: return null
        return try {
            Snapshot(at, JSONObject(json))
        } catch (_: Exception) {
            null
        }
    }

    fun formatAge(ageMs: Long): String {
        val sec = (ageMs / 1000L).coerceAtLeast(0L)
        return when {
            sec < 60 -> "${sec}s"
            sec < 3600 -> "${sec / 60}m"
            sec < 86_400 -> "${sec / 3600}h"
            else -> "${sec / 86_400}d"
        }
    }

    /** Background fetch; [onDone] on the fetch thread. */
    fun fetchAsync(
        context: Context, force: Boolean = false,
        onDone: ((Snapshot?) -> Unit)? = null
    ) {
        val now = System.currentTimeMillis()
        if (!force && now - lastFetchWallMs < MIN_INTERVAL_MS) {
            onDone?.invoke(cached(context))
            return
        }
        if (onDone != null) listeners.add(onDone)
        if (!inFlight.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        Thread {
            val result = try {
                fetchNow(appContext)
            } catch (_: Exception) {
                cached(appContext)
            }
            inFlight.set(false)
            val pending = listeners.toList()
            listeners.clear()
            pending.forEach { it.invoke(result) }
        }.start()
    }

    /** Blocking; call off UI thread. Journals every endpoint
     *  (via CommaApiClient) plus one summary line. */
    fun fetchNow(
        context: Context,
        client: CommaApiClient = CommaApiClient(),
        nowWallMs: Long = System.currentTimeMillis()
    ): Snapshot? {
        val store = AthenaNavStore.create(context)
        val jwt = store.jwt().orEmpty()
        val dongle = store.dongleId().orEmpty()
        if (!store.isConfigured() || jwt.isBlank()) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "comma connect offline data: not configured, skipped"
            )
            return cached(context)
        }
        val summary = JSONObject()
        var anySuccess = false
        val errors = JSONArray()
        fun <T> grab(
            name: String, result: CommaApiClient.Result<T>,
            use: (T) -> Unit
        ) {
            val v = result.value
            if (result.ok && v != null) {
                anySuccess = true
                use(v)
            } else errors.put(name)
        }

        grab("profile", client.profile(jwt)) { p ->
            p.username?.let { summary.put("username", it) }
            p.points?.let { summary.put("points", it) }
        }
        grab("devices", client.myDevices(jwt)) { devices ->
            summary.put("deviceCount", devices.size)
            devices.firstOrNull { it.dongleId == dongle }
                ?.let { putDevice(summary, it) }
        }
        grab("device", client.device(jwt, dongle)) {
            putDevice(summary, it)
        }
        // Live location needs comma online; failure is honest
        // and last GPS from device info stands.
        grab("location", client.deviceLocation(jwt, dongle)) { loc ->
            loc.timeMs?.let { summary.put("lastGpsTimeMs", it) }
            loc.lat?.let { summary.put("lastGpsLat", it) }
            loc.lng?.let { summary.put("lastGpsLng", it) }
        }
        grab("stats", client.deviceStats(jwt, dongle)) { stats ->
            stats.all?.let {
                summary.put("statsAll", statsJson(it))
            }
            stats.week?.let {
                summary.put("statsWeek", statsJson(it))
            }
        }
        grab("users", client.deviceUsers(jwt, dongle)) { users ->
            summary.put("userCount", users.size)
        }
        val counts = JSONObject()
        grab("bootlogs", client.bootlogs(jwt, dongle)) {
            counts.put("bootlogs", it.size)
        }
        grab("crashlogs", client.crashlogs(jwt, dongle)) {
            counts.put("crashlogs", it.size)
        }
        grab(
            "offlineQueue", client.athenaOfflineQueue(jwt, dongle)
        ) { counts.put("offlineQueue", it.size) }

        var latestRoute: String? = null
        grab(
            "segments",
            client.segments(
                jwt, dongle, nowWallMs - 7L * 86_400_000L, nowWallMs
            )
        ) { segments ->
            counts.put("segments", segments.size)
            latestRoute = segments
                .maxByOrNull { it.startTimeUtcMillis ?: 0L }
                ?.canonicalRouteName
        }
        latestRoute?.let { route ->
            summary.put("latestRoute", route)
            grab("route", client.route(jwt, route)) { info ->
                info.platform?.let { summary.put("platform", it) }
                info.lengthMiles?.let {
                    summary.put("latestRouteMiles", it)
                }
            }
            grab("routeSegments", client.routeSegments(jwt, route)) {
                counts.put("routeSegments", it.size)
            }
            grab("routeFiles", client.routeFiles(jwt, route)) { f ->
                counts.put("routeCameras", f.cameras.size)
                counts.put("routeLogs", f.logs.size)
            }
        }
        summary.put("counts", counts)

        grab("subscription", client.subscription(jwt, dongle)) { s ->
            summary.put(
                "subscription", JSONObject()
                    .put(
                        "active",
                        (s.nextChargeAtSec ?: 0L) * 1000L > nowWallMs ||
                            (s.trialEndSec ?: 0L) * 1000L > nowWallMs
                    )
                    .put("amountCents", s.amountCents ?: JSONObject.NULL)
                    .put(
                        "nextChargeAtSec",
                        s.nextChargeAtSec ?: JSONObject.NULL
                    )
            )
        }
        grab("paymentSource", client.paymentSource(jwt)) { p ->
            if (p.brand != null && p.last4 != null) {
                summary.put(
                    "paymentSource", "${p.brand} •••• ${p.last4}"
                )
            }
        }
        grab("navLocations", client.navLocations(jwt, dongle)) { places ->
            val arr = JSONArray()
            places.forEach { place ->
                arr.put(
                    JSONObject()
                        .put("placeName", place.placeName)
                        .put("saveType", place.saveType ?: JSONObject.NULL)
                        .put("label", place.label ?: JSONObject.NULL)
                        .put("id", place.id ?: JSONObject.NULL)
                )
            }
            summary.put("navPlaces", arr)
        }
        summary.put("savedNextPending", store.savedNextPending())
        summary.put("endpointErrors", errors)
        if (!anySuccess) {
            // Never blank: keep previous snapshot + honest age,
            // do not advance throttle (Hydrogen review).
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "comma connect offline data: all endpoints " +
                    "failed, keeping cached snapshot"
            )
            return cached(context)
        }
        lastFetchWallMs = nowWallMs
        store.setOfflineSnapshot(summary.toString(), nowWallMs)
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "comma connect offline data fetched errors=${errors.length()} " +
                "savedNext=${store.savedNextPending()}"
        )
        return Snapshot(nowWallMs, summary)
    }

    private fun putDevice(summary: JSONObject, d: CommaApiClient.Device) {
        summary.put("deviceLabel", d.label)
        d.openpilotVersion?.let { summary.put("openpilotVersion", it) }
        d.lastAthenaPingSec?.let { summary.put("lastAthenaPingSec", it) }
        d.lastGpsTimeMs?.let { summary.put("lastGpsTimeMs", it) }
        d.lastGpsLat?.let { summary.put("lastGpsLat", it) }
        d.lastGpsLng?.let { summary.put("lastGpsLng", it) }
        d.prime?.let { summary.put("prime", it) }
        d.isOwner?.let { summary.put("isOwner", it) }
    }

    private fun statsJson(s: CommaApiClient.StatsPeriod) = JSONObject()
        .put("distanceMiles", s.distanceMiles ?: JSONObject.NULL)
        .put("minutes", s.minutes ?: JSONObject.NULL)
        .put("routes", s.routes ?: JSONObject.NULL)
}
