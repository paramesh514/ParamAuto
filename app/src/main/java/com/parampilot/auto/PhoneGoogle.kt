package com.parampilot.auto

/**
 * Layer 2: the PHONE's own Google API use (Param, 2026-11-18 — "Add
 * Google api key same as mapbox, use Google api for search in app.
 * Also use Google speed limit", plus a phone-maps dropdown of
 * Google/Mapbox/OSM next to the comma's Maps/Directions choices).
 *
 * This is the phone-side key, saved in the app like the Mapbox token
 * — NOT the comma's Google key (that one lives on the comma and is
 * modeled by GoogleNav). One gate, mirroring the Mapbox key gate:
 * the "Use phone Google key" toggle on + a key saved + the key
 * well-formed. Everything Google on the phone (Google map tiles,
 * Google place search, Google Roads speed limits) reads the key
 * through [effectiveGoogleKey] so the gate is applied identically
 * everywhere.
 */
object PhoneGoogle {

    const val SOURCE_GOOGLE = "google"
    const val SOURCE_MAPBOX = "mapbox"
    const val SOURCE_OSM = "osm"

    /** The Phone maps dropdown choices, in display order. */
    val MAP_SOURCES = listOf(SOURCE_GOOGLE, SOURCE_MAPBOX, SOURCE_OSM)

    fun sourceLabel(source: String): String = when (source) {
        SOURCE_GOOGLE -> "Google"
        SOURCE_OSM -> "OSM"
        else -> "Mapbox"
    }

    /**
     * Stored phone-map preference → a known source. Anything unknown
     * resolves to Mapbox, the long-standing default order's first
     * choice, so a corrupt or legacy value can never blank the map.
     */
    fun sanitizeMapSource(value: String?): String =
        if (value != null && MAP_SOURCES.contains(value)) value else SOURCE_MAPBOX

    /**
     * One atomic gate resolution: (usable key, blocker reason) —
     * exactly one of the two is non-null. All gate state is read
     * once into locals so the key and its reason can never disagree
     * (the old gateReason/effectiveGoogleKey pair duplicated the
     * checks and could straddle a concurrent toggle/key change).
     */
    private fun resolve(): Pair<String?, String?> {
        val gateOn = NavStateManager.usePhoneGoogleKey
        // The 95% budget rule (Param, 2026-11-18): once any of the
        // comma's Google free limits reaches 95%, the phone stops
        // using Google too — every caller of this gate (maps,
        // search, speed limit) falls back to Mapbox on a null key.
        val budgetExhausted = NavStateManager.googleBudgetExhausted
        val key = NavStateManager.googleApiKey?.trim()
            ?.takeIf { it.isNotEmpty() }
        return when {
            !gateOn -> null to "use-phone-google-key toggle off"
            budgetExhausted -> null to "google budget 95% exhausted"
            key == null -> null to "no google key saved on phone"
            !GoogleNav.isValidGoogleKey(key) ->
                null to "saved google key malformed"
            else -> key to null
        }
    }

    /**
     * The phone Google key that may actually be used right now, or
     * null. Mirrors MapSourceChoice.effectiveMapboxToken's gating:
     * toggle off or no/invalid key means Google is simply not a
     * phone source and callers fall back to the existing providers.
     */
    fun effectiveGoogleKey(): String? = resolve().first

    /** Why Google is gated off right now, or null when usable. */
    fun gateReason(): String? = resolve().second

    /**
     * Key + gate reason from one resolution, for callers that both
     * use the key and journal why Google was skipped (route,
     * search, tiles, speed limits) — no check-then-act window
     * between the two reads.
     */
    fun keyAndGateReason(): Pair<String?, String?> = resolve()

    // Last gate line journaled per context, so a hot path (tiles
    // refresh, speed-limit fetch) cannot spam the journal with the
    // same blocker; ConnectionJournal's repeat collapser folds
    // consecutive duplicates, this also covers interleaved events.
    private val lastGateJournal = HashMap<String, Pair<String, Long>>()
    private const val GATE_JOURNAL_COOLDOWN_MS = 60_000L

    /**
     * Journals "google gated (<context>): <reason>" at most once
     * per cooldown per context+reason, so "Google not working" is
     * diagnosable from the journal on every path (search, tiles,
     * speed limits), not only routing. Returns true when a line
     * was recorded. A null [reason] (Google usable) records
     * nothing.
     */
    fun journalGateReason(
        context: String,
        reason: String?,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (reason == null) return false
        return journalOnce(
            "gate:$context", "google gated ($context): $reason", nowMs
        )
    }

    /** Cooldown-gated journal line for hot Google paths (tiles). */
    fun journalGoogleError(
        context: String,
        detail: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = journalOnce("error:$context", detail, nowMs)

    private fun journalOnce(
        key: String,
        line: String,
        nowMs: Long
    ): Boolean {
        synchronized(lastGateJournal) {
            val prev = lastGateJournal[key]
            if (prev != null && prev.first == line &&
                nowMs >= prev.second &&
                nowMs - prev.second < GATE_JOURNAL_COOLDOWN_MS
            ) {
                return false
            }
            if (lastGateJournal.size > 32) {
                lastGateJournal.entries.removeAll {
                    nowMs - it.value.second >= GATE_JOURNAL_COOLDOWN_MS
                }
            }
            lastGateJournal[key] = line to nowMs
        }
        ConnectionJournal.record(ConnectionJournal.CAT_HTTP, line)
        return true
    }

    /**
     * Upgrade migration for the gate (pure): before saving a key
     * auto-enabled it, users could hold a valid saved key with the
     * toggle still at its default off and Google silently never
     * fired. On startup, a valid saved key turns the gate on —
     * unless the user has made an explicit choice since the
     * explicit-choice marker existed, which always wins (an
     * explicit opt-out is never overridden). A stored "on" is
     * kept as-is.
     */
    fun migratedGateEnabled(
        savedKey: String?,
        storedGate: Boolean,
        explicitChoice: Boolean
    ): Boolean = when {
        explicitChoice -> storedGate
        storedGate -> true
        else -> {
            val key = savedKey?.trim()?.takeIf { it.isNotEmpty() }
            key != null && GoogleNav.isValidGoogleKey(key)
        }
    }
}
