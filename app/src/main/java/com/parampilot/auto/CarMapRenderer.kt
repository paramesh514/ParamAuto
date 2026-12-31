package com.parampilot.auto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Automotive display renderer for Android Auto matching the official Google Maps Auto layout:
 * - 3D perspective driving map: Mapbox Static Images (navigation-night-v1 / navigation-day-v1,
 *   route baked in as an overlay), with a flat OpenStreetMap tile stitch as fallback
 * - Google Maps 3D vehicle chevron (cyan glow, vibrant blue circle, white 3D triangle arrow)
 * - Google Maps current street name pill directly below chevron ([ NW 17th Ave ] / [ W Yorkshire Dr ])
 * - Left control rail (20c): status/Bluetooth + GPS pills, Zoom +/-, re-centre, compass/north;
 *   only the speed-limit sign + current speed sit on the right
 * - Google Maps floating Search & Destinations card on top-left (Home 5 min · 1.3 mi, Work 10 min · 2.5 mi)
 * - Active turn-by-turn maneuver banner when navigating
 * - Digital speedometer & US MUTCD Speed Limit sign on right edge
 * - Comma 12V voltage & Comma IP / Cloud connection pills
 */
class CarMapRenderer {

    companion object {
        private val ETA_ARRIVAL_FORMAT =
            java.time.format.DateTimeFormatter.ofPattern(
                "h:mm a", java.util.Locale.US)
        private val tileStitchExecutor = java.util.concurrent.Executors.newFixedThreadPool(8) { r ->
            Thread(r, "car-tile-stitch").apply { isDaemon = true }
        }
        private val mapFetchExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "car-map-fetch").apply { isDaemon = true }
        }
    }

    /** Which tile source produced map bitmap; drives route drawing + watermark. */
    enum class BitmapSource { NONE, COMMA_LOCAL, MAPBOX, OSM }

    data class MapFrame(val bitmap: Bitmap, val source: BitmapSource)

    private val currentFrame = java.util.concurrent.atomic.AtomicReference<MapFrame?>(null)

    val cachedMapBitmap: Bitmap? get() = currentFrame.get()?.bitmap
    val cachedBitmapSource: BitmapSource get() = currentFrame.get()?.source ?: BitmapSource.NONE

    /**
     * Overscan factor for stitch bitmaps (field fix, 2026-11-05): while
     * heading-up, render() records how much larger than the base
     * 800x480 viewport the next stitch must be so rotation is covered
     * by real tiles instead of a canvas scale-up — the scale-up made
     * every road and route line look bulky (Param's photo, 2026-11-05).
     * 1f in north-up / before the first rotated frame.
     */
    @Volatile private var stitchCoverTarget: Float = 1f

    /** Comma-primary tile provider with cellular fallback (Section 3.1 & 3.4). */
    private val tileProvider = MapTileProvider()

    /** Automotive HUD Drawer with Gemini Aurora engagement pill (Section 4.4 & 7.2). */
    private val hudDrawer = CarSurfaceHudDrawer()

    /**
     * Host-reported visible/stable areas (I-45/I-46/I-47), set from
     * NavScreen's SurfaceCallback on every layout change (full
     * <-> split). The visible area wins; the stable area is the
     * fallback when the visible rect is degenerate mid-transition.
     * Null until the first callback: layout then uses the full
     * surface with the legacy host-button band.
     */
    @Volatile private var reportedVisibleArea: CarVisibleArea? = null
    @Volatile private var reportedStableArea: CarVisibleArea? = null

    fun setVisibleArea(left: Int, top: Int, right: Int, bottom: Int) {
        reportedVisibleArea = CarVisibleArea(
            left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), reported = true
        )
    }

    fun setStableArea(left: Int, top: Int, right: Int, bottom: Int) {
        reportedStableArea = CarVisibleArea(
            left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), reported = true
        )
    }

    /** Effective layout area for a surface of [w]x[h] (I-45/I-46). */
    fun layoutArea(w: Float, h: Float): CarVisibleArea {
        val visible = CarVisibleArea.effective(reportedVisibleArea, w, h)
        return if (visible.reported) visible
        else CarVisibleArea.effective(reportedStableArea, w, h)
    }

    /** Vehicle anchor for tap projection in NavScreen: the middle
     *  of the visible navigation area (I-45/I-46 item 17). */
    @Volatile private var lastSurfaceW = 0f
    @Volatile private var lastSurfaceH = 0f

    /** Rotation cover scale of the last frame; NavScreen's
     *  alt-route tap unprojection divides by it. */
    @Volatile var lastMapCover: Float = 1f
        private set

    /** Pan offset of the frame being drawn; screen-space
     *  culling in marker/label passes adds it back. */
    @Volatile private var currentPan: CarPanPolicy.Offset = CarPanPolicy.ZERO

    /** Seeds the surface size synchronously from the host container
     *  (HIGH, 2026-12-12): [lastSurfaceW]/[lastSurfaceH] used to be
     *  populated only inside render() on the render executor, so a
     *  split-screen start whose visible-area callback beat the first
     *  frame built the host template as non-compact (full action
     *  strip + large ETA card over the compact surface) and nothing
     *  invalidated it afterwards. NavScreen calls this from
     *  onSurfaceAvailable / area callbacks before invalidate(). */
    fun noteSurfaceSize(w: Int, h: Int) {
        if (w > 0 && h > 0) {
            lastSurfaceW = w.toFloat()
            lastSurfaceH = h.toFloat()
        }
    }

    /** Stable area (system bars/panels excluded, host cards not),
     *  or null until the host reports a usable one. */
    fun stableArea(w: Float, h: Float): CarVisibleArea? =
        CarVisibleArea.effective(reportedStableArea, w, h).takeIf { it.reported }

    /** Anti-flicker (2026-12-14 video): raw compact flips driven
     *  by host-card insets / heartbeat edges alternated rail and
     *  notice ~2x/s. A mode must persist before it applies. */
    private val compactStable = StableValue<Boolean>(StableValue.MODE_HOLD_MS)
    private val internetStable =
        StableValue<CommaInternetState.State>(StableValue.NOTICE_HOLD_MS)
    @Volatile private var lastRawCompact: Boolean? = null
    @Volatile private var lastCompact: Boolean = false

    fun hasPendingModeChange(): Boolean =
        compactStable.hasPendingChange() || internetStable.hasPendingChange()

    fun isCompact(w: Float, h: Float): Boolean {
        if (!layoutArea(w, h).reported) return false
        val raw = CarCompactMode.isCompact(layoutArea(w, h), w, h, stableArea(w, h))
        val stable = compactStable.update(raw, android.os.SystemClock.elapsedRealtime())
        if (raw != lastRawCompact) {
            lastRawCompact = raw
            if (raw != stable) ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "AA mode flip suppressed: raw=${if (raw) "compact" else "full"} " +
                    "held=${if (stable) "compact" else "full"} " +
                    "suppressed=${compactStable.suppressedFlips}")
        }
        lastCompact = stable
        return stable
    }

    /** Compact state at the last rendered surface size (AA template). */
    fun isCompactLast(): Boolean = lastCompact

    /** HUD area (controls/banner/speeds/ETA): full anchored to
     *  surface left/top, bottom above AA bar; compact = panel.
     *  NavScreen hit-tests the rail against this same area. */
    fun hudArea(w: Float, h: Float): CarVisibleArea {
        val area = layoutArea(w, h)
        val stable = stableArea(w, h)
        return CarCompactMode.hudArea(area, w, h, isCompact(w, h), stable)
    }

    @Volatile private var lastJournaledCompact: Boolean? = null

    @Volatile private var lastJournaledEtaFallback: String? = null
    @Volatile private var lastJournaledRailHash: Long? = null
    private val railFontMetrics = Paint.FontMetrics()
    private var cachedMoreHeader: Pair<String, String> = "" to ""
    private var cachedMoreHeaderDest: String? = null
    private var cachedMoreHeaderAtMs: Long = 0L

    fun vehicleAnchor(w: Float, h: Float): Pair<Float, Float> =
        CarVehicleAnchor.anchor(hudArea(w, h), isCompact(w, h))

    /** Rail rects as last drawn; NavScreen hit-tests these exact
     *  rects (review r1: recomputing with a possibly different
     *  navigating flag shifted every button). */
    /** Immutable hit-test snapshot swapped atomically. */
    data class ControlHitState(
        val railRects: List<CarRailRect> = emptyList(),
        val statusRects: List<CarRailRect> = emptyList(),
        val statusPillRect: CarEtaRect? = null,
        val morePanelRect: CarEtaRect? = null,
        val moreExpanded: Boolean = false
    )
    @Volatile private var hitState = ControlHitState()
    fun railRects(): List<CarRailRect> = hitState.railRects
    fun hitState(): ControlHitState = hitState

    /** Simplified layout (2026-12-19): More panel expanded?
     *  NavScreen toggles it; renderer draws/hit-tests match. */
    @Volatile private var moreExpandedState: Boolean = false
    fun moreExpanded(): Boolean = moreExpandedState
    fun setMoreExpanded(expanded: Boolean) { moreExpandedState = expanded }
    fun statusPillRect(): CarEtaRect? = hitState.statusPillRect
    fun statusRects(): List<CarRailRect> = hitState.statusRects
    fun morePanelRect(): CarEtaRect? = hitState.morePanelRect
    // Cached hit geometry (GeminiMax 2026-12-20: no
    // per-frame list/RectF churn in the render loop).
    private val emptyHitState = ControlHitState()
    private var cachedHitArea: CarVisibleArea? = null
    private var cachedHitMinTop: Float = Float.NaN
    private var cachedHitNav: Boolean = false
    private var cachedHitExpanded: Boolean = false
    private var cachedHitStatusVisible: Boolean = true
    private val railScratchRect = RectF()
    // Car-thread painter (phone view owns its own instance).
    private val blinkerBsmPainter = BlinkerBsmPainter()
    // Packed key for throttled car blinker/BSM badge gate journaling
    // (bug 129): zero allocations in steady state, journals only on
    // reason/state transition.
    private val lastBlinkerBsmJournalKey =
        java.util.concurrent.atomic.AtomicLong(0L)
    private val railShadowRect = RectF()
    private val railScratchPath = Path()
    /** Rising-edge urgent-alert tracker: More auto-collapses
     *  when an alert starts, but a persistent stale/sync
     *  state must not lock the driver out of More. */
    private var lastUrgentAlertMask: Int = 0
    private var lastReroutingCollapsedAtMs: Long = 0L
    @Volatile private var statusSummaryState: String = "unknown"
    fun statusSummary(): String = statusSummaryState

    @Volatile private var lastJournaledCommaInternet: String? = null
    @Volatile private var lastCommaInternet: CommaInternetState.State =
        CommaInternetState.State.UNKNOWN
    /** Stabilized Net state as last drawn (Globe tap agrees). */
    fun commaInternetState(): CommaInternetState.State = lastCommaInternet

    /** Last journaled heading state (mode + 15° bearing/rotation
     *  buckets + bitmap source), so a photo report like
     *  2026-12-15 "north up instead of true heading" can be
     *  verified from the journal without spamming every frame. */
    @Volatile private var lastHeadingMode: String? = null
    @Volatile private var lastBearingBucket: Int = Int.MIN_VALUE
    @Volatile private var lastMapRotBucket: Int = Int.MIN_VALUE
    @Volatile private var lastChevronBucket: Int = Int.MIN_VALUE

    /** Surface notice pill rect as last drawn (tap dismisses);
     *  null when no notice. Surface-drawn right of the rail
     *  instead of a host MessageInfo card, whose inset fed the
     *  compact/full flicker loop and covered the Home icon. */
    data class NoticeHitTarget(val rect: CarEtaRect, val text: String)
    @Volatile private var noticeTarget: NoticeHitTarget? = null
    fun noticeTarget(): NoticeHitTarget? = noticeTarget

    /** Center-map Clear force offroad pill hit rect (Param,
     *  2026-12-25); null when not forced offroad. */
    @Volatile var clearOffroadRect: CarEtaRect? = null
        private set
    private val noticeTextPaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt(); textSize = 17f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }
    private val noticeBgPaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE61E1F20.toInt(); style = Paint.Style.FILL
        }
    }

    /** Recently shown Mapbox static images, reused when the view returns to a recent state. */
    // Byte-capped (audit finding 49): 6 entries of ~1.5 MB frames
    // was an unbounded-in-practice count cap; now 12 MB by byteCount.
    // I-06: evicted frames are NOT recycled — an eviction can run
    // on a fetch thread while the render/drain threads are still
    // drawing the frame; the GC reclaims it once truly unreferenced.
    private val staticImageCache = object : android.util.LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    // Play 2027 memory compliance (PR #91): trim this cache in
    // background like the tile caches. Registration was dropped
    // when PR #92 (based pre-#91) merged — restored 2026-12-15.
    init { MemoryTrimPolicy.register(staticImageCache) }

    /** Last Mapbox static attempt (any outcome), for MapSourceChoice's retry rule. */
    @Volatile
    private var lastMapboxAttemptMs: Long? = null

    /**
     * Packed key of the last journaled car tile source/plan state
     * (bitmap source ordinal + hasToken + usePhoneMapboxKey +
     * isCommaLan), or [Int.MIN_VALUE] before the first record.
     * Zero allocations in steady state; journals only on change.
     */
    private val lastTileSourceJournalKey =
        java.util.concurrent.atomic.AtomicInteger(Int.MIN_VALUE)

    /** True while an ongoing Mapbox HTTP failure streak has already
     *  been journaled; cleared on HTTP 200 Mapbox load or when no
     *  token is active. */
    private val mapboxFailStreakJournaled = AtomicBoolean(false)

    private fun isCommaLanConnected(): Boolean =
        NavStateManager.activeTransport != NavStateManager.TransportType.BLUETOOTH &&
            NavStateManager.commaFound && NavStateManager.commaIp != null

    private fun journalCarTileSourceIfChanged(
        source: BitmapSource,
        hasToken: Boolean,
        usePhoneMapboxKey: Boolean,
        isCommaLan: Boolean
    ) {
        val key = (source.ordinal shl 3) or
            (if (hasToken) 4 else 0) or
            (if (usePhoneMapboxKey) 2 else 0) or
            (if (isCommaLan) 1 else 0)
        if (lastTileSourceJournalKey.get() == key) return
        if (lastTileSourceJournalKey.getAndSet(key) == key) return
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            MapSourceChoice.carTileSourceJournalLine(
                bitmapSource = source.name,
                hasToken = hasToken,
                usePhoneMapboxKey = usePhoneMapboxKey,
                isCommaLan = isCommaLan
            )
        )
    }

    @Volatile
    private var lastFetchLat: Double = 0.0

    @Volatile
    private var lastFetchLng: Double = 0.0

    @Volatile
    private var lastFetchZoom: Double = 0.0

    @Volatile
    private var lastFetchBearing: Double = 0.0

    /** Compass north/heading mode last seen / awaiting a fetch:
     *  a toggle must bypass the 2.5s Mapbox fetch gate, else a
     *  stopped car keeps the old-orientation frame (review r1). */
    @Volatile private var lastSeenNorthUp: Boolean? = null
    @Volatile private var pendingOrientationToggle: Boolean = false
    @Volatile private var lastFetchNorthUp: Boolean? = null
    @Volatile private var currentFetchNorthUp: Boolean = false

    /** Day/night mode last seen / awaiting a fetch:
     *  a theme toggle must bypass both the 2.5s cooldown and
     *  movement/zoom/bearing gates, else a stopped or straight-driving
     *  car keeps the stale-theme map bitmap. */
    @Volatile private var lastSeenNight: Boolean? = null
    @Volatile private var pendingThemeToggle: Boolean = false
    @Volatile private var lastFetchNight: Boolean? = null
    @Volatile private var currentFetchNight: Boolean = false

    @Volatile
    private var lastFetchTimeMs: Long = 0L

    @Volatile
    private var lastFetchPolyline: String? = null

    /**
     * Records the camera a map fetch was made for, in ONE place
     * (extracted 2026-11-08; the five assignments were copy-pasted
     * at every fetch site). The gate logic reads these to decide
     * whether the next frame needs a refetch.
     */
    private fun recordFetch(lat: Double, lng: Double, zoom: Double, bearing: Double, routePolyline: String?) {
        lastFetchLat = lat
        lastFetchLng = lng
        lastFetchZoom = zoom
        lastFetchBearing = bearing
        lastFetchNorthUp = currentFetchNorthUp
        lastFetchNight = currentFetchNight
        lastFetchPolyline = routePolyline
    }

    private val isFetching = AtomicBoolean(false)

    /**
     * Outcome of the last full source-plan attempt (Addendum 153):
     * a plan that produced no frame is a failure the no-map state
     * can name via [MapLoadState] — and offer Retry for — instead
     * of the bare grid that made "loading" and "dead" look the
     * same (diagnosis B2).
     */
    @Volatile
    private var lastPlanFailed: Boolean = false

    /** Night mode the current frame was fetched for; the
     *  last-frame cache (B8) only seeds a frame whose day/night
     *  matches the new session's. */
    @Volatile
    private var lastFrameNight: Boolean = false

    // Byte-capped at 16 MB (audit finding 49; was 64 tiles by count).

    // Hoisted paints (review C6): configurations that are identical on every
    // frame, created once instead of per render() call. Paints whose color or
    // width is chosen per frame (speeding state, status pills) stay local.
    private val paintDropShadow by lazy { Paint().apply { color = 0x66000000; style = Paint.Style.FILL; isAntiAlias = true } }
    private val paintEtaFallbackBg by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE637414B.toInt(); style = Paint.Style.FILL } }
    private val paintEtaFallbackTime by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF7EE2A0.toInt(); typeface = Typeface.DEFAULT_BOLD } }
    private val paintEtaFallbackRow2 by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.DEFAULT_BOLD } }
    private val paintTransientText by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) } }
    private val paintTransientBg by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE61E1F20.toInt(); style = Paint.Style.FILL } }
    private val paintDropShadowSoft by lazy { Paint().apply { color = 0x55000000; style = Paint.Style.FILL; isAntiAlias = true } }
    // Simplified-layout rail paints, hoisted (review r1).
    private val paintRailBg by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE637414B.toInt(); style = Paint.Style.FILL } }
    private val paintRailMoreActiveBg by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE61A73E8.toInt(); style = Paint.Style.FILL } }
    private val paintRailBorder by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3C4043.toInt(); strokeWidth = 1f; style = Paint.Style.STROKE } }
    private val paintRailGlyph by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER } }
    private val paintRailStroke by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 3f; strokeCap = Paint.Cap.ROUND } }
    private val paintRailLabel by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; setShadowLayer(3f, 0f, 1f, 0xCC000000.toInt()) } }
    private val paintRailDot by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }
    private val paintGrid by lazy { Paint().apply { color = 0x2238BDF8.toInt(); strokeWidth = 2f; style = Paint.Style.STROKE; isAntiAlias = true } }
    private val paintChevronGlow by lazy { Paint().apply { style = Paint.Style.FILL; isAntiAlias = true } }
    private val paintChevronDisc by lazy { Paint().apply { color = 0xFF1A73E8.toInt(); style = Paint.Style.FILL; isAntiAlias = true } }
    private val paintChevronRim by lazy { Paint().apply { color = Color.WHITE; strokeWidth = 2.5f; style = Paint.Style.STROKE; isAntiAlias = true } }
    private val paintChevronLeft by lazy { Paint().apply { color = Color.WHITE; style = Paint.Style.FILL; isAntiAlias = true } }
    private val paintChevronRight by lazy { Paint().apply { color = 0xFFD8E2EC.toInt(); style = Paint.Style.FILL; isAntiAlias = true } }
    private val paintStreetText by lazy { Paint().apply { color = Color.WHITE; textSize = 13.5f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; isAntiAlias = true } }
    private val paintStreetBg by lazy { Paint().apply { color = 0xFF1A73E8.toInt(); style = Paint.Style.FILL; isAntiAlias = true } }
    private val paintStreetBorder by lazy { Paint().apply { color = 0x33FFFFFF; strokeWidth = 1f; style = Paint.Style.STROKE; isAntiAlias = true } }
    private val paintRouteCasing by lazy { Paint().apply { color = GoogleMapsLook.ROUTE_CASING; strokeWidth = 16f; // I-53 bolder route
         style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; isAntiAlias = true } }
    private val paintRouteGlow by lazy { Paint().apply { color = GoogleMapsLook.ROUTE_GLOW; strokeWidth = 22f; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; isAntiAlias = true } }
    private val paintRouteLine by lazy { Paint().apply { color = GoogleMapsLook.ROUTE_BLUE; strokeWidth = 11f; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; isAntiAlias = true } }
    private val paintAltRouteCasing by lazy { Paint().apply { color = GoogleMapsLook.ALT_ROUTE_CASING; strokeWidth = 10.5f; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; isAntiAlias = true } }
    private val paintAltRouteLine by lazy { Paint().apply { color = GoogleMapsLook.ALT_ROUTE; strokeWidth = 7.5f; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; isAntiAlias = true } }
    // RouteSync dual draw: comma route magenta, phone route blue.
    private val paintCommaSyncCasing by lazy { Paint().apply { color = RouteSync.COMMA_ROUTE_CASING; strokeWidth = 13f; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; isAntiAlias = true } }
    private val paintCommaSyncLine by lazy { Paint().apply { color = RouteSync.COMMA_ROUTE_COLOR; strokeWidth = 9f; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; isAntiAlias = true } }
    private val paintRouteSyncBg by lazy { Paint().apply { color = RouteSync.COMMA_ROUTE_CASING; style = Paint.Style.FILL; isAntiAlias = true } }
    private val paintWatermark by lazy { Paint().apply { color = 0x66FFFFFF; textSize = 12f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.LEFT; isAntiAlias = true } }
    // Compact attribution is smaller but more opaque: it is the only
    // credit on screen in split-screen and must stay legible.
    private val paintWatermarkCompact by lazy { Paint().apply { color = 0xCCFFFFFF.toInt(); textSize = 11f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.LEFT; isAntiAlias = true } }

    /** Ellipsizes [text] to [maxWidth] in [paint]'s metrics so card
     *  text can never draw outside its card (HIGH, 2026-12-12). */
    private fun ellipsizeTo(text: String, paint: Paint, maxWidth: Float): String {
        if (maxWidth <= 0f) return ""
        if (paint.measureText(text) <= maxWidth) return text
        return android.text.TextUtils.ellipsize(
            text, android.text.TextPaint(paint), maxWidth,
            android.text.TextUtils.TruncateAt.END
        ).toString()
    }
    private val paintStaleBg by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD9B3261E.toInt(); style = Paint.Style.FILL } }
    // No-map status + alternate-route labels (Addendum 153).
    private val paintMapStatusBg by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC1E1F20.toInt(); style = Paint.Style.FILL } }
    private val paintMapStatusText by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 17f; typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); textAlign = Paint.Align.CENTER } }
    private val paintRetryBg by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1E1F20.toInt(); style = Paint.Style.FILL } }
    private val paintRetryBorder by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3C4043.toInt(); strokeWidth = 1.6f; style = Paint.Style.STROKE } }
    private val paintRetryText by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8AB4F8.toInt(); textSize = 15f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER } }
    private val paintAltLabelBg by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE61E1F20.toInt(); style = Paint.Style.FILL } }
    private val paintAltLabelText by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER } }

    /** Reused route-path scratch (render-thread confined). */
    private val scratchRoutePath = Path()
    // Route feature markers (Param, 2026-11-18): emoji text paint —
    // signals 🚦 and stop signs 🛑, matching the static-frame emoji.
    private val paintEmoji by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    }
    private val paintStaleText by lazy { Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 15f; typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); textAlign = Paint.Align.CENTER } }

    /**
     * I-52: the raster map was washed out/pale in sunlight next to
     * Google Maps. The bitmap is drawn through a saturation +
     * contrast lift (day stronger than night, where glare is not
     * the problem and blown highlights would hurt). Only the map
     * bitmap goes through the filter — route, chevron and HUD keep
     * their authored colors.
     */
    private fun mapColorFilter(saturation: Float, contrast: Float, brightness: Float = 0f): ColorMatrixColorFilter {
        val matrix = ColorMatrix().apply { setSaturation(saturation) }
        val translate = (1f - contrast) * 127.5f + brightness
        val contrastMatrix = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, translate,
                0f, contrast, 0f, 0f, translate,
                0f, 0f, contrast, 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )
        )
        matrix.postConcat(contrastMatrix)
        return ColorMatrixColorFilter(matrix)
    }

    private val mapFilterDay by lazy { mapColorFilter(saturation = 1.55f, contrast = 1.22f, brightness = -14f) }
    private val mapFilterNight by lazy { mapColorFilter(saturation = 1.18f, contrast = 1.06f) }
    private val paintMapBitmap by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    }

    /**
     * Makes [bmp] the displayed map bitmap and records which source
     * produced it.
     *
     * I-06: the previous bitmap is deliberately NOT recycled. The
     * stitch drain keeps drawing late tiles into a published frame
     * from its own executor while renders replace frames on
     * another, so "the old frame's last draw has finished" was
     * never guaranteed — recycling could pull a bitmap mid-draw
     * (crash path). Bitmap.recycle() is only an optimization;
     * dropping the reference lets the GC reclaim it safely.
     */
    private fun setCachedMapBitmap(bmp: Bitmap, source: BitmapSource) {
        // Every publish supersedes any stitch drain still filling an
        // older frame: the drain's claimed epoch no longer matches
        // [stitchGeneration], so it stops instead of publishing over
        // this frame. Synchronized with publishStitchCopy's
        // check-and-set so the two cannot interleave.
        synchronized(stitchPublishLock) {
            stitchGeneration.incrementAndGet()
            currentFrame.set(MapFrame(bmp, source))
        }
    }

    // Double-buffered stitch targets (audit finding 24): a stitch
    // used to allocate a fresh overscan bitmap on every view change.
    // Two buffers alternate; the one not on screen is overwritten.
    private val stitchBuffers = arrayOfNulls<Bitmap>(2)

    // HIGH (2026-12-12): a published stitch frame must be IMMUTABLE.
    // The progressive stitch used to publish the work bitmap itself
    // and keep drawing late tiles into it (first-phase loop + drain
    // executor) while render() drew that same bitmap on the render
    // executor — unsynchronized concurrent pixel write/read on one
    // Bitmap (torn tiles, Skia crash risk). Now tiles accumulate in
    // a pooled WORK buffer that is never published; publishing swaps
    // in a copy, so every bitmap render() can reach is read-only.
    // [stitchGeneration] identifies the newest stitch: a drain from
    // a superseded stitch must not publish over a newer frame.
    // [stitchBuffersInUse] keeps a work buffer out of the pool while
    // its drain is still writing it (a newer fetch must not acquire
    // and overwrite it mid-drain).
    private val stitchGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val stitchPublishLock = Any()
    private val stitchBuffersInUse: MutableSet<Bitmap> =
        java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Bitmap, Boolean>())
        )

    /** Acquires a stitch work buffer and marks it in use; the caller
     *  must [releaseStitchBitmap] it once no writer can touch it. */
    private fun acquireStitchBitmap(w: Int, h: Int): Bitmap {
        val current = currentFrame.get()?.bitmap
        for (b in stitchBuffers) {
            if (b != null && b !== current && b !in stitchBuffersInUse &&
                !b.isRecycled && b.width == w && b.height == h
            ) {
                stitchBuffersInUse.add(b)
                return b
            }
        }
        val fresh = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        // Pool it only in a slot that is neither on screen nor being
        // written; if both slots are busy the fresh buffer simply
        // stays unpooled (GC reclaims it after release).
        val slot = stitchBuffers.indices.firstOrNull { i ->
            val b = stitchBuffers[i]
            b == null || (b !== current && b !in stitchBuffersInUse)
        }
        if (slot != null) {
            // I-06: evicted pool buffer is dropped, never recycled.
            stitchBuffers[slot] = fresh
        }
        stitchBuffersInUse.add(fresh)
        return fresh
    }

    private fun releaseStitchBitmap(b: Bitmap) {
        stitchBuffersInUse.remove(b)
    }

    /** Publishes an immutable copy of stitch work buffer [work] as
     *  the displayed frame. [claimedEpoch] is the epoch this stitch
     *  claimed at its first publish (null before that): a stitch
     *  whose epoch no longer matches [stitchGeneration] has been
     *  superseded by a newer frame and must not publish over it.
     *  Returns the epoch to claim for the next publish, or null
     *  when superseded / the copy failed. */
    private fun publishStitchCopy(work: Bitmap, source: BitmapSource, claimedEpoch: Long?): Long? {
        if (work.isRecycled) return null
        val copy = try {
            work.copy(Bitmap.Config.RGB_565, false)
        } catch (e: Exception) {
            null
        } ?: return null
        synchronized(stitchPublishLock) {
            if (claimedEpoch != null && claimedEpoch != stitchGeneration.get()) return null
            setCachedMapBitmap(copy, source)
            return stitchGeneration.get()
        }
    }

    /** Bearing input for [MapDisplayOptions.staticPitch]: 0 is the
     *  north-up sentinel (render passes bearing 0), so a heading-up
     *  bearing that merely rounds to 0/360 must still pitch. */
    private fun pitchBearingDeg(bearing: Double): Int {
        if (bearing == 0.0) return 0
        val normalized = Math.floorMod(bearing.roundToInt(), 360)
        return if (normalized == 0) 1 else normalized
    }

    private fun requestMapUpdate(
        lat: Double,
        lng: Double,
        zoom: Double,
        bearing: Double,
        token: String?,
        isNight: Boolean,
        routePolyline: String? = null,
        isNorthUp: Boolean = false,
        onBitmapReady: () -> Unit
    ) {
        if (lastSeenNorthUp != null && lastSeenNorthUp != isNorthUp) {
            pendingOrientationToggle = true
        }
        lastSeenNorthUp = isNorthUp
        val prevNight = lastSeenNight
        if (prevNight != null && prevNight != isNight) {
            pendingThemeToggle = true
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "car map theme toggle: ${if (prevNight) "night" else "day"}->" +
                    "${if (isNight) "night" else "day"} (fetching=${isFetching.get()})"
            )
        }
        lastSeenNight = isNight
        if (isFetching.get()) return

        val polylineChanged = routePolyline != lastFetchPolyline

        val mapboxToken = token?.takeIf { it.isNotBlank() }
        val isCommaLan = isCommaLanConnected()

        val now = System.currentTimeMillis()
        // Layer-2 retry rule (MapSourceChoice): with a token in play,
        // a non-Mapbox frame must not stick just because nothing
        // moved — a session-start fallback used to hold all session.
        val retryDue = MapSourceChoice.mapboxRetryDue(
            hasToken = mapboxToken != null,
            currentIsMapbox = cachedBitmapSource == BitmapSource.MAPBOX,
            msSinceLastAttempt = lastMapboxAttemptMs?.let { now - it }
        )
        // Overscan upgrade: a stitch bitmap fetched before heading-up
        // rotation demanded overscan (or fetched in north-up) is too
        // small for the current target — refetch at the target size
        // instead of holding it behind the gates below.
        val neededStitchW = (800f * stitchCoverTarget).toInt()
        val stitchUpgrade = cachedMapBitmap != null &&
            cachedBitmapSource != BitmapSource.MAPBOX &&
            (cachedMapBitmap?.width ?: 0) < neededStitchW - 4
        if (!retryDue && !stitchUpgrade && !pendingOrientationToggle && !pendingThemeToggle && cachedMapBitmap != null && !polylineChanged && (now - lastFetchTimeMs) < 2500L) {
            return
        }

        val distMoved = GuidanceMath.haversineM(lat, lng, lastFetchLat, lastFetchLng)
        val zoomDiff = kotlin.math.abs(zoom - lastFetchZoom)
        // Shortest angular distance (HIGH, 2026-12-12): driving due
        // North, 358° -> 2° is a 4° jitter, not a 356° turn — the
        // raw difference bypassed this gate and thrashed the Mapbox
        // Static API on every heading wobble across 0°.
        val rawBearingDiff = kotlin.math.abs(bearing - lastFetchBearing) % 360.0
        val bearingDiff = minOf(rawBearingDiff, 360.0 - rawBearingDiff)

        // Zoom-scaled refetch distance (review A3): refetch after moving ~25%
        // of the visible viewport height instead of a flat 40 m, clamped to
        // [40, 400] m so city zooms still refresh promptly.
        val metersPerPixel = 156543.03392 * cos(Math.toRadians(lat)) / Math.pow(2.0, zoom)
        val viewportHeightM = metersPerPixel * 480.0
        val moveThresholdM = (0.25 * viewportHeightM).coerceIn(40.0, 400.0)

        val themeGateBypass = pendingThemeToggle || lastFetchNight != isNight
        if (!retryDue && !stitchUpgrade &&
            !CarHeadingRotation.orientationGateBypass(
                pendingOrientationToggle, lastFetchNorthUp, isNorthUp) &&
            !themeGateBypass &&
            cachedMapBitmap != null && !polylineChanged && distMoved < moveThresholdM && zoomDiff < 0.3 && bearingDiff < 12.0) {
            return
        }

        if (!isFetching.compareAndSet(false, true)) return
        pendingOrientationToggle = false
        currentFetchNorthUp = isNorthUp
        pendingThemeToggle = false
        currentFetchNight = isNight
        lastFetchTimeMs = now

        mapFetchExecutor.execute {
            try {
                // The source ORDER is a layer-2 decision
                // (MapSourceChoice.aaPlan): comma-local tiles on the
                // comma's network, then Mapbox Static whenever a token
                // is available (until 2026-11-03 the online stitch ran
                // first and its key-free tiles always "succeeded", so
                // Mapbox never appeared even with a token saved), then
                // the full stitch (disk cache + OpenStreetMap). A
                // source that yields no frame falls through to the
                // next one the plan allows (Addendum 153, B1); only
                // when every allowed source has failed does the
                // no-map state get declared (B2).
                lastFrameNight = isNight
                var mapLoaded = false
                for (source in MapSourceChoice.aaPlan(isCommaLan, mapboxToken != null)) {
                    if (mapLoaded) break
                    mapLoaded = when (source) {
                        MapSourceChoice.AaSource.COMMA_STITCH ->
                            fetchStitchedTiles(lat, lng, zoom, bearing, isNight, routePolyline, onBitmapReady, source = MapTileProvider.TileSource.COMMA)
                        MapSourceChoice.AaSource.MAPBOX_STATIC ->
                            fetchMapboxStaticImage(lat, lng, zoom, bearing, mapboxToken!!, isNight, routePolyline, onBitmapReady)
                        MapSourceChoice.AaSource.FULL_STITCH ->
                            fetchStitchedTiles(lat, lng, zoom, bearing, isNight, routePolyline, onBitmapReady, source = MapTileProvider.TileSource.OSM)
                    }
                }
                lastPlanFailed = !mapLoaded
            } catch (e: Exception) {
                android.util.Log.e("CarMapRenderer", "Map fetch error: ${e.message}")
                try {
                    lastPlanFailed = !fetchStitchedTiles(lat, lng, zoom, bearing, isNight, routePolyline, onBitmapReady, source = MapTileProvider.TileSource.OSM)
                } catch (e2: Exception) {
                    lastPlanFailed = true
                    android.util.Log.w("ParamAuto", "Ignored failure: ${e2.javaClass.simpleName}: ${e2.message}")
                }
            } finally {
                isFetching.set(false)
            }
        }
    }

    /** What the no-frame state currently is (Addendum 153, B2),
     *  decided in layer 2 ([MapLoadState]). */
    fun mapStatusKind(hasPosition: Boolean): MapLoadState.Kind = MapLoadState.kind(
        hasFrame = currentFrame.get() != null,
        fetchInFlight = isFetching.get(),
        planFailed = lastPlanFailed,
        hasPosition = hasPosition
    )

    /** The Retry pill's rect in the no-map state — the same math
     *  [drawMapStatus] draws with, so NavScreen's tap handler
     *  hit-tests exactly what is on screen. */
    fun mapRetryRect(w: Float, h: Float): RectF {
        val pillW = 150f
        val pillH = 46f
        val cx = w * 0.5f
        val top = h * 0.44f + 16f
        return RectF(cx - pillW * 0.5f, top, cx + pillW * 0.5f, top + pillH)
    }

    /**
     * The user tapped Retry on the no-map state: clear the
     * recorded failure so the state reads as loading again; the
     * redraw NavScreen triggers next runs the source plan (with
     * no frame on screen, no fetch gate can hold it back).
     */
    fun retryMap() {
        lastPlanFailed = false
    }

    /** The frame currently on screen, with the view it belongs
     *  to — NavScreen persists it via [CarLastFrameCache] (B8). */
    data class FrameInfo(
        val bitmap: Bitmap,
        val source: BitmapSource,
        val lat: Double,
        val lng: Double,
        val zoom: Double,
        val isNight: Boolean
    )

    fun currentFrameInfo(): FrameInfo? {
        val frame = currentFrame.get() ?: return null
        if (frame.bitmap.isRecycled) return null
        if (lastFetchLat == 0.0 && lastFetchLng == 0.0) return null
        return FrameInfo(
            bitmap = frame.bitmap,
            source = frame.source,
            lat = lastFetchLat,
            lng = lastFetchLng,
            zoom = lastFetchZoom,
            isNight = lastFrameNight
        )
    }

    /**
     * Seeds the previous session's last frame (Addendum 153,
     * B8) so the map opens on a real map while the first fresh
     * fetch runs. Deliberately does NOT touch [lastFetchTimeMs]:
     * the seed is a backdrop, never fetched state, so the first
     * [requestMapUpdate] still fetches immediately.
     */
    fun seedLastFrame(
        bitmap: Bitmap,
        source: BitmapSource,
        lat: Double,
        lng: Double,
        zoom: Double,
        isNight: Boolean
    ) {
        if (currentFrame.get() != null) return
        lastFrameNight = isNight
        currentFetchNight = isNight
        lastSeenNight = isNight
        setCachedMapBitmap(bitmap, source)
        recordFetch(lat, lng, zoom, 0.0, null)
    }

    /** Key for [staticImageCache]: view state rounded so near-identical views share an image. */
    private fun staticImageCacheKey(
        lat: Double,
        lng: Double,
        zoom: Double,
        bearing: Double,
        isNight: Boolean,
        routePolyline: String?,
        markerKey: String
    ): String {
        val latR = (lat * 10000).roundToInt() / 10000.0
        val lngR = (lng * 10000).roundToInt() / 10000.0
        val zoomR = (zoom * 10).roundToInt() / 10.0
        val bearingBucket = Math.floorMod((bearing / 10.0).roundToInt(), 36) * 10
        // The key names the actual frame: style follows the Traffic
        // toggle, pitch follows the 3D toggle (MapDisplayOptions).
        val style = GoogleMapsLook.staticStyleId(isNight, NavStateManager.usePhoneTraffic)
        val pitch = MapDisplayOptions.staticPitch(pitchBearingDeg(bearing))
        val routeHash = routePolyline?.hashCode() ?: 0
        return "$latR,$lngR,$zoomR,$bearingBucket,$style,$pitch,$routeHash,$markerKey,1200x600"
    }

    /**
     * Loads a Mapbox Static Images bitmap (navigation-day/night style, route
     * baked in as a path overlay) for the given view. Checks [staticImageCache]
     * first — only an actual HTTP fetch counts against
     * [UsageCounters.MAPBOX_STATIC]. Returns true when a Mapbox bitmap is now
     * the displayed base map.
     */
    private fun fetchMapboxStaticImage(
        lat: Double,
        lng: Double,
        zoom: Double,
        bearing: Double,
        token: String,
        isNight: Boolean,
        routePolyline: String?,
        onBitmapReady: () -> Unit
    ): Boolean {
        lastMapboxAttemptMs = System.currentTimeMillis()
        // Route feature markers ride the static request as emoji
        // overlays (RouteFeatures.staticEmojiOverlay): the canvas
        // cannot project onto a pitched static frame, so Mapbox
        // places them. The marker set is part of the frame's cache
        // key, so a changed set fetches a fresh frame instead of
        // serving one with another route's markers baked in.
        val markerSignals = if (NavStateManager.usePhoneSignals) NavStateManager.routeSignals else emptyList()
        val markerStops = if (NavStateManager.usePhoneStops) NavStateManager.routeStops else emptyList()
        // Vehicle's along-route position (full-review fix): markers
        // behind it are dropped so the 24-marker budget goes to
        // markers still ahead, and a 250 m progress bucket joins
        // the cache key so a cached frame cannot keep serving the
        // old marker window. Markers are fetched for the comma's
        // selected route (CommaClient.isStillSelectedRoute), so
        // progress is measured on that route from the frame centre
        // (the vehicle position this frame is centred on). Unknown
        // route/progress keeps the legacy all-markers overlay.
        val aheadFromM = if (markerSignals.isEmpty() && markerStops.isEmpty()) {
            Double.NEGATIVE_INFINITY
        } else {
            val route = NavStateManager.commaSelectedRouteForActiveTrip()
            val progress = route?.takeIf { it.points.size >= 2 }?.let {
                RouteProgress.compute(it.points, lat, lng)
            }
            when {
                progress == null -> Double.NEGATIVE_INFINITY
                progress.fractionRemaining > 0.0 ->
                    progress.remainingM / progress.fractionRemaining - progress.remainingM
                // At the route end every marker is behind.
                else -> Double.POSITIVE_INFINITY
            }
        }
        val emojiOverlay = RouteFeatures.staticEmojiOverlay(markerSignals, markerStops, aheadFromM)
        val progressBucket = when {
            aheadFromM == Double.NEGATIVE_INFINITY -> "none"
            aheadFromM == Double.POSITIVE_INFINITY -> "end"
            else -> (aheadFromM / 250.0).toInt().toString()
        }
        val markerKey = RouteFeatures.markerSetKey(markerSignals, markerStops) +
            "@" + progressBucket
        val key = staticImageCacheKey(lat, lng, zoom, bearing, isNight, routePolyline, markerKey)
        val hit = staticImageCache.get(key)
        if (hit != null && !hit.isRecycled) {
            setCachedMapBitmap(hit, BitmapSource.MAPBOX)
            recordFetch(lat, lng, zoom, bearing, routePolyline)
            onBitmapReady()
            return true
        }

        // Shared disk cache (MapFrameDiskCache): a frame fetched in an
        // earlier session serves immediately — no network race at
        // session start, which is where the stitch used to win.
        val diskHit = MapFrameDiskCache.getBitmap(key)
        if (diskHit != null && !diskHit.isRecycled) {
            staticImageCache.put(key, diskHit)
            setCachedMapBitmap(diskHit, BitmapSource.MAPBOX)
            recordFetch(lat, lng, zoom, bearing, routePolyline)
            onBitmapReady()
            return true
        }

        val styleId = GoogleMapsLook.staticStyleId(isNight, NavStateManager.usePhoneTraffic)
        // Normalized to [0, 360) (HIGH, 2026-12-12): a raw rounded
        // bearing can be 360 or negative, which Mapbox rejects.
        val b = Math.floorMod(bearing.roundToInt(), 360)
        val z = zoom.roundToInt().coerceIn(10, 18)
        val pitch = MapDisplayOptions.staticPitch(pitchBearingDeg(bearing))

        val pathOnlyPart = if (!routePolyline.isNullOrBlank()) {
            val enc = URLEncoder.encode(routePolyline, "UTF-8")
            "path-6+00e5ff-0.9($enc)/"
        } else ""
        // Emoji markers join the route path as further overlays —
        // unless the combined URL would run past a safe length, in
        // which case the frame ships without markers rather than
        // failing outright.
        val pathPart = when {
            emojiOverlay.isEmpty() -> pathOnlyPart
            pathOnlyPart.length + emojiOverlay.length > 6000 -> pathOnlyPart
            pathOnlyPart.isEmpty() -> "$emojiOverlay/"
            else -> pathOnlyPart.removeSuffix("/") + "," + emojiOverlay + "/"
        }

        // Shift center coordinate ahead by 48px along bearing so vehicle chevron at 0.60*h aligns with Mapbox center (H7)
        val metersPerPx = 156543.03392 * kotlin.math.cos(Math.toRadians(lat)) / Math.pow(2.0, z.toDouble())
        val shiftAheadM = 60.0 * metersPerPx // 0.10*600 frame height
        val bRad = Math.toRadians(b.toDouble())
        val centerLat = lat + (shiftAheadM * kotlin.math.cos(bRad)) / 111139.0
        val centerLng = lng + (shiftAheadM * kotlin.math.sin(bRad)) / (111139.0 * kotlin.math.cos(Math.toRadians(lat)))

        val urlStr = String.format(
            java.util.Locale.US,
            "https://api.mapbox.com/styles/v1/mapbox/%s/static/%s%.5f,%.5f,%d,%d,%d/1200x600?access_token=%s",
            styleId, pathPart, centerLng, centerLat, z, b, pitch, token
        )
        var conn: HttpURLConnection? = null
        try {
            val connection = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 5000
                useCaches = true
                setRequestProperty("User-Agent", "ParamAuto/1.0")
            }
            conn = connection
            val responseCode = connection.responseCode
            if (responseCode != 200) {
                val errBody = try { connection.errorStream?.reader()?.readText() } catch (_: Exception) { null }
                android.util.Log.w("CarMapRenderer", "Mapbox HTTP $responseCode: $errBody (url=${urlStr.replace(token, token.take(6) + "...")})")
                if (mapboxFailStreakJournaled.compareAndSet(false, true)) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        MapSourceChoice.carMapboxFailureJournalLine(responseCode)
                    )
                }
                return false
            }
            UsageCounters.count(UsageCounters.MAPBOX_STATIC)
            val bytes = connection.inputStream.use { it.readBytes() }
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return false
            mapboxFailStreakJournaled.set(false)
            MapFrameDiskCache.putBytes(key, bytes)
            staticImageCache.put(key, bmp)
            setCachedMapBitmap(bmp, BitmapSource.MAPBOX)
            recordFetch(lat, lng, zoom, bearing, routePolyline)
            android.util.Log.i("CarMapRenderer", "Mapbox tile loaded: ${bmp.width}x${bmp.height}")
            onBitmapReady()
            return true
        } catch (e: java.io.IOException) {
            android.util.Log.w("CarMapRenderer", "Mapbox I/O failure: ${e.javaClass.simpleName}")
            if (mapboxFailStreakJournaled.compareAndSet(false, true)) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "car map mapbox fetch failed: io=${e.javaClass.simpleName}"
                )
            }
            return false
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Stitches 256x256 map tiles via [MapTileProvider] (Section 3.1 & 3.4).
     * Primary: Comma-served local raster tiles (/api/navigation/map/tiles/...)
     * Fallback: cellular OpenStreetMap raster tiles (tile.openstreetmap.org)
     */
    private fun fetchStitchedTiles(
        lat: Double,
        lng: Double,
        zoom: Double,
        bearing: Double,
        isNight: Boolean,
        routePolyline: String? = null,
        onBitmapReady: () -> Unit,
        source: MapTileProvider.TileSource
    ): Boolean {
        val z = zoom.roundToInt().coerceIn(10, 18)
        val n = 1 shl z
        val xExact = (lng + 180.0) / 360.0 * n
        val latRad = Math.toRadians(lat)
        val yExact = (1.0 - kotlin.math.asinh(kotlin.math.tan(latRad)) / Math.PI) / 2.0 * n

        val xCenterPx = xExact * 256.0
        val yCenterPx = yExact * 256.0

        // Overscan (field fix, 2026-11-05): the stitch covers more
        // than the visible 800x480 viewport — by stitchCoverTarget —
        // at the SAME meters-per-pixel, vehicle anchored at the same
        // (0.5, 0.60) fractions, so heading-up rotation is covered by
        // real tiles instead of scaling the bitmap up.
        val bmpW = (800f * stitchCoverTarget).roundToInt()
        val bmpH = (480f * stitchCoverTarget).roundToInt()
        val leftPx = xCenterPx - bmpW * 0.5
        val topPx = yCenterPx - (bmpH * 0.60) // Align center with vehicle chevron at h * 0.60f

        val minTx = kotlin.math.floor(leftPx / 256.0).toInt()
        val maxTx = kotlin.math.floor((leftPx + bmpW) / 256.0).toInt()
        val minTy = kotlin.math.floor(topPx / 256.0).toInt()
        val maxTy = kotlin.math.floor((topPx + bmpH) / 256.0).toInt()

        val stitched = acquireStitchBitmap(bmpW, bmpH)
        var drainScheduled = false
        try {
            val c = Canvas(stitched)
            c.drawColor(if (isNight) ThemeManager.COLOR_MD_BG else 0xFFF8F9FA.toInt())

            val tileCoords = ArrayList<Pair<Int, Int>>()
            for (tx in minTx..maxTx) {
                for (ty in minTy..maxTy) {
                    tileCoords.add(tx to ty)
                }
            }
            val totalExpected = tileCoords.size
            if (totalExpected == 0) {
                // I-06: never recycle — see setCachedMapBitmap.
                return false
            }

            // Progressive stitch (Addendum 153, B3/B4): tiles are
            // drawn into the work buffer AS THEY ARRIVE, and an
            // immutable copy is published as soon as it passes
            // StitchPolicy's threshold — the first usable frame
            // appears fast instead of the whole stitch being
            // discarded when the slowest tiles miss one shared
            // deadline. Tiles still outstanding at the deadline keep
            // filling the work buffer via the drain below, which
            // republishes a copy (coalesced), rather than the
            // partial frame sitting patchy until some movement gate
            // triggers a refetch. The work buffer itself is never
            // published (HIGH, 2026-12-12): render() must never read
            // a bitmap another executor is still drawing into, and
            // onBitmapReady fires once per publish, not per tile.
            val completion = java.util.concurrent.ExecutorCompletionService<Triple<Int, Int, MapTileProvider.TileResult?>>(tileStitchExecutor)
            for ((tx, ty) in tileCoords) {
                completion.submit(java.util.concurrent.Callable {
                    Triple(tx, ty, tileProvider.getTileResult(z, tx, ty, isNight, source))
                })
            }
            // COMMA publishes only a complete frame: a partial comma
            // stitch must never replace a complete map mid-stitch
            // (flicker/half-blank, review 2026-12-19). The partial
            // is published below only as an offline fallback when
            // nothing is on screen yet.
            val publishAt = StitchPolicy.publishThresholdForSource(
                totalExpected, currentFrame.get() != null,
                requireComplete = source == MapTileProvider.TileSource.COMMA)
            var tilesLoaded = 0
            var tilesCompleted = 0
            var commaTileCount = 0
            var stitchEpoch: Long? = null
            var tilesAtLastPublish = 0
            fun stitchSource(): BitmapSource =
                if (commaTileCount == tilesLoaded && commaTileCount > 0) {
                    BitmapSource.COMMA_LOCAL
                } else {
                    BitmapSource.OSM
                }
            val deadline = System.currentTimeMillis() + StitchPolicy.FIRST_PHASE_DEADLINE_MS
            while (tilesCompleted < totalExpected) {
                val remainingMs = deadline - System.currentTimeMillis()
                if (remainingMs <= 0L) break
                val future = try {
                    completion.poll(remainingMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    break
                } ?: break
                tilesCompleted++
                val (tx, ty, res) = try {
                    future.get()
                } catch (e: Exception) {
                    continue
                }
                if (res != null && !res.bitmap.isRecycled && !stitched.isRecycled) {
                    val dstX = (tx * 256.0 - leftPx).toFloat()
                    val dstY = (ty * 256.0 - topPx).toFloat()
                    c.drawBitmap(res.bitmap, dstX, dstY, null)
                    tilesLoaded++
                    if (res.isCommaLocal) commaTileCount++
                    if (stitchEpoch == null && tilesLoaded >= publishAt) {
                        stitchEpoch = publishStitchCopy(stitched, stitchSource(), null)
                        if (stitchEpoch != null) {
                            recordFetch(lat, lng, zoom, bearing, routePolyline)
                            tilesAtLastPublish = tilesLoaded
                            onBitmapReady()
                        }
                    }
                }
            }

            // One provider, whole screen (2026-12-19): a comma
            // stitch that covers only part of the frame (comma has
            // no tiles for the rest) must not win — the plan falls
            // through to a complete OSM stitch. The partial comma
            // frame already published stays only if OSM also fails
            // (offline), which beats a blank map. OSM keeps the
            // half-tiles usable bar: it is the last source.
            val usable = StitchPolicy.isUsableForSource(
                tilesLoaded, totalExpected,
                requireComplete = source == MapTileProvider.TileSource.COMMA)
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "car map stitch source=$source tiles=$tilesLoaded/$totalExpected usable=$usable")
            val epoch = stitchEpoch
            if (epoch != null) {
                android.util.Log.i("CarMapRenderer", "Map stitched ($tilesLoaded/$totalExpected tiles, comma=$commaTileCount): ${bmpW}x${bmpH}")
                // One coalesced republish with every tile that landed
                // after the threshold publish (or the final frame).
                var currentEpoch = epoch
                if (tilesLoaded > tilesAtLastPublish) {
                    publishStitchCopy(stitched, stitchSource(), currentEpoch)?.let {
                        currentEpoch = it
                        onBitmapReady()
                    }
                }
                if (tilesCompleted < totalExpected) {
                    drainScheduled = scheduleStitchDrain(
                        completion, totalExpected - tilesCompleted, c, stitched,
                        leftPx, topPx, currentEpoch ?: epoch ?: 0L, tilesLoaded, commaTileCount,
                        onBitmapReady
                    )
                }
                return usable
            }
            // Partial comma frame, nothing on screen: publish it as
            // an offline fallback, but still return not-usable so
            // the plan tries a complete OSM stitch over it. If OSM
            // succeeds its publish supersedes this epoch and the
            // drain stops; if OSM fails, partial comma beats blank.
            if (tilesLoaded > 0 && currentFrame.get() == null) {
                // No recordFetch/drain here: OSM runs next and must
                // not compete with comma drain work or inherit a
                // fetched-location mark from a failed stitch.
                if (publishStitchCopy(stitched, stitchSource(), null) != null) {
                    onBitmapReady()
                }
            }
            // Never published (or fallback only): the plan falls
            // through to its next source (B1).
            // I-06: never recycle — see setCachedMapBitmap.
            return false
        } finally {
            // The drain owns the work buffer until it finishes;
            // otherwise no writer can touch it after this return.
            if (!drainScheduled) releaseStitchBitmap(stitched)
        }
    }

    /**
     * Background fill-in for a published partial stitch
     * (Addendum 153, B4): keeps consuming the stitch's tile
     * completions and draws late tiles into the stitch's WORK
     * buffer, republishing an immutable copy (coalesced: every few
     * tiles and once at the end) so a half-blank map completes
     * itself instead of waiting for a movement-gated refetch.
     * Stops when a newer frame supersedes this stitch's epoch, the
     * buffer is recycled, or the drain deadline passes; tiles that
     * never arrive stay background — visibly unfinished only until
     * the next gated refetch. Owns [stitched] until it finishes
     * (releases it back to the pool); returns false when the drain
     * could not be scheduled and ownership stays with the caller.
     */
    private fun scheduleStitchDrain(
        completion: java.util.concurrent.ExecutorCompletionService<Triple<Int, Int, MapTileProvider.TileResult?>>,
        remainingTiles: Int,
        canvas: Canvas,
        stitched: Bitmap,
        leftPx: Double,
        topPx: Double,
        epoch: Long,
        initialTilesLoaded: Int,
        initialCommaTileCount: Int,
        onBitmapReady: () -> Unit
    ): Boolean {
        return try {
            tileStitchExecutor.execute {
                var left = remainingTiles
                var tilesLoaded = initialTilesLoaded
                var commaTileCount = initialCommaTileCount
                var currentEpoch = epoch
                var dirtyTiles = 0
                fun flush() {
                    if (dirtyTiles == 0) return
                    dirtyTiles = 0
                    val src = if (commaTileCount == tilesLoaded && commaTileCount > 0) {
                        BitmapSource.COMMA_LOCAL
                    } else {
                        BitmapSource.OSM
                    }
                    publishStitchCopy(stitched, src, currentEpoch)?.let {
                        currentEpoch = it
                        onBitmapReady()
                    }
                }
                try {
                    val drainDeadline = System.currentTimeMillis() + StitchPolicy.DRAIN_DEADLINE_MS
                    while (left > 0) {
                        if (stitched.isRecycled) break
                        if (currentEpoch != stitchGeneration.get()) break
                        val remainMs = drainDeadline - System.currentTimeMillis()
                        if (remainMs <= 0L) break
                        val future = try {
                            completion.poll(remainMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                        } catch (e: InterruptedException) {
                            break
                        } ?: break
                        left--
                        val (tx, ty, res) = try {
                            future.get()
                        } catch (e: Exception) {
                            continue
                        }
                        if (res != null && !res.bitmap.isRecycled && !stitched.isRecycled &&
                            currentEpoch == stitchGeneration.get()
                        ) {
                            val dstX = (tx * 256.0 - leftPx).toFloat()
                            val dstY = (ty * 256.0 - topPx).toFloat()
                            canvas.drawBitmap(res.bitmap, dstX, dstY, null)
                            tilesLoaded++
                            if (res.isCommaLocal) commaTileCount++
                            dirtyTiles++
                            // Coalesce redraws: a publish + redraw
                            // every few tiles, not per tile.
                            if (dirtyTiles >= 4) flush()
                        }
                    }
                } finally {
                    // Final coalesced publish (a no-op when superseded:
                    // publishStitchCopy rejects a stale epoch), then
                    // the work buffer returns to the pool.
                    try {
                        flush()
                    } finally {
                        releaseStitchBitmap(stitched)
                    }
                }
            }
            true
        } catch (e: Exception) {
            android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    fun render(
        canvas: Canvas,
        w: Float,
        h: Float,
        gps: GpsPosition?,
        dest: NavDestination?,
        route: RouteOption?,
        speedMs: Double,
        speedLimitMph: Int,
        power: PowerState?,
        commaIp: String?,
        token: String?,
        isNight: Boolean,
        zoom: Double,
        isNorthUp: Boolean,
        noticeText: String? = null,
        // Whether the host template actually returned carries a
        // TravelEstimate (NavScreen tracks it): single source so
        // surface fallback and host ETA never both show/vanish.
        hostEstimatePresent: Boolean = true,
        // Drag-pan offset (CarPanPolicy): shifts every map layer
        // (bitmap, route, markers, chevron) off the vehicle
        // anchor; HUD/controls/speeds stay put.
        panOffset: CarPanPolicy.Offset = CarPanPolicy.ZERO,
        onNeedRedraw: () -> Unit
    ) {
        // Position: a real fix, else the destination, else
        // NOTHING (Addendum 153, B6). The pre-153 fallback was a
        // hard-coded Phoenix coordinate, so a session that started
        // before the first fix opened on a map of the wrong place
        // and loaded tiles for it. NavScreen already seeds the
        // last known location into the GPS it passes in; when even
        // that does not exist yet, the map holds its no-frame
        // state ("Waiting for GPS…") instead of inventing a place.
        val hasPosition = gps != null || dest != null
        val lat = gps?.latitude ?: dest?.latitude ?: 0.0
        val lng = gps?.longitude ?: dest?.longitude ?: 0.0
        val bearing = if (isNorthUp) 0.0 else (gps?.bearing ?: 0.0)

        // Request a background refresh of the base map: a Mapbox static image
        // with the route baked in, or the OSM tile stitch when Mapbox is
        // unavailable. Route changes invalidate the Mapbox bitmap because its
        // overlay is part of the image.
        val polyline = route?.geometry ?: (route?.points?.takeIf { it.size >= 2 }?.let { NavigationManager.encodePolyline(it) })
        // requestMapUpdate runs after mapRotation/stitchCoverTarget
        // are computed below, so a turn's overscan upgrade and a
        // compass toggle trigger on this frame, not the next.

        // ------------------------------------------------------------------------
        // LAYER 1 (Z=1): Base Canvas Background Surface (Section 7.2)
        // Solid Slate (#131314 night / #F8F9FA day) + 3D Grid
        // ------------------------------------------------------------------------
        val frame = currentFrame.get()
        val bmp = frame?.bitmap
        val bmpSource = frame?.source ?: BitmapSource.OSM
        val hasBitmap = bmp != null && !bmp.isRecycled
        canvas.drawColor(if (isNight) ThemeManager.COLOR_MD_BG else 0xFFF8F9FA.toInt())
        if (!hasBitmap) {
            drawPerspectiveGrid(canvas, w, h)
            // The no-frame state says what it is (Addendum 153,
            // B2): loading, waiting for GPS, or failed — with a
            // Retry pill when the plan failed. A bare grid made
            // all three look identical.
            drawMapStatus(canvas, w, h, hasPosition)
        }

        // ------------------------------------------------------------------------
        // LAYER 2 (Z=2): Map Base Layer (Section 7.2)
        // Primary: Comma-served local raster tiles (/api/navigation/map/tiles/...)
        // Fallback: Cellular / online tiles (Mapbox Static / OpenStreetMap)
        // ------------------------------------------------------------------------
        // I-45/I-46: layout inside the host-reported visible area
        // (split-screen music panel / Google bottom bar excluded).
        // Vehicle anchor: middle of the navigation area, shared by
        // the map layers, the route projection and the chevron, and
        // never covered by a label (item 17).
        val area = layoutArea(w, h)
        lastSurfaceW = w; lastSurfaceH = h
        val stable = stableArea(w, h)
        val compact = isCompact(w, h)
        val hudArea = CarCompactMode.hudArea(area, w, h, compact, stable)
        if (area.reported && compact != lastJournaledCompact) {
            lastJournaledCompact = compact
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "AA mode=${if (compact) "compact" else "full"} surface=${w.toInt()}x${h.toInt()} " +
                "visible=[${area.left.toInt()},${area.top.toInt()},${area.right.toInt()},${area.bottom.toInt()}] reported=${area.reported} " +
                "stable=${stable?.let { "[${it.left.toInt()},${it.top.toInt()},${it.right.toInt()},${it.bottom.toInt()}]" } ?: "none"} " +
                "hud=[${hudArea.left.toInt()},${hudArea.top.toInt()},${hudArea.right.toInt()},${hudArea.bottom.toInt()}]")
        }
        // Locked layout puck anchor (2026-12-13): full = centre
        // of right half at 3/4 height; compact = panel middle,
        // ~2/3 down. Map frames shift so their baked vehicle
        // point lands here.
        val netConnected = NavStateManager.isConnected
        val netNetwork = NavStateManager.commaNetwork
        val netLink = NavStateManager.commaNetworks?.link
        val commaInternet = internetStable.update(
            CommaInternetState.resolve(netConnected, netNetwork, netLink),
            android.os.SystemClock.elapsedRealtime())
        lastCommaInternet = commaInternet
        if (commaInternet.name != lastJournaledCommaInternet) {
            lastJournaledCommaInternet = commaInternet.name
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "comma internet=${commaInternet.name.lowercase()} " +
                "(connected=$netConnected network=$netNetwork link=$netLink)")
        }
        val (carX, carY) = CarVehicleAnchor.anchor(hudArea, compact)

        // Heading-up orientation (Param, 2026-11-03: "North up just changing
        // arrow. It should orient map. Not arrow"): in heading-up mode the
        // MAP rotates by -bearing around the vehicle anchor and the chevron
        // stays pointing up; north-up mode leaves the map alone and rotates
        // the chevron instead. Stitch bitmaps only - Mapbox static images
        // are fetched already oriented (bearing + pitch). A slight scale
        // covers the corners the rotation exposes; the bitmap and the route
        // geometry are drawn inside the same transform so they stay aligned.
        // True heading-up at every bearing (2026-12-15): no
        // southbound north-up hold — that hold stuck eastbound
        // after a southbound stretch and left the map north-up
        // with a sideways puck. North-up only via user toggle.
        val mapRotation = if (!isNorthUp && hasBitmap && bmpSource != BitmapSource.MAPBOX && gps?.hasFix == true) {
            CarHeadingRotation.mapRotationDeg(gps.bearing.toFloat())
        } else 0f
        val mapRotated = mapRotation != 0f

        // Record the overscan the next stitch fetch needs (see
        // stitchCoverTarget): the cover the rotation would need
        // against the plain surface rect, plus headroom for bearing
        // drift between gated refetches.
        // Locked anchor (0.75,0.75 full) needs overscan even
        // unrotated, else the left/top of the surface is a blank
        // void (review r1 high): stitch vehicle sits at
        // (0.5,0.60) of the bitmap, so cover must reach every
        // surface edge from the anchor.
        // Constant drag-pan margin (CarPanPolicy.MAX_FRACTION)
        // baked into the overscan target: stitch frames cover
        // the whole pan range, and because the margin is
        // constant the target never thrashes during a drag.
        val panM = CarPanPolicy.MAX_FRACTION
        val anchorCover = if (w > 0f && h > 0f) {
            maxOf(
                (carX + panM * w) / (0.5f * w),
                (w + panM * w - carX) / (0.5f * w),
                (carY + panM * h) / (0.60f * h),
                (h + panM * h - carY) / (0.40f * h)
            )
        } else 1f
        // Cold start: predict rotation from bearing so the first
        // stitch already carries overscan (no double fetch).
        val coverRotation = if (mapRotated) mapRotation
            else if (!isNorthUp && gps?.hasFix == true &&
                bmpSource != BitmapSource.MAPBOX)
                CarHeadingRotation.mapRotationDeg(gps.bearing.toFloat())
            else 0f
        stitchCoverTarget = if (coverRotation != 0f) {
            val baseCover = RotationCover.coverScale(
                w * (1f + 2f * panM), h * (1f + 2f * panM),
                carX + panM * w, carY + panM * h, coverRotation,
                carX + panM * w - 0.5f * w, carY + panM * h - 0.60f * h,
                carX + panM * w + 0.5f * w, carY + panM * h + 0.40f * h
            )
            maxOf(anchorCover, baseCover * 1.12f + 0.04f).coerceIn(1f, 2.9f)
        } else anchorCover.coerceIn(1f, 2.9f)
        val hasToken = !token.isNullOrBlank()
        if (!hasToken && mapboxFailStreakJournaled.get()) {
            mapboxFailStreakJournaled.set(false)
        }
        journalCarTileSourceIfChanged(
            source = if (hasBitmap) bmpSource else BitmapSource.NONE,
            hasToken = hasToken,
            usePhoneMapboxKey = NavStateManager.usePhoneMapboxKey,
            isCommaLan = isCommaLanConnected()
        )
        if (hasPosition) {
            requestMapUpdate(lat, lng, zoom, bearing, token, isNight,
                polyline, isNorthUp, onNeedRedraw)
        }

        // Bitmap destination first: the rotation's cover scale is
        // computed against it (RotationCover, layer 2). A fixed 1.25x
        // scale ran out at wider bearings and left black wedges
        // (Param's photo, 2026-11-04).
        // Pan stitch bitmaps with live GPS so the map tracks the car
        // between gated refetches (field report, 2026-11-03: "Car
        // location not moving on Auto screen"). Mapbox static images
        // are excluded: pitched/bearing views whose baked route would
        // smear.
        val bmpDst: RectF? = if (bmp != null && !bmp.isRecycled) {
            if (bmpSource == BitmapSource.MAPBOX) {
                // Mapbox frames arrive pre-oriented at the base
                // viewport, vehicle at (0.5, 0.60) of the frame.
                // Shift the frame so that point sits on the visible
                // area's vehicle anchor (I-45/I-46); the uncovered
                // strip falls under the host panel/bar that shrank
                // the visible area in the first place.
                // Frame is 1200x600 (1.5x/1.25x the 800x480 base)
                // so the locked (0.75,0.75) anchor still covers
                // the whole surface (review r1 high).
                val dstW = w * bmp.width / 800f
                val dstH = h * bmp.height / 480f
                RectF(carX - dstW * 0.5f, carY - dstH * 0.60f,
                    carX + dstW * 0.5f, carY + dstH * 0.40f)
            } else {
                // Stitch bitmaps are world-pixel images anchored at the
                // vehicle (0.5, 0.60 of the bitmap). Draw at the base
                // geo scale (surface / 800x480) around that anchor: an
                // overscan bitmap then extends past the surface on
                // every side, so rotation needs no cover scale-up and
                // tile lines keep their native weight. At the base
                // 800x480 size this is exactly RectF(0, 0, w, h).
                // Pan stitch bitmaps with live GPS so the map tracks
                // the car between gated refetches (field report,
                // 2026-11-03: "Car location not moving on Auto screen").
                val geoScaleX = w / 800f
                val geoScaleY = h / 480f
                var dstLeft = carX - bmp.width * 0.5f * geoScaleX
                var dstTop = carY - bmp.height * 0.60f * geoScaleY
                val canPan = (lastFetchLat != 0.0 || lastFetchLng != 0.0) &&
                    kotlin.math.abs(zoom - lastFetchZoom) < 0.3 &&
                    gps?.hasFix == true
                if (canPan) {
                    val (tx, ty) = BitmapPan.translation(
                        lastFetchLat, lastFetchLng, lat, lng, lastFetchZoom,
                        geoScaleX, geoScaleY
                    )
                    dstLeft += tx
                    dstTop += ty
                }
                RectF(dstLeft, dstTop, dstLeft + bmp.width * geoScaleX, dstTop + bmp.height * geoScaleY)
            }
        } else {
            null
        }

        // Drag-pan: translate the whole map layer stack
        // (bitmap, route, markers, chevron, street pill) by the
        // pan offset. Anchor/cover math above stays unpanned,
        // so panning never triggers stitch refetches or
        // rotation cover zoom-up; HUD below is outside.
        currentPan = panOffset
        val panned = panOffset.x != 0f || panOffset.y != 0f
        if (panned) {
            canvas.save()
            canvas.translate(panOffset.x, panOffset.y)
        }
        val mapCover = if (mapRotated) {
            val d = bmpDst ?: RectF(0f, 0f, w, h)
            // Corners in pre-translate space: shift anchor and
            // dst by the pan offset (rooms cancel, corners move).
            RotationCover.coverScale(
                w, h, carX + panOffset.x, carY + panOffset.y, mapRotation,
                d.left + panOffset.x, d.top + panOffset.y,
                d.right + panOffset.x, d.bottom + panOffset.y
            )
        } else 1f
        lastMapCover = mapCover
        if (mapRotated) {
            val cover = mapCover
            canvas.save()
            canvas.translate(carX, carY)
            canvas.rotate(mapRotation)
            canvas.scale(cover, cover)
            canvas.translate(-carX, -carY)
        }

        if (bmp != null && !bmp.isRecycled && bmpDst != null) {
            val src = android.graphics.Rect(0, 0, bmp.width, bmp.height)
            // I-52: saturation/contrast lift against the washed-out
            // sunlight look; HUD and route are drawn unfiltered.
            paintMapBitmap.colorFilter = if (isNight) mapFilterNight else mapFilterDay
            canvas.drawBitmap(bmp, src, bmpDst, paintMapBitmap)
        }


        // ------------------------------------------------------------------------
        // LAYER 3 (Z=3): Route Geometry Layer (Section 7.2)
        // Alternative Route Polylines (De-emphasized slate #5F6368)
        // Active Route Polyline (#4285F4 / #00E5FF) with subtle glow
        // ------------------------------------------------------------------------
        val baseIsMapbox = hasBitmap && bmpSource == BitmapSource.MAPBOX
        if (!baseIsMapbox) {
            drawRouteGeometry(canvas, w, h, route, dest, lat, lng, zoom, mapRotation, anchorX = carX, anchorY = carY, mapCover = mapCover)
        } else {
            // Addendum 153 (C2): alternates are drawn on Mapbox
            // frames too, as a canvas overlay — the selected route
            // stays the one baked into the static image, but the
            // alternates (with their time/distance labels) are
            // visible in every map mode, not only on stitch frames.
            drawRouteGeometry(canvas, w, h, route, dest, lat, lng, zoom, mapRotation, alternatesOnly = true, anchorX = carX, anchorY = carY, mapCover = mapCover)
        }

        if (mapRotated) canvas.restore()
        // Feature markers in screen space (transform applied
        // mathematically): culling/glyph size stay correct at
        // every heading, incl. southbound (review r1).
        if (!baseIsMapbox) {
            drawRouteFeatureMarkers(canvas, w, h, lat, lng, zoom,
                carX, carY, mapRotation, mapCover)
        }

        // ------------------------------------------------------------------------
        // LAYER 4 (Z=4): Vehicle Position & Orientation Layer (Section 7.2)
        // LERP-interpolated 3D Car Chevron & Street Name Pill
        // ------------------------------------------------------------------------
        // Chevron points up in heading-up (map rotated, or Mapbox
        // frame fetched pre-oriented); it rotates with the raw
        // bearing only in user-selected north-up.
        val chevronRotation = CarHeadingRotation.chevronRotationDeg(
            (gps?.bearing ?: 0.0).toFloat(), isNorthUp)
        // Journal heading/rotation/mode on change (15° buckets):
        // proves from the journal whether the map was truly
        // heading-up, user north-up, or waiting on a frame/fix.
        run {
            val mode = when {
                isNorthUp -> "north-up(user)"
                !hasBitmap -> "heading-up(no-frame)"
                bmpSource == BitmapSource.MAPBOX -> "heading-up(mapbox)"
                gps?.hasFix != true -> "heading-up(no-fix)"
                else -> "heading-up(stitch)"
            }
            val bearingDeg = gps?.bearing ?: Double.NaN
            val bBucket = CarHeadingRotation.journalBucket(bearingDeg)
            val rBucket = CarHeadingRotation.journalBucket(
                mapRotation.toDouble())
            val cBucket = CarHeadingRotation.journalBucket(
                chevronRotation.toDouble())
            if (mode != lastHeadingMode || bBucket != lastBearingBucket ||
                rBucket != lastMapRotBucket || cBucket != lastChevronBucket) {
                lastHeadingMode = mode; lastBearingBucket = bBucket
                lastMapRotBucket = rBucket; lastChevronBucket = cBucket
                ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                    "car heading mode=$mode " +
                    "bearing=${if (bearingDeg.isFinite()) bearingDeg.toInt() else "none"} " +
                    "mapRotation=${mapRotation.toInt()} " +
                    "chevron=${chevronRotation.toInt()} " +
                    "source=${if (hasBitmap) bmpSource.name else "none"} " +
                    "fix=${gps?.hasFix == true}")
            }
        }
        // Apart/car-only with anchor on the comma: anchor chevron
        // would duplicate under the car icon (review r2) — the
        // marker pass draws phone chevron + car instead.
        val commaRecord = CommaLocationStore.last
        val markerNow = System.currentTimeMillis()
        val phoneLoc = NavStateManager.lastPhoneLocation
        val markerDecision = LocationMarkersPolicy.decide(
            phoneLoc, commaRecord, markerNow,
            NavStateManager.deviceState, NavStateManager.isConnected,
            commaConnectLive = NavStateManager.commaConnectLive)
        val markerMode = markerDecision.mode
        val anchorIsComma = gps != null && commaRecord != null &&
            LocationMarkersPolicy.distanceM(gps, commaRecord.gps) <=
                LocationMarkersPolicy.NEAR_M
        // Mapbox frames cannot project the apart phone chevron:
        // keep the anchor chevron visible there (review r2).
        val suppressAnchorChevron =
            ((markerMode == LocationMarkersPolicy.Mode.CAR_ONLY &&
              anchorIsComma) ||
             (anchorIsComma && !baseIsMapbox &&
              markerMode == LocationMarkersPolicy.Mode.ARROW_PLUS_CAR))
        if (!suppressAnchorChevron) {
            drawGoogleVehicleChevron(canvas, carX, carY, chevronRotation)
        }
        drawCommaCarMarker(canvas, w, h, lat, lng, zoom, carX, carY, mapRotation, baseIsMapbox, gps, mapCover, !suppressAnchorChevron, markerDecision, commaRecord, markerNow, phoneLoc)

        // Street pill below the chevron, idle only. I-51: while
        // navigating this blue pill duplicated the green turn card
        // (same street/turn, second rendering) and covered the
        // vehicle anchor — the turn card is the one guidance
        // rendering while a destination is active.
        val street = NavStateManager.currentStreet
        if (!compact && dest == null && !street.isNullOrBlank()) {
            drawCurrentStreetPill(canvas, carX, carY + 36f, street)
        }
        if (panned) canvas.restore()

        // ------------------------------------------------------------------------
        // LAYER 5 (Z=5): HUD & Overlay Layer (Always on top, never clipped)
        // Host draws turn banner + ETA; surface draws speedometer,
        // speed-limit sign, control columns, fallback ETA pill.
        // ------------------------------------------------------------------------
        val isNavRunning = dest != null

        val slcOffset = NavStateManager.getSlcOffsetMph(if (speedLimitMph > 0) speedLimitMph else NavStateManager.lastKnownSpeedLimitMph)
        // Placement is a layer-2 decision (SpeedHudPlacement): the
        // speed-limit sign + current speed are the only elements on
        // the right (20c); every control/status pill is on the left rail.
        val hudAnchor = SpeedHudPlacement.anchor(hudArea, compact)
        hudDrawer.draw(
            canvas = canvas,
            startX = hudAnchor.startX,
            bottomY = hudAnchor.bottomY,
            speedMps = speedMs,
            slcLimitMph = if (speedLimitMph > 0) speedLimitMph else NavStateManager.lastKnownSpeedLimitMph,
            slcOffsetMph = slcOffset,
            controlsActive = NavStateManager.controlsActive,
            lateralActive = NavStateManager.lateralControlActive,
            longitudinalActive = NavStateManager.longitudinalControlActive,
            lateralPid = NavStateManager.lateralPid,
            isNight = isNight,
            speedLimitSourceLabel = if (speedLimitMph <= 0 && NavStateManager.lastKnownSpeedLimitMph > 0)
                NavStateManager.lastKnownAgeLabel()
            else SpeedLimitSource.label(
                NavStateManager.latestPacket?.speedLimit?.source, speedLimitMph
            ),
            speedLimitStale = speedLimitMph <= 0 && NavStateManager.lastKnownSpeedLimitMph > 0,
            drivingLabel = NavStateManager.watcherAaDrivingLabel(),
            compact = compact
        )

        // Urgent alerts computed once: rising-edge More
        // auto-collapse (safety pills/ribbons must not stay
        // hidden behind an open panel) + ribbon rendering.
        val nowMs = System.currentTimeMillis()
        val staleAgeMs = if (NavStateManager.isConnected)
            staleDataAgeMs() else null
        val routeSyncActive = NavStateManager.isConnected &&
            NavStateManager.routeSyncOutOfSync &&
            NavStateManager.routeSyncMessage != null
        val endingActive = isNavRunning &&
            NavStateManager.endRouteState ==
                EndRouteConfidence.State.ENDING
        val rerouteAt = NavStateManager.reroutingAtMs
        val reroutingActive = isNavRunning && rerouteAt > 0L &&
            nowMs - rerouteAt < 3000L
        val urgentMask = (if (endingActive) 1 else 0) or
            (if (reroutingActive) 2 else 0) or
            (if (staleAgeMs != null) 4 else 0) or
            (if (routeSyncActive) 8 else 0)
        val newUrgentBits =
            urgentMask and lastUrgentAlertMask.inv()
        val newReroute = reroutingActive &&
            rerouteAt != lastReroutingCollapsedAtMs
        if (newReroute)
            lastReroutingCollapsedAtMs = rerouteAt
        if (!compact && moreExpandedState &&
            (newUrgentBits != 0 || newReroute)) {
            moreExpandedState = false
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "car More auto-collapsed (urgent alert onset " +
                    "mask=$urgentMask)")
        }
        lastUrgentAlertMask = urgentMask

        // Left-gap layout (2026-12-19): ALL controls between
        // host turn card and ETA bar; middle/right is route +
        // speeds only. Compact: no surface controls, panel
        // collapsed so it cannot reappear stale on full flip.
        val expanded = !compact && moreExpandedState
        if (!compact) drawControlRail(
            canvas, hudArea, isNorthUp,
            navigating = dest != null, expanded = expanded,
            minTop = area.top, internet = commaInternet,
            recenterActive = kotlin.math.abs(zoom - 16.0) > 0.1 ||
                isNorthUp || panOffset.isDeviated,
            destName = dest?.name
        ) else {
            if (hitState !== emptyHitState)
                hitState = emptyHitState
            cachedHitArea = null
            moreExpandedState = false
        }

        // NF-2 + our logic merged (Param, 2026-12-15): host
        // NavigationTemplate owns text TBT, lanes and ETA
        // (RoutingInfo + TravelEstimate, nav-green) — no duplicate
        // surface maneuver/ETA cards while the host shows them.
        // But nothing existing is dropped: when no real
        // distance+ETA pair backs a TravelEstimate the host ETA
        // card vanishes, so the surface fallback pill restores
        // partial ETA/destination (drawFallbackEtaPill self-gates
        // on exactly that). No surface X: host X only.
        val fallbackEtaTop = if (dest != null) {
            drawFallbackEtaPill(canvas, hudArea, dest, route, gps,
                speedMs, compact, surfaceW = w,
                hostEstimatePresent = hostEstimatePresent)
        } else {
            lastJournaledEtaFallback = null
            null
        }
        // Same transient states the phone shows (Param, 2026-11-03:
        // everything except Settings also belongs on the car screen).
        var transientDrawn = false
        if (!compact && !expanded) {
            // Ending outranks rerouting for the one slot.
            transientDrawn = drawEndRoutePill(canvas, hudArea,
                endingActive, fallbackEtaTop, minTop = area.top)
            if (!transientDrawn) transientDrawn =
                drawReroutingPill(canvas, hudArea, reroutingActive,
                    fallbackEtaTop, minTop = area.top)
        }
        // Warning ribbons in the left gap (slot 0 below the
        // cluster, slot 1 beside the status pill). Ribbons
        // draw in compact too: safety/state alerts.
        val statusVis = statusVisible()
        var ribbonSlot0Taken = false
        if (statusVis && NavStateManager.isConnected &&
            (compact || !expanded)) {
            if (staleAgeMs != null) ribbonSlot0Taken =
                drawStaleDataRibbon(canvas, hudArea, staleAgeMs,
                    compact, fallbackEtaTop, minTop = area.top)
            val syncDrawn = drawRouteSyncRibbon(canvas, hudArea,
                compact, fallbackEtaTop, minTop = area.top,
                slot0Taken = ribbonSlot0Taken,
                sideSlotTaken = transientDrawn)
            if (!ribbonSlot0Taken && syncDrawn)
                ribbonSlot0Taken = true
        }
        // Blinker + BSM corner badges (Param Connect (beta) only,
        // shared state with phone; Paramesh white circles):
        // left badge just right of the host TBT banner, right
        // badge top-right corner — glyph-only override of
        // right-half route+speed. Compact/minimal: badges
        // separated left/right in the panel middle space
        // (Paramesh voice), never both same side. They
        // consume no notice/ribbon slot.
        drawBlinkerBsmCorners(
            canvas, hudArea, minTop = area.top, compact = compact
        )
        // Idle notice AFTER ribbons: a safety ribbon wins
        // slot 0; the notice never suppresses it.
        drawClearOffroadPill(canvas, w, h)
        drawNoticePill(canvas, hudArea, compact, expanded,
            if (dest == null) noticeText else null,
            slot0Taken = ribbonSlot0Taken ||
                (!statusVis && transientDrawn),
            minTop = area.top)
        var idleBottomCardTop: Float? = null
        if (!compact && dest == null) {
            // Drive summary on the car screen (Day 5, display
            // parity): fresh arrival carries a "Driven:" line;
            // standalone summary after End Route. End Route
            // confidence card stacks only where it fits clear
            // of the gap cluster (idleCardLayout: top zone
            // above the gap, else bottom-left ETA reserve).
            val arrival = NavStateManager.lastArrival
            val drive = NavStateManager.lastDriveSummary
            val arrivalAgeMs = arrival?.let {
                nowMs - NavStateManager.lastArrivalAtMs }
            val driveAgeMs = drive?.let {
                nowMs - NavStateManager.lastDriveSummaryAtMs }
            val arrivalFresh = arrivalAgeMs != null &&
                AaDriveSummary.isFresh(arrivalAgeMs)
            val driveFresh = driveAgeMs != null &&
                AaDriveSummary.isFresh(driveAgeMs)
            val drivenLine = if (arrivalFresh && driveFresh)
                AaDriveSummary.drivenLine(drive) else null
            val showStandaloneDrive = !arrivalFresh &&
                AaDriveSummary.showStandalone(
                    arrivalAgeMs, driveAgeMs)
            val endState = NavStateManager.endRouteState
            val endTitle = EndRouteConfidence.title(endState)
            val endDest = NavStateManager.endRouteDestName
                ?: NavStateManager.clearedDestination?.name
            val endDetail =
                EndRouteConfidence.cardDetail(endState)
            val endVisible = endTitle != null &&
                endDest != null && endDetail != null &&
                EndRouteConfidence.isVisible(endState, false,
                    NavStateManager.endRouteAtMs, nowMs,
                    NavStateManager.isConnected)
            val primaryH = when {
                arrivalFresh && drivenLine != null ->
                    CarControlRail.IDLE_ARRIVAL_DRIVEN_H
                arrivalFresh || showStandaloneDrive ->
                    CarControlRail.IDLE_CARD_H
                else -> 0f
            }
            val primaryMinH =
                if (arrivalFresh && drivenLine != null)
                    CarControlRail.IDLE_ARRIVAL_DRIVEN_COMPACT_H
                else primaryH
            val cardLayout = CarControlRail.idleCardLayout(
                hudArea, minTop = area.top,
                primaryHeight = primaryH,
                primaryMinHeight = primaryMinH,
                hasSecondary = endVisible)
            val wmBandTop = hudArea.bottom - 36f
            cardLayout.primary?.let { rect ->
                if (rect.bottom >= wmBandTop)
                    idleBottomCardTop = idleBottomCardTop
                        ?.let { minOf(it, rect.top) } ?: rect.top
                if (arrivalFresh && arrival != null)
                    drawArrivalCard(canvas, rect, arrival,
                        drivenLine)
                else if (showStandaloneDrive && drive != null)
                    drawDriveSummaryCard(canvas, rect, drive)
            }
            cardLayout.secondary?.let { rect ->
                if (rect.bottom >= wmBandTop)
                    idleBottomCardTop = idleBottomCardTop
                        ?.let { minOf(it, rect.top) } ?: rect.top
                if (endTitle != null && endDest != null &&
                    endDetail != null)
                    drawEndRouteCard(canvas, rect, endState,
                        endTitle, endDest, endDetail)
            }
        }
        // Watermark last: above fallback ETA / idle bottom
        // card, skipped if that would land on gap content.
        val bottomAvoidTop = fallbackEtaTop ?: idleBottomCardTop
        val gapBottomOccupied = expanded ||
            ribbonSlot0Taken || noticeTarget != null ||
            (!statusVis && transientDrawn)
        val watermarkMinY = WatermarkPlacement.minY(
            hudArea, minTop = area.top, compact = compact,
            gapBottomOccupied = gapBottomOccupied,
            statusVisible = statusVis)
        drawMapWatermark(canvas, hudArea, bmpSource, hasBitmap,
            compact, avoidTop = bottomAvoidTop,
            minY = watermarkMinY)
    }

    private fun drawPerspectiveGrid(canvas: Canvas, w: Float, h: Float) {
        val horizonY = h * 0.15f
        val vpX = w * 0.5f

        // Perspective fan lines
        var x = -w * 0.5f
        while (x <= w * 1.5f) {
            canvas.drawLine(vpX, horizonY, x, h, paintGrid)
            x += 80f
        }
        // Horizontal depth lines
        var y = horizonY + 20f
        var step = 15f
        while (y < h) {
            canvas.drawLine(0f, y, w, y, paintGrid)
            y += step
            step *= 1.25f
        }
    }

    /**
     * Replicates the Google Maps 3D vehicle chevron:
     * - Outer soft cyan/blue pulsing glow
     * - Vibrant Google Blue disc with white rim
     * - Crisp white 3D triangle arrow with realistic depth bevel
     */
    private fun drawGoogleVehicleChevron(canvas: Canvas, cx: Float, cy: Float, rotationDeg: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(rotationDeg)

        // Outer soft glow halo (color set explicitly per circle: the hoisted
        // paint keeps the second color between frames)
        paintChevronGlow.color = 0x3338BDF8.toInt()
        canvas.drawCircle(0f, 0f, 34f, paintChevronGlow)

        paintChevronGlow.color = 0x551A73E8.toInt()
        canvas.drawCircle(0f, 0f, 25f, paintChevronGlow)

        // Core Google Blue circular disc
        canvas.drawCircle(0f, 0f, 20f, paintChevronDisc)

        // White rim
        canvas.drawCircle(0f, 0f, 20f, paintChevronRim)

        // 3D White Triangle Arrow
        // Left facet (bright white)
        val leftFacet = Path().apply {
            moveTo(0f, -14f)
            lineTo(-10f, 10f)
            lineTo(0f, 4f)
            close()
        }
        canvas.drawPath(leftFacet, paintChevronLeft)

        // Right facet (soft metallic gray for authentic 3D depth)
        val rightFacet = Path().apply {
            moveTo(0f, -14f)
            lineTo(10f, 10f)
            lineTo(0f, 4f)
            close()
        }
        canvas.drawPath(rightFacet, paintChevronRight)

        canvas.restore()
    }

    /**
     * Renders the signature Google Maps rounded blue pill with current street name
     * floating directly beneath the vehicle chevron (e.g. "[ NW 17th Ave ]").
     */
    private fun drawCurrentStreetPill(canvas: Canvas, cx: Float, cy: Float, streetIn: String) {
        // Cap width: puck now sits at 75% width, near the speed
        // cluster; long names must not run under it (review r1).
        val street = ellipsizeTo(streetIn, paintStreetText, 200f)
        val textWidth = paintStreetText.measureText(street)
        val pillW = textWidth + 26f
        val pillH = 26f
        val halfW = pillW / 2f
        val halfH = pillH / 2f

        val pillRect = RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)

        // Subtle drop shadow
        canvas.drawRoundRect(RectF(pillRect.left, pillRect.top + 2f, pillRect.right, pillRect.bottom + 2f), 13f, 13f, paintDropShadowSoft)

        // Pill background: Vibrant Google Maps Blue
        canvas.drawRoundRect(pillRect, 13f, 13f, paintStreetBg)

        // Thin subtle highlight border
        canvas.drawRoundRect(pillRect, 13f, 13f, paintStreetBorder)

        // Street name text
        canvas.drawText(street, cx, cy + 4.5f, paintStreetText)
    }


    private fun staleDataAgeMs(): Long? {
        val f = NavStateManager.evaluateFreshness()
        val ageMs = f.ageMs ?: return null
        return if (StaleDataPolicy.isStale(ageMs, f.transport))
            ageMs else null
    }

    private fun statusVisible(): Boolean =
        PhoneOnlyNav.connectionModeUiVisible(
            NavStateManager.savedBranchOrSync(),
            NavStateManager.connectionMode)

    /** One transient pill in the status-pill side slot.
     *  Returns true when drawn (slot taken). Skips when the
     *  side slot is too narrow to read, never clips. */
    private fun drawTransientPill(
        canvas: Canvas, area: CarVisibleArea, text: String,
        fallbackEtaTop: Float?, minTop: Float = area.top
    ): Boolean {
        val visible = statusVisible()
        val pill = if (visible) hitState.statusPillRect
            ?: CarControlRail.statusPillRect(area, minTop) else null
        val top = pill?.top ?: CarControlRail.statusSideSlotTop(
            area, minTop, visible)
        val pillH = minOf(StatusPillPlacement.PILL_H,
            pill?.height ?: StatusPillPlacement.PILL_H)
        if (top + pillH > area.bottom) return false
        if (!visible && top + pillH >
            CarControlRail.gapRect(area, minTop).bottom + 0.01f)
            return false
        if (fallbackEtaTop != null &&
            top + pillH > fallbackEtaTop - 4f) return false
        val left = if (pill != null) pill.right + CarControlRail.GAP
            else CarControlRail.statusSideSlotLeft(
                area, minTop, visible)
        val maxW = (CarControlRail.gapRect(area, minTop).right -
            left).coerceAtLeast(0f)
        if (maxW < CarControlRail.SIDE_SLOT_MIN_W) return false
        val padX = if (maxW < 120f) 10f else 16f
        val pillW = minOf(
            paintTransientText.measureText(text) + padX * 2f, maxW)
        railScratchRect.set(left, top, left + pillW, top + pillH)
        canvas.drawRoundRect(railScratchRect, 17f, 17f,
            paintTransientBg)
        val tfm = paintTransientText.fontMetrics
        canvas.drawText(
            ellipsizeTo(text, paintTransientText,
                (pillW - padX * 2f).coerceAtLeast(0f)),
            railScratchRect.left + padX,
            railScratchRect.centerY() -
                (tfm.ascent + tfm.descent) / 2f,
            paintTransientText)
        return true
    }

    /** Center-map clear-force-offroad button (Param, 2026-12-25):
     *  prominent center pill, only while forced offroad. */
    private fun drawClearOffroadPill(canvas: Canvas, w: Float, h: Float) {
        if (!NavStateManager.forcedOffroad) {
            clearOffroadRect = null
            return
        }
        val text = "Clear force offroad"
        val pillW = paintTransientText.measureText(text) + 48f
        val pillH = 52f
        val left = (w - pillW) / 2f
        val top = (h - pillH) / 2f
        railScratchRect.set(left, top, left + pillW, top + pillH)
        canvas.drawRoundRect(railScratchRect, 26f, 26f, paintTransientBg)
        val tfm = paintTransientText.fontMetrics
        canvas.drawText(
            text, left + 24f,
            railScratchRect.centerY() - (tfm.ascent + tfm.descent) / 2f,
            paintTransientText
        )
        clearOffroadRect = CarEtaRect(left, top, left + pillW, top + pillH)
    }

    /** "Rerouting…" pill, same 3 s window as phone banner. */
    private fun drawReroutingPill(
        canvas: Canvas, area: CarVisibleArea, active: Boolean,
        fallbackEtaTop: Float? = null, minTop: Float = area.top
    ): Boolean = active && drawTransientPill(
        canvas, area, "Rerouting…", fallbackEtaTop, minTop)

    /** "Ending route…" pill while End Route clear in flight. */
    private fun drawEndRoutePill(
        canvas: Canvas, area: CarVisibleArea, active: Boolean,
        fallbackEtaTop: Float? = null, minTop: Float = area.top
    ): Boolean = active && drawTransientPill(
        canvas, area, "Ending route…", fallbackEtaTop, minTop)

    /**
     * End Route confidence card on the surface (backlog #3): "Route
     * ended ✓" for 20 s after the comma confirms the clear, or the
     * stuck warning until it resolves. Same card style as the arrival
     * card; the caller stacks it below the arrival / drive-summary
     * card when one is showing.
     */
    private fun drawEndRouteCard(
        canvas: Canvas, cardRect: CarEtaRect,
        state: EndRouteConfidence.State,
        title: String, destName: String, detail: String
    ) {
        val left = cardRect.left
        val top = cardRect.top
        val cardW = cardRect.width
        val rect = RectF(left, top, cardRect.right, cardRect.bottom)
        canvas.drawRoundRect(RectF(rect.left, rect.top + 3f, rect.right, rect.bottom + 3f), 20f, 20f, paintDropShadow)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (state == EndRouteConfidence.State.STUCK) 0xF28C1D18.toInt() else 0xF21E1F20.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(rect, 20f, 20f, bgPaint)
        canvas.save()
        canvas.clipRect(rect)
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = 20f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFDADCE0.toInt()
            textSize = 15f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = HudTokens.SOUND_MUTED_GREY
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val textW = (cardW - 48f).coerceAtLeast(0f)
        canvas.drawText(ellipsizeTo(title, titlePaint, textW), left + 24f, top + 32f, titlePaint)
        canvas.drawText(ellipsizeTo(destName, subPaint, textW), left + 24f, top + 58f, subPaint)
        canvas.drawText(ellipsizeTo(detail, detailPaint, textW), left + 24f, top + 80f, detailPaint)
        canvas.restore()
    }

    /**
     * Arrival card on the surface, from the retained arrival summary:
     * shown for 20 s after the comma reports arrival when no new
     * destination is active — the car-screen counterpart of the
     * phone's arrival card (Feature 2).
     */
    private fun drawArrivalCard(
        canvas: Canvas, cardRect: CarEtaRect,
        summary: ArrivalSummary, driven: String?
    ) {
        val left = cardRect.left
        val top = cardRect.top
        val cardW = cardRect.width
        // Compact driven layout when idleCardLayout had to
        // fit the 4-line card into the ETA reserve (100px).
        val compactDriven = driven != null && cardRect.height <
            CarControlRail.IDLE_ARRIVAL_DRIVEN_H - 1f
        val rect = RectF(left, top, cardRect.right, cardRect.bottom)
        canvas.drawRoundRect(RectF(rect.left, rect.top + 3f, rect.right, rect.bottom + 3f), 20f, 20f, paintDropShadow)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xF21E1F20.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(rect, 20f, 20f, bgPaint)
        canvas.save()
        canvas.clipRect(rect)
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = 20f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFDADCE0.toInt()
            textSize = 15f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = HudTokens.SOUND_MUTED_GREY
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val textW = (cardW - 48f).coerceAtLeast(0f)
        canvas.drawText(ellipsizeTo("Arrived", titlePaint, textW), left + 24f, top + if (compactDriven) 24f else 32f, titlePaint)
        canvas.drawText(ellipsizeTo(summary.destinationName, subPaint, textW), left + 24f, top + if (compactDriven) 46f else 58f, subPaint)
        canvas.drawText(ellipsizeTo(summary.detailText(), detailPaint, textW), left + 24f, top + if (compactDriven) 68f else 80f, detailPaint)
        if (driven != null) {
            canvas.drawText(ellipsizeTo(driven, detailPaint, textW), left + 24f, top + if (compactDriven) 89f else 102f, detailPaint)
        }
        canvas.restore()
    }

    /**
     * Standalone drive-summary card on the surface (Day 5): shown for
     * 20 s after a trip ends with no fresh arrival — the End Route case,
     * where the phone shows its own "Drive summary" card and the head
     * unit previously showed nothing. Same card style as the arrival
     * card; every number comes from the tracker's real fixes.
     */
    private fun drawDriveSummaryCard(
        canvas: Canvas, cardRect: CarEtaRect,
        summary: DriveSummary
    ) {
        val left = cardRect.left
        val top = cardRect.top
        val cardW = cardRect.width
        val rect = RectF(left, top, cardRect.right, cardRect.bottom)
        canvas.drawRoundRect(RectF(rect.left, rect.top + 3f, rect.right, rect.bottom + 3f), 20f, 20f, paintDropShadow)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xF21E1F20.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(rect, 20f, 20f, bgPaint)
        canvas.save()
        canvas.clipRect(rect)
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = 20f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFDADCE0.toInt()
            textSize = 15f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = HudTokens.SOUND_MUTED_GREY
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val textW = (cardW - 48f).coerceAtLeast(0f)
        canvas.drawText(ellipsizeTo("Drive summary", titlePaint, textW), left + 24f, top + 32f, titlePaint)
        canvas.drawText(ellipsizeTo(summary.destinationName, subPaint, textW), left + 24f, top + 58f, subPaint)
        canvas.drawText(ellipsizeTo(summary.detailText(), detailPaint, textW), left + 24f, top + 80f, detailPaint)
        canvas.restore()
    }

    /** One warning ribbon pill in the left gap (slot 0
     *  below the cluster, slot 1 beside the status pill;
     *  compact below the host bar). Returns true when
     *  drawn. Skipped when it would overlap the fallback
     *  ETA pill or leave the gap. */
    private fun drawWarningRibbon(
        canvas: Canvas, area: CarVisibleArea, index: Int,
        text: String, bgPaint: Paint, compact: Boolean = false,
        fallbackEtaTop: Float? = null,
        minTop: Float = area.top,
        slot0Taken: Boolean = false,
        sideSlotTaken: Boolean = false
    ): Boolean {
        val slot = if (compact) index
            else if (!slot0Taken) 0 else 1
        if (!compact && slot > 0 && sideSlotTaken) return false
        val top: Float
        val left: Float
        val maxW: Float
        if (compact) {
            top = StatusPillPlacement.ribbonTop(
                area, slot, compact = true, minTop = minTop)
            left = StatusPillPlacement.ribbonLeft(
                area, compact = true, minTop = minTop, index = slot)
            maxW = StatusPillPlacement.ribbonMaxWidth(
                area, compact = true, minTop = minTop, index = slot)
        } else {
            val gap = CarControlRail.gapRect(area, minTop)
            val ribbon = CarControlRail.ribbonRect(
                area, slot, minTop, statusVisible())
            if (ribbon.top + StatusPillPlacement.RIBBON_H >
                gap.bottom + 0.01f) return false
            top = ribbon.top
            left = ribbon.left
            maxW = ribbon.width
        }
        if (top + StatusPillPlacement.RIBBON_H > area.bottom)
            return false
        if (fallbackEtaTop != null &&
            top + StatusPillPlacement.RIBBON_H > fallbackEtaTop)
            return false
        if (maxW < CarControlRail.SIDE_SLOT_MIN_W) return false
        val padX = if (maxW < 120f) 10f else 16f
        val fitted = ellipsizeTo(text, paintStaleText,
            (maxW - padX * 2f).coerceAtLeast(0f))
        val pillW = min(
            paintStaleText.measureText(fitted) + padX * 2f, maxW)
        railScratchRect.set(left, top, left + pillW,
            top + StatusPillPlacement.RIBBON_H)
        canvas.drawRoundRect(railScratchRect, 17f, 17f, bgPaint)
        canvas.drawText(fitted, railScratchRect.centerX(),
            top + 20f, paintStaleText)
        return true
    }

    /** RouteSync out-of-sync ribbon (magenta, matching the
     *  comma route), below the stale ribbon's slot. */
    private fun drawRouteSyncRibbon(
        canvas: Canvas, area: CarVisibleArea,
        compact: Boolean = false,
        fallbackEtaTop: Float? = null,
        minTop: Float = area.top,
        slot0Taken: Boolean = false,
        sideSlotTaken: Boolean = false
    ): Boolean {
        if (!NavStateManager.routeSyncOutOfSync) return false
        val text = NavStateManager.routeSyncMessage ?: return false
        return drawWarningRibbon(
            canvas, area, index = 1, text = text,
            bgPaint = paintRouteSyncBg, compact = compact,
            fallbackEtaTop = fallbackEtaTop, minTop = minTop,
            slot0Taken = slot0Taken,
            sideSlotTaken = sideSlotTaken)
    }

    private fun drawStaleDataRibbon(
        canvas: Canvas, area: CarVisibleArea, ageMs: Long,
        compact: Boolean = false,
        fallbackEtaTop: Float? = null,
        minTop: Float = area.top
    ): Boolean {
        // Staleness is graded per transport (StaleDataPolicy,
        // layer 2): a healthy Bluetooth bridge cycle takes
        // seconds, so the flat 5 s rule cried wolf on a
        // working Bluetooth link (Param's photo, 2026-11-06).
        val ageText = StaleDataPolicy.ageText(ageMs)
        return drawWarningRibbon(
            canvas, area, index = 0,
            text = "⚠ STALE DATA — last update $ageText ago",
            bgPaint = paintStaleBg, compact = compact,
            fallbackEtaTop = fallbackEtaTop, minTop = minTop)
    }

    private fun drawMapWatermark(
        canvas: Canvas,
        area: CarVisibleArea,
        source: BitmapSource,
        hasBitmap: Boolean,
        compact: Boolean = false,
        avoidTop: Float? = null,
        minY: Float = area.top + 14f
    ) {
        // Attribution follows the tile source actually on screen (review B4);
        // the no-bitmap grid fallback shows none. Compact mode keeps a
        // minimal credit (B1, 2026-12-12): the tiles are still on
        // screen in split-screen, so hiding the attribution entirely
        // was a licence/ToS risk, not a controls preference.
        if (!hasBitmap) return
        val text = when (source) {
            BitmapSource.COMMA_LOCAL -> if (compact) "⚡ Comma" else "⚡ Comma Local Storage"
            BitmapSource.MAPBOX -> if (compact) "© Mapbox © OSM" else "© Mapbox © OpenStreetMap"
            BitmapSource.OSM -> if (compact) "© OSM" else "© OpenStreetMap contributors"
            BitmapSource.NONE -> return
        }
        // Width clamped clear of the bottom-right speed cluster
        // in both modes (attribution must not run under it).
        val clusterLeft = SpeedHudPlacement.clusterLeft(area, compact)
        if (compact) {
            // Bottom-left, above the compact ETA pill's slot
            // (bottom-16, 30 tall) so the two never clash.
            val maxW = (clusterLeft - 10f - (area.left + 10f)).coerceAtLeast(0f)
            val fitted = ellipsizeTo(text, paintWatermarkCompact, maxW)
            WatermarkPlacement.baselineY(area, avoidTop, minY)
                ?.let { y ->
                    canvas.drawText(fitted, area.left + 10f, y,
                        paintWatermarkCompact)
                }
            return
        }
        // Attribution bottom-left too — only speed limit +
        // current speed sit on the right. Above the fallback
        // ETA pill's slot so the two never clash.
        // Bottom-left at the surface edge, not at the
        // host-card inset (that is mid-screen).
        val left = if (area.hostCardInset) CarControlRail.EDGE
            else area.left + CarControlRail.EDGE
        val fitted = ellipsizeTo(
            text, paintWatermark, (clusterLeft - 10f - left).coerceAtLeast(0f)
        )
        WatermarkPlacement.baselineY(area, avoidTop, minY)
            ?.let { y ->
                canvas.drawText(fitted, left, y, paintWatermark)
            }
    }

    /** Pure watermark geometry (unit-tested): baseline must
     *  clear the left-gap bottom (expanded More panel / slot-0
     *  ribbon / notice, else collapsed cluster) in every
     *  non-compact frame — nav fallback-ETA and host-ETA
     *  frames included, not only idle bottom-card frames. */
    internal object WatermarkPlacement {
        fun minY(
            hudArea: CarVisibleArea,
            minTop: Float,
            compact: Boolean,
            gapBottomOccupied: Boolean,
            statusVisible: Boolean = true
        ): Float {
            val topFloor = hudArea.top + 14f
            if (compact) return topFloor
            val gapClearY = if (gapBottomOccupied)
                CarControlRail.gapRect(hudArea, minTop).bottom + 12f
            else CarControlRail.collapsedBottom(
                hudArea, minTop, statusVisible) + 12f
            return maxOf(topFloor, gapClearY)
        }

        fun baselineY(
            area: CarVisibleArea,
            avoidTop: Float?,
            minY: Float
        ): Float? {
            val y = avoidTop?.let { it - 8f }
                ?: (area.bottom - 20f)
            return if (y >= minY) y else null
        }
    }

    /**
     * Left-gap controls (Param, 2026-12-19): status pill
     * (transport/Net/GPS once) + Recenter/Mute/More row
     * between host turn card and ETA bar; More panel fills
     * the same gap. NavScreen hit-tests the same rects.
     */
    private fun journalBlinkerBsmHiddenState(bogalaOn: Boolean) {
        val key = if (bogalaOn) 2L else 1L
        if (lastBlinkerBsmJournalKey.getAndSet(key) == key) return
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            if (bogalaOn) {
                "car blinker/BSM hidden: state=null (stale/no data/all unknown)"
            } else {
                "car blinker/BSM hidden: state=null (Param Connect (beta) toggle off)"
            }
        )
    }

    private fun journalBlinkerBsmHiddenRects(
        area: CarVisibleArea, compact: Boolean
    ) {
        val w = if (area.width.isFinite()) {
            area.width.roundToInt().coerceIn(0, 0xFFFF)
        } else 0
        val h = if (area.height.isFinite()) {
            area.height.roundToInt().coerceIn(0, 0xFFFF)
        } else 0
        val key = (3L shl 56) or
            ((if (compact) 1L else 0L) shl 48) or
            ((if (area.hostCardInset) 1L else 0L) shl 47) or
            (w.toLong() shl 16) or h.toLong()
        if (lastBlinkerBsmJournalKey.getAndSet(key) == key) return
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "car blinker/BSM hidden: rects=null (surface too narrow/short " +
                "w=$w h=$h compact=$compact hostInset=${area.hostCardInset})"
        )
    }

    private fun journalBlinkerBsmDrawn(
        state: BlinkerBsm.State, compact: Boolean
    ) {
        val key = (4L shl 56) or
            ((if (compact) 1L else 0L) shl 48) or
            (state.blinkerLeft.ordinal.toLong() shl 6) or
            (state.blinkerRight.ordinal.toLong() shl 4) or
            (state.bsmLeft.ordinal.toLong() shl 2) or
            state.bsmRight.ordinal.toLong()
        if (lastBlinkerBsmJournalKey.getAndSet(key) == key) return
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "car blinker/BSM drawn (${if (compact) "compact" else "full"}): " +
                "indL=${state.blinkerLeft} indR=${state.blinkerRight} " +
                "bsmL=${state.bsmLeft} bsmR=${state.bsmRight}"
        )
    }

    /**
     * Blinker/BSM corner badges: left just right of the
     * host TBT banner top area, right in the top-right
     * corner. Nothing drawn when toggle off/stale/no room.
     */
    private fun drawBlinkerBsmCorners(
        canvas: Canvas, area: CarVisibleArea,
        minTop: Float = area.top, compact: Boolean = false
    ) {
        val state = NavStateManager.blinkerBsmState()
        if (state == null) {
            journalBlinkerBsmHiddenState(
                NavStateManager.bogalaConnectEnabled
            )
            return
        }
        val corners = if (compact) {
            CarControlRail.blinkerBsmCompactRects(area, minTop)
        } else {
            CarControlRail.blinkerBsmCornerRects(area, minTop)
        }
        if (corners == null) {
            journalBlinkerBsmHiddenRects(area, compact)
            return
        }
        journalBlinkerBsmDrawn(state, compact)
        // One timestamp both badges: hazard never splits
        // across a blink edge (review r6).
        val nowMs = System.currentTimeMillis()
        val formFactor = if (compact) HudTokens.FormFactor.CAR_COMPACT
            else HudTokens.FormFactor.CAR_FULL
        railScratchRect.set(
            corners.left.left, corners.left.top,
            corners.left.right, corners.left.bottom
        )
        blinkerBsmPainter.drawCorner(
            canvas, railScratchRect, left = true, state, nowMs, formFactor
        )
        railScratchRect.set(
            corners.right.left, corners.right.top,
            corners.right.right, corners.right.bottom
        )
        blinkerBsmPainter.drawCorner(
            canvas, railScratchRect, left = false, state, nowMs, formFactor
        )
    }

    private fun drawNoticePill(
        canvas: Canvas, area: CarVisibleArea, compact: Boolean,
        expanded: Boolean, text: String?,
        slot0Taken: Boolean, minTop: Float = area.top
    ) {
        // Safety ribbon in slot 0 wins over the idle notice.
        if (text.isNullOrBlank() || compact || expanded ||
            slot0Taken) {
            noticeTarget = null; return
        }
        val slot = CarControlRail.noticeRect(
            area, minTop, statusVisible())
        if (slot == null) {
            noticeTarget = null; return
        }
        noticeTextPaint.textSize =
            minOf(17f, slot.height * 0.52f)
        val label = ellipsizeTo(
            text, noticeTextPaint, slot.width - 64f)
        val pillW = minOf(
            noticeTextPaint.measureText(label) + 64f, slot.width)
        railScratchRect.set(slot.left, slot.top,
            slot.left + pillW, slot.bottom)
        canvas.drawRoundRect(railScratchRect,
            slot.height / 2f, slot.height / 2f, noticeBgPaint)
        val fm = noticeTextPaint.fontMetrics
        val baseline = railScratchRect.centerY() -
            (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, railScratchRect.left + 18f,
            baseline, noticeTextPaint)
        canvas.drawText("✕", railScratchRect.right - 34f,
            baseline, noticeTextPaint)
        val prev = noticeTarget
        if (prev == null || prev.text != text ||
            prev.rect.left != railScratchRect.left ||
            prev.rect.top != railScratchRect.top ||
            prev.rect.right != railScratchRect.right ||
            prev.rect.bottom != railScratchRect.bottom) {
            noticeTarget = NoticeHitTarget(
                CarEtaRect(railScratchRect.left,
                    railScratchRect.top, railScratchRect.right,
                    railScratchRect.bottom), text)
        }
    }

    private fun drawControlRail(
        canvas: Canvas,
        area: CarVisibleArea,
        isNorthUp: Boolean,
        navigating: Boolean = false,
        expanded: Boolean = false,
        minTop: Float = area.top,
        recenterActive: Boolean = false,
        internet: CommaInternetState.State =
            CommaInternetState.State.UNKNOWN,
        destName: String? = null
    ) {
        // No comma: no connection-mode status pill/label or
        // its Net/GPS hit areas on car (Param, 2026-12-30).
        val statusVisible = statusVisible()
        // Cached hit geometry: rebuild only when geometry /
        // mode inputs change, not every render frame.
        val hitChanged = cachedHitArea != area ||
            cachedHitMinTop != minTop ||
            cachedHitNav != navigating ||
            cachedHitExpanded != expanded ||
            cachedHitStatusVisible != statusVisible
        val curHit = if (hitChanged) {
            val built = ControlHitState(
                railRects = CarControlRail.rects(
                    area, navigating, minTop, expanded,
                    statusVisible),
                statusRects = if (expanded || !statusVisible)
                    emptyList()
                    else CarControlRail.statusRects(area, minTop),
                statusPillRect = if (expanded || !statusVisible)
                    null
                    else CarControlRail.statusPillRect(
                        area, minTop),
                morePanelRect = if (expanded)
                    CarControlRail.morePanelRect(
                        area, navigating, minTop) else null,
                moreExpanded = expanded)
            cachedHitArea = area
            cachedHitMinTop = minTop
            cachedHitNav = navigating
            cachedHitExpanded = expanded
            cachedHitStatusVisible = statusVisible
            hitState = built
            built
        } else hitState

        val ccOfflineChip = NavStateManager.commaConnectOfflineChip()
        val transportLabel = if (!statusVisible) {
            ""
        } else if (ccOfflineChip.show) {
            ccOfflineChip.carText
        } else when (NavStateManager.connectionMode) {
            CommaClient.MODE_COMMA_CONNECT -> "Comma Connect"
            SunnyBle.MODE -> "Bluetooth"
            else -> when (NavStateManager.activeTransport) {
                NavStateManager.TransportType.BLUETOOTH -> "Bluetooth"
                NavStateManager.TransportType.CLOUD -> "Galaxy Cloud"
                else -> "Local"
            }
        }
        val transportOk = NavStateManager.isConnected
        val gpsOk = PhoneGpsFeeder.isSharingNow
        // Primitive journal gate: no per-frame string building
        // unless layout/status actually changed (review r2).
        var layoutHash = area.left.toInt().toLong() * 31 +
            minTop.toInt()
        layoutHash = layoutHash * 31 + area.right.toInt()
        layoutHash = layoutHash * 31 + area.top.toInt()
        layoutHash = layoutHash * 31 +
            area.hostCardInset.hashCode()
        layoutHash = layoutHash * 31 + navigating.hashCode()
        layoutHash = layoutHash * 31 + expanded.hashCode()
        layoutHash = layoutHash * 31 +
            NavStateManager.activeTransport.ordinal
        layoutHash = layoutHash * 31 + transportLabel.hashCode()
        layoutHash = layoutHash * 31 + transportOk.hashCode()
        layoutHash = layoutHash * 31 + internet.ordinal
        layoutHash = layoutHash * 31 + gpsOk.hashCode()
        layoutHash = layoutHash * 31 + statusVisible.hashCode()
        layoutHash = layoutHash * 31 + area.bottom.toInt()
        if (layoutHash != lastJournaledRailHash) {
            lastJournaledRailHash = layoutHash
            val pillForLog = if (statusVisible)
                curHit.statusPillRect
                    ?: CarControlRail.statusPillRect(area, minTop)
            else null
            statusSummaryState = if (statusVisible)
                "transport=$transportLabel" +
                " connected=$transportOk" +
                " net=${internet.name.lowercase()}" +
                " gpsSharing=$gpsOk moreExpanded=$expanded"
            else "statusPill=hidden-no-comma moreExpanded=$expanded"
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "car layout=left-gap primary=Recenter,Mute,More " +
                    "gap=${CarControlRail.gapRect(area, minTop).let { "${it.left.toInt()},${it.top.toInt()}-${it.right.toInt()},${it.bottom.toInt()}" }} " +
                    "middleRight=route+speeds only hostXOnly=true " +
                    (if (statusVisible)
                        "gpsNet=statusPillOnce " +
                        "statusPill=${pillForLog!!.left.toInt()},${pillForLog.top.toInt()}-" +
                        "${pillForLog.right.toInt()},${pillForLog.bottom.toInt()} "
                    else "statusPill=hidden-no-comma ") +
                    statusSummaryState +
                    (curHit.morePanelRect?.let {
                        " morePanel=${it.left.toInt()},${it.top.toInt()}-" +
                            "${it.right.toInt()},${it.bottom.toInt()}"
                    } ?: ""))
        }

        curHit.statusPillRect?.let { pill ->
            drawStatusPill(canvas, pill, transportLabel,
                transportOk, internet, gpsOk)
        }
        val panelScale = curHit.morePanelRect?.let { panel ->
            drawMorePanel(canvas, panel, navigating, destName)
        } ?: 1f
        val soundMode = NavStateManager.appContext?.let {
            VoiceGuidancePrefs.mode(it)
        } ?: VoiceGuidancePrefs.SoundMode.UNMUTE
        for (rect in curHit.railRects) {
            drawRailButton(canvas, rect, expanded, panelScale,
                isNorthUp, recenterActive, soundMode)
        }
    }

    /** Status pill: transport / Net / GPS once only;
     *  Net/GPS segments tappable, transport status only. */
    private fun drawStatusPill(
        canvas: Canvas, pill: CarEtaRect,
        transportLabel: String, transportOk: Boolean,
        internet: CommaInternetState.State, gpsOk: Boolean
    ) {
        val labelPaint = paintRailLabel
        railScratchRect.set(pill.left, pill.top,
            pill.right, pill.bottom)
        railShadowRect.set(pill.left, pill.top + 2f,
            pill.right, pill.bottom + 2f)
        val radius = railScratchRect.height() / 2f
        canvas.drawRoundRect(railShadowRect, radius, radius,
            paintDropShadowSoft)
        canvas.drawRoundRect(railScratchRect, radius, radius,
            paintRailBg)
        canvas.drawRoundRect(railScratchRect, radius, radius,
            paintRailBorder)
        val segCount = CarControlRail.STATUS_BUTTONS.size
        val segW = railScratchRect.width() / segCount
        val pillScale = minOf(
            railScratchRect.height() /
                CarControlRail.STATUS_PILL_H,
            railScratchRect.width() /
                CarControlRail.STATUS_PILL_W)
        labelPaint.textSize = 14f * pillScale
        labelPaint.textAlign = Paint.Align.LEFT
        labelPaint.getFontMetrics(railFontMetrics)
        val textY = railScratchRect.centerY() -
            (railFontMetrics.ascent + railFontMetrics.descent) / 2f
        for (i in 0 until segCount) {
            val segLabel: String
            val segColor: Int
            when (i) {
                0 -> {
                    segLabel = transportLabel
                    segColor = if (transportOk)
                        0xFF34A853.toInt() else 0xFFEA4335.toInt()
                }
                1 -> {
                    segLabel = "Net"
                    segColor = when (internet) {
                        CommaInternetState.State.ONLINE ->
                            0xFF34A853.toInt()
                        CommaInternetState.State.OFFLINE ->
                            0xFFEA4335.toInt()
                        CommaInternetState.State.UNKNOWN ->
                            HudTokens.SOUND_MUTED_GREY
                    }
                }
                else -> {
                    segLabel = "GPS"
                    segColor = if (gpsOk) 0xFF34A853.toInt()
                        else HudTokens.SOUND_MUTED_GREY
                }
            }
            val segLeft = railScratchRect.left + i * segW
            paintRailDot.color = segColor
            canvas.drawCircle(segLeft + 14f * pillScale,
                railScratchRect.centerY(), 5f * pillScale,
                paintRailDot)
            canvas.drawText(
                ellipsizeTo(segLabel, labelPaint,
                    (segW - 26f * pillScale).coerceAtLeast(0f)),
                segLeft + 24f * pillScale, textY, labelPaint)
        }
        // Dividers: Net/GPS segments are tappable.
        for (i in 1 until segCount) {
            val x = railScratchRect.left + i * segW
            canvas.drawLine(x, railScratchRect.top + 8f * pillScale,
                x, railScratchRect.bottom - 8f * pillScale,
                paintRailBorder)
        }
        if (NavStateManager.softwareUpdateReady) {
            paintRailDot.color = 0xFFFBBC04.toInt()
            canvas.drawCircle(railScratchRect.right - 8f * pillScale,
                railScratchRect.top + 8f * pillScale,
                4f * pillScale, paintRailDot)
        }
        labelPaint.textAlign = Paint.Align.CENTER
    }

    /** More panel background + destination/stops header
     *  (preserves the old More toast info, now visible in
     *  the panel). Returns panel scale. */
    private fun drawMorePanel(
        canvas: Canvas, panel: CarEtaRect,
        navigating: Boolean, destName: String?
    ): Float {
        railScratchRect.set(panel.left, panel.top,
            panel.right, panel.bottom)
        railShadowRect.set(panel.left, panel.top + 2f,
            panel.right, panel.bottom + 2f)
        canvas.drawRoundRect(railShadowRect, 18f, 18f,
            paintDropShadowSoft)
        canvas.drawRoundRect(railScratchRect, 18f, 18f,
            paintRailBg)
        canvas.drawRoundRect(railScratchRect, 18f, 18f,
            paintRailBorder)
        val scaleX = railScratchRect.width() /
            CarControlRail.panelNaturalWidth()
        val scaleY = railScratchRect.height() /
            CarControlRail.panelNaturalHeight(navigating)
        val panelScale = minOf(scaleX, scaleY)
        if (navigating) {
            // Cached 2-line header: WaypointQueue.peek parses
            // prefs JSON, never per frame (review r3).
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (cachedMoreHeaderDest != destName ||
                nowMs - cachedMoreHeaderAtMs > 5_000L) {
                val stops = NavStateManager.appContext?.let {
                    WaypointQueue.peek(it)
                } ?: emptyList()
                cachedMoreHeader =
                    "To ${destName ?: "destination"}" to
                        if (stops.isEmpty()) ""
                        else "Next: " + stops.joinToString(" → ") {
                            it.name }
                cachedMoreHeaderDest = destName
                cachedMoreHeaderAtMs = nowMs
            }
            val headerBandH = (CarControlRail.PANEL_PAD +
                CarControlRail.PANEL_HEADER_H) * scaleY
            val closeReserve = CarControlRail.moreCloseWidth(
                railScratchRect.width(), scaleX)
            val labelPaint = paintRailLabel
            labelPaint.textAlign = Paint.Align.LEFT
            // Readable floor on 800x480 (was ~9.7px).
            labelPaint.textSize = maxOf(11f, 13f * panelScale)
                .coerceAtMost(headerBandH * 0.36f)
            val headerW = (railScratchRect.width() -
                closeReserve - 16f * scaleX).coerceAtLeast(0f)
            val line1Y = railScratchRect.top +
                labelPaint.textSize + 4f * scaleY
            canvas.drawText(
                ellipsizeTo(cachedMoreHeader.first, labelPaint,
                    headerW),
                railScratchRect.left + 10f * scaleX,
                line1Y, labelPaint)
            if (cachedMoreHeader.second.isNotEmpty()) {
                canvas.drawText(
                    ellipsizeTo(cachedMoreHeader.second,
                        labelPaint, headerW),
                    railScratchRect.left + 10f * scaleX,
                    line1Y + labelPaint.textSize + 3f * scaleY,
                    labelPaint)
            }
            labelPaint.textAlign = Paint.Align.CENTER
        }
        return panelScale
    }

    /** One rail button: collapsed square rect, or expanded
     *  full-cell hit rect with circle+label drawn inside. */
    private fun drawRailButton(
        canvas: Canvas, rect: CarRailRect, expanded: Boolean,
        panelScale: Float, isNorthUp: Boolean,
        recenterActive: Boolean,
        soundMode: VoiceGuidancePrefs.SoundMode
    ) {
        val glyphPaint = paintRailGlyph.apply {
            color = Color.WHITE; textAlign = Paint.Align.CENTER
        }
        val strokePaint = paintRailStroke.apply {
            color = Color.WHITE; strokeWidth = 3f
        }
        val labelPaint = paintRailLabel.apply {
            textAlign = Paint.Align.CENTER
        }
        val boxW = rect.right - rect.left
        val boxH = rect.bottom - rect.top
        val cx = (rect.left + rect.right) / 2f
        val cy: Float
        val circleD: Float
        if (expanded && rect.button == CarRailButton.MORE) {
            circleD = (minOf(boxW, boxH) - 6f * panelScale)
                .coerceAtLeast(8f)
            cy = (rect.top + rect.bottom) / 2f
        } else if (expanded) {
            val labelSize = maxOf(10.5f, minOf(12f, boxW * 0.17f))
                .let { if (boxH < 36f) minOf(it, boxH * 0.28f)
                    else it }
            labelPaint.textSize = labelSize
            circleD = minOf(
                CarControlRail.PANEL_BUTTON * panelScale,
                (boxW - 4f).coerceAtLeast(8f),
                (boxH - labelSize - 5f).coerceAtLeast(8f))
            cy = rect.top + 2f + circleD / 2f
        } else {
            circleD = boxW
            cy = (rect.top + rect.bottom) / 2f
        }
        val r = circleD / 2f
        // More button highlighted while its panel is open.
        val btnBg = if (rect.button == CarRailButton.MORE &&
            expanded) paintRailMoreActiveBg else paintRailBg
        canvas.drawCircle(cx, cy + 2f, r, paintDropShadowSoft)
        canvas.drawCircle(cx, cy, r, btnBg)
        canvas.drawCircle(cx, cy, r, paintRailBorder)
        val buttonLabel =
            if (rect.button == CarRailButton.MUTE) {
                soundMode.shortLabel
            } else {
                CarControlRail.label(rect.button)
            }
        if (!(expanded && rect.button == CarRailButton.MORE)) {
            if (expanded) {
                canvas.drawText(
                    ellipsizeTo(
                        buttonLabel,
                        labelPaint, (boxW - 4f).coerceAtLeast(0f)),
                    cx, rect.bottom - 3f, labelPaint)
            } else {
                val scale = boxW / CarControlRail.BUTTON
                labelPaint.textSize = minOf(12f,
                    maxOf(10.5f * scale, boxW * 0.24f)).let {
                        if (boxW < 32f) minOf(it, boxW * 0.30f)
                        else it }
                val cellMaxW =
                    CarControlRail.PRIMARY_CELL_W * scale - 4f
                canvas.drawText(
                    ellipsizeTo(
                        buttonLabel,
                        labelPaint, cellMaxW.coerceAtLeast(0f)),
                    cx, rect.bottom + labelPaint.textSize,
                    labelPaint)
            }
        }
        glyphPaint.textSize = circleD * 0.46f
        glyphPaint.color = Color.WHITE
        strokePaint.color = Color.WHITE
        when (rect.button) {
            CarRailButton.HOME,
            CarRailButton.GLOBE,
            CarRailButton.SATELLITE -> Unit // status pill only
            CarRailButton.MUTE -> {
                railScratchPath.reset()
                railScratchPath.apply {
                    moveTo(cx - r * 0.45f, cy - r * 0.18f)
                    lineTo(cx - r * 0.15f, cy - r * 0.18f)
                    lineTo(cx + r * 0.15f, cy - r * 0.42f)
                    lineTo(cx + r * 0.15f, cy + r * 0.42f)
                    lineTo(cx - r * 0.15f, cy + r * 0.18f)
                    lineTo(cx - r * 0.45f, cy + r * 0.18f)
                    close()
                }
                paintRailDot.color =
                    if (soundMode ==
                        VoiceGuidancePrefs.SoundMode.MUTE) {
                        HudTokens.SOUND_MUTED_GREY
                    } else Color.WHITE
                canvas.drawPath(railScratchPath, paintRailDot)
                if (soundMode !=
                    VoiceGuidancePrefs.SoundMode.MUTE) {
                    // Unmute 2 waves, Alerts only 1 amber wave
                    // + dot: Alert must not look like Mute.
                    strokePaint.color =
                        if (soundMode ==
                            VoiceGuidancePrefs.SoundMode.ALERT) {
                            HudTokens.SOUND_ALERT_AMBER_NIGHT
                        } else Color.WHITE
                    for (i in 1..soundMode.waveCount) {
                        val rr = r * (0.22f + i * 0.20f)
                        railScratchRect.set(
                            cx + r * 0.15f - rr, cy - rr,
                            cx + r * 0.15f + rr, cy + rr)
                        canvas.drawArc(railScratchRect, -50f,
                            100f, false, strokePaint)
                    }
                    if (soundMode ==
                        VoiceGuidancePrefs.SoundMode.ALERT) {
                        paintRailDot.color = HudTokens.SOUND_ALERT_AMBER_NIGHT
                        canvas.drawCircle(cx + r * 0.52f,
                            cy - r * 0.52f, r * 0.14f,
                            paintRailDot)
                    }
                } else {
                    strokePaint.color = 0xFFEA4335.toInt()
                    canvas.drawLine(
                        cx + r * 0.25f, cy - r * 0.3f,
                        cx + r * 0.55f, cy + r * 0.3f, strokePaint
                    )
                    canvas.drawLine(
                        cx + r * 0.55f, cy - r * 0.3f,
                        cx + r * 0.25f, cy + r * 0.3f, strokePaint
                    )
                }
            }
            CarRailButton.COMPASS -> {
                glyphPaint.color = if (isNorthUp) {
                    0xFF8AB4F8.toInt()
                } else Color.WHITE
                canvas.drawText(
                    if (isNorthUp) "N" else "↑", cx, cy + r * 0.34f, glyphPaint
                )
            }
            CarRailButton.RECENTER -> {
                // Target glyph (Param, 2026-12-14: re-center
                // button was missing on car); blue while the
                // view is deviated from vehicle/default zoom.
                strokePaint.color = if (recenterActive) 0xFF8AB4F8.toInt()
                    else Color.WHITE
                canvas.drawCircle(cx, cy, r * 0.42f, strokePaint)
                glyphPaint.color = strokePaint.color
                canvas.drawCircle(cx, cy, r * 0.13f, glyphPaint)
                canvas.drawLine(cx, cy - r * 0.78f, cx, cy - r * 0.55f, strokePaint)
                canvas.drawLine(cx, cy + r * 0.55f, cx, cy + r * 0.78f, strokePaint)
                canvas.drawLine(cx - r * 0.78f, cy, cx - r * 0.55f, cy, strokePaint)
                canvas.drawLine(cx + r * 0.55f, cy, cx + r * 0.78f, cy, strokePaint)
                glyphPaint.color = Color.WHITE
                strokePaint.color = Color.WHITE
            }
            CarRailButton.ZOOM_IN ->
                canvas.drawText("+", cx, cy + r * 0.34f, glyphPaint)
            CarRailButton.ZOOM_OUT ->
                canvas.drawText("−", cx, cy + r * 0.34f, glyphPaint)
            CarRailButton.ALTERNATE_ROUTES -> {
                railScratchPath.reset()
                railScratchPath.apply {
                    moveTo(cx, cy + r * 0.5f); lineTo(cx, cy - r * 0.05f)
                    quadTo(cx, cy - r * 0.4f, cx - r * 0.4f, cy - r * 0.4f)
                    moveTo(cx, cy - r * 0.05f)
                    quadTo(cx, cy - r * 0.4f, cx + r * 0.4f, cy - r * 0.4f)
                }
                canvas.drawPath(railScratchPath, strokePaint)
                canvas.drawCircle(cx - r * 0.4f, cy - r * 0.48f, r * 0.14f, glyphPaint)
                canvas.drawCircle(cx + r * 0.4f, cy - r * 0.48f, r * 0.14f, glyphPaint)
            }
            CarRailButton.SEARCH -> {
                canvas.drawCircle(cx - r * 0.12f, cy - r * 0.12f, r * 0.34f, strokePaint)
                canvas.drawLine(cx + r * 0.14f, cy + r * 0.14f,
                    cx + r * 0.48f, cy + r * 0.48f, strokePaint)
            }
            CarRailButton.PIN -> {
                canvas.drawCircle(cx, cy - r * 0.18f, r * 0.32f, strokePaint)
                railScratchPath.reset()
                railScratchPath.apply {
                    moveTo(cx - r * 0.28f, cy + r * 0.05f)
                    lineTo(cx + r * 0.28f, cy + r * 0.05f)
                    lineTo(cx, cy + r * 0.55f); close()
                }
                canvas.drawPath(railScratchPath, glyphPaint)
            }
            CarRailButton.MORE ->
                canvas.drawText(if (expanded) "✕" else "···",
                    cx, cy + r * 0.3f, glyphPaint)
        }
    }

    /**
     * I-49/I-35: fallback ETA pill, bottom-left inside the visible
     * area, shown only while a destination is active but no real
     * distance+ETA pair backs the host's destination card — the
     * state where the ETA vanishes entirely under NF-2 host-only
     * rendering. Whatever partial truth exists is shown (minutes and
     * arrival from the same instant, I-43, and/or distance);
     * with neither, the pill still names the destination and says
     * the ETA is unknown instead of showing nothing.
     */
    private fun drawFallbackEtaPill(
        canvas: Canvas,
        area: CarVisibleArea,
        dest: NavDestination,
        route: RouteOption?,
        gps: GpsPosition?,
        speedMs: Double,
        compact: Boolean = false,
        surfaceW: Float = area.right,
        hostEstimatePresent: Boolean = true
    ): Float? {
        // Single source (review 2026-12-15): NavScreen tracks
        // whether the returned host template carries a
        // TravelEstimate. Gate FIRST — no RouteProgress/
        // GuidanceMath per frame on normal host-ETA frames, and
        // pill/host can never both show or both vanish.
        if (!CarCompactMode.surfaceEtaFallbackVisible(hostEstimatePresent)) {
            lastJournaledEtaFallback = null
            return null
        }
        val pkt = NavStateManager.latestPacket
        val guidanceGps = NavStateManager.currentGps ?: pkt?.gps ?: gps
        val progress = if (route != null && guidanceGps != null) {
            RouteProgress.compute(route.points, guidanceGps.latitude, guidanceGps.longitude)
        } else {
            null
        }
        val guidance = GuidanceMath.compute(
            GuidanceMath.Input.fromState(
                effNav = NavStateManager.getEffectiveManeuver(pkt),
                nav = pkt?.nav,
                route = route,
                dest = dest,
                gps = guidanceGps,
                rawSpeedMs = pkt?.speedMs?.takeIf { it.isFinite() && it > 0.0 } ?: NavStateManager.speedMs.takeIf { it.isFinite() && it > 0.0 } ?: speedMs.takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
                progress = progress
            )
        )
        val totalMiles = guidance.totalDistanceMiles
            ?: guidance.totalDistanceM?.let { it * Units.METERS_TO_MILES }
        val etaSeconds = guidance.totalEtaSeconds

        val nowMs = System.currentTimeMillis()
        // Locked ETA card rows (2026-12-13): row1 time remaining
        // (green), row2 distance remaining + arrival time.
        var timeText = "ETA —"
        var row2Text = dest.name
        if (etaSeconds != null) {
            val arrivalMs = nowMs + etaSeconds * 1000L
            // I-43: minutes are arrival minus now, by construction.
            val minutes = maxOf(1L, GuidanceMath.remainingMinutes(arrivalMs, nowMs))
            val arrival = ETA_ARRIVAL_FORMAT.format(
                java.time.Instant.ofEpochMilli(arrivalMs)
                    .atZone(java.time.ZoneId.systemDefault()))
            timeText = when {
                minutes >= 60 && minutes % 60 == 0L -> "${minutes / 60} hr"
                minutes >= 60 -> "${minutes / 60} hr ${minutes % 60} min"
                else -> "$minutes min"
            }
            // Diagram order: arrival · distance.
            row2Text = listOfNotNull(
                arrival, totalMiles?.let { RouteChoice.formatMiles(it) }
            ).joinToString(" · ")
        } else if (totalMiles != null) {
            row2Text = "${RouteChoice.formatMiles(totalMiles)} · ${dest.name}"
        }
        // Simplified layout: smaller card, no close X (host
        // X only); must clear the gap column + speed cluster.
        val layout = CarEtaPill.layout(
            area, compact,
            // Right reserve from single clusterLeft source.
            clusterW = area.right -
                SpeedHudPlacement.clusterLeft(area, compact),
            clusterEdge = 0f,
            leftReserve = CarCompactMode.leftReserve(compact)
        )
        if (layout == null) {
            lastJournaledEtaFallback = null
            return null
        }
        val fallbackKey = "compact=$compact miles=${totalMiles != null} " +
            "eta=${etaSeconds != null}"
        if (fallbackKey != lastJournaledEtaFallback) {
            lastJournaledEtaFallback = fallbackKey
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                "car ETA fallback pill shown (host estimate absent): $fallbackKey")
        }
        val pill = layout.pill
        val rect = RectF(pill.left, pill.top, pill.right, pill.bottom)
        canvas.drawRoundRect(
            RectF(rect.left, rect.top + 2f, rect.right, rect.bottom + 2f),
            20f, 20f, paintDropShadowSoft
        )
        canvas.drawRoundRect(rect, 20f, 20f, paintEtaFallbackBg)
        canvas.save()
        canvas.clipRect(rect)
        val textX = rect.left + CarEtaPill.textLeftInset(layout)
        val textW = (rect.right - textX - 14f).coerceAtLeast(0f)
        paintEtaFallbackTime.textSize = if (compact) 24f else 28f
        paintEtaFallbackRow2.textSize = if (compact) 19f else 21f
        canvas.drawText(
            ellipsizeTo(timeText, paintEtaFallbackTime, textW), textX,
            rect.top + if (compact) 36f else 38f, paintEtaFallbackTime
        )
        canvas.drawText(
            ellipsizeTo(row2Text, paintEtaFallbackRow2, textW), textX,
            rect.top + if (compact) 68f else 70f, paintEtaFallbackRow2
        )
        canvas.restore()
        return pill.top
    }
    private fun drawRouteGeometry(
        canvas: Canvas,
        w: Float,
        h: Float,
        route: RouteOption?,
        dest: NavDestination?,
        centerLat: Double,
        centerLng: Double,
        zoom: Double,
        canvasRotation: Float = 0f,
        alternatesOnly: Boolean = false,
        anchorX: Float = w * 0.5f,
        anchorY: Float = h * 0.60f,
        mapCover: Float = 1f
    ) {
        val allRoutes = NavStateManager.displayRoutes()
        val selectedId = route?.id ?: NavStateManager.selectedRouteId
        // RouteSync dual draw: comma route magenta under the
        // phone route blue, even on Mapbox frames (alternatesOnly)
        // where the baked route cannot show both.
        if (NavStateManager.routeSyncOutOfSync) {
            val commaRoute = NavStateManager.commaSelectedRouteForActiveTrip()
            val phoneRoute = NavStateManager.phoneRouteForActiveTrip()
            if (commaRoute != null && commaRoute.points.size >= 2) {
                drawRoutePath(
                    canvas, w, h, commaRoute.points, centerLat, centerLng,
                    zoom, isAlt = false, anchorX = anchorX, anchorY = anchorY,
                    isCommaSync = true
                )
            }
            if (phoneRoute != null && phoneRoute.points.size >= 2) {
                drawRoutePath(
                    canvas, w, h, phoneRoute.points, centerLat, centerLng,
                    zoom, isAlt = false, anchorX = anchorX, anchorY = anchorY
                )
            }
            return
        }
        // Draw alternative routes first (in de-emphasized slate),
        // each with its time/distance label (Addendum 153, C3 —
        // they used to be anonymous lines with nothing to judge
        // or tap against).
        if (allRoutes.size > 1) {
            for (alt in allRoutes) {
                if (alt.id != selectedId && alt.points.size >= 2) {
                    val mid = drawRoutePath(canvas, w, h, alt.points, centerLat, centerLng, zoom, isAlt = true, anchorX = anchorX, anchorY = anchorY)
                    if (mid != null) {
                        drawAltRouteLabel(canvas, mid, alt, canvasRotation, w, h,
                        anchorX, anchorY, mapCover)
                    }
                }
            }
        }
        // Draw selected/active route — skipped on Mapbox frames
        // (alternatesOnly), where the selected route is already
        // baked into the static image.
        if (alternatesOnly) return
        if (route != null && route.points.size >= 2) {
            // I-36: congestion coloring ported from the phone —
            // per-segment colors when the route carries Mapbox
            // congestion annotations aligned to its points.
            drawRoutePath(
                canvas, w, h, route.points, centerLat, centerLng, zoom,
                isAlt = false, anchorX = anchorX, anchorY = anchorY,
                congestions = route.congestions
            )
        } else if (dest != null && dest.hasCoordinates && route == null) {
            drawRoutePath(
                canvas, w, h,
                listOf(
                    org.maplibre.android.geometry.LatLng(centerLat, centerLng),
                    org.maplibre.android.geometry.LatLng(dest.latitude, dest.longitude)
                ),
                centerLat, centerLng, zoom, isAlt = false,
                anchorX = anchorX, anchorY = anchorY
            )
        }
    }


    /**
     * Route feature markers on the Auto map (Param, 2026-11-10):
     * traffic signals + stop signs along the route, projected with
     * the same Web-Mercator math as drawRoutePath, transformed to
     * screen space (rotation + cover) and drawn after the map
     * canvas restore, so heading-up rotation stays aligned and
     * culling/glyph size are screen-correct at every heading.
     * Called only when the base is NOT a Mapbox static image (there
     * the route is baked into the image and this projection would
     * not align). Each kind follows its own Phone Data toggle;
     * state lists are empty when a toggle is off.
     */
    private fun drawRouteFeatureMarkers(
        canvas: Canvas, w: Float, h: Float,
        centerLat: Double, centerLng: Double, zoom: Double,
        anchorX: Float = w * 0.5f, anchorY: Float = h * 0.60f,
        canvasRotation: Float = 0f, mapCover: Float = 1f
    ) {
        val signals = if (NavStateManager.usePhoneSignals) NavStateManager.routeSignals else emptyList()
        val stops = if (NavStateManager.usePhoneStops) NavStateManager.routeStops else emptyList()
        if (signals.isEmpty() && stops.isEmpty()) return
        val z = zoom.roundToInt().coerceIn(10, 18)
        val n = 1 shl z
        val xCenterExact = (centerLng + 180.0) / 360.0 * n
        val latRad = Math.toRadians(centerLat)
        val yCenterExact = (1.0 - kotlin.math.asinh(kotlin.math.tan(latRad)) / Math.PI) / 2.0 * n
        val leftPx = (xCenterExact * 256.0) - (anchorX / (w / 800.0))
        val topPx = (yCenterExact * 256.0) - (anchorY / (h / 480.0))
        val scaleX = w / 800.0
        val scaleY = h / 480.0
        fun project(p: org.maplibre.android.geometry.LatLng): Pair<Float, Float> {
            val pxExact = (p.longitude + 180.0) / 360.0 * n
            val pLatRad = Math.toRadians(p.latitude)
            val pyExact = (1.0 - kotlin.math.asinh(kotlin.math.tan(pLatRad)) / Math.PI) / 2.0 * n
            return Pair(
                ((pxExact * 256.0 - leftPx) * scaleX).toFloat(),
                ((pyExact * 256.0 - topPx) * scaleY).toFloat()
            )
        }
        // Screen-space positions (rotation + cover about the
        // vehicle anchor, applied mathematically after the map
        // canvas restore): culling and glyph size are correct at
        // every heading — north-up bounds dropped markers ahead
        // of the car southbound/eastbound (review r1).
        val rad = Math.toRadians(canvasRotation.toDouble())
        val cosR = kotlin.math.cos(rad); val sinR = kotlin.math.sin(rad)
        val margin = 30f * scaleX.toFloat().coerceAtLeast(1f)
        fun drawMarkers(
            markers: List<RouteFeatures.Marker>, emoji: String
        ) {
            for (m in markers) {
                val (x, y) = project(m.position)
                val dx = (x - anchorX) * mapCover
                val dy = (y - anchorY) * mapCover
                val sx = anchorX + (dx * cosR - dy * sinR).toFloat()
                val sy = anchorY + (dx * sinR + dy * cosR).toFloat()
                if (sx + currentPan.x < -margin || sx + currentPan.x > w + margin ||
                    sy + currentPan.y < -margin || sy + currentPan.y > h + margin) continue
                drawEmojiMarker(canvas, emoji, sx, sy, scaleX.toFloat())
            }
        }
        drawMarkers(signals, "🚦")
        drawMarkers(stops, "🛑")
    }

    /**
     * One route-feature marker as an emoji glyph (Param, 2026-11-18:
     * "Convert pins to traffic 🚦 on auto") — the same emoji the
     * Mapbox static frames carry, drawn here by the system emoji
     * font on the canvas-projected frames.
     */
    private fun drawEmojiMarker(canvas: Canvas, emoji: String, cx: Float, cy: Float, s: Float) {
        paintEmoji.textSize = 30f * s
        val fm = paintEmoji.fontMetrics
        canvas.drawText(emoji, cx, cy - (fm.ascent + fm.descent) / 2f, paintEmoji)
    }


    private var lastMarkerJournal: LocationMarkersPolicy.JournalKey? = null

    /**
     * Phone blue arrow (chevron) + comma car icon (2026-12-14):
     * near = chevron only; apart = chevron at the phone and 🚗 at
     * the last Bluetooth comma location, with an age pill when
     * stale/BT-disconnected. Shared [LocationMarkersPolicy].
     * Skipped on Mapbox static frames (pre-rotated/pitched; flat
     * projection would misplace it, same as route markers).
     */
    private fun drawCommaCarMarker(
        canvas: Canvas, w: Float, h: Float,
        centerLat: Double, centerLng: Double, zoom: Double,
        anchorX: Float, anchorY: Float, mapRotation: Float,
        baseIsMapbox: Boolean, gps: GpsPosition?,
        mapCover: Float, anchorChevronDrawn: Boolean,
        decision: LocationMarkersPolicy.Decision,
        comma: CommaLocationStore.Record?, now: Long,
        phone: GpsPosition?
    ) {
        val journalKey = LocationMarkersPolicy.journalKey(decision)
        if (journalKey != lastMarkerJournal) {
            lastMarkerJournal = journalKey
            ConnectionJournal.record(ConnectionJournal.CAT_NAV,
                LocationMarkersPolicy.journalLine("car", decision,
                    comma?.let { CommaLocationStore.ageLabel(it.atMs, now) },
                    BleBridgeClient.isSharedClientConnected()))
        }
        if (comma == null || !decision.carMarkerVisible) return
        // Mapbox static frames are shifted/pitched; flat
        // projection would misplace (same as route markers).
        // But when the anchor IS the comma, the car icon belongs
        // exactly at the anchor — no projection needed.
        if (baseIsMapbox) {
            val anchorComma = gps != null &&
                LocationMarkersPolicy.distanceM(gps, comma.gps) <=
                    LocationMarkersPolicy.NEAR_M
            if (anchorComma) {
                drawEmojiMarker(canvas, "🚗", anchorX, anchorY,
                    (w / 800.0).toFloat())
                if (CommaLocationStore.freshness(comma.atMs, now) !=
                        CommaLocationStore.Freshness.FRESH ||
                    !BleBridgeClient.isSharedClientConnected()) {
                    paintEmoji.textSize = 22f * (w / 800.0).toFloat()
                    paintEmoji.textAlign = android.graphics.Paint.Align.CENTER
                    paintEmoji.color = android.graphics.Color.WHITE
                    paintEmoji.setShadowLayer(6f, 0f, 0f,
                        android.graphics.Color.BLACK)
                    canvas.drawText(
                        "Parked · ${CommaLocationStore.ageLabel(comma.atMs, now)}",
                        anchorX, anchorY + 42f * (w / 800.0).toFloat(), paintEmoji)
                    paintEmoji.clearShadowLayer()
                }
            }
            return
        }
        val z = zoom.roundToInt().coerceIn(10, 18)
        val n = (1 shl z) * 256.0
        val scaleX = w / 800.0
        val scaleY = h / 480.0
        fun projX(lng: Double) = (lng + 180.0) / 360.0 * n
        fun projY(lat: Double): Double {
            val r = Math.toRadians(lat)
            return (1.0 - kotlin.math.asinh(kotlin.math.tan(r)) / Math.PI) / 2.0 * n
        }
        val cx = projX(centerLng); val cy = projY(centerLat)
        val carPx = anchorX + ((projX(comma.gps.longitude) - cx) * scaleX).toFloat()
        val carPy = anchorY + ((projY(comma.gps.latitude) - cy) * scaleY).toFloat()
        val bound = kotlin.math.hypot(w, h)
        // Same rotation+cover the map layers use, applied to the
        // point mathematically so glyphs stay upright (review r3).
        fun transform(px: Float, py: Float): Pair<Float, Float> =
            CarHeadingRotation.screenPoint(
                px, py, anchorX, anchorY, mapRotation, mapCover)
        // Phone chevron at its projected spot when the anchor
        // (drawing position) is the comma, not the phone.
        if (phone != null && !anchorChevronDrawn && decision.mode ==
                LocationMarkersPolicy.Mode.ARROW_PLUS_CAR) {
            val phX = anchorX + ((projX(phone.longitude) - cx) * scaleX).toFloat()
            val phY = anchorY + ((projY(phone.latitude) - cy) * scaleY).toFloat()
            val (sx, sy) = transform(phX, phY)
            if (sx + currentPan.x > -bound && sx + currentPan.x < w + bound &&
                sy + currentPan.y > -bound && sy + currentPan.y < h + bound) {
                drawGoogleVehicleChevron(canvas, sx, sy,
                    phone.bearing.toFloat() + mapRotation)
            }
        }
        val (carSx, carSy) = transform(carPx, carPy)
        if (carSx + currentPan.x > -bound && carSx + currentPan.x < w + bound &&
            carSy + currentPan.y > -bound && carSy + currentPan.y < h + bound) {
            drawEmojiMarker(canvas, "🚗", carSx, carSy, scaleX.toFloat())
            val stale = CommaLocationStore.freshness(comma.atMs, now) !=
                CommaLocationStore.Freshness.FRESH ||
                !BleBridgeClient.isSharedClientConnected()
            if (stale) {
                paintEmoji.textSize = 22f * scaleX.toFloat()
                paintEmoji.textAlign = android.graphics.Paint.Align.CENTER
                paintEmoji.color = android.graphics.Color.WHITE
                paintEmoji.setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                canvas.drawText(
                    "Parked · ${CommaLocationStore.ageLabel(comma.atMs, now)}",
                    carSx, carSy + 42f * scaleX.toFloat(), paintEmoji)
                paintEmoji.clearShadowLayer()
                paintEmoji.textAlign = android.graphics.Paint.Align.CENTER
            }
        }
    }

    /**
     * Draws one route polyline; returns the screen point at the
     * polyline's middle, which the alternate-route label anchors
     * to (Addendum 153, C3). Null when there is nothing to draw.
     */
    private fun drawRoutePath(
        canvas: Canvas,
        w: Float,
        h: Float,
        pts: List<org.maplibre.android.geometry.LatLng>,
        centerLat: Double,
        centerLng: Double,
        zoom: Double,
        isAlt: Boolean,
        anchorX: Float = w * 0.5f,
        anchorY: Float = h * 0.60f,
        congestions: List<String> = emptyList(),
        isCommaSync: Boolean = false
    ): PointF? {
        if (pts.isEmpty()) return null
        val z = zoom.roundToInt().coerceIn(10, 18)
        val n = 1 shl z

        val xCenterExact = (centerLng + 180.0) / 360.0 * n
        val latRad = Math.toRadians(centerLat)
        val yCenterExact = (1.0 - kotlin.math.asinh(kotlin.math.tan(latRad)) / Math.PI) / 2.0 * n

        // Project around the visible area's vehicle anchor, not a
        // fixed (0.5, 0.60) of the surface (I-45/I-46).
        val leftPx = (xCenterExact * 256.0) - (anchorX / (w / 800.0))
        val topPx = (yCenterExact * 256.0) - (anchorY / (h / 480.0))

        // Projection inlined into floats + a scratch Path (audit
        // finding 26): this used to allocate a PointF per route point
        // and a Path per route on every frame.
        // I-36: congestion runs need the projected points, not
        // just the one scratch path; capture them only when the
        // annotations actually align with the points (the phone's
        // rule in MainActivity).
        val congestionAligned = !isAlt && !isCommaSync && congestions.size == pts.size - 1 && pts.size >= 2
        val projected = if (congestionAligned) FloatArray(pts.size * 2) else null
        val path = scratchRoutePath
        path.reset()
        var midPoint: PointF? = null
        val midIndex = pts.size / 2
        for (i in pts.indices) {
            val pxExact = (pts[i].longitude + 180.0) / 360.0 * n
            val pLatRad = Math.toRadians(pts[i].latitude)
            val pyExact = (1.0 - kotlin.math.asinh(kotlin.math.tan(pLatRad)) / Math.PI) / 2.0 * n
            val px = ((pxExact * 256.0 - leftPx) * (w / 800.0)).toFloat()
            val py = ((pyExact * 256.0 - topPx) * (h / 480.0)).toFloat()
            if (projected != null) {
                projected[i * 2] = px
                projected[i * 2 + 1] = py
            }
            if (i == 0) {
                path.moveTo(px, py)
            } else {
                path.lineTo(px, py)
            }
            if (i == midIndex) midPoint = PointF(px, py)
        }

        if (isCommaSync) {
            canvas.drawPath(path, paintCommaSyncCasing)
            canvas.drawPath(path, paintCommaSyncLine)
        } else if (isAlt) {
            canvas.drawPath(path, paintAltRouteCasing)
            canvas.drawPath(path, paintAltRouteLine)
        } else {
            // Google Maps treatment: white casing + a soft halo in
            // the same blue, then the #1A73E8 core (GoogleMapsLook).
            canvas.drawPath(path, paintRouteCasing)
            canvas.drawPath(path, paintRouteGlow)
            if (projected != null) {
                // I-36: congestion-colored core, run by run, same
                // colors/widths the phone uses (CongestionColors).
                // Casing and glow stay whole-route underneath.
                var segStart = 0
                while (segStart < congestions.size) {
                    val level = congestions[segStart]
                    var segEnd = segStart
                    while (segEnd + 1 < congestions.size && congestions[segEnd + 1] == level) {
                        segEnd++
                    }
                    val segPath = Path()
                    segPath.moveTo(projected[segStart * 2], projected[segStart * 2 + 1])
                    for (i in segStart + 1..segEnd + 1) {
                        segPath.lineTo(projected[i * 2], projected[i * 2 + 1])
                    }
                    paintRouteLine.color = CongestionColors.forLevel(level)
                    paintRouteLine.strokeWidth = 11f * CongestionColors.widthFor(level)
                    canvas.drawPath(segPath, paintRouteLine)
                    segStart = segEnd + 1
                }
                paintRouteLine.color = GoogleMapsLook.ROUTE_BLUE
                paintRouteLine.strokeWidth = 11f
            } else {
                canvas.drawPath(path, paintRouteLine)
            }
        }
        return midPoint
    }

    /**
     * The alternate route's label pill ("24 min · 3.2 mi") at the
     * polyline's midpoint (Addendum 153, C3). Drawn inside the
     * map's rotation transform like the line itself, but
     * counter-rotated so the text stays upright and readable.
     * Anchors outside the surface are skipped — a label for a
     * route whose middle is off-screen would only mislead.
     */
    private fun drawAltRouteLabel(
        canvas: Canvas,
        anchor: PointF,
        route: RouteOption,
        canvasRotation: Float,
        w: Float,
        h: Float,
        vehicleAnchorX: Float = w * 0.5f,
        vehicleAnchorY: Float = h * 0.60f,
        mapCover: Float = 1f
    ) {
        // Cull in screen space: the anchor is north-up projected
        // and drawn inside the rotation transform, so north-up
        // bounds would drop labels ahead of the car southbound.
        val (sx, sy) = CarHeadingRotation.screenPoint(
            anchor.x, anchor.y, vehicleAnchorX, vehicleAnchorY,
            canvasRotation, mapCover)
        if (sx + currentPan.x < 50f || sx + currentPan.x > w - 50f ||
            sy + currentPan.y < 30f || sy + currentPan.y > h - 30f) return
        val text = RouteChoice.labelText(route)
        val pillW = paintAltLabelText.measureText(text) + 22f
        val pillH = 27f
        canvas.save()
        canvas.translate(anchor.x, anchor.y)
        if (canvasRotation != 0f) canvas.rotate(-canvasRotation)
        // Undo map cover scale so the pill keeps normal size
        // before the overscan stitch lands (review r2).
        if (mapCover != 1f && mapCover > 0f) {
            canvas.scale(1f / mapCover, 1f / mapCover)
        }
        val rect = RectF(-pillW * 0.5f, -pillH * 0.5f, pillW * 0.5f, pillH * 0.5f)
        canvas.drawRoundRect(rect, 13.5f, 13.5f, paintAltLabelBg)
        canvas.drawText(text, 0f, 4.5f, paintAltLabelText)
        canvas.restore()
    }

    /**
     * The no-frame state's words (Addendum 153, B2): the
     * [MapLoadState] line centred on the grid, plus the Retry
     * pill when the source plan failed. The pill's rect is
     * [mapRetryRect] — NavScreen hit-tests taps against it.
     */
    private fun drawMapStatus(canvas: Canvas, w: Float, h: Float, hasPosition: Boolean) {
        val kind = mapStatusKind(hasPosition)
        val text = MapLoadState.statusText(kind) ?: return
        val cx = w * 0.5f
        val textY = h * 0.44f
        // Soft backing so the words stay readable over the grid.
        val textW = paintMapStatusText.measureText(text)
        val backing = RectF(cx - textW * 0.5f - 16f, textY - 26f, cx + textW * 0.5f + 16f, textY + 12f)
        canvas.drawRoundRect(backing, 12f, 12f, paintMapStatusBg)
        canvas.drawText(text, cx, textY, paintMapStatusText)
        if (MapLoadState.offersRetry(kind)) {
            val rect = mapRetryRect(w, h)
            canvas.drawRoundRect(RectF(rect.left, rect.top + 2f, rect.right, rect.bottom + 2f), 23f, 23f, paintDropShadow)
            canvas.drawRoundRect(rect, 23f, 23f, paintRetryBg)
            canvas.drawRoundRect(rect, 23f, 23f, paintRetryBorder)
            canvas.drawText("Retry", rect.centerX(), rect.centerY() + 5f, paintRetryText)
        }
    }


}
