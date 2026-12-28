package com.parampilot.auto

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/**
 * Comma Connect live status (Param, 2026-12-25: "Bring voltage
 * using comma connect, anything else in comma connect bring").
 *
 * Source: athena getMessage polling, same channel as nav sync.
 * Cereal fields verified on comma log.capnp 2026-12-25:
 * DeviceState { started, networkType/Strength/Metered,
 * freeSpacePercent, memoryUsagePercent, gpuUsagePercent,
 * cpuUsagePercent[], powerDrawW, carBatteryCapacityUwh,
 * offroadPowerUsageUwh, maxTempC, thermalStatus,
 * fanSpeedPercentDesired, lastAthenaPingTime },
 * PeripheralState { voltage mV, current }, SelfdriveState
 * { enabled }, GpsLocation { hasFix, accuracy }.
 * Voltage is NOT in DeviceState; panda peripheralState.voltage
 * (mV) is the car battery voltage hardwared uses.
 */
object CommaConnectStatusPolicy {
    data class Snapshot(
        val voltageV: Double? = null,
        val currentMa: Double? = null,
        val started: Boolean? = null,
        val engaged: Boolean? = null,
        val networkType: String? = null,
        val networkStrength: String? = null,
        val networkMetered: Boolean? = null,
        val freeSpacePercent: Double? = null,
        val memoryPercent: Double? = null,
        val gpuPercent: Double? = null,
        val gpuTempC: Double? = null,
        val cpuPercent: Double? = null,
        val powerDrawW: Double? = null,
        val carBatteryCapacityWh: Double? = null,
        val offroadPowerWh: Double? = null,
        val maxTempC: Double? = null,
        val thermalStatus: String? = null,
        val fanPercent: Double? = null,
        val gpsFix: Boolean? = null,
        val gpsAccuracyM: Double? = null,
        val dongleSuffix: String? = null,
        /** SystemClock.elapsedRealtime() base (monotonic),
         *  set by the poller; freshness compares against
         *  elapsedRealtime, never wall clock (review 3). */
        val updatedAtMs: Long = 0L
    ) {
        /** Fresh within [windowMs] of [nowElapsedMs]
         *  (elapsedRealtime). Future/zero stamps are stale. */
        fun isFresh(nowElapsedMs: Long, windowMs: Long): Boolean =
            updatedAtMs > 0 && nowElapsedMs >= updatedAtMs &&
                nowElapsedMs - updatedAtMs <= windowMs
        /** [nowElapsedMs] is elapsedRealtime, matching
         *  [updatedAtMs] — never wall clock. */
        fun chipText(nowElapsedMs: Long): String {
            val v = voltageV?.let { "%.1fV".format(Locale.US, it) } ?: "--V"
            val state = when {
                engaged == true -> "engaged"
                started == true -> "onroad"
                started == false -> "parked"
                else -> "comma"
            }
            val age = if (updatedAtMs > 0) " · ${((nowElapsedMs - updatedAtMs).coerceAtLeast(0L)) / 1000}s" else ""
            return "Comma Connect $v · $state$age"
        }
        fun detailLines(): List<String> = listOfNotNull(
            voltageV?.let { "Voltage: %.2f V".format(Locale.US, it) },
            currentMa?.let { "Current: %.0f mA".format(Locale.US, it) },
            started?.let { "State: ${if (it) "onroad/started" else "parked/offroad"}" },
            engaged?.let { "Engaged: ${if (it) "yes" else "no"}" },
            networkType?.let { "Network: $it${networkStrength?.let { s -> " ($s)" } ?: ""}${if (networkMetered == true) " metered" else ""}" },
            freeSpacePercent?.let { "Free space: %.0f%%".format(Locale.US, it) },
            memoryPercent?.let { "Memory: %.0f%%".format(Locale.US, it) },
            cpuPercent?.let { "CPU: %.0f%%".format(Locale.US, it) },
            gpuPercent?.let { "GPU: %.0f%%".format(Locale.US, it) },
            gpuTempC?.let { "GPU temp: ${CommaConnectStatusPolicy.tempText(it)}°C" },
            maxTempC?.let { "Max temp: ${CommaConnectStatusPolicy.tempText(it)}°C" + (thermalStatus?.let { s -> " ($s)" } ?: "") },
            fanPercent?.let { "Fan: %.0f%%".format(Locale.US, it) },
            powerDrawW?.let { "Power draw: %.1f W".format(Locale.US, it) },
            carBatteryCapacityWh?.let { "Car battery capacity: %.0f Wh".format(Locale.US, it) },
            offroadPowerWh?.let { "Offroad power used: %.1f Wh".format(Locale.US, it) },
            gpsFix?.let { "GPS: ${if (it) "fix" else "no fix"}${gpsAccuracyM?.let { a -> " ±%.0f m".format(Locale.US, a) } ?: ""}" },
            dongleSuffix?.let { "Dongle: …$it" }
        ).ifEmpty { listOf("No Comma Connect status yet — check dongle/JWT and comma online") }
    }

    /** HUD pill in Comma Connect mode: deviceState GPU usage
     *  (hardwared gpuUsagePercent) / temp. Null = hide pill;
     *  never "GPU —" for a Galaxy monitor that does not exist
     *  in this mode (live 125). */
    fun gpuPillText(s: Snapshot): String? =
        s.gpuPercent?.let { "GPU %.0f%%".format(Locale.US, it) }
            ?: s.gpuTempC?.let { "GPU ${tempText(it)}°C" }

    /** %.0f of -0.4 / -0.0 reads "-0°C"; normalize the
     *  rounding-to-zero band to plain 0 (re-review LOW 6). */
    internal fun tempText(t: Double): String =
        "%.0f".format(Locale.US,
            if (t > -0.5 && t <= 0.0) 0.0 else t)

    private fun num(o: JSONObject?, k: String): Double? =
        o?.takeIf { it.has(k) && !it.isNull(k) }?.optDouble(k)?.takeIf { it.isFinite() }
    private fun bool(o: JSONObject?, k: String): Boolean? =
        o?.takeIf { it.has(k) && !it.isNull(k) }?.optBoolean(k)
    private fun str(o: JSONObject?, k: String): String? =
        o?.takeIf { it.has(k) && !it.isNull(k) }?.optString(k)?.takeIf { it.isNotBlank() && it != "null" }

    /** Sub-poll not-publishing/failed: keep the previous
     *  section's fields instead of flickering them to null
     *  (review HIGH 2). Device section is preserved whole
     *  by the poller skipping the cycle. */
    fun withPreserved(
        next: Snapshot, prev: Snapshot,
        peripheralStale: Boolean, selfdriveStale: Boolean,
        gpsStale: Boolean
    ): Snapshot = next.copy(
        voltageV = if (peripheralStale) prev.voltageV else next.voltageV,
        currentMa = if (peripheralStale) prev.currentMa else next.currentMa,
        engaged = if (selfdriveStale) prev.engaged else next.engaged,
        gpsFix = if (gpsStale) prev.gpsFix else next.gpsFix,
        gpsAccuracyM = if (gpsStale) prev.gpsAccuracyM else next.gpsAccuracyM
    )

    // Primitive loops: no intermediate List<Double> per poll.
    private fun maxTempC(a: org.json.JSONArray?): Double? {
        if (a == null) return null
        var best: Double? = null
        for (i in 0 until a.length()) {
            val v = a.optDouble(i)
            // <=0C is a real parked-in-winter reading.
            if (v.isFinite() && v > -273.15 &&
                (best == null || v > best)) best = v
        }
        return best
    }
    private fun avgArrayDouble(a: org.json.JSONArray?): Double? {
        if (a == null) return null
        var sum = 0.0; var n = 0
        for (i in 0 until a.length()) {
            val v = a.optDouble(i)
            if (v.isFinite()) { sum += v; n++ }
        }
        return if (n == 0) null else sum / n
    }

    fun parse(
        device: JSONObject?, peripheral: JSONObject?,
        selfdrive: JSONObject?, gps: JSONObject?,
        dongleSuffix: String?, nowElapsedMs: Long
    ): Snapshot {
        val dev = AthenaNavSyncPolicy.serviceObject(device, "deviceState")
        val per = AthenaNavSyncPolicy.serviceObject(peripheral, "peripheralState")
        val sd = AthenaNavSyncPolicy.serviceObject(selfdrive, "selfdriveState")
        val g = AthenaNavSyncPolicy.serviceObject(gps, "gpsLocationExternal")
            ?: AthenaNavSyncPolicy.serviceObject(gps, "gpsLocation")
        val gpuTemp = maxTempC(dev?.optJSONArray("gpuTempC"))
        val cpu = avgArrayDouble(dev?.optJSONArray("cpuUsagePercent"))
        return Snapshot(
            voltageV = num(per, "voltage")?.takeIf { it > 1000 }?.div(1000.0),
            currentMa = num(per, "current"),
            started = bool(dev, "started"),
            engaged = bool(sd, "enabled"),
            networkType = str(dev, "networkType"),
            networkStrength = str(dev, "networkStrength"),
            networkMetered = bool(dev, "networkMetered"),
            freeSpacePercent = num(dev, "freeSpacePercent"),
            memoryPercent = num(dev, "memoryUsagePercent"),
            gpuPercent = num(dev, "gpuUsagePercent"),
            gpuTempC = gpuTemp,
            cpuPercent = cpu,
            powerDrawW = num(dev, "powerDrawW"),
            carBatteryCapacityWh = num(dev, "carBatteryCapacityUwh")?.div(1_000_000.0),
            offroadPowerWh = num(dev, "offroadPowerUsageUwh")?.div(1_000_000.0),
            maxTempC = num(dev, "maxTempC"),
            thermalStatus = str(dev, "thermalStatus"),
            fanPercent = num(dev, "fanSpeedPercentDesired"),
            gpsFix = bool(g, "hasFix"),
            gpsAccuracyM = num(g, "accuracy"),
            dongleSuffix = dongleSuffix,
            updatedAtMs = nowElapsedMs
        )
    }
}

/** Poller: runs while Comma Connect configured, nav or not. */
object CommaConnectStatus {
    @Volatile var snapshot = CommaConnectStatusPolicy.Snapshot()
        private set
    private val lock = Any()
    @Volatile private var generation = 0L
    @Volatile private var thread: Thread? = null
    val isRunning: Boolean get() = thread?.isAlive == true

    private fun clearSnapshotForDeadPoller() {
        synchronized(lock) { snapshot = CommaConnectStatusPolicy.Snapshot() }
        NavStateManager.latestPower = null
        NavStateManager.clearAthenaContact()
    }

    fun start(context: Context) {
        val app = context.applicationContext
        if (Onboarding.savedBranch(app) ==
            Onboarding.Branch.NO_COMMA) return
        val store = AthenaNavStore.create(app)
        if (!store.isConfigured()) return
        synchronized(lock) {
            if (thread?.isAlive == true) return
            val gen = ++generation
            thread = Thread({ loop(app, gen) }, "comma-connect-status").apply { isDaemon = true; start() }
        }
        ConnectionJournal.record(ConnectionJournal.CAT_NAV, "comma connect status: polling started")
    }

    /** Claim generation before mutating shared state on permanent
     *  error, so a stale poller cannot clobber a newer one (r2).
     *  No self-interrupt: caller returns right after. */
    private fun claimStop(gen: Long): Boolean = synchronized(lock) {
        if (gen != generation) false
        else { generation++; thread = null; true }
    }

    fun stop() {
        synchronized(lock) {
            generation++; thread?.interrupt(); thread = null
            snapshot = CommaConnectStatusPolicy.Snapshot()
        }
        NavStateManager.latestPower = null
    }

    private fun loop(context: Context, gen: Long) {
        var errors = 0
        while (gen == generation) {
            // Athena polling only in Comma Connect mode: a
            // Galaxy/Bluetooth transport must never see athena
            // errors (Param, 2026-12-25).
            if (NavStateManager.connectionMode !=
                CommaClient.MODE_COMMA_CONNECT) return
            if (Onboarding.savedBranch(context) ==
                Onboarding.Branch.NO_COMMA) return
            val store = AthenaNavStore.create(context)
            if (!store.isConfigured()) return
            val dongle = store.dongleId().orEmpty(); val jwt = store.jwt().orEmpty()
            val client = AthenaNavClient()
            val device = client.getMessage(dongle, jwt, "deviceState", 2000)
            if (gen != generation) return
            if (!device.ok) {
                errors++
                if (AthenaNavSyncPolicy.isPermanentError(device.httpCode, device.methodNotFound)) {
                    if (!claimStop(gen)) return
                    ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                        "comma connect status: permanent error http=${device.httpCode ?: "-"}, stopping")
                    if (device.methodNotFound) {
                        // Comma answered; deviceState unsupported
                        // (not nav-alpha). Presence stays; nav
                        // unsupported is AthenaNavSync's call (r4).
                        NavStateManager.noteAthenaAliveWithoutAge()
                        synchronized(lock) { snapshot = CommaConnectStatusPolicy.Snapshot() }
                        NavStateManager.latestPower = null
                    } else {
                        NavStateManager.noteAthenaError(
                            "permanent_http_${device.httpCode ?: "-"}")
                        clearSnapshotForDeadPoller()
                    }
                    NavStateManager.notifyChanged()
                    return
                }
                if (gen != generation) return
                NavStateManager.noteAthenaError(
                    "http_${device.httpCode ?: "-"}")
                if (errors == 1) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "comma connect status: poll failed " +
                        "http=${device.httpCode ?: "-"} " +
                        "reason=${device.userMessage}, backing off")
                }
                if (errors == 1) {
                    // Offline: fetch all comma-cloud data so UI
                    // shows last-known, never blank (Param
                    // 2026-12-27). Throttled inside.
                    CommaConnectOfflineData.fetchAsync(context)
                }
                if (errors == 1 || !NavStateManager.athenaPresent) {
                    NavStateManager.notifyChanged()
                }
                sleep(AthenaNavSyncPolicy.pollDelayMs(errors)); continue
            }
            errors = 0
            NavStateManager.noteAthenaContact()
            if (device.serviceNotPublishing) {
                // Comma answered; keep last status, retry soon.
                sleep(5_000); continue
            }
            val peripheral = client.getMessage(dongle, jwt, "peripheralState", 2000)
            val selfdrive = client.getMessage(dongle, jwt, "selfdriveState", 2000)
            val gps = client.getMessage(dongle, jwt, "gpsLocationExternal", 2000)
            if (gen != generation) return
            // Secondary failures preserve previous sections (below);
            // they never stop the poller or clear presence: device
            // already answered this cycle, and a real auth failure
            // stops on the next device poll (review r1).
            val parsed = CommaConnectStatusPolicy.parse(
                device.payload, peripheral.payload, selfdrive.payload, gps.payload,
                dongle.takeLast(4), android.os.SystemClock.elapsedRealtime()
            )
            // Read-merge-write under lock: a stop()/reset
            // between reading prev and writing next must
            // not resurrect stale fields (re-review MED 4).
            val (next, first) = synchronized(lock) {
                if (gen != generation) return
                val prev = snapshot
                val merged = CommaConnectStatusPolicy.withPreserved(
                    parsed, prev,
                    peripheralStale = peripheral.serviceNotPublishing || !peripheral.ok,
                    selfdriveStale = selfdrive.serviceNotPublishing || !selfdrive.ok,
                    gpsStale = gps.serviceNotPublishing || !gps.ok
                )
                snapshot = merged
                merged to (prev.updatedAtMs == 0L)
            }
            if (first) ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "comma connect status: voltage=${next.voltageV?.let { "%.1fV".format(Locale.US, it) } ?: "?"} started=${next.started} network=${next.networkType}")
            if (NavStateManager.connectionMode == CommaClient.MODE_COMMA_CONNECT) next.voltageV?.let { NavStateManager.latestPower = PowerState(it, (next.currentMa ?: 0.0)/1000.0) }
            NavStateManager.notifyChanged()
            sleep(10_000)
        }
    }
    private fun sleep(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() } }
}

/**
 * Mapbox tile health (Param, 2026-12-25 blank map): a present
 * but invalid token made MapLibre render only the pale
 * background — style loads, every tile 401s silently, OSM
 * fallback never triggered. Probe one vector tile; 401/403
 * marks token invalid so phoneStyle falls back whole-screen
 * to OSM. Other errors = unknown, keep Mapbox (offline).
 */
object MapTileHealth {
    enum class Verdict { VALID, INVALID, UNKNOWN }
    fun classify(httpCode: Int?): Verdict = when (httpCode) {
        200, 204 -> Verdict.VALID
        401, 403 -> Verdict.INVALID
        else -> Verdict.UNKNOWN
    }
    fun probeAsync(token: String, onInvalid: () -> Unit) {
        Thread({
            val code = try {
                val url = java.net.URL(
                    "https://a.tiles.mapbox.com/v4/mapbox.mapbox-streets-v8/10/197/410.vector.pbf?access_token=${android.net.Uri.encode(token)}")
                val conn = url.openConnection() as java.net.HttpURLConnection
                try { conn.connectTimeout = 5000; conn.readTimeout = 5000; conn.requestMethod = "GET"; conn.responseCode } finally { conn.disconnect() }
            } catch (_: Exception) { null }
            when (classify(code)) {
                Verdict.INVALID -> {
                    ThemeManager.isMapboxTokenValid = false
                    ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                        "phone map tile source fallback=OSM (mapbox tiles http=$code, token invalid)")
                    onInvalid()
                }
                Verdict.VALID -> ThemeManager.isMapboxTokenValid = true
                Verdict.UNKNOWN -> ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                    "mapbox tile probe unknown http=${code ?: "error"}, keeping mapbox")
            }
        }, "mapbox-tile-probe").apply { isDaemon = true; start() }
    }
}
