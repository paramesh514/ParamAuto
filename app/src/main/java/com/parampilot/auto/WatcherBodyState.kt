package com.parampilot.auto

import org.json.JSONObject

/**
 * My RAV4 top-down body state (Paramesh, 2026-12-26): the same
 * watcher payload at comma:8080/api already carries the raw CAN
 * frames bogala.in decodes server-side (body/lock/odo/ac/solar),
 * so ParamAuto decodes them locally with the same live-proven
 * bits — no watcher or bogala.in change needed.
 *
 * Body state feeds the non-map car screen, gated by comma
 * presence only — not Param Connect (Paramesh, 2026-12-31).
 *
 * Honest unknowns, never faked:
 * - TPMS psi is NOT on broadcast CAN (bogala.in shows static
 *   dash values dated 2026-12-25); here it stays unknown.
 * - Only the driver (FL) belt is CAN-proven; FR/RL/RM/RR unknown.
 * - AC rear zone + fan level undecoded; front temps calibrated
 *   degF = code + 31 (live 2026-12-26).
 * - Solar level is uncalibrated (same thresholds as bogala.in).
 */
object WatcherBodyState {

    data class State(
        val capturedAtMs: Long?,
        val canAlive: Boolean?,
        val ignition: Boolean?,
        val gear: String?,
        val steeringDeg: Double?,
        val parkingBrake: Boolean?,
        val doorFl: Boolean?, val doorFr: Boolean?,
        val doorRl: Boolean?, val doorRr: Boolean?,
        val doorHatch: Boolean?,
        val lockState: String, // locked|unlocked|partial|unknown
        val odometerMiles: Int?,
        val seatbeltFlUnlatched: Boolean?,
        val blindspotLeft: Boolean?,
        val blindspotRight: Boolean?,
        val acDriverLabel: String?,
        val acPassengerLabel: String?,
        val solarLabel: String?,
        /** Car type/fingerprint when the payload carries one. */
        val carType: String? = null
    ) {
        /** All doors+hatch proven closed, any proven open, else null. */
        val allClosed: Boolean?
            get() {
                val doors = listOf(doorFl, doorFr, doorRl, doorRr, doorHatch)
                return when {
                    doors.any { it == true } -> false
                    doors.all { it == false } -> true
                    else -> null
                }
            }

        fun ageLabel(nowMs: Long): String {
            val at = capturedAtMs ?: return "age unknown"
            if (nowMs - at <
                -WatcherSpeedLimit.MAX_CLOCK_SKEW_MS
            ) {
                return "clock skew"
            }
            val sec = ((nowMs - at) / 1000).coerceAtLeast(0)
            return when {
                sec < 90 -> "${sec}s ago"
                sec < 5400 -> "${sec / 60}m ago"
                else -> "${sec / 3600}h ago"
            }
        }

        /** Stale = CAN not flowing or snapshot older than 2 min. */
        fun isStale(nowMs: Long): Boolean {
            val at = capturedAtMs ?: return true
            val age = nowMs - at
            return canAlive != true ||
                age < -WatcherSpeedLimit.MAX_CLOCK_SKEW_MS ||
                age > 120_000L
        }
    }

    fun parse(body: String): State? {
        val root = try {
            JSONObject(body)
        } catch (_: Exception) {
            return null
        }
        if (root.optStringOrNull("body_frame") == null &&
            root.optStringOrNull("odo_frame") == null &&
            root.optStringOrNull("gear") == null
        ) {
            return null
        }
        val doors = parseDoors(root.optStringOrNull("body_frame"))
        return State(
            capturedAtMs = WatcherSpeedLimit.parseAtMsPublic(
                root.opt("captured_at")
            ),
            canAlive = root.optNullableBoolean("can_alive"),
            ignition = root.optNullableBoolean("ignition"),
            gear = root.optStringOrNull("gear"),
            steeringDeg = root.optNullableDouble("steering_deg"),
            parkingBrake = root.optNullableBoolean("parking_brake"),
            doorFl = doors["door_fl"], doorFr = doors["door_fr"],
            doorRl = doors["door_rl"], doorRr = doors["door_rr"],
            doorHatch = doors["door_hatch"],
            lockState = parseLock(root.optStringOrNull("lock_frame")),
            odometerMiles = parseOdo(root.optStringOrNull("odo_frame")),
            seatbeltFlUnlatched =
                root.optNullableBoolean("seatbelt_unlatched"),
            blindspotLeft = root.optNullableBoolean("blindspot_left"),
            blindspotRight = root.optNullableBoolean("blindspot_right"),
            acDriverLabel = acLabel(root.optStringOrNull("ac_frame"), 0),
            acPassengerLabel = acLabel(root.optStringOrNull("ac_frame"), 1),
            solarLabel = solarLabel(root.optStringOrNull("solar_frame")),
            carType = listOf(
                "car_type", "carType", "car_name", "vehicle",
                "fingerprint", "car_fingerprint"
            ).firstNotNullOfOrNull {
                CarImagePolicy.clean(root.optStringOrNull(it))
            }
        )
    }

    private fun frameBytes(hex: String?): ByteArray? {
        if (hex == null || hex.length % 2 != 0 ||
            hex.length !in 2..16 ||
            !hex.all { it in '0'..'9' || it in 'a'..'f' ||
                it in 'A'..'F' }
        ) {
            return null
        }
        return try {
            ByteArray(hex.length / 2) {
                hex.substring(it * 2, it * 2 + 2).toInt(16).toByte()
            }
        } catch (_: Exception) {
            null
        }
    }

    // BODY_CONTROL_STATE 0x620 byte5 (opendbc Toyota DBC; hatch
    // 0x02 live-correlated 2026-12-25, same bits as bogala.in).
    private val DOOR_BITS = mapOf(
        "door_fl" to 0x20, "door_fr" to 0x10, "door_rr" to 0x08,
        "door_rl" to 0x04, "door_hatch" to 0x02
    )

    private fun parseDoors(hex: String?): Map<String, Boolean?> {
        val raw = frameBytes(hex)
        if (raw == null || raw.size < 6) {
            return DOOR_BITS.keys.associateWith { null }
        }
        val byte5 = raw[5].toInt() and 0xFF
        return DOOR_BITS.mapValues { (_, bit) -> byte5 and bit != 0 }
    }

    // Lock 0x638 byte2 unlocked-flags, live-proven 2026-12-25.
    private fun parseLock(hex: String?): String {
        val raw = frameBytes(hex) ?: return "unknown"
        if (raw.size < 3) return "unknown"
        return when (raw[2].toInt() and 0x1F) {
            0 -> "locked"
            0x1F -> "unlocked"
            else -> "partial"
        }
    }

    // Odometer 0x611 last 4 bytes big-endian miles, dash-proven.
    private fun parseOdo(hex: String?): Int? {
        if (hex == null || hex.length != 16 ||
            !hex.all { it in '0'..'9' || it in 'a'..'f' ||
                it in 'A'..'F' }
        ) {
            return null
        }
        val miles = hex.substring(8, 16).toLongOrNull(16)
            ?: return null
        return miles.takeIf { it in 1L until 999_999L }?.toInt()
    }

    // AC 0x382 byte0/1 low 6 bits; degF = code + 31 calibrated
    // live 2026-12-26 (43->74F, 44->75F); 0=LO 55=HI 57=OFF.
    private fun acLabel(hex: String?, byteIndex: Int): String? {
        val raw = frameBytes(hex) ?: return null
        if (raw.size <= byteIndex) return null
        return when (val code = raw[byteIndex].toInt() and 0x3F) {
            0 -> "LO"
            55 -> "HI"
            57 -> "OFF"
            in 1..54 -> "${code + 31}°F"
            else -> "code $code"
        }
    }

    // Solar last byte, uncalibrated thresholds as bogala.in.
    private fun solarLabel(hex: String?): String? {
        val raw = frameBytes(hex) ?: return null
        if (raw.isEmpty()) return null
        val byte = raw.last().toInt() and 0xFF
        return when {
            byte < 36 -> "Low (uncal.)"
            byte < 110 -> "Mid (uncal.)"
            else -> "High (uncal.)"
        }
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (isNull(key)) return null
        return optString(key, "").trim()
            .takeIf { it.isNotEmpty() && it != "null" }
    }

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
}
