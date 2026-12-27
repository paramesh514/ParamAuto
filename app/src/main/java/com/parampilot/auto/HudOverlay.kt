package com.parampilot.auto



import android.content.Context

import android.graphics.Canvas

import android.graphics.Color

import android.graphics.Paint

import android.graphics.Typeface

import android.graphics.drawable.GradientDrawable

import android.text.SpannableStringBuilder

import android.text.Spanned

import android.text.TextUtils

import android.text.style.ForegroundColorSpan

import android.util.Log

import android.view.Gravity

import android.view.View

import android.widget.FrameLayout

import android.widget.LinearLayout

import android.widget.TextView

import kotlin.math.cos

import kotlin.math.min

import kotlin.math.roundToInt

import kotlin.math.sin



/**

 * Google Maps Material 3 HUD overlay on top of the MapView:

 * - Bottom-left: Compact Settings button + unified Status chip (connection + voltage)

 * - Bottom-right: Alternate routes, Compass, Speed Limit sign, and Speedometer circle

 * - Bottom-center: Google Maps Re-center capsule

 */

class HudOverlay(

    private val context: Context,

    private val onGpuClick: (() -> Unit)? = null,

    private val onStatusClick: () -> Unit,

    private val onSettingsClick: () -> Unit,

    private val onSimClick: () -> Unit,

    private val onAltRoutesClick: () -> Unit,

    private val onRecenterClick: () -> Unit,

    private val onSpeedCardClick: () -> Unit,

    private val onCompassClick: () -> Unit,

    private val onUpdateBadgeClick: (() -> Unit)? = null,

    private val onSpeedLimitLongPress: (() -> Unit)? = null

) {



    private val density = context.resources.displayMetrics.density

    private val accessibilityManager =
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as?
            android.view.accessibility.AccessibilityManager

    private fun dp(v: Int) = (v * density).roundToInt()

    private fun sideMarginPx(): Int {
        val widthDp = (context.resources.displayMetrics.widthPixels / density).roundToInt()
        return dp(HudTokens.phoneSideMarginDp(widthDp))
    }

    private fun screenWidthDp(): Int =
        (context.resources.displayMetrics.widthPixels / density).roundToInt()



    private lateinit var statusDotView: StatusDotView

    private lateinit var statusLabelView: TextView

    private lateinit var statusPill: LinearLayout

    /** Comma chip: collapsed = transport only; tap expands
     *  internet/GPS/heartbeat (Param, 2026-12-14). */
    private var chipExpanded = false

    /** Feature 14 state, rendered IN the state pill (Param,
     * 2026-11-20: no separate update pill). */
    private var updateReady: Boolean = false

    /** Addendum 126: a user-confirmed install is pending; the badge
     * shows "Updating…" until the comma finishes it. */
    private var updatePending: Boolean = false

    /** Last device state passed to updateDeviceState, for badge re-renders. */
    private var lastDeviceState: String? = null

    private lateinit var deviceStateBadge: TextView
    private lateinit var deviceStateTouchWrapper: FrameLayout

    private lateinit var settingsBtn: SettingsGearView

    private lateinit var dockPrimaryRow: LinearLayout
    private lateinit var dockSecondaryRow: LinearLayout
    private lateinit var statusDivider: View
    private var dockWrapped: Boolean = false
    private var lastDockWidthDp: Int = -1
    private var lastDockFontScale: Float = -1f

    private lateinit var gpuPill: TextView
    private lateinit var gpuDivider: View
    private lateinit var voltagePill: TextView
    private lateinit var deviceStateDivider: View
    private var latestGpuReporting: Boolean = true
    private var lastRawDrivingLabel: String? = null
    private var lastDrivingWidthDp: Int = -1
    private var lastDrivingFontScale: Float = -1f
    private lateinit var rav4TouchWrapper: FrameLayout
    private lateinit var bottomLeftControls: LinearLayout





    private lateinit var altRoutesBtn: AltRouteView

    private lateinit var gpsFeedBtn: GpsSharingView

    private lateinit var compassView: CompassView
    private lateinit var muteBtn: MuteButtonView
    private val muteListener: (Boolean) -> Unit = { enabled ->
        if (::muteBtn.isInitialized) muteBtn.post { muteBtn.setVoiceEnabled(enabled) }
    }

    private lateinit var speedLimitSign: SpeedLimitSignView

    private lateinit var speedLimitSourceView: TextView

    private lateinit var drivingStateView: TextView

    private lateinit var blinkerBsmLeftView: BlinkerBsmCornerView
    private lateinit var blinkerBsmRightView: BlinkerBsmCornerView

    private lateinit var rav4CarIconView: TextView
    private var rav4Popup: android.app.AlertDialog? = null
    private var rav4PopupView: Rav4TopDownView? = null

    private lateinit var speedCard: LinearLayout

    private lateinit var speedValView: TextView

    private lateinit var speedUnitView: TextView

    private lateinit var routesBar: LinearLayout
    private lateinit var routesScroll: android.widget.HorizontalScrollView

    private lateinit var recenterBtn: TextView

    private lateinit var bottomLeftContainer: LinearLayout

    private lateinit var speedContainer: LinearLayout



    private var isNight: Boolean = true


    private var latestConnectionText: String = "Offline"

    private var latestDotColor: Int = COLOR_TEXT_MUTED

    private var latestFreshnessText: String = ""

    private var freshnessDotOverride: Int? = null

    private var isSpeeding: Boolean = false



    fun attachTo(root: FrameLayout) {

        // Edge-to-edge is enforced at targetSdk 35+: the map stays

        // full-bleed, but the bottom-anchored controls must clear the

        // system navigation bar. The base margins below assume gesture

        // navigation (no inset); attachTo lifts them by the real

        // navigation-bar inset whenever one is reported (Param, 2026-11-02).

        buildBlinkerBsmCorners(root)

        buildBottomLeftCluster(root)

        buildDrivingPill(root)

        buildBottomLeftControls(root)

        buildRoutesBar(root)

        buildSpeedCluster(root)

        buildRecenterButton(root)

        applySystemBarInsets(root)

        updateGpsSharing(PhoneGpsFeeder.isSharingNow)

    }

    /**
     * Tier 2 full-width bottom telemetry dock (Spec 5A): GPU, voltage,
     * car/update state, and transport status in one translucent glass pill
     * with hairline dividers — eliminates bottom crowding and truncation.
     * Every interactive item keeps >= 48dp touch target, and on narrow
     * (< 360dp) or enlarged-font (>= 1.15x) screens the dock wraps into
     * two rows so [statusPill] is never crushed.
     * Still owned by [bottomLeftContainer] so [setCommaPresent] hides all
     * four comma pills together in standalone mode.
     */
    private fun buildBottomLeftCluster(root: FrameLayout) {
        val sideM = sideMarginPx()
        val touchMinPx = dp(HudTokens.PHONE.minTouchTargetDp)
        bottomLeftContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 4f * density
            background = makeCardBg(
                context,
                HudTokens.surfaceSecondary(isNight),
                HudTokens.DOCK_RADIUS_DP,
                HudTokens.BORDER_SECONDARY,
                1
            )
            minimumHeight = touchMinPx
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                setMargins(sideM, 0, sideM, dp(10))
            }
            addOnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if ((right - left) != (oldRight - oldLeft)) {
                    v.post { syncDockLayoutForConfig() }
                }
                if ((bottom - top) != (oldBottom - oldTop)) {
                    v.post { refreshBottomMargins() }
                }
            }
        }

        fun makeDockDivider(): View = View(context).apply {
            setBackgroundColor(HudTokens.DOCK_DIVIDER)
            layoutParams = LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), dp(14)).apply {
                setMargins(dp(4), 0, dp(4), 0)
            }
        }

        dockPrimaryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = touchMinPx
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        dockSecondaryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = touchMinPx
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // 1. GPU Pill (tap opens GPU dialog; >= 48dp touch target).
        gpuPill = TextView(context).apply {
            text = "GPU —"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
            setTextColor(HudTokens.TEXT_PRIMARY)
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            minHeight = touchMinPx
            minWidth = touchMinPx
            setPadding(dp(4), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(-2, -2)
            gravity = Gravity.CENTER
            contentDescription = "GPU temperature and status"
            isClickable = true
            isFocusable = true
            setOnClickListener { onGpuClick?.invoke() }
        }
        dockPrimaryRow.addView(gpuPill)

        gpuDivider = makeDockDivider()
        dockPrimaryRow.addView(gpuDivider)

        // 2. Battery Voltage Pill (>= 48dp touch target).
        voltagePill = TextView(context).apply {
            text = "🔋 --.-V"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
            setTextColor(HudTokens.TEXT_PRIMARY)
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            minHeight = touchMinPx
            minWidth = touchMinPx
            setPadding(dp(4), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(-2, -2)
            gravity = Gravity.CENTER
            contentDescription = "Vehicle battery voltage"
            isClickable = true
            isFocusable = true
            setOnClickListener { onStatusClick() }
        }
        dockPrimaryRow.addView(voltagePill)

        deviceStateDivider = makeDockDivider().apply { visibility = View.GONE }
        dockPrimaryRow.addView(deviceStateDivider)

        // 3. Car / Update State Badge (visual pill inside >= 48dp touch wrapper;
        //    preserves exact semantic colors & tap handlers).
        deviceStateBadge = TextView(context).apply {
            text = "🅿️ Parked"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(COLOR_ACCENT_AMBER)
            background = makeCardBg(
                context,
                HudTokens.withAlpha(COLOR_BADGE_AMBER_BG, 210),
                10,
                COLOR_ACCENT_AMBER,
                1
            )
            setPadding(dp(6), dp(2), dp(6), dp(2))
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            layoutParams = FrameLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER
            }
            gravity = Gravity.CENTER
            isClickable = false
            isFocusable = false
        }
        deviceStateTouchWrapper = FrameLayout(context).apply {
            minimumHeight = touchMinPx
            minimumWidth = touchMinPx
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            contentDescription = "Vehicle state"
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            addView(deviceStateBadge)
            setOnClickListener { onStatusClick() }
        }
        dockPrimaryRow.addView(deviceStateTouchWrapper)

        statusDivider = makeDockDivider()
        dockPrimaryRow.addView(statusDivider)

        // 4. Transport Status Pill (>= 48dp height, >= 64dp min width; expands to 2 lines).
        statusPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            minimumHeight = touchMinPx
            minimumWidth = dp(64)
            setPadding(dp(4), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                chipExpanded = !chipExpanded
                ConnectionJournal.record(
                    ConnectionJournal.CAT_TRANSPORT,
                    "comma chip ${if (chipExpanded) "expanded" else "collapsed"}"
                )
                refreshUnifiedStatusPill()
            }
            setOnLongClickListener { onStatusClick(); true }
        }

        statusDotView = StatusDotView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                setMargins(0, 0, dp(5), 0)
            }
            isClickable = false
        }
        statusPill.addView(statusDotView)

        statusLabelView = TextView(context).apply {
            text = "Offline"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
            setTextColor(HudTokens.TEXT_PRIMARY)
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            isClickable = false
        }
        statusPill.addView(statusLabelView)
        dockPrimaryRow.addView(statusPill)

        bottomLeftContainer.addView(dockPrimaryRow)
        bottomLeftContainer.addView(dockSecondaryRow)
        syncDockLayoutForConfig()

        root.addView(bottomLeftContainer)
    }

    /**
     * Responsive dock layout: wraps [statusPill] to a second row on narrow
     * (< 360dp) or enlarged-font (>= 1.15x) screens, and budgets row-1 pill
     * maxWidths in both single-row (reserving >= 64dp for [statusPill]) and
     * wrapped modes so pills never clip horizontally.
     */
    private fun syncDockLayoutForConfig() {
        if (!::bottomLeftContainer.isInitialized || !::statusPill.isInitialized) return
        val widthDp = screenWidthDp()
        val fontScale = context.resources.configuration.fontScale
        lastDockWidthDp = widthDp
        lastDockFontScale = fontScale
        val shouldWrap = widthDp < HudTokens.DRIVING_WRAP_WIDTH_DP ||
            fontScale >= HudTokens.DRIVING_WRAP_FONT_SCALE
        if (shouldWrap != dockWrapped) {
            dockWrapped = shouldWrap
            (statusPill.parent as? android.view.ViewGroup)?.removeView(statusPill)
            if (shouldWrap) {
                statusDivider.visibility = View.GONE
                dockSecondaryRow.visibility = View.VISIBLE
                statusPill.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                statusPill.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                dockSecondaryRow.addView(statusPill)
            } else {
                dockSecondaryRow.visibility = View.GONE
                statusDivider.visibility = View.VISIBLE
                statusPill.gravity = Gravity.END or Gravity.CENTER_VERTICAL
                statusPill.layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
                dockPrimaryRow.addView(statusPill)
            }
            updatePillBackground(
                bottomLeftContainer,
                HudTokens.surfaceSecondary(isNight),
                if (shouldWrap) HudTokens.DRIVING_PILL_WRAPPED_RADIUS_DP
                else HudTokens.DOCK_RADIUS_DP,
                HudTokens.BORDER_SECONDARY
            )
        }
        val dockW = bottomLeftContainer.width.takeIf { it > 0 }
            ?: (context.resources.displayMetrics.widthPixels - 2 * sideMarginPx())
        val innerW = (dockW - bottomLeftContainer.paddingLeft - bottomLeftContainer.paddingRight)
            .coerceAtLeast(dp(240))
        val dividersW = if (shouldWrap) dp(20) else dp(30)
        val minStatusW = if (shouldWrap) 0 else dp(64)
        val touchMinPx = dp(HudTokens.PHONE.minTouchTargetDp)
        val budget = (innerW - dividersW - minStatusW).coerceAtLeast(touchMinPx * 3)
        val gpuCap = maxOf(touchMinPx, (budget * 0.34f).roundToInt())
        val voltCap = maxOf(touchMinPx, (budget * 0.30f).roundToInt())
        val stateCap = maxOf(touchMinPx, budget - gpuCap - voltCap)
        gpuPill.maxWidth = gpuCap
        voltagePill.maxWidth = voltCap
        deviceStateBadge.maxWidth = stateCap
    }

    /** Mutates an existing [GradientDrawable] in place to avoid per-tick GC churn. */
    private fun updatePillBackground(
        view: View,
        color: Int,
        cornerRadiusDp: Int,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthDp: Int = 1
    ) {
        val bg = view.background as? GradientDrawable
        if (bg != null) {
            bg.setColor(color)
            bg.cornerRadius = cornerRadiusDp * density
            if (strokeWidthDp > 0) {
                bg.setStroke((strokeWidthDp * density).roundToInt(), strokeColor)
            }
        } else {
            view.background = makeCardBg(context, color, cornerRadiusDp, strokeColor, strokeWidthDp)
        }
    }

    /**
     * Tier 1A: Iconified 4-cluster Driving Telemetry Pill floating centered
     * directly above the Tier 2 dock. Wraps cleanly to 2 rows on narrow
     * screens (< 360dp) or enlarged font scale (>= 1.15).
     */
    private fun buildDrivingPill(root: FrameLayout) {
        val sideM = sideMarginPx()
        drivingStateView = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
            setTextColor(HudTokens.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 4
            minHeight = dp(HudTokens.DRIVING_PILL_MIN_HEIGHT_DP)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
            visibility = View.GONE
            elevation = 4f * density
            background = makeCardBg(
                context,
                HudTokens.surfaceSecondary(isNight),
                HudTokens.DRIVING_PILL_RADIUS_DP,
                HudTokens.BORDER_SECONDARY,
                1
            )
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                setMargins(sideM, 0, sideM, dp(52))
            }
            addOnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if ((bottom - top) != (oldBottom - oldTop)) {
                    v.post { refreshBottomMargins() }
                }
            }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: android.view.accessibility.AccessibilityNodeInfo
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    val raw = lastRawDrivingLabel
                    if (raw != null) {
                        info.contentDescription = HudTokens.describeDrivingLabel(raw)
                    }
                }
            }
        }
        root.addView(drivingStateView)
    }

    /**
     * Tier 1B bottom-left cluster (Spec 5A): My RAV4 pill stacked 6dp above
     * the Speedometer pill + Settings button row.
     */
    private fun buildBottomLeftControls(root: FrameLayout) {
        val sideM = sideMarginPx()
        bottomLeftControls = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            layoutParams = FrameLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                setMargins(sideM, 0, 0, dp(52))
            }
            addOnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if ((bottom - top) != (oldBottom - oldTop)) {
                    v.post { refreshBottomMargins() }
                }
            }
        }

        // My RAV4 pill (Bogala Connect only): 28dp visual pill inside 48dp touch wrapper.
        rav4CarIconView = TextView(context).apply {
            text = "\uD83D\uDE97 My RAV4"
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(HudTokens.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setSingleLine(true)
            elevation = 4f * density
            background = makeCardBg(
                context,
                HudTokens.surfaceSecondary(isNight),
                HudTokens.VEHICLE_PILL_RADIUS_DP,
                HudTokens.BORDER_SECONDARY,
                1
            )
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(HudTokens.VEHICLE_PILL_HEIGHT_DP)
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.START
            }
            isClickable = false
            isFocusable = false
        }
        rav4TouchWrapper = FrameLayout(context).apply {
            visibility = View.GONE
            minimumHeight = dp(HudTokens.PHONE.minTouchTargetDp)
            minimumWidth = dp(HudTokens.PHONE.minTouchTargetDp)
            setPadding(0, dp(14), 0, dp(6))
            clipToPadding = false
            contentDescription = "My RAV4 car icon, tap for top-down view"
            isClickable = true
            isFocusable = true
            setOnClickListener { showRav4Popup() }
            addView(rav4CarIconView)
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.START
            }
        }
        bottomLeftControls.addView(rav4TouchWrapper)

        val speedRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-2, -2)
        }

        // Speedometer pill: 48dp height, 64dp min-width, 26sp Bold tnum + 11sp mph.
        speedCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = makeCardBg(
                context,
                HudTokens.surfacePrimary(isNight),
                HudTokens.SPEED_PILL_RADIUS_DP,
                HudTokens.BORDER_PRIMARY,
                1
            )
            elevation = 8f * density
            minimumWidth = dp(HudTokens.SPEED_PILL_MIN_WIDTH_DP)
            setPadding(dp(12), 0, dp(12), 0)
            contentDescription = "Current speed"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(HudTokens.SPEED_PILL_HEIGHT_DP)
            )
            setOnClickListener { onSpeedCardClick() }

            speedValView = TextView(context).apply {
                text = "0"
                textSize = HudTokens.PHONE.speedTextSp
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
                setTextColor(HudTokens.TEXT_PRIMARY)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setSingleLine(true)
            }
            addView(speedValView)

            speedUnitView = TextView(context).apply {
                text = "mph"
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(HudTokens.TEXT_SECONDARY)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setSingleLine(true)
                setPadding(dp(4), dp(6), 0, 0)
            }
            addView(speedUnitView)
        }
        speedRow.addView(speedCard)

        // Settings gear button paired beside speedometer (44dp visual circle in 48dp touch target).
        settingsBtn = SettingsGearView(context).apply {
            elevation = 4f * density
            contentDescription = "Settings"
            layoutParams = LinearLayout.LayoutParams(
                dp(HudTokens.RAIL_BUTTON_TOUCH_DP),
                dp(HudTokens.RAIL_BUTTON_TOUCH_DP)
            ).apply {
                setMargins(dp(6), 0, 0, 0)
            }
            setOnClickListener { onSettingsClick() }
        }
        speedRow.addView(settingsBtn)

        bottomLeftControls.addView(speedRow)
        root.addView(bottomLeftControls)
    }

    /**
     * attachTo, route option chips (extracted 2026-11-08): the overview-mode alternatives bar below the top bar.
     */
    private fun buildRoutesBar(root: FrameLayout) {
        // Route Option Chips (below top bar during overview mode).
        // Addendum 132: the chip row lives in a horizontal scroll view —
        // as a fixed row, three or more chips overflowed the screen and
        // the later routes could not be tapped (Param's screenshot,
        // 2026-11-21: second chip ellipsised, third off-screen).

        routesBar = LinearLayout(context).apply {

            orientation = LinearLayout.HORIZONTAL

            gravity = Gravity.CENTER

            layoutParams = android.view.ViewGroup.LayoutParams(-2, -2)

        }

        routesScroll = android.widget.HorizontalScrollView(context).apply {

            isHorizontalScrollBarEnabled = false

            overScrollMode = View.OVER_SCROLL_NEVER

            visibility = View.GONE

            layoutParams = FrameLayout.LayoutParams(-2, -2).apply {

                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL

                setMargins(dp(16), dp(48), dp(16), 0)

            }

            addView(routesBar)

        }

        root.addView(routesScroll)
    }

    /**
     * Right rail stack (Spec 2 & 5A): alt-routes, GPS-feed, mute, compass
     * (44dp visual circles in 48dp touch targets), speed limit + blue offset
     * badge (46x56 + 6 + 46x34 inside 48x96dp), and provenance source label.
     */
    private fun buildSpeedCluster(root: FrameLayout) {
        val sideM = sideMarginPx()
        val railBtnPx = dp(HudTokens.RAIL_BUTTON_TOUCH_DP)
        speedContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                setMargins(0, 0, sideM, dp(52))
            }
        }

        altRoutesBtn = AltRouteView(context).apply {
            elevation = 4f * density
            layoutParams = LinearLayout.LayoutParams(railBtnPx, railBtnPx).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, dp(8))
            }
            visibility = View.GONE
            setOnClickListener { onAltRoutesClick() }
        }
        speedContainer.addView(altRoutesBtn)

        gpsFeedBtn = GpsSharingView(context).apply {
            elevation = 4f * density
            layoutParams = LinearLayout.LayoutParams(railBtnPx, railBtnPx).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, dp(8))
            }
            visibility = View.GONE
            setOnClickListener {
                android.widget.Toast.makeText(
                    context, "Phone is sharing GPS with comma",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
        speedContainer.addView(gpsFeedBtn)

        // Mute above North (Paramesh 2026-12-14).
        muteBtn = MuteButtonView(context).apply {
            elevation = 4f * density
            layoutParams = LinearLayout.LayoutParams(railBtnPx, railBtnPx).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, dp(8))
            }
            setVoiceEnabled(VoiceGuidancePrefs.isEnabled(context))
            addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        VoiceGuidancePrefs.addListener(muteListener)
                        setVoiceEnabled(
                            VoiceGuidancePrefs.isEnabled(context)
                        )
                    }
                    override fun onViewDetachedFromWindow(v: View) {
                        VoiceGuidancePrefs.removeListener(muteListener)
                    }
                }
            )
            setOnClickListener {
                setVoiceEnabled(
                    VoiceGuidancePrefs.toggle(
                        context, VoiceGuidancePrefs.Source.PHONE
                    )
                )
            }
        }
        speedContainer.addView(muteBtn)

        compassView = CompassView(context).apply {
            elevation = 4f * density
            layoutParams = LinearLayout.LayoutParams(railBtnPx, railBtnPx).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, dp(8))
            }
            setOnClickListener { onCompassClick() }
        }
        speedContainer.addView(compassView)

        speedLimitSign = SpeedLimitSignView(context).apply {
            elevation = 6f * density
            layoutParams = LinearLayout.LayoutParams(
                dp(HudTokens.RAIL_BUTTON_TOUCH_DP),
                dp(
                    HudTokens.PHONE.speedLimitHeightDp +
                        HudTokens.OFFSET_BADGE_GAP_DP +
                        HudTokens.OFFSET_BADGE_HEIGHT_DP
                )
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, dp(4))
            }
            setOnClickListener { onSpeedCardClick() }
            if (onSpeedLimitLongPress != null) {
                setOnLongClickListener {
                    onSpeedLimitLongPress.invoke()
                    true
                }
            }
        }
        speedContainer.addView(speedLimitSign)

        // Provenance label under the sign (Feature 5): "comma" / "route" / "bogala".
        speedLimitSourceView = TextView(context).apply {
            textSize = 10f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(HudTokens.TEXT_PRIMARY)
            background = makeCardBg(
                context,
                HudTokens.surfaceSecondary(isNight),
                8,
                HudTokens.BORDER_SECONDARY,
                1
            )
            setPadding(dp(6), dp(2), dp(6), dp(2))
            gravity = Gravity.CENTER
            includeFontPadding = false
            setSingleLine(true)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        speedContainer.addView(speedLimitSourceView)

        root.addView(speedContainer)
    }

    /**
     * attachTo, recenter pill (extracted 2026-11-08): the bottom-center Google-Maps-style re-center button.
     */
    private fun buildRecenterButton(root: FrameLayout) {
        // Bottom-Center: Google Maps Re-center Pill Button

        recenterBtn = TextView(context).apply {

            text = "Re-center"

            textSize = 14f

            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)

            setTextColor(COLOR_GOOGLE_BLUE_DARK)

            gravity = Gravity.CENTER

            background = makeCardBg(
                context,
                HudTokens.surfacePrimary(isNight),
                22,
                HudTokens.BORDER_PRIMARY,
                1
            )

            elevation = 8f * density

            minimumHeight = dp(HudTokens.PHONE.minTouchTargetDp)

            setPadding(dp(18), dp(10), dp(18), dp(10))

            visibility = View.GONE

            layoutParams = FrameLayout.LayoutParams(-2, -2).apply {

                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL

                setMargins(0, 0, 0, dp(108))

            }

            setOnClickListener { onRecenterClick() }

        }

        root.addView(recenterBtn)
    }



    /**

     * Remember a bottom-anchored control's authored bottom margin so the

     * insets pass can always recompute from the base, never accumulate.

     * The tag records the base margin (px); see [liftedBottomMargin].

     */

    private fun baseBottomMargin(view: View): Int {

        val lp = view.layoutParams as? FrameLayout.LayoutParams ?: return 0

        val existing = (view.tag as? Int)

        if (existing != null) return existing

        view.tag = lp.bottomMargin

        return lp.bottomMargin

    }



    /**

     * Lift every bottom-anchored HUD control above the navigation bar:

     * whenever the window reports a nav-bar inset, each control's bottom

     * margin becomes max(authored base, inset). Runs again on every

     * insets change (rotation, gesture/button nav switch, foldables).

     */

    /** Last navigation-bar inset reported by the window (px). */
    private var lastNavInsetPx: Int = 0

    /** Clearance the bottom notification dock needs (px); 0 when empty. */
    private var bottomStackClearancePx: Int = 0

    /**
     * Addendum 127: the bottom notification dock (MainActivity) reports
     * its footprint after every layout pass; the bottom control
     * clusters lift above the whole stack. [contentHeightPx] is the
     * dock's full footprint — its height plus its own bottom margin
     * (which follows the navigation-bar inset, Addendum 129) — and
     * only the 8dp visual gap is added here.
     */
    fun setBottomStackHeight(contentHeightPx: Int) {
        val clearance = if (contentHeightPx <= 0) 0 else contentHeightPx + dp(8)
        if (clearance == bottomStackClearancePx) return
        bottomStackClearancePx = clearance
        refreshBottomMargins()
    }

    /** Single writer of the bottom-anchored controls' bottom margins. */
    private fun refreshBottomMargins() {
        val dockBase = (bottomLeftContainer.tag as? Int) ?: dp(10)
        val dockBottom = stackedBottomMargin(dockBase, lastNavInsetPx, bottomStackClearancePx)
        setBottomMargin(bottomLeftContainer, dockBottom)

        val dockFootprint = if (bottomLeftContainer.visibility == View.VISIBLE) {
            val h = bottomLeftContainer.height.takeIf { it > 0 }
                ?: dp(HudTokens.PHONE.minTouchTargetDp)
            h + dp(8)
        } else 0
        val drivingBottom = dockBottom + dockFootprint
        if (::drivingStateView.isInitialized) {
            setBottomMargin(drivingStateView, drivingBottom)
        }

        val drivingFootprint = if (::drivingStateView.isInitialized &&
            drivingStateView.visibility == View.VISIBLE
        ) {
            val h = drivingStateView.height.takeIf { it > 0 }
                ?: dp(HudTokens.DRIVING_PILL_MIN_HEIGHT_DP)
            h + dp(6)
        } else 0
        val tier1Bottom = drivingBottom + drivingFootprint
        if (::bottomLeftControls.isInitialized) {
            setBottomMargin(bottomLeftControls, tier1Bottom)
        }
        setBottomMargin(speedContainer, tier1Bottom)

        val bottomLeftControlsH = if (::bottomLeftControls.isInitialized &&
            bottomLeftControls.visibility == View.VISIBLE
        ) {
            val measured = bottomLeftControls.height
            if (measured > 0) {
                measured
            } else {
                val speedH = dp(HudTokens.SPEED_PILL_HEIGHT_DP)
                val rav4H = if (::rav4TouchWrapper.isInitialized &&
                    rav4TouchWrapper.visibility == View.VISIBLE
                ) dp(HudTokens.PHONE.minTouchTargetDp) else 0
                speedH + rav4H
            }
        } else 0
        val recenterClearance = maxOf(dp(56), bottomLeftControlsH + dp(8))
        val recenterBase = (recenterBtn.tag as? Int) ?: dp(108)
        val recenterTarget = maxOf(
            recenterBottomMargin(recenterBase, lastNavInsetPx, bottomStackClearancePx, dp(48)),
            tier1Bottom + recenterClearance
        )
        setBottomMargin(recenterBtn, recenterTarget)
    }

    private fun setBottomMargin(view: View, target: Int) {
        val lp = view.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.bottomMargin != target) {
            lp.bottomMargin = target
            view.layoutParams = lp
        }
    }

    private fun applySystemBarInsets(root: FrameLayout) {
        val bottomAnchored = listOf(
            bottomLeftContainer, drivingStateView, bottomLeftControls, speedContainer, recenterBtn
        )
        bottomAnchored.forEach { baseBottomMargin(it) }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            lastNavInsetPx = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.navigationBars()
            ).bottom
            refreshBottomMargins()
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(root)
    }



    /** Icon/popup refresh: called from updateSpeed AND
     *  MainActivity.updateStatus (parked/toggle-off paths). */
    fun updateRav4BodyState() {
        if (!::rav4CarIconView.isInitialized) return
        val body = NavStateManager.watcherBodyStateForDisplay()
        val vis = if (body == null) View.GONE else View.VISIBLE
        val visChanged = ::rav4TouchWrapper.isInitialized &&
            rav4TouchWrapper.visibility != vis
        rav4CarIconView.visibility = vis
        if (::rav4TouchWrapper.isInitialized) rav4TouchWrapper.visibility = vis
        if (visChanged) refreshBottomMargins()
        if (body == null) {
            rav4Popup?.dismiss()
            rav4Popup = null
            rav4PopupView = null
        } else {
            rav4PopupView?.state = body
        }
    }

    fun dismissPopups() {
        rav4Popup?.dismiss()
        rav4Popup = null
        rav4PopupView = null
    }

    /** Car-icon tap: top-down popup (Bogala Connect only).
     *  DialogRegistry: no popup during driving lockout. */
    private fun showRav4Popup() {
        val body = NavStateManager.watcherBodyStateForDisplay()
            ?: return
        if (rav4Popup?.isShowing == true) return
        (context as? android.app.Activity)?.let {
            if (it.isFinishing || it.isDestroyed) return
        }
        val view = Rav4TopDownView(
            context, widthDp = 300f, collapsible = false
        ).apply { state = body }
        view.layoutParams = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL
        )
        val scroll = android.widget.ScrollView(context).apply {
            setPadding(dp(12), dp(12), dp(12), dp(12))
            addView(view)
        }
        lateinit var dialog: android.app.AlertDialog
        dialog = android.app.AlertDialog.Builder(context)
            .setView(scroll)
            .setPositiveButton("Close", null)
            .setOnDismissListener {
                if (rav4Popup === dialog) {
                    rav4Popup = null
                    rav4PopupView = null
                }
            }
            .create()
        if (DialogRegistry.show(dialog)) {
            rav4Popup = dialog
            rav4PopupView = view
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "watcher body: top-down popup opened (car icon)"
            )
        }
    }

    /**
     * Blinker/BSM corner badges (Paramesh correction
     * 2026-12-26): circular badge in each top corner below
     * search/banner — left = left signal+BSM L, right =
     * right signal+BSM R, BSM priority inside the badge.
     * Bogala Connect only; GONE when toggle-off/stale.
     * Attached before search/banner so they can never cover
     * them; top margin is pushed below both by MainActivity
     * via [setBlinkerBsmTopPx].
     */
    private fun buildBlinkerBsmCorners(root: FrameLayout) {
        fun corner(left: Boolean) =
            BlinkerBsmCornerView(context, left).apply {
                layoutParams = FrameLayout.LayoutParams(
                    dp(BlinkerBsm.BADGE_SIZE_DP),
                    dp(BlinkerBsm.BADGE_SIZE_DP)
                ).apply {
                    // Physical left/right: vehicle sides
                    // never mirror in RTL locales.
                    gravity = Gravity.TOP or
                        if (left) Gravity.LEFT else Gravity.RIGHT
                    // Default below search+chips+banner until
                    // MainActivity reports measured bottoms.
                    val sideM = sideMarginPx()
                    setMargins(sideM, dp(222), sideM, 0)
                }
            }
        blinkerBsmLeftView = corner(left = true)
        blinkerBsmRightView = corner(left = false)
        root.addView(blinkerBsmLeftView)
        root.addView(blinkerBsmRightView)
    }

    /** Move both corner badges below search/banner.
     *  [suppress] hides them while search results own the
     *  screen (badges would land on the bottom HUD). */
    fun setBlinkerBsmTopPx(topPx: Int, suppress: Boolean = false) {
        if (!::blinkerBsmLeftView.isInitialized ||
            !::blinkerBsmRightView.isInitialized) return
        blinkerBsmSuppressed = suppress
        applyBlinkerBsmVisibility()
        moveCorner(blinkerBsmLeftView, topPx)
        moveCorner(blinkerBsmRightView, topPx)
    }

    private var blinkerBsmSuppressed: Boolean = false
    private var blinkerBsmState: BlinkerBsm.State? = null

    private fun moveCorner(
        view: BlinkerBsmCornerView, topPx: Int
    ) {
        val lp = view.layoutParams
            as? FrameLayout.LayoutParams ?: return
        if (lp.topMargin != topPx) {
            lp.topMargin = topPx
            view.layoutParams = lp
        }
    }

    private fun applyBlinkerBsmVisibility() {
        if (!::blinkerBsmLeftView.isInitialized ||
            !::blinkerBsmRightView.isInitialized) return
        val shown = if (blinkerBsmSuppressed) null
            else blinkerBsmState
        blinkerBsmLeftView.setState(shown)
        blinkerBsmRightView.setState(shown)
    }

    /**
     * Blinker/BSM corner refresh (Bogala Connect gate +
     * freshness re-checked every call). Called from
     * updateSpeed and from MainActivity.updateStatus so
     * toggle-off/expiry hides the badges even when no speed
     * packet arrives (review r3).
     */
    fun updateDrivingHud() {
        blinkerBsmState = NavStateManager.blinkerBsmState()
        applyBlinkerBsmVisibility()
    }

    fun updateSpeed(speedMs: Double, speedLimitMs: Double) {

        val rawMph = speedMs * MS_TO_MPH

        val curMph = SpeedometerSmoother.filter(rawMph)

        speedValView.text = "$curMph"



        val limMph = if (speedLimitMs >= 1.0) (speedLimitMs * MS_TO_MPH).roundToInt() else 0
        // No current limit: last known dimmed + age, not blank/wrong.
        val stale = limMph <= 0 && NavStateManager.lastKnownSpeedLimitMph > 0
        val showMph = if (stale) NavStateManager.lastKnownSpeedLimitMph else limMph
        val offsetMph = NavStateManager.getSlcOffsetMph(showMph)
        speedLimitSign.alpha = if (stale) 0.45f else 1f
        speedLimitSign.setLimitAndOffset(showMph, offsetMph)
        if (stale && ::speedLimitSourceView.isInitialized) {
            speedLimitSourceView.text = NavStateManager.lastKnownAgeLabel()
            speedLimitSourceView.visibility = View.VISIBLE
        }



        isSpeeding = limMph > 0 && curMph > limMph

        val curWidthDp = screenWidthDp()
        val curFontScale = context.resources.configuration.fontScale
        if (curWidthDp != lastDockWidthDp || curFontScale != lastDockFontScale) {
            syncDockLayoutForConfig()
        }

        if (::drivingStateView.isInitialized) {
            val drivingLabel = NavStateManager.watcherDrivingLabel()
            if (drivingLabel == null) {
                val wasVisible = drivingStateView.visibility == View.VISIBLE
                drivingStateView.visibility = View.GONE
                lastRawDrivingLabel = null
                lastDrivingWidthDp = -1
                lastDrivingFontScale = -1f
                if (wasVisible) refreshBottomMargins()
            } else {
                val wasHidden = drivingStateView.visibility != View.VISIBLE
                val widthDp = screenWidthDp()
                val fontScale = context.resources.configuration.fontScale
                if (drivingLabel != lastRawDrivingLabel ||
                    widthDp != lastDrivingWidthDp ||
                    fontScale != lastDrivingFontScale
                ) {
                    lastRawDrivingLabel = drivingLabel
                    lastDrivingWidthDp = widthDp
                    lastDrivingFontScale = fontScale
                    val formatted = HudTokens.formatDrivingPillLines(
                        drivingLabel, widthDp, fontScale
                    )
                    val wrapped = formatted.contains('\n')
                    updatePillBackground(
                        drivingStateView,
                        HudTokens.surfaceSecondary(isNight),
                        if (wrapped) HudTokens.DRIVING_PILL_WRAPPED_RADIUS_DP
                        else HudTokens.DRIVING_PILL_RADIUS_DP,
                        HudTokens.BORDER_SECONDARY
                    )
                    drivingStateView.text = styleDrivingLabel(formatted)
                    drivingStateView.contentDescription =
                        if (accessibilityManager?.isEnabled == true) {
                            HudTokens.describeDrivingLabel(drivingLabel)
                        } else null
                }
                drivingStateView.visibility = View.VISIBLE
                if (wasHidden) refreshBottomMargins()
            }
        }

        updateDrivingHud()

        updateRav4BodyState()

        updateSpeedCardAppearance()

    }



    /**

     * Shows the speed limit's provenance under the sign (Feature 5):

     * "comma" for a payload-carried limit, "route" for a Mapbox-derived

     * one; hidden whenever there is no usable limit or source.

     */

    /**
     * Feature 14: a downloaded update is staged on the comma. The
     * state shows on the CAR STATE badge (deviceStateBadge), not the
     * connection pill and not a pill of its own (Param, 2026-11-20:
     * "Use car state pill for update ready, updating").
     * renderDeviceStateBadge does the rendering.
     */
    fun setUpdateReady(ready: Boolean) {
        updateReady = ready
        renderDeviceStateBadge()
    }

    /** Addendum 126: a user-confirmed install is pending. */
    fun setUpdatePending(pending: Boolean) {
        updatePending = pending
        renderDeviceStateBadge()
    }



    fun setSpeedLimitSource(source: String?, speedLimitMs: Double) {

        if (!::speedLimitSourceView.isInitialized) return

        val limMph = if (speedLimitMs >= 1.0) (speedLimitMs * MS_TO_MPH).roundToInt() else 0

        val label = if (limMph <= 0 && NavStateManager.lastKnownSpeedLimitMph > 0)
            NavStateManager.lastKnownAgeLabel()
        else SpeedLimitSource.label(source, limMph)

        if (label == null) {

            speedLimitSourceView.visibility = View.GONE

        } else {

            speedLimitSourceView.text = label

            speedLimitSourceView.visibility = View.VISIBLE

        }

    }



    private fun styleDrivingLabel(formatted: String): CharSequence {
        val ssb = SpannableStringBuilder(formatted)
        val len = formatted.length
        var i = 0
        while (i < len) {
            val c = formatted[i]
            when (c) {
                '│' -> ssb.setSpan(
                    ForegroundColorSpan(HudTokens.TEXT_MUTED),
                    i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                '◀', '▶' -> {
                    val unknown = i + 1 < len && formatted[i + 1] == '?'
                    val col = if (unknown) HudTokens.TEXT_MUTED
                        else HudTokens.DRIVING_SIGNAL_ACTIVE
                    ssb.setSpan(
                        ForegroundColorSpan(col),
                        i, if (unknown) i + 2 else i + 1,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                '◁', '▷' -> ssb.setSpan(
                    ForegroundColorSpan(HudTokens.DRIVING_SIGNAL_IDLE),
                    i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                '●' -> ssb.setSpan(
                    ForegroundColorSpan(HudTokens.DRIVING_BSM_ACTIVE),
                    i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                '○' -> ssb.setSpan(
                    ForegroundColorSpan(HudTokens.DRIVING_BSM_IDLE),
                    i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            i++
        }
        val firstLineEnd = formatted.indexOf('\n').let { if (it < 0) len else it }
        val noLeadIdx = formatted.indexOf("No lead")
        if (noLeadIdx >= 0 && noLeadIdx + 7 <= firstLineEnd) {
            ssb.setSpan(
                ForegroundColorSpan(HudTokens.TEXT_MUTED),
                noLeadIdx, noLeadIdx + 7, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        } else {
            val mphIdx = formatted.indexOf(" mph")
            if (mphIdx > 0 && mphIdx + 4 <= firstLineEnd) {
                val start = formatted.lastIndexOf(' ', mphIdx - 1).let {
                    if (it < 0) 0 else it + 1
                }
                ssb.setSpan(
                    ForegroundColorSpan(HudTokens.DRIVING_LEAD_LOCKED),
                    start, mphIdx + 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        tintKinematic(ssb, formatted, "a ", isAccel = true)
        tintKinematic(ssb, formatted, "d ", isAccel = false)
        return ssb
    }

    private fun tintKinematic(
        ssb: SpannableStringBuilder,
        text: String,
        prefix: String,
        isAccel: Boolean
    ) {
        var searchFrom = 0
        while (searchFrom < text.length) {
            val idx = text.indexOf(prefix, searchFrom)
            if (idx < 0) return
            val atBoundary = idx == 0 || text[idx - 1] == ' ' || text[idx - 1] == '\n'
            val valStart = idx + prefix.length
            var valEnd = valStart
            while (valEnd < text.length && !text[valEnd].isWhitespace()) valEnd++
            val parsed = if (atBoundary && valEnd > valStart) {
                text.substring(valStart, valEnd).toDoubleOrNull()
            } else null
            if (parsed != null) {
                // Dim the "a" / "d" prefix per spec section 4.
                ssb.setSpan(
                    ForegroundColorSpan(HudTokens.TEXT_MUTED),
                    idx, idx + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                val tint = if (isAccel) {
                    when {
                        parsed > 0.2 -> HudTokens.DRIVING_ACCEL_POS
                        parsed < -0.3 -> HudTokens.DRIVING_DECEL_WARN
                        else -> null
                    }
                } else {
                    if (parsed > 0.3) HudTokens.DRIVING_DECEL_WARN else null
                }
                if (tint != null) {
                    ssb.setSpan(
                        ForegroundColorSpan(tint),
                        valStart, valEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                return
            }
            searchFrom = idx + 1
        }
    }

    private fun updateSpeedCardAppearance() {

        if (isSpeeding) {

            speedValView.setTextColor(Color.WHITE)

            speedUnitView.setTextColor(0xEEFFFFFF.toInt())

            speedCard.background = makeCardBg(
                context, 0xFFD93025.toInt(), HudTokens.SPEED_PILL_RADIUS_DP
            )

        } else {

            speedValView.setTextColor(HudTokens.TEXT_PRIMARY)

            speedUnitView.setTextColor(HudTokens.TEXT_SECONDARY)

            speedCard.background = makeCardBg(
                context,
                HudTokens.surfacePrimary(isNight),
                HudTokens.SPEED_PILL_RADIUS_DP,
                HudTokens.BORDER_PRIMARY,
                1
            )

        }

    }



    fun updateBearing(bearingDeg: Double) {

        compassView.setBearing(bearingDeg)

    }



    fun showRoutes(routes: List<RouteOption>, selectedId: Int, onSelect: (RouteOption) -> Unit) {

        routesBar.removeAllViews()

        if (routes.size <= 1) {

            routesScroll.visibility = View.GONE

            return

        }

        val surfaceBg = HudTokens.surfaceSecondary(isNight)

        val borderCol = HudTokens.BORDER_SECONDARY

        val normalText = HudTokens.TEXT_PRIMARY

        val selBg = 0xFF1A73E8.toInt()



        for (r in routes) {

            val isSel = r.id == selectedId

            val cleanSummary = r.summary.split(",").firstOrNull()?.trim() ?: r.summary

            val chip = TextView(context).apply {

                text = if (cleanSummary.isNotBlank()) "${r.durationMin} min · $cleanSummary" else "${r.durationMin} min"

                textSize = 13f

                typeface = Typeface.create("sans-serif-medium", if (isSel) Typeface.BOLD else Typeface.NORMAL)

                setTextColor(if (isSel) Color.WHITE else normalText)

                background = if (isSel) makeCardBg(context, selBg, 18)

                else makeCardBg(context, surfaceBg, 18, borderCol, 1)

                setPadding(dp(14), dp(8), dp(14), dp(8))

                elevation = 6f * density

                maxLines = 1

                ellipsize = TextUtils.TruncateAt.END

                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(4), 0, dp(4), 0) }

                setOnClickListener { onSelect(r) }

            }

            routesBar.addView(chip)

        }

        routesScroll.visibility = View.VISIBLE

        routesScroll.scrollTo(0, 0)

    }



    fun hideRoutes() { routesScroll.visibility = View.GONE }



    fun setNavActive(active: Boolean) {
        altRoutesBtn.visibility = if (active) View.VISIBLE else View.GONE
        // Addendum 127: no margin writes here — the bottom clusters'
        // lift is driven by the notification dock's real height
        // (setBottomStackHeight). During navigation the TripInfoBar
        // is a dock child, so the lift follows it automatically.
    }



    fun applyTheme(night: Boolean) {

        isNight = night

        val primaryBg = HudTokens.surfacePrimary(night)
        val secondaryBg = HudTokens.surfaceSecondary(night)

        if (::bottomLeftContainer.isInitialized) {
            updatePillBackground(
                bottomLeftContainer,
                secondaryBg,
                if (dockWrapped) HudTokens.DRIVING_PILL_WRAPPED_RADIUS_DP
                else HudTokens.DOCK_RADIUS_DP,
                HudTokens.BORDER_SECONDARY
            )
        }

        statusLabelView.setTextColor(HudTokens.TEXT_PRIMARY)

        if (::drivingStateView.isInitialized) {
            val wrapped = drivingStateView.text?.contains('\n') == true
            updatePillBackground(
                drivingStateView,
                secondaryBg,
                if (wrapped) HudTokens.DRIVING_PILL_WRAPPED_RADIUS_DP
                else HudTokens.DRIVING_PILL_RADIUS_DP,
                HudTokens.BORDER_SECONDARY
            )
        }

        if (::speedLimitSourceView.isInitialized) {
            speedLimitSourceView.background = makeCardBg(
                context, secondaryBg, 8, HudTokens.BORDER_SECONDARY, 1
            )
        }

        if (::rav4CarIconView.isInitialized) {
            rav4CarIconView.background = makeCardBg(
                context, secondaryBg, HudTokens.VEHICLE_PILL_RADIUS_DP, HudTokens.BORDER_SECONDARY, 1
            )
            rav4CarIconView.setTextColor(HudTokens.TEXT_PRIMARY)
        }

        settingsBtn.applyTheme(night)

        if (::voltagePill.isInitialized) {
            val currentV = NavStateManager.latestPower?.voltageV
            if (currentV != null && currentV > 1.0 && currentV < 11.9) {
                voltagePill.setTextColor(COLOR_ACCENT_AMBER)
            } else {
                voltagePill.setTextColor(HudTokens.TEXT_PRIMARY)
            }
        }

        if (::gpuPill.isInitialized) {
            gpuPill.setTextColor(
                HudTokens.gpuThermalAccent(gpuPill.text.toString(), latestGpuReporting)
            )
        }

        updateSpeedCardAppearance()

        recenterBtn.background = makeCardBg(context, primaryBg, 22, HudTokens.BORDER_PRIMARY, 1)

        recenterBtn.setTextColor(COLOR_GOOGLE_BLUE_DARK)

        compassView.applyTheme(night)
        if (::muteBtn.isInitialized) muteBtn.applyTheme(night)

        altRoutesBtn.applyTheme(night)

        if (::gpsFeedBtn.isInitialized) gpsFeedBtn.applyTheme(night)

    }



    fun setAltRouteOverviewActive(active: Boolean) { altRoutesBtn.setOverviewActive(active) }

    fun showRecenter() { recenterBtn.visibility = View.VISIBLE }

    fun hideRecenter() { recenterBtn.visibility = View.GONE }



    fun updateDeviceState(state: String?) {

        lastDeviceState = state

        renderDeviceStateBadge()

        refreshUnifiedStatusPill()

    }



    /**
     * Renders the car state badge. While a comma update is staged,
     * the badge carries the update state instead (Param, 2026-11-20:
     * "Use car state pill for update ready, updating") and its tap
     * opens the software dialog; otherwise it shows the car state
     * (Parked / Driving / Standby) with its usual tap.
     */
    private fun setDeviceBadgeVisible(visible: Boolean) {
        val vis = if (visible) View.VISIBLE else View.GONE
        deviceStateBadge.visibility = vis
        if (::deviceStateTouchWrapper.isInitialized) deviceStateTouchWrapper.visibility = vis
        if (::deviceStateDivider.isInitialized) deviceStateDivider.visibility = vis
    }

    private fun applyDeviceStateBadge(
        label: String,
        textColor: Int,
        bgColor: Int,
        borderColor: Int,
        onClick: () -> Unit
    ) {
        deviceStateBadge.text = label
        deviceStateBadge.setTextColor(textColor)
        updatePillBackground(deviceStateBadge, bgColor, 10, borderColor)
        setDeviceBadgeVisible(true)
        if (::deviceStateTouchWrapper.isInitialized) {
            deviceStateTouchWrapper.contentDescription = label
            deviceStateTouchWrapper.setOnClickListener { onClick() }
        }
    }

    private fun renderDeviceStateBadge() {
        if (!::deviceStateBadge.isInitialized) return
        if (updatePending) {
            applyDeviceStateBadge(
                label = "⬆️ Updating…",
                textColor = COLOR_ACCENT_AMBER,
                bgColor = HudTokens.withAlpha(COLOR_BADGE_AMBER_BG, 210),
                borderColor = COLOR_ACCENT_AMBER,
                onClick = { onUpdateBadgeClick?.invoke() }
            )
            return
        }
        if (updateReady) {
            applyDeviceStateBadge(
                label = "⬆️ Update ready",
                textColor = COLOR_ACCENT_AMBER,
                bgColor = HudTokens.withAlpha(COLOR_BADGE_AMBER_BG, 210),
                borderColor = COLOR_ACCENT_AMBER,
                onClick = { onUpdateBadgeClick?.invoke() }
            )
            return
        }
        val state = lastDeviceState
        if (state.isNullOrBlank()) {
            setDeviceBadgeVisible(false)
            return
        }
        val s = state.trim().lowercase()
        when (s) {
            "parked", "offroad" -> applyDeviceStateBadge(
                label = "🅿️ ${s.replaceFirstChar { it.uppercase() }}",
                textColor = COLOR_ACCENT_AMBER,
                bgColor = HudTokens.withAlpha(COLOR_BADGE_AMBER_BG, 210),
                borderColor = COLOR_ACCENT_AMBER,
                onClick = { onStatusClick() }
            )
            "driving", "started", "engaged" -> applyDeviceStateBadge(
                label = "🚗 ${s.replaceFirstChar { it.uppercase() }}",
                textColor = COLOR_ACCENT_GREEN,
                bgColor = HudTokens.withAlpha(COLOR_BADGE_GREEN_BG, 210),
                borderColor = COLOR_ACCENT_GREEN,
                onClick = { onStatusClick() }
            )
            "standby" -> applyDeviceStateBadge(
                label = "⏸️ Standby",
                textColor = COLOR_ACCENT_CYAN,
                bgColor = 0xD20B2535.toInt(),
                borderColor = COLOR_ACCENT_CYAN,
                onClick = { onStatusClick() }
            )
            else -> setDeviceBadgeVisible(false)
        }
    }



    /** Standalone: GPU/voltage/device/status pills are comma UI —
     *  hidden entirely until fresh comma contact. */
    fun setCommaPresent(present: Boolean) {
        if (!::bottomLeftContainer.isInitialized) return
        val target = if (present) View.VISIBLE else View.GONE
        if (bottomLeftContainer.visibility != target) {
            bottomLeftContainer.visibility = target
            refreshBottomMargins()
        }
    }

    fun updateVoltage(power: PowerState?) {

        val vNum = if (power != null && power.voltageV > 1.0) {

            "%.1f".format(power.voltageV)

        } else {

            "--.-"

        }


        if (::voltagePill.isInitialized) {

            voltagePill.text = "🔋 ${vNum}V"

            if (power != null && power.voltageV > 1.0 && power.voltageV < 11.9) {

                voltagePill.setTextColor(COLOR_ACCENT_AMBER)

            } else {

                voltagePill.setTextColor(HudTokens.TEXT_PRIMARY)

            }

        }

    }



    /** GPU pill text from the layer-2 parse of the last monitor
     *  payload; thermal tint for reported temp, amber when dock reports nothing. */
    fun updateGpu(gpu: GpuStatus?) {
        if (!::gpuPill.isInitialized) return
        if (gpuPill.visibility != View.VISIBLE) {
            gpuPill.visibility = View.VISIBLE
            if (::gpuDivider.isInitialized) gpuDivider.visibility = View.VISIBLE
        }
        val pillText = gpu?.pillText() ?: "GPU —"
        if (gpuPill.text != pillText) gpuPill.text = pillText
        latestGpuReporting = gpu == null || gpu.egpuReporting
        gpuPill.setTextColor(
            HudTokens.gpuThermalAccent(pillText, latestGpuReporting)
        )
    }

    /** Comma Connect GPU pill from athena deviceState; null
     *  hides it instead of showing "GPU —". */
    fun updateGpuCommaConnect(text: String?) {
        if (!::gpuPill.isInitialized) return
        if (text == null) {
            if (gpuPill.visibility != View.GONE) {
                gpuPill.visibility = View.GONE
                if (::gpuDivider.isInitialized) gpuDivider.visibility = View.GONE
            }
        } else {
            if (gpuPill.visibility != View.VISIBLE) {
                gpuPill.visibility = View.VISIBLE
                if (::gpuDivider.isInitialized) gpuDivider.visibility = View.VISIBLE
            }
            if (gpuPill.text != text) gpuPill.text = text
            latestGpuReporting = true
            gpuPill.setTextColor(HudTokens.gpuThermalAccent(text, reporting = true))
        }
    }

    fun updateFreshness(
        result: NavStateManager.FreshnessResult =
            NavStateManager.evaluateFreshness()) {
        val ageMs = result.ageMs
        val band = result.band
        if (ageMs == null || band == null) {
            latestFreshnessText = "Waiting for comma data"
            freshnessDotOverride = null
        } else {
            val ageText = StaleDataPolicy.ageText(ageMs)
            when (band) {
                StaleDataPolicy.Band.LIVE_NOW -> {
                    latestFreshnessText = "LIVE"
                    freshnessDotOverride = null }
                StaleDataPolicy.Band.LIVE -> {
                    latestFreshnessText = "LIVE · $ageText"
                    freshnessDotOverride = null }
                StaleDataPolicy.Band.STALE -> {
                    latestFreshnessText = "STALE · $ageText"
                    freshnessDotOverride = COLOR_ACCENT_AMBER }
                StaleDataPolicy.Band.OFFLINE -> {
                    latestFreshnessText = "OFFLINE · $ageText"
                    freshnessDotOverride = COLOR_ACCENT_RED }
            }
        }
        refreshUnifiedStatusPill()
        if (rav4Popup?.isShowing == true) {
            updateRav4BodyState()
            rav4PopupView?.invalidate()
        }
    }

    fun updateStatus(commaIp: String?, commaFound: Boolean, isGalaxyCloud: Boolean = false, isScanning: Boolean = false) {

        // Layer 3 only paints: the pill's text/dot decision lives in

        // ConnectionStatus (layer 2). Every live read is gathered here

        // and passed in as facts — including the BLE bridge state,

        // which alone decides the bluetooth mode (a comma found over

        // WiFi or Cloud must not mask a down bridge as "connected").

        val mode = NavStateManager.connectionMode

        val result = ConnectionStatus.resolve(

            ConnectionStatus.Input(

                simulating = SimulationEngine.isSimulating,

                mode = mode,

                commaFound = commaFound,

                commaIp = commaIp,

                isGalaxyCloud = isGalaxyCloud,

                isScanning = isScanning,

                bleConnected = BleBridgeClient.isSharedClientConnected(),

                cloudHasPassword = GalaxyCloudSession.hasPassword(),

                cloudAuthFailed = GalaxyCloudSession.authFailed,

                transportKey = when (NavStateManager.activeTransport) {

                    NavStateManager.TransportType.BLUETOOTH -> "bluetooth"

                    NavStateManager.TransportType.IP -> "ip"

                    NavStateManager.TransportType.CLOUD -> "cloud"

                    NavStateManager.TransportType.NONE -> "none"

                },

                bleLinkUp = NavStateManager.isBleConnected,
                stockEngineActive = mode == "auto" &&
                    AthenaNavStore.create(context).preference() ==
                    NavTargetPreference.ATHENA

            )

        )

        latestConnectionText = result.text

        latestDotColor = when (result.dot) {

            ConnectionStatus.Dot.GREEN -> COLOR_ACCENT_GREEN

            ConnectionStatus.Dot.BLUE -> COLOR_GOOGLE_BLUE_LIGHT

            ConnectionStatus.Dot.RED -> COLOR_ACCENT_RED

            ConnectionStatus.Dot.AMBER -> COLOR_ACCENT_AMBER

            ConnectionStatus.Dot.MUTED -> COLOR_TEXT_MUTED

        }

        refreshUnifiedStatusPill()

        Log.i("HudOverlay", "Status updated: '${statusLabelView.text}' (mode=$mode, commaFound=$commaFound)")

    }



    private fun refreshUnifiedStatusPill() {

        if (!::statusLabelView.isInitialized) return

        // The connection pill shows connection state only. Update-ready
        // lives on the CAR STATE badge (deviceStateBadge) — Param's
        // correction, 2026-11-20: "You used connection pill not car
        // state pill."
        statusDotView.setColor(freshnessDotOverride ?: latestDotColor)

        // Phone counterpart of the car screen's pulsing GPS pill: while

        // the phone feeds its location to the comma, the pill says so.

        val isSharing = GpsFeedIndicator.shouldShow(PhoneGpsFeeder.isSharingNow)

        // Use maxLines (API 16) instead of TextView.isSingleLine getter (API 29) for minSdk 28.
        if (statusPill.contentDescription == null || (statusLabelView.maxLines == 1) == chipExpanded) {
            statusLabelView.isSingleLine = !chipExpanded
            statusLabelView.maxLines = if (chipExpanded) 2 else 1
            statusPill.contentDescription =
                (if (chipExpanded) "Comma status expanded, tap to collapse"
                else "Comma status, tap to expand") +
                    ", long-press for connection mode"
        }
        val chipText = (if (chipExpanded) {
            CommaChipPolicy.expanded(
                latestConnectionText,
                CommaInternetState.current(),
                isSharing,
                latestFreshnessText
            )
        } else {
            CommaChipPolicy.collapsed(latestConnectionText)
        }) + if (chipExpanded) " ▾" else " ▸"
        if (statusLabelView.text != chipText) statusLabelView.text = chipText

        updateGpsSharing(isSharing)

    }



    fun updateGpsSharing(isSharing: Boolean) {

        if (!::gpsFeedBtn.isInitialized) return

        val targetVis = if (GpsFeedIndicator.shouldShow(isSharing)) View.VISIBLE else View.GONE

        if (gpsFeedBtn.visibility != targetVis) {

            gpsFeedBtn.visibility = targetVis

        }

    }



    companion object {

        private const val MS_TO_MPH = Units.MS_TO_MPH



        const val COLOR_BACKGROUND = 0xFF131314.toInt()

        const val COLOR_SURFACE_DARK = 0xFF1E1F20.toInt()

        const val COLOR_BORDER_DARK = 0xFF3C4043.toInt()

        const val COLOR_BORDER_LIGHT = 0xFFDADCE0.toInt()

        const val COLOR_TEXT_PRIMARY_LIGHT = 0xFF202124.toInt()

        const val COLOR_TEXT_MUTED_LIGHT = 0xFF5F6368.toInt()



        const val COLOR_BORDER = 0xFF3C4043.toInt()

        const val COLOR_SURFACE_LIGHT = 0xFF28292A.toInt()

        const val COLOR_TEXT_MUTED = 0xFF9AA0A6.toInt()

        const val COLOR_ACCENT_CYAN = 0xFF8AB4F8.toInt()

        const val COLOR_ACCENT_GREEN = 0xFF34A853.toInt()

        const val COLOR_ACCENT_AMBER = 0xFFFBBC04.toInt()

        const val COLOR_ACCENT_RED = 0xFFEA4335.toInt()

        const val COLOR_GOOGLE_BLUE_DARK = 0xFF8AB4F8.toInt()

        const val COLOR_GOOGLE_BLUE_LIGHT = 0xFF1A73E8.toInt()

        const val COLOR_BADGE_AMBER_BG = 0xFF2D2412.toInt()

        const val COLOR_BADGE_GREEN_BG = 0xFF0D3520.toInt()



        fun makeCardBg(

            context: Context,

            color: Int,

            cornerRadiusDp: Int,

            strokeColor: Int = Color.TRANSPARENT,

            strokeWidthDp: Int = 0

        ): GradientDrawable {

            val d = context.resources.displayMetrics.density

            return GradientDrawable().apply {

                shape = GradientDrawable.RECTANGLE

                setColor(color)

                cornerRadius = cornerRadiusDp * d

                if (strokeWidthDp > 0) setStroke((strokeWidthDp * d).roundToInt(), strokeColor)

            }

        }

    }

}



/**

 * Small status indicator circle drawn on Canvas.

 */

class StatusDotView(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {

        style = Paint.Style.FILL

        color = 0xFF9AA0A6.toInt()

    }



    fun setColor(c: Int) {

        if (paint.color != c) {

            paint.color = c

            invalidate()

        }

    }



    override fun onDraw(canvas: Canvas) {

        val r = min(width, height) / 2f

        canvas.drawCircle(width / 2f, height / 2f, r, paint)

    }

}



/**

 * Clean Material 3 circular Settings button with a vector gear icon drawn on Canvas.

 */

class SettingsGearView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = HudTokens.SURFACE_SECONDARY_DARK
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = HudTokens.BORDER_SECONDARY
    }

    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        strokeCap = Paint.Cap.ROUND
        color = HudTokens.TEXT_PRIMARY
    }

    fun applyTheme(night: Boolean) {
        bgPaint.color = HudTokens.surfaceSecondary(night)
        borderPaint.color = HudTokens.BORDER_SECONDARY
        iconPaint.color = HudTokens.TEXT_PRIMARY
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(min(cx, cy) - 1.5f, (HudTokens.RAIL_BUTTON_VISUAL_DP / 2f) * density)
        if (r <= 0f) return
        canvas.drawCircle(cx, cy, r, bgPaint)
        canvas.drawCircle(cx, cy, r, borderPaint)

        // Draw crisp Material gear icon
        val gearR = r * 0.28f
        val toothInner = r * 0.34f
        val toothOuter = r * 0.46f
        canvas.drawCircle(cx, cy, gearR, iconPaint)
        for (i in 0 until 8) {
            val angle = Math.toRadians(i * 45.0)
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()
            canvas.drawLine(
                cx + cosA * toothInner,
                cy + sinA * toothInner,
                cx + cosA * toothOuter,
                cy + sinA * toothOuter,
                iconPaint
            )
        }
    }

}

