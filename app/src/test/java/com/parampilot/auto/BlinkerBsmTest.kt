package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Blinker/BSM shared state (Paramesh, 2026-12-26): Bogala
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
        assertTrue(BlinkerBsm.blinkLit(0L))
        assertTrue(BlinkerBsm.blinkLit(599L))
        assertTrue(!BlinkerBsm.blinkLit(600L))
        assertTrue(!BlinkerBsm.blinkLit(999L))
        assertTrue(BlinkerBsm.blinkLit(1_000L))
        assertTrue(BlinkerBsm.blinkLit(-1L) ==
            BlinkerBsm.blinkLit(999L))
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
        assertEquals(600L, BlinkerBsm.nextPhaseDelayMs(0L))
        assertEquals(1L, BlinkerBsm.nextPhaseDelayMs(599L))
        assertEquals(400L, BlinkerBsm.nextPhaseDelayMs(600L))
        assertEquals(1L, BlinkerBsm.nextPhaseDelayMs(999L))
        assertEquals(600L, BlinkerBsm.nextPhaseDelayMs(1_000L))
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
        val narrow = CarVisibleArea(
            0f, 0f, 500f, 720f, reported = true
        )
        assertNull(CarControlRail.blinkerBsmCornerRects(narrow))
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
}
