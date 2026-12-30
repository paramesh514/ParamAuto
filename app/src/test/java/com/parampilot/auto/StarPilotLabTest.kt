package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** StarPilot lab slice contracts (testing c9e722c, 2026-12-29). */
class StarPilotLabTest {

    @Test
    fun experimentalFull() {
        val nav = StarPilotLab.parseExperimental(
            JSONObject(
                """{"enabled":true,"parked":true,"supported":true,"blindSpot":true}"""
            )
        )
        assertEquals(true, nav.enabled)
        assertTrue(nav.lines().any { it.contains("NavAutoDrive): yes") })
        assertTrue(nav.lines().any { it.contains("Blind-spot monitoring: yes") })
    }

    @Test
    fun experimentalUnknownCarStaysUnknown() {
        // Server sends null supported/blindSpot for an unknown car;
        // never report that as unsupported.
        val nav = StarPilotLab.parseExperimental(
            JSONObject(
                """{"enabled":false,"parked":true,"supported":null,"blindSpot":null}"""
            )
        )
        assertNull(nav.supported)
        assertNull(nav.blindSpot)
        assertTrue(nav.lines().any { it == "Car supported: unknown" })
    }

    @Test
    fun homeFullWithoutCoordinates() {
        val home = StarPilotLab.parseHome(
            JSONObject(
                """{"schemaVersion":1,"state":"parked",""" +
                    """"location":{"latitude":33.4,"longitude":-112.0,"live":true},""" +
                    """"trip":{"arrived":false,"remainingMeters":16093,"remainingSeconds":900},""" +
                    """"prediction":null,""" +
                    """"health":{"batteryVoltage":13.9,"cpuTempC":64.2,"freeGiB":40.0,"totalGiB":128.0},""" +
                    """"lastDrive":{"distanceMeters":16093.44,"complete":true}}"""
            )
        )
        assertEquals(1, home.schemaVersion)
        assertTrue(home.hasLocation)
        assertEquals(true, home.locationLive)
        assertFalse(home.hasPrediction)
        val text = home.lines().joinToString("\n")
        assertTrue(text.contains("10.0 mi · 15 min remaining"))
        assertTrue(text.contains("Battery: 13.9 V"))
        assertTrue(text.contains("Last drive: 10.0 mi"))
        // Coordinates never surface.
        assertFalse(text.contains("33.4"))
        assertFalse(text.contains("-112"))
    }

    @Test
    fun homeSparseAndPartial() {
        val home = StarPilotLab.parseHome(
            JSONObject(
                """{"schemaVersion":1,"state":null,"location":null,"trip":null,""" +
                    """"prediction":{"latitude":1,"longitude":2,"confidence":0.5},""" +
                    """"health":{},"lastDrive":{"distanceMeters":804.672,"complete":false}}"""
            )
        )
        assertNull(home.state)
        assertFalse(home.hasLocation)
        assertTrue(home.hasPrediction)
        val text = home.lines().joinToString("\n")
        assertTrue(text.contains("Location: none reported"))
        assertTrue(text.contains("Trip: none"))
        assertTrue(text.contains("(partial)"))
    }

    @Test
    fun homeNonFiniteHealthDropped() {
        val home = StarPilotLab.parseHome(
            JSONObject("""{"health":{"batteryVoltage":"NaN","cpuTempC":null}}""")
        )
        assertNull(home.batteryVoltage)
        assertNull(home.cpuTempC)
    }

    @Test
    fun zeroGAccentAndDefault() {
        assertEquals(
            "teal",
            StarPilotLab.parseZeroG(JSONObject("""{"accent":"teal"}""")).accent
        )
        assertNull(
            StarPilotLab.parseZeroG(JSONObject("""{"accent":null}""")).accent
        )
        assertTrue(
            StarPilotLab.parseZeroG(JSONObject("{}")).lines()
                .single().contains("default")
        )
    }

    @Test
    fun malformedTypesStayUnknown() {
        val nav = StarPilotLab.parseExperimental(
            JSONObject("""{"enabled":"yes","supported":"bad","blindSpot":1}""")
        )
        assertNull(nav.enabled)
        assertNull(nav.supported)
        assertNull(nav.blindSpot)
        val home = StarPilotLab.parseHome(
            JSONObject(
                """{"schemaVersion":"1","state":123,""" +
                    """"trip":{"remainingMeters":"abc","remainingSeconds":-5}}"""
            )
        )
        assertNull(home.schemaVersion)
        assertNull(home.state)
        assertNull(home.tripRemainingMeters)
        assertNull(home.tripRemainingSeconds)
        assertNull(
            StarPilotLab.parseZeroG(JSONObject("""{"accent":123}""")).accent
        )
    }

    @Test
    fun newerSchemaWarns() {
        val home = StarPilotLab.parseHome(JSONObject("""{"schemaVersion":2}"""))
        assertTrue(
            home.lines().first().contains("newer than this app understands")
        )
    }

    @Test
    fun edgeGuards() {
        assertNull(StarPilotLab.parseHome(JSONObject("""{"schemaVersion":0}""")).schemaVersion)
        assertNull(StarPilotLab.parseHome(JSONObject("""{"schemaVersion":1.5}""")).schemaVersion)
        val home = StarPilotLab.parseHome(
            JSONObject(
                """{"location":{},"health":{"batteryVoltage":-5},""" +
                    """"lastDrive":{"distanceMeters":-1},"prediction":false}"""
            )
        )
        assertFalse(home.hasLocation)
        assertNull(home.batteryVoltage)
        assertNull(home.lastDriveDistanceMeters)
        assertFalse(home.hasPrediction)
        val lastKnown = StarPilotLab.parseHome(
            JSONObject("""{"location":{"latitude":1,"longitude":2,"live":false}}""")
        )
        assertTrue(lastKnown.lines().any { it.contains("last known") })
        val present = StarPilotLab.parseHome(
            JSONObject("""{"location":{"latitude":1,"longitude":2}}""")
        )
        assertTrue(present.lines().any { it.contains("present (coordinates") })
        val cold = StarPilotLab.parseHome(
            JSONObject("""{"health":{"cpuTempC":-0.4,"freeGiB":-1,"totalGiB":0}}""")
        )
        assertTrue(cold.lines().any { it == "CPU: 0 °C" })
        assertFalse(cold.lines().any { it.contains("Storage") })
        val arrived = StarPilotLab.parseHome(
            JSONObject("""{"trip":{"arrived":true,"remainingMeters":100}}""")
        )
        assertTrue(arrived.lines().any { it == "Trip: arrived" })
    }

    @Test
    fun searchIndexAndPhoneOnlyWiring() {
        assertTrue(
            SettingsSearchIndex.entries.any { it.id == "starpilot_lab" }
        )
        assertTrue("starpilot_lab" in PhoneOnlyNav.COMMA_SETTING_IDS)
        assertFalse(PhoneOnlyNav.settingVisible("starpilot_lab", false))
        assertTrue(PhoneOnlyNav.settingVisible("starpilot_lab", true))
    }

    @Test
    fun sectionOutcomesHonest() {
        assertTrue(
            StarPilotLab.section("Home link", 404, null).lines
                .single().contains("Not on this StarPilot build")
        )
        assertTrue(
            StarPilotLab.section("Home link", 401, null).lines
                .single().contains("Sign in to Galaxy")
        )
        assertTrue(
            StarPilotLab.section("Home link", 403, null).lines
                .single().contains("local-only")
        )
        assertTrue(
            StarPilotLab.section("Home link", 200, null).lines
                .single().contains("Invalid response")
        )
        assertTrue(
            StarPilotLab.section("Home link", -1, null).lines
                .single().contains("did not answer")
        )
        assertEquals(
            listOf("ok"),
            StarPilotLab.section("Home link", 200, listOf("ok")).lines
        )
    }
}
