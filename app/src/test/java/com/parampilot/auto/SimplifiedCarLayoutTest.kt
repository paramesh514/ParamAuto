package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Left-gap layout policy (Param, 2026-12-19 v109 photo). */
class SimplifiedCarLayoutTest {

    @Test fun hostCardsSmallerContent() {
        // Turn cue: one line, road only.
        assertEquals("W Thunderbird Rd",
            HostCardContent.cue("W Thunderbird Rd"))
        assertEquals("W Thunderbird Rd",
            HostCardContent.cue("W Thunderbird\nRd"))
        assertEquals("Route", HostCardContent.cue("  "))
        assertEquals("Route", HostCardContent.cue(null))
        assertEquals("Destination",
            HostCardContent.cue("", "Destination"))
        // No extra road line, no destination/Home ETA title.
        assertNull(HostCardContent.roadLine())
        assertNull(HostCardContent.tripText())
    }

    @Test fun labelsMatchDiagram() {
        assertEquals("Recenter",
            CarControlRail.label(CarRailButton.RECENTER))
        assertEquals("Mute", CarControlRail.label(CarRailButton.MUTE))
        assertEquals("More", CarControlRail.label(CarRailButton.MORE))
        assertEquals("Alt routes",
            CarControlRail.label(CarRailButton.ALTERNATE_ROUTES))
        assertEquals("Search",
            CarControlRail.label(CarRailButton.SEARCH))
        assertEquals("Pin", CarControlRail.label(CarRailButton.PIN))
        assertEquals("Zoom +",
            CarControlRail.label(CarRailButton.ZOOM_IN))
        assertEquals("Zoom −",
            CarControlRail.label(CarRailButton.ZOOM_OUT))
        assertEquals("North",
            CarControlRail.label(CarRailButton.COMPASS))
    }

    @Test fun everyExistingControlPreserved() {
        val visible = CarControlRail.PRIMARY_BUTTONS.toSet() +
            CarControlRail.MORE_BUTTONS_NAV.toSet() +
            CarControlRail.STATUS_BUTTONS.toSet()
        // All pre-simplification rail buttons still exist
        // somewhere: primary, More panel, or status pill.
        assertEquals(CarRailButton.values().toSet(), visible)
        // Repeat-tap controls keep the panel open; the rest
        // collapse it after acting.
        assertTrue(CarControlRail.keepsPanelOpen(CarRailButton.ZOOM_IN))
        assertTrue(CarControlRail.keepsPanelOpen(CarRailButton.ZOOM_OUT))
        assertTrue(CarControlRail.keepsPanelOpen(CarRailButton.COMPASS))
        assertFalse(CarControlRail.keepsPanelOpen(
            CarRailButton.ALTERNATE_ROUTES))
        // GPS/Net once only: status pill, never More panel.
        assertFalse(CarRailButton.SATELLITE in
            CarControlRail.MORE_BUTTONS_NAV)
        assertFalse(CarRailButton.GLOBE in
            CarControlRail.MORE_BUTTONS_NAV)
        assertTrue(CarRailButton.SATELLITE in
            CarControlRail.STATUS_BUTTONS)
        assertTrue(CarRailButton.GLOBE in
            CarControlRail.STATUS_BUTTONS)
    }

    @Test fun compactPreservesSkipStopAndSpeeds() {
        // Compact host strip: APP_ICON + End/Skip-stop action.
        assertEquals(
            listOf(CarHostAction.APP_ICON, CarHostAction.END),
            CarCompactMode.hostActions(compact = true, hasNav = true))
        // Speed cluster extreme bottom-right in compact too.
        val panel = CarVisibleArea(0f, 0f, 700f, 620f, true)
        assertEquals(700f - CarControlRail.EDGE,
            SpeedHudPlacement.anchor(panel, compact = true).startX +
                SpeedHudPlacement.CLUSTER_W, 0.01f)
        // Lanes only near maneuver (speed-based rule intact).
        assertTrue(ManeuverLogic.shouldShowLaneGuidance(100.0, 29.0))
        assertFalse(ManeuverLogic.shouldShowLaneGuidance(
            3.0 * Units.METERS_PER_MILE, 29.0))
    }

    @Test fun controlsInLeftGapNotMiddleOrRight() {
        assertEquals(CarControlRail.EDGE,
            CarControlRail.RESERVED, 0.01f)
        // v109 photo geometry: 800x480 surface, host cards
        // inset visible area to x~364, top~120, HUD bottom
        // ~400. Controls must sit LEFT of the inset, between
        // turn card bottom (~148) and ETA bar top (~296) —
        // not at the inset (middle, the v109 bug).
        val hud = CarCompactMode.hudArea(
            CarVisibleArea(364f, 120f, 800f, 400f, true),
            800f, 480f, compact = false)
        val gap = CarControlRail.gapRect(hud, minTop = 120f)
        assertTrue(gap.left <= CarControlRail.EDGE + 0.01f)
        assertTrue(gap.right <= 364f)
        assertTrue(gap.top >= 140f && gap.bottom <= 300f)
        val rects = CarControlRail.rects(
            hud, navigating = true, minTop = 120f)
        assertEquals(CarControlRail.PRIMARY_BUTTONS,
            rects.map { it.button })
        assertTrue(rects.all {
            it.left >= gap.left && it.right <= gap.right &&
                it.top >= gap.top && it.bottom <= gap.bottom })
        // Row, left-to-right, full-size buttons.
        assertTrue(rects[0].left < rects[1].left &&
            rects[1].left < rects[2].left)
        assertEquals(CarControlRail.BUTTON,
            rects[0].right - rects[0].left, 0.01f)
        val pill = CarControlRail.statusPillRect(hud, minTop = 120f)
        assertTrue(pill.left >= gap.left && pill.right <= gap.right &&
            pill.top >= gap.top && pill.bottom <= rects[0].top)
        // Status segments tile the pill: BT / Net / GPS once.
        val segs = CarControlRail.statusRects(hud, minTop = 120f)
        assertEquals(CarControlRail.STATUS_BUTTONS,
            segs.map { it.button })
        assertEquals(pill.left, segs.first().left, 0.01f)
        assertEquals(pill.right, segs.last().right, 0.01f)
        // Expanded More panel fills the same gap; More close
        // + preserved actions, no GPS/Net duplicates.
        val panel = CarControlRail.morePanelRect(
            hud, navigating = true, minTop = 120f)
        assertTrue(panel.left >= gap.left && panel.right <= gap.right &&
            panel.top >= gap.top && panel.bottom <= gap.bottom)
        val expanded = CarControlRail.rects(
            hud, navigating = true, minTop = 120f,
            moreExpanded = true)
        assertEquals(listOf(CarRailButton.MORE) +
            CarControlRail.MORE_BUTTONS_NAV,
            expanded.map { it.button })
        assertTrue(expanded.all {
            it.left >= panel.left && it.right <= panel.right &&
                it.top >= panel.top && it.bottom <= panel.bottom })
        assertTrue(expanded.none {
            it.button == CarRailButton.SATELLITE ||
                it.button == CarRailButton.GLOBE })
        // No overlapping rects expanded, idle or navigating
        // (idle More close must not cover Compass).
        for (nav in listOf(false, true)) {
            val rs = CarControlRail.rects(
                hud, navigating = nav, minTop = 120f,
                moreExpanded = true)
            for (i in rs.indices) for (j in i + 1 until rs.size) {
                val a = rs[i]; val b = rs[j]
                assertTrue(a.right <= b.left || b.right <= a.left ||
                    a.bottom <= b.top || b.bottom <= a.top)
            }
        }
        // Both warning ribbons fit inside the gap on 800x480.
        for (idx in 0..1) {
            val ribbon = CarControlRail.ribbonRect(hud, idx, 120f)
            assertTrue(ribbon.left >= gap.left &&
                ribbon.right <= gap.right &&
                ribbon.top >= gap.top &&
                ribbon.bottom <= gap.bottom + 0.01f)
        }
        // Status segments near 48dp touch height.
        assertTrue(segs.all { it.bottom - it.top >= 48f })
        // Speed cluster is the right-side exception.
        assertTrue(SpeedHudPlacement.anchor(hud).startX > 400f)
        // Fallback ETA pill: same place as host ETA bar,
        // bottom-left at the surface edge.
        val fallback = CarEtaPill.layout(
            hud, compact = false, clusterW = 132f,
            clusterEdge = 14f)!!
        assertEquals(CarControlRail.EDGE, fallback.pill.left, 0.01f)
        assertEquals(hud.bottom - CarEtaPill.BOTTOM_MARGIN,
            fallback.pill.bottom, 0.01f)
        assertTrue(fallback.pill.right <= 400f)
        assertTrue(fallback.pill.top >= gap.bottom)
    }

    @Test fun narrowAndWideHudStayInLeftGap() {
        // Wide 1280 HUD, host inset 520: gap left of inset,
        // everything left of surface midline.
        val hud = CarCompactMode.hudArea(
            CarVisibleArea(520f, 200f, 1280f, 620f, true),
            1280f, 720f, compact = false)
        val gap = CarControlRail.gapRect(hud, minTop = 200f)
        assertTrue(gap.right <= 520f)
        assertTrue(CarControlRail.rects(
            hud, navigating = true, minTop = 200f,
            moreExpanded = true).all { it.right <= gap.right })
        assertTrue(CarControlRail.statusPillRect(
            hud, minTop = 200f).right <= gap.right)
        assertTrue(CarControlRail.morePanelRect(
            hud, navigating = true, minTop = 200f)
            .right <= gap.right)
        // No-inset surface: gap is left band, never middle.
        val plain = CarVisibleArea(0f, 0f, 800f, 480f, true)
        val plainGap = CarControlRail.gapRect(plain)
        assertTrue(plainGap.right <= 420f)
        assertTrue(CarControlRail.rects(plain, navigating = true)
            .all { it.right <= plainGap.right })
        // Idle More: no nav-only, panel in gap.
        val idle = CarControlRail.rects(
            hud, minTop = 200f, moreExpanded = true)
        assertEquals(listOf(CarRailButton.MORE) +
            CarControlRail.MORE_BUTTONS_IDLE,
            idle.map { it.button })
    }
    @Test fun idleCardsNeverOverlapGapOrHostBarAndHandleBothFresh() {
        // 1a. 800x480 reported, idle minTop=0: arrival+driven (118) fits top above gap (12..130),
        //     end-route (96) falls back to bottom ETA reserve (300..396).
        val hud800Idle = CarVisibleArea(0f, 0f, 800f, 400f, reported = true)
        val gap800Idle = CarControlRail.gapRect(hud800Idle, minTop = 0f)
        val both800 = CarControlRail.idleCardLayout(
            hud800Idle, minTop = 0f,
            primaryHeight = CarControlRail.IDLE_ARRIVAL_DRIVEN_H,
            primaryMinHeight = CarControlRail.IDLE_ARRIVAL_DRIVEN_COMPACT_H,
            hasSecondary = true
        )
        val p1 = both800.primary!!
        val s1 = both800.secondary!!
        assertEquals(12f, p1.top, 0.01f)
        assertEquals(130f, p1.bottom, 0.01f)
        assertTrue(p1.bottom <= gap800Idle.top - CarControlRail.IDLE_CARD_GAP + 0.01f)
        assertTrue(s1.top >= gap800Idle.bottom + 4f - 0.01f)
        assertTrue(s1.bottom <= hud800Idle.bottom + 0.01f)
        assertTrue(p1.right <= 400f && s1.right <= 400f)

        // 1b. 800x480 unreported (cardTop=120): cardTop overlaps gap (146.52..292),
        //     so arrival+driven compacts to 100f in bottom ETA zone (296..396) and
        //     end-route yields (null) instead of overlapping arrival or gap.
        val unrep800 = CarCompactMode.hudArea(
            CarVisibleArea.effective(null, 800f, 480f), 800f, 480f, compact = false
        )
        val gapUnrep = CarControlRail.gapRect(unrep800)
        val unrepBoth = CarControlRail.idleCardLayout(
            unrep800, minTop = 0f,
            primaryHeight = CarControlRail.IDLE_ARRIVAL_DRIVEN_H,
            primaryMinHeight = CarControlRail.IDLE_ARRIVAL_DRIVEN_COMPACT_H,
            hasSecondary = true
        )
        val pUnrep = unrepBoth.primary!!
        assertTrue(pUnrep.top >= gapUnrep.bottom + 4f - 0.01f)
        assertEquals(CarControlRail.IDLE_ARRIVAL_DRIVEN_COMPACT_H, pUnrep.height, 0.01f)
        assertTrue(pUnrep.bottom <= unrep800.bottom + 0.01f)
        assertNull(unrepBoth.secondary)

        // 1c. 800x480 reported with host bar minTop=120: does NOT draw behind minTop;
        //     standalone 96f drive summary moves to bottom ETA zone (300..396).
        val hud800Inset = CarCompactMode.hudArea(
            CarVisibleArea(364f, 120f, 800f, 400f, true), 800f, 480f, compact = false
        )
        val gapInset = CarControlRail.gapRect(hud800Inset, minTop = 120f)
        val driveOnly = CarControlRail.idleCardLayout(
            hud800Inset, minTop = 120f, primaryHeight = CarControlRail.IDLE_CARD_H
        )
        val pDrive = driveOnly.primary!!
        assertEquals(12f, pDrive.left, 0.01f)
        assertEquals(352f, pDrive.right, 0.01f)
        assertTrue(pDrive.top >= gapInset.bottom + 4f - 0.01f)
        assertTrue(pDrive.bottom <= hud800Inset.bottom + 0.01f)

        // 1d. 1280x720 idle (minTop=0): arrival (96) + end-route (96) both stack above gap (229.4).
        val hud1280 = CarVisibleArea(0f, 0f, 1280f, 620f, reported = true)
        val gap1280 = CarControlRail.gapRect(hud1280, minTop = 0f)
        val stacked = CarControlRail.idleCardLayout(
            hud1280, minTop = 0f, primaryHeight = CarControlRail.IDLE_CARD_H, hasSecondary = true
        )
        assertEquals(12f, stacked.primary!!.top, 0.01f)
        assertEquals(116f, stacked.secondary!!.top, 0.01f)
        assertTrue(stacked.secondary!!.bottom < gap1280.top)

        // 1e. Neither zone fits (800x180, minTop=100): both null.
        val tiny = CarVisibleArea(0f, 0f, 800f, 180f, reported = true)
        val none = CarControlRail.idleCardLayout(
            tiny, minTop = 100f, primaryHeight = CarControlRail.IDLE_CARD_H, hasSecondary = true
        )
        assertNull(none.primary)
        assertNull(none.secondary)
    }

    @Test fun noticeRectBelowClusterFits800x480AndHidesOnTightGap() {
        // 800x480 reference: gap 148..296, cluster 148..262 -> notice 266..296 (height 30).
        val hud800 = CarCompactMode.hudArea(
            CarVisibleArea(364f, 120f, 800f, 400f, true), 800f, 480f, compact = false
        )
        val gap800 = CarControlRail.gapRect(hud800, minTop = 120f)
        val notice800 = CarControlRail.noticeRect(hud800, minTop = 120f)!!
        val clusterBottom800 = CarControlRail.rects(hud800, minTop = 120f).first().bottom +
            CarControlRail.LABEL_H
        assertEquals(gap800.left, notice800.left, 0.01f)
        assertEquals(gap800.right, notice800.right, 0.01f)
        assertTrue(notice800.top >= clusterBottom800 + 4f - 0.01f)
        assertTrue(notice800.bottom <= gap800.bottom + 0.01f)
        assertEquals(30f, notice800.height, 0.01f)

        // 1280x720: full 34px notice height.
        val hud1280 = CarCompactMode.hudArea(
            CarVisibleArea(520f, 200f, 1280f, 620f, true), 1280f, 720f, compact = false
        )
        val notice1280 = CarControlRail.noticeRect(hud1280, minTop = 200f)!!
        assertEquals(CarControlRail.NOTICE_H, notice1280.height, 0.01f)

        // Short area (800x240): cluster fills gap -> noticeRect returns null instead of overlapping.
        val shortArea = CarVisibleArea(0f, 0f, 800f, 240f, reported = true)
        assertNull(CarControlRail.noticeRect(shortArea))

        // Side-slot helper agrees with status pill + gap right edge.
        val pill800 = CarControlRail.statusPillRect(hud800, minTop = 120f)
        assertEquals(pill800.right + CarControlRail.GAP,
            CarControlRail.statusSideSlotLeft(hud800, minTop = 120f), 0.01f)
        assertEquals(gap800.right,
            CarControlRail.statusSideSlotLeft(hud800, minTop = 120f) +
                CarControlRail.statusSideSlotMaxWidth(hud800, minTop = 120f), 0.01f)
    }

    @Test fun morePanel800x480TouchTargetsMeet48dpAndStayDisjoint() {
        val hud = CarCompactMode.hudArea(
            CarVisibleArea(364f, 120f, 800f, 400f, true), 800f, 480f, compact = false
        )
        val panel = CarControlRail.morePanelRect(hud, navigating = true, minTop = 120f)
        val scale = panel.width / CarControlRail.panelNaturalWidth()
        assertTrue(scale >= 0.85f) // 148 / 172 = 0.8605 (up from 0.747)

        val rects = CarControlRail.rects(hud, navigating = true, minTop = 120f, moreExpanded = true)
        val close = rects.first()
        assertEquals(CarRailButton.MORE, close.button)
        assertTrue(close.right - close.left >= 48f) // ~48.2px
        assertTrue(close.bottom - close.top >= 38f) // ~39.6px
        assertTrue(close.bottom <= rects[1].top + 0.01f) // strictly above Row 0

        val gridButtons = rects.drop(1)
        assertTrue(gridButtons.all { it.right - it.left >= 48f }) // ~68.8px
        assertTrue(gridButtons.all { it.bottom - it.top >= 48f }) // ~51.6px

        // Idle More on 800x480 (1 row, naturalH=112 <= 148): full 1.0x scale.
        val idlePanel = CarControlRail.morePanelRect(hud, navigating = false, minTop = 120f)
        assertEquals(CarControlRail.panelNaturalWidth(), idlePanel.width, 0.01f)
    }

    @Test fun gapRectDegenerateBandClampsToMinTopInsteadOfHostBar() {
        // 800x260 with genuine minTop=120: gapBottom=156, raw gapTop=148 (8px < 24px).
        // Must clamp to minTop (120..156), never jump up to 108 behind the host bar.
        val short260 = CarVisibleArea(0f, 0f, 800f, 260f, reported = true)
        val gap260 = CarControlRail.gapRect(short260, minTop = 120f)
        assertEquals(120f, gap260.top, 0.01f)
        assertEquals(156f, gap260.bottom, 0.01f)

        // 800x180 with minTop=56: inverted band stays at minTop (56..80), not 28..76.
        val short180 = CarVisibleArea(0f, 0f, 800f, 180f, reported = true)
        val gap180 = CarControlRail.gapRect(short180, minTop = 56f)
        assertEquals(56f, gap180.top, 0.01f)
        assertEquals(80f, gap180.bottom, 0.01f)
        assertTrue(gap180.bottom <= short180.bottom)
    }
    @Test fun moreCloseAndCellsMeet48pxAndDisjointAcross800x480Insets() {
        // Photo (inset=364 -> gap 340x148), reviewer (inset=300 -> gap 276x148),
        // and minimum hostCardInset boundary (inset=240 -> gap 216x148).
        for (inset in listOf(364f, 300f, 240f)) {
            val hud = CarCompactMode.hudArea(
                CarVisibleArea(inset, 120f, 800f, 400f, true),
                800f, 480f, compact = false)
            assertTrue("inset=$inset hostCardInset", hud.hostCardInset)
            val gap = CarControlRail.gapRect(hud, minTop = 120f)
            for (nav in listOf(false, true)) {
                val panel = CarControlRail.morePanelRect(hud, nav, minTop = 120f)
                assertTrue(panel.left >= gap.left && panel.right <= gap.right &&
                    panel.top >= gap.top && panel.bottom <= gap.bottom + 0.01f)
                val rs = CarControlRail.rects(
                    hud, navigating = nav, minTop = 120f, moreExpanded = true)
                val close = rs.first()
                assertEquals(CarRailButton.MORE, close.button)
                // Every hit rect (including MORE close) >= 48x48px.
                for (r in rs) {
                    assertTrue("inset=$inset nav=$nav ${r.button} w=${r.right - r.left}",
                        r.right - r.left >= 48f - 0.01f)
                    assertTrue("inset=$inset nav=$nav ${r.button} h=${r.bottom - r.top}",
                        r.bottom - r.top >= 48f - 0.01f)
                    assertTrue(r.left >= panel.left - 0.01f &&
                        r.right <= panel.right + 0.01f &&
                        r.top >= panel.top - 0.01f &&
                        r.bottom <= panel.bottom + 0.01f)
                }
                // Strictly disjoint: MORE close never overlaps row 0.
                for (i in rs.indices) for (j in i + 1 until rs.size) {
                    val a = rs[i]; val b = rs[j]
                    assertTrue("overlap inset=$inset nav=$nav ${a.button}/${b.button}",
                        a.right <= b.left + 0.01f || b.right <= a.left + 0.01f ||
                            a.bottom <= b.top + 0.01f || b.bottom <= a.top + 0.01f)
                }
            }
        }
    }

    @Test fun sideSlotMeets80pxOnInset300AndSkipsGracefullyOnInset240() {
        // Photo (inset=364, gap=340): full 204px pill, 128px side slot.
        val photo = CarCompactMode.hudArea(
            CarVisibleArea(364f, 120f, 800f, 400f, true),
            800f, 480f, compact = false)
        assertEquals(CarControlRail.STATUS_PILL_W,
            CarControlRail.statusPillRect(photo, 120f).width, 0.01f)
        assertEquals(128f,
            CarControlRail.statusSideSlotMaxWidth(photo, 120f), 0.01f)

        // Reviewer 800x480 (inset=300, gap=276): pill compacts to 188px,
        // keeping 80px side slot + >=48px touch width per status segment.
        val narrow = CarCompactMode.hudArea(
            CarVisibleArea(300f, 120f, 800f, 400f, true),
            800f, 480f, compact = false)
        val narrowPill = CarControlRail.statusPillRect(narrow, 120f)
        assertEquals(188f, narrowPill.width, 0.01f)
        assertEquals(CarControlRail.SIDE_SLOT_MIN_W,
            CarControlRail.statusSideSlotMaxWidth(narrow, 120f), 0.01f)
        assertEquals(CarControlRail.SIDE_SLOT_MIN_W,
            StatusPillPlacement.ribbonMaxWidth(narrow, false, 120f, index = 1),
            0.01f)
        assertTrue(CarControlRail.statusRects(narrow, 120f)
            .all { it.right - it.left >= 48f && it.bottom - it.top >= 48f })

        // Min inset (inset=240, gap=216): side slot < 80px (renderer skips),
        // pill does not needlessly shrink below proportional width.
        val tiny = CarCompactMode.hudArea(
            CarVisibleArea(240f, 120f, 800f, 400f, true),
            800f, 480f, compact = false)
        assertTrue(CarControlRail.statusSideSlotMaxWidth(tiny, 120f) <
            CarControlRail.SIDE_SLOT_MIN_W)
        assertTrue(CarControlRail.statusPillRect(tiny, 120f).width > 180f)
    }

    @Test fun gapRectNonHostInsetAndExtremeMinTopBoundaries() {
        // Right-docked non-host-card area: left half uses area.left + width/2,
        // not area.right/2 (which collapsed to 24px).
        val dockedNarrow = CarVisibleArea(200f, 0f, 420f, 480f, true,
            hostCardInset = false)
        val dockedGap = CarControlRail.gapRect(dockedNarrow)
        assertEquals(212f, dockedGap.left, 0.01f)
        assertEquals(298f, dockedGap.right, 0.01f) // 200 + 220/2 - 12

        // Extreme phantom minTop > area.bottom - 24 stays on-area (no bottom overflow).
        val hud = CarCompactMode.hudArea(
            CarVisibleArea(364f, 390f, 800f, 400f, true),
            800f, 480f, compact = false)
        val extreme = CarControlRail.gapRect(hud, minTop = 390f)
        assertEquals(376f, extreme.top, 0.01f)
        assertEquals(400f, extreme.bottom, 0.01f)

        // Realistic high minTop <= area.bottom - 24 never slips above minTop.
        val high = CarControlRail.gapRect(hud, minTop = 360f)
        assertTrue(high.top >= 360f)
        assertTrue(high.bottom <= hud.bottom + 0.01f)
    }

    @Test fun collapsedBottomWatermarkAndLabelClearance() {
        val hud = CarCompactMode.hudArea(
            CarVisibleArea(364f, 120f, 800f, 400f, true),
            800f, 480f, compact = false)
        val gap = CarControlRail.gapRect(hud, minTop = 120f)
        assertEquals(148f, gap.height, 0.01f)
        val clusterBottom = CarControlRail.collapsedBottom(
            hud, minTop = 120f)
        assertEquals(262f, clusterBottom, 0.01f)
        assertTrue(clusterBottom + 12f <= gap.bottom - 4f)
        val tightGap = CarControlRail.gapRect(hud, minTop = 188f)
        assertEquals(80f, tightGap.height, 0.01f)
        val tightBottom = CarControlRail.collapsedBottom(
            hud, minTop = 188f)
        assertEquals(tightGap.bottom, tightBottom, 0.01f)
        assertTrue(tightBottom + 12f > tightGap.bottom - 4f)
        val tightBtn = CarControlRail.rects(
            hud, navigating = false, minTop = 188f).first()
        val tightBoxW = tightBtn.right - tightBtn.left
        val tightScale = tightBoxW / CarControlRail.BUTTON
        val tightLabelSize = minOf(
            12f, maxOf(10.5f * tightScale, tightBoxW * 0.24f))
        assertTrue(tightBtn.bottom + tightLabelSize < tightGap.bottom)
    }

    @Test fun watermarkClearsGapBottomInNavFallbackEta() {
        // Batch integration review: fallback-ETA nav frame
        // (idleBottomCardTop == null) must still clear the
        // expanded More panel / slot-0 ribbon at gap bottom.
        val hud = CarCompactMode.hudArea(
            CarVisibleArea(364f, 120f, 800f, 400f, true),
            800f, 480f, compact = false)
        val gap = CarControlRail.gapRect(hud, minTop = 120f)
        val minY = CarMapRenderer.WatermarkPlacement.minY(
            hud, minTop = 120f, compact = false,
            gapBottomOccupied = true)
        assertEquals(maxOf(hud.top + 14f, gap.bottom + 12f),
            minY, 0.01f)
        // Fallback ETA pill top just below gap: baseline
        // would land on gap content -> suppressed.
        assertNull(CarMapRenderer.WatermarkPlacement.baselineY(
            hud, avoidTop = gap.bottom + 8f, minY = minY))
        // Room below gap: attribution still draws.
        assertEquals(gap.bottom + 16f,
            CarMapRenderer.WatermarkPlacement.baselineY(
                hud, avoidTop = gap.bottom + 24f,
                minY = minY)!!, 0.01f)
        // Collapsed gap clears collapsed cluster bottom.
        val collapsedMinY =
            CarMapRenderer.WatermarkPlacement.minY(
                hud, minTop = 120f, compact = false,
                gapBottomOccupied = false)
        assertEquals(maxOf(hud.top + 14f,
            CarControlRail.collapsedBottom(hud, 120f) + 12f),
            collapsedMinY, 0.01f)
        // Host-ETA frame (no avoidTop): draws at bottom-20
        // on a normal viewport, suppressed on a cramped one
        // where that would hit the expanded panel.
        assertEquals(hud.bottom - 20f,
            CarMapRenderer.WatermarkPlacement.baselineY(
                hud, avoidTop = null, minY = minY)!!, 0.01f)
        // Phantom inset near bottom pushes gap bottom to
        // 244 (> bottom-32): baseline at bottom-20 would
        // hit gap content, so it must suppress. Asserted
        // unconditionally (re-review minor).
        val cramped = CarVisibleArea(
            0f, 0f, 800f, 260f, reported = true)
        val crampedMinY =
            CarMapRenderer.WatermarkPlacement.minY(
                cramped, minTop = 220f, compact = false,
                gapBottomOccupied = true)
        assertTrue(crampedMinY > cramped.bottom - 20f)
        assertNull(
            CarMapRenderer.WatermarkPlacement.baselineY(
                cramped, avoidTop = null,
                minY = crampedMinY))
        // Compact ignores gap controls; top floor always held.
        assertEquals(hud.top + 14f,
            CarMapRenderer.WatermarkPlacement.minY(
                hud, minTop = 120f, compact = true,
                gapBottomOccupied = true), 0.01f)
        assertTrue(CarMapRenderer.WatermarkPlacement.minY(
            hud, minTop = 0f, compact = false,
            gapBottomOccupied = false) >= hud.top + 14f)
    }
}
