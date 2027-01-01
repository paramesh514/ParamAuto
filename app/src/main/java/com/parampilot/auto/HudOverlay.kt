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
    private val typefaceMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val typefaceMediumBold: Typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    private val typefaceBold: Typeface = Typeface.create("sans-serif", Typeface.BOLD)

    private val accessibilityManager =
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as?
            android.view.accessibility.AccessibilityManager

    private fun dp(v: Int) = (v * density).roundToInt()

    private fun sideMarginPx(modern: Boolean = HudTokens.modernEnabled()): Int {
        val widthDp = (context.resources.displayMetrics.widthPixels / density).roundToInt()
        return dp(HudTokens.phoneSideMarginDp(widthDp, modern))
    }

    private fun screenWidthDp(): Int =
        (context.resources.displayMetrics.widthPixels / density).roundToInt()

    private fun detachFromParent(view: View) {
        (view.parent as? android.view.ViewGroup)?.removeView(view)
    }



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
    private lateinit var legacyBottomRow: LinearLayout
    private lateinit var statusDivider: View
    private var dockWrapped: Boolean = false
    private var lastDockWidthDp: Int = -1
    private var lastDockFontScale: Float = -1f
    private var appliedModern: Boolean? = null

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
    private lateinit var speedRow: LinearLayout





    private lateinit var altRoutesBtn: AltRouteView

    private lateinit var gpsFeedBtn: GpsSharingView

    private lateinit var compassView: CompassView
    private lateinit var muteBtn: MuteButtonView
    private var soundToast: android.widget.Toast? = null
    private val muteListener: (VoiceGuidancePrefs.SoundMode) -> Unit = {
        // Read latest persisted mode in the post: captured mode
        // can be stale after rapid taps (review r1).
        if (::muteBtn.isInitialized) muteBtn.post {
            muteBtn.setSoundMode(
                VoiceGuidancePrefs.mode(muteBtn.context))
        }
    }

    private lateinit var speedLimitSign: SpeedLimitSignView

    private lateinit var speedLimitSourceView: TextView

    private lateinit var drivingStateView: TextView

    private lateinit var blinkerBsmLeftView: BlinkerBsmCornerView
    private lateinit var blinkerBsmRightView: BlinkerBsmCornerView

    private lateinit var rav4CarIconView: TextView
    private var rav4Popup: android.app.AlertDialog? = null
    private var rav4PopupView: Rav4TopDownView? = null
    private var rav4PopupTelemetry: TextView? = null

    // Param Connect (beta) auto car screen (phone, ON only):
    // full-screen v7 panel; the map overlay (search/bottom/
    // speed/routes) is REMOVED while it shows (Paramesh,
    // 2026-12-30), restored exactly on the map screen.
    // Shown automatically, never by a click.
    private lateinit var carScreenPanel: LinearLayout
    private lateinit var carScreenHero: CarHeroView
    private lateinit var carScreenTitle: TextView
    private lateinit var carScreenHeadline: TextView
    private lateinit var carScreenSubline: TextView
    private lateinit var carScreenActionsRow: LinearLayout
    private lateinit var carScreenRowsBox: LinearLayout
    private var carScreenActionIds: List<CarIconId>? = null
    private var carScreenRowIds: List<CarIconId>? = null
    private val carActionSubs = mutableMapOf<CarIconId, TextView>()
    private val carActionBoxes = mutableMapOf<CarIconId, View>()
    private val carRowSubs = mutableMapOf<CarIconId, TextView>()
    private val carRowBoxes = mutableMapOf<CarIconId, View>()
    private var lastRefreshTapMs: Long = -2_000L
    /** UI-only age tick while car screen shows (no network):
     *  subline age must advance honestly (review r1). */
    private val carAgeTick = object : Runnable {
        override fun run() {
            if (!carScreenShowing) return
            if (carScreenPanel.visibility == View.VISIBLE) {
                refreshCarScreen()
            }
            if (carScreenShowing &&
                carScreenPanel.isAttachedToWindow) {
                carScreenPanel.removeCallbacks(this)
                carScreenPanel.postDelayed(this, 30_000L)
            }
        }
    }
    private val refreshResetTick = Runnable {
        if (carActionSubs[CarIconId.REFRESH]?.text in
            listOf("Syncing…", "Not connected")) {
            carActionSubs[CarIconId.REFRESH]?.text = "Sync"
            carActionBoxes[CarIconId.REFRESH]
                ?.contentDescription = "Refresh: Sync"
        }
    }
    private var lastParamScreen: ParamConnectLayout.Screen? = null
    /** Every map-only HUD view lives in this container so the
     *  CAR screen removes the whole map overlay (search is in
     *  MainActivity's twin container) without touching any
     *  child visibility state — setters keep working while
     *  hidden and MAP restores the exact prior overlay. */
    private lateinit var mapOverlayContainer: FrameLayout
    private var carScreenShowing: Boolean = false
    /** MainActivity hides/shows its search+bottom containers. */
    var onCarScreenChanged: ((Boolean) -> Unit)? = null
    /** "Where to?" tap: reveal search on demand (no trap). */
    var onWhereToClick: (() -> Unit)? = null
    /** Refresh circle tap: wake watcher sync (event, no poll). */
    var onRefreshClick: (() -> Boolean)? = null
    fun isCarScreenShowing(): Boolean = carScreenShowing
    private lateinit var carScreenGear: SettingsGearView
    /** Search revealed over car screen: hide panel from
     *  TalkBack so focus cannot land on occluded views. */
    fun setCarScreenAccessibilityHidden(hidden: Boolean) {
        if (!::carScreenPanel.isInitialized) return
        carScreenPanel.importantForAccessibility = if (hidden)
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        carScreenPanel.descendantFocusability = if (hidden)
            android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
            else android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
    }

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

        mapOverlayContainer = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(mapOverlayContainer)
        buildBlinkerBsmCorners(mapOverlayContainer)
        buildBottomLeftCluster(mapOverlayContainer)
        buildDrivingPill(mapOverlayContainer)
        buildBottomLeftControls(mapOverlayContainer)
        buildRoutesBar(mapOverlayContainer)
        buildSpeedCluster(mapOverlayContainer)
        buildRecenterButton(mapOverlayContainer)
        // Car panel last: above the (hidden-on-CAR) overlay.
        buildCarScreen(root)

        applyLayoutMode(HudTokens.modernEnabled())

        applySystemBarInsets(root)

        updateGpsSharing(PhoneGpsFeeder.isSharingNow)

    }

    private fun syncModernModeIfNeeded() {
        if (!::bottomLeftContainer.isInitialized || !::speedContainer.isInitialized) return
        val modern = HudTokens.modernEnabled()
        if (appliedModern != modern) {
            applyLayoutMode(modern)
            applyTheme(isNight)
        }
    }

    /**
     * Reconfigures the phone HUD between the legacy (129) layout when Param Connect (beta)
     * Connect is OFF and the modern tiered glass layout when ON. Reuses all
     * existing view instances so toggle transitions are allocation-light and
     * require no Activity recreation.
     */
    private fun applyLayoutMode(modern: Boolean) {
        appliedModern = modern
        val sideM = sideMarginPx(modern)
        applyCornerBadgeMargins(sideM)
        applyBottomClusterMode(modern, sideM)
        applyRightRailAndSpeedMode(modern, sideM)
        applyModeColors(modern)
        renderDeviceStateBadge()
        updateSpeedCardAppearance()
        refreshBottomMargins()
        // Toggle ON/OFF flips the auto screen immediately.
        refreshCarScreen()
    }

    private fun applyCornerBadgeMargins(sideM: Int) {
        if (!::blinkerBsmLeftView.isInitialized || !::blinkerBsmRightView.isInitialized) return
        updateCornerHorizontalMargin(blinkerBsmLeftView, sideM)
        updateCornerHorizontalMargin(blinkerBsmRightView, sideM)
    }

    private fun updateCornerHorizontalMargin(view: View, sideM: Int) {
        val lp = view.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.leftMargin != sideM || lp.rightMargin != sideM) {
            lp.leftMargin = sideM
            lp.rightMargin = sideM
            view.layoutParams = lp
        }
    }

    private fun applyBottomClusterMode(modern: Boolean, sideM: Int) {
        val touchMinPx = dp(HudTokens.PHONE.minTouchTargetDp)
        val tnum = HudTokens.fontFeatureTabular(modern)

        detachFromParent(gpuPill)
        detachFromParent(gpuDivider)
        detachFromParent(voltagePill)
        detachFromParent(deviceStateDivider)
        detachFromParent(deviceStateTouchWrapper)
        detachFromParent(deviceStateBadge)
        detachFromParent(statusDivider)
        detachFromParent(statusPill)
        dockPrimaryRow.removeAllViews()
        dockSecondaryRow.removeAllViews()
        legacyBottomRow.removeAllViews()
        bottomLeftContainer.removeAllViews()
        dockWrapped = false
        lastDockWidthDp = -1
        lastDockFontScale = -1f

        if (modern) {
            bottomLeftContainer.apply {
                gravity = Gravity.CENTER_VERTICAL
                elevation = 4f * density
                minimumHeight = touchMinPx
                setPadding(dp(8), 0, dp(8), 0)
                updatePillBackground(
                    this,
                    HudTokens.surfaceSecondary(isNight, modern = true),
                    HudTokens.DOCK_RADIUS_DP,
                    HudTokens.BORDER_SECONDARY,
                    1
                )
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.START
                    setMargins(sideM, 0, sideM, dp(10))
                }
                tag = dp(10)
            }

            gpuPill.apply {
                textSize = 11f
                typeface = typefaceMedium
                fontFeatureSettings = tnum
                elevation = 0f
                background = null
                minHeight = touchMinPx
                minWidth = touchMinPx
                setPadding(dp(4), 0, dp(4), 0)
                layoutParams = LinearLayout.LayoutParams(-2, -2)
            }
            dockPrimaryRow.addView(gpuPill)
            gpuDivider.visibility = gpuPill.visibility
            dockPrimaryRow.addView(gpuDivider)

            voltagePill.apply {
                textSize = 11f
                typeface = typefaceMedium
                fontFeatureSettings = tnum
                elevation = 0f
                background = null
                minHeight = touchMinPx
                minWidth = touchMinPx
                setPadding(dp(4), 0, dp(4), 0)
                layoutParams = LinearLayout.LayoutParams(-2, -2)
            }
            dockPrimaryRow.addView(voltagePill)
            dockPrimaryRow.addView(deviceStateDivider)

            deviceStateBadge.apply {
                textSize = 11f
                elevation = 0f
                setPadding(dp(6), dp(2), dp(6), dp(2))
                setOnClickListener(null)
                isClickable = false
                isFocusable = false
                layoutParams = FrameLayout.LayoutParams(-2, -2).apply {
                    gravity = Gravity.CENTER
                }
            }
            deviceStateTouchWrapper.apply {
                isClickable = true
                isFocusable = true
                addView(deviceStateBadge)
            }
            dockPrimaryRow.addView(deviceStateTouchWrapper)

            statusDivider.visibility = View.VISIBLE
            dockPrimaryRow.addView(statusDivider)

            statusPill.apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                elevation = 0f
                background = null
                minimumHeight = touchMinPx
                minimumWidth = dp(64)
                setPadding(dp(4), 0, dp(4), 0)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            statusDotView.layoutParams = LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                setMargins(0, 0, dp(5), 0)
            }
            statusLabelView.apply {
                textSize = 11f
                fontFeatureSettings = tnum
            }
            dockPrimaryRow.addView(statusPill)
            dockSecondaryRow.visibility = View.GONE
            bottomLeftContainer.addView(dockPrimaryRow)
            bottomLeftContainer.addView(dockSecondaryRow)
            syncDockLayoutForConfig()
        } else {
            val cardBg = HudTokens.surfaceSecondary(isNight, modern = false)
            val borderCol = HudTokens.borderSecondary(isNight, modern = false)
            deviceStateTouchWrapper.apply {
                setOnClickListener(null)
                isClickable = false
                isFocusable = false
                visibility = View.GONE
            }
            bottomLeftContainer.apply {
                gravity = Gravity.START
                elevation = 0f
                minimumHeight = 0
                setPadding(0, 0, 0, 0)
                background = null
                layoutParams = FrameLayout.LayoutParams(-2, -2).apply {
                    gravity = Gravity.BOTTOM or Gravity.START
                    setMargins(dp(8), 0, dp(80), dp(32))
                }
                tag = dp(32)
            }

            gpuPill.apply {
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                fontFeatureSettings = null
                elevation = 6f * density
                updatePillBackground(this, COLOR_SURFACE_DARK, 14, COLOR_BORDER_DARK, 1)
                minHeight = 0
                minWidth = 0
                maxWidth = Int.MAX_VALUE
                setPadding(dp(8), dp(4), dp(8), dp(4))
                layoutParams = LinearLayout.LayoutParams(-2, dp(HudTokens.LEGACY_DOCK_PILL_HEIGHT_DP)).apply {
                    gravity = Gravity.START
                    setMargins(0, 0, 0, dp(6))
                }
            }
            bottomLeftContainer.addView(gpuPill)

            voltagePill.apply {
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                fontFeatureSettings = null
                elevation = 6f * density
                updatePillBackground(this, cardBg, 14, borderCol, 1)
                minHeight = 0
                minWidth = 0
                maxWidth = Int.MAX_VALUE
                setPadding(dp(8), dp(4), dp(8), dp(4))
                layoutParams = LinearLayout.LayoutParams(-2, dp(HudTokens.LEGACY_DOCK_PILL_HEIGHT_DP)).apply {
                    gravity = Gravity.START
                    setMargins(0, 0, 0, dp(6))
                }
            }
            bottomLeftContainer.addView(voltagePill)

            deviceStateBadge.apply {
                textSize = 12f
                elevation = 6f * density
                maxWidth = Int.MAX_VALUE
                setPadding(dp(8), dp(4), dp(8), dp(4))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(-2, dp(HudTokens.LEGACY_DOCK_PILL_HEIGHT_DP)).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setMargins(0, 0, dp(6), 0)
                }
            }
            legacyBottomRow.addView(deviceStateBadge)

            statusPill.apply {
                gravity = Gravity.CENTER_VERTICAL
                elevation = 6f * density
                updatePillBackground(
                    this, cardBg, HudTokens.LEGACY_STATUS_PILL_RADIUS_DP, borderCol, 1
                )
                minimumHeight = dp(HudTokens.LEGACY_DOCK_PILL_HEIGHT_DP)
                minimumWidth = 0
                setPadding(dp(10), dp(5), dp(10), dp(5))
                layoutParams = LinearLayout.LayoutParams(-2, -2)
            }
            statusDotView.layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                setMargins(0, 0, dp(6), 0)
            }
            statusLabelView.apply {
                textSize = 12f
                fontFeatureSettings = null
            }
            legacyBottomRow.addView(statusPill)
            bottomLeftContainer.addView(legacyBottomRow)
        }
    }

    private fun applyRailButtonLayout(btn: View, sizePx: Int, elevationPx: Float) {
        btn.elevation = elevationPx
        val lp = btn.layoutParams as? LinearLayout.LayoutParams
        val bottomM = dp(8)
        if (lp != null) {
            if (lp.width != sizePx || lp.height != sizePx || lp.bottomMargin != bottomM ||
                lp.gravity != Gravity.CENTER_HORIZONTAL
            ) {
                lp.width = sizePx
                lp.height = sizePx
                lp.gravity = Gravity.CENTER_HORIZONTAL
                lp.setMargins(0, 0, 0, bottomM)
                btn.layoutParams = lp
            }
        } else {
            btn.layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, bottomM)
            }
        }
    }

    private fun applyRightRailAndSpeedMode(modern: Boolean, sideM: Int) {
        val railBtnPx = dp(HudTokens.railButtonSizeDp(modern))
        val railElevation = (if (modern) 4f else 6f) * density
        val tnum = HudTokens.fontFeatureTabular(modern)

        detachFromParent(speedCard)
        detachFromParent(settingsBtn)

        applyRailButtonLayout(altRoutesBtn, railBtnPx, railElevation)
        applyRailButtonLayout(gpsFeedBtn, railBtnPx, railElevation)
        applyRailButtonLayout(muteBtn, railBtnPx, railElevation)
        applyRailButtonLayout(compassView, railBtnPx, railElevation)

        speedLimitSign.layoutParams = LinearLayout.LayoutParams(
            dp(HudTokens.speedLimitSignWidthDp(modern)),
            dp(HudTokens.speedLimitSignHeightDp(modern))
        ).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setMargins(0, 0, 0, dp(if (modern) 4 else 8))
        }
        speedLimitSign.applyStyle(modern)

        speedRow.visibility = if (modern) View.VISIBLE else View.GONE

        if (modern) {
            speedLimitSourceView.apply {
                setTextColor(HudTokens.TEXT_PRIMARY)
                updatePillBackground(
                    this,
                    HudTokens.surfaceSecondary(isNight, modern = true),
                    8,
                    HudTokens.BORDER_SECONDARY,
                    1
                )
                setPadding(dp(6), dp(2), dp(6), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            }
            speedContainer.apply {
                layoutParams = FrameLayout.LayoutParams(-2, -2).apply {
                    gravity = Gravity.BOTTOM or Gravity.END
                    setMargins(0, 0, sideM, dp(52))
                }
                tag = dp(52)
            }

            bottomLeftControls.apply {
                visibility = View.VISIBLE
                layoutParams = FrameLayout.LayoutParams(-2, -2).apply {
                    gravity = Gravity.BOTTOM or Gravity.START
                    setMargins(sideM, 0, 0, dp(52))
                }
                tag = dp(52)
            }

            speedCard.apply {
                orientation = LinearLayout.HORIZONTAL
                elevation = 8f * density
                minimumWidth = dp(HudTokens.SPEED_PILL_MIN_WIDTH_DP)
                setPadding(dp(12), 0, dp(12), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(HudTokens.SPEED_PILL_HEIGHT_DP)
                )
            }
            speedValView.apply {
                textSize = HudTokens.PHONE.speedTextSp
                fontFeatureSettings = tnum
            }
            speedUnitView.apply {
                textSize = 11f
                setPadding(dp(4), dp(6), 0, 0)
            }
            speedRow.addView(speedCard)

            settingsBtn.apply {
                elevation = 4f * density
                layoutParams = LinearLayout.LayoutParams(railBtnPx, railBtnPx).apply {
                    setMargins(dp(6), 0, 0, 0)
                }
            }
            speedRow.addView(settingsBtn)
        } else {
            speedLimitSourceView.apply {
                setTextColor(COLOR_TEXT_MUTED)
                background = null
                setPadding(0, 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    setMargins(0, 0, 0, dp(8))
                }
            }
            speedContainer.apply {
                layoutParams = FrameLayout.LayoutParams(-2, -2).apply {
                    gravity = Gravity.BOTTOM or Gravity.END
                    setMargins(0, 0, dp(16), dp(32))
                }
                tag = dp(32)
            }

            bottomLeftControls.visibility = View.GONE
            if (::drivingStateView.isInitialized) drivingStateView.visibility = View.GONE

            val legacySpeedPx = dp(HudTokens.LEGACY_SPEED_CARD_SIZE_DP)
            speedCard.apply {
                orientation = LinearLayout.VERTICAL
                elevation = 6f * density
                minimumWidth = 0
                setPadding(0, 0, 0, dp(1))
                layoutParams = LinearLayout.LayoutParams(legacySpeedPx, legacySpeedPx).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    setMargins(0, 0, 0, dp(8))
                }
            }
            speedValView.apply {
                textSize = HudTokens.LEGACY_PHONE.speedTextSp
                fontFeatureSettings = null
            }
            speedUnitView.apply {
                textSize = 12f
                setPadding(0, 0, 0, 0)
            }
            speedContainer.addView(speedCard)

            settingsBtn.apply {
                elevation = 6f * density
                layoutParams = LinearLayout.LayoutParams(railBtnPx, railBtnPx).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            }
            speedContainer.addView(settingsBtn)
        }
    }

    private fun applyModeColors(modern: Boolean) {
        val touchMinPx = dp(HudTokens.PHONE.minTouchTargetDp)
        recenterBtn.apply {
            minimumHeight = if (modern) touchMinPx else 0
            updatePillBackground(
                this,
                HudTokens.surfacePrimary(isNight, modern),
                22,
                HudTokens.borderPrimary(isNight, modern),
                1
            )
            setTextColor(HudTokens.accentBlue(isNight, modern))
            tag = dp(if (modern) 108 else 80)
        }

        if (modern && ::rav4CarIconView.isInitialized) {
            updatePillBackground(
                rav4CarIconView,
                HudTokens.surfaceSecondary(isNight, modern = true),
                HudTokens.VEHICLE_PILL_RADIUS_DP,
                HudTokens.BORDER_SECONDARY,
                1
            )
            rav4CarIconView.setTextColor(HudTokens.TEXT_PRIMARY)
        }

        statusLabelView.setTextColor(HudTokens.textPrimary(isNight, modern))
        val currentV = NavStateManager.latestPower?.voltageV
        if (currentV != null && currentV > 1.0 && currentV < 11.9) {
            voltagePill.setTextColor(COLOR_ACCENT_AMBER)
        } else {
            voltagePill.setTextColor(HudTokens.textPrimary(isNight, modern))
        }
        gpuPill.setTextColor(
            if (modern) HudTokens.gpuThermalAccent(gpuPill.text.toString(), latestGpuReporting)
            else if (!latestGpuReporting) COLOR_ACCENT_AMBER else Color.WHITE
        )
    }

    /**
     * Constructs the bottom-left telemetry views once without mode-specific
     * hierarchy attachment or backgrounds; [applyLayoutMode] performs the
     * single initial attachment and styling for the active Param Connect (beta) mode.
     * Still owned by [bottomLeftContainer] so [setCommaPresent] hides all
     * four comma pills together in standalone mode.
     */
    private fun buildBottomLeftCluster(root: FrameLayout) {
        val touchMinPx = dp(HudTokens.PHONE.minTouchTargetDp)
        bottomLeftContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addOnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (!HudTokens.modernEnabled()) return@addOnLayoutChangeListener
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

        legacyBottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-2, -2)
        }

        // 1. GPU Pill (tap opens GPU dialog).
        gpuPill = TextView(context).apply {
            text = "GPU —"
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            gravity = Gravity.CENTER
            contentDescription = "GPU temperature and status"
            isClickable = true
            isFocusable = true
            setOnClickListener { onGpuClick?.invoke() }
        }
        gpuDivider = makeDockDivider()

        // 2. Battery Voltage Pill.
        voltagePill = TextView(context).apply {
            text = "🔋 --.-V"
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            gravity = Gravity.CENTER
            contentDescription = "Vehicle battery voltage"
            isClickable = true
            isFocusable = true
            setOnClickListener { onStatusClick() }
        }
        deviceStateDivider = makeDockDivider().apply { visibility = View.GONE }

        // 3. Car / Update State Badge.
        deviceStateBadge = TextView(context).apply {
            text = "🅿️ Parked"
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(COLOR_ACCENT_AMBER)
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        deviceStateTouchWrapper = FrameLayout(context).apply {
            minimumHeight = touchMinPx
            minimumWidth = touchMinPx
            visibility = View.GONE
            contentDescription = "Vehicle state"
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
        }
        statusDivider = makeDockDivider()

        // 4. Transport Status Pill (expands to 2 lines).
        statusPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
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
            isClickable = false
        }
        statusPill.addView(statusDotView)

        statusLabelView = TextView(context).apply {
            text = "Offline"
            typeface = typefaceMedium
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            isClickable = false
        }
        statusPill.addView(statusLabelView)

        root.addView(bottomLeftContainer)
    }

    /**
     * Responsive dock layout: wraps [statusPill] to a second row on narrow
     * (< 360dp) or enlarged-font (>= 1.15x) screens, and budgets row-1 pill
     * maxWidths in both single-row (reserving >= 64dp for [statusPill]) and
     * wrapped modes so pills never clip horizontally.
     */
    private fun syncDockLayoutForConfig() {
        if (!HudTokens.modernEnabled()) return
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
            bg.setStroke(
                if (strokeWidthDp > 0) (strokeWidthDp * density).roundToInt() else 0,
                strokeColor
            )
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
            typeface = typefaceMedium
            fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
            setTextColor(HudTokens.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 4
            minHeight = dp(HudTokens.DRIVING_PILL_MIN_HEIGHT_DP)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
            visibility = View.GONE
            elevation = 4f * density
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
     * Constructs bottom-left controls (My RAV4 pill, speed row, speedometer
     * card, settings button) without mode-specific attachment or backgrounds;
     * [applyLayoutMode] attaches and styles them once for the active mode.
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

        // My RAV4 pill (Param Connect (beta) only): 28dp visual pill inside 48dp touch wrapper.
        rav4CarIconView = TextView(context).apply {
            text = "\uD83D\uDE97 My RAV4"
            textSize = 12f
            typeface = typefaceMediumBold
            setTextColor(HudTokens.TEXT_PRIMARY)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setSingleLine(true)
            elevation = 4f * density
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

        speedRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-2, -2)
        }

        // Speedometer card (attached to speedRow when modern, speedContainer when legacy).
        speedCard = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            contentDescription = "Current speed"
            setOnClickListener { onSpeedCardClick() }

            speedValView = TextView(context).apply {
                text = "0"
                typeface = typefaceBold
                setTextColor(HudTokens.TEXT_PRIMARY)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setSingleLine(true)
            }
            addView(speedValView)

            speedUnitView = TextView(context).apply {
                text = "mph"
                typeface = typefaceMedium
                setTextColor(HudTokens.TEXT_SECONDARY)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setSingleLine(true)
            }
            addView(speedUnitView)
        }

        // Settings gear button (attached to speedRow when modern, speedContainer when legacy).
        settingsBtn = SettingsGearView(context).apply {
            contentDescription = "Settings"
            setOnClickListener { onSettingsClick() }
        }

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
     * Constructs right rail stack controls without mode-specific dimensions or
     * backgrounds; [applyLayoutMode] sizes and styles them once for the active mode.
     */
    private fun buildSpeedCluster(root: FrameLayout) {
        speedContainer = object : LinearLayout(context) {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) syncModernModeIfNeeded()
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        altRoutesBtn = AltRouteView(context).apply {
            visibility = View.GONE
            setOnClickListener { onAltRoutesClick() }
        }
        speedContainer.addView(altRoutesBtn)

        gpsFeedBtn = GpsSharingView(context).apply {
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
            setSoundMode(VoiceGuidancePrefs.mode(context))
            addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        VoiceGuidancePrefs.addListener(muteListener)
                        setSoundMode(
                            VoiceGuidancePrefs.mode(context)
                        )
                    }
                    override fun onViewDetachedFromWindow(v: View) {
                        VoiceGuidancePrefs.removeListener(muteListener)
                        soundToast?.cancel()
                        soundToast = null
                    }
                }
            )
            setOnClickListener {
                val mode = VoiceGuidancePrefs.cycle(
                    context, VoiceGuidancePrefs.Source.PHONE
                )
                setSoundMode(mode)
                soundToast?.cancel()
                soundToast = android.widget.Toast.makeText(
                    context.applicationContext,
                    "Sound: ${mode.label}",
                    android.widget.Toast.LENGTH_SHORT
                ).also { it.show() }
            }
        }
        speedContainer.addView(muteBtn)

        compassView = CompassView(context).apply {
            setOnClickListener { onCompassClick() }
        }
        speedContainer.addView(compassView)

        speedLimitSign = SpeedLimitSignView(context).apply {
            elevation = 6f * density
            setOnClickListener { onSpeedCardClick() }
            if (onSpeedLimitLongPress != null) {
                setOnLongClickListener {
                    onSpeedLimitLongPress.invoke()
                    true
                }
            }
        }
        speedContainer.addView(speedLimitSign)

        // Provenance label under the sign (Feature 5): "comma" / "route" / "param".
        speedLimitSourceView = TextView(context).apply {
            textSize = 10f
            typeface = typefaceMedium
            gravity = Gravity.CENTER
            includeFontPadding = false
            setSingleLine(true)
            visibility = View.GONE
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

            typeface = typefaceMediumBold

            gravity = Gravity.CENTER

            elevation = 8f * density

            setPadding(dp(18), dp(10), dp(18), dp(10))

            visibility = View.GONE

            layoutParams = FrameLayout.LayoutParams(-2, -2).apply {

                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL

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
        if (!HudTokens.modernEnabled()) {
            setBottomMargin(
                bottomLeftContainer,
                stackedBottomMargin((bottomLeftContainer.tag as? Int) ?: 0, lastNavInsetPx, bottomStackClearancePx)
            )
            setBottomMargin(
                speedContainer,
                stackedBottomMargin((speedContainer.tag as? Int) ?: 0, lastNavInsetPx, bottomStackClearancePx)
            )
            setBottomMargin(
                recenterBtn,
                recenterBottomMargin((recenterBtn.tag as? Int) ?: 0, lastNavInsetPx, bottomStackClearancePx, dp(48))
            )
            return
        }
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
            // Car panel clears status bar/cutout + nav bar on
            // every device (no hardcoded 48/16 assumption).
            if (::carScreenPanel.isInitialized) {
                val bars = insets.getInsets(
                    androidx.core.view.WindowInsetsCompat.Type
                        .systemBars() or
                        androidx.core.view.WindowInsetsCompat.Type
                            .displayCutout()
                )
                carScreenPanel.setPadding(
                    bars.left, bars.top + dp(16),
                    bars.right, bars.bottom + dp(16)
                )
            }
            refreshBottomMargins()
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(root)
    }



    /**
     * Param Connect (beta) auto car screen: Tesla/sunny
     * inspired full-screen top-down RAV4 + everything else.
     * Map overlay removed while shown (v7); "Where to?"
     * reveals search on demand and the gear keeps Settings
     * reachable, so the user is never trapped. Setting a
     * destination / driving flips back to the map + overlay.
     * OFF: never visible (legacy unchanged).
     */
    private fun buildCarScreen(root: FrameLayout) {
        // v7 layout (Paramesh, 2026-12-30; gate/data rules
        // 2026-12-31): car-type title, Parked/Locked headline,
        // updated/odo subline, hero car, action circles,
        // Where-to card, available-data rows. No top-down
        // seat diagram, no duplicated status paragraph, no
        // Param Connect badge (comma gate, not Param gate).
        fun centered(sizeSp: Float, bold: Boolean, color: Int) =
            TextView(context).apply {
                textSize = sizeSp
                typeface = if (bold) typefaceBold else typefaceMediumBold
                gravity = Gravity.CENTER
                setTextColor(color)
            }
        carScreenTitle = centered(20f, true, HudTokens.TEXT_PRIMARY)
            .apply { setPadding(dp(56), dp(4), dp(56), 0) }
        carScreenHeadline = centered(34f, true, HudTokens.TEXT_PRIMARY)
            .apply { setPadding(dp(56), dp(2), dp(56), 0) }
        carScreenSubline = centered(14f, false, 0xFFA8C3CF.toInt())
            .apply { setPadding(dp(16), dp(2), dp(16), dp(4)) }
        carScreenHero = CarHeroView(context).apply {
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        carScreenActionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(14), dp(12), dp(6))
        }
        val whereTo = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true; isFocusable = true
            contentDescription = "Where to? Search destination"
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnClickListener { onWhereToClick?.invoke() }
            foreground = context.obtainStyledAttributes(
                intArrayOf(android.R.attr.selectableItemBackground)
            ).let { ta ->
                val d = ta.getDrawable(0); ta.recycle(); d
            }
            androidx.core.view.ViewCompat.setAccessibilityDelegate(
                this,
                object : androidx.core.view.AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: androidx.core.view.accessibility
                            .AccessibilityNodeInfoCompat
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className =
                            android.widget.Button::class.java.name
                    }
                })
            setPadding(dp(20), dp(14), dp(20), dp(14))
            clipToOutline = true
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0xFF16202B.toInt())
                setStroke(dp(1), 0xFF2DD4BF.toInt())
            }
            addView(TextView(context).apply {
                importantForAccessibility =
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO
                text = "Where to?"
                textSize = 24f; typeface = typefaceBold
                setTextColor(HudTokens.TEXT_PRIMARY)
            })
            addView(TextView(context).apply {
                importantForAccessibility =
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO
                text = "Search destination"
                textSize = 14f
                setTextColor(0xFFA8C3CF.toInt())
            })
            addView(TextView(context).apply {
                importantForAccessibility =
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO
                text = "Home · Work · Recent in search"
                textSize = 13f; typeface = typefaceMediumBold
                setTextColor(HudTokens.TEXT_PRIMARY)
                setPadding(0, dp(8), 0, 0)
            })
        }
        carScreenRowsBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(16))
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            // Adaptive: cap content width on medium/expanded
            // windows instead of stretching (window size
            // classes: compact <600dp).
            val wDp = screenWidthDp()
            if (wDp > 600) {
                val side = dp((wDp - 560) / 2)
                setPadding(side, 0, side, 0)
            }
            addView(carScreenTitle)
            addView(carScreenHeadline)
            addView(carScreenSubline)
            addView(carScreenHero, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(carScreenActionsRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            val whereLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
            whereLp.setMargins(dp(16), dp(10), dp(16), 0)
            addView(whereTo, whereLp)
            addView(carScreenRowsBox, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val scroll = android.widget.ScrollView(context).apply {
            isFillViewport = true
            addView(column, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        carScreenPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            isClickable = true; isFocusable = true
            // Opaque v7 surface: teal-black gradient, the map
            // is replaced, not dimmed; controls above stay
            // fully usable.
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF062A30.toInt(), 0xFF05090D.toInt())
            )
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
            contentDescription =
                "Car screen, shown automatically while not " +
                    "driving with no destination set"
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            // Real system-bar/cutout insets applied in
            // applySystemBarInsets (48/16 is pre-inset only).
            setPadding(0, dp(48), 0, dp(16))
            val frame = FrameLayout(context)
            frame.addView(scroll, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            // Settings stays reachable on the car screen (the
            // bottom gear is part of the removed map overlay);
            // no control dropped.
            carScreenGear = SettingsGearView(context).apply {
                contentDescription = "Settings"
                isClickable = true; isFocusable = true
                setOnClickListener { onSettingsClick() }
                layoutParams = FrameLayout.LayoutParams(
                    dp(48), dp(48), Gravity.TOP or Gravity.END
                ).apply { marginEnd = dp(8) }
            }
            frame.addView(carScreenGear)
            addView(frame, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            ))
        }
        carScreenPanel.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (carScreenShowing) {
                        refreshCarScreen()
                        carScreenPanel.removeCallbacks(carAgeTick)
                        carScreenPanel.postDelayed(carAgeTick, 30_000L)
                    }
                }
                override fun onViewDetachedFromWindow(v: View) {
                    carScreenPanel.removeCallbacks(carAgeTick)
                    carScreenPanel.removeCallbacks(refreshResetTick)
                    refreshResetTick.run()
                }
            })
        root.addView(carScreenPanel)
    }

    /** One v7 action circle + label + sub (status, except
     *  Refresh which wakes watcher sync on tap). */
    private fun carActionView(a: CarScreenV7.Action): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            contentDescription = "${a.label}: ${a.sub}"
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_YES
            if (a.id == CarIconId.REFRESH) {
                isClickable = true; isFocusable = true
                foreground = context.obtainStyledAttributes(
                    intArrayOf(
                        android.R.attr.selectableItemBackgroundBorderless)
                ).let { ta ->
                    val d = ta.getDrawable(0); ta.recycle(); d
                }
                androidx.core.view.ViewCompat.setAccessibilityDelegate(
                    this,
                    object : androidx.core.view
                        .AccessibilityDelegateCompat() {
                        override fun onInitializeAccessibilityNodeInfo(
                            host: View,
                            info: androidx.core.view.accessibility
                                .AccessibilityNodeInfoCompat
                        ) {
                            super.onInitializeAccessibilityNodeInfo(
                                host, info)
                            info.className =
                                android.widget.Button::class.java.name
                        }
                    })
                setOnClickListener {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastRefreshTapMs < 2_000L) {
                        return@setOnClickListener
                    }
                    lastRefreshTapMs = now
                    // wake() drops+reconnects watcher SSE;
                    // connect sends a fresh snapshot, so body
                    // state really re-syncs. No client = honest
                    // "Not connected", never fake Syncing.
                    val started = onRefreshClick?.invoke() == true
                    val label = if (started) "Syncing…" else "Not connected"
                    carActionSubs[CarIconId.REFRESH]?.text = label
                    carActionBoxes[CarIconId.REFRESH]
                        ?.contentDescription = "Refresh: $label"
                    carActionBoxes[CarIconId.REFRESH]
                        ?.announceForAccessibility(label)
                    carScreenPanel.removeCallbacks(refreshResetTick)
                    carScreenPanel.postDelayed(refreshResetTick, 2_500L)
                }
            }
        }
        box.addView(CarActionIconView(context, a.id).apply {
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
        },
            LinearLayout.LayoutParams(dp(64), dp(64)))
        box.addView(TextView(context).apply {
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
            text = a.label; textSize = 15f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), dp(6), dp(2), 0)
            typeface = typefaceBold; gravity = Gravity.CENTER
            setTextColor(HudTokens.TEXT_PRIMARY)
            setPadding(0, dp(6), 0, 0)
        })
        val subView = TextView(context).apply {
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
            text = a.sub; textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(0xFFA8C3CF.toInt())
        }
        box.addView(subView)
        carActionSubs[a.id] = subView
        carActionBoxes[a.id] = box
        return box
    }

    /** One v7 available-data row: icon + title/sub.
     *  Status only — no chevron, nothing tappable faked. */
    private fun carRowView(r: CarScreenV7.Row): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            contentDescription = "${r.title}: ${r.sub}"
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        row.addView(CarActionIconView(context, r.id).apply {
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
        },
            LinearLayout.LayoutParams(dp(40), dp(40)))
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        texts.addView(TextView(context).apply {
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
            text = r.title.uppercase(java.util.Locale.US)
            textSize = 15f; typeface = typefaceBold
            setTextColor(HudTokens.TEXT_PRIMARY)
        })
        val rowSub = TextView(context).apply {
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
            text = r.sub; textSize = 13f
            setTextColor(0xFFA8C3CF.toInt())
        }
        texts.addView(rowSub)
        carRowSubs[r.id] = rowSub
        carRowBoxes[r.id] = row
        row.addView(texts, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun setCarText(view: TextView, text: String?) {
        view.visibility =
            if (text.isNullOrBlank()) View.GONE else View.VISIBLE
        if (!text.isNullOrBlank() && view.text?.toString() != text) {
            view.text = text
        }
    }

    /**
     * Apply the shared screen decision. Event-driven: called
     * from the existing body/driving/destination/toggle/
     * speed update paths only, no polling. Journals each
     * transition once with its deciding inputs.
     */
    private fun refreshCarScreen() {
        if (!::carScreenPanel.isInitialized) return
        val screen = NavStateManager.paramConnectScreen()
        val body = NavStateManager.watcherBodyStateForDisplay()
        val showCar = screen == ParamConnectLayout.Screen.CAR &&
            body != null
        if (showCar) {
            // Car type from comma when available, else
            // generic image/title; user color from Settings.
            val b = body!!
            val carType = CarImagePolicy.clean(b.carType)
                ?: NavStateManager.carType
            carScreenHero.carKind = CarImagePolicy.kind(carType)
            carScreenHero.bodyColorArgb =
                NavStateManager.carColorArgb
            val title = CarImagePolicy.title(carType)
            carScreenHero.contentLabel = title
            setCarText(carScreenTitle, title)
            // Available data only: no-data label hidden,
            // never "unknown"/"unavailable"/"?" (2026-12-31).
            val now = System.currentTimeMillis()
            setCarText(carScreenHeadline, CarScreenV7.headline(b))
            // Stale headline dimmed: last-known, not current.
            carScreenHeadline.setTextColor(
                if (b.isStale(now)) 0xFFCBD5E1.toInt()
                else HudTokens.TEXT_PRIMARY)
            setCarText(carScreenSubline, CarScreenV7.subline(b, now))
            // Rebuild only when the item set changes; text
            // updates in place so TalkBack focus survives
            // telemetry jitter (review r1).
            val actions = CarScreenV7.actions(b)
            if (actions.map { it.id } != carScreenActionIds) {
                carScreenActionIds = actions.map { it.id }
                carActionSubs.clear(); carActionBoxes.clear()
                carScreenActionsRow.removeAllViews()
                for (a in actions) {
                    carScreenActionsRow.addView(
                        carActionView(a),
                        LinearLayout.LayoutParams(
                            0,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            1f))
                }
            } else {
                for (a in actions) {
                    val sub = carActionSubs[a.id]
                    val displaySub = if (a.id == CarIconId.REFRESH &&
                        sub?.text?.toString() in
                        listOf("Syncing…", "Not connected")) {
                        sub!!.text.toString()
                    } else a.sub
                    if (sub != null &&
                        sub.text?.toString() != displaySub) {
                        sub.text = displaySub
                    }
                    carActionBoxes[a.id]?.contentDescription =
                        "${a.label}: $displaySub"
                }
            }
            val rows = CarScreenV7.rows(b)
            if (rows.map { it.id } != carScreenRowIds) {
                carScreenRowIds = rows.map { it.id }
                carRowSubs.clear(); carRowBoxes.clear()
                carScreenRowsBox.removeAllViews()
                carScreenRowsBox.visibility =
                    if (rows.isEmpty()) View.GONE else View.VISIBLE
                for (r in rows) carScreenRowsBox.addView(carRowView(r))
            } else {
                for (r in rows) {
                    val sub = carRowSubs[r.id]
                    if (sub != null && sub.text?.toString() != r.sub) {
                        sub.text = r.sub
                    }
                    carRowBoxes[r.id]?.contentDescription =
                        "${r.title}: ${r.sub}"
                }
            }
            if (rav4Popup?.isShowing == true) dismissPopups()
        }
        val target = if (showCar) View.VISIBLE else View.GONE
        if (carScreenPanel.visibility != target) {
            carScreenPanel.visibility = target
            if (showCar) { // one-shot GPU fade/slide, then still
                carScreenPanel.alpha = 0f
                carScreenPanel.translationY = dp(16).toFloat()
                carScreenPanel.animate().alpha(1f).translationY(0f)
                    .setDuration(350).start()
            } else carScreenPanel.animate().cancel()
        }
        // Remove/restore the whole map overlay with the
        // screen (pure policy, unit-tested). Container-only
        // toggle: child visibility/margins untouched, so MAP
        // restores search/bottom/speed exactly as they were.
        val applied = if (showCar) ParamConnectLayout.Screen.CAR
            else ParamConnectLayout.Screen.MAP
        if (::mapOverlayContainer.isInitialized) {
            val overlayTarget = if (
                ParamConnectLayout.mapOverlayVisible(applied)
            ) View.VISIBLE else View.GONE
            if (mapOverlayContainer.visibility != overlayTarget) {
                mapOverlayContainer.visibility = overlayTarget
            }
        }
        if (carScreenShowing != showCar) {
            carScreenShowing = showCar
            onCarScreenChanged?.invoke(showCar)
            carScreenPanel.removeCallbacks(carAgeTick)
            if (showCar) {
                carScreenPanel.postDelayed(carAgeTick, 30_000L)
            }
        }
        if (lastParamScreen != applied) {
            val prev = lastParamScreen
            lastParamScreen = applied
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "car screen: $prev -> $applied " +
                    "(comma=${NavStateManager.hasComma()} " +
                    "gear=${body?.gear} " +
                    "dest=${NavStateManager.activeDestination != null} " +
                    "speedMs=${NavStateManager.speedMs})"
            )
        }
    }

    /** Icon/popup refresh: called from updateSpeed AND
     *  MainActivity.updateStatus (parked/toggle-off paths). */
    fun updateRav4BodyState() {
        syncModernModeIfNeeded()
        if (!::rav4CarIconView.isInitialized) return
        val body = NavStateManager.watcherBodyStateForDisplay()
        // Auto car screen replaces the tap target while it
        // is up; the icon returns on the map screen.
        val carScreenUp = NavStateManager.paramConnectScreen() ==
            ParamConnectLayout.Screen.CAR && body != null
        // Map-screen icon/popup stays Param Connect gated;
        // only the non-map car screen is ungated.
        val vis = if (body == null || carScreenUp ||
            !NavStateManager.hasComma() ||
            !NavStateManager.bogalaConnectEnabled) View.GONE
            else View.VISIBLE
        val visChanged = ::rav4TouchWrapper.isInitialized &&
            rav4TouchWrapper.visibility != vis
        rav4CarIconView.visibility = vis
        if (::rav4TouchWrapper.isInitialized) rav4TouchWrapper.visibility = vis
        if (visChanged) refreshBottomMargins()
        if (body == null) {
            rav4Popup?.dismiss()
            rav4Popup = null
            rav4PopupView = null
            rav4PopupTelemetry = null
        } else {
            rav4PopupView?.carKind = CarImagePolicy.kind(
                CarImagePolicy.clean(body.carType)
                    ?: NavStateManager.carType)
            rav4PopupView?.bodyColorArgb =
                NavStateManager.carColorArgb
            rav4PopupView?.carTitle = CarImagePolicy.title(
                CarImagePolicy.clean(body.carType)
                    ?: NavStateManager.carType)
            rav4PopupView?.state = body
            val t = NavStateManager.watcherCarScreenLabel()
            rav4PopupTelemetry?.visibility =
                if (t == null) View.GONE else View.VISIBLE
            if (t != null &&
                rav4PopupTelemetry?.text?.toString() != t) {
                rav4PopupTelemetry?.text = t
            }
        }
        refreshCarScreen()
    }

    fun dismissPopups() {
        rav4Popup?.dismiss()
        rav4Popup = null
        rav4PopupView = null
        rav4PopupTelemetry = null
    }

    /** Car-icon tap: top-down popup (Param Connect (beta) only).
     *  DialogRegistry: no popup during driving lockout. */
    private fun showRav4Popup() {
        if (!NavStateManager.hasComma() ||
            !NavStateManager.bogalaConnectEnabled) return
        val body = NavStateManager.watcherBodyStateForDisplay()
            ?: return
        if (rav4Popup?.isShowing == true) return
        (context as? android.app.Activity)?.let {
            if (it.isFinishing || it.isDestroyed) return
        }
        val view = Rav4TopDownView(
            context, widthDp = 300f, collapsible = false
        ).apply {
            carKind = CarImagePolicy.kind(
                CarImagePolicy.clean(body.carType)
                    ?: NavStateManager.carType)
            bodyColorArgb = NavStateManager.carColorArgb
            carTitle = CarImagePolicy.title(
                CarImagePolicy.clean(body.carType)
                    ?: NavStateManager.carType)
            state = body
        }
        view.layoutParams = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL
        )
        val telemetry = android.widget.TextView(context).apply {
            rav4PopupTelemetry = this
            text = NavStateManager.watcherCarScreenLabel() ?: ""
            visibility = if (text.isBlank()) View.GONE
                else View.VISIBLE
            textSize = 13f
            fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(4))
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(view)
            addView(telemetry)
        }
        val scroll = android.widget.ScrollView(context).apply {
            setPadding(dp(12), dp(12), dp(12), dp(12))
            addView(column)
        }
        lateinit var dialog: android.app.AlertDialog
        dialog = android.app.AlertDialog.Builder(context)
            .setView(scroll)
            .setPositiveButton("Close", null)
            .setOnDismissListener {
                if (rav4Popup === dialog) {
                    rav4Popup = null
                    rav4PopupView = null
                    rav4PopupTelemetry = null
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
     * Param Connect (beta) only; GONE when toggle-off/stale.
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
     * Blinker/BSM corner refresh (Param Connect (beta) gate +
     * freshness re-checked every call). Called from
     * updateSpeed and from MainActivity.updateStatus so
     * toggle-off/expiry hides the badges even when no speed
     * packet arrives (review r3).
     */
    fun updateDrivingHud() {
        syncModernModeIfNeeded()
        blinkerBsmState = NavStateManager.blinkerBsmState()
        applyBlinkerBsmVisibility()
    }

    fun updateSpeed(speedMs: Double, speedLimitMs: Double) {
        syncModernModeIfNeeded()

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

        if (HudTokens.modernEnabled()) {
            val curWidthDp = screenWidthDp()
            val curFontScale = context.resources.configuration.fontScale
            if (curWidthDp != lastDockWidthDp || curFontScale != lastDockFontScale) {
                syncDockLayoutForConfig()
            }
        }

        if (::drivingStateView.isInitialized) {
            val drivingLabel = NavStateManager.watcherMapLabel()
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
        val modern = HudTokens.modernEnabled()
        val radiusDp = HudTokens.speedCardRadiusDp(modern)

        if (isSpeeding) {

            speedValView.setTextColor(Color.WHITE)

            speedUnitView.setTextColor(0xEEFFFFFF.toInt())

            updatePillBackground(
                speedCard, 0xFFD93025.toInt(), radiusDp, Color.TRANSPARENT, 0
            )

        } else {

            speedValView.setTextColor(HudTokens.textPrimary(isNight, modern))

            speedUnitView.setTextColor(HudTokens.textSecondary(isNight, modern))

            updatePillBackground(
                speedCard,
                HudTokens.surfacePrimary(isNight, modern),
                radiusDp,
                HudTokens.borderPrimary(isNight, modern),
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

        val modern = HudTokens.modernEnabled()
        val surfaceBg = HudTokens.surfaceSecondary(isNight, modern)

        val borderCol = HudTokens.borderSecondary(isNight, modern)

        val normalText = HudTokens.textPrimary(isNight, modern)

        val selBg = 0xFF1A73E8.toInt()



        for (r in routes) {

            val isSel = r.id == selectedId

            val cleanSummary = r.summary.split(",").firstOrNull()?.trim() ?: r.summary

            val chip = TextView(context).apply {

                text = if (cleanSummary.isNotBlank()) "${r.durationMin} min · $cleanSummary" else "${r.durationMin} min"

                textSize = 13f

                typeface = if (isSel) typefaceMediumBold else typefaceMedium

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
        // v7 car screen keeps its fixed teal-black gradient
        // in both map day/night modes (review r2): do not
        // overwrite carScreenPanel background here.

        isNight = night
        val modern = HudTokens.modernEnabled()
        if (appliedModern != modern && ::bottomLeftContainer.isInitialized && ::speedContainer.isInitialized) {
            applyLayoutMode(modern)
        }

        val primaryBg = HudTokens.surfacePrimary(night, modern)
        val secondaryBg = HudTokens.surfaceSecondary(night, modern)
        val primaryBorder = HudTokens.borderPrimary(night, modern)
        val secondaryBorder = HudTokens.borderSecondary(night, modern)
        val textCol = HudTokens.textPrimary(night, modern)
        val blueAccent = HudTokens.accentBlue(night, modern)

        if (modern) {
            if (::bottomLeftContainer.isInitialized) {
                updatePillBackground(
                    bottomLeftContainer,
                    secondaryBg,
                    if (dockWrapped) HudTokens.DRIVING_PILL_WRAPPED_RADIUS_DP
                    else HudTokens.DOCK_RADIUS_DP,
                    HudTokens.BORDER_SECONDARY
                )
            }
            if (::speedLimitSourceView.isInitialized) {
                updatePillBackground(speedLimitSourceView, secondaryBg, 8, HudTokens.BORDER_SECONDARY, 1)
            }
        } else {
            updatePillBackground(
                statusPill, secondaryBg, HudTokens.LEGACY_STATUS_PILL_RADIUS_DP, secondaryBorder, 1
            )
            if (::voltagePill.isInitialized) {
                updatePillBackground(voltagePill, secondaryBg, 14, secondaryBorder, 1)
            }
        }

        statusLabelView.setTextColor(textCol)

        if (::drivingStateView.isInitialized && modern) {
            val wrapped = drivingStateView.text?.contains('\n') == true
            updatePillBackground(
                drivingStateView,
                secondaryBg,
                if (wrapped) HudTokens.DRIVING_PILL_WRAPPED_RADIUS_DP
                else HudTokens.DRIVING_PILL_RADIUS_DP,
                HudTokens.BORDER_SECONDARY
            )
        }

        if (::rav4CarIconView.isInitialized && modern) {
            updatePillBackground(
                rav4CarIconView,
                secondaryBg,
                HudTokens.VEHICLE_PILL_RADIUS_DP,
                secondaryBorder,
                1
            )
            rav4CarIconView.setTextColor(textCol)
        }

        settingsBtn.applyTheme(night)
        if (::carScreenGear.isInitialized) {
            carScreenGear.applyTheme(night)
        }

        if (::voltagePill.isInitialized) {
            val currentV = NavStateManager.latestPower?.voltageV
            if (currentV != null && currentV > 1.0 && currentV < 11.9) {
                voltagePill.setTextColor(COLOR_ACCENT_AMBER)
            } else {
                voltagePill.setTextColor(textCol)
            }
        }

        if (::gpuPill.isInitialized) {
            gpuPill.setTextColor(
                if (modern) HudTokens.gpuThermalAccent(gpuPill.text.toString(), latestGpuReporting)
                else if (!latestGpuReporting) COLOR_ACCENT_AMBER else Color.WHITE
            )
        }

        updateSpeedCardAppearance()

        updatePillBackground(recenterBtn, primaryBg, 22, primaryBorder, 1)

        recenterBtn.setTextColor(blueAccent)

        if (::speedLimitSign.isInitialized) speedLimitSign.applyStyle(modern)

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
        if (HudTokens.modernEnabled()) {
            if (::deviceStateTouchWrapper.isInitialized) deviceStateTouchWrapper.visibility = vis
            if (::deviceStateDivider.isInitialized) deviceStateDivider.visibility = vis
        } else {
            if (::deviceStateTouchWrapper.isInitialized) deviceStateTouchWrapper.visibility = View.GONE
            if (::deviceStateDivider.isInitialized) deviceStateDivider.visibility = View.GONE
        }
    }

    private fun applyDeviceStateBadge(
        label: String,
        textColor: Int,
        bgColor: Int,
        borderColor: Int,
        onClick: () -> Unit
    ) {
        val modern = HudTokens.modernEnabled()
        deviceStateBadge.text = label
        deviceStateBadge.setTextColor(textColor)
        updatePillBackground(deviceStateBadge, bgColor, if (modern) 10 else 14, borderColor)
        setDeviceBadgeVisible(true)
        if (modern) {
            if (::deviceStateTouchWrapper.isInitialized) {
                deviceStateTouchWrapper.contentDescription = label
                deviceStateTouchWrapper.setOnClickListener { onClick() }
            }
        } else {
            deviceStateBadge.contentDescription = label
            deviceStateBadge.setOnClickListener { onClick() }
        }
    }

    private fun renderDeviceStateBadge() {
        if (!::deviceStateBadge.isInitialized) return
        val modern = HudTokens.modernEnabled()
        val amberBg = if (modern) HudTokens.withAlpha(COLOR_BADGE_AMBER_BG, 210) else COLOR_BADGE_AMBER_BG
        val greenBg = if (modern) HudTokens.withAlpha(COLOR_BADGE_GREEN_BG, 210) else COLOR_BADGE_GREEN_BG
        val standbyBg = if (modern) 0xD20B2535.toInt() else 0xEE0B2535.toInt()
        if (updatePending) {
            applyDeviceStateBadge(
                label = "⬆️ Updating…",
                textColor = COLOR_ACCENT_AMBER,
                bgColor = amberBg,
                borderColor = COLOR_ACCENT_AMBER,
                onClick = { onUpdateBadgeClick?.invoke() }
            )
            return
        }
        if (updateReady) {
            applyDeviceStateBadge(
                label = "⬆️ Update ready",
                textColor = COLOR_ACCENT_AMBER,
                bgColor = amberBg,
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
                bgColor = amberBg,
                borderColor = COLOR_ACCENT_AMBER,
                onClick = { onStatusClick() }
            )
            "driving", "started", "engaged" -> applyDeviceStateBadge(
                label = "🚗 ${s.replaceFirstChar { it.uppercase() }}",
                textColor = COLOR_ACCENT_GREEN,
                bgColor = greenBg,
                borderColor = COLOR_ACCENT_GREEN,
                onClick = { onStatusClick() }
            )
            "standby" -> applyDeviceStateBadge(
                label = "⏸️ Standby",
                textColor = COLOR_ACCENT_CYAN,
                bgColor = standbyBg,
                borderColor = COLOR_ACCENT_CYAN,
                onClick = { onStatusClick() }
            )
            else -> setDeviceBadgeVisible(false)
        }
        if (commaStatusOnly) setDeviceBadgeVisible(false)
    }

    private var commaStatusOnly = false
    private var offlineChipText: String? = null
    private val hiddenByStatusOnly = java.util.WeakHashMap<View, Int>()


    /** Standalone: GPU/voltage/device/status pills are comma UI —
     *  hidden entirely until fresh comma contact, except in Comma
     *  Connect offline where only the transport status chip stays
     *  visible with honest offline/waiting text. */
    fun setCommaPresent(present: Boolean, offlineChipText: String? = null) {
        if (!::bottomLeftContainer.isInitialized) return
        // No comma (incl. simulation): no comma pills at all,
        // including the offline/waiting chip.
        val uiVisible = PhoneOnlyNav.connectionModeUiVisible(
            NavStateManager.savedBranchOrSync(),
            NavStateManager.connectionMode)
        val effectivePresent = present && uiVisible
        val effectiveChip = if (uiVisible) offlineChipText else null
        val statusOnly = !effectivePresent &&
            !effectiveChip.isNullOrBlank()
        val nextChipText = if (statusOnly) effectiveChip else null
        val containerTarget =
            if (effectivePresent || statusOnly) View.VISIBLE
            else View.GONE
        val containerChanged = bottomLeftContainer.visibility != containerTarget
        val modeChanged = commaStatusOnly != statusOnly
        val textChanged = this.offlineChipText != nextChipText
        commaStatusOnly = statusOnly
        this.offlineChipText = nextChipText
        if (containerChanged) {
            bottomLeftContainer.visibility = containerTarget
        }
        val childVisibilityChanged = if (statusOnly) {
            applyStatusOnlyVisibility()
        } else if (modeChanged) {
            restoreStatusOnlyHiddenViews()
            true
        } else {
            false
        }
        if (textChanged || modeChanged) {
            refreshUnifiedStatusPill()
        }
        if (containerChanged || modeChanged || childVisibilityChanged) {
            refreshBottomMargins()
        }
    }

    /** Walk statusPill ancestors in place (no per-tick list
     *  allocation, review r2): keep only the pill chain visible. */
    private fun applyStatusOnlyVisibility(): Boolean {
        if (!::bottomLeftContainer.isInitialized || !::statusPill.isInitialized) return false
        // Verify ancestry before mutating any sibling.
        var probe = statusPill.parent as? android.view.ViewGroup
        var inContainer = false
        while (probe != null) {
            if (probe === bottomLeftContainer) { inContainer = true; break }
            probe = probe.parent as? android.view.ViewGroup
        }
        if (!inContainer) return false
        var changed = false
        var keep: View = statusPill
        var parent = statusPill.parent as? android.view.ViewGroup
        while (parent != null) {
            for (i in 0 until parent.childCount) {
                val child = parent.getChildAt(i)
                if (child === keep) {
                    if (child.visibility != View.VISIBLE) {
                        child.visibility = View.VISIBLE
                        changed = true
                    }
                } else if (child.visibility != View.GONE) {
                    if (!hiddenByStatusOnly.containsKey(child)) {
                        hiddenByStatusOnly[child] = child.visibility
                    }
                    child.visibility = View.GONE
                    changed = true
                }
            }
            if (parent === bottomLeftContainer) break
            keep = parent
            parent = parent.parent as? android.view.ViewGroup
        }
        return changed
    }

    private fun isSiblingOfStatusPillChain(view: View): Boolean {
        if (!::statusPill.isInitialized) return false
        var cur: android.view.ViewParent? = statusPill.parent
        while (cur is android.view.ViewGroup) {
            if (view.parent === cur) return true
            if (cur === bottomLeftContainer) break
            cur = cur.parent
        }
        return false
    }

    private fun restoreStatusOnlyHiddenViews() {
        if (hiddenByStatusOnly.isEmpty()) return
        for ((view, priorVisibility) in hiddenByStatusOnly) {
            if (isSiblingOfStatusPillChain(view) &&
                view.visibility != priorVisibility) {
                view.visibility = priorVisibility
            }
        }
        hiddenByStatusOnly.clear()
    }

    fun updateVoltage(power: PowerState?) {

        val vNum = if (power != null && power.voltageV > 1.0) {

            "%.1f".format(power.voltageV)

        } else {

            "--.-"

        }


        if (::voltagePill.isInitialized) {
            if (commaStatusOnly) voltagePill.visibility = View.GONE

            voltagePill.text = "🔋 ${vNum}V"

            if (power != null && power.voltageV > 1.0 && power.voltageV < 11.9) {

                voltagePill.setTextColor(COLOR_ACCENT_AMBER)

            } else {

                voltagePill.setTextColor(HudTokens.textPrimary(isNight, HudTokens.modernEnabled()))

            }

        }

    }



    /** GPU pill text from the layer-2 parse of the last monitor
     *  payload; thermal tint for reported temp (modern) or white/amber (legacy). */
    fun updateGpu(gpu: GpuStatus?) {
        if (!::gpuPill.isInitialized) return
        val modern = HudTokens.modernEnabled()
        if (!commaStatusOnly && gpuPill.visibility != View.VISIBLE) {
            gpuPill.visibility = View.VISIBLE
            if (modern && ::gpuDivider.isInitialized) gpuDivider.visibility = View.VISIBLE
        }
        val pillText = gpu?.pillText() ?: "GPU —"
        if (gpuPill.text != pillText) gpuPill.text = pillText
        latestGpuReporting = gpu == null || gpu.egpuReporting
        gpuPill.setTextColor(
            if (modern) HudTokens.gpuThermalAccent(pillText, latestGpuReporting)
            else if (gpu != null && !gpu.egpuReporting) COLOR_ACCENT_AMBER else Color.WHITE
        )
    }

    /** Comma Connect GPU pill from athena deviceState; null
     *  hides it instead of showing "GPU —". */
    fun updateGpuCommaConnect(text: String?) {
        if (!::gpuPill.isInitialized) return
        val modern = HudTokens.modernEnabled()
        if (text == null) {
            if (gpuPill.visibility != View.GONE) {
                gpuPill.visibility = View.GONE
                if (::gpuDivider.isInitialized) gpuDivider.visibility = View.GONE
            }
        } else {
            if (!commaStatusOnly && gpuPill.visibility != View.VISIBLE) {
                gpuPill.visibility = View.VISIBLE
                if (modern && ::gpuDivider.isInitialized) gpuDivider.visibility = View.VISIBLE
            }
            if (gpuPill.text != text) gpuPill.text = text
            latestGpuReporting = true
            gpuPill.setTextColor(
                if (modern) HudTokens.gpuThermalAccent(text, reporting = true) else Color.WHITE
            )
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
        if (rav4Popup?.isShowing == true ||
            (::carScreenPanel.isInitialized &&
                carScreenPanel.visibility == View.VISIBLE)
        ) {
            updateRav4BodyState()
            rav4PopupView?.invalidate()
            // v7 screen re-derives headline/subline/actions
            // on this existing update event (age stays
            // honest); signature checks avoid view churn.
            refreshCarScreen()
        }
    }

    fun updateStatus(commaIp: String?, commaFound: Boolean, isGalaxyCloud: Boolean = false, isScanning: Boolean = false) {
        syncModernModeIfNeeded()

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

        // No comma: no connection-mode status pill/label on
        // phone (Param, 2026-12-30). Container hiding already
        // covers comma-absent; this also covers any present/
        // simulating path that would paint "Phone only".
        if (!PhoneOnlyNav.connectionModeUiVisible(
                NavStateManager.savedBranchOrSync(),
                NavStateManager.connectionMode)) {
            if (::statusPill.isInitialized &&
                statusPill.visibility != View.GONE) {
                statusPill.visibility = View.GONE
            }
            if (::statusDivider.isInitialized &&
                statusDivider.visibility != View.GONE) {
                statusDivider.visibility = View.GONE
            }
            if (statusLabelView.text.isNotEmpty()) {
                statusLabelView.text = ""
            }
            updateGpsSharing(false)
            return
        }
        if (::statusPill.isInitialized &&
            statusPill.visibility != View.VISIBLE) {
            statusPill.visibility = View.VISIBLE
        }
        if (::statusDivider.isInitialized && !dockWrapped &&
            HudTokens.modernEnabled() &&
            statusDivider.visibility != View.VISIBLE) {
            statusDivider.visibility = View.VISIBLE
        }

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
        val baseConnectionText = offlineChipText ?: latestConnectionText
        val chipText = (if (chipExpanded) {
            CommaChipPolicy.expanded(
                baseConnectionText,
                CommaInternetState.current(),
                isSharing && !commaStatusOnly,
                latestFreshnessText
            )
        } else {
            CommaChipPolicy.collapsed(baseConnectionText)
        }) + if (chipExpanded) " ▾" else " ▸"
        if (statusLabelView.text != chipText) statusLabelView.text = chipText

        updateGpsSharing(isSharing)

    }



    fun updateGpsSharing(isSharing: Boolean) {

        if (!::gpsFeedBtn.isInitialized) return

        val targetVis = if (!commaStatusOnly && GpsFeedIndicator.shouldShow(isSharing)) View.VISIBLE else View.GONE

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

    private var isNight: Boolean = true
    private var lastModern: Boolean? = null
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

    init {
        syncStyle(HudTokens.modernEnabled())
    }

    private fun syncStyle(modern: Boolean) {
        lastModern = modern
        if (modern) {
            bgPaint.color = HudTokens.surfaceSecondary(isNight, modern = true)
            borderPaint.color = HudTokens.BORDER_SECONDARY
            borderPaint.strokeWidth = 1f * density
            iconPaint.color = HudTokens.TEXT_PRIMARY
            iconPaint.strokeWidth = 2.0f * density
        } else {
            bgPaint.color = HudTokens.surfaceSecondary(isNight, modern = false)
            borderPaint.color = HudTokens.borderSecondary(isNight, modern = false)
            borderPaint.strokeWidth = 1.5f
            iconPaint.color = HudTokens.legacyIconColor(isNight)
            iconPaint.strokeWidth = 2.2f * density
        }
    }

    fun applyTheme(night: Boolean) {
        isNight = night
        syncStyle(HudTokens.modernEnabled())
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val modern = HudTokens.modernEnabled()
        if (lastModern != modern) syncStyle(modern)
        val cx = width / 2f
        val cy = height / 2f
        val r = if (modern) {
            min(min(cx, cy) - 1.5f, (HudTokens.RAIL_BUTTON_VISUAL_DP / 2f) * density)
        } else {
            min(cx, cy) - 1.5f
        }
        if (r <= 0f) return
        canvas.drawCircle(cx, cy, r, bgPaint)
        canvas.drawCircle(cx, cy, r, borderPaint)

        // Draw crisp Material gear icon
        val gearR = r * (if (modern) 0.28f else 0.30f)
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

