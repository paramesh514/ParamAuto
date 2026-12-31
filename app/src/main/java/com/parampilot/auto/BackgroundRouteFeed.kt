package com.parampilot.auto

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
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
 * post phone-trip so the comma guides offline.
 * TEMP 2026-12-14: location foreground service removed until the
 * Play Console FGS declaration is completed (Paramesh will sort
 * consent at home); feed runs in-process, which covers the
 * Android Auto session case. Re-add RouteFeedService +
 * FOREGROUND_SERVICE(_LOCATION) after declaration.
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
        commaLink: String?,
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
        val commaOffline =
            ConnectivityMatrix.isCommaOffline(commaLink, commaNetwork)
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

/**
 * TEMP 2026-12-14: location FGS removed until Play declaration;
 * in-process/AA feed only. Re-add after declaration.
 */
object BackgroundRouteFeed {
    private const val TICK_MS = 3_000L
    private var appContext: Context? = null
    private var started = false
    private val inFlight = AtomicBoolean(false)
    @Volatile private var lastAttemptAtMs = 0L
    @Volatile private var lastAttemptDestKey: String? = null
    @Volatile private var lastTickAtMs = 0L
    @Volatile private var lastLimitTriggerFp: String? = null
    @Volatile private var lastLimitRouteRef: RouteOption? = null
    @Volatile private var lastLimitGateJournaled: String? = null
    @Volatile private var lastCcGateJournaledKey: String? = null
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
            lastLimitTriggerFp = null
            lastLimitRouteRef = null
            lastLimitGateJournaled = null
            return
        }
        val key = destKey(dest)
        if (key != lastAttemptDestKey) {
            lastAttemptDestKey = key
            lastAttemptAtMs = 0L
        }
        val now = System.currentTimeMillis()
        val existingRoute = NavStateManager.phoneRouteForActiveTrip()
        // Speed limits (Param, 2026-12-15 "--" on car): the fetch
        // trigger lived only in MainActivity's ticker, paused when
        // the phone app is not foreground — car-entered navigation
        // never fetched. Trigger from this app-scoped tick for the
        // displayed route (comma-selected, else phone route);
        // maybeFetchRouteLimits self-gates (toggle/internet/
        // backoff/in-flight/same-route).
        val limitRoute = if (NavStateManager.usePhoneSpeedLimit &&
            NavStateManager.phoneInternet)
            NavStateManager.displayedRouteForLimits() else null
        // Journal the gate when no fetch can trigger: "--" with
        // no journal line was undiagnosable (2026-12-16 v95).
        val limitGate = when {
            !NavStateManager.usePhoneSpeedLimit -> "toggle-off"
            !NavStateManager.phoneInternet -> "no-phone-internet"
            limitRoute == null -> "no-displayed-route"
            limitRoute.points.size < 2 -> "route-too-short"
            else -> null
        }
        if (limitGate != lastLimitGateJournaled) {
            lastLimitGateJournaled = limitGate
            if (limitGate != null) ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "speed limits: bg fetch gated ($limitGate)")
        }
        if (limitRoute != null && limitRoute.points.size >= 2 &&
            !(limitRoute === lastLimitRouteRef &&
                NavStateManager.routeLimitSeries?.isComplete == true)) {
            val sameRef = limitRoute === lastLimitRouteRef
            lastLimitRouteRef = limitRoute
            val fp = if (sameRef) lastLimitTriggerFp
                else RouteFeatures.fingerprint(limitRoute.points)
            if (fp != null && fp != lastLimitTriggerFp) {
                lastLimitTriggerFp = fp
                ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                    "speed limits: bg trigger route=" +
                        if (limitRoute === existingRoute) "phone" else "comma")
            }
            CommaClient.getInstance(ctx).maybeFetchRouteLimits(limitRoute)
        }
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
        // Comma Connect mode: no phone route fetch/feed
        // (Paramesh 2026-12-26); speed-limit trigger above for
        // the comma displayed route still runs.
        if (!NavStateManager.phoneRoutingAllowed) {
            if (lastCcGateJournaledKey != key) {
                lastCcGateJournaledKey = key
                ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                    "phone routing gate: comma connect mode, " +
                        "bg phone route feed off dest=${dest.name}")
            }
            return
        }
        lastCcGateJournaledKey = null
        val selectedAt = NavStateManager.destinationSelectedAtMs
        val action = BackgroundRouteFeedPolicy.decide(
            hasDestination = true,
            destHasCoordinates = dest.hasCoordinates,
            commaConnected = NavStateManager.isConnected,
            commaNetwork = NavStateManager.commaNetwork,
            commaLink = NavStateManager.commaNetworks?.link,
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
        if (action == BackgroundRouteFeedPolicy.Action.NONE) return
        if (!inFlight.compareAndSet(false, true)) return
        lastAttemptAtMs = now
        if (offRoute) ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "bg route feed off-route reroute: dest=${dest.name}")
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "bg route feed: $action dest=${dest.name} " +
                "commaNetwork=${NavStateManager.commaNetwork} " +
                "link=${NavStateManager.commaNetworks?.link} " +
                "connected=${NavStateManager.isConnected}")
        Thread({ feed(ctx, dest, action) }, "bg-route-feed").start()
    }

    private fun feed(
        ctx: Context,
        dest: NavDestination,
        action: BackgroundRouteFeedPolicy.Action
    ) {
        var handedOff = false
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
            if (NavStateManager.commaIp.isNullOrBlank()) return
            // StarPort nav-push (2026-12-18): post through the
            // shared serialized phone-trip executor, never directly
            // on this thread — a direct post raced MainActivity's
            // enqueue and sent the full route twice back-to-back
            // over the comma's shared radio. enqueuePhoneTrip
            // journals the HTTP result and sets phoneTripDestination
            // on success; inFlight clears when it completes.
            NavStateManager.enqueuePhoneTrip(route, dest, "bg-route") {
                inFlight.set(false)
            }
            handedOff = true
        } catch (e: Exception) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "bg route feed failed: ${e.message}")
        } finally {
            if (!handedOff) inFlight.set(false)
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
            phoneDataAllowed = true,
            enabled = NavStateManager.phoneDirectionProviders,
            order = NavStateManager.phoneProviderOrder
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
}
