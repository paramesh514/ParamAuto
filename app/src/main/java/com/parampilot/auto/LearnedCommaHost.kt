package com.parampilot.auto

import android.content.Context
import android.util.Log

/**
 * Unified learned comma host record and store.
 *
 * Paramesh rule: "Not only discovery, learning also should be there. Persist
 * learned comma host/IP from successful Galaxy/BLE/athena/watcher contact, try
 * learned first, rediscover+relearn on DHCP change, journal learned source."
 *
 * Design invariants:
 * - Dynamic-only: no fixed or hardcoded comma IP. Only bare private LAN IPv4
 *   addresses (RFC 1918, CGNAT 100.64.0.0/10 such as Tailscale, and the
 *   172.31.254.1 hotspot gateway) are accepted; cloud endpoints, URLs,
 *   hostnames, loopback, link-local (169.254.*), unspecified (0.*), and public
 *   IPs are rejected.
 * - DHCP relearn: whenever any transport proves contact at a different valid
 *   LAN IP, the newly learned host overwrites the stale record and records the
 *   previous host so transitions are auditable.
 * - Refresh throttle: repeated contacts to the same host from the same source
 *   within [LearnedCommaHost.REFRESH_MS] (60s) produce [LearnedCommaHost.Decision.None]
 *   to avoid prefs/journal churn on 10s watcher polls. Contacts from a new
 *   source or after [LearnedCommaHost.REFRESH_MS] refresh the stored record
 *   without journaling.
 * - Journal format: emitted ONLY on [LearnedCommaHost.Decision.Learned] under
 *   [ConnectionJournal.CAT_TRANSPORT] as:
 *     `learned comma host <host> source=<label>`
 *   with ` (was <previousHost>)` appended when replacing a different host.
 *   Never includes tokens, URLs, or secrets.
 *
 * Layering: pure decision/normalization logic in [LearnedCommaHost] (JVM
 * unit-tested) paired with thin Android [SharedPreferences] glue in
 * [LearnedCommaHostStore].
 */
object LearnedCommaHost {

    enum class Source(val label: String) {
        DISCOVERY("discovery"),
        QUICK_CHECK("quick-check"),
        GALAXY_LOCAL("galaxy-local"),
        GALAXY_CLOUD("galaxy-cloud"),
        BLE("ble"),
        WATCHER("watcher"),
        // Athena deviceState carries no LAN IP today, so athena
        // contact alone cannot learn a host; in Comma Connect
        // the watcher fetch (Param Connect (beta)) is the learning
        // contact. Reserved for an athena-reported host.
        ATHENA("athena");

        companion object {
            private val BY_LABEL: Map<String, Source> = values().associateBy { it.label }

            fun fromLabel(label: String?): Source? {
                val key = label?.trim()
                if (key.isNullOrEmpty()) return null
                return BY_LABEL[key]
            }
        }
    }

    data class Record(val host: String, val source: Source, val atMs: Long)

    sealed interface Decision {
        data object None : Decision
        data class Refresh(val record: Record) : Decision
        data class Learned(val record: Record, val previousHost: String?) : Decision
    }


    const val REFRESH_MS = 60_000L

    /**
     * Normalizes [raw] to a canonical bare private LAN IPv4 dotted quad, or
     * returns null if invalid. Rejects cloud endpoints, URLs, hostnames,
     * loopback, link-local 169.254.*, unspecified 0.*, leading zeros, and
     * public IPs. Accepts RFC 1918 (10/8, 172.16/12 including 172.31.254.1
     * hotspot gateway, 192.168/16) and CGNAT 100.64/10 (Tailscale).
     */
    fun normalize(raw: String?): String? {
        var host = raw?.trim()
        if (host.isNullOrEmpty()) return null
        if (GalaxyCloudHost.isCloudEndpoint(host)) return null
        // A proven endpoint may arrive as scheme://host:port/path
        // (Galaxy-local beat): learn the bare host, never the URL.
        host = host.substringAfter("://", host)
            .substringBefore('/').substringBefore(':').trim()
        if (!GalaxyLinks.isLanIpv4(host)) return null
        if (!PrivateHostPolicy.isPrivateLanHost(host)) return null
        if (!isAllowedPrivateRange(host)) return null
        return host
    }

    /**
     * Decides whether a successful contact at [rawHost] from [source] at
     * [nowMs] should learn a new host, refresh the existing record, or do
     * nothing.
     */
    fun decide(
        existing: Record?,
        rawHost: String?,
        source: Source,
        nowMs: Long
    ): Decision {
        val host = normalize(rawHost) ?: return Decision.None
        val existingHost = existing?.host?.let(::normalize)
        val next = Record(host = host, source = source, atMs = nowMs)

        if (existing == null || existingHost == null || existingHost != host) {
            return Decision.Learned(record = next, previousHost = existingHost)
        }

        // Throttle same-host refresh regardless of source:
        // galaxy-local + watcher + cloud beats alternate on the
        // same host and must not thrash prefs every poll. The
        // stored source updates on the first refresh after the
        // window; a different host always learns immediately.
        // Clock stepped back (pre-NTP skew): heal the stored
        // timestamp via Refresh instead of wedging refreshes
        // until wall-clock catches up.
        if (existing.atMs < 0L || nowMs < existing.atMs) {
            return Decision.Refresh(next)
        }
        if (nowMs - existing.atMs < REFRESH_MS) return Decision.None

        return Decision.Refresh(record = next)
    }

    /**
     * Formats the transport journal line for a newly learned host. Never emits
     * unvalidated input or secrets.
     */
    fun journalLine(record: Record, previousHost: String?): String {
        val host = normalize(record.host) ?: record.host.trim()
        val prev = normalize(previousHost)?.takeIf { it != host }
        val base = "learned comma host $host source=${record.source.label}"
        return if (prev != null) "$base (was $prev)" else base
    }

    /**
     * Orders candidate hosts with [learnedHost] first followed by [others] in
     * order, normalizing and filtering out invalid/cloud entries and duplicates.
     */
    fun order(learnedHost: String?, others: Iterable<String?>): List<String> {
        val ordered = LinkedHashSet<String>()
        normalize(learnedHost)?.let { ordered.add(it) }
        for (candidate in others) {
            normalize(candidate)?.let { ordered.add(it) }
        }
        return ordered.toList()
    }


    /** CGNAT 100.64/10 (Tailscale): routable off-subnet. */
    fun isCgnat(ipv4: String?): Boolean {
        val host = normalize(ipv4) ?: return false
        val firstDot = host.indexOf('.')
        val secondDot = host.indexOf('.', firstDot + 1)
        if (firstDot <= 0 || secondDot <= firstDot + 1) return false
        val first = host.substring(0, firstDot).toIntOrNull() ?: return false
        val second = host.substring(firstDot + 1, secondDot).toIntOrNull()
            ?: return false
        return first == 100 && second in 64..127
    }

    private fun isAllowedPrivateRange(ipv4: String): Boolean {
        val firstDot = ipv4.indexOf('.')
        if (firstDot <= 0) return false
        val secondDot = ipv4.indexOf('.', firstDot + 1)
        if (secondDot <= firstDot + 1) return false
        val first = ipv4.substring(0, firstDot).toIntOrNull() ?: return false
        val second = ipv4.substring(firstDot + 1, secondDot).toIntOrNull() ?: return false
        return when (first) {
            10 -> true
            100 -> second in 64..127
            172 -> second in 16..31
            192 -> second == 168
            else -> false
        }
    }
}

/**
 * Thin Android [SharedPreferences] store for [LearnedCommaHost].
 *
 * Persists to `"comma_client"` under `learned_host`, `learned_host_source`,
 * and `learned_host_at_ms`. Never throws on storage or journal failures.
 */
class LearnedCommaHostStore(context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    // One lock for every store instance (scanner + client):
    // decide+write must be atomic or a stale source could
    // overwrite a fresher relearn.
    private val lock: Any get() = LOCK

    fun current(): LearnedCommaHost.Record? {
        state?.let { return it.record }
        return synchronized(lock) {
            val loaded = state
            if (loaded != null) loaded.record
            else readCurrentLocked().also { state = CacheState(it) }
        }
    }

    fun host(): String? = current()?.host

    fun record(
        rawHost: String?,
        source: LearnedCommaHost.Source,
        nowMs: Long = System.currentTimeMillis()
    ): LearnedCommaHost.Decision {
        val decision = synchronized(lock) {
            val loaded = state
            val existing = if (loaded != null) loaded.record
                else readCurrentLocked().also { state = CacheState(it) }
            val nextDecision = LearnedCommaHost.decide(existing, rawHost, source, nowMs)
            when (nextDecision) {
                LearnedCommaHost.Decision.None -> Unit
                is LearnedCommaHost.Decision.Refresh -> writeRecordLocked(nextDecision.record)
                is LearnedCommaHost.Decision.Learned -> writeRecordLocked(nextDecision.record)
            }
            nextDecision
        }
        if (decision is LearnedCommaHost.Decision.Learned) {
            journalLearned(decision.record, decision.previousHost)
        }
        return decision
    }

    private fun readCurrentLocked(): LearnedCommaHost.Record? {
        return try {
            val sp = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val host = LearnedCommaHost.normalize(sp.getString(KEY_HOST, null)) ?: return null
            val source = LearnedCommaHost.Source.fromLabel(sp.getString(KEY_SOURCE, null))
                ?: return null
            val atMs = sp.getLong(KEY_AT_MS, 0L)
            LearnedCommaHost.Record(host = host, source = source, atMs = atMs)
        } catch (e: Exception) {
            Log.w(TAG, "failed to read learned comma host: ${e.message}")
            null
        }
    }

    private fun writeRecordLocked(record: LearnedCommaHost.Record) {
        state = CacheState(record)
        try {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_HOST, record.host)
                .putString(KEY_SOURCE, record.source.label)
                .putLong(KEY_AT_MS, record.atMs)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "failed to persist learned comma host: ${e.message}")
        }
    }

    private fun journalLearned(record: LearnedCommaHost.Record, previousHost: String?) {
        try {
            ConnectionJournal.record(
                ConnectionJournal.CAT_TRANSPORT,
                LearnedCommaHost.journalLine(record, previousHost)
            )
        } catch (e: Exception) {
            Log.w(TAG, "failed to journal learned comma host: ${e.message}")
        }
    }

    companion object {
        private val LOCK = Any()

        /** Cache shared with LOCK across every store instance:
         *  a per-instance cache would go stale when another
         *  instance relearns. Null state = not loaded yet. */
        private class CacheState(val record: LearnedCommaHost.Record?)

        @Volatile private var state: CacheState? = null
        private const val TAG = "LearnedCommaHostStore"
        const val PREFS_NAME = "comma_client"
        const val KEY_HOST = "learned_host"
        const val KEY_SOURCE = "learned_host_source"
        const val KEY_AT_MS = "learned_host_at_ms"
    }
}
