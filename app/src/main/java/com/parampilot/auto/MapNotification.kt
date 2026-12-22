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
        val etaText: String?,
        /** Which notification field the destination came from
         *  ("heading" / "to" / "subText"), for the journal: a
         *  wrong seed must be traceable to its source field. */
        val destinationSource: String? = null,
        /** A would-be destination candidate was an ETA/status
         *  line ("Arrive 11:23 AM") and was rejected by the
         *  guard instead of seeding search (Param, 2026-12-21). */
        val rejectedStatusDestination: Boolean = false,
        /** Field whose status-line candidate was rejected. */
        val rejectedSource: String? = null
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
        // Android ICU time format uses U+202F/U+00A0 before AM/PM;
        // ASCII-only \s/trim would let "Arrive 11:23\u202FAM" past
        // every status regex (review r1 HIGH).
        val nTitle = normalizeSpaces(title)
        val nText = normalizeSpaces(text)
        val nSubText = normalizeSpaces(subText)
        val nBigText = normalizeSpaces(bigText)
        val lines = listOf(nTitle, nText, nSubText, nBigText)
            .flatMap { it?.lines().orEmpty() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (lines.isEmpty()) return null

        var destination: String? = null
        var destinationSource: String? = null
        var rejectedStatus = false
        var rejectedSource: String? = null
        fun consider(raw: String, source: String) {
            val segment = firstSegment(raw)
            if (isStatusLine(segment)) {
                rejectedStatus = true
                if (rejectedSource == null) rejectedSource = source
                return
            }
            destination = segment.takeIf {
                it.isNotBlank() && it.length <= 160 &&
                    !NON_DESTINATION_REGEX.containsMatchIn(it)
            }
            if (destination != null) destinationSource = source
        }
        var eta: String? = null
        var instruction: String? = null
        for (line in lines) {
            // First heading wins: a later over-long/status line must
            // not overwrite a valid destination with null (r4 HIGH).
            if (destination == null) {
                HEADING_REGEX.find(line)?.let {
                    consider(it.groupValues[1], "heading")
                }
            }
            if (destination == null) {
                TO_REGEX.find(line)?.let {
                    consider(it.groupValues[1], "to")
                }
            }
            // etaText keeps its old meaning: ETA_REGEX, or an
            // arrive-clock line. A bare "500 ft" maneuver
            // distance is not an ETA (review r3 M2).
            if (eta == null &&
                (ETA_REGEX.containsMatchIn(line) ||
                    ARRIVE_STATUS_REGEX.matches(trimEdgePunctuation(line)))
            ) eta = line
        }
        // Google Maps: title = next maneuver, text = ETA line,
        // subText often carries the destination name alone.
        val titleLine = nTitle?.trim()?.takeIf { it.isNotEmpty() }
        // Normalize once (edge punctuation + non-ASCII digits)
        // so metric/localized distance titles ("500 m",
        // localized-digit durations) get the same instruction
        // exemption "500 ft" already had.
        val normTitle = titleLine?.let {
            asciiDigits(trimEdgePunctuation(it))
        }
        if (titleLine != null && normTitle != null &&
            !ETA_REGEX.containsMatchIn(titleLine) &&
            !ETA_REGEX.containsMatchIn(normTitle) &&
            // "You have arrived" stays an instruction (r3 M2);
            // other status titles do not.
            (!isStatusLine(titleLine) ||
                ARRIVED_REGEX.matches(normTitle) ||
                DURATION_DISTANCE_REGEX.matches(normTitle) ||
                METRIC_BARE_REGEX.matches(normTitle)) &&
            HEADING_REGEX.find(titleLine) == null
        ) {
            instruction = titleLine
        }
        if (destination == null) {
            val sub = nSubText?.trim()?.takeIf { it.isNotEmpty() }
            if (sub != null && sub != instruction) {
                // Param, 2026-12-21: Google Maps put the ETA line
                // ("Arrive 11:23 AM") in subText; ETA_REGEX needs
                // "arrival"/"ETA", so it fell through here, became
                // the destination, and seeded search with it. The
                // status guard in cleanDestination rejects it.
                // ETA_REGEX hits are recorded as rejections too,
                // so the journal is consistent across ETA shapes.
                if (ETA_REGEX.containsMatchIn(sub)) {
                    rejectedStatus = true
                    if (rejectedSource == null) rejectedSource = "subText"
                } else {
                    consider(sub, "subText")
                }
            }
        }
        if (destination == null && instruction == null && eta == null &&
            !rejectedStatus
        ) return null
        return Parsed(
            destination, instruction, eta, destinationSource,
            rejectedStatus, rejectedSource
        )
    }

    // Status / non-navigation strings that ride in subText or a
    // heading-shaped line but are never a destination (r4 HIGH):
    // rerouting/via/traffic, review prompts, offline-map notices.
    private val NON_DESTINATION_REGEX = Regex(
        """(?i)^(rerouting|via\s|traffic\b|share your|rate\b|""" +
            """offline map|map downloaded|downloaded\b|""" +
            """explor(e|ing)\b|saved\b|added\b)"""
    )

    // ETA/status lines that must never become a destination:
    // "Arrive 11:23 AM", "Arrival 11:23", "Arriving at 11 AM",
    // "Arrive in 11 min", "ETA 11:23 AM", a bare clock, a bare
    // duration/distance ("11 min", "5.2 mi", "11 min · 5.2 mi ·
    // Arrive 11:23 AM"), "You have arrived". Anchored to the
    // whole line/segment so real places survive: "Arrive 11
    // Diner" and "10 Mile Rd" do not match.
    private val ARRIVE_STATUS_REGEX = Regex(
        """(?i)^(?:arrive|arrives|arriving|arrival)(?:\s+(?:at|by))?\s+""" +
            """\d{1,2}(?::\d{2})?\s*(?:am|pm|a\.m\.?|p\.m\.?)?""" +
            """\s*(?:\([^)]*\))?""" +
            """\s*(?:[·•\-–—]\s*(?:\d.*|eta\b.*))?$"""
    )
    private val ARRIVING_SOON_REGEX = Regex(
        """(?i)^(?:arriving|arrive|arrival)\s+(?:soon|shortly)$"""
    )
    private val ARRIVE_IN_REGEX = Regex(
        """(?i)^(?:arrive|arrives|arriving|arrival)\s+in\s+[~<]?\s*""" +
            """\d+(?:\.\d+)?\s*""" +
            """(?:min|mins|minutes|hr|hrs|hours|h|""" +
            """sec|secs|second|seconds)\b.*$"""
    )
    private val ARRIVED_REGEX = Regex(
        """(?i)^(?:you(?:['’]ve| have)\s+arrived|arrived(?:\s+(?:at|by)\b.*|\s+\d.*)?)$"""
    )
    private val CLOCK_REGEX = Regex(
        """(?i)^\d{1,2}:\d{2}\s*(?:am|pm|a\.m\.?|p\.m\.?)?""" +
            """\s*(?:\([^)]*\))?$"""
    )
    // No bare "m"/"h" units: "100 M" / "24 H" are place names.
    private val DURATION_DISTANCE_REGEX = Regex(
        """(?i)^(?:[~<]?\s*(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?\s*""" +
            """(?:min|mins|minutes|hr|hrs|hours|""" +
            """sec|secs|seconds|mi|miles|km|ft|feet)""" +
            """(?:\s*[·•,]\s*|\s+|$))+""" +
            """(?:(?:arrive|arrives|arriving|arrival|eta:?)(?:\s+(?:at|by))?\s+""" +
            """\d{1,2}(?::\d{2})?\s*(?:am|pm|a\.m\.?|p\.m\.?)?)?""" +
            """\s*(?:left|away|remaining)?\s*(?:\([^)]*\))?$"""
    )
    private val ETA_PREFIX_REGEX = Regex("""(?i)^eta:?\s*(?:\d|$)""")

    private val UNICODE_SPACES_REGEX =
        Regex("[\u00A0\u2002-\u200A\u202F]")
    private val DIRECTIONAL_MARKS_REGEX =
        Regex("[\u061C\u200B\u200E\u200F\u202A-\u202E\u2060\u2066-\u2069]")

    // Horizontal whitespace only: collapsing \n would flatten
    // multi-line bigText and break per-line heading matching
    // (r5 H1). Bounds regex backtracking (r4 M1).
    private val WHITESPACE_RUN_REGEX = Regex("[^\\S\\r\\n]+")

    private fun normalizeSpaces(t: String?): String? =
        t?.replace(UNICODE_SPACES_REGEX, " ")
            ?.replace(DIRECTIONAL_MARKS_REGEX, "")
            ?.replace(WHITESPACE_RUN_REGEX, " ")

    /** Classification copy with non-ASCII digits/fullwidth
     *  colon mapped to ASCII (r4 M2); output text keeps the
     *  original digits (r5 M1). */
    private fun asciiDigits(t: String): String {
        val mapped = StringBuilder(t.length)
        for (c in t) {
            val digit = Character.digit(c, 10)
            mapped.append(
                when {
                    digit >= 0 -> '0' + digit
                    c == '：' -> ':'
                    else -> c
                }
            )
        }
        return mapped.toString()
    }

    private fun trimEdgePunctuation(t: String): String =
        t.trim().trim('.', '·', '•', '-').trim()

    /** Whole-line ETA/status test (see regexes above). */
    // Language-agnostic backstop (r3 M1): a segment carrying a
    // clock time is an ETA line in any locale ("Ankunft 11:23").
    private val CLOCK_IN_LINE_REGEX = Regex("""(?<!\d)\d{1,2}:\d{2}(?!\d)""")
    // Dotted clock only as the whole segment: "0.25 mi" and
    // "Pier 1.50 Grill" are not clocks (r5 H2).
    private val DOTTED_CLOCK_REGEX =
        Regex("""(?i)^\d{1,2}\.\d{2}\s*(?:am|pm)?$""")
    // Metric bare units, lowercase only: "500 m" / "1 h" are
    // status, "100 M" / "24 H" places survive (r5 M2).
    private val METRIC_BARE_REGEX =
        Regex("""^(?:[~<]?\s*\d+(?:\.\d+)?\s*(?:min|mins|sec|secs|mi|km|ft|h|m)\s*(?:[·•,]\s*|\s+|$))+$""")

    private fun isStatusLine(line: String): Boolean {
        val t = asciiDigits(trimEdgePunctuation(line))
        // Destination cap is 160; longer lines are never a
        // destination and skipping them bounds regex cost (r3 L1).
        if (t.isEmpty() || t.length > 160) return false
        if (CLOCK_IN_LINE_REGEX.containsMatchIn(t) ||
            DOTTED_CLOCK_REGEX.matches(t) ||
            METRIC_BARE_REGEX.matches(t)
        ) return true
        return ARRIVE_STATUS_REGEX.matches(t) ||
            ARRIVE_IN_REGEX.matches(t) ||
            ARRIVING_SOON_REGEX.matches(t) ||
            ARRIVED_REGEX.matches(t) ||
            CLOCK_REGEX.matches(t) ||
            DURATION_DISTANCE_REGEX.matches(t) ||
            ETA_PREFIX_REGEX.containsMatchIn(t)
    }

    /** First ·/• segment: the part a destination would keep. */
    private fun firstSegment(raw: String): String =
        trimEdgePunctuation(
            raw.substringBefore('·').substringBefore('•')
        )
}

/** Pending external-map destination for MainActivity. */
object ExternalMapNav {
    /** Destination + source app as one atomic unit (r4 HIGH): a
     *  later notification from another app can never relabel a
     *  pending offer, and readers never see a torn pair. */
    data class Offer(
        val destination: String,
        val packageName: String,
        /** Notification field the destination came from. */
        val source: String? = null
    )

    private var pendingOffer: Offer? = null
    private var lastOfferedDestination: String? = null
    private var lastOfferedAtMs: Long = 0L
    private val dismissedUntilMs = mutableMapOf<String, Long>()
    private val rejectedStatusJournaledAtMs = mutableMapOf<String, Long>()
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
        pendingOffer = Offer(dest, packageName, parsed.destinationSource)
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

    /** True once per package per cooldown when the status guard
     *  rejects an ETA line as a destination, so the journal
     *  proves the guard ran without flooding at the ~1 Hz
     *  notification repost rate. */
    @Synchronized
    fun noteRejectedStatus(
        packageName: String,
        // Monotonic clock (SystemClock.elapsedRealtime at the
        // call site); no wall-clock default to mix domains.
        nowMs: Long
    ): Boolean {
        // Defensive only: elapsedRealtime is monotonic, but a
        // synthetic/legacy timestamp must not lock the journal
        // out past the cooldown.
        rejectedStatusJournaledAtMs.entries.removeIf {
            nowMs < it.value ||
                nowMs - it.value >= DISMISS_COOLDOWN_MS
        }
        if (rejectedStatusJournaledAtMs.containsKey(packageName)) {
            return false
        }
        rejectedStatusJournaledAtMs[packageName] = nowMs
        return true
    }

    // Expired dismissals never accumulate (r4 medium).
    private fun pruneDismissed(nowMs: Long) {
        dismissedUntilMs.entries.removeIf { it.value <= nowMs }
    }

    @Synchronized fun resetForTest() {
        pendingOffer = null; lastOfferedDestination = null
        lastOfferedAtMs = 0L; dismissedUntilMs.clear()
        rejectedStatusJournaledAtMs.clear()
    }
}
