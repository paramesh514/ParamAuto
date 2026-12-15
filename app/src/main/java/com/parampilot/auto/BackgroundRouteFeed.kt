package com.parampilot.auto

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Background route feed (Paramesh, 2026-12-14): navigation started
 * (phone or car) while the comma has no Internet set the destination
 * on the car but the route never started until the phone app was
 * opened — the phone-route fetch + phone-trip post lived only in
 * MainActivity's ticker/location callbacks, which pause with the
 * activity. This app-scoped controller (like
 * [VoiceGuidanceController]) watches destination state and feeds
 * the route in the background: fetch the phone route, install it,
 * post phone-trip so the comma guides offline. A location-type
 * foreground service keeps the process alive for the feed while it
 * is pending; if the platform refuses the FGS start (background
 * restrictions) the feed still runs in-process, which covers the
 * Android Auto session case.
 */
object BackgroundRouteFeedPolicy {
    /** Grace for the comma to produce its own route before the
     *  phone takes over when its network state is unknown. */
    const val COMMA_ROUTE_GRACE_MS = 15_000L
    const val RETRY_BACKOFF_MS = 30_000L

    enum class Action { NONE, FETCH_AND_FEED, FEED_EXISTING }

    fun decide(
        hasDestination: Boolean,
        destHasCoordinates: Boolean,
        commaConnected: Boolean,
        commaNetwork: String?,
        commaHasRoute: Boolean,
        phoneInternet: Boolean,
        isSgGalaxy: Boolean,
        hasCommaIp: Boolean,
        hasRevision: Boolean,
        hasPhoneRoute: Boolean,
        phoneTripFed: Boolean,
        destinationAgeMs: Long,
        nowMs: Long,
        lastAttemptAtMs: Long,
        inFlight: Boolean,
        offRoute: Boolean = false
    ): Action {
        if (!hasDestination || !destHasCoordinates || inFlight) return Action.NONE
        if (phoneTripFed && hasPhoneRoute && !offRoute) return Action.NONE
        if (!phoneInternet || !commaConnected) return Action.NONE
        // Phone-trip is the SG/Galaxy contract; without ip/revision
        // there is nowhere to feed yet — retry as state arrives.
        if (!isSgGalaxy || !hasCommaIp || !hasRevision) return Action.NONE
        val commaOffline = commaNetwork?.lowercase() == "offline"
        if (commaHasRoute && !commaOffline && !offRoute) return Action.NONE
        // Off-route with comma online: comma reroutes itself.
        if (offRoute && !commaOffline && commaConnected) return Action.NONE
        // Comma online/unknown and connected: give it a grace
        // window to route itself before the phone takes over.
        if (!commaOffline && commaConnected &&
            destinationAgeMs in 0 until COMMA_ROUTE_GRACE_MS
        ) return Action.NONE
        if (lastAttemptAtMs > 0L &&
            nowMs - lastAttemptAtMs < RETRY_BACKOFF_MS
        ) return Action.NONE
        return if (hasPhoneRoute && !offRoute) Action.FEED_EXISTING
        else Action.FETCH_AND_FEED
    }
}

object BackgroundRouteFeed {
    private const val TICK_MS = 3_000L
    private var appContext: Context? = null
    private var started = false
    private val inFlight = AtomicBoolean(false)
    @Volatile private var lastAttemptAtMs = 0L
    @Volatile private var lastAttemptDestKey: String? = null
    @Volatile private var serviceRunning = false
    @Volatile private var lastTickAtMs = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            try { tick() } catch (e: Exception) {
                ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                    "bg route feed tick failed: ${e.message}")
            }
            handler.postDelayed(this, TICK_MS)
        }
    }
    private val listener: () -> Unit = {
        // Destination/connection changed: check promptly instead
        // of waiting for the next tick (debounced by tick gates).
        handler.post { try { tick() } catch (_: Exception) {} }
    }

    @Synchronized
    fun start(context: Context) {
        appContext = context.applicationContext
        if (started) return
        started = true
        NavStateManager.addListener(listener)
        handler.post(ticker)
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "bg route feed controller started")
    }

    private fun destKey(dest: NavDestination) =
        "${dest.name}|${dest.latitude}|${dest.longitude}"

    private fun tick() {
        // notifyChanged fires per packet; cap work at 1 Hz.
        val tickNow = System.currentTimeMillis()
        if (tickNow - lastTickAtMs < 1_000L) return
        lastTickAtMs = tickNow
        val ctx = appContext ?: return
        val dest = NavStateManager.activeDestination
            ?: NavStateManager.queuedDestination
        if (dest == null) {
            stopService(ctx, "no destination")
            return
        }
        val key = destKey(dest)
        if (key != lastAttemptDestKey) {
            lastAttemptDestKey = key
            lastAttemptAtMs = 0L
        }
        val now = System.currentTimeMillis()
        val existingRoute = NavStateManager.phoneRouteForActiveTrip()
        val loc = lastKnownLocation(ctx)
        val offRoute = if (existingRoute != null && loc != null &&
            NavStateManager.phoneTripDestination?.isSameAs(dest) == true
        ) {
            val deviation = PhoneReroute.distanceToRouteM(
                existingRoute.points, loc.latitude, loc.longitude)
            val distDest = GuidanceMath.haversineM(
                loc.latitude, loc.longitude, dest.latitude, dest.longitude)
            PhoneReroute.shouldReroute(
                hasRoute = true, deviationM = deviation,
                distanceToDestM = distDest, nowMs = now,
                lastRerouteAtMs = lastAttemptAtMs
)
        } else false
        val selectedAt = NavStateManager.destinationSelectedAtMs
        val action = BackgroundRouteFeedPolicy.decide(
            hasDestination = true,
            destHasCoordinates = dest.hasCoordinates,
            commaConnected = NavStateManager.isConnected,
            commaNetwork = NavStateManager.commaNetwork,
            commaHasRoute = NavStateManager.commaRoutesForActiveTrip().isNotEmpty(),
            phoneInternet = NavStateManager.phoneInternet,
            isSgGalaxy = NavStateManager.isSgGalaxy,
            hasCommaIp = !NavStateManager.commaIp.isNullOrBlank(),
            hasRevision = NavStateManager.sgRevision != null,
            hasPhoneRoute = existingRoute != null,
            phoneTripFed = NavStateManager.phoneTripDestination?.isSameAs(dest) == true,
            destinationAgeMs = if (selectedAt > 0L) now - selectedAt else Long.MAX_VALUE,
            nowMs = now,
            lastAttemptAtMs = lastAttemptAtMs,
            inFlight = inFlight.get(),
            offRoute = offRoute
        )
        if (action == BackgroundRouteFeedPolicy.Action.NONE) {
            if (!inFlight.get()) stopService(ctx, "nothing to feed")
            return
        }
        if (!inFlight.compareAndSet(false, true)) return
        lastAttemptAtMs = now
        startService(ctx, dest)
        if (offRoute) ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "bg route feed off-route reroute: dest=${dest.name}")
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "bg route feed: $action dest=${dest.name} " +
                "commaNetwork=${NavStateManager.commaNetwork} " +
                "connected=${NavStateManager.isConnected}")
        Thread({ feed(ctx, dest, action) }, "bg-route-feed").start()
    }

    private fun feed(
        ctx: Context,
        dest: NavDestination,
        action: BackgroundRouteFeedPolicy.Action
    ) {
        try {
            val route = if (action == BackgroundRouteFeedPolicy.Action.FETCH_AND_FEED) {
                fetchRoute(ctx, dest) ?: return
            } else {
                NavStateManager.phoneRouteForActiveTrip()
                    ?: fetchRoute(ctx, dest) ?: return
            }
            // Destination may have changed while fetching.
            val current = NavStateManager.activeDestination
                ?: NavStateManager.queuedDestination
            if (current?.isSameAs(dest) != true) {
                ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                    "bg route feed: destination changed, not feeding ${dest.name}")
                return
            }
            val ip = NavStateManager.commaIp ?: return
            val revision = NavStateManager.sgRevision
            val (code, resp) = SgGalaxyClient(
                SgGalaxyClient.baseUrlFor(ip)
            ).postPhoneTrip(PhoneTrip.payload(route, dest, revision))
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "bg route feed phone-trip to comma: HTTP $code" +
                    (resp?.optString("error")?.takeIf { it.isNotBlank() }
                        ?.let { " $it" } ?: ""))
            val stillCurrent = (NavStateManager.activeDestination
                ?: NavStateManager.queuedDestination)?.isSameAs(dest) == true
            if (code in 200..299 && stillCurrent) {
                NavStateManager.phoneTripDestination = dest
                NavStateManager.isPhoneOnlyNav = false
                NavStateManager.notifyChanged()
                handler.post { stopService(ctx, "route fed") }
            }
        } catch (e: Exception) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "bg route feed failed: ${e.message}")
        } finally {
            inFlight.set(false)
        }
    }

    private fun fetchRoute(ctx: Context, dest: NavDestination): RouteOption? {
        val loc = lastKnownLocation(ctx)
        if (loc == null) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "bg route feed: no phone location yet for ${dest.name}")
            return null
        }
        val (googleKey, gateReason) = PhoneGoogle.keyAndGateReason()
        val mapboxToken = MapSourceChoice.effectiveMapboxToken()
        val plan = PhoneSourceOrder.routingPlan(
            commaGuiding = false,
            googleUsable = googleKey != null,
            mapboxUsable = mapboxToken != null,
            phoneDataAllowed = true
        )
        if (plan.isEmpty()) {
            PhoneGoogle.journalGateReason("bg route", gateReason)
            return null
        }
        ConnectionJournal.record(ConnectionJournal.CAT_HTTP,
            "bg route feed fetch start: plan=$plan dest=${dest.name}")
        val fetched = NavigationManager().fetchPhoneRoute(
            loc.latitude, loc.longitude, dest.latitude, dest.longitude,
            plan, googleKey, mapboxToken
        )
        if (fetched == null) {
            ConnectionJournal.record(ConnectionJournal.CAT_HTTP,
                "bg route feed fetch failed: " +
                    (NavigationManager.lastPhoneRouteError ?: "no route"))
            return null
        }
        val current = NavStateManager.activeDestination
            ?: NavStateManager.queuedDestination
        if (current?.isSameAs(dest) == true) {
            // New route not yet confirmed by comma: clear fed
            // marker so a failed post retries (review r1 #2).
            NavStateManager.phoneTripDestination = null
            NavStateManager.setPhoneRoute(fetched, dest)
            ConnectionJournal.record(ConnectionJournal.CAT_HTTP,
                "bg route feed route installed: " +
                    "${fetched.distanceMiles}mi ${fetched.durationMin}min")
        }
        return fetched
    }

    internal fun hasLocationPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(
            ctx, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

    internal fun onServiceDestroyed() { serviceRunning = false }

    private fun lastKnownLocation(ctx: Context): Location? {
        // Fresh phone fix first (comma snapshot GPS can be stale);
        // reject fixes older than 5 min (review r1 #6).
        if (hasLocationPermission(ctx)) {
            try {
                val lm = ctx.getSystemService(LocationManager::class.java)
                if (lm != null) {
                    val providers = mutableListOf(
                        LocationManager.GPS_PROVIDER,
                        LocationManager.NETWORK_PROVIDER
                    )
                    if (Build.VERSION.SDK_INT >= 31) {
                        providers.add(LocationManager.FUSED_PROVIDER)
                    }
                    val fresh = providers.mapNotNull { p ->
                        try { lm.getLastKnownLocation(p) } catch (_: Exception) { null }
                    }.filter {
                        System.currentTimeMillis() - it.time < 300_000L
                    }.maxByOrNull { it.time }
                    if (fresh != null) return fresh
                }
            } catch (_: Exception) {}
        }
        NavStateManager.currentGps?.takeIf { it.hasFix }?.let { gps ->
            return Location("comma-gps").apply {
                latitude = gps.latitude; longitude = gps.longitude
            }
        }
        return null
    }

    private fun startService(ctx: Context, dest: NavDestination) {
        if (serviceRunning) return
        if (!hasLocationPermission(ctx)) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "bg route feed FGS skipped: no location permission; feeding in-process")
            return
        }
        try {
            val intent = Intent(ctx, RouteFeedService::class.java)
                .putExtra(RouteFeedService.EXTRA_DEST, dest.name)
            ContextCompat.startForegroundService(ctx, intent)
            serviceRunning = true
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "bg route feed foreground service started")
        } catch (e: Exception) {
            // Background FGS restrictions: feed continues in-process
            // (Android Auto session keeps us alive in the car case).
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "bg route feed FGS start refused (${e.javaClass.simpleName}); " +
                    "feeding in-process")
        }
    }

    private fun stopService(ctx: Context, reason: String) {
        if (!serviceRunning) return
        serviceRunning = false
        try {
            ctx.stopService(Intent(ctx, RouteFeedService::class.java))
        } catch (_: Exception) {}
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "bg route feed foreground service stopped: $reason")
    }
}

/** Keeps the process alive while a background route feed is pending. */
class RouteFeedService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val dest = intent?.getStringExtra(EXTRA_DEST) ?: "destination"
        val nm = getSystemService(NotificationManager::class.java)
        if (nm?.getNotificationChannel(CHANNEL_ID) == null) {
            nm?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Navigation route feed",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("ParamAuto navigation")
            .setContentText("Sending route to comma: $dest")
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "bg route feed FGS startForeground refused: ${e.javaClass.simpleName}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        BackgroundRouteFeed.onServiceDestroyed()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_DEST = "dest"
        private const val CHANNEL_ID = "route_feed"
        private const val NOTIFICATION_ID = 4711
    }
}
