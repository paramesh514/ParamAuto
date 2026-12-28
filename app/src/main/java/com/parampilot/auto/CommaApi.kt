package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Typed client for the full documented comma API
 * (https://api.comma.ai/, Param 2026-12-27: "Implement calling
 * all the APIs in app").
 *
 * Every call journals method + path template + HTTP code +
 * latency only — never the JWT, emails, stripe tokens, pair
 * tokens, signed URLs, or coordinates. Destructive/payment
 * methods are plain client calls here; confirmation UI lives at
 * the call site and nothing in this file auto-calls them.
 * Device-private-key endpoints (pilotauth, upload_url(s)) take
 * an explicit device token argument so the user JWT can never be
 * sent to them by accident.
 */
class CommaApiClient(
    private val transport: Transport = HttpTransport,
    private val journal: (String) -> Unit = { line ->
        ConnectionJournal.record(ConnectionJournal.CAT_NAV, line)
    },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    fun interface Transport {
        /** Blocking request. Throws IOException when unreachable. */
        fun request(
            method: String, url: String, authorization: String?,
            body: String?, contentType: String?
        ): Response
    }

    data class Response(val httpCode: Int, val body: String)

    data class Result<T>(
        val ok: Boolean,
        val httpCode: Int?,
        val value: T?,
        val userMessage: String,
        val latencyMs: Long
    )

    // ---- typed models (tolerant: unknown fields ignored) ----

    data class Profile(
        val email: String?, val id: String?, val points: Long?,
        val regdate: Long?, val superuser: Boolean?,
        val username: String?
    )

    data class Device(
        val dongleId: String, val alias: String?,
        val athenaHost: String?, val deviceType: String?,
        val ignoreUploads: Boolean?, val isOwner: Boolean?,
        val isPaired: Boolean?, val lastAthenaPingSec: Long?,
        val lastGpsAccuracy: Double?, val lastGpsBearing: Double?,
        val lastGpsLat: Double?, val lastGpsLng: Double?,
        val lastGpsSpeed: Double?, val lastGpsTimeMs: Long?,
        val openpilotVersion: String?, val prime: Boolean?,
        val primeType: Int?, val serial: String?,
        val simId: String?, val trialClaimed: Boolean?
    ) {
        val label: String
            get() = buildString {
                append(alias?.takeIf { it.isNotBlank() } ?: "comma")
                append(" (…").append(dongleId.takeLast(4)).append(")")
                if (prime == true) append(" · prime")
            }
    }

    data class DeviceLocation(
        val dongleId: String?, val lat: Double?, val lng: Double?,
        val timeMs: Long?, val accuracy: Double?,
        val speed: Double?, val bearing: Double?
    )

    data class StatsPeriod(
        val distanceMiles: Double?, val minutes: Long?,
        val routes: Long?
    )

    data class DeviceStats(val all: StatsPeriod?, val week: StatsPeriod?)

    data class DeviceUser(val email: String, val permission: String?)

    data class Segment(
        val canonicalName: String?, val canonicalRouteName: String?,
        val number: Int?, val dongleId: String?,
        val startTimeUtcMillis: Long?, val endTimeUtcMillis: Long?,
        val startLat: Double?, val startLng: Double?,
        val endLat: Double?, val endLng: Double?,
        val lengthMiles: Double?, val version: String?,
        val gitBranch: String?, val gitCommit: String?,
        val gitRemote: String?, val gitDirty: Boolean?,
        val passive: Boolean?, val radar: Boolean?,
        val can: Boolean?, val hpgps: Boolean?,
        val procLog: Int?, val procCamera: Int?,
        val procDcamera: Int?, val deviceType: Int?,
        val createTimeSec: Long?,
        /** Signed derived-data base URL; never journaled. */
        val url: String?
    )

    data class RouteInfo(
        val fullname: String?, val dongleId: String?,
        val platform: String?, val version: String?,
        val gitBranch: String?, val gitCommit: String?,
        val gitRemote: String?, val gitDirty: Boolean?,
        val passive: Boolean?, val radar: Boolean?,
        val can: Boolean?, val hpgps: Boolean?,
        val startLat: Double?, val startLng: Double?,
        val endLat: Double?, val endLng: Double?,
        val lengthMiles: Double?, val createTimeSec: Long?,
        val maxLog: Int?, val procLog: Int?,
        val maxCamera: Int?, val procCamera: Int?,
        val maxDcamera: Int?, val deviceType: Int?,
        val userId: String?, val url: String?
    )

    data class RouteFiles(
        val cameras: List<String>, val dcameras: List<String>,
        val logs: List<String>, val qlogs: List<String>,
        val qcameras: List<String>
    )

    data class PilotAuth(val dongleId: String?, val accessToken: String?)

    data class Subscription(
        val amountCents: Long?, val isPrimeSim: Boolean?,
        val nextChargeAtSec: Long?, val simId: String?,
        val subscribedAtSec: Long?, val trialClaimEndSec: Long?,
        val trialClaimable: Boolean?, val trialEndSec: Long?,
        val userId: String?
    )

    data class PaymentSource(
        val brand: String?, val country: String?,
        val expMonth: Int?, val expYear: Int?,
        val last4: String?, val tokenizationMethod: String?
    )

    data class NavPlace(
        val id: Long?, val dongleId: String?,
        val placeName: String, val placeDetails: String,
        val latitude: Double, val longitude: Double,
        val saveType: String?, val label: String?,
        val modified: String?
    )

    data class SetDestinationResult(
        val success: Boolean, val savedNext: Boolean,
        val error: String?
    )

    data class Success(val success: Boolean, val error: String?)

    // ---- account / devices ----

    fun profile(jwt: String): Result<Profile> =
        call("GET", "/v1/me/", jwt) { parseProfile(JSONObject(it)) }

    fun myDevices(jwt: String): Result<List<Device>> =
        call("GET", "/v1/me/devices/", jwt) { parseDevices(it) }

    fun device(jwt: String, dongleId: String): Result<Device> =
        call("GET", "/v1.1/devices/${dongle(dongleId)}/", jwt) {
            parseDevice(JSONObject(it))
        }

    fun updateDeviceAlias(
        jwt: String, dongleId: String, alias: String
    ): Result<Device> = call(
        "PATCH", "/v1/devices/${dongle(dongleId)}/", jwt,
        JSONObject().put("alias", alias).toString()
    ) { parseDevice(JSONObject(it)) }

    fun deviceLocation(
        jwt: String, dongleId: String
    ): Result<DeviceLocation> = call(
        "GET", "/v1/devices/${dongle(dongleId)}/location", jwt
    ) { parseLocation(JSONObject(it)) }

    /** Pair a device to the authed account. [pairToken] is a JWT
     *  signed by the device private key; sent form-encoded. */
    fun pilotPair(jwt: String, pairToken: String): Result<Success> =
        call(
            "POST", "/v2/pilotpair/", jwt,
            "pair_token=" + enc(pairToken),
            contentType = "application/x-www-form-urlencoded"
        ) { parseSuccess(JSONObject(it), "first_pair") }

    /** Destructive: confirmation UI required at call site. */
    fun unpairDevice(jwt: String, dongleId: String): Result<Success> =
        call("POST", "/v1/devices/${dongle(dongleId)}/unpair", jwt, "{}") {
            parseSuccess(JSONObject(it))
        }

    fun addDeviceUser(
        jwt: String, dongleId: String, email: String
    ): Result<Success> = call(
        "POST", "/v1/devices/${dongle(dongleId)}/add_user", jwt,
        JSONObject().put("email", email.trim()).toString()
    ) { parseSuccess(JSONObject(it)) }

    /** Destructive: confirmation UI required at call site. */
    fun removeDeviceUser(
        jwt: String, dongleId: String, email: String
    ): Result<Success> = call(
        "POST", "/v1/devices/${dongle(dongleId)}/del_user", jwt,
        JSONObject().put("email", email.trim()).toString()
    ) { parseSuccess(JSONObject(it)) }

    fun deviceStats(jwt: String, dongleId: String): Result<DeviceStats> =
        call("GET", "/v1.1/devices/${dongle(dongleId)}/stats", jwt) {
            val o = JSONObject(it)
            DeviceStats(
                o.optJSONObject("all")?.let(::parseStatsPeriod),
                o.optJSONObject("week")?.let(::parseStatsPeriod)
            )
        }

    fun deviceUsers(
        jwt: String, dongleId: String
    ): Result<List<DeviceUser>> =
        call("GET", "/v1/devices/${dongle(dongleId)}/users", jwt) {
            parseArray(it) { o ->
                DeviceUser(
                    o.optStringOrNull("email") ?: "",
                    o.optStringOrNull("permission")
                )
            }
        }

    /** Signed URLs, valid ~1h. Never journaled. */
    fun bootlogs(jwt: String, dongleId: String): Result<List<String>> =
        call("GET", "/v1/devices/${dongle(dongleId)}/bootlogs", jwt) {
            parseStringArray(it)
        }

    fun crashlogs(jwt: String, dongleId: String): Result<List<String>> =
        call("GET", "/v1/devices/${dongle(dongleId)}/crashlogs", jwt) {
            parseStringArray(it)
        }

    fun athenaOfflineQueue(
        jwt: String, dongleId: String
    ): Result<List<JSONObject>> = call(
        "GET", "/v1/devices/${dongle(dongleId)}/athena_offline_queue",
        jwt
    ) { parseArray(it) { o -> o } }

    // ---- routes / segments / files / streams ----

    fun segments(
        jwt: String, dongleId: String, fromMs: Long, toMs: Long? = null
    ): Result<List<Segment>> {
        if (!(fromMs > 0 && (toMs == null ||
                (toMs > fromMs &&
                    toMs - fromMs <= 31L * 86_400_000L)))) {
            return Result(
                false, null, null,
                "Segments range must be positive and <= 31 days", 0
            )
        }
        val q = "?from=$fromMs" + (toMs?.let { "&to=$it" } ?: "")
        return call(
            "GET", "/v1/devices/${dongle(dongleId)}/segments$q", jwt
        ) { parseArray(it, ::parseSegment) }
    }

    fun route(jwt: String, routeName: String): Result<RouteInfo> =
        call("GET", "/v1/route/${enc(routeName)}/", jwt) {
            parseRoute(JSONObject(it))
        }

    fun routeSegments(
        jwt: String, routeName: String
    ): Result<List<Segment>> =
        call("GET", "/v1/route/${enc(routeName)}/segments", jwt) {
            parseArray(it, ::parseSegment)
        }

    /** Rate limited to 5/min by comma; callers must not poll. */
    fun routeFiles(jwt: String, routeName: String): Result<RouteFiles> =
        call("GET", "/v1/route/${enc(routeName)}/files", jwt) {
            val o = JSONObject(it)
            RouteFiles(
                stringList(o.optJSONArray("cameras")),
                stringList(o.optJSONArray("dcameras")),
                stringList(o.optJSONArray("logs")),
                stringList(o.optJSONArray("qlogs")),
                stringList(o.optJSONArray("qcameras"))
            )
        }

    // ---- openpilot device auth / uploads (device key only) ----

    /** Device registration. [registerToken] and the returned
     *  access token are secrets; never journaled. */
    fun pilotAuth(
        imei: String, serial: String, publicKey: String,
        registerToken: String
    ): Result<PilotAuth> {
        val q = "?imei=" + enc(imei) + "&serial=" + enc(serial) +
            "&public_key=" + enc(publicKey) +
            "&register_token=" + enc(registerToken)
        return call("POST", "/v2/pilotauth/$q", null, "") {
            val o = JSONObject(it)
            PilotAuth(
                o.optStringOrNull("dongle_id"),
                o.optStringOrNull("access_token")
            )
        }
    }

    /** [deviceJwt] must be signed with the device private key. */
    fun uploadUrl(
        deviceJwt: String, dongleId: String, path: String,
        expiryDays: Int = 1
    ): Result<String> {
        if (expiryDays !in 1..30) {
            return Result(
                false, null, null,
                "expiry_days must be 1..30", 0
            )
        }
        val q = "?path=" + enc(path) + "&expiry_days=" + expiryDays
        return call(
            "GET", "/v1.4/${dongle(dongleId)}/upload_url/$q", deviceJwt
        ) { JSONObject(it).optStringOrNull("url") ?: "" }
    }

    fun uploadUrls(
        deviceJwt: String, dongleId: String, paths: List<String>,
        expiryDays: Int = 1
    ): Result<List<String>> {
        if (expiryDays !in 1..30) {
            return Result(
                false, null, null,
                "expiry_days must be 1..30", 0
            )
        }
        val body = JSONObject()
            .put("paths", JSONArray(paths))
            .put("expiry_days", expiryDays).toString()
        return call(
            "POST", "/v1/${dongle(dongleId)}/upload_urls/",
            deviceJwt, body
        ) { parseArray(it) { o -> o.optStringOrNull("url") ?: "" } }
    }

    // ---- billing / prime (billing.comma.ai) ----

    fun subscription(
        jwt: String, dongleId: String
    ): Result<Subscription> = call(
        "GET",
        "/v1/prime/subscription?dongle_id=" + enc(dongle(dongleId)),
        jwt, base = BILLING_BASE
    ) { parseSubscription(JSONObject(it)) }

    /** Payment: confirmation UI + Stripe token only, never card. */
    fun activateSubscription(
        jwt: String, dongleId: String, simId: String?,
        stripeToken: String
    ): Result<Success> {
        if (!validStripeToken(stripeToken)) {
            return Result(
                false, null, null,
                "Stripe token required (tok_…/pm_…), " +
                    "never a card number", 0
            )
        }
        return call(
        "POST", "/v1/prime/pay", jwt,
        JSONObject()
            .put("dongle_id", dongle(dongleId))
            .put("sim_id", simId ?: JSONObject.NULL)
            .put("stripe_token", stripeToken.trim()).toString(),
        base = BILLING_BASE
        ) { parseSuccess(JSONObject(it)) }
    }

    fun paymentSource(jwt: String): Result<PaymentSource> = call(
        "GET", "/v1/prime/payment_source", jwt, base = BILLING_BASE
    ) { parsePaymentSource(JSONObject(it)) }

    /** Payment: confirmation UI + Stripe token only, never card. */
    fun setPaymentSource(
        jwt: String, stripeToken: String
    ): Result<PaymentSource> {
        if (!validStripeToken(stripeToken)) {
            return Result(
                false, null, null,
                "Stripe token required (tok_…/pm_…), " +
                    "never a card number", 0
            )
        }
        return call(
        "POST", "/v1/prime/payment_source", jwt,
        JSONObject().put("stripe_token", stripeToken.trim()).toString(),
        base = BILLING_BASE
        ) { parsePaymentSource(JSONObject(it)) }
    }

    /** Destructive: confirmation UI required at call site. */
    fun cancelSubscription(
        jwt: String, dongleId: String
    ): Result<Success> = call(
        "POST", "/v1/prime/cancel", jwt,
        JSONObject().put("dongle_id", dongle(dongleId)).toString(),
        base = BILLING_BASE
    ) { parseSuccess(JSONObject(it)) }

    // ---- navigation ----

    /**
     * Official destination send. Offline device: destination is
     * saved in comma's DB and retrieved on boot
     * ([SetDestinationResult.savedNext] true). Live guidance
     * still needs the comma online.
     */
    fun setDestination(
        jwt: String, dongleId: String, placeName: String,
        placeDetails: String, latitude: Double, longitude: Double
    ): Result<SetDestinationResult> {
        if (!AthenaNavClient.validCoordinates(latitude, longitude)) {
            return Result(
                false, null, null,
                "Destination has no valid coordinates to send", 0
            )
        }
        val body = JSONObject()
            .put("place_name", placeName)
            .put("place_details", placeDetails)
            .put("latitude", latitude)
            .put("longitude", longitude).toString()
        return call(
            "POST",
            "/v1/navigation/${dongle(dongleId)}/set_destination",
            jwt, body
        ) {
            val o = JSONObject(it)
            SetDestinationResult(
                success = truthy(o.opt("success")),
                savedNext = truthy(o.opt("saved_next")),
                error = o.optStringOrNull("error")
            )
        }
    }

    /** WARNING: removes the saved next destination from comma's
     *  DB. Only call when the user explicitly asks to inspect /
     *  clear it — never as a background poll. */
    fun nextDestination(
        jwt: String, dongleId: String
    ): Result<NavPlace?> = call(
        "GET", "/v1/navigation/${dongle(dongleId)}/next", jwt
    ) {
        if (it.trim() == "null" || it.isBlank()) null
        else parseNavPlace(JSONObject(it))
    }

    fun navLocations(
        jwt: String, dongleId: String
    ): Result<List<NavPlace>> = call(
        "GET", "/v1/navigation/${dongle(dongleId)}/locations", jwt
    ) { parseArray(it, ::parseNavPlace) }

    fun saveNavLocation(
        jwt: String, dongleId: String, place: NavPlace
    ): Result<Success> {
        if (!AthenaNavClient.validCoordinates(
                place.latitude, place.longitude
            )) {
            return Result(
                false, null, null,
                "Place has no valid coordinates", 0
            )
        }
        return call(
            "PUT", "/v1/navigation/${dongle(dongleId)}/locations",
            jwt, navPlaceJson(place).toString()
        ) { parseSuccess(JSONObject(it)) }
    }

    fun updateNavLocation(
        jwt: String, dongleId: String, id: Long,
        saveType: String?, label: String?
    ): Result<Success> = call(
        "PATCH", "/v1/navigation/${dongle(dongleId)}/locations", jwt,
        JSONObject().put("id", id)
            .put("save_type", saveType ?: JSONObject.NULL)
            .put("label", label ?: JSONObject.NULL).toString()
    ) { parseSuccess(JSONObject(it)) }

    /** Destructive: confirmation UI required at call site. */
    fun deleteNavLocation(
        jwt: String, dongleId: String, id: Long,
        saveType: String?, label: String?
    ): Result<Success> = call(
        "DELETE", "/v1/navigation/${dongle(dongleId)}/locations", jwt,
        JSONObject().put("id", id)
            .put("save_type", saveType ?: JSONObject.NULL)
            .put("label", label ?: JSONObject.NULL).toString()
    ) { parseSuccess(JSONObject(it)) }

    // ---- core ----

    private fun <T> call(
        method: String, path: String, jwt: String?,
        body: String? = null, base: String = API_BASE,
        contentType: String? = "application/json",
        parse: (String) -> T
    ): Result<T> {
        val template = pathTemplate(path)
        if (path.contains(INVALID_DONGLE) ||
            body?.contains(INVALID_DONGLE) == true) {
            journal("comma api $method $template result=fail " +
                "http=- reason=dongle-invalid")
            return Result(
                false, null, null,
                "Dongle ID invalid — check Settings → " +
                    "Connectivity → Comma Connect", 0
            )
        }
        if (jwt != null && !validJwt(jwt)) {
            journal("comma api $method $template result=fail http=- " +
                "reason=jwt-invalid")
            return Result(
                false, null, null,
                "Comma JWT missing or malformed — paste one from " +
                    "jwt.comma.ai in Settings → Connectivity → " +
                    "Comma Connect", 0
            )
        }
        val started = clockMs()
        val response = try {
            transport.request(
                method, base + path,
                jwt?.let { "JWT ${it.trim()}" },
                body, if (body == null) null else contentType
            )
        } catch (e: IOException) {
            val ms = clockMs() - started
            journal("comma api $method $template result=fail http=- " +
                "latencyMs=$ms reason=unreachable")
            return Result(
                false, null, null,
                "Comma connect unreachable (phone offline?)", ms
            )
        } catch (e: Exception) {
            val ms = clockMs() - started
            journal("comma api $method $template result=fail http=- " +
                "latencyMs=$ms reason=${e.javaClass.simpleName}")
            return Result(
                false, null, null,
                "Comma API call failed: ${e.javaClass.simpleName}", ms
            )
        }
        val ms = clockMs() - started
        val code = response.httpCode
        if (code !in 200..299) {
            journal("comma api $method $template result=fail " +
                "http=$code latencyMs=$ms")
            return Result(false, code, null, httpMessage(code), ms)
        }
        val value = try {
            parse(response.body)
        } catch (e: Exception) {
            journal("comma api $method $template result=fail " +
                "http=$code latencyMs=$ms reason=unreadable")
            return Result(
                false, code, null,
                "Comma connect answered something unreadable", ms
            )
        }
        journal("comma api $method $template result=ok " +
            "http=$code latencyMs=$ms")
        return Result(true, code, value, "OK", ms)
    }

    private fun httpMessage(code: Int): String = when (code) {
        400 -> "Comma connect rejected the request (HTTP 400)"
        401, 403 -> "Comma connect refused the JWT (HTTP $code) — " +
            "paste a fresh token from jwt.comma.ai for the account " +
            "this comma is paired to"
        404 -> "Comma connect: not found (HTTP 404) — check dongle " +
            "ID / route name"
        409 -> "Comma connect: already exists (HTTP 409)"
        429 -> "Comma connect rate limited (HTTP 429) — wait and retry"
        else -> "Comma connect answered HTTP $code"
    }

    private fun dongle(dongleId: String): String {
        val d = dongleId.trim()
        // Never throw: call() turns the placeholder into a
        // user-facing Result without touching the network
        // (Hydrogen review 2026-12-27).
        return if (AthenaNavClient.validDongleId(d)) d
        else INVALID_DONGLE
    }

    companion object {
        private const val INVALID_DONGLE = "__invalid_dongle__"
        const val API_BASE = "https://api.commadotai.com"
        const val BILLING_BASE = "https://billing.comma.ai"
        const val VIDEO_BASE = "https://video.comma.ai"
        const val ATHENA_WS_BASE = "wss://athena.comma.ai:8765"

        /** Stripe token only: tok_/pm_/src_ prefix, never a
         *  card number (Neon dev review 2026-12-27). */
        fun validStripeToken(token: String): Boolean {
            val t = token.trim()
            if (!t.matches(
                    Regex("^(tok|pm|src)_[A-Za-z0-9_]{8,}$")
                )) return false
            if (t.any { it.code !in 0x21..0x7E }) return false
            val digits = t.filter { it.isDigit() }
            return digits.length < 13 || t.length > digits.length + 4
        }

        fun validJwt(jwt: String): Boolean {
            val t = jwt.trim()
            return t.isNotEmpty() && t.all { it.code in 0x21..0x7E }
        }

        fun enc(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        /** Path with ids/query stripped for journaling. */
        fun pathTemplate(path: String): String {
            var p = path.substringBefore('?')
            p = p.replace(
                Regex("/[0-9a-fA-F]{16}(?=/|$)"), "/:dongle_id"
            )
            p = p.replace(
                Regex("/v1/route/[^/]+"), "/v1/route/:route_name"
            )
            return p
        }

        fun truthy(raw: Any?): Boolean =
            raw == true || (raw as? Number)?.toInt() == 1

        /** HLS playlist URLs (video.comma.ai). [routeSignature]
         *  is the route component of a segment url (…/dongle/route/segment). */
        fun rearCameraHlsUrl(dongleId: String, routeSignature: String) =
            "$VIDEO_BASE/hls/${enc(dongleId)}/" +
                "${enc(routeSignature)}/index.m3u8"

        fun frontCameraHlsUrl(dongleId: String, routeSignature: String) =
            "$VIDEO_BASE/hls/${enc(dongleId)}/" +
                "${enc(routeSignature)}/dcamera/index.m3u8"

        fun routeSignature(segmentUrl: String): String? {
            val parts = segmentUrl.substringBefore('?')
                .trimEnd('/').split('/').filter { it.isNotEmpty() }
            return if (parts.size >= 2) parts[parts.size - 2] else null
        }

        /** Derived-data URLs from a segment url (signed base). */
        fun gpsPathUrl(segmentUrl: String): String? =
            derivedBase(segmentUrl)?.plus("/route.coords")

        fun frameUrl(segmentUrl: String, second: Int): String? =
            derivedBase(segmentUrl)?.plus("/sec$second.jpg")

        fun eventsUrl(segmentUrl: String): String? {
            val clean = segmentUrl.substringBefore('?').trimEnd('/')
            return if (clean.isEmpty()) null else "$clean/events.json"
        }

        private fun derivedBase(segmentUrl: String): String? {
            val clean = segmentUrl.substringBefore('?').trimEnd('/')
            val idx = clean.lastIndexOf('/')
            return if (idx > 0) clean.substring(0, idx) else null
        }

        /** Device-side athena websocket URL. ParamAuto never
         *  connects as the device; builder exists for audit /
         *  diagnostics display only. */
        fun athenaWebSocketUrl(dongleId: String) =
            "$ATHENA_WS_BASE/${enc(dongleId)}"

        // ---- parsers ----

        private fun JSONObject.optDoubleOrNull(key: String): Double? =
            if (isNull(key)) null else optDouble(key)
                .takeIf { it.isFinite() }

        private fun JSONObject.optLongOrNull(key: String): Long? =
            if (has(key) && !isNull(key)) optLong(key) else null

        private fun JSONObject.optIntOrNull(key: String): Int? =
            if (has(key) && !isNull(key)) optInt(key) else null

        private fun JSONObject.optBoolOrNull(key: String): Boolean? =
            if (has(key) && !isNull(key)) optBoolean(key) else null

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) {
                optString(key).ifEmpty { null }
            } else null

        fun parseProfile(o: JSONObject) = Profile(
            o.optStringOrNull("email"), o.optStringOrNull("id"),
            o.optLongOrNull("points"), o.optLongOrNull("regdate"),
            o.optBoolOrNull("superuser"), o.optStringOrNull("username")
        )

        fun parseDevice(o: JSONObject) = Device(
            dongleId = o.optString("dongle_id").trim(),
            alias = o.optStringOrNull("alias"),
            athenaHost = o.optStringOrNull("athena_host"),
            deviceType = o.optStringOrNull("device_type"),
            ignoreUploads = o.optBoolOrNull("ignore_uploads"),
            isOwner = o.optBoolOrNull("is_owner"),
            isPaired = o.optBoolOrNull("is_paired"),
            lastAthenaPingSec = o.optLongOrNull("last_athena_ping"),
            lastGpsAccuracy = o.optDoubleOrNull("last_gps_accuracy"),
            lastGpsBearing = o.optDoubleOrNull("last_gps_bearing"),
            lastGpsLat = o.optDoubleOrNull("last_gps_lat"),
            lastGpsLng = o.optDoubleOrNull("last_gps_lng"),
            lastGpsSpeed = o.optDoubleOrNull("last_gps_speed"),
            lastGpsTimeMs = o.optLongOrNull("last_gps_time"),
            openpilotVersion = o.optStringOrNull("openpilot_version"),
            prime = o.optBoolOrNull("prime"),
            primeType = o.optIntOrNull("prime_type"),
            serial = o.optStringOrNull("serial"),
            simId = o.optStringOrNull("sim_id"),
            trialClaimed = o.optBoolOrNull("trial_claimed")
        )

        fun parseDevices(body: String): List<Device> {
            val array = try {
                JSONArray(body)
            } catch (_: Exception) {
                JSONObject(body).optJSONArray("devices") ?: JSONArray()
            }
            val out = ArrayList<Device>()
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val d = parseDevice(o)
                if (AthenaNavClient.validDongleId(d.dongleId)) out.add(d)
            }
            return out.distinctBy { it.dongleId }
        }

        fun parseLocation(o: JSONObject) = DeviceLocation(
            o.optStringOrNull("dongle_id"), o.optDoubleOrNull("lat"),
            o.optDoubleOrNull("lng"), o.optLongOrNull("time"),
            o.optDoubleOrNull("accuracy"), o.optDoubleOrNull("speed"),
            o.optDoubleOrNull("bearing")
        )

        fun parseStatsPeriod(o: JSONObject) = StatsPeriod(
            o.optDoubleOrNull("distance"), o.optLongOrNull("minutes"),
            o.optLongOrNull("routes")
        )

        fun parseSegment(o: JSONObject) = Segment(
            canonicalName = o.optStringOrNull("canonical_name"),
            canonicalRouteName = o.optStringOrNull("canonical_route_name"),
            number = o.optIntOrNull("number"),
            dongleId = o.optStringOrNull("dongle_id"),
            startTimeUtcMillis = o.optLongOrNull("start_time_utc_millis"),
            endTimeUtcMillis = o.optLongOrNull("end_time_utc_millis"),
            startLat = o.optDoubleOrNull("start_lat"),
            startLng = o.optDoubleOrNull("start_lng"),
            endLat = o.optDoubleOrNull("end_lat"),
            endLng = o.optDoubleOrNull("end_lng"),
            lengthMiles = o.optDoubleOrNull("length"),
            version = o.optStringOrNull("version"),
            gitBranch = o.optStringOrNull("git_branch"),
            gitCommit = o.optStringOrNull("git_commit"),
            gitRemote = o.optStringOrNull("git_remote"),
            gitDirty = o.optBoolOrNull("git_dirty"),
            passive = o.optBoolOrNull("passive"),
            radar = o.optBoolOrNull("radar"),
            can = o.optBoolOrNull("can"),
            hpgps = o.optBoolOrNull("hpgps"),
            procLog = o.optIntOrNull("proc_log"),
            procCamera = o.optIntOrNull("proc_camera"),
            procDcamera = o.optIntOrNull("proc_dcamera"),
            deviceType = o.optIntOrNull("devicetype"),
            createTimeSec = o.optLongOrNull("create_time"),
            url = o.optStringOrNull("url")
        )

        fun parseRoute(o: JSONObject) = RouteInfo(
            fullname = o.optStringOrNull("fullname"),
            dongleId = o.optStringOrNull("dongle_id"),
            platform = o.optStringOrNull("platform"),
            version = o.optStringOrNull("version"),
            gitBranch = o.optStringOrNull("git_branch"),
            gitCommit = o.optStringOrNull("git_commit"),
            gitRemote = o.optStringOrNull("git_remote"),
            gitDirty = o.optBoolOrNull("git_dirty"),
            passive = o.optBoolOrNull("passive"),
            radar = o.optBoolOrNull("radar"),
            can = o.optBoolOrNull("can"),
            hpgps = o.optBoolOrNull("hpgps"),
            startLat = o.optDoubleOrNull("start_lat"),
            startLng = o.optDoubleOrNull("start_lng"),
            endLat = o.optDoubleOrNull("end_lat"),
            endLng = o.optDoubleOrNull("end_lng"),
            lengthMiles = o.optDoubleOrNull("length"),
            createTimeSec = o.optLongOrNull("create_time"),
            maxLog = o.optIntOrNull("maxlog"),
            procLog = o.optIntOrNull("proclog"),
            maxCamera = o.optIntOrNull("maxcamera"),
            procCamera = o.optIntOrNull("proccamera"),
            maxDcamera = o.optIntOrNull("maxdcamera"),
            deviceType = o.optIntOrNull("devicetype"),
            userId = o.optStringOrNull("user_id"),
            url = o.optStringOrNull("url")
        )

        fun parseSubscription(o: JSONObject) = Subscription(
            o.optLongOrNull("amount"), o.optBoolOrNull("is_prime_sim"),
            o.optLongOrNull("next_charge_at"), o.optStringOrNull("sim_id"),
            o.optLongOrNull("subscribed_at"),
            o.optLongOrNull("trial_claim_end"),
            o.optBoolOrNull("trial_claimable"),
            o.optLongOrNull("trial_end"), o.optStringOrNull("user_id")
        )

        fun parsePaymentSource(o: JSONObject) = PaymentSource(
            o.optStringOrNull("brand"), o.optStringOrNull("country"),
            o.optIntOrNull("exp_month"), o.optIntOrNull("exp_year"),
            o.optStringOrNull("last4"),
            o.optStringOrNull("tokenization_method")
        )

        fun parseNavPlace(o: JSONObject) = NavPlace(
            id = o.optLongOrNull("id"),
            dongleId = o.optStringOrNull("dongle_id"),
            placeName = o.optStringOrNull("place_name") ?: "",
            placeDetails = o.optStringOrNull("place_details") ?: "",
            latitude = o.optDoubleOrNull("latitude") ?: 0.0,
            longitude = o.optDoubleOrNull("longitude") ?: 0.0,
            saveType = o.optStringOrNull("save_type"),
            label = o.optStringOrNull("label"),
            modified = o.optStringOrNull("modified")
        )

        fun navPlaceJson(place: NavPlace): JSONObject = JSONObject()
            .put("place_name", place.placeName)
            .put("place_details", place.placeDetails)
            .put("latitude", place.latitude)
            .put("longitude", place.longitude)
            .put("save_type", place.saveType ?: JSONObject.NULL)
            .put("label", place.label ?: JSONObject.NULL)

        fun parseSuccess(
            o: JSONObject, successKey: String = "success"
        ) = Success(
            success = truthy(o.opt(successKey)),
            error = o.optStringOrNull("error")
        )

        fun <T> parseArray(
            body: String, map: (JSONObject) -> T
        ): List<T> {
            val array = JSONArray(body)
            val out = ArrayList<T>(array.length())
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { out.add(map(it)) }
            }
            return out
        }

        fun parseStringArray(body: String): List<String> =
            stringList(JSONArray(body))

        fun stringList(array: JSONArray?): List<String> {
            if (array == null) return emptyList()
            val out = ArrayList<String>(array.length())
            for (i in 0 until array.length()) {
                if (array.isNull(i)) null
                else array.optString(i).takeIf {
                    it.isNotEmpty() && it != "null"
                }
                    ?.let { out.add(it) }
            }
            return out
        }

        object HttpTransport : Transport {
            override fun request(
                method: String, url: String, authorization: String?,
                body: String?, contentType: String?
            ): Response {
                val conn = URL(url).openConnection() as HttpURLConnection
                try {
                    try {
                        conn.requestMethod = method
                    } catch (_: java.net.ProtocolException) {
                        // HttpURLConnection rejects PATCH (and
                        // DELETE-with-body on some stacks):
                        // set the method field directly.
                        val field = HttpURLConnection::class.java
                            .getDeclaredField("method")
                        field.isAccessible = true
                        field.set(conn, method)
                    }
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 20_000
                    conn.instanceFollowRedirects = false
                    if (authorization != null) {
                        conn.setRequestProperty(
                            "Authorization", authorization
                        )
                    }
                    if (body != null) {
                        conn.doOutput = true
                        if (contentType != null) {
                            conn.setRequestProperty(
                                "Content-Type", contentType
                            )
                        }
                        conn.outputStream.use {
                            it.write(body.toByteArray(Charsets.UTF_8))
                        }
                    }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream
                        else conn.errorStream
                    val text = stream?.bufferedReader(Charsets.UTF_8)
                        ?.use { reader ->
                            val sb = StringBuilder(1024)
                            val buf = CharArray(8192)
                            val cap = 1_048_576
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
