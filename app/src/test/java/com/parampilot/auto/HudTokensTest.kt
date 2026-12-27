package com.parampilot.auto

import org.junit.Assert.assertEquals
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
        // Bogala OFF -> 0 on every surface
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
        assertEquals(118f, SpeedHudPlacement.CLUSTER_H, 0.01f)
        assertEquals(102f, SpeedHudPlacement.CLUSTER_H_COMPACT, 0.01f)
        assertEquals(162f, SpeedHudPlacement.clusterWidth(compact = false), 0.01f)
        assertEquals(138f, SpeedHudPlacement.clusterWidth(compact = true), 0.01f)
        assertEquals(118f, SpeedHudPlacement.clusterHeight(compact = false), 0.01f)
        assertEquals(102f, SpeedHudPlacement.clusterHeight(compact = true), 0.01f)
    }
}
