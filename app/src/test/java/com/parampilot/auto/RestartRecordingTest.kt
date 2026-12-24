package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Daily quick pair 2026-12-24: restart-needed banner
 * (GET /api/settings/restart-needs) + Recording & Uploads
 * settings page (mic / cabin camera), both native.
 */
class RestartRecordingTest {

    private fun state(json: String): RestartNeeds.State =
        RestartNeeds.parse(JSONObject(json))!!

    @Test
    fun parseFiltersBadItemsAndKeepsCarOn() {
        val s = state(
            """{"items":[
              {"kind":"comma","key":"RecordAudio","label":"Microphone Recording"},
              {"kind":"car","key":"AlphaLongitudinalEnabled","label":"Alpha longitudinal"},
              {"kind":"bogus","key":"X","label":"Nope"},
              {"kind":"comma","key":"Y","label":"  "}
            ],"carOn":false}"""
        )
        assertEquals(2, s.items.size)
        assertEquals(false, s.carOn)
        assertNull(RestartNeeds.parse(JSONObject("""{"carOn":true}""")))
        assertNull(RestartNeeds.parse(null))
        assertNull(state("""{"items":[],"carOn":null}""").carOn)
    }

    @Test
    fun linesMirrorWebGrouping() {
        // Car on: both lines, car first.
        val on = state(
            """{"items":[
              {"kind":"comma","key":"A","label":"Comma thing"},
              {"kind":"car","key":"B","label":"Car thing"}
            ],"carOn":true}"""
        )
        val lines = RestartNeeds.lines(on)
        assertEquals(listOf("car", "comma"), lines.map { it.kind })
        assertEquals("Restart car to apply settings:", lines[0].title)
        assertFalse(RestartNeeds.canRestart(on))
        assertEquals(
            "Park and switch the comma to Offroad to restart it.",
            RestartNeeds.commaNote(on)
        )

        // Parked: ordinary car items hide, Alpha stays visible.
        val parked = state(
            """{"items":[
              {"kind":"car","key":"B","label":"Car thing"},
              {"kind":"car","key":"AlphaLongitudinalEnabled","label":"Alpha"},
              {"kind":"comma","key":"A","label":"Comma thing"}
            ],"carOn":false}"""
        )
        val parkedLines = RestartNeeds.lines(parked)
        assertEquals("Applies at the next car start", parkedLines[0].title)
        assertEquals(listOf("Alpha"), parkedLines[0].items.map { it.label })
        assertTrue(RestartNeeds.canRestart(parked))
        assertNull(RestartNeeds.commaNote(parked))

        // Unknown carOn: no restart offered, waiting note.
        val unknown = state(
            """{"items":[{"kind":"comma","key":"A","label":"C"}],
               "carOn":null}"""
        )
        assertFalse(RestartNeeds.canRestart(unknown))
        assertTrue(
            RestartNeeds.commaNote(unknown)!!.contains("Waiting")
        )

        // Empty: no banner lines.
        assertTrue(
            RestartNeeds.lines(state("""{"items":[],"carOn":false}"""))
                .isEmpty()
        )
    }

    @Test
    fun restartBodyAndAcceptance() {
        val body = RestartNeeds.restartBody()
        assertEquals(setOf("action", "confirmed"), body.keys().asSequence().toSet())
        assertEquals("restart", body.getString("action"))
        assertTrue(body.getBoolean("confirmed"))
        assertTrue(
            RestartNeeds.restartAccepted(
                JSONObject("""{"restartRequested":true}""")
            )
        )
        assertFalse(
            RestartNeeds.restartAccepted(JSONObject("""{"ok":true}"""))
        )
        assertFalse(RestartNeeds.restartAccepted(null))
    }

    @Test
    fun journalLineCountsOnlyShown() {
        val parked = state(
            """{"items":[
              {"kind":"car","key":"B","label":"hidden while parked"},
              {"kind":"comma","key":"A","label":"C"}
            ],"carOn":false}"""
        )
        assertEquals(
            "restart-needs: car=0 comma=1 carOn=false",
            RestartNeeds.journalLine(parked)
        )
    }

    @Test
    fun strictCarOnAndNullFields() {
        // Non-boolean carOn must never read as confirmed-off.
        for (bad in listOf("\"false\"", "0", "\"yes\"", "{}")) {
            val s = state(
                "{\"items\":[{\"kind\":\"comma\",\"key\":\"A\"," +
                    "\"label\":\"C\"}],\"carOn\":$bad}"
            )
            assertNull(s.carOn)
            assertFalse(RestartNeeds.canRestart(s))
        }
        // JSON null label/key never surface as the text "null".
        val s = state(
            """{"items":[
              {"kind":"comma","key":null,"label":null},
              {"kind":"comma","key":"A","label":"Real"}
            ],"carOn":false}"""
        )
        assertEquals(listOf("Real"), s.items.map { it.label })
        assertEquals(
            "The comma did not accept the restart. Try again.",
            RestartNeeds.errorMessage(
                200, JSONObject("""{"restartRequested":false}""")
            )
        )
        assertEquals(
            "Park first",
            RestartNeeds.errorMessage(
                409, JSONObject("""{"error":"Park first"}""")
            )
        )
        assertTrue(
            RestartNeeds.errorMessage(-1, null)
                .contains("lost the connection")
        )
    }

    @Test
    fun starportEntryVisibleUnchanged() {
        val without = mapOf("sounds" to listOf("simple"))
        assertFalse(
            GalaxySettings.entryVisible("starport_options", without, "simple")
        )
        assertEquals(
            GalaxySettings.starportEntryVisible(without, "simple"),
            GalaxySettings.entryVisible("starport_options", without, "simple")
        )
        val with = mapOf("starport_options" to listOf("advanced"))
        assertEquals(
            GalaxySettings.starportEntryVisible(with, "simple"),
            GalaxySettings.entryVisible("starport_options", with, "simple")
        )
        assertTrue(
            GalaxySettings.entryVisible(
                "recording", mapOf("recording" to emptyList()), "simple"
            )
        )
    }

    @Test
    fun recordingPageInMenuOnceAndClassified() {
        val entries = GalaxySettings.SECTIONS.flatMap { it.second }
        val recording = entries.filter { it.id == "recording" }
        assertEquals(1, recording.size)
        assertEquals("Recording & Uploads", recording.single().title)
        assertTrue("recording" in GalaxySettings.GALAXY_PAGES)
        assertTrue(entries.all { it.id in GalaxySettings.GALAXY_PAGES })
    }

    @Test
    fun recordingEntryHiddenWhenCommaLacksPage() {
        // Hub map without recording = older comma: hide, no 404.
        val oldHub = mapOf("sounds" to listOf("simple"))
        assertFalse(
            GalaxySettings.entryVisible("recording", oldHub, "simple")
        )
        val newHub = mapOf("recording" to listOf("simple"))
        assertTrue(
            GalaxySettings.entryVisible("recording", newHub, "simple")
        )
        // No map at all (older hub): keep entry, page load journals.
        assertTrue(
            GalaxySettings.entryVisible("recording", emptyMap(), "")
        )
        // Advanced-only recording page hides in Simple mode.
        val advHub = mapOf("recording" to listOf("advanced"))
        assertFalse(
            GalaxySettings.entryVisible("recording", advHub, "simple")
        )
        assertTrue(
            GalaxySettings.entryVisible("recording", advHub, "advanced")
        )
    }

    @Test
    fun recordingRowsRenderAsSwitches() {
        // Upstream device_settings recording rows: Off/On choices,
        // parked-gated availability with the server's reason.
        val page = GalaxySettings.parsePage(
            JSONObject(
                """{"page":"recording","title":"Recording & Uploads",
                "subtitle":"","parked":false,"vehicleIdentified":true,
                "view":"v1","settingsMode":"simple","rows":[
                  {"label":"Microphone Recording","value":"On",
                   "choices":["Off","On"],"available":false,
                   "reason":"Park the vehicle to change recording settings."},
                  {"label":"Cabin Camera Recording & Uploads",
                   "value":"Off","choices":["Off","On"],
                   "available":false,
                   "reason":"Cabin camera recording is locked by device policy."}
                ]}"""
            )
        )!!
        assertEquals(2, page.rows.size)
        assertTrue(
            page.rows.all {
                GalaxySettings.control(it) == GalaxySettings.Control.SWITCH
            }
        )
        assertFalse(page.rows[0].available)
    }

    @Test
    fun searchFindsRecordingAndRestart() {
        for (query in listOf(
            "microphone recording", "cabin camera recording",
            "record audio", "restart needed"
        )) {
            assertTrue(
                "query '$query' should land on Comma settings",
                SettingsSearchIndex.search(query)
                    .any { it.id == "comma_settings" }
            )
        }
    }
}
