package com.parampilot.auto

import kotlin.math.roundToInt

/**
 * Centralized visual tokens for the ParamAuto HUD across Phone, Car Full,
 * and Car Compact form factors (pure JVM, zero Android runtime dependency).
 *
 * Implements the layered glass-dark surface stack (no live RenderEffect
 * backdrop blur), unified pill/squircle geometry, per-form-factor corner
 * badge dimensions, tabular typography specs, and driving-pill wrapping /
 * accessibility helpers.
 */
object HudTokens {

    enum class FormFactor { PHONE, CAR_FULL, CAR_COMPACT }

    enum class BadgeVisualState { OFF, IDLE, SIGNAL, BSM }

    /**
     * Single source of truth for modern UI gating: modern HUD layout and
     * visual tokens apply ONLY when Param Connect (beta) is enabled; when OFF,
     * phone and car surfaces preserve the legacy (129) layout/behavior.
     */
    fun modernEnabled(): Boolean = NavStateManager.bogalaConnectEnabled

    // -------------------------------------------------------------------------
    // 1. Surface, Translucency & Depth System
    // -------------------------------------------------------------------------

    /** SurfacePrimary: Search bar, TBT cards, ETA card, Speedometer. */
    const val SURFACE_PRIMARY_DAY: Int = 0xD60F141A.toInt()   // #0F141A @ 84%
    const val SURFACE_PRIMARY_DARK: Int = 0xE011161D.toInt()  // #11161D @ 88%
    const val BORDER_PRIMARY: Int = 0x24FFFFFF                // #FFFFFF @ 14%
    const val SHADOW_PRIMARY: Int = 0x47000000                // #000000 @ 28%

    /** SurfaceSecondary: Quick chips, My RAV4, Driving pill, Bottom dock, Rail. */
    const val SURFACE_SECONDARY_DAY: Int = 0xBD0F141A.toInt()  // #0F141A @ 74%
    const val SURFACE_SECONDARY_DARK: Int = 0xCC141A22.toInt() // #141A22 @ 80%
    const val BORDER_SECONDARY: Int = 0x1FFFFFFF               // #FFFFFF @ 12%
    const val SHADOW_SECONDARY: Int = 0x38000000               // #000000 @ 22%

    /** SurfaceArmedIdle: Corner BSM/Signal badges when Param Connect (beta) ON & idle. */
    const val SURFACE_ARMED_IDLE: Int = 0x750F141A.toInt()     // #0F141A @ 46%
    const val BORDER_ARMED_IDLE: Int = 0x2EFFFFFF              // #FFFFFF @ 18%
    const val SHADOW_ARMED_IDLE: Int = 0x2E000000              // #000000 @ 18%
    const val IDLE_GLYPH_WHITE: Int = 0xB4F8FAFC.toInt()       // #F8FAFC @ ~71% (alpha 180)

    /** SurfaceAlertRed: Active BSM (red blinking car). */
    const val SURFACE_ALERT_RED: Int = 0xEBDC2626.toInt()      // #DC2626 @ 92%
    const val SURFACE_ALERT_RED_DIM: Int = 0x66DC2626          // #DC2626 @ 40%
    const val BORDER_ALERT_RED: Int = 0xD9FCA5A5.toInt()       // #FCA5A5 @ 85%
    const val GLOW_ALERT_RED: Int = 0x73EF4444                 // #EF4444 @ 45%
    const val HALO_ALERT_RED: Int = 0xB3FF3B30.toInt()         // #FF3B30 @ 70%

    /** SurfaceAlertAmber: Active Turn Signal (yellow blinking arrow). */
    const val SURFACE_ALERT_AMBER: Int = 0xEBEAB308.toInt()    // #EAB308 @ 92%
    const val SURFACE_ALERT_AMBER_DIM: Int = 0x66EAB308        // #EAB308 @ 40%
    const val BORDER_ALERT_AMBER: Int = 0xD9FEF08A.toInt()     // #FEF08A @ 85%
    const val GLOW_ALERT_AMBER: Int = 0x66FACC15               // #FACC15 @ 40%

    /** Sound-mode glyph: Alert amber (day darker), Mute slash. */
    const val SOUND_ALERT_AMBER_NIGHT: Int = 0xFFF9AB00.toInt()
    const val SOUND_ALERT_AMBER_DAY: Int = 0xFFB06000.toInt()
    const val SOUND_MUTE_RED: Int = 0xFFEA4335.toInt()
    const val SOUND_MUTED_GREY: Int = 0xFF9AA0A6.toInt()

    /** MUTCD Speed Limit sign & attached blue offset metric badge. */
    const val SPEED_LIMIT_BG: Int = 0xF5FFFFFF.toInt()         // #FFFFFF @ 96%
    const val SPEED_LIMIT_BORDER: Int = 0xFF111827.toInt()
    const val OFFSET_BADGE_BG: Int = 0xFF1A2A44.toInt()        // Preserved blue fill
    const val OFFSET_BADGE_BORDER: Int = 0x33FFFFFF            // #FFFFFF @ 20%

    /** High-contrast glass-dark text & semantic accents. */
    const val TEXT_PRIMARY: Int = 0xFFF8FAFC.toInt()
    const val TEXT_SECONDARY: Int = 0xB8F8FAFC.toInt()         // ~72% white
    const val TEXT_MUTED: Int = 0x8CF8FAFC.toInt()             // ~55% white
    const val DIVIDER_HAIRLINE: Int = 0x24FFFFFF               // #FFFFFF @ 14%
    const val DOCK_DIVIDER: Int = 0x1FFFFFFF                   // #FFFFFF @ 12%

    const val DRIVING_SIGNAL_ACTIVE: Int = 0xFFFACC15.toInt()
    const val DRIVING_SIGNAL_IDLE: Int = 0x47FFFFFF            // #FFFFFF @ 28%
    const val DRIVING_BSM_ACTIVE: Int = 0xFFFF3B30.toInt()
    const val DRIVING_BSM_IDLE: Int = 0x59FFFFFF               // #FFFFFF @ 35%
    const val DRIVING_LEAD_LOCKED: Int = 0xFF38BDF8.toInt()
    const val DRIVING_ACCEL_POS: Int = 0xFF4ADE80.toInt()
    const val DRIVING_DECEL_WARN: Int = 0xFFFBBF24.toInt()

    const val FONT_FEATURE_TABULAR = "tnum"

    /** Legacy (Param Connect (beta) OFF) opaque surfaces, borders & typography (129). */
    const val LEGACY_SURFACE_DARK: Int = 0xFF1E1F20.toInt()
    const val LEGACY_SURFACE_LIGHT: Int = 0xFFFFFFFF.toInt()
    const val LEGACY_SURFACE_CHIP_DARK: Int = 0xFF28292A.toInt()
    const val LEGACY_SURFACE_CHIP_LIGHT: Int = 0xFFF1F3F4.toInt()
    const val LEGACY_BORDER_DARK: Int = 0xFF3C4043.toInt()
    const val LEGACY_BORDER_LIGHT: Int = 0xFFDADCE0.toInt()
    const val LEGACY_TEXT_PRIMARY_DARK: Int = 0xFFFFFFFF.toInt()
    const val LEGACY_TEXT_PRIMARY_DARK_SOFT: Int = 0xFFE3E3E3.toInt()
    const val LEGACY_TEXT_PRIMARY_LIGHT: Int = 0xFF202124.toInt()
    const val LEGACY_TEXT_MUTED_DARK: Int = 0xFF9AA0A6.toInt()
    const val LEGACY_TEXT_MUTED_LIGHT: Int = 0xFF5F6368.toInt()
    const val LEGACY_ICON_LIGHT: Int = 0xFF3C4043.toInt()
    const val LEGACY_ACCENT_BLUE_DARK: Int = 0xFF8AB4F8.toInt()
    const val LEGACY_ACCENT_BLUE_LIGHT: Int = 0xFF1A73E8.toInt()
    const val LEGACY_SPEED_LIMIT_BG: Int = 0xFFFFFFFF.toInt()
    const val LEGACY_SPEED_LIMIT_BORDER_PHONE: Int = 0xFF151515.toInt()
    const val LEGACY_SPEED_LIMIT_BORDER_CAR: Int = 0xFF1F1F1F.toInt()
    const val LEGACY_OFFSET_BADGE_BORDER: Int = 0xFF4285F4.toInt()
    const val LEGACY_OFFSET_BADGE_TEXT: Int = 0xFFA8C7FA.toInt()
    const val LEGACY_SHADOW_CAR: Int = 0x44000000

    fun surfacePrimary(isNight: Boolean, modern: Boolean = true): Int =
        if (modern) {
            if (isNight) SURFACE_PRIMARY_DARK else SURFACE_PRIMARY_DAY
        } else {
            if (isNight) LEGACY_SURFACE_DARK else LEGACY_SURFACE_LIGHT
        }

    fun surfaceSecondary(isNight: Boolean, modern: Boolean = true): Int =
        if (modern) {
            if (isNight) SURFACE_SECONDARY_DARK else SURFACE_SECONDARY_DAY
        } else {
            if (isNight) LEGACY_SURFACE_DARK else LEGACY_SURFACE_LIGHT
        }

    fun borderPrimary(isNight: Boolean, modern: Boolean = true): Int =
        if (modern) BORDER_PRIMARY
        else if (isNight) LEGACY_BORDER_DARK else LEGACY_BORDER_LIGHT

    fun borderSecondary(isNight: Boolean, modern: Boolean = true): Int =
        if (modern) BORDER_SECONDARY
        else if (isNight) LEGACY_BORDER_DARK else LEGACY_BORDER_LIGHT

    fun textPrimary(isNight: Boolean, modern: Boolean = true): Int =
        if (modern) TEXT_PRIMARY
        else if (isNight) LEGACY_TEXT_PRIMARY_DARK else LEGACY_TEXT_PRIMARY_LIGHT

    fun textPrimarySoft(isNight: Boolean, modern: Boolean = true): Int =
        if (modern) TEXT_PRIMARY
        else if (isNight) LEGACY_TEXT_PRIMARY_DARK_SOFT else LEGACY_TEXT_PRIMARY_LIGHT

    fun textSecondary(isNight: Boolean, modern: Boolean = true): Int =
        if (modern) TEXT_SECONDARY
        else if (isNight) LEGACY_TEXT_MUTED_DARK else LEGACY_TEXT_MUTED_LIGHT

    fun textMuted(isNight: Boolean, modern: Boolean = true): Int =
        if (modern) TEXT_MUTED
        else if (isNight) LEGACY_TEXT_MUTED_DARK else LEGACY_TEXT_MUTED_LIGHT

    fun accentBlue(isNight: Boolean, modern: Boolean = true): Int =
        if (modern) LEGACY_ACCENT_BLUE_DARK
        else if (isNight) LEGACY_ACCENT_BLUE_DARK else LEGACY_ACCENT_BLUE_LIGHT

    fun legacyChipSurface(isNight: Boolean): Int =
        if (isNight) LEGACY_SURFACE_CHIP_DARK else LEGACY_SURFACE_CHIP_LIGHT

    fun legacyIconColor(isNight: Boolean): Int =
        if (isNight) LEGACY_TEXT_PRIMARY_DARK_SOFT else LEGACY_ICON_LIGHT

    /**
     * Pure gate deciding whether active search result rows in [TopSearchBar]
     * must be re-bound on theme/mode transitions: recolors visible non-empty
     * search results when idle or when interim rows are already rendered under
     * an in-flight spinner, while avoiding stale re-renders when only the
     * spinner is showing (Addendum 183).
     */
    fun shouldRerenderActiveSearchResults(
        resultsVisible: Boolean,
        hasQueryText: Boolean,
        hasCachedResults: Boolean,
        searchLoading: Boolean,
        renderedRowCount: Int
    ): Boolean = resultsVisible && hasQueryText && hasCachedResults &&
        (!searchLoading || renderedRowCount > 0)

    fun bannerBgColor(opaqueColor: Int, modern: Boolean): Int =
        if (modern) withAlpha(opaqueColor, 238) else opaqueColor

    fun bannerBorderColor(modern: Boolean): Int =
        if (modern) BORDER_PRIMARY else 0

    fun bannerBorderWidthDp(modern: Boolean): Int =
        if (modern) 1 else 0

    fun speedLimitBg(modern: Boolean): Int =
        if (modern) SPEED_LIMIT_BG else LEGACY_SPEED_LIMIT_BG

    fun speedLimitBorder(formFactor: FormFactor, modern: Boolean): Int =
        if (modern) SPEED_LIMIT_BORDER
        else if (formFactor == FormFactor.PHONE) LEGACY_SPEED_LIMIT_BORDER_PHONE
        else LEGACY_SPEED_LIMIT_BORDER_CAR

    fun offsetBadgeBorder(modern: Boolean): Int =
        if (modern) OFFSET_BADGE_BORDER else LEGACY_OFFSET_BADGE_BORDER

    fun offsetBadgeText(modern: Boolean): Int =
        if (modern) TEXT_PRIMARY else LEGACY_OFFSET_BADGE_TEXT

    fun fontFeatureTabular(modern: Boolean): String? =
        if (modern) FONT_FEATURE_TABULAR else null

    /** Combine an opaque ARGB color with a target 0..255 alpha (pure JVM). */
    fun withAlpha(color: Int, alpha: Int): Int {
        val clamped = alpha.coerceIn(0, 255)
        return (clamped shl 24) or (color and 0x00FFFFFF)
    }

    /** Extract the 0..255 alpha channel of an ARGB color (pure JVM). */
    fun alphaOf(color: Int): Int = (color ushr 24) and 0xFF

    // -------------------------------------------------------------------------
    // 2. Per-Form-Factor Dimensions & Touch Targets
    // -------------------------------------------------------------------------

    data class FormFactorSpec(
        val formFactor: FormFactor,
        val safeMarginDp: Int,
        val badgeIdleDp: Int,
        val badgeSignalDp: Int,
        val badgeBsmDp: Int,
        val badgeSlotDp: Int,
        val speedLimitWidthDp: Int,
        val speedLimitHeightDp: Int,
        val speedLimitRadiusDp: Int,
        val speedTextSp: Float,
        val speedLimitTextSp: Float,
        val minTouchTargetDp: Int,
        val speedBoxWidthDp: Int = 0,
        val speedBoxHeightDp: Int = 0,
        val offsetBadgeHeightDp: Int = 0,
        val speedClusterSpacingDp: Int = 0,
        val offsetBadgeGapDp: Int = 4
    )

    val PHONE = FormFactorSpec(
        formFactor = FormFactor.PHONE,
        safeMarginDp = 12,
        badgeIdleDp = 40,
        badgeSignalDp = 52,
        badgeBsmDp = 54,
        badgeSlotDp = BlinkerBsm.BADGE_SIZE_DP,
        speedLimitWidthDp = 46,
        speedLimitHeightDp = 56,
        speedLimitRadiusDp = 8,
        speedTextSp = 26f,
        speedLimitTextSp = 18f,
        minTouchTargetDp = 48,
        speedBoxWidthDp = 64,
        speedBoxHeightDp = 48,
        offsetBadgeHeightDp = 34,
        speedClusterSpacingDp = 8,
        offsetBadgeGapDp = 6
    )

    val CAR_FULL = FormFactorSpec(
        formFactor = FormFactor.CAR_FULL,
        safeMarginDp = 16,
        badgeIdleDp = 56,
        badgeSignalDp = 68,
        badgeBsmDp = 72,
        badgeSlotDp = 72,
        speedLimitWidthDp = 56,
        speedLimitHeightDp = 68,
        speedLimitRadiusDp = 8,
        speedTextSp = 30f,
        speedLimitTextSp = 22f,
        minTouchTargetDp = 64,
        speedBoxWidthDp = 96,
        speedBoxHeightDp = 68,
        offsetBadgeHeightDp = 30,
        speedClusterSpacingDp = 10,
        offsetBadgeGapDp = 4
    )

    val CAR_COMPACT = FormFactorSpec(
        formFactor = FormFactor.CAR_COMPACT,
        safeMarginDp = 12,
        badgeIdleDp = 46,
        badgeSignalDp = 54,
        badgeBsmDp = 56,
        badgeSlotDp = 56,
        speedLimitWidthDp = 48,
        speedLimitHeightDp = 56,
        speedLimitRadiusDp = 8,
        speedTextSp = 20f,
        speedLimitTextSp = 18f,
        minTouchTargetDp = 56,
        speedBoxWidthDp = 82,
        speedBoxHeightDp = 56,
        offsetBadgeHeightDp = 26,
        speedClusterSpacingDp = 8,
        offsetBadgeGapDp = 4
    )

    val LEGACY_PHONE = FormFactorSpec(
        formFactor = FormFactor.PHONE,
        safeMarginDp = 12,
        badgeIdleDp = 0,
        badgeSignalDp = 0,
        badgeBsmDp = 0,
        badgeSlotDp = 0,
        speedLimitWidthDp = 60,
        speedLimitHeightDp = 104,
        speedLimitRadiusDp = 6,
        speedTextSp = 22f,
        speedLimitTextSp = 18f,
        minTouchTargetDp = 42,
        speedBoxWidthDp = 60,
        speedBoxHeightDp = 60,
        offsetBadgeHeightDp = 0,
        speedClusterSpacingDp = 8,
        offsetBadgeGapDp = 0
    )

    val LEGACY_CAR_FULL = FormFactorSpec(
        formFactor = FormFactor.CAR_FULL,
        safeMarginDp = 12,
        badgeIdleDp = 0,
        badgeSignalDp = 0,
        badgeBsmDp = 0,
        badgeSlotDp = 0,
        speedLimitWidthDp = 46,
        speedLimitHeightDp = 58,
        speedLimitRadiusDp = 6,
        speedTextSp = 30f,
        speedLimitTextSp = 26f,
        minTouchTargetDp = 56,
        speedBoxWidthDp = 58,
        speedBoxHeightDp = 56,
        offsetBadgeHeightDp = 26,
        speedClusterSpacingDp = 8,
        offsetBadgeGapDp = 2
    )

    val LEGACY_CAR_COMPACT = FormFactorSpec(
        formFactor = FormFactor.CAR_COMPACT,
        safeMarginDp = 12,
        badgeIdleDp = 0,
        badgeSignalDp = 0,
        badgeBsmDp = 0,
        badgeSlotDp = 0,
        speedLimitWidthDp = 46,
        speedLimitHeightDp = 58,
        speedLimitRadiusDp = 6,
        speedTextSp = 30f,
        speedLimitTextSp = 26f,
        minTouchTargetDp = 56,
        speedBoxWidthDp = 58,
        speedBoxHeightDp = 56,
        offsetBadgeHeightDp = 26,
        speedClusterSpacingDp = 8,
        offsetBadgeGapDp = 2
    )

    fun specFor(formFactor: FormFactor, modern: Boolean = true): FormFactorSpec =
        if (modern) {
            when (formFactor) {
                FormFactor.PHONE -> PHONE
                FormFactor.CAR_FULL -> CAR_FULL
                FormFactor.CAR_COMPACT -> CAR_COMPACT
            }
        } else {
            when (formFactor) {
                FormFactor.PHONE -> LEGACY_PHONE
                FormFactor.CAR_FULL -> LEGACY_CAR_FULL
                FormFactor.CAR_COMPACT -> LEGACY_CAR_COMPACT
            }
        }

    /** Phone horizontal safe margin: modern uses 12dp / 16dp (>= 412dp); legacy keeps 12dp. */
    fun phoneSideMarginDp(screenWidthDp: Int, modern: Boolean = true): Int =
        if (!modern) LEGACY_PHONE.safeMarginDp
        else if (screenWidthDp >= 412) 16 else PHONE.safeMarginDp

    /** Badge diameter in dp for a form factor and visual state; always 0 when Param Connect (beta) OFF. */
    fun badgeSizeDp(
        formFactor: FormFactor,
        state: BadgeVisualState,
        modern: Boolean = true
    ): Int {
        if (!modern) return 0
        val spec = specFor(formFactor, modern = true)
        return when (state) {
            BadgeVisualState.OFF -> 0
            BadgeVisualState.IDLE -> spec.badgeIdleDp
            BadgeVisualState.SIGNAL -> spec.badgeSignalDp
            BadgeVisualState.BSM -> spec.badgeBsmDp
        }
    }

    /**
     * Fraction of the badge slot diameter to draw as the circular disc,
     * keeping idle discs compact while reserving slot headroom for active
     * pulse/halo expansion without view clipping.
     */
    fun badgeDrawRadiusRatio(
        formFactor: FormFactor,
        state: BadgeVisualState
    ): Float {
        val spec = specFor(formFactor)
        if (state == BadgeVisualState.OFF || spec.badgeSlotDp <= 0) return 0f
        return (badgeSizeDp(formFactor, state).toFloat() / spec.badgeSlotDp.toFloat())
            .coerceIn(0f, 1f)
    }

    /** Phone Pill & Chip geometry constants (Spec Section 2 & 5A). */
    const val SEARCH_BAR_HEIGHT_DP = 48
    const val SEARCH_BAR_RADIUS_DP = 24
    const val QUICK_CHIP_HEIGHT_DP = 34
    const val QUICK_CHIP_RADIUS_DP = 17
    const val RAIL_BUTTON_VISUAL_DP = 44
    const val RAIL_BUTTON_TOUCH_DP = 48
    const val OFFSET_BADGE_WIDTH_DP = 46
    const val OFFSET_BADGE_HEIGHT_DP = 34
    const val OFFSET_BADGE_GAP_DP = 6
    const val OFFSET_BADGE_RADIUS_DP = 10
    const val VEHICLE_PILL_HEIGHT_DP = 28
    const val VEHICLE_PILL_RADIUS_DP = 14
    const val DRIVING_PILL_MIN_HEIGHT_DP = 32
    const val DRIVING_PILL_RADIUS_DP = 16
    const val DRIVING_PILL_WRAPPED_RADIUS_DP = 14
    const val DOCK_MIN_HEIGHT_DP = 34
    const val DOCK_RADIUS_DP = 17
    const val SPEED_PILL_HEIGHT_DP = 48
    const val SPEED_PILL_MIN_WIDTH_DP = 64
    const val SPEED_PILL_RADIUS_DP = 24

    /** Legacy (Param Connect (beta) OFF) phone geometry constants (129). */
    const val LEGACY_SEARCH_BAR_HEIGHT_DP = 50
    const val LEGACY_SEARCH_BAR_RADIUS_DP = 25
    const val LEGACY_QUICK_CHIP_HEIGHT_DP = 34
    const val LEGACY_QUICK_CHIP_RADIUS_DP = 18
    const val LEGACY_RAIL_BUTTON_DP = 60
    const val LEGACY_RAIL_BUTTON_MEASURE_DP = 42
    const val LEGACY_SPEED_LIMIT_WIDTH_DP = 60
    const val LEGACY_SPEED_LIMIT_HEIGHT_DP = 104
    const val LEGACY_SPEED_LIMIT_MEASURE_W_DP = 44
    const val LEGACY_SPEED_LIMIT_MEASURE_H_DP = 78
    const val LEGACY_DOCK_PILL_HEIGHT_DP = 34
    const val LEGACY_STATUS_PILL_RADIUS_DP = 20
    const val LEGACY_SPEED_CARD_SIZE_DP = 60
    const val LEGACY_SPEED_CARD_RADIUS_DP = 24
    const val LEGACY_TRIP_INFO_RADIUS_DP = 28
    const val LEGACY_TRIP_INFO_BTN_DP = 42

    fun searchBarHeightDp(modern: Boolean): Int =
        if (modern) SEARCH_BAR_HEIGHT_DP else LEGACY_SEARCH_BAR_HEIGHT_DP

    fun searchBarRadiusDp(modern: Boolean): Int =
        if (modern) SEARCH_BAR_RADIUS_DP else LEGACY_SEARCH_BAR_RADIUS_DP

    fun quickChipRadiusDp(modern: Boolean): Int =
        if (modern) QUICK_CHIP_RADIUS_DP else LEGACY_QUICK_CHIP_RADIUS_DP

    fun quickChipTouchHeightDp(modern: Boolean): Int =
        if (modern) PHONE.minTouchTargetDp else LEGACY_QUICK_CHIP_HEIGHT_DP

    fun railButtonSizeDp(modern: Boolean): Int =
        if (modern) RAIL_BUTTON_TOUCH_DP else LEGACY_RAIL_BUTTON_DP

    fun railButtonDefaultMeasureDp(modern: Boolean): Int =
        if (modern) RAIL_BUTTON_TOUCH_DP else LEGACY_RAIL_BUTTON_MEASURE_DP

    fun dockHeightDp(modern: Boolean): Int =
        if (modern) PHONE.minTouchTargetDp else LEGACY_DOCK_PILL_HEIGHT_DP

    fun dockRadiusDp(modern: Boolean): Int =
        if (modern) DOCK_RADIUS_DP else LEGACY_STATUS_PILL_RADIUS_DP

    fun speedBoxWidthDp(formFactor: FormFactor, modern: Boolean): Int =
        specFor(formFactor, modern).speedBoxWidthDp

    fun speedBoxHeightDp(formFactor: FormFactor, modern: Boolean): Int =
        specFor(formFactor, modern).speedBoxHeightDp

    fun speedCardRadiusDp(modern: Boolean): Int =
        if (modern) SPEED_PILL_RADIUS_DP else LEGACY_SPEED_CARD_RADIUS_DP

    fun speedLimitSignWidthDp(modern: Boolean): Int =
        if (modern) RAIL_BUTTON_TOUCH_DP else LEGACY_SPEED_LIMIT_WIDTH_DP

    fun speedLimitSignHeightDp(modern: Boolean): Int =
        if (modern) (PHONE.speedLimitHeightDp + OFFSET_BADGE_GAP_DP + OFFSET_BADGE_HEIGHT_DP)
        else LEGACY_SPEED_LIMIT_HEIGHT_DP

    fun speedLimitDefaultMeasureWidthDp(modern: Boolean): Int =
        if (modern) RAIL_BUTTON_TOUCH_DP else LEGACY_SPEED_LIMIT_MEASURE_W_DP

    fun speedLimitDefaultMeasureHeightDp(modern: Boolean): Int =
        if (modern) (PHONE.speedLimitHeightDp + OFFSET_BADGE_GAP_DP + OFFSET_BADGE_HEIGHT_DP)
        else LEGACY_SPEED_LIMIT_MEASURE_H_DP

    fun tripInfoRadiusDp(modern: Boolean): Int =
        if (modern) 20 else LEGACY_TRIP_INFO_RADIUS_DP

    fun tripInfoButtonSizeDp(modern: Boolean): Int =
        if (modern) PHONE.minTouchTargetDp else LEGACY_TRIP_INFO_BTN_DP

    /** Narrow / large-font threshold for 2-row Driving Pill fallback. */
    const val DRIVING_WRAP_WIDTH_DP = 360
    const val DRIVING_WRAP_FONT_SCALE = 1.15f

    /**
     * Format a driving-pill label for the phone width/font scale.
     * On narrow screens (< 360dp) or enlarged font scale (>= 1.15),
     * moves the trailing kinematics cluster ("a ... d ...") onto a
     * centered second row so nothing clips or ellipsizes. Any extra
     * lines (e.g. lane-change suggestion) are preserved below.
     */
    fun formatDrivingPillLines(
        label: String,
        screenWidthDp: Int,
        fontScale: Float
    ): String {
        val shouldWrap = screenWidthDp < DRIVING_WRAP_WIDTH_DP ||
            fontScale >= DRIVING_WRAP_FONT_SCALE
        if (!shouldWrap) return label
        val lines = label.split("\n")
        val first = lines[0]
        val kinIdx = findKinematicsClusterSeparator(first)
        if (kinIdx < 0) return label
        val row1 = first.substring(0, kinIdx).trimEnd()
        val row2 = first.substring(kinIdx + CLUSTER_SEP.length).trimStart()
        val sb = StringBuilder(label.length + 1)
        sb.append(row1).append('\n').append(row2)
        for (i in 1 until lines.size) {
            sb.append('\n').append(lines[i])
        }
        return sb.toString()
    }

    private const val CLUSTER_SEP = " │ "

    private fun findKinematicsClusterSeparator(line: String): Int {
        var idx = line.indexOf(CLUSTER_SEP)
        while (idx >= 0) {
            val after = idx + CLUSTER_SEP.length
            if (after + 1 < line.length &&
                (line[after] == 'a' || line[after] == 'd') &&
                line[after + 1] == ' '
            ) {
                return idx
            }
            idx = line.indexOf(CLUSTER_SEP, after)
        }
        return -1
    }

    /**
     * Single merged spoken description for screen readers (Spec Section 7)
     * derived from the iconified driving-pill label.
     */
    fun describeDrivingLabel(label: String): String {
        val lines = label.split("\n")
        val telemetry = lines[0]
        val parts = telemetry.split("│").map { it.trim() }.filter { it.isNotEmpty() }
        val spoken = ArrayList<String>(parts.size + lines.size)

        for (part in parts) {
            when {
                part.contains('◀') || part.contains('◁') ||
                    part.contains('▶') || part.contains('▷') -> {
                    val left = when {
                        part.contains("◀?") || part.contains("◁?") -> "unknown"
                        part.contains('◀') -> "on"
                        part.contains('◁') -> "off"
                        else -> "unknown"
                    }
                    val right = when {
                        part.contains("▶?") || part.contains("▷?") -> "unknown"
                        part.contains('▶') -> "on"
                        part.contains('▷') -> "off"
                        else -> "unknown"
                    }
                    if (left == "off" && right == "off") {
                        spoken.add("Signals off")
                    } else {
                        spoken.add("Left signal $left, right signal $right")
                    }
                }
                part.contains("L●") || part.contains("L○") || part.contains("L?") -> {
                    val left = when {
                        part.contains("L●") -> "occupied"
                        part.contains("L○") -> "clear"
                        else -> "unknown"
                    }
                    val right = when {
                        part.contains("R●") -> "occupied"
                        part.contains("R○") -> "clear"
                        else -> "unknown"
                    }
                    if (left == "clear" && right == "clear") {
                        spoken.add("blind spot clear")
                    } else {
                        spoken.add("blind spot left $left, right $right")
                    }
                }
                part.contains("No lead", ignoreCase = true) ||
                    part.contains("no lead", ignoreCase = true) -> {
                    spoken.add("no lead vehicle")
                }
                part.contains("🚗") || part.startsWith("lead", ignoreCase = true) -> {
                    val cleaned = part.replace("🚗", "").trim()
                    if (cleaned == "?" || cleaned == "lead ?") {
                        spoken.add("lead vehicle unknown")
                    } else {
                        spoken.add("lead vehicle $cleaned")
                    }
                }
                part.startsWith("a ") || part.startsWith("d ") -> {
                    val tokens = part.split(WHITESPACE_REGEX)
                    var i = 0
                    while (i + 1 < tokens.size) {
                        when (tokens[i]) {
                            "a" -> spoken.add("acceleration ${tokens[i + 1]}")
                            "d" -> spoken.add("deceleration ${tokens[i + 1]}")
                        }
                        i += 2
                    }
                }
                else -> spoken.add(part)
            }
        }
        for (i in 1 until lines.size) {
            val extra = lines[i].trim()
            if (extra.isNotEmpty()) spoken.add(extra)
        }
        return spoken.joinToString(", ")
    }

    /**
     * Format integer-tenths into [sb] without Locale/Formatter allocations,
     * using half-away-from-zero rounding and guarding non-finite inputs.
     */
    fun appendTenths(value: Double, signed: Boolean, sb: StringBuilder) {
        if (!value.isFinite() || kotlin.math.abs(value) >= 1e15) {
            sb.append('?')
            return
        }
        val v = if (kotlin.math.abs(value) < 0.05) 0.0 else value
        val absTenths = kotlin.math.floor(kotlin.math.abs(v) * 10.0 + 0.5 + 1e-9).toLong()
        if (v < 0.0 && absTenths > 0L) sb.append('-')
        else if (signed) sb.append('+')
        sb.append(absTenths / 10L).append('.').append(absTenths % 10L)
    }

    /** Thermal status color for GPU temperature value if parseable from pill text. */
    fun gpuThermalAccent(pillText: String, reporting: Boolean): Int {
        if (!reporting) return 0xFFFBBC04.toInt() // preserved amber
        val match = GPU_TEMP_C_REGEX.find(pillText)
            ?: GPU_TEMP_FALLBACK_REGEX.find(pillText)
            ?: return TEXT_PRIMARY
        val temp = match.groupValues[1].toIntOrNull() ?: return TEXT_PRIMARY
        return when {
            temp > 78 -> 0xFFF87171.toInt() // red > 78
            temp >= 65 -> 0xFFFBBF24.toInt() // amber 65..78
            else -> 0xFF4ADE80.toInt() // green < 65
        }
    }

    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val GPU_TEMP_C_REGEX = Regex("""(\d{1,3})\s*°?\s*[Cc]\b""")
    private val GPU_TEMP_FALLBACK_REGEX = Regex("""(?<!\d)(\d{2,3})(?!\d|\s*%)""")

    /** Utility for rounding dp to px consistently when density is supplied. */
    fun dpToPx(dp: Int, density: Float): Int = (dp * density).roundToInt()
}
