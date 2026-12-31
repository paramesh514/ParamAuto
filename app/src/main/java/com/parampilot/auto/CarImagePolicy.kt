package com.parampilot.auto

/**
 * Car-screen image (Paramesh, 2026-12-31): when comma data
 * carries a car type/fingerprint, show that type; with no
 * car type, show a generic car. Pure classification, no I/O.
 */
object CarImagePolicy {
    enum class Kind { SUV, SEDAN, HATCH, TRUCK, VAN, GENERIC }

    private val SUV = listOf(
        "rav4", "cr v", "crv", "highlander", "pilot", "rogue",
        "forester", "outback", "cx 5", "cx5", "tucson",
        "santa fe", "sorento", "telluride", "palisade",
        "escape", "equinox", "traverse", "tahoe", "suburban",
        "4runner", "land cruiser", "lexus rx", "lexus nx",
        "model x", "model y", "ioniq 5", "ev6", "id 4",
        "suv", "crossover"
    )
    private val TRUCK = listOf(
        "f 150", "f150", "silverado", "sierra", "ram 1500",
        "tacoma", "tundra", "ranger", "colorado", "frontier",
        "ridgeline", "truck", "pickup"
    )
    private val VAN = listOf(
        "sienna", "odyssey", "pacifica", "carnival",
        "minivan"
    )
    private val HATCH = listOf(
        "prius", "leaf", "bolt", "hatchback", "hatch",
        "golf", "impreza"
    )
    private val SEDAN = listOf(
        "corolla", "camry", "civic", "accord", "altima",
        "sentra", "elantra", "sonata", "optima", "k5",
        "malibu", "fusion", "legacy", "mazda3", "mazda6",
        "model 3", "model s", "ioniq 6", "sedan"
    )

    private val SENTINELS = setOf(
        "null", "unknown", "none", "n/a", "?", "-")
    val LOCK_STATES = setOf("locked", "unlocked", "partial")
    fun cleanLockState(raw: String?): String? =
        raw?.trim()?.lowercase(java.util.Locale.ROOT)
            ?.takeIf { it in LOCK_STATES }

    /** Clean a raw car-type/lock/label value: null for
     *  blank/"null"/"unknown"/"none"/"n/a"/"?" sentinels. */
    fun clean(raw: String?): String? {
        val t = raw?.trim()?.ifBlank { null } ?: return null
        val norm = t.lowercase(java.util.Locale.ROOT)
        val tokens = norm.split('_', '-', ' ')
            .filter { it.isNotBlank() }
        return if (norm in SENTINELS ||
            tokens.contains("unknown")
        ) null else t
    }

    fun kind(carType: String?): Kind {
        // Normalize separators so CR_V / F_150 match cr-v/f-150.
        val t = clean(carType)?.lowercase(java.util.Locale.ROOT)
            ?.replace('_', ' ')?.replace('-', ' ')
            ?.replace('.', ' ')
            ?.replace(Regex("\\s+"), " ")
            ?: return Kind.GENERIC
        return when {
            SUV.any { t.contains(it) } -> Kind.SUV
            TRUCK.any { t.contains(it) } -> Kind.TRUCK
            VAN.any { t.contains(it) } ||
                t.split(' ').contains("van") -> Kind.VAN
            HATCH.any { t.contains(it) } -> Kind.HATCH
            SEDAN.any { t.contains(it) } -> Kind.SEDAN
            else -> Kind.GENERIC
        }
    }

    /** Display title: pretty car type, else generic (never
     *  "unknown"). Fingerprint enums like
     *  TOYOTA_RAV4_TSS2_2022 -> "Toyota Rav4 Tss2 2022". */
    fun title(carType: String?): String {
        val t = clean(carType) ?: return "My Car"
        if (!t.contains('_')) return t
        return t.split('_').filter { it.isNotBlank() }
            .joinToString(" ") { w ->
                w.lowercase(java.util.Locale.ROOT)
                    .replaceFirstChar {
                        it.titlecase(java.util.Locale.ROOT)
                    }
            }.ifBlank { "My Car" }
    }

    /** User-selectable car colors (Settings). */
    val COLORS: List<Pair<String, Int>> = listOf(
        "White" to 0xFFFFFFFF.toInt(),
        "Black" to 0xFF1F2937.toInt(),
        "Silver" to 0xFFC0C6CE.toInt(),
        "Red" to 0xFF991B1B.toInt(),
        "Blue" to 0xFF2563EB.toInt(),
        "Green" to 0xFF059669.toInt()
    )
    val DEFAULT_COLOR: Int = COLORS[0].second
    fun colorName(argb: Int): String =
        COLORS.firstOrNull { it.second == argb }?.first
            ?: "White"
}
