package com.parampilot.auto

/**
 * Navigation notifications from other map apps (Param, 2026-12-12).
 * Pure parser: only known map packages are read, everything else is
 * ignored before any text is looked at (privacy).
 */
object MapNotificationParser {
    val MAP_PACKAGES = setOf(
        "com.google.android.apps.maps",
        "com.waze",
        "com.here.app.maps",
        "net.osmand",
        "net.osmand.plus",
        "com.mapswithme.maps.pro",
        "app.organicmaps"
    )

    data class Parsed(
        val destination: String?,
        val instruction: String?,
        val etaText: String?
    )

    private val ETA_REGEX = Regex(
        """(?i)\b\d+\s*(?:min|hr|h)\b.*(?:\bmi\b|\bkm\b|ETA|arrival)|\bETA\b.*"""
    )
    private val HEADING_REGEX = Regex(
        """(?i)^(?:heading|navigating|driving|route)\s+to\s+(.+)$"""
    )
    private val TO_REGEX = Regex("""(?i)^to\s+(.+)$""")

    fun parse(
        packageName: String?,
        title: String?,
        text: String?,
        subText: String?,
        bigText: String? = null
    ): Parsed? {
        if (packageName == null || packageName !in MAP_PACKAGES) return null
        val lines = listOf(title, text, subText, bigText)
            .flatMap { it?.lines().orEmpty() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (lines.isEmpty()) return null

        var destination: String? = null
        var eta: String? = null
        var instruction: String? = null
        for (line in lines) {
            // First heading wins: a later over-long/status line must
            // not overwrite a valid destination with null (r4 HIGH).
            if (destination == null) {
                HEADING_REGEX.find(line)?.let {
                    destination = cleanDestination(it.groupValues[1])
                }
            }
            if (destination == null) {
                TO_REGEX.find(line)?.let {
                    destination = cleanDestination(it.groupValues[1])
                }
            }
            if (eta == null && ETA_REGEX.containsMatchIn(line)) eta = line
        }
        // Google Maps: title = next maneuver, text = ETA line,
        // subText often carries the destination name alone.
        val titleLine = title?.trim()?.takeIf { it.isNotEmpty() }
        if (titleLine != null && !ETA_REGEX.containsMatchIn(titleLine) &&
            HEADING_REGEX.find(titleLine) == null
        ) {
            instruction = titleLine
        }
        if (destination == null) {
            val sub = subText?.trim()?.takeIf { it.isNotEmpty() }
            if (sub != null && sub != instruction && !ETA_REGEX.containsMatchIn(sub)) {
                destination = cleanDestination(sub)
            }
        }
        if (destination == null && instruction == null && eta == null) return null
        return Parsed(destination, instruction, eta)
    }

    // Status / non-navigation strings that ride in subText or a
    // heading-shaped line but are never a destination (r4 HIGH):
    // rerouting/via/traffic, review prompts, offline-map notices.
    private val NON_DESTINATION_REGEX = Regex(
        """(?i)^(rerouting|via\s|traffic\b|share your|rate\b|""" +
            """offline map|map downloaded|downloaded\b|""" +
            """explor(e|ing)\b|saved\b|added\b)"""
    )

    private fun cleanDestination(raw: String): String? =
        raw.trim().trim('.', '·', '-')
            .substringBefore(" · ").trim().trim('.', '·', '-')
            .takeIf {
                it.isNotBlank() && it.length <= 160 &&
                    !NON_DESTINATION_REGEX.containsMatchIn(it)
            }
}

/** Pending external-map destination for MainActivity. */
object ExternalMapNav {
    /** Destination + source app as one atomic unit (r4 HIGH): a
     *  later notification from another app can never relabel a
     *  pending offer, and readers never see a torn pair. */
    data class Offer(val destination: String, val packageName: String)

    private var pendingOffer: Offer? = null
    private var lastOfferedDestination: String? = null
    private var lastOfferedAtMs: Long = 0L
    private val dismissedUntilMs = mutableMapOf<String, Long>()
    const val DISMISS_COOLDOWN_MS = 10 * 60_000L

    fun appName(packageName: String?): String = when (packageName) {
        "com.google.android.apps.maps" -> "Google Maps"
        "com.waze" -> "Waze"
        "com.here.app.maps" -> "HERE WeGo"
        "net.osmand", "net.osmand.plus" -> "OsmAnd"
        "app.organicmaps" -> "Organic Maps"
        "com.mapswithme.maps.pro" -> "MAPS.ME"
        else -> "maps app"
    }

    @Synchronized
    fun note(parsed: MapNotificationParser.Parsed, packageName: String,
             nowMs: Long = System.currentTimeMillis()): Boolean {
        pruneDismissed(nowMs)
        // Only an accepted offer records its package: a
        // destination-less notification must not relabel a
        // pending offer from another app (r4 HIGH).
        val dest = parsed.destination ?: return false
        val key = dest.lowercase()
        if ((dismissedUntilMs[key] ?: 0L) > nowMs) return false
        // Reposts (~1Hz) of the offered destination never re-offer;
        // a different destination is offered immediately.
        if (dest.equals(lastOfferedDestination, ignoreCase = true) &&
            nowMs - lastOfferedAtMs < DISMISS_COOLDOWN_MS) return false
        if (dest.equals(pendingOffer?.destination, ignoreCase = true)) return false
        pendingOffer = Offer(dest, packageName)
        lastOfferedDestination = dest
        lastOfferedAtMs = nowMs
        return true
    }

    @Synchronized
    fun dismiss(dest: String, nowMs: Long = System.currentTimeMillis()) {
        pruneDismissed(nowMs)
        dismissedUntilMs[dest.lowercase()] = nowMs + DISMISS_COOLDOWN_MS
        if (pendingOffer?.destination.equals(dest, ignoreCase = true)) {
            pendingOffer = null
        }
    }

    /** The pending offer without consuming it: the dialog keeps
     *  it until the user chooses, so rotation/pause cannot lose
     *  it (r4 HIGH). */
    @Synchronized fun peekOffer(): Offer? = pendingOffer

    @Synchronized
    fun consumeOffer(): Offer? {
        val offer = pendingOffer
        pendingOffer = null
        return offer
    }

    /** External app cancelled its navigation: drop its unconsumed
     *  offer so a stale dialog never appears (r4 HIGH). */
    @Synchronized
    fun clearPendingFromPackage(packageName: String): Boolean {
        if (pendingOffer?.packageName != packageName) return false
        pendingOffer = null
        return true
    }

    // Expired dismissals never accumulate (r4 medium).
    private fun pruneDismissed(nowMs: Long) {
        dismissedUntilMs.entries.removeIf { it.value <= nowMs }
    }

    @Synchronized fun resetForTest() {
        pendingOffer = null; lastOfferedDestination = null
        lastOfferedAtMs = 0L; dismissedUntilMs.clear()
    }
}
