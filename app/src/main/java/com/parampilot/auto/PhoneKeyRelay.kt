package com.parampilot.auto

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phone key relay / Param Connect cloud transport
 * (Paramesh, 2026-12-30): the phone learns the watcher's own
 * key while it can reach the comma, registers that pairing
 * with bogala.in, then reads car status from bogala.in with a
 * short-lived JWT when it cannot reach the comma.
 *
 * Layering (Paramesh, 2026-12-30): getting/applying data is
 * business logic ([PhoneKeyRelayClient]: when to fetch, gates,
 * episodes/backoff, dongle validation, unwrap + apply); the
 * transport layer ([ParamConnectHttpTransport]) only fetches
 * and authenticates — it never applies watcher state, never
 * journals, and returns raw bodies / typed HTTP failures.
 *
 *   connected:    GET http://<comma>:8080/api/pairing-key
 *                 -> {dongle_id, watcher_secret}
 *                 POST https://bogala.in/api/mycar/register
 *                 body {dongle_id, watcher_secret}
 *   disconnected: POST https://bogala.in/api/mycar/token
 *                 body {dongle_id, watcher_secret, scope:"read"}
 *                 -> {access_token, expires_in}
 *                 GET https://bogala.in/api/mycar/phone-status
 *                 header Authorization: Bearer <JWT> only
 *                 -> {reading: <watcher status>|null, ...}
 *                 (401 auth rejected, 403 pending/rejected
 *                 device), parsed by the business layer into
 *                 the existing watcher driving/body state
 *                 (NavStateManager).
 *
 * Guards (user can do anything at any time):
 * - Param Connect (beta) toggle is the opt-in: OFF (the
 *   default) means no pairing fetch, no register/token/cloud
 *   fetch, no secret leaves the phone, and existing behavior
 *   is unchanged. Toggling OFF mid-flight drops the result.
 * - Phone-only / no-comma: no traffic either way. A previously
 *   stored pairing/JWT is kept (mode switches must not destroy
 *   a credential) but never used while no-comma.
 * - The secret and the JWT are Keystore-encrypted at rest
 *   ([PhoneKeyRelayStore], same cipher as the athena JWT /
 *   watcher token) and never logged/journaled — journal lines
 *   carry transitions and HTTP codes only, never the dongle
 *   id, the secret, the JWT, or a response body. [Pairing]
 *   and [AccessToken] redact themselves in toString, as do
 *   transport requests (headers/body may carry credentials).
 * - The secret is sent only in POST bodies to the fixed HTTPS
 *   bogala.in register/token URLs — never in a header, never
 *   in a URL/query. Phone-status carries only the Bearer JWT
 *   (no X-Dongle-Id / X-Watcher-Secret headers). Redirects are
 *   refused on every credentialed request, so credentials can
 *   never ride to a redirect target.
 * - JWT lifecycle is transport auth only: cached (Keystore)
 *   until near expiry (refresh margin = min(60s, 10% of TTL)),
 *   refreshed once on a phone-status 401 with one GET retry,
 *   and re-registered + re-tokened once if the token endpoint
 *   says the registration is unknown (401/404). No refresh
 *   timer/polling: refresh happens on the fetch event itself.
 * - The pairing key is fetched only from a proven watcher host
 *   (the 8080 poller just got a valid watcher payload from it)
 *   and only if that host is a private LAN address.
 * - A phone-status payload naming a different dongle than the
 *   paired one is dropped, never applied.
 * - Reconnecting mid-relay drops the relay result: the local
 *   8080 reading is fresher and wins.
 *
 * Event-based, no polling: this module owns no timer/thread
 * loop. Pairing + registration are attempted on
 * watcher-connected events (once per host; failure backs off
 * and retries on later connected events, never on a clock) so
 * device approval can land while the phone is still home.
 * Phone status is attempted once per disconnect episode, plus
 * on explicit wake events (Param Connect toggle on,
 * transport/mode/network change via
 * CommaClient.wakeWatcherSpeedLimitPoller), rate-limited so
 * wake spam cannot hammer the radio or bogala.in. Client start
 * needs no wake of its own: the 8080 poller's first tick proves
 * the watcher (pair) or fails/gates away (relay), so the phone
 * never pays a cloud fetch while sitting next to the comma. A
 * fetched snapshot ages out through the existing freshness
 * gates — honest stale, never a fabricated live value.
 * Single-flight throughout; a cached JWT means the common
 * relay fetch is one GET, no token round-trip delay.
 *
 * Speed limit is deliberately NOT applied from the relay: the
 * existing rule keeps the speed-limit source local/Bluetooth
 * only (Cloud/Comma Connect fetch 8080 for driving/body only),
 * and the relay follows the same split.
 */
object PhoneKeyRelay {

    const val PAIRING_PATH = "/api/pairing-key"
    const val REGISTER_URL =
        "https://bogala.in/api/mycar/register"
    const val TOKEN_URL = "https://bogala.in/api/mycar/token"
    const val PHONE_STATUS_URL =
        "https://bogala.in/api/mycar/phone-status"
    const val TOKEN_SCOPE_READ = "read"

    /** Typed transport failure: message + HTTP code only,
     *  never a response body (it could echo request data). */
    class FetchException(
        message: String,
        val httpCode: Int = 0
    ) : Exception(message)

    /** Dongle ids are short alphanumeric tokens; anything else
     *  (whitespace, header injection, absurd length) is refused. */
    fun sanitizeDongleId(raw: String?): String? {
        val clean = raw?.trim()?.ifEmpty { null } ?: return null
        if (clean.length !in 4..64) return null
        if (!clean.all {
                it in 'a'..'z' || it in 'A'..'Z' ||
                    it in '0'..'9' || it == '-' || it == '_'
            }) {
            return null
        }
        return clean
    }

    /** Bearer-safe JWT: printable ASCII, no whitespace (header
     *  injection), sane length. Opaque to the client — expiry
     *  comes from the token response, never from parsing the
     *  JWT payload locally. */
    fun sanitizeAccessToken(raw: String?): String? {
        val clean = raw?.trim()?.ifEmpty { null } ?: return null
        if (clean.length !in 16..8192) return null
        if (!clean.all { it in '!'..'~' }) return null
        return clean
    }

    /** Header-safe secret: no whitespace/control, sane length.
     *  A trivially short "key" is refused rather than stored. */
    fun sanitizeSecret(raw: String?): String? {
        val clean = raw?.trim()?.ifEmpty { null } ?: return null
        if (clean.length !in 12..512) return null
        // Printable ASCII only: header-safe on every stack.
        if (!clean.all { it in '!'..'~' }) return null
        return clean
    }

    /**
     * One pairing. Not a data class on purpose: the generated
     * toString would print the secret into any log/journal that
     * ever interpolated it.
     */
    class Pairing(val dongleId: String, val secret: String) {
        override fun equals(other: Any?): Boolean =
            other is Pairing && dongleId == other.dongleId &&
                secret == other.secret

        override fun hashCode(): Int =
            31 * dongleId.hashCode() + secret.hashCode()

        override fun toString(): String = "Pairing(redacted)"
    }

    /**
     * One bogala.in access token. Not a data class on purpose:
     * the generated toString would print the JWT into any
     * log/journal that ever interpolated it. [expiresInSeconds]
     * is the server TTL (<= 0 = do not cache, use once).
     */
    class AccessToken(
        val value: String,
        val expiresInSeconds: Long
    ) {
        override fun toString(): String = "AccessToken(redacted)"
    }

    /** A cached JWT plus the wall-clock time at which the
     *  transport must refresh it (expiry minus margin). */
    class CachedAccessToken(
        val value: String,
        val refreshAtWallMs: Long
    ) {
        override fun toString(): String =
            "CachedAccessToken(redacted)"
    }

    private val DONGLE_KEYS =
        listOf("dongle_id", "dongleId", "dongle")
    private val SECRET_KEYS = listOf(
        "watcher_secret", "watcher_key", "pairing_key",
        "secret", "key"
    )

    /**
     * Parse a pairing-key response. Top-level or one nested
     * wrapper level; several key spellings tolerated so the
     * watcher half's exact naming cannot silently break pairing.
     * Null for malformed JSON, missing fields, or values that
     * fail [sanitizeDongleId]/[sanitizeSecret].
     */
    fun parsePairing(body: String): Pairing? {
        val root = try {
            JSONObject(body)
        } catch (_: Exception) {
            return null
        }
        val obj = findObject(root) {
            DONGLE_KEYS.any { k -> it.has(k) } &&
                SECRET_KEYS.any { k -> it.has(k) }
        } ?: return null
        val dongle = DONGLE_KEYS.firstNotNullOfOrNull { k ->
            sanitizeDongleId(obj.optStringOrNull(k))
        } ?: return null
        val secret = SECRET_KEYS.firstNotNullOfOrNull { k ->
            sanitizeSecret(obj.optStringOrNull(k))
        } ?: return null
        return Pairing(dongle, secret)
    }

    /**
     * Unwrap a phone-status response to the watcher status JSON
     * the existing parsers ([WatcherSpeedLimit.parseDriving],
     * [WatcherBodyState.parse]) consume: top-level, or one
     * nested wrapper level. Returns null when no watcher fields
     * are present anywhere, or when the payload names a dongle
     * other than [expectedDongleId] (wrong car = never apply).
     */
    fun unwrapStatus(body: String, expectedDongleId: String?): String? {
        val root = try {
            JSONObject(body)
        } catch (_: Exception) {
            return null
        }
        if (dongleMismatch(root, expectedDongleId)) return null
        // Contract key first, wrapper scan only as fallback.
        val reading = root.optJSONObject("reading")
        val obj = when {
            reading != null && hasWatcherField(reading) -> reading
            else -> findObject(root) { hasWatcherField(it) }
        } ?: return null
        if (obj !== root &&
            dongleMismatch(obj, expectedDongleId)
        ) {
            return null
        }
        return obj.toString()
    }

    /** Approved device, no reading tagged yet: honest empty,
     *  not a failure (bogala returns reading=null). A payload
     *  naming a different/malformed dongle is never "empty". */
    fun isEmptyStatus(
        body: String, expectedDongleId: String? = null
    ): Boolean {
        val root = try {
            JSONObject(body)
        } catch (_: Exception) {
            return false
        }
        if (dongleMismatch(root, expectedDongleId)) return false
        return root.has("reading") && root.isNull("reading")
    }

    /** True when a dongle key is present and either malformed
     *  or not [expectedDongleId] (present-but-bad never passes
     *  as absent). */
    private fun dongleMismatch(
        obj: JSONObject, expectedDongleId: String?
    ): Boolean {
        if (expectedDongleId == null) return false
        for (key in DONGLE_KEYS) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val raw = obj.optStringOrNull(key) ?: return true
            if (sanitizeDongleId(raw) != expectedDongleId) {
                return true
            }
        }
        return false
    }

    /** Fields the relay actually consumes (driving + body
     *  parsers); a speed-limit-only payload applies nothing. */
    private val WATCHER_FIELDS = listOf(
        "driving_at", "indicator_left", "indicator_right",
        "blindspot_left", "blindspot_right",
        "acceleration_mps2", "deceleration_mps2",
        "lead_present", "lead_speed_mps", "lane_at",
        "body_frame", "odo_frame", "gear",
        // Fuel/DTE/PSI-only payloads must reach parse (r2).
        "fuel_est_percent", "fuel_percent_corrected",
        "fuel_percent", "fuel_dte_remaining_miles",
        "fuel_dte_manual_remaining", "fuel_dte_miles",
        "tpms_psi", "tpms_psi_fl", "tpms_psi_fr",
        "tpms_psi_rl", "tpms_psi_rr"
    )

    private fun hasWatcherField(obj: JSONObject): Boolean =
        WATCHER_FIELDS.any { obj.has(it) }

    private fun findObject(
        root: JSONObject,
        hasFields: (JSONObject) -> Boolean
    ): JSONObject? {
        if (hasFields(root)) return root
        val keys = root.keys()
        while (keys.hasNext()) {
            val nested = root.optJSONObject(keys.next()) ?: continue
            if (hasFields(nested)) return nested
        }
        return null
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (isNull(key)) return null
        // Type-strict: a numeric/boolean/object value is not a
        // string field, never stringified into one.
        val value = opt(key) as? String ?: return null
        return value.trim()
            .takeIf { it.isNotEmpty() && it != "null" }
    }

    fun pairingUrlFor(host: String): String {
        // privateHostOf already unbrackets; stay safe anyway.
        val clean = host.trim().removePrefix("[")
            .removeSuffix("]")
        return if (clean.contains(':')) {
            "http://[$clean]:${WatcherSpeedLimit.PORT}$PAIRING_PATH"
        } else {
            "http://$clean:${WatcherSpeedLimit.PORT}$PAIRING_PATH"
        }
    }
}

/**
 * Pairing + auth-state persistence seam (fakeable in tests).
 * The business layer owns the pairing; the transport owns the
 * registration marker and cached JWT. Saving a *different*
 * pairing must invalidate both (a JWT/registration for the old
 * secret must never be reused for a rotated one).
 */
interface PhoneKeyRelayPairingStore {
    fun pairing(): PhoneKeyRelay.Pairing?
    fun save(pairing: PhoneKeyRelay.Pairing): Boolean
    fun isRegistered(pairing: PhoneKeyRelay.Pairing): Boolean
    fun markRegistered(pairing: PhoneKeyRelay.Pairing): Boolean
    fun cachedToken(
        pairing: PhoneKeyRelay.Pairing
    ): PhoneKeyRelay.CachedAccessToken?
    fun saveToken(
        pairing: PhoneKeyRelay.Pairing,
        token: PhoneKeyRelay.AccessToken,
        refreshAtWallMs: Long
    ): Boolean
    fun clearToken()
}

/**
 * Pairing store: dongle id in private prefs, secret and JWT
 * Keystore-encrypted exactly like [WatcherTokenStore], never
 * logged. Decrypted pairing/JWT cached so event paths do not
 * pay Keystore Binder IPC repeatedly; invalidated on save.
 * The registration marker and JWT are bound to the dongle id
 * they were issued for, so a swapped comma can never inherit
 * the previous comma's auth state.
 */
class PhoneKeyRelayStore(
    private val prefs: SharedPreferences,
    private val cipher: AthenaNavStore.SecretCipher
) : PhoneKeyRelayPairingStore {

    @Volatile private var cached: PhoneKeyRelay.Pairing? = null
    @Volatile private var cacheLoaded = false
    @Volatile private var cachedToken:
        PhoneKeyRelay.CachedAccessToken? = null
    @Volatile private var cachedTokenDongle: String? = null
    @Volatile private var tokenCacheLoaded = false

    @Synchronized
    override fun pairing(): PhoneKeyRelay.Pairing? {
        if (cacheLoaded) return cached
        val dongle = PhoneKeyRelay.sanitizeDongleId(
            prefs.getString(KEY_DONGLE, null)
        )
        val stored = prefs.getString(KEY_SECRET, null)
        if (dongle == null || stored == null) {
            cached = null
            cacheLoaded = true
            return null
        }
        var cacheable = true
        val secret = try {
            PhoneKeyRelay.sanitizeSecret(cipher.decrypt(stored))
        } catch (e: Exception) {
            // Wipe only on definite credential loss, mirroring
            // WatcherTokenStore; transient Keystore errors keep
            // the ciphertext. The cipher key is shared with the
            // athena JWT — never clearCachedKey() here.
            val definiteLoss =
                e is javax.crypto.AEADBadTagException ||
                    e is java.security.UnrecoverableKeyException ||
                    e is java.security.InvalidKeyException ||
                    e is javax.crypto.IllegalBlockSizeException ||
                    e is IllegalArgumentException
            if (definiteLoss) {
                wipeAllLocked()
            } else {
                cacheable = false
            }
            null
        }
        if (secret == null && cacheable) {
            // Decrypted but invalid (corrupt/short): definite
            // loss, do not leave stale credentials on disk.
            wipeAllLocked()
        }
        val pairing = secret?.let {
            PhoneKeyRelay.Pairing(dongle, it)
        }
        if (cacheable) {
            cached = pairing
            cacheLoaded = true
        }
        return pairing
    }

    @Synchronized
    override fun save(pairing: PhoneKeyRelay.Pairing): Boolean {
        val encrypted = try {
            cipher.encrypt(pairing.secret)
        } catch (_: Exception) {
            return false
        }
        val existing = pairing()
        val editor = prefs.edit()
            .putString(KEY_DONGLE, pairing.dongleId)
            .putString(KEY_SECRET, encrypted)
        if (existing != pairing) {
            // Rotated secret / different comma: the old
            // registration + JWT belong to the old pairing.
            removeAuthLocked(editor)
        }
        editor.apply()
        cached = pairing
        cacheLoaded = true
        return true
    }

    @Synchronized
    override fun isRegistered(
        pairing: PhoneKeyRelay.Pairing
    ): Boolean =
        // Bind to the full pairing (secret included), not
        // just the dongle: a rotated secret must never
        // inherit the old registration/JWT.
        pairing() == pairing &&
            prefs.getString(KEY_REGISTERED_DONGLE, null) ==
            pairing.dongleId

    @Synchronized
    override fun markRegistered(
        pairing: PhoneKeyRelay.Pairing
    ): Boolean {
        // Only mark the pairing that is actually stored, so a
        // superseded in-flight registration cannot bless a
        // newer comma's pairing.
        if (pairing() != pairing) return false
        prefs.edit()
            .putString(KEY_REGISTERED_DONGLE, pairing.dongleId)
            .apply()
        return true
    }

    @Synchronized
    override fun cachedToken(
        pairing: PhoneKeyRelay.Pairing
    ): PhoneKeyRelay.CachedAccessToken? {
        if (pairing() != pairing) return null
        if (tokenCacheLoaded) {
            return cachedToken.takeIf {
                cachedTokenDongle == pairing.dongleId
            }
        }
        val dongle = prefs.getString(KEY_TOKEN_DONGLE, null)
        val stored = prefs.getString(KEY_TOKEN, null)
        val refreshAt = prefs.getLong(KEY_TOKEN_REFRESH_AT, 0L)
        if (dongle == null || stored == null || refreshAt <= 0L) {
            cachedToken = null
            cachedTokenDongle = null
            tokenCacheLoaded = true
            return null
        }
        var cacheable = true
        val value = try {
            PhoneKeyRelay.sanitizeAccessToken(
                cipher.decrypt(stored)
            )
        } catch (e: Exception) {
            // Same definite-loss rule as the pairing secret,
            // but only the JWT is wiped — the pairing (and its
            // registration) survives a corrupt token blob. The
            // cipher key is shared; never clearCachedKey() here.
            val definiteLoss =
                e is javax.crypto.AEADBadTagException ||
                    e is java.security.UnrecoverableKeyException ||
                    e is java.security.InvalidKeyException ||
                    e is javax.crypto.IllegalBlockSizeException ||
                    e is IllegalArgumentException
            if (definiteLoss) {
                removeTokenLocked(prefs.edit()).apply()
            } else {
                cacheable = false
            }
            null
        }
        if (value == null && cacheable) {
            removeTokenLocked(prefs.edit()).apply()
        }
        val token = value?.let {
            PhoneKeyRelay.CachedAccessToken(it, refreshAt)
        }
        if (cacheable) {
            cachedToken = token
            cachedTokenDongle = dongle.takeIf { token != null }
            tokenCacheLoaded = true
        }
        return token.takeIf { dongle == pairing.dongleId }
    }

    @Synchronized
    override fun saveToken(
        pairing: PhoneKeyRelay.Pairing,
        token: PhoneKeyRelay.AccessToken,
        refreshAtWallMs: Long
    ): Boolean {
        if (pairing() != pairing) return false
        if (PhoneKeyRelay.sanitizeAccessToken(token.value) == null ||
            refreshAtWallMs <= 0L
        ) {
            return false
        }
        val encrypted = try {
            cipher.encrypt(token.value)
        } catch (_: Exception) {
            return false
        }
        prefs.edit()
            .putString(KEY_TOKEN_DONGLE, pairing.dongleId)
            .putString(KEY_TOKEN, encrypted)
            .putLong(KEY_TOKEN_REFRESH_AT, refreshAtWallMs)
            .apply()
        cachedToken = PhoneKeyRelay.CachedAccessToken(
            token.value, refreshAtWallMs
        )
        cachedTokenDongle = pairing.dongleId
        tokenCacheLoaded = true
        return true
    }

    @Synchronized
    override fun clearToken() {
        removeTokenLocked(prefs.edit()).apply()
        cachedToken = null
        cachedTokenDongle = null
        tokenCacheLoaded = true
    }

    /** Caller holds this store's monitor. */
    private fun removeTokenLocked(
        editor: SharedPreferences.Editor
    ): SharedPreferences.Editor = editor
        .remove(KEY_TOKEN_DONGLE)
        .remove(KEY_TOKEN)
        .remove(KEY_TOKEN_REFRESH_AT)

    /** Caller holds this store's monitor. */
    private fun removeAuthLocked(
        editor: SharedPreferences.Editor
    ): SharedPreferences.Editor {
        cachedToken = null
        cachedTokenDongle = null
        tokenCacheLoaded = true
        return removeTokenLocked(editor)
            .remove(KEY_REGISTERED_DONGLE)
    }

    /** Caller holds this store's monitor. */
    private fun wipeAllLocked() {
        val editor = prefs.edit()
            .remove(KEY_DONGLE)
            .remove(KEY_SECRET)
        removeAuthLocked(editor).apply()
    }

    companion object {
        private const val PREFS = "phone_key_relay"
        private const val KEY_DONGLE = "dongle_id"
        private const val KEY_SECRET = "secret_encrypted"
        private const val KEY_REGISTERED_DONGLE =
            "registered_dongle_id"
        private const val KEY_TOKEN_DONGLE = "token_dongle_id"
        private const val KEY_TOKEN = "token_encrypted"
        private const val KEY_TOKEN_REFRESH_AT =
            "token_refresh_at_wall_ms"

        fun create(context: Context): PhoneKeyRelayStore =
            PhoneKeyRelayStore(
                context.getSharedPreferences(
                    PREFS, Context.MODE_PRIVATE
                ),
                KeystoreSecretCipher
            )
    }
}

/**
 * Event-driven relay client — the business layer. It decides
 * *when* Param Connect data is fetched (gates, episodes,
 * backoff, auth-rejection), validates/unwraps what comes back,
 * and applies it; *how* it is fetched/authenticated is the
 * transport layer ([PhoneKeyRelayTransport]). All public event
 * methods are non-blocking and cheap (volatile/atomic checks,
 * then at most one launched task); network + store work runs
 * in the launched task. See the file doc for the guard
 * contract.
 */
class PhoneKeyRelayClient(
    private val snapshot: () -> Snapshot,
    private val store: PhoneKeyRelayPairingStore,
    private val bearer: () -> String? = { null },
    private val applyStatus: (String) -> Unit,
    private val journal: (String) -> Unit = { line ->
        ConnectionJournal.record(ConnectionJournal.CAT_NAV, line)
    },
    private val transport: PhoneKeyRelayTransport =
        ParamConnectHttpTransport(store),
    private val launch: (() -> Unit) -> Unit = { task ->
        Thread(task, "phone-key-relay").apply {
            isDaemon = true
            start()
        }
    },
    private val nowMs: () -> Long =
        { android.os.SystemClock.elapsedRealtime() }
) {
    data class Snapshot(
        val paramConnectOn: Boolean,
        val noComma: Boolean
    )

    /** Guards every state transition below (events, in-flight
     *  claim/kind, pending, backoff/auth, commit-vs-apply).
     *  Never held across network I/O in production: launch
     *  spawns the task thread, fetches run outside the lock,
     *  only the short commit re-enters it. Reentrant, so the
     *  synchronous-launch test harness interleaves safely. */
    private val lock = Any()
    private val running = AtomicBoolean(false)
    /** Bumped on stop / Param-Connect-off: in-flight results drop. */
    private val epoch = AtomicInteger(0)
    private val inFlight = AtomicBoolean(false)
    private enum class InFlightKind { NONE, PAIRING, PHONE }
    @Volatile private var inFlightKind = InFlightKind.NONE
    @Volatile private var inFlightEpoch = -1
    private val pendingPhoneFetch = AtomicBoolean(false)
    @Volatile private var pendingPairingHost: String? = null

    @Volatile private var watcherConnected = false
    @Volatile private var lastWatcherHost: String? = null
    /** Host whose pairing was verified this session. */
    @Volatile private var pairedHost: String? = null
    @Volatile private var pairingFailureStreak = 0
    @Volatile private var nextPairingAttemptMs = Long.MIN_VALUE / 2
    @Volatile private var phoneEpisodeAttempted = false
    @Volatile private var lastPhoneAttemptMs = Long.MIN_VALUE / 2
    @Volatile private var phoneFailureStreak = 0
    @Volatile private var nextPhoneAttemptMs = Long.MIN_VALUE / 2
    /** Dongle whose pairing bogala.in rejected (401): no
     *  retry until a fresh pairing is stored. */
    @Volatile private var authRejectedDongle: String? = null
    @Volatile private var lastJournalKey: String? = null

    fun start() = synchronized(lock) {
        if (!running.compareAndSet(false, true)) {
            return@synchronized
        }
        epoch.incrementAndGet()
        resetSessionLocked()
    }

    fun stop() = synchronized(lock) {
        running.set(false)
        epoch.incrementAndGet()
        resetSessionLocked()
    }

    /** Caller holds [lock]. Session state never leaks into the
     *  next start: a swapped comma at the same IP must re-pair,
     *  and old backoff timers must not block a fresh session. */
    private fun resetSessionLocked() {
        watcherConnected = false
        lastWatcherHost = null
        pairedHost = null
        pairingFailureStreak = 0
        nextPairingAttemptMs = Long.MIN_VALUE / 2
        phoneEpisodeAttempted = false
        lastPhoneAttemptMs = Long.MIN_VALUE / 2
        phoneFailureStreak = 0
        nextPhoneAttemptMs = Long.MIN_VALUE / 2
        authRejectedDongle = null
        pendingPhoneFetch.set(false)
        pendingPairingHost = null
        lastJournalKey = null
    }

    /** Param Connect toggled OFF: drop in-flight work, re-arm the
     *  disconnect episode so toggling back ON refetches. The
     *  stored pairing is kept. */
    fun onParamConnectOff() = synchronized(lock) {
        epoch.incrementAndGet()
        phoneEpisodeAttempted = false
        // Toggle back ON must fetch immediately, not wait out
        // a backoff/rate-limit stamp from before the toggle.
        // authRejectedDongle stays: 401 needs LAN re-pairing.
        pairingFailureStreak = 0
        nextPairingAttemptMs = Long.MIN_VALUE / 2
        phoneFailureStreak = 0
        nextPhoneAttemptMs = Long.MIN_VALUE / 2
        lastPhoneAttemptMs = Long.MIN_VALUE / 2
        pendingPhoneFetch.set(false)
        pendingPairingHost = null
        journalOnce(
            "off",
            "phone key relay: param connect off, relay idle " +
                "(pairing kept, no traffic)"
        )
    }

    /** Proven watcher contact at [host] (8080 payload valid). */
    fun onWatcherConnected(host: String) = synchronized(lock) {
        val privateHost =
            WatcherSpeedLimit.privateHostOf(host)
                ?: return@synchronized
        watcherConnected = true
        lastWatcherHost = privateHost
        phoneEpisodeAttempted = false
        attemptPairing(privateHost)
    }

    /** Watcher unreachable / gated away: one relay fetch per
     *  disconnect episode. Repeated calls are cheap no-ops. */
    fun onWatcherDisconnected(reason: String) =
        synchronized(lock) {
            watcherConnected = false
            if (phoneEpisodeAttempted) return@synchronized
            attemptPhoneStatus(
                "disconnected: $reason", episode = true
            )
        }

    /**
     * Explicit wake event (client start, Param Connect on, transport /
     * mode / network change): pair if connected, refresh relay
     * status if not. Rate-limited inside.
     */
    fun onWake(reason: String) = synchronized(lock) {
        val host = lastWatcherHost
        if (watcherConnected && host != null) {
            attemptPairing(host)
        } else {
            attemptPhoneStatus("wake: $reason", episode = false)
        }
    }

    private fun gatedOff(): Boolean {
        if (!running.get()) return true
        val snap = snapshot()
        return !snap.paramConnectOn || snap.noComma
    }

    private fun attemptPairing(host: String) {
        if (pairedHost == host) return
        if (gatedOff()) return
        if (nowMs() < nextPairingAttemptMs) return
        if (!inFlight.compareAndSet(false, true)) {
            // Phone fetch in flight (reconnect mid-relay): pair
            // right after it lands, never drop the attempt.
            pendingPairingHost = host
            return
        }
        inFlightKind = InFlightKind.PAIRING
        val taskEpoch = epoch.get()
        inFlightEpoch = taskEpoch
        launchSingleFlight { runPairing(host, taskEpoch) }
    }

    private fun attemptPhoneStatus(
        reason: String, episode: Boolean, force: Boolean = false
    ) {
        if (watcherConnected) return
        if (gatedOff()) return
        val now = nowMs()
        if (now < nextPhoneAttemptMs) return
        if (!force &&
            now - lastPhoneAttemptMs < MIN_PHONE_INTERVAL_MS) return
        if (!inFlight.compareAndSet(false, true)) {
            // Pairing fetch in flight: relay right after it
            // lands instead of dropping this episode. A phone
            // fetch already in flight IS this episode's fetch:
            // claim it, never queue a back-to-back second one.
            // A stale-epoch PHONE fetch will drop its result:
            // queue behind it instead of claiming its episode.
            if (inFlightKind == InFlightKind.PAIRING ||
                inFlightEpoch != epoch.get()) {
                pendingPhoneFetch.set(true)
            }
            if (episode) phoneEpisodeAttempted = true
            return
        }
        inFlightKind = InFlightKind.PHONE
        if (episode) phoneEpisodeAttempted = true
        lastPhoneAttemptMs = now
        val taskEpoch = epoch.get()
        inFlightEpoch = taskEpoch
        launchSingleFlight { runPhoneStatus(reason, taskEpoch) }
    }

    /** Caller holds [lock] and claimed inFlight. A launch that
     *  throws synchronously must not wedge single-flight. */
    private fun launchSingleFlight(task: () -> Unit) {
        try {
            launch {
                try {
                    task()
                } finally {
                    synchronized(lock) {
                        inFlightKind = InFlightKind.NONE
                        inFlightEpoch = -1
                        inFlight.set(false)
                        consumePending()
                    }
                }
            }
        } catch (_: Exception) {
            inFlightKind = InFlightKind.NONE
            inFlightEpoch = -1
            inFlight.set(false)
        }
    }

    private fun consumePending() {
        val pairingHost = pendingPairingHost
        if (pairingHost != null) {
            pendingPairingHost = null
            if (watcherConnected) {
                attemptPairing(lastWatcherHost ?: pairingHost)
                return
            }
        }
        if (!pendingPhoneFetch.compareAndSet(true, false)) return
        if (watcherConnected) return
        // The pending episode was already claimed; fetch now
        // bypassing the episode flag but not the backoff.
        attemptPhoneStatus(
            "pending after pairing", episode = false, force = true
        )
    }

    /** Stale-result guard shared by success and failure paths:
     *  a result landing after stop / Param-Connect-off / gate change
     *  must not mutate backoff/auth state or journal. */
    private fun isStale(taskEpoch: Int): Boolean =
        !running.get() || epoch.get() != taskEpoch || gatedOff()

    private fun runPairing(host: String, taskEpoch: Int) {
        val body = try {
            transport.fetchPairingKey(
                host, bearer()?.trim()?.ifEmpty { null }
            )
        } catch (e: PhoneKeyRelay.FetchException) {
            synchronized(lock) {
                if (!isStale(taskEpoch)) {
                    pairingFailed(e.message ?: "fetch failed")
                }
            }
            return
        } catch (e: Exception) {
            synchronized(lock) {
                if (!isStale(taskEpoch)) {
                    pairingFailed(e.javaClass.simpleName)
                }
            }
            return
        }
        // Parse + Keystore store outside the lock (Binder IPC
        // must not stall event callers); only the state commit
        // below is atomic vs stop/toggle/reconnect events. A
        // pairing saved just before a stop/toggle is harmless:
        // it is this comma's key, kept by design.
        val pairing = PhoneKeyRelay.parsePairing(body)
        // Stale pre-check: never overwrite a newer comma's
        // pairing with a superseded host's key.
        synchronized(lock) {
            if (isStale(taskEpoch)) return
            if (watcherConnected && lastWatcherHost != host) {
                return
            }
        }
        val previous = pairing?.let { store.pairing() }
        // Re-check staleness immediately before persisting:
        // a superseded host / toggle-off must not overwrite
        // (or wipe auth for) the current pairing.
        synchronized(lock) {
            if (isStale(taskEpoch)) return
            if (watcherConnected && lastWatcherHost != host) {
                return
            }
        }
        val stored = pairing != null &&
            (previous == pairing || store.save(pairing))
        if (stored && pairing != null && previous != pairing) {
            // Rotated secret stored: a prior 401 rejection of
            // the OLD secret must not block lazy registration
            // even if register below fails transiently.
            synchronized(lock) { authRejectedDongle = null }
        }
        // Register with bogala.in while still home so device
        // approval can land before the phone leaves (transport
        // no-ops with no traffic when already registered).
        // Never register for a stale/superseded task: toggling
        // Param Connect off mid-pairing must stop cloud traffic.
        var registerError: String? = null
        if (pairing != null && stored) {
            val staleBeforeRegister = synchronized(lock) {
                isStale(taskEpoch) ||
                    (watcherConnected &&
                        lastWatcherHost != host)
            }
            if (!staleBeforeRegister) {
                try {
                    transport.register(pairing) {
                        synchronized(lock) {
                            !isStale(taskEpoch) &&
                                !(watcherConnected &&
                                    lastWatcherHost != host)
                        }
                    }
                } catch (e: PhoneKeyRelay.FetchException) {
                    if (e.httpCode == -1) return // cancelled
                    registerError = e.message ?: "register failed"
                } catch (e: Exception) {
                    registerError = e.javaClass.simpleName
                }
            }
        }
        synchronized(lock) {
        // User did something mid-flight: Param Connect off / stopped /
        // a different watcher host proved itself — drop state
        // commit. A plain disconnect keeps the pairing (it is
        // still this comma's key, relay needs it exactly then).
        if (isStale(taskEpoch)) return
        if (watcherConnected && lastWatcherHost != host) return
        if (pairing == null) {
            pairingFailed("unrecognized pairing-key payload")
            return
        }
        if (!stored) {
            pairingFailed("pairing could not be stored")
            return
        }
        if (registerError != null) {
            // Pairing is stored (relay can still register
            // lazily), but do not mark this host paired: a
            // later connected event retries registration after
            // backoff instead of silently never registering.
            pairingFailed(
                "bogala.in registration failed ($registerError)"
            )
            return
        }
        pairedHost = host
        // A fresh pairing must not wait out a rate-limit stamp
        // left by a pre-pairing wake.
        lastPhoneAttemptMs = Long.MIN_VALUE / 2
        pairingFailureStreak = 0
        nextPairingAttemptMs = Long.MIN_VALUE / 2
        authRejectedDongle = null
        journalOnce(
            "paired:$host",
            "phone key relay: pairing " +
                (if (previous == pairing) "verified" else "stored") +
                " from watcher 8080 and registered with " +
                "bogala.in (secret encrypted, never logged)"
        )
        }
    }

    private fun backoffMs(streak: Int): Long = minOf(
        BACKOFF_BASE_MS shl minOf(streak - 1, 4).coerceAtLeast(0),
        BACKOFF_CAP_MS
    )

    private fun pairingFailed(reason: String) {
        pairingFailureStreak++
        val backoffMs = backoffMs(pairingFailureStreak)
        nextPairingAttemptMs = nowMs() + backoffMs
        journalOnce(
            "pairing-failed:$reason",
            "phone key relay: pairing-key fetch failed ($reason); " +
                "retry on a later watcher-connected event"
        )
    }

    private fun runPhoneStatus(reason: String, taskEpoch: Int) {
        val pairing = store.pairing()
        if (pairing == null) {
            synchronized(lock) { journalOnce(
                "no-pairing",
                "phone key relay: no stored pairing yet " +
                    "(connect to the comma watcher once with " +
                    "Param Connect on); no cloud fetch"
            ) }
            return
        }
        if (synchronized(lock) {
                authRejectedDongle == pairing.dongleId
            }) return
        val body = try {
            transport.fetchPhoneStatus(pairing) {
                synchronized(lock) {
                    !isStale(taskEpoch) && !watcherConnected
                }
            }
        } catch (e: PhoneKeyRelay.FetchException) {
            if (e.httpCode == -1) return // cancelled gate
            synchronized(lock) {
                if (!isStale(taskEpoch) && !watcherConnected) {
                    phoneFailed(e, pairing)
                }
            }
            return
        } catch (e: Exception) {
            synchronized(lock) {
                if (!isStale(taskEpoch) && !watcherConnected) {
                    phoneFailed(
                        PhoneKeyRelay.FetchException(e.javaClass.simpleName),
                        pairing
                    )
                }
            }
            return
        }
        // Commit atomically: reconnect/stop/toggle events take
        // the same lock, so a relay result can never overwrite
        // live 8080 state applied after the stale check.
        synchronized(lock) {
        if (isStale(taskEpoch)) return
        if (watcherConnected) {
            journalOnce(
                "relay-dropped-reconnected",
                "phone key relay: dropped relay status, " +
                    "watcher reconnected mid-fetch (8080 wins)"
            )
            return
        }
        val statusJson =
            PhoneKeyRelay.unwrapStatus(body, pairing.dongleId)
        if (statusJson == null &&
            PhoneKeyRelay.isEmptyStatus(body, pairing.dongleId)
        ) {
            phoneFailureStreak = 0
            nextPhoneAttemptMs = Long.MIN_VALUE / 2
            // Snapshot semantics: no reading = unknown, clear
            // any previously applied relay state.
            applyStatus("{}")
            journalOnce(
                "relay-empty",
                "phone key relay: bogala.in has no reading " +
                    "for this dongle yet; status unknown"
            )
            return
        }
        if (statusJson == null) {
            phoneFailed(
                PhoneKeyRelay.FetchException(
                    "no watcher fields / dongle mismatch"
                ),
                pairing
            )
            return
        }
        phoneFailureStreak = 0
        nextPhoneAttemptMs = Long.MIN_VALUE / 2
        applyStatus(statusJson)
        journalOnce(
            "relay-ok",
            "phone key relay: car status applied from " +
                "bogala.in phone-status ($reason)"
        )
        }
    }

    private fun phoneFailed(
        e: PhoneKeyRelay.FetchException,
        pairing: PhoneKeyRelay.Pairing
    ) {
        if (e.httpCode == 401) {
            // Wrong/unknown secret: retrying cannot help until
            // the key is re-fetched on the LAN.
            authRejectedDongle = pairing.dongleId
            // Force re-pairing on the next watcher connection
            // even at the same IP (secret rotated/revoked).
            pairedHost = null
            pairingFailureStreak = 0
            nextPairingAttemptMs = Long.MIN_VALUE / 2
            journalOnce(
                "relay-auth",
                "phone key relay: bogala.in rejected the stored " +
                    "pairing/JWT (HTTP 401); will re-pair on next " +
                    "watcher connection, no retry loop"
            )
            return
        }
        // 403 = device pending/rejected, 429 = rate-limited:
        // approval can land while the phone is away, so these
        // back off and retry on a later wake event.
        phoneFailureStreak++
        val backoffMs = backoffMs(phoneFailureStreak)
        nextPhoneAttemptMs = nowMs() + backoffMs
        journalOnce(
            "relay-failed:${e.message}",
            "phone key relay: phone-status fetch failed " +
                "(${e.message}); status stays honestly stale, " +
                "retry on a later wake/disconnect event"
        )
    }

    private fun journalOnce(key: String, line: String) {
        if (key == lastJournalKey) return
        lastJournalKey = key
        journal(line)
    }

    companion object {
        /** Wake-spam guard between phone-status attempts. */
        const val MIN_PHONE_INTERVAL_MS = 15_000L
        private const val BACKOFF_BASE_MS = 60_000L
        private const val BACKOFF_CAP_MS = 900_000L
    }
}
