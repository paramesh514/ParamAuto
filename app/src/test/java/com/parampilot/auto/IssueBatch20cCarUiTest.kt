package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 20c car UI: every car-display control and status pill lives in
 * the left rail column (status/Bluetooth pill, GPS pill, zoom +/-,
 * re-centre, compass/north); only the speed-limit sign + current
 * speed sit on the right. Maneuver/ETA placement is untouched.
 */
class IssueBatch20cCarUiTest {

    private fun reported(left: Float, top: Float, right: Float, bottom: Float) =
        CarVisibleArea(left, top, right, bottom, reported = true)

    private val areas = listOf(
        CarVisibleArea.effective(null, 800f, 480f),          // unreported full surface
        reported(0f, 0f, 800f, 480f),                        // reported full surface
        reported(0f, 60f, 560f, 420f),                       // split-screen visible area
        reported(120f, 40f, 920f, 520f),                     // offset visible area
        reported(0f, 0f, 800f, 240f),                        // short area: column scales
        reported(0f, 0f, 800f, 180f)                         // shortest trusted area
    )

    @Test fun railColumnOrderAndAlignment() {
        for (area in areas) {
            val pills = CarControlRail.pillRects(area)
            val buttons = CarControlRail.rects(area)
            assertEquals(
                listOf(CarRailPill.STATUS, CarRailPill.GPS), pills.map { it.pill }
            )
            assertEquals(
                listOf(
                    CarRailButton.ZOOM_IN, CarRailButton.ZOOM_OUT,
                    CarRailButton.RECENTER, CarRailButton.COMPASS
                ),
                buttons.map { it.button }
            )
            // One column: same left edge, same width, stacked in
            // order with no overlap, entirely inside the visible
            // area and left of the reserved boundary cards start at.
            val slots = pills.map { Triple(it.left, it.top, it.bottom) } +
                buttons.map { Triple(it.left, it.top, it.bottom) }
            val lefts = pills.map { it.left } + buttons.map { it.left }
            val rights = pills.map { it.right } + buttons.map { it.right }
            assertTrue(lefts.all { it == area.left + CarControlRail.EDGE })
            assertTrue(rights.all { it == rights.first() })
            assertTrue(rights.all { it <= area.left + CarControlRail.RESERVED })
            for (i in 1 until slots.size) {
                assertTrue(
                    "slot $i overlaps previous in $area",
                    slots[i].second >= slots[i - 1].third
                )
            }
            assertTrue(slots.first().second >= area.top)
            assertTrue(slots.last().third <= area.bottom)
        }
    }

    @Test fun railScalesDownOnShortAreas() {
        val tall = CarControlRail.rects(reported(0f, 0f, 800f, 480f)).first()
        assertEquals(CarControlRail.BUTTON, tall.right - tall.left, 0.01f)
        val short = CarControlRail.rects(reported(0f, 0f, 800f, 240f)).first()
        assertTrue(short.right - short.left < CarControlRail.BUTTON)
        assertTrue(short.bottom - short.top < CarControlRail.BUTTON)
    }

    @Test fun unreportedColumnClearsHostButtonBand() {
        // Before the host reports a visible area, the legacy top
        // band (cardTop) keeps the column clear of host buttons.
        val area = CarVisibleArea.effective(null, 800f, 480f)
        val top = CarControlRail.pillRects(area).first().top
        assertTrue(top >= area.cardTop)
    }

    @Test fun hitTestingMatchesRailRects() {
        val area = reported(0f, 0f, 800f, 480f)
        for (rect in CarControlRail.rects(area)) {
            assertTrue(rect.contains((rect.left + rect.right) / 2f, (rect.top + rect.bottom) / 2f))
        }
        for (rect in CarControlRail.pillRects(area)) {
            assertTrue(rect.contains((rect.left + rect.right) / 2f, (rect.top + rect.bottom) / 2f))
        }
        // The old bottom-centre re-centre zone and the right edge
        // (speed cluster) hit no rail control.
        val centreBottom = 400f to 440f
        val rightEdge = 760f to 240f
        for ((x, y) in listOf(centreBottom, rightEdge)) {
            assertFalse(CarControlRail.rects(area).any { it.contains(x, y) })
            assertFalse(CarControlRail.pillRects(area).any { it.contains(x, y) })
        }
    }

    @Test fun onlySpeedClusterOnRight() {
        for (area in areas) {
            for (nav in listOf(false, true)) {
                val anchor = SpeedHudPlacement.anchor(
                    area.right, area.bottom, nav, area
                )
                // Right-anchored, clear of the rail column.
                assertEquals(
                    area.right - SpeedHudPlacement.EDGE,
                    anchor.startX + SpeedHudPlacement.CLUSTER_W, 0.01f
                )
                assertTrue(anchor.startX >= area.left + CarControlRail.RESERVED)
            }
        }
    }

    @Test fun transientStatusPillsLeftUnderManeuverCard() {
        for (area in areas) {
            assertEquals(
                area.left + CarControlRail.RESERVED,
                StatusPillPlacement.transientLeft(area), 0.01f
            )
            val maneuverTop = if (area.reported) area.top + 12f else 22f
            for (hasLanes in listOf(false, true)) {
                val cardH = StatusPillPlacement.maneuverCardHeight(hasLanes)
                val slot0 = StatusPillPlacement.transientTop(area, cardH, slot = 0)
                val slot1 = StatusPillPlacement.transientTop(area, cardH, slot = 1)
                // Below the maneuver card, slots stacked, no overlap.
                assertTrue(slot0 >= maneuverTop + cardH)
                assertTrue(slot1 >= slot0 + StatusPillPlacement.PILL_H)
            }
        }
    }
}
