package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM JUnit4 tests for [HudTokens], per-form-factor badge sizing,
 * driving-pill iconified clusters ([WatcherSpeedLimit.drivingLabel]),
 * narrow-screen 2-row wrapping, and spoken accessibility descriptions.
 */
class HudTokensTest {

    private val now = 1_800_000_000_000L

    private fun driving(
        indL: Boolean? = false,
        indR: Boolean? = false,
        bsmL: Boolean? = false,
        bsmR: Boolean? = false,
        accel: Double? = 0.0,
        decel: Double? = 0.0,
        leadPresent: Boolean? = false,
        leadSpeedMps: Double? = null,
        atMs: Long? = now - 1_000L
    ) = WatcherSpeedLimit.DrivingState(
        indicatorLeft = indL,
        indicatorRight = indR,
        blindspotLeft = bsmL,
        blindspotRight = bsmR,
        accelerationMps2 = accel,
        decelerationMps2 = decel,
        leadPresent = leadPresent,
        leadSpeedMps = leadSpeedMps,
        atMs = atMs
    )

    @Test fun surfaceTranslucencyAlphasMatchSpec() {
        // SurfacePrimary: 84% day (214 = 0xD6), 88% dark (224 = 0xE0)
        assertEquals(0xD6, HudTokens.alphaOf(HudTokens.surfacePrimary(isNight = false)))
        assertEquals(0xE0, HudTokens.alphaOf(HudTokens.surfacePrimary(isNight = true)))
        assertEquals(0x24, HudTokens.alphaOf(HudTokens.BORDER_PRIMARY))

        // SurfaceSecondary: 74% day (189 = 0xBD), 80% dark (204 = 0xCC)
        assertEquals(0xBD, HudTokens.alphaOf(HudTokens.surfaceSecondary(isNight = false)))
        assertEquals(0xCC, HudTokens.alphaOf(HudTokens.surfaceSecondary(isNight = true)))
        assertEquals(0x1F, HudTokens.alphaOf(HudTokens.BORDER_SECONDARY))

        // SurfaceArmedIdle: 46% (117 = 0x75), border 18% (46 = 0x2E)
        assertEquals(0x75, HudTokens.alphaOf(HudTokens.SURFACE_ARMED_IDLE))
        assertEquals(0x2E, HudTokens.alphaOf(HudTokens.BORDER_ARMED_IDLE))

        // SurfaceAlertRed & SurfaceAlertAmber: 92% (235 = 0xEB), border 85% (217 = 0xD9)
        assertEquals(0xEB, HudTokens.alphaOf(HudTokens.SURFACE_ALERT_RED))
        assertEquals(0xEB, HudTokens.alphaOf(HudTokens.SURFACE_ALERT_AMBER))
        assertEquals(0xD9, HudTokens.alphaOf(HudTokens.BORDER_ALERT_RED))
        assertEquals(0xD9, HudTokens.alphaOf(HudTokens.BORDER_ALERT_AMBER))
    }

    @Test fun badgeSizesPerFormFactorAndState() {
        // Param Connect (beta) OFF -> 0 on every surface
        for (ff in HudTokens.FormFactor.values()) {
            assertEquals(0, HudTokens.badgeSizeDp(ff, HudTokens.BadgeVisualState.OFF))
        }
        // Phone: 40 idle / 52 signal / 54 BSM
        assertEquals(40, HudTokens.badgeSizeDp(HudTokens.FormFactor.PHONE, HudTokens.BadgeVisualState.IDLE))
        assertEquals(52, HudTokens.badgeSizeDp(HudTokens.FormFactor.PHONE, HudTokens.BadgeVisualState.SIGNAL))
        assertEquals(54, HudTokens.badgeSizeDp(HudTokens.FormFactor.PHONE, HudTokens.BadgeVisualState.BSM))
        // Car Full: 56 idle / 68 signal / 72 BSM
        assertEquals(56, HudTokens.badgeSizeDp(HudTokens.FormFactor.CAR_FULL, HudTokens.BadgeVisualState.IDLE))
        assertEquals(68, HudTokens.badgeSizeDp(HudTokens.FormFactor.CAR_FULL, HudTokens.BadgeVisualState.SIGNAL))
        assertEquals(72, HudTokens.badgeSizeDp(HudTokens.FormFactor.CAR_FULL, HudTokens.BadgeVisualState.BSM))
        // Car Compact: 46 idle / 54 signal / 56 BSM
        assertEquals(46, HudTokens.badgeSizeDp(HudTokens.FormFactor.CAR_COMPACT, HudTokens.BadgeVisualState.IDLE))
        assertEquals(54, HudTokens.badgeSizeDp(HudTokens.FormFactor.CAR_COMPACT, HudTokens.BadgeVisualState.SIGNAL))
        assertEquals(56, HudTokens.badgeSizeDp(HudTokens.FormFactor.CAR_COMPACT, HudTokens.BadgeVisualState.BSM))
    }

    @Test fun badgeDrawRadiusRatiosFitWithinSlots() {
        val phoneIdle = HudTokens.badgeDrawRadiusRatio(
            HudTokens.FormFactor.PHONE, HudTokens.BadgeVisualState.IDLE
        )
        val phoneBsm = HudTokens.badgeDrawRadiusRatio(
            HudTokens.FormFactor.PHONE, HudTokens.BadgeVisualState.BSM
        )
        assertEquals(40f / 64f, phoneIdle, 0.001f)
        assertEquals(54f / 64f, phoneBsm, 0.001f)
        assertTrue(phoneIdle < phoneBsm)
        // 54dp * 1.18x halo fits inside 64dp phone slot without clipping.
        assertTrue(54f * 1.18f <= BlinkerBsm.BADGE_SIZE_DP.toFloat())
    }

    @Test fun formFactorSafeMarginsAndTouchTargets() {
        assertEquals(12, HudTokens.phoneSideMarginDp(360))
        assertEquals(12, HudTokens.phoneSideMarginDp(411))
        assertEquals(16, HudTokens.phoneSideMarginDp(412))
        assertEquals(48, HudTokens.PHONE.minTouchTargetDp)
        assertEquals(64, HudTokens.CAR_FULL.minTouchTargetDp)
        assertEquals(56, HudTokens.CAR_COMPACT.minTouchTargetDp)
    }

    @Test fun drivingLabelIdleIconifiedClusters() {
        val label = WatcherSpeedLimit.drivingLabel(driving(), now)
        assertEquals("◁ ▷ │ 🚘 L○ R○ │ 🚗 No lead │ a +0.0  d 0.0", label)
    }

    @Test fun drivingLabelActiveSignalsBsmLeadAndKinematics() {
        val label = WatcherSpeedLimit.drivingLabel(
            driving(
                indL = true,
                indR = false,
                bsmL = false,
                bsmR = true,
                leadPresent = true,
                leadSpeedMps = 20.1168, // ~45 mph
                accel = 0.64,
                decel = 1.25
            ),
            now
        )
        assertEquals("◀ ▷ │ 🚘 L○ R● │ 🚗 45 mph │ a +0.6  d 1.3", label)
    }

    @Test fun drivingLabelHonestUnknownPreserved() {
        val label = WatcherSpeedLimit.drivingLabel(
            driving(
                indL = null,
                indR = true,
                bsmL = null,
                bsmR = null,
                leadPresent = null,
                leadSpeedMps = null,
                accel = null,
                decel = null
            ),
            now
        )
        assertEquals("◀? ▶ │ 🚘 L? R? │ 🚗 ?", label)
    }

    @Test fun drivingLabelSuppressesNegativeZeroAndStaleReturnsNull() {
        val nearZero = WatcherSpeedLimit.drivingLabel(
            driving(accel = -0.04, decel = -0.03), now
        )
        assertTrue(nearZero!!, nearZero.endsWith("a +0.0  d 0.0"))
        assertNull(WatcherSpeedLimit.drivingLabel(null, now))
        assertNull(
            WatcherSpeedLimit.drivingLabel(
                driving(atMs = now - WatcherSpeedLimit.DRIVING_FRESH_MS), now
            )
        )
    }

    @Test fun drivingPillWrapsOnlyOnNarrowWidthOrLargeFont() {
        val single = "◁ ▷ │ 🚘 L○ R○ │ 🚗 No lead │ a +0.0  d 0.0"
        assertEquals(single, HudTokens.formatDrivingPillLines(single, 380, 1.0f))
        assertEquals(
            "◁ ▷ │ 🚘 L○ R○ │ 🚗 No lead\na +0.0  d 0.0",
            HudTokens.formatDrivingPillLines(single, 350, 1.0f)
        )
        assertEquals(
            "◁ ▷ │ 🚘 L○ R○ │ 🚗 No lead\na +0.0  d 0.0",
            HudTokens.formatDrivingPillLines(single, 412, 1.15f)
        )
        val withSuggestion = "$single\nLeft lane clear — consider switching"
        assertEquals(
            "◁ ▷ │ 🚘 L○ R○ │ 🚗 No lead\na +0.0  d 0.0\nLeft lane clear — consider switching",
            HudTokens.formatDrivingPillLines(withSuggestion, 350, 1.0f)
        )
    }

    @Test fun drivingLabelSpokenDescriptionIsComplete() {
        val idle = HudTokens.describeDrivingLabel("◁ ▷ │ 🚘 L○ R○ │ 🚗 No lead │ a +0.0  d 0.0")
        assertTrue(idle, idle.contains("Signals off"))
        assertTrue(idle, idle.contains("blind spot clear"))
        assertTrue(idle, idle.contains("no lead vehicle"))
        assertTrue(idle, idle.contains("acceleration +0.0"))
        assertTrue(idle, idle.contains("deceleration 0.0"))

        val active = HudTokens.describeDrivingLabel("◀ ▷ │ 🚘 L● R? │ 🚗 45 mph")
        assertTrue(active, active.contains("Left signal on"))
        assertTrue(active, active.contains("blind spot left occupied, right unknown"))
        assertTrue(active, active.contains("lead vehicle 45 mph"))
    }

    private fun fmtTenths(value: Double, signed: Boolean): String {
        val sb = StringBuilder()
        HudTokens.appendTenths(value, signed, sb)
        return sb.toString()
    }

    @Test fun appendTenthsHalfAwayFromZeroAndNonFinite() {
        // Half-away-from-zero (regression: banker's rounding turned 1.25 into 1.2).
        assertEquals("1.3", fmtTenths(1.25, signed = false))
        assertEquals("+1.3", fmtTenths(1.25, signed = true))
        assertEquals("-1.3", fmtTenths(-1.25, signed = true))
        assertEquals("-1.3", fmtTenths(-1.25, signed = false))
        assertEquals("2.3", fmtTenths(2.25, signed = false))
        assertEquals("0.2", fmtTenths(0.15, signed = false))
        assertEquals("0.1", fmtTenths(0.05, signed = false))
        assertEquals("+0.1", fmtTenths(0.05, signed = true))
        assertEquals("-0.1", fmtTenths(-0.05, signed = true))
        assertEquals("0.2", fmtTenths(0.249, signed = false))

        // Near-zero negative suppression.
        assertEquals("0.0", fmtTenths(-0.0, signed = false))
        assertEquals("+0.0", fmtTenths(-0.0, signed = true))
        assertEquals("0.0", fmtTenths(-0.04, signed = false))
        assertEquals("+0.0", fmtTenths(-0.04, signed = true))
        assertEquals("+0.0", fmtTenths(0.04, signed = true))

        // Non-finite inputs must report honest "?".
        assertEquals("?", fmtTenths(Double.NaN, signed = true))
        assertEquals("?", fmtTenths(Double.NaN, signed = false))
        assertEquals("?", fmtTenths(Double.POSITIVE_INFINITY, signed = true))
        assertEquals("?", fmtTenths(Double.NEGATIVE_INFINITY, signed = false))
    }

    @Test fun drivingLabelNonFiniteKinematicsAndLeadRenderHonestUnknown() {
        val label = WatcherSpeedLimit.drivingLabel(
            driving(
                leadPresent = true,
                leadSpeedMps = Double.NaN,
                accel = Double.POSITIVE_INFINITY,
                decel = Double.NEGATIVE_INFINITY
            ),
            now
        )!!
        assertEquals("◁ ▷ │ 🚘 L○ R○ │ 🚗 ? │ a ?  d ?", label)

        // Extreme / corrupt finite lead speeds must fall back to '?' instead of Int.MAX_VALUE.
        val hugeLead = WatcherSpeedLimit.drivingLabel(
            driving(leadPresent = true, leadSpeedMps = 1e9), now
        )!!
        assertEquals("◁ ▷ │ 🚘 L○ R○ │ 🚗 ? │ a +0.0  d 0.0", hugeLead)

        val overflowLead = WatcherSpeedLimit.drivingLabel(
            driving(leadPresent = true, leadSpeedMps = Double.MAX_VALUE), now
        )!!
        assertEquals("◁ ▷ │ 🚘 L○ R○ │ 🚗 ? │ a +0.0  d 0.0", overflowLead)
    }

    @Test fun gpuThermalAccentParsesPercentAndSingleDigitTemps() {
        assertEquals(0xFF4ADE80.toInt(), HudTokens.gpuThermalAccent("GPU 85% 55°C", reporting = true))
        assertEquals(0xFF4ADE80.toInt(), HudTokens.gpuThermalAccent("GPU 9°C", reporting = true))
        assertEquals(0xFFFBBF24.toInt(), HudTokens.gpuThermalAccent("GPU 72°C", reporting = true))
        assertEquals(0xFFF87171.toInt(), HudTokens.gpuThermalAccent("GPU 82°C", reporting = true))
        assertEquals(HudTokens.TEXT_PRIMARY, HudTokens.gpuThermalAccent("GPU 85%", reporting = true))
        // Regression: 3-digit percentage without temp must not backtrack "100%" -> "10".
        assertEquals(HudTokens.TEXT_PRIMARY, HudTokens.gpuThermalAccent("GPU 100%", reporting = true))
        assertEquals(HudTokens.TEXT_PRIMARY, HudTokens.gpuThermalAccent("GPU 100 %", reporting = true))
        assertEquals(HudTokens.TEXT_PRIMARY, HudTokens.gpuThermalAccent("GPU 1234", reporting = true))
        assertEquals(0xFFFBBF24.toInt(), HudTokens.gpuThermalAccent("GPU 100% 72", reporting = true))
        assertEquals(0xFFF87171.toInt(), HudTokens.gpuThermalAccent("GPU 100% 82°C", reporting = true))
        assertEquals(HudTokens.TEXT_PRIMARY, HudTokens.gpuThermalAccent("GPU —", reporting = true))
        assertEquals(0xFFFBBC04.toInt(), HudTokens.gpuThermalAccent("GPU 82°C", reporting = false))
    }

    @Test fun speedHudPlacementMatchesHudTokensForFullAndCompact() {
        assertEquals(96, HudTokens.CAR_FULL.speedBoxWidthDp)
        assertEquals(68, HudTokens.CAR_FULL.speedBoxHeightDp)
        assertEquals(30, HudTokens.CAR_FULL.offsetBadgeHeightDp)
        assertEquals(10, HudTokens.CAR_FULL.speedClusterSpacingDp)
        assertEquals(4, HudTokens.CAR_FULL.offsetBadgeGapDp)

        assertEquals(82, HudTokens.CAR_COMPACT.speedBoxWidthDp)
        assertEquals(56, HudTokens.CAR_COMPACT.speedBoxHeightDp)
        assertEquals(26, HudTokens.CAR_COMPACT.offsetBadgeHeightDp)
        assertEquals(8, HudTokens.CAR_COMPACT.speedClusterSpacingDp)
        assertEquals(4, HudTokens.CAR_COMPACT.offsetBadgeGapDp)

        assertEquals(162f, SpeedHudPlacement.CLUSTER_W, 0.01f)
        assertEquals(138f, SpeedHudPlacement.CLUSTER_W_COMPACT, 0.01f)
        assertEquals(112f, SpeedHudPlacement.CLUSTER_W_LEGACY, 0.01f)
        assertEquals(118f, SpeedHudPlacement.CLUSTER_H, 0.01f)
        assertEquals(102f, SpeedHudPlacement.CLUSTER_H_COMPACT, 0.01f)
        assertEquals(102f, SpeedHudPlacement.CLUSTER_H_LEGACY, 0.01f)
        assertEquals(162f, SpeedHudPlacement.clusterWidth(compact = false, modern = true), 0.01f)
        assertEquals(138f, SpeedHudPlacement.clusterWidth(compact = true, modern = true), 0.01f)
        assertEquals(118f, SpeedHudPlacement.clusterHeight(compact = false, modern = true), 0.01f)
        assertEquals(102f, SpeedHudPlacement.clusterHeight(compact = true, modern = true), 0.01f)
    }

    @Test fun offModeUsesLegacyOpaqueSurfacesBordersAndTypography() {
        // Param Connect (beta) OFF -> 100% opaque legacy surfaces (129); ON -> translucent glass.
        assertEquals(0xFFFFFFFF.toInt(), HudTokens.surfacePrimary(isNight = false, modern = false))
        assertEquals(0xFF1E1F20.toInt(), HudTokens.surfacePrimary(isNight = true, modern = false))
        assertEquals(0xFF, HudTokens.alphaOf(HudTokens.surfacePrimary(isNight = false, modern = false)))
        assertEquals(0xFF, HudTokens.alphaOf(HudTokens.surfacePrimary(isNight = true, modern = false)))
        assertEquals(0xD6, HudTokens.alphaOf(HudTokens.surfacePrimary(isNight = false, modern = true)))
        assertEquals(0xE0, HudTokens.alphaOf(HudTokens.surfacePrimary(isNight = true, modern = true)))

        assertEquals(0xFFFFFFFF.toInt(), HudTokens.surfaceSecondary(isNight = false, modern = false))
        assertEquals(0xFF1E1F20.toInt(), HudTokens.surfaceSecondary(isNight = true, modern = false))
        assertEquals(0xFF, HudTokens.alphaOf(HudTokens.surfaceSecondary(isNight = false, modern = false)))
        assertEquals(0xBD, HudTokens.alphaOf(HudTokens.surfaceSecondary(isNight = false, modern = true)))
        assertEquals(0xCC, HudTokens.alphaOf(HudTokens.surfaceSecondary(isNight = true, modern = true)))

        // Borders: opaque legacy light/dark vs modern hairline translucent white.
        assertEquals(0xFFDADCE0.toInt(), HudTokens.borderPrimary(isNight = false, modern = false))
        assertEquals(0xFF3C4043.toInt(), HudTokens.borderPrimary(isNight = true, modern = false))
        assertEquals(HudTokens.BORDER_PRIMARY, HudTokens.borderPrimary(isNight = false, modern = true))
        assertEquals(HudTokens.BORDER_SECONDARY, HudTokens.borderSecondary(isNight = true, modern = true))

        // Turn banner: opaque without border OFF vs alpha 238 with 1dp border ON.
        val navGreen = 0xFF0D652D.toInt()
        assertEquals(navGreen, HudTokens.bannerBgColor(navGreen, modern = false))
        assertEquals(0xFF, HudTokens.alphaOf(HudTokens.bannerBgColor(navGreen, modern = false)))
        assertEquals(0, HudTokens.bannerBorderWidthDp(modern = false))
        assertEquals(0, HudTokens.bannerBorderColor(modern = false))
        assertEquals(238, HudTokens.alphaOf(HudTokens.bannerBgColor(navGreen, modern = true)))
        assertEquals(1, HudTokens.bannerBorderWidthDp(modern = true))
        assertEquals(HudTokens.BORDER_PRIMARY, HudTokens.bannerBorderColor(modern = true))

        // Speed limit & offset badge tokens + tabular numeral flag.
        assertEquals(0xFFFFFFFF.toInt(), HudTokens.speedLimitBg(modern = false))
        assertEquals(HudTokens.SPEED_LIMIT_BG, HudTokens.speedLimitBg(modern = true))
        assertEquals(0xFF151515.toInt(), HudTokens.speedLimitBorder(HudTokens.FormFactor.PHONE, modern = false))
        assertEquals(0xFF1F1F1F.toInt(), HudTokens.speedLimitBorder(HudTokens.FormFactor.CAR_FULL, modern = false))
        assertEquals(HudTokens.SPEED_LIMIT_BORDER, HudTokens.speedLimitBorder(HudTokens.FormFactor.PHONE, modern = true))
        assertEquals(0xFF4285F4.toInt(), HudTokens.offsetBadgeBorder(modern = false))
        assertEquals(0xFFA8C7FA.toInt(), HudTokens.offsetBadgeText(modern = false))
        assertEquals(HudTokens.OFFSET_BADGE_BORDER, HudTokens.offsetBadgeBorder(modern = true))
        assertEquals(HudTokens.TEXT_PRIMARY, HudTokens.offsetBadgeText(modern = true))
        assertNull(HudTokens.fontFeatureTabular(modern = false))
        assertEquals("tnum", HudTokens.fontFeatureTabular(modern = true))

        // Text & blue accent adapt to day/night when OFF.
        assertEquals(0xFF202124.toInt(), HudTokens.textPrimary(isNight = false, modern = false))
        assertEquals(0xFFFFFFFF.toInt(), HudTokens.textPrimary(isNight = true, modern = false))
        assertEquals(0xFF5F6368.toInt(), HudTokens.textSecondary(isNight = false, modern = false))
        assertEquals(0xFF1A73E8.toInt(), HudTokens.accentBlue(isNight = false, modern = false))
        assertEquals(0xFF8AB4F8.toInt(), HudTokens.accentBlue(isNight = false, modern = true))
    }

    @Test fun offModeDisablesCornerBadgesAndRestoresLegacyPhoneDimensions() {
        // Corner badges always 0dp when Param Connect (beta) is OFF across all form factors.
        for (ff in HudTokens.FormFactor.values()) {
            assertEquals(0, HudTokens.specFor(ff, modern = false).badgeSlotDp)
            for (st in HudTokens.BadgeVisualState.values()) {
                assertEquals(0, HudTokens.badgeSizeDp(ff, st, modern = false))
            }
        }
        // Corner badges ON keep per-form-factor spec sizes.
        assertEquals(40, HudTokens.badgeSizeDp(HudTokens.FormFactor.PHONE, HudTokens.BadgeVisualState.IDLE, modern = true))
        assertEquals(54, HudTokens.badgeSizeDp(HudTokens.FormFactor.PHONE, HudTokens.BadgeVisualState.BSM, modern = true))
        assertEquals(72, HudTokens.badgeSizeDp(HudTokens.FormFactor.CAR_FULL, HudTokens.BadgeVisualState.BSM, modern = true))
        assertEquals(56, HudTokens.badgeSizeDp(HudTokens.FormFactor.CAR_COMPACT, HudTokens.BadgeVisualState.BSM, modern = true))

        // Search bar height/radius & quick chips: OFF=50/25/18/34 vs ON=48/24/17/48.
        assertEquals(50, HudTokens.searchBarHeightDp(modern = false))
        assertEquals(25, HudTokens.searchBarRadiusDp(modern = false))
        assertEquals(48, HudTokens.searchBarHeightDp(modern = true))
        assertEquals(24, HudTokens.searchBarRadiusDp(modern = true))
        assertEquals(18, HudTokens.quickChipRadiusDp(modern = false))
        assertEquals(34, HudTokens.quickChipTouchHeightDp(modern = false))
        assertEquals(17, HudTokens.quickChipRadiusDp(modern = true))
        assertEquals(48, HudTokens.quickChipTouchHeightDp(modern = true))

        // Phone side margin: OFF always 12dp vs ON 16dp on >= 412dp widths.
        assertEquals(12, HudTokens.phoneSideMarginDp(412, modern = false))
        assertEquals(16, HudTokens.phoneSideMarginDp(412, modern = true))

        // Dock height/radius, rail buttons, speed limit sign, speed box, trip info bar.
        assertEquals(34, HudTokens.dockHeightDp(modern = false))
        assertEquals(20, HudTokens.dockRadiusDp(modern = false))
        assertEquals(48, HudTokens.dockHeightDp(modern = true))
        assertEquals(17, HudTokens.dockRadiusDp(modern = true))

        assertEquals(60, HudTokens.railButtonSizeDp(modern = false))
        assertEquals(42, HudTokens.railButtonDefaultMeasureDp(modern = false))
        assertEquals(48, HudTokens.railButtonSizeDp(modern = true))
        assertEquals(48, HudTokens.railButtonDefaultMeasureDp(modern = true))

        assertEquals(60, HudTokens.speedLimitSignWidthDp(modern = false))
        assertEquals(104, HudTokens.speedLimitSignHeightDp(modern = false))
        assertEquals(44, HudTokens.speedLimitDefaultMeasureWidthDp(modern = false))
        assertEquals(78, HudTokens.speedLimitDefaultMeasureHeightDp(modern = false))
        assertEquals(48, HudTokens.speedLimitSignWidthDp(modern = true))
        assertEquals(96, HudTokens.speedLimitSignHeightDp(modern = true))

        assertEquals(60, HudTokens.speedBoxWidthDp(HudTokens.FormFactor.PHONE, modern = false))
        assertEquals(60, HudTokens.speedBoxHeightDp(HudTokens.FormFactor.PHONE, modern = false))
        assertEquals(64, HudTokens.speedBoxWidthDp(HudTokens.FormFactor.PHONE, modern = true))
        assertEquals(48, HudTokens.speedBoxHeightDp(HudTokens.FormFactor.PHONE, modern = true))

        assertEquals(28, HudTokens.tripInfoRadiusDp(modern = false))
        assertEquals(42, HudTokens.tripInfoButtonSizeDp(modern = false))
        assertEquals(20, HudTokens.tripInfoRadiusDp(modern = true))
        assertEquals(48, HudTokens.tripInfoButtonSizeDp(modern = true))
    }

    @Test fun offModeRestoresLegacyCarSpeedBoxAndPlacementVsModernOn() {
        // Legacy (129) car HUD: 46x58 sign + 8 spacing + 58x56 speed box -> 112x102 in both full & compact.
        for (ff in listOf(HudTokens.FormFactor.CAR_FULL, HudTokens.FormFactor.CAR_COMPACT)) {
            val legacy = HudTokens.specFor(ff, modern = false)
            assertEquals(46, legacy.speedLimitWidthDp)
            assertEquals(58, legacy.speedLimitHeightDp)
            assertEquals(6, legacy.speedLimitRadiusDp)
            assertEquals(58, HudTokens.speedBoxWidthDp(ff, modern = false))
            assertEquals(56, HudTokens.speedBoxHeightDp(ff, modern = false))
            assertEquals(26, legacy.offsetBadgeHeightDp)
            assertEquals(8, legacy.speedClusterSpacingDp)
            assertEquals(2, legacy.offsetBadgeGapDp)
        }
        assertEquals(112f, SpeedHudPlacement.clusterWidth(compact = false, modern = false), 0.01f)
        assertEquals(112f, SpeedHudPlacement.clusterWidth(compact = true, modern = false), 0.01f)
        assertEquals(102f, SpeedHudPlacement.clusterHeight(compact = false, modern = false), 0.01f)
        assertEquals(102f, SpeedHudPlacement.clusterHeight(compact = true, modern = false), 0.01f)

        val area = CarVisibleArea(0f, 0f, 1280f, 720f, reported = true)
        val offFull = SpeedHudPlacement.anchor(area, compact = false, modern = false)
        val onFull = SpeedHudPlacement.anchor(area, compact = false, modern = true)
        val offCompact = SpeedHudPlacement.anchor(area, compact = true, modern = false)
        val onCompact = SpeedHudPlacement.anchor(area, compact = true, modern = true)
        assertEquals(1280f - CarControlRail.EDGE - 112f, offFull.startX, 0.01f)
        assertEquals(1280f - CarControlRail.EDGE - 162f, onFull.startX, 0.01f)
        assertEquals(1280f - CarControlRail.EDGE - 112f, offCompact.startX, 0.01f)
        assertEquals(1280f - CarControlRail.EDGE - 138f, onCompact.startX, 0.01f)
    }

    @Test fun drivingLabelOnlyReachableThroughBogalaConnectGate() {
        val localDecision = WatcherSpeedLimit.Decision(
            WatcherSpeedLimit.Endpoint.COMMA_8080, "local mode", applySpeedLimit = true
        )
        val (allowedOff, reasonOff) = WatcherSpeedLimit.drivingGate(
            bogalaConnectOn = false, decision = localDecision
        )
        assertFalse(allowedOff)
        assertTrue(reasonOff.contains("off", ignoreCase = true))

        val (allowedOn, _) = WatcherSpeedLimit.drivingGate(
            bogalaConnectOn = true, decision = localDecision
        )
        assertTrue(allowedOn)

        // Corner badge state is also gated null when Param Connect (beta) is OFF.
        assertNull(BlinkerBsm.from(driving(indL = true, bsmR = true), bogalaConnectOn = false, now))
    }

    @Test fun carSpeedCardBorderMatchesDayAndNightAcrossLegacyAndModern() {
        // Legacy day mode must use light border (#DADCE0), not dark (#3C4043).
        assertEquals(
            HudTokens.LEGACY_BORDER_LIGHT,
            HudTokens.borderPrimary(isNight = false, modern = false)
        )
        assertEquals(
            HudTokens.LEGACY_BORDER_DARK,
            HudTokens.borderPrimary(isNight = true, modern = false)
        )
        assertEquals(
            HudTokens.BORDER_PRIMARY,
            HudTokens.borderPrimary(isNight = false, modern = true)
        )
        assertEquals(
            HudTokens.BORDER_PRIMARY,
            HudTokens.borderPrimary(isNight = true, modern = true)
        )
    }

    @Test fun legacyChipIconAndSpeedCardRadiusHelpersMatchTokens() {
        assertEquals(HudTokens.LEGACY_SURFACE_CHIP_DARK, HudTokens.legacyChipSurface(isNight = true))
        assertEquals(HudTokens.LEGACY_SURFACE_CHIP_LIGHT, HudTokens.legacyChipSurface(isNight = false))
        assertEquals(HudTokens.LEGACY_TEXT_PRIMARY_DARK_SOFT, HudTokens.legacyIconColor(isNight = true))
        assertEquals(HudTokens.LEGACY_ICON_LIGHT, HudTokens.legacyIconColor(isNight = false))
        assertEquals(HudTokens.SPEED_PILL_RADIUS_DP, HudTokens.speedCardRadiusDp(modern = true))
        assertEquals(HudTokens.LEGACY_SPEED_CARD_RADIUS_DP, HudTokens.speedCardRadiusDp(modern = false))
    }

    @Test fun activeSearchResultsRerenderGateRecolorsVisibleRowsWithoutStaleSpinnerLeak() {
        // Visible active results when idle -> must re-render on theme/mode toggle.
        assertTrue(
            HudTokens.shouldRerenderActiveSearchResults(
                resultsVisible = true,
                hasQueryText = true,
                hasCachedResults = true,
                searchLoading = false,
                renderedRowCount = 3
            )
        )
        // Interim rows already visible while network search is still in flight -> re-render them.
        assertTrue(
            HudTokens.shouldRerenderActiveSearchResults(
                resultsVisible = true,
                hasQueryText = true,
                hasCachedResults = true,
                searchLoading = true,
                renderedRowCount = 2
            )
        )
        // Spinner-only loading state (no rows rendered yet) -> do NOT re-render stale previous results.
        assertFalse(
            HudTokens.shouldRerenderActiveSearchResults(
                resultsVisible = true,
                hasQueryText = true,
                hasCachedResults = true,
                searchLoading = true,
                renderedRowCount = 0
            )
        )
        // Hidden card, empty query, or no cached results -> skip active-results re-render.
        assertFalse(
            HudTokens.shouldRerenderActiveSearchResults(
                resultsVisible = false,
                hasQueryText = true,
                hasCachedResults = true,
                searchLoading = false,
                renderedRowCount = 3
            )
        )
        assertFalse(
            HudTokens.shouldRerenderActiveSearchResults(
                resultsVisible = true,
                hasQueryText = false,
                hasCachedResults = true,
                searchLoading = false,
                renderedRowCount = 3
            )
        )
        assertFalse(
            HudTokens.shouldRerenderActiveSearchResults(
                resultsVisible = true,
                hasQueryText = true,
                hasCachedResults = false,
                searchLoading = false,
                renderedRowCount = 0
            )
        )
    }

    @Test fun modeFlipChangesDefaultMeasuredDimensionsRequiringRelayout() {
        assertTrue(
            HudTokens.speedLimitDefaultMeasureWidthDp(modern = true) !=
                HudTokens.speedLimitDefaultMeasureWidthDp(modern = false)
        )
        assertTrue(
            HudTokens.speedLimitDefaultMeasureHeightDp(modern = true) !=
                HudTokens.speedLimitDefaultMeasureHeightDp(modern = false)
        )
        assertTrue(
            HudTokens.railButtonDefaultMeasureDp(modern = true) !=
                HudTokens.railButtonDefaultMeasureDp(modern = false)
        )
    }
}
