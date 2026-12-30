package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Blinker/BSM shared state (Paramesh, 2026-12-26): Param Connect (beta)
 * Connect gate, freshness, honest unknown per side.
 */
class BlinkerBsmTest {

    private val now = 1_800_000_000_000L

    private fun driving(
        indL: Boolean? = false, indR: Boolean? = false,
        bsmL: Boolean? = false, bsmR: Boolean? = false,
        atMs: Long? = now - 1_000L
    ) = WatcherSpeedLimit.DrivingState(
        indicatorLeft = indL, indicatorRight = indR,
        blindspotLeft = bsmL, blindspotRight = bsmR,
        accelerationMps2 = null, decelerationMps2 = null,
        leadPresent = null, leadSpeedMps = null, atMs = atMs
    )

    @Test fun toggleOffHidesEvenWhenFresh() {
        assertNull(
            BlinkerBsm.from(
                driving(indL = true), bogalaConnectOn = false, now
            )
        )
    }

    @Test fun staleOrMissingHides() {
        assertNull(BlinkerBsm.from(null, true, now))
        assertNull(
            BlinkerBsm.from(
                driving(atMs = now - 60_000L), true, now
            )
        )
        assertNull(
            BlinkerBsm.from(driving(atMs = null), true, now)
        )
    }

    @Test fun onOffUnknownPerSide() {
        val s = BlinkerBsm.from(
            driving(
                indL = true, indR = false,
                bsmL = null, bsmR = true
            ), true, now
        )!!
        assertEquals(BlinkerBsm.Side.ON, s.blinkerLeft)
        assertEquals(BlinkerBsm.Side.OFF, s.blinkerRight)
        assertEquals(BlinkerBsm.Side.UNKNOWN, s.bsmLeft)
        assertEquals(BlinkerBsm.Side.ON, s.bsmRight)
    }

    @Test fun hazardBothBlinkersOn() {
        val s = BlinkerBsm.from(
            driving(indL = true, indR = true), true, now
        )!!
        assertEquals(BlinkerBsm.Side.ON, s.blinkerLeft)
        assertEquals(BlinkerBsm.Side.ON, s.blinkerRight)
    }

    @Test fun allOffShowsRowNothingOn() {
        val s = BlinkerBsm.from(driving(), true, now)!!
        assertEquals(BlinkerBsm.Side.OFF, s.bsmLeft)
        assertEquals(BlinkerBsm.Side.OFF, s.blinkerRight)
    }

    @Test fun allUnknownHides() {
        assertNull(
            BlinkerBsm.from(
                driving(
                    indL = null, indR = null,
                    bsmL = null, bsmR = null
                ), true, now
            )
        )
    }

    @Test fun singleKnownFieldStillShows() {
        val s = BlinkerBsm.from(
            driving(
                indL = null, indR = null,
                bsmL = null, bsmR = true
            ), true, now
        )!!
        assertEquals(BlinkerBsm.Side.ON, s.bsmRight)
        assertEquals(BlinkerBsm.Side.UNKNOWN, s.blinkerLeft)
    }

    @Test fun freshnessBoundary() {
        val at = now - WatcherSpeedLimit.DRIVING_FRESH_MS
        assertNull(
            BlinkerBsm.from(driving(atMs = at), true, now)
        )
        assertTrue(
            BlinkerBsm.from(
                driving(atMs = at + 1L), true, now
            ) != null
        )
    }

    @Test fun bsmOnDominatesCornerBadge() {
        // Blind spot is priority (Paramesh correction): BSM
        // on wins the badge even with the signal also on.
        assertEquals(
            BlinkerBsm.CornerFocus.BSM,
            BlinkerBsm.cornerFocus(BlinkerBsm.Side.ON)
        )
        assertEquals(
            BlinkerBsm.CornerFocus.SIGNAL,
            BlinkerBsm.cornerFocus(BlinkerBsm.Side.OFF)
        )
        assertEquals(
            BlinkerBsm.CornerFocus.SIGNAL,
            BlinkerBsm.cornerFocus(BlinkerBsm.Side.UNKNOWN)
        )
    }

    @Test fun cornerTopBelowSearchAndBanner() {
        // Below whichever ends lower; default when neither.
        assertEquals(216, BlinkerBsm.cornerTopPx(134, 208, 52, 8))
        assertEquals(142, BlinkerBsm.cornerTopPx(134, 0, 52, 8))
        assertEquals(140, BlinkerBsm.cornerTopPx(0, 132, 52, 8))
        assertEquals(52, BlinkerBsm.cornerTopPx(0, 0, 52, 8))
    }

    @Test fun carCornersRightOfTbtAndTopRight() {
        val area = CarVisibleArea(
            0f, 0f, 1280f, 720f, reported = true
        )
        val corners = CarControlRail
            .blinkerBsmCornerRects(area)!!
        // Left badge just right of the TBT card (~36% /
        // 440px cap), top band; right badge top-right.
        assertTrue(corners.left.left >= 440f)
        assertTrue(corners.left.left < 560f)
        assertEquals(1280f - 12f, corners.right.right, 0.01f)
        assertEquals(corners.left.top, corners.right.top, 0.01f)
        assertTrue(corners.left.top <= 24f)
        assertTrue(corners.left.right < corners.right.left)
        assertEquals(
            corners.left.width, corners.left.height, 0.01f
        )
        // Clear of bottom-right speed HUD / ETA band.
        assertTrue(corners.right.bottom < 720f * 0.5f)
    }

    @Test fun carCornersNullWhenTooNarrow() {
        // Height too small for a readable badge (d < 44).
        val tiny = CarVisibleArea(
            0f, 0f, 800f, 240f, reported = true
        )
        assertNull(
            CarControlRail.blinkerBsmCornerRects(tiny)
        )
    }

    @Test fun blinkPhaseLitThenDarkSharedBothSides() {
        // Signal cadence: 500ms ON / 500ms OFF (1 Hz).
        assertTrue(BlinkerBsm.blinkLit(0L))
        assertTrue(BlinkerBsm.blinkLit(499L))
        assertTrue(!BlinkerBsm.blinkLit(500L))
        assertTrue(!BlinkerBsm.blinkLit(999L))
        assertTrue(BlinkerBsm.blinkLit(1_000L))
        assertTrue(BlinkerBsm.blinkLit(-1L) ==
            BlinkerBsm.blinkLit(999L))
    }

    @Test fun bsmUrgentBlinkCadence300On200Off() {
        assertTrue(BlinkerBsm.blinkLit(0L, BlinkerBsm.CornerFocus.BSM))
        assertTrue(BlinkerBsm.blinkLit(299L, BlinkerBsm.CornerFocus.BSM))
        assertTrue(!BlinkerBsm.blinkLit(300L, BlinkerBsm.CornerFocus.BSM))
        assertTrue(!BlinkerBsm.blinkLit(499L, BlinkerBsm.CornerFocus.BSM))
        assertTrue(BlinkerBsm.blinkLit(500L, BlinkerBsm.CornerFocus.BSM))
    }

    @Test fun sideBlinkingOnlyWhenOn() {
        val both = BlinkerBsm.from(
            driving(indL = true, bsmL = true), true, now
        )!!
        // Both on same side: BSM focus, still blinking.
        assertEquals(
            BlinkerBsm.CornerFocus.BSM,
            BlinkerBsm.cornerFocus(both.bsmLeft)
        )
        assertTrue(BlinkerBsm.sideBlinking(both, left = true))
        assertTrue(!BlinkerBsm.sideBlinking(both, left = false))
        val unknown = BlinkerBsm.from(
            driving(
                indL = null, indR = null,
                bsmL = null, bsmR = true
            ), true, now
        )!!
        assertTrue(!BlinkerBsm.sideBlinking(unknown, left = true))
        assertTrue(BlinkerBsm.sideBlinking(unknown, left = false))
    }

    @Test fun nextPhaseDelayAlignsToEdges() {
        // Signal cadence: 500ms ON / 500ms OFF.
        assertEquals(500L, BlinkerBsm.nextPhaseDelayMs(0L))
        assertEquals(1L, BlinkerBsm.nextPhaseDelayMs(499L))
        assertEquals(500L, BlinkerBsm.nextPhaseDelayMs(500L))
        assertEquals(1L, BlinkerBsm.nextPhaseDelayMs(999L))
        assertEquals(500L, BlinkerBsm.nextPhaseDelayMs(1_000L))

        // BSM cadence: 300ms ON / 200ms OFF.
        assertEquals(300L, BlinkerBsm.nextPhaseDelayMs(0L, BlinkerBsm.CornerFocus.BSM))
        assertEquals(1L, BlinkerBsm.nextPhaseDelayMs(299L, BlinkerBsm.CornerFocus.BSM))
        assertEquals(200L, BlinkerBsm.nextPhaseDelayMs(300L, BlinkerBsm.CornerFocus.BSM))
        assertEquals(1L, BlinkerBsm.nextPhaseDelayMs(499L, BlinkerBsm.CornerFocus.BSM))
        assertEquals(300L, BlinkerBsm.nextPhaseDelayMs(500L, BlinkerBsm.CornerFocus.BSM))

        // Per-side state uses BSM cadence when BSM is on, signal cadence otherwise.
        val mixed = BlinkerBsm.from(
            driving(indL = true, bsmL = false, indR = true, bsmR = true),
            true, now
        )!!
        assertEquals(500L, BlinkerBsm.nextPhaseDelayMs(0L, mixed, left = true))
        assertEquals(300L, BlinkerBsm.nextPhaseDelayMs(0L, mixed, left = false))
    }

    @Test fun bsmHaloInvalidationAnimatesDuringLitPhaseAndSleepsWhenDark() {
        val mixed = BlinkerBsm.from(
            driving(indL = true, bsmL = false, indR = true, bsmR = true),
            true, now
        )!!
        // BSM lit phase: ticks at ~30 fps (33ms) and clamps to the 300ms lit->dark edge.
        assertEquals(
            BlinkerBsm.BSM_HALO_FRAME_MS,
            BlinkerBsm.nextInvalidationDelayMs(0L, mixed, left = false)
        )
        assertEquals(
            BlinkerBsm.BSM_HALO_FRAME_MS,
            BlinkerBsm.nextInvalidationDelayMs(33L, mixed, left = false)
        )
        assertEquals(
            BlinkerBsm.BSM_HALO_FRAME_MS,
            BlinkerBsm.nextInvalidationDelayMs(150L, mixed, left = false)
        )
        assertEquals(20L, BlinkerBsm.nextInvalidationDelayMs(280L, mixed, left = false))
        assertEquals(1L, BlinkerBsm.nextInvalidationDelayMs(299L, mixed, left = false))

        // Halo progress advances smoothly across lit frames and resets in dark phase.
        assertEquals(0f, BlinkerBsm.bsmHaloProgress(0L), 0.001f)
        assertTrue(BlinkerBsm.bsmHaloProgress(33L) > 0.1f)
        assertEquals(0.5f, BlinkerBsm.bsmHaloProgress(150L), 0.001f)
        assertEquals(0f, BlinkerBsm.bsmHaloProgress(300L), 0.001f)

        // BSM dark phase sleeps until the next lit edge, then resumes frame ticks.
        assertEquals(200L, BlinkerBsm.nextInvalidationDelayMs(300L, mixed, left = false))
        assertEquals(1L, BlinkerBsm.nextInvalidationDelayMs(499L, mixed, left = false))
        assertEquals(
            BlinkerBsm.BSM_HALO_FRAME_MS,
            BlinkerBsm.nextInvalidationDelayMs(500L, mixed, left = false)
        )

        // Signal-only side keeps coarse phase-edge ticks (no wasted mid-phase frames).
        assertEquals(500L, BlinkerBsm.nextInvalidationDelayMs(0L, mixed, left = true))
        assertEquals(350L, BlinkerBsm.nextInvalidationDelayMs(150L, mixed, left = true))
        assertEquals(500L, BlinkerBsm.nextInvalidationDelayMs(500L, mixed, left = true))
    }

    @Test fun describeSideOnlyThatSide() {
        val s = BlinkerBsm.from(
            driving(indL = true, bsmR = true), true, now
        )!!
        val left = BlinkerBsm.describeSide(s, left = true)
        assertTrue(left, left.contains("Left blinker on"))
        assertTrue(left, !left.contains("Right"))
        val right = BlinkerBsm.describeSide(s, left = false)
        assertTrue(right, right.contains("Right blind spot on"))
    }

    @Test fun carCornersHostInsetAndUnreported() {
        val inset = CarVisibleArea(
            460f, 0f, 1280f, 720f, reported = true,
            hostCardInset = true
        )
        val c1 = CarControlRail.blinkerBsmCornerRects(inset)!!
        assertTrue(c1.left.left >= 460f)
        val unreported = CarVisibleArea(
            0f, 0f, 1280f, 720f, reported = false
        )
        val c2 = CarControlRail
            .blinkerBsmCornerRects(unreported)!!
        // Below the 120px host action strip.
        assertTrue(c2.left.top >= 120f)
        assertTrue(c2.right.top >= 120f)
    }

    @Test fun carCorners800ClearOfTbtAndIdleCard() {
        val area = CarVisibleArea(
            0f, 0f, 800f, 480f, reported = true
        )
        val corners = CarControlRail
            .blinkerBsmCornerRects(area)!!
        assertTrue(corners.left.left >= 392f)
        assertTrue(corners.left.right < corners.right.left)
        assertEquals(800f - 12f, corners.right.right, 0.01f)
    }

    @Test fun compactBadgesSeparatedMiddleSpace() {
        // Compact panel (split screen, left half).
        val panel = CarVisibleArea(
            0f, 0f, 640f, 720f, reported = true
        )
        val corners = CarControlRail
            .blinkerBsmCompactRects(panel)!!
        // Left badge in left half, right badge in right
        // half of the panel — never both same side.
        assertTrue(corners.left.right < 320f)
        assertTrue(corners.right.left > 320f)
        assertEquals(corners.left.top, corners.right.top, 0.01f)
        // Middle band: below banner zone, above ETA reserve.
        assertTrue(corners.left.top > 720f * 0.30f)
        assertTrue(corners.left.bottom < 720f * 0.75f)
    }

    @Test fun compactBadgesNullWhenPanelTiny() {
        val tiny = CarVisibleArea(
            0f, 0f, 320f, 240f, reported = true
        )
        assertNull(
            CarControlRail.blinkerBsmCompactRects(tiny)
        )
    }

    @Test fun anyBlinkingNullAndOff() {
        assertTrue(!BlinkerBsm.anyBlinking(null))
        val off = BlinkerBsm.from(driving(), true, now)!!
        assertTrue(!BlinkerBsm.anyBlinking(off))
        val on = BlinkerBsm.from(
            driving(bsmR = true), true, now)!!
        assertTrue(BlinkerBsm.anyBlinking(on))
    }

    @Test fun carCornersNarrowWidthNull() {
        // Truly too narrow for two 72px badges past the half-width card reserve.
        val narrow = CarVisibleArea(
            0f, 0f, 340f, 720f, reported = true
        )
        assertNull(CarControlRail.blinkerBsmCornerRects(narrow))
    }

    @Test fun narrowAaFullAndCompactRectsFitCleanly() {
        for (w in listOf(480f, 400f)) {
            val area = CarVisibleArea(
                0f, 0f, w, 480f, reported = true, hostCardInset = false
            )
            val full = CarControlRail.blinkerBsmCornerRects(area)
            assertTrue("full ${w.toInt()}x480 non-null", full != null)
            assertTrue(full!!.left.left >= w / 2f)
            assertTrue(full.left.right + 16f <= full.right.left)
            assertEquals(w - CarControlRail.EDGE, full.right.right, 0.01f)
            assertEquals(HudTokens.CAR_FULL.badgeSlotDp.toFloat(), full.left.width, 0.01f)
            assertEquals(full.left.width, full.left.height, 0.01f)

            val compact = CarControlRail.blinkerBsmCompactRects(area)
            assertTrue("compact ${w.toInt()}x480 non-null", compact != null)
            assertTrue(compact!!.left.left >= area.left)
            assertTrue(compact.left.right < w / 2f)
            assertTrue(compact.right.left > w / 2f)
            assertTrue(compact.right.right <= area.right)
            assertEquals(HudTokens.CAR_COMPACT.badgeSlotDp.toFloat(), compact.left.width, 0.01f)
            assertEquals(compact.left.width, compact.left.height, 0.01f)
        }
        // Compact panel too narrow for readable badges (d < 40) returns null.
        assertNull(
            CarControlRail.blinkerBsmCompactRects(
                CarVisibleArea(0f, 0f, 240f, 480f, reported = true)
            )
        )
    }

    @Test fun compactUnreportedClampsBelowCardTop() {
        val panel = CarVisibleArea(
            0f, 0f, 640f, 360f, reported = false
        )
        val corners = CarControlRail
            .blinkerBsmCompactRects(panel)
        if (corners != null) {
            assertTrue(corners.left.top >= panel.cardTop)
        }
    }

    @Test fun carCornersCommonAaSizesNonNull() {
        val sizes = listOf(
            Triple(800f, 480f, 360f),
            Triple(1024f, 600f, 420f),
            Triple(1280f, 720f, 460f)
        )
        for ((w, h, insetLeft) in sizes) {
            val full = CarVisibleArea(0f, 0f, w, h, reported = true)
            val cFull = CarControlRail.blinkerBsmCornerRects(full)
            assertTrue("full ${w.toInt()}x${h.toInt()} non-null", cFull != null)
            assertTrue(cFull!!.left.right < cFull.right.left)
            assertEquals(w - CarControlRail.EDGE, cFull.right.right, 0.01f)
            assertEquals(cFull.left.top, cFull.right.top, 0.01f)
            assertEquals(cFull.left.width, cFull.left.height, 0.01f)

            val hostInset = CarVisibleArea(
                insetLeft, 0f, w, h, reported = true,
                hostCardInset = true
            )
            val cInset = CarControlRail.blinkerBsmCornerRects(hostInset)
            assertTrue("inset ${w.toInt()}x${h.toInt()} non-null", cInset != null)
            assertTrue(cInset!!.left.left >= insetLeft)
            assertTrue(cInset.left.right < cInset.right.left)
            assertEquals(w - CarControlRail.EDGE, cInset.right.right, 0.01f)

            val unreportedHud = CarCompactMode.hudArea(
                CarVisibleArea(0f, 0f, w, h, reported = false),
                w, h, compact = false
            )
            val cUnrep = CarControlRail.blinkerBsmCornerRects(unreportedHud)
            assertTrue(
                "unreported ${w.toInt()}x${h.toInt()} non-null",
                cUnrep != null
            )
            assertTrue(cUnrep!!.left.top >= 120f)
            assertTrue(cUnrep.left.right < cUnrep.right.left)
        }

        // 800x480 with left dock + right trim (width 580, no hostCardInset):
        // idle-card half-width cap keeps leftX from colliding into rightX.
        val docked800 = CarVisibleArea(
            180f, 0f, 760f, 480f, reported = true,
            hostCardInset = false
        )
        val cDocked = CarControlRail.blinkerBsmCornerRects(docked800)
        assertTrue("docked 800x480 non-null", cDocked != null)
        assertTrue(cDocked!!.left.right < cDocked.right.left)
        assertEquals(760f - CarControlRail.EDGE, cDocked.right.right, 0.01f)
    }

    @Test fun idleOffStateContrastVisibleAndActiveUnchanged() {
        // Modest idle lift: clearly visible dim (~71% / alpha 180) without looking active.
        assertTrue(BlinkerBsmPainter.ALPHA_IDLE_GLYPH in 150..210)
        assertEquals(
            BlinkerBsmPainter.ALPHA_IDLE_GLYPH,
            HudTokens.alphaOf(HudTokens.IDLE_GLYPH_WHITE)
        )
        assertTrue(BlinkerBsmPainter.ALPHA_UNKNOWN in 90..150)
        // Active blink dark phase and active yellow/red tokens unchanged.
        assertTrue(BlinkerBsmPainter.ALPHA_BLINK_OFF in 35..80)
        assertEquals(0xFFFFC400.toInt(), BlinkerBsm.COLOR_BLINKER_ON)
        assertEquals(0xFFE53935.toInt(), BlinkerBsm.COLOR_BSM_ON)
        // Real rendered HudTokens surfaces & borders (and legacy aliases routed to them).
        assertEquals(0x75, HudTokens.alphaOf(HudTokens.SURFACE_ARMED_IDLE))
        assertEquals(0x2E, HudTokens.alphaOf(HudTokens.BORDER_ARMED_IDLE))
        assertEquals(0xEB, HudTokens.alphaOf(HudTokens.SURFACE_ALERT_RED))
        assertEquals(0xEB, HudTokens.alphaOf(HudTokens.SURFACE_ALERT_AMBER))
        assertEquals(HudTokens.SURFACE_ARMED_IDLE, BlinkerBsm.COLOR_BADGE_BG)
        assertEquals(HudTokens.BORDER_ARMED_IDLE, BlinkerBsm.COLOR_BADGE_BORDER)
        assertEquals(HudTokens.IDLE_GLYPH_WHITE, BlinkerBsm.COLOR_OFF)
    }
}
