package com.parampilot.auto

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Transport layer for Param Connect: fetch + auth only.
 * Implementations return raw bodies and throw
 * [PhoneKeyRelay.FetchException] (HTTP code only) on failure;
 * they never apply watcher state, never journal, and never
 * decide *when* a fetch happens — that is the business layer
 * ([PhoneKeyRelayClient]).
 */
interface PhoneKeyRelayTransport {
    /** GET the pairing key from a proven watcher LAN host. */
    fun fetchPairingKey(host: String, bearer: String?): String

    /**
     * Ensure this pairing is registered with bogala.in
     * (POST /api/mycar/register, secret in the POST body only).
     * No-op (no traffic) when already registered.
     */
    fun register(
        pairing: PhoneKeyRelay.Pairing,
        shouldContinue: () -> Boolean = { true }
    )

    /**
     * GET phone-status with a Bearer JWT, acquiring/refreshing
     * the JWT first when missing, near expiry, or rejected
     * (401: one refresh + one retry). The secret is used only
     * in register/token POST bodies, never as a header.
     */
    fun fetchPhoneStatus(
        pairing: PhoneKeyRelay.Pairing,
        shouldContinue: () -> Boolean = { true }
    ): String
}

/**
 * HTTP transport for Param Connect. All credentialed requests
 * go to fixed URLs (watcher LAN host validated by the business
 * layer, bogala.in HTTPS constants), refuse redirects, bound
 * response size, and time out — a hung endpoint can never wedge
 * the single-flight business layer for long.
 *
 * Auth state (registration marker + cached JWT) lives in
 * [store] (Keystore-encrypted). Methods are synchronized so
 * concurrent callers share one token acquisition instead of
 * racing register/token POSTs; callers are always background
 * tasks, never the UI thread.
 */
class ParamConnectHttpTransport(
    private val store: PhoneKeyRelayPairingStore,
    private val wallNowMs: () -> Long =
        { System.currentTimeMillis() },
    private val http: HttpExecutor = HttpUrlConnectionExecutor
) : PhoneKeyRelayTransport {

    /** One HTTP request. Redacted: headers may carry a Bearer
     *  JWT and the body may carry the secret. */
    class Request(
        val method: String,
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val body: String? = null,
        val timeoutMs: Int,
        val maxResponseBytes: Int,
        val who: String
    ) {
        override fun toString(): String =
            "Request($method $who, redacted)"
    }

    class Response(val code: Int, val body: String) {
        override fun toString(): String =
            "Response(HTTP $code, redacted)"
    }

    /** HTTP seam (fakeable in tests; no network in unit tests). */
    fun interface HttpExecutor {
        fun execute(request: Request): Response
    }

    override fun fetchPairingKey(
        host: String,
        bearer: String?
    ): String {
        // Defense in depth (business layer already gates this):
        // the watcher bearer only ever goes to a private LAN
        // host, never a public address/hostname.
        val privateHost = WatcherSpeedLimit.privateHostOf(host)
            ?: throw PhoneKeyRelay.FetchException(
                "watcher host is not a private LAN address"
            )
        // Header-safe only: a malformed bearer is dropped,
        // never sent (CRLF = header injection).
        val token = bearer?.trim()?.takeIf {
            it.isNotEmpty() && it.length <= 8192 &&
                it.all { c -> c in '!'..'~' }
        }
        val response = http.execute(
            Request(
                method = "GET",
                url = PhoneKeyRelay.pairingUrlFor(privateHost),
                headers = if (token != null) {
                    mapOf("Authorization" to "Bearer $token")
                } else {
                    emptyMap()
                },
                timeoutMs = PAIRING_TIMEOUT_MS,
                maxResponseBytes = MAX_PAIRING_BYTES,
                who = "watcher"
            )
        )
        return bodyOrThrow(response, "watcher")
    }

    @Synchronized
    override fun register(
        pairing: PhoneKeyRelay.Pairing,
        shouldContinue: () -> Boolean
    ) {
        registerLocked(pairing, force = false, shouldContinue)
    }

    @Synchronized
    override fun fetchPhoneStatus(
        pairing: PhoneKeyRelay.Pairing,
        shouldContinue: () -> Boolean
    ): String {
        val jwt = ensureTokenLocked(
            pairing, forceRefresh = false, shouldContinue
        )
        try {
            return getPhoneStatusLocked(jwt, shouldContinue)
        } catch (e: PhoneKeyRelay.FetchException) {
            if (e.httpCode != 401) throw e
            // JWT rejected (expired/revoked/clock skew): drop it,
            // mint a fresh one, retry the GET exactly once. A
            // second 401 propagates to the business layer, which
            // stops retrying until re-pairing.
            store.clearToken()
            val fresh = ensureTokenLocked(
                pairing, forceRefresh = true, shouldContinue
            )
            return try {
                getPhoneStatusLocked(fresh, shouldContinue)
            } catch (retry: PhoneKeyRelay.FetchException) {
                // Known-rejected JWT must not stay cached
                // across a restart.
                if (retry.httpCode == 401) store.clearToken()
                throw retry
            }
        }
    }

    private fun getPhoneStatusLocked(
        jwt: String,
        shouldContinue: () -> Boolean
    ): String {
        checkContinue(shouldContinue)
        val response = http.execute(
            Request(
                method = "GET",
                url = PhoneKeyRelay.PHONE_STATUS_URL,
                // Bearer JWT only — no dongle/secret headers.
                headers = mapOf(
                    "Authorization" to "Bearer $jwt"
                ),
                timeoutMs = PHONE_TIMEOUT_MS,
                maxResponseBytes = MAX_STATUS_BYTES,
                who = "bogala.in"
            )
        )
        return bodyOrThrow(response, "bogala.in")
    }

    /**
     * A usable JWT for [pairing]: the Keystore-cached one while
     * it is comfortably inside its TTL, otherwise a fresh one
     * from POST /api/mycar/token (registering first when this
     * pairing has never registered, e.g. a pairing stored by a
     * pre-JWT build). If the token endpoint says the
     * registration is unknown (401/404) for an already-
     * registered pairing, re-register once and retry once —
     * server-side state loss must not permanently break relay.
     * 403 (pending/rejected device) is not retried here; the
     * business layer backs off and retries on a later event.
     */
    private fun ensureTokenLocked(
        pairing: PhoneKeyRelay.Pairing,
        forceRefresh: Boolean,
        shouldContinue: () -> Boolean
    ): String {
        if (!forceRefresh) {
            val cached = store.cachedToken(pairing)
            if (cached != null &&
                wallNowMs() < cached.refreshAtWallMs
            ) {
                return cached.value
            }
        }
        val wasRegistered = store.isRegistered(pairing)
        if (!wasRegistered) {
            registerLocked(pairing, force = false, shouldContinue)
        }
        return try {
            requestTokenLocked(pairing, shouldContinue)
        } catch (e: PhoneKeyRelay.FetchException) {
            if (!wasRegistered ||
                (e.httpCode != 401 && e.httpCode != 404)
            ) {
                throw e
            }
            registerLocked(pairing, force = true, shouldContinue)
            requestTokenLocked(pairing, shouldContinue)
        }
    }

    private fun registerLocked(
        pairing: PhoneKeyRelay.Pairing,
        force: Boolean,
        shouldContinue: () -> Boolean
    ) {
        if (!force && store.isRegistered(pairing)) return
        checkContinue(shouldContinue)
        val response = http.execute(
            Request(
                method = "POST",
                url = PhoneKeyRelay.REGISTER_URL,
                body = registerBody(pairing),
                timeoutMs = PHONE_TIMEOUT_MS,
                maxResponseBytes = MAX_AUTH_BYTES,
                who = "bogala.in"
            )
        )
        // 409 = already registered (idempotent re-register).
        if (response.code !in REGISTER_OK_CODES) {
            throw PhoneKeyRelay.FetchException(
                "HTTP ${response.code} from bogala.in register",
                response.code
            )
        }
        if (!store.markRegistered(pairing)) {
            throw PhoneKeyRelay.FetchException(
                "registration could not be stored"
            )
        }
    }

    private fun requestTokenLocked(
        pairing: PhoneKeyRelay.Pairing,
        shouldContinue: () -> Boolean
    ): String {
        checkContinue(shouldContinue)
        val response = http.execute(
            Request(
                method = "POST",
                url = PhoneKeyRelay.TOKEN_URL,
                body = tokenBody(pairing),
                timeoutMs = PHONE_TIMEOUT_MS,
                maxResponseBytes = MAX_AUTH_BYTES,
                who = "bogala.in"
            )
        )
        val body = bodyOrThrow(response, "bogala.in token")
        val token = parseAccessToken(body)
            ?: throw PhoneKeyRelay.FetchException(
                "unrecognized token payload from bogala.in"
            )
        // Cache only with a sane TTL; a token with no/short TTL
        // is used once and re-minted on the next fetch event.
        // A failed cache save still returns the token (delay
        // only, never a failed relay).
        val refreshAt = refreshAtWallMs(
            wallNowMs(), token.expiresInSeconds
        )
        if (refreshAt != null) {
            store.saveToken(pairing, token, refreshAt)
        } else {
            store.clearToken()
        }
        return token.value
    }

    /** Toggle OFF / stop mid-chain: abort before the next
     *  request so no secret/JWT leaves after the user opted
     *  out. httpCode -1 = cancelled, business layer drops it
     *  via its stale guard. */
    private fun checkContinue(shouldContinue: () -> Boolean) {
        if (!shouldContinue()) {
            throw PhoneKeyRelay.FetchException(
                "cancelled (param connect off)", -1
            )
        }
    }

    private fun bodyOrThrow(
        response: Response,
        who: String
    ): String {
        if (response.code !in 200..299) {
            throw PhoneKeyRelay.FetchException(
                "HTTP ${response.code} from $who",
                response.code
            )
        }
        return response.body
    }

    companion object {
        private const val PAIRING_TIMEOUT_MS = 1_500
        private const val PHONE_TIMEOUT_MS = 5_000
        private const val MAX_PAIRING_BYTES = 16 * 1024
        private const val MAX_AUTH_BYTES = 16 * 1024
        private const val MAX_STATUS_BYTES = 256 * 1024
        private val REGISTER_OK_CODES =
            setOf(200, 201, 202, 204, 409)

        /** Refresh this long before expiry at most... */
        private const val MAX_REFRESH_MARGIN_MS = 60_000L

        /** ...and never cache longer than this, whatever TTL
         *  the server claims (401 refresh is the backstop). */
        private const val MAX_CACHE_TTL_SECONDS = 7L * 86_400L

        /** POST body only — the secret never rides a header. */
        fun registerBody(
            pairing: PhoneKeyRelay.Pairing
        ): String = JSONObject()
            .put("dongle_id", pairing.dongleId)
            .put("watcher_secret", pairing.secret)
            .toString()

        /** POST body only, read scope — least privilege. */
        fun tokenBody(
            pairing: PhoneKeyRelay.Pairing
        ): String = JSONObject()
            .put("dongle_id", pairing.dongleId)
            .put("watcher_secret", pairing.secret)
            .put("scope", PhoneKeyRelay.TOKEN_SCOPE_READ)
            .toString()

        /**
         * Parse {access_token, expires_in}. Strict types: a
         * non-string token or a token failing
         * [PhoneKeyRelay.sanitizeAccessToken] is refused;
         * expires_in may be a JSON number or numeric string,
         * missing/invalid means "do not cache" (0), never a
         * guessed TTL.
         */
        fun parseAccessToken(
            body: String
        ): PhoneKeyRelay.AccessToken? {
            val root = try {
                JSONObject(body)
            } catch (_: Exception) {
                return null
            }
            val raw = root.opt("access_token") as? String
                ?: return null
            val value = PhoneKeyRelay.sanitizeAccessToken(raw)
                ?: return null
            val expires = when (val v = root.opt("expires_in")) {
                is Double -> if (v.isFinite()) v.toLong() else 0L
                is Float -> if (v.isFinite()) v.toLong() else 0L
                is Number -> v.toLong()
                is String -> v.trim().toLongOrNull() ?: 0L
                else -> 0L
            }
            return PhoneKeyRelay.AccessToken(value, expires)
        }

        /**
         * Wall-clock refresh deadline for a token minted at
         * [nowWallMs] with server TTL [expiresInSeconds]:
         * expiry minus min(60s, 10% of TTL), so short TTLs are
         * still cached briefly and long TTLs refresh a minute
         * early. Null = do not cache (TTL <= 0). Overflow-safe:
         * TTL is clamped before any multiplication.
         */
        fun refreshAtWallMs(
            nowWallMs: Long,
            expiresInSeconds: Long
        ): Long? {
            if (expiresInSeconds <= 0L) return null
            val ttlSeconds = minOf(
                expiresInSeconds, MAX_CACHE_TTL_SECONDS
            )
            val ttlMs = ttlSeconds * 1_000L
            val marginMs = minOf(
                MAX_REFRESH_MARGIN_MS, ttlMs / 10L
            )
            return nowWallMs + ttlMs - marginMs
        }
    }
}

/**
 * Production [ParamConnectHttpTransport.HttpExecutor]:
 * HttpURLConnection, redirects refused (credentials only ever
 * reach the fixed origin), bounded response reads, error
 * bodies drained-and-discarded (never returned, never logged —
 * they could echo request data).
 */
object HttpUrlConnectionExecutor :
    ParamConnectHttpTransport.HttpExecutor {

    override fun execute(
        request: ParamConnectHttpTransport.Request
    ): ParamConnectHttpTransport.Response {
        // Defense in depth: credentials only to fixed HTTPS
        // (bogala.in) or the validated private-LAN watcher.
        if (request.who != "watcher" &&
            !request.url.startsWith("https://")
        ) {
            throw PhoneKeyRelay.FetchException(
                "refusing non-HTTPS credentialed request"
            )
        }
        val conn = try {
            // NO_PROXY: credentialed requests never ride a
            // system proxy (fixed HTTPS / private LAN only).
            URL(request.url).openConnection(
                java.net.Proxy.NO_PROXY
            ) as HttpURLConnection
        } catch (e: Exception) {
            throw PhoneKeyRelay.FetchException(
                "${e.javaClass.simpleName} reaching " +
                    request.who
            )
        }
        try {
            conn.requestMethod = request.method
            conn.connectTimeout = request.timeoutMs
            conn.readTimeout = request.timeoutMs
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            for ((name, value) in request.headers) {
                conn.setRequestProperty(name, value)
            }
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "ParamAuto")
            val body = request.body
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                try {
                    conn.doOutput = true
                    conn.setRequestProperty(
                        "Content-Type",
                        "application/json; charset=utf-8"
                    )
                    conn.setFixedLengthStreamingMode(bytes.size)
                    conn.outputStream.use { it.write(bytes) }
                } catch (e: Exception) {
                    // Typed failure, code/name only: a raw IO
                    // exception message could carry the URL.
                    throw PhoneKeyRelay.FetchException(
                        "${e.javaClass.simpleName} reaching " +
                            request.who
                    )
                } finally {
                    // Best-effort wipe of our copy; the String
                    // itself is the caller's and cannot be wiped.
                    bytes.fill(0)
                }
            }
            val code = try {
                conn.responseCode
            } catch (e: Exception) {
                throw PhoneKeyRelay.FetchException(
                    "${e.javaClass.simpleName} reaching " +
                        request.who
                )
            }
            // >= 400 (incl. 409) throws on inputStream; the
            // body is on errorStream and is discarded unread
            // beyond a bounded drain.
            val text = if (code in 200..299) {
                try {
                    BoundedIo.readText(
                        conn.inputStream,
                        request.maxResponseBytes
                    )
                } catch (e: Exception) {
                    throw PhoneKeyRelay.FetchException(
                        "${e.javaClass.simpleName} reading " +
                            request.who
                    )
                }
            } else {
                try {
                    conn.errorStream?.let {
                        BoundedIo.readTextPrefix(it)
                    }
                } catch (_: Exception) {
                }
                ""
            }
            return ParamConnectHttpTransport.Response(code, text)
        } finally {
            conn.disconnect()
        }
    }
}
