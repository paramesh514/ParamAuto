package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.geometry.LatLng

/** Mirrors the JSON packet broadcast by the comma's nav_broadcast process (UDP 28941). */
data class LaneInfo(
    val directions: List<String>,
    val active: Boolean,
)

data class SpeedLimitInfo(
    val limitMs: Double = 0.0,
    val offsetMs: Double = 0.0,
    val source: String = "",
)

/** Live power state (car 12V battery voltage feed via Galaxy /api/system/monitor). */
data class PowerState(
    val voltageV: Double,
    val currentA: Double = 0.0,
    val fanRpm: Int = 0,
    val pandaType: String = "",
)

data class NavManeuver(
    val valid: Boolean = false,
    val type: String = "",
    val modifier: String = "",
    val distanceM: Double = 0.0,
    /** Comma-computed totals for the whole remaining trip (SG instruction
     *  remainingDistanceMeters / remainingDurationSeconds); 0 = not guiding. */
    val remainingDistanceM: Double = 0.0,
    val remainingDurationSec: Double = 0.0,
    val street: String = "",
    val laneCount: Int = 0,
    val activeLaneDirection: String = "",
    val activeLaneIndex: Int = -1,
    val sameSideLaneCount: Int = 0,
    val lanes: List<LaneInfo> = emptyList(),
    /** Lane data provenance for journal: comma/mapbox/none. */
    val laneSource: String = "",
)

data class GpsPosition(
    val latitude: Double,
    val longitude: Double,
    val bearing: Double = 0.0,
    val speed: Double = 0.0,
    val hasFix: Boolean = false,
    /** Horizontal accuracy metres when the payload reports it (journal/policy only, never UI). */
    val accuracyM: Double? = null,
    /** Remaining validity ms when reported (SG location validForMs). */
    val validForMs: Double? = null,
    /** Payload source tag (e.g. "comma"); "phone" means our fed fix echoed back. */
    val sourceTag: String = "",
    /** Fix age ms when the payload reports ageMs/timestamp; null = unreported. */
    val fixAgeMs: Long? = null,
) {
    companion object {
        private val ACCURACY_KEYS = arrayOf("horizontalAccuracy", "accuracy", "accuracyM")

        /** The one comma-location JSON parse (SG status, params, snapshots). */
        fun fromJson(loc: JSONObject, speedMs: Double, nowMs: Long = System.currentTimeMillis(), defaultHasFix: Boolean = true): GpsPosition? {
            val lat = loc.optDouble("latitude", Double.NaN)
            val lng = loc.optDouble("longitude", Double.NaN)
            if (!lat.isFinite() || !lng.isFinite() || lat !in -90.0..90.0 || lng !in -180.0..180.0 ||
                (lat == 0.0 && lng == 0.0)) return null
            var accuracy: Double? = null
            for (k in ACCURACY_KEYS) {
                if (loc.has(k) && !loc.isNull(k)) {
                    val v = loc.optDouble(k, Double.NaN)
                    if (v.isFinite() && v > 0.0) { accuracy = v; break }
                }
            }
            val validFor = if (loc.has("validForMs") && !loc.isNull("validForMs"))
                loc.optDouble("validForMs", Double.NaN).takeIf { it.isFinite() } else null
            val ageMs: Long? = when {
                loc.has("ageMs") && !loc.isNull("ageMs") ->
                    loc.optDouble("ageMs", Double.NaN).takeIf { it.isFinite() && it >= 0.0 }?.coerceAtMost(86_400_000.0)?.toLong()
                loc.has("timestamp") && !loc.isNull("timestamp") -> {
                    val ts = loc.optDouble("timestamp", Double.NaN)
                    // Epoch millis (or seconds) fix stamp.
                    when {
                        !ts.isFinite() || ts <= 0.0 -> null
                        ts in 1e12..1e14 -> (nowMs - ts.toLong()).coerceAtLeast(0L)
                        ts in 1e9..1e11 -> (nowMs - (ts * 1000.0).toLong()).coerceAtLeast(0L)
                        else -> null
                    }
                }
                else -> null
            }
            return GpsPosition(
                latitude = lat, longitude = lng,
                bearing = loc.optDouble("bearing", 0.0).takeIf { it.isFinite() } ?: 0.0,
                speed = (if (loc.has("speed") && !loc.isNull("speed")) loc.optDouble("speed", speedMs) else speedMs)
                    .takeIf { it.isFinite() } ?: speedMs,
                hasFix = when {
                    validFor != null -> validFor > 0.0
                    loc.has("hasFix") && !loc.isNull("hasFix") -> loc.optBoolean("hasFix", false)
                    else -> defaultHasFix
                },
                accuracyM = accuracy,
                validForMs = validFor,
                sourceTag = if (loc.has("source") && !loc.isNull("source")) loc.optString("source", "") else "",
                fixAgeMs = ageMs,
            )
        }
    }
}

data class NavDestination(
    val name: String,
    val placeName: String,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val routeId: String = "main",
    val mapboxId: String? = null,
    val googlePlaceId: String? = null,
    val sessionToken: String? = null,
    val distanceM: Double? = null,
    val source: String = "",
    /** The comma's own place id (Addendum 158): set only on rows parsed
     *  from the comma's favorites/recents lists ([CommaPlaces]); it is
     *  the handle the removeFavorite / labelFavorite
     *  actions address. */
    val commaId: String? = null,
    /** The comma's favorite label (Addendum 158): "home" or "work" on
     *  a labeled comma favorite, null on every other place. Home and
     *  Work ARE comma favorites with this label — there is no separate
     *  phone-side store for them anymore. */
    val commaLabel: String? = null,
) {
    // I-17: a single zero is a real coordinate (equator / Greenwich
    // meridian); only the both-zero pair is the unset sentinel.
    val hasCoordinates: Boolean
        get() = latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
            !(latitude == 0.0 && longitude == 0.0)

    /**
     * Determines whether two NavDestination instances refer to the same geographical place,
     * ignoring non-essential search metadata (distanceM, mapboxId, sessionToken) and floating point jitter.
     */
    fun isSameAs(other: NavDestination?): Boolean {
        if (other == null) return false
        if (this === other) return true
        if (hasCoordinates && other.hasCoordinates) {
            val dLat = kotlin.math.abs(latitude - other.latitude)
            val dLng = kotlin.math.abs(longitude - other.longitude)
            return dLat < 0.0003 && dLng < 0.0003 &&
                (name.isBlank() || other.name.isBlank() || name.equals(other.name, ignoreCase = true))
        }
        if (hasCoordinates != other.hasCoordinates) {
            return false
        }
        return name.isNotBlank() && name.equals(other.name, ignoreCase = true) &&
            (placeName.isBlank() || other.placeName.isBlank() || placeName.equals(other.placeName, ignoreCase = true))
    }
}

data class RouteStep(
    val maneuverType: String = "turn",
    val maneuverModifier: String = "",
    val street: String = "",
    val instruction: String = "",
    val distanceM: Double = 0.0,
    val durationSec: Double = 0.0,
    val location: LatLng? = null,
    /** Real per-lane guidance from provider (Mapbox banner/intersections); empty = unknown, never synthesized. */
    val lanes: List<LaneInfo> = emptyList(),
)

data class RouteOption(
    val id: Int,
    val points: List<LatLng>,
    val durationMin: Int,
    val distanceMiles: Double,
    val summary: String,
    val congestions: List<String> = emptyList(),
    val geometry: String? = null,
    val steps: List<RouteStep> = emptyList(),
)

/** Build a RouteOption from comma API values (seconds + meters) —
 *  the duration/distance conversion that was copy-pasted at the 4
 *  construction sites (audit finding 14) now lives in [Units]. */
fun routeOptionFromApi(
    id: Int,
    points: List<LatLng>,
    durationSec: Double,
    distanceM: Double,
    summary: String
): RouteOption = RouteOption(
    id = id,
    points = points,
    durationMin = Units.durationMin(durationSec),
    distanceMiles = Units.milesTenths(distanceM),
    summary = summary
)

/** High-rate live telemetry plots from /api/plots/live (Section 4.3). */
data class GalaxyPlotsLive(
    val speedMps: Double?,
    val controlsActive: Boolean = false,
    val lateralControlActive: Boolean = false,
    val longitudinalControlActive: Boolean = false,
    val controlsFresh: Boolean = false,
    val poseFresh: Boolean = false,
    val lateralPid: Double = 0.0,
    val longitudinalPid: Double = 0.0,
    val desiredLongitudinalAccel: Double = 0.0,
    val actualLongitudinalAccel: Double = 0.0
)

/** Neural network driving model item from /api/models/manager (Section 6.3). */
data class GalaxyModelItem(
    val value: String,
    val label: String,
    val version: String,
    val series: String,
    val installed: Boolean,
    val selectable: Boolean,
    val downloadAvailable: Boolean,
    val unavailableReason: String? = null,
    val released: String = "",
    val builtin: Boolean = false,
    val artifactSizeBytes: Long = 0L,
    /** The comma's own size class: true unless the model requires the external GPU. */
    val small: Boolean = true,
    /**
     * StarPilot 2026-12-19: a big model from the separate
     * `jetsonModels` list — it runs on a Jetson over Jetlink, is
     * never installed/downloaded/deleted on the comma, and is
     * selectable only while Jetlink chooses the big model.
     */
    val jetsonOnly: Boolean = false,
    /** Where a Jetson model's ONNX is: "jetson" (built), "comma", or "download". */
    val jetsonWhere: String? = null
) {
    /** Non-blank display label, falling back to the model id. */
    fun displayLabel(): String = label.ifBlank { value }

    /** True when the model can be deleted from the comma. */
    fun isDeletable(): Boolean = installed && !builtin && !jetsonOnly
}

/** Sound pack item from /api/sounds (Section 6.3). */
data class GalaxySoundPack(
    val id: String,
    val name: String,
    val installed: Boolean
)

data class TelemetryPacket(
    val version: Int = 1,
    val timestamp: Double = System.currentTimeMillis() / 1000.0,
    val speedMs: Double = 0.0,
    /**
     * Actual comma-reported vehicle speed only (SG plots
     * speedMps / simulation), null when the comma publishes
     * none (legacy params). [speedMs] may carry phone-GPS
     * fallback or 0.0; the phone lockout must use this field
     * so stale/zero fallback never locks or unlocks it.
     */
    val commaSpeedMs: Double? = null,
    /**
     * True when comma speed is absent only because the plots
     * fetch was skipped/failed this poll (transient), vs the
     * comma explicitly publishing no/stale speed. Lockout
     * bridges transient misses via its 3 s freshness window
     * instead of unlocking on one dropped fetch (review r2).
     */
    val commaSpeedTransientMissing: Boolean = false,
    val cruiseActive: Boolean = false,
    val lateralControlActive: Boolean = false,
    val longitudinalControlActive: Boolean = false,
    val lateralPid: Double = 0.0,
    val plotsLive: GalaxyPlotsLive? = null,
    val experimentalMode: Boolean = false,
    val nav: NavManeuver = NavManeuver(),
    val speedLimit: SpeedLimitInfo = SpeedLimitInfo(),
    val leadPresent: Boolean = false,
    val leadDistanceM: Double = 0.0,
    val power: PowerState? = null,
    val gps: GpsPosition? = null,
    val mapboxToken: String? = null,
    val destination: NavDestination? = null,
    /**
     * Packet origin, bound at dispatch (agy round-6 F2): true
     * only for packets the poll loop just received from the
     * comma. Synthetic packets (power fallback, simulation)
     * carry false, so UI-side consumers never have to re-read
     * the client's mutable connection flag at delivery time —
     * the two raced in both directions.
     */
    val fromLiveComma: Boolean = false,
) {
    companion object {

        /** Last accepted speed limit (m/s) seen on a legacy params build; SG exposes none. */
        @Volatile
        private var lastKnownLimitMs: Double = 0.0

        /**
         * I-16: when [lastKnownLimitMs] was last backed by a real
         * source (comma payload or the phone route-limit mirror).
         * The fallback expires after [LAST_KNOWN_LIMIT_TTL_MS] —
         * it used to live forever, so a limit from a road driven
         * hours ago (or a previous trip) kept rendering as current
         * whenever the payload carried none. Reuse does NOT
         * refresh the stamp; only a fresh source does.
         */
        @Volatile
        private var lastKnownLimitAtMs: Long = 0L

        private const val LAST_KNOWN_LIMIT_TTL_MS = 120_000L

        /** The last-known limit if still fresh, else 0 (unknown). */
        private fun freshLastKnownLimitMs(): Double =
            if (lastKnownLimitMs > 0.0 &&
                System.currentTimeMillis() - lastKnownLimitAtMs <= LAST_KNOWN_LIMIT_TTL_MS
            ) {
                lastKnownLimitMs
            } else {
                0.0
            }

        /** Records a limit backed by a real source right now. */
        private fun noteFreshLimitMs(limitMs: Double) {
            if (limitMs > 0.0) {
                lastKnownLimitMs = limitMs
                lastKnownLimitAtMs = System.currentTimeMillis()
            }
        }

        /**
         * SLC band lookup shared by both builders. The comparison
         * runs in m/s on the comma's own bounds (offset_document.py
         * IMPERIAL_BOUNDS — the bands Galaxy labels 0–25, 26–34,
         * 35–43, 44–53, 54–63, 64–74, 75–98 mph): the bounds fall
         * between whole-mph limits, so unit-conversion rounding can
         * never flip a band the way an on-the-limit mph threshold
         * would. Above the top bound the device applies its
         * zero-offset band.
         */
        private fun bandOffsetMs(limitMs: Double, offsetAt: (Int) -> Double): Double = when {
            limitMs < 11.2 -> offsetAt(0)
            limitMs < 15.2 -> offsetAt(1)
            limitMs < 19.6 -> offsetAt(2)
            limitMs < 24.1 -> offsetAt(3)
            limitMs < 28.6 -> offsetAt(4)
            limitMs < 33.1 -> offsetAt(5)
            limitMs < 44.2 -> offsetAt(6)
            else -> 0.0
        }

        /**
         * Builds a packet from the comma's Galaxy API dump (GET /api/params/all).
         *
         * Nav data comes from the NavInstructionState parameter exactly as
         * navigationd writes it. The API publishes no live vehicle speed, so
         * [gpsSpeedMs] is the phone's GPS speed. The speed limit is the SLC's
         * last accepted limit (PreviousSpeedLimit); the offset is derived from
         * the Offset1..7 band the limit falls in, mirroring the SLC's own
         * band lookup. Params publish no per-lane directions, so [NavManeuver.lanes]
         * stays empty and only the lane cue ("lane X of N") is rendered.
         */
        fun fromParams(paramsJson: String, gpsSpeedMs: Double): TelemetryPacket? = try {
            val root = JSONObject(paramsJson)
            val nav: NavManeuver = when (val raw = root.opt("NavInstructionState")) {
                is JSONObject -> parseNav(raw)
                is String -> if (raw.isEmpty()) emptyNav() else try {
                    parseNav(JSONObject(raw))
                } catch (e: Exception) {
                    emptyNav()
                }
                else -> emptyNav()
            }
            val limitMs = root.optDouble("PreviousSpeedLimit", 0.0)
            var limitFromFreshSource = false
            // Route series active: phone route limit is fresher than
            // stale PreviousSpeedLimit and wins (2026-12-14 always-25).
            val routeMph = NavStateManager.speedLimitMph
            val routeSource = NavStateManager.routeLimitSource.ifEmpty { "route" }
            val routeAuthoritative = NavStateManager.usePhoneSpeedLimit &&
                NavStateManager.routeLimitSeries != null
            val routeWins = routeAuthoritative && routeMph > 0
            // Watcher precedence: a fresh comma:8080 reading is
            // the comma's own and outranks route + Previous.
            val freshWatcherMph = NavStateManager.freshWatcherMph()
            val watcherWins = freshWatcherMph != null
            val effectiveLimitMs = if (watcherWins) {
                limitFromFreshSource = true
                freshWatcherMph!! / Units.MS_TO_MPH
            } else if (routeWins) {
                limitFromFreshSource = true
                routeMph / Units.MS_TO_MPH
            } else if (routeAuthoritative) {
                0.0 // unknown here: UI shows last known dimmed+age, never stale Previous
            } else if (limitMs > 0.0) {
                limitFromFreshSource = true
                limitMs
            } else if (NavStateManager.usePhoneSpeedLimit && NavStateManager.speedLimitMph > 0) {
                limitFromFreshSource = true
                NavStateManager.speedLimitMph / Units.MS_TO_MPH
            } else if (NavStateManager.usePhoneSpeedLimit) {
                // I-16: expiring fallback only (see freshLastKnownLimitMs).
                freshLastKnownLimitMs()
            } else {
                0.0
            }
            if (limitFromFreshSource) noteFreshLimitMs(effectiveLimitMs)
            val limitMph = effectiveLimitMs * Units.MS_TO_MPH
            val offsetMph = if (limitMph < 1.0) 0.0 else
                bandOffsetMs(effectiveLimitMs) { band -> root.optDouble("Offset${band + 1}", 0.0) }
            val gps: GpsPosition? = when (val raw = root.opt("LastGPSPosition")) {
                is JSONObject -> parseGps(raw)
                is String -> if (raw.isBlank()) null else try {
                    parseGps(JSONObject(raw))
                } catch (_: Exception) {
                    null
                }
                else -> null
            }
            val dest: NavDestination? = when (val raw = root.opt("NavDestination")) {
                is JSONObject -> parseDestination(raw)
                is String -> if (raw.isBlank()) null else try {
                    parseDestination(JSONObject(raw))
                } catch (_: Exception) {
                    null
                }
                else -> null
            }
            val mbToken = root.optString("MapboxPublicKey", "").trim().ifEmpty { null }
            // Car type for the car-screen image, when comma
            // params carry it; absent = generic image.
            listOf("CarFingerprint", "Fingerprint", "CarType")
                .firstNotNullOfOrNull {
                    if (root.isNull(it)) null
                    else CarImagePolicy.clean(root.optString(it, ""))
                }?.let { NavStateManager.updateCarType(it) }

            TelemetryPacket(
                version = 3,
                timestamp = System.currentTimeMillis() / 1000.0,
                speedMs = gpsSpeedMs,
                cruiseActive = false,
                experimentalMode = false,
                nav = nav,
                speedLimit = SpeedLimitInfo(
                    limitMs = effectiveLimitMs,
                    offsetMs = offsetMph / Units.MS_TO_MPH,
                    // I-16: honest provenance — the comma's own
                    // PreviousSpeedLimit is "sg"; a phone-derived
                    // limit is "route" (it may come from Google,
                    // Mapbox, or OSM — labeling it "mapbox" was a
                    // fabrication, and "Previous" matched no label).
                    source = if (watcherWins) WatcherSpeedLimit.SOURCE_LABEL else if (routeWins) routeSource else if (limitMs >= 1.0) "sg" else if (effectiveLimitMs >= 1.0) "route" else "",
                ),
                leadPresent = false,
                leadDistanceM = 0.0,
                gps = gps,
                mapboxToken = mbToken,
                destination = dest,
            )
        } catch (e: Exception) {
            null
        }

        /**
         * Builds a packet from SecretGoodStarPilot's typed Galaxy APIs:
         * GET /api/navigation/status plus GET /api/plots/live.
         *
         * Field sourcing (see TYPED_API_MAP.md):
         * - maneuver: instruction {maneuverType, maneuverModifier ("none" → ""),
         *   distanceMeters, text, remaining*} plus lane guidance when the
         *   instruction carries it (lanes / laneCount / activeLaneIndex) —
         *   all parsed by the one layer-2 parser, [SgInstruction].
         * - speed: plots.speedMps (real vehicle speed), falling back to phone GPS.
         * - cruiseActive: plots.controlsActive.
         * - gps: status.location; fix = validForMs > 0 when the field is present (a lastKnown payload carries validForMs 0 and is NOT a fix).
         * - destination: status.destination (address falls back to name).
         * - speed limit: NOT exposed by any SG typed GET, so limit stays 0
         *   (the UI's no-limit path). The offset is the SLC band value for the
         *   last known legacy limit when both are available, else 0.
         */
        fun fromSg(
            navStatus: JSONObject,
            plots: JSONObject?,
            slcOffsetsMph: DoubleArray?,
            gpsSpeedMs: Double
        ): TelemetryPacket {
            val instr = navStatus.optJSONObject("instruction")
            // THE instruction parse lives in layer 2 (SgInstruction);
            // NavigationManager's snapshot writer calls the same one,
            // so the two 1-second writers can never disagree about the
            // maneuver again (the 2026-11-06 lane-blink fix).
            val nav: NavManeuver = SgInstruction.parse(instr, navStatus)

            // The server wraps the plot signals in a `values`
            // envelope (Addendum 149; API audit 2026-11-26):
            // {schemaVersion, state, values: {...signals} | null
            // when stale}. Older servers sent the fields flat —
            // accept both. A null `values` reads as no signals:
            // speed falls back to phone GPS, controls read off.
            val signals = plots?.let { it.optJSONObject("values") ?: it }
            val plotsSpeed: Double? = signals?.let {
                if (it.has("speedMps") && !it.isNull("speedMps")) {
                    it.optDouble("speedMps", Double.NaN).takeUnless { v -> v.isNaN() }
                } else null
            }
            val speedMs = plotsSpeed ?: gpsSpeedMs
            val cruiseActive = signals?.let {
                it.has("controlsActive") && !it.isNull("controlsActive") &&
                    it.optBoolean("controlsActive", false)
            } == true
            val lateralActive = signals?.optBoolean("lateralControlActive", false) == true
            val longitudinalActive = signals?.optBoolean("longitudinalControlActive", false) == true
            val controlsFresh = signals?.optBoolean("controlsFresh", false) == true
            val poseFresh = signals?.optBoolean("poseFresh", false) == true
            val lateralPid = signals?.optDouble("lateralPid", 0.0) ?: 0.0
            val longitudinalPid = signals?.optDouble("longitudinalPid", 0.0) ?: 0.0
            val desiredAccel = signals?.optDouble("desiredLongitudinalAccel", signals.optDouble("desiredAccelMps2", 0.0)) ?: 0.0
            val actualAccel = signals?.optDouble("actualLongitudinalAccel", signals.optDouble("actualAccelMps2", 0.0)) ?: 0.0

            val plotsLive = if (plots != null) {
                GalaxyPlotsLive(
                    speedMps = plotsSpeed,
                    controlsActive = cruiseActive,
                    lateralControlActive = lateralActive,
                    longitudinalControlActive = longitudinalActive,
                    controlsFresh = controlsFresh,
                    poseFresh = poseFresh,
                    lateralPid = lateralPid,
                    longitudinalPid = longitudinalPid,
                    desiredLongitudinalAccel = desiredAccel,
                    actualLongitudinalAccel = actualAccel
                )
            } else null

            val gps: GpsPosition? = navStatus.optJSONObject("location")?.let { GpsPosition.fromJson(it, speedMs) }

            val dest: NavDestination? = navStatus.optJSONObject("destination")?.let { d ->
                val lat = d.optDouble("latitude", Double.NaN)
                val lng = d.optDouble("longitude", Double.NaN)
                val name = d.optString("name", "")
                if (lat.isNaN() || lng.isNaN() || name.isEmpty()) null
                else {
                    val address = d.optString("address", "")
                    NavDestination(
                        name = name,
                        placeName = address.ifEmpty { name },
                        latitude = lat,
                        longitude = lng,
                    )
                }
            }

            var limitFromPayload = false
            var limitFromWatcher = false
            var limitFromFreshSource = false
            val parsedLimitMs: Double = run {
                // Watcher precedence: a fresh comma:8080 reading
                // outranks payload/route values (see fromParams).
                NavStateManager.freshWatcherMph()?.let { mph ->
                    limitFromWatcher = true
                    limitFromFreshSource = true
                    return@run mph / Units.MS_TO_MPH
                }
                // The one payload-limit parse (layer 2, SpeedLimitParse);
                // this block and NavigationManager's snapshot writer used
                // to probe the same keys with opposite unit heuristics.
                val payloadMs = SpeedLimitParse.payloadLimitMs(navStatus, plots)
                if (payloadMs > 0.0) {
                    limitFromPayload = true
                    limitFromFreshSource = true
                    return@run payloadMs
                }

                if (NavStateManager.usePhoneSpeedLimit && NavStateManager.speedLimitMph > 0) {
                    limitFromFreshSource = true
                    return@run NavStateManager.speedLimitMph / Units.MS_TO_MPH
                }

                if (NavStateManager.usePhoneSpeedLimit) {
                    // I-16: expiring fallback only; reuse must not
                    // refresh its own freshness stamp.
                    return@run if (NavStateManager.usePhoneSpeedLimit && NavStateManager.routeLimitSeries != null) 0.0 else freshLastKnownLimitMs()
                }

                0.0
            }
            if (limitFromFreshSource) {
                noteFreshLimitMs(parsedLimitMs)
                // The speedLimitMph mirror write lives in the caller
                // (CommaClient.fetchSgTelemetry) — a parser must not
                // mutate global state (audit finding 17).
            }

            val limitMph = parsedLimitMs * Units.MS_TO_MPH
            val offsetMph = if (limitMph >= 1.0 && slcOffsetsMph != null) {
                bandOffsetMs(parsedLimitMs) { band -> slcOffsetsMph.getOrElse(band) { 0.0 } }
            } else 0.0

            return TelemetryPacket(
                version = 3,
                timestamp = System.currentTimeMillis() / 1000.0,
                speedMs = speedMs,
                commaSpeedMs = plotsSpeed,
                commaSpeedTransientMissing = plots == null,
                cruiseActive = cruiseActive,
                lateralControlActive = lateralActive,
                longitudinalControlActive = longitudinalActive,
                lateralPid = lateralPid,
                plotsLive = plotsLive,
                experimentalMode = false,
                nav = nav,
                speedLimit = SpeedLimitInfo(
                    limitMs = parsedLimitMs,
                    offsetMs = offsetMph / Units.MS_TO_MPH,
                    source = when {
                        parsedLimitMs <= 0.0 -> ""
                        limitFromWatcher ->
                            WatcherSpeedLimit.SOURCE_LABEL
                        limitFromPayload -> "sg"
                        else -> "route" // I-16: phone-derived, provider varies
                    },
                ),
                leadPresent = false,
                leadDistanceM = 0.0,
                gps = gps,
                destination = dest,
                power = NavStateManager.latestPower,
            )
        }

        private fun parseDestination(o: JSONObject): NavDestination? {
            val lat = o.optDouble("latitude", Double.NaN)
            val lng = o.optDouble("longitude", Double.NaN)
            if (lat.isNaN() || lng.isNaN()) return null
            val name = o.optString("name", "").ifEmpty { o.optString("place_name", "") }
            val placeName = o.optString("place_name", name)
            if (name.isEmpty() && placeName.isEmpty()) return null
            return NavDestination(
                name = name,
                placeName = placeName,
                latitude = lat,
                longitude = lng,
                routeId = o.optString("routeId", "main")
            )
        }

        private fun parseGps(o: JSONObject): GpsPosition? = GpsPosition.fromJson(o, o.optDouble("speed", 0.0), defaultHasFix = false)

        private fun parseNav(n: JSONObject): NavManeuver =
            if (!n.optBoolean("valid", false)) emptyNav()
            else NavManeuver(
                valid = true,
                type = n.optString("maneuverType", ""),
                modifier = n.optString("maneuverModifier", ""),
                distanceM = n.optDouble("maneuverDistance", 0.0),
                street = n.optString("maneuverPrimaryText", ""),
                laneCount = n.optInt("laneCount", 0),
                activeLaneDirection = n.optString("activeLaneDirection", ""),
                activeLaneIndex = n.optInt("activeLaneIndex", -1),
                sameSideLaneCount = n.optInt("sameSideLaneCount", 0),
                lanes = emptyList(),
            )

        private fun emptyNav(): NavManeuver = NavManeuver(
            valid = false, type = "", modifier = "", distanceM = 0.0, street = "",
            laneCount = 0, activeLaneDirection = "", activeLaneIndex = -1,
            sameSideLaneCount = 0, lanes = emptyList(),
        )

    }
}
