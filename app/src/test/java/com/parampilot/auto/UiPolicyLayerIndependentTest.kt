package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** UI-policy layer alone: display text and margins, no Android views. */
class UiPolicyLayerIndependentTest {
    @Test fun bannerZeroEmpty() = assertEquals("", DisplayUnits.bannerDistance(0.0))
    @Test fun bannerFeetRounded() = assertEquals("330 ft", DisplayUnits.bannerDistance(100.0))
    @Test fun bannerFeetMinimum() = assertEquals("10 ft", DisplayUnits.bannerDistance(1.0))
    @Test fun bannerMilesDecimal() = assertEquals("1.0 mi", DisplayUnits.bannerDistance(Units.METERS_PER_MILE))
    @Test fun bannerMilesWhole() = assertEquals("12 mi", DisplayUnits.bannerDistance(Units.METERS_PER_MILE * 12.4))
    @Test fun templateFeet() {
        val d = DisplayUnits.templateDistance(100.0)
        assertEquals(DisplayUnits.TemplateUnit.FEET, d.unit); assertEquals(330.0, d.value, 0.001)
    }
    @Test fun templateMiles() {
        val d = DisplayUnits.templateDistance(Units.METERS_PER_MILE * 2)
        assertEquals(DisplayUnits.TemplateUnit.MILES, d.unit); assertEquals(2.0, d.value, 0.001)
    }
    @Test fun arrivalDurationUnknown() = assertEquals("—", ArrivalSummary("Home").durationText())
    @Test fun arrivalDurationMinutes() = assertEquals("45 min", ArrivalSummary("Home", 45).durationText())
    @Test fun arrivalDurationHour() = assertEquals("1 h", ArrivalSummary("Home", 60).durationText())
    @Test fun arrivalDurationHourMin() = assertEquals("1 h 15 min", ArrivalSummary("Home", 75).durationText())
    @Test fun arrivalDistance() = assertEquals("3.4 mi", ArrivalSummary("Home", 10, 3.44).distanceText())
    @Test fun arrivalDetail() = assertEquals("10 min · 3.4 mi", ArrivalSummary("Home", 10, 3.44).detailText())
    @Test fun searchAddressLine() = assertEquals("1 Main St", SearchRowText.addressLine("1 Main St", "Cafe"))
    @Test fun searchAddressSameAsName() = assertNull(SearchRowText.addressLine("Cafe", "Cafe"))
    @Test fun searchAddressEmpty() = assertNull(SearchRowText.addressLine("", "Cafe"))
    @Test fun searchEtaDistance() = assertEquals("6 min · 2.5 mi", SearchRowText.etaDistanceText(Units.METERS_PER_MILE * 2.5))
    @Test fun searchFormatMilesWhole() = assertEquals("12 mi", SearchRowText.formatMiles(12.4))
    @Test fun liftedMarginBaseWins() = assertEquals(48, liftedBottomMargin(48, 24))
    @Test fun liftedMarginInsetWins() = assertEquals(72, liftedBottomMargin(48, 72))
    @Test fun stackedMarginStackWins() = assertEquals(200, stackedBottomMargin(48, 72, 200))
    @Test fun recenterMarginAboveStack() = assertEquals(260, recenterBottomMargin(48, 72, 200, 60))
    @Test fun recenterMarginNoStack() = assertEquals(72, recenterBottomMargin(48, 72, 0, 60))
    @Test fun sheetCapOffered() = assertEquals(500, sheetScrollCap(800, 500))
    @Test fun sheetCapUnspecified() = assertEquals(800, sheetScrollCap(800, -1))
    @Test fun droppedPinCoords() = assertEquals("33.65978, -112.11573", DroppedPin.coordsLabel(33.659783, -112.115729))
    @Test fun droppedPinDefaultName() {
        val d = DroppedPin.destination(33.0, -112.0, null)
        assertEquals("Dropped pin", d.name); assertEquals("pin", d.source)
    }
    @Test fun droppedPinReverseName() {
        val d = DroppedPin.destination(33.0, -112.0, NavDestination("Cafe", "1 Main St"))
        assertEquals("Cafe", d.name); assertEquals("1 Main St", d.placeName)
        assertTrue(d.latitude == 33.0 && d.longitude == -112.0)
    }
    @Test fun widgetEmptyLines() {
        val lines = WidgetState.EMPTY.formatLines()
        assertEquals("Comma · —", lines[0]); assertEquals("No destination", lines[1])
        assertEquals("Voltage —", lines[2]); assertEquals("Not updated yet", lines[3])
    }
    @Test fun widgetKnownLines() {
        val lines = WidgetState("parked", "Home", 13.94, 0).formatLines()
        assertEquals("Comma · Parked", lines[0]); assertEquals("→ Home", lines[1])
        assertEquals("Voltage 13.9 V", lines[2])
    }

    @Test fun bannerNegativeEmpty() = assertEquals("", DisplayUnits.bannerDistance(-5.0))
    @Test fun droppedPinBlankReverseFallsBack() {
        val d = DroppedPin.destination(33.0, -112.0, NavDestination(" ", " "))
        assertEquals("Dropped pin", d.name)
    }
}
