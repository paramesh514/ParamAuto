package com.parampilot.auto

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.speech.RecognizerIntent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.location.Location
import android.location.LocationListener
import java.util.concurrent.atomic.AtomicBoolean
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.util.Log
import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.EditText
import android.widget.Toast
import android.graphics.Color
import android.graphics.Typeface
import android.app.AlertDialog
import android.content.DialogInterface
import org.maplibre.android.MapLibre
import org.maplibre.android.WellKnownTileServer
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody.Companion.toResponseBody
import org.maplibre.android.annotations.Icon
import org.maplibre.android.annotations.IconFactory
import org.maplibre.android.annotations.Marker
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.annotations.Polyline
import org.maplibre.android.annotations.PolylineOptions
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import kotlin.math.roundToInt

/**
 * In-Car HUD Dashboard for ParamAuto.
 *
 * Full-screen Mapbox navigation map view with minimal HUD overlays:
 * - Google Maps style floating destination search bar & live suggestion dropdown
 * - Multi-route display (primary in cyan, alternatives in gray, tap to select & dispatch)
 * - Alternate routes overview button (branching Y-shape with dual arrows)
 * - Sticky North-Up / Heading-Up toggle on compass tap
 * - Vertical speed stack (Close -> Alt Routes -> Compass -> Speed Limit -> Speed)
 * - Car 12V voltage, connection status, and settings button in bottom-left
 */
class MainActivity : Activity() {

    private var client: CommaClient? = null
    private lateinit var dialogs: SettingsDialogs
    private lateinit var hud: HudOverlay
    private lateinit var topBar: TopSearchBar
    private val navManager = NavigationManager()

    private var mapView: MapView? = null
    private var mapContainer: FrameLayout? = null
    private var clearOffroadHandlerRef: android.os.Handler? = null
    private var startupPlaceholder: android.widget.ImageView? = null
    private var mapLibreMap: MapLibreMap? = null
    private var vehicleMarker: Marker? = null
    private var commaCarMarker: Marker? = null
    private var commaCarIcon: Icon? = null
    private var commaCarIconStale: Icon? = null
    private var lastCommaCarStale: Boolean? = null
    private var lastMarkerJournal: LocationMarkersPolicy.JournalKey? = null
    private var lastMarkerGate: List<Any?>? = null
    private var lastCcBannerPhase: AthenaNavSyncPolicy.Phase? = null
    private var lastCcFetchGateKey: String? = null
    private val searchStackEstimateDp = 134

    /** Comma Connect banner below search (live bug 124): the
     *  waiting banner covered search/chips. WAITING/IDLE hide
     *  inside updateCommaConnect; ROUTING sits below the
     *  measured search stack when search is visible (external
     *  destination), default top slot when it is hidden. */
    private fun updateCommaConnectBanner(
        snap: AthenaNavSyncPolicy.Snapshot
    ) {
        if (!::turnBanner.isInitialized) return
        if (!NavStateManager.commaConnectDisplayDecision(snap)
                .showBanner) {
            turnBanner.updateCommaConnect(
                AthenaNavSyncPolicy.Snapshot(
                    phase = AthenaNavSyncPolicy.Phase.STOPPED), 0)
            return
        }
        val density = resources.displayMetrics.density
        val searchBottom = if (::topBar.isInitialized) {
            topBar.occupiedBottomPx()
        } else 0
        // Visible but not laid out yet: estimate search+chips;
        // layout listener repositions on first real bounds.
        val effectiveBottom = when {
            searchBottom > 0 -> searchBottom
            ::topBar.isInitialized && topBar.isBarVisible() ->
                (searchStackEstimateDp * density).toInt()
            else -> 0
        }
        // Expanded search results own the screen: suppress the
        // banner instead of pushing it into bottom HUD.
        val screenH = resources.displayMetrics.heightPixels
        val suppressedBySearch =
            snap.phase == AthenaNavSyncPolicy.Phase.ROUTING &&
                effectiveBottom > screenH * 0.55f
        if (snap.phase != lastCcBannerPhase) {
            lastCcBannerPhase = snap.phase
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "comma connect banner: phase=${snap.phase} " +
                    "searchVisible=${effectiveBottom > 0} " +
                    "belowSearch=${effectiveBottom > 0 && !suppressedBySearch} " +
                    "suppressedBySearch=$suppressedBySearch")
        }
        if (suppressedBySearch) {
            turnBanner.hideForSearch()
            return
        }
        turnBanner.updateCommaConnect(snap,
            CommaConnectDisplayPolicy.bannerTopOffsetPx(
                effectiveBottom, (42 * density).toInt(),
                (8 * density).toInt()))
    }
    /** Search stack bottom, estimated until first layout. */
    private fun effectiveSearchBottomPx(density: Float): Int {
        val measured = if (::topBar.isInitialized) {
            topBar.occupiedBottomPx()
        } else 0
        return when {
            measured > 0 -> measured
            ::topBar.isInitialized && topBar.isBarVisible() ->
                (searchStackEstimateDp * density).toInt()
            else -> 0
        }
    }

    /** Corner badges below search + banner; suppressed
     *  while expanded search results own the screen. */
    private fun updateBlinkerBsmTop() {
        if (!::hud.isInitialized) return
        val density = resources.displayMetrics.density
        val searchBottom = effectiveSearchBottomPx(density)
        var bannerBottom = if (::turnBanner.isInitialized) {
            turnBanner.occupiedBottomPx()
        } else 0
        if (bannerBottom == 0 && ::turnBanner.isInitialized &&
            turnBanner.isBannerVisible()) {
            // Pre-layout estimate incl. banner top margin.
            bannerBottom = maxOf(
                searchBottom, (42 * density).toInt()
            ) + (84 * density).toInt()
        }
        val screenH = resources.displayMetrics.heightPixels
        val topPx = BlinkerBsm.cornerTopPx(
            searchBottom, bannerBottom,
            defaultTopPx = (52 * density).toInt(),
            gapPx = (8 * density).toInt())
        // Suppress when search owns the screen or the badge
        // would land on the bottom HUD (landscape/short).
        val suppress = searchBottom > screenH * 0.55f ||
            topPx + (BlinkerBsm.BADGE_SIZE_DP * density).toInt() >
                screenH - (180 * density).toInt()
        hud.setBlinkerBsmTopPx(topPx, suppress = suppress)
    }

    /** Shared business-layer smooth location (glitch filter +
     *  speed/heading prediction), same component as car. */
    private val smoothLocation = SmoothLocationTracker()
    private var destinationMarker: Marker? = null
    private var destinationIcon: Icon? = null
    // Long-press dropped pin (Addendum 115): marker + card + the
    // destination the save dialog will start from.
    private var droppedPinMarker: Marker? = null
    private var droppedPinCard: LinearLayout? = null
    // Addendum 133: last reported bottom-dock footprint, so the
    // dropped-pin card can ride above the dock stack.
    private var bottomDockFootprintPx = 0
    /** Banner/bottom-dock container: MAP only. Search has
     *  its own container (revealed over CAR on demand).
     *  Child visibility state is never touched. */
    private var mapOverlayContainer: FrameLayout? = null
    private var searchOverlayContainer: FrameLayout? = null
    private var overlayMode =
        ParamConnectLayout.OverlayMode.MAP

    /** Single writer: search vs bottom overlay per mode. */
    private fun shouldCollapseSearch(): Boolean =
        ::topBar.isInitialized &&
            (topBar.isShowingSuggestions() ||
                overlayMode ==
                    ParamConnectLayout.OverlayMode.CAR_SEARCH)

    private fun applyOverlayMode(
        mode: ParamConnectLayout.OverlayMode,
        collapseSearch: Boolean = true
    ) {
        val prev = overlayMode
        overlayMode = mode
        // No keyboard/suggestions bleed across screens:
        // MAP->CAR and CAR_SEARCH->MAP collapse search first
        // (mode already set, so onSearchClosed guard no-ops).
        if (collapseSearch && prev != mode &&
            mode != ParamConnectLayout.OverlayMode.CAR_SEARCH &&
            ::topBar.isInitialized
        ) {
            topBar.collapse(activeDestination)
        }
        searchOverlayContainer?.visibility = if (
            ParamConnectLayout.searchVisible(mode)
        ) View.VISIBLE else View.GONE
        mapOverlayContainer?.visibility = if (
            ParamConnectLayout.bottomOverlayVisible(mode)
        ) View.VISIBLE else View.GONE
        if (::hud.isInitialized) {
            hud.setCarScreenAccessibilityHidden(
                mode == ParamConnectLayout.OverlayMode.CAR_SEARCH
            )
        }
    }
    private var droppedPinLabel: TextView? = null
    private var droppedPinDest: NavDestination? = null
    private val altRouteMarkers = mutableListOf<Marker>()
    private val routeFeatureMarkers = mutableListOf<Marker>()
    private var routeFeatureIconSignal: Icon? = null
    private var routeFeatureIconStop: Icon? = null
    private var lastDrawnFeatureKey: String? = null
    private val altRouteMarkersMap = mutableMapOf<Marker, RouteOption>()
    private val routePolylines = mutableListOf<Polyline>()
    private var currentGps: GpsPosition? = null
    // Phone-local nav intent (audit finding 9): these two mirror
    // NavStateManager's destination/routes for the phone UI. The
    // sync contract: NavStateManager -> here happens ONLY in the
    // guarded state listener (isSyncingNavState); a user action that
    // publishes must write BOTH (see the packet-destination adoption
    // in the listener) — and a destination counts as accepted only
    // when the comma confirms it, never from a local write alone.
    private var activeDestination: NavDestination? = null
    private var activeRoutes: List<RouteOption> = emptyList()
    private var selectedRouteId: Int = 0
    // Shared with the car screens: one pick in flight, period.
    private val routePick get() = RoutePickCoordinator.transaction
    private var isNorthUp: Boolean = false
    private var isRoutesOverviewActive: Boolean = false
    private var isUserTracking: Boolean = true
    private var lastGestureBreakMs: Long = 0L
    private var gestureStartZoom: Double = 16.0
    private var gestureStartLat: Double = 0.0
    private var gestureStartLng: Double = 0.0
    private var wasTrackingAtGestureStart: Boolean = false
    private var gestureInProgress: Boolean = false
    private var gestureWasMultiTouch: Boolean = false
    private var currentZoom: Double = 16.0
    private var vehicleIcon: Icon? = null
    private var isNavClearedByUser: Boolean = false
    private var lastClearedDestination: NavDestination? = null
    // Auto-share (Galaxy-style phone nav): one search in
    // flight, identified by query; offer consumed only at
    // dispatch so destroy mid-search cannot lose it.
    private var pendingAutoShare: ExternalMapNav.Offer? = null
    private var autoShareBlockedDest: String? = null
    private var autoShareBlockedReason: ShareBlock? = null
    private var userSearchInFlight: Int = 0
    private var autoShareRetryNotBeforeMs: Long = 0L
    private var autoShareRetryOffer: ExternalMapNav.Offer? = null
    private var externalNavDialogOffer: ExternalMapNav.Offer? = null
    private var lastCommaPlacesSig: String = ""

    /**
     * Places with a star save/remove in flight (agy, 2026-12-05):
     * the one-tap star fires immediately, so without this a quick
     * second tap on the same row would send a duplicate save while
     * the first request is still running.
     */
    private val starOpsInFlight =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private fun starKey(dest: NavDestination): String =
        "${dest.name}@${dest.latitude},${dest.longitude}"

    /** Whether the name-conflict chooser is on screen (Addendum 180). */
    private var placeConflictSheetShowing = false

    /** A "Use phone name" rename POST is in flight (agy round-2
     *  F2): while it runs, both chooser buttons ignore taps — the
     *  sheet stays open until the post lands (F1), so without this
     *  guard a double-tap posts the rename twice and the other
     *  button can resolve the same conflict the opposite way. */
    private var placeConflictResolveInFlight = false

    /** The open chooser's dialog + the conflict it is showing
     *  (agy round-3 F1): the sync keeps running while the sheet
     *  is up and can refresh or clear the parked conflict — the
     *  open sheet must then close and re-open on fresh data
     *  instead of resolving against what it was opened with. */
    private var placeConflictDialog: android.app.Dialog? = null
    private var placeConflictShown: PendingPlaces.NameConflict? = null

    /**
     * Closes the open chooser without a user choice (agy round-4
     * F1/F2). Returns false when a user dismissal is already
     * queued — its listener owns the teardown and the suppression
     * record, and this call must not interfere. Otherwise the
     * dialog's dismiss listener is DETACHED before dismissing:
     * Dialog.dismiss() dispatches that listener asynchronously,
     * so a still-attached listener could run after a replacement
     * sheet opens and clobber its state (the round-3 bug); a
     * detached one can never fire, and no shared programmatic
     * flag is needed to tell the two dismissals apart.
     */
    private fun closePlaceConflictSheetProgrammatically(): Boolean {
        val old = placeConflictDialog
        if (old != null && !old.isShowing) return false
        if (old != null) {
            old.setOnDismissListener(null)
            old.dismiss()
        }
        placeConflictSheetShowing = false
        placeConflictDialog = null
        placeConflictShown = null
        return true
    }

    /** The conflict last shown this session, keyed by the full
     *  conflict (place + both names), so a chooser the user backed
     *  out of does not re-pop on every state change — while a
     *  RESOLVED or FAILED choice never suppresses a later prompt
     *  for the same place (agy F1). */
    private var lastConflictPromptKey: String? = null

    private fun conflictPromptKey(conflict: PendingPlaces.NameConflict): String =
        "${conflict.placeId}|${conflict.commaName}|${conflict.phoneName}"
    private var isSyncingNavState: Boolean = false

    /** Activity-result request code for the voice search round-trip (F18). */
    private val REQ_VOICE_SEARCH: Int = 4211
    private lateinit var turnBanner: TurnBannerView
    private lateinit var tripInfoBar: TripInfoBar
    private lateinit var arrivalCard: ArrivalCardView
    private lateinit var driveSummaryCard: DriveSummaryView
    private lateinit var lastDriveCard: LastDriveCardView
    private var lastDriveCardShown: Boolean = false
    private var latestPacket: TelemetryPacket? = null
    private var isRealMapStyleLoaded: Boolean = false

    // Voice guidance is application-scoped (VoiceGuidanceController,
    // started in ParamAuto.onCreate) so it speaks in Android Auto
    // and with the phone backgrounded, not only while this
    // activity's ticker runs.

    private fun shareEta() {
        val dest = NavStateManager.activeDestination ?: return
        // Same GuidanceMath computation as the ETA bar (review HIGH:
        // reading the maneuver's remaining* directly sent an empty
        // ETA on phone-only navigation, where those fields are 0).
        val g = tripGuidance(dest, latestPacket)
        val nowMs = System.currentTimeMillis()
        val durationMin = g.totalEtaSeconds?.let {
            GuidanceMath.remainingMinutes(nowMs + it * 1000L, nowMs).toInt()
        } ?: 0
        val distanceMiles = g.totalDistanceMiles
            ?: (g.totalDistanceM?.let { it * Units.METERS_TO_MILES } ?: 0.0)
        val etaClock = if (durationMin > 0) NavFormatter.formatEta(durationMin) else ""
        val text = EtaShare.text(dest.name, durationMin, distanceMiles, etaClock)
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_TEXT, text)
        }
        startActivity(android.content.Intent.createChooser(intent, "Share ETA"))
        ConnectionJournal.record(ConnectionJournal.CAT_NAV, "share ETA: $text")
    }

    // 1-second ticker that keeps the status pill's data-freshness segment live.
    private val freshnessHandler = android.os.Handler(Looper.getMainLooper())
    private var lastTickerErrorClass: Class<*>? = null
    private var lastTickerErrorMs = 0L
    private val freshnessTicker = object : Runnable {
        override fun run() {
            try {
            // Lockout first: an exception elsewhere must never
            // strand overlay (v104 no-AA/speed-0 report).
            updateDrivingLockout()
            if (::hud.isInitialized) {
                hud.updateFreshness(NavStateManager.evaluateFreshness())
                hud.setCommaPresent(NavStateManager.refreshCommaPresence())
                // Corner badges expire on time even when
                // packets pause (no 10s poll lag).
                NavStateManager.expireWatcherDrivingState()
                hud.updateDrivingHud()
            }
            updateKeepScreenOn()
            // Event-driven initial phone route (GeminiClaude F1):
            // destination may restore after startup; retry cheaply
            // until a route exists (backoff/in-flight guards inside).
            if (NavStateManager.phoneRoute == null) ensureInitialPhoneRoute()
            // Recurring speed-limit retry (backoff/in-flight gated
            // inside): covers failure, offline recovery, reroute
            // dropped while a fetch was in flight.
            if (NavStateManager.usePhoneSpeedLimit &&
                NavStateManager.routeLimitSeries == null
            ) {
                (NavStateManager.commaSelectedRouteForActiveTrip()
                    ?: NavStateManager.phoneGuidanceRoute())?.let {
                    CommaClient.instance?.maybeFetchRouteLimits(it)
                }
            }
            // Phone nav sharing / external destination offer.
            maybeOfferExternalMapNav()
            maybeOfferExternalCommaDestination()
            maybeCheckRouteSync()
            } catch (e: Exception) {
                // updateDrivingLockout fails open itself; an
                // exception elsewhere must not unlock a legit
                // lockout. Dedupe journal flood.
                val nowMs = android.os.SystemClock.elapsedRealtime()
                if (e.javaClass != lastTickerErrorClass ||
                    nowMs - lastTickerErrorMs > 60_000L) {
                    lastTickerErrorClass = e.javaClass
                    lastTickerErrorMs = nowMs
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "freshness ticker failed: " +
                            e.javaClass.simpleName)
                }
            } finally {
                freshnessHandler.removeCallbacks(this)
                if (activityResumed && !isFinishing && !isDestroyed) {
                    freshnessHandler.postDelayed(this, 1000L)
                }
            }
        }
    }

    /**
     * Why an external destination may not be shared right
     * now, or null when ParamAuto has no destination and the
     * way is clear. Checked at arm time AND pick time: state
     * can change during the search. Active comma route wins.
     */
    private enum class ShareBlock(val logLabel: String) {
        SAME_AS_ACTIVE("same-as-active"),
        ACTIVE("active-destination"),
        SAME_AS_QUEUED("same-as-queued"),
        QUEUED("queued-destination"),
        END_ROUTE("end-route-in-flight"),
        WAYPOINTS("waypoint-stops"),
        COMMA("comma-destination"),
        SIMULATING("simulating"),
        CLEARED_BY_USER("cleared-by-user");

        val isSameDestination: Boolean
            get() = this == SAME_AS_ACTIVE || this == SAME_AS_QUEUED
    }

    private fun externalShareBlockReason(
        dest: String,
        sessionKey: String? = null
    ): ShareBlock? {
        fun matches(d: NavDestination?) =
            d != null && (d.name.equals(dest, ignoreCase = true) ||
                d.placeName.equals(dest, ignoreCase = true))
        val active = activeDestination
            ?: NavStateManager.activeDestination
        if (active != null) {
            return if (matches(active)) ShareBlock.SAME_AS_ACTIVE
            else ShareBlock.ACTIVE
        }
        val queued = NavStateManager.queuedDestination
            ?: DestinationQueue.loadEntry(this)?.displayDestination()
        if (queued != null) {
            return if (matches(queued)) ShareBlock.SAME_AS_QUEUED
            else ShareBlock.QUEUED
        }
        if (NavStateManager.endRouteState ==
            EndRouteConfidence.State.ENDING ||
            NavStateManager.endRouteState ==
            EndRouteConfidence.State.STUCK
        ) return ShareBlock.END_ROUTE
        if (WaypointQueue.peek(this).isNotEmpty() ||
            WaypointQueue.armedStopName() != null
        ) return ShareBlock.WAYPOINTS
        if (NavStateManager.pendingExternalCommaOffer() != null) {
            return ShareBlock.COMMA
        }
        if (SimulationEngine.isSimulating) return ShareBlock.SIMULATING
        // Cleared-by-user blocks only the still-live external
        // session and destination that were shared (matched via
        // dispatched name at commit so geocoding expansion never
        // defeats it); a new trip or destination change is new intent.
        if (NavStateManager.navClearedByUser &&
            ExternalMapNav.isClearedSession(sessionKey, dest)
        ) return ShareBlock.CLEARED_BY_USER
        return null
    }

    private fun deferAutoShareRetry(offer: ExternalMapNav.Offer) {
        autoShareRetryOffer = offer
        autoShareRetryNotBeforeMs =
            android.os.SystemClock.elapsedRealtime() + 30_000L
    }

    /**
     * Destination from another map app's notification.
     * Google Maps + auto-share on: shared to the comma once,
     * hands-free, only while ParamAuto has no destination —
     * turns are never prepared as destinations. Otherwise
     * offered once in a dialog. The offer is NOT consumed
     * until dispatch/choice (r4 HIGH).
     */
    private fun maybeOfferExternalMapNav() {
        if (NavStateManager.navClearedByUser) {
            val cleared = NavStateManager.clearedDestination
            if (cleared != null &&
                ExternalMapNav.noteClearedSharedDestination(
                    cleared.name, cleared.placeName
                )
            ) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "phone nav auto-share marked cleared by user: " +
                        cleared.name
                )
            }
        }
        if (isFinishing || isDestroyed) return
        val offer = ExternalMapNav.peekOffer()
        // Dismiss a stale offer dialog if the external app ended
        // navigation or switched destinations while it was open.
        if (externalNavDialog?.isShowing == true &&
            !ExternalMapNav.sameIdentity(offer, externalNavDialogOffer)
        ) {
            val staleDest = externalNavDialogOffer?.destination
            externalNavDialog?.dismiss()
            externalNavDialog = null
            externalNavDialogOffer = null
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "external map dialog dismissed (offer ended/changed): " +
                    staleDest
            )
        }
        if (offer == null) return
        if (!activityResumed) return
        val dest = offer.destination
        if (offer.autoShare &&
            ExternalMapAutoSharePrefs.isEnabled(this)
        ) {
            if (pendingAutoShare != null) return // single-flight
            if (!offer.readyToShare) return // await stable repost
            if (topBar.isSearchInProgress() ||
                userSearchInFlight > 0
            ) return // user search owns the search state
            if (ExternalMapNav.sameIdentity(offer, autoShareRetryOffer)) {
                if (android.os.SystemClock.elapsedRealtime() <
                    autoShareRetryNotBeforeMs
                ) return // transient-failure backoff for same offer
            } else if (autoShareRetryOffer != null) {
                autoShareRetryOffer = null
                autoShareRetryNotBeforeMs = 0L
            }
            val block = externalShareBlockReason(dest, offer.sessionKey)
            if (block != null) {
                if (block.isSameDestination) {
                    ExternalMapNav.markSharedIfMatches(offer)
                } else if (autoShareBlockedDest != dest ||
                    autoShareBlockedReason != block
                ) {
                    autoShareBlockedDest = dest
                    autoShareBlockedReason = block
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "phone nav auto-share blocked: ${block.logLabel} " +
                            "dest=$dest (active route wins)"
                    )
                }
                return
            }
            autoShareBlockedDest = null
            autoShareBlockedReason = null
            if (externalNavDialog?.isShowing == true) {
                externalNavDialog?.dismiss()
                externalNavDialog = null
                externalNavDialogOffer = null
            }
            pendingAutoShare = offer
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "phone nav auto-share armed: dest=$dest " +
                    "source=${offer.source} pkg=${offer.packageName}"
            )
            // Direct search, no UI seeding: hands-free while
            // driving must not steal the screen/keyboard.
            searchDestinations(dest, isAutoShare = true)
            return
        }
        if (drivingLockoutShown) return
        if (externalNavDialog?.isShowing == true ||
            externalCommaDialog?.isShowing == true ||
            multiStopDialog?.isShowing == true ||
            sharedDestinationDialog?.isShowing == true
        ) return
        val dialogBlock = externalShareBlockReason(dest, offer.sessionKey)
        if (dialogBlock != null) {
            if (dialogBlock.isSameDestination) {
                ExternalMapNav.markSharedIfMatches(offer)
            }
            return // defer; ticker retries when clear
        }
        fun dismissOffer() {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "external map offer dismissed: " +
                    "source=${offer.source} pkg=${offer.packageName}"
            )
            ExternalMapNav.dismiss(
                dest, android.os.SystemClock.elapsedRealtime(),
                offer.packageName, offer.sessionKey
            )
        }
        externalNavDialogOffer = offer
        externalNavDialog = AlertDialog.Builder(this)
            .setTitle("From ${ExternalMapNav.appName(offer.packageName)}")
            .setMessage("Navigate to $dest in ParamAuto?")
            .setNegativeButton("No") { _, _ -> dismissOffer() }
            .setOnCancelListener { dismissOffer() }
            .setPositiveButton("Navigate") { _, _ ->
                // Revalidate: a destination may have been set
                // while the dialog sat.
                val block = externalShareBlockReason(dest, offer.sessionKey)
                if (block != null && block.isSameDestination) {
                    ExternalMapNav.markSharedIfMatches(offer)
                    return@setPositiveButton
                }
                if (block != null) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "external map offer accepted but blocked: " +
                            "${block.logLabel} dest=$dest"
                    )
                    Toast.makeText(
                        this,
                        "A destination is already set — " +
                            "external destination not sent",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                if (!ExternalMapNav.consumeIfMatches(offer)) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "external map offer stale at accept: $dest"
                    )
                    Toast.makeText(
                        this,
                        "Navigation already ended in " +
                            ExternalMapNav.appName(offer.packageName),
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "external map offer accepted, seeding search: " +
                        "source=${offer.source} pkg=${offer.packageName}"
                )
                topBar.submitExternalQuery(dest)
            }
            .create().also { dialog ->
                dialog.setOnDismissListener {
                    if (ExternalMapNav.sameIdentity(
                            externalNavDialogOffer, offer
                        )
                    ) {
                        externalNavDialogOffer = null
                    }
                }
                DialogRegistry.show(dialog)
            }
    }

    /**
     * Shared gate before resolving or dispatching an armed
     * auto-share: toggle, active typing, and active-route
     * blockers (including same-as-active/queued parity).
     */
    private fun canProceedAutoShare(
        offer: ExternalMapNav.Offer
    ): Boolean {
        if (!ExternalMapAutoSharePrefs.isEnabled(this)) {
            // Toggled off mid-search/resolve: leave pending,
            // dialog path takes it on the next cycle.
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "phone nav auto-share aborted, toggle off: " +
                    offer.destination
            )
            return false
        }
        if (topBar.isSearchInProgress() || userSearchInFlight > 0) {
            // User started typing mid-search/resolve: leave
            // pending so the next cycle re-arms when free.
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "phone nav auto-share deferred, user searching: " +
                    offer.destination
            )
            return false
        }
        val block = externalShareBlockReason(
            offer.destination, offer.sessionKey
        )
        if (block != null) {
            if (block.isSameDestination) {
                ExternalMapNav.markSharedIfMatches(offer)
                return false
            }
            // Leave pending: re-arms when blocker clears and
            // Maps is still navigating.
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "phone nav auto-share dropped at pick: ${block.logLabel} " +
                    "dest=${offer.destination}"
            )
            return false
        }
        return true
    }

    /** Atomic commit + dispatch for direct and resolved auto-share hits. */
    private fun commitAndDispatchAutoShare(
        offer: ExternalMapNav.Offer,
        dest: NavDestination,
        sourceLabel: String
    ) {
        if (!ExternalMapNav.commitAutoShare(
                offer, dest.name, dest.placeName
            )
        ) {
            // Destination changed / session ended / toggle
            // flipped mid-search: never dispatch stale.
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "phone nav auto-share aborted at commit: " +
                    offer.destination
            )
            return
        }
        autoShareRetryOffer = null
        autoShareRetryNotBeforeMs = 0L
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "phone nav auto-share picked ($sourceLabel): ${dest.name} " +
                "for ${offer.destination}"
        )
        handleDestinationSelected(dest)
    }

    /**
     * Final search-result delivery. Interim local rows never
     * reach here, so an auto-share pick is always the ranked
     * best result, exactly once.
     */
    private fun deliverSearchResults(
        query: String,
        results: List<NavDestination>,
        searchFailed: Boolean = false,
        isAutoShare: Boolean = false
    ) {
        // Hands-free auto-share never intrudes on screen, even
        // when superseded by a user search mid-flight.
        if (!isAutoShare) topBar.showResults(results)
        if (!isAutoShare) return
        val offer = pendingAutoShare ?: return
        if (!query.equals(offer.destination, ignoreCase = true)) {
            return
        }
        pendingAutoShare = null // exactly-once, before dispatch
        if (isFinishing || isDestroyed) return // offer survives
        if (results.isEmpty()) {
            // Transient failure retries with backoff; empty
            // success consumes.
            if (searchFailed) {
                deferAutoShareRetry(offer)
            } else {
                ExternalMapNav.consumeIfMatches(offer)
                autoShareRetryOffer = null
                autoShareRetryNotBeforeMs = 0L
            }
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "phone nav auto-share: no results for " +
                    "${offer.destination}, not sent"
            )
            return
        }
        if (!canProceedAutoShare(offer)) return
        // Honor the #1 ranked result: check in-memory resolved
        // cache first, else resolve off-thread instead of skipping
        // to a lower-ranked coordinate-bearing hit.
        val top = SearchCache.applyResolved(results.first())
        if (!top.hasCoordinates && top.source != "comma") {
            if (!ConnectivityMatrix.searchAllowed(
                    ConnectivityMatrix.current()
                )
            ) {
                deferAutoShareRetry(offer)
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "phone nav auto-share deferred offline before " +
                        "resolve: ${offer.destination}"
                )
                return
            }
            pendingAutoShare = offer // single-flight in resolve
            resolveAutoShareCandidate(offer, top)
            return
        }
        commitAndDispatchAutoShare(offer, top, "source=${top.source}")
    }

    /** Bug 128: comma-external destination confirmation.
     *  Never auto-guide; Resume/Clear/Not now, lockout-safe. */
    private fun maybeOfferExternalCommaDestination() {
        val offer = NavStateManager.pendingExternalCommaOffer()
        if (offer == null) {
            if (externalCommaDialog?.isShowing == true) {
                externalCommaDialog?.dismiss()
                externalCommaDialog = null
            }
            return
        }
        if (!activityResumed || isFinishing || isDestroyed) return
        if (drivingLockoutShown) return
        if (externalCommaDialog?.isShowing == true &&
            externalCommaDialogSig != offer.signature) {
            externalCommaDialog?.dismiss(); externalCommaDialog = null
        }
        if (externalCommaDialog?.isShowing == true ||
            externalNavDialog?.isShowing == true ||
            multiStopDialog?.isShowing == true ||
            sharedDestinationDialog?.isShowing == true) return
        var handled = false
        val sig = offer.signature
        val dlg = AlertDialog.Builder(this)
            .setTitle("Comma has a destination")
            .setMessage("Your comma is guiding a destination " +
                "(${offer.summaryText()}). Resume showing guidance " +
                "in ParamAuto, or clear it on the comma?")
            .setPositiveButton("Resume guidance") { _, _ ->
                handled = true; externalCommaDialog = null
                NavStateManager.confirmExternalCommaDestination(sig)
            }
            .setNegativeButton("Clear destination") { _, _ ->
                handled = true; externalCommaDialog = null
                clearExternalCommaDestinationAsync(sig)
            }
            .setNeutralButton("Not now") { _, _ ->
                handled = true; externalCommaDialog = null
                NavStateManager.dismissExternalCommaDestination(sig)
            }
            .setOnCancelListener {
                externalCommaDialog = null
                if (!handled)
                    NavStateManager.dismissExternalCommaDestination(sig)
            }
            .create()
        if (DialogRegistry.show(dlg)) {
            externalCommaDialog = dlg
            externalCommaDialogSig = sig
        }
    }

    private fun clearExternalCommaDestinationAsync(sig: Int) {
        NavStateManager.clearExternalCommaDestinationAsync(
            sig, this) { ok, message ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity,
                        if (ok) "Comma destination cleared"
                        else "Couldn't clear comma destination: $message",
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * FLAG_KEEP_SCREEN_ON only while it earns its battery (audit
     * finding 32): navigating, driving, or actually moving. Parked
     * with the app open, the screen may sleep like any other app.
     * Re-evaluated on the 1 s ticker.
     */
    private fun updateKeepScreenOn() {
        val state = NavStateManager.deviceState?.lowercase()?.trim()
        val want = NavStateManager.activeDestination != null ||
            state == "driving" || state == "started" || state == "engaged" ||
            (NavStateManager.latestPacket?.speedMs ?: 0.0) > 0.5
        val flag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val has = (window.attributes.flags and flag) != 0
        if (want && !has) {
            window.addFlags(flag)
        } else if (!want && has) {
            window.clearFlags(flag)
        }
    }

    private var drivingLockoutDestTv: TextView? = null
    private var drivingLockoutReasonTv: TextView? = null
    private var drivingLockoutDebugTv: TextView? = null
    private var drivingLockoutScroll: android.widget.ScrollView? = null
    private var lastLockoutErrorClass: Class<*>? = null
    private var lastLockoutErrorMs = 0L
    @Volatile private var drivingLockoutShown = false
    private var lockoutRenderFailJournaled = false

    /**
     * VI-1 (Play vc66): while driving, phone features requiring
     * interaction are disabled — a full-screen lockout blocks
     * every touch (dispatchTouchEvent) and back, showing only
     * glanceable destination text. Parked/idle removes it.
     */
    private fun updateDrivingLockout() {
        // Fail open: ANY failure deciding/applying lockout
        // hides the overlay (v106: no AA, speed 0, stranded
        // Driving screen). Visibility is set FIRST, before
        // dialog/journal side effects that could throw.
        try {
            val snap = NavStateManager.phoneLockoutSnapshot()
            // Reason ALWAYS visible (v107/108 live fail:
            // AA parked lockout, no reason line): render
            // reason+debug BEFORE showing, and fail open if
            // the render path is missing/blank — a reason-less
            // lockout must never be shown.
            // Gate text work on locked (review r1): unlocked
            // ticker does no string/UI work; locked renders
            // reason+debug BEFORE visibility below.
            var renderOk = true
            if (snap.locked) {
                renderOk = drivingLockoutScroll != null &&
                    drivingLockoutReasonTv != null &&
                    drivingLockoutDebugTv != null &&
                    snap.reason.isNotBlank()
                val reasonText = "REASON ${snap.reason}"
                val debugText = snap.displayLine
                    .ifBlank { reasonText }
                // Dest too, BEFORE visible: no stale frame.
                val destText = NavStateManager
                    .activeDestination
                    ?.let { "To ${it.name}" } ?: ""
                if (drivingLockoutDestTv?.text?.toString()
                    != destText)
                    drivingLockoutDestTv?.text = destText
                if (drivingLockoutReasonTv?.text?.toString()
                    != reasonText)
                    drivingLockoutReasonTv?.text = reasonText
                if (drivingLockoutDebugTv?.text?.toString()
                    != debugText)
                    drivingLockoutDebugTv?.text = debugText
                if (!renderOk &&
                    !lockoutRenderFailJournaled) {
                    lockoutRenderFailJournaled = true
                    try { ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "driving lockout fail-open render " +
                            "reason=${snap.reason} " +
                            "renderOk=false ${snap.debugLine}")
                    } catch (_: Exception) {}
                }
                if (renderOk) lockoutRenderFailJournaled = false
            } else {
                lockoutRenderFailJournaled = false
            }
            val locked = snap.locked && renderOk
            val debug = snap.debugLine
            // Reconcile with ACTUAL visibility, not only the
            // flag: a stranded/desynced overlay self-heals
            // and journals the real transition.
            val wasShown = drivingLockoutScroll
                ?.visibility == View.VISIBLE
            drivingLockoutScroll?.visibility =
                if (locked) View.VISIBLE else View.GONE
            if (locked) {
                // Re-query CarConnection while locked (5 s
                // throttle inside): a missed disconnect
                // broadcast must self-heal, not strand lockout.
                try {
                    NavStateManager.reprobeCarConnection(
                        "lockout-visible")
                } catch (_: Exception) {}
            }
            if (locked != wasShown ||
                locked != drivingLockoutShown) {
                drivingLockoutShown = locked
                if (locked) {
                    drivingLockoutScroll?.scrollTo(0, 0)
                    try {
                        externalNavDialog?.dismiss()
                        externalNavDialog = null
                        multiStopDialog?.dismiss()
                        multiStopDialog = null
                        sharedDestinationDialog?.dismiss()
                        sharedDestinationDialog = null
                        closePlaceConflictSheetProgrammatically()
                        DialogRegistry.dismissAll()
                        val imm = getSystemService(
                            android.view.inputmethod
                                .InputMethodManager::class.java)
                        imm?.hideSoftInputFromWindow(
                            window.decorView.windowToken, 0)
                        currentFocus?.clearFocus()
                    } catch (_: Exception) {}
                }
                try { ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "driving lockout overlay " +
                        "${if (locked) "shown" else "hidden"} " +
                        "reason=${snap.reason} renderOk=$renderOk $debug overlay=" +
                        "${if (drivingLockoutScroll == null)
                            "missing" else "present"}")
                } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            drivingLockoutScroll?.visibility = View.GONE
            drivingLockoutShown = false
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (e.javaClass != lastLockoutErrorClass ||
                nowMs - lastLockoutErrorMs > 60_000L) {
                lastLockoutErrorClass = e.javaClass
                lastLockoutErrorMs = nowMs
                try {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "driving lockout failed open: " +
                            e.javaClass.simpleName)
                } catch (_: Exception) {}
            }
        }
    }

    enum class MapPickMode {
        HOME,
        OFFICE
    }

    private var currentMapPickMode: MapPickMode? = null
    private var mapPickMarker: Marker? = null
    private lateinit var mapPickBanner: LinearLayout
    private lateinit var mapPickInstructionTv: TextView
    private lateinit var mapPickAddressTv: TextView
    private lateinit var mapPickConfirmBtn: TextView
    private lateinit var mapPickCancelBtn: TextView
    private var pendingPickedDest: NavDestination? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        UsageCounters.init(this)
        // I-64 predictive back; I-65 StrictMode in debug builds.
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { if (!handleBack()) moveTaskToBack(false) }
        }
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            android.os.StrictMode.setThreadPolicy(
                android.os.StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads().detectDiskWrites().detectNetwork()
                    .penaltyLog().build()
            )
        }
        AppNotifications.ensureChannel(this)
        // POST_NOTIFICATIONS requested once from onResume (NF-3
        // TBT notification needs it on Android 13+), not at launch
        // alongside location/Bluetooth prompts.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        // FLAG_KEEP_SCREEN_ON is managed by updateKeepScreenOn()
        // (audit finding 32) — no longer unconditional.
        super.onCreate(savedInstanceState)

        NavStateManager.appContext = applicationContext
        dialogs = SettingsDialogs(this)
        // Addendum 126: restore a pending comma software install so the
        // badge shows "Updating…" from the first frame after a restart.
        NavStateManager.softwareUpdatePending = SoftwareUpdateIntentStore.load(this) != null
        // Addendum 128: restore the last known comma channel; a first
        // install has none stored and resolves to stable until the
        // first software status is read (CommaBranch.kt).
        NavStateManager.commaBranch = CommaBranchStore.load(this)
        topBar = TopSearchBar(
            this,
            onSearchQuery = { searchDestinations(it) },
            onDestinationSelected = { handleDestinationSelected(it) },
            onConfigureHomeRequested = { startMapPickMode(MapPickMode.HOME) },
            onConfigureOfficeRequested = { startMapPickMode(MapPickMode.OFFICE) },
            onStarDestinationClicked = { toggleStarDestination(it) },
            onVoiceSearchRequested = { startVoiceSearch() }
        )
        topBar.onBoundsChanged = {
            if (NavStateManager.commaConnectOnline) {
                updateCommaConnectBanner(AthenaNavSync.snapshot)
            }
            updateBlinkerBsmTop()
        }
        turnBanner = TurnBannerView(this, onEndRouteClick = { endRouteByUser() })
        turnBanner.onBoundsChanged = { updateBlinkerBsmTop() }
        tripInfoBar = TripInfoBar(this, onCloseClick = { endRouteByUser() }, onShareClick = { shareEta() })
        arrivalCard = ArrivalCardView(this, onDoneClick = { arrivalCard.hide() })
        driveSummaryCard = DriveSummaryView(this, onDoneClick = { driveSummaryCard.hide() })
        lastDriveCard = LastDriveCardView(this, onDismissClick = { lastDriveCard.hide() })
        hud = HudOverlay(this,
            onStatusClick = { if (unlockedOrToast()) dialogs.showConnectionModeDialog(client) { updateStatus() } },
            onSettingsClick = {
                // I-84: the map may show over the lock screen for
                // driving, but settings/pairing/destination changes
                // require an unlocked phone.
                if (unlockedOrToast()) dialogs.showSettingsMenu(
                    client,
                    { recenterToVehicle() },
                    { openExternalMap() },
                    { updateStatus() },
                    { hud.updateVoltage(it) },
                    { applyCurrentTheme() },
                    { toggleSimulation() }
                )
            },
            onSimClick = { toggleSimulation() },
            onAltRoutesClick = { toggleRoutesOverview() },
            onRecenterClick = { recenterToVehicle() },
            onSpeedCardClick = { recenterToVehicle() },
            onCompassClick = { toggleNorthUp() },
            onUpdateBadgeClick = { if (unlockedOrToast()) dialogs.showSoftwareUpdateDialog(client) },
            onSpeedLimitLongPress = { if (unlockedOrToast()) dialogs.showOffsetsGlanceDialog(client) },
            onGpuClick = { GpuDialog.show(this) }
        )

        // Startup split (Param, 2026-11-07): the canvas and HUD
        // draw immediately; everything heavy — the disk caches,
        // MapLibre, the MapView itself — loads after the first
        // frame in finishStartup(). onStart attaches the client
        // exactly as before.
        val root = buildContentView(savedInstanceState)
        setContentView(root)
        root.post { finishStartup(savedInstanceState) }
        freshnessHandler.post(freshnessTicker)
    }

    private var startupFinished = false

    /**
     * Phase 2 of startup: runs once, after the first frame is on
     * screen, so tapping the app icon shows the canvas immediately
     * instead of a blank wait (Param, 2026-11-07). Pure disk work
     * (the cache scans) goes to a background thread; the tile
     * interceptor self-inits its cache lazily if a request races
     * ahead of the scan.
     */
    private fun finishStartup(savedInstanceState: Bundle?) {
        if (startupFinished || isDestroyed) return
        startupFinished = true
        Thread {
            try { CommaTileDiskCache.init(this) } catch (e: Exception) { Log.w("MainActivity", "Tile cache init failed: ${e.message}") }
            try { MapFrameDiskCache.init(this) } catch (e: Exception) { Log.w("MainActivity", "Frame cache init failed: ${e.message}") }
        }.start()
        val c = client ?: CommaClient.getInstance(this).also { client = it }
        try {
            MapLibre.getInstance(this, c.mapboxToken ?: "", WellKnownTileServer.Mapbox)
        } catch (_: Exception) {
            try { MapLibre.getInstance(this) } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        }
        installTileHttpClient()
        vehicleIcon = try { IconFactory.getInstance(this).fromBitmap(VehicleChevron(this).createBitmap()) } catch (_: Exception) { null }
        createMapView(savedInstanceState)
        MapSourceChoice.effectiveMapboxToken()?.let { tok ->
            MapTileHealth.probeAsync(tok) { runOnUiThread { if (!isDestroyed) applyCurrentTheme() } }
        }
        // I-59: render-from-state on cold start. addListener does
        // not replay, so a trip already live in shared state
        // (started from the car/comma before the phone opened)
        // never reached the phone mirror until an unrelated state
        // change fired. Hydrate BEFORE the launch intents so a
        // shared/view intent still takes precedence (agy review).
        NavStateManager.restoreActiveDestination(this)
        navStateListener()
        ensureInitialPhoneRoute()
        handleSharedIntent(intent)
        handleViewIntent(intent)
        handleOpenDrivingModelsIntent(intent)
        // First-run onboarding (Param, 2026-11-20): two steps —
        // connect to the comma, then map keys. Shown once, after the
        // map is up; the same pages live in Settings afterwards.
        if (Onboarding.shouldShow(this)) {
            freshnessHandler.postDelayed({
                if (!isDestroyed && Onboarding.shouldShow(this)) {
                    dialogs.showOnboardingDialog(
                        c, onStatusRefresh = { updateStatus() }
                    )
                }
            }, 800)
        }
    }

    /**
     * finishStartup, MapLibre HTTP stack (extracted 2026-11-08):
     * the tile-serving OkHttp client — phone disk cache first,
     * CARTO fallback caching, comma tiles with the Galaxy
     * session cookie and one 401 relogin retry.
     */
    private fun installTileHttpClient() {
        try {
            val okHttpClient = okhttp3.OkHttpClient.Builder()
                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val req = chain.request()
                    val url = req.url
                    val urlStr = url.toString()
                    if (android.util.Log.isLoggable("ParamAutoMap", android.util.Log.DEBUG)) {
                        // key= (Google tiles), access token
                        // (Mapbox) and session= never reach logcat.
                        val redacted = GoogleApiIdentity.sanitize(urlStr)
                        android.util.Log.d("ParamAutoMap", "OkHttp tile/web request: $redacted")
                    }
                    // Google Map Tiles: MapLibre fetches
                    // tile.googleapis.com/v1/2dtiles/... through
                    // this client, and an Android-restricted key
                    // 403s every tile without the identity headers
                    // (the createSession call alone having them
                    // only switched the map onto blank tiles).
                    if (GoogleApiIdentity.isTileHost(url.host)) {
                        val googleReq = GoogleApiIdentity.apply(
                            req.newBuilder()
                        ).build()
                        val response = try {
                            chain.proceed(googleReq)
                        } catch (e: Exception) {
                            PhoneGoogle.journalGoogleError(
                                "tiles",
                                "google tiles fetch failed: " +
                                    GoogleApiIdentity.sanitize(e.message)
                            )
                            throw e
                        }
                        if (!response.isSuccessful) {
                            val body = try {
                                response.peekBody(
                                    BoundedIo.MAX_ERROR_PREFIX_BYTES
                                        .toLong()
                                ).string()
                            } catch (e: Exception) {
                                ""
                            }
                            PhoneGoogle.journalGoogleError(
                                "tiles",
                                "google tiles HTTP ${response.code}: " +
                                    GoogleApiIdentity.errorReason(body)
                            )
                            if (response.code == 400 ||
                                response.code == 403
                            ) {
                                // Session rejected: drop it so the
                                // next style refresh mints a new one
                                // instead of blank tiles until expiry.
                                NavStateManager.googleTilesSession = null
                                NavStateManager
                                    .googleTilesSessionExpirySec = 0
                            }
                        }
                        return@addInterceptor response
                    }
                    if (url.host == "tile.openstreetmap.org") {
                        return@addInterceptor chain.proceed(
                            req.newBuilder()
                                .header("User-Agent", "ParamAuto/1.0 (Android; bogala.in)")
                                .build()
                        )
                    }
                    val isCommaTile = urlStr.contains("/api/navigation/map/tiles/")
                    val isCartoTile = urlStr.contains("basemaps.cartocdn.com")
                    val isTileRequest = isCommaTile || isCartoTile

                    var tileZ: Int? = null
                    var tileX: Int? = null
                    var tileY: Int? = null
                    var tileTheme = "dark"

                    if (isCommaTile) {
                        val pathSegments = url.pathSegments
                        val tilesIdx = pathSegments.indexOf("tiles")
                        if (tilesIdx in 0..pathSegments.size - 4) {
                            tileZ = pathSegments[tilesIdx + 1].toIntOrNull()
                            tileX = pathSegments[tilesIdx + 2].toIntOrNull()
                            tileY = pathSegments[tilesIdx + 3].removeSuffix(".png").toIntOrNull()
                            tileTheme = url.queryParameter("theme") ?: "dark"
                        }
                    } else if (isCartoTile) {
                        val pathSegments = url.pathSegments
                        if (pathSegments.size >= 3) {
                            tileZ = pathSegments[pathSegments.size - 3].toIntOrNull()
                            tileX = pathSegments[pathSegments.size - 2].toIntOrNull()
                            tileY = pathSegments[pathSegments.size - 1].removeSuffix(".png").toIntOrNull()
                            tileTheme = if (urlStr.contains("dark_all")) "dark" else "light"
                        }
                    }

                    // One provider scope for read AND write: a tile
                    // fetched from CARTO must never be cached as a
                    // comma tile or vice versa (2026-12-19).
                    val tileSource = if (isCartoTile) {
                        CommaTileDiskCache.SOURCE_CARTO
                    } else {
                        CommaTileDiskCache.SOURCE_COMMA
                    }
                    if (isTileRequest && tileZ != null && tileX != null && tileY != null) {
                        val cachedBytes = CommaTileDiskCache.getTileBytes(
                            tileZ, tileX, tileY, tileTheme, tileSource)
                        if (cachedBytes != null) {
                            return@addInterceptor okhttp3.Response.Builder()
                                .request(req)
                                .protocol(okhttp3.Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK (from phone disk cache)")
                                .header("Content-Type", "image/png")
                                .header("Cache-Control", "public, max-age=31536000, immutable")
                                .header("X-ParamAuto-Cache", "HIT-PHONE-DISK")
                                .body(cachedBytes.toResponseBody("image/png".toMediaTypeOrNull()))
                                .build()
                        }
                    }

                    if (isCartoTile) {
                        val cartoReq = req.newBuilder()
                            .header("User-Agent", "ParamAuto/1.0")
                            .build()
                        val response = try {
                            chain.proceed(cartoReq)
                        } catch (e: Exception) {
                            return@addInterceptor okhttp3.Response.Builder()
                                .request(req)
                                .protocol(okhttp3.Protocol.HTTP_1_1)
                                .code(504)
                                .message("CARTO unreachable: ${e.message}")
                                .body(ByteArray(0).toResponseBody("text/plain".toMediaTypeOrNull()))
                                .build()
                        }
                        if (response.isSuccessful && tileZ != null && tileX != null && tileY != null) {
                            val body = response.body
                            if (body != null) {
                                // bytes() consumes/closes the body:
                                // always rebuild, even when empty, or
                                // MapLibre reads a closed stream.
                                val bytes = body.bytes()
                                if (bytes.isNotEmpty()) {
                                    CommaTileDiskCache.putTileBytes(
                                        tileZ, tileX, tileY, tileTheme, bytes, tileSource)
                                }
                                return@addInterceptor response.newBuilder()
                                    .header("Cache-Control", "public, max-age=31536000, immutable")
                                    .header("X-ParamAuto-Cache", "MISS-CARTO-SAVED")
                                    .body(bytes.toResponseBody("image/png".toMediaTypeOrNull()))
                                    .build()
                            }
                        }
                        return@addInterceptor response
                    }

                    // I-07: attach the Galaxy session cookie only
                    // to comma tiles or an exact private-LAN :8082
                    // host — never to any URL containing ":8082".
                    val isPrivate8082 = req.url.port == 8082 &&
                        PrivateHostPolicy.isPrivateLanHost(req.url.host)
                    // A tile path on an untrusted host must not
                    // receive the session cookie either (agy review).
                    val cookieHostAllowed =
                        PrivateHostPolicy.isGalaxyNavigationAllowed(req.url.scheme, req.url.host)
                    if ((isCommaTile && cookieHostAllowed) || isPrivate8082) {
                        var token = GalaxyCloudSession.currentLocalToken()
                            ?: GalaxyCloudSession.currentToken()
                        val newReq = if (!token.isNullOrEmpty()) {
                            req.newBuilder()
                                .header("Cookie", "${GalaxyCloudSession.COOKIE_NAME}=$token")
                                .build()
                        } else {
                            req
                        }
                        var response: okhttp3.Response? = try {
                            chain.proceed(newReq)
                        } catch (e: Exception) {
                            if (!isCommaTile) throw e
                            null
                        }

                        if (response != null && response.code == 401) {
                            response.close()
                            // Closed: never return it if relogin/retry
                            // below cannot produce a fresh response.
                            response = null
                            val commaIp = NavStateManager.commaIp
                            if (!commaIp.isNullOrBlank()) {
                                val base = SgGalaxyClient.baseUrlFor(commaIp)
                                GalaxyCloudSession.relogin(base, NavStateManager.isGalaxyCloud)
                                token = GalaxyCloudSession.currentLocalToken() ?: GalaxyCloudSession.currentToken()
                                if (!token.isNullOrEmpty()) {
                                    val retriedReq = req.newBuilder()
                                        .header("Cookie", "${GalaxyCloudSession.COOKIE_NAME}=$token")
                                        .build()
                                    response = try { chain.proceed(retriedReq) } catch (_: Exception) { null }
                                }
                            }
                        }

                        // If tile was fetched from Comma, cache it to phone disk
                        if (isCommaTile && response != null && response.isSuccessful && tileZ != null && tileX != null && tileY != null) {
                            val body = response.body
                            if (body != null) {
                                val contentType = body.contentType()
                                val bytes = body.bytes()
                                if (bytes.isNotEmpty()) {
                                    CommaTileDiskCache.putTileBytes(tileZ, tileX, tileY, tileTheme, bytes)
                                }
                                // Rebuild even when empty: bytes()
                                // consumed/closed the original body.
                                return@addInterceptor response.newBuilder()
                                    .header("Cache-Control", "public, max-age=31536000, immutable")
                                    .header("X-ParamAuto-Cache", "MISS-COMMA-SAVED")
                                    .body(bytes.toResponseBody(contentType ?: "image/png".toMediaTypeOrNull()))
                                    .build()
                            }
                        }

                        if (isCommaTile) {
                            android.util.Log.w("ParamAutoMap", "Comma tile response: code=${response?.code} (msg=${response?.message}) for ${GoogleApiIdentity.sanitize(urlStr)}")
                        }
                        if (response == null) {
                            // Auth retry failed / tile unreachable:
                            // never fall back to an unauthenticated
                            // chain.proceed(req) third attempt.
                            return@addInterceptor okhttp3.Response.Builder()
                                .request(req)
                                .protocol(okhttp3.Protocol.HTTP_1_1)
                                .code(504)
                                .message("Tile unreachable")
                                .body(ByteArray(0).toResponseBody("text/plain".toMediaTypeOrNull()))
                                .build()
                        }

                        return@addInterceptor response
                    }
                    chain.proceed(req)
                }
                .build()
            org.maplibre.android.module.http.HttpRequestUtil.setOkHttpClient(okHttpClient)
        } catch (e: Exception) {
            Log.w("MainActivity", "Failed to configure MapLibre OkHttpClient: ${e.message}")
        }
    }

    @Volatile private var activityResumed: Boolean = false
    private var locationManager: LocationManager? = null
    private var lastLocationTimeMs: Long = 0L
    private var lastLocationAccuracy: Float = Float.MAX_VALUE
    // C5: chevron bitmaps are cached per 5°-quantized bearing; the camera
    // position animation is throttled; route draws are skipped when unchanged.
    private var lastRenderedBearingDeg: Int = -1
    private val chevronBitmapCache = mutableMapOf<Int, Bitmap>()
    private var lastCameraAnimMs: Long = 0L
    private var lastDrawnRoutes: List<RouteOption>? = null
    private var lastDrawnSelectedRouteId: Int = -1

    private val phoneLocationListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            if (SimulationEngine.isSimulating) return
            // The feeder must see every real fix while a session is active —
            // including when the comma's own GPS makes the rest of this
            // listener a no-op below. It self-gates on isFeeding.
            PhoneGpsFeeder.onLocation(loc)
            NavStateManager.notePhoneSpeed(loc)
            if (!loc.hasAccuracy() || loc.accuracy <= 100f) {
                NavStateManager.notePhoneLocation(GpsPosition(
                loc.latitude, loc.longitude,
                bearing = if (loc.hasBearing()) loc.bearing.toDouble() else 0.0,
                speed = if (loc.hasSpeed()) loc.speed.toDouble() else 0.0,
                hasFix = true))
            }
            // Phone-side guidance (Addendum 145): while a destination
            // is queued the comma is not navigating, so the phone
            // guides from its own fixes. This is the standalone
            // map-app mode — nothing is sent to the comma — so it
            // runs before the Cloud gate and the Phone Data toggles
            // below, which govern phone data used alongside a comma
            // session.
            maybeRunPhoneGuidance(loc)
            // Phone location/speed serve the phone's own navigation
            // and displays on every transport (Addendum 176: the
            // Cloud rule gates only data SENT to the comma). A
            // fresh comma fix still wins over the phone's.
            if (client?.commaFound == true && NavStateManager.latestPacket?.gps?.hasFix == true) return
            val useLoc = NavStateManager.usePhoneLocation
            val useSpd = NavStateManager.usePhoneSpeed
            if (!useLoc && !useSpd) return
            val now = System.currentTimeMillis()
            if (loc.hasAccuracy() && loc.accuracy > 100f && (now - lastLocationTimeMs) < 3000 && lastLocationAccuracy < 30f) {
                return
            }
            lastLocationTimeMs = now
            if (loc.hasAccuracy()) lastLocationAccuracy = loc.accuracy

            val gps = GpsPosition(
                latitude = loc.latitude,
                longitude = loc.longitude,
                bearing = if (loc.hasBearing()) loc.bearing.toDouble() else (currentGps?.bearing ?: 0.0),
                speed = if (loc.hasSpeed()) loc.speed.toDouble() else 0.0,
                hasFix = true
            )
            if (useLoc) {
                currentGps = gps
                NavStateManager.updateGps(if (useSpd) gps else gps.copy(speed = 0.0))
            }
            runOnUiThread {
                if (useLoc && !isRoutesOverviewActive) {
                    updateMapPosition(gps, animate = true)
                }
                if (useSpd && loc.hasSpeed()) {
                    hud.updateSpeed(
                        loc.speed.toDouble(),
                        (latestPacket?.speedLimit?.limitMs ?: 0.0).takeIf { it > 0.0 }
                            ?: if (NavStateManager.usePhoneSpeedLimit)
                                NavStateManager.speedLimitMph / Units.MS_TO_MPH else 0.0
                    )
                }
                if (useLoc && loc.hasBearing() && !isNorthUp) {
                    hud.updateBearing(loc.bearing.toDouble())
                }
                if (useLoc && activeDestination != null) {
                    // Addendum 182: only the comma's own guidance
                    // feeds the banner from here — while the phone
                    // is the navigator (comma not guiding fresh),
                    // the guidance driver owns the banner, and a
                    // stale packet maneuver would blank it.
                    val commaGuiding = PhoneGuidance.commaIsGuiding(
                        NavStateManager.lastPacketReceivedAtMs,
                        latestPacket?.nav?.valid == true,
                        System.currentTimeMillis()
                    )
                    if (commaGuiding) {
                        turnBanner.update(
                            latestPacket?.nav ?: NavManeuver(), activeDestination
                        )
                    }
                }
            }
        }

        @Deprecated("Deprecated in API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    private val navStateListener: () -> Unit = {
        runOnUiThread {
            updateDrivingLockout()
            updateStatus()
            // Home-screen widget (Feature 20): persist the last-known
            // comma state for the widget; change-gated inside the updater.
            CommaWidgetUpdater.refresh(this)
            // Offline queue chip (Feature 10): cheap setter, refreshed on
            // every state change.
            if (::topBar.isInitialized) {
                topBar.setQueuedDestination(
                    NavStateManager.queuedDestination,
                    NavStateManager.queuedOutOfSync
                ) {
                    cancelQueuedDestination()
                }
                // Same queued state on the nav banner (Addendum 122):
                // the top bar is hidden while navigating, so the banner
                // row is the one queued popup on screen then.
                if (::turnBanner.isInitialized) {
                    turnBanner.setRouteSyncNotice(
                        if (NavStateManager.routeSyncOutOfSync) {
                            NavStateManager.routeSyncMessage
                        } else {
                            null
                        }
                    )
                    turnBanner.setQueued(
                        NavStateManager.queuedDestination,
                        NavStateManager.queuedOutOfSync
                    ) {
                        cancelQueuedDestination()
                    }
                }
                // Comma places (Feature 8): re-render open suggestions only
                // when the comma's lists actually changed. Favorites and
                // recents are signed separately (agy, 2026-12-05): a place
                // crossing the favorites/recents boundary with the combined
                // sequence unchanged must still refresh, or an open list
                // keeps a stale star.
                val favSig = NavStateManager.commaFavorites.joinToString("|") {
                    "${it.name}@${it.latitude},${it.longitude}:${it.commaLabel.orEmpty()}"
                }
                val recSig = NavStateManager.commaRecents.joinToString("|") {
                    "${it.name}@${it.latitude},${it.longitude}"
                }
                val commaSig = "$favSig||$recSig"
                if (commaSig != lastCommaPlacesSig) {
                    lastCommaPlacesSig = commaSig
                    // Addendum 183: refresh unconditionally, not only
                    // while the suggestions panel is showing.
                    // refreshSuggestions() rebuilds the quick chips
                    // every call and re-renders the panel only when it
                    // is visible — gating the call on panel visibility
                    // left the home-screen Home/Work chips holding the
                    // destinations captured at view creation (cold
                    // start, before the places cache hydrated or the
                    // first snapshot arrived = unconfigured), so after
                    // every install the chips opened "Set Home/Work
                    // location" instead of navigating, all session.
                    topBar.refreshSuggestions()
                }
                maybeShowPlaceNameConflict()
            }
            // Arrival card (Feature 2): consume a pending arrival exactly
            // once and show it over the (now ended) navigation UI.
            NavStateManager.pendingArrival?.let { summary ->
                NavStateManager.pendingArrival = null
                if (::arrivalCard.isInitialized) arrivalCard.show(summary)
                if (NavStateManager.claimWaypointAdvance()) advanceWaypointQueue()
                PhoneGpsFeeder.stopIfNothingNeedsSharing("arrived at destination")
            }
            // The feed also stops when navigation ends any other way
            // (comma-side clear, end route): no active destination
            // outside the send grace window means the trip is over.
            PhoneGpsFeeder.stopIfNothingNeedsSharing(
                "navigation ended, no active destination")
            // State/presence flip only (not every telemetry tick):
            // refresh BOTH markers now, not on the next GPS fix.
            val markerGate = listOf(NavStateManager.deviceState,
                NavStateManager.isConnected,
                CommaLocationStore.last != null,
                BleBridgeClient.isSharedClientConnected())
            if (markerGate != lastMarkerGate && mapLibreMap != null) {
                lastMarkerGate = markerGate
                currentGps?.let { updateMapPosition(it, animate = false) }
                    ?: mapLibreMap?.let { syncCommaCarMarker(it) }
            } else if (commaCarMarker != null) {
                // Keep parked age/dimming/expiry fresh (r4).
                mapLibreMap?.let { syncCommaCarMarker(it) }
            }
            // Drive summary (Day 3): consume a finished trip exactly once.
            // If the arrival card just showed for this same trip, the
            // summary joins it as a "Driven:" line instead of a second
            // stacked card; otherwise it shows as its own card.
            NavStateManager.pendingDriveSummary?.let { summary ->
                NavStateManager.pendingDriveSummary = null
                if (::driveSummaryCard.isInitialized) {
                    if (::arrivalCard.isInitialized && arrivalCard.isShowing) {
                        arrivalCard.showDriveSummary(summary)
                    } else {
                        driveSummaryCard.show(summary)
                    }
                }
            }
            // Comma Connect read-back (2026-12-25): location +
            // directions from comma even when destination was
            // set on comma/connect app and phone data removed.
            if (NavStateManager.connectionMode ==
                CommaClient.MODE_COMMA_CONNECT) {
                val snap = AthenaNavSync.snapshot
                snap.commaGps?.takeIf { it.hasFix }?.let { g ->
                    // Only move camera on a NEW comma fix; a
                    // status tick must not undo user pan/zoom.
                    if (NavStateManager.lastPhoneLocation == null &&
                        g != currentGps) {
                        currentGps = g
                        updateMapPosition(g, animate = false)
                    }
                }
                if (::turnBanner.isInitialized) {
                    updateCommaConnectBanner(snap)
                }
                updateTripInfo(activeDestination, latestPacket)
                val ccRoute = NavStateManager.commaConnectRoute
                if (ccRoute != null) {
                    if (activeRoutes != listOf(ccRoute)) {
                        activeRoutes = listOf(ccRoute)
                        selectedRouteId = ccRoute.id
                        drawRoutesOnMap(activeRoutes, ccRoute.id)
                        // ETA bar owned by updateTripInfo above
                        // (comma remaining / honest waiting);
                        // route object 0/0 must not overwrite it
                        // with "Arrival time unavailable".
                    }
                } else if (ccRoute == null &&
                    NavStateManager.activeDestination == null &&
                    activeRoutes.any {
                        it.id == NavStateManager.COMMA_CONNECT_ROUTE_ID
                    }) {
                    activeRoutes = emptyList()
                    drawRoutesOnMap(emptyList(), -1)
                    tripInfoBar.hide()
                }
            }
            // Cleanup outside the mode guard: switching away
            // from Comma Connect must not leave its route/banner.
            if (NavStateManager.connectionMode !=
                CommaClient.MODE_COMMA_CONNECT &&
                NavStateManager.activeDestination == null) {
                if (activeRoutes.any {
                        it.id == NavStateManager.COMMA_CONNECT_ROUTE_ID
                    }) {
                    activeRoutes = emptyList()
                    drawRoutesOnMap(emptyList(), -1)
                    tripInfoBar.hide()
                }
                if (::turnBanner.isInitialized) {
                    updateCommaConnectBanner(
                        AthenaNavSyncPolicy.Snapshot(
                            phase = AthenaNavSyncPolicy.Phase.STOPPED))
                }
            }
            if (isSyncingNavState) return@runOnUiThread
            val dest = NavStateManager.activeDestination
            val cur = activeDestination
            val destChanged = if (dest == null) {
                cur != null
            } else {
                cur == null || !cur.isSameAs(dest)
            }
            if (destChanged) {
                isSyncingNavState = true
                try {
                    if (dest != null) {
                        // I-59: the SHARED cleared latch is the
                        // authority, not this activity's local copy.
                        // A car/search selection resets only the
                        // shared latch (markDestinationSelected), so
                        // gating on the local copy left a destination
                        // cleared on the phone and restarted from the
                        // car showing on the car forever and never on
                        // the phone. applyDestination resets the
                        // local latch; clear the cleared record too.
                        if (PhoneNavSyncPolicy.shouldApplySharedDestination(
                                sharedDestinationPresent = true,
                                sharedCleared = NavStateManager.navClearedByUser
                            )
                        ) {
                            lastClearedDestination = null
                            applyDestination(dest, notifySharedState = false, sendToDevice = false)
                        }
                    } else if (cur != null) {
                        // Mirror-only clear: shared state already
                        // ended this trip — never send another clear
                        // to the comma (agy I-59 review).
                        clearNavigation(notifySharedState = false, sendClearToComma = false)
                    }
                } finally {
                    isSyncingNavState = false
                }
                // Clear the mirror + polylines so the old trip's
                // routes never linger into the new one; the
                // route-sync block below then draws the adopted
                // trip's already-present routes in the same pass
                // (agy I-59 review: skipping it on adoption left
                // cold-start/warm-resume with no polyline until an
                // unrelated notify).
                activeRoutes = emptyList()
                selectedRouteId = 0
                drawRoutesOnMap(emptyList(), -1)
            }
            if (activeDestination != null) {
                // If route changed without destination changing (e.g. from comma status polling)
                // Addendum 162: while phone guidance navigates on a
                // phone-fetched route and the comma has supplied no
                // routes FOR THIS TRIP, the phone route is the
                // displayed route (agy round-3 F1: the raw route
                // set can still hold a previous trip's routes).
                val commaRoutes = NavStateManager.commaRoutesForActiveTrip()
                // RouteSync dual draw: out of sync after a failed
                // resync — phone route (blue, selected) AND comma
                // route (magenta) together, so the driver sees
                // both roads instead of one silently winning.
                val syncPhone = if (NavStateManager.routeSyncOutOfSync) {
                    NavStateManager.phoneRouteForActiveTrip()
                } else {
                    null
                }
                val syncComma = if (syncPhone != null) {
                    NavStateManager.commaSelectedRouteForActiveTrip()
                } else {
                    null
                }
                val phoneRoute = if (commaRoutes.isEmpty()) NavStateManager.phoneGuidanceRoute() else null
                val ccRoute = NavStateManager.commaConnectRoute
                    ?.takeIf { NavStateManager.connectionMode == CommaClient.MODE_COMMA_CONNECT }
                val sharedRoutes = when {
                    ccRoute != null -> listOf(ccRoute)
                    syncPhone != null && syncComma != null -> listOf(
                        syncPhone.copy(id = RouteSync.PHONE_ROUTE_DISPLAY_ID),
                        syncComma
                    )
                    // Phone guidance: selected + gray alternates.
                    phoneRoute != null -> NavStateManager.displayRoutes()
                    else -> commaRoutes
                }
                val sharedSel = when {
                    ccRoute != null -> ccRoute.id
                    syncPhone != null && syncComma != null ->
                        RouteSync.PHONE_ROUTE_DISPLAY_ID
                    phoneRoute != null -> phoneRoute.id
                    else -> NavStateManager.selectedRouteId
                }
                // Phone-only guidance route: no comma snapshot ever
                // triggers the speed-limit fetch, so "--" forever.
                // maybeFetchRouteLimits self-gates (toggle, internet,
                // route key, in-flight).
                if (sharedRoutes != activeRoutes || sharedSel != selectedRouteId) {
                    if (phoneRoute != null) {
                        CommaClient.instance?.maybeFetchRouteLimits(phoneRoute)
                    }
                    activeRoutes = sharedRoutes
                    selectedRouteId = sharedSel
                    if (sharedRoutes.isNotEmpty()) {
                        drawRoutesOnMap(
                            sharedRoutes, sharedSel,
                            commaSyncRouteId = syncComma?.id
                        )
                        val chosen = ccRoute ?: syncPhone
                            ?: NavStateManager.commaSelectedRouteForActiveTrip() ?: phoneRoute
                        if (chosen != null) {
                            if (chosen.durationMin <= 0 && chosen.distanceMiles <= 0.0) {
                                // Route carries no provided duration/distance:
                                // don't show 0/0 — but a destination IS set, so
                                // the bar stays with ETA unavailable and the
                                // exit reachable (Addendum 174).
                                if (NavStateManager.activeDestination != null ||
                                    NavStateManager.queuedDestination != null
                                ) {
                                    tripInfoBar.showNoEta()
                                } else {
                                    tripInfoBar.hide()
                                }
                            } else {
                                tripInfoBar.update(chosen.durationMin, chosen.distanceMiles)
                            }
                        }
                    } else {
                        drawRoutesOnMap(emptyList(), -1)
                        // No routes at all (e.g. destination queued, comma
                        // unreachable): same rule — destination set means
                        // the bar shows (Addendum 174).
                        if (NavStateManager.activeDestination != null ||
                            NavStateManager.queuedDestination != null
                        ) {
                            tripInfoBar.showNoEta()
                        } else {
                            tripInfoBar.hide()
                        }
                    }
                }
            }

            // Invariant: If there is no active destination anywhere, ensure no route polylines linger
            val hasCommaConnectRoute =
                NavStateManager.connectionMode ==
                    CommaClient.MODE_COMMA_CONNECT &&
                    NavStateManager.commaConnectRoute != null
            if (!hasCommaConnectRoute &&
                NavStateManager.activeDestination == null && activeDestination == null &&
                (routePolylines.isNotEmpty() || altRouteMarkers.isNotEmpty() || activeRoutes.isNotEmpty())
            ) {
                activeRoutes = emptyList()
                drawRoutesOnMap(emptyList(), -1)
                tripInfoBar.hide()
            }
            // End Route confidence (backlog #3): while an end state is
            // visible, a bottom card shows it (moved off the top in
            // Addendum 122 so it never covers the search bar) —
            // "Ending route…" in flight, "Route ended ✓" once the
            // comma confirms, "⚠ Comma still navigating" when the
            // device kept the destination (tap the card to retry). A
            // live destination always wins over a stale end state.
            // Driven last so a clearNavigation inside this listener
            // cannot hide the banner after it is shown.
            if (::turnBanner.isInitialized) {
                if (EndRouteConfidence.isVisible(
                        NavStateManager.endRouteState,
                        NavStateManager.activeDestination != null,
                        NavStateManager.endRouteAtMs, System.currentTimeMillis(),
                        NavStateManager.isConnected,
                        NavStateManager.endAttemptWasStuckRetry
                    )
                ) {
                    turnBanner.showEndState(NavStateManager.endRouteState, NavStateManager.endRouteDestName)
                } else {
                    turnBanner.hideEndState()
                }
            }
            updateStatus()
        }
    }

    private val isAutoConfiguring = java.util.concurrent.atomic.AtomicBoolean(false)

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            if (action == BluetoothDevice.ACTION_ACL_CONNECTED || action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                val name = try { device.name } catch (_: SecurityException) { null }
                val addr = device.address ?: ""
                val curMode = client?.getConnectionMode() ?: CommaClient.MODE_AUTO
                // H1: single bridge matcher — a Galaxy Buds/Watch
                // connecting must not count as the comma.
                if (CommaDeviceMatcher.isBridge(
                        name,
                        try { device.uuids?.map { it.uuid.toString() } } catch (_: SecurityException) { null }
                    ) &&
                    (curMode == CommaClient.MODE_AUTO || curMode == CommaClient.MODE_BLUETOOTH)) {
                    if (BleBridgeClient.hasPairingKey(context)) {
                        BleBridgeClient.startIfPaired(context)
                    } else if (isAutoConfiguring.compareAndSet(false, true)) {
                        Log.i("MainActivity", "Bluetooth connected to Comma ($name, $addr) — auto-configuring BLE key")
                        Thread({
                            try {
                                BleBridgeClient.fetchAndSaveKeyFromComma(context, client?.commaIp)
                                BleBridgeClient.startIfPaired(context)
                            } finally {
                                isAutoConfiguring.set(false)
                            }
                        }, "comma-bt-autoconfig").start()
                    }
                }
            }
        }
    }

    private var isBtReceiverRegistered = false
    private var isClientAttached = false

    private fun registerBluetoothReceiver() {
        if (isBtReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        registerReceiver(bluetoothReceiver, filter)
        isBtReceiverRegistered = true
    }

    private fun unregisterBluetoothReceiver() {
        if (!isBtReceiverRegistered) return
        try {
            unregisterReceiver(bluetoothReceiver)
        } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        isBtReceiverRegistered = false
    }

    override fun onStart() {
        super.onStart(); mapView?.onStart()
        // No permission requests at startup (Param, 2026-11-02): location
        // updates start only when a Phone Data toggle is on AND the
        // permission was already granted from that toggle's own prompt.
        startLocationUpdates()
        val c = client ?: CommaClient.getInstance(this).also { client = it }
        if (!isClientAttached) {
            c.attach()
            isClientAttached = true
        }
        c.setListener { pkt -> runOnUiThread { updateUi(pkt) } }
        c.setDiagnosticListener { runOnUiThread { updateStatus() } }
        NavStateManager.addListener(navStateListener)
        // Addendum 183 (agy F2): catch the top bar up with places that
        // loaded before this listener existed. CommaClient.start()
        // (inside attach() above) hydrates the favorites/recents cache
        // without notifying, and addListener does not replay — so on a
        // cold start the quick chips kept the empty destinations from
        // view creation until an unrelated state change fired. The
        // same gap reopened after any onStop (e.g. places edited in
        // Galaxy while this activity was stopped).
        topBar.refreshSuggestions()
        // I-59: same render-from-state catch-up for the destination
        // mirror after any onStop (trip started/restarted from the
        // car while the phone was stopped). Cold start is covered
        // in finishStartup, once the views exist.
        if (startupFinished) navStateListener()
        // Restored queued/phone-only trip (live fail 2026-12-12):
        // fetch the phone route from last known location now —
        // waiting for a fresh GPS fix indoors left ETA unavailable
        // with no route line indefinitely.
        ensureInitialPhoneRoute()
        CommaConnectStatus.start(this)
        AthenaNavSync.startIfCommaConnect(this)
        updateStatus(); hud.updateVoltage(NavStateManager.latestPower)
        // BLE configure runs AFTER the first frame (2026-11-08
        // startup debug): adapter checks + bonding prefs sat on the
        // pre-first-frame path in onStart; nothing about the canvas
        // needs them, and a frame's delay here is invisible work.
        window.decorView.post {
            if (isDestroyed) return@post
            BleBridgeClient.autoConfigureIfBonded(this, c.commaIp)
            if (c.getConnectionMode() == CommaClient.MODE_AUTO || c.getConnectionMode() == CommaClient.MODE_BLUETOOTH) {
                BleBridgeClient.startIfPaired(this)
            }
        }
        registerBluetoothReceiver()
    }

    override fun onResume() {
        super.onResume()
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !NavStateManager.phoneLockoutActive()
        ) {
            val prefs = getSharedPreferences("paramauto", MODE_PRIVATE)
            if (!prefs.getBoolean("post_notif_asked", false)) {
                prefs.edit().putBoolean("post_notif_asked", true).apply()
                requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1002
                )
            }
        }; mapView?.onResume()
        activityResumed = true
        // Event-based Play update check (throttled, no polling).
        AppUpdateChecker.checkOnForeground(this)
        NavStateManager.startCarConnectionMonitor(applicationContext)
        NavStateManager.reprobeCarConnection("phone-resume")
        updateDrivingLockout()
        // The freshness ticker pauses with the activity (audit
        // finding 51: it used to run 1 Hz for the activity's whole
        // lifetime, visible or not).
        freshnessHandler.removeCallbacks(freshnessTicker)
        freshnessHandler.post(freshnessTicker)
        if (!isUserTracking && !isRoutesOverviewActive &&
            currentMapPickMode == null && lastGestureBreakMs > 0L
        ) {
            val remaining = (AutoRecenterPolicy.DELAY_MS -
                (android.os.SystemClock.elapsedRealtime() - lastGestureBreakMs))
                .coerceAtLeast(0L)
            freshnessHandler.removeCallbacks(autoRecenterRunnable)
            freshnessHandler.postDelayed(autoRecenterRunnable, remaining)
        }
        startLocationUpdates()
        checkRecentCrashAndNotify()
        AnrWatchdog.showPendingReport(this)
    }

    private fun checkRecentCrashAndNotify() {
        try {
            val prefs = getSharedPreferences(ParamAuto.PREFS_CRASH, Context.MODE_PRIVATE)
            val lastTime = prefs.getLong(ParamAuto.KEY_LAST_TIME, 0L)
            val now = System.currentTimeMillis()
            if (lastTime > 0 && (now - lastTime) < 30000L) {
                val err = prefs.getString(ParamAuto.KEY_LAST_ERROR, "Unknown issue")
                val threadName = prefs.getString(ParamAuto.KEY_THREAD_NAME, "app")
                prefs.edit().putLong(ParamAuto.KEY_LAST_TIME, 0L).apply()
                android.widget.Toast.makeText(
                    this,
                    "Notice: Recovered from issue in $threadName: $err",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
    }

    override fun onPause() {
        activityResumed = false
        // A gesture interrupted by pause must not stick.
        gestureInProgress = false
        wasTrackingAtGestureStart = false
        gestureWasMultiTouch = false
        // Cache the map's last frame for the next cold open
        // (Param, 2026-11-07): the snapshot callback is async and
        // the write itself runs on a background thread.
        try {
            mapLibreMap?.snapshot { bmp -> if (bmp != null) StartupMapCache.saveAsync(this@MainActivity, bmp) }
        } catch (e: Exception) { Log.w("MainActivity", "Startup snapshot failed: ${e.message}") }
        freshnessHandler.removeCallbacks(freshnessTicker)
        freshnessHandler.removeCallbacks(autoRecenterRunnable)
        locationManager?.removeUpdates(phoneLocationListener)
        mapView?.onPause()
        super.onPause()
    }

    override fun onStop() {
        unregisterBluetoothReceiver()
        NavStateManager.removeListener(navStateListener)
        locationManager?.removeUpdates(phoneLocationListener)
        SimulationEngine.stop()
        mapView?.onStop()
        if (isClientAttached) {
            client?.detach()
            isClientAttached = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        clearOffroadHandlerRef?.removeCallbacksAndMessages(null)
        clearOffroadHandlerRef = null
        // Voice guidance is application-scoped; it outlives this activity.
        freshnessHandler.removeCallbacks(freshnessTicker)
        freshnessHandler.removeCallbacks(autoRecenterRunnable)
        placeConflictDialog?.let { old ->
            if (old.isShowing) {
                old.setOnDismissListener(null)
                old.dismiss()
            }
        }
        placeConflictDialog = null
        // Dialogs die with the activity; an unconsumed external
        // offer stays pending for the next activity (r4 HIGH).
        externalNavDialog?.dismiss(); externalNavDialog = null
        externalCommaDialog?.dismiss(); externalCommaDialog = null
        multiStopDialog?.dismiss(); multiStopDialog = null
        sharedDestinationDialog?.dismiss(); sharedDestinationDialog = null
        if (::hud.isInitialized) hud.dismissPopups()
        mapView?.onDestroy()
        super.onDestroy()
    }
    override fun onLowMemory() { super.onLowMemory(); mapView?.onLowMemory() }
    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); mapView?.onSaveInstanceState(outState) }
    private var lastUiModeNight: Int = -1

    /** I-84: mutation surfaces require an unlocked phone. */
    private fun unlockedOrToast(): Boolean {
        val km = getSystemService(android.app.KeyguardManager::class.java)
        if (km?.isKeyguardLocked == true) {
            Toast.makeText(this, "Unlock your phone first", Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // I-74/I-78: only a night-mode flip re-themes; resizes and
        // rotations must not reload the map style.
        val night = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val nightChanged = night != lastUiModeNight
        lastUiModeNight = night
        if (ThemeManager.getTheme(this) == ThemeManager.AppTheme.SYSTEM && nightChanged) {
            applyCurrentTheme()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = lm

        val lastLoc = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            ?: lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER)

        lastLoc?.let { loc ->
            if (currentGps == null && !SimulationEngine.isSimulating &&
                (NavStateManager.usePhoneLocation || NavStateManager.usePhoneSpeed)
            ) {
                val gps = GpsPosition(
                    latitude = loc.latitude,
                    longitude = loc.longitude,
                    bearing = if (loc.hasBearing()) loc.bearing.toDouble() else 0.0,
                    speed = if (loc.hasSpeed()) loc.speed.toDouble() else 0.0,
                    hasFix = true
                )
                if (NavStateManager.usePhoneLocation) {
                    currentGps = if (NavStateManager.usePhoneSpeed) gps else gps.copy(speed = 0.0)
                    updateMapPosition(currentGps!!, animate = false)
                }
            }
        }

        registerPhoneLocationUpdates(lm)
    }

    /** Registers [phoneLocationListener] on GPS/NETWORK (+ FUSED on API 31+). Identical to the startup registration. */
    @SuppressLint("MissingPermission")
    private fun registerPhoneLocationUpdates(lm: LocationManager) {
        // Always register when permitted: phone-only guidance
        // (comma offline/unreachable) needs fixes even when every
        // Phone Data toggle is off; the listener self-gates the
        // toggle-governed uses.
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return
        val providers = mutableListOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            providers.add(LocationManager.FUSED_PROVIDER)
        }
        for (provider in providers) {
            try {
                if (lm.isProviderEnabled(provider)) {
                    lm.requestLocationUpdates(provider, 500L, 0f, phoneLocationListener, Looper.getMainLooper())
                }
            } catch (e: Exception) {
                Log.w("MainActivity", "Failed to register $provider: ${e.message}")
            }
        }
    }

    internal fun refreshPhoneLocationRegistration() {
        locationManager?.removeUpdates(phoneLocationListener)
        val lm = locationManager ?: return
        registerPhoneLocationUpdates(lm)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Lazy permission flow (Param, 2026-11-02): results for prompts that
        // Settings fired after explaining why are dispatched to the feature
        // that asked; grant continuations below still apply.
        if (requestCode == PermissionFlow.REQUEST_LOCATION || requestCode == PermissionFlow.REQUEST_BLUETOOTH) {
            // Location counts as granted when either precision was approved
            // (the user may pick Approximate); Bluetooth needs both halves.
            val granted = grantResults.isNotEmpty() && if (requestCode == PermissionFlow.REQUEST_LOCATION) {
                grantResults.any { it == PackageManager.PERMISSION_GRANTED }
            } else {
                grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            }
            PermissionFlow.handleResult(requestCode, granted)
            // I-81: permanent denial is not a dead end — offer the
            // system app-settings page where it can be re-granted.
            if (!granted && permissions.withIndex().any { (i, perm) ->
                    grantResults.getOrNull(i) != PackageManager.PERMISSION_GRANTED &&
                        !shouldShowRequestPermissionRationale(perm)
                }
            ) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Permission needed")
                    .setMessage(
                        "ParamAuto needs this permission for that feature. " +
                            "You can grant it in system Settings."
                    )
                    .setPositiveButton("Open Settings") { _, _ ->
                        startActivity(
                            android.content.Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.parse("package:$packageName")
                            )
                        )
                    }
                    .setNegativeButton("Not now", null)
                    .create().also { DialogRegistry.show(it) }
            }
            if (granted && requestCode == PermissionFlow.REQUEST_LOCATION) startLocationUpdates()
            if (granted && requestCode == PermissionFlow.REQUEST_BLUETOOTH) {
                if (NavStateManager.bleStatus.startsWith("Permission")) {
                    NavStateManager.setBleStatus("Ready to scan")
                }
                client?.triggerStartupConnectionSequence()
            }
            return
        }
        val hasLoc = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (hasLoc) {
            startLocationUpdates()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val hasBt = checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            if (hasBt) {
                if (NavStateManager.bleStatus.startsWith("Permission")) {
                    NavStateManager.setBleStatus("Ready to scan")
                }
                client?.triggerStartupConnectionSequence()
            }
        }
    }

    private var lastAppliedStyleKey: String? = null
    private var mapStyleFallbackAttempted: Boolean = false
    private var pendingStyleKey: String? = null
    private var pendingStyleSinceMs: Long = 0L

    /** A genuine style transition must hold this long before it is
     *  applied, so a flapping connection can't thrash full reloads. */
    private val STYLE_SETTLE_MS = 2500L

    private fun currentStyleKey(): String {
        // The key is the RESOLVED style's identity (layer 2,
        // MapSourceChoice.phoneStyleKey), computed from exactly the
        // inputs ThemeManager.getMapStyleJson resolves with — NOT
        // raw connection state. The 2026-11-10 roads fix keyed on
        // commaFound/IP/transport directly; on a marginal link
        // (Param's "Bluetooth · STALE" at home) every flap then
        // forced a full MapLibre style reload, most of them
        // reloading the identical Mapbox style, and the stacked
        // reloads starved the main thread into "isn't responding"
        // (Param, 2026-11-10 — with both route-feature toggles off,
        // which cleared the fetch path). Losing the comma with no
        // token still changes the resolution (COMMA_RASTER ->
        // fallback), so the roads still come back.
        val commaIp = NavStateManager.commaIp
        val isLocalIpConnected = NavStateManager.activeTransport == NavStateManager.TransportType.IP &&
            NavStateManager.commaFound &&
            !commaIp.isNullOrBlank() &&
            !NavStateManager.isGalaxyCloud
        val token = MapSourceChoice.effectiveMapboxToken()
        val googleSession = NavStateManager.googleTilesSession?.let {
            GoogleTiles.Session(it, NavStateManager.googleTilesSessionExpirySec)
        }
        val style = MapSourceChoice.phoneStyle(
            isLocalIpConnected = isLocalIpConnected,
            hasUsableToken = !token.isNullOrEmpty() && ThemeManager.isMapboxTokenValid,
            useVectorMap = NavStateManager.usePhoneVectorMap,
            phoneMapSource = NavStateManager.phoneMapSource,
            hasGoogleSession = GoogleTiles.sessionUsable(
                googleSession, System.currentTimeMillis() / 1000
            ) && PhoneGoogle.effectiveGoogleKey() != null
        )
        return MapSourceChoice.phoneStyleKey(
            style = style,
            isNight = ThemeManager.isNightMode(this),
            traffic = NavStateManager.usePhoneTraffic,
            commaIp = commaIp,
            googleSession = NavStateManager.googleTilesSession
        )
    }

    @Volatile
    private var googleSessionInFlight = false

    @Volatile
    private var lastGoogleSessionAttemptMs = 0L

    /**
     * Keeps a Google Map Tiles session ready while Google is the
     * chosen phone-map source: without a session the style choice
     * falls back to the next source, and the session's arrival (the
     * style key carries it) reloads the map onto Google tiles once.
     * Attempts are spaced a minute apart so a failing key cannot
     * spin a createSession loop.
     */
    private fun maybeRefreshGoogleTilesSession() {
        if (PhoneGoogle.sanitizeMapSource(NavStateManager.phoneMapSource) !=
            PhoneGoogle.SOURCE_GOOGLE
        ) {
            return
        }
        val (key, gateReason) = PhoneGoogle.keyAndGateReason()
        if (key == null) {
            PhoneGoogle.journalGateReason("tiles", gateReason)
            return
        }
        val session = NavStateManager.googleTilesSession?.let {
            GoogleTiles.Session(it, NavStateManager.googleTilesSessionExpirySec)
        }
        if (GoogleTiles.sessionUsable(session, System.currentTimeMillis() / 1000)) return
        val now = System.currentTimeMillis()
        if (googleSessionInFlight || now - lastGoogleSessionAttemptMs < 60_000) return
        googleSessionInFlight = true
        lastGoogleSessionAttemptMs = now
        Thread {
            try {
                NavigationManager().createGoogleTilesSession(key)
            } finally {
                googleSessionInFlight = false
            }
        }.start()
    }

    private fun checkAndApplyMapStyle() {
        if (mapLibreMap == null) return
        maybeRefreshGoogleTilesSession()
        val styleKey = currentStyleKey()
        if (styleKey == lastAppliedStyleKey) {
            pendingStyleKey = null
            return
        }
        // First application is immediate; later transitions must
        // settle first (see STYLE_SETTLE_MS).
        if (lastAppliedStyleKey != null) {
            val now = System.currentTimeMillis()
            if (pendingStyleKey != styleKey) {
                pendingStyleKey = styleKey
                pendingStyleSinceMs = now
                return
            }
            if (now - pendingStyleSinceMs < STYLE_SETTLE_MS) return
        }
        pendingStyleKey = null
        lastAppliedStyleKey = styleKey
        runOnUiThread {
            applyCurrentTheme()
        }
    }

    private fun updateStatus() {
        val currentIp = client?.commaIp ?: NavStateManager.commaIp
        hud.updateStatus(
            commaIp = currentIp,
            commaFound = when (NavStateManager.connectionMode) {
                CommaClient.MODE_COMMA_CONNECT ->
                    NavStateManager.athenaPresent
                CommaClient.MODE_PHONE_ONLY -> false
                else -> NavStateManager.isConnected ||
                    (client?.commaFound ?: NavStateManager.commaFound)
            },
            isGalaxyCloud = client?.isGalaxyCloud ?: NavStateManager.isGalaxyCloud,
            isScanning = client?.isScanningNow() ?: false
        )
        val ccOfflineChip = NavStateManager.commaConnectOfflineChip()
        hud.setCommaPresent(
            present = NavStateManager.isConnected,
            offlineChipText = if (ccOfflineChip.show) ccOfflineChip.phoneText else null
        )
        hud.updateRav4BodyState()
        updateBlinkerBsmTop()
        hud.updateDrivingHud()
        // Phone-only: no comma packet drives the HUD sign; push
        // the route-derived limit directly.
        if ((latestPacket?.speedLimit?.limitMs ?: 0.0) <= 0.0) {
            val limitMs = if (NavStateManager.usePhoneSpeedLimit)
                NavStateManager.speedLimitMph / Units.MS_TO_MPH else 0.0
            hud.updateSpeed(NavStateManager.speedMs, limitMs)
            hud.setSpeedLimitSource(
                if (limitMs > 0.0) NavStateManager.routeLimitSource else null,
                limitMs
            )
        }
        hud.updateDeviceState(
            CommaConnectStatus.snapshot.takeIf { NavStateManager.athenaPresent && it.isFresh(android.os.SystemClock.elapsedRealtime(), NavStateManager.ATHENA_FRESH_MS) }
                ?.let { if (it.engaged == true) "engaged" else if (it.started == true) "driving" else "parked" }
                ?: NavStateManager.deviceState)
        hud.updateVoltage(NavStateManager.latestPower)
        updateGpuPill()
        hud.setUpdateReady(NavStateManager.softwareUpdateReady)
        hud.setUpdatePending(NavStateManager.softwareUpdatePending)
        NavStateManager.softwareUpdateCompletionNote?.let { note ->
            NavStateManager.softwareUpdateCompletionNote = null
            Toast.makeText(this, note, Toast.LENGTH_LONG).show()
            AppNotifications.post(this, AppNotifications.ID_UPDATE, "ParamAuto update", note)
        }
        maybeShowLastDriveCard()
        checkAndApplyMapStyle()
    }

    /** GPU pill source by mode: Comma Connect reads athena
     *  deviceState (Galaxy monitor never runs there, so the
     *  old feed showed "GPU —" / stale Galaxy temp). */
    private fun updateGpuPill() {
        if (NavStateManager.commaConnectMode) {
            val snap = CommaConnectStatus.snapshot
            // updatedAtMs is elapsedRealtime-based (poller).
            val fresh = NavStateManager.athenaPresent && snap.isFresh(
                android.os.SystemClock.elapsedRealtime(),
                NavStateManager.ATHENA_FRESH_MS)
            hud.updateGpuCommaConnect(
                if (fresh) CommaConnectStatusPolicy.gpuPillText(snap)
                else null)
        } else {
            hud.updateGpu(GpuStatus.parse(NavStateManager.lastSystemMonitor))
        }
    }

    private fun updateUi(pkt: TelemetryPacket) {
        latestPacket = pkt
        // Shared state is fed on the PRODUCER side (agy round-7
        // F3): CommaClient's poll loop, fallback and simulation
        // listener each call NavStateManager.updateTelemetry
        // before dispatching, so a packet delivered late can
        // never re-flip the found state or re-stamp freshness
        // here at UI time.
        updateStatus()
        hud.updateSpeed(pkt.speedMs, pkt.speedLimit.limitMs)
        hud.setSpeedLimitSource(pkt.speedLimit.source, pkt.speedLimit.limitMs)
        hud.updateVoltage(pkt.power ?: NavStateManager.latestPower)
        updateGpuPill()
        // Addendum 182: a packet whose maneuver is not valid does
        // not feed the banner directly while a destination is
        // active — feeding the empty maneuver blanked the phone
        // on every poll while the comma's nav service was sick
        // (Costco, 2026-12-05). Instead the banner takes the
        // effective maneuver: the same layer-2 derivation the car
        // screen runs over this packet's position + the shared
        // route state (agy review of Addendum 182 — this also
        // covers phones whose own GPS fixes never come because
        // the Phone Data toggles are off, where the guidance
        // driver never runs). With no destination active the raw
        // update still runs so a stale banner can clear.
        if (NavStateManager.commaConnectMode) {
            // Routing banner below search; waiting hides it.
            updateCommaConnectBanner(AthenaNavSync.snapshot)
        } else if (pkt.nav.valid || activeDestination == null) {
            turnBanner.update(pkt.nav, activeDestination)
        } else {
            turnBanner.update(
                NavStateManager.getEffectiveManeuver(pkt), activeDestination
            )
        }
        updateTripInfo(activeDestination, pkt)
        if (!pkt.mapboxToken.isNullOrBlank()) {
            try {
                if (MapLibre.getApiKey() != pkt.mapboxToken) {
                    MapLibre.setApiKey(pkt.mapboxToken)
                }
            } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
            if (!isRealMapStyleLoaded) {
                runOnUiThread {
                    applyCurrentTheme()
                }
            }
        }
        if (SimulationEngine.isSimulating) {
            pkt.gps?.let {
                currentGps = it
                if (!isRoutesOverviewActive) updateMapPosition(it, animate = true)
            }
        } else {
            pkt.gps?.let {
                currentGps = it
                if (!isRoutesOverviewActive) updateMapPosition(it, animate = true)
            }
        }
        val pktDest = pkt.destination
        // Destination adoption and end detection run only on a
        // LIVE comma packet (agy round-5 F1): the power-fallback
        // path dispatches synthetic destination-less packets
        // while disconnected, and feeding those to the end guard
        // cleared confirmed trips after 3 ticks offline —
        // killing the offline phone guidance they exist to
        // protect. Liveness is the packet's own dispatch-time
        // origin (agy round-6 F2), not the client's flag re-read
        // here — the two raced in both directions. Simulation
        // counts as live (agy round-7 F2): it drives the same
        // destination machinery with the comma's role played by
        // the simulator.
        val commaLive = pkt.fromLiveComma || SimulationEngine.isSimulating
        // New destination on Comma; reset the user-cancelled
        // lock. Either surface's clear counts (agy round-10 F1):
        // a trip ended from Android Auto sets only the shared
        // flag + record, and gating the reset on this activity's
        // own flag would leave the shared lock set forever,
        // blocking every later comma-side destination. Both
        // cleared records must disagree with the packet's
        // destination (agy round-9 NEW-2): the packet carrying
        // the trip the user ended is not a new destination.
        // I-59 (agy review): gate on the SHARED latch + record
        // only — a stale phone-local cleared record must not veto
        // unlocking for a different comma-started destination.
        // Tracker idea #5: the shared latch decision also
        // releases for a same-destination route after an
        // observed destination-less gap or the time box, so a
        // genuinely new route to the place just ended adopts
        // without an app restart. The helper journals the
        // release reason and stamps blocked observations.
        // If another path (publish/snapshot/telemetry) already
        // released the shared latch, sync the phone-local
        // copies too instead of leaving them stale (agy
        // review, 2026-12-13).
        if (!NavStateManager.navClearedByUser ||
            (commaLive && pktDest != null &&
                NavStateManager.releaseEndRouteLatchIfAdoptable(pktDest))
        ) {
            isNavClearedByUser = false
            lastClearedDestination = null
        }

        // I-59: same shared-latch authority as the state listener —
        // a packet destination the shared state accepts must adopt
        // even if this activity's local cleared latch is stale
        // (cleared on phone, restarted from car).
        if (commaLive && pktDest != null && PhoneNavSyncPolicy.shouldApplySharedDestination(
                sharedDestinationPresent = true,
                sharedCleared = NavStateManager.navClearedByUser
            ) && (activeDestination?.isSameAs(pktDest) != true)
        ) {
            isNavClearedByUser = false
            lastClearedDestination = null
            activeDestination = pktDest
            NavStateManager.activeDestination = pktDest
            // A destination the app accepts supersedes any end state.
            NavStateManager.noteNewDestination()
            if (::arrivalCard.isInitialized) arrivalCard.hide()
            if (::driveSummaryCard.isInitialized) driveSummaryCard.hide()
            if (::lastDriveCard.isInitialized) lastDriveCard.hide()
            topBar.setDestination(pktDest); topBar.setVisible(false)
            hud.setNavActive(true)
            updateDestinationMarker(pktDest)
            updateTripInfo(pktDest, pkt)
            // The banner update above ran before this destination
            // was adopted (agy review of Addendum 182): refresh it
            // now, addressed to the new destination, so an adopted
            // trip shows guidance on the same packet, not one
            // poll later.
            turnBanner.update(
                if (pkt.nav.valid) pkt.nav
                else NavStateManager.getEffectiveManeuver(pkt),
                pktDest
            )
            // The comma's route for this destination arrives via the SG
            // snapshot into NavStateManager.activeRoutes (no phone fetch).
        } else if (commaLive && pktDest == null && activeDestination != null &&
            NavStateManager.evaluateDestinationEnd(explicitEnded = false) ==
                DestinationClearGuard.Decision.CLEAR) {
            // Navigation has ended on Comma (destination reached, canceled, or cleared).
            // Addendum 155: a destination-less packet is a BARE observation
            // (the packet carries no ended status), so the centralized
            // clear guard decides — an unconfirmed or queued destination
            // is kept, and a confirmed one needs 3 bare empties in a row.
            clearNavigation(notifySharedState = true, sendClearToComma = false)
        }
    }

    /**
     * Phone-side guidance driver (Addendum 145): on each phone fix,
     * while a destination is active and the comma is not itself
     * guiding fresh, derive the maneuver from the route and render
     * it — turn banner, ETA bar, map follow — exactly like comma
     * guidance. Addendum 182: the gate is the navigator decision,
     * not the queued state — a destination the comma accepted and
     * then stopped guiding (its nav service sick) is still an
     * active trip, and the phone renders the same guidance the
     * car screen derives from the shared route state. Runs on the
     * location thread; UI work is posted.
     */
    private fun maybeRunPhoneGuidance(loc: Location) {
        if (!NavStateManager.phoneRoutingAllowed) return
        val dest = activeDestination ?: return
        val commaGuiding = PhoneGuidance.commaIsGuiding(
            NavStateManager.lastPacketReceivedAtMs,
            NavStateManager.latestPacket?.nav?.valid == true,
            System.currentTimeMillis()
        )
        if (!PhoneGuidance.shouldGuide(hasDestination = true, commaGuiding = commaGuiding)) return
        if (loc.hasAccuracy() && loc.accuracy > 100f) {
            // Coarse fix: no maneuver/position update, but still
            // fetch the route so ETA/route line exist (stationary
            // indoors was stuck on "ETA unavailable").
            maybeFetchPhoneRoute(loc, dest, allowReroute = false)
            return
        }
        val gps = GpsPosition(
            latitude = loc.latitude,
            longitude = loc.longitude,
            bearing = if (loc.hasBearing()) loc.bearing.toDouble() else (currentGps?.bearing ?: 0.0),
            speed = if (loc.hasSpeed()) loc.speed.toDouble() else 0.0,
            hasFix = true
        )
        currentGps = gps
        // State mirror for the car screen and the shared ETA math;
        // updateGps itself ignores the phone fix when the comma is
        // providing one.
        NavStateManager.updateGps(gps)
        // Addendum 162: keep a real phone-fetched route under the
        // guidance — fetched when guidance starts, refetched when
        // the driver leaves it. Async; the maneuver below already
        // uses whatever route state exists.
        maybeFetchPhoneRoute(loc, dest)
        val maneuver = NavStateManager.phoneManeuver(gps)
        if (maneuver.valid && maneuver.street.isNotEmpty()) {
            NavStateManager.activeTurnCue =
                if (maneuver.type.isNotEmpty()) "${maneuver.type} on ${maneuver.street}" else maneuver.street
        }
        runOnUiThread {
            // The destination may have been accepted or cancelled
            // while this fix was in flight; re-check before drawing.
            if (activeDestination?.isSameAs(dest) != true) return@runOnUiThread
            if (!isRoutesOverviewActive) updateMapPosition(gps, animate = true)
            if (NavStateManager.commaConnectMode) {
                // Comma Connect mode: comma guidance only, even
                // if presence flapped while posted.
                updateCommaConnectBanner(AthenaNavSync.snapshot)
                updateTripInfo(dest, null)
                return@runOnUiThread
            }
            if (maneuver.valid) turnBanner.update(maneuver, dest)
            updateTripInfo(dest, null)
            if (PhoneGuidance.isArrival(maneuver)) onPhoneGuidanceArrived(dest)
        }
    }

    // ---- Phone-route fetch driver (Addendum 162) ----

    private val phoneRouteFetchInFlight = AtomicBoolean(false)

    /** Last phone-route fetch attempt (initial or reroute), for the
     *  failure backoff; 0 = none yet this guidance session. */
    @Volatile
    private var lastPhoneRouteAttemptAtMs: Long = 0L

    /** RouteSync: when the last resync re-post was attempted and
     *  for which destination — a mismatch that survives one
     *  resync + one interval becomes the out-of-sync state. */
    private val routeSyncInFlight = AtomicBoolean(false)

    /** Arrival end-route attempt latch (agy round-4 F3): the
     *  last destination an automatic arrival tried to end on the
     *  comma, and when — a failed confirmation must not re-fire
     *  on every GPS fix. Cleared whenever navigation clears. */
    private var arrivalEndAttemptDest: NavDestination? = null
    private var arrivalEndAttemptAtMs: Long = 0L
    private val ARRIVAL_END_RETRY_COOLDOWN_MS = 30_000L

    /** Last successful REROUTE fetch, for the reroute cooldown. */
    @Volatile
    private var lastPhoneRerouteAtMs: Long = 0L

    /**
     * Keeps a phone-fetched route under active phone guidance:
     * fetches one when none exists for the queued destination yet,
     * and refetches from the current position when the driver has
     * deviated from the route beyond [PhoneReroute]'s threshold
     * (cooldown-bounded). Runs on the location thread; the fetch
     * itself runs on a background thread and publishes through
     * [NavStateManager.setPhoneRoute], which re-renders both
     * displays. All-fail leaves guidance degraded and journals the
     * failure — never a fake route.
     */
    /** Initial phone route for an active/restored trip when comma not guiding. */
    private fun ensureInitialPhoneRoute() {
        // Cold-restored queued trip: adopt into active so mirror,
        // route draw and ETA all follow (Gemini+Claude reviews).
        if (NavStateManager.activeDestination == null) {
            NavStateManager.queuedDestination?.let { queued ->
                if (queued.hasCoordinates) {
                    NavStateManager.activeDestination = queued
                    activeDestination = queued
                }
            }
        }
        val dest = activeDestination ?: NavStateManager.activeDestination
            ?: NavStateManager.queuedDestination ?: return
        if (!dest.hasCoordinates) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_HTTP,
                "phone route skipped: destination has no coordinates"
            )
            return
        }
        val commaGuiding = PhoneGuidance.commaIsGuiding(
            NavStateManager.lastPacketReceivedAtMs,
            NavStateManager.latestPacket?.nav?.valid == true,
            System.currentTimeMillis()
        )
        if (!commaGuiding) fetchPhoneRouteFromLastKnown(dest)
    }

    /** Route fetch from the best last-known fix (no fresh fix needed). */
    private fun fetchPhoneRouteFromLastKnown(dest: NavDestination) {
        // Phone's own last-known fix first (GeminiClaude F3):
        // NavStateManager.currentGps may be the comma's stale
        // snapshot position. Snapshot GPS is last resort only.
        try {
            val lm = locationManager ?: return
            val providers = mutableListOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER
            )
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                providers.add(LocationManager.FUSED_PROVIDER)
            }
            val best = providers.mapNotNull { provider ->
                try { lm.getLastKnownLocation(provider) } catch (e: Exception) { null }
            }.maxByOrNull { it.time }
            if (best != null) {
                maybeFetchPhoneRoute(best, dest, allowReroute = false)
                return
            }
        } catch (e: Exception) {
            Log.w("MainActivity", "last-known route fetch failed: ${e.message}")
        }
        val gps = currentGps ?: NavStateManager.currentGps
        if (gps != null && gps.hasFix) {
            maybeFetchPhoneRoute(
                Location("last-known").apply {
                    latitude = gps.latitude; longitude = gps.longitude
                }, dest, allowReroute = false
            )
        }
    }

    /**
     * RouteSync (Param, 2026-12-12): every
     * [RouteSync.CHECK_INTERVAL_MS], while navigation is fed
     * through the phone and the comma has no Internet, compare
     * the comma's route with the phone's. First mismatch (or no
     * comma route) re-posts the phone-trip; a mismatch that
     * survives that resync becomes the out-of-sync state — both
     * routes drawn, message shown — until a check matches.
     * Driven from the 1 s freshness ticker; the interval gate
     * lives in [RouteSync.shouldCheck].
     */
    private fun maybeCheckRouteSync() {
        if (!NavStateManager.isConnected && NavStateManager.routeSyncOutOfSync) {
            NavStateManager.setRouteSync(false, null)
        }
        val dest = NavStateManager.activeDestination
            ?: NavStateManager.queuedDestination ?: return
        val phoneRoute = NavStateManager.phoneRouteForActiveTrip() ?: return
        val now = System.currentTimeMillis()
        if (!RouteSync.shouldCheck(
                nowMs = now,
                lastCheckAtMs = NavStateManager.lastRouteSyncCheckAtMs,
                commaConnected = NavStateManager.isConnected,
                commaNetwork = NavStateManager.commaNetwork,
                commaLink = NavStateManager.commaNetworks?.link,
                isPhoneOnlyNav = NavStateManager.isPhoneOnlyNav,
                phoneTripFed = NavStateManager.phoneTripDestination
                    ?.isSameAs(dest) == true,
                hasPhoneRoute = true,
                hasDestination = true
            )
        ) return
        NavStateManager.lastRouteSyncCheckAtMs = now
        val commaRoute = NavStateManager.commaSelectedRouteForActiveTrip()
        val result = RouteSync.compare(
            phoneRoute = phoneRoute,
            phoneDestination = dest,
            commaRoute = commaRoute,
            commaDestination = NavStateManager.latestPacket?.destination
                ?: NavStateManager.activeRoutesDestination
        )
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "route-sync check: ${result.status} (${result.reason}) dest=${dest.name}"
        )
        when (result.status) {
            RouteSync.Status.IN_SYNC -> {
                NavStateManager.routeSyncResyncDestination = null
                NavStateManager.lastRouteSyncResyncAtMs = 0L
                if (NavStateManager.routeSyncOutOfSync) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "route-sync: back in sync for ${dest.name}"
                    )
                }
                NavStateManager.setRouteSync(false, null)
            }
            RouteSync.Status.MISMATCH, RouteSync.Status.NO_COMMA_ROUTE -> {
                val message = if (result.status == RouteSync.Status.NO_COMMA_ROUTE) {
                    RouteSync.noCommaRouteMessage(dest.name)
                } else {
                    RouteSync.outOfSyncMessage(dest.name)
                }
                val resyncTried =
                    NavStateManager.routeSyncResyncDestination?.isSameAs(dest) == true &&
                    NavStateManager.lastRouteSyncResyncAtMs > 0L &&
                    now - NavStateManager.lastRouteSyncResyncAtMs >=
                        RouteSync.CHECK_INTERVAL_MS
                if (resyncTried) {
                    // Resync already attempted and a full interval
                    // passed with the routes still apart: show
                    // both routes + the message. Keep retrying
                    // the resync each interval in the background.
                    if (!NavStateManager.routeSyncOutOfSync) {
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    }
                    NavStateManager.setRouteSync(true, message)
                }
                resyncRouteToComma(phoneRoute, dest, now)
            }
        }
    }

    /** Re-post the full phone route to the comma (phone-trip).
     *  SG without a known revision waits (asking an offline
     *  comma to route itself cannot work); non-SG falls back to
     *  re-sending the destination. The resync stamp is recorded
     *  only when a call is actually dispatched, stamped with
     *  the check's [now] so the next interval is exact. */
    private fun resyncRouteToComma(
        phoneRoute: RouteOption,
        dest: NavDestination,
        now: Long
    ) {
        val ip = NavStateManager.commaIp ?: client?.commaIp
        val revision = NavStateManager.sgRevision
        val canPhoneTrip = NavStateManager.isSgGalaxy && ip != null && revision != null
        val canResend = !NavStateManager.isSgGalaxy && ip != null
        if (!canPhoneTrip && !canResend) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "route-sync resync skipped: ip=${ip != null} " +
                    "sg=${NavStateManager.isSgGalaxy} revision=${revision != null}"
            )
            return
        }
        if (!routeSyncInFlight.compareAndSet(false, true)) return
        NavStateManager.lastRouteSyncResyncAtMs = now
        NavStateManager.routeSyncResyncDestination = dest
        if (canPhoneTrip) {
            NavStateManager.enqueuePhoneTrip(phoneRoute, dest, "resync") {
                routeSyncInFlight.set(false)
            }
            return
        }
        Thread {
            try {
                run {
                    val ok = navManager.sendToComma(
                        ip!!, dest, client?.getGalaxyCookie()
                    )
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "route-sync resync destination re-send: ok=$ok"
                    )
                    if (ok &&
                        NavStateManager.activeDestination?.isSameAs(dest) == true
                    ) {
                        NavStateManager.isPhoneOnlyNav = false
                    }
                }
            } catch (e: Exception) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "route-sync resync failed: ${e.message}"
                )
            } finally {
                routeSyncInFlight.set(false)
            }
        }.start()
    }

    private fun maybeFetchPhoneRoute(
        loc: Location, dest: NavDestination, allowReroute: Boolean = true
    ) {
        // Paramesh 2026-12-26: Comma Connect online => no phone
        // routing; destination via athena, guidance from comma.
        if (!NavStateManager.phoneRoutingAllowed) {
            NavStateManager.journalCcGateTransition()
            val gateKey = "${dest.name}|${dest.latitude}|${dest.longitude}"
            if (lastCcFetchGateKey != gateKey) {
                lastCcFetchGateKey = gateKey
                ConnectionJournal.record(ConnectionJournal.CAT_HTTP,
                    "phone route gate: comma connect mode, " +
                        "phone routing off dest=${dest.name}")
            }
            return
        }
        lastCcFetchGateKey = null
        if (!dest.hasCoordinates) {
            ConnectionJournal.record(ConnectionJournal.CAT_HTTP,
                "phone route gate: no coordinates for ${dest.name}")
            return
        }
        // Matrix gate (Addendum 143): no phone internet, no phone
        // data fetches. Cloud gate: routingPlan is empty while
        // phone data is not allowed on the transport.
        if (!NavStateManager.phoneInternet) {
            ConnectionJournal.record(ConnectionJournal.CAT_HTTP,
                "phone route gate: phoneInternet=false")
            return
        }
        // The comma's own routes guide when it supplied them FOR
        // THIS TRIP (agy review of Addendum 182 + round-3 F1): a
        // phone fetch during a mere packet gap on a healthy comma
        // trip is wasted quota — the phone route only fills the
        // no-comma-route state, and a previous trip's leftover
        // routes must not block it.
        if (NavStateManager.commaRoutesForActiveTrip().isNotEmpty() &&
            !NavStateManager.routeSyncOutOfSync
        ) {
            ConnectionJournal.record(ConnectionJournal.CAT_HTTP,
                "phone route gate: comma routes present")
            return
        }
        val now = System.currentTimeMillis()
        val route = NavStateManager.phoneRoute
            ?.takeIf { NavStateManager.phoneRouteDestination?.isSameAs(dest) == true }
        val isReroute: Boolean
        if (route == null) {
            // Initial fetch: immediate on the first fix, then the
            // failure backoff spaces retries.
            if (lastPhoneRouteAttemptAtMs > 0L &&
                now - lastPhoneRouteAttemptAtMs < PhoneReroute.FETCH_RETRY_BACKOFF_MS
            ) return
            isReroute = false
        } else {
            val deviation = PhoneReroute.distanceToRouteM(route.points, loc.latitude, loc.longitude)
            val distToDest = GuidanceMath.haversineM(
                loc.latitude, loc.longitude, dest.latitude, dest.longitude
            )
            if (!allowReroute) return
            if (!PhoneReroute.shouldReroute(
                    hasRoute = true,
                    deviationM = deviation,
                    distanceToDestM = distToDest,
                    nowMs = now,
                    lastRerouteAtMs = lastPhoneRerouteAtMs
                )
            ) return
            isReroute = true
        }
        val (googleKey, googleGateReason) =
            PhoneGoogle.keyAndGateReason()
        val mapboxToken = MapSourceChoice.effectiveMapboxToken()
        val plan = PhoneSourceOrder.routingPlan(
            commaGuiding = false,
            googleUsable = googleKey != null,
            mapboxUsable = mapboxToken != null,
            // Phone routing is the phone's own navigation — allowed
            // on every transport (Addendum 176); the Cloud rule
            // gates only data sent TO the comma.
            phoneDataAllowed = true,
            enabled = NavStateManager.phoneDirectionProviders,
            order = NavStateManager.phoneProviderOrder
        )
        if (plan.isEmpty()) {
            PhoneGoogle.journalGateReason("route", googleGateReason)
            return
        }
        // No "fetch start" line for a fetch that never starts
        // (already in flight) — it read as repeated restarts.
        if (!phoneRouteFetchInFlight.compareAndSet(false, true)) return
        ConnectionJournal.record(ConnectionJournal.CAT_HTTP,
            "phone route fetch start: plan=$plan dest=${dest.name}" +
                (googleGateReason?.let { " google gated: $it" } ?: ""))
        lastPhoneRouteAttemptAtMs = now
        val startLat = loc.latitude
        val startLng = loc.longitude
        Thread({
            try {
                val fetchedRoutes = NavigationManager().fetchPhoneRoutes(
                    startLat, startLng, dest.latitude, dest.longitude,
                    plan, googleKey, mapboxToken
                )
                val fetched = fetchedRoutes.firstOrNull()
                if (fetched != null) {
                    // Install for the trip still on screen while
                    // the phone is the navigator (agy review of
                    // Addendum 182): the pre-fix check required the
                    // destination to still be QUEUED, so on an
                    // accepted trip — exactly the state Addendum
                    // 182 guides — the fetched route was silently
                    // discarded and the fetch retried forever.
                    val commaGuiding = PhoneGuidance.commaIsGuiding(
                        NavStateManager.lastPacketReceivedAtMs,
                        NavStateManager.latestPacket?.nav?.valid == true,
                        System.currentTimeMillis()
                    )
                    // Queued/restored trip: shared activeDestination
                    // may be null while the local mirror + queue hold
                    // the trip — accept any of the three (v72 live
                    // fail: fetched route discarded every time).
                    val stillCurrent =
                        NavStateManager.activeDestination?.isSameAs(dest) == true ||
                        activeDestination?.isSameAs(dest) == true ||
                        NavStateManager.queuedDestination?.isSameAs(dest) == true
                    val ccMode = NavStateManager.commaConnectMode
                    if (!stillCurrent || commaGuiding || ccMode) {
                        ConnectionJournal.record(
                            ConnectionJournal.CAT_HTTP,
                            "phone route discarded: stillCurrent=$stillCurrent " +
                                "commaGuiding=$commaGuiding commaConnectMode=$ccMode"
                        )
                    }
                    if (stillCurrent && !ccMode &&
                        (!commaGuiding || NavStateManager.routeSyncOutOfSync)
                    ) {
                        ConnectionJournal.record(ConnectionJournal.CAT_HTTP,
                            "phone route installed: ${fetched.distanceMiles}mi ${fetched.durationMin}min" +
                                " alternates=${fetchedRoutes.size - 1}")
                        NavStateManager.setPhoneRoute(
                            fetched, dest, fetchedRoutes.drop(1)
                        )
                        NavStateManager.enqueuePhoneTrip(fetched, dest, "route")
                        if (isReroute) lastPhoneRerouteAtMs = System.currentTimeMillis()
                    }
                } else {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_HTTP,
                        "phone route fetch failed: " +
                            (NavigationManager.lastPhoneRouteError ?: "no route from any provider")
                    )
                }
            } finally {
                phoneRouteFetchInFlight.set(false)
            }
        }, "phone-route").start()
    }

    /** Phone guidance reached the destination. For a QUEUED trip
     *  the comma never accepted the destination, so the end is
     *  purely local. For an ACCEPTED trip (Addendum 182 lets phone
     *  guidance run there too) the comma still holds the trip —
     *  end it through the same confirmed engine a user-ended
     *  route uses (agy round-3 F2): the comma clear runs first
     *  with the STUCK/retry bookkeeping, never a fire-and-forget
     *  clear that wipes local state while the comma keeps
     *  navigating. */
    private fun onPhoneGuidanceArrived(dest: NavDestination) {
        if (AthenaNavSender.sessionActive(this)) {
            val (_, latch) = NavStateManager.beginBackgroundCommaClear()
            NavStateManager.executeBackgroundCommaClear(latch) {
                AthenaNavSender.clear(applicationContext)
            }
        }
        val wasQueued = NavStateManager.queuedDestination?.isSameAs(dest) == true
        if (wasQueued) {
            // Only THIS trip's queue entry dies with it.
            clearQueueIfMatchesActive()
        }
        val localOnly = EndRouteFlow.decide(
            // Simulation reads isConnected=true but has no comma
            // to confirm an end with (r4 medium).
            commaConnected = !SimulationEngine.isSimulating &&
                NavStateManager.isConnected,
            isQueued = wasQueued,
            snapshotConfirmed = NavStateManager.destinationSnapshotConfirmed,
            isStuck = false
        ) == EndRouteFlow.Action.LOCAL
        if (localOnly) {
            clearNavigation(notifySharedState = true, sendClearToComma = false)
            // Arm the reconnect STUCK check (agy round-7 F1) for
            // a trip the comma may still hold; a queued trip
            // never reached it, so there is nothing to check.
            if (!wasQueued) NavStateManager.noteLocalEndAwaitingReconnect()
            return
        }
        // A confirmation already in flight covers this arrival —
        // GPS fixes arrive every 500 ms and must not spawn
        // duplicate end-route threads.
        if (NavStateManager.endRouteState ==
            EndRouteConfidence.State.ENDING
        ) return
        // agy round-4 F3: after a FAILED confirmation the state
        // returns to IDLE while the trip stays live — without a
        // latch, every subsequent GPS fix would fire another
        // comma clear and another error toast while the car sits
        // at the destination. One automatic attempt per
        // destination per cooldown; the user's own End Route tap
        // is never latched.
        val nowMs = System.currentTimeMillis()
        if (arrivalEndAttemptDest?.isSameAs(dest) == true &&
            nowMs - arrivalEndAttemptAtMs < ARRIVAL_END_RETRY_COOLDOWN_MS
        ) return
        arrivalEndAttemptDest = dest
        arrivalEndAttemptAtMs = nowMs
        runCommaEndRoute()
    }

    /** The one ETA computation shared by the trip bar and Share
     *  ETA, so both always quote the same numbers. */
    private fun tripGuidance(
        dest: NavDestination,
        pkt: TelemetryPacket?
    ): GuidanceMath.Result {
        val chosenRoute = NavStateManager.displayedRoute()
        val gps = currentGps ?: pkt?.gps ?: NavStateManager.currentGps
        val progress = if (chosenRoute != null && gps != null && chosenRoute.points.isNotEmpty()) {
            RouteProgress.compute(chosenRoute.points, gps.latitude, gps.longitude)
        } else null
        val effNav = if (NavStateManager.commaConnectMode) {
            NavStateManager.getEffectiveManeuver(pkt)
        } else pkt?.nav
        return GuidanceMath.compute(
            GuidanceMath.Input.fromState(
                effNav = effNav,
                nav = effNav,
                route = chosenRoute,
                dest = dest,
                gps = gps,
                rawSpeedMs = pkt?.speedMs ?: NavStateManager.speedMs,
                progress = progress
            )
        )
    }

    private fun updateTripInfo(dest: NavDestination?, pkt: TelemetryPacket?) {
        if (NavStateManager.commaConnectMode) {
            // ETA/distance only from comma getMessage, even
            // with no local dest / no 2-point polyline yet.
            val snap = AthenaNavSync.snapshot
            val remainM = snap.distanceRemainingM
            val remainS = snap.timeRemainingS
            // >= 0: at the arrival boundary (0 m / 0 s)
            // keep showing ETA instead of flickering back
            // to "route not ready" (re-review LOW 6).
            val decision = NavStateManager
                .commaConnectDisplayDecision(snap)
            if (decision.showBanner &&
                remainM != null && remainM >= 0 &&
                remainS != null && remainS >= 0) {
                tripInfoBar.update(
                    maxOf(1, (remainS / 60).toInt()),
                    remainM * Units.METERS_TO_MILES)
            } else if (dest != null || decision.showBanner) {
                // OFFROAD alone (no dest) shows no bar; ROUTING
                // without remaining totals still shows waiting.
                val (primary, secondary) = snap.etaWaitingText(
                    hasDestination = dest != null,
                    athenaOnline = NavStateManager.athenaPresent)
                tripInfoBar.showWaiting(primary, secondary)
            } else {
                tripInfoBar.hide()
            }
            return
        }
        if (dest == null || isNavClearedByUser) {
            tripInfoBar.hide()
            return
        }
        // ETA/distance math is layer 2 (GuidanceMath) — the same
        // computation the AA template runs (audit finding 11: this
        // screen used to run its own fallback chain and could show
        // a different ETA than the car for the same trip, and it
        // never used the comma's own remaining totals). Precedence:
        // comma remaining* > live route progress > route totals >
        // straight-line distance at the REAL current speed; null
        // when nothing real backs a number — hide, don't fabricate.
        val chosenRoute = NavStateManager.displayedRoute()
        val g = tripGuidance(dest, pkt)
        val remainingDistMiles = g.totalDistanceMiles
            ?: (g.totalDistanceM?.let { it * Units.METERS_TO_MILES } ?: 0.0)
        val nowMs = System.currentTimeMillis()
        val remainingMin: Int? = g.totalEtaSeconds?.let {
            maxOf(1, GuidanceMath.remainingMinutes(nowMs + it * 1000L, nowMs).toInt())
        }
        val nothingProvided = (chosenRoute?.durationMin ?: 0) <= 0 && remainingDistMiles <= 0.0
        if (remainingMin != null && remainingDistMiles > 0.0 && !nothingProvided) {
            tripInfoBar.update(remainingMin, remainingDistMiles)
        } else {
            // No real duration and no real speed (or a route with no
            // provided duration/distance at all): never fabricate an
            // ETA — but this function only runs for a set
            // destination, so the bar stays up with ETA unavailable
            // and the exit reachable (Addendum 174).
            tripInfoBar.showNoEta()
        }
    }

    private fun toggleSimulation() {
        val willSimulate = !SimulationEngine.isSimulating
        if (willSimulate) {
            val routePoints = activeRoutes.firstOrNull { it.id == selectedRouteId }?.points
            val dest = activeDestination ?: SimulationEngine.DEFAULT_DESTINATION
            SimulationEngine.start(routePoints, dest)
            if (activeDestination == null) {
                activeDestination = dest
                topBar.setDestination(dest)
                topBar.setVisible(false)
                hud.setNavActive(true)
                updateDestinationMarker(dest)
            }
            recenterToVehicle()
            Toast.makeText(this, "Simulation started", Toast.LENGTH_SHORT).show()
        } else {
            SimulationEngine.stop()
            clearNavigation(notifySharedState = true, sendClearToComma = false)
            Toast.makeText(this, "Simulation stopped", Toast.LENGTH_SHORT).show()
        }
        updateStatus()
    }

    private fun toggleNorthUp() {
        val map = mapLibreMap ?: return
        isNorthUp = !isNorthUp
        val targetBearing = if (isNorthUp) 0.0 else (currentGps?.bearing ?: 0.0)
        val targetTilt = MapDisplayOptions.phoneTilt(isNorthUp)
        val targetPos = CameraPosition.Builder()
            .target(map.cameraPosition.target).zoom(map.cameraPosition.zoom)
            .bearing(targetBearing).tilt(targetTilt).build()
        map.animateCamera(CameraUpdateFactory.newCameraPosition(targetPos), 500)
        hud.updateBearing(targetBearing)
    }

    private val autoRecenterRunnable = Runnable {
        if (AutoRecenterPolicy.shouldFire(
                lastGestureBreakMs, android.os.SystemClock.elapsedRealtime(),
                isUserTracking, isRoutesOverviewActive || currentMapPickMode != null
            )
        ) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV, "auto re-center (phone): 10s after pan"
            )
            recenterToVehicle()
        }
    }

    private fun scheduleAutoRecenter() {
        freshnessHandler.removeCallbacks(autoRecenterRunnable)
        freshnessHandler.postDelayed(autoRecenterRunnable, AutoRecenterPolicy.DELAY_MS)
    }

    private fun recenterToVehicle() {
        freshnessHandler.removeCallbacks(autoRecenterRunnable)
        lastGestureBreakMs = 0L
        isUserTracking = true; isRoutesOverviewActive = false; currentZoom = 16.0; isNorthUp = false
        hud.setAltRouteOverviewActive(false); hud.hideRecenter(); hud.hideRoutes()
        turnBanner.setSuppressed(false)
        if (activeDestination != null) turnBanner.show()
        currentGps?.let { updateMapPosition(it, animate = true) }
    }

    private fun toggleRoutesOverview() {
        val dest = activeDestination ?: run {
            Toast.makeText(this, "Set a destination first", Toast.LENGTH_SHORT).show(); return
        }
        val map = mapLibreMap ?: return
        isRoutesOverviewActive = !isRoutesOverviewActive
        hud.setAltRouteOverviewActive(isRoutesOverviewActive)
        if (isRoutesOverviewActive) {
            turnBanner.setSuppressed(true)
            hud.showRecenter()
            // I-18: no invented Phoenix start; bounds from the
            // destination/routes (and GPS when we have it).
            val start = currentGps ?: GpsPosition(dest.latitude, dest.longitude)
            val builder = LatLngBounds.Builder()
                .include(LatLng(start.latitude, start.longitude))
                .include(LatLng(dest.latitude, dest.longitude))
            activeRoutes.forEach { r -> r.points.forEach { builder.include(it) } }
            val padH = (48 * resources.displayMetrics.density).roundToInt()
            val padV = (110 * resources.displayMetrics.density).roundToInt()
            map.animateCamera(CameraUpdateFactory.newLatLngBounds(builder.build(), padH, padV, padH, padV), 700)
            if (activeRoutes.isNotEmpty()) hud.showRoutes(activeRoutes, selectedRouteId) { selectRoute(it, keepOverviewIfActive = true) }
            // No route picker popup (Param, 2026-11-21): the overview zooms
            // out to the entire route and the user selects by tapping a
            // route chip or an alternative-route marker on the map.
        } else { recenterToVehicle() }
    }

    private var latestSearchQuery: String = ""

    private fun searchDestinations(
        query: String,
        isAutoShare: Boolean = false
    ) {
        // Any user search supersedes an armed auto-share —
        // even for the same destination, whose results the
        // user must see. Only the auto path keeps its token.
        val armed = pendingAutoShare
        if (armed != null && !isAutoShare) {
            pendingAutoShare = null
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "phone nav auto-share superseded by user search: " +
                    armed.destination
            )
        }
        val prevQuery = latestSearchQuery
        if (!isAutoShare) latestSearchQuery = query
        // Searching for something else abandons a coordinate-less
        // multi-stop stop awaiting its picker pick (r4 HIGH): drop
        // the armed remainder so it cannot attach to this search.
        val armedStop = WaypointQueue.armedStopName()
        if (armedStop != null && query.isNotBlank() &&
            !query.equals(armedStop, ignoreCase = true)
        ) {
            WaypointQueue.disarm()
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "multi-stop remainder dropped: search changed from '$armedStop'"
            )
        }
        // Destination entry: while the user is typing a destination, feed
        // phone GPS to the comma so its route engine has a fresh starting
        // position (start() is a no-op if a session is already running).
        // Clearing the query ends the entry, so stop feeding.
        if (query.isNotBlank()) {
            // A fresh destination entry starts a fresh comma search session
            // (selections made under a stale searchId are rejected).
            if (prevQuery.isBlank()) NavigationManager.beginCommaSearchSession()
            val feederEndpoint = client?.commaIp ?: NavStateManager.commaIp
            if (!feederEndpoint.isNullOrBlank()) PhoneGpsFeeder.start(feederEndpoint)
        } else {
            // Entry abandoned: end the entry feed (a navigation session
            // for a trip already under way keeps going) and tell the
            // comma to drop the search session.
            PhoneGpsFeeder.stopEntrySession()
            if (NavStateManager.isSgGalaxy) {
                val target = client?.getEffectiveNavigationEndpoint()
                if (!target.isNullOrBlank()) {
                    Thread {
                        navManager.cancelCommaSearchSg(
                            SgGalaxyClient.baseUrlFor(target)
                        )
                    }.start()
                }
            }
        }
        // Instant local rows are the comma's own places (Addendum
        // 158): its favorites + recents, text-matched on the phone.
        val localMatches = CommaPlaces.matches(
            NavStateManager.commaFavorites + NavStateManager.commaRecents, query
        )

        // Result shaping (Param, 2026-11-20): dedupe without
        // collapsing coordinate-less suggestions into one row, and
        // sort by distance from the phone's own location when a fix
        // exists (see SearchOrdering). Param, 2026-12-20: relevance
        // ranks first — distance alone sank a far exact address
        // below near favorites; distance now orders inside a tier.
        fun ordered(list: List<NavDestination>): List<NavDestination> {
            val deduped = SearchOrdering.dedupe(list)
            return SearchOrdering.rank(
                query, deduped, currentGps?.latitude, currentGps?.longitude
            )
        }

        // 1. Cache-first: zero network on cache hit. With phone search OFF,
        // only comma-sourced cached results may be served; a hit containing
        // anything else is treated as a miss and falls to the network branch.
        // I-08: cache identity includes scope (this comma vs
        // phone) and proximity bucket.
        val scenario = ConnectivityMatrix.current()
        val useComma = ConnectivityMatrix.useCommaSearch(
            scenario, NavStateManager.usePhoneSearch
        )
        // Stable comma identity, not the transient transport
        // endpoint (review H4).
        val cacheScope = if (useComma) {
            SearchCache.commaScopeForContext(this)
        } else {
            "phone"
        }
        // ONE proximity anchor for lookup AND put (review H4):
        // GPS, else comma Home, else active destination.
        val anchorDest = NavStateManager.commaHome?.takeIf { it.hasCoordinates }
            ?: activeDestination?.takeIf { it.hasCoordinates }
        val cacheAnchor = currentGps
            ?: anchorDest?.let { GpsPosition(it.latitude, it.longitude) }
        val cached = SearchCache.lookup(
            this, query, cacheAnchor?.latitude, cacheAnchor?.longitude, cacheScope
        )?.takeIf { results ->
            !useComma ||
                (results.isNotEmpty() && results.all { it.source == "comma" })
        }
        if (cached != null) {
            // Cache hit is final for this query — no search follows,
            // so no spinner.
            if (!isAutoShare) topBar.setSearchLoading(false)
            deliverSearchResults(
                query, ordered(localMatches + cached),
                isAutoShare = isAutoShare
            )
            return
        }

        if (localMatches.isNotEmpty() && !isAutoShare) {
            topBar.showResults(localMatches)
        }

        // Connectivity matrix (Addendum 143): scenario 4 (both
        // sides offline) disables network search outright — keep
        // the local rows and say why. Scenario 2 forces the comma
        // branch inside the search thread below.
        if (!ConnectivityMatrix.searchAllowed(scenario)) {
            if (!isAutoShare) topBar.setSearchLoading(false)
            val armedOffline = pendingAutoShare
            if (isAutoShare && armedOffline != null &&
                query.equals(armedOffline.destination, ignoreCase = true)
            ) {
                val localWithCoords = localMatches.filter { it.hasCoordinates }
                if (localWithCoords.isNotEmpty()) {
                    // Offline but a local place resolves it.
                    deliverSearchResults(
                        query, ordered(localWithCoords),
                        isAutoShare = true
                    )
                    return
                }
                // Dead zone: keep the offer, ticker retries
                // when connectivity returns. No driving toast.
                pendingAutoShare = null
                deferAutoShareRetry(armedOffline)
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "phone nav auto-share deferred offline: $query"
                )
                return
            }
            deliverSearchResults(
                query, ordered(localMatches),
                isAutoShare = isAutoShare
            )
            if (!isAutoShare) {
                Toast.makeText(this, CarScreenNotice.NO_INTERNET_CONNECTIVITY, Toast.LENGTH_LONG).show()
            }
            return
        }

        // 2. Network only on explicit submission cache miss. The
        // spinner stays up until these fresh results land, so the
        // interim rows above are not mistaken for the final answer
        // (Param, 2026-11-21).
        if (!isAutoShare) {
            topBar.setSearchLoading(true)
            userSearchInFlight++
        }
        Thread {
            val token = client?.mapboxToken ?: NavStateManager.mapboxToken
            // I-18: proximity anchor is GPS, else the comma's Home,
            // else the active destination, else none (NaN — the
            // providers omit the bias instead of searching around
            // a hard-coded Phoenix point).
            // Same anchor the cache lookup used, so put lands in
            // the bucket lookup will query.
            val start = cacheAnchor
            var source = "photon"
            val places: List<NavDestination> = try {
            if (
                ConnectivityMatrix.useCommaSearch(scenario, NavStateManager.usePhoneSearch)
            ) {
                // Phone search OFF: skip Mapbox and Photon entirely and use
                // only the comma's own search. No comma connected -> empty
                // results (never fall back to phone sources).
                source = "comma"
                NavigationManager.lastCommaSearchError = null
                val commaEndpoint = client?.commaIp ?: NavStateManager.commaIp
                if (commaEndpoint.isNullOrBlank()) {
                    source = "failed" // comma not connected yet
                    emptyList()
                } else {
                    navManager.searchPlacesCommaSg(query, SgGalaxyClient.baseUrlFor(commaEndpoint))
                }
            } else {
                // Google first when the phone Google key may be used
                // (Param, 2026-11-18: "use Google api for search in
                // app"); Mapbox, then Photon, exactly as before.
                val (googleKey, googleGateReason) =
                    PhoneGoogle.keyAndGateReason()
                if (googleKey == null) {
                    PhoneGoogle.journalGateReason(
                        "search", googleGateReason
                    )
                }
                val googleResults = if (googleKey != null) {
                    navManager.searchPlacesGoogle(
                        query, start?.latitude, start?.longitude, googleKey
                    )
                } else {
                    emptyList()
                }
                if (googleResults.isNotEmpty()) {
                    source = "google"
                    googleResults
                } else if (!token.isNullOrBlank()) {
                    val r = navManager.searchPlaces(
                        query, start?.latitude, start?.longitude, token
                    )
                    if (r.isNotEmpty()) {
                        source = "mapbox"
                        r
                    } else {
                        navManager.searchPlacesPhoton(
                            query, start?.latitude, start?.longitude
                        )
                    }
                } else {
                    navManager.searchPlacesPhoton(query, start?.latitude, start?.longitude)
                }
            }
            } catch (e: Exception) {
                // Never wedge an armed auto-share on a search
                // failure: empty delivery retries with backoff.
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "search failed: ${e.javaClass.simpleName} q=$query"
                )
                source = "failed"
                emptyList()
            }

            if (places.isNotEmpty()) {
                // Scope from the source actually used, not lookup-time guess.
                val putScope = if (source == "comma") SearchCache.commaScopeForContext(this) else "phone"
                SearchCache.put(
                    this, query, places, source,
                    start?.latitude, start?.longitude, putScope
                )
                for (d in places) {
                    if (d.hasCoordinates) {
                        SearchCache.putResolved(this, d)
                    }
                }
            }

            runOnUiThread {
                if (!isAutoShare && userSearchInFlight > 0) userSearchInFlight--
                if (isAutoShare || query == latestSearchQuery) {
                    // Surface the comma's own search error (e.g. it has no
                    // Mapbox token configured) instead of silent emptiness.
                    if (source == "comma" && places.isEmpty() &&
                        !isAutoShare
                    ) {
                        NavigationManager.lastCommaSearchError?.let { err ->
                            Toast.makeText(this@MainActivity, "Comma search: $err", Toast.LENGTH_LONG).show()
                        }
                    }
                    // Fresh results are in — the spinner's job is done.
                    // (A superseded query leaves the spinner to the
                    // newer search that replaced it.)
                    if (!isAutoShare) topBar.setSearchLoading(false)
                    deliverSearchResults(
                        query, ordered(localMatches + places),
                        searchFailed = source == "failed" ||
                            (source == "comma" && places.isEmpty() &&
                                NavigationManager
                                    .lastCommaSearchError != null),
                        isAutoShare = isAutoShare
                    )
                }
            }
        }.start()
    }

    /** Resolve a coordinate-less suggestion, then dispatch
     *  only through the same commit/block/typing gates. */
    private fun resolveAutoShareCandidate(
        offer: ExternalMapNav.Offer,
        candidate: NavDestination
    ) {
        Thread {
            val resolved = SearchCache.applyResolved(candidate)
                .takeIf { it.hasCoordinates }
                ?: SearchCache.findResolved(this, candidate)
                ?: run {
                    val token = client?.mapboxToken
                        ?: NavStateManager.mapboxToken
                    val googleKey = PhoneGoogle.effectiveGoogleKey()
                    val fetched = try {
                        if (candidate.googlePlaceId != null &&
                            googleKey != null
                        ) {
                            navManager.retrievePlaceGoogle(
                                candidate, googleKey
                            )
                        } else if (!token.isNullOrBlank()) {
                            navManager.retrievePlace(candidate, token)
                        } else null
                    } catch (e: Exception) {
                        null
                    }
                    if (fetched != null && fetched.hasCoordinates) {
                        // Persist off the UI thread (matches
                        // handleDestinationSelected).
                        SearchCache.putResolved(this, fetched)
                    }
                    fetched
                }
            runOnUiThread {
                val stillCurrent = ExternalMapNav.sameIdentity(
                    pendingAutoShare, offer
                )
                if (stillCurrent) pendingAutoShare = null
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (!stillCurrent) {
                    // Superseded by a user search mid-resolve.
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "phone nav auto-share resolve superseded: " +
                            offer.destination
                    )
                    return@runOnUiThread
                }
                if (resolved == null || !resolved.hasCoordinates) {
                    // Transient resolve failure retries with
                    // backoff; only a candidate with no id to
                    // resolve against is permanently dropped.
                    if (candidate.googlePlaceId != null ||
                        candidate.mapboxId != null
                    ) {
                        deferAutoShareRetry(offer)
                    } else {
                        ExternalMapNav.consumeIfMatches(offer)
                        autoShareRetryOffer = null
                        autoShareRetryNotBeforeMs = 0L
                    }
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "phone nav auto-share: could not resolve " +
                            "${offer.destination}, not sent"
                    )
                    return@runOnUiThread
                }
                if (!canProceedAutoShare(offer)) return@runOnUiThread
                commitAndDispatchAutoShare(offer, resolved, "resolved")
            }
        }.start()
    }

    private fun handleDestinationSelected(dest: NavDestination) {
        // Queue lock (Param, 2026-11-21): while a destination is
        // queued, no NEW destination is accepted — the queued one
        // must be sent or cancelled first. The name check here stops
        // the tap early (before any resolve work); the resolved
        // destination is checked again in applyDestination /
        // applyDestinationViaCommaPlace.
        val queuedNow = NavStateManager.queuedDestination
            ?: DestinationQueue.loadEntry(this)?.displayDestination()
        if (queuedNow != null && !queuedNow.name.equals(dest.name, ignoreCase = true)) {
            Toast.makeText(
                this,
                "A destination is already queued — it must be sent or cancelled before choosing another",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val resolved = SearchCache.applyResolved(dest)
        if (resolved.hasCoordinates) {
            applyDestination(resolved)
            return
        }
        val cached = SearchCache.findResolved(this, dest)
        if (cached != null && cached.hasCoordinates) {
            applyDestination(cached)
            return
        }
        // SG comma suggestion (temporary, no coordinates of its own): the
        // comma retrieves the place itself via selectPlace. The
        // source="comma" term is load-bearing — Mapbox SearchBox
        // suggestions populate the same mapboxId/sessionToken fields with
        // Mapbox ids and must keep flowing to retrievePlace below.
        if (NavStateManager.isSgGalaxy && dest.source == "comma" &&
            dest.mapboxId != null && dest.sessionToken != null
        ) {
            applyDestinationViaCommaPlace(dest)
            return
        }
        // A4: if this place was resolved before, the cached resolution is
        // used directly — no Mapbox retrievePlace call.
        val mapboxId = dest.mapboxId
        if (mapboxId != null) {
            val cached = SearchCache.findResolved(this, mapboxId)
            if (cached != null && cached.hasCoordinates) {
                applyDestination(cached)
                return
            }
        }
        Thread {
            val token = client?.mapboxToken ?: NavStateManager.mapboxToken
            val googleKey = PhoneGoogle.effectiveGoogleKey()
            val retrieved = if (dest.googlePlaceId != null && googleKey != null) {
                navManager.retrievePlaceGoogle(dest, googleKey)
            } else if (!token.isNullOrBlank()) {
                navManager.retrievePlace(dest, token)
            } else {
                null
            }
            if (retrieved != null && retrieved.hasCoordinates) {
                // Persist the resolution so the next selection of this place
                // is served locally (A4).
                SearchCache.putResolved(this, retrieved)
                runOnUiThread { applyDestination(retrieved) }
                return@Thread
            }
            // The phone cannot resolve this place: no Mapbox token is
            // set (a cached Mapbox suggestion lands here — the old code
            // stopped with "Waiting for Mapbox token from Comma
            // params..." and set nothing), or the retrieve failed.
            // Resolve through the comma instead: its own search +
            // selectPlace needs no phone token, and the destination
            // still counts only when the comma confirms it.
            val commaEndpoint = client?.commaIp ?: NavStateManager.commaIp
            if (NavStateManager.isSgGalaxy && !commaEndpoint.isNullOrBlank()) {
                val matches = navManager.searchPlacesCommaSg(
                    dest.name, SgGalaxyClient.baseUrlFor(commaEndpoint)
                )
                val match = CommaPlaces.bestMatch(matches, dest.name)
                if (match != null) {
                    runOnUiThread { applyDestinationViaCommaPlace(match) }
                    return@Thread
                }
            }
            runOnUiThread {
                Toast.makeText(
                    this,
                    "Could not resolve location for ${dest.name} — the comma found no match, and the phone could not resolve it either",
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

    /**
     * Sends a temporary comma search suggestion via selectPlace: the comma
     * retrieves the place itself and sets the real destination (with
     * coordinates) in its own state. Mirrors [applyDestination]'s state +
     * confirmation discipline, but there are no local coordinates to mark
     * or trip-compute from until the comma confirms.
     */
    private fun applyDestinationViaCommaPlace(dest: NavDestination) {
        if (queuedDestinationBlocks(dest)) return
        WaypointQueue.onDestinationStart(this, dest.name)
        isNavClearedByUser = false
        NavStateManager.setNavClearedByUser(false)  // re-enable dest syncing from Comma telemetry
        activeDestination = dest; topBar.setDestination(dest); topBar.setVisible(false)
        NavStateManager.activeDestination = dest
        // A destination the app accepts supersedes any end state.
        NavStateManager.noteNewDestination()
        NavStateManager.activeTurnCue = "Head toward ${dest.name}"
        NavStateManager.notifyChanged()
        turnBanner.update(NavManeuver(), dest)
        hud.setNavActive(true)
        NavigationManager.startNavigationRefresh { client?.getEffectiveNavigationEndpoint() }
        val target = client?.getEffectiveNavigationEndpoint() ?: GalaxyLinks.HOTSPOT_GATEWAY
        Thread {
            val ok = navManager.selectCommaPlaceSg(
                SgGalaxyClient.baseUrlFor(target), dest
            )
            // Destination entry is over once the send resolves. On
            // success the feed continues as a navigation session until
            // navigation ends (Param, 2026-11-03); on failure it stops.
            if (ok) PhoneGpsFeeder.startNavigationSession(target) else PhoneGpsFeeder.stopIfNothingNeedsSharing("destination send failed", includeEntry = true)
            runOnUiThread {
                if (ok) clearQueueIfMatches(dest)
                if (!ok) {
                    // Addendum 122: queued = keep the local navigation
                    // (map-app mode), no rollback, no toast — the queued
                    // chip / banner row is the only popup.
                    val queued = queueDestinationOnFailure(dest) || queueCommaPlaceOnFailure(dest)
                    if (!queued) {
                        rollbackUnconfirmedDestination(dest)
                        Toast.makeText(
                            this@MainActivity,
                            "Destination NOT accepted by the comma — ${NavigationManager.lastSendError ?: "no confirmation from the device"}",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        updateTripInfo(dest, latestPacket)
                    }
                } else {
                    updateTripInfo(dest, latestPacket)
                }
            }
        }.start()
    }

    private fun rollbackUnconfirmedDestination(dest: NavDestination) {
        if (NavStateManager.isDestinationPendingGrace()) return
        if (activeDestination?.isSameAs(dest) != true) return
        clearNavigation(notifySharedState = true, sendClearToComma = false)
    }

    /**
     * Offline queue (Feature 10): when a USER destination send fails
     * because the comma is offline, hold the destination in the queue
     * instead of dropping it — it flushes automatically when the comma
     * reconnects. Returns true when queued (the caller then keeps the
     * local navigation and shows no toast — Addendum 122). Coordinate-less
     * destinations are not queued here — comma suggestions go through
     * [queueCommaPlaceOnFailure] instead.
     *
     * Addendum 122: queueing now happens on ANY send failure, not only
     * while the comma is unreachable — a comma that answers but does
     * not accept the destination (typically no Internet on the comma)
     * leaves phone and comma out of sync, and the entry still flushes
     * automatically once the comma accepts it. [NavStateManager
     * .queuedOutOfSync] records which case this was, from whether the
     * comma was found at queue time.
     */
    private fun queueDestinationOnFailure(dest: NavDestination): Boolean {
        if (!dest.hasCoordinates) return false
        DestinationQueue.save(this, dest)
        NavStateManager.queuedDestination = dest
        NavStateManager.queuedOutOfSync = DestinationQueue.sendWasAnswered(NavigationManager.lastSendCode)
        NavStateManager.notifyChanged()
        if (NavStateManager.queuedOutOfSync) refreshQueuedSyncNetwork()
        return true
    }

    /**
     * Queue lock (Param, 2026-11-21): true — with the reason already
     * toasted — when [dest] is a NEW destination while another one is
     * still queued. The queued destination must be sent (the flush
     * retries every 15 s while the comma is connected) or cancelled
     * before anything else is accepted.
     */
    private fun queuedDestinationBlocks(dest: NavDestination): Boolean {
        val queued = NavStateManager.queuedDestination
            ?: DestinationQueue.loadEntry(this)?.displayDestination()
            ?: return false
        if (!DestinationQueue.blocksNewDestination(queued, dest)) return false
        Toast.makeText(
            this,
            "A destination is already queued — it must be sent or cancelled before choosing another",
            Toast.LENGTH_LONG
        ).show()
        return true
    }

    /** Clears the queue when a live send of the queued destination
     * itself succeeds — it is no longer waiting. */
    private fun clearQueueIfMatches(dest: NavDestination) {
        val queued = NavStateManager.queuedDestination ?: return
        if (!queued.isSameAs(dest)) return
        DestinationQueue.clear(this)
        NavStateManager.queuedDestination = null
        NavStateManager.queuedOutOfSync = false
        NavStateManager.notifyChanged()
    }

    /**
     * Fetches the comma's network snapshot in the background so the
     * out-of-sync message can name the Wi-Fi the comma is on (Param,
     * 2026-11-21). Best-effort: a failed fetch leaves the generic
     * message, and the flush's failure path refreshes it again.
     */
    private fun refreshQueuedSyncNetwork() {
        val target = client?.getEffectiveNavigationEndpoint() ?: return
        Thread {
            try {
                navManager.fetchNetworksSg(SgGalaxyClient.baseUrlFor(target))
                NavStateManager.notifyChanged()
            } catch (e: Exception) {
                Log.d("MainActivity", "Networks refresh for the sync message failed: ${e.message}")
            }
        }.start()
    }

    /**
     * Offline queue for comma suggestions (Fix B): a temporary comma
     * suggestion has no coordinates to flush with, so the queue stores
     * the producing search query plus the suggestion's stable place id;
     * on reconnect the flush re-runs that search and selects the place
     * again through the normal selectPlace flow. Queued whenever the
     * send failed and the place can be re-found (an id or a query must
     * exist) — see [queueDestinationOnFailure] for the Addendum 122
     * widening to connected-but-not-accepted failures.
     */
    private fun queueCommaPlaceOnFailure(dest: NavDestination): Boolean {
        val id = dest.mapboxId?.takeIf { it.isNotBlank() }
        val query = latestSearchQuery.trim().ifEmpty { null }
        if (id == null && query == null) return false
        DestinationQueue.saveCommaPlace(this, dest.name, dest.placeName, id, query)
        NavStateManager.queuedDestination = dest
        NavStateManager.queuedOutOfSync = DestinationQueue.sendWasAnswered(NavigationManager.lastSendCode)
        NavStateManager.notifyChanged()
        if (NavStateManager.queuedOutOfSync) refreshQueuedSyncNetwork()
        return true
    }

    /** Cancels the offline queue from the queued chip (Feature 10). */
    private fun cancelQueuedDestination() {
        val queued = NavStateManager.queuedDestination
        DestinationQueue.clear(this)
        NavStateManager.queuedDestination = null
        NavStateManager.queuedOutOfSync = false
        NavStateManager.notifyChanged()
        // Addendum 122: in offline map-app mode the queued destination
        // IS the local navigation, so cancelling the queue drops it
        // too. After a flush the queue is already empty, so a
        // comma-confirmed destination is never cleared from here.
        if (queued != null && activeDestination?.isSameAs(queued) == true) {
            clearNavigation(notifySharedState = true, sendClearToComma = false)
        }
        Toast.makeText(this, "Queued destination cancelled", Toast.LENGTH_SHORT).show()
    }

    private fun applyDestination(
        dest: NavDestination,
        notifySharedState: Boolean = true,
        sendToDevice: Boolean = true
    ) {
        // Queue lock (Param, 2026-11-21) — user sends only; the
        // telemetry-sync call (notifySharedState = false,
        // sendToDevice = false) mirrors the comma's own state and is
        // not a new destination acceptance.
        if (sendToDevice && notifySharedState && queuedDestinationBlocks(dest)) return
        // Destination-start gate (r4 HIGH): a user start clears a
        // leftover multi-stop queue unless it is the armed stop.
        // Telemetry-sync mirrors (sendToDevice=false) never gate.
        if (sendToDevice && notifySharedState) {
            WaypointQueue.onDestinationStart(this, dest.name)
        }
        isNavClearedByUser = false
        NavStateManager.setNavClearedByUser(false)  // re-enable dest syncing from Comma telemetry
        if (::arrivalCard.isInitialized) arrivalCard.hide()
        if (::driveSummaryCard.isInitialized) driveSummaryCard.hide()
        if (::lastDriveCard.isInitialized) lastDriveCard.hide()
        activeDestination = dest; topBar.setDestination(dest); topBar.setVisible(false)
        if (notifySharedState) {
            NavStateManager.activeDestination = dest
            // A destination the app accepts supersedes any end state.
            NavStateManager.noteNewDestination()
            if (!NavStateManager.commaConnectMode) {
                NavStateManager.activeTurnCue = "Head toward ${dest.name}"
            }
            NavStateManager.notifyChanged()
        }
        if (NavStateManager.commaConnectMode) {
            updateCommaConnectBanner(AthenaNavSync.snapshot)
        } else {
            turnBanner.update(NavManeuver(), dest)
        }
        hud.setNavActive(true); updateDestinationMarker(dest)
        updateTripInfo(dest, latestPacket)
        if (!sendToDevice) return
        // openpilot/sunnypilot Navigation (alpha) target (Param,
        // 2026-12-25): shared NavTargetPolicy with the car surface.
        // Athena is destination-only, so a multi-stop trip sends its
        // final stop and says so; local phone navigation stands
        // either way.
        val navResolution = AthenaNavSender.resolution(this)
        if (navResolution.target != NavTarget.GALAXY) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "nav target=${navResolution.target} (${navResolution.reason})"
            )
            // Phone route fetch never in Comma Connect mode
            // (gate inside maybeFetchPhoneRoute journals it);
            // guidance comes only from the comma.
            refreshPhoneLocationRegistration()
            val gpsNow = currentGps ?: NavStateManager.currentGps
            if (gpsNow != null && gpsNow.hasFix) {
                maybeFetchPhoneRoute(
                    Location("athena").apply {
                        latitude = gpsNow.latitude
                        longitude = gpsNow.longitude
                    }, dest
                )
            }
            if (navResolution.target == null) {
                Toast.makeText(
                    this,
                    "openpilot destination not set up — add JWT + dongle ID " +
                        "in Settings → Connectivity → Comma Connect." +
                        if (NavStateManager.commaConnectMode)
                            " No phone route in Comma Connect mode."
                        else " Navigating on phone.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            val plan = NavTargetPolicy.collapseDestination(
                dest, WaypointQueue.peek(this)
            )
            val generation = NavStateManager.destinationGeneration
            val appContext = applicationContext
            Thread {
                val result = AthenaNavSender.send(appContext, plan.sendDest,
                    isStale = {
                        NavStateManager.destinationGeneration != generation
                    })
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (NavStateManager.destinationGeneration != generation) {
                        return@runOnUiThread
                    }
                    Toast.makeText(
                        this@MainActivity,
                        plan.note?.let { "$it. ${result.userMessage}" }
                            ?: result.userMessage,
                        Toast.LENGTH_LONG
                    ).show()
                    if (result.ok &&
                        activeDestination?.isSameAs(dest) == true &&
                        !isNavClearedByUser &&
                        NavStateManager.commaConnectMode) {
                        // Send success in Comma Connect mode: drop phone
                        // banner/cue, comma guidance only.
                        NavStateManager.activeTurnCue = null
                        updateCommaConnectBanner(AthenaNavSync.snapshot)
                        updateTripInfo(dest, latestPacket)
                        refreshPhoneLocationRegistration()
                    }
                    if (!result.ok &&
                        activeDestination?.isSameAs(dest) == true &&
                        !isNavClearedByUser &&
                        !NavStateManager.commaConnectMode) {
                        // Send failure outside Comma Connect mode
                        // (auto + Stock): phone fallback. In
                        // comma_connect mode NEVER phone route,
                        // even on send failure / offline flap.
                        NavStateManager.activeTurnCue =
                            "Head toward ${dest.name}"
                        turnBanner.update(NavManeuver(), dest)
                        updateTripInfo(dest, latestPacket)
                        val gps = currentGps
                            ?: NavStateManager.currentGps
                        if (gps != null && gps.hasFix) {
                            maybeFetchPhoneRoute(
                                Location("athena-fallback").apply {
                                    latitude = gps.latitude
                                    longitude = gps.longitude
                                }, dest)
                        }
                        refreshPhoneLocationRegistration()
                    }
                }
            }.start()
            return
        }
        // Galaxy/standalone trip supersedes any athena session.
        AthenaNavSender.clearSession(this)
        if (PhoneOnlyNav.shouldNavigateStandalone(
                connectionMode = NavStateManager.connectionMode,
                commaConnected = NavStateManager.isConnected,
                commaNetwork = NavStateManager.commaNetwork,
                commaLink = NavStateManager.commaNetworks?.link,
                phoneInternet = NavStateManager.phoneInternet,
                simulating = SimulationEngine.isSimulating
            )
        ) {
            PhoneGpsFeeder.stopEntrySession("standalone phone navigation")
            // Standalone / comma offline: navigate on the phone
            // only. Do not send the destination to the comma (it
            // cannot route, or there is no comma at all) and do
            // not queue/out-of-sync it. If a comma connects
            // later, the RouteSync check feeds it the phone
            // route via phone-trip.
            NavStateManager.isPhoneOnlyNav = true
            refreshPhoneLocationRegistration()
            Toast.makeText(
                this,
                if (NavStateManager.isConnected) {
                    "Comma has no Internet — navigating on phone"
                } else {
                    "No comma connected — navigating on phone"
                },
                Toast.LENGTH_LONG
            ).show()
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "standalone/phone-only navigation to '${dest.name}', not sent to comma " +
                    "(connected=${NavStateManager.isConnected})"
            )
            val gps = currentGps ?: NavStateManager.currentGps
            if (gps != null && gps.hasFix) {
                val loc = Location("phone-only").apply {
                    latitude = gps.latitude; longitude = gps.longitude
                }
                maybeFetchPhoneRoute(loc, dest)
            }
            return
        }
        NavigationManager.startNavigationRefresh { client?.getEffectiveNavigationEndpoint() }
        val target = client?.getEffectiveNavigationEndpoint() ?: GalaxyLinks.HOTSPOT_GATEWAY
        val cookie = client?.getGalaxyCookie()
        Thread {
            val ok = if (NavStateManager.isSgGalaxy) {
                navManager.sendToCommaSg(
                    SgGalaxyClient.baseUrlFor(target), dest
                )
            } else {
                navManager.sendToComma(target, dest, cookie)
            }
            // Destination entry is over once the send resolves. On
            // success the feed continues as a navigation session until
            // navigation ends (Param, 2026-11-03); on failure it stops.
            // Surface a recorded feeder error (e.g. the comma's 403 on a
            // cloud endpoint) once.
            // Param 2026-12-27: Galaxy Cloud first, then Comma
            // Connect (official navigation API, offline queue).
            var cloudFallbackResult: AthenaNavClient.Result? = null
            if (!ok &&
                NavStateManager.activeTransport ==
                NavStateManager.TransportType.CLOUD &&
                AthenaNavStore.create(this).isConfigured()
            ) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    TransportFallbackPolicy.destinationOrder(
                        ConnectivityMode.AUTO,
                        NavStateManager.TransportType.CLOUD,
                        commaConnectConfigured = true
                    ).journalLine() +
                        " cloud destination send failed"
                )
                cloudFallbackResult = AthenaNavSender.send(
                    this, dest, cloudFallback = true
                )
            }
            val feederError = PhoneGpsFeeder.lastError
            if (ok || cloudFallbackResult?.ok == true) PhoneGpsFeeder.startNavigationSession(target) else PhoneGpsFeeder.stopIfNothingNeedsSharing("destination send failed", includeEntry = true)
            runOnUiThread {
                if (ok || cloudFallbackResult?.ok == true) {
                    clearQueueIfMatches(dest)
                    cloudFallbackResult?.let {
                        Toast.makeText(
                            this@MainActivity, it.userMessage,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                if (feederError != null) {
                    Toast.makeText(this@MainActivity, feederError, Toast.LENGTH_LONG).show()
                }
                if (!ok && cloudFallbackResult?.ok != true) {
                    // Offline queue (Feature 10, reworked in Addendum
                    // 122): when the comma is simply unreachable and the
                    // destination queued, the phone keeps navigating
                    // locally — map-app mode. No rollback, no toast: the
                    // queued chip / banner row is the only popup, and
                    // the queue flushes itself when the comma connects.
                    val queued = notifySharedState && queueDestinationOnFailure(dest)
                    if (queued) {
                        // Phone is the navigator until the comma
                        // accepts: fetch the phone route now, not
                        // on some later GPS fix.
                        refreshPhoneLocationRegistration()
                        val gps = currentGps ?: NavStateManager.currentGps
                        if (gps != null && gps.hasFix) {
                            maybeFetchPhoneRoute(
                                Location("queued").apply {
                                    latitude = gps.latitude
                                    longitude = gps.longitude
                                }, dest
                            )
                        }
                    }
                    if (!queued) {
                        rollbackUnconfirmedDestination(dest)
                        Toast.makeText(
                            this,
                            "Destination NOT accepted by the comma — ${NavigationManager.lastSendError ?: "no confirmation from the device"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }.start()
    }

    /**
     * Drop the offline queue entry when it names the destination
     * being ended (agy review, 2026-12-05): an ended route must not
     * leave a queued send behind to resurrect it later. Mirrors the
     * cleanup in [onPhoneGuidanceArrived].
     */
    private fun clearQueueIfMatchesActive() {
        val active = activeDestination
        if (active != null &&
            NavStateManager.queuedDestination?.isSameAs(active) == true
        ) {
            DestinationQueue.clear(this)
            NavStateManager.queuedDestination = null
            NavStateManager.queuedOutOfSync = false
        }
    }

    /**
     * User-initiated End Route: local state/UI cancel IMMEDIATELY
     * (Param, 2026-12-19); the comma clear runs in the background
     * and a failure surfaces as STUCK tap-to-retry.
     * Internal clears (rollback, nav-ended mirroring, simulation) keep using
     * [clearNavigation] directly and are unchanged.
     */
    private fun endRouteByUser(onEndedIn: (() -> Unit)? = null) {
        if (NavStateManager.endRouteState ==
            EndRouteConfidence.State.ENDING) return
        // ETA X (locked layout 2026-12-13): with stops remaining,
        // cancel only the next destination and continue to the
        // following stop instead of ending the whole trip.
        val remainingStops = WaypointQueue.peek(this)
        val advance = EtaClosePolicy.decide(remainingStops.size) ==
            EtaClosePolicy.Action.ADVANCE_TO_NEXT_STOP
        if (advance) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "ETA X tapped (phone): cancel next destination, " +
                "continue to '${remainingStops.first().name}' " +
                "(${remainingStops.size} stop(s) remain)")
        } else {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "ETA X tapped (phone): end route (no stops remain)")
            WaypointQueue.clear(this)
        }
        val onEnded: (() -> Unit)? = if (advance) {
            { onEndedIn?.invoke(); advanceWaypointQueue() }
        } else onEndedIn
        // A stuck route has no local destination left to check: the retry
        // still has to reach the comma, so it bypasses the nothing-to-end
        // shortcut below.
        val retryingStuck = NavStateManager.endRouteState == EndRouteConfidence.State.STUCK
        val externalSig = NavStateManager.externalCommaSignatureToClear()
        if (externalSig != null && !SimulationEngine.isSimulating) {
            clearExternalCommaDestinationAsync(externalSig)
            clearNavigation(notifySharedState = true,
                sendClearToComma = false)
            onEnded?.invoke()
            return
        }
        if ((activeDestination == null && !retryingStuck) || SimulationEngine.isSimulating) {
            // Nothing on the comma to confirm (or a simulated trip): the
            // plain local clear is the whole operation.
            clearNavigation()
            onEnded?.invoke()
            return
        }
        // Captured once, before the decision (agy round-8 hunt
        // note): the LOCAL branch re-read it after a possible
        // queue flush and could disagree with the decision.
        val wasQueuedEnd = NavStateManager.isActiveDestinationQueued()
        // Athena trip: comma holds the destination in the cloud, so
        // cancel must clear athena in the background even when no
        // Galaxy is connected.
        if (AthenaNavSender.sessionActive(this) ||
            NavStateManager.commaConnectMode) {
            runCommaEndRoute(onEnded)
            return
        }
        if (EndRouteFlow.decide(
                commaConnected = NavStateManager.isConnected,
                isQueued = wasQueuedEnd,
                snapshotConfirmed = NavStateManager.destinationSnapshotConfirmed,
                isStuck = retryingStuck
            ) == EndRouteFlow.Action.LOCAL
        ) {
            // The comma holds nothing to clear (Param, 2026-12-05):
            // the destination never reached it, or it was never
            // confirmed while disconnected — this is local
            // navigation, so ending it is a local clear and never a
            // comma error. The offline queue entry for this same
            // destination dies with it (agy review, 2026-12-05):
            // left behind, it would resurrect the destination chip,
            // block new destinations, and flush to the comma on the
            // next connect.
            clearQueueIfMatchesActive()
            clearNavigation(notifySharedState = true, sendClearToComma = false)
            // Arm the reconnect STUCK check (agy round-7 F1)
            // when the comma may still hold this trip.
            if (!wasQueuedEnd) NavStateManager.noteLocalEndAwaitingReconnect()
            onEnded?.invoke()
            return
        }
        runCommaEndRoute(onEnded)
    }

    /**
     * Instant-cancel engine shared by phone X and phone-guidance
     * arrival: local teardown + next-stop advance happen NOW; the
     * comma clear runs in the background. The generation gate
     * skips the unscoped clear if a newer destination was selected
     * meanwhile (its send replaces the comma destination), and
     * destination sends wait on the gate so they cannot race it.
     */
    private fun runCommaEndRoute(onEnded: (() -> Unit)? = null) {
        val destName = activeDestination?.name ?: NavStateManager.endRouteDestName
        NavStateManager.noteEndRouteStarted(destName)
        val (generation, clearLatch) =
            NavStateManager.beginBackgroundCommaClear()
        val target = client?.getEffectiveNavigationEndpoint() ?: GalaxyLinks.HOTSPOT_GATEWAY
        val cookie = client?.getGalaxyCookie()
        val sg = NavStateManager.isSgGalaxy
        // Captured once: background clear must not re-read session
        // state another action may have changed meanwhile.
        val isAthenaTrip = AthenaNavSender.sessionActive(this) ||
            NavStateManager.commaConnectMode
        // Immediate local cancel (the whole point): route, banner,
        // ETA and lockout clear before any comma round-trip.
        try {
            clearQueueIfMatchesActive()
            clearNavigation(notifySharedState = true, sendClearToComma = false)
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "cancel immediate (phone): '$destName' cleared locally, " +
                "comma clear in background gen=$generation")
            onEnded?.invoke()
        } catch (e: Exception) {
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "cancel immediate (phone) teardown error: ${e.message}")
        }
        NavStateManager.executeBackgroundCommaClear(clearLatch) {
            // Always run: sends are gated behind this clear, and a
            // standalone/failed-resolve next selection still needs
            // the old comma route cleared.
            val confirmed = try {
                if (isAthenaTrip) {
                    AthenaNavSender.clear(applicationContext).ok
                } else {
                    navManager.clearCommaNavigationAuto(target, cookie, sg)
                }
            } catch (e: Exception) {
                ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                    "background comma clear (phone) error: ${e.message}")
                false
            }
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "background comma clear (phone): confirmed=$confirmed sg=$sg")
            if (NavStateManager.settleBackgroundClear(generation, confirmed)) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this@MainActivity,
                            EndRouteFlow.failureMessage(
                                NavigationManager.lastSendError),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun clearNavigation(notifySharedState: Boolean = true, sendClearToComma: Boolean = true) {
        arrivalEndAttemptDest = null
        arrivalEndAttemptAtMs = 0L
        isNavClearedByUser = true
        // Only a real user clear latches shared state (via
        // NavStateManager.clear() below); a mirror-only sync clear
        // must not latch it or the next trip is blocked (agy I-59).
        if (notifySharedState) {
            NavStateManager.setNavClearedByUser(true)   // block NSM from re-applying stale Comma dest
        }
        // Mirror NavStateManager.clear()'s guard (agy round-10
        // F1): a STUCK retry clears with no active destination —
        // overwriting the record with null would erase the only
        // local evidence of which trip was ended.
        if (activeDestination != null) {
            lastClearedDestination = activeDestination
        }
        activeDestination = null; activeRoutes = emptyList(); isRoutesOverviewActive = false; isUserTracking = true
        NavigationManager.resetLastSent()
        NavigationManager.stopNavigationRefresh()
        if (notifySharedState) {
            NavStateManager.clear()
        }
        PhoneGpsFeeder.stopIfNothingNeedsSharing("navigation cleared on phone", includeEntry = true)
        // Route end re-evaluates lockout immediately (mirror
        // clear path included): parked phone must unlock.
        updateDrivingLockout()
        val map = mapLibreMap
        destinationMarker?.let { map?.removeMarker(it) }; destinationMarker = null
        altRouteMarkers.forEach { map?.removeMarker(it) }; altRouteMarkers.clear()
        altRouteMarkersMap.clear()
        routePolylines.forEach { map?.removePolyline(it) }; routePolylines.clear()
        lastDrawnRoutes = null; lastDrawnSelectedRouteId = -1
        // A route ending must not wipe a search the user is actively
        // typing for the next destination (Param, 2026-11-20 field
        // report: route ended while searching — the typed text
        // vanished and the search looked stuck). Preserve an
        // in-progress search; otherwise reset the search state
        // fully, including the query gate, so a late result from
        // the ended trip's search can't reopen the results card.
        if (::topBar.isInitialized && topBar.isSearchInProgress()) {
            topBar.setVisible(true)
        } else {
            latestSearchQuery = ""
            topBar.clearSearch(); topBar.setVisible(true)
        }
        turnBanner.hide(); tripInfoBar.hide()
        hud.hideRoutes(); hud.setNavActive(false); hud.setAltRouteOverviewActive(false); hud.hideRecenter()
        if (sendClearToComma) {
            val target = client?.getEffectiveNavigationEndpoint() ?: GalaxyLinks.HOTSPOT_GATEWAY
            val cookie = client?.getGalaxyCookie()
            Thread {
                if (NavStateManager.isSgGalaxy) {
                    val sgOk = navManager.clearCommaNavigationSg(
                        SgGalaxyClient.baseUrlFor(target)
                    )
                    if (!sgOk) {
                        navManager.clearCommaNavigation(target, cookie)
                    }
                } else {
                    navManager.clearCommaNavigation(target, cookie)
                }
            }.start()
        }
    }

    private fun selectRoute(chosen: RouteOption, keepOverviewIfActive: Boolean = false, onResult: ((Boolean) -> Unit)? = null) {
        // The dual-draw phone route is display-only; tapping it
        // (or the magenta comma route while out of sync) must
        // not send a bogus route id to the comma.
        if (chosen.id == RouteSync.PHONE_ROUTE_DISPLAY_ID ||
            NavStateManager.routeSyncOutOfSync
        ) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "route tap ignored while route-sync dual draw is showing"
            )
            onResult?.invoke(false)
            return
        }
        // Phone alternate (no comma routes): swap locally, redraw;
        // never send a phone route id to the comma.
        if (NavStateManager.commaRoutesForActiveTrip().isEmpty() &&
            NavStateManager.phoneGuidanceRoute() != null
        ) {
            if (chosen.id == NavStateManager.phoneGuidanceRoute()?.id) {
                isRoutesOverviewActive = false
                hud.setAltRouteOverviewActive(false)
                hud.hideRoutes()
                recenterToVehicle()
                onResult?.invoke(true)
                return
            }
            if (!NavStateManager.selectPhoneAlternate(chosen.id)) {
                Toast.makeText(
                    this, "Alternate route no longer available",
                    Toast.LENGTH_SHORT
                ).show()
                onResult?.invoke(false)
                return
            }
            selectedRouteId = chosen.id
            activeRoutes = NavStateManager.displayRoutes()
            lastDrawnRoutes = null
            drawRoutesOnMap(activeRoutes, chosen.id)
            if (chosen.durationMin <= 0 && chosen.distanceMiles <= 0.0) {
                tripInfoBar.showNoEta()
            } else {
                tripInfoBar.update(chosen.durationMin, chosen.distanceMiles)
            }
            if (isRoutesOverviewActive && keepOverviewIfActive) {
                hud.showRoutes(activeRoutes, chosen.id) {
                    selectRoute(it, keepOverviewIfActive = true)
                }
            } else {
                isRoutesOverviewActive = false
                hud.setAltRouteOverviewActive(false)
                hud.hideRoutes()
                recenterToVehicle()
            }
            Toast.makeText(
                this, "Alternate route: ${chosen.durationMin} min",
                Toast.LENGTH_SHORT
            ).show()
            onResult?.invoke(true)
            return
        }
        // Fully transactional (2026-12-12 batch, routes-picker
        // rollback): nothing local changes — selection, map,
        // trip bar, picker — until the comma confirms the pick.
        // On rejection the previous route simply stands.
        val dest = activeDestination
        if (dest == null) {
            Toast.makeText(
                this, "Route not changed — no active destination",
                Toast.LENGTH_SHORT
            ).show()
            onResult?.invoke(false)
            return
        }
        // Ownership token (full-review ABA fix): if this pick
        // expires and a later pick begins, this worker's late
        // settle must not settle that later pick.
        val pickToken = routePick.beginTicket(NavStateManager.selectedRouteId, chosen.id)
        if (pickToken == null) {
            Toast.makeText(
                this, "Route change already in progress…",
                Toast.LENGTH_SHORT
            ).show()
            onResult?.invoke(false)
            return
        }
        val ip = client?.commaIp ?: GalaxyLinks.HOTSPOT_GATEWAY
        Thread {
            // try/catch + settle-always: an exception must never
            // leave the shared transaction wedged.
            val ok = try {
                if (NavStateManager.isSgGalaxy) {
                    navManager.selectRouteSg(
                        SgGalaxyClient.baseUrlFor(ip), chosen.id
                    )
                } else {
                    // B3: pass the Galaxy cookie, same as applyDestination does —
                    // the legacy route re-send was silently unauthenticated.
                    val cookie = client?.getGalaxyCookie()
                    navManager.sendToComma(ip, dest.copy(routeId = "route_${chosen.id}"), cookie)
                }
            } catch (e: Throwable) {
                false
            }
            // Settle + shared state on the worker: even if this
            // Activity is gone, comma-confirmed selection stands
            // process-wide for the car.
            val standing = routePick.settle(pickToken, confirmed = ok)
            if (ok && standing != null && NavStateManager.activeDestination == dest) {
                NavStateManager.selectedRouteId = standing
                NavStateManager.notifyChanged()
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    onResult?.invoke(ok)
                    return@runOnUiThread
                }
                if (ok && activeDestination != dest) {
                    onResult?.invoke(false)
                    return@runOnUiThread
                }
                if (ok && standing != null) {
                    selectedRouteId = standing
                    NavStateManager.selectedRouteId = standing
                    NavStateManager.notifyChanged()
                    drawRoutesOnMap(activeRoutes, standing)
                    if (chosen.durationMin <= 0 && chosen.distanceMiles <= 0.0) {
                        tripInfoBar.hide()
                    } else {
                        tripInfoBar.update(chosen.durationMin, chosen.distanceMiles)
                    }
                    if (isRoutesOverviewActive && keepOverviewIfActive) {
                        hud.showRoutes(activeRoutes, standing) {
                            selectRoute(it, keepOverviewIfActive = true)
                        }
                    } else {
                        isRoutesOverviewActive = false
                        hud.setAltRouteOverviewActive(false)
                        hud.hideRoutes()
                        recenterToVehicle()
                    }
                    Toast.makeText(this, "Route sent to car: ${chosen.summary} (${chosen.durationMin}m)", Toast.LENGTH_SHORT).show()
                } else if (ok) {
                    // Confirmed by the comma, but this pick had
                    // expired and been superseded before settling:
                    // the standing selection is the newer pick's,
                    // not this one's — don't claim it or call it a
                    // failure.
                    Toast.makeText(this, "Route change already settled", Toast.LENGTH_SHORT).show()
                } else {
                    // Rollback: selection/map/picker never moved.
                    Toast.makeText(this, "Failed to send route to comma — ${NavigationManager.lastSendError ?: "not connected"}", Toast.LENGTH_LONG).show()
                }
                onResult?.invoke(ok)
            }
        }.start()
    }
    private fun drawRoutesOnMap(
        routes: List<RouteOption>,
        selectedId: Int,
        commaSyncRouteId: Int? = null
    ) {
        val map = mapLibreMap ?: return
        if (routes.isEmpty()) {
            lastDrawnRoutes = emptyList()
            lastDrawnSelectedRouteId = -1
            routePolylines.forEach { map.removePolyline(it) }; routePolylines.clear()
            altRouteMarkers.forEach { map.removeMarker(it) }; altRouteMarkers.clear()
            altRouteMarkersMap.clear()
            syncRouteFeatureMarkers()
            return
        }
        // C5: skip the remove/re-add rebuild when the routes and selection are
        // exactly what was last drawn. The last-drawn state is invalidated
        // wherever the polylines are removed by other paths (clearNavigation,
        // style reloads).
        if (routes === lastDrawnRoutes && selectedId == lastDrawnSelectedRouteId) return
        lastDrawnRoutes = routes
        lastDrawnSelectedRouteId = selectedId
        routePolylines.forEach { map.removePolyline(it) }; routePolylines.clear()
        altRouteMarkers.forEach { map.removeMarker(it) }; altRouteMarkers.clear()
        altRouteMarkersMap.clear()

        val sel = routes.firstOrNull { it.id == selectedId }

        // 1. Draw alternate routes first (underneath primary)
        routes.filter { it.id != selectedId }.forEach { alt ->
            // RouteSync: the comma's route in the dual draw is
            // magenta, never the grey alternate treatment. Call
            // sites that redraw without the id (style reload)
            // still get magenta while out of sync.
            val isCommaSync = (commaSyncRouteId != null && alt.id == commaSyncRouteId) ||
                (NavStateManager.routeSyncOutOfSync &&
                    selectedId == RouteSync.PHONE_ROUTE_DISPLAY_ID)
            routePolylines.add(map.addPolyline(PolylineOptions().addAll(alt.points).color(if (isCommaSync) RouteSync.COMMA_ROUTE_CASING else 0xFF3C4043.toInt()).width(7f)))
            routePolylines.add(map.addPolyline(PolylineOptions().addAll(alt.points).color(if (isCommaSync) RouteSync.COMMA_ROUTE_COLOR else 0xFF80868B.toInt()).width(5f)))

            // Add ETA bubble at divergence point if selected route exists
            if (sel != null) {
                val divPoint = findDivergencePoint(alt, sel)
                if (divPoint != null) {
                    val diff = alt.durationMin - sel.durationMin
                    val label = when {
                        commaSyncRouteId != null && alt.id == commaSyncRouteId ->
                            "Comma ${alt.durationMin} min"
                        diff > 0 -> "+$diff min"
                        diff < 0 -> "$diff min"
                        else -> "${alt.durationMin} min"
                    }
                    val badgeBmp = createRouteBadgeBitmap(label, isFaster = diff < 0)
                    val icon = IconFactory.getInstance(this).fromBitmap(badgeBmp)
                    val marker = map.addMarker(
                        MarkerOptions()
                            .position(divPoint)
                            .icon(icon)
                            .title(alt.summary)
                            .snippet("${alt.durationMin} min · ${alt.distanceMiles} mi")
                    )
                    altRouteMarkers.add(marker)
                    altRouteMarkersMap[marker] = alt
                }
            }
        }

        // 2. Draw selected primary route on top (Google Maps Blue #4285F4 with #174EA6 casing)
        sel?.let {
            val pointsToDraw = ArrayList<LatLng>(sel.points.size + 2)
            // Connector endpoints shift congestion segment indices:
            // congestions[i] colors sel.points[i] -> sel.points[i+1],
            // so compare against sel.points, not pointsToDraw.
            var congestionOffset = 0
            var destAppended = false
            val gps = currentGps
            if (gps != null && sel.points.isNotEmpty()) {
                val d = GuidanceMath.haversineM(gps.latitude, gps.longitude, sel.points.first().latitude, sel.points.first().longitude)
                if (d in 2.0..1500.0) {
                    pointsToDraw.add(LatLng(gps.latitude, gps.longitude))
                    congestionOffset = 1
                }
            }
            pointsToDraw.addAll(sel.points)
            val dest = activeDestination
            if (dest != null && pointsToDraw.isNotEmpty()) {
                val d = GuidanceMath.haversineM(dest.latitude, dest.longitude, pointsToDraw.last().latitude, pointsToDraw.last().longitude)
                if (d in 2.0..500.0) {
                    pointsToDraw.add(LatLng(dest.latitude, dest.longitude))
                    destAppended = true
                }
            }

            if (sel.congestions.isEmpty() || sel.congestions.size != sel.points.size - 1) {
                routePolylines.add(map.addPolyline(PolylineOptions().addAll(pointsToDraw).color(0xFF174EA6.toInt()).width(9f)))
                routePolylines.add(map.addPolyline(PolylineOptions().addAll(pointsToDraw).color(0xFF4285F4.toInt()).width(6.5f)))
            } else {
                routePolylines.add(map.addPolyline(PolylineOptions().addAll(pointsToDraw).color(0xFF174EA6.toInt()).width(9f)))
                // GPS/destination connectors in default blue.
                if (congestionOffset == 1) {
                    routePolylines.add(map.addPolyline(PolylineOptions().addAll(pointsToDraw.subList(0, 2)).color(0xFF4285F4.toInt()).width(6.5f)))
                }
                if (destAppended) {
                    routePolylines.add(map.addPolyline(PolylineOptions().addAll(pointsToDraw.subList(pointsToDraw.size - 2, pointsToDraw.size)).color(0xFF4285F4.toInt()).width(6.5f)))
                }
                var segStart = 0
                while (segStart < sel.congestions.size) {
                    val level = sel.congestions[segStart]
                    var segEnd = segStart
                    while (segEnd + 1 < sel.congestions.size && sel.congestions[segEnd + 1] == level) {
                        segEnd++
                    }
                    val subPoints = pointsToDraw.subList(congestionOffset + segStart, congestionOffset + segEnd + 2)
                    val color = when (level) {
                        "heavy" -> 0xFFE8710A.toInt()
                        "severe" -> 0xFFD93025.toInt()
                        "moderate" -> 0xFFF9AB00.toInt()
                        else -> 0xFF4285F4.toInt()
                    }
                    routePolylines.add(map.addPolyline(PolylineOptions().addAll(subPoints).color(color).width(6.5f)))
                    segStart = segEnd + 1
                }
            }
        }
        activeDestination?.let { updateDestinationMarker(it) }
        syncRouteFeatureMarkers()
    }

    /**
     * Route feature markers on the phone map (Param, 2026-11-10):
     * traffic signals and stop signs (OSM) along the
     * active route, from NavStateManager state. Rebuilt only when
     * the marker set or its toggles change (identity key), mirroring
     * the route-draw caching above. Toggle off for a kind draws none
     * of it — its state list is empty then anyway.
     */
    private fun syncRouteFeatureMarkers() {
        val map = mapLibreMap ?: return
        val signals = if (NavStateManager.usePhoneSignals) NavStateManager.routeSignals else emptyList()
        val stops = if (NavStateManager.usePhoneStops) NavStateManager.routeStops else emptyList()
        val key = "${System.identityHashCode(signals)}:${System.identityHashCode(stops)}:${NavStateManager.usePhoneSignals}:${NavStateManager.usePhoneStops}"
        if (key == lastDrawnFeatureKey) return
        lastDrawnFeatureKey = key
        routeFeatureMarkers.forEach { map.removeMarker(it) }
        routeFeatureMarkers.clear()
        if (signals.isEmpty() && stops.isEmpty()) return
        if (routeFeatureIconSignal == null) {
            routeFeatureIconSignal = try {
                IconFactory.getInstance(this).fromBitmap(TrafficSignalIcon(this).createBitmap())
            } catch (_: Exception) { null }
        }
        if (routeFeatureIconStop == null) {
            routeFeatureIconStop = try {
                IconFactory.getInstance(this).fromBitmap(StopSignIcon(this).createBitmap())
            } catch (_: Exception) { null }
        }
        for (m in signals) {
            val opt = MarkerOptions().position(m.position).title("Traffic signal")
            routeFeatureIconSignal?.let { opt.icon(it) }
            routeFeatureMarkers.add(map.addMarker(opt))
        }
        for (m in stops) {
            val opt = MarkerOptions().position(m.position).title("Stop sign")
            routeFeatureIconStop?.let { opt.icon(it) }
            routeFeatureMarkers.add(map.addMarker(opt))
        }
    }

    private fun handleMapClick(tapLatLng: LatLng): Boolean {
        val map = mapLibreMap ?: return false

        // A plain tap elsewhere dismisses a dropped pin (Addendum 115).
        if (droppedPinMarker != null) dismissDroppedPin()

        // 1. If in Map Pick Mode (configuring Home or Office)
        val pickMode = currentMapPickMode
        if (pickMode != null) {
            handleMapLocationPicked(tapLatLng, pickMode)
            return true
        }

        if (activeRoutes.size <= 1) return false

        val tapScreenPoint = safeToScreenLocation(map, tapLatLng) ?: return false
        val density = resources.displayMetrics.density
        val touchThresholdPx = 54f * density

        val altRoutes = activeRoutes.filter { it.id != selectedRouteId }
        if (altRoutes.isEmpty()) return false

        var closestAltRoute: RouteOption? = null
        var minAltDist = Float.MAX_VALUE

        for (route in altRoutes) {
            val dist = distanceToRoutePx(route, tapScreenPoint, map)
            if (dist < minAltDist) {
                minAltDist = dist
                closestAltRoute = route
            }
        }

        if (closestAltRoute != null && minAltDist <= touchThresholdPx) {
            val selRoute = activeRoutes.firstOrNull { it.id == selectedRouteId }
            val selDist = selRoute?.let { distanceToRoutePx(it, tapScreenPoint, map) } ?: Float.MAX_VALUE

            // Select alternate route if tap was closer to alternate route than selected route
            if (minAltDist < selDist - (8f * density)) {
                selectRoute(closestAltRoute, keepOverviewIfActive = isRoutesOverviewActive)
                return true
            }
        }
        return false
    }

    private fun safeToScreenLocation(map: MapLibreMap, latLng: LatLng): PointF? {
        return try {
            val pt = map.projection.toScreenLocation(latLng)
            if (pt.x.isNaN() || pt.y.isNaN()) null else pt
        } catch (_: Exception) {
            null
        }
    }

    private fun distanceToRoutePx(route: RouteOption, tapPoint: PointF, map: MapLibreMap): Float {
        val points = route.points
        if (points.isEmpty()) return Float.MAX_VALUE
        if (points.size == 1) {
            val p = safeToScreenLocation(map, points[0]) ?: return Float.MAX_VALUE
            val dx = tapPoint.x - p.x; val dy = tapPoint.y - p.y
            return kotlin.math.sqrt(dx * dx + dy * dy)
        }
        var minDistSq = Float.MAX_VALUE
        var prevScreen: PointF? = null
        for (p in points) {
            val currScreen = safeToScreenLocation(map, p) ?: continue
            if (prevScreen != null) {
                val dSq = distanceToSegmentSquared(
                    tapPoint.x, tapPoint.y,
                    prevScreen.x, prevScreen.y,
                    currScreen.x, currScreen.y
                )
                if (dSq < minDistSq) minDistSq = dSq
            }
            prevScreen = currScreen
        }
        return if (minDistSq == Float.MAX_VALUE) Float.MAX_VALUE else kotlin.math.sqrt(minDistSq)
    }

    private fun distanceToSegmentSquared(
        px: Float, py: Float,
        ax: Float, ay: Float,
        bx: Float, by: Float
    ): Float {
        val dx = bx - ax
        val dy = by - ay
        val l2 = dx * dx + dy * dy
        if (l2 <= 0.0001f) {
            val dpx = px - ax
            val dpy = py - ay
            return dpx * dpx + dpy * dpy
        }
        val t = ((px - ax) * dx + (py - ay) * dy) / l2
        val clampedT = t.coerceIn(0f, 1f)
        val projX = ax + clampedT * dx
        val projY = ay + clampedT * dy
        val diffX = px - projX
        val diffY = py - projY
        return diffX * diffX + diffY * diffY
    }

    private fun findDivergencePoint(altRoute: RouteOption, selRoute: RouteOption): LatLng? {
        if (altRoute.points.isEmpty()) return null
        if (selRoute.points.isEmpty()) return altRoute.points[altRoute.points.size / 2]

        var maxDistMeters = 0.0
        var bestPoint: LatLng = altRoute.points[altRoute.points.size / 2]

        val step = (altRoute.points.size / 30).coerceAtLeast(1)
        for (i in 0 until altRoute.points.size step step) {
            val p = altRoute.points[i]
            var minDistToSel = Double.MAX_VALUE
            val selStep = (selRoute.points.size / 30).coerceAtLeast(1)
            for (j in 0 until selRoute.points.size step selStep) {
                val sp = selRoute.points[j]
                val d = GuidanceMath.haversineM(p.latitude, p.longitude, sp.latitude, sp.longitude)
                if (d < minDistToSel) minDistToSel = d
            }
            if (minDistToSel > maxDistMeters) {
                maxDistMeters = minDistToSel
                bestPoint = p
            }
        }
        return bestPoint
    }


    private fun createRouteBadgeBitmap(text: String, isFaster: Boolean): Bitmap {
        val density = resources.displayMetrics.density
        val paintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = 12f * density
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val textWidth = paintText.measureText(text)
        val padH = 10f * density
        val padV = 5f * density
        val width = (textWidth + padH * 2).toInt().coerceAtLeast((44 * density).toInt())
        val height = ((paintText.descent() - paintText.ascent()) + padV * 2).toInt()

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val rect = RectF(2f, 2f, width - 2f, height - 2f)
        val cornerRadius = height / 2f

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isFaster) 0xEE065F46.toInt() else 0xEE1E293B.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)

        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isFaster) 0xFF10B981.toInt() else 0xFF94A3B8.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, strokePaint)

        val textY = (height / 2f) - ((paintText.descent() + paintText.ascent()) / 2f)
        canvas.drawText(text, width / 2f, textY, paintText)

        return bitmap
    }

    /**
     * Long-press on the map (Param, 2026-11-20): drop a pin and
     * show the Add favorite card. Map Pick Mode (Home/Office setup)
     * owns its gestures, so the press is ignored there. A Photon
     * reverse lookup names the point in the background; if it lands
     * while the pin is still up, the card and the save dialog use
     * the real name/address instead of the coordinates.
     */
    private fun handleMapLongPress(latLng: LatLng): Boolean {
        if (currentMapPickMode != null) return false
        val lat = latLng.latitude
        val lng = latLng.longitude
        droppedPinDest = DroppedPin.destination(lat, lng, null)
        showDroppedPin(lat, lng)
        Thread {
            val reversed = navManager.reverseGeocodePhoton(lat, lng)
            if (reversed != null) {
                runOnUiThread {
                    val current = droppedPinDest
                    if (current != null &&
                        current.latitude == lat && current.longitude == lng
                    ) {
                        droppedPinDest =
                            DroppedPin.destination(lat, lng, reversed)
                        droppedPinLabel?.text = droppedPinText()
                    }
                }
            }
        }.start()
        return true
    }

    private fun droppedPinText(): String {
        val dest = droppedPinDest ?: return ""
        return if (dest.placeName.isEmpty() || dest.placeName == dest.name) {
            dest.name
        } else {
            "${dest.name}\n${dest.placeName}"
        }
    }

    private fun showDroppedPin(lat: Double, lng: Double) {
        val map = mapLibreMap ?: return
        if (destinationIcon == null) {
            destinationIcon = try {
                IconFactory.getInstance(this)
                    .fromBitmap(DestinationPin(this).createBitmap())
            } catch (_: Exception) { null }
        }
        val pos = LatLng(lat, lng)
        val existing = droppedPinMarker
        if (existing != null) {
            existing.position = pos
        } else {
            val opt = MarkerOptions().position(pos)
            destinationIcon?.let { opt.icon(it) }
            droppedPinMarker = map.addMarker(opt)
        }
        showDroppedPinCard()
    }

    private fun showDroppedPinCard() {
        // Inside bottom overlay: never over the car screen.
        val root = mapOverlayContainer ?: return
        var card = droppedPinCard
        if (card == null) {
            val density = resources.displayMetrics.density
            fun dp(v: Int) = (v * density).roundToInt()
            card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = HudOverlay.makeCardBg(
                    this@MainActivity, HudOverlay.COLOR_SURFACE_DARK,
                    16, HudOverlay.COLOR_BORDER_DARK, 1
                )
                elevation = 8f * density
                setPadding(dp(14), dp(10), dp(8), dp(10))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    // Addendum 133: ride above the dock stack when
                    // it is taller than the authored 110dp margin.
                    setMargins(
                        dp(16), 0, dp(16),
                        maxOf(dp(110), bottomDockFootprintPx + dp(8))
                    )
                }
            }
            val label = TextView(this).apply {
                setTextColor(Color.WHITE)
                textSize = 13f
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                // Weighted width (Param, 2026-12-05): the label takes
                // whatever space the favorite + close buttons leave.
                // The old maxWidth = 50% of screen let label + button
                // consume the whole card and pushed the ✕ outside the
                // card's bounds, so the popup could not be closed.
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }
            droppedPinLabel = label
            card.addView(label)
            val favBtn = TextView(this).apply {
                text = "★ Add favorite"
                setTextColor(0xFF1F1F1F.toInt())
                textSize = 13f
                maxLines = 1
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                background = HudOverlay.makeCardBg(
                    this@MainActivity, 0xFFF9AB00.toInt(),
                    20, 0xFFF9AB00.toInt(), 1
                )
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(dp(10), 0, 0, 0) }
                setOnClickListener {
                    val dest = droppedPinDest
                        ?: return@setOnClickListener
                    dismissDroppedPin()
                    promptStarDestination(dest)
                }
            }
            card.addView(favBtn)
            val closeBtn = TextView(this).apply {
                text = "✕"
                setTextColor(HudOverlay.COLOR_TEXT_MUTED)
                textSize = 16f
                setPadding(dp(12), dp(8), dp(10), dp(8))
                setOnClickListener { dismissDroppedPin() }
            }
            card.addView(closeBtn)
            droppedPinCard = card
            root.addView(card)
        }
        droppedPinLabel?.text = droppedPinText()
        card.visibility = View.VISIBLE
    }

    private fun dismissDroppedPin() {
        droppedPinCard?.visibility = View.GONE
        droppedPinMarker?.let { marker ->
            try { mapLibreMap?.removeMarker(marker) } catch (_: Exception) {}
        }
        droppedPinMarker = null
        droppedPinDest = null
    }

    private fun updateDestinationMarker(dest: NavDestination) {
        val map = mapLibreMap ?: return
        val pos = LatLng(dest.latitude, dest.longitude)
        if (destinationIcon == null) {
            destinationIcon = try {
                IconFactory.getInstance(this).fromBitmap(DestinationPin(this).createBitmap())
            } catch (_: Exception) { null }
        }
        val marker = destinationMarker
        if (marker != null) {
            marker.position = pos
            marker.title = "⚑ ${dest.name}"
            marker.snippet = dest.placeName
            destinationIcon?.let { marker.icon = it }
        } else {
            val opt = MarkerOptions().position(pos).title("⚑ ${dest.name}").snippet(dest.placeName)
            destinationIcon?.let { opt.icon(it) }
            destinationMarker = map.addMarker(opt)
        }
    }
    /**
     * Phone blue arrow + comma car icon (2026-12-14): near = one
     * arrow only; apart = car marker at the last comma location,
     * titled with its age when stale. Shared decision/journal.
     */
    private fun syncCommaCarMarker(
        map: MapLibreMap,
        decisionIn: LocationMarkersPolicy.Decision? = null,
        commaIn: CommaLocationStore.Record? = null,
        nowIn: Long? = null
    ) {
        val now = nowIn ?: System.currentTimeMillis()
        val comma = commaIn ?: CommaLocationStore.last
        val decision = decisionIn ?: LocationMarkersPolicy.decide(
            NavStateManager.lastPhoneLocation, comma, now,
            NavStateManager.deviceState, NavStateManager.isConnected,
            commaConnectLive = NavStateManager.commaConnectLive)
        val key = LocationMarkersPolicy.journalKey(decision)
        if (key != lastMarkerJournal) {
            lastMarkerJournal = key
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                LocationMarkersPolicy.journalLine("phone", decision,
                    comma?.let { CommaLocationStore.ageLabel(it.atMs, now) },
                    BleBridgeClient.isSharedClientConnected()))
        }
        val showCar = comma != null && decision.carMarkerVisible
        if (!showCar) {
            commaCarMarker?.let { try { map.removeMarker(it) } catch (_: Exception) {} }
            commaCarMarker = null
            return
        }
        val pos = LatLng(comma!!.gps.latitude, comma.gps.longitude)
        val ccLive = NavStateManager.commaConnectLive
        val stale = !ccLive && (CommaLocationStore.freshness(comma.atMs, now) !=
            CommaLocationStore.Freshness.FRESH ||
            !BleBridgeClient.isSharedClientConnected())
        val title = if (ccLive) "🚗 Comma (car) · Comma Connect"
            else "🚗 Comma (car) · Parked · " +
                CommaLocationStore.ageLabel(comma.atMs, now)
        fun carIcon(): Icon? {
            val cached = if (stale) commaCarIconStale else commaCarIcon
            if (cached != null) return cached
            return try {
                val bmp = android.graphics.Bitmap.createBitmap(96, 96,
                    android.graphics.Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(bmp)
                val paint = android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG)
                paint.textSize = 72f
                paint.textAlign = android.graphics.Paint.Align.CENTER
                if (stale) paint.alpha = 140
                val fm = paint.fontMetrics
                canvas.drawText("🚗", 48f, 48f - (fm.ascent + fm.descent) / 2f, paint)
                IconFactory.getInstance(this).fromBitmap(bmp).also {
                    if (stale) commaCarIconStale = it else commaCarIcon = it
                }
            } catch (_: Exception) { null }
        }
        val marker = commaCarMarker
        if (marker != null) {
            marker.position = pos; marker.title = title
            if (lastCommaCarStale != stale) {
                lastCommaCarStale = stale
                carIcon()?.let { marker.icon = it }
            }
        } else {
            lastCommaCarStale = stale
            val opt = MarkerOptions().position(pos).title(title)
            carIcon()?.let { opt.icon(it) }
            commaCarMarker = map.addMarker(opt)
        }
    }

    private fun updateMapPosition(gps: GpsPosition, animate: Boolean) {
        val map = mapLibreMap ?: return
        val display = smoothLocation.onFix(
            gps.latitude, gps.longitude, gps.bearing,
            if (gps.speed > 0.0) gps.speed else NavStateManager.speedMs,
            nowMs = System.currentTimeMillis()
        )
        val pos = LatLng(display.latitude, display.longitude)

        val arrowBearing = if (isNorthUp) display.bearingDeg.toFloat() else 0f
        // C5: quantize the chevron rotation to 5° steps and cache the rendered
        // bitmaps per step — a new bitmap is drawn only when the quantized
        // heading actually changes.
        val quantizedBearingDeg = ((arrowBearing % 360f) / 5f).roundToInt() % 72 * 5
        if (vehicleMarker == null || quantizedBearingDeg != lastRenderedBearingDeg) {
            lastRenderedBearingDeg = quantizedBearingDeg
            try {
                val bmp = chevronBitmapCache.getOrPut(quantizedBearingDeg) {
                    VehicleChevron(this).createBitmap(quantizedBearingDeg.toFloat())
                }
                val icon = IconFactory.getInstance(this).fromBitmap(bmp)
                vehicleIcon = icon
                vehicleMarker?.icon = icon
            } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        }

        // Apart from the car, the blue arrow is the PHONE (review
        // r1): comma telemetry must not drag it onto the car.
        val commaRecord = CommaLocationStore.last
        val markerNow = System.currentTimeMillis()
        val phoneLoc = NavStateManager.lastPhoneLocation
        val markerDecision = LocationMarkersPolicy.decide(
            phoneLoc, commaRecord, markerNow,
            NavStateManager.deviceState, NavStateManager.isConnected,
            commaConnectLive = NavStateManager.commaConnectLive)
        val markerPos = if (markerDecision.mode ==
                LocationMarkersPolicy.Mode.ARROW_PLUS_CAR && phoneLoc != null)
            LatLng(phoneLoc.latitude, phoneLoc.longitude) else pos
        val gpsIsStoredCar = commaRecord?.let {
            LocationMarkersPolicy.distanceM(gps, it.gps) <=
                LocationMarkersPolicy.NEAR_M
        } == true
        if ((markerDecision.mode == LocationMarkersPolicy.Mode.CAR_ONLY && gpsIsStoredCar) ||
            markerDecision.mode == LocationMarkersPolicy.Mode.NONE) {
            vehicleMarker?.let { try { map.removeMarker(it) } catch (_: Exception) {} }
            vehicleMarker = null
        } else {
            val markerOpt = MarkerOptions().position(markerPos).title("ParamAuto")
                .snippet("${markerPos.latitude}, ${markerPos.longitude}")
            vehicleIcon?.let { markerOpt.icon(it) }
            vehicleMarker?.let {
                it.position = markerPos
                it.snippet = "${markerPos.latitude}, ${markerPos.longitude}"
            } ?: run { vehicleMarker = map.addMarker(markerOpt) }
        }
        syncCommaCarMarker(map, markerDecision, commaRecord, markerNow)

        // Auto re-center is the 10 s AutoRecenterPolicy timer
        // (Param, 2026-12-14); no legacy 5 s snap-back.

        if (!isUserTracking || isRoutesOverviewActive) return

        val bearing = if (isNorthUp) 0.0 else display.bearingDeg
        val tilt = MapDisplayOptions.phoneTilt(isNorthUp)
        // Apart from car: camera follows the phone arrow, not car.
        val cameraTarget = if (markerDecision.mode ==
                LocationMarkersPolicy.Mode.ARROW_PLUS_CAR) markerPos else pos
        val cameraPos = CameraPosition.Builder().target(cameraTarget).zoom(currentZoom).bearing(bearing).tilt(tilt).build()
        if (animate) {
            // C5: at most one camera animation per second. Updates arriving
            // sooner skip the animation; the next allowed one catches up to
            // the then-current position.
            val now = System.currentTimeMillis()
            if (now - lastCameraAnimMs >= 1000L) {
                lastCameraAnimMs = now
                map.animateCamera(CameraUpdateFactory.newCameraPosition(cameraPos), 500)
            }
        } else {
            map.cameraPosition = cameraPos
        }
    }

    private fun openExternalMap() {
        // I-18/I-16: never open an external map at an invented
        // place; with no destination and no fix there is nothing
        // honest to show.
        val g = activeDestination?.let { GpsPosition(it.latitude, it.longitude) } ?: currentGps
        if (g == null) {
            Toast.makeText(this, "No destination or GPS position yet", Toast.LENGTH_SHORT).show()
            return
        }
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:${g.latitude},${g.longitude}?q=${g.latitude},${g.longitude}(Destination)"))) }
        catch (e: Exception) {
            Log.w("MainActivity", "No map application available: ${e.message}")
            Toast.makeText(this, "No map application available", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyCurrentTheme() {
        val isNight = ThemeManager.isNightMode(this)
        mapStyleFallbackAttempted = false
        lastAppliedStyleKey = currentStyleKey()
        isRealMapStyleLoaded = true
        // Style reapplied: chevron bitmaps belong to the previous
        // style. Route-draw state is invalidated inside the setStyle
        // callback below, NOT here: navStateListener may draw on the
        // outgoing style while the new one loads, and resetting here
        // would let that draw mark routes as drawn on the new style.
        chevronBitmapCache.clear(); lastRenderedBearingDeg = -1
        val styleJson = ThemeManager.getMapStyleJson(this)
        Log.i("ParamAutoMap", "applyCurrentTheme: styleKey=$lastAppliedStyleKey, styleJsonLen=${styleJson.length}")
        val styleBuilder = Style.Builder().fromJson(styleJson)
        mapLibreMap?.setStyle(styleBuilder) { loadedStyle ->
            Log.i("ParamAutoMap", "applyCurrentTheme: mapLibreMap.setStyle SUCCESS (isFullyLoaded=${loadedStyle.isFullyLoaded})")
            // I-18/I-16: no invented Phoenix fix (hasFix=true!);
            // center on GPS, else the destination, else leave the
            // map where it is until a real position arrives.
            val initialGps = currentGps
                ?: activeDestination?.let { GpsPosition(it.latitude, it.longitude) }
            initialGps?.let { updateMapPosition(it, animate = false) }
            lastDrawnRoutes = null; lastDrawnSelectedRouteId = -1
            lastDrawnFeatureKey = null
            activeDestination?.let { dest -> updateDestinationMarker(dest) }
            // commaSyncRouteId not passed: drawRoutesOnMap already
            // infers the magenta comma route from routeSyncOutOfSync.
            drawRoutesOnMap(activeRoutes, selectedRouteId)
        }
        hud.applyTheme(isNight)
        topBar.applyTheme(isNight)
        turnBanner.applyTheme(isNight)
        tripInfoBar.applyTheme(isNight)
        arrivalCard.applyTheme(isNight)
        driveSummaryCard.applyTheme(isNight)
        lastDriveCard.applyTheme(isNight)
        updateMapPickBannerTheme(isNight)
    }

    private fun updateMapPickBannerTheme(isNight: Boolean) {
        if (!::mapPickBanner.isInitialized) return
        val bg = if (isNight) HudOverlay.COLOR_SURFACE_DARK else Color.WHITE
        val border = if (isNight) HudOverlay.COLOR_BORDER_DARK else HudOverlay.COLOR_BORDER_LIGHT
        val textCol = if (isNight) 0xFFE3E3E3.toInt() else HudOverlay.COLOR_TEXT_PRIMARY_LIGHT
        val subCol = if (isNight) HudOverlay.COLOR_TEXT_MUTED else HudOverlay.COLOR_TEXT_MUTED_LIGHT
        mapPickBanner.background = HudOverlay.makeCardBg(this, bg, 20, border, 1)
        mapPickInstructionTv.setTextColor(textCol)
        mapPickAddressTv.setTextColor(subCol)
    }

    private fun createMapPickBanner(): LinearLayout {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()

        mapPickBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = HudOverlay.makeCardBg(this@MainActivity, HudOverlay.COLOR_SURFACE_DARK, 20, HudOverlay.COLOR_BORDER_DARK, 1)
            elevation = 12f * density
            setPadding(dp(18), dp(14), dp(18), dp(14))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = android.view.Gravity.TOP
                setMargins(dp(12), dp(42), dp(12), 0)
            }

            // Header Row: Title + Cancel button
            val headerRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }

            mapPickInstructionTv = TextView(this@MainActivity).apply {
                text = "Choose on map"
                textSize = 16f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f)
            }
            headerRow.addView(mapPickInstructionTv)

            mapPickCancelBtn = TextView(this@MainActivity).apply {
                text = "Cancel"
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(HudOverlay.COLOR_TEXT_MUTED)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener { exitMapPickMode() }
            }
            headerRow.addView(mapPickCancelBtn)
            addView(headerRow)

            // Address Subtitle
            mapPickAddressTv = TextView(this@MainActivity).apply {
                text = "Tap the map to place pin"
                textSize = 13f
                setTextColor(HudOverlay.COLOR_TEXT_MUTED)
                setPadding(0, dp(4), 0, dp(10))
            }
            addView(mapPickAddressTv)

            // Confirm Button
            mapPickConfirmBtn = TextView(this@MainActivity).apply {
                text = "Save"
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = android.view.Gravity.CENTER
                setPadding(dp(16), dp(10), dp(16), dp(10))
                background = HudOverlay.makeCardBg(this@MainActivity, 0xFF1A73E8.toInt(), 20)
                visibility = View.GONE
                setOnClickListener {
                    val dest = pendingPickedDest ?: return@setOnClickListener
                    val mode = currentMapPickMode ?: return@setOnClickListener
                    // Addendum 158: Home/Work are comma favorites
                    // labeled "home"/"work" — the pick is saved ON
                    // the comma. Addendum 163: with no comma to save
                    // to, the pick is recorded on the phone as a
                    // labeled favorite and syncs when it connects.
                    val label = if (mode == MapPickMode.HOME) {
                        CommaPlaces.LABEL_HOME
                    } else {
                        CommaPlaces.LABEL_WORK
                    }
                    val modeName = if (mode == MapPickMode.HOME) "Home" else "Work"
                    val baseUrl = commaPlacesBaseUrl()
                    if (baseUrl == null) {
                        PendingPlaces.recordOp(
                            this@MainActivity, PendingPlaces.saveOp(dest, label)
                        )
                        Toast.makeText(
                            this@MainActivity,
                            "Saved on phone — will sync to the comma when it connects",
                            Toast.LENGTH_LONG
                        ).show()
                        exitMapPickMode()
                        topBar.refreshSuggestions()
                        topBar.showInitialSuggestions()
                        NavStateManager.notifyChanged()
                        return@setOnClickListener
                    }
                    Thread {
                        val ok = navManager.favoriteCommaPlaceSg(baseUrl, dest, label)
                        runOnUiThread {
                            if (ok) {
                                Toast.makeText(
                                    this@MainActivity, "$modeName saved", Toast.LENGTH_SHORT
                                ).show()
                                exitMapPickMode()
                                topBar.refreshSuggestions()
                                topBar.showInitialSuggestions()
                                NavStateManager.notifyChanged()
                            } else if (PendingPlaces.shouldQueue(NavigationManager.lastSendCode)) {
                                // The comma never answered: keep the
                                // pick on the phone and sync it later.
                                PendingPlaces.recordOp(
                                    this@MainActivity, PendingPlaces.saveOp(dest, label)
                                )
                                Toast.makeText(
                                    this@MainActivity,
                                    "Saved on phone — will sync to the comma when it connects",
                                    Toast.LENGTH_LONG
                                ).show()
                                exitMapPickMode()
                                topBar.refreshSuggestions()
                                topBar.showInitialSuggestions()
                                NavStateManager.notifyChanged()
                            } else {
                                Toast.makeText(
                                    this@MainActivity,
                                    NavigationManager.lastSendError
                                        ?: "The comma did not save $modeName",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }.start()
                }
            }
            addView(mapPickConfirmBtn)
        }
        return mapPickBanner
    }

    private fun startMapPickMode(mode: MapPickMode) {
        currentMapPickMode = mode
        pendingPickedDest = null
        mapPickMarker?.let { mapLibreMap?.removeMarker(it) }
        mapPickMarker = null
        topBar.setVisible(false)
        val modeName = if (mode == MapPickMode.HOME) "Home" else "Work"
        mapPickInstructionTv.text = "Set $modeName location"
        mapPickAddressTv.text = "Tap on the map to place a pin"
        mapPickConfirmBtn.visibility = View.GONE
        mapPickBanner.visibility = View.VISIBLE
    }

    private fun exitMapPickMode() {
        currentMapPickMode = null
        pendingPickedDest = null
        mapPickMarker?.let { mapLibreMap?.removeMarker(it) }
        mapPickMarker = null
        mapPickBanner.visibility = View.GONE
        topBar.setVisible(true)
        if (!isUserTracking && !isRoutesOverviewActive) {
            lastGestureBreakMs = android.os.SystemClock.elapsedRealtime()
            scheduleAutoRecenter()
        }
    }

    private fun handleMapLocationPicked(tapLatLng: LatLng, pickMode: MapPickMode) {
        val map = mapLibreMap ?: return
        mapPickMarker?.let { map.removeMarker(it) }

        val icon = destinationIcon ?: vehicleIcon
        val title = if (pickMode == MapPickMode.HOME) "Home" else "Office"
        val markerOpt = MarkerOptions().position(tapLatLng).title(title)
        if (icon != null) markerOpt.icon(icon)
        mapPickMarker = map.addMarker(markerOpt)

        map.animateCamera(CameraUpdateFactory.newLatLng(tapLatLng), 400)

        mapPickAddressTv.text = "Resolving address..."
        mapPickConfirmBtn.visibility = View.GONE

        Thread {
            val resolvedAddress = reverseGeocode(tapLatLng)
            runOnUiThread {
                if (currentMapPickMode == pickMode) {
                    val dest = NavDestination(
                        name = title,
                        placeName = resolvedAddress,
                        latitude = tapLatLng.latitude,
                        longitude = tapLatLng.longitude
                    )
                    pendingPickedDest = dest
                    mapPickAddressTv.text = resolvedAddress
                    mapPickConfirmBtn.text = "Save $title"
                    mapPickConfirmBtn.visibility = View.VISIBLE
                }
            }
        }.start()
    }

    private fun reverseGeocode(latLng: LatLng): String {
        try {
            if (android.location.Geocoder.isPresent()) {
                val geocoder = android.location.Geocoder(this, java.util.Locale.getDefault())
                @Suppress("DEPRECATION")
                val list = geocoder.getFromLocation(latLng.latitude, latLng.longitude, 1)
                if (!list.isNullOrEmpty()) {
                    val addr = list[0]
                    val line = addr.getAddressLine(0)
                    if (!line.isNullOrBlank()) return line
                    val parts = listOfNotNull(addr.featureName, addr.thoroughfare, addr.locality, addr.adminArea)
                    if (parts.isNotEmpty()) return parts.joinToString(", ")
                }
            }
        } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }

        try {
            val url = java.net.URL("https://photon.komoot.io/reverse?lat=${latLng.latitude}&lon=${latLng.longitude}")
            val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 3000
                setRequestProperty("User-Agent", "ParamAuto/1.0")
            }
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val json = org.json.JSONObject(body)
                val features = json.optJSONArray("features")
                if (features != null && features.length() > 0) {
                    val props = features.getJSONObject(0).optJSONObject("properties")
                    if (props != null) {
                        val name = props.optString("name", "")
                        val street = props.optString("street", "")
                        val city = props.optString("city", "")
                        val state = props.optString("state", "")
                        val parts = listOf(name, street, city, state).filter { it.isNotBlank() }.distinct()
                        if (parts.isNotEmpty()) return parts.joinToString(", ")
                    }
                }
            }
        } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }

        return "%.5f, %.5f".format(java.util.Locale.US, latLng.latitude, latLng.longitude)
    }

    /**
     * Base URL for the comma's saved-place actions (Addendum 158), or
     * null when no SG comma is connected. Saved places live on the
     * comma; on null the callers record the change in the
     * [PendingPlaces] outbox instead (Addendum 163) and it syncs when
     * a comma connects.
     */
    private fun commaPlacesBaseUrl(): String? {
        if (!NavStateManager.isSgGalaxy) return null
        val target = client?.getEffectiveNavigationEndpoint()
        return if (target.isNullOrBlank()) null else SgGalaxyClient.baseUrlFor(target)
    }

    private fun promptStarDestination(dest: NavDestination) {
        // Addendum 158: "starred" = saved as a favorite ON THE COMMA.
        val existingFavorite = CommaPlaces.favoriteFor(NavStateManager.commaFavorites, dest)
        val isAlreadyStarred = existingFavorite != null
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()

        // Addendum 133: an M3 sheet (M3Sheet), like the Settings screens.
        val (dialog, sheetBody, pal) = M3Sheet.create(
            this,
            if (isAlreadyStarred) "Edit saved place" else "Save place",
            dest.placeName.ifEmpty {
                "%.4f, %.4f".format(dest.latitude, dest.longitude)
            }
        )
        val input = android.widget.EditText(this).apply {
            setText(dest.name)
            selectAll()
            setTextColor(pal.textPrimary)
            setHintTextColor(pal.textSecondary)
            hint = "Enter name (e.g. Gym, Mom's House)"
            textSize = 14f
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = HudOverlay.makeCardBg(
                this@MainActivity, pal.inputBg, 8, pal.border, 1
            )
        }
        sheetBody.addView(input)
        val buttons = mutableListOf<TextView>()
        if (isAlreadyStarred && existingFavorite != null) {
            buttons += M3Sheet.dangerButton(this, pal, "Remove") {
                performRemoveFavorite(existingFavorite) { dialog.dismiss() }
            }
        }
        buttons += M3Sheet.tonalButton(this, pal, "Cancel") { dialog.dismiss() }
        buttons += M3Sheet.primaryButton(this, pal, "Save") {
            val name = input.text.toString().trim().ifEmpty { dest.name }
            performSaveFavorite(dest.copy(name = name), name) { dialog.dismiss() }
        }
        sheetBody.addView(M3Sheet.buttonRow(this, *buttons.toTypedArray()))
        DialogRegistry.show(dialog)
    }

    /**
     * Addendum 178: the favorite-save itself, shared by the Save
     * sheet (dropped pin) and the one-tap star bookmark.
     * [dismiss] closes the caller's sheet at the same points the
     * sheet's own handler used to; the star toggle passes a no-op.
     */
    private fun performSaveFavorite(
        savedDest: NavDestination,
        name: String,
        dismiss: () -> Unit
    ) {
        val key = starKey(savedDest)
        if (!starOpsInFlight.add(key)) return
        val baseUrl = commaPlacesBaseUrl()
        if (baseUrl == null) {
            // Addendum 163: no comma — save on the phone and sync
            // when it connects. A coordinate-less comma suggestion
            // can only be saved BY the comma (it resolves the
            // place itself), so that one keeps the honest error.
            if (!savedDest.hasCoordinates) {
                Toast.makeText(
                    this, "Connect to the comma to save places — they live on the comma",
                    Toast.LENGTH_LONG
                ).show()
                starOpsInFlight.remove(key)
                return
            }
            PendingPlaces.recordOp(this, PendingPlaces.saveOp(savedDest, null))
            dismiss()
            Toast.makeText(
                this,
                "Saved on phone — will sync to the comma when it connects",
                Toast.LENGTH_LONG
            ).show()
            topBar.refreshSuggestions()
            NavStateManager.notifyChanged()
            starOpsInFlight.remove(key)
            return
        }
        dismiss()
        Thread {
            val ok = navManager.favoriteCommaPlaceSg(baseUrl, savedDest)
            // Capture the send outcome on THIS thread (agy,
            // 2026-12-05): the statics can be overwritten by any
            // other NavigationManager call before the UI runnable
            // runs, which would corrupt the toast / queue decision.
            val sendCode = NavigationManager.lastSendCode
            val sendError = NavigationManager.lastSendError
            runOnUiThread {
                if (ok) {
                    Toast.makeText(this, "Saved \"$name\"", Toast.LENGTH_SHORT).show()
                    topBar.refreshSuggestions()
                } else if (savedDest.hasCoordinates &&
                    PendingPlaces.shouldQueue(sendCode)
                ) {
                    // The comma never answered: keep the save on
                    // the phone and sync it when it connects.
                    PendingPlaces.recordOp(
                        this@MainActivity, PendingPlaces.saveOp(savedDest, null)
                    )
                    Toast.makeText(
                        this@MainActivity,
                        "Saved on phone — will sync to the comma when it connects",
                        Toast.LENGTH_LONG
                    ).show()
                    topBar.refreshSuggestions()
                    NavStateManager.notifyChanged()
                } else {
                    Toast.makeText(
                        this,
                        sendError ?: "The comma did not save it",
                        Toast.LENGTH_LONG
                    ).show()
                }
                starOpsInFlight.remove(key)
            }
        }.start()
    }

    /**
     * Addendum 178: the favorite-removal itself, shared by the
     * Edit sheet's Remove button and the star toggle's confirmed
     * removal. [dismiss] closes the caller's sheet at the same
     * points the sheet's own handler used to.
     */
    private fun performRemoveFavorite(
        existingFavorite: NavDestination,
        dismiss: () -> Unit
    ) {
        val key = starKey(existingFavorite)
        if (!starOpsInFlight.add(key)) return
        val baseUrl = commaPlacesBaseUrl()
        if (baseUrl == null) {
            // Addendum 163: no comma — record the removal on
            // the phone; it syncs when the comma connects.
            val op = PendingPlaces.removeOp(existingFavorite)
            if (op == null) {
                Toast.makeText(
                    this, "Connect to the comma to manage saved places",
                    Toast.LENGTH_LONG
                ).show()
                starOpsInFlight.remove(key)
                return
            }
            PendingPlaces.recordOp(this, op)
            dismiss()
            Toast.makeText(
                this,
                "Removed on phone — will sync to the comma when it connects",
                Toast.LENGTH_LONG
            ).show()
            topBar.refreshSuggestions()
            NavStateManager.notifyChanged()
            starOpsInFlight.remove(key)
            return
        }
        dismiss()
        Thread {
            val ok = navManager.removeCommaFavoriteSg(baseUrl, existingFavorite)
            // Captured on this thread — see performSaveFavorite.
            val sendCode = NavigationManager.lastSendCode
            val sendError = NavigationManager.lastSendError
            runOnUiThread {
                if (ok) {
                    Toast.makeText(
                        this, "Removed from saved places", Toast.LENGTH_SHORT
                    ).show()
                    topBar.refreshSuggestions()
                } else {
                    val op = PendingPlaces.removeOp(existingFavorite)
                    if (op != null &&
                        PendingPlaces.shouldQueue(sendCode)
                    ) {
                        // The comma never answered: keep the
                        // removal on the phone and sync it.
                        PendingPlaces.recordOp(this@MainActivity, op)
                        Toast.makeText(
                            this@MainActivity,
                            "Removed on phone — will sync to the comma when it connects",
                            Toast.LENGTH_LONG
                        ).show()
                        topBar.refreshSuggestions()
                        NavStateManager.notifyChanged()
                    } else {
                        Toast.makeText(
                            this,
                            sendError ?: "The comma did not remove it",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                starOpsInFlight.remove(key)
            }
        }.start()
    }

    /**
     * Addendum 178 (Param, 2026-12-05): the search rows carry ONE
     * star. Outline (not bookmarked) → tapping bookmarks the place
     * immediately, under its current name. Filled yellow
     * (bookmarked) → tapping asks first, then removes the
     * bookmark. The name-edit sheet (promptStarDestination)
     * remains for the dropped pin's "★ Add favorite" button.
     */
    private fun toggleStarDestination(dest: NavDestination) {
        val existingFavorite =
            CommaPlaces.favoriteFor(NavStateManager.commaFavorites, dest)
        if (existingFavorite == null) {
            performSaveFavorite(dest, dest.name) {}
            return
        }
        val (dialog, sheetBody, pal) = M3Sheet.create(
            this,
            "Remove bookmark?",
            existingFavorite.placeName.ifEmpty {
                "%.4f, %.4f".format(
                    existingFavorite.latitude, existingFavorite.longitude
                )
            }
        )
        val label = TextView(this).apply {
            text = "Remove \"${existingFavorite.name}\" from saved places?"
            setTextColor(pal.textPrimary)
            textSize = 14f
        }
        sheetBody.addView(label)
        sheetBody.addView(
            M3Sheet.buttonRow(
                this,
                M3Sheet.tonalButton(this, pal, "Cancel") { dialog.dismiss() },
                M3Sheet.dangerButton(this, pal, "Remove") {
                    performRemoveFavorite(existingFavorite) { dialog.dismiss() }
                }
            )
        )
        DialogRegistry.show(dialog)
    }

    /**
     * Addendum 180 (Param, 2026-12-05): when the sync parks a
     * place-name conflict — the comma and the phone hold the same
     * location under different names — ask which name both should
     * use. Shown once per conflict per session.
     */
    private fun maybeShowPlaceNameConflict() {
        if (NavStateManager.phoneLockoutActive()) return
        // agy round-6 F1: the in-flight guard covers the WHOLE
        // function — the dismiss-listener re-check runs after the
        // sheet flag has cleared, and it must not open a fresh
        // sheet over a rename POST that is still in flight. Both
        // POST completion paths re-evaluate after clearing it.
        if (placeConflictResolveInFlight) return
        val conflict = NavStateManager.pendingPlaceConflict
        if (placeConflictSheetShowing) {
            // agy round-3 F1: reconcile the OPEN sheet with the
            // parked conflict's current state before anything
            // else. While a rename POST is in flight the sheet is
            // left exactly as it is.
            when {
                conflict == null -> {
                    // Resolved or orphaned away underneath the
                    // sheet: close it without suppressing.
                    closePlaceConflictSheetProgrammatically()
                    return
                }
                conflict != placeConflictShown -> {
                    // Refreshed data: close and fall through to
                    // re-open on the fresh conflict (the
                    // suppression check below still applies). If a
                    // user dismissal is already queued, let it
                    // finish instead — the next state change
                    // re-opens on the fresh data.
                    if (!closePlaceConflictSheetProgrammatically()) return
                }
                else -> return
            }
        }
        if (conflict == null) return
        if (isFinishing || isDestroyed) return
        val key = conflictPromptKey(conflict)
        if (key == lastConflictPromptKey) return
        val (dialog, sheetBody, pal) = M3Sheet.create(
            this,
            "Same place, two names",
            conflict.address.ifEmpty {
                "%.4f, %.4f".format(conflict.latitude, conflict.longitude)
            }
        )
        val body = TextView(this).apply {
            text = "This place is saved on the comma as " +
                "\"${conflict.commaName}\" and on this phone as " +
                "\"${conflict.phoneName}\". Which name should both use?"
            setTextColor(pal.textPrimary)
            textSize = 14f
        }
        sheetBody.addView(body)
        // agy F1: suppression is recorded ONLY when the sheet goes
        // away with no choice made. A completed choice clears the
        // conflict (nothing left to suppress), and a failed
        // "Use phone name" leaves the conflict parked AND the
        // prompt eligible to return — the pre-fix build marked
        // the placeId at show time, so one failed rename stranded
        // the op queue behind a prompt that could never reappear.
        var chosen = false
        placeConflictSheetShowing = true
        placeConflictDialog = dialog
        placeConflictShown = conflict
        dialog.setOnDismissListener {
            // Identity-guarded (agy round-4 F1): only the CURRENT
            // dialog's dismissal owns the activity fields — a
            // late callback from a replaced dialog changes
            // nothing.
            if (placeConflictDialog === dialog) {
                placeConflictSheetShowing = false
                placeConflictDialog = null
                placeConflictShown = null
                if (!chosen) lastConflictPromptKey = key
                // agy round-5 F1: a refreshed conflict that
                // arrived while this dismissal was queued was
                // skipped by the refresh branch (a dismissal in
                // flight owns teardown) — re-check now that the
                // teardown is done, or it may never be shown.
                maybeShowPlaceNameConflict()
            }
        }
        sheetBody.addView(
            M3Sheet.buttonRow(
                this,
                M3Sheet.tonalButton(this, pal, "Use comma name") {
                    if (!chosen && !placeConflictResolveInFlight) {
                        // The comma's name wins: the phone's parked
                        // save is dropped atomically with the
                        // conflict (agy F2). A Home/Work label the
                        // phone save carried is NOT dropped with it
                        // (agy F5) — but the replay is validated
                        // against the CURRENT snapshot first (agy
                        // round-2 F1): the parked conflict can be
                        // stale, the label may since have moved to
                        // another favorite on the comma (never steal
                        // it back), and the parked comma id may be
                        // missing (refresh it by location, or fall
                        // back to a re-save the sync turns into the
                        // label replay).
                        chosen = true
                        PendingPlaces.resolveConflict(this, conflict.placeId)
                        val label = conflict.label
                        if (label != null) {
                            val place = NavDestination(
                                name = conflict.commaName,
                                placeName = conflict.address,
                                latitude = conflict.latitude,
                                longitude = conflict.longitude,
                                source = "comma",
                                commaId = conflict.commaId
                            )
                            val snapshot = NavStateManager.commaSnapshotFavorites
                            val entry = snapshot.firstOrNull {
                                CommaPlaces.sameLocation(it, place)
                            }
                            val heldElsewhere = snapshot.any {
                                it.commaLabel == label &&
                                    !CommaPlaces.sameLocation(it, place)
                            }
                            if (!heldElsewhere) {
                                val targetId = entry?.commaId ?: conflict.commaId
                                if (targetId != null &&
                                    label != entry?.commaLabel
                                ) {
                                    PendingPlaces.labelOp(
                                        place.copy(commaId = targetId), label
                                    )?.let { PendingPlaces.recordOp(this, it) }
                                } else if (targetId == null && entry != null &&
                                    label != entry.commaLabel
                                ) {
                                    // No comma id to label against:
                                    // re-save the CURRENT entry (agy
                                    // round-3 F2 — building it from
                                    // the parked conflict could
                                    // re-create a deleted favorite
                                    // or park a bogus new conflict
                                    // under the comma's old name);
                                    // the sync's location match
                                    // turns it into the label replay.
                                    PendingPlaces.recordOp(
                                        this, PendingPlaces.saveOp(entry, label)
                                    )
                                }
                            }
                        }
                        dialog.dismiss()
                        Toast.makeText(
                            this, "Kept \"${conflict.commaName}\"",
                            Toast.LENGTH_SHORT
                        ).show()
                        topBar.refreshSuggestions()
                        NavStateManager.notifyChanged()
                    }
                },
                M3Sheet.primaryButton(this, pal, "Use phone name") {
                    // agy round-3 F3: a same-frame double dispatch
                    // must not start a rename after the other
                    // button already resolved the conflict.
                    if (!chosen) {
                        resolvePlaceNameConflictWithPhoneName(conflict) {
                            chosen = true
                            // agy round-2 F2: the activity can be
                            // gone by the time the rename POST lands.
                            if (!isFinishing && !isDestroyed) dialog.dismiss()
                        }
                    }
                }
            )
        )
        DialogRegistry.show(dialog)
    }

    /**
     * Addendum 180: the phone's name wins — post it to the comma
     * as a favorite at the same coordinates (the same request a
     * rename in the Edit sheet sends), then drop the parked save
     * and clear the conflict. The sheet stays open until the post
     * lands (agy F1): on any failure the op and the conflict stay
     * parked and the user can retry or back out. A Home/Work
     * label from either side rides the rename (agy F5) — the
     * phone's label when it set one, else the comma entry's.
     */
    private fun resolvePlaceNameConflictWithPhoneName(
        conflict: PendingPlaces.NameConflict,
        dismiss: () -> Unit
    ) {
        // agy round-2 F2: one rename at a time — a second tap
        // while the POST is in flight must not launch a twin.
        if (placeConflictResolveInFlight) return
        val baseUrl = commaPlacesBaseUrl()
        if (baseUrl == null) {
            Toast.makeText(
                this, "Connect to the comma to finish choosing",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        placeConflictResolveInFlight = true
        val effectiveLabel = conflict.label ?: conflict.commaLabel
        val renamed = NavDestination(
            name = conflict.phoneName,
            placeName = conflict.address,
            latitude = conflict.latitude,
            longitude = conflict.longitude,
            source = "comma",
            commaId = conflict.commaId,
            commaLabel = effectiveLabel
        )
        Thread {
            // agy F9a: capture the send error HERE, on the worker
            // thread — reading the shared statics later on the UI
            // thread can pick up a newer send's result. agy
            // round-3 F3: try/finally — an exception in the POST
            // must never strand the in-flight flag and lock the
            // chooser's buttons for the activity's lifetime.
            var ok = false
            var sendError: String? = null
            try {
                ok = navManager.favoriteCommaPlaceSg(
                    baseUrl, renamed, effectiveLabel
                )
                sendError = NavigationManager.lastSendError
            } catch (t: Throwable) {
                sendError = t.message
            } finally {
                runOnUiThread {
                    placeConflictResolveInFlight = false
                    if (ok) {
                        PendingPlaces.resolveConflict(this, conflict.placeId)
                        dismiss()
                        Toast.makeText(
                            this, "Kept \"${conflict.phoneName}\"",
                            Toast.LENGTH_SHORT
                        ).show()
                        topBar.refreshSuggestions()
                        NavStateManager.notifyChanged()
                    } else {
                        Toast.makeText(
                            this,
                            sendError ?: "The comma did not rename it",
                            Toast.LENGTH_LONG
                        ).show()
                        // agy round-4 F3: conflict updates were
                        // deferred while the POST was in flight —
                        // reconcile the sheet with them now.
                        maybeShowPlaceNameConflict()
                    }
                }
            }
        }.start()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val allowed = event.keyCode in setOf(
            android.view.KeyEvent.KEYCODE_BACK,
            android.view.KeyEvent.KEYCODE_VOLUME_UP,
            android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
            android.view.KeyEvent.KEYCODE_VOLUME_MUTE,
            android.view.KeyEvent.KEYCODE_HEADSETHOOK,
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        )
        if (drivingLockoutShown && !allowed) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // VI-1: no phone interaction while driving.
        if (drivingLockoutShown) return true
        if (ev.action == MotionEvent.ACTION_DOWN) {
            if (shouldCollapseSearch() &&
                !topBar.isTouchInside(ev.rawX, ev.rawY)) {
                topBar.collapse(activeDestination)
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    // I-64: predictive back (API 33+); onBackPressed is the
    // pre-33 fallback. Registered in onCreate.
    private fun handleBack(): Boolean {
        // Locked: no in-app back actions; Back leaves activity.
        if (drivingLockoutShown) return false
        if (shouldCollapseSearch()) {
            topBar.collapse(activeDestination)
            return true
        }
        if (currentMapPickMode != null) {
            exitMapPickMode()
            return true
        }
        return false
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!handleBack()) super.onBackPressed()
    }

    /**
     * Creates the MapView into the shell's container. Runs from
     * finishStartup() — after the first frame — so app open draws
     * the canvas immediately instead of waiting on the MapView's
     * native setup (Param, 2026-11-07).
     */
    private fun createMapView(savedInstanceState: Bundle?) {
        val container = mapContainer ?: return
        if (mapView != null) return
        val mv = MapView(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            onCreate(savedInstanceState)
        }
        mapView = mv
        container.addView(mv, 0)
        // The activity is already started and resumed by the time
        // this runs: bring the MapView's lifecycle current.
        mv.onStart()
        mv.onResume()
        // Swap the cached startup frame out the moment the live
        // map has fully rendered its first frame.
        val renderListener = object : MapView.OnDidFinishRenderingMapListener {
            override fun onDidFinishRenderingMap(fully: Boolean) {
                if (!fully) return
                startupPlaceholder?.let { container.removeView(it) }
                startupPlaceholder = null
                mv.removeOnDidFinishRenderingMapListener(this)
                // Refresh the cached frame mid-session (2026-11-08
                // startup debug): onPause's snapshot races process
                // death — if the app is killed fast, its callback
                // may never fire and the next cold open has no
                // frame at all. A save a few seconds into a healthy
                // session makes a fresh frame much more likely.
                mv.postDelayed({
                    try {
                        mapLibreMap?.snapshot { bmp -> if (bmp != null) StartupMapCache.saveAsync(this@MainActivity, bmp) }
                    } catch (e: Exception) { Log.w("MainActivity", "Mid-session frame save failed: ${e.message}") }
                }, 6000)
            }
        }
        mv.addOnDidFinishRenderingMapListener(renderListener)
        // Timeout swap (2026-11-08 startup debug): "fully rendered"
        // waits for EVERY tile in the first viewport, which is
        // network-bound when the tile cache is cold (new area,
        // evicted cache, offline) — the app then sits on the frozen
        // cached photo (or an empty canvas) for seconds even though
        // the live map underneath is already usable. If the full
        // render hasn't landed in 3 s, swap anyway; tiles keep
        // streaming into the live map.
        mv.postDelayed({
            startupPlaceholder?.let { container.removeView(it) }
            startupPlaceholder = null
        }, 3000)
        mv.getMapAsync { map ->
            mapLibreMap = map
        lastAppliedStyleKey = currentStyleKey()
        isRealMapStyleLoaded = true
            val styleJson = ThemeManager.getMapStyleJson(this)
            Log.i("ParamAutoMap", "Applying initial style (len=${styleJson.length}, snippet=${styleJson.take(120)}...)")
            val initialStyle = Style.Builder().fromJson(styleJson)
            map.setStyle(initialStyle) { loadedStyle ->
                Log.i("ParamAutoMap", "map.setStyle SUCCESS: loadedStyle isReady=${loadedStyle.isFullyLoaded}")
                // I-18/I-16: no invented Phoenix fix (hasFix=true!);
                // center on GPS, else the destination, else leave the
                // map where it is until a real position arrives.
                val initialGps = currentGps
                    ?: activeDestination?.let { GpsPosition(it.latitude, it.longitude) }
                initialGps?.let { updateMapPosition(it, animate = false) }
                activeDestination?.let { dest -> updateDestinationMarker(dest); drawRoutesOnMap(activeRoutes, selectedRouteId) }
            }
            mv.addOnDidFailLoadingMapListener { errorMsg ->
                if (isDestroyed || isFinishing) return@addOnDidFailLoadingMapListener
                val safeErr = GoogleApiIdentity.sanitize(errorMsg.orEmpty()).take(300)
                Log.e("ParamAutoMap", "MapLibre addOnDidFailLoadingMapListener: errorMsg=$safeErr")
                // One fallback attempt only: reloading the same
                // failing style loops forever offline. Fall to the
                // other key-free OSM flavour; CARTO without a key
                // serves API-KEY-REQUIRED watermark tiles, not a map.
                if (mapStyleFallbackAttempted) return@addOnDidFailLoadingMapListener
                mapStyleFallbackAttempted = true
                val wasVector = lastAppliedStyleKey?.contains("OPEN_FREE_MAP") == true
                val fallbackName = if (wasVector) "OSM_RASTER" else "OPEN_FREE_MAP"
                val fallbackStyleJson = if (wasVector) {
                    ThemeManager.getOsmRasterStyleJson(ThemeManager.isNightMode(this))
                } else {
                    ThemeManager.getOpenFreeMapStyleJson(this)
                }
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "phone map style failed, fallback tile source=$fallbackName (OSM, no key): $safeErr"
                )
                chevronBitmapCache.clear(); lastRenderedBearingDeg = -1
                Log.w("ParamAutoMap", "Applying fallback style (len=${fallbackStyleJson.length})")
                val fallbackStyle = Style.Builder().fromJson(fallbackStyleJson)
                map.setStyle(fallbackStyle) {
                    Log.i("ParamAutoMap", "map.setStyle FALLBACK loaded")
                    // I-18/I-16: no invented Phoenix fix (hasFix=true!);
                    // center on GPS, else the destination, else leave the
                    // map where it is until a real position arrives.
                    val initialGps = currentGps
                        ?: activeDestination?.let { GpsPosition(it.latitude, it.longitude) }
                    initialGps?.let { updateMapPosition(it, animate = false) }
                    lastDrawnRoutes = null; lastDrawnSelectedRouteId = -1
                    lastDrawnFeatureKey = null
                    activeDestination?.let { dest -> updateDestinationMarker(dest); drawRoutesOnMap(activeRoutes, selectedRouteId) }
                }
            }
            mv.addOnDidFinishLoadingStyleListener {
                Log.i("ParamAutoMap", "MapLibre addOnDidFinishLoadingStyleListener fired!")
            }
            map.uiSettings.isAttributionEnabled = false; map.uiSettings.isLogoEnabled = false; map.uiSettings.isCompassEnabled = false
            // Pinch in/out + double-tap zoom on the phone map.
            map.uiSettings.isZoomGesturesEnabled = true
            map.uiSettings.isScrollGesturesEnabled = true
            map.setMinZoomPreference(PinchZoom.MIN_ZOOM)
            map.setMaxZoomPreference(PinchZoom.MAX_ZOOM)
            map.uiSettings.isRotateGesturesEnabled = false
            map.uiSettings.isTiltGesturesEnabled = false

            map.addOnMapClickListener { latLng ->
                handleMapClick(latLng)
            }

            map.addOnMapLongClickListener { latLng ->
                handleMapLongPress(latLng)
            }

            map.setOnMarkerClickListener { marker ->
                val altRoute = altRouteMarkersMap[marker]
                if (altRoute != null) {
                    selectRoute(altRoute, keepOverviewIfActive = isRoutesOverviewActive)
                    true
                } else {
                    false
                }
            }

            map.addOnCameraMoveListener {
                hud.updateBearing(if (!isNorthUp) map.cameraPosition.bearing else 0.0)
            }
            mv.setOnTouchListener { _, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN)
                    gestureWasMultiTouch = false
                if (event.pointerCount >= 2) gestureWasMultiTouch = true
                false
            }
            map.addOnCameraMoveStartedListener { reason ->
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE &&
                    !isRoutesOverviewActive && !gestureInProgress) {
                    gestureInProgress = true
                    gestureStartZoom = map.cameraPosition.zoom
                    gestureStartLat = map.cameraPosition.target?.latitude ?: 0.0
                    gestureStartLng = map.cameraPosition.target?.longitude ?: 0.0
                    wasTrackingAtGestureStart = isUserTracking
                    isUserTracking = false
                    // Recenter shown on idle only if it was a pan —
                    // no flicker during a pinch. Timer starts at
                    // gesture END (camera idle), never mid-drag;
                    // stamp now as fallback (monotonic).
                    lastGestureBreakMs = android.os.SystemClock.elapsedRealtime()
                    freshnessHandler.removeCallbacks(autoRecenterRunnable)
                    Log.i("ParamAutoMap", "tracking broken by gesture")
                }
            }
            map.addOnCameraIdleListener {
                if (gestureInProgress && !isUserTracking && !isRoutesOverviewActive) {
                    val cam = map.cameraPosition
                    val centreMoved = GuidanceMath.haversineM(
                        gestureStartLat, gestureStartLng,
                        cam.target?.latitude ?: gestureStartLat,
                        cam.target?.longitude ?: gestureStartLng)
                    if (wasTrackingAtGestureStart && cam.target != null &&
                        PinchZoom.isZoomOnlyGesture(gestureStartZoom, cam.zoom, centreMoved,
                            cam.target?.latitude ?: 0.0, gestureWasMultiTouch)) {
                        // Pinch zoom: adopt the new zoom and keep
                        // following — no snap-back to default and
                        // no auto re-center (zoom is deliberate).
                        currentZoom = PinchZoom.clamp(cam.zoom)
                        NavStateManager.sharedZoom = currentZoom
                        isUserTracking = true
                        hud.hideRecenter()
                        ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                            "pinch zoom (phone): zoom=%.1f".format(java.util.Locale.US, currentZoom))
                        currentGps?.let { updateMapPosition(it, animate = true) }
                    } else if (currentMapPickMode == null) {
                        // Pan: auto re-center ~10 s after gesture end.
                        currentZoom = PinchZoom.clamp(cam.zoom)
                        NavStateManager.sharedZoom = currentZoom
                        lastGestureBreakMs = android.os.SystemClock.elapsedRealtime()
                        hud.showRecenter()
                        scheduleAutoRecenter()
                    }
                }
                // Always clear: an interrupted gesture (recenter tap,
                // routes overview) must not stick gestureInProgress.
                wasTrackingAtGestureStart = false
                gestureInProgress = false
                gestureWasMultiTouch = false
            }
        }
    }

    private fun buildContentView(savedInstanceState: Bundle?): FrameLayout {
        val root = FrameLayout(this).apply { setBackgroundColor(HudOverlay.COLOR_BACKGROUND) }
        // The map canvas starts as an empty container in the
        // app's background color; finishStartup() creates the
        // MapView into it after the first frame (Param, 2026-11-07).
        val container = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        mapContainer = container
        root.addView(container)
        // Cached last frame as the canvas backdrop (Param,
        // 2026-11-07): the open paints the real map from the
        // saved frame instantly; the live MapView renders over
        // it and the placeholder is removed at its first full
        // render. First install has no frame yet — empty canvas
        // for that one launch only.
        StartupMapCache.loadBitmap(this)?.let { bmp ->
            val iv = android.widget.ImageView(this).apply {
                setImageBitmap(bmp)
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            startupPlaceholder = iv
            container.addView(iv)
        }

        hud.attachTo(root)
        fun overlayContainer() = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        // Bottom/banner/dock overlay: MAP only.
        val mapOverlay = overlayContainer()
        mapOverlayContainer = mapOverlay
        root.addView(mapOverlay)
        // Search overlay: MAP, or revealed over CAR screen.
        val searchOverlay = overlayContainer()
        searchOverlayContainer = searchOverlay
        root.addView(searchOverlay)
        // Non-map UI (v7): remove search/bottom overlay while
        // the car screen shows; restore exactly on the map.
        hud.onCarScreenChanged = { carShowing ->
            applyOverlayMode(
                ParamConnectLayout.overlayMode(
                    if (carShowing)
                        ParamConnectLayout.Screen.CAR
                        else ParamConnectLayout.Screen.MAP,
                    searchRevealed = false
                )
            )
        }
        hud.onRefreshClick = {
            // Refresh circle: wake watcher SSE/health now
            // (event-driven sync, no polling added). False =
            // no client to wake, UI says Not connected.
            val client = CommaClient.instance
            client?.wakeWatcherSpeedLimitPoller()
            client != null
        }
        hud.onWhereToClick = {
            applyOverlayMode(
                ParamConnectLayout.OverlayMode.CAR_SEARCH
            )
            topBar.focusSearch()
        }
        topBar.onSearchClosed = {
            if (overlayMode ==
                ParamConnectLayout.OverlayMode.CAR_SEARCH
            ) {
                // Already collapsing: no reentrant 2nd collapse.
                applyOverlayMode(
                    ParamConnectLayout.OverlayMode.CAR,
                    collapseSearch = false
                )
            }
        }
        topBar.onExternalQuery = {
            if (hud.isCarScreenShowing()) {
                applyOverlayMode(
                    ParamConnectLayout.OverlayMode.CAR_SEARCH
                )
            }
        }
        topBar.attachTo(searchOverlay)
        if (hud.isCarScreenShowing()) {
            applyOverlayMode(
                ParamConnectLayout.OverlayMode.CAR
            )
        }
        // Center-map Clear force offroad button (Param,
        // 2026-12-25): visible only while forced offroad.
        val clearOffroadButton = android.widget.Button(this).apply {
            text = "Clear force offroad"
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER }
            setOnClickListener {
                val endpoint = NavStateManager.commaIp
                if (!endpoint.isNullOrBlank()) {
                    Thread {
                        val outcome =
                            ForceOffroadFlow.clearForceOffroad(
                                SgGalaxyClient(
                                    SgGalaxyClient.baseUrlFor(endpoint)
                                )
                            )
                        runOnUiThread {
                            android.widget.Toast.makeText(
                                this@MainActivity, outcome.message,
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                    }.start()
                }
            }
        }
        mapOverlay.addView(clearOffroadButton)
        val clearOffroadHandler = android.os.Handler(mainLooper)
        clearOffroadHandlerRef = clearOffroadHandler
        clearOffroadHandler.post(object : Runnable {
            override fun run() {
                clearOffroadButton.visibility =
                    if (NavStateManager.forcedOffroad) View.VISIBLE
                    else View.GONE
                clearOffroadHandler.postDelayed(this, 2_000)
            }
        })
        turnBanner.attachTo(mapOverlay)
        // Addendum 127: the four bottom notification cards live in one
        // vertical dock anchored at the bottom of the screen, so cards
        // visible at the same time stack instead of overriding each
        // other. Last Drive sits lowest, directly under the bottom
        // control strip. The dock reports its laid-out height to the
        // HUD after every layout pass, and the HUD lifts the bottom
        // control clusters above the whole stack.
        val dockDensity = resources.displayMetrics.density
        fun dockDp(v: Int) = (v * dockDensity).roundToInt()
        val bottomDock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM
                setMargins(dockDp(12), 0, dockDp(12), dockDp(16))
            }
        }
        mapOverlay.addView(bottomDock)
        tripInfoBar.attachTo(bottomDock); arrivalCard.attachTo(bottomDock); driveSummaryCard.attachTo(bottomDock); turnBanner.attachEndCardTo(bottomDock); lastDriveCard.attachTo(bottomDock)
        bottomDock.viewTreeObserver.addOnGlobalLayoutListener {
            val lp = bottomDock.layoutParams as? FrameLayout.LayoutParams
            val footprint = if (bottomDock.height > 0) bottomDock.height + (lp?.bottomMargin ?: 0) else 0
            bottomDockFootprintPx = footprint
            hud.setBottomStackHeight(footprint)
            // Addendum 133: keep the dropped-pin card above the dock
            // stack — its authored 110dp margin slides under a
            // two-card stack.
            droppedPinCard?.let { card ->
                val clp = card.layoutParams as? FrameLayout.LayoutParams
                if (clp != null) {
                    val target = maxOf(dockDp(110), footprint + dockDp(8))
                    if (clp.bottomMargin != target) {
                        clp.bottomMargin = target
                        card.layoutParams = clp
                    }
                }
            }
        }
        // Addendum 129: the dock itself must clear the system
        // navigation bar — at its authored 16dp margin the lowest
        // card's bottom strip slides behind the nav-bar scrim and
        // renders dimmed (Param, 2026-11-21, on vc43). The dock's
        // bottom margin follows the inset, same rule as the HUD
        // clusters' lift; the layout listener above then reports the
        // dock's true footprint to the HUD.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(bottomDock) { v, insets ->
            val navInset = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.navigationBars()
            ).bottom
            val lp = v.layoutParams as? FrameLayout.LayoutParams
            if (lp != null) {
                val target = liftedBottomMargin(dockDp(16), navInset)
                if (lp.bottomMargin != target) {
                    lp.bottomMargin = target
                    v.layoutParams = lp
                }
            }
            insets
        }
        mapOverlay.addView(createMapPickBanner())
        // VI-1 driving-mode lockout overlay: topmost, opaque,
        // no controls. Touches are also swallowed in
        // dispatchTouchEvent so nothing underneath can act.
        val lockDensity = resources.displayMetrics.density
        fun lockDp(v: Int) = (v * lockDensity).roundToInt()
        val lockout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF101418.toInt())
            setPadding(lockDp(32), lockDp(32), lockDp(32), lockDp(32))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            visibility = View.VISIBLE // scroll wrapper gates
            isClickable = true
            isFocusable = true
        }
        lockout.addView(TextView(this).apply {
            text = AaQualityPolicy.LOCKOUT_TITLE
            textSize = 32f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
        })
        val lockReason = TextView(this).apply {
            // Default non-blank: overlay can never render
            // without a reason line, even before first tick.
            text = "REASON unknown"
            textSize = 20f
            typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.MONOSPACE,
                android.graphics.Typeface.BOLD)
            setTextColor(0xFFFFD54F.toInt())
            gravity = Gravity.CENTER
            setPadding(0, lockDp(16), 0, 0)
        }
        lockReason.accessibilityLiveRegion =
            View.ACCESSIBILITY_LIVE_REGION_POLITE
        lockout.addView(lockReason)
        drivingLockoutReasonTv = lockReason
        lockout.addView(TextView(this).apply {
            text = AaQualityPolicy.LOCKOUT_MESSAGE
            textSize = 18f
            setTextColor(0xFFD0D7DE.toInt())
            gravity = Gravity.CENTER
            setPadding(0, lockDp(16), 0, 0)
        })
        val lockDest = TextView(this).apply {
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(0, lockDp(24), 0, 0)
        }
        lockout.addView(lockDest)
        val lockDebug = TextView(this).apply {
            textSize = 14f
            typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.MONOSPACE,
                android.graphics.Typeface.BOLD)
            setTextColor(0xFFFFD54F.toInt())
            gravity = Gravity.CENTER
            setPadding(0, lockDp(28), 0, 0)
        }
        lockout.addView(lockDebug)
        drivingLockoutDestTv = lockDest
        drivingLockoutDebugTv = lockDebug
        lockDebug.importantForAccessibility =
            View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val lockScroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(0xFF101418.toInt())
            visibility = View.GONE
            addView(lockout, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        drivingLockoutScroll = lockScroll
        root.addView(lockScroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))

        val isNight = ThemeManager.isNightMode(this)
        hud.applyTheme(isNight); topBar.applyTheme(isNight); turnBanner.applyTheme(isNight); tripInfoBar.applyTheme(isNight); arrivalCard.applyTheme(isNight); driveSummaryCard.applyTheme(isNight); lastDriveCard.applyTheme(isNight)
        return root
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleSharedIntent(intent)
        handleViewIntent(intent)
        handleOpenDrivingModelsIntent(intent)
    }

    /** New-model notification tap: open Driving Models directly. */
    private fun handleOpenDrivingModelsIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(
                ModelCatalogChecker.EXTRA_OPEN_DRIVING_MODELS, false
            ) != true
        ) return
        intent.removeExtra(ModelCatalogChecker.EXTRA_OPEN_DRIVING_MODELS)
        setIntent(intent)
        // I-84: mutation surfaces require an unlocked phone, and
        // never while driving lockout is active.
        if (NavStateManager.phoneLockoutActive() || !unlockedOrToast()) return
        window.decorView.post {
            if (!isDestroyed && !isFinishing) {
                dialogs.showModelLaboratoryDialog(client)
            }
        }
    }

    /**
     * Share-to-comma (Feature 11): text shared from Maps/browser/messages
     * becomes a search or a direct destination send. The intent is consumed
     * (extras stripped, action cleared) so a rotation never re-sends it.
     */
    private fun handleSharedIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT)
            ?: intent.getStringExtra(Intent.EXTRA_SUBJECT)
        intent.removeExtra(Intent.EXTRA_TEXT)
        intent.removeExtra(Intent.EXTRA_SUBJECT)
        intent.action = null
        setIntent(intent)
        dispatchSharedTarget(SharedTextParser.parse(shared))
    }

    /**
     * Open-with-ParamAuto (2026-11-18: "accept location or trip from
     * other app"): VIEW intents — geo: URIs from other apps' location
     * actions and maps links (Google/Apple/Waze) tapped anywhere.
     * Consumed like the share intent so a rotation never re-sends.
     */
    private fun handleViewIntent(intent: Intent?) {
        // NF-6: VIEW, phone NAVIGATE and AA NAVIGATE actions.
        if (intent == null || intent.action !in setOf(
                Intent.ACTION_VIEW,
                "android.intent.action.NAVIGATE",
                "androidx.car.app.action.NAVIGATE"
            )
        ) return
        val data = intent.data ?: return
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "navigation intent received: action=${intent.action} scheme=${data.scheme}"
        )
        intent.data = null
        intent.action = null
        setIntent(intent)
        val target = if (data.scheme in setOf(
                "geo", "geo.offline", "geo.action", "google.navigation"
            )
        ) {
            SharedTextParser.parseNavigationUri(data.toString())
        } else {
            SharedTextParser.parse(data.toString())
        }
        dispatchSharedTarget(target)
    }

    // Separate fields (r4 HIGH): an external-map offer must never
    // dismiss a multi-stop or shared-destination confirmation.
    private var externalNavDialog: AlertDialog? = null
    private var externalCommaDialog: AlertDialog? = null
    private var externalCommaDialogSig: Int? = null
    private var multiStopDialog: AlertDialog? = null
    private var sharedDestinationDialog: AlertDialog? = null

    /**
     * I-02: an external destination (browsable map/geo link, shared
     * coordinates) never auto-navigates. It is shown for explicit
     * confirmation first — with a moving warning while the vehicle
     * is moving or a trip is already running — so a tapped web link
     * cannot silently reroute the comma. Search queries and link
     * expansion do not navigate by themselves (the user still picks
     * a result / confirms the resolved coordinates), so only the
     * coordinate dispatch is gated.
     */
    private fun confirmExternalDestination(dest: NavDestination) {
        val speedMs = maxOf(
            NavStateManager.speedMs,
            currentGps?.speed ?: 0.0,
            NavStateManager.currentGps?.speed ?: 0.0
        )
        val decision = ExternalNavGate.decide(
            speedMs = speedMs,
            navigating = NavStateManager.activeDestination != null &&
                !NavStateManager.navClearedByUser
        )
        val movingWarning = decision ==
            ExternalNavGate.Decision.CONFIRM_MOVING_WARNING
        sharedDestinationDialog?.dismiss()
        val message = buildString {
            if (movingWarning) {
                append("You are moving. Only confirm if it is safe to do so.\n\n")
            }
            append("Navigate to ${dest.name}?")
            if (dest.placeName.isNotBlank() && dest.placeName != dest.name) {
                append("\n${dest.placeName}")
            }
            append(
                "\n${"%.5f".format(dest.latitude)}, " +
                    "%.5f".format(dest.longitude)
            )
            if (NavStateManager.activeDestination != null) {
                append("\n\nThis replaces the current destination.")
            }
        }
        sharedDestinationDialog = AlertDialog.Builder(this)
            .setTitle("External destination")
            .setMessage(message)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Navigate") { _, _ ->
                handleDestinationSelected(dest)
            }
            .create().also { DialogRegistry.show(it) }
    }

    /** Routes one parsed share/view target to its action. */
    private fun dispatchSharedTarget(target: SharedTarget) {
        // VI-1: no phone dialogs while driving lockout is active.
        if (NavStateManager.phoneLockoutActive()) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "phone prompt deferred: driving lockout"
            )
            return
        }
        // A new shared target supersedes an armed multi-stop stop
        // still awaiting its picker (r4 HIGH).
        if (target !is SharedTarget.MultiStop) WaypointQueue.disarm()
        when (target) {
            is SharedTarget.Query -> topBar.submitExternalQuery(target.text)
            is SharedTarget.Coords -> confirmExternalDestination(
                NavDestination(
                    name = target.label ?: "Shared location",
                    placeName = target.label ?: "",
                    latitude = target.latitude,
                    longitude = target.longitude,
                    source = "shared"
                )
            )
            is SharedTarget.MultiStop -> confirmMultiStop(target.stops)
            is SharedTarget.Link -> resolveLinkOnPhone(target.url)
            SharedTarget.Unreadable ->
                Toast.makeText(this, "Couldn't read a place from what was shared", Toast.LENGTH_LONG).show()
        }
    }

    /** Multi-stop Google trip: confirm, queue rest, go to first. */
    private fun confirmMultiStop(stops: List<WaypointQueue.Stop>) {
        if (stops.isEmpty()) return
        multiStopDialog?.dismiss()
        multiStopDialog = AlertDialog.Builder(this)
            .setTitle("Multi-stop trip (${stops.size} stops)")
            .setMessage(stops.mapIndexed { i, s -> "${i + 1}. ${s.name}" }
                .joinToString("\n") +
                "\n\nStops queue in order; the next starts on arrival.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Navigate") { _, _ ->
                // Arm, don't save (r4 HIGH): the remainder persists
                // only when the first stop actually starts, so
                // cancelling its search picker orphans nothing.
                WaypointQueue.armRemainder(stops.drop(1), stops.first().name)
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "multi-stop trip started: " +
                        stops.joinToString(" -> ") { it.name }
                )
                goToStop(stops.first())
            }
            .create().also { DialogRegistry.show(it) }
    }

    private fun goToStop(stop: WaypointQueue.Stop) {
        if (stop.hasCoords) {
            handleDestinationSelected(
                NavDestination(
                    name = stop.name, placeName = stop.name,
                    latitude = stop.latitude!!, longitude = stop.longitude!!,
                    source = "shared"
                )
            )
        } else {
            topBar.submitExternalQuery(stop.name)
        }
    }

    /** Arrival: advance the multi-stop queue, if any. Peek + arm
     *  (r4 HIGH): the stop stays queued until it actually starts,
     *  so cancelling its search picker loses nothing. */
    private fun advanceWaypointQueue() {
        val stops = WaypointQueue.peek(this)
        val next = stops.firstOrNull() ?: return
        val queuedNow = NavStateManager.queuedDestination
            ?: DestinationQueue.loadEntry(this)?.displayDestination()
        if (queuedNow != null &&
            !queuedNow.name.equals(next.name, ignoreCase = true)
        ) {
            // Queued-destination lock: hand the claim back so the
            // advance can retry once the queue clears.
            NavStateManager.releaseWaypointAdvanceClaim()
            return
        }
        WaypointQueue.armRemainder(stops.drop(1), next.name)
        Toast.makeText(this, "Next stop: ${next.name}", Toast.LENGTH_LONG).show()
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV, "waypoint advance: ${next.name}"
        )
        goToStop(next)
    }

    /**
     * A link the parser cannot read directly (a short link) is
     * expanded ON THE PHONE (Param, 2026-11-18: "Don't want risk
     * comma side. Do in phone"): follow its redirects here, parse
     * the final URL like any other share, and only then search or
     * send. The comma is never asked to resolve links.
     */
    private fun resolveLinkOnPhone(url: String) {
        Toast.makeText(this, "Opening that link…", Toast.LENGTH_SHORT).show()
        Thread {
            when (val result = LinkExpander.expand(url)) {
                is LinkExpander.Result.Expanded -> {
                    val target = SharedTextParser.parse(result.finalUrl)
                    runOnUiThread {
                        if (target is SharedTarget.Link ||
                            target is SharedTarget.Unreadable
                        ) {
                            Toast.makeText(
                                this, "Couldn't read a place from that link",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            dispatchSharedTarget(target)
                        }
                    }
                }
                is LinkExpander.Result.Failed -> runOnUiThread {
                    Toast.makeText(
                        this, "Couldn't open that link: ${result.reason}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    /**
     * Voice search (Feature 18): the system speech UI does the listening
     * (no RECORD_AUDIO in this app); the picked transcription fills the
     * search field and runs the normal debounced search, exactly like a
     * shared query (Feature 11).
     */
    private fun startVoiceSearch() {
        if (!VoiceSearch.isAvailable(this)) {
            Toast.makeText(
                this,
                "Voice search isn't available on this phone",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(VoiceSearch.createIntent(), REQ_VOICE_SEARCH)
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "Voice search isn't available on this phone",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    @Deprecated("Voice search round-trip predates the Activity Result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // Settings backup restore-file picker (Galaxy-parity day 7):
        // the dialog owns the request code and the one-shot handler.
        if (SettingsBackupDialog.handleActivityResult(this, requestCode, resultCode, data)) return
        if (requestCode != REQ_VOICE_SEARCH || resultCode != Activity.RESULT_OK) return
        val results = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        val text = VoiceQuery.pick(results) ?: return
        if (::topBar.isInitialized) topBar.submitExternalQuery(text)
    }

    /**
     * Last-drive card (Feature 13): once per app start, when the comma is
     * parked with no active destination and a last drive is known.
     */
    private fun maybeShowLastDriveCard() {
        if (lastDriveCardShown || !::lastDriveCard.isInitialized) return
        val drive = NavStateManager.lastDrive ?: return
        if (NavStateManager.deviceState?.lowercase()?.trim() != "parked") return
        if (NavStateManager.activeDestination != null || NavStateManager.isNavigating) return
        lastDriveCardShown = true
        lastDriveCard.show(drive)
    }
}
