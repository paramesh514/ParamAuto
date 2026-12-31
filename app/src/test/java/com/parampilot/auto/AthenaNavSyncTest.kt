package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Comma -> ParamAuto athena sync (Param, 2026-12-25). */
class AthenaNavSyncTest {

    private fun routingPoll(sig: Int = 42) = AthenaNavSyncPolicy.Poll(
        instructionValid = true, maneuverText = "Turn right",
        maneuverModifier = "right", maneuverDistanceM = 400.0,
        distanceRemainingM = 5000.0, timeRemainingS = 600.0,
        routePoints = 120, routeSignature = sig, started = true
    )

    @Test fun sentButNoRouteStaysWaiting() {
        val t = AthenaNavSyncPolicy.reduce(
            AthenaNavSyncPolicy.Snapshot(),
            AthenaNavSyncPolicy.Poll(
                instructionValid = false, routePoints = 0, started = true
            ),
            hadRouting = false
        )
        assertEquals(AthenaNavSyncPolicy.Phase.WAITING, t.snapshot.phase)
        assertFalse(t.snapshot.terminal)
    }

    @Test fun routingSurfacesTurnDistanceEta() {
        val t = AthenaNavSyncPolicy.reduce(
            AthenaNavSyncPolicy.Snapshot(), routingPoll(), false
        )
        assertEquals(AthenaNavSyncPolicy.Phase.ROUTING, t.snapshot.phase)
        assertTrue(t.journal!!.contains("comma routing"))
        val cue = t.snapshot.cue("Cloves")
        assertTrue(cue.contains("Turn right"))
        assertTrue(cue.contains("10 min"))
    }

    @Test fun rerouteDetectedBySignatureChange() {
        val first = AthenaNavSyncPolicy.reduce(
            AthenaNavSyncPolicy.Snapshot(), routingPoll(42), false
        ).snapshot
        val t = AthenaNavSyncPolicy.reduce(first, routingPoll(99), true)
        assertTrue(t.rerouted)
        assertTrue(t.journal!!.contains("rerouted"))
        val same = AthenaNavSyncPolicy.reduce(first, routingPoll(42), true)
        assertFalse(same.rerouted)
        assertNull(same.journal)
    }

    @Test fun emptyAfterRoutingIsArrivalOrCancel() {
        val routing = AthenaNavSyncPolicy.reduce(
            AthenaNavSyncPolicy.Snapshot(),
            routingPoll().copy(distanceRemainingM = 100.0), false
        ).snapshot
        val t = AthenaNavSyncPolicy.reduce(
            routing,
            AthenaNavSyncPolicy.Poll(
                instructionValid = false, routePoints = 0, started = true
            ),
            hadRouting = true
        )
        assertEquals(AthenaNavSyncPolicy.Phase.CLEARED, t.snapshot.phase)
        assertTrue(t.snapshot.terminal)
        assertTrue(t.journal!!.contains("arrived"))
    }

    @Test fun offroadClearsAndStops() {
        val t = AthenaNavSyncPolicy.reduce(
            AthenaNavSyncPolicy.Snapshot(),
            routingPoll().copy(started = false), hadRouting = true
        )
        assertEquals(AthenaNavSyncPolicy.Phase.OFFROAD, t.snapshot.phase)
        assertTrue(t.snapshot.terminal)
    }

    @Test fun backoffAndPermanentErrors() {
        assertEquals(5_000L, AthenaNavSyncPolicy.pollDelayMs(0))
        assertEquals(10_000L, AthenaNavSyncPolicy.pollDelayMs(1))
        assertEquals(60_000L, AthenaNavSyncPolicy.pollDelayMs(9))
        assertTrue(AthenaNavSyncPolicy.isPermanentError(401, false))
        assertTrue(AthenaNavSyncPolicy.isPermanentError(403, false))
        assertTrue(AthenaNavSyncPolicy.isPermanentError(200, true))
        // HTTP 404 is always transient (comma asleep/offline via athena).
        assertFalse(AthenaNavSyncPolicy.isPermanentError(404, false))
        assertFalse(AthenaNavSyncPolicy.isPermanentError(500, false))
        assertFalse(AthenaNavSyncPolicy.isPermanentError(503, false))
        assertFalse(AthenaNavSyncPolicy.isPermanentError(null, false))
    }

    @Test fun parseCerealEnvelopes() {
        val instruction = JSONObject(
            """{"valid":true,"navInstruction":{"maneuverPrimaryText":"Turn left","maneuverModifier":"left","maneuverDistance":250.0,"distanceRemaining":3000.0,"timeRemaining":420.0}}"""
        )
        val route = JSONObject(
            """{"valid":true,"navRoute":{"coordinates":[{"latitude":33.6,"longitude":-112.1},{"latitude":33.61,"longitude":-112.1}]}}"""
        )
        val device = JSONObject(
            """{"valid":true,"deviceState":{"started":true}}"""
        )
        val poll = AthenaNavSyncPolicy.parsePoll(instruction, route, device)
        assertTrue(poll.instructionValid)
        assertEquals("Turn left", poll.maneuverText)
        assertEquals(2, poll.routePoints)
        assertEquals(true, poll.started)
        assertTrue(poll.routeSignature != 0)
    }

    @Test fun parseMissingFieldsDegradesToWaiting() {
        val poll = AthenaNavSyncPolicy.parsePoll(null, null, null)
        assertFalse(poll.instructionValid)
        assertEquals(0, poll.routePoints)
        assertNull(poll.started)
        val t = AthenaNavSyncPolicy.reduce(
            AthenaNavSyncPolicy.Snapshot(), poll, false
        )
        assertEquals(AthenaNavSyncPolicy.Phase.WAITING, t.snapshot.phase)
    }

    @Test fun galaxyPrimaryResolutionStopsAthenaPoll() {
        // AUTO + fresh Galaxy resolves GALAXY: poller loop checks
        // this each cycle and stops (no double-drive).
        assertEquals(
            NavTarget.GALAXY,
            NavTargetPolicy.resolve(
                NavTargetPreference.AUTO, galaxyFresh = true,
                athenaConfigured = true,
                starPilotGalaxyPrimary = true
            ).target
        )
    }

    @Test fun getMessageWireFormat() {
        var body: String? = null
        val transport = AthenaNavClient.Transport { _, _, b ->
            body = b
            AthenaNavClient.Response(
                200,
                """{"result":{"valid":true,"navInstruction":{"maneuverPrimaryText":"Turn right"}}}"""
            )
        }
        val result = AthenaNavClient(transport).getMessage(
            "eac975435989ec34", "jwt-token", "navInstruction", 2000
        )
        assertTrue(result.ok)
        val sent = JSONObject(body!!)
        assertEquals("getMessage", sent.getString("method"))
        assertEquals(
            "navInstruction",
            sent.getJSONObject("params").getString("service")
        )
        assertEquals(
            "Turn right",
            AthenaNavSyncPolicy.serviceObject(
                result.payload, "navInstruction"
            )!!.getString("maneuverPrimaryText")
        )
    }

    @Test fun starPilotDefaultEngineIsStar() {
        assertEquals(
            NavTargetPreference.GALAXY,
            Onboarding.defaultEngine(Onboarding.Branch.STAR_PILOT)
        )
        assertEquals(
            listOf(
                NavTargetPreference.GALAXY,
                NavTargetPreference.ATHENA
            ),
            Onboarding.engineChoices(Onboarding.Branch.STAR_PILOT)
        )
        // AUTO on StarPilot resolves Star even with athena set up.
        assertEquals(
            NavTarget.GALAXY,
            NavTargetPolicy.resolve(
                NavTargetPreference.AUTO, galaxyFresh = false,
                athenaConfigured = true, starPilotGalaxyPrimary = true
            ).target
        )
    }

    @Test fun chooseStockRoutesAthenaEvenWhenGalaxyFresh() {
        assertEquals(
            NavTarget.ATHENA,
            NavTargetPolicy.resolve(
                NavTargetPreference.ATHENA, galaxyFresh = true,
                athenaConfigured = true, starPilotGalaxyPrimary = true
            ).target
        )
    }

    @Test fun chooseStarKeepsGalaxyAndNoAthenaPoll() {
        // Manual Star resolves GALAXY; sync loop stops on
        // Galaxy-primary resolution, and setEngine(GALAXY)
        // stops polling / clears athena session.
        assertEquals(
            NavTarget.GALAXY,
            NavTargetPolicy.resolve(
                NavTargetPreference.GALAXY, galaxyFresh = true,
                athenaConfigured = true, starPilotGalaxyPrimary = true
            ).target
        )
    }

    @Test fun setupSaysMapboxKeyNeededForNavigationAlpha() {
        // Every alpha branch leads with the requirement.
        for (branch in listOf(
            Onboarding.Branch.SUNNYPILOT,
            Onboarding.Branch.OPENPILOT,
            Onboarding.Branch.OTHER,
            Onboarding.Branch.NON_STAR_PILOT
        )) {
            assertTrue(Onboarding.usesNavigationAlpha(
                branch, NavTargetPreference.AUTO))
            val note = Onboarding.commaConnectNote(
                branch, NavTargetPreference.AUTO)
            assertTrue(note.startsWith(
                "Mapbox key needed for Navigation (alpha) to work"))
            assertTrue(note.contains("does not replace"))
            assertTrue(note.contains("comma prime"))
        }
        // StarPilot choosing Stock (alpha) gets the same warning;
        // Star/Galaxy is fallback copy that still warns on switch.
        assertTrue(Onboarding.usesNavigationAlpha(
            Onboarding.Branch.STAR_PILOT,
            NavTargetPreference.ATHENA))
        assertTrue(Onboarding.commaConnectNote(
            Onboarding.Branch.STAR_PILOT,
            NavTargetPreference.ATHENA).startsWith(
            "Mapbox key needed for Navigation (alpha) to work"))
        assertFalse(Onboarding.usesNavigationAlpha(
            Onboarding.Branch.STAR_PILOT,
            NavTargetPreference.GALAXY))
        assertTrue(Onboarding.commaConnectNote(
            Onboarding.Branch.STAR_PILOT,
            NavTargetPreference.GALAXY).contains(
            "Mapbox key needed for Navigation (alpha) to work"))
        // Stale preference / AUTO / unknown branch corner cases.
        assertTrue(Onboarding.usesNavigationAlpha(
            Onboarding.Branch.SUNNYPILOT,
            NavTargetPreference.GALAXY))
        assertFalse(Onboarding.usesNavigationAlpha(
            Onboarding.Branch.STAR_PILOT, NavTargetPreference.AUTO))
        assertFalse(Onboarding.usesNavigationAlpha(
            null, NavTargetPreference.ATHENA))
        // No comma never claims alpha/Mapbox-on-comma.
        assertFalse(Onboarding.usesNavigationAlpha(
            Onboarding.Branch.NO_COMMA, NavTargetPreference.ATHENA))
        assertFalse(Onboarding.commaConnectNote(
            Onboarding.Branch.NO_COMMA,
            NavTargetPreference.ATHENA).contains("Mapbox"))
        assertFalse(Onboarding.commaConnectNote(
            null, NavTargetPreference.ATHENA).contains("Mapbox"))
        assertTrue(Onboarding.NAVIGATION_ALPHA_MAPBOX_NOTE
            .contains("stock software cannot receive"))
        val whichNote = Onboarding.whichCommaNote()
        assertTrue(whichNote.contains("Navigation (alpha)"))
        assertTrue(whichNote.contains(
            "Mapbox key needed on the comma"))
        assertTrue(whichNote.contains("comma prime"))
        assertTrue(Onboarding.mapboxKeyLabel(
            Onboarding.Branch.SUNNYPILOT,
            NavTargetPreference.AUTO).contains("phone maps/routes only"))
        assertEquals("COMMA CONNECT",
            Onboarding.commaConnectTitle(
                Onboarding.Branch.STAR_PILOT,
                NavTargetPreference.ATHENA))
        assertEquals("COMMA CONNECT (FALLBACK)",
            Onboarding.commaConnectTitle(
                Onboarding.Branch.STAR_PILOT,
                NavTargetPreference.GALAXY))
        assertTrue(Onboarding.mapboxProviderLabel(
            Onboarding.Branch.OPENPILOT,
            NavTargetPreference.AUTO).contains("phone only"))
        assertEquals("Mapbox public token (pk.…)",
            Onboarding.mapboxKeyLabel(
                Onboarding.Branch.NO_COMMA,
                NavTargetPreference.ATHENA))
    }

    @Test fun nonStarPilotAndNoCommaGetNoEngineChoice() {
        assertTrue(
            Onboarding.engineChoices(
                Onboarding.Branch.NON_STAR_PILOT
            ).isEmpty()
        )
        assertTrue(
            Onboarding.engineChoices(
                Onboarding.Branch.NO_COMMA
            ).isEmpty()
        )
        assertNull(
            Onboarding.defaultEngine(Onboarding.Branch.NON_STAR_PILOT)
        )
        assertTrue(
            Onboarding.stepsFor(Onboarding.Branch.STAR_PILOT)
                .contains(Onboarding.Step.NAV_ENGINE)
        )
        assertFalse(
            Onboarding.stepsFor(Onboarding.Branch.NON_STAR_PILOT)
                .contains(Onboarding.Step.NAV_ENGINE)
        )
    }

    private fun gps(lat: Double, acc: Double, tag: String) =
        GpsPosition(lat, -112.1, hasFix = true, accuracyM = acc,
            sourceTag = tag)

    @Test fun commaGoodTrustedOverPhone() {
        val r = AthenaGpsSyncPolicy.evaluate(
            gps(33.6, 5.0, "comma"), 1000,
            gps(33.6001, 10.0, "phone"), 1000, 0, false
        )
        assertEquals("comma", r.source)
        assertNull(r.warning)
    }

    @Test fun phoneBetterWhenCommaStale() {
        val r = AthenaGpsSyncPolicy.evaluate(
            gps(33.6, 5.0, "comma"), 60_000,
            gps(33.6, 10.0, "phone"), 1000, 0, false
        )
        assertEquals("phone", r.source)
    }

    @Test fun mismatchTransientNoWarningSustainedWarnsAndClears() {
        var sustained = 0
        var warning: String? = null
        repeat(3) {
            val r = AthenaGpsSyncPolicy.evaluate(
                gps(33.6, 5.0, "comma"), 1000,
                gps(33.61, 5.0, "phone"), 1000,
                sustained, warning != null
            )
            sustained = r.sustainedCount
            warning = r.warning
            if (it < 2) assertNull(warning)
        }
        assertTrue(warning!!.contains("differ"))
        val cleared = AthenaGpsSyncPolicy.evaluate(
            gps(33.6, 5.0, "comma"), 1000,
            gps(33.6, 5.0, "phone"), 1000, sustained, true
        )
        assertNull(cleared.warning)
        assertTrue(cleared.journal!!.contains("back in sync"))
        assertFalse(cleared.journal!!.contains("33."))
    }

    @Test fun staleCommaSustainedWarningNoCoordinatesJournal() {
        var sustained = 0
        var journal: String? = null
        repeat(3) {
            val r = AthenaGpsSyncPolicy.evaluate(
                null, null, gps(33.6, 5.0, "phone"), 1000,
                sustained, false
            )
            sustained = r.sustainedCount
            journal = r.journal ?: journal
        }
        assertTrue(journal!!.contains("mismatch warning"))
        assertFalse(journal!!.contains("-112"))
    }

    @Test fun routeEmptyInstructionValidKeepsRouting() {
        val prev = AthenaNavSyncPolicy.Snapshot(
            phase = AthenaNavSyncPolicy.Phase.ROUTING,
            distanceRemainingM = 5000.0, routePoints = 100
        )
        val tr = AthenaNavSyncPolicy.reduce(
            prev,
            AthenaNavSyncPolicy.Poll(
                instructionValid = true, routePoints = 0,
                started = true
            ),
            hadRouting = true
        )
        assertEquals(
            AthenaNavSyncPolicy.Phase.ROUTING, tr.snapshot.phase
        )
    }

    @Test fun instructionEmptyRoutePresentKeepsRouting() {
        val prev = AthenaNavSyncPolicy.Snapshot(
            phase = AthenaNavSyncPolicy.Phase.ROUTING,
            distanceRemainingM = 5000.0, routePoints = 100
        )
        val tr = AthenaNavSyncPolicy.reduce(
            prev,
            AthenaNavSyncPolicy.Poll(
                instructionValid = false, routePoints = 90,
                started = true
            ),
            hadRouting = true
        )
        assertEquals(
            AthenaNavSyncPolicy.Phase.ROUTING, tr.snapshot.phase
        )
    }

    @Test fun externalDestinationRoutingWithCoordsAndGps() {
        val instruction = JSONObject(
            "{\"valid\":true,\"navInstruction\":{\"maneuverPrimaryText\":\"Turn right\",\"maneuverSecondaryText\":\"W Bell Rd\",\"maneuverType\":\"turn\",\"maneuverModifier\":\"right\",\"maneuverDistance\":400.0,\"distanceRemaining\":5000.0,\"timeRemaining\":600.0}}"
        )
        val route = JSONObject(
            "{\"valid\":true,\"navRoute\":{\"coordinates\":[{\"latitude\":33.6,\"longitude\":-112.1},{\"latitude\":33.61,\"longitude\":-112.1}]}}"
        )
        val gps = JSONObject(
            "{\"valid\":true,\"gpsLocationExternal\":{\"latitude\":33.6,\"longitude\":-112.1,\"hasFix\":true,\"accuracy\":3.0,\"speed\":10.0,\"bearing\":90.0}}"
        )
        val poll = AthenaNavSyncPolicy.parsePoll(
            instruction, route, JSONObject("{\"valid\":true,\"deviceState\":{\"started\":true}}"),
            gps, sessionActive = false, nowMs = 1234L)
        assertEquals(2, poll.routeCoordinates.size)
        assertEquals(true, poll.commaGps?.hasFix)
        val t = AthenaNavSyncPolicy.reduce(
            AthenaNavSyncPolicy.Snapshot(), poll, hadRouting = false)
        assertEquals(AthenaNavSyncPolicy.Phase.ROUTING, t.snapshot.phase)
        assertTrue(t.snapshot.cue(null).contains("W Bell Rd"))
        assertTrue(t.snapshot.cue(null).contains("Comma Connect"))
        assertEquals(1234L, t.snapshot.updatedAtMs)
    }

    @Test fun idleNoDestinationAndNoFixHonest() {
        val poll = AthenaNavSyncPolicy.Poll(
            instructionValid = false, routePoints = 0, started = true,
            sessionActive = false)
        val t = AthenaNavSyncPolicy.reduce(
            AthenaNavSyncPolicy.Snapshot(), poll, hadRouting = false)
        assertEquals(AthenaNavSyncPolicy.Phase.IDLE, t.snapshot.phase)
        assertTrue(t.snapshot.cue(null).contains("no fix"))
    }

    @Test fun lastKnownGpsKeptWhenFixLost() {
        val fix = GpsPosition(33.6, -112.1, hasFix = true)
        val prev = AthenaNavSyncPolicy.Snapshot(commaGps = fix, gpsFix = true)
        val t = AthenaNavSyncPolicy.reduce(prev,
            AthenaNavSyncPolicy.Poll(instructionValid = false,
                routePoints = 0, started = true, sessionActive = false,
                commaGps = GpsPosition(0.0, 0.0, hasFix = false)),
            hadRouting = false)
        assertEquals(fix, t.snapshot.commaGps)
        assertFalse(t.snapshot.gpsFix)
    }

    @Test fun etaWaitingTextOfflineNoLocalDestination() {
        // Re-review MED 2: comma-originated trip (no local
        // dest) going offline must not read GPS/route.
        for (phase in listOf(AthenaNavSyncPolicy.Phase.WAITING,
                AthenaNavSyncPolicy.Phase.ROUTING)) {
            val s = AthenaNavSyncPolicy.Snapshot(
                phase = phase, gpsFix = false)
            assertEquals("Comma offline or not yet responding",
                s.etaWaitingText(hasDestination = false,
                    athenaOnline = false).second)
        }
    }
    @Test fun staleRouteAndDevicePreserveRouting() {
        // Re-review MED 3: navRoute/deviceState
        // TimeoutError while ROUTING preserves polyline
        // and started — no flicker, no fake OFFROAD.
        val coords = listOf(
            GpsPosition(33.66, -112.12, hasFix = true),
            GpsPosition(33.68, -112.09, hasFix = true))
        val prev = AthenaNavSyncPolicy.reduce(
            AthenaNavSyncPolicy.Snapshot(),
            AthenaNavSyncPolicy.Poll(
                instructionValid = true,
                maneuverText = "Turn right",
                distanceRemainingM = 5000.0,
                timeRemainingS = 600.0, routePoints = 120,
                routeSignature = 42, started = true,
                routeCoordinates = coords),
            false).snapshot
        val stale = AthenaNavSyncPolicy.parsePoll(
            JSONObject("{\"valid\":true,\"navInstruction\":{\"maneuverPrimaryText\":\"Turn left\",\"distanceRemaining\":4000,\"timeRemaining\":500}}"),
            null, null,
            routeStale = true, deviceStale = true)
        val t = AthenaNavSyncPolicy.reduce(prev, stale, true)
        assertEquals(AthenaNavSyncPolicy.Phase.ROUTING,
            t.snapshot.phase)
        assertEquals("Turn left", t.snapshot.maneuverText)
        assertEquals(prev.routePoints, t.snapshot.routePoints)
        assertEquals(coords, t.snapshot.routeCoordinates)
        assertEquals(prev.routeSignature,
            t.snapshot.routeSignature)
        assertEquals(true, t.snapshot.started)
        // Instruction empty + route stale cannot prove
        // arrival/cancel either.
        val emptyStale = AthenaNavSyncPolicy.Poll(
            instructionValid = false, routePoints = 0,
            started = null, routeStale = true,
            deviceStale = true)
        val kept = AthenaNavSyncPolicy.reduce(
            prev, emptyStale, hadRouting = true)
        assertEquals(AthenaNavSyncPolicy.Phase.ROUTING,
            kept.snapshot.phase)
        assertEquals(coords, kept.snapshot.routeCoordinates)
    }
}

class CommaConnectDisplay123Test {
    @Test fun manualAthenaRoutingShowsRouteBannerMarkerDespiteLocalDest() {
        // Live 123: phone route discarded, athena routing 4894m/482s.
        val snap = AthenaNavSyncPolicy.Snapshot(
            phase = AthenaNavSyncPolicy.Phase.ROUTING,
            maneuverText = "Turn right", maneuverDistanceM = 400.0,
            distanceRemainingM = 4894.0, timeRemainingS = 482.0,
            routeCoordinates = listOf(
                GpsPosition(33.66, -112.12, hasFix = true),
                GpsPosition(33.68, -112.09, hasFix = true)),
            commaGps = GpsPosition(33.66, -112.12, hasFix = true),
            gpsFix = true)
        val d = CommaConnectDisplayPolicy.decide(
            CommaClient.MODE_COMMA_CONNECT, snap,
            hasLocalDestination = true, athenaPresent = true)
        assertTrue(d.showRoute); assertTrue(d.showBanner); assertTrue(d.carMarkerLive)
        assertTrue(snap.cue("Office").contains("Turn right"))
        val marker = LocationMarkersPolicy.decide(
            GpsPosition(33.66, -112.12, hasFix = true),
            CommaLocationStore.Record(snap.commaGps!!, 1000L), 2000L,
            "driving", commaPresent = true, commaConnectLive = d.carMarkerLive)
        assertTrue(marker.carMarkerVisible)
    }
    @Test fun branchUnknownMigration() {
        assertEquals(Onboarding.Branch.STAR_PILOT,
            Onboarding.migratedBranch(true, true, CommaClient.MODE_COMMA_CONNECT))
        assertEquals(Onboarding.Branch.OPENPILOT,
            Onboarding.migratedBranch(false, true, CommaClient.MODE_COMMA_CONNECT))
    }
    @Test fun athenaPresenceWindowCoversPollCycle() {
        assertTrue(NavStateManager.ATHENA_FRESH_MS >= 180_000L)
    }
}

class CommaConnectBanner124Test {
    private fun snap(phase: AthenaNavSyncPolicy.Phase) =
        AthenaNavSyncPolicy.Snapshot(
            phase = phase, maneuverText = "Turn right",
            maneuverSecondaryText = "N 19th Ave",
            maneuverDistanceM = 400.0, distanceRemainingM = 4894.0,
            timeRemainingS = 482.0,
            routeCoordinates = listOf(
                GpsPosition(33.66, -112.12, hasFix = true),
                GpsPosition(33.68, -112.09, hasFix = true)),
            commaGps = GpsPosition(33.66, -112.12, hasFix = true),
            gpsFix = true)

    @Test fun waitingAndIdleNeverBannerSearchStaysAccessible() {
        // Live 124 screenshot: green "Comma Connect — wa…" bar
        // covered search + Home/Work/Water chips.
        for (phase in listOf(
            AthenaNavSyncPolicy.Phase.WAITING,
            AthenaNavSyncPolicy.Phase.IDLE,
            AthenaNavSyncPolicy.Phase.CLEARED,
            AthenaNavSyncPolicy.Phase.OFFROAD,
            AthenaNavSyncPolicy.Phase.STOPPED)) {
            val d = CommaConnectDisplayPolicy.decide(
                CommaClient.MODE_COMMA_CONNECT, snap(phase),
                hasLocalDestination = false, athenaPresent = true)
            assertFalse("$phase must not banner", d.showBanner)
            assertFalse("$phase must not route", d.showRoute)
            // Destination sent, waiting for comma route: same.
            val withDest = CommaConnectDisplayPolicy.decide(
                CommaClient.MODE_COMMA_CONNECT, snap(phase),
                hasLocalDestination = true, athenaPresent = true)
            assertFalse("$phase with dest must not banner",
                withDest.showBanner)
        }
    }

    @Test fun routingBannersBelowSearchWithFullText() {
        val s = snap(AthenaNavSyncPolicy.Phase.ROUTING)
        // Bug 128: external routing suppressed until confirmed.
        val suppressed = CommaConnectDisplayPolicy.decide(
            CommaClient.MODE_COMMA_CONNECT, s,
            hasLocalDestination = false, athenaPresent = true)
        assertFalse(suppressed.showBanner)
        assertFalse(suppressed.showRoute)
        val d = CommaConnectDisplayPolicy.decide(
            CommaClient.MODE_COMMA_CONNECT, s,
            hasLocalDestination = false, athenaPresent = true,
            externalConfirmed = true)
        assertTrue(d.showBanner); assertTrue(d.showRoute)
        // Below measured search stack; default slot when hidden.
        assertEquals(508, CommaConnectDisplayPolicy
            .bannerTopOffsetPx(500, 126, 8))
        assertEquals(126, CommaConnectDisplayPolicy
            .bannerTopOffsetPx(0, 126, 8))
        // No truncation: structured title/subtitle carry all.
        assertEquals("Turn right in 0.2 mi", s.bannerTitle())
        val sub = s.bannerSubtitle()!!
        assertTrue(sub.contains("N 19th Ave"))
        assertTrue(sub.contains("remaining"))
        assertTrue(sub.contains("left"))
    }
}

class CommaConnectRoutingPolicyTest {
    @Test fun onlineCommaConnectDisablesPhoneRouting() {
        // Paramesh 2026-12-26: online => comma getMessage only.
        assertTrue(CommaConnectRoutingPolicy.commaConnectOnline(
            CommaClient.MODE_COMMA_CONNECT, athenaPresent = true))
        assertFalse(CommaConnectRoutingPolicy.phoneRoutingAllowed(
            CommaClient.MODE_COMMA_CONNECT))
    }
    @Test fun commaConnectModeNeverPhoneRoutesEvenOfflineFlap() {
        // Live 125, 01:27: presence TTL expired while app
        // backgrounded, resume fetched phone route, athena
        // contact returned 2s later, ETA/TBT vanished.
        // Paramesh: "No phone route until comma connect works."
        val mode = CommaClient.MODE_COMMA_CONNECT
        // 01:22 fresh contact, 01:27:18 expired, 01:27:20 fresh:
        // Presence is not an input: mode alone decides.
        assertFalse(CommaConnectRoutingPolicy.phoneRoutingAllowed(mode))
        assertTrue(CommaConnectRoutingPolicy.commaConnectMode(mode))
        // Online is status only, still tracks presence.
        assertFalse(CommaConnectRoutingPolicy
            .commaConnectOnline(mode, athenaPresent = false))
    }
    @Test fun explicitModeChangeAwayAllowsPhoneRouting() {
        assertTrue(CommaConnectRoutingPolicy.phoneRoutingAllowed("auto"))
        assertTrue(CommaConnectRoutingPolicy.phoneRoutingAllowed("phone_only"))
        assertTrue(CommaConnectRoutingPolicy.phoneRoutingAllowed(
            CommaClient.MODE_PHONE_ONLY))
    }
    @Test fun getMessageTimeoutIsWaitingNotPollFailure() {
        // athenad getMessage raises TimeoutError when the
        // service is not publishing (navd off while parked):
        // HTTP 200 + RPC error. Comma answered = contact fresh,
        // empty WAITING poll, no backoff (live 125 01:22:45).
        val transport = AthenaNavClient.Transport { _, _, _ ->
            AthenaNavClient.Response(200,
                """{"error":{"code":-32000,"message":"TimeoutError"}}""")
        }
        val result = AthenaNavClient(transport).getMessage(
            "eac975435989ec34", "jwt-token", "navInstruction", 2000)
        assertTrue(result.ok)
        assertTrue(result.serviceNotPublishing)
        assertEquals(null, result.payload)
        val poll = AthenaNavSyncPolicy.parsePoll(
            result.payload, null,
            JSONObject("""{"valid":true,"deviceState":{"started":false}}"""),
            sessionActive = true)
        val t = AthenaNavSyncPolicy.reduce(
            AthenaNavSyncPolicy.Snapshot(), poll, false)
        assertEquals(AthenaNavSyncPolicy.Phase.OFFROAD, t.snapshot.phase)
        assertEquals("Comma parked — guidance starts when driving",
            t.snapshot.etaWaitingText(hasDestination = true, athenaOnline = true).second)
    }
    @Test fun setDestinationTimeoutStillFails() {
        val transport = AthenaNavClient.Transport { _, _, _ ->
            AthenaNavClient.Response(200,
                """{"error":{"code":-32000,"message":"TimeoutError"}}""")
        }
        val result = AthenaNavClient(transport).setDestination(
            "eac975435989ec34", "jwt-token", 33.66, -112.12)
        assertFalse(result.ok)
        assertEquals("TimeoutError", result.rpcMessage)
    }
    @Test fun waitingEtaTextHonestReasons() {
        val waitingNoFix = AthenaNavSyncPolicy.Snapshot(
            phase = AthenaNavSyncPolicy.Phase.WAITING, gpsFix = false)
        assertEquals("Waiting for comma guidance",
            waitingNoFix.etaWaitingText(true, true).first)
        assertEquals("Comma GPS no fix yet",
            waitingNoFix.etaWaitingText(true, true).second)
        val waitingFix = waitingNoFix.copy(gpsFix = true)
        assertEquals("Comma route not ready yet",
            waitingFix.etaWaitingText(true, true).second)
    }
    @Test fun etaWaitingTextDestinationInIdleClearedOffline() {
        // Review HIGH 1: just-tapped dest never reads
        // "no destination" / "GPS no fix".
        for (phase in listOf(AthenaNavSyncPolicy.Phase.IDLE,
                AthenaNavSyncPolicy.Phase.CLEARED)) {
            val s = AthenaNavSyncPolicy.Snapshot(
                phase = phase, gpsFix = true)
            assertEquals("Sending destination to comma…",
                s.etaWaitingText(hasDestination = true,
                    athenaOnline = true).second)
            assertEquals("Comma offline or not yet responding",
                s.etaWaitingText(hasDestination = true,
                    athenaOnline = false).second)
        }
        // No dest: IDLE keeps the honest no-destination text.
        val idle = AthenaNavSyncPolicy.Snapshot(
            phase = AthenaNavSyncPolicy.Phase.IDLE, gpsFix = true)
        assertEquals("Location live, no destination",
            idle.etaWaitingText(hasDestination = false,
                athenaOnline = true).second)
    }
    @Test fun getMessageGenericTimeoutsStillFail() {
        // Review 4/10: only exact -32000 TimeoutError is
        // not-publishing; bridge timeouts / other RPC
        // errors stay failures (no fake fresh contact).
        fun result(body: String) = AthenaNavClient(
            AthenaNavClient.Transport { _, _, _ ->
                AthenaNavClient.Response(200, body)
            }).getMessage(
                "eac975435989ec34", "jwt-token", "navInstruction", 2000)
        for (body in listOf(
            "{\"error\":{\"code\":-32000,\"message\":\"timed out\"}}",
            "{\"error\":{\"code\":-32000,\"message\":\"gateway timeout\"}}",
            "{\"error\":{\"code\":0,\"message\":\"TimeoutError\"}}",
            "{\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}",
            "{\"error\":{\"code\":-32000,\"message\":\"not online\"}}"
        )) {
            val r = result(body)
            assertFalse(body, r.ok)
            assertFalse(body, r.serviceNotPublishing)
        }
    }


}

class Bugfix128ExternalCommaGateTest {
    private fun routingSnap(sig: Int = 12345, remainM: Double? = 3.0,
        endLat: Double = 33.6) = AthenaNavSyncPolicy.Snapshot(
        phase = AthenaNavSyncPolicy.Phase.ROUTING,
        maneuverText = "Your destination is on the left",
        distanceRemainingM = remainM, timeRemainingS = 60.0,
        routePoints = 2, routeSignature = sig,
        routeCoordinates = listOf(
            GpsPosition(33.599, -112.1, hasFix = true),
            GpsPosition(endLat, -112.1, hasFix = true)),
        gpsFix = true)

    @Test fun unconfirmedExternalSuppressedUntilConfirmed() {
        val gate = ExternalCommaDestinationGate()
        val snap = routingSnap()
        assertTrue(gate.onSnapshot(snap, false)!!.contains("suppressed"))
        assertEquals(12345, gate.pendingOffer!!.signature)
        assertFalse(gate.isConfirmed(snap))
        assertTrue(gate.confirm(12345, snap.routeCoordinates.last()))
        assertNull(gate.pendingOffer)
        assertTrue(gate.isConfirmed(snap))
    }
    @Test fun localDestinationResumesWithoutPrompt() {
        val gate = ExternalCommaDestinationGate()
        assertNull(gate.onSnapshot(routingSnap(), true))
        assertNull(gate.pendingOffer)
    }
    @Test fun signatureZeroFailClosed() {
        val gate = ExternalCommaDestinationGate()
        gate.onSnapshot(routingSnap(sig = 0), false)
        assertTrue(gate.pendingOffer!!.signature != 0)
    }
    @Test fun dismissedSameEndpointRestartReprompts() {
        val gate = ExternalCommaDestinationGate()
        val old = routingSnap(sig = 555, remainM = 100.0)
        gate.onSnapshot(old, false); gate.dismiss(555, 100.0)
        gate.onSnapshot(old, false); assertNull(gate.pendingOffer)
        gate.onSnapshot(routingSnap(sig = 555, remainM = 4000.0), false)
        assertEquals(555, gate.pendingOffer!!.signature)
        gate.dismiss(555, 4000.0)
        gate.onSnapshot(AthenaNavSyncPolicy.Snapshot(
            phase = AthenaNavSyncPolicy.Phase.CLEARED), false)
        gate.onSnapshot(old, false)
        assertEquals(555, gate.pendingOffer!!.signature)
    }
    @Test fun clearFailureKeepsSuppressed() {
        val gate = ExternalCommaDestinationGate()
        val snap = routingSnap(sig = 321, remainM = 50.0)
        gate.onSnapshot(snap, false); gate.beginClear(321, 50.0)
        assertNull(gate.pendingOffer)
        gate.finishClear(321, ok = false)
        gate.onSnapshot(snap, false)
        assertNull(gate.pendingOffer)
        assertFalse(gate.isConfirmed(snap))
    }
    @Test fun stoppedPreservesDismissedUntilCommaClears() {
        val gate = ExternalCommaDestinationGate()
        val snap = routingSnap(sig = 999, remainM = 50.0)
        gate.onSnapshot(snap, false); gate.beginClear(999, 50.0)
        gate.onSnapshot(AthenaNavSyncPolicy.Snapshot(
            phase = AthenaNavSyncPolicy.Phase.STOPPED), false)
        gate.finishClear(999, ok = true)
        gate.onSnapshot(snap, false)
        assertNull(gate.pendingOffer)
        gate.onSnapshot(AthenaNavSyncPolicy.Snapshot(
            phase = AthenaNavSyncPolicy.Phase.CLEARED), false)
        gate.onSnapshot(snap, false)
        assertEquals(999, gate.pendingOffer!!.signature)
    }
    @Test fun athenaFreshnessBands() {
        val t = StaleDataPolicy.Transport.ATHENA
        assertEquals(StaleDataPolicy.Band.LIVE_NOW,
            StaleDataPolicy.band(4_999L, t))
        assertEquals(StaleDataPolicy.Band.LIVE,
            StaleDataPolicy.band(10_000L, t))
        assertFalse(StaleDataPolicy.isStale(12_000L, t))
        assertEquals(StaleDataPolicy.Band.STALE,
            StaleDataPolicy.band(30_000L, t))
        assertEquals(StaleDataPolicy.Band.OFFLINE,
            StaleDataPolicy.band(180_000L, t))
    }
}
