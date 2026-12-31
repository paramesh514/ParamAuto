package com.parampilot.auto

import android.content.Context
import android.graphics.Rect
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarText
import androidx.car.app.model.Distance
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.car.app.navigation.model.Lane
import androidx.car.app.navigation.model.LaneDirection
import androidx.car.app.navigation.model.Maneuver
import androidx.car.app.navigation.model.Destination
import androidx.car.app.navigation.model.Trip
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.car.app.navigation.model.Step
import androidx.car.app.navigation.model.TravelEstimate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.time.ZonedDateTime
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Authentic Android Auto Navigation Screen:
 * - Direct Mapbox vector/traffic map projection via [CarMapRenderer]
 * - Cockpit HUD on car display: Digital Speedometer, US MUTCD Speed Limit badge, Rotating Compass, 12V Power
 * - [SearchScreen] idle-only (no Search button while navigating)
 * - Full [NavigationTemplate] with active turn cues, remaining distance, ETA, and speed/limit
 * - 100% synchronized with phone app via [NavStateManager]
 */
class NavScreen(carContext: CarContext, private val client: CommaClient) :
    Screen(carContext), SurfaceCallback, DefaultLifecycleObserver {

    @Volatile
    private var latest: TelemetryPacket? = null

    @Volatile
    private var lastPacketAtMs: Long = 0

    @Volatile
    private var surfaceContainer: SurfaceContainer? = null
    private val mapRenderer = CarMapRenderer()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isDrawing = java.util.concurrent.atomic.AtomicBoolean(false)
    // HIGH (2026-12-12): read/written from the main, animator,
    // listener and render threads — must be atomic, not a plain var.
    private val redrawPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Last compact state the host template was synced to; a flip
     *  detected after a render forces a template rebuild so host
     *  controls/ETA never disagree with the surface (HIGH). */
    @Volatile
    private var lastCompactState: Boolean? = null

    @Volatile
    private var currentZoom: Double = DEFAULT_ZOOM
    @Volatile
    private var isNorthUp: Boolean = false

    /** Drag-pan offset from the vehicle anchor (CarPanPolicy).
     *  Written on the main thread by onScroll/onFling, read by
     *  the render thread. */
    @Volatile
    private var panOffset: CarPanPolicy.Offset = CarPanPolicy.ZERO
    private var flingVelocityX = 0f
    private var flingVelocityY = 0f
    private var locationManager: LocationManager? = null

    /** True while this screen holds a phone location subscription (see B7 handling below). */
    @Volatile
    private var phoneLocationSubscribed: Boolean = false

    /** One-shot guard for UsageCounters.init in onGetTemplate. */
    private var usageCountersInitialized: Boolean = false
    private var lastGeocodeAtMs: Long = 0
    private var isCarNavActive: Boolean = false
    private var lastTemplateInvalidateMs: Long = 0
    private var lastKnownCue: String? = null

    /** Last notice text computed for the car nav screen (Addendum
     * 142); a change forces a template rebuild so the card appears
     * and clears without waiting for a navigation event. */
    private var lastNoticeText: String? = ""
    private var lastPendingExternalSig: Int? = null
    private var lastHostActionsJournaled: String? = null

    /** I-37: notice text the driver dismissed; the same text
     * stays hidden, a changed notice shows again. */
    @Volatile private var dismissedNoticeText: String? = null

    /** Anti-flicker (2026-12-14 video): notice show/hide must
     *  persist NOTICE_HOLD_MS; heartbeat-edge flaps are suppressed
     *  instead of alternating notice/rail ~2x/s. */
    private val noticeStable = StableValue<String?>(StableValue.NOTICE_HOLD_MS)
    @Volatile private var noticeRecheckScheduled = false
    private val noticeRecheck = Runnable {
        noticeRecheckScheduled = false
        val settled = currentNoticeText()
        if (settled == null) dismissedNoticeText = null
        if (settled != lastNoticeText) {
            lastNoticeText = settled
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "car notice settled: ${settled ?: "none"} " +
                    "suppressedFlips=${noticeStable.suppressedFlips}")
        }
        drawMapOnSurface()
    }
    @Volatile private var modeRecheckScheduled = false
    private val modeRecheck = Runnable {
        modeRecheckScheduled = false
        drawMapOnSurface()
    }

    @Volatile
    private var interpolatedGps: GpsPosition? = null

    private val markerAnimator = VehicleMarkerAnimator { pos, bearing ->
        val raw = NavStateManager.currentGps
        interpolatedGps = GpsPosition(
            latitude = pos.latitude,
            longitude = pos.longitude,
            bearing = bearing.toDouble(),
            speed = raw?.speed ?: 0.0,
            hasFix = raw?.hasFix ?: true
        )
        drawMapOnSurface()
    }

    // Pre-cached CarIcon instances to prevent allocation and binding dropouts under IPC load
    private val searchIcon by lazy { CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_search)).build() }
    private val appIconStrip by lazy { ActionStrip.Builder().addAction(Action.APP_ICON).build() }
    /** Whether the last returned host template carries a
     *  TravelEstimate; gates the surface fallback ETA pill so
     *  host + surface ETA never both show/vanish (NF-2 merge).
     *  Default true: no fallback flash before first template. */
    @Volatile private var lastHostEstimatePresent: Boolean = true
    private var lastLaneJournalText: String? = null
    private val NAV_CARD_BG: CarColor = CarColor.createCustom(
        GoogleMapsLook.NAV_GREEN, GoogleMapsLook.NAV_GREEN_DEEP
    )
    // ETA text foreground: MUST be a standard CarColor.
    // TravelEstimate remaining-time/distance colors validate
    // STANDARD_ONLY and throw IllegalArgumentException on
    // createCustom — that throw stripped BOTH host cards
    // (bare fallback template) whenever an estimate existed:
    // v95 photo, direction card missing + surface fallback ETA.
    private val NAV_ETA_TEXT: CarColor = CarColor.GREEN
    private val homeIcon by lazy { CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_home)).build() }
    private val workIcon by lazy { CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_work)).build() }

    private var deviatedAtMs = 0L
    private val autoRecenterRunnable = Runnable {
        if (AutoRecenterPolicy.shouldFire(
                deviatedAtMs, android.os.SystemClock.elapsedRealtime(),
                isTracking = !isViewDeviated(), overviewActive = false
            )
        ) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV, "auto re-center (car): 10s after deviation"
            )
            recenter()
        }
    }

    private fun isViewDeviated(): Boolean =
        kotlin.math.abs(currentZoom - DEFAULT_ZOOM) > 0.1 || isNorthUp ||
            panOffset.isDeviated

    /** Zoom/north deviation: auto re-center in ~10 s unless the
     *  user re-centers first (Param, 2026-12-14). */
    private fun scheduleAutoRecenter() {
        if (!isViewDeviated()) {
            deviatedAtMs = 0L
            mainHandler.removeCallbacks(autoRecenterRunnable)
            return
        }
        deviatedAtMs = android.os.SystemClock.elapsedRealtime()
        mainHandler.removeCallbacks(autoRecenterRunnable)
        mainHandler.postDelayed(autoRecenterRunnable, AutoRecenterPolicy.DELAY_MS)
    }

    private fun recenter() {
        deviatedAtMs = 0L
        mainHandler.removeCallbacks(autoRecenterRunnable)
        stopFling()
        mainHandler.removeCallbacks(panJournalRunnable)
        panOffset = CarPanPolicy.ZERO
        currentZoom = DEFAULT_ZOOM
        isNorthUp = false
        NavStateManager.sharedZoom = currentZoom
        NavStateManager.sharedNorthUp = false
        drawMapOnSurface()
        CarToast.makeText(carContext, "Re-centered", CarToast.LENGTH_SHORT).show()
    }

    private val carNavCallback = object : androidx.car.app.navigation.NavigationManagerCallback {
        override fun onStopNavigation() {
            // Host ETA X (the only close control; our duplicate X
            // was removed 2026-12-19): same instant cancel as the
            // phone X — local teardown now, comma clear in the
            // background. Previously this parked the claim and
            // cancelled nothing, so pressing X appeared to hang.
            mainHandler.post {
                NavigationNotification.cancel(carContext)
                val foreground = lifecycle.currentState
                    .isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
                if (EndRouteFlow.hostStopIsUserCancel(
                        foreground,
                        NavStateManager.activeDestination != null ||
                            NavStateManager
                                .hasConfirmedExternalCommaDestination(),
                        isCarNavActive, hostStopped)) {
                    ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                        "host ETA X: onStopNavigation -> instant cancel")
                    etaCloseTapped()
                } else {
                    // Another app took turn-by-turn (NF-5): park
                    // claim, comma route survives.
                    stopNavigationFromHost()
                }
            }
        }

        override fun onAutoDriveEnabled() {
            // NF-7 test drive (Car App Quality): the host (DHU
            // AUTO_DRIVE, Play reviewers) asks the app to simulate
            // drives to chosen destinations. The mode has no
            // disable callback — it stays for the session; the
            // simulation starts when a destination is chosen, or
            // immediately when one is already active.
            mainHandler.post {
                autoDriveEnabled = true
                maybeStartAutoDriveSimulation()
            }
        }
    }

    /** Coalesces bursts of state notifications into one main-thread
     *  handling pass; the handler reads the latest state when it
     *  runs, so skipping a queued duplicate loses nothing. */
    private val navListenerQueued = java.util.concurrent.atomic.AtomicBoolean(false)

    private val navListener: () -> Unit = {
        // HIGH (2026-12-12): NavStateManager notifies from background
        // telemetry threads, but the handler below reads/mutates
        // screen state (isCarNavActive, lastKnownCue, lastNoticeText,
        // hostStopped, location subscription) that main-thread code
        // also owns. Marshal the whole pass onto the main thread.
        if (navListenerQueued.compareAndSet(false, true)) {
            mainHandler.post {
                navListenerQueued.set(false)
                handleNavStateChanged()
            }
        }
    }

    /** Local destination OR external Comma Connect ROUTING
     *  (dest set on comma/connect app): both are car navigation.
     *  WAITING is not — idle Search/Home/Work stay (124). */
    private fun hasCarNav(): Boolean =
        if (NavStateManager.commaConnectMode) {
            // Mode: car nav only when comma is ROUTING;
            // waiting keeps idle Search/Home/Work, no phone ETA.
            NavStateManager.commaConnectDisplayDecision().showBanner
        } else {
            NavStateManager.activeDestination != null
        }

    private fun handleNavStateChanged() {
        // A queued pass can land after onDestroy removed the listener.
        if (lifecycle.currentState == androidx.lifecycle.Lifecycle.State.DESTROYED) return
        ensureBlinkerBlinkTicker()
        // Telemetry/GPS state changed: keep the phone GPS subscription in
        // sync with comma GPS freshness (unsubscribe while it's fresh).
        updatePhoneLocationSubscription()
        PhoneGpsFeeder.stopIfNothingNeedsSharing("navigation ended (car listener)")

        val hasNav = hasCarNav()
        if (!hasNav) NavigationNotification.cancel(carContext)
        var forceInvalidate = false

        if (!hasNav && hostStopped) {
            // The comma route ended while the host had us parked:
            // the park is over, the next route claims normally.
            hostStopped = false
        }

        if (hasNav != isCarNavActive && !(hasNav && hostStopped)) {
            isCarNavActive = hasNav
            forceInvalidate = true
            mainHandler.post {
                try {
                    val carNavManager = carContext.getCarService(androidx.car.app.navigation.NavigationManager::class.java)
                    if (hasNav) {
                        carNavManager.navigationStarted()
                    } else {
                        carNavManager.navigationEnded()
                    }
                } catch (e: Exception) {
                    Log.w("NavScreen", "Car NavigationManager state sync failed: ${e.message}")
                }
            }
        }

        // NF-7: in test-drive mode, a destination becoming active
        // starts its simulated drive.
        if (autoDriveEnabled && NavStateManager.activeDestination != null &&
            (!SimulationEngine.isSimulating || simulatingDefaultDestination)
        ) {
            mainHandler.post { maybeStartAutoDriveSimulation() }
        }

        val currentCue = NavStateManager.activeTurnCue
        if (currentCue != lastKnownCue) {
            lastKnownCue = currentCue
            forceInvalidate = true
        }

        // Addendum 142: a notice change (queued destination set or
        // cleared, internet lost or regained) rebuilds the template
        // so the MessageInfo card tracks reality on its own.
        val noticeText = currentNoticeText()
        if (noticeText != lastNoticeText) {
            lastNoticeText = noticeText
            forceInvalidate = true
        }
        val pendingSig = NavStateManager
            .pendingExternalCommaOffer()?.signature
        if (pendingSig != lastPendingExternalSig) {
            if (pendingSig != null) {
                CarToast.makeText(carContext,
                    "Comma has a destination — Resume or Clear",
                    CarToast.LENGTH_LONG).show()
            }
            lastPendingExternalSig = pendingSig
            forceInvalidate = true
        }

        // Vehicle marker: animate toward the layer-2 drawing
        // position (DrawingPosition) — the comma fix while it is
        // available, the phone fix when it is not (Param,
        // 2026-11-06). Re-evaluated on every state change and on
        // every phone fix (see the location listener).
        updateDrawingPosition()

        val now = System.currentTimeMillis()
        val shouldInvalidate = forceInvalidate || (hasNav && (now - lastTemplateInvalidateMs >= 1000L))

        // Already on the main thread (see navListener).
        drawMapOnSurface()
        val resumed = lifecycle.currentState.isAtLeast(
            androidx.lifecycle.Lifecycle.State.RESUMED
        )
        if (shouldInvalidate && resumed) {
            lastTemplateInvalidateMs = now
            try { invalidate() } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        } else if (!resumed && hasNav) {
            // Backgrounded: host won't call onGetTemplate, keep
            // NF-3 TBT notification fresh directly.
            syncTbtNotification()
        }
    }

    /** Latest phone fix + its wall-clock time, for [DrawingPosition]. */
    private var lastPhoneFix: GpsPosition? = null
    private var lastPhoneFixAtMs = 0L

    /**
     * The one drawing-position evaluation (Param, 2026-11-06):
     * comma fix while available, phone fix when the comma fix is
     * missing or older than DrawingPosition.COMMA_AVAILABLE_MS —
     * phone only while the "Use phone location" toggle allows it.
     * Called from the state listener (comma updates) and from the
     * phone location listener (phone updates), so whichever source
     * is fresener drives the marker. Simulation keeps its own feed.
     */
    private fun updateDrawingPosition() {
        if (SimulationEngine.isSimulating) {
            NavStateManager.currentGps?.let { g ->
                if (g.hasFix) {
                    markerAnimator.animateTo(
                        org.maplibre.android.geometry.LatLng(g.latitude, g.longitude),
                        g.bearing.toFloat(),
                        NavStateManager.speedMs
                    )
                }
            }
            return
        }
        val now = System.currentTimeMillis()
        val pkt = NavStateManager.latestPacket
        val commaAgeMs = when {
            pkt == null -> null
            pkt.timestamp > 0.0 -> now - (pkt.timestamp * 1000.0).toLong()
            NavStateManager.lastPacketReceivedAtMs > 0L -> now - NavStateManager.lastPacketReceivedAtMs
            else -> null
        }
        val phoneAgeMs = if (lastPhoneFixAtMs > 0L) now - lastPhoneFixAtMs else null
        val choice = DrawingPosition.choose(
            comma = pkt?.gps,
            commaAgeMs = commaAgeMs,
            phone = lastPhoneFix,
            phoneAgeMs = phoneAgeMs,
            // Phone position is the phone's own navigation data —
            // allowed on every transport (Addendum 176); the
            // freshness arbitration in choose() still prefers the
            // comma's fix when it is current.
            phoneAllowed = NavStateManager.usePhoneLocation
        ) ?: return
        val speed = if (choice.gps.speed > 0.0) choice.gps.speed else NavStateManager.speedMs
        markerAnimator.animateTo(
            org.maplibre.android.geometry.LatLng(choice.gps.latitude, choice.gps.longitude),
            choice.gps.bearing.toFloat(),
            speed
        )
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            if (SimulationEngine.isSimulating) return
            // Record for the drawing choice before any early return:
            // the drawing fallback needs the freshest phone fix even
            // while the comma state writes below take another path.
            lastPhoneFix = GpsPosition(
                latitude = loc.latitude,
                longitude = loc.longitude,
                bearing = if (loc.hasBearing()) loc.bearing.toDouble() else (lastPhoneFix?.bearing ?: 0.0),
                speed = if (loc.hasSpeed()) loc.speed.toDouble() else 0.0,
                hasFix = true
            )
            lastPhoneFixAtMs = if (loc.time > 0L) loc.time else System.currentTimeMillis()
            if (!loc.hasAccuracy() || loc.accuracy <= 100f) {
                lastPhoneFix?.let { NavStateManager.notePhoneLocation(it) }
            }
            updateDrawingPosition()
            PhoneGpsFeeder.onLocation(loc)
            NavStateManager.notePhoneSpeed(loc)
            val pktNow = NavStateManager.latestPacket
            val commaFresh = NavStateManager.isConnected && pktNow?.gps?.hasFix == true &&
                NavStateManager.lastPacketReceivedAtMs > 0 &&
                (System.currentTimeMillis() - NavStateManager.lastPacketReceivedAtMs) < STALE_MS
            if (commaFresh) {
                return
            }
            val useLoc = NavStateManager.usePhoneLocation
            val useSpd = NavStateManager.usePhoneSpeed
            if (!useLoc && !useSpd && NavStateManager.currentGps != null) return

            val gps = GpsPosition(
                latitude = loc.latitude,
                longitude = loc.longitude,
                bearing = if (loc.hasBearing()) loc.bearing.toDouble() else (NavStateManager.currentGps?.bearing ?: 0.0),
                speed = if (useSpd && loc.hasSpeed()) loc.speed.toDouble() else 0.0,
                hasFix = true
            )
            if (useLoc || NavStateManager.currentGps == null) {
                NavStateManager.updateGps(if (useSpd) gps else gps.copy(speed = 0.0))
                reverseGeocodeStreet(loc.latitude, loc.longitude)
            } else if (useSpd) {
                NavStateManager.speedMs = gps.speed
                NavStateManager.notifyChanged()
            }
        }

        @Deprecated("Deprecated in API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    private fun reverseGeocodeStreet(lat: Double, lng: Double) {
        // Phone routing OFF: the current-street pill comes from the comma
        // maneuver street or stays blank — never from the phone Geocoder.
        if (!NavStateManager.usePhoneRoute) return
        val now = System.currentTimeMillis()
        if (now - lastGeocodeAtMs < 8000L) return
        lastGeocodeAtMs = now
        geocodeExecutor.execute {
            try {
                if (android.location.Geocoder.isPresent()) {
                    val geocoder = android.location.Geocoder(carContext, java.util.Locale.getDefault())
                    val list = geocoder.getFromLocation(lat, lng, 1)
                    if (!list.isNullOrEmpty()) {
                        val street = list[0].thoroughfare ?: list[0].subLocality ?: list[0].featureName
                        if (!street.isNullOrBlank()) {
                            // Fill only a blank: the comma's own street
                            // (written by the snapshot path) always wins
                            // over the phone's geocode (audit finding 18
                            // — the two used to overwrite each other).
                            if (NavStateManager.currentStreet.isNullOrBlank()) {
                                NavStateManager.currentStreet = street
                                mainHandler.post { drawMapOnSurface() }
                            }
                        }
                    }
                }
            } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        }
    }

    private var lastIdleInvalidateMs = 0L

    /** Last time the on-screen frame was persisted for the next
     *  session's seed (Addendum 153, B8). */
    private var lastFrameSaveMs = 0L

    /**
     * Persists the frame currently on screen as the next
     * session's seed (B8), throttled — plus a final save from
     * onDestroy. A frame is only worth seeding with the view it
     * belongs to, which the renderer reports via currentFrameInfo.
     */
    private fun saveLastCarFrame(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastFrameSaveMs < 30_000L) return
        val info = mapRenderer.currentFrameInfo() ?: return
        lastFrameSaveMs = now
        CarLastFrameCache.saveAsync(
            carContext.applicationContext,
            info.bitmap, info.lat, info.lng, info.zoom, info.source, info.isNight
        )
    }

    private var lastWaypointResolveFailMs: Long = 0L
    @Volatile private var waypointResolveInFlight: Boolean = false

    /**
     * Multi-stop advance on AA even when phone UI is stopped.
     * Peek + arm (r4 HIGH): the stop stays queued until it
     * actually starts. A coordinate-less stop is resolved through
     * the same search providers the car search uses; if it cannot
     * be resolved it is LEFT QUEUED (never silently dropped), the
     * claim is handed back for the phone, and AA retries after a
     * cooldown instead of toasting every second.
     */
    private fun advanceWaypointQueueCar() {
        // Cheap gate first (r4 medium): no prefs decode at 1Hz
        // when no arrival is waiting to advance.
        if (!NavStateManager.hasUnclaimedArrival()) return
        if (waypointResolveInFlight) return
        val now = System.currentTimeMillis()
        if (now - lastWaypointResolveFailMs < WAYPOINT_RESOLVE_RETRY_MS) return
        val ctx = carContext.applicationContext
        val stops = WaypointQueue.peek(ctx)
        val next = stops.firstOrNull() ?: return
        // A queued destination locks new starts: don't burn the
        // arrival claim on a start that cannot happen; retry on a
        // later tick once the queue clears.
        val queuedNow = NavStateManager.queuedDestination
            ?: DestinationQueue.loadEntry(ctx)?.displayDestination()
        if (queuedNow != null &&
            !queuedNow.name.equals(next.name, ignoreCase = true)
        ) return
        if (!NavStateManager.claimWaypointAdvance()) return
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV, "waypoint advance (car): ${next.name}"
        )
        if (next.hasCoords) {
            WaypointQueue.armRemainder(stops.drop(1), next.name)
            CarToast.makeText(carContext, "Next stop: ${next.name}", CarToast.LENGTH_LONG).show()
            startRoute(
                NavDestination(
                    name = next.name, placeName = next.name,
                    latitude = next.latitude!!, longitude = next.longitude!!,
                    source = "shared"
                )
            )
            return
        }
        waypointResolveInFlight = true
        Thread {
            val resolved = try {
                resolveStopForCar(next.name)
            } catch (e: Exception) {
                Log.w("NavScreen", "Waypoint resolve failed: ${e.message}")
                null
            }
            mainHandler.post {
                waypointResolveInFlight = false
                if (resolved != null && resolved.hasCoordinates) {
                    WaypointQueue.armRemainder(stops.drop(1), next.name)
                    CarToast.makeText(
                        carContext, "Next stop: ${next.name}", CarToast.LENGTH_LONG
                    ).show()
                    startRoute(resolved)
                } else {
                    // Leave the stop queued; phone can advance it
                    // via its picker, AA retries after cooldown.
                    lastWaypointResolveFailMs = System.currentTimeMillis()
                    NavStateManager.releaseWaypointAdvanceClaim()
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "waypoint advance (car): could not resolve " +
                            "'${next.name}', left queued for phone/retry"
                    )
                    CarToast.makeText(
                        carContext,
                        AaQualityPolicy.nextStopPhoneMessage(next.name),
                        CarToast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    /**
     * Resolves a coordinate-less stop name with the car search's
     * provider discipline (comma search when phone search is off,
     * else Google/Mapbox/Photon). Only a result WITH coordinates
     * counts — a comma suggestion startRoute cannot select is
     * treated as unresolved so the stop stays queued.
     */
    private fun resolveStopForCar(name: String): NavDestination? {
        val navManager = NavigationManager()
        val gps = NavStateManager.currentGps
        val scenario = ConnectivityMatrix.current()
        val results: List<NavDestination> = if (
            ConnectivityMatrix.useCommaSearch(scenario, NavStateManager.usePhoneSearch)
        ) {
            val endpoint = client.commaIp ?: NavStateManager.commaIp
            if (!endpoint.isNullOrBlank() && NavStateManager.isSgGalaxy) {
                navManager.searchPlacesCommaSg(
                    name, SgGalaxyClient.baseUrlFor(endpoint)
                )
            } else {
                emptyList()
            }
        } else {
            val (googleKey, googleGateReason) =
                PhoneGoogle.keyAndGateReason()
            if (googleKey == null) {
                PhoneGoogle.journalGateReason(
                    "car search", googleGateReason
                )
            }
            val google = if (googleKey != null) {
                navManager.searchPlacesGoogle(name, gps?.latitude, gps?.longitude, googleKey)
            } else {
                emptyList()
            }
            val token = client.mapboxToken ?: NavStateManager.mapboxToken
            when {
                google.isNotEmpty() -> google
                !token.isNullOrBlank() -> {
                    val r = navManager.searchPlaces(
                        name, gps?.latitude, gps?.longitude, token
                    )
                    if (r.isNotEmpty()) r else navManager.searchPlacesPhoton(
                        name, gps?.latitude, gps?.longitude
                    )
                }
                else -> navManager.searchPlacesPhoton(
                    name, gps?.latitude, gps?.longitude
                )
            }
        }
        val candidates = listOfNotNull(CommaPlaces.bestMatch(results, name)) + results
        return candidates.asSequence()
            .map { SearchCache.applyResolved(it) }
            .firstOrNull { it.hasCoordinates }
    }

    private val freshnessTicker = object : Runnable {
        override fun run() {
            // Presence expiry must tick on AA even when MainActivity
            // is stopped; flip notifies listeners -> redraw.
            NavStateManager.refreshCommaPresence()
            NavStateManager.evaluateFreshness()
            // Lockout gate advances on AA even with phone UI
            // stopped; transition notifies phone listeners.
            NavStateManager.refreshPhoneLockout()
            // Re-subscribe phone GPS if comma speed expired.
            updatePhoneLocationSubscription()
            advanceWaypointQueueCar()
            ensureBlinkerBlinkTicker()
            drawMapOnSurface()
            saveLastCarFrame()
            // Idle keep-alive (Param, 2026-11-06: "keep search zoom in
            // zoom out button always visible when navigation is not
            // active"): the Search action strip and the zoom map strip
            // are drawn by the HEAD UNIT, which fades them when the
            // template is not refreshed — and template refreshes are
            // packet-driven, so they stall exactly when the link is
            // slow (Bluetooth). While no navigation is active, refresh
            // the template every 3 s so the car's buttons stay up.
            if (NavStateManager.activeDestination == null) {
                val now = System.currentTimeMillis()
                if (now - lastIdleInvalidateMs >= 3000L) {
                    lastIdleInvalidateMs = now
                    invalidate()
                }
            }
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val muteListener: (VoiceGuidancePrefs.SoundMode) -> Unit = {
        mainHandler.post { drawMapOnSurface() }
    }

    /** Phase-aligned redraw while a blinker/BSM badge is
     *  blinking: the 1 s freshness ticker alone would land
     *  on the same blink phase every tick and freeze the
     *  badge (review r5). Self-stops when nothing blinks. */
    private var blinkTickerRunning = false
    private val blinkerBlinkTicker = object : Runnable {
        override fun run() {
            if (!BlinkerBsm.anyBlinking(
                    NavStateManager.blinkerBsmState()
                )) {
                blinkTickerRunning = false
                // Final redraw clears the last lit frame.
                drawMapOnSurface()
                return
            }
            drawMapOnSurface()
            mainHandler.postDelayed(
                this,
                BlinkerBsm.nextPhaseDelayMs(
                    System.currentTimeMillis()
                )
            )
        }
    }

    private fun ensureBlinkerBlinkTicker() {
        if (!lifecycle.currentState.isAtLeast(
                androidx.lifecycle.Lifecycle.State.STARTED) ||
            !BlinkerBsm.anyBlinking(
                NavStateManager.blinkerBsmState())) {
            stopBlinkerBlinkTicker()
            return
        }
        if (blinkTickerRunning) return
        blinkTickerRunning = true
        mainHandler.postDelayed(
            blinkerBlinkTicker,
            BlinkerBsm.nextPhaseDelayMs(
                System.currentTimeMillis()
            )
        )
    }

    private fun stopBlinkerBlinkTicker() {
        blinkTickerRunning = false
        mainHandler.removeCallbacks(blinkerBlinkTicker)
    }

    init {
        lifecycle.addObserver(this)
        NavStateManager.addListener(navListener)
        VoiceGuidancePrefs.addListener(muteListener)
    }

    override fun onCreate(owner: LifecycleOwner) {
        NavStateManager.appContext = carContext.applicationContext
        // App open/reopen (incl. session restart): restore a
        // running trip first, so the first template is the
        // navigation screen, never idle search.
        NavStateManager.restoreActiveDestination(carContext.applicationContext)
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "AA open: destination=${NavStateManager.activeDestination?.name ?: "none"} " +
                "compact=${mapRenderer.isCompactLast()}"
        )
        VoiceGuidanceController.start(carContext.applicationContext)
        CommaTileDiskCache.init(carContext.applicationContext)
        MapFrameDiskCache.init(carContext.applicationContext)
        // Last-frame seed (Addendum 153, B8): open on the previous
        // session's real map while the first fresh fetch runs —
        // the car counterpart of the phone's startup frame. Only a
        // frame whose day/night matches this session's is seeded.
        try {
            CarLastFrameCache.load(carContext.applicationContext)?.let { saved ->
                if (saved.source != CarMapRenderer.BitmapSource.NONE &&
                    saved.isNight == ThemeManager.isCarNightMode(carContext)
                ) {
                    mapRenderer.seedLastFrame(
                        saved.bitmap, saved.source, saved.lat, saved.lng, saved.zoom, saved.isNight
                    )
                }
            }
        } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        try {
            org.maplibre.android.MapLibre.getInstance(carContext.applicationContext)
        } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        try {
            carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
        } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        try {
            val carNavManager = carContext.getCarService(androidx.car.app.navigation.NavigationManager::class.java)
            carNavManager.setNavigationManagerCallback(carNavCallback)
            val hasNav = NavStateManager.activeDestination != null
            if (hasNav && !hostStopped) {
                isCarNavActive = true
                carNavManager.navigationStarted()
            }
        } catch (e: Exception) {
            Log.w("NavScreen", "Failed to register NavigationManagerCallback: ${e.message}")
        }
        startLocationUpdates()
        mainHandler.post(freshnessTicker)
        screenReady = true
        pendingExternalQuery?.let { query ->
            pendingExternalQuery = null
            pushSearchForQuery(query)
        }
        if (pendingOpenSearch) {
            pendingOpenSearch = false
            openSearchForUnreadableIntent()
        }
    }

    private fun startLocationUpdates() {
        try {
            val lm = carContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
            locationManager = lm

            // Seed immediately from last known location
            val lastLoc = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER)

            lastLoc?.let { loc ->
                if (NavStateManager.currentGps == null && !SimulationEngine.isSimulating) {
                    val gps = GpsPosition(
                        latitude = loc.latitude,
                        longitude = loc.longitude,
                        bearing = if (loc.hasBearing()) loc.bearing.toDouble() else 0.0,
                        speed = if (NavStateManager.usePhoneSpeed && loc.hasSpeed()) loc.speed.toDouble() else 0.0,
                        hasFix = true
                    )
                    NavStateManager.updateGps(gps)
                    reverseGeocodeStreet(loc.latitude, loc.longitude)
                }
            }

            updatePhoneLocationSubscription()
        } catch (e: Exception) {
            Log.w("NavScreen", "Location updates init failed: ${e.message}")
        }
    }

    private fun locationProviders(): List<String> {
        val providers = mutableListOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            providers.add(LocationManager.FUSED_PROVIDER)
        }
        return providers
    }

    /**
     * Phone GPS subscription management (review B7): while the comma's own
     * GPS fix is fresh — the latest telemetry packet is younger than
     * [STALE_MS] and carries a fix — the phone stays unsubscribed to save
     * battery. When the comma fix goes stale or disappears, the phone
     * subscription resumes. EXCEPTION (Param, 2026-11-06): while the
     * "Use phone location" toggle is on, the phone is the drawing
     * fallback and must already be live the moment the comma fix
     * ages out (DrawingPosition's bar is 2.5 s, tighter than
     * [STALE_MS]) — so the subscription then stays on regardless
     * of comma freshness. Evaluated on every NavStateManager change via
     * [navListener]; request/remove calls happen only on fresh<->stale
     * transitions. The listener itself is unchanged — it still
     * early-returns while comma GPS is fresh.
     *
     * Freshness is judged from latestPacket only: currentGps cannot be
     * used, because phone GPS writes also land there.
     */
    private fun updatePhoneLocationSubscription() {
        // AA session live: phone speed is a lockout source
        // whenever real comma speed is absent/stale, so the
        // subscription stays available regardless of toggles;
        // it only unsubscribes below while comma GPS + real
        // comma speed are both fresh.
        val pkt = NavStateManager.latestPacket
        val gps = pkt?.gps
        val commaGpsFresh = pkt != null && gps != null && gps.hasFix && pkt.timestamp > 0.0 &&
            (System.currentTimeMillis() - (pkt.timestamp * 1000.0).toLong()) < STALE_MS
        if (commaGpsFresh && NavStateManager.currentGps != null && !NavStateManager.usePhoneLocationToComma &&
            !NavStateManager.usePhoneLocation &&
            NavStateManager.hasFreshCommaSpeed()
        ) {
            removePhoneLocationUpdates()
        } else {
            requestPhoneLocationUpdates()
        }
    }

    private fun requestPhoneLocationUpdates() {
        if (phoneLocationSubscribed) return
        // Ticker retries this every 1s; without permission it
        // would throw/log per provider per second (review r5).
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                carContext,
                android.Manifest.permission.ACCESS_FINE_LOCATION
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        val lm = locationManager ?: return
        var anySubscribed = false
        for (p in locationProviders()) {
            try {
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, 1000L, 0f, locationListener, Looper.getMainLooper())
                    anySubscribed = true
                }
            } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        }
        if (anySubscribed) {
            phoneLocationSubscribed = true
        }
    }

    private fun removePhoneLocationUpdates() {
        if (!phoneLocationSubscribed) return
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        phoneLocationSubscribed = false
    }

    private val renderExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    override fun onResume(owner: LifecycleOwner) {
        // Reopen-to-navigation popping lives in ParamAutoSession
        // (this screen is stopped under Search/Routes, so its
        // onResume cannot pop them). Here just redraw.
        if (NavStateManager.activeDestination != null) {
            drawMapOnSurface()
            try { invalidate() } catch (_: Exception) {}
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        stopBlinkerBlinkTicker()
        mainHandler.removeCallbacks(autoRecenterRunnable)
        stopFling()
        if (isViewDeviated() && deviatedAtMs == 0L) {
            deviatedAtMs = android.os.SystemClock.elapsedRealtime()
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        ensureBlinkerBlinkTicker()
        if (isViewDeviated() && deviatedAtMs > 0L) {
            val remaining = (AutoRecenterPolicy.DELAY_MS -
                (android.os.SystemClock.elapsedRealtime() - deviatedAtMs))
                .coerceAtLeast(0L)
            mainHandler.removeCallbacks(autoRecenterRunnable)
            mainHandler.postDelayed(autoRecenterRunnable, remaining)
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        NavigationNotification.cancel(carContext)
        // A test-drive simulation belongs to this session's screen;
        // it does not outlive it.
        if (autoDriveEnabled && SimulationEngine.isSimulating) {
            SimulationEngine.stop()
        }
        // Final last-frame save for the next session's seed (B8).
        try { saveLastCarFrame(force = true) } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        try {
            val carNavManager = carContext.getCarService(androidx.car.app.navigation.NavigationManager::class.java)
            carNavManager.clearNavigationManagerCallback()
        } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        mainHandler.removeCallbacks(freshnessTicker)
        stopBlinkerBlinkTicker()
        mainHandler.removeCallbacks(pinchJournalRunnable)
        mainHandler.removeCallbacks(noticeRecheck)
        mainHandler.removeCallbacks(modeRecheck)
        mainHandler.removeCallbacks(autoRecenterRunnable)
        mainHandler.removeCallbacks(panJournalRunnable)
        mainHandler.removeCallbacks(configRedrawRunnable)
        stopFling()
        phoneLocationSubscribed = false
        locationManager = null
        NavStateManager.removeListener(navListener)
        VoiceGuidancePrefs.removeListener(muteListener)
        surfaceContainer = null
        try { renderExecutor.shutdownNow() } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        markerAnimator.cancel()
    }

    // ------------------------------------------------------------------------
    // SurfaceCallback (Mapbox Map projection on car display surface)
    // ------------------------------------------------------------------------

    private val surfaceLock = Any()

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        synchronized(surfaceLock) {
            surfaceContainer = container
        }
        // Seed the renderer's surface size synchronously and rebuild
        // the template (HIGH, 2026-12-12): starting in split-screen,
        // the visible-area callback can beat the first render, and
        // isCompactLast() then read a 0 size as non-compact — full
        // host controls + large ETA card over the compact surface,
        // with no later invalidate to correct it.
        mapRenderer.noteSurfaceSize(container.width, container.height)
        panOffset = CarPanPolicy.clamp(
            panOffset, container.width.toFloat(), container.height.toFloat())
        // New surface (open/reopen/full<->compact resize): force
        // the next render to re-sync host template with mode.
        lastCompactState = null
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "AA surface available ${container.width}x${container.height} " +
                "compact=${mapRenderer.isCompact(container.width.toFloat(), container.height.toFloat())} " +
                "destination=${NavStateManager.activeDestination?.name ?: "none"}"
        )
        drawMapOnSurface()
        try { invalidate() } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
    }

    /** Seeds the renderer size from the live container before an
     *  area-change invalidate, so the template's compact decision
     *  uses the real surface size even before the first render. */
    private fun noteContainerSize() {
        surfaceContainer?.let { mapRenderer.noteSurfaceSize(it.width, it.height) }
    }

    // Last journaled area rects: split-screen animations fire
    // area callbacks per frame; journal only actual changes.
    // Mode (compact/full) is logged authoritatively by render()
    // once surface size is known, not guessed here.
    private var lastJournaledVisibleArea: Rect? = null
    private var lastJournaledStableArea: Rect? = null

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        // I-47: full <-> split layout change (music app opening or
        // closing). Record the new visible area, redraw the surface
        // inside it and rebuild the template so the host re-lays
        // its own cards — handled, never thrown back at the host.
        try {
            mapRenderer.setVisibleArea(
                visibleArea.left, visibleArea.top, visibleArea.right, visibleArea.bottom
            )
            noteContainerSize()
            surfaceContainer?.let {
                panOffset = CarPanPolicy.clamp(
                    panOffset, it.width.toFloat(), it.height.toFloat())
            }
            if (visibleArea != lastJournaledVisibleArea) {
                lastJournaledVisibleArea = Rect(visibleArea)
                ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                    "AA visibleArea=$visibleArea")
            }
            drawMapOnSurface()
            invalidate()
        } catch (e: Exception) {
            Log.w("NavScreen", "Visible area change failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        try {
            mapRenderer.setStableArea(
                stableArea.left, stableArea.top, stableArea.right, stableArea.bottom
            )
            noteContainerSize()
            if (stableArea != lastJournaledStableArea) {
                lastJournaledStableArea = Rect(stableArea)
                ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                    "AA stableArea=$stableArea")
            }
            drawMapOnSurface()
            // Compact state can flip on the stable-area fallback;
            // rebuild the template so host controls/ETA follow.
            invalidate()
        } catch (e: Exception) {
            Log.w("NavScreen", "Stable area change failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) {
        // HIGH (2026-12-12): do NOT clear isDrawing/redrawPending
        // here. A render may still be in flight on renderExecutor;
        // clearing isDrawing let a new onSurfaceAvailable start a
        // second concurrent render racing it. Only the container
        // goes away; the in-flight render's finally releases
        // isDrawing and re-dispatches any pending redraw (which
        // no-ops if no new surface has arrived).
        stopFling()
        synchronized(surfaceLock) {
            surfaceContainer = null
        }
    }

    override fun onClick(x: Float, y: Float) {
        stopFling()
        val container = surfaceContainer
        val w = (container?.width ?: 800).toFloat()
        val h = (container?.height ?: 480).toFloat()
        // I-50/20c: fixed left control rail (surface-drawn by
        // CarMapRenderer); hit-test the same rects it draws. The
        // status/GPS pill slots above the buttons are not controls,
        // but a tap on one must not fall through to the map behind.
        if (mapRenderer.clearOffroadRect?.contains(x, y) == true) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "car clear force offroad tapped")
            clearForceOffroadFromCar()
            return
        }
        val compact = mapRenderer.isCompactLast()
        val noticeTarget = mapRenderer.noticeTarget()
        if (noticeTarget?.rect?.contains(x, y) == true) {
            dismissedNoticeText = noticeTarget.text
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "car notice dismissed: ${dismissedNoticeText ?: "none"}")
            drawMapOnSurface()
            return
        }
        // Left-gap layout: GPS/Net live once, as tappable
        // status-pill segments (GPS toggle / Net toast);
        // transport segment is status only. A pill tap must
        // not fall through to the map.
        val hit = mapRenderer.hitState()
        val statusHit = if (compact) null else
            hit.statusRects.firstOrNull { it.contains(x, y) }
        if (statusHit != null &&
            statusHit.button == CarRailButton.HOME) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "car status pill transport tapped (status only): " +
                    mapRenderer.statusSummary())
            return
        }
        val railHit = if (compact) null else
            hit.railRects.firstOrNull { it.contains(x, y) &&
                (it.button !in CarControlRail.NAV_ONLY_BUTTONS ||
                    NavStateManager.activeDestination != null) }
                ?: statusHit
        if (railHit == null && !compact && hit.moreExpanded) {
            if (hit.morePanelRect?.contains(x, y) == true) return
            mapRenderer.setMoreExpanded(false)
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "car More panel collapsed (tap outside)")
            drawMapOnSurface()
            return
        }
        if (railHit != null) {
            // Panel actions collapse the panel, except repeat-
            // tap controls (zoom/north) which keep it open.
            // Collapse + redraw AFTER the branch so branches
            // that only toast still clear the panel (review r1).
            val collapsePanel = railHit.button != CarRailButton.MORE &&
                !CarControlRail.keepsPanelOpen(railHit.button) &&
                hit.moreExpanded
            if (collapsePanel) mapRenderer.setMoreExpanded(false)
            try {
            when (railHit.button) {
                CarRailButton.HOME -> {
                    // Status only (Param, 2026-12-14): icon shows
                    // current transport; tap does not cycle it.
                    ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                        "rail transport status tapped (car): " +
                            "${NavStateManager.activeTransport} (no action)")
                }
                CarRailButton.GLOBE -> {
                    val state = mapRenderer.commaInternetState()
                    ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                        "rail Globe tapped (car): comma internet=${state.name.lowercase()}")
                    CarToast.makeText(
                        carContext,
                        when (state) {
                            CommaInternetState.State.ONLINE -> "Comma: internet connected"
                            CommaInternetState.State.OFFLINE -> "Comma: no internet"
                            CommaInternetState.State.UNKNOWN -> "Comma internet: unknown"
                        },
                        CarToast.LENGTH_SHORT
                    ).show()
                }
                CarRailButton.SATELLITE -> {
                    // Phone-to-comma GPS toggle, based on actual
                    // feeding state (icon colour source), persisted
                    // via client, validated before toasting "on"
                    // (review r1 high).
                    val enable = !PhoneGpsFeeder.isFeeding
                    val wasSharing = PhoneGpsFeeder.isSharingNow
                    val target = client.getEffectiveNavigationEndpoint()
                    if (enable && androidx.core.content.ContextCompat
                            .checkSelfPermission(
                                carContext,
                                android.Manifest.permission.ACCESS_FINE_LOCATION
                            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        CarToast.makeText(
                            carContext,
                            AaQualityPolicy.locationPermissionMessage(),
                            CarToast.LENGTH_LONG
                        ).show()
                        return
                    }
                    if (enable && (target.isNullOrBlank() ||
                            !HeartbeatTransport.phoneDataAllowed(
                                NavStateManager.activeTransport
                            ))
                    ) {
                        CarToast.makeText(
                            carContext,
                            "Phone GPS to comma unavailable (no comma link)",
                            CarToast.LENGTH_SHORT
                        ).show()
                    } else {
                        client.setUsePhoneLocationToComma(enable)
                        if (enable && !target.isNullOrBlank()) {
                            if (NavStateManager.activeDestination != null) {
                                PhoneGpsFeeder.startNavigationSession(target)
                            } else {
                                PhoneGpsFeeder.start(target)
                            }
                        } else if (!enable) {
                            PhoneGpsFeeder.stop("satellite toggled off (car)")
                        }
                        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                            "rail Satellite tapped (car): phone-to-comma GPS " +
                            if (enable) "on" else "off")
                        CarToast.makeText(
                            carContext,
                            when {
                                enable -> "Phone GPS fallback: on"
                                !wasSharing ->
                                    "Phone GPS fallback: off (comma GPS was active)"
                                else -> "Phone GPS to comma: off"
                            },
                            CarToast.LENGTH_SHORT
                        ).show()
                    }
                    drawMapOnSurface()
                }
                CarRailButton.MUTE -> {
                    val soundMode = VoiceGuidancePrefs.cycle(
                        carContext.applicationContext, VoiceGuidancePrefs.Source.CAR)
                    CarToast.makeText(
                        carContext,
                        "Sound: ${soundMode.label}",
                        CarToast.LENGTH_SHORT
                    ).show()
                    drawMapOnSurface()
                }
                CarRailButton.RECENTER -> {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV, "re-center tapped (car rail)"
                    )
                    recenter()
                }
                CarRailButton.ALTERNATE_ROUTES ->
                    etaActionTapped(CarEtaAction.ALTERNATE_ROUTES)
                CarRailButton.SEARCH -> {
                    ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                        "search tapped (car More panel)")
                    if (screenManager.top === this) {
                        screenManager.push(SearchScreen(carContext, client))
                    }
                }
                CarRailButton.PIN -> etaActionTapped(CarEtaAction.PIN)
                CarRailButton.MORE -> {
                    val expanded = !mapRenderer.moreExpanded()
                    mapRenderer.setMoreExpanded(expanded)
                    ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                        "car More tapped: panel " +
                            if (expanded) "expanded" else "collapsed")
                    drawMapOnSurface()
                }
                CarRailButton.ZOOM_IN -> stepZoom(1.0, "zoom in (car button)")
                CarRailButton.ZOOM_OUT -> stepZoom(-1.0, "zoom out (car button)")
                CarRailButton.COMPASS -> {
                    isNorthUp = !isNorthUp
                    NavStateManager.sharedNorthUp = isNorthUp
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "car heading mode toggled (compass): " +
                            if (isNorthUp) "north-up(user)" else "heading-up"
                    )
                    scheduleAutoRecenter()
                    drawMapOnSurface()
                    CarToast.makeText(
                        carContext,
                        if (isNorthUp) "Map: North Up" else "Map: Heading Up",
                        CarToast.LENGTH_SHORT
                    ).show()
                }
            }
            } finally {
                // Runs even on early return inside a branch;
                // skip redraw if a branch pushed another screen.
                if (collapsePanel && screenManager.top === this) {
                    drawMapOnSurface()
                }
            }
            return
        }
        // No-map Retry pill (Addendum 153, B2): when the source
        // plan failed and the map is showing its failure state,
        // the pill is a real button — tapping it re-runs the plan.
        val hasPosition = NavStateManager.currentGps != null ||
            NavStateManager.activeDestination != null
        if (mapRenderer.mapStatusKind(hasPosition) == MapLoadState.Kind.UNAVAILABLE &&
            mapRenderer.mapRetryRect(w, h).contains(x, y)
        ) {
            mapRenderer.retryMap()
            drawMapOnSurface()
            return
        }
        // I-56: tap an alternate route line to make it active.
        val gps = NavStateManager.currentGps
        val routes = NavStateManager.displayRoutes()
        if (!NavStateManager.routeSyncOutOfSync && gps != null && routes.size > 1) {
            // Renderer projects on an 800x480 virtual viewport at
            // integer zoom around the visible-area vehicle anchor —
            // mirror that here (agy review).
            val mpp = 156543.03 * kotlin.math.cos(Math.toRadians(gps.latitude)) /
                Math.pow(2.0, currentZoom.roundToInt().coerceIn(10, 18).toDouble())
            // Vehicle anchor is the visible area's centre now
            // (I-45/I-46), in the same 800x480 virtual units.
            val (baseAnchorX, baseAnchorY) = mapRenderer.vehicleAnchor(w, h)
            val anchorX = baseAnchorX + panOffset.x
            val anchorY = baseAnchorY + panOffset.y
            var dxM = (x / (w / 800.0) - anchorX / (w / 800.0)) * mpp
            var dyM = (y / (h / 480.0) - anchorY / (h / 480.0)) * mpp
            if (!isNorthUp) {
                val b = Math.toRadians(gps.bearing)
                val rx = dxM * kotlin.math.cos(b) - dyM * kotlin.math.sin(b)
                val ry = dxM * kotlin.math.sin(b) + dyM * kotlin.math.cos(b)
                dxM = rx; dyM = ry
            }
            // Route geometry is scaled by the rotation cover
            // around the anchor; unproject the same factor.
            val cover = mapRenderer.lastMapCover
            if (cover > 1f) { dxM /= cover; dyM /= cover }
            val tapLat = gps.latitude - dyM / 110540.0
            val tapLng = gps.longitude + dxM /
                (111320.0 * kotlin.math.cos(Math.toRadians(gps.latitude)))
            val alt = RouteTapPolicy.nearestAlternate(
                routes,
                NavStateManager.effectiveSelectedRouteId(),
                tapLat, tapLng,
                maxDistanceM = 48.0 * mpp / cover.coerceAtLeast(1f)
            )
            if (alt != null) {
                CarRouteSelection.select(carContext, client, alt) { invalidate() }
                drawMapOnSurface()
                return
            }
        }
        // No bottom-centre re-centre tap zone any more (20c): the
        // left rail's re-centre button, hit-tested above, is the
        // only re-centre control, and taps elsewhere on the map
        // must not silently reset zoom/orientation.
    }

    private val pinchJournalRunnable = Runnable {
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "pinch zoom (car): zoom=%.1f".format(java.util.Locale.US, currentZoom))
    }

    private fun stepZoom(delta: Double, label: String) {
        mainHandler.removeCallbacks(pinchJournalRunnable)
        val next = PinchZoom.clamp(currentZoom + delta)
        if (next == currentZoom) return
        currentZoom = next
        NavStateManager.sharedZoom = currentZoom
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "$label: zoom=%.1f".format(java.util.Locale.US, currentZoom))
        scheduleAutoRecenter()
        drawMapOnSurface()
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        stopFling()
        // Pinch in/out on the car surface (host forwards the
        // two-finger gesture here): proportional step via the
        // shared PinchZoom policy, same range as the phone.
        if (!PinchZoom.isPinch(scaleFactor)) return
        val next = PinchZoom.apply(currentZoom, scaleFactor)
        if (next == currentZoom) { scheduleAutoRecenter(); return }
        currentZoom = next
        NavStateManager.sharedZoom = currentZoom
        // Journal the settled zoom once the pinch stops.
        mainHandler.removeCallbacks(pinchJournalRunnable)
        mainHandler.postDelayed(pinchJournalRunnable, 800L)
        scheduleAutoRecenter()
        drawMapOnSurface()
    }

    private val panJournalRunnable = Runnable {
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "pan (car): offset=%.0f,%.0f".format(
                java.util.Locale.US, panOffset.x, panOffset.y))
    }

    private val flingRunnable = object : Runnable {
        override fun run() {
            val container = surfaceContainer
            if (container == null) {
                stopFling()
                scheduleAutoRecenter()
                return
            }
            val nowMs = android.os.SystemClock.elapsedRealtime()
            val frameMs = if (lastFlingAtMs == 0L) 16L
                else (nowMs - lastFlingAtMs).coerceIn(1L, 64L)
            lastFlingAtMs = nowMs
            val step = CarPanPolicy.flingStep(
                panOffset, flingVelocityX, flingVelocityY,
                container.width.toFloat(), container.height.toFloat(),
                frameMs = frameMs
            )
            val moved = step.offset != panOffset
            panOffset = step.offset
            flingVelocityX = step.velocityX
            flingVelocityY = step.velocityY
            if (moved) drawMapOnSurface()
            if (CarPanPolicy.flingAlive(flingVelocityX, flingVelocityY)) {
                mainHandler.postDelayed(this, 16L)
            } else {
                scheduleAutoRecenter()
                mainHandler.removeCallbacks(panJournalRunnable)
                mainHandler.postDelayed(panJournalRunnable, 800L)
            }
        }
    }

    private var lastFlingAtMs = 0L

    private fun stopFling() {
        mainHandler.removeCallbacks(flingRunnable)
        flingVelocityX = 0f
        flingVelocityY = 0f
        lastFlingAtMs = 0L
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        // Drag pan (2026-12-19: zoom worked, pan did not — this
        // override was missing, so the host's scroll events hit
        // the interface default and were dropped). Content
        // follows the finger; auto re-center after ~10 s like
        // zoom/north deviation, Recenter clears immediately.
        val container = surfaceContainer ?: return
        if (NavStateManager.currentGps == null &&
            NavStateManager.activeDestination == null) return
        val collapsedMore = mapRenderer.moreExpanded()
        if (collapsedMore) mapRenderer.setMoreExpanded(false)
        stopFling()
        val next = CarPanPolicy.applyScroll(
            panOffset, distanceX, distanceY,
            container.width.toFloat(), container.height.toFloat()
        )
        if (next == panOffset) {
            // Dragging against the clamp wall still counts as
            // holding the view: refresh the re-center timer.
            if (isViewDeviated()) scheduleAutoRecenter()
            if (collapsedMore) drawMapOnSurface()
            return
        }
        panOffset = next
        mainHandler.removeCallbacks(panJournalRunnable)
        mainHandler.postDelayed(panJournalRunnable, 800L)
        scheduleAutoRecenter()
        drawMapOnSurface()
    }

    override fun onFling(velocityX: Float, velocityY: Float) {
        if (surfaceContainer == null) return
        if (NavStateManager.currentGps == null &&
            NavStateManager.activeDestination == null) return
        flingVelocityX = CarPanPolicy.clampVelocity(velocityX)
        flingVelocityY = CarPanPolicy.clampVelocity(velocityY)
        if (!CarPanPolicy.flingAlive(flingVelocityX, flingVelocityY)) {
            stopFling()
            return
        }
        scheduleAutoRecenter()
        mainHandler.removeCallbacks(flingRunnable)
        lastFlingAtMs = 0L
        mainHandler.post(flingRunnable)
    }

    private fun drawMapOnSurface() {
        val container = surfaceContainer ?: return
        val surface = container.surface ?: return
        if (!surface.isValid) return

        if (!isDrawing.compareAndSet(false, true)) {
            redrawPending.set(true)
            return
        }

        // I-22: rejection must not leave isDrawing stuck.
        val submitted = runCatching {
        renderExecutor.execute {
            try {
                var currentSurface: android.view.Surface? = null
                var canvas: android.graphics.Canvas? = null

                synchronized(surfaceLock) {
                    val currentContainer = surfaceContainer ?: return@execute
                    val s = currentContainer.surface ?: return@execute
                    if (!s.isValid) return@execute
                    currentSurface = s

                    try {
                        canvas = try {
                            s.lockHardwareCanvas()
                        } catch (hwEx: Exception) {
                            s.lockCanvas(null)
                        }
                    } catch (e: Exception) {
                        Log.w("NavScreen", "surface lock failed: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }

                if (canvas == null || currentSurface == null) {
                    redrawPending.set(false)
                    return@execute
                }
                val targetCanvas: android.graphics.Canvas = canvas!!
                val activeSurface: android.view.Surface = currentSurface!!

                try {
                    val w = targetCanvas.width.toFloat()
                    val h = targetCanvas.height.toFloat()

                    // Interpolated GPS for smooth 60 FPS motion (Section 7.3)
                    val gps = interpolatedGps ?: NavStateManager.currentGps ?: latest?.gps
                    val dest = NavStateManager.activeDestination ?: latest?.destination
                    // Addendum 162: on phone guidance the rendered
                    // route is the phone-fetched one (shared layer-2
                    // state), not a straight line to the destination.
                    val route = NavStateManager.displayedRoute()
                    val speedMs = if (NavStateManager.speedMs > 0.0) NavStateManager.speedMs else (latest?.speedMs ?: 0.0)
                    val speedLimitMph = if (NavStateManager.speedLimitMph > 0) NavStateManager.speedLimitMph else (latest?.let { (it.speedLimit.limitMs * MS_TO_MPH).roundToInt() } ?: 0)
                    val power = NavStateManager.latestPower ?: latest?.power
                    val commaIp = NavStateManager.commaIp ?: client.commaIp
                    val token = MapSourceChoice.effectiveMapboxToken(client.mapboxToken ?: getSavedMapboxToken())
                    // Reactive ambient day/night state from vehicle CAN bus / ThemeManager (Section 7.1)
                    val isNight = ThemeManager.isCarNightMode(carContext)

                    mapRenderer.render(
                        canvas = targetCanvas,
                        w = w,
                        h = h,
                        gps = gps,
                        dest = dest,
                        route = route,
                        speedMs = speedMs,
                        speedLimitMph = speedLimitMph,
                        power = power,
                        commaIp = commaIp,
                        token = token,
                        isNight = isNight,
                        zoom = currentZoom,
                        isNorthUp = isNorthUp,
                        noticeText = currentNoticeText()?.takeIf { it != dismissedNoticeText },
                        // Suppress fallback when only telemetry
                        // destination exists (no active trip):
                        // its X would be unresponsive (r2).
                        hostEstimatePresent = lastHostEstimatePresent ||
                            NavStateManager.activeDestination == null,
                        panOffset = panOffset,
                        onNeedRedraw = { drawMapOnSurface() }
                    )

                    // Compact flip sync (HIGH, 2026-12-12): if this
                    // frame's compact state differs from what the
                    // host template was built with (e.g. the first
                    // render after a split-screen start), rebuild
                    // the template so host controls/ETA follow the
                    // surface instead of duplicating it.
                    if (mapRenderer.hasPendingModeChange() && !modeRecheckScheduled) {
                        modeRecheckScheduled = true
                        mainHandler.postDelayed(modeRecheck,
                            StableValue.MODE_HOLD_MS + 50L)
                    }
                    val compactNow = mapRenderer.isCompactLast()
                    if (compactNow != lastCompactState) {
                        lastCompactState = compactNow
                        mainHandler.post {
                            try { invalidate() } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                        }
                    }

                    // Only draw bottom RouteStrip if no native destination card is occluding it
                    if (route != null && dest == null) {
                        RouteStrip.draw(targetCanvas, w, h, route, gps, isNight, carContext.resources.displayMetrics.density)
                    }
                } finally {
                    synchronized(surfaceLock) {
                        if (activeSurface.isValid) {
                            try {
                                activeSurface.unlockCanvasAndPost(targetCanvas)
                            } catch (e: Exception) {
                                Log.w("NavScreen", "surface.unlockCanvasAndPost failed: ${e.message}")
                            }
                        }
                    }
                }
            } finally {
                isDrawing.set(false)
                if (redrawPending.getAndSet(false)) {
                    // Immediate re-dispatch (HIGH, 2026-12-12): the
                    // old fixed 80 ms delay capped coalesced marker
                    // animation / pinch-zoom redraws at ~12.5 FPS.
                    // The pending flag already coalesces bursts to
                    // one extra frame, paced by render cost itself.
                    drawMapOnSurface()
                }
            }
        }
        }
        if (submitted.isFailure) isDrawing.set(false)
    }

    private fun getSavedMapboxToken(): String? {
        return carContext.getSharedPreferences("comma_client", Context.MODE_PRIVATE)
            .getString("mapbox_token", null)
    }

    // ------------------------------------------------------------------------
    // Template generation
    // ------------------------------------------------------------------------

    /**
     * Builds a car-app Distance with the SAME unit rule as the phone
     * (DisplayUnits): feet under 528 ft, miles above — never raw meters,
     * which made the head unit show "1505.9 m" for a 0.9 mi leg.
     */
    private fun carDistance(meters: Double): Distance {
        val td = DisplayUnits.templateDistance(meters)
        return Distance.create(
            td.value,
            if (td.unit == DisplayUnits.TemplateUnit.FEET) Distance.UNIT_FEET else Distance.UNIT_MILES
        )
    }

    /**
     * True while the host has parked our navigation claim (another
     * app owns turn-by-turn). The comma route is untouched in this
     * state; see [stopNavigationFromHost].
     */
    // I-68: parked state survives screen recreation (stored on
    // NavStateManager); explicit selection clears it there.
    private var hostStopped: Boolean
        get() = NavStateManager.hostParkedNavigation
        set(value) { NavStateManager.hostParkedNavigation = value }

    /**
     * NF-7 test-drive mode (Car App Quality): true once the host
     * enables auto drive for this session. While set, a chosen
     * destination is driven by [SimulationEngine] — the same
     * engine the phone's demo trips use — instead of waiting on
     * the comma. The callback has no disable counterpart; the
     * mode lasts for the session and the simulation stops with
     * this screen.
     */
    private var autoDriveEnabled = false

    /** An external place query waiting for this screen to be ready to push its search screen (NF-6). */
    private var pendingExternalQuery: String? = null

    /** Addendum 186: an unreadable navigation intent waiting for this
     * screen to be ready, so its visible fallback (open the search)
     * can still happen once pushes are possible. */
    private var pendingOpenSearch = false

    /** True once this screen's lifecycle onCreate has run (the screen is attached and can push). */
    private var screenReady = false

    /**
     * Host-initiated stop (Param's fix, 2026-11-06): Android Auto
     * gives turn-by-turn to ONE app — when Google Maps starts
     * navigating, the host orders us to stop. That order used to
     * land in [stopNavigation], which clears the destination ON
     * THE COMMA: starting Maps killed the comma's route. The host
     * only owns the presentation claim, so this path releases
     * exactly that — navigationEnded() once, no comma clear, no
     * shared-state teardown, no feeder stop — and parks the claim
     * ([hostStopped]) so the state listener doesn't re-claim while
     * the other app navigates. The comma keeps its route; the
     * user's own End action still runs the confirmed clear.
     */
    private fun stopNavigationFromHost() {
        hostStopped = true
        if (isCarNavActive) {
            isCarNavActive = false
            try {
                val carNavManager = carContext.getCarService(androidx.car.app.navigation.NavigationManager::class.java)
                carNavManager.navigationEnded()
            } catch (e: Exception) {
                Log.w("NavScreen", "Failed to end car navigation on host stop: ${e.message}")
            }
        }
        drawMapOnSurface()
        try { invalidate() } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
    }

    /**
     * NF-7: starts the test-drive simulation toward the active
     * destination, when auto drive is on and no simulation is
     * already running. The selected route's points drive it when
     * a route is on screen; otherwise the engine's default drive.
     */
    private var simulatingDefaultDestination = false

    private fun maybeStartAutoDriveSimulation() {
        if (!autoDriveEnabled) return
        val active = NavStateManager.activeDestination
        if (SimulationEngine.isSimulating &&
            !(simulatingDefaultDestination && active != null &&
                active.name != SimulationEngine.DEFAULT_DESTINATION.name)
        ) return
        simulatingDefaultDestination = active == null
        // I-69: test-drive must start even with no comma and no
        // active destination (reviewer flow) — drive to the
        // engine's default destination without sending to a comma.
        val dest = active
            ?: SimulationEngine.DEFAULT_DESTINATION.also {
                NavStateManager.markDestinationSelected(it)
            }
        SimulationEngine.start(NavStateManager.commaSelectedRouteForActiveTrip()?.points, dest)
    }

    /**
     * Host configuration changed (e.g. car day/night flip): the
     * SYSTEM theme reads carContext.isDarkMode at draw/template
     * time, so rebuild the host template and redraw the surface
     * instead of waiting for the next telemetry tick. Posted to
     * the main thread: invalidate() is main-thread work, and
     * drawMapOnSurface() is itself thread-safe (atomic draw
     * guard + render executor).
     */
    fun onCarConfigurationChanged() {
        mainHandler.removeCallbacks(configRedrawRunnable)
        mainHandler.post(configRedrawRunnable)
    }

    private val configRedrawRunnable = Runnable {
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) {
            return@Runnable
        }
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "car configuration changed: invalidate + redraw " +
                "isDarkMode=${carContext.isDarkMode}")
        try { invalidate() } catch (e: Exception) {
            android.util.Log.w("ParamAuto",
                "Ignored failure: ${e.javaClass.simpleName}: ${e.message}")
        }
        drawMapOnSurface()
    }

    /**
     * NF-6 (Car App Quality): navigation requests from other apps
     * and the Assistant reach the car session as intents, handed
     * here by the session. A coordinate destination is sent on
     * through the same send + queue path a search selection uses;
     * a place query opens the search screen with the search
     * already run — the treatment the phone gives an external
     * query. Links stay the phone's to resolve; the car never
     * expands them.
     */
    fun handleNavigationIntent(intent: android.content.Intent?) {
        if (intent == null) return
        // Notification reopen / ACTION_MAIN: just return to nav,
        // never unreadable-search fallback.
        val navAction = intent.action in setOf(
            "androidx.car.app.action.NAVIGATE",
            "android.intent.action.NAVIGATE",
            android.content.Intent.ACTION_VIEW,
            android.content.Intent.ACTION_SEARCH,
            android.content.Intent.ACTION_SEND
        )
        if (!navAction && intent.data == null &&
            intent.getStringExtra(android.content.Intent.EXTRA_TEXT) == null &&
            intent.getStringExtra(android.app.SearchManager.QUERY) == null
        ) return
        // Addendum 186 + review fix: try every source in precedence
        // order and take the first that actually reads — a non-null
        // but blank or unreadable dataString must not shadow a valid
        // EXTRA_TEXT or SearchManager.QUERY riding in the same
        // intent. (Hosts may carry the place in the search query
        // extra instead of EXTRA_TEXT.)
        val fromData = intent.dataString?.let { SharedTextParser.parseNavigationUri(it) }
        val fromText = intent.getStringExtra(android.content.Intent.EXTRA_TEXT)
            ?.takeIf { it.isNotBlank() }
            ?.let { SharedTextParser.parse(it) }
        val fromQuery = intent.getStringExtra(android.app.SearchManager.QUERY)
            ?.takeIf { it.isNotBlank() }
            ?.let { SharedTextParser.parse(it) }
        // Only Coords and Query are dispatchable in the car — a
        // link subtype from a higher-precedence source must not
        // shadow a usable target in a lower one (delta review).
        val target = listOf(fromData, fromText, fromQuery)
            .firstOrNull { it is SharedTarget.Coords || it is SharedTarget.Query }
            ?: SharedTarget.Unreadable
        when (target) {
            is SharedTarget.Coords -> {
                // Review fix (Addendum 186): a dispatched intent
                // supersedes anything still parked for onCreate.
                pendingExternalQuery = null
                pendingOpenSearch = false
                sendExternalDestination(
                    NavDestination(
                        name = target.label ?: "Shared location",
                        placeName = target.label ?: "",
                        latitude = target.latitude,
                        longitude = target.longitude,
                        source = "assistant"
                    )
                )
            }
            is SharedTarget.Query ->
                if (screenReady) {
                    pushSearchForQuery(target.text)
                } else {
                    // The two parked outcomes are mutually exclusive:
                    // the latest intent wins (review fix).
                    pendingExternalQuery = target.text
                    pendingOpenSearch = false
                }
            else -> {
                // Addendum 186: never swallow a navigation intent
                // silently. Play's vc66 review failed the app with
                // "does not respond to a navigation intent" — an
                // unreadable request still gets a visible response:
                // the search opens so the place can be picked.
                Log.w("NavScreen", "Navigation intent not readable: ${intent.dataString}")
                if (screenReady) {
                    openSearchForUnreadableIntent()
                } else {
                    pendingOpenSearch = true
                    pendingExternalQuery = null
                }
            }
        }
    }

    /** Addendum 186: the visible fallback for an unreadable navigation intent. */
    private fun openSearchForUnreadableIntent() {
        CarToast.makeText(
            carContext,
            "Couldn't read that request — search for the place instead",
            CarToast.LENGTH_LONG
        ).show()
        try {
            screenManager.push(SearchScreen(carContext, client))
        } catch (e: Exception) {
            Log.w("NavScreen", "Failed to open search for unreadable intent: ${e.message}")
        }
    }

    /** Opens the car search with [query] already submitted. */
    private fun pushSearchForQuery(query: String) {
        val screen = SearchScreen(carContext, client)
        try {
            screenManager.push(screen)
            screen.onSearchSubmitted(query)
        } catch (e: Exception) {
            Log.w("NavScreen", "Failed to open search for external query: ${e.message}")
        }
    }

    /**
     * Sends an externally supplied coordinate destination (NF-6)
     * with the same bookkeeping as a search selection: the queued
     * destination exclusivity rule, the send itself, history,
     * the phone-GPS feeder session, and queue-on-failure.
     */
    private fun sendExternalDestination(dest: NavDestination) {
        val queuedNow = NavStateManager.queuedDestination
            ?: DestinationQueue.loadEntry(carContext)?.displayDestination()
        if (!DestinationQueue.blocksNewDestination(queuedNow, dest) &&
            startAthenaRoute(dest)
        ) return
        if (startStandaloneRoute(dest)) return
        if (queuedNow != null && !queuedNow.name.equals(dest.name, ignoreCase = true)) {
            CarToast.makeText(
                carContext,
                "A destination is already queued — it must be sent or cancelled before choosing another",
                CarToast.LENGTH_LONG
            ).show()
            return
        }
        NavStateManager.markDestinationSelected(dest)
        CarToast.makeText(carContext, "Sending ${dest.name}…", CarToast.LENGTH_SHORT).show()
        val feederTarget = client.getEffectiveNavigationEndpoint()
        if (NavStateManager.usePhoneLocationToComma && !feederTarget.isNullOrBlank()) {
            PhoneGpsFeeder.start(feederTarget)
        }
        Thread {
            val target = client.getEffectiveNavigationEndpoint()
            val ok = if (NavStateManager.isSgGalaxy) {
                NavigationManager().sendToCommaSg(
                    SgGalaxyClient.baseUrlFor(target), dest, NavStateManager.sgRevision
                )
            } else {
                NavigationManager().sendToComma(target, dest, client.getGalaxyCookie())
            }
            mainHandler.post {
                if (ok) {
                    if (!target.isNullOrBlank()) {
                        PhoneGpsFeeder.startNavigationSession(target)
                    }
                    if (NavStateManager.queuedDestination?.isSameAs(dest) == true) {
                        DestinationQueue.clear(carContext)
                        NavStateManager.queuedDestination = null
                        NavStateManager.queuedOutOfSync = false
                    }
                    NavStateManager.activeDestination = dest
                    NavStateManager.setNavClearedByUser(false)
                    NavStateManager.activeTurnCue = "Head toward ${dest.name}"
                    NavStateManager.notifyChanged()
                    NavigationManager.startNavigationRefresh { client.getEffectiveNavigationEndpoint() }
                    try {
                        val carNavManager = carContext.getCarService(androidx.car.app.navigation.NavigationManager::class.java)
                        carNavManager.navigationStarted()
                    } catch (e: Exception) {
                        Log.w("NavScreen", "Failed to start car navigation: ${e.message}")
                    }
                    CarToast.makeText(carContext, "Navigating to ${dest.name}", CarToast.LENGTH_SHORT).show()
                } else {
                    PhoneGpsFeeder.stopIfNothingNeedsSharing("car route send failed", includeEntry = true)
                    val outOfSync = DestinationQueue.sendWasAnswered(NavigationManager.lastSendCode)
                    DestinationQueue.save(carContext, dest)
                    NavStateManager.queuedDestination = dest
                    NavStateManager.queuedOutOfSync = outOfSync
                    NavStateManager.notifyChanged()
                    CarToast.makeText(
                        carContext,
                        CarScreenNotice.capForCar(
                            DestinationQueue.label(dest, outOfSync, NavStateManager.commaNetworks)
                        ),
                        CarToast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    /** ETA X (locked layout): cancel only the next destination
     *  in multi-destination and continue to the following stop;
     *  single destination ends the route. */
    private fun etaCloseTapped() {
        if (NavStateManager.endRouteState ==
            EndRouteConfidence.State.ENDING) return
        val stops = WaypointQueue.peek(carContext.applicationContext)
        when (EtaClosePolicy.decide(stops.size)) {
            EtaClosePolicy.Action.ADVANCE_TO_NEXT_STOP -> {
                ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                    "ETA X tapped (car): cancel next destination " +
                    "'${NavStateManager.activeDestination?.name}', " +
                    "continue to '${stops.first().name}' " +
                    "(${stops.size} stop(s) remain)")
                pendingAdvanceStops = stops
                stopNavigation(advanceToNextStop = true)
            }
            EtaClosePolicy.Action.END_ROUTE -> {
                ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                    "ETA X tapped (car): end route (no stops remain)")
                stopNavigation()
            }
        }
    }

    private fun clearForceOffroadFromCar() {
        val endpoint = NavStateManager.commaIp
        if (endpoint.isNullOrBlank()) return
        Thread {
            val outcome = ForceOffroadFlow.clearForceOffroad(
                SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint))
            )
            mainHandler.post {
                CarToast.makeText(
                    carContext, outcome.message, CarToast.LENGTH_LONG
                ).show()
                drawMapOnSurface()
            }
        }.start()
    }

    private fun etaActionTapped(action: CarEtaAction) {
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "ETA action tapped (car): ${action.name.lowercase()}")
        when (action) {
            CarEtaAction.ALTERNATE_ROUTES ->
                if (screenManager.top === this) {
                    screenManager.push(RoutesScreen(carContext, client))
                }
            CarEtaAction.PIN -> bookmarkHere()
        }
    }

    /** Stops to start immediately after an ETA-X local cancel. */
    @Volatile private var pendingAdvanceStops: List<WaypointQueue.Stop>? = null

    private fun stopNavigation(advanceToNextStop: Boolean = false) {
        if (NavStateManager.endRouteState ==
            EndRouteConfidence.State.ENDING) return
        val externalSig = NavStateManager.externalCommaSignatureToClear()
        if (externalSig != null && !advanceToNextStop &&
            !SimulationEngine.isSimulating) {
            NavStateManager.clearExternalCommaDestinationAsync(
                externalSig, carContext) { ok, message ->
                mainHandler.post {
                    CarToast.makeText(carContext,
                        if (ok) "Comma destination cleared"
                        else "Couldn't clear: $message",
                        CarToast.LENGTH_LONG).show()
                    invalidate()
                }
            }
            teardownNavigationUi()
            return
        }
        if (!advanceToNextStop) {
            pendingAdvanceStops = null
            WaypointQueue.clear(carContext.applicationContext)
        }
        // Simulated trips have no comma-side navigation to confirm against:
        // keep the immediate local teardown for them.
        if (SimulationEngine.isSimulating) {
            teardownNavigationUi()
            return
        }
        val queuedStop = NavStateManager.isActiveDestinationQueued()
        // Athena trip: background athena clear even with no Galaxy.
        if (!AthenaNavSender.sessionActive(carContext) &&
            !NavStateManager.commaConnectMode && EndRouteFlow.decide(
                commaConnected = !SimulationEngine.isSimulating &&
                    NavStateManager.isConnected,
                isQueued = queuedStop,
                snapshotConfirmed = NavStateManager.destinationSnapshotConfirmed,
                isStuck = NavStateManager.endRouteState ==
                    EndRouteConfidence.State.STUCK
            ) == EndRouteFlow.Action.LOCAL
        ) {
            // The comma holds nothing to clear (Param, 2026-12-05):
            // local navigation — ending it is a local teardown,
            // never a comma error.
            teardownNavigationUi()
            // Arm the reconnect STUCK check (agy round-7 F1)
            // when the comma may still hold this trip.
            if (!queuedStop) NavStateManager.noteLocalEndAwaitingReconnect()
            return
        }
        // Instant cancel (Param, 2026-12-19): local teardown +
        // next-stop advance NOW, comma clear in the background.
        // Generation gate skips the unscoped clear if a newer
        // destination was selected meanwhile; sends wait on it.
        val destName = NavStateManager.activeDestination?.name
            ?: NavStateManager.endRouteDestName
        NavStateManager.noteEndRouteStarted(destName)
        val (generation, clearLatch) =
            NavStateManager.beginBackgroundCommaClear()
        val endpoint = client.commaIp ?: GalaxyLinks.HOTSPOT_GATEWAY
        val sg = NavStateManager.isSgGalaxy
        val cookie = client.getGalaxyCookie()
        val isAthenaTrip = AthenaNavSender.sessionActive(carContext) ||
            NavStateManager.commaConnectMode
        try {
            teardownNavigationUi()
        } catch (e: Exception) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "cancel immediate (car) teardown error: ${e.message}")
        }
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "cancel immediate (car): '$destName' cleared locally, " +
            "comma clear in background gen=$generation")
        NavStateManager.executeBackgroundCommaClear(clearLatch) {
            val confirmed = try {
                if (isAthenaTrip) {
                    AthenaNavSender.clear(carContext.applicationContext).ok
                } else {
                    NavigationManager().clearCommaNavigationAuto(endpoint, cookie, sg)
                }
            } catch (e: Exception) {
                ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                    "background comma clear (car) error: ${e.message}")
                false
            }
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "background comma clear (car): confirmed=$confirmed sg=$sg")
            val showToast =
                NavStateManager.settleBackgroundClear(generation, confirmed)
            if (NavStateManager.destinationGeneration == generation &&
                NavStateManager.activeDestination == null) {
                mainHandler.post {
                    if (showToast) {
                        CarToast.makeText(
                            carContext,
                            EndRouteFlow.failureMessage(
                                NavigationManager.lastSendError),
                            CarToast.LENGTH_LONG
                        ).show()
                    }
                    drawMapOnSurface()
                    try { invalidate() } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                }
            }
        }
    }

    /** Immediate local teardown on cancel (comma clear follows in background). */
    private fun teardownNavigationUi() {
        // An ended route must not leave its offline queue entry
        // behind (agy review, 2026-12-05): it would resurrect the
        // destination on both surfaces, block new destinations, and
        // flush to the comma on the next connect.
        val active = NavStateManager.activeDestination
        if (active != null &&
            NavStateManager.queuedDestination?.isSameAs(active) == true
        ) {
            DestinationQueue.clear(carContext)
            NavStateManager.queuedDestination = null
            NavStateManager.queuedOutOfSync = false
        }
        NavigationManager.stopNavigationRefresh()
        NavStateManager.clear()
        PhoneGpsFeeder.stopIfNothingNeedsSharing("navigation ended on car", includeEntry = true)
        try {
            val carNavManager = carContext.getCarService(androidx.car.app.navigation.NavigationManager::class.java)
            carNavManager.navigationEnded()
            isCarNavActive = false
            hostStopped = false
        } catch (e: Exception) {
            Log.w("NavScreen", "Failed to end car navigation: ${e.message}")
        }
        val advanceStops = pendingAdvanceStops
        pendingAdvanceStops = null
        if (advanceStops.isNullOrEmpty()) {
            CarToast.makeText(carContext, "Navigation ended", CarToast.LENGTH_SHORT).show()
        }
        mainHandler.post {
            drawMapOnSurface()
            try { invalidate() } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        }
        // Advance synchronously (main thread) before the caller
        // starts the background clear, matching phone ordering.
        if (!advanceStops.isNullOrEmpty()) startWaypointStop(advanceStops)
    }

    /** Start the first of [stops] (ETA-X cancel advance): arm the
     *  remainder, resolve a coordinate-less stop through car
     *  search providers, leave it queued if unresolvable. */
    private fun startWaypointStop(stops: List<WaypointQueue.Stop>) {
        val next = stops.firstOrNull() ?: return
        val queuedNow = NavStateManager.queuedDestination
            ?: DestinationQueue.loadEntry(carContext)?.displayDestination()
        if (queuedNow != null &&
            !queuedNow.name.equals(next.name, ignoreCase = true)
        ) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "ETA X advance (car): queued destination blocks " +
                "'${next.name}', left queued")
            CarToast.makeText(
                carContext,
                "Next stop ${next.name} queued behind ${queuedNow.name}",
                CarToast.LENGTH_LONG
            ).show()
            return
        }
        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
            "ETA X advance (car): next stop ${next.name}")
        if (next.hasCoords) {
            WaypointQueue.armRemainder(stops.drop(1), next.name)
            CarToast.makeText(carContext, "Next stop: ${next.name}", CarToast.LENGTH_LONG).show()
            startRoute(
                NavDestination(
                    name = next.name, placeName = next.name,
                    latitude = next.latitude!!, longitude = next.longitude!!,
                    source = "shared"
                )
            )
            return
        }
        if (waypointResolveInFlight) return
        waypointResolveInFlight = true
        Thread {
            val resolved = try {
                resolveStopForCar(next.name)
            } catch (e: Exception) {
                Log.w("NavScreen", "Waypoint resolve failed: ${e.message}")
                null
            }
            mainHandler.post {
                waypointResolveInFlight = false
                if (resolved != null && resolved.hasCoordinates) {
                    WaypointQueue.armRemainder(stops.drop(1), next.name)
                    CarToast.makeText(
                        carContext, "Next stop: ${next.name}", CarToast.LENGTH_LONG
                    ).show()
                    startRoute(resolved)
                } else {
                    ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                        "ETA X advance (car): could not resolve " +
                        "'${next.name}', left queued for phone/retry")
                    CarToast.makeText(
                        carContext,
                        AaQualityPolicy.nextStopPhoneMessage(next.name),
                        CarToast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun bookmarkHere() {
        val pkt = NavStateManager.latestPacket ?: latest
        val dest = NavStateManager.activeDestination
        val label = when {
            pkt?.nav?.valid == true && pkt.nav.street.isNotEmpty() -> pkt.nav.street
            dest != null -> "En route to ${dest.name}"
            NavStateManager.currentStreet?.isNotEmpty() == true -> NavStateManager.currentStreet!!
            else -> "Driving"
        }
        Bookmarks.add(carContext, label, NavStateManager.currentGps ?: pkt?.gps)
        CarToast.makeText(carContext, "Bookmarked: $label", CarToast.LENGTH_SHORT).show()
    }


    /**
     * openpilot/sunnypilot Navigation (alpha) car send (Param,
     * 2026-12-25): same shared NavTargetPolicy as the phone.
     * Returns true when athena owns this destination (sent, failed
     * with a toast, or setup missing) so Galaxy/standalone paths
     * stand down.
     */
    private fun startAthenaRoute(dest: NavDestination): Boolean {
        if (SimulationEngine.isSimulating) return false
        val resolution = AthenaNavSender.resolution(carContext)
        if (resolution.target == NavTarget.GALAXY) {
            AthenaNavSender.clearSession(carContext)
            return false
        }
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "nav target=${resolution.target} (${resolution.reason}) car"
        )
        if (resolution.target == null || !dest.hasCoordinates) {
            CarToast.makeText(
                carContext,
                if (resolution.target == null) {
                    "openpilot destination not set up — phone Settings → " +
                        "Connectivity → Comma Connect" +
                        if (NavStateManager.commaConnectMode)
                            ". No phone route in Comma Connect."
                        else ""
                } else {
                    "Destination has no coordinates to send to comma"
                },
                CarToast.LENGTH_LONG
            ).show()
            startStandaloneFallback(dest)
            return true
        }
        val plan = NavTargetPolicy.collapseDestination(
            dest, WaypointQueue.peek(carContext.applicationContext)
        )
        NavStateManager.markDestinationSelected(dest)
        val generation = NavStateManager.destinationGeneration
        CarToast.makeText(
            carContext, "Sending ${plan.sendDest.name} to comma…",
            CarToast.LENGTH_SHORT
        ).show()
        val appContext = carContext.applicationContext
        Thread {
            val result = AthenaNavSender.send(appContext, plan.sendDest,
                isStale = {
                    NavStateManager.destinationGeneration != generation
                })
            mainHandler.post {
                if (NavStateManager.destinationGeneration != generation) {
                    return@post
                }
                if (result.ok) {
                    NavStateManager.isPhoneOnlyNav = false
                    NavStateManager.activeDestination = dest
                    NavStateManager.setNavClearedByUser(false)
                    if (!NavStateManager.commaConnectMode) {
                        NavStateManager.activeTurnCue =
                            "Head toward ${dest.name}"
                    }
                    NavStateManager.notifyChanged()
                    try {
                        val carNavManager = carContext.getCarService(
                            androidx.car.app.navigation.NavigationManager::class.java
                        )
                        carNavManager.navigationStarted()
                        isCarNavActive = true
                        hostStopped = false
                    } catch (e: Exception) {
                        Log.w("NavScreen",
                            "Failed to start car navigation: ${e.message}")
                    }
                    CarToast.makeText(
                        carContext,
                        plan.note ?: "Navigating to ${dest.name}",
                        CarToast.LENGTH_LONG
                    ).show()
                    drawMapOnSurface()
                    try { invalidate() } catch (_: Exception) { }
                } else {
                    CarToast.makeText(
                        carContext,
                        CarScreenNotice.capForCar(
                            result.userMessage + if (NavStateManager.commaConnectMode)
                                " Waiting for comma (no phone route)."
                            else " Navigating on phone."
                        ),
                        CarToast.LENGTH_LONG
                    ).show()
                    startStandaloneFallback(dest)
                }
            }
        }.start()
        return true
    }

    /** Local phone guidance when athena cannot take the trip.
     *  Never in Comma Connect mode (Paramesh 2026-12-26: no
     *  phone route until comma connect works): keep the
     *  destination waiting for comma guidance, read-back sync
     *  stays on, no phone cue/route/ETA. */
    private fun applyFallbackDestination(
        dest: NavDestination, phoneOnly: Boolean, cue: String?
    ) {
        NavStateManager.markDestinationSelected(dest)
        NavStateManager.isPhoneOnlyNav = phoneOnly
        NavStateManager.activeDestination = dest
        NavStateManager.setNavClearedByUser(false)
        NavStateManager.activeTurnCue = cue
        NavStateManager.notifyChanged()
    }

    private fun startStandaloneFallback(dest: NavDestination) {
        if (NavStateManager.commaConnectMode) {
            // Callers toast the reason (setup missing / send
            // failure + no phone route); dest waits here.
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "phone routing gate: comma connect mode, " +
                    "standalone phone fallback suppressed dest=${dest.name}")
            applyFallbackDestination(dest, phoneOnly = false, cue = null)
            return
        }
        NavStateManager.clearAthenaContact()
        AthenaNavSender.clearSession(carContext)
        applyFallbackDestination(
            dest, phoneOnly = true, cue = "Head toward ${dest.name}")
        try {
            val carNavManager = carContext.getCarService(
                androidx.car.app.navigation.NavigationManager::class.java
            )
            carNavManager.navigationStarted()
            isCarNavActive = true
            hostStopped = false
        } catch (e: Exception) {
            Log.w("NavScreen", "Failed to start car navigation: ${e.message}")
        }
        drawMapOnSurface()
        try { invalidate() } catch (_: Exception) { }
    }

    /** Standalone car navigation: no comma (or comma offline) —
     *  the phone navigates, nothing is sent or queued. */
    private fun startStandaloneRoute(dest: NavDestination): Boolean {
        // Comma Connect mode: never phone route (2026-12-26).
        if (NavStateManager.commaConnectMode) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "phone routing gate: comma connect mode, " +
                    "standalone car route suppressed dest=${dest.name}")
            return false
        }
        if (!dest.hasCoordinates || !PhoneOnlyNav.shouldNavigateStandalone(
                connectionMode = NavStateManager.connectionMode,
                commaConnected = NavStateManager.isConnected,
                commaNetwork = NavStateManager.commaNetwork,
                commaLink = NavStateManager.commaNetworks?.link,
                phoneInternet = NavStateManager.phoneInternet,
                simulating = SimulationEngine.isSimulating
            )
        ) return false
        PhoneGpsFeeder.stopEntrySession("standalone phone navigation")
        NavStateManager.markDestinationSelected(dest)
        NavStateManager.isPhoneOnlyNav = true
        NavStateManager.activeTurnCue = "Head toward ${dest.name}"
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "standalone car navigation to '${dest.name}', not sent to comma"
        )
        NavStateManager.notifyChanged()
        try {
            val carNavManager = carContext.getCarService(
                androidx.car.app.navigation.NavigationManager::class.java
            )
            carNavManager.navigationStarted()
            isCarNavActive = true
            hostStopped = false
        } catch (e: Exception) {
            Log.w("NavScreen", "Failed to start car navigation: ${e.message}")
        }
        CarToast.makeText(
            carContext, "Navigating on phone to ${dest.name}", CarToast.LENGTH_SHORT
        ).show()
        drawMapOnSurface()
        try { invalidate() } catch (_: Exception) { }
        return true
    }

    private fun startRoute(dest: NavDestination) {
        // Queue lock first (also for standalone): a queued
        // destination and a new standalone one must not coexist.
        val queuedNow = NavStateManager.queuedDestination
            ?: DestinationQueue.loadEntry(carContext)?.displayDestination()
        if (!DestinationQueue.blocksNewDestination(queuedNow, dest) &&
            startAthenaRoute(dest)
        ) return
        if (!DestinationQueue.blocksNewDestination(queuedNow, dest) &&
            startStandaloneRoute(dest)
        ) return
        if (DestinationQueue.blocksNewDestination(queuedNow, dest)) {
            CarToast.makeText(
                carContext,
                "A destination is already queued — it must be sent or cancelled before choosing another",
                CarToast.LENGTH_LONG
            ).show()
            return
        }
        NavStateManager.markDestinationSelected(dest)
        CarToast.makeText(carContext, "Sending ${dest.name}…", CarToast.LENGTH_SHORT).show()
        val feederTarget = client.getEffectiveNavigationEndpoint()
        if (NavStateManager.usePhoneLocationToComma && !feederTarget.isNullOrBlank()) {
            PhoneGpsFeeder.start(feederTarget)
        }
        Thread {
            val target = client.getEffectiveNavigationEndpoint()
            val sendOk = if (NavStateManager.isSgGalaxy) {
                NavigationManager().sendToCommaSg(
                    SgGalaxyClient.baseUrlFor(target), dest, NavStateManager.sgRevision
                )
            } else {
                val cookie = client.getGalaxyCookie()
                NavigationManager().sendToComma(target, dest, cookie)
            }
            // Param 2026-12-27: Galaxy Cloud first, then Comma
            // Connect official navigation API offline queue.
            var cloudFallbackResult: AthenaNavClient.Result? = null
            if (!sendOk &&
                NavStateManager.activeTransport ==
                NavStateManager.TransportType.CLOUD &&
                AthenaNavStore.create(carContext).isConfigured()
            ) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    TransportFallbackPolicy.destinationOrder(
                        ConnectivityMode.AUTO,
                        NavStateManager.TransportType.CLOUD,
                        commaConnectConfigured = true
                    ).journalLine() +
                        " car cloud destination send failed"
                )
                cloudFallbackResult = AthenaNavSender.send(
                    carContext, dest, cloudFallback = true
                )
            }
            mainHandler.post {
                if (cloudFallbackResult?.ok == true) {
                    NavStateManager.activeDestination = dest
                    NavStateManager.setNavClearedByUser(false)
                    NavStateManager.notifyChanged()
                    CarToast.makeText(
                        carContext,
                        cloudFallbackResult.userMessage,
                        CarToast.LENGTH_LONG
                    ).show()
                    drawMapOnSurface()
                    try { invalidate() } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                } else if (sendOk) {
                    // A live send of the queued destination itself
                    // clears the queue — it is no longer waiting.
                    if (NavStateManager.queuedDestination?.isSameAs(dest) == true) {
                        DestinationQueue.clear(carContext)
                        NavStateManager.queuedDestination = null
                        NavStateManager.queuedOutOfSync = false
                    }
                    // Confirmed: the entry feed becomes a navigation
                    // session and runs until navigation ends (Param,
                    // 2026-11-03).
                    if (!feederTarget.isNullOrBlank()) PhoneGpsFeeder.startNavigationSession(feederTarget)
                    NavStateManager.activeDestination = dest
                    NavStateManager.setNavClearedByUser(false)
                    NavStateManager.activeTurnCue = "Head toward ${dest.name}"
                    NavigationManager.startNavigationRefresh { client.getEffectiveNavigationEndpoint() }
                    try {
                        val carNavManager = carContext.getCarService(androidx.car.app.navigation.NavigationManager::class.java)
                        carNavManager.navigationStarted()
                        isCarNavActive = true
                        hostStopped = false
                    } catch (e: Exception) {
                        Log.w("NavScreen", "Failed to start car navigation: ${e.message}")
                    }
                    NavStateManager.notifyChanged()
                    CarToast.makeText(carContext, "Navigating to ${dest.name}", CarToast.LENGTH_SHORT).show()
                    drawMapOnSurface()
                    try { invalidate() } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                } else {
                    PhoneGpsFeeder.stopIfNothingNeedsSharing("car route send failed", includeEntry = true)
                    // Addendum 122/123: queue on ANY send failure —
                    // offline, or connected but not accepted (out of
                    // sync). The flush retries every 15 s while the
                    // comma is connected.
                    val outOfSync = DestinationQueue.sendWasAnswered(NavigationManager.lastSendCode)
                    val queued = dest.hasCoordinates && run {
                        DestinationQueue.save(carContext, dest)
                        NavStateManager.queuedDestination = dest
                        NavStateManager.queuedOutOfSync = outOfSync
                        NavStateManager.notifyChanged()
                        true
                    }
                    if (queued) {
                        CarToast.makeText(
                            carContext,
                            DestinationQueue.label(dest, outOfSync, NavStateManager.commaNetworks),
                            CarToast.LENGTH_LONG
                        ).show()
                    } else {
                        CarToast.makeText(
                            carContext,
                            "Destination NOT accepted by the comma — ${NavigationManager.lastSendError ?: "not connected"}",
                            CarToast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            // Phone-side routing removed: AA displays the comma's own route
            // from the SG snapshot (NavStateManager.activeRoutes).
        }.start()
    }

    override fun onGetTemplate(): Template {
        if (!usageCountersInitialized) {
            usageCountersInitialized = true
            try {
                UsageCounters.init(carContext)
            } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        }
        val prevHostEstimate = lastHostEstimatePresent
        val template = try {
            buildNavTemplate()
        } catch (e: Exception) {
            // No host ETA card in the fallback template: surface
            // fallback pill must show instead of vanishing.
            lastHostEstimatePresent = false
            Log.e("NavScreen", "Failed to build navigation template: ${e.message}", e)
            // Journal it: Logcat is stripped/unavailable in the
            // car, and a bare fallback template (no RoutingInfo,
            // no ETA card) was undiagnosable from the journal
            // (2026-12-16 v95 photo).
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "host template build failed: ${e.javaClass.simpleName}: ${e.message}")
            // PAN only, like the main template (20c): zoom /
            // re-centre / compass live on the surface's left rail,
            // never in the host's right-side map action strip —
            // not even in this error fallback.
            val fallbackMapStrip = ActionStrip.Builder()
                .addAction(Action.PAN)
                .build()
            // APP_ICON only, never Search: template requires a
            // strip; a Search fallback hung over the map while
            // navigating (Param, 2026-12-14).
            NavigationTemplate.Builder()
                .setActionStrip(appIconStrip)
                .setMapActionStrip(fallbackMapStrip)
                .build()
        }
        // Flip must redraw surface now, else double ETA (host +
        // fallback) or no ETA until next tick (review r2).
        if (lastHostEstimatePresent != prevHostEstimate) {
            drawMapOnSurface()
        }
        return template
    }

    /** The current car-screen notice text (Addendum 142/143),
     * decided in layer 2 ([CarScreenNotice]) from shared state. */
    private fun currentNoticeText(): String? {
        val raw = CarScreenNotice.navNotice(
            queued = NavStateManager.queuedDestination,
            outOfSync = NavStateManager.queuedOutOfSync,
            networks = NavStateManager.commaNetworks,
            hasActiveRoute = NavStateManager.activeDestination != null,
            scenario = ConnectivityMatrix.current()
        )
        val stable = noticeStable.update(raw, android.os.SystemClock.elapsedRealtime())
        if (noticeStable.hasPendingChange() && !noticeRecheckScheduled) {
            noticeRecheckScheduled = true
            mainHandler.postDelayed(noticeRecheck, StableValue.NOTICE_HOLD_MS + 50L)
        }
        if (stable == null) dismissedNoticeText = null
        return stable
    }

    private fun buildNavTemplate(): Template {
        val pkt = NavStateManager.latestPacket ?: latest
        val dest = NavStateManager.activeDestination
        // Addendum 162: phone guidance shows the phone route's
        // progress/ETA on the car screen too (same shared state).
        // Same displayed route as surface (single source):
        // template ETA and surface must agree (review r1).
        val route = NavStateManager.displayedRoute()
        val nav = pkt?.nav ?: NavManeuver()

        val hasNav = hasCarNav()
        // Compact/off-screen (Param, 2026-12-12): hide ALL
        // controls — APP_ICON strip only; keep smaller
        // maneuver bar (surface), smaller ETA (surface pill),
        // speed limit + current speed. PAN map strip stays: it
        // renders no visible control and host touch delivery is
        // tied to it.
        val compact = mapRenderer.isCompactLast()
        // Minimal host map action strip with PAN only: host touch
        // delivery (SurfaceCallback) is tied to it; visible controls
        // are the fixed left surface rail (I-50).
        val templateBuilder = NavigationTemplate.Builder()
            .setMapActionStrip(
                ActionStrip.Builder().addAction(Action.PAN).build()
            )

        if (!hasNav) {
            // Addendum 142: when navigation cannot work right now
            // (a destination is queued, or the phone has no
            // internet), the idle template carries a MessageInfo
            // card saying so — until now this screen said nothing
            // and a failed send looked like nothing had happened.
            // I-37: the card is dismissible; dismissing hides
            // this exact text until the notice changes.
            // Notice is surface-drawn (pill right of the rail,
            // tap dismisses): the host MessageInfo card inset the
            // visible area and fed the compact/full flicker loop,
            // and it covered the Home rail icon (2026-12-14 video).
            // Host strip from CarCompactMode.hostActions: idle
            // full Search/Home/Work, compact APP_ICON only (a
            // missing strip throws in build() and the fallback
            // Search strip hung over the map, 2026-12-14).
            val pendingExternal =
                NavStateManager.pendingExternalCommaOffer()
            val hostActions = CarCompactMode.hostActions(compact, hasNav = false)
            val actionStrip = if (pendingExternal != null && !compact) {
                // Bug 128 car confirm/clear without phone unlock.
                val sig = pendingExternal.signature
                ActionStrip.Builder()
                    .addAction(Action.Builder().setTitle("Resume")
                        .setOnClickListener {
                            NavStateManager
                                .confirmExternalCommaDestination(sig)
                            invalidate()
                        }.build())
                    .addAction(Action.Builder().setTitle("Clear")
                        .setOnClickListener {
                            NavStateManager
                                .clearExternalCommaDestinationAsync(
                                    sig, carContext) { ok, message ->
                                    mainHandler.post {
                                        CarToast.makeText(carContext,
                                            if (ok) "Comma destination cleared"
                                            else "Couldn't clear: $message",
                                            CarToast.LENGTH_LONG).show()
                                        invalidate()
                                    }
                                }
                            invalidate()
                        }.build())
                    .addAction(Action.Builder().setTitle("Not now")
                        .setOnClickListener {
                            NavStateManager
                                .dismissExternalCommaDestination(sig)
                            invalidate()
                        }.build())
                    .build()
            } else if (hostActions == listOf(CarHostAction.APP_ICON)) {
                appIconStrip
            } else {
                val b = ActionStrip.Builder()
                for (a in hostActions) b.addAction(when (a) {
                    CarHostAction.SEARCH -> buildSearchAction(a.title)
                    CarHostAction.HOME -> buildHomeAction(a.title)
                    CarHostAction.WORK -> buildWorkAction(a.title)
                    CarHostAction.APP_ICON -> Action.APP_ICON
                    CarHostAction.END -> Action.APP_ICON // nav-only, never idle
                })
                b.build()
            }
            // Keep true while idle: fallback not drawn without
            // destination, and trip start must not flash it
            // before first nav template builds (review r2).
            lastHostEstimatePresent = true
            return templateBuilder
                .apply {
                    setActionStrip(actionStrip)
                    journalHostActions(
                        "idle compact=$compact actions=${hostActions.joinToString(",") { it.title }}")
                }
                .build()
        }

        // ==========================================
        // Active Navigation Mode: RoutingInfo & ETA
        // ==========================================

        val effectiveNav = NavStateManager.getEffectiveManeuver(pkt)

        val targetRoad = effectiveNav.street.ifEmpty { dest?.name ?: "Route" }

        // Distance/ETA decisions live in GuidanceMath (layer 2,
        // 3-layer refactor): this layer only gathers the state,
        // translates its result into car-app objects, and builds.
        // Same guidance inputs as the surface fallback ETA
        // (CarMapRenderer): a 0 packet speed / missing packet GPS
        // must not starve the host estimate while the surface
        // pill shows real minutes/distance (2026-12-16 v95).
        val rawSpeedMs = pkt?.speedMs?.takeIf { it.isFinite() && it > 0.0 }
            ?: NavStateManager.speedMs.takeIf { it.isFinite() && it > 0.0 }
            ?: 0.0
        val progressGps = NavStateManager.currentGps ?: pkt?.gps
            ?: interpolatedGps
        val progress = if (route != null && progressGps != null) {
            RouteProgress.compute(route.points, progressGps.latitude, progressGps.longitude)
        } else {
            null
        }
        val guidance = GuidanceMath.compute(
            GuidanceMath.Input.fromState(
                effNav = effectiveNav,
                nav = nav,
                route = route,
                dest = dest,
                gps = progressGps,
                rawSpeedMs = rawSpeedMs,
                progress = progress
            )
        )
        fun guidanceDistance(meters: Double?, miles: Double?): Distance? = when {
            meters != null && meters.isFinite() && meters > 0.0 ->
                carDistance(meters)
            miles != null && miles.isFinite() && miles > 0.0 ->
                Distance.create(miles, Distance.UNIT_MILES)
            else -> null
        }
        val distance: Distance? =
            guidanceDistance(guidance.stepDistanceM, guidance.stepDistanceMiles)
        val totalDistance: Distance? =
            guidanceDistance(guidance.totalDistanceM, guidance.totalDistanceMiles)
        val totalEtaSeconds: Long? = guidance.totalEtaSeconds
        // The destination TravelEstimate exists only when a real distance
        // AND a real ETA back it; otherwise the template carries none.
        // Guarded separately: an estimate build error must never
        // strip RoutingInfo via the outer template catch.
        val estimate: TravelEstimate? = try {
        if (totalDistance != null && totalEtaSeconds != null) {
            // I-43: one arrival instant; the remaining seconds the
            // host turns into "minutes" are derived as arrival
            // minus now, so minutes and arrival clock agree.
            // Real remaining duration from GuidanceMath (comma
            // remaining / route progress); arrival = now + it.
            TravelEstimate.Builder(
                totalDistance, ZonedDateTime.now().plusSeconds(totalEtaSeconds)
            )
                .setRemainingTimeSeconds(totalEtaSeconds)
                // Host ETA card background is not ours to color
                // (setBackgroundColor colors RoutingInfo only;
                // v92 photo: direction green, ETA white) — the
                // remaining time/distance TEXT colors are the
                // compliant green (Param, 2026-12-15).
                .setRemainingTimeColor(NAV_ETA_TEXT)
                .setRemainingDistanceColor(NAV_ETA_TEXT)
                // Simplified layout (2026-12-19): no trip/
                // destination title line ("Home") — optional
                // field, omitting it shrinks the host ETA card.
                .apply {
                    HostCardContent.tripText()?.let {
                        setTripText(CarText.create(it))
                    }
                }
                .build()
        } else {
            null
        }
        } catch (e: Exception) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "host ETA estimate build failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }

        // NF-2 (Play Auto App Quality): text turn-by-turn, lane
        // guidance and ETA belong on NavigationTemplate
        // components, not only on the drawn surface. Carry the
        // same Step (with real lanes) in RoutingInfo and the
        // destination TravelEstimate in both full and compact
        // modes; the surface keeps map + drive-related HUD
        // (speed/limit/rail) in the safe area.
        // Never loading-only while a destination is active: the
        // head unit renders loading RoutingInfo as no direction
        // card at all (2026-12-16 v95 photo). Fall back to the
        // trip-total distance with the destination cue; loading
        // only when no honest distance exists anywhere.
        val hostStepM = AaQualityPolicy.hostStepDistanceM(
            guidance.stepDistanceM, guidance.stepDistanceMiles,
            guidance.totalDistanceM, guidance.totalDistanceMiles)
        val hostStepFallback = AaQualityPolicy.hostStepIsTotalFallback(
            guidance.stepDistanceM, guidance.stepDistanceMiles) &&
            hostStepM != null
        val hostDistance = distance ?: hostStepM?.let { carDistance(it) }
        // Total-distance fallback pairs with a neutral
        // destination cue, never a stale turn arrow/street.
        val step = if (hostStepFallback) {
            Step.Builder()
                .setManeuver(Maneuver.Builder(Maneuver.TYPE_STRAIGHT)
                    .apply { maneuverIcon(Maneuver.TYPE_STRAIGHT)
                        ?.let { setIcon(it) } }
                    .build())
                .setCue(HostCardContent.cue(dest?.name, "Destination"))
                .build()
        } else buildCurrentStep(effectiveNav, nav, dest, targetRoad)
        val routingInfo = when {
            // hasNav true here: local dest OR external Comma
            // Connect ROUTING. External routing gets host cards
            // too (124: car showed no ETA/TBT for comma-set dest).
            !hasNav -> null
            hostDistance != null ->
                RoutingInfo.Builder().setCurrentStep(step, hostDistance).build()
            else -> RoutingInfo.Builder().setLoading(true).build()
        }

        // Locked layout (2026-12-14): APP_ICON-only host strip
        // while navigating — Alt/Routes/Bookmark/End/Search
        // duplicated surface controls / hung over the map.
        // Template requires a strip; APP_ICON is the minimum.

        // Push active trip guidance to Android Auto's native navigation HUD and instrument cluster.
        // While the host has parked our claim (NF-5: another app is
        // guiding), trip updates stop too — the callback contract
        // requires it, and this screen's own invalidate() on host
        // stop must not re-push the trip it just ended.
        if (dest != null && !hostStopped) {
            pushTripToCarNavManager(dest, targetRoad, estimate, distance, step, guidance.stepDurationSeconds)
        }

        // NF-3: frequently-updated TBT notification (rail widget
        // when template is in background); NF-5: never while the
        // host has parked us for another navigation app.
        if (AaQualityPolicy.tbtNotificationVisible(
                hasNav, hostStopped, targetRoad.isNotBlank()
            )
        ) {
            val distM = guidance.stepDistanceM
                ?: guidance.stepDistanceMiles?.times(Units.METERS_PER_MILE)
            val bucketM = AaQualityPolicy.distanceBucketMeters(distM)?.toDouble()
            val distText = bucketM?.let { DisplayUnits.bannerDistance(it) }
            val nowMs = System.currentTimeMillis()
            val etaText = totalEtaSeconds?.let {
                "${GuidanceMath.remainingMinutes(nowMs + it * 1000L, nowMs)} min"
            }
            val title = AaQualityPolicy.notificationTitle(distText, targetRoad)
            val text = AaQualityPolicy.notificationText(dest?.name ?: "", etaText)
            NavigationNotification.post(carContext, title, text, "$title|$text")
        } else {
            NavigationNotification.cancel(carContext)
        }

        lastHostEstimatePresent = estimate != null &&
            AaQualityPolicy.hostEtaVisible(hasNav, true)
        return templateBuilder
            .apply {
                // Host cards own maneuver/ETA (NF-2); without a
                // background color they render plain white in day
                // theme (2026-12-15 v91 photo) instead of locked
                // nav-green. Active navigation only.
                if (routingInfo != null) setBackgroundColor(NAV_CARD_BG)
                if (routingInfo != null) setNavigationInfo(routingInfo)
                if (estimate != null &&
                    AaQualityPolicy.hostEtaVisible(hasNav, true)
                ) {
                    setDestinationTravelEstimate(estimate)
                }
                // Single source: CarCompactMode.hostActions.
                // Full APP_ICON only (no surface X; host ETA X
                // is the only close); compact APP_ICON + End,
                // with cancel-next semantics — title says
                // "Skip stop" when stops remain so it never
                // surprises as end-all (review r1).
                val endTitle = if (compact && WaypointQueue.hasRemaining(
                        carContext.applicationContext)) "Skip stop" else "End"
                setActionStrip(
                    ActionStrip.Builder().apply {
                        for (a in CarCompactMode.hostActions(
                            compact, hasNav = true)) {
                            addAction(when (a) {
                                CarHostAction.END -> Action.Builder()
                                    .setTitle(endTitle)
                                    .setOnClickListener { etaCloseTapped() }
                                    .build()
                                else -> Action.APP_ICON
                            })
                        }
                    }.build()
                )
                journalHostActions(
                    "nav compact=$compact actions=" +
                        (if (compact) "AppIcon/$endTitle" else "AppIcon") +
                        " routingInfo=" +
                        "${routingInfo != null} eta=${estimate != null} (NF-2)" +
                        " step=${guidance.stepDistanceM != null || guidance.stepDistanceMiles != null}" +
                        " total=${guidance.totalDistanceM != null ||
                            guidance.totalDistanceMiles != null}" +
                        " etaSec=${totalEtaSeconds != null}" +
                        " effValid=${effectiveNav.valid}" +
                        " stepFallback=$hostStepFallback" +
                        " layout=simplified cueLines=1 road=none" +
                        " tripText=none more=${mapRenderer.moreExpanded()}" +
                        " route=${route != null} gps=${progressGps != null}")
            }
            .build()
    }


    /**
     * NF-3 background sync: TBT notification must keep updating
     * while NavScreen is backgrounded (other AA app/screen), when
     * onGetTemplate is not called. Called from navListener.
     */
    private fun syncTbtNotification() {
        val dest = NavStateManager.activeDestination
        if (!hasCarNav()) {
            NavigationNotification.cancel(carContext); return
        }
        if (hostStopped) {
            NavigationNotification.cancel(carContext); return
        }
        val pkt = NavStateManager.latestPacket ?: latest
        val eff = NavStateManager.getEffectiveManeuver(pkt)
        val cue = eff.street.ifEmpty {
            // Mode: comma guidance only, no stale phone cue.
            if (NavStateManager.commaConnectMode) {
                dest?.name ?: "Comma Connect"
            } else {
                NavStateManager.activeTurnCue ?: dest?.name
                    ?: "Comma Connect"
            }
        }
        val bucketM = AaQualityPolicy.distanceBucketMeters(
            eff.distanceM.takeIf { it > 0 }
        )?.toDouble()
        val title = AaQualityPolicy.notificationTitle(
            bucketM?.let { DisplayUnits.bannerDistance(it) }, cue
        )
        val text = AaQualityPolicy.notificationText(dest?.name ?: "Comma Connect", null)
        NavigationNotification.post(carContext, title, text, "$title|$text")
    }

    private fun journalHostActions(detail: String) {
        if (detail == lastHostActionsJournaled) return
        lastHostActionsJournaled = detail
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV, "host actions shown: $detail")
    }

    /** Idle-only Search action; never while navigating. */
    private fun buildSearchAction(title: String): Action = Action.Builder()
        .setIcon(searchIcon)
        .setTitle(title)
        .setOnClickListener {
            screenManager.push(SearchScreen(carContext, client))
        }
        .build()

    /** buildNavTemplate, Home action (extracted 2026-11-08). Home is the comma favorite labeled "home" (Addendum 158). */
    private fun buildHomeAction(title: String): Action = Action.Builder()
        .setIcon(homeIcon)
        .setTitle(title)
        .setOnClickListener {
            val currentHome = NavStateManager.commaHome
            if (currentHome != null) {
                startRoute(currentHome)
            } else {
                // Addendum 185: set Home right here in the car (pick
                // mode) — Play's vc66 review flagged the old
                // phone-direction toast under visual-info-on-phone.
                screenManager.push(SearchScreen(carContext, client).apply { pickLabel = "home" })
            }
        }
        .build()

    /** buildNavTemplate, Work action (extracted 2026-11-08). Work is the comma favorite labeled "work" (Addendum 158). */
    private fun buildWorkAction(title: String): Action = Action.Builder()
        .setIcon(workIcon)
        .setTitle(title)
        .setOnClickListener {
            val currentOffice = NavStateManager.commaWork
            if (currentOffice != null) {
                startRoute(currentOffice)
            } else {
                // Addendum 185: set Work right here in the car (pick
                // mode) — the flagged "Set Work in ParamAuto on your
                // phone" banner came from this action.
                screenManager.push(SearchScreen(carContext, client).apply { pickLabel = "work" })
            }
        }
        .build()

    /**
     * buildNavTemplate, current step (extracted 2026-11-08): the
     * maneuver + cue + lane strip for the RoutingInfo, from the
     * effective maneuver (lanes prefer the raw packet's when it
     * carries them).
     */
    private fun buildCurrentStep(effectiveNav: NavManeuver, nav: NavManeuver, dest: NavDestination?, targetRoad: String): Step {
        val mType = maneuverTypeFor(effectiveNav.modifier, effectiveNav.type)
        val stepManeuver = Maneuver.Builder(mType)
            .apply { maneuverIcon(mType)?.let { setIcon(it) } }
            .build()
        return Step.Builder()
            .setManeuver(stepManeuver)
            // Simplified layout (2026-12-19): one cue line
            // (the road), no extra road/place line — smaller
            // host turn card. Lanes still speed-gated below.
            .setCue(HostCardContent.cue(
                VoiceGuidanceController.highlightBanner?.let { "$it · $targetRoad" } ?: targetRoad))
            .apply {
                HostCardContent.roadLine()?.let { setRoad(it) }
                // NF-2: template Step carries real lane guidance
                // in full AND compact; only the surface strip is
                // compact-hidden.
                val lanesToDraw =
                    if (!ManeuverLogic.shouldShowLaneGuidance(
                            effectiveNav.distanceM, NavStateManager.speedMs
                        )
                    ) emptyList()
                    else LaneGuidance.lanesToShow(effectiveNav)
                // Journal lanes actually sent to host, on change.
                val laneText = if (lanesToDraw.isEmpty())
                    "lanes: hidden (outside guidance window/no data)"
                    else LaneGuidance.journalLine(effectiveNav)
                if (laneText != lastLaneJournalText) {
                    lastLaneJournalText = laneText
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV, laneText)
                }
                if (lanesToDraw.isNotEmpty()) {
                    // RoutingInfo requires lanes image with lanes.
                    setLanesImage(lanesImage(lanesToDraw))
                }
                for (lane in lanesToDraw) {
                    val builder = Lane.Builder()
                    for (dir in lane.directions) {
                        builder.addDirection(
                            LaneDirection.create(
                                laneShapeFor(dir),
                                lane.active
                            )
                        )
                    }
                    addLane(builder.build())
                }
            }
            .build()
    }

    /**
     * buildNavTemplate, trip push (extracted 2026-11-08): mirrors
     * the active trip into Android Auto's native navigation HUD
     * and instrument cluster. Only estimates backed by real data
     * are attached — no invented destination estimate (the choice
     * itself is GuidanceMath's, layer 2).
     */
    private fun pushTripToCarNavManager(
        dest: NavDestination,
        targetRoad: String,
        estimate: TravelEstimate?,
        distance: Distance?,
        step: Step,
        stepDurationSec: Long?
    ) {
        // I-72: never push an empty Trip (no destination estimate
        // and no step) — the cluster renders it as a blank trip.
        if (estimate == null && (distance == null || stepDurationSec == null)) return
        try {
            val carNavManager = carContext.getCarService(androidx.car.app.navigation.NavigationManager::class.java)
            val tripDest = Destination.Builder()
                .setName(dest.name)
                .setAddress(dest.placeName.ifEmpty { dest.name })
                .build()

            val tripBuilder = Trip.Builder()
                .setCurrentRoad(targetRoad)
            if (estimate != null) {
                tripBuilder.addDestination(tripDest, estimate)
            }
            if (distance != null && stepDurationSec != null) {
                val stepEstimate = TravelEstimate.Builder(
                    distance, ZonedDateTime.now().plusSeconds(stepDurationSec)
                )
                    .setRemainingTimeSeconds(stepDurationSec)
                    .build()
                tripBuilder.addStep(step, stepEstimate)
            }
            val trip = tripBuilder.build()

            carNavManager.updateTrip(trip)
        } catch (e: Exception) {
            Log.w("NavScreen", "Failed to updateTrip on Car NavigationManager: ${e.message}")
        }
    }

    private val maneuverIconCache = HashMap<Int, CarIcon>()

    /** Monochrome turn-arrow icon for Maneuver (NF-2 host card). */
    private fun maneuverIcon(type: Int): CarIcon? {
        if (type == Maneuver.TYPE_UNKNOWN) return null
        val big = VoiceGuidanceController.bigAlertActive()
        val cacheKey = if (big) type + 100_000 else type
        maneuverIconCache[cacheKey]?.let { return it }
        val angle = when (type) {
            Maneuver.TYPE_TURN_SHARP_LEFT, Maneuver.TYPE_KEEP_LEFT,
            Maneuver.TYPE_FORK_LEFT -> -120f
            Maneuver.TYPE_TURN_NORMAL_LEFT -> -90f
            Maneuver.TYPE_TURN_SLIGHT_LEFT -> -45f
            Maneuver.TYPE_TURN_SHARP_RIGHT, Maneuver.TYPE_KEEP_RIGHT,
            Maneuver.TYPE_FORK_RIGHT -> 120f
            Maneuver.TYPE_TURN_NORMAL_RIGHT -> 90f
            Maneuver.TYPE_TURN_SLIGHT_RIGHT -> 45f
            Maneuver.TYPE_U_TURN_LEFT, Maneuver.TYPE_U_TURN_RIGHT -> 180f
            else -> 0f
        }
        val size = if (big) 128 else 96
        val bmp = android.graphics.Bitmap.createBitmap(
            size, size, android.graphics.Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint().apply {
            color = if (big) 0xFFFFC400.toInt()
                else android.graphics.Color.WHITE
            strokeWidth = if (big) 22f else 12f
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
            isAntiAlias = true
        }
        canvas.save()
        canvas.rotate(angle, size / 2f, size / 2f)
        canvas.drawLine(size / 2f, size * 0.85f, size / 2f, size * 0.2f, paint)
        canvas.drawLine(size / 2f, size * 0.22f, size * 0.28f, size * 0.42f, paint)
        canvas.drawLine(size / 2f, size * 0.22f, size * 0.72f, size * 0.42f, paint)
        canvas.restore()
        val icon = CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build()
        maneuverIconCache[cacheKey] = icon
        return icon
    }

    private var lanesImageCacheKey: String? = null
    private var lanesImageCache: CarIcon? = null

    /** Lane strip bitmap for Step.setLanesImage (NF-2), cached. */
    private fun lanesImage(lanes: List<LaneInfo>): CarIcon {
        val key = lanes.joinToString(";") {
            "${it.directions.joinToString(",")}:${it.active}"
        }
        lanesImageCache?.let { if (key == lanesImageCacheKey) return it }
        val w = (lanes.size * 48).coerceAtLeast(48)
        val bmp = android.graphics.Bitmap.createBitmap(
            w, 48, android.graphics.Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 32f
            textAlign = android.graphics.Paint.Align.CENTER
        }
        lanes.forEachIndexed { i, lane ->
            paint.color = if (lane.active) 0xFF2ECC71.toInt() else 0xFF9AA0A6.toInt()
            val glyph = when {
                lane.directions.any { it.contains("left", true) } -> "↰"
                lane.directions.any { it.contains("right", true) } -> "↱"
                lane.directions.any { it.contains("uturn", true) } -> "↩"
                else -> "↑"
            }
            canvas.drawText(glyph, i * 48f + 24f, 36f, paint)
        }
        val icon = CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build()
        lanesImageCacheKey = key
        lanesImageCache = icon
        return icon
    }

    private fun laneCue(nav: NavManeuver): String {
        val real = LaneGuidance.lanesToShow(nav)
        if (real.isEmpty()) return ""
        val active = real.indexOfFirst { it.active }
        val mine = if (active >= 0) "Lane ${active + 1} of ${real.size}" else "${real.size} lanes"
        val need = when (nav.modifier.lowercase().replace(" ","").replace("-","").replace("_","")) {
            "left", "slightleft", "sharpleft" -> " · keep left"
            "right", "slightright", "sharpright" -> " · keep right"
            else -> ""
        }
        return mine + need
    }

    private fun isRecommended(directions: List<String>, modifier: String): Boolean {
        if (modifier.isEmpty()) return false
        val family = when (modifier) {
            "left", "slightLeft", "sharpleft" -> setOf("slightLeft", "left", "sharpLeft")
            "right", "slightRight", "sharpright" -> setOf("slightRight", "right", "sharpRight")
            "straight" -> setOf("straight")
            else -> return false
        }
        return directions.any { it in family }
    }

    private fun maneuverTypeFor(modifier: String, type: String = ""): Int {
        val mod = modifier.lowercase().trim()
        val t = type.lowercase().trim()

        if (t == "arrive" || mod == "arrive") return Maneuver.TYPE_DESTINATION
        if (t == "roundabout" || t == "rotary") {
            // No exit number/angle in NavManeuver: _WITH_ANGLE
            // types throw in Maneuver.Builder.build().
            return if (mod.contains("left")) Maneuver.TYPE_ROUNDABOUT_ENTER_CW
            else Maneuver.TYPE_ROUNDABOUT_ENTER_CCW
        }
        if (t == "fork") {
            return if (mod.contains("left")) Maneuver.TYPE_FORK_LEFT else Maneuver.TYPE_FORK_RIGHT
        }
        if (t == "merge") {
            return if (mod.contains("left")) Maneuver.TYPE_MERGE_LEFT else if (mod.contains("right")) Maneuver.TYPE_MERGE_RIGHT else Maneuver.TYPE_STRAIGHT
        }
        if (t == "on ramp" || t == "onramp") {
            return if (mod.contains("left")) Maneuver.TYPE_ON_RAMP_NORMAL_LEFT else Maneuver.TYPE_ON_RAMP_NORMAL_RIGHT
        }
        if (t == "off ramp" || t == "offramp") {
            return if (mod.contains("left")) Maneuver.TYPE_OFF_RAMP_NORMAL_LEFT else Maneuver.TYPE_OFF_RAMP_NORMAL_RIGHT
        }

        val norm = (mod + " " + t).replace("-", " ").replace("_", " ")
        return when {
            norm.contains("sharp right") || norm.contains("sharpright") -> Maneuver.TYPE_TURN_SHARP_RIGHT
            norm.contains("slight right") || norm.contains("slightright") -> Maneuver.TYPE_TURN_SLIGHT_RIGHT
            norm.contains("right") -> Maneuver.TYPE_TURN_NORMAL_RIGHT
            norm.contains("sharp left") || norm.contains("sharpleft") -> Maneuver.TYPE_TURN_SHARP_LEFT
            norm.contains("slight left") || norm.contains("slightleft") -> Maneuver.TYPE_TURN_SLIGHT_LEFT
            norm.contains("left") -> Maneuver.TYPE_TURN_NORMAL_LEFT
            norm.contains("u turn") || norm.contains("uturn") -> Maneuver.TYPE_U_TURN_LEFT
            norm.contains("straight") -> Maneuver.TYPE_STRAIGHT
            else -> Maneuver.TYPE_STRAIGHT
        }
    }

    private fun laneShapeFor(direction: String): Int = when (direction.lowercase().replace(" ","").replace("-","").replace("_","")) {
        "straight" -> LaneDirection.SHAPE_STRAIGHT
        "slightleft" -> LaneDirection.SHAPE_SLIGHT_LEFT
        "left" -> LaneDirection.SHAPE_NORMAL_LEFT
        "sharpleft" -> LaneDirection.SHAPE_SHARP_LEFT
        "slightright" -> LaneDirection.SHAPE_SLIGHT_RIGHT
        "right" -> LaneDirection.SHAPE_NORMAL_RIGHT
        "sharpright" -> LaneDirection.SHAPE_SHARP_RIGHT
        "uturn" -> LaneDirection.SHAPE_U_TURN_LEFT
        else -> LaneDirection.SHAPE_UNKNOWN
    }


    companion object {
        private const val DEFAULT_ZOOM = 16.0
        private const val MS_TO_MPH = Units.MS_TO_MPH
        private const val STALE_MS = 6000L
        private const val WAYPOINT_RESOLVE_RETRY_MS = 60_000L
        private val geocodeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "car-geocoder").apply { isDaemon = true }
        }
    }
}
