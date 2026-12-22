package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapImportTest {
    @Test fun googleDirMultiStop() {
        val url = "https://www.google.com/maps/dir/34.186596,-112.134352/" +
            "Chapel+of+the+Holy+Cross/Airport+Mesa/Tlaquepaque/" +
            "data=!4m2!4m1!3e0!3d34.832!4d-111.766!3d34.855!4d-111.780!3d34.862!4d-111.763"
        val target = SharedTextParser.parse(url)
        assertTrue(target is SharedTarget.MultiStop)
        val stops = (target as SharedTarget.MultiStop).stops
        assertEquals(3, stops.size)
        assertEquals("Chapel of the Holy Cross", stops[0].name)
        assertEquals(34.832, stops[0].latitude!!, 0.001)
        assertEquals(-111.766, stops[0].longitude!!, 0.001)
        assertEquals("Airport Mesa", stops[1].name)
        assertEquals(34.855, stops[1].latitude!!, 0.001)
        assertEquals("Tlaquepaque", stops[2].name)
        assertEquals(-111.763, stops[2].longitude!!, 0.001)
    }

    @Test fun googlePlaceSingle() {
        val target = SharedTextParser.parse(
            "https://www.google.com/maps/place/19645+N+31st+Ave/@33.6,-112.1,17z/data=!3d33.61!4d-112.11"
        )
        assertTrue(target is SharedTarget.Coords)
        val coords = target as SharedTarget.Coords
        assertEquals("19645 N 31st Ave", coords.label)
        assertEquals(33.61, coords.latitude, 0.001)
        // Place without data coords falls back to search query.
        val query = SharedTextParser.parse(
            "https://www.google.com/maps/place/19645+N+31st+Ave"
        )
        assertTrue(query is SharedTarget.Query)
    }

    @Test fun googleDirWaypointsParam() {
        val target = SharedTextParser.parse(
            "https://www.google.com/maps/dir/?api=1&destination=Airport&waypoints=Home|Work"
        )
        assertTrue(target is SharedTarget.MultiStop)
        assertEquals(
            listOf("Home", "Work", "Airport"),
            (target as SharedTarget.MultiStop).stops.map { it.name }
        )
    }

    @Test fun mapNotificationParserPrivacyAndExtract() {
        // Non-map package: never read.
        assertNull(
            MapNotificationParser.parse(
                "com.whatsapp", "Heading to Home", "12 min", null
            )
        )
        val parsed = MapNotificationParser.parse(
            "com.google.android.apps.maps",
            "0.5 mi · Turn left onto Chapel Rd",
            "12 min · 5.2 mi · ETA 2:26 PM",
            "Chapel of the Holy Cross"
        )
        assertEquals("Chapel of the Holy Cross", parsed?.destination)
        assertEquals("0.5 mi · Turn left onto Chapel Rd", parsed?.instruction)
        assertTrue(parsed?.etaText?.contains("ETA") == true)
        val waze = MapNotificationParser.parse(
            "com.waze", "Heading to Airport Mesa", "25 min", null
        )
        assertEquals("Airport Mesa", waze?.destination)
    }

    @Test fun googleDirEmptyOriginAndViewport() {
        val url = "https://www.google.com/maps/dir//Stop1/Stop2/" +
            "@34.8,-111.7,12z/data=!4m2!4m1!3e0"
        val target = SharedTextParser.parse(url)
        assertTrue(target is SharedTarget.MultiStop)
        assertEquals(listOf("Stop1", "Stop2"),
            (target as SharedTarget.MultiStop).stops.map { it.name })
        val opt = SharedTextParser.parse(
            "https://www.google.com/maps/dir/?api=1&destination=Airport" +
                "&waypoints=optimize:true|Home|via:Work"
        )
        assertEquals(listOf("Home", "Work", "Airport"),
            (opt as SharedTarget.MultiStop).stops.map { it.name })
    }

    @Test fun externalMapNavDismissSuppressesRepost() {
        ExternalMapNav.resetForTest()
        val parsed = MapNotificationParser.Parsed("Airport", null, null)
        assertTrue(ExternalMapNav.note(parsed, "com.waze", 1_000L))
        assertEquals("Airport", ExternalMapNav.consumeOffer()?.destination)
        // 1Hz repost after consume: no re-offer.
        assertTrue(!ExternalMapNav.note(parsed, "com.waze", 2_000L))
        ExternalMapNav.dismiss("Airport", 2_000L)
        assertTrue(!ExternalMapNav.note(parsed, "com.waze", 3_000L))
        // Different destination offered immediately.
        assertTrue(ExternalMapNav.note(
            MapNotificationParser.Parsed("Home", null, null), "com.waze", 3_000L))
        ExternalMapNav.resetForTest()
    }

    @Test fun mapNotificationRejectsNonNavigationText() {
        // r4 HIGH: status/review/offline strings are not destinations.
        for (sub in listOf("Rerouting...", "via I-17 N", "Traffic delay ahead",
                "Share your review", "Offline map downloaded")) {
            val parsed = MapNotificationParser.parse(
                "com.google.android.apps.maps", "Turn left", "12 min · 5 mi", sub)
            assertTrue("subText '$sub' -> ${parsed?.destination}",
                parsed?.destination == null)
        }
        // Later over-long heading must not overwrite a valid one,
        // and the " · " suffix is trimmed.
        val parsed = MapNotificationParser.parse(
            "com.waze",
            "Heading to Airport Mesa · 25 min",
            "Heading to " + "x".repeat(200), null)
        assertEquals("Airport Mesa", parsed?.destination)
    }

    @Test fun externalMapNavOfferIsAtomicPerPackage() {
        ExternalMapNav.resetForTest()
        assertTrue(ExternalMapNav.note(
            MapNotificationParser.Parsed("Airport", null, null),
            "com.google.android.apps.maps", 1_000L))
        // Destination-less Waze note must not relabel the offer.
        assertFalse(ExternalMapNav.note(
            MapNotificationParser.Parsed(null, "Turn left", null),
            "com.waze", 2_000L))
        assertEquals("com.google.android.apps.maps",
            ExternalMapNav.peekOffer()?.packageName)
        // Removal from another package keeps it; from its own clears.
        assertFalse(ExternalMapNav.clearPendingFromPackage("com.waze"))
        assertTrue(ExternalMapNav.clearPendingFromPackage(
            "com.google.android.apps.maps"))
        assertNull(ExternalMapNav.peekOffer())
        ExternalMapNav.resetForTest()
    }

    @Test fun mapNotificationArriveLineNeverSeedsSearch() {
        // Param, 2026-12-21: Google Maps put "Arrive 11:23 AM" in
        // subText; ETA_REGEX ("arrival"/"ETA") missed it, the
        // subText fallback promoted it to destination, and search
        // was seeded with the ETA line instead of a place.
        val parsed = MapNotificationParser.parse(
            "com.google.android.apps.maps",
            "0.5 mi · Turn left onto Chapel Rd",
            "12 min · 5.2 mi",
            "Arrive 11:23 AM"
        )
        assertNull(parsed?.destination)
        assertNull(parsed?.destinationSource)
        assertTrue(parsed?.rejectedStatusDestination == true)
        assertEquals("12 min · 5.2 mi", parsed?.etaText)

        // Every ETA/status shape, via subText and via heading.
        for (status in listOf(
            "Arrive 11:23 AM", "Arrival 11:23", "Arriving at 11 AM",
            "Arrive in 11 min", "ETA 11:23 AM", "11:23 AM",
            "11 min", "5.2 mi", "11 min left",
            "11 min · 5.2 mi · Arrive 11:23 AM", "You have arrived",
            "Arrive 11:23\u202FAM", "11:23\u00A0AM", "ETA: 11:23 AM",
            "Arrives 11:23 AM", "Arrive by 11:23 a.m.", "Arriving soon",
            "< 1 min", "1,200 mi", "30 sec", "11:23 AM (12 min)",
            "5.2 mi • Arrive 11:23 AM", "1500 ft", "1200 mi",
            "Arriving in < 1 min", "Arrive in 30 sec",
            "You’ve arrived", "12 min · ETA: 11:23 AM"
        )) {
            val viaSub = MapNotificationParser.parse(
                "com.google.android.apps.maps", "Turn left", null, status)
            assertNull("subText '$status' -> ${viaSub?.destination}",
                viaSub?.destination)
            val viaHeading = MapNotificationParser.parse(
                "com.waze", "Heading to $status", null, null)
            assertNull("heading '$status' -> ${viaHeading?.destination}",
                viaHeading?.destination)
        }

        // Real places that merely look numeric/status-ish survive,
        // and the journal source field is recorded.
        val diner = MapNotificationParser.parse(
            "com.google.android.apps.maps", "Turn left", null,
            "Arrive 11 Diner")
        assertEquals("Arrive 11 Diner", diner?.destination)
        assertEquals("subText", diner?.destinationSource)
        val mileRd = MapNotificationParser.parse(
            "com.google.android.apps.maps", "Turn left", null,
            "10 Mile Rd")
        assertEquals("10 Mile Rd", mileRd?.destination)
        val heading = MapNotificationParser.parse(
            "com.waze", "Heading to Home · Arrive 11:23 AM", null, null)
        assertEquals("Home", heading?.destination)
        assertEquals("heading", heading?.destinationSource)
        assertFalse(heading?.rejectedStatusDestination == true)

        // r3: localized ETA backstop + real places survive.
        assertNull(MapNotificationParser.parse(
            "com.google.android.apps.maps", "Turn left", null,
            "Ankunft 11:23")?.destination)
        assertNull(MapNotificationParser.parse(
            "com.google.android.apps.maps", "Turn left", null,
            "Arrive \u206811:23\u2069 AM")?.destination)
        for (place in listOf(
            "Eta Thai Kitchen", "8 Mile", "Arrived Cafe"
        )) {
            assertEquals(place, MapNotificationParser.parse(
                "com.waze", "Heading to $place", null, null)?.destination)
        }
        // r3 M2: bare distance is not etaText; arrived title
        // stays the instruction.
        val dist = MapNotificationParser.parse(
            "com.google.android.apps.maps", "500 ft", null, "Costco")
        assertNull(dist?.etaText)
        assertEquals("500 ft", dist?.instruction)
        // r4 M1/M2: repeated-duration line parses promptly;
        // Arabic-Indic clock digits are still an ETA line.
        // Completion without exponential backtracking is the
        // assertion; the trailing x makes it a non-status line.
        assertTrue(MapNotificationParser.parse(
            "com.google.android.apps.maps", "Turn left", null,
            "1 min   ".repeat(12) + "x") != null)
        assertNull(MapNotificationParser.parse(
            "com.google.android.apps.maps", "Turn left", null,
            "Arrive ١١:٢٣")?.destination)
        val arrived = MapNotificationParser.parse(
            "com.google.android.apps.maps", "You have arrived",
            null, "Costco")
        assertEquals("You have arrived", arrived?.instruction)
        // Release-118 review: metric / localized-digit distance
        // titles keep the instruction, like "500 ft" does.
        assertEquals("500 m", MapNotificationParser.parse(
            "com.google.android.apps.maps", "500 m", null,
            "Costco")?.instruction)
        assertEquals("١١ min", MapNotificationParser.parse(
            "com.google.android.apps.maps", "١١ min", null,
            "Costco")?.instruction)

        // r5 H1/H2/M1/M2: multi-line bigText, decimal title and
        // place, original digits preserved, metric bare units.
        assertEquals("Home", MapNotificationParser.parse(
            "com.google.android.apps.maps", null, null, null,
            "Heading to Home\nArrive 11:23 AM")?.destination)
        assertEquals("Costco", MapNotificationParser.parse(
            "com.google.android.apps.maps", null, null, null,
            "Turn left\nHeading to Costco")?.destination)
        assertEquals("0.25 mi · Turn left onto Chapel Rd",
            MapNotificationParser.parse(
                "com.google.android.apps.maps",
                "0.25 mi · Turn left onto Chapel Rd", null,
                "Costco")?.instruction)
        assertEquals("Pier 1.50 Grill", MapNotificationParser.parse(
            "com.waze", "Heading to Pier 1.50 Grill", null,
            null)?.destination)
        assertEquals("شارع ١٢", MapNotificationParser.parse(
            "com.google.android.apps.maps", "Turn left", null,
            "شارع ١٢")?.destination)
        assertNull(MapNotificationParser.parse(
            "com.google.android.apps.maps", "Turn left", null,
            "500 m")?.destination)
        assertNull(MapNotificationParser.parse(
            "com.google.android.apps.maps", "Turn left", null,
            "1 h 20 min")?.destination)

        // "to" path guarded too; short numeric places survive;
        // a rejected heading does not block a valid subText, and
        // the rejected field is named for the journal.
        val viaTo = MapNotificationParser.parse(
            "com.waze", null, "to Arrive 11:23 AM", null)
        assertNull(viaTo?.destination)
        assertEquals("to", viaTo?.rejectedSource)
        for (place in listOf("100 M", "24 H")) {
            assertEquals(place, MapNotificationParser.parse(
                "com.google.android.apps.maps", "Turn left", null,
                place)?.destination)
        }
        val recovered = MapNotificationParser.parse(
            "com.google.android.apps.maps",
            "Heading to Arrive 11:23 AM", null, "Costco")
        assertEquals("Costco", recovered?.destination)
        assertEquals("subText", recovered?.destinationSource)
        assertEquals("heading", recovered?.rejectedSource)

        // Rejection journal dedupe: once per package per cooldown;
        // a backward clock jump re-arms instead of locking out.
        ExternalMapNav.resetForTest()
        try {
            assertTrue(ExternalMapNav.noteRejectedStatus("com.waze", 1_000L))
            assertFalse(ExternalMapNav.noteRejectedStatus("com.waze", 2_000L))
            assertTrue(ExternalMapNav.noteRejectedStatus(
                "com.google.android.apps.maps", 2_000L))
            assertTrue(ExternalMapNav.noteRejectedStatus(
                "com.waze", 1_000L + ExternalMapNav.DISMISS_COOLDOWN_MS))
            assertTrue(ExternalMapNav.noteRejectedStatus("com.waze", 500L))
            // Offer carries the journal source through note().
            val offerParsed = MapNotificationParser.parse(
                "com.google.android.apps.maps", "Turn left", null,
                "Costco")
            assertTrue(ExternalMapNav.note(
                offerParsed!!, "com.google.android.apps.maps", 10_000L))
            assertEquals("subText",
                ExternalMapNav.peekOffer()?.source)
        } finally {
            ExternalMapNav.resetForTest()
        }
    }

    @Test fun waypointAdvanceClaimSurvivesCardConsume() {
        // r4 HIGH: phone nulls pendingArrival before claiming.
        NavStateManager.pendingArrival = null
        NavStateManager.tripDestinationName = "Stop One"
        NavStateManager.noteCommaArrival()
        assertTrue(NavStateManager.hasUnclaimedArrival())
        NavStateManager.pendingArrival = null // card consumed
        assertTrue(NavStateManager.claimWaypointAdvance())
        assertFalse(NavStateManager.claimWaypointAdvance())
        // Release hands it back (AA resolve failure path).
        NavStateManager.releaseWaypointAdvanceClaim()
        assertTrue(NavStateManager.claimWaypointAdvance())
        NavStateManager.pendingArrival = null
    }

    @Test fun waypointQueueGateDecisions() {
        WaypointQueue.resetGateForTest()
        val rest = listOf(WaypointQueue.Stop("B"), WaypointQueue.Stop("C"))
        // Unarmed start clears leftovers.
        assertEquals(WaypointQueue.GateDecision.CLEAR,
            WaypointQueue.gateDecision("Elsewhere", 1_000L).first)
        // Armed stop start keeps + returns remainder.
        WaypointQueue.armRemainder(rest, "A", 2_000L)
        val (decision, remainder) = WaypointQueue.gateDecision("A", 3_000L)
        assertEquals(WaypointQueue.GateDecision.KEEP_ARMED, decision)
        assertEquals(rest, remainder)
        // Same-start repeat (mark then apply) keeps.
        assertEquals(WaypointQueue.GateDecision.KEEP_SAME_START,
            WaypointQueue.gateDecision("A", 4_000L).first)
        // A different start after the rename window clears.
        assertEquals(WaypointQueue.GateDecision.CLEAR,
            WaypointQueue.gateDecision("Elsewhere",
                3_000L + WaypointQueue.SAME_START_RENAME_MS + 1).first)
        // Expired arm (picker abandoned) clears.
        WaypointQueue.armRemainder(rest, "A", 10_000L)
        assertEquals(WaypointQueue.GateDecision.CLEAR,
            WaypointQueue.gateDecision("A",
                10_000L + WaypointQueue.ARM_WINDOW_MS + 1).first)
        WaypointQueue.resetGateForTest()
    }

    @Test fun waypointQueueRoundTrip() {
        val stops = listOf(
            WaypointQueue.Stop("A|B", 34.1, -111.1),
            WaypointQueue.Stop("C D"),
            WaypointQueue.Stop("literal\\p|name", 1.0, 2.0)
        )
        assertEquals(stops, WaypointQueue.decode(WaypointQueue.encode(stops)))
        assertEquals(emptyList<WaypointQueue.Stop>(), WaypointQueue.decode(null))
        // r4 HIGH: newline/quote names round-trip via JSON.
        val tricky = listOf(
            WaypointQueue.Stop("Line1\nLine2", 1.0, 2.0),
            WaypointQueue.Stop("\"Quoted\" | pipe", null, null)
        )
        assertEquals(tricky, WaypointQueue.decode(WaypointQueue.encode(tricky)))
        // Corrupt / negative-length legacy data never crashes.
        assertEquals(emptyList<WaypointQueue.Stop>(),
            WaypointQueue.decode("-5:abc"))
        assertEquals(emptyList<WaypointQueue.Stop>(),
            WaypointQueue.decode("[not json"))
        assertEquals(emptyList<WaypointQueue.Stop>(),
            WaypointQueue.decode("999999999999:x|1|2"))
        // Legacy length-prefixed + pipe formats still decode.
        assertEquals(
            listOf(WaypointQueue.Stop("A|B", 34.1, -111.1),
                WaypointQueue.Stop("C D")),
            WaypointQueue.decode("3:A|B|34.1|-111.1\n3:C D||"))
        assertEquals(
            listOf(WaypointQueue.Stop("A|B", 1.0, 2.0)),
            WaypointQueue.decode("A\\pB|1.0|2.0"))
    }
}
