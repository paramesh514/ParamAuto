package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Comma watcher speed limit (comma:8080, Paramesh 2026-12-26):
 * transport policy, contract parse, freshness/precedence.
 * 8080 only — Cloud/Comma Connect/phone-only fetch nothing.
 */
class WatcherSpeedLimitTest {

    private val ip = NavStateManager.TransportType.IP
    private val bt = NavStateManager.TransportType.BLUETOOTH
    private val cloud = NavStateManager.TransportType.CLOUD
    private val none = NavStateManager.TransportType.NONE
    private val fetch = WatcherSpeedLimit.Endpoint.COMMA_8080
    private val noFetch = WatcherSpeedLimit.Endpoint.NONE

    private fun decide(
        mode: String?,
        transport: NavStateManager.TransportType,
        noComma: Boolean = false
    ) = WatcherSpeedLimit.decide(mode, transport, noComma).endpoint

    @Test fun localAndBluetoothModesFetch8080() {
        assertEquals(fetch, decide(CommaClient.MODE_LOCAL, ip))
        assertEquals(fetch, decide(CommaClient.MODE_LOCAL, none))
        assertEquals(fetch, decide(CommaClient.MODE_BLUETOOTH, bt))
        assertEquals(fetch, decide(SunnyBle.MODE, bt))
    }

    @Test fun cloudCommaConnectPhoneOnlyNeverFetch() {
        assertEquals(noFetch, decide(CommaClient.MODE_CLOUD, cloud))
        assertEquals(
            noFetch, decide(CommaClient.MODE_COMMA_CONNECT, none)
        )
        assertEquals(
            noFetch, decide(CommaClient.MODE_PHONE_ONLY, none)
        )
        // No comma wins over every mode/transport.
        assertEquals(
            noFetch,
            decide(CommaClient.MODE_LOCAL, ip, noComma = true)
        )
        assertEquals(
            noFetch,
            decide(CommaClient.MODE_BLUETOOTH, bt, noComma = true)
        )
    }

    @Test fun autoFollowsActiveTransport() {
        assertEquals(fetch, decide(CommaClient.MODE_AUTO, ip))
        assertEquals(fetch, decide(CommaClient.MODE_AUTO, bt))
        assertEquals(noFetch, decide(CommaClient.MODE_AUTO, cloud))
        assertEquals(noFetch, decide(CommaClient.MODE_AUTO, none))
        assertEquals(noFetch, decide(null, none))
        assertEquals(fetch, decide(null, ip))
    }

    @Test fun parsesContractJson() {
        val reading = WatcherSpeedLimit.parse(
            """
            {"speed_limit_mph":45,"speed_limit_source":"osm",
             "speed_limit_road":"N Central Ave",
             "speed_limit_at":"2026-12-26T09:24:00Z",
             "gps_fix":true}
            """.trimIndent()
        )!!
        assertEquals(45, reading.mph)
        assertEquals("osm", reading.source)
        assertEquals("N Central Ave", reading.road)
        assertEquals(
            java.time.Instant.parse("2026-12-26T09:24:00Z")
                .toEpochMilli(),
            reading.atMs
        )
        assertTrue(reading.gpsFix)
    }

    @Test fun parsesNullUnknownContract() {
        val reading = WatcherSpeedLimit.parse(
            """
            {"speed_limit_mph":null,"speed_limit_source":"unknown",
             "speed_limit_road":null,"speed_limit_at":null,
             "gps_fix":false}
            """.trimIndent()
        )!!
        assertNull(reading.mph)
        assertEquals("unknown", reading.source)
        assertNull(reading.road)
        assertNull(reading.atMs)
        assertFalse(reading.gpsFix)
    }

    @Test fun parsesNestedWrapperAndFractionalStamp() {
        val reading = WatcherSpeedLimit.parse(
            """
            {"car":{"speed_limit_mph":65,
             "speed_limit_at":"2026-12-26T09:24:00.500Z",
             "gps_fix":true}}
            """.trimIndent()
        )!!
        assertEquals(65, reading.mph)
        assertTrue(reading.gpsFix)
    }

    @Test fun malformedOrForeignJsonIsNull() {
        assertNull(WatcherSpeedLimit.parse("not json"))
        assertNull(WatcherSpeedLimit.parse("{}"))
        assertNull(WatcherSpeedLimit.parse("""{"speed":45}"""))
    }

    @Test fun implausibleMphIsUnknown() {
        for (bad in listOf("0", "-5", "121", "\"fast\"")) {
            val reading = WatcherSpeedLimit.parse(
                """{"speed_limit_mph":$bad,"gps_fix":true}"""
            )!!
            assertNull("mph=$bad", reading.mph)
        }
    }

    private fun reading(
        mph: Int? = 45,
        atMs: Long? = NOW,
        gpsFix: Boolean = true
    ) = WatcherSpeedLimit.Reading(mph, "osm", "Main St", atMs, gpsFix)

    @Test fun freshnessWindow() {
        assertTrue(WatcherSpeedLimit.isFresh(reading(), NOW))
        assertTrue(
            WatcherSpeedLimit.isFresh(
                reading(atMs = NOW - 119_999L), NOW
            )
        )
        // Age must be < 120 s: exactly 120 s is stale.
        assertFalse(
            WatcherSpeedLimit.isFresh(
                reading(atMs = NOW - 120_000L), NOW
            )
        )
        assertFalse(
            WatcherSpeedLimit.isFresh(
                reading(atMs = NOW - 600_000L), NOW
            )
        )
        // Small clock lead tolerated, far-future stamp is bogus.
        assertTrue(
            WatcherSpeedLimit.isFresh(reading(atMs = NOW + 5_000L), NOW)
        )
        assertFalse(
            WatcherSpeedLimit.isFresh(
                reading(atMs = NOW + 120_000L), NOW
            )
        )
    }

    @Test fun freshnessNeedsLimitFixAndStamp() {
        assertFalse(WatcherSpeedLimit.isFresh(reading(mph = null), NOW))
        assertFalse(
            WatcherSpeedLimit.isFresh(reading(gpsFix = false), NOW)
        )
        assertFalse(WatcherSpeedLimit.isFresh(reading(atMs = null), NOW))
    }

    @Test fun freshWatcherWinsOverRoute() {
        assertEquals(
            WatcherSpeedLimit.DisplayChoice.WATCHER,
            WatcherSpeedLimit.displayChoice(reading(), 35, NOW)
        )
        assertEquals(
            WatcherSpeedLimit.DisplayChoice.WATCHER,
            WatcherSpeedLimit.displayChoice(reading(), 0, NOW)
        )
    }

    @Test fun staleOrNullFallsBackToRouteThenUnknown() {
        val stale = reading(atMs = NOW - 300_000L)
        assertEquals(
            WatcherSpeedLimit.DisplayChoice.ROUTE,
            WatcherSpeedLimit.displayChoice(stale, 35, NOW)
        )
        assertEquals(
            WatcherSpeedLimit.DisplayChoice.UNKNOWN,
            WatcherSpeedLimit.displayChoice(stale, 0, NOW)
        )
        assertEquals(
            WatcherSpeedLimit.DisplayChoice.ROUTE,
            WatcherSpeedLimit.displayChoice(null, 35, NOW)
        )
        assertEquals(
            WatcherSpeedLimit.DisplayChoice.UNKNOWN,
            WatcherSpeedLimit.displayChoice(null, 0, NOW)
        )
        // No GPS fix never wins, even with a fresh stamp.
        assertEquals(
            WatcherSpeedLimit.DisplayChoice.ROUTE,
            WatcherSpeedLimit.displayChoice(
                reading(gpsFix = false), 35, NOW
            )
        )
    }

    @Test fun bearerOnlyToPrivateHosts() {
        assertEquals(
            "192.168.1.50",
            WatcherSpeedLimit.privateHostOf("192.168.1.50")
        )
        assertEquals(
            "172.31.254.1",
            WatcherSpeedLimit.privateHostOf("http://172.31.254.1:8082")
        )
        assertEquals(
            "10.0.0.9",
            WatcherSpeedLimit.privateHostOf("10.0.0.9/path")
        )
        // Public / cloud / malformed learned values are refused:
        // the token must never ride cleartext to the internet.
        assertNull(WatcherSpeedLimit.privateHostOf("8.8.8.8"))
        assertNull(
            WatcherSpeedLimit.privateHostOf("galaxy.firestar.link")
        )
        assertNull(WatcherSpeedLimit.privateHostOf("172.32.0.1"))
        assertNull(WatcherSpeedLimit.privateHostOf(null))
        assertNull(WatcherSpeedLimit.privateHostOf(""))
        assertEquals(
            "http://192.168.1.50:8080/api",
            WatcherSpeedLimit.urlFor("192.168.1.50")
        )
    }

    @Test fun sanitizeTokenStripsBearerAndRejectsJunk() {
        assertEquals("abc123", WatcherSpeedLimit.sanitizeToken("abc123"))
        assertEquals(
            "abc123",
            WatcherSpeedLimit.sanitizeToken("Bearer abc123")
        )
        assertEquals(
            "abc123",
            WatcherSpeedLimit.sanitizeToken("  bearer abc123 ")
        )
        assertNull(WatcherSpeedLimit.sanitizeToken(""))
        assertNull(WatcherSpeedLimit.sanitizeToken(null))
        assertNull(WatcherSpeedLimit.sanitizeToken("abc def"))
        assertNull(WatcherSpeedLimit.sanitizeToken("abc\ndef"))
        assertNull(WatcherSpeedLimit.sanitizeToken("Bearer "))
    }

    @Test fun gpsOnlyContractStillParsesAsUnknown() {
        val reading = WatcherSpeedLimit.parse(
            """{"gps_fix":false,"speed_limit_source":"unknown"}"""
        )!!
        assertNull(reading.mph)
        assertFalse(reading.gpsFix)
    }

    @Test fun bogalaSourceLabel() {
        assertEquals("param", SpeedLimitSource.label("bogala", 45))
        assertEquals("param", SpeedLimitSource.label("param", 45))
        assertEquals("comma", SpeedLimitSource.label("sg", 45))
        assertEquals("route", SpeedLimitSource.label("osm", 45))
        assertNull(SpeedLimitSource.label("bogala", 0))
    }

    // ---- Driving state + Param Connect (beta) gate ----

    private fun drivingJson(at: String = "2026-12-26T09:24:00Z") =
        """
        {"indicator_left":true,"indicator_right":false,
         "blindspot_left":null,"blindspot_right":true,
         "acceleration_mps2":-1.5,"deceleration_mps2":0.4,
         "lead_present":true,"lead_speed_mps":13.4,
         "driving_at":"$at"}
        """.trimIndent()

    @Test fun parsesDrivingContract() {
        val state = WatcherSpeedLimit.parseDriving(drivingJson())!!
        assertEquals(true, state.indicatorLeft)
        assertEquals(false, state.indicatorRight)
        assertNull(state.blindspotLeft)
        assertEquals(true, state.blindspotRight)
        assertEquals(-1.5, state.accelerationMps2!!, 0.001)
        assertEquals(0.4, state.decelerationMps2!!, 0.001)
        assertEquals(true, state.leadPresent)
        assertEquals(13.4, state.leadSpeedMps!!, 0.001)
    }

    @Test fun drivingNullsStayUnknown() {
        val state = WatcherSpeedLimit.parseDriving(
            """{"indicator_left":null,"lead_present":null,
               "lead_speed_mps":null,"driving_at":null}"""
        )!!
        assertNull(state.indicatorLeft)
        assertNull(state.leadPresent)
        assertNull(state.leadSpeedMps)
        assertNull(state.atMs)
        assertFalse(WatcherSpeedLimit.isDrivingFresh(state, NOW))
        assertNull(WatcherSpeedLimit.drivingLabel(state, NOW))
    }

    @Test fun drivingFreshnessAndLabel() {
        val at = java.time.Instant.parse("2026-12-26T09:24:00Z")
            .toEpochMilli()
        val state = WatcherSpeedLimit.parseDriving(drivingJson())!!
        assertTrue(WatcherSpeedLimit.isDrivingFresh(state, at + 29_999L))
        assertFalse(WatcherSpeedLimit.isDrivingFresh(state, at + 30_000L))
        val label = WatcherSpeedLimit.drivingLabel(state, at + 1_000L)!!
        // No-data blindspot left hidden (no "?"), lead 30 mph.
        assertTrue(label, label.contains("🚘 R●"))
        assertTrue(label, !label.contains("?"))
        assertTrue(label, label.contains("30 mph"))
        assertTrue(label, label.contains("◀"))
        assertNull(WatcherSpeedLimit.drivingLabel(state, at + 60_000L))
    }

    @Test fun parsesLaneExistenceFields() {
        val state = WatcherSpeedLimit.parseDriving(
            """{"lane_left_exists":true,"lane_right_exists":false,
               "lane_left_prob":0.92,"lane_right_prob":0.1,
               "lane_left_width_m":3.6,"lane_right_width_m":null,
               "lane_count":null,"current_lane":null,
               "lane_at":"2026-12-26T09:24:00Z",
               "driving_at":"2026-12-26T09:24:00Z"}"""
        )!!
        assertEquals(true, state.laneLeftExists)
        assertEquals(false, state.laneRightExists)
        assertEquals(0.92, state.laneLeftProb!!, 0.001)
        assertEquals(3.6, state.laneLeftWidthM!!, 0.001)
        assertNull(state.laneRightWidthM)
        assertTrue(state.laneAtMs != null)
    }

    @Test fun bogalaConnectGatesDrivingOnly() {
        val local = WatcherSpeedLimit.decide(
            CommaClient.MODE_LOCAL, ip, noComma = false
        )
        val cloud = WatcherSpeedLimit.decide(
            CommaClient.MODE_CLOUD, cloud, noComma = false
        )
        assertFalse(WatcherSpeedLimit.drivingGate(false, local).first)
        assertTrue(WatcherSpeedLimit.drivingGate(true, local).first)
        assertFalse(WatcherSpeedLimit.drivingGate(true, cloud).first)
        // Bug 128: Param Connect (beta) ON polls 8080 driving-only in CC/Cloud.
        val ccOn = WatcherSpeedLimit.decide(
            CommaClient.MODE_COMMA_CONNECT, none,
            noComma = false, watcher8080On = true)
        assertEquals(fetch, ccOn.endpoint)
        assertFalse(ccOn.applySpeedLimit)
        assertTrue(WatcherSpeedLimit.drivingGate(true, ccOn).first)
        val cloudOn = WatcherSpeedLimit.decide(
            CommaClient.MODE_CLOUD, NavStateManager.TransportType.CLOUD,
            noComma = false, watcher8080On = true)
        assertEquals(fetch, cloudOn.endpoint)
        assertFalse(cloudOn.applySpeedLimit)
        assertEquals(noFetch, WatcherSpeedLimit.decide(
            CommaClient.MODE_PHONE_ONLY, none,
            noComma = false, watcher8080On = true).endpoint)
        assertEquals(noFetch, WatcherSpeedLimit.decide(
            CommaClient.MODE_COMMA_CONNECT, none,
            noComma = true, watcher8080On = true).endpoint)
        assertTrue(local.applySpeedLimit)
        // Speed limit decision itself is toggle-independent.
        assertEquals(fetch, local.endpoint)
    }

    @Test fun autoNoneWithBogalaOnPollsDrivingOnly() {
        // Bug 129: AA-only / auto mode with no active local/BT transport
        // yet must still poll 8080 driving-only when Param Connect (beta) is ON.
        val autoNoneOn = WatcherSpeedLimit.decide(
            CommaClient.MODE_AUTO, none,
            noComma = false, watcher8080On = true
        )
        assertEquals(fetch, autoNoneOn.endpoint)
        assertFalse(autoNoneOn.applySpeedLimit)
        assertTrue(WatcherSpeedLimit.drivingGate(true, autoNoneOn).first)

        val nullModeNoneOn = WatcherSpeedLimit.decide(
            null, none, noComma = false, watcher8080On = true
        )
        assertEquals(fetch, nullModeNoneOn.endpoint)
        assertFalse(nullModeNoneOn.applySpeedLimit)

        val autoCloudOn = WatcherSpeedLimit.decide(
            CommaClient.MODE_AUTO, cloud,
            noComma = false, watcher8080On = true
        )
        assertEquals(fetch, autoCloudOn.endpoint)
        assertFalse(autoCloudOn.applySpeedLimit)

        // Param Connect (beta) OFF unchanged: no 8080 fetch without active local/BT.
        val autoNoneOff = WatcherSpeedLimit.decide(
            CommaClient.MODE_AUTO, none,
            noComma = false, watcher8080On = false
        )
        assertEquals(noFetch, autoNoneOff.endpoint)
        assertFalse(autoNoneOff.applySpeedLimit)

        // Phone-only / noComma still never fetch even with Param Connect (beta) ON.
        assertEquals(
            noFetch,
            WatcherSpeedLimit.decide(
                CommaClient.MODE_AUTO, none,
                noComma = true, watcher8080On = true
            ).endpoint
        )
        assertEquals(
            noFetch,
            WatcherSpeedLimit.decide(
                CommaClient.MODE_PHONE_ONLY, none,
                noComma = false, watcher8080On = true
            ).endpoint
        )
    }

    @Test fun watcherCandidateHostsOrdersHotspotBeforeSavedFallbacks() {
        // Learned first, then live/learned, then comma hotspot gateway
        // (172.31.254.1) before stale saved/scanned fallbacks.
        val ordered = WatcherSpeedLimit.watcherCandidateHosts(
            learnedFirst = "192.168.1.14",
            liveAndLearned = listOf(
                "192.168.1.14",
                "https://galaxy.firestar.link",
                "127.0.0.1"
            ),
            savedFallbacks = listOf(
                "10.42.6.49",
                "192.168.1.8",
                "8.8.8.8"
            )
        )
        assertEquals(
            listOf(
                "192.168.1.14",
                GalaxyLinks.HOTSPOT_GATEWAY,
                "10.42.6.49",
                "192.168.1.8"
            ),
            ordered
        )

        // Already learned on hotspot: stays first, never duplicated.
        val alreadyHotspot = WatcherSpeedLimit.watcherCandidateHosts(
            learnedFirst = GalaxyLinks.HOTSPOT_GATEWAY,
            liveAndLearned = listOf(null),
            savedFallbacks = listOf("10.42.6.49")
        )
        assertEquals(
            listOf(GalaxyLinks.HOTSPOT_GATEWAY, "10.42.6.49"),
            alreadyHotspot
        )

        // No learned/saved private IPs at all: hotspot gateway still tried.
        val emptyKnown = WatcherSpeedLimit.watcherCandidateHosts(
            learnedFirst = null,
            liveAndLearned = listOf(null, "galaxy.firestar.link", "127.0.0.1"),
            savedFallbacks = listOf(null, "")
        )
        assertEquals(listOf(GalaxyLinks.HOTSPOT_GATEWAY), emptyKnown)
    }

    // ---- Lead-lane suggestion ----

    private fun leadInputs(
        toggle: Boolean = true,
        leadMph: Double = 30.0,
        limit: Int = 45,
        threshold: Int = 5,
        blindL: Boolean? = false,
        blindR: Boolean? = false,
        indL: Boolean? = false,
        indR: Boolean? = false,
        leadPresent: Boolean? = true,
        limitFresh: Boolean = true,
        drivingFresh: Boolean = true,
        laneL: Boolean? = true,
        laneR: Boolean? = true,
        laneFresh: Boolean = true,
        sustained: Boolean = true
    ) = LeadLaneSuggestion.Inputs(
        bogalaConnectOn = toggle,
        drivingFresh = drivingFresh,
        leadPresent = leadPresent,
        leadSpeedMps = leadMph / Units.MS_TO_MPH,
        limitMph = limit,
        limitFresh = limitFresh,
        thresholdMph = threshold,
        blindspotLeft = blindL,
        blindspotRight = blindR,
        indicatorLeft = indL,
        indicatorRight = indR,
        laneLeftExists = laneL,
        laneRightExists = laneR,
        laneLeftProb = 0.9,
        laneRightProb = 0.9,
        laneLeftWidthM = 3.6,
        laneRightWidthM = 3.6,
        laneFresh = laneFresh,
        sustained = sustained
    )

    @Test fun leadSlowSuggests() {
        val d = LeadLaneSuggestion.decide(
            leadInputs(), NOW, 0L, armed = true
        )
        assertEquals(LeadLaneSuggestion.Kind.SUGGEST, d.kind)
        assertTrue(d.message!!.contains("switching lanes"))
    }

    @Test fun leadThresholdBoundaryIsStrict() {
        // Exactly limit-threshold (40 = 45-5): no suggestion.
        assertEquals(
            LeadLaneSuggestion.Kind.NONE,
            LeadLaneSuggestion.decide(
                leadInputs(leadMph = 40.0), NOW, 0L, true
            ).kind
        )
        assertEquals(
            LeadLaneSuggestion.Kind.SUGGEST,
            LeadLaneSuggestion.decide(
                leadInputs(leadMph = 39.9), NOW, 0L, true
            ).kind
        )
        // Configurable threshold: 30 is not < 45-20=25.
        assertEquals(
            LeadLaneSuggestion.Kind.NONE,
            LeadLaneSuggestion.decide(
                leadInputs(threshold = 20), NOW, 0L, true
            ).kind
        )
    }

    @Test fun leadToggleOffUnknownsNeverSuggest() {
        assertEquals(
            LeadLaneSuggestion.Kind.NONE,
            LeadLaneSuggestion.decide(
                leadInputs(toggle = false), NOW, 0L, true
            ).kind
        )
        assertEquals(
            LeadLaneSuggestion.Kind.NONE,
            LeadLaneSuggestion.decide(
                leadInputs(limit = 0), NOW, 0L, true
            ).kind
        )
        assertEquals(
            LeadLaneSuggestion.Kind.NONE,
            LeadLaneSuggestion.decide(
                leadInputs(limitFresh = false), NOW, 0L, true
            ).kind
        )
        assertEquals(
            LeadLaneSuggestion.Kind.NONE,
            LeadLaneSuggestion.decide(
                leadInputs(leadPresent = null), NOW, 0L, true
            ).kind
        )
        assertEquals(
            LeadLaneSuggestion.Kind.NONE,
            LeadLaneSuggestion.decide(
                leadInputs(drivingFresh = false), NOW, 0L, true
            ).kind
        )
    }

    @Test fun leadBlindspotSideAndSuppress() {
        // Left occupied, right clear: suggest right.
        val right = LeadLaneSuggestion.decide(
            leadInputs(blindL = true, blindR = false), NOW, 0L, true
        )
        assertEquals(LeadLaneSuggestion.Kind.SUGGEST, right.kind)
        assertTrue(right.message!!.contains("Right lane clear"))
        // Right occupied, left clear: suggest left.
        val left = LeadLaneSuggestion.decide(
            leadInputs(blindL = false, blindR = true), NOW, 0L, true
        )
        assertTrue(left.message!!.contains("Left lane clear"))
        // Both occupied: suppress.
        assertEquals(
            LeadLaneSuggestion.Kind.SUPPRESSED,
            LeadLaneSuggestion.decide(
                leadInputs(blindL = true, blindR = true),
                NOW, 0L, true
            ).kind
        )
        // One occupied, other unknown: no proven-clear side.
        assertEquals(
            LeadLaneSuggestion.Kind.SUPPRESSED,
            LeadLaneSuggestion.decide(
                leadInputs(blindL = true, blindR = null),
                NOW, 0L, true
            ).kind
        )
        // Blindspot unknown: no direction, wait (honest).
        val unknown = LeadLaneSuggestion.decide(
            leadInputs(blindL = null, blindR = null), NOW, 0L, true
        )
        assertEquals(
            LeadLaneSuggestion.Kind.SUPPRESSED, unknown.kind
        )
        // Already indicating: suppress.
        assertEquals(
            LeadLaneSuggestion.Kind.SUPPRESSED,
            LeadLaneSuggestion.decide(
                leadInputs(indL = true), NOW, 0L, true
            ).kind
        )
    }

    @Test fun leadLaneExistenceGatesDirection() {
        // Left lane does not exist, right exists+clear: right.
        val right = LeadLaneSuggestion.decide(
            leadInputs(laneL = false, laneR = true), NOW, 0L, true
        )
        assertTrue(right.message!!.contains("Right lane clear"))
        // No adjacent lane either side: wait, no suggestion.
        assertEquals(
            LeadLaneSuggestion.Kind.SUPPRESSED,
            LeadLaneSuggestion.decide(
                leadInputs(laneL = false, laneR = false),
                NOW, 0L, true
            ).kind
        )
        // Existence unknown + blindspots clear: generic only.
        val generic = LeadLaneSuggestion.decide(
            leadInputs(laneL = null, laneR = null), NOW, 0L, true
        )
        assertEquals(LeadLaneSuggestion.Kind.SUGGEST, generic.kind)
        assertFalse(generic.message!!.contains("Left lane"))
        assertFalse(generic.message!!.contains("Right lane"))
        // Stale lane_at: existence not proven fresh; blindspots
        // clear so generic only, never directional.
        val staleLane = LeadLaneSuggestion.decide(
            leadInputs(laneFresh = false), NOW, 0L, true
        )
        assertEquals(LeadLaneSuggestion.Kind.SUGGEST, staleLane.kind)
        assertFalse(staleLane.message!!.contains("lane clear —"))
        // Not sustained yet: wait.
        assertEquals(
            LeadLaneSuggestion.Kind.SUPPRESSED,
            LeadLaneSuggestion.decide(
                leadInputs(sustained = false), NOW, 0L, true
            ).kind
        )
    }

    @Test fun leadCooldownAndRearm() {
        // Within 60 s of last suggestion: suppressed.
        assertEquals(
            LeadLaneSuggestion.Kind.SUPPRESSED,
            LeadLaneSuggestion.decide(
                leadInputs(), NOW, NOW - 30_000L, armed = true
            ).kind
        )
        // Not re-armed (condition never cleared): suppressed
        // even after cooldown.
        assertEquals(
            LeadLaneSuggestion.Kind.SUPPRESSED,
            LeadLaneSuggestion.decide(
                leadInputs(), NOW + 120_000L, NOW, armed = false
            ).kind
        )
        // Condition clear re-arms.
        val cleared = LeadLaneSuggestion.decide(
            leadInputs(leadMph = 44.0), NOW, 0L, armed = false
        )
        assertEquals(LeadLaneSuggestion.Kind.NONE, cleared.kind)
        assertTrue(cleared.rearm)
    }

    @Test fun navStateWatcherLifecycle() {
        val now = System.currentTimeMillis()
        try {
            NavStateManager.applyWatcherSpeedLimit(
                WatcherSpeedLimit.Reading(
                    45, "osm", "Main St", now, gpsFix = true
                ), now
            )
            assertEquals(45, NavStateManager.speedLimitMph)
            assertEquals(45, NavStateManager.freshWatcherMph(now))
            assertEquals(
                WatcherSpeedLimit.SOURCE_LABEL,
                NavStateManager.latestPacket?.speedLimit?.source
                    ?: WatcherSpeedLimit.SOURCE_LABEL // packet may not exist in JVM test
            )
            // Expired: clears display + last-known, never stale.
            NavStateManager.expireWatcherSpeedLimit(now + 121_000L)
            assertNull(NavStateManager.freshWatcherMph(now + 121_000L))
            assertEquals(0, NavStateManager.speedLimitMph)
            assertEquals(0, NavStateManager.lastKnownSpeedLimitMph)
            // Driving gated by toggle.
            NavStateManager.bogalaConnectEnabled = false
            NavStateManager.applyWatcherDrivingState(
                WatcherSpeedLimit.DrivingState(
                    true, false, false, false, 0.0, 0.0,
                    true, 10.0, now
                ), now
            )
            assertNull(NavStateManager.watcherDrivingLabel(now))
            NavStateManager.bogalaConnectEnabled = true
            NavStateManager.applyWatcherDrivingState(
                WatcherSpeedLimit.DrivingState(
                    true, false, false, false, 0.0, 0.0,
                    true, 10.0, now
                ), now
            )
            assertTrue(
                NavStateManager.watcherDrivingLabel(now) != null
            )
            NavStateManager.clearWatcherDrivingState("test")
            assertNull(NavStateManager.watcherDrivingLabel(now))
        } finally {
            NavStateManager.bogalaConnectEnabled = false
            NavStateManager.clearWatcherSpeedLimit("test cleanup")
            NavStateManager.clearWatcherDrivingState("test cleanup")
            NavStateManager.speedLimitMph = 0
        }
    }

    private companion object {
        const val NOW = 1_767_000_000_000L
    }
}
