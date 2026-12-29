package com.parampilot.auto

import org.json.JSONObject
import java.util.Locale

/**
 * Read-only slice of StarPilot testing's newest Galaxy endpoints
 * (contract-checked 2026-12-29 against testing c9e722c16815):
 *
 * - GET /api/navigation/experimental — {enabled, parked,
 *   supported, blindSpot}; supported/blindSpot are null when the
 *   car is unknown, never guessed.
 * - GET /api/home/status — schemaVersion 1 document for a home
 *   server: state, location, trip, prediction, health, lastDrive.
 *   Coordinates are deliberately NOT surfaced or journaled here;
 *   only presence/live/age-style facts.
 * - GET /api/zerog/appearance — {accent} (starboardAccent, may
 *   be null).
 *
 * Write endpoints (/api/home/publish|request, /api/zerog module
 * management) are intentionally not called: this slice is
 * read-only until those contracts settle. Older commas answer
 * 404; callers show "not on this StarPilot build", never blank.
 */
object StarPilotLab {

    data class ExperimentalNav(
        val enabled: Boolean?,
        val parked: Boolean?,
        val supported: Boolean?,
        val blindSpot: Boolean?
    ) {
        fun lines(): List<String> = listOf(
            "Experimental navigation (NavAutoDrive): ${yesNo(enabled)}",
            "Car supported: ${yesNo(supported)}",
            "Blind-spot monitoring: ${yesNo(blindSpot)}",
            "Parked: ${yesNo(parked)}"
        )
    }

    data class HomeStatus(
        val schemaVersion: Int?,
        val state: String?,
        val hasLocation: Boolean,
        val locationLive: Boolean?,
        val tripArrived: Boolean?,
        val tripRemainingMeters: Long?,
        val tripRemainingSeconds: Long?,
        val hasPrediction: Boolean,
        val batteryVoltage: Double?,
        val cpuTempC: Double?,
        val freeGiB: Double?,
        val totalGiB: Double?,
        val lastDriveDistanceMeters: Double?,
        val lastDriveComplete: Boolean?
    ) {
        fun lines(): List<String> {
            val out = mutableListOf<String>()
            out += "Home link schema: ${schemaVersion?.toString() ?: "unknown"}" +
                if (schemaVersion != null && schemaVersion > 1)
                    " (newer than this app understands)" else ""
            out += "Car state: ${state ?: "unknown"}"
            out += "Location: " + when {
                !hasLocation -> "none reported"
                locationLive == true -> "live (coordinates stay on the comma)"
                locationLive == false -> "last known (coordinates stay on the comma)"
                else -> "present (coordinates stay on the comma)"
            }
            out += "Trip: " + when {
                tripArrived == true -> "arrived"
                tripRemainingMeters != null ->
                    DisplayUnits.bannerDistance(tripRemainingMeters.toDouble())
                        .ifEmpty { "0 ft" } +
                        (tripRemainingSeconds?.takeIf { it > 0 }?.let {
                            " · ${Units.durationMin(it.toDouble())} min"
                        } ?: "") + " remaining"
                else -> "none"
            }
            out += "Predicted destination: ${if (hasPrediction) "present" else "none"}"
            batteryVoltage?.let { out += "Battery: ${String.format(Locale.US, "%.1f", it)} V" }
            cpuTempC?.let {
                val rounded = kotlin.math.round(it).let { r -> if (r == 0.0) 0.0 else r }
                out += "CPU: ${String.format(Locale.US, "%.0f", rounded)} °C"
            }
            if (freeGiB != null && freeGiB >= 0) {
                out += "Storage free: " +
                    String.format(Locale.US, "%.1f", freeGiB) + " GiB" +
                    if (totalGiB != null && totalGiB > 0)
                        " of " + String.format(Locale.US, "%.1f", totalGiB) + " GiB"
                    else ""
            }
            lastDriveDistanceMeters?.let {
                out += "Last drive: ${String.format(Locale.US, "%.1f", it / Units.METERS_PER_MILE)} mi" +
                    if (lastDriveComplete == false) " (partial)" else ""
            }
            return out
        }
    }

    data class ZeroGAppearance(val accent: String?) {
        fun lines(): List<String> =
            listOf("ZeroG starboard accent: ${accent ?: "default (none set)"}")
    }

    /** One section's outcome: lines, or an honest unavailable note. */
    data class Section(val title: String, val lines: List<String>)

    fun section(title: String, code: Int, lines: List<String>?): Section =
        Section(
            title,
            lines?.takeIf { it.isNotEmpty() } ?: listOf(
                when (code) {
                    200 -> "Invalid response from comma (HTTP 200)"
                    404, 405 -> "Not on this StarPilot build (HTTP $code)"
                    401 -> "Sign in to Galaxy first (HTTP 401)"
                    403 -> "Access denied or local-only (HTTP 403)"
                    -1 -> "Comma did not answer"
                    else -> "Unavailable (HTTP $code)"
                }
            )
        )

    fun parseExperimental(json: JSONObject): ExperimentalNav = ExperimentalNav(
        enabled = json.optBooleanOrNull("enabled"),
        parked = json.optBooleanOrNull("parked"),
        supported = json.optBooleanOrNull("supported"),
        blindSpot = json.optBooleanOrNull("blindSpot")
    )

    fun parseHome(json: JSONObject): HomeStatus {
        val location = json.optJSONObject("location")
        val trip = json.optJSONObject("trip")
        val health = json.optJSONObject("health")
        val last = json.optJSONObject("lastDrive")
        return HomeStatus(
            schemaVersion = (json.opt("schemaVersion") as? Number)
                ?.toDouble()
                ?.takeIf { it >= 1.0 && it <= Int.MAX_VALUE && it % 1.0 == 0.0 }
                ?.toInt(),
            state = json.optStringOrNull("state"),
            hasLocation = location != null && location.length() > 0,
            locationLive = location?.optBooleanOrNull("live"),
            tripArrived = trip?.optBooleanOrNull("arrived"),
            tripRemainingMeters = trip?.optLongOrNull("remainingMeters"),
            tripRemainingSeconds = trip?.optLongOrNull("remainingSeconds"),
            hasPrediction = (json.optJSONObject("prediction")?.length() ?: 0) > 0,
            batteryVoltage = health?.optDoubleOrNull("batteryVoltage")?.takeIf { it >= 0.0 },
            cpuTempC = health?.optDoubleOrNull("cpuTempC")?.let { if (it == 0.0) 0.0 else it },
            freeGiB = health?.optDoubleOrNull("freeGiB")?.takeIf { it >= 0.0 },
            totalGiB = health?.optDoubleOrNull("totalGiB")?.takeIf { it > 0.0 },
            lastDriveDistanceMeters = last?.optDoubleOrNull("distanceMeters")?.takeIf { it >= 0.0 },
            lastDriveComplete = last?.optBooleanOrNull("complete")
        )
    }

    fun parseZeroG(json: JSONObject): ZeroGAppearance = ZeroGAppearance(
        accent = json.optStringOrNull("accent")
    )

    private fun yesNo(value: Boolean?): String = when (value) {
        true -> "yes"
        false -> "no"
        null -> "unknown"
    }

    // Strict types: AOSP optString stringifies JSON null to "null"
    // and optBoolean/optLong coerce malformed types to false/0,
    // which would fake known values. Unknown stays unknown.
    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else (opt(key) as? String)?.trim()?.ifEmpty { null }

    private fun JSONObject.optBooleanOrNull(key: String): Boolean? =
        if (isNull(key)) null else opt(key) as? Boolean

    private fun JSONObject.optLongOrNull(key: String): Long? {
        if (isNull(key)) return null
        val number = opt(key) as? Number ?: return null
        val value = number.toDouble()
        return if (value.isFinite() && value >= 0.0) number.toLong() else null
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? {
        if (isNull(key)) return null
        val value = (opt(key) as? Number)?.toDouble() ?: return null
        return if (value.isFinite()) value else null
    }
}
