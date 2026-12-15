package com.parampilot.auto

import android.content.Context
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Last known comma (car) location, persisted with its timestamp
 * (Paramesh, 2026-12-14): recorded ONLY while the comma is
 * Bluetooth-connected (not WiFi/cloud alone) — BT proximity is what
 * makes it the car position. The marker survives BT disconnects and
 * process restarts, labelled by age instead of pretending to be live.
 */
object CommaLocationStore {
    private const val PREFS = "comma_location"
    const val FRESH_MS = 30_000L
    const val RECENT_MS = 10 * 60_000L
    const val MAX_AGE_MS = 7L * 24 * 3600_000L
    private const val PERSIST_MIN_INTERVAL_MS = 15_000L
    private const val PERSIST_MIN_MOVE_M = 25.0

    data class Record(val gps: GpsPosition, val atMs: Long)

    @Volatile var last: Record? = null
        private set
    @Volatile private var lastPersistAtMs = 0L
    @Volatile private var loaded = false

    @Synchronized
    fun load(context: Context): Record? {
        if (loaded) return last
        loaded = true
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = p.getLong("at_ms", 0L)
        val hasBits = p.contains("lat_bits") && p.contains("lng_bits")
        val hasLegacy = p.contains("lat") && p.contains("lng")
        if (at <= 0L || (!hasBits && !hasLegacy)) return null
        val lat = if (hasBits)
            Double.fromBits(p.getLong("lat_bits", 0L))
            else p.getFloat("lat", 0f).toDouble()
        val lng = if (hasBits)
            Double.fromBits(p.getLong("lng_bits", 0L))
            else p.getFloat("lng", 0f).toDouble()
        if (!lat.isFinite() || !lng.isFinite() || (lat == 0.0 && lng == 0.0) ||
            lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
        if (freshness(at, System.currentTimeMillis()) == Freshness.EXPIRED) return null
        val rec = Record(
            GpsPosition(lat, lng,
                p.getFloat("bearing", 0f).toDouble(), 0.0, hasFix = true), at)
        if (last == null) last = rec
        return last
    }

    @Synchronized
    fun record(context: Context?, gps: GpsPosition, nowMs: Long) {
        if (!gps.hasFix || (gps.latitude == 0.0 && gps.longitude == 0.0)) return
        if (!gps.latitude.isFinite() || !gps.longitude.isFinite() ||
            gps.latitude !in -90.0..90.0 || gps.longitude !in -180.0..180.0) return
        val prev = last
        last = Record(gps, nowMs)
        if (context == null) return
        val moved = prev == null ||
            LocationMarkersPolicy.distanceM(prev.gps, gps) >= PERSIST_MIN_MOVE_M
        if (!moved && nowMs - lastPersistAtMs < PERSIST_MIN_INTERVAL_MS) return
        lastPersistAtMs = nowMs
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("lat_bits", gps.latitude.toRawBits())
            .putLong("lng_bits", gps.longitude.toRawBits())
            .putFloat("bearing", (if (gps.bearing.isFinite()) gps.bearing else 0.0).toFloat())
            .putLong("at_ms", nowMs).apply()
    }

    /**
     * Car position source gate: live Bluetooth link only. Hotspot/WiFi
     * may be the active transport while BLE is also connected — that
     * still counts; WiFi/cloud alone does not.
     */
    fun shouldRecord(bleConnected: Boolean): Boolean = bleConnected

    enum class Freshness { FRESH, RECENT, LAST_KNOWN, EXPIRED }

    fun freshness(atMs: Long, nowMs: Long): Freshness = when {
        atMs > nowMs -> Freshness.RECENT // clock skew: not fresh, not expired
        nowMs - atMs <= FRESH_MS -> Freshness.FRESH
        nowMs - atMs <= RECENT_MS -> Freshness.RECENT
        nowMs - atMs <= MAX_AGE_MS -> Freshness.LAST_KNOWN
        else -> Freshness.EXPIRED
    }

    fun ageLabel(atMs: Long, nowMs: Long): String {
        val ageMs = (nowMs - atMs).coerceAtLeast(0L)
        return when {
            ageMs < 60_000L -> "just now"
            ageMs < 3600_000L -> "${ageMs / 60_000L} min ago"
            ageMs < 24 * 3600_000L -> "${ageMs / 3600_000L} h ago"
            else -> "${ageMs / (24 * 3600_000L)} d ago"
        }
    }
}

/**
 * Shared phone/comma marker decision (phone + car maps): near each
 * other = one blue arrow; apart = blue arrow (phone) + car icon
 * (comma); only one known = that one alone. An expired comma record
 * (>7 d) is not drawn.
 */
object LocationMarkersPolicy {
    const val NEAR_M = 60.0

    enum class Mode { NONE, SINGLE_ARROW, ARROW_PLUS_CAR, CAR_ONLY, ARROW_ONLY }

    data class Decision(val mode: Mode, val distanceM: Double?)

    fun distanceM(a: GpsPosition, b: GpsPosition): Double {
        val dLat = Math.toRadians(b.latitude - a.latitude)
        val dLng = Math.toRadians(b.longitude - a.longitude)
        val h = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(a.latitude)) * cos(Math.toRadians(b.latitude)) *
            sin(dLng / 2) * sin(dLng / 2)
        val clampedH = h.coerceIn(0.0, 1.0)
        return 2 * 6_371_000.0 * atan2(sqrt(clampedH), sqrt(1 - clampedH))
    }

    fun decide(
        phone: GpsPosition?,
        comma: CommaLocationStore.Record?,
        nowMs: Long
    ): Decision {
        val commaGps = comma?.takeIf {
            CommaLocationStore.freshness(it.atMs, nowMs) !=
                CommaLocationStore.Freshness.EXPIRED
        }?.gps
        if (phone == null && commaGps == null) return Decision(Mode.NONE, null)
        if (phone == null) return Decision(Mode.CAR_ONLY, null)
        if (commaGps == null) return Decision(Mode.ARROW_ONLY, null)
        val d = distanceM(phone, commaGps)
        return Decision(if (d <= NEAR_M) Mode.SINGLE_ARROW else Mode.ARROW_PLUS_CAR, d)
    }
}
