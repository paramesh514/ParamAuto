package com.parampilot.auto

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Stock openpilot/sunnypilot Navigation-alpha destination client
 * (Param, 2026-12-25).
 *
 * Wire contract (athena JSON-RPC): POST https://athena.comma.ai/<dongle_id>
 * with `Authorization: JWT <token>` and a JSON-RPC 2.0 body.
 * setNavDestination takes ONLY latitude/longitude — the device
 * dispatcher rejects extra params. clearNavDestination takes none.
 * The JWT is never logged; journal lines carry the dongle suffix only.
 */
class AthenaNavClient(
    private val transport: Transport = HttpTransport,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    fun interface Transport {
        /** Blocking POST. Throws IOException when offline/unreachable. */
        fun post(url: String, authorization: String, body: String): Response
    }

    data class Response(val httpCode: Int, val body: String)

    data class Result(
        val ok: Boolean,
        val method: String,
        val httpCode: Int?,
        /** Short, toast-safe. */
        val userMessage: String,
        val latencyMs: Long,
        /** Full guidance for Settings status; defaults to short. */
        val detail: String = userMessage,
        val methodNotFound: Boolean = false,
        /** getMessage cereal payload (result envelope), else null. */
        val payload: JSONObject? = null,
        /** JSON-RPC error message (http 200 can still carry
         *  one); journaled sanitized so "poll failed http=200"
         *  is never a mystery again (live 125). */
        val rpcMessage: String? = null,
        /** getMessage only: comma answered, service is not
         *  publishing (athenad TimeoutError, e.g. navd off
         *  while parked). Contact is fresh; payload is empty
         *  WAITING, not a poll failure / backoff. */
        val serviceNotPublishing: Boolean = false,
        /** Official navigation API: destination saved in comma
         *  DB, retrieved on boot (comma offline at send). */
        val savedNext: Boolean = false
    ) {
        /** Printable-ASCII, length-capped rpcMessage for
         *  journals; the one sanitizer every caller uses. */
        fun sanitizedRpcMessage(): String? =
            rpcMessage?.filter { it.code in 32..126 }
                ?.take(80)?.ifBlank { null }

        fun journalLine(dongleId: String): String =
            "athena $method dongle=…${dongleId.takeLast(4)} " +
                "result=${if (ok) "ok" else "fail"} http=${httpCode ?: "-"} " +
                "latencyMs=$latencyMs" +
                (if (savedNext) " saved_next=true" else "") +
                (sanitizedRpcMessage()?.let { " rpc=$it" } ?: "")
    }

    fun setDestination(
        dongleId: String, jwt: String, latitude: Double, longitude: Double
    ): Result {
        if (!validCoordinates(latitude, longitude)) {
            return failure(METHOD_SET, null, 0,
                "Destination has no valid coordinates to send")
        }
        val params = JSONObject()
            .put("latitude", latitude)
            .put("longitude", longitude)
        return call(dongleId, jwt, METHOD_SET, params)
    }

    fun clearDestination(dongleId: String, jwt: String): Result =
        call(dongleId, jwt, METHOD_CLEAR, JSONObject())

    /**
     * Latest cereal message via athena getMessage(service,
     * timeout) — comma -> ParamAuto sync (navInstruction /
     * navRoute / deviceState). Result payload is the cereal
     * envelope {"valid":…, "<service>": {…}}. A timeout on the
     * device (service not publishing, e.g. navd offroad) is a
     * normal empty answer, not a send failure.
     */
    fun getMessage(
        dongleId: String, jwt: String, service: String, timeoutMs: Int
    ): Result = call(
        dongleId, jwt, METHOD_GET_MESSAGE,
        JSONObject().put("service", service).put("timeout", timeoutMs)
    )

    /**
     * Optional fork-only token push (cristianku nav-alpha /
     * sunny-nav-alpha). Stock openpilot/sunnypilot have NO external
     * token-receive API — method-not-found is expected there and
     * must degrade gracefully, never block the destination send.
     * Param name follows the fork's documented method; unverified
     * against a live fork build.
     */
    fun setMapboxToken(dongleId: String, jwt: String, token: String): Result {
        if (!token.trim().startsWith("pk.")) {
            return failure(METHOD_MAPBOX, null, 0,
                "Mapbox token should be a public pk.… token")
        }
        return call(dongleId, jwt, METHOD_MAPBOX,
            JSONObject().put("token", token.trim()))
    }

    private fun call(
        dongleId: String, jwt: String, method: String, params: JSONObject
    ): Result {
        val dongle = dongleId.trim()
        if (!validDongleId(dongle)) {
            return failure(method, null, 0,
                "Dongle ID looks wrong — check Settings → Connectivity → Comma Connect")
        }
        if (jwt.trim().any { it.code !in 0x21..0x7E }) {
            return failure(method, null, 0,
                "Comma JWT has spaces/line breaks — paste it again as one line")
        }
        if (jwt.isBlank()) {
            return failure(method, null, 0,
                "Comma JWT not set — paste one from jwt.comma.ai in " +
                    "Settings → Connectivity → Comma Connect")
        }
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", method)
            .put("params", params)
            .toString()
        val started = clockMs()
        val response = try {
            transport.post("$ATHENA_HOST/$dongle", "JWT ${jwt.trim()}", body)
        } catch (e: IOException) {
            return failure(method, null, clockMs() - started,
                "Comma unreachable over athena (offline?) — destination not sent")
        } catch (e: Exception) {
            return failure(method, null, clockMs() - started,
                "Athena send failed: ${e.javaClass.simpleName}")
        }
        val latency = clockMs() - started
        val result = interpret(method, response, latency)
        if (result.ok) NavStateManager.noteAthenaContact()
        return result
    }

    private fun interpret(method: String, response: Response, latency: Long): Result {
        val code = response.httpCode
        if (code == 401 || code == 403) {
            return failure(method, code, latency,
                "Athena refused the JWT (HTTP $code) — paste a fresh token " +
                    "from jwt.comma.ai for the account this comma is paired to")
        }
        if (code == 404) {
            // Athena returns HTTP 404 for offline/asleep devices
            // even without "offline" in the body: treat as transient
            // so pollers keep retrying until the comma wakes.
            return failure(method, code, latency,
                "Comma is offline/asleep or unreachable via athena (HTTP 404) — " +
                    "will keep retrying; if it never connects, check dongle ID and pairing")
        }
        if (code !in 200..299) {
            return failure(method, code, latency,
                "Athena answered HTTP $code — destination not sent")
        }
        val json = try {
            JSONObject(response.body)
        } catch (e: Exception) {
            return failure(method, code, latency,
                "Athena answered something unreadable — destination unconfirmed")
        }
        if (json.has("error") && !json.isNull("error")) {
            val errorObj = json.optJSONObject("error")
            val rpcCode = errorObj?.optInt("code", 0) ?: 0
            val message = errorObj?.optString("message")
                ?.ifBlank { null }
                ?: json.optString("error").ifBlank { "unknown error" }
            // Exact athenad not-publishing signal only
            // (code -32000 + "TimeoutError", live 125): a
            // generic bridge/server timeout must stay a
            // failure, not fake fresh contact (review 4).
            if (method == METHOD_GET_MESSAGE &&
                rpcCode == -32000 &&
                message.trim().equals("TimeoutError", ignoreCase = true)
            ) {
                return Result(true, method, code,
                    "Comma online, service not publishing yet",
                    latency, rpcMessage = message,
                    serviceNotPublishing = true)
            }
            return failure(method, code, latency, when {
                rpcCode == -32601 && method == METHOD_MAPBOX ->
                    "This comma can't receive a Mapbox token (stock " +
                        "openpilot/sunnypilot have no token API). Guidance " +
                        "needs comma prime, a valid MAPBOX_TOKEN on the " +
                        "device, or a nav-alpha fork build."
                rpcCode == -32601 ->
                    "Comma doesn't know $method — update openpilot/" +
                        "sunnypilot and turn Navigation (alpha) On"
                message.contains("offline", ignoreCase = true) ||
                    message.contains("not online", ignoreCase = true) ->
                    "Comma is offline/asleep — destination not sent"
                else -> "Comma refused $method: $message"
            }, methodNotFound = rpcCode == -32601,
                rpcMessage = message)
        }
        if (method == METHOD_GET_MESSAGE) {
            return Result(true, method, code, "Comma state received",
                latency, payload = json.optJSONObject("result"))
        }
        // Fail closed: only an explicit success counts. Result may be
        // nested under "result" or be the body itself; device returns
        // {"success": 1} (boolean true tolerated).
        val result = json.optJSONObject("result") ?: json
        val rawSuccess = result.opt("success")
        val accepted = rawSuccess == true ||
            (rawSuccess as? Number)?.toInt() == 1
        if (!accepted) {
            val why = result.optString("error").ifBlank { "not accepted" }
            val noun = when (method) {
                METHOD_SET -> "destination"
                METHOD_CLEAR -> "clear"
                else -> "Mapbox token"
            }
            return failure(method, code, latency,
                "Comma did not accept the $noun: $why")
        }
        return Result(true, method, code, successMessage(method), latency,
            detail = successDetail(method))
    }

    private fun successMessage(method: String): String = when (method) {
        METHOD_SET -> "Sent to comma — guidance starts while driving"
        METHOD_CLEAR -> "Comma destination cleared"
        else -> "Mapbox token sent to comma"
    }

    private fun successDetail(method: String): String =
        if (method == METHOD_SET) {
            "Destination sent to comma — that alone doesn't mean guidance " +
                "works. Guidance shows while driving with Navigation " +
                "(alpha) On; it clears when parked/offroad. No route on " +
                "the comma means its own routing failed: 403 = comma API " +
                "denied (no entitlement), 401 = its Mapbox token is " +
                "invalid/revoked, or it has no Mapbox token at all. " +
                "Stock navd reads only its own MAPBOX_TOKEN, not a " +
                "Galaxy/StarPilot token."
        } else successMessage(method)

    private fun failure(
        method: String, httpCode: Int?, latency: Long, message: String,
        methodNotFound: Boolean = false,
        rpcMessage: String? = null
    ) = Result(false, method, httpCode, message, latency,
        methodNotFound = methodNotFound,
        rpcMessage = rpcMessage)

    companion object {
        const val ATHENA_HOST = "https://athena.comma.ai"
        const val METHOD_SET = "setNavDestination"
        const val METHOD_CLEAR = "clearNavDestination"
        const val METHOD_MAPBOX = "setMapboxToken"
        const val METHOD_GET_MESSAGE = "getMessage"

        fun validCoordinates(latitude: Double, longitude: Double): Boolean =
            latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
                !(latitude == 0.0 && longitude == 0.0)

        /** Dongle IDs are short alphanumeric; reject anything that
         *  could break out of the URL path. */
        fun validDongleId(dongleId: String): Boolean =
            dongleId.length in 8..32 &&
                dongleId.all {
                    it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z'
                }

        object HttpTransport : Transport {
            override fun post(
                url: String, authorization: String, body: String
            ): Response {
                val conn = URL(url).openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 20_000
                    conn.doOutput = true
                    conn.instanceFollowRedirects = false
                    conn.setRequestProperty("Authorization", authorization)
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream
                        else conn.errorStream
                    val text = stream?.bufferedReader(Charsets.UTF_8)
                        ?.use { reader ->
                            val sb = StringBuilder(256)
                            val buf = CharArray(8192)
                            val cap = if (body.contains(METHOD_GET_MESSAGE)) 524288 else 8192
                            while (sb.length < cap) {
                                val n = reader.read(
                                    buf, 0,
                                    minOf(buf.size, cap - sb.length)
                                )
                                if (n <= 0) break
                                sb.append(buf, 0, n)
                            }
                            sb.toString()
                        } ?: ""
                    return Response(code, text)
                } finally {
                    conn.disconnect()
                }
            }
        }
    }
}

/**
 * Shared phone/car athena send+clear: resolves the target, journals
 * (dongle suffix only, never the JWT), tracks the athena session so
 * cancel X clears the right place. Blocking — call off the UI thread.
 */
object AthenaNavSender {

    /** Serializes athena calls so rapid selections/cancel cannot
     *  land out of order on the comma. */
    private val lock = Any()

    /** Dongle ID that answered method-not-found for
     *  setMapboxToken; skip the doomed push until setup changes. */
    @Volatile private var mapboxUnsupportedFor: String? = null

    /** Setup changed: forget cached fork capability. */
    fun resetCapabilities() {
        synchronized(lock) { mapboxUnsupportedFor = null }
    }

    /** Athena activity gate for the current mode/software/engine. */
    fun gate(
        context: Context, explicitTest: Boolean = false,
        cloudFallback: Boolean = false
    ): ConnectivityModePolicy.AthenaGate {
        val store = AthenaNavStore.create(context)
        val mode = ConnectivityMode.parse(
            context.getSharedPreferences("comma_client", Context.MODE_PRIVATE)
                .getString(CommaClient.KEY_CONNECTION_MODE, null)
        )
        if (cloudFallback &&
            (mode == ConnectivityMode.GALAXY_CLOUD ||
                NavStateManager.activeTransport ==
                NavStateManager.TransportType.CLOUD) &&
            Onboarding.savedBranch(context) !=
            Onboarding.Branch.NO_COMMA
        ) {
            // Param 2026-12-27: after Galaxy Cloud, try Comma
            // Connect. Destination send only; Galaxy polling
            // ownership unchanged.
            return ConnectivityModePolicy.AthenaGate(
                true, "galaxy cloud fallback to comma connect"
            )
        }
        return ConnectivityModePolicy.athenaGate(
            mode = mode,
            branch = Onboarding.savedBranch(context),
            preference = store.preference(),
            galaxyFresh = NavStateManager.isConnected &&
                NavStateManager.activeTransport !=
                NavStateManager.TransportType.NONE,
            explicitTest = explicitTest
        )
    }

    fun resolution(context: Context): NavTargetPolicy.Resolution {
        val store = AthenaNavStore.create(context)
        val mode = ConnectivityMode.parse(
            context.getSharedPreferences("comma_client", Context.MODE_PRIVATE)
                .getString(CommaClient.KEY_CONNECTION_MODE, null)
        )
        if (mode == ConnectivityMode.SUNNY_BLE) {
            return NavTargetPolicy.Resolution(
                null, SunnyBle.PAIRING_PENDING_REASON
            )
        }
        val gate = gate(context)
        if (!gate.allowed) {
            // Galaxy/Sunny/No-comma transport owns navigation;
            // a stale Stock preference/session must not route a
            // destination (or its error toast) through athena.
            // GALAXY here means the existing Galaxy/standalone/
            // phone-only flow (NavTargetPolicy semantics), not
            // a claim a Galaxy comma is present.
            return NavTargetPolicy.Resolution(
                NavTarget.GALAXY, "athena gated: ${gate.reason}"
            )
        }
        return ConnectivityModePolicy.resolveTarget(
            mode = mode,
            preference = store.preference(),
            galaxyFresh = NavStateManager.isConnected,
            athenaConfigured = store.isConfigured(),
            starPilotGalaxyPrimary =
                // Existing users predate branch saving: default
                // Star, only explicit non-StarPilot auto-athena.
                Onboarding.savedBranch(context).let {
                    it == null || it == Onboarding.Branch.STAR_PILOT
                }
        )
    }

    fun sessionActive(context: Context): Boolean =
        AthenaNavStore.create(context).sessionActive()

    /**
     * Star vs Stock engine choice on StarPilot (Param,
     * 2026-12-25). Persisted preference; manual Stock routes
     * athena send/cancel/sync even when Galaxy is fresh, manual
     * Star keeps athena polling off. Switching away from Stock
     * mid-trip clears the athena destination in background so
     * both engines never drive the same trip.
     */
    fun setEngine(context: Context, preference: NavTargetPreference) {
        val store = AthenaNavStore.create(context)
        val previous = store.preference()
        store.setPreference(preference)
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "nav engine choice=${preference.name} previous=${previous.name}"
        )
        if (preference != NavTargetPreference.ATHENA &&
            store.sessionActive()
        ) {
            val appContext = context.applicationContext
            Thread { clear(appContext) }.start()
        } else if (preference == NavTargetPreference.GALAXY) {
            AthenaNavSync.stop("Star engine chosen")
        }
    }

    /** A Galaxy/standalone trip supersedes any athena session so
     *  cancel X clears the right place. */
    fun clearSession(context: Context) {
        AthenaNavStore.create(context).setSessionActive(false)
        AthenaNavSync.stop("session superseded")
    }

    /**
     * Send [dest] (already collapsed to the final stop by caller
     * when multi-stop). Destination goes first; the optional
     * Mapbox token push is best-effort afterwards and never blocks
     * or fails the destination. [markSession] is false for the
     * Settings test send so it cannot poison a later cancel X.
     */
    fun send(
        context: Context, dest: NavDestination, markSession: Boolean = true,
        explicitTest: Boolean = false,
        cloudFallback: Boolean = false,
        isStale: () -> Boolean = { false }
    ): AthenaNavClient.Result {
        // A queued background clear (cancel X) must land before
        // this send, else it wipes the new destination.
        NavStateManager.awaitBackgroundCommaClear()
        return synchronized(lock) {
        if (isStale()) {
            return AthenaNavClient.Result(
                false, AthenaNavClient.METHOD_SET, null,
                "Destination superseded — not sent", 0
            )
        }
        val store = AthenaNavStore.create(context)
        val gate = gate(context, explicitTest = explicitTest, cloudFallback = cloudFallback)
        if (!gate.allowed) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "athena send blocked: ${gate.reason}"
            )
            return AthenaNavClient.Result(
                false, AthenaNavClient.METHOD_SET, null,
                "Comma Connect not active (${gate.reason}) — " +
                    "destination not sent via athena", 0
            )
        }
        val dongle = store.dongleId().orEmpty()
        val jwt = store.jwt().orEmpty()
        val client = AthenaNavClient()
        // Official navigation API (Param 2026-12-27): offline
        // comma -> saved in DB, retrieved on boot (saved_next).
        // Live data/guidance still needs comma online (athena
        // getMessage sync below).
        val api = CommaApiClient().setDestination(
            jwt, dongle, dest.name,
            dest.placeName.ifBlank { dest.name },
            dest.latitude, dest.longitude
        )
        val sent = when {
            api.ok && api.value?.success == true ->
                AthenaNavClient.Result(
                    true, AthenaNavClient.METHOD_SET, api.httpCode,
                    if (api.value.savedNext) {
                        "Destination saved — waiting for comma to boot"
                    } else {
                        "Sent to comma — guidance starts while driving"
                    },
                    api.latencyMs,
                    detail = if (api.value.savedNext) {
                        "Comma is offline: destination saved in " +
                            "comma connect and will be retrieved " +
                            "when the comma boots. Live data and " +
                            "guidance need the comma online."
                    } else {
                        "Destination sent via comma connect. " +
                            "Guidance shows while driving with " +
                            "Navigation (alpha) On."
                    },
                    savedNext = api.value.savedNext
                )
            api.ok -> AthenaNavClient.Result(
                false, AthenaNavClient.METHOD_SET, api.httpCode,
                "Comma connect did not accept the destination" +
                    (api.value?.error?.let { ": $it" } ?: ""),
                api.latencyMs
            )
            else -> AthenaNavClient.Result(
                false, AthenaNavClient.METHOD_SET, api.httpCode,
                api.userMessage, api.latencyMs
            )
        }
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV, sent.journalLine(dongle)
        )
        if (markSession && !isStale()) {
            if (sent.ok && !sent.savedNext) {
                NavStateManager.noteAthenaContact()
                store.setEverConnected()
            } else if (sent.savedNext) {
                // Offline but sticky: waiting-for-boot, never
                // not-connected, never phone route.
                NavStateManager.clearAthenaContact()
                CommaConnectOfflineData.fetchAsync(context)
            } else {
                NavStateManager.clearAthenaContact()
            }
        }
        if (!sent.ok && markSession) store.setSessionActive(false)
        if (sent.ok && markSession && !isStale()) {
            store.setSessionActive(true)
            store.setSavedNextPending(sent.savedNext)
            // Comma -> ParamAuto sync until arrival/cancel/offroad;
            // saved_next polls retry until comma boots.
            AthenaNavSync.start(context)
        } else if (sent.ok && markSession && isStale()) {
            // Cancelled/superseded while sending: undo. Saved
            // next is consumed via GET next (removes from DB);
            // live destination via athena clear.
            if (sent.savedNext) {
                CommaApiClient().nextDestination(jwt, dongle)
                store.setSavedNextPending(false)
            } else {
                client.clearDestination(dongle, jwt)
            }
            store.setSessionActive(false)
            return sent.copy(
                ok = false,
                userMessage = "Destination superseded — cleared"
            )
        }
        var result = sent
        val token = store.mapboxToken()
        if (sent.ok && !sent.savedNext && !isStale() && token != null &&
            mapboxUnsupportedFor != dongle
        ) {
            val tokenResult = client.setMapboxToken(dongle, jwt, token)
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV, tokenResult.journalLine(dongle)
            )
            if (!tokenResult.ok) {
                if (tokenResult.methodNotFound) {
                    mapboxUnsupportedFor = dongle
                }
                result = sent.copy(
                    detail = sent.detail + " " + tokenResult.userMessage
                )
            }
        }
        result
        }
    }

    /** Background clear for cancel X. Clears the session flag only
     *  on success so a failed clear can be retried by the next X. */
    fun clear(context: Context): AthenaNavClient.Result = synchronized(lock) {
        val gate = gate(context)
        if (!gate.allowed) {
            // Transport owns navigation: no athena HTTP/toast.
            // Session flag + comma destination preserved.
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "athena clear skipped: ${gate.reason}")
            return AthenaNavClient.Result(
                true, AthenaNavClient.METHOD_CLEAR, null,
                "Comma Connect not active — nothing cleared", 0)
        }
        AthenaNavSync.stop("local cancel")
        val store = AthenaNavStore.create(context)
        val dongle = store.dongleId().orEmpty()
        // Saved-next destination lives in comma DB: explicit
        // user cancel consumes it via GET next (removes it),
        // then athena clear for any live destination.
        var savedNextCleared = false
        if (store.savedNextPending()) {
            val next = CommaApiClient().nextDestination(
                store.jwt().orEmpty(), dongle
            )
            savedNextCleared = next.ok
            if (next.ok) store.setSavedNextPending(false)
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "comma connect saved_next cancel consumed=" +
                    savedNextCleared
            )
        }
        val athenaResult = AthenaNavClient().clearDestination(
            dongle, store.jwt().orEmpty()
        )
        val result = if (savedNextCleared && !athenaResult.ok &&
            athenaResult.httpCode == 404
        ) {
            // Comma offline: saved destination removed from DB,
            // nothing live to clear.
            athenaResult.copy(
                ok = true,
                userMessage = "Saved destination cleared"
            )
        } else athenaResult
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV, result.journalLine(dongle)
        )
        val permanent = !store.isConfigured() ||
            AthenaNavSyncPolicy.isPermanentError(
                result.httpCode, result.methodNotFound
            )
        if (result.ok || permanent) {
            // Permanent failure: don't wedge cancel X retrying
            // athena forever. Transient 404/network/5xx keeps session.
            store.setSessionActive(false)
        }
        // Bug 128: clear stopped sync; restart CC read-back
        // unless auth-fatal, else external dest invisible.
        val authFatal = result.httpCode == 401 || result.httpCode == 403
        if (authFatal) {
            NavStateManager.noteAthenaError(
                "permanent_http_${result.httpCode}")
            NavStateManager.clearAthenaContact()
            NavStateManager.notifyChanged()
        }
        if (!authFatal && NavStateManager.connectionMode ==
            CommaClient.MODE_COMMA_CONNECT) {
            AthenaNavSync.startIfCommaConnect(context)
        }
        // Permanent clear failure settles locally (no STUCK
        // retry that would fall through to Galaxy).
        if (!result.ok && permanent) result.copy(ok = true) else result
    }
}

/**
 * Comma Connect device discovery (Param, 2026-12-25): the
 * connect API device list, GET https://api.commadotai.com/v1/me/devices/
 * with `Authorization: JWT <token>` (same JWT as athena). Lets the
 * user pick their comma instead of typing a dongle ID; manual
 * entry stays as fallback. JWT never logged.
 */
class CommaConnectClient(
    private val get: GetTransport = HttpGetTransport
) {
    fun interface GetTransport {
        fun get(url: String, authorization: String): AthenaNavClient.Response
    }

    data class Device(
        val dongleId: String,
        val alias: String?,
        val online: Boolean?,
        val prime: Boolean?
    ) {
        val label: String
            get() = buildString {
                append(alias?.takeIf { it.isNotBlank() } ?: "comma")
                append(" (…").append(dongleId.takeLast(4)).append(")")
                online?.let { append(if (it) " · online" else " · offline") }
                if (prime == true) append(" · prime")
            }
    }

    data class DevicesResult(
        val ok: Boolean,
        val devices: List<Device>,
        val userMessage: String
    )

    fun listDevices(jwt: String): DevicesResult {
        val token = jwt.trim()
        if (token.isEmpty() || token.any { it.code !in 0x21..0x7E }) {
            return DevicesResult(false, emptyList(),
                "Paste a comma JWT first, then find devices")
        }
        val response = try {
            get.get(DEVICES_URL, "JWT $token")
        } catch (e: IOException) {
            return DevicesResult(false, emptyList(),
                "Comma connect unreachable (offline?) — dongle ID can " +
                    "still be typed manually")
        } catch (e: Exception) {
            return DevicesResult(false, emptyList(),
                "Device lookup failed: ${e.javaClass.simpleName}")
        }
        if (response.httpCode == 401 || response.httpCode == 403) {
            return DevicesResult(false, emptyList(),
                "Comma connect refused the JWT (HTTP " +
                    "${response.httpCode}) — paste a fresh token from " +
                    "jwt.comma.ai")
        }
        if (response.httpCode !in 200..299) {
            return DevicesResult(false, emptyList(),
                "Comma connect answered HTTP ${response.httpCode}")
        }
        val devices = parseDevices(response.body)
        return if (devices.isEmpty()) {
            DevicesResult(false, emptyList(),
                "No devices on this comma account — check the JWT " +
                    "account, or type the dongle ID manually")
        } else {
            DevicesResult(true, devices,
                "Found ${devices.size} device(s) on comma connect")
        }
    }

    companion object {
        const val DEVICES_URL = "https://api.commadotai.com/v1/me/devices/"

        /** Tolerant parse: bare array or {"devices": [...]}. */
        fun parseDevices(body: String): List<Device> {
            val array = try {
                org.json.JSONArray(body)
            } catch (_: Exception) {
                try {
                    JSONObject(body).optJSONArray("devices")
                } catch (_: Exception) {
                    null
                }
            } ?: return emptyList()
            val out = ArrayList<Device>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val dongle = obj.optString("dongle_id").trim()
                if (!AthenaNavClient.validDongleId(dongle)) continue
                out.add(
                    Device(
                        dongleId = dongle,
                        alias = if (obj.isNull("alias")) null else
                            obj.optString("alias").trim()
                                .ifEmpty { null }
                                .takeIf { it != "null" },
                        online = when {
                            obj.has("is_online") ->
                                obj.optBoolean("is_online")
                            obj.has("online") -> obj.optBoolean("online")
                            else -> null
                        },
                        prime = when {
                            obj.has("is_prime") -> obj.optBoolean("is_prime")
                            obj.has("prime") -> obj.optBoolean("prime")
                            else -> null
                        }
                    )
                )
            }
            return out.distinctBy { it.dongleId }
        }

        object HttpGetTransport : GetTransport {
            override fun get(
                url: String, authorization: String
            ): AthenaNavClient.Response {
                val conn = URL(url).openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 20_000
                    conn.instanceFollowRedirects = false
                    conn.setRequestProperty("Authorization", authorization)
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream
                        else conn.errorStream
                    val text = stream?.bufferedReader(Charsets.UTF_8)
                        ?.use { reader ->
                            val sb = StringBuilder()
                            val buf = CharArray(8192)
                            while (sb.length < 65_536) {
                                val n = reader.read(buf)
                                if (n <= 0) break
                                sb.append(buf, 0, n)
                            }
                            sb.toString()
                        } ?: ""
                    return AthenaNavClient.Response(code, text)
                } finally {
                    conn.disconnect()
                }
            }
        }
    }
}
