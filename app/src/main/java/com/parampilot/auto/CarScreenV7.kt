package com.parampilot.auto

import java.util.Locale
import kotlin.math.roundToInt

enum class CarIconId { CLIMATE, LOCK, DOORS, REFRESH, SERVICE, TELEMETRY, FUEL, RANGE, TIRES }

object CarScreenV7 {

    data class Action(val id: CarIconId, val label: String, val sub: String)

    data class Row(val id: CarIconId, val title: String, val sub: String)

    fun headline(s: WatcherBodyState.State): String? {
        val parts = ArrayList<String>(3)
        gearLabel(s.gear)?.let(parts::add)
        lockLabel(s.lockState)?.let(parts::add)
        if (s.allClosed == false) {
            parts += "Door open"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    fun subline(s: WatcherBodyState.State, nowMs: Long): String? {
        val parts = ArrayList<String>(3)
        if (s.capturedAtMs != null) {
            cleanText(s.ageLabel(nowMs))
                ?.takeIf { it != "clock skew" }?.let { age ->
                    parts += "Updated $age"
                }
            if (s.isStale(nowMs)) parts += "last known"
        }
        formatOdometer(s.odometerMiles)?.let(parts::add)
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    fun actions(s: WatcherBodyState.State): List<Action> {
        val list = ArrayList<Action>(4)
        climateSub(s)?.let { list += Action(id = CarIconId.CLIMATE, label = "Climate", sub = it) }
        lockLabel(s.lockState)?.let { list += Action(id = CarIconId.LOCK, label = "Lock", sub = it) }
        s.allClosed?.let { closed ->
            list += Action(
                id = CarIconId.DOORS, label = "Doors",
                sub = if (closed) "Closed" else openDoorsLabel(s))
        }
        list += Action(id = CarIconId.REFRESH, label = "Refresh", sub = "Sync")
        return list
    }

    fun rows(s: WatcherBodyState.State): List<Row> {
        // No Service row: odometer already in subline, and
        // no real service-due data source (each fact once).
        val list = ArrayList<Row>(4)
        // Fuel / DTE / PSI: available data only (2026-12-31).
        fuelSub(s)?.let {
            list += Row(id = CarIconId.FUEL, title = "Fuel", sub = it)
        }
        dteSub(s)?.let {
            list += Row(id = CarIconId.RANGE, title = "Range (DTE)", sub = it)
        }
        tiresSub(s)?.let {
            list += Row(id = CarIconId.TIRES, title = "Tires", sub = it)
        }
        val telemetry = ArrayList<String>(2)
        cleanText(s.solarLabel)?.let { telemetry += "Solar $it" }
        s.steeringDeg?.takeIf { it.isFinite() }?.let { deg ->
            telemetry += "Steering ${deg.roundToInt()}°"
        }
        if (telemetry.isNotEmpty()) {
            list += Row(id = CarIconId.TELEMETRY, title = "Telemetry", sub = telemetry.joinToString(" · "))
        }
        return list
    }

    // Shared phone/car formatting; bounds single-sourced in
    // WatcherBodyState (review r1).
    private fun fuelSub(s: WatcherBodyState.State): String? =
        s.fuelPercent
            ?.takeIf { it.isFinite() && it in WatcherBodyState.FUEL_PERCENT_RANGE }
            ?.let { "${it.roundToInt()}%" }

    private fun dteSub(s: WatcherBodyState.State): String? =
        s.dteMiles
            ?.takeIf { it.isFinite() && it in WatcherBodyState.DTE_MILES_RANGE }
            ?.let { "${it.roundToInt()} mi" }

    private fun tiresSub(s: WatcherBodyState.State): String? {
        val psi = listOf(
            "FL" to s.psiFl, "FR" to s.psiFr,
            "RL" to s.psiRl, "RR" to s.psiRr
        ).mapNotNull { (k, v) ->
            v?.takeIf { it.isFinite() && it in WatcherBodyState.PSI_RANGE }
                ?.let { "$k ${it.roundToInt()}" }
        }
        return psi.takeIf { it.isNotEmpty() }
            ?.joinToString(" · ")?.plus(" psi")
    }

    /**
     * Android Auto car-screen lines for fuel / DTE / PSI
     * (Paramesh, 2026-12-31: "Add to car"). Same values and
     * available-only rules as phone [rows], tight wording so
     * the AA pill does not ellipsize on compact screens.
     * NavStateManager caches this on state change; render
     * frames must not re-format (review r1).
     */
    fun fuelDtePsiLines(s: WatcherBodyState.State): List<String> {
        val lines = ArrayList<String>(2)
        val fuel = fuelSub(s)
        val dte = dteSub(s)
        when {
            fuel != null && dte != null ->
                lines += "Fuel $fuel · Range $dte"
            fuel != null -> lines += "Fuel $fuel"
            dte != null -> lines += "Range $dte"
        }
        tiresSub(s)?.let { lines += "PSI ${it.removeSuffix(" psi")}" }
        return lines
    }

    /** Which door(s)/hatch are open, from individual flags. */
    private fun openDoorsLabel(s: WatcherBodyState.State): String {
        val open = mutableListOf<String>()
        if (s.doorFl == true) open += "FL"
        if (s.doorFr == true) open += "FR"
        if (s.doorRl == true) open += "RL"
        if (s.doorRr == true) open += "RR"
        if (s.doorHatch == true) open += "Hatch"
        return when {
            open.isEmpty() -> "Open"
            open.size == 1 -> "${open[0]} open"
            else -> "${open.size} open"
        }
    }

    private fun gearLabel(rawGear: String?): String? {
        val cleaned = cleanText(rawGear)?.lowercase(Locale.US) ?: return null
        return when (cleaned) {
            "park", "p" -> "Parked"
            "drive", "d" -> "Drive"
            "reverse", "r" -> "Reverse"
            "neutral", "n" -> "Neutral"
            else -> cleaned.replaceFirstChar { it.titlecase(Locale.US) }
        }
    }

    private fun lockLabel(rawLock: String?): String? = when (CarImagePolicy.cleanLockState(rawLock)) {
        "locked" -> "Locked"
        "unlocked" -> "Unlocked"
        "partial" -> "Partly locked"
        else -> null
    }

    private fun climateSub(s: WatcherBodyState.State): String? {
        // acLabel codes: "LO"/"HI"/"OFF"/"74°F"/"code N".
        // No AC telemetry + ignition on: hide, never invent
        // "On" (available data only, review r3).
        val rawD = cleanText(s.acDriverLabel)
        val rawP = cleanText(s.acPassengerLabel)
        if (rawD == null && rawP == null) {
            return if (s.ignition == false) "Off" else null
        }
        fun norm(raw: String?): String? = raw?.takeIf {
            !it.equals("OFF", ignoreCase = true) &&
                !it.startsWith("code ", ignoreCase = true)
        }
        val driver = norm(rawD)
        val passenger = norm(rawP)
        fun compact(t: String): String =
            if (t.endsWith("°F")) t.removeSuffix("F") else t
        val temps = when {
            driver != null && passenger != null &&
                !driver.equals(passenger, ignoreCase = true) ->
                "${compact(driver)}/${compact(passenger)}"
            driver != null -> driver
            else -> passenger
        }
        val anyOff = rawD.equals("OFF", ignoreCase = true) ||
            rawP.equals("OFF", ignoreCase = true)
        return when (s.ignition) {
            false -> if (temps != null) "Off · $temps" else "Off"
            true -> temps ?: if (anyOff) "Off" else null
            null -> temps ?: if (anyOff) "Off" else null
        }
    }

    private fun formatOdometer(miles: Int?): String? {
        if (miles == null || miles < 0) return null
        return String.format(Locale.US, "%,d mi", miles)
    }

    private fun cleanText(raw: String?): String? {
        val cleaned = CarImagePolicy.clean(raw)?.trim() ?: return null
        if (cleaned.isEmpty()) return null
        return when (cleaned.lowercase(Locale.US)) {
            "unknown", "unavailable", "?", "—", "-", "--", "n/a", "null" -> null
            else -> cleaned
        }
    }
}
