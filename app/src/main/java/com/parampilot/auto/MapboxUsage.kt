package com.parampilot.auto

import java.util.Calendar
import org.json.JSONObject

/**
 * The comma's Mapbox search budget for the current month (Feature 6).
 *
 * Parsed from the nav status snapshot's "mapboxUsage" object, whose
 * "searchSessions" entry is {used, limit, free} (Dom mapbox_budget.py
 * read_usage): the limit is 99% of the free tier (500 → 495) and comma
 * search stops at the limit, so the remaining count is worth surfacing
 * before it runs out — the same quota blindness that once burned the
 * phone-side search budget.
 */
data class MapboxUsage(
    val searchUsed: Int,
    val searchLimit: Int
) {
    /** When this snapshot was read (epoch ms); 0 = unknown age,
     *  treated as fresh. Body property, not a constructor
     *  parameter, so re-parsing identical counts stays equal.
     *  Stamped only in [parse], whose sole caller applies a
     *  live comma snapshot — never a cached/persisted copy, and
     *  the assignment is unconditional (no equality dedupe), so
     *  the stamp refreshes on every snapshot. Do not copy():
     *  the stamp is a body property and copy() resets it to
     *  fresh (0). */
    var fetchedAtMs: Long = 0L
        internal set

    /** Searches left this month; never negative even if the server over-reports use. */
    fun searchesRemaining(): Int = (searchLimit - searchUsed).coerceAtLeast(0)

    /** True when the remaining count is low enough to warn about. */
    val isLow: Boolean get() = searchesRemaining() <= LOW_REMAINING_THRESHOLD

    /** "Comma searches: 123 left this month", with a warning form when low. */
    fun label(): String {
        val remaining = searchesRemaining()
        return if (remaining == 0) {
            "Comma searches: none left this month"
        } else if (isLow) {
            "Comma searches: only $remaining left this month"
        } else {
            "Comma searches: $remaining left this month"
        }
    }

    /** The car budget warning: title + detail + count, one value
     *  so the screen never re-derives the low/exhausted branch. */
    data class Warning(
        val title: String,
        val detail: String,
        val remaining: Int
    )

    /**
     * Tracker idea #7 (AA search-budget surface): the car search
     * home shows the budget ONLY as a low/exhausted warning. The
     * always-on meter row was removed from the car (Addendum 154,
     * A4 — a dead row in the prime slot on every search open), so
     * a healthy budget stays silent here and a low one warns
     * before the driver spends the last searches. Null when the
     * budget is healthy, and null when the snapshot is stale
     * (previous month, or older than [WARNING_MAX_AGE_MS]): after
     * a monthly reset a kept "none left" would wrongly warn the
     * driver away from searching until the next refresh.
     */
    fun warning(nowMs: Long = System.currentTimeMillis()): Warning? {
        if (!isLow || isStale(nowMs)) return null
        val remaining = searchesRemaining()
        return if (remaining == 0) {
            Warning(
                title = label(),
                // The comma-search branch has no phone fallback
                // (ConnectivityMatrix picks one provider), so at
                // zero new comma searches really can fail.
                detail = "New comma searches may fail — saved places still work",
                remaining = 0
            )
        } else {
            Warning(
                title = label(),
                detail = "Saved places and cached results don't use searches",
                remaining = remaining
            )
        }
    }

    /** Stale = stamped in a different month than [nowMs], or
     *  older than [WARNING_MAX_AGE_MS]. Unstamped (0) is fresh. */
    fun isStale(nowMs: Long): Boolean {
        if (fetchedAtMs <= 0L) return false
        if (nowMs - fetchedAtMs > WARNING_MAX_AGE_MS) return true
        val cal = Calendar.getInstance()
        cal.timeInMillis = fetchedAtMs
        val fetchedYear = cal.get(Calendar.YEAR)
        val fetchedMonth = cal.get(Calendar.MONTH)
        cal.timeInMillis = nowMs
        return fetchedYear != cal.get(Calendar.YEAR) ||
            fetchedMonth != cal.get(Calendar.MONTH)
    }

    companion object {
        const val LOW_REMAINING_THRESHOLD = 25

        /** Oldest snapshot age that may still warn on the car. */
        const val WARNING_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

        /**
         * Parses the snapshot's mapboxUsage object. Returns null when the
         * object or its searchSessions used/limit fields are absent — the
         * budget is then unknown and the UI shows nothing.
         */
        fun parse(json: JSONObject?): MapboxUsage? {
            val sessions = json?.optJSONObject("searchSessions") ?: return null
            if (!sessions.has("used") || !sessions.has("limit")) return null
            val used = sessions.optInt("used", -1)
            val limit = sessions.optInt("limit", 0)
            // A non-positive limit (or negative use) is a malformed
            // snapshot, not an exhausted budget: unknown, show
            // nothing, rather than a false "none left" warning.
            if (used < 0 || limit <= 0) return null
            return MapboxUsage(searchUsed = used, searchLimit = limit)
                .apply { fetchedAtMs = System.currentTimeMillis() }
        }

        /** The label for a possibly-unknown usage; null when unknown. */
        fun labelFor(usage: MapboxUsage?): String? = usage?.label()

        /** The car warning for a possibly-unknown usage; null when
         *  unknown, healthy, or stale (see [warning]). */
        fun warningFor(
            usage: MapboxUsage?,
            nowMs: Long = System.currentTimeMillis()
        ): Warning? = usage?.warning(nowMs)

        /** Warning only when comma Mapbox search is actually the
         *  active search path. The usage snapshot is not cleared
         *  on disconnect, so warning while standalone, on phone
         *  search, or on comma-Google would alarm the driver
         *  about a budget nothing is spending (and push saved
         *  places down the AA list). */
        fun warningForActiveSearch(
            usage: MapboxUsage?,
            commaSearchActive: Boolean,
            commaUsesGoogle: Boolean,
            nowMs: Long = System.currentTimeMillis()
        ): Warning? = if (commaSearchActive && !commaUsesGoogle) {
            warningFor(usage, nowMs)
        } else {
            null
        }
    }
}
