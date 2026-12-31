package com.parampilot.auto

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comma watcher speed limit (Paramesh, 2026-12-26): the param
 * watcher on the comma publishes its own speed-limit reading at
 * `http://<comma-ip>:8080/api` (LAN-only, no auth now; Galaxy
 * owns 8083 on the comma, the watcher is 8080):
 *
 *   speed_limit_mph    int|null   (e.g. 45)
 *   speed_limit_source "osm"|"unknown"|null
 *   speed_limit_road   string|null
 *   speed_limit_at     ISO8601 UTC|null
 *   gps_fix            bool
 *
 * Transport rule (8080 only — no bogala.in cloud fetch, Cloud/
 * Comma Connect keep existing behavior): Local (IP) and
 * Bluetooth fetch 8080 at the learned
 * comma IP; every other mode/transport fetches nothing here.
 * Bluetooth has no IP route of its own, so it uses the learned
 * local IP if reachable and otherwise stays honestly unknown.
 *
 * No auth on the LAN endpoint now; an optional Bearer token can
 * still be pasted in Settings -> Phone data (Keystore-encrypted,
 * [WatcherTokenStore]) and is sent when saved, for if the
 * watcher re-enables auth. The token is never required.
 *
 * Driving state (indicators/blindspot/accel/lead, same payload)
 * is gated by the "Bogala connect" Phone-data toggle (default
 * OFF, Paramesh 2026-12-26): toggle off = no driving-state
 * display and no driving-state application. The speed limit
 * itself stays Local/Bluetooth ungated — his wording gated
 * driving state only.
 *
 * A fresh watcher reading (age < [FRESH_MS], gps_fix true) is the
 * comma's own reading and takes precedence over the phone
 * route-derived limit; stale/null falls back to the existing
 * route logic and the sign shows --/unknown, never a stale value.
 * Display application lives in NavStateManager; this file is the
 * pure policy/parse/freshness core plus the throttled poller.
 */
object WatcherSpeedLimit {

    const val PORT = 8080
    const val PATH = "/api"

    /** Freshness window for speed_limit_at (Paramesh contract). */
    const val FRESH_MS = 120_000L

    /** Tolerated watcher clock lead; beyond this the stamp is bogus. */
    const val MAX_CLOCK_SKEW_MS = 30_000L

    /** Poll cadence: the limit changes per road segment, not per second. */
    const val POLL_MS = 10_000L

    const val SOURCE_LABEL = "bogala"

    enum class Endpoint { COMMA_8080, NONE }

    data class Decision(
        val endpoint: Endpoint,
        val reason: String,
        /** False = poll 8080 for Bogala driving/body only
         *  (CC/Cloud), speed-limit source unchanged (bug 128). */
        val applySpeedLimit: Boolean = endpoint == Endpoint.COMMA_8080
    )

    fun decide(
        mode: String?,
        transport: NavStateManager.TransportType,
        noComma: Boolean,
        bogalaConnectOn: Boolean = false
    ): Decision = when {
        noComma || mode == CommaClient.MODE_PHONE_ONLY ->
            Decision(Endpoint.NONE, "phone-only/no comma", false)
        mode == CommaClient.MODE_LOCAL ->
            Decision(Endpoint.COMMA_8080, "local mode", true)
        mode == CommaClient.MODE_BLUETOOTH || mode == SunnyBle.MODE ->
            Decision(Endpoint.COMMA_8080,
                "bluetooth mode (learned local IP)", true)
        mode == CommaClient.MODE_COMMA_CONNECT ->
            if (bogalaConnectOn) Decision(Endpoint.COMMA_8080,
                "comma connect + bogala connect (learned local IP, driving only)", false)
            else Decision(Endpoint.NONE,
                "comma connect: bogala off, 8080 is local only", false)
        mode == CommaClient.MODE_CLOUD ->
            if (bogalaConnectOn) Decision(Endpoint.COMMA_8080,
                "galaxy cloud + bogala connect (learned local IP, driving only)", false)
            else Decision(Endpoint.NONE,
                "galaxy cloud: existing behavior, 8080 is local only", false)
        transport == NavStateManager.TransportType.IP ->
            Decision(Endpoint.COMMA_8080, "auto + local transport", true)
        transport == NavStateManager.TransportType.BLUETOOTH ->
            Decision(Endpoint.COMMA_8080,
                "auto + bluetooth transport (learned local IP)", true)
        transport == NavStateManager.TransportType.CLOUD ->
            if (bogalaConnectOn) Decision(Endpoint.COMMA_8080,
                "auto + cloud + bogala connect (learned local IP, driving only)", false)
            else Decision(Endpoint.NONE,
                "auto + cloud transport: existing behavior", false)
        else ->
            if (bogalaConnectOn) Decision(Endpoint.COMMA_8080,
                "auto + no active transport + bogala connect (learned/hotspot IP, driving only)", false)
            else Decision(Endpoint.NONE,
                "no active local/bluetooth transport", false)
    }

    /** One watcher reading; null fields are honest unknowns. */
    data class Reading(
        val mph: Int?,
        val source: String?,
        val road: String?,
        val atMs: Long?,
        val gpsFix: Boolean
    )

    /**
     * Parse the contract JSON. Fields are top-level per contract;
     * one nested object level is also searched so a wrapper object
     * from the watcher half cannot silently blank the sign.
     * Returns null only for malformed JSON / no contract fields.
     */
    fun parse(body: String): Reading? {
        val root = try {
            JSONObject(body)
        } catch (_: Exception) {
            return null
        }
        val obj = contractObject(root) ?: return null
        return Reading(
            mph = parseMph(obj.opt("speed_limit_mph")),
            source = obj.optNonBlankString("speed_limit_source"),
            road = obj.optNonBlankString("speed_limit_road"),
            atMs = parseAtMs(obj.opt("speed_limit_at")),
            gpsFix = obj.optBoolean("gps_fix", false)
        )
    }

    private fun contractObject(root: JSONObject): JSONObject? =
        findContractObject(root, ::hasContractField)

    /** Top-level or one nested level (wrapper tolerance). */
    private fun findContractObject(
        root: JSONObject,
        hasField: (JSONObject) -> Boolean
    ): JSONObject? {
        if (hasField(root)) return root
        val keys = root.keys()
        while (keys.hasNext()) {
            val nested = root.optJSONObject(keys.next()) ?: continue
            if (hasField(nested)) return nested
        }
        return null
    }

    private fun hasContractField(obj: JSONObject): Boolean =
        obj.has("speed_limit_mph") || obj.has("speed_limit_at") ||
            obj.has("speed_limit_source") || obj.has("gps_fix")

    /**
     * Null-safe string read: Android org.json optString returns
     * the literal "null" for a JSON null (review r1 HIGH), which
     * would pollute the journal and change-detection.
     */
    private fun JSONObject.optNonBlankString(key: String): String? {
        if (isNull(key)) return null
        return optString(key, "").trim()
            .takeIf { it.isNotEmpty() && it != "null" }
    }

    /**
     * Normalize a pasted token: strip an optional "Bearer "
     * prefix (the settings hint invites it), reject embedded
     * whitespace/control characters that would corrupt the
     * Authorization header. Null = empty or invalid.
     */
    fun sanitizeToken(raw: String?): String? {
        var clean = raw?.trim()?.ifEmpty { null } ?: return null
        if (clean.equals("Bearer", ignoreCase = true)) return null
        if (clean.startsWith("Bearer ", ignoreCase = true)) {
            clean = clean.substring(7).trim()
        }
        if (clean.isEmpty() || clean.any { it.isWhitespace() || it.isISOControl() }) {
            return null
        }
        return clean
    }

    /** Whole mph in a sane posted-limit range, else unknown. */
    private fun parseMph(raw: Any?): Int? {
        val value = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        if (!value.isFinite()) return null
        val mph = kotlin.math.round(value).toInt()
        return mph.takeIf { it in 1..120 }
    }

    /** Shared timestamp parse for watcher body state. */
    fun parseAtMsPublic(raw: Any?): Long? = parseAtMs(raw)

    /** ISO8601 UTC per contract; epoch s/ms accepted defensively. */
    private fun parseAtMs(raw: Any?): Long? = when (raw) {
        is Number -> {
            val v = raw.toLong()
            when {
                v <= 0L -> null
                v < 100_000_000_000L -> v * 1000L // epoch seconds
                else -> v // epoch millis
            }
        }
        is String -> {
            val text = raw.trim()
            if (text.isEmpty()) {
                null
            } else {
                try {
                    Instant.parse(text).toEpochMilli()
                } catch (_: Exception) {
                    try {
                        OffsetDateTime.parse(text).toInstant()
                            .toEpochMilli()
                    } catch (_: Exception) {
                        text.toLongOrNull()?.let { parseAtMs(it) }
                    }
                }
            }
        }
        else -> null
    }

    /** Age of a reading at [nowMs]; null when unstamped. */
    fun ageMs(reading: Reading, nowMs: Long): Long? =
        reading.atMs?.let { nowMs - it }

    /**
     * Fresh = real limit + GPS fix + stamp younger than [FRESH_MS]
     * (small future skew tolerated, a far-future stamp is bogus).
     */
    fun isFresh(reading: Reading, nowMs: Long): Boolean {
        if (reading.mph == null || !reading.gpsFix) return false
        val age = ageMs(reading, nowMs) ?: return false
        return age >= -MAX_CLOCK_SKEW_MS && age < FRESH_MS
    }

    /** Freshness of an already-applied limit (expiry checks). */
    fun isFreshAt(mph: Int, atMs: Long, nowMs: Long): Boolean =
        mph > 0 && isStampFresh(atMs, nowMs, FRESH_MS)

    enum class DisplayChoice { WATCHER, ROUTE, UNKNOWN }

    /**
     * Precedence: fresh watcher (comma's own reading) wins over
     * the phone route-derived limit; otherwise route, else the
     * honest unknown (--). Never a stale watcher value.
     */
    fun displayChoice(
        watcher: Reading?,
        routeMph: Int,
        nowMs: Long
    ): DisplayChoice = when {
        watcher != null && isFresh(watcher, nowMs) ->
            DisplayChoice.WATCHER
        routeMph > 0 -> DisplayChoice.ROUTE
        else -> DisplayChoice.UNKNOWN
    }

    /** Driving-state freshness: state changes fast and the poll
     *  is 10 s, so 30 s (3 missed polls) is stale/unknown. */
    const val DRIVING_FRESH_MS = 30_000L

    /**
     * Watcher driving state (same 8080 payload). Every field is
     * nullable: null is honest unknown, never coerced to false/0.
     */
    data class DrivingState(
        val indicatorLeft: Boolean?,
        val indicatorRight: Boolean?,
        val blindspotLeft: Boolean?,
        val blindspotRight: Boolean?,
        val accelerationMps2: Double?,
        val decelerationMps2: Double?,
        val leadPresent: Boolean?,
        val leadSpeedMps: Double?,
        val atMs: Long?,
        // Adjacent-lane existence (modelV2 laneLines mechanism):
        // lane_count/current_lane are published null — total
        // lanes and current lane are NOT knowable, never shown.
        val laneLeftExists: Boolean? = null,
        val laneRightExists: Boolean? = null,
        val laneLeftProb: Double? = null,
        val laneRightProb: Double? = null,
        val laneLeftWidthM: Double? = null,
        val laneRightWidthM: Double? = null,
        val laneAtMs: Long? = null
    )

    fun parseDriving(body: String): DrivingState? {
        val root = try {
            JSONObject(body)
        } catch (_: Exception) {
            return null
        }
        val obj = drivingObject(root) ?: return null
        return DrivingState(
            indicatorLeft = obj.optNullableBoolean("indicator_left"),
            indicatorRight = obj.optNullableBoolean("indicator_right"),
            blindspotLeft = obj.optNullableBoolean("blindspot_left"),
            blindspotRight = obj.optNullableBoolean("blindspot_right"),
            accelerationMps2 =
                obj.optNullableDouble("acceleration_mps2"),
            decelerationMps2 =
                obj.optNullableDouble("deceleration_mps2"),
            leadPresent = obj.optNullableBoolean("lead_present"),
            leadSpeedMps = obj.optNullableDouble("lead_speed_mps")
                ?.takeIf { it >= 0.0 },
            atMs = parseAtMs(obj.opt("driving_at")),
            laneLeftExists =
                obj.optNullableBoolean("lane_left_exists"),
            laneRightExists =
                obj.optNullableBoolean("lane_right_exists"),
            laneLeftProb = obj.optNullableDouble("lane_left_prob"),
            laneRightProb = obj.optNullableDouble("lane_right_prob"),
            laneLeftWidthM =
                obj.optNullableDouble("lane_left_width_m"),
            laneRightWidthM =
                obj.optNullableDouble("lane_right_width_m"),
            laneAtMs = parseAtMs(obj.opt("lane_at"))
        )
    }

    private fun drivingObject(root: JSONObject): JSONObject? =
        findContractObject(root, ::hasDrivingField)

    private fun hasDrivingField(obj: JSONObject): Boolean =
        listOf(
            "indicator_left", "indicator_right",
            "blindspot_left", "blindspot_right",
            "acceleration_mps2", "deceleration_mps2",
            "lead_present", "lead_speed_mps", "driving_at",
            "lane_left_exists", "lane_right_exists", "lane_at"
        ).any { obj.has(it) }

    private fun JSONObject.optNullableBoolean(key: String): Boolean? =
        if (isNull(key)) null else when (val v = opt(key)) {
            is Boolean -> v
            is String -> v.trim().lowercase()
                .takeIf { it == "true" || it == "false" }
                ?.toBoolean()
            else -> null
        }

    private fun JSONObject.optNullableDouble(key: String): Double? =
        if (isNull(key)) null else when (val v = opt(key)) {
            is Number -> v.toDouble().takeIf { it.isFinite() }
            is String -> v.trim().toDoubleOrNull()
                ?.takeIf { it.isFinite() }
            else -> null
        }

    fun isStampFresh(
        atMs: Long?, nowMs: Long, windowMs: Long
    ): Boolean {
        val at = atMs ?: return false
        val age = nowMs - at
        return age >= -MAX_CLOCK_SKEW_MS && age < windowMs
    }

    fun isDrivingFresh(state: DrivingState?, nowMs: Long): Boolean =
        isStampFresh(state?.atMs, nowMs, DRIVING_FRESH_MS)

    /**
     * Driving-state gate (Paramesh): Bogala-connect toggle ON
     * and a Local/Bluetooth 8080 decision. Toggle off means the
     * driving fields are neither applied nor displayed (the
     * speed-limit fetch on the same endpoint continues ungated).
     */
    fun drivingGate(
        bogalaConnectOn: Boolean,
        decision: Decision
    ): Pair<Boolean, String> = when {
        !bogalaConnectOn ->
            false to "bogala connect toggle off"
        decision.endpoint != Endpoint.COMMA_8080 ->
            false to decision.reason
        else -> true to "bogala connect on (${decision.reason})"
    }

    /**
     * Iconified 4-cluster telemetry label, shared phone + car:
     *   [signals] │ [BSM L/R] │ [lead] │ [a +0.0  d 0.0]
     * Filled vs outlined chevrons (◀/◁, ▶/▷) encode active vs idle;
     * null booleans stay honest "?", never a fabricated off/clear.
     * Null when stale: absence is the unknown display.
     */
    fun drivingLabel(state: DrivingState?, nowMs: Long): String? {
        if (state == null || !isDrivingFresh(state, nowMs)) {
            return null
        }
        val sb = StringBuilder(64)
        // 1. Signals cluster: filled when active, outline when idle, ? when unknown.
        sb.append(
            when (state.indicatorLeft) {
                true -> "◀"
                false -> "◁"
                null -> "◀?"
            }
        ).append(' ').append(
            when (state.indicatorRight) {
                true -> "▶"
                false -> "▷"
                null -> "▶?"
            }
        )
        // 2. BSM cluster: car icon + L/R status dots.
        sb.append(" │ 🚘 L").append(
            when (state.blindspotLeft) {
                true -> "●"
                false -> "○"
                null -> "?"
            }
        ).append(" R").append(
            when (state.blindspotRight) {
                true -> "●"
                false -> "○"
                null -> "?"
            }
        )
        // 3. Lead cluster: front-car icon + live speed or No lead / ?.
        sb.append(" │ 🚗 ")
        val leadSpeed = state.leadSpeedMps
        val leadMph = if (state.leadPresent == true && leadSpeed != null && leadSpeed.isFinite()) {
            val mph = (leadSpeed * Units.MS_TO_MPH).coerceAtLeast(0.0)
            if (mph.isFinite() && mph < 1e6) mph else null
        } else null
        when {
            leadMph != null -> {
                sb.append(kotlin.math.floor(leadMph + 0.5 + 1e-9).toInt()).append(" mph")
            }
            state.leadPresent == false -> sb.append("No lead")
            else -> sb.append('?')
        }
        // 4. Kinematics cluster (integer-tenths formatting: zero Locale/Formatter GC).
        val hasA = state.accelerationMps2 != null
        val hasD = state.decelerationMps2 != null
        if (hasA || hasD) {
            sb.append(" │ ")
            if (hasA) {
                sb.append("a ")
                HudTokens.appendTenths(state.accelerationMps2!!, signed = true, sb)
            }
            if (hasA && hasD) sb.append("  ")
            if (hasD) {
                sb.append("d ")
                HudTokens.appendTenths(state.decelerationMps2!!, signed = false, sb)
            }
        }
        return sb.toString()
    }

    /**
     * Normalize a learned endpoint ("192.168.1.5", a URL, host:port)
     * to a bare private-LAN host, or null. The Bearer token must
     * only ever ride to a private address (PrivateHostPolicy) —
     * a cloud hostname or public IP in a learned slot is refused.
     */
    fun privateHostOf(endpoint: String?): String? {
        val trimmed = endpoint?.trim()
            ?.removePrefix("http://")
            ?.removePrefix("https://")
            ?.substringBefore("/")
            ?.trim()
            ?.ifEmpty { null }
            ?: return null
        // Bracketed IPv6 literal: only loopback is a learned
        // comma address we accept; other IPv6 is refused rather
        // than mangled by the port split below.
        val host = if (trimmed.startsWith("[")) {
            trimmed.substringBefore("]").removePrefix("[")
        } else {
            trimmed.substringBefore(":")
        }.trim().ifEmpty { null } ?: return null
        return host.takeIf { PrivateHostPolicy.isPrivateLanHost(it) }
    }

    fun urlFor(host: String): String =
        if (host.contains(':')) "http://[$host]:$PORT$PATH"
        else "http://$host:$PORT$PATH"

    /**
     * Ordered private candidate hosts for the comma:8080 watcher poller.
     *
     * Order:
     * 1. [learnedFirst] (the comma's own latest proven LAN host) and
     *    [liveAndLearned] (current learned/live local endpoints) so
     *    home-LAN / DHCP-moved addresses succeed on attempt #1.
     * 2. [GalaxyLinks.HOTSPOT_GATEWAY] (172.31.254.1, comma hotspot
     *    gateway) before stale [savedFallbacks] so driving away from
     *    home on the comma Wi-Fi hotspot (bug 129) reaches 8080 without
     *    first timing out on stale home-LAN saved/scanned entries.
     * 3. [savedFallbacks] (user-saved / last-scanned fallback IPs).
     *
     * Filters to private LAN hosts (no cloud/public) and excludes
     * loopback (e.g. BLE bridge 127.0.0.1 pseudo-endpoint),
     * deduplicating in order. No fixed personal LAN IPs.
     */
    fun watcherCandidateHosts(
        learnedFirst: String?,
        liveAndLearned: List<String?>,
        savedFallbacks: List<String?>
    ): List<String> {
        val raw = ArrayList<String?>(
            1 + liveAndLearned.size + 1 + savedFallbacks.size
        )
        raw.add(learnedFirst)
        raw.addAll(liveAndLearned)
        raw.add(GalaxyLinks.HOTSPOT_GATEWAY)
        raw.addAll(savedFallbacks)
        return raw.mapNotNull { entry ->
            privateHostOf(entry)?.takeIf {
                !it.startsWith("127.") && it != "::1"
            }
        }.distinct()
    }
}

/**
 * Lead-car lane-change suggestion (Paramesh, 2026-12-26): when
 * the lead car is slower than limit - threshold (configurable,
 * default 5 mph), suggest switching lanes on phone + car. Same
 * decision both surfaces (shared business layer in
 * NavStateManager). Bogala-connect toggle ON only, fresh lead +
 * fresh known limit only, blindspot/indicator context suppresses,
 * 60 s cooldown with re-arm when the condition clears.
 */
object LeadLaneSuggestion {

    const val COOLDOWN_MS = 60_000L
    const val DEFAULT_THRESHOLD_MPH = 5
    const val DISPLAY_MS = 15_000L

    data class Inputs(
        val bogalaConnectOn: Boolean,
        val drivingFresh: Boolean,
        val leadPresent: Boolean?,
        val leadSpeedMps: Double?,
        val limitMph: Int,
        val limitFresh: Boolean,
        val thresholdMph: Int,
        val blindspotLeft: Boolean?,
        val blindspotRight: Boolean?,
        val indicatorLeft: Boolean?,
        val indicatorRight: Boolean?,
        /** Lane-guidance evidence for journal (maneuver lanes,
         *  not current lane — see class doc). */
        val laneEvidence: String = "lanes unknown",
        val laneLeftExists: Boolean? = null,
        val laneRightExists: Boolean? = null,
        val laneLeftProb: Double? = null,
        val laneRightProb: Double? = null,
        val laneLeftWidthM: Double? = null,
        val laneRightWidthM: Double? = null,
        /** lane_at fresh (<30 s): existence evidence is current. */
        val laneFresh: Boolean = false,
        /** Slow-lead condition also held on the previous poll. */
        val sustained: Boolean = false
    )

    enum class Kind { SUGGEST, SUPPRESSED, NONE }

    data class Decision(
        val kind: Kind,
        val reason: String,
        val message: String? = null,
        /** True when the slow-lead condition is absent, so the
         *  next trigger may fire immediately (re-arm). */
        val rearm: Boolean = false,
        /** Cooldown suppress must not wipe a showing suggestion
         *  before DISPLAY_MS expires (review r2). */
        val keepActiveOnSuppress: Boolean = false
    )

    fun decide(
        inputs: Inputs,
        nowMs: Long,
        lastSuggestedMs: Long,
        armed: Boolean
    ): Decision {
        if (!inputs.bogalaConnectOn) {
            return Decision(Kind.NONE, "bogala connect toggle off",
                rearm = true)
        }
        if (!inputs.drivingFresh) {
            return Decision(Kind.NONE, "driving state stale/unknown",
                rearm = true)
        }
        if (inputs.leadPresent != true) {
            return Decision(Kind.NONE,
                if (inputs.leadPresent == false) "no lead car"
                else "lead presence unknown", rearm = true)
        }
        val leadMps = inputs.leadSpeedMps
            ?: return Decision(Kind.NONE, "lead speed unknown",
                rearm = true)
        if (inputs.limitMph <= 0 || !inputs.limitFresh) {
            return Decision(Kind.NONE, "speed limit unknown/stale",
                rearm = true)
        }
        val leadMph = leadMps * Units.MS_TO_MPH
        val threshold = inputs.thresholdMph.coerceIn(0, 20)
        // Strict <: exactly limit-threshold is not slow enough.
        if (!(leadMph < inputs.limitMph - threshold)) {
            return Decision(Kind.NONE,
                "lead ${leadMph.toInt()} mph not below " +
                    "${inputs.limitMph}-$threshold", rearm = true)
        }
        if (inputs.indicatorLeft == true ||
            inputs.indicatorRight == true
        ) {
            return Decision(Kind.SUPPRESSED,
                "already indicating; " + laneEvidence(inputs))
        }
        if (!inputs.sustained) {
            return Decision(Kind.SUPPRESSED,
                "lead slow not yet sustained (needs 2 polls); " +
                    laneEvidence(inputs))
        }
        // Directional ONLY on proven evidence: adjacent lane
        // exists (fresh lane_at) AND that side's blindspot is
        // proven clear. Never an occupied side; both occupied
        // waits; unknown existence/blindspot gets no direction.
        val leftCandidate = inputs.laneFresh &&
            inputs.laneLeftExists == true &&
            inputs.blindspotLeft == false
        val rightCandidate = inputs.laneFresh &&
            inputs.laneRightExists == true &&
            inputs.blindspotRight == false
        val anyOccupied = inputs.blindspotLeft == true ||
            inputs.blindspotRight == true
        if (!leftCandidate && !rightCandidate) {
            val bothBlindClear = inputs.blindspotLeft == false &&
                inputs.blindspotRight == false
            val existenceUnknown = !inputs.laneFresh ||
                (inputs.laneLeftExists == null &&
                    inputs.laneRightExists == null)
            if (!(bothBlindClear && existenceUnknown)) {
                return Decision(Kind.SUPPRESSED,
                    when {
                        anyOccupied ->
                            "blindspot occupied, no proven-clear " +
                                "lane side — wait"
                        inputs.laneLeftExists == false &&
                            inputs.laneRightExists == false ->
                            "no adjacent lane exists"
                        else ->
                            "lane/blindspot evidence unknown — wait"
                    } + "; " + laneEvidence(inputs))
            }
            // Both blindspots proven clear but lane existence
            // unknown: generic safe wording only, no direction.
            if (!armed || nowMs - lastSuggestedMs < COOLDOWN_MS) {
                return Decision(Kind.SUPPRESSED,
                    "cooldown; " + laneEvidence(inputs),
                    keepActiveOnSuppress = true)
            }
            return Decision(
                Kind.SUGGEST,
                slowReason(inputs, leadMph, threshold),
                message = "Lead car slow — blind spots clear, " +
                    "consider switching lanes"
            )
        }
        if (!armed || nowMs - lastSuggestedMs < COOLDOWN_MS) {
            return Decision(Kind.SUPPRESSED,
                    "cooldown; " + laneEvidence(inputs),
                    keepActiveOnSuppress = true)
        }
        val message = when {
            leftCandidate && !rightCandidate ->
                "Left lane clear — consider switching"
            rightCandidate && !leftCandidate ->
                "Right lane clear — consider switching"
            else -> "Lead car slow — consider switching lanes"
        }
        return Decision(
            Kind.SUGGEST,
            slowReason(inputs, leadMph, threshold),
            message = message
        )
    }

    private fun slowReason(
        inputs: Inputs, leadMph: Double, threshold: Int
    ): String =
        "lead ${kotlin.math.round(leadMph).toInt()} mph < " +
            "limit ${inputs.limitMph}-$threshold; " +
            laneEvidence(inputs)

    private fun laneEvidence(inputs: Inputs): String =
        "blindspot L=${inputs.blindspotLeft} " +
            "R=${inputs.blindspotRight}; " +
            "lane exists L=${inputs.laneLeftExists} " +
            "(p=${inputs.laneLeftProb} w=${inputs.laneLeftWidthM}m) " +
            "R=${inputs.laneRightExists} " +
            "(p=${inputs.laneRightProb} w=${inputs.laneRightWidthM}m) " +
            "laneFresh=${inputs.laneFresh}; " +
            inputs.laneEvidence
}

/**
 * Watcher Bearer token store: Keystore-encrypted at rest exactly
 * like the athena JWT ([KeystoreSecretCipher]), never logged.
 */
class WatcherTokenStore(
    private val prefs: SharedPreferences,
    private val cipher: AthenaNavStore.SecretCipher
) {
    /** Decrypted-token cache: Keystore decrypt (Binder IPC) must
     *  not run on every 10 s poll (review r1). Invalidated on
     *  every setToken. */
    @Volatile private var cachedToken: String? = null
    @Volatile private var cacheLoaded = false

    fun hasToken(): Boolean = prefs.getString(KEY_TOKEN, null) != null

    @Synchronized
    fun token(): String? {
        if (cacheLoaded) return cachedToken
        val stored = prefs.getString(KEY_TOKEN, null)
        if (stored == null) {
            cachedToken = null
            cacheLoaded = true
            return null
        }
        var cacheable = true
        val decrypted = try {
            cipher.decrypt(stored)?.trim()?.ifEmpty { null }
        } catch (e: Exception) {
            // Wipe only on definite credential loss (bad tag /
            // unrecoverable key / corrupt encoding), mirroring
            // AthenaNavStore; transient Keystore errors keep the
            // ciphertext so a hiccup cannot destroy the token.
            val definiteLoss =
                e is javax.crypto.AEADBadTagException ||
                    e is java.security.UnrecoverableKeyException ||
                    e is java.security.InvalidKeyException ||
                    e is javax.crypto.IllegalBlockSizeException ||
                    e is IllegalArgumentException
            if (definiteLoss) {
                // No clearCachedKey(): the cipher key is shared
                // with the athena JWT, and a watcher-token loss
                // must never destroy that credential.
                prefs.edit().remove(KEY_TOKEN).apply()
            } else {
                // Transient Keystore error: do not cache the
                // null, the next poll retries the decrypt.
                cacheable = false
            }
            null
        }
        if (cacheable) {
            cachedToken = decrypted
            cacheLoaded = true
        }
        return decrypted
    }

    /**
     * Save/clear. Returns false when the token is invalid
     * (embedded whitespace/control) or encryption failed;
     * nothing is stored then. Null/blank clears.
     */
    @Synchronized
    fun setToken(token: String?): Boolean {
        cachedToken = null
        cacheLoaded = false
        if (token.isNullOrBlank()) {
            prefs.edit().remove(KEY_TOKEN).apply()
            cachedToken = null
            cacheLoaded = true
            return true
        }
        val clean = WatcherSpeedLimit.sanitizeToken(token)
            ?: return false
        val encrypted = try {
            cipher.encrypt(clean)
        } catch (_: Exception) {
            return false
        }
        prefs.edit().putString(KEY_TOKEN, encrypted).apply()
        cachedToken = clean
        cacheLoaded = true
        return true
    }

    companion object {
        private const val PREFS = "watcher_speed_limit"
        private const val KEY_TOKEN = "token_encrypted"

        fun create(context: Context): WatcherTokenStore =
            WatcherTokenStore(
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
                KeystoreSecretCipher
            )
    }
}

/**
 * Throttled background poller for comma:8080/api. One daemon
 * thread, [WatcherSpeedLimit.POLL_MS] cadence, single-flight by
 * construction. Every state the user might need to diagnose —
 * source chosen, gate (no token / no learned IP / transport),
 * value+age, failures — journals on transition, never per poll.
 *
 * Failure handling: a failed fetch never fakes a value; the last
 * fresh reading ages out through the same freshness gate and the
 * display falls back to route/-- (NavStateManager expiry). A 200
 * carrying stale/null/no-fix is the watcher positively reporting
 * unknown, so it clears to the fallback immediately.
 */
class WatcherSpeedLimitPoller(
    private val snapshot: () -> Snapshot,
    private val token: () -> String?,
    private val onAllHostsFailed: () -> Unit = {},
    /** Successful 8080 contact at this host: caller persists
     *  the learned host (DHCP relearn). */
    private val onHostSuccess: (String) -> Unit = {},
    /** Phone key relay hooks (PhoneKeyRelay): proven watcher
     *  contact / watcher unreachable-or-gated-away. Both must be
     *  non-blocking; the relay claims/dedupes synchronously and
     *  does its network work on its own task. */
    private val onWatcherConnected: (String) -> Unit = {},
    private val onWatcherDisconnected: (String) -> Unit = {}
) {
    data class Snapshot(
        val mode: String?,
        val transport: NavStateManager.TransportType,
        val noComma: Boolean,
        /** Learned comma addresses, most-current first; each
         *  private host is tried in order (a stale first entry
         *  must not strand polling, review r1). */
        val learnedIps: List<String?>,
        /** Bogala-connect toggle: gates driving state only. */
        val bogalaConnectOn: Boolean
    )

    private val running = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    /** Final isCurrent check + apply vs stop() clear (r3). */
    private val applyLock = Any()
    @Volatile private var thread: Thread? = null

    // Transition journaling: last emitted key per concern.
    @Volatile private var lastDecisionKey: String? = null
    @Volatile private var lastGateKey: String? = null
    @Volatile private var lastFailureKey: String? = null
    @Volatile private var lastDrivingGateKey: String? = null

    // Failure backoff (review r1): an unreachable learned IP
    // (Bluetooth with no LAN route) must not wake the radio
    // every 10 s forever. 10s -> 20s -> 40s -> 60s cap; reset
    // on success, wake(), or decision change.
    @Volatile private var failureStreak = 0
    @Volatile private var nextAttemptMs = 0L

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val gen = generation.incrementAndGet()
        thread = Thread({ loop(gen) }, "watcher-speed-limit").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        generation.incrementAndGet()
        thread?.interrupt()
        thread = null
        synchronized(applyLock) {
            NavStateManager.clearWatcherSpeedLimit("client stopped")
            NavStateManager.clearWatcherDrivingState("client stopped")
            NavStateManager.clearWatcherBodyState("client stopped")
        }
        lastDecisionKey = null
        lastGateKey = null
        lastFailureKey = null
        lastDrivingGateKey = null
        failureStreak = 0
        nextAttemptMs = 0L
        // A stopped client must not leave a watcher limit on
        // screen ageing invisibly (review r1); restart re-polls
        // immediately. Clearing above is inside applyLock.
    }

    /** Wake the sleep so a just-saved token / mode change polls now. */
    fun wake() {
        failureStreak = 0
        nextAttemptMs = 0L
        thread?.interrupt()
    }

    private fun isCurrent(gen: Int): Boolean =
        running.get() && generation.get() == gen

    private fun loop(gen: Int) {
        while (running.get() && generation.get() == gen) {
            try {
                tick(gen)
            } catch (e: Exception) {
                journalFailure("tick ${e.javaClass.simpleName}")
            }
            try {
                Thread.sleep(WatcherSpeedLimit.POLL_MS)
            } catch (_: InterruptedException) {
                // wake() or stop(): the loop condition decides.
            }
        }
    }

    private fun tick(gen: Int) {
        val now = System.currentTimeMillis()
        // Expiry runs even when gated off, so a reading applied
        // under Local never lingers after switching to Cloud.
        NavStateManager.expireWatcherSpeedLimit(now)
        NavStateManager.expireWatcherDrivingState(now)

        val snap = snapshot()
        val decision = WatcherSpeedLimit.decide(
            snap.mode, snap.transport, snap.noComma, snap.bogalaConnectOn
        )
        val decisionKey =
            "${decision.endpoint}:${decision.applySpeedLimit}:${decision.reason}"
        if (decisionKey != lastDecisionKey) {
            lastDecisionKey = decisionKey
            failureStreak = 0
            nextAttemptMs = 0L
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "watcher speed limit: source=" +
                    if (decision.endpoint ==
                        WatcherSpeedLimit.Endpoint.COMMA_8080
                    ) {
                        "comma:8080 (${decision.reason})"
                    } else {
                        "none (${decision.reason})"
                    }
            )
            if (decision.endpoint == WatcherSpeedLimit.Endpoint.NONE ||
                !decision.applySpeedLimit) {
                NavStateManager.clearWatcherSpeedLimit(
                    decision.reason, now
                )
            }
            if (decision.endpoint == WatcherSpeedLimit.Endpoint.NONE) {
                NavStateManager.clearWatcherDrivingState(
                    decision.reason
                )
                NavStateManager.clearWatcherBodyState(
                    decision.reason
                )
                onWatcherDisconnected(decision.reason)
            }
        }
        if (decision.endpoint != WatcherSpeedLimit.Endpoint.COMMA_8080) {
            // Re-entry into Local/Bluetooth must re-journal its
            // gate/failure state (review r1).
            lastGateKey = null
            lastFailureKey = null
            lastDrivingGateKey = null
            return
        }
        if (now < nextAttemptMs) return // failure backoff

        // LAN-only, no auth now: token optional, sent only when
        // the user saved one (watcher may re-enable auth).
        val bearer = token()?.trim()?.ifEmpty { null }
        val hosts = snap.learnedIps
            .mapNotNull { WatcherSpeedLimit.privateHostOf(it) }
            .distinct()
        if (hosts.isEmpty()) {
            journalGate(
                "no learned private comma IP for 8080 " +
                    "(transport=${snap.transport})"
            )
            onWatcherDisconnected("no learned private comma IP")
            if (!decision.applySpeedLimit) onAllHostsFailed()
            return
        }
        lastGateKey = null

        var body: String? = null
        var usedHost: String? = null
        var lastError: String? = null
        for (host in hosts) {
            if (!isCurrent(gen)) return
            try {
                body = fetch(host, bearer)
                usedHost = host
                break
            } catch (e: FetchException) {
                lastError = e.message ?: "fetch failed"
                // Auth rejection is host-independent: trying the
                // next candidate only repeats the 401.
                if (lastError.contains("auth rejected")) break
            }
        }
        if (body == null) {
            failureStreak++
            val capMs = if (decision.applySpeedLimit) MAX_BACKOFF_MS
                else DRIVING_ONLY_MAX_BACKOFF_MS
            val backoffMs = minOf(
                WatcherSpeedLimit.POLL_MS shl
                    minOf(failureStreak - 1, 5),
                capMs
            )
            nextAttemptMs = System.currentTimeMillis() + backoffMs
            journalFailure(
                "$lastError (tried ${hosts.joinToString(",")}; " +
                    "retry in ${backoffMs / 1000}s)"
            )
            onWatcherDisconnected(
                lastError ?: "8080 fetch failed"
            )
            if (!decision.applySpeedLimit &&
                lastError?.contains("auth rejected") != true) {
                onAllHostsFailed()
            }
            return
        }
        failureStreak = 0
        nextAttemptMs = 0L
        if (lastFailureKey != null) {
            lastFailureKey = null
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "watcher speed limit: 8080 fetch recovered " +
                    "(host=$usedHost)"
            )
        }
        // Re-check after the network round-trip: stop() or a
        // mode switch mid-fetch must not apply this reading
        // (interrupt does not unblock HttpURLConnection). The
        // check+apply runs under applyLock vs stop()'s clear.
        synchronized(applyLock) {
        if (!isCurrent(gen)) return
        val after = snapshot()
        val afterDecision = WatcherSpeedLimit.decide(
            after.mode, after.transport, after.noComma,
            after.bogalaConnectOn
        )
        if (afterDecision.endpoint !=
            WatcherSpeedLimit.Endpoint.COMMA_8080
        ) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "watcher speed limit: dropped 8080 reading, " +
                    "transport changed mid-fetch"
            )
            return
        }
        val applyNow = System.currentTimeMillis()
        val reading = WatcherSpeedLimit.parse(body)
        val driving = WatcherSpeedLimit.parseDriving(body)
        val bodyState = WatcherBodyState.parse(body)
        if (reading == null && driving == null &&
            bodyState == null
        ) {
            // Not a watcher payload: no learned-host proof.
            // A non-watcher 200 must not wipe relay-applied
            // body state when the relay owns away status
            // (Bogala on + comma mode); relay snapshot/empty
            // handling clears it honestly instead.
            if (!(after.bogalaConnectOn && !after.noComma)) {
                NavStateManager.clearWatcherBodyState(
                    "8080 payload has no body fields"
                )
            }
            // Not a watcher: relay may still serve status.
            onWatcherDisconnected(
                "8080 payload not a watcher"
            )
            journalFailure(
                "200 but no speed_limit/driving/body fields in 8080 " +
                    "response (host=$usedHost)"
            )
            return
        }
        // Proven watcher contact: relearn this host.
        usedHost?.let {
            onHostSuccess(it)
            onWatcherConnected(it)
        }
        // Speed limit: Local/Bluetooth ungated (applySpeedLimit
        // is true there; Bogala-connect toggle gates driving
        // state only, per Paramesh). In Comma Connect/Cloud
        // applySpeedLimit is false by design: 8080 is fetched
        // for driving/body only and the speed-limit source is
        // unchanged.
        if (afterDecision.applySpeedLimit && reading != null) {
            NavStateManager.applyWatcherSpeedLimit(reading, applyNow)
        }
        val (drivingAllowed, drivingReason) =
            WatcherSpeedLimit.drivingGate(
                after.bogalaConnectOn, afterDecision
            )
        val drivingGateKey = "$drivingAllowed:$drivingReason"
        if (drivingGateKey != lastDrivingGateKey) {
            lastDrivingGateKey = drivingGateKey
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "watcher driving state: " +
                    if (drivingAllowed) {
                        "active ($drivingReason)"
                    } else {
                        "gated off ($drivingReason); driving " +
                            "fields not applied/displayed"
                    }
            )
            if (!drivingAllowed) {
                NavStateManager.clearWatcherDrivingState(
                    drivingReason
                )
                NavStateManager.clearWatcherBodyState(
                    drivingReason
                )
            }
        }
        if (drivingAllowed && driving != null) {
            NavStateManager.applyWatcherDrivingState(
                driving, applyNow
            )
        }
        // My RAV4 top-down: same Bogala Connect gate; body
        // fields are neither applied nor displayed toggle-off.
        if (drivingAllowed) {
            if (bodyState != null) {
                NavStateManager.applyWatcherBodyState(bodyState)
            } else {
                NavStateManager.clearWatcherBodyState(
                    "8080 payload has no body fields"
                )
            }
        }
        }
    }

    private fun journalGate(reason: String) {
        if (reason == lastGateKey) return
        lastGateKey = reason
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "watcher speed limit: gated off ($reason), no 8080 traffic"
        )
    }

    private fun journalFailure(reason: String) {
        if (reason == lastFailureKey) return
        lastFailureKey = reason
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "watcher speed limit: 8080 fetch failed ($reason); " +
                "keeping route/-- fallback, never stale"
        )
    }

    private class FetchException(message: String) : Exception(message)

    private fun fetch(
        host: String,
        bearer: String?
    ): String {
        val conn = URL(WatcherSpeedLimit.urlFor(host))
            .openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = false
            if (bearer != null) {
                conn.setRequestProperty(
                    "Authorization", "Bearer $bearer"
                )
            }
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "ParamAuto")
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                // Drain a bounded prefix so the socket can close
                // cleanly; the body is never journaled (it could
                // echo request data) — status code only.
                try {
                    conn.errorStream?.let {
                        BoundedIo.readTextPrefix(it)
                    }
                } catch (_: Exception) {
                }
                throw FetchException(
                    if (code == 401 || code == 403) {
                        "HTTP $code auth rejected — watcher now " +
                            "requires auth; save its token in " +
                            "Settings -> Phone data"
                    } else {
                        "HTTP $code from $host:${WatcherSpeedLimit.PORT}"
                    }
                )
            }
            return BoundedIo.readText(
                conn.inputStream, MAX_BODY_BYTES
            )
        } catch (e: FetchException) {
            throw e
        } catch (e: Exception) {
            throw FetchException(
                "${e.javaClass.simpleName} reaching " +
                    "$host:${WatcherSpeedLimit.PORT}"
            )
        } finally {
            conn.disconnect()
        }
    }

    private companion object {
        const val MAX_BACKOFF_MS = 60_000L
        const val DRIVING_ONLY_MAX_BACKOFF_MS = 60_000L
        const val TIMEOUT_MS = 1_500
        const val MAX_BODY_BYTES = 256 * 1024
    }
}
