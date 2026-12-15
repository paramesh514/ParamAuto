package com.parampilot.auto

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Hosts the comma's Galaxy web UI in a WebView — the official StarPilot
 * Companion app's transport pattern, minus its on-device asset caching:
 * the page shell loads from the comma over IP, and when Bluetooth mode is
 * active the page's /api/... traffic is bridged over BLE instead.
 *
 * Bluetooth activates when the launching intent carries [EXTRA_BLE_MODE]
 * or a pairing key is already saved (the Settings -> Galaxy Bluetooth
 * dialog) — matching the companion app, which simply tries its transports
 * and reports which one is live in the status bar. On connect,
 * assets/bluetooth-fetch.js (the official app's own script) is injected
 * so the Galaxy UI's fetch calls route through [StarPilotBleBridge].
 * If Bluetooth is unavailable the page keeps working over LAN untouched.
 *
 * Static web assets (JS/CSS/images/fonts) are disk-cached under
 * cacheDir/galaxy_web and served back through shouldInterceptRequest, so
 * repeat opens don't re-download the shell from the comma; document and
 * /api/ requests are never intercepted. The page itself still needs an IP
 * path to the comma (comma hotspot or LAN) on a cold cache even in
 * Bluetooth mode; only the API calls after load are BLE-tunneled.
 */
class GalaxyWebActivity : Activity() {

    companion object {
        private const val TAG = "GalaxyWeb"
        const val EXTRA_BLE_MODE = "galaxy_ble_mode"
        const val EXTRA_URL = "galaxy_url"
        private const val REQUEST_BLE_PERMISSIONS = 9418

        // I-23 static-asset cache bounds: 32 MiB total, entries
        // expire after 7 days (a Galaxy update must not be masked
        // by a forever-cached shell), per-asset cap in BoundedIo.
        private const val ASSET_CACHE_MAX_BYTES = 32L * 1024 * 1024
        private const val ASSET_CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000
        @Volatile private var lastAssetPruneMs = 0L

        fun start(context: Context, bleMode: Boolean) {
            val intent = Intent(context, GalaxyWebActivity::class.java)
            intent.putExtra(EXTRA_BLE_MODE, bleMode)
            context.startActivity(intent)
        }

        /**
         * Opens Galaxy at one explicit address (Addendum 119's
         * per-transport buttons): [url] is loaded as-is and Bluetooth
         * bridging applies only when [bleMode] is set — an explicit
         * Local or Cloud open never silently rides the bridge.
         */
        fun start(context: Context, bleMode: Boolean, url: String) {
            val intent = Intent(context, GalaxyWebActivity::class.java)
            intent.putExtra(EXTRA_BLE_MODE, bleMode)
            intent.putExtra(EXTRA_URL, url)
            context.startActivity(intent)
        }

        /**
         * Galaxy base URL for an implicit open (Addendum 181):
         * the comma's current local address when the live
         * endpoint is one, else the hotspot gateway. The active
         * transport's endpoint is NOT a page address — on
         * Bluetooth it is the bridge's 127.0.0.1 pseudo-address
         * and on Cloud the tunnel URL; the pre-fix build loaded
         * both into the WebView verbatim. Explicit opens (the
         * hub's per-transport buttons) always pass their URL.
         */
        fun galaxyBaseUrl(): String {
            // Only a PROVEN address (agy round-3 F3): the live
            // endpoint is the LAN address of a found comma.
            // Anything else — a persisted home address on the
            // Bluetooth/Cloud transports — falls back to the
            // hotspot gateway instead of shadowing it.
            val ip = NavStateManager.commaIp?.takeIf {
                NavStateManager.activeTransport ==
                    NavStateManager.TransportType.IP &&
                    NavStateManager.commaFound &&
                    GalaxyLinks.isLanIpv4(it)
            }
            return GalaxyLinks.shellUrl(ip)
        }
    }

    private lateinit var webView: WebView
    private lateinit var statusText: TextView
    private var bleClient: BleBridgeClient? = null
    private var bleBridge: StarPilotBleBridge? = null

    @Volatile
    private var bleActive: Boolean = false

    // Current page URL, tracked on the UI thread: the BLE bridge
    // checks origin from the JavaBridge thread, where reading
    // webView.url directly can throw (agy I-07 review).
    @Volatile
    private var currentPageUrl: String? = null
    private var fetchJs: String? = null
    private var pendingBleBaseUrl: String? = null
    @Volatile private var bleConnectThread: Thread? = null
    private var bleConnectStarted = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // VI-1: Galaxy web UI requires phone interaction — disabled
        // while driving.
        if (NavStateManager.phoneLockoutActive()) {
            Toast.makeText(this, AaQualityPolicy.LOCKOUT_MESSAGE, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        statusText = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFCBD5E1.toInt())
            setBackgroundColor(0xFF0B1220.toInt())
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        webView = WebView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0B1220.toInt())
            addView(statusText, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(webView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { if (!handleBack()) finish() }
        }

        fetchJs = try {
            assets.open("bluetooth-fetch.js").bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            Log.w(TAG, "bluetooth-fetch.js asset missing: ${e.message}")
            null
        }

        val explicitUrl = intent.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() }
            ?.takeIf { url ->
                // EXTRA_URL bypasses shouldOverrideUrlLoading: apply
                // the same navigation policy before any load/cookie.
                val uri = android.net.Uri.parse(url)
                PrivateHostPolicy.isGalaxyNavigationAllowed(uri.scheme, uri.host)
            }
        val baseUrl = explicitUrl ?: galaxyBaseUrl()
        // An explicit address (Local / Cloud button) honors only the
        // caller's Bluetooth choice; the implicit open keeps the
        // historical "bridge whenever a pairing key exists" behavior.
        val bleWanted = if (explicitUrl != null) {
            intent.getBooleanExtra(EXTRA_BLE_MODE, false)
        } else {
            intent.getBooleanExtra(EXTRA_BLE_MODE, false) ||
                BleBridgeClient.hasPairingKey(this)
        }
        setStatus("Galaxy · $baseUrl" + if (bleWanted) " · Bluetooth connecting…" else "")

        // Bluetooth first, so the bridge object exists before any
        // page load — created eagerly even while permission is
        // pending, so granting it can connect without a reopen
        // (addJavascriptInterface after load is not reliably seen).
        if (bleWanted) {
            pendingBleBaseUrl = baseUrl
            prepareBluetooth()
            val missing = BleBridgeClient.missingPermissions(this)
            if (missing.isNotEmpty()) {
                requestPermissions(missing.toTypedArray(), REQUEST_BLE_PERMISSIONS)
                setStatus("Galaxy · $baseUrl · Bluetooth permission is needed to reach your comma over Bluetooth when Wi-Fi is not available")
            } else {
                startBluetooth(baseUrl)
            }
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            loadWithOverviewMode = true
            useWideViewPort = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        bleBridge?.let { bridge ->
            bridge.isOriginAllowed = {
                val curUrl = currentPageUrl
                if (curUrl == null) false
                else {
                    // I-07: exact tunnel host / private-LAN scoping
                    // — the old 172.* prefix also allowed public
                    // 172.32-255, and arbitrary firestar subdomains
                    // must not get the bridge.
                    val uri = android.net.Uri.parse(curUrl)
                    PrivateHostPolicy.isGalaxyNavigationAllowed(uri.scheme, uri.host) &&
                        PrivateHostPolicy.isGalaxyBridgeHostAllowed(uri.host)
                }
            }
            webView.addJavascriptInterface(bridge, "StarPilotBLE")
        }
        webView.webViewClient = object : WebViewClient() {
            // I-07: the Galaxy shell may only navigate to the
            // tunnel or the private LAN — a page/link must not be
            // able to walk the WebView (with its session cookie
            // and BLE bridge) onto the public internet.
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: android.webkit.WebResourceRequest?
            ): Boolean {
                val url = request?.url ?: return true
                return !PrivateHostPolicy.isGalaxyNavigationAllowed(url.scheme, url.host)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                currentPageUrl = url
                // The page's fetch-id sequence restarts on each load.
                bleBridge?.resetCancellations()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                currentPageUrl = url
                if (bleActive) injectFetchBridge()
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (request == null) return null
                return try {
                    interceptStaticAsset(request)
                } catch (e: Exception) {
                    Log.w(TAG, "static asset intercept failed: ${e.message}")
                    ConnectionJournal.recordError(
                        ConnectionJournal.CAT_HTTP, "galaxy static asset intercept", e
                    )
                    null
                }
            }
        }
        plantCloudSessionCookie(baseUrl)
        // I-61: restore after client/bridge/cookie setup; fall
        // back to a fresh load when there is nothing to restore.
        val restored = savedInstanceState?.let { webView.restoreState(it) }
        if (restored == null) {
            currentPageUrl = baseUrl
            webView.loadUrl(baseUrl)
        } else {
            // Rotation/process restore: without this the bridge
            // origin check rejects every BLE call until navigation.
            currentPageUrl = webView.url ?: baseUrl
            if (bleActive) injectFetchBridge()
        }
    }

    /**
     * Addendum 181: the Galaxy Cloud tunnel is gated by the
     * paired App Key — the `galaxy_session` cookie the API side
     * already sends on every request (GalaxyCloudSession). The
     * WebView never received it, so a Cloud open landed on the
     * tunnel's password prompt even though the app is paired.
     * Plant the cookie for the tunnel host before the page loads;
     * with no App Key paired there is nothing to plant and the
     * prompt is the honest outcome.
     */
    private fun plantCloudSessionCookie(url: String) {
        // Exact tunnel host + HTTPS only (agy review of Addendum
        // 181): a suffix match would hand the App Key to a
        // lookalike host ("evilfirestar.link") if one were ever
        // entered as the Cloud URL, and the key must never travel
        // over plain HTTP.
        val uri = try {
            android.net.Uri.parse(url)
        } catch (e: Exception) {
            return
        }
        if (uri.scheme?.lowercase() != "https") return
        val host = uri.host?.lowercase() ?: return
        if (host != "firestar.link" && !host.endsWith(".firestar.link")) return
        try {
            GalaxyCloudSession.init(this)
            val token = GalaxyCloudSession.currentToken()
                ?.takeIf { it.isNotBlank() } ?: return
            val cookies = CookieManager.getInstance()
            cookies.setAcceptCookie(true)
            cookies.setCookie(
                url,
                "${GalaxyCloudSession.COOKIE_NAME}=$token; path=/; Secure"
            )
            cookies.flush()
        } catch (e: Exception) {
            Log.w(TAG, "cloud session cookie plant failed: ${e.message}")
        }
    }

    // ---------------------------------------------------------------------
    // Static asset disk cache: a pure accelerator for the Galaxy shell.
    // Any failure returns null and the WebView loads the request exactly
    // as it did before this cache existed.
    // ---------------------------------------------------------------------

    /**
     * Serves cacheable static assets (JS/CSS/images/fonts) from
     * cacheDir/galaxy_web, downloading and persisting them on a miss.
     * Document (HTML) requests and anything under /api/ are never
     * intercepted — API traffic keeps its normal path (including the BLE
     * bridge when Bluetooth mode is active).
     */
    private fun interceptStaticAsset(request: WebResourceRequest): WebResourceResponse? {
        if (request.method != "GET") return null
        if (request.isForMainFrame) return null
        val url = request.url ?: return null
        if (url.scheme != "http" && url.scheme != "https") return null
        // I-23/I-07: only Galaxy hosts (private LAN / firestar
        // tunnel) may populate or be served from this cache — the
        // old code intercepted (and cookie-forwarded) any host the
        // WebView happened to request.
        if (!PrivateHostPolicy.isGalaxyNavigationAllowed(url.scheme, url.host)) return null
        val path = url.path ?: return null
        val lowerPath = path.lowercase()
        if (lowerPath.contains("/api/")) return null
        if (lowerPath.endsWith(".html") || lowerPath.endsWith(".htm")) return null
        val extensionMime = staticAssetMime(lowerPath)
        if (extensionMime == null && !lowerPath.contains("/assets/")) return null

        // I-23: an authenticated request must never be answered
        // from (or written into) the shared disk cache — assets
        // fetched with the session cookie were later served
        // unauthenticated, and a cached public copy could shadow
        // the authenticated variant. Let the WebView fetch those
        // itself, cookie and all.
        val reqHeaders = request.requestHeaders ?: emptyMap()
        if (reqHeaders.keys.any {
                it.equals("Cookie", ignoreCase = true) ||
                    it.equals("Authorization", ignoreCase = true)
            }
        ) return null
        // H3: WebView attaches cookies below requestHeaders, so
        // also ask CookieManager — an authenticated origin must
        // never populate/be served from the shared cache (a login
        // page cached as .js poisons the shell for the TTL).
        val cookie = try {
            CookieManager.getInstance().getCookie(url.toString())
        } catch (_: Exception) { null }
        if (!cookie.isNullOrBlank()) return null
        wipePreFixAssetCacheOnce()

        val urlString = url.toString()
        val cacheFile = galaxyAssetCacheFile(urlString)
        val mimeFile = File(cacheFile.path + ".mime")

        if (cacheFile.isFile && cacheFile.length() > 0L) {
            val ageMs = System.currentTimeMillis() - cacheFile.lastModified()
            if (ageMs in 0..ASSET_CACHE_TTL_MS) {
                val mime = extensionMime ?: readSidecarMime(mimeFile)
                if (mime != null) {
                    // No mtime touch on hit: mtime is the expiry
                    // clock, and a regularly-opened shell must
                    // still revalidate after the TTL instead of
                    // pinning an old Galaxy build forever. Prune
                    // eviction is therefore oldest-downloaded first.
                    return WebResourceResponse(mime, encodingForMime(mime), FileInputStream(cacheFile))
                }
                // Cached bytes without a known MIME type: fall through and
                // re-download so the type can be recorded.
            } else {
                // I-23 expiry: a stale shell asset must not pin the
                // WebView to an old Galaxy build forever.
                cacheFile.delete()
                mimeFile.delete()
            }
        }

        val conn = URL(urlString).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 10000
            // H3: never follow a redirect to a login page and
            // cache it under the asset URL.
            conn.instanceFollowRedirects = false
            // No Cookie forwarding (see above): this fetch is for
            // public static assets only.
            if (conn.responseCode !in 200..299) return null
            val servedType = conn.contentType?.substringBefore(";")?.trim()?.lowercase()
            if (servedType == "text/html" && extensionMime != null) return null
            // Honor the server's own no-store/private directives.
            val cacheControl = conn.getHeaderField("Cache-Control")?.lowercase() ?: ""
            if ("no-store" in cacheControl || "private" in cacheControl) return null
            val mime = extensionMime
                ?: conn.contentType?.substringBefore(";")?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            // I-19 bounded read; I-23 per-asset cap.
            val bytes = BoundedIo.readBytes(conn.inputStream, BoundedIo.MAX_ASSET_BYTES)
            if (bytes.isEmpty()) return null
            writeCacheFileAtomically(cacheFile, bytes)
            if (extensionMime == null) {
                try {
                    writeCacheFileAtomically(mimeFile, mime.toByteArray(Charsets.UTF_8))
                } catch (e: Exception) {
                    Log.w(TAG, "mime sidecar write failed: ${e.message}")
                    ConnectionJournal.recordError(ConnectionJournal.CAT_HTTP, "galaxy asset mime cache", e)
                }
            }
            pruneAssetCache(cacheFile.parentFile)
            return WebResourceResponse(mime, encodingForMime(mime), ByteArrayInputStream(bytes))
        } finally {
            conn.disconnect()
        }
    }

    /** H3 migration: drop cache entries written before the
     *  CookieManager/redirect guards (possibly authenticated or
     *  login-page bytes) exactly once. */
    private fun wipePreFixAssetCacheOnce() {
        val prefs = getSharedPreferences("galaxy_web", Context.MODE_PRIVATE)
        if (prefs.getBoolean("asset_cache_v2", false)) return
        try {
            File(cacheDir, "galaxy_web").listFiles()?.forEach { it.delete() }
        } catch (_: Exception) { }
        prefs.edit().putBoolean("asset_cache_v2", true).apply()
    }

    /**
     * I-23 atomic cache write: write to a temp file in the same
     * directory, then rename over the target, so a concurrent
     * intercept (WebView calls this from multiple threads) or a
     * process death mid-write can never serve a torn asset.
     */
    private fun writeCacheFileAtomically(target: File, bytes: ByteArray) {
        val dir = target.parentFile ?: return
        dir.mkdirs()
        val tmp = File(dir, target.name + ".tmp-" + Thread.currentThread().id)
        try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                // No direct-write fallback: truncating target in
                // place can serve a torn asset to a concurrent
                // reader. The caller still serves bytes from
                // memory; the next open retries the cache write.
                tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    /**
     * I-23 total-size cap: evict oldest-downloaded entries
     * (oldest mtime, which is also the expiry clock) until the cache fits
     * [ASSET_CACHE_MAX_BYTES]. Also sweeps expired entries and
     * orphaned temp files. Best-effort: any failure just leaves
     * the cache as-is for the next write to retry.
     */
    private fun pruneAssetCache(dir: File?) {
        if (dir == null || !dir.isDirectory) return
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastAssetPruneMs < 30_000L) return
        lastAssetPruneMs = nowMs
        try {
            val now = System.currentTimeMillis()
            val files = dir.listFiles()?.filter { it.isFile } ?: return
            var total = 0L
            val live = mutableListOf<File>()
            for (f in files) {
                if (f.name.endsWith(".mime")) continue
                val expired = now - f.lastModified() > ASSET_CACHE_TTL_MS
                // Only orphaned tmp files: a fresh one is another
                // WebView thread's in-flight write.
                val orphanTmp = ".tmp-" in f.name &&
                    now - f.lastModified() > 5 * 60_000L
                if (expired || orphanTmp) {
                    f.delete()
                    File(f.path + ".mime").delete()
                } else if (".tmp-" !in f.name) {
                    live += f
                    total += f.length() + File(f.path + ".mime").length()
                }
            }
            if (total <= ASSET_CACHE_MAX_BYTES) return
            for (f in live.sortedBy { it.lastModified() }) {
                if (total <= ASSET_CACHE_MAX_BYTES) break
                val len = f.length()
                if (f.delete()) {
                    total -= len
                    File(f.path + ".mime").delete()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "asset cache prune failed: ${e.message}")
            ConnectionJournal.recordError(ConnectionJournal.CAT_HTTP, "galaxy asset cache prune", e)
        }
    }

    /** MIME type for a static-asset path, derived from its extension. */
    private fun staticAssetMime(lowerPath: String): String? = when {
        lowerPath.endsWith(".js") -> "text/javascript"
        lowerPath.endsWith(".css") -> "text/css"
        lowerPath.endsWith(".png") -> "image/png"
        lowerPath.endsWith(".jpg") -> "image/jpeg"
        lowerPath.endsWith(".svg") -> "image/svg+xml"
        lowerPath.endsWith(".woff") -> "font/woff"
        lowerPath.endsWith(".woff2") -> "font/woff2"
        lowerPath.endsWith(".ico") -> "image/x-icon"
        else -> null
    }

    private fun encodingForMime(mime: String): String? =
        if (mime.startsWith("text/") || mime.contains("javascript") || mime == "image/svg+xml") {
            "UTF-8"
        } else {
            null
        }

    private fun readSidecarMime(mimeFile: File): String? = try {
        if (mimeFile.isFile && mimeFile.length() in 1..256L) {
            mimeFile.readText().trim().ifEmpty { null }
        } else {
            null
        }
    } catch (e: Exception) {
        Log.w(TAG, "mime sidecar read failed: ${e.message}")
        null
    }

    /** Cache file for a URL: cacheDir/galaxy_web/<sha1-hex of the full URL>. */
    private fun galaxyAssetCacheFile(urlString: String): File {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest(urlString.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return File(File(cacheDir, "galaxy_web"), hex)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_BLE_PERMISSIONS) return
        val baseUrl = pendingBleBaseUrl ?: return
        if (BleBridgeClient.missingPermissions(this).isEmpty()) {
            startBluetooth(baseUrl)
        } else {
            setStatus("Galaxy · $baseUrl · Bluetooth permission denied — using LAN")
        }
    }

    /** Creates client+bridge (no permission needed) so the JS
     * interface can be attached before the first page load. */
    private fun prepareBluetooth() {
        if (bleBridge != null) return
        val client = BleBridgeClient.getSharedClient(this)
        bleClient = client
        bleBridge = StarPilotBleBridge(client) { script ->
            if (!isDestroyed && !isFinishing) webView.post {
                if (isDestroyed || isFinishing) return@post
                try {
                    webView.evaluateJavascript(script, null)
                } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
            }
        }
    }

    private fun startBluetooth(baseUrl: String) {
        if (bleConnectStarted) return
        bleConnectStarted = true
        prepareBluetooth()
        val client = bleClient ?: return
        bleConnectThread = Thread {
            try {
                client.connectAndHealth()
                bleActive = true
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    setStatus("Galaxy · $baseUrl · Bluetooth connected (API traffic over BLE)")
                    injectFetchBridge()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Bluetooth bridge unavailable: ${e.message}")
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    setStatus("Galaxy · $baseUrl · Bluetooth unavailable (${e.message}) — using LAN")
                    Toast.makeText(
                        this,
                        "Bluetooth bridge unavailable — Galaxy is on LAN",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * Injects the official fetch override exactly once per page. The asset
     * itself is bundled verbatim; the install flag lives in this wrapper so
     * a second injection (page-started + page-finished, SPA navigations)
     * can never double-wrap window.fetch.
     */
    private fun injectFetchBridge() {
        val js = fetchJs ?: return
        val guarded = "if (!window.__ppaBleFetchInstalled) " +
            "{ window.__ppaBleFetchInstalled = true;\n$js\n}"
        try {
            webView.evaluateJavascript(guarded, null)
        } catch (e: Exception) {
            Log.w(TAG, "fetch bridge injection failed: ${e.message}")
        }
    }

    private fun setStatus(text: String) {
        statusText.text = text
        title = "Galaxy"
    }

    // I-64: predictive back (API 33+ OnBackInvokedCallback);
    // onBackPressed remains the pre-33 fallback.
    private fun handleBack(): Boolean {
        if (this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return false
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!handleBack()) super.onBackPressed()
    }

    // I-61: forward lifecycle + persist WebView state so config
    // change / process death restores history and SPA route.
    override fun onPause() {
        NavStateManager.removeListener(lockoutListener)
        super.onPause()
        if (this::webView.isInitialized) webView.onPause()
    }

    private val lockoutListener: () -> Unit = {
        runOnUiThread {
            if (!isFinishing && NavStateManager.phoneLockoutActive()) {
                Toast.makeText(
                    this, AaQualityPolicy.LOCKOUT_MESSAGE, Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (NavStateManager.phoneLockoutActive()) {
            Toast.makeText(
                this, AaQualityPolicy.LOCKOUT_MESSAGE, Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }
        NavStateManager.addListener(lockoutListener)
        if (this::webView.isInitialized) webView.onResume()
    }

    override fun onSaveInstanceState(outState: android.os.Bundle) {
        super.onSaveInstanceState(outState)
        if (this::webView.isInitialized) webView.saveState(outState)
    }

    override fun onDestroy() {
        bleActive = false
        bleConnectThread?.interrupt()
        bleConnectThread = null
        bleBridge?.shutdown()
        bleBridge = null
        // Shared client is maintained for the app's HUD and Android Auto
        bleClient = null
        if (this::webView.isInitialized) {
            webView.stopLoading()
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }
}
