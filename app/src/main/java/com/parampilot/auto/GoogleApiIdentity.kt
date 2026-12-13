package com.parampilot.auto

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.security.MessageDigest

/**
 * Identity headers for Google Maps Platform REST calls.
 *
 * A key restricted to "Android apps" in Google Cloud Console
 * (package name + signing-certificate SHA-1) is rejected with
 * HTTP 403 API_KEY_ANDROID_APP_BLOCKED on plain REST calls unless
 * the request carries X-Android-Package and X-Android-Cert. The
 * same key works from the comma (unrestricted/server use) and
 * fails only on the phone — exactly the "Google API not working"
 * report. Sending the headers is harmless for unrestricted keys.
 *
 * Every Google request path must attach them: HttpURLConnection
 * calls via [apply] and MapLibre's OkHttp tile fetches
 * (tile.googleapis.com/v1/2dtiles/...) via the OkHttp overload —
 * a session minted with the headers is useless if the tiles
 * themselves then 403.
 */
object GoogleApiIdentity {

    private const val TAG = "GoogleApiIdentity"

    private fun JSONObject.optNonNullString(key: String): String =
        if (isNull(key)) "" else optString(key, "")

    /** Host whose OkHttp requests need the identity headers. */
    const val TILE_HOST = "tile.googleapis.com"

    @Volatile
    private var cachedCertSha1: String? = null

    // Latched only when PackageManager definitively reports no
    // signatures. A transient IPC exception must not disable
    // X-Android-Cert for the whole process lifetime.
    @Volatile
    private var certLookupFailed = false

    private val HEX = "0123456789abcdef".toCharArray()

    /** Lowercase hex SHA-1, the format X-Android-Cert expects. */
    fun sha1Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(bytes)
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val b = digest[i].toInt() and 0xFF
            out[i * 2] = HEX[b ushr 4]
            out[i * 2 + 1] = HEX[b and 0x0F]
        }
        return String(out)
    }

    private fun certSha1(context: Context?): String? {
        cachedCertSha1?.let { return it }
        if (certLookupFailed) return null
        val ctx = context ?: return null
        val sha = try {
            val pm = ctx.packageManager
            val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(
                    ctx.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES
                ).signingInfo
                // apkContentsSigners is the current signer set; with
                // key rotation the history carries past + current.
                info?.apkContentsSigners?.takeIf { it.isNotEmpty() }
                    // History is oldest-to-newest; current is last.
                    ?: info?.signingCertificateHistory
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { arrayOf(it.last()) }
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(
                    ctx.packageName,
                    PackageManager.GET_SIGNATURES
                ).signatures
            }
            sigs?.firstOrNull()?.toByteArray()?.let { sha1Hex(it) }
        } catch (e: Exception) {
            // Transient: do not latch; next Google call retries.
            return null
        }
        if (sha != null) {
            cachedCertSha1 = sha
        } else {
            certLookupFailed = true
            Log.w(
                TAG,
                "signing cert SHA-1 unavailable; Android-restricted " +
                    "Google keys will be rejected"
            )
        }
        return sha
    }

    /** The identity headers for [packageName]/[certSha1] (pure). */
    fun headersFor(
        packageName: String?,
        certSha1: String?
    ): Map<String, String> {
        // Google rejects Android-restricted keys without the cert;
        // package alone only guarantees a 403, so send neither.
        if (packageName.isNullOrBlank() || certSha1.isNullOrBlank()) {
            return emptyMap()
        }
        return mapOf(
            "X-Android-Package" to packageName,
            "X-Android-Cert" to certSha1
        )
    }

    private fun headers(context: Context?): Map<String, String> =
        headersFor(context?.packageName, certSha1(context))

    /** Adds Android identity headers when available. */
    fun apply(
        conn: HttpURLConnection,
        context: Context? = NavStateManager.appContext
    ) {
        for ((name, value) in headers(context)) {
            conn.setRequestProperty(name, value)
        }
    }

    /**
     * OkHttp overload for MapLibre tile fetches. Callers gate on
     * [isTileHost] so the headers never ride to other hosts.
     */
    fun apply(
        builder: okhttp3.Request.Builder,
        context: Context? = NavStateManager.appContext
    ): okhttp3.Request.Builder {
        for ((name, value) in headers(context)) {
            builder.header(name, value)
        }
        return builder
    }

    /** True only for Google's tile host (exact match, no suffix). */
    fun isTileHost(host: String?): Boolean = host == TILE_HOST

    // key=/access_token=/session= query values, "key":"..." JSON
    // values, and bare AIza... key material anywhere in the text.
    private val PARAM_SECRET = Regex(
        "(?i)([?&](?:key|access_token|session)=)[^&\\s\"']+"
    )
    private val JSON_SECRET = Regex(
        "(?i)(\"(?:key|api[_-]?key|access_token|session)\"\\s*:\\s*\")[^\"]+"
    )
    private val BARE_KEY = Regex("AIza[A-Za-z0-9_-]{10,}")
    private val NEWLINES = Regex("[\\r\\n]+")

    /**
     * Redacts API-key material from [text] and collapses CR/LF so
     * the result is always one journal-safe line. Error bodies and
     * proxy pages can echo the request URL (?key=...) or the key
     * itself; the journal lives in external storage, so nothing
     * key-shaped may reach it or logcat unsanitized.
     */
    fun sanitize(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        return text
            .replace(PARAM_SECRET, "$1<redacted>")
            .replace(JSON_SECRET, "$1<redacted>")
            .replace(BARE_KEY, "<redacted>")
            .replace(NEWLINES, " ")
            .trim()
    }

    /**
     * Human reason from a Google error body
     * ({"error":{"code":403,"message":"...","status":"..."}}),
     * truncated and key-free, for the journal. Falls back to the
     * raw body prefix so nothing is silently swallowed.
     */
    fun errorReason(body: String?): String {
        if (body.isNullOrBlank()) return "no error body"
        val raw = try {
            val err = JSONObject(body).optJSONObject("error")
            val msg = err?.optNonNullString("message").orEmpty()
            val status = err?.optNonNullString("status").orEmpty()
            when {
                msg.isNotEmpty() && status.isNotEmpty() ->
                    "$status: $msg"
                msg.isNotEmpty() -> msg
                else -> body
            }
        } catch (e: Exception) {
            body
        }
        // Sanitize before truncating so a key straddling the cut
        // cannot survive in part.
        return sanitize(raw).take(300).ifEmpty { "no error body" }
    }
}
