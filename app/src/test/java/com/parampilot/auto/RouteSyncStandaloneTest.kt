package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.android.geometry.LatLng

class RouteSyncStandaloneTest {

    private fun route(
        id: Int = 0,
        endLat: Double = 33.45,
        endLng: Double = -112.07,
        miles: Double = 10.0,
        min: Int = 20,
        midLat: Double = 33.40
    ) = RouteOption(
        id = id,
        // 21 points start -> mid -> end, like a real polyline, so
        // sampled-geometry comparison has points to sample.
        points = (0..20).map { i ->
            val f = i / 20.0
            if (f < 0.5) {
                LatLng(
                    33.35 + (midLat - 33.35) * (f * 2),
                    -112.10 + 0.01 * (f * 2)
                )
            } else {
                LatLng(
                    midLat + (endLat - midLat) * ((f - 0.5) * 2),
                    -112.09 + (endLng + 112.09) * ((f - 0.5) * 2)
                )
            }
        },
        durationMin = min,
        distanceMiles = miles,
        summary = "test"
    )

    private val dest = NavDestination("Office", "Office", 33.45, -112.07)

    @Test fun matchingRoutesInSync() {
        val r = RouteSync.compare(route(), dest, route(), dest)
        assertEquals(RouteSync.Status.IN_SYNC, r.status)
    }

    @Test fun noCommaRoute() {
        assertEquals(
            RouteSync.Status.NO_COMMA_ROUTE,
            RouteSync.compare(route(), dest, null, dest).status
        )
        assertEquals(
            RouteSync.Status.NO_COMMA_ROUTE,
            RouteSync.compare(
                route(), dest,
                route().copy(points = listOf(LatLng(33.45, -112.07))), dest
            ).status
        )
    }

    @Test fun destinationMismatch() {
        val other = NavDestination("Home", "Home", 33.60, -112.20)
        assertEquals(
            RouteSync.Status.MISMATCH,
            RouteSync.compare(route(), dest, route(), other).status
        )
    }

    @Test fun endpointMismatch() {
        assertEquals(
            RouteSync.Status.MISMATCH,
            RouteSync.compare(route(), dest, route(endLat = 33.50), dest).status
        )
    }

    @Test fun totalsMismatch() {
        assertEquals(
            RouteSync.Status.MISMATCH,
            RouteSync.compare(route(), dest, route(miles = 20.0, min = 45), dest).status
        )
    }

    @Test fun geometryMismatch() {
        // Same endpoints/totals, midpoint ~5.5 km away: other road.
        assertEquals(
            RouteSync.Status.MISMATCH,
            RouteSync.compare(route(), dest, route(midLat = 33.45), dest).status
        )
    }

    @Test fun smallDifferencesStillInSync() {
        val r = RouteSync.compare(
            route(), dest,
            route(endLat = 33.4505, miles = 10.4, min = 22), dest
        )
        assertEquals(RouteSync.Status.IN_SYNC, r.status)
    }

    @Test fun checkIntervalAndGates() {
        fun check(
            now: Long = 100_000L,
            last: Long = 0L,
            connected: Boolean = true,
            network: String? = "offline",
            link: String? = null,
            phoneOnly: Boolean = false,
            fed: Boolean = false
        ) = RouteSync.shouldCheck(
            now, last, connected, network, link, phoneOnly, fed,
            hasPhoneRoute = true, hasDestination = true
        )
        assertTrue(check())
        assertFalse(check(last = 90_000L)) // inside 30 s interval
        assertTrue(check(last = 60_000L))
        assertFalse(check(connected = false))
        assertFalse(check(network = "online")) // comma can route itself
        assertTrue(check(network = "online", fed = true))
        assertTrue(check(network = null, phoneOnly = true))
        assertTrue(check(network = "unknown", link = "none"))
        assertFalse(check(network = "unknown", link = "wifi"))
    }

    @Test fun standaloneWithoutComma() {
        assertTrue(
            PhoneOnlyNav.shouldNavigateStandalone(
                connectionMode = "auto",
                commaConnected = false, commaNetwork = null, phoneInternet = true, commaLink = null
            )
        )
        // No comma AND no phone internet: keep the queue path,
        // a standalone destination would silently get no route.
        assertFalse(
            PhoneOnlyNav.shouldNavigateStandalone(
                connectionMode = "auto",
                commaConnected = false, commaNetwork = null, phoneInternet = false, commaLink = null
            )
        )
        assertTrue(
            PhoneOnlyNav.shouldNavigateStandalone(
                connectionMode = "auto",
                commaConnected = true, commaNetwork = "offline", phoneInternet = true, commaLink = null
            )
        )
        assertFalse(
            PhoneOnlyNav.shouldNavigateStandalone(
                connectionMode = "auto",
                commaConnected = true, commaNetwork = "online", phoneInternet = true, commaLink = null
            )
        )
        assertTrue(
            PhoneOnlyNav.shouldNavigateStandalone(
                connectionMode = "auto",
                commaConnected = true, commaNetwork = "unknown",
                phoneInternet = true, commaLink = "none"
            )
        )
        assertFalse(
            PhoneOnlyNav.shouldNavigateStandalone(
                connectionMode = "auto",
                commaConnected = false, commaNetwork = null,
                phoneInternet = true, simulating = true, commaLink = null
            )
        )
    }

    @Test fun commaSettingsOnlyWhenConnected() {
        assertFalse(PhoneOnlyNav.commaSettingsVisible(false))
        assertTrue(PhoneOnlyNav.commaSettingsVisible(true))
        assertFalse(PhoneOnlyNav.settingVisible("software", false))
        assertFalse(PhoneOnlyNav.settingVisible("wifi_networks", false))
        assertTrue(PhoneOnlyNav.settingVisible("software", true))
        // Connection setup + phone settings stay standalone.
        assertTrue(PhoneOnlyNav.settingVisible("connection_mode", false))
        assertTrue(PhoneOnlyNav.settingVisible("phone_data", false))
        assertTrue(PhoneOnlyNav.settingVisible("map_keys", false))
    }

    @Test fun phoneSearchRunsStandaloneEvenIfToggleOff() {
        assertFalse(
            ConnectivityMatrix.useCommaSearch(
                ConnectivityMatrix.Scenario.COMMA_OFFLINE, usePhoneSearch = false
            )
        )
        assertTrue(
            ConnectivityMatrix.useCommaSearch(
                ConnectivityMatrix.Scenario.NORMAL, usePhoneSearch = false
            )
        )
    }

    @Test fun trimmedCommaRouteMidTripInSync() {
        // Past halfway: comma polyline trimmed to last 30%,
        // remaining totals 30% of phone's full totals.
        val phone = route()
        val comma = phone.copy(
            points = phone.points.drop(14),
            distanceMiles = 3.0, durationMin = 6
        )
        assertEquals(
            RouteSync.Status.IN_SYNC,
            RouteSync.compare(phone, dest, comma, dest).status
        )
    }

    @Test fun sparseVerticesSameRoadInSync() {
        // Identical straight road, comma vertices ~2.8 km apart:
        // point-to-segment must read ~0, not vertex distance.
        val phone = route().copy(points = (0..100).map {
            LatLng(33.35 + it * 0.001, -112.10 + it * 0.0003)
        }, distanceMiles = 10.0, durationMin = 20)
        val comma = phone.copy(points = listOf(
            phone.points[0], phone.points[50], phone.points[100]
        ))
        val d = RouteSync.sampledGeometryDeviationM(phone.points, comma.points)
        assertTrue("deviation $d", d < 50.0)
    }

    @Test fun commaLongerThanPhoneMismatch() {
        assertEquals(
            RouteSync.Status.MISMATCH,
            RouteSync.compare(route(), dest, route(miles = 16.0), dest).status
        )
    }

    @Test fun glitchFilterRejectsSpikeAcceptsRelocation() {
        val f = LocationGlitchFilter()
        assertTrue(f.accept(33.45, -112.07, 5.0, 20.0, 1_000L))
        // Normal travel ~20 m in 1 s.
        assertTrue(f.accept(33.45018, -112.07, 5.0, 20.0, 2_000L))
        // 5 km spike in 1 s at 20 m/s: rejected.
        assertFalse(f.accept(33.495, -112.07, 5.0, 20.0, 3_000L))
        // Back near true position: accepted, run cleared.
        assertTrue(f.accept(33.45036, -112.07, 5.0, 20.0, 4_000L))
        // Consistent relocation accepted on 3rd fix.
        assertFalse(f.accept(33.55, -112.07, 5.0, 20.0, 5_000L))
        assertFalse(f.accept(33.55018, -112.07, 5.0, 20.0, 6_000L))
        assertTrue(f.accept(33.55036, -112.07, 5.0, 20.0, 7_000L))
        // Invalid fixes rejected.
        assertFalse(f.accept(0.0, 0.0, 5.0, 0.0, 8_000L))
        assertFalse(f.accept(Double.NaN, -112.07, 5.0, 0.0, 9_000L))
    }

    @Test fun glitchFilterPoorAccuracyJump() {
        val f = LocationGlitchFilter()
        assertTrue(f.accept(33.45, -112.07, 5.0, 0.0, 1_000L))
        // 500 m jump, 200 m accuracy, stationary: rejected.
        assertFalse(f.accept(33.4545, -112.07, 200.0, 0.0, 2_000L))
    }

    @Test fun smoothTrackerPredictsAndDeadReckons() {
        val t = SmoothLocationTracker()
        val d0 = t.onFix(33.45, -112.07, 0.0, 20.0, nowMs = 1_000L)
        assertTrue(d0.accepted)
        // Accepted fix aims ahead (north) of the fix itself.
        val d1 = t.onFix(33.45018, -112.07, 0.0, 20.0, nowMs = 2_000L)
        assertTrue(d1.accepted)
        assertTrue(d1.latitude > 33.45018)
        // Spike rejected: dead-reckons near d1, no 5 km jump.
        val d2 = t.onFix(33.495, -112.07, 0.0, 20.0, nowMs = 3_000L)
        assertFalse(d2.accepted)
        assertTrue(d2.latitude > d1.latitude && d2.latitude < 33.451)
    }

    @Test fun commaColourDistinctFromPhone() {
        assertTrue(RouteSync.COMMA_ROUTE_COLOR != RouteSync.PHONE_ROUTE_COLOR)
        assertTrue(
            RouteSync.outOfSyncMessage("Office").contains("Out of sync")
        )
    }
}
