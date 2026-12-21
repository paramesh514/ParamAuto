package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * StarPort Music Pipe / Spotify audio routing (tracker idea #17,
 * 2026-12-21): GET /api/spotify/setup, POST /api/spotify/enable,
 * POST /api/spotify/preferences — contract verified against
 * StarPilot testing 10b4b464b (spotify_setup.py, preferences.py,
 * web/js/spotify.js).
 */
class SpotifyMusicPipeTest {

    private fun setupJson(
        enabled: Boolean = true,
        parked: Boolean = true,
        keyPresent: Boolean = true,
        audioReady: Boolean = true,
        installed: Boolean = true,
        expired: Boolean = false,
        source: String = "spotify",
        output: String = "starport",
        outputAddress: String = "",
        outputName: String = "",
        phoneAddress: String = "",
        serviceState: String = "ready"
    ): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("parked", parked)
        .put("keyPresent", keyPresent)
        .put("audioReady", audioReady)
        .put(
            "release", JSONObject()
                .put("installed", installed).put("expired", expired)
        )
        .put(
            "preferences", JSONObject()
                .put("deviceName", "StarPilot")
                .put("source", source)
                .put("output", output)
                .put("outputAddress", outputAddress)
                .put("outputName", outputName)
                .put("phoneAddress", phoneAddress)
                .put("phoneName", "")
        )
        .put(
            "devices", JSONArray()
                .put(
                    JSONObject().put("address", "AA:BB:CC:DD:EE:FF")
                        .put("name", "My Car").put("connected", true)
                        .put("audioSink", true)
                )
                .put(
                    JSONObject().put("address", "11:22:33:44:55:66")
                        .put("name", "Pixel").put("connected", true)
                        .put("audioSink", false)
                )
                .put(
                    JSONObject().put("address", "not-an-address")
                        .put("name", "Junk").put("connected", false)
                        .put("audioSink", true)
                )
        )
        .put("service", JSONObject().put("state", serviceState))

    @Test
    fun parsesSetupAndDropsMalformedDevices() {
        val setup = SpotifyMusicPipe.parseSetup(setupJson())
        assertNotNull(setup)
        setup!!
        assertTrue(setup.enabled)
        assertTrue(setup.parked)
        assertEquals(2, setup.devices.size)
        assertEquals("AA:BB:CC:DD:EE:FF", setup.devices[0].address)
        assertTrue(setup.devices[0].audioSink)
        assertFalse(setup.devices[1].audioSink)
        assertTrue(setup.outputChosen)
        assertNull(setup.setupBlocker)
    }

    @Test
    fun rejectsMissingCoreShape() {
        assertNull(SpotifyMusicPipe.parseSetup(null))
        assertNull(SpotifyMusicPipe.parseSetup(JSONObject()))
        // Stringly booleans are never guessed into a state.
        assertNull(
            SpotifyMusicPipe.parseSetup(
                setupJson().put("enabled", "true")
            )
        )
        assertNull(
            SpotifyMusicPipe.parseSetup(
                setupJson().also { it.remove("preferences") }
            )
        )
        assertNull(
            SpotifyMusicPipe.parseSetup(
                setupJson().also { it.remove("devices") }
            )
        )
    }

    @Test
    fun jsonNullTextNeverSurfacesAsLiteralNull() {
        val json = setupJson()
        json.getJSONObject("preferences").put("outputName", JSONObject.NULL)
        json.put(
            "service", JSONObject()
                .put("state", "ready").put("message", JSONObject.NULL)
        )
        val setup = SpotifyMusicPipe.parseSetup(json)!!
        assertEquals("", setup.outputName)
        assertEquals("", setup.serviceMessage)
        assertFalse(SpotifyMusicPipe.statusLine(setup).contains("null"))
        assertEquals("", SpotifyMusicPipe.optText(json, "missing"))
    }

    @Test
    fun outputChoicesAreStarPortThenAudioSinksThenTest() {
        val setup = SpotifyMusicPipe.parseSetup(setupJson())!!
        val choices = SpotifyMusicPipe.outputChoices(setup)
        assertEquals(3, choices.size)
        assertEquals("starport", choices[0].output)
        assertEquals("bluetooth", choices[1].output)
        assertEquals("AA:BB:CC:DD:EE:FF", choices[1].address)
        assertEquals("My Car", choices[1].label)
        assertEquals("test", choices[2].output)
        // The paired phone (audioSink=false) is not an output.
        assertTrue(choices.none { it.address == "11:22:33:44:55:66" })
        assertTrue(SpotifyMusicPipe.isCurrentOutput(setup, choices[0]))
        assertFalse(SpotifyMusicPipe.isCurrentOutput(setup, choices[1]))
    }

    @Test
    fun chosenBluetoothOutputStaysVisibleWhenUnpaired() {
        val setup = SpotifyMusicPipe.parseSetup(
            setupJson(
                output = "bluetooth",
                outputAddress = "99:88:77:66:55:44",
                outputName = "Old Stereo"
            )
        )!!
        val choices = SpotifyMusicPipe.outputChoices(setup)
        val current = choices.single { it.address == "99:88:77:66:55:44" }
        assertEquals("Old Stereo", current.label)
        assertTrue(SpotifyMusicPipe.isCurrentOutput(setup, current))
        assertEquals("Old Stereo", SpotifyMusicPipe.outputLabel(setup))
        assertTrue(setup.outputChosen)
    }

    @Test
    fun setupBlockersMirrorGalaxyRules() {
        fun blocker(json: JSONObject) =
            SpotifyMusicPipe.parseSetup(json)!!.setupBlocker

        assertTrue(blocker(setupJson(audioReady = false))!!.contains("audio component"))
        assertTrue(blocker(setupJson(installed = false))!!.contains("Soloist"))
        assertTrue(blocker(setupJson(expired = true))!!.contains("expired"))
        assertTrue(blocker(setupJson(keyPresent = false))!!.contains("API key"))
        assertTrue(
            blocker(setupJson(output = "bluetooth", outputAddress = ""))!!
                .contains("where music plays")
        )
        // Phone source needs no Soloist/key, but needs a phone.
        assertTrue(
            blocker(
                setupJson(
                    source = "phone", installed = false,
                    keyPresent = false, phoneAddress = ""
                )
            )!!.contains("paired phone")
        )
        assertNull(
            blocker(
                setupJson(
                    source = "phone", installed = false,
                    keyPresent = false,
                    phoneAddress = "11:22:33:44:55:66"
                )
            )
        )
    }

    @Test
    fun statusLineShowsRouting() {
        val ready = SpotifyMusicPipe.parseSetup(setupJson())!!
        assertEquals(
            "Ready · Spotify Connect on the comma (StarPilot) → " +
                "Car speakers via StarPort",
            SpotifyMusicPipe.statusLine(ready)
        )
        val off = SpotifyMusicPipe.parseSetup(setupJson(enabled = false))!!
        assertTrue(SpotifyMusicPipe.statusLine(off).startsWith("Off · "))
        val phone = SpotifyMusicPipe.parseSetup(
            setupJson(
                source = "phone", phoneAddress = "11:22:33:44:55:66",
                serviceState = "playing"
            )
        )!!
        assertEquals(
            "Playing · Phone over Bluetooth (Pixel) → " +
                "Car speakers via StarPort",
            SpotifyMusicPipe.statusLine(phone)
        )
        // Setup blocker surfaces even while off, and transient
        // service states are named instead of a bare "On".
        val offBlocked = SpotifyMusicPipe.parseSetup(
            setupJson(enabled = false, installed = false)
        )!!
        assertTrue(
            SpotifyMusicPipe.statusLine(offBlocked)
                .startsWith("Off · Install Spotify Soloist")
        )
        val connecting = SpotifyMusicPipe.parseSetup(
            setupJson(serviceState = "connecting")
        )!!
        assertTrue(
            SpotifyMusicPipe.statusLine(connecting)
                .startsWith("Connecting… · ")
        )
        // Unknown/error service states are named, never "On".
        val failed = SpotifyMusicPipe.parseSetup(
            setupJson(serviceState = "failed")
        )!!
        assertTrue(
            SpotifyMusicPipe.statusLine(failed).startsWith("Failed · ")
        )
    }

    @Test
    fun exactRequestBodies() {
        assertEquals(
            """{"enabled":true}""",
            SpotifyMusicPipe.enableBody(true).toString()
        )
        assertEquals(
            """{"source":"phone"}""",
            SpotifyMusicPipe.sourceBody("phone").toString()
        )
        val bt = SpotifyMusicPipe.OutputChoice(
            "bluetooth", "AA:BB:CC:DD:EE:FF", "My Car", ""
        )
        val body = SpotifyMusicPipe.outputBody(bt)
        assertEquals("bluetooth", body.getString("output"))
        assertEquals("AA:BB:CC:DD:EE:FF", body.getString("outputAddress"))
        assertEquals(2, body.length())
        assertEquals(
            "11:22:33:44:55:66",
            SpotifyMusicPipe.phoneBody("11:22:33:44:55:66")
                .getString("phoneAddress")
        )
    }

    @Test
    fun parkedBlockerAndReconcileRules() {
        val parked = SpotifyMusicPipe.parseSetup(setupJson())!!
        assertNull(SpotifyMusicPipe.parkedBlocker(parked))
        val driving = SpotifyMusicPipe.parseSetup(setupJson(parked = false))!!
        assertTrue(
            SpotifyMusicPipe.parkedBlocker(driving)!!.contains("Park")
        )
        assertFalse(SpotifyMusicPipe.needsReconcile(200, isWrite = false))
        assertFalse(SpotifyMusicPipe.needsReconcile(400, isWrite = true))
        assertFalse(SpotifyMusicPipe.needsReconcile(409, isWrite = true))
        assertFalse(SpotifyMusicPipe.needsReconcile(-1, isWrite = true))
        assertTrue(SpotifyMusicPipe.needsReconcile(-3, isWrite = true))
        assertTrue(SpotifyMusicPipe.needsReconcile(503, isWrite = true))
        assertTrue(SpotifyMusicPipe.needsReconcile(200, isWrite = true))
    }

    @Test
    fun unknownSourceAndMissingCapabilityBooleansRejected() {
        assertNull(
            SpotifyMusicPipe.parseSetup(setupJson(source = "radio"))
        )
        assertNull(
            SpotifyMusicPipe.parseSetup(
                setupJson().also { it.remove("keyPresent") }
            )
        )
        assertNull(
            SpotifyMusicPipe.parseSetup(
                setupJson().also { it.remove("audioReady") }
            )
        )
    }

    @Test
    fun lowercaseMacNormalizedAndDuplicatesDropped() {
        val json = setupJson()
        val devices = json.getJSONArray("devices")
        devices.getJSONObject(0).put("address", "aa:bb:cc:dd:ee:ff")
        devices.put(
            JSONObject().put("address", "AA:BB:CC:DD:EE:FF")
                .put("name", "Dupe").put("connected", false)
                .put("audioSink", true)
        )
        val setup = SpotifyMusicPipe.parseSetup(json)!!
        assertEquals(2, setup.devices.size)
        assertEquals("AA:BB:CC:DD:EE:FF", setup.devices[0].address)
        assertEquals("My Car", setup.devices[0].name)
    }

    @Test
    fun phoneChoicesKeepChosenPhoneVisible() {
        val setup = SpotifyMusicPipe.parseSetup(
            setupJson(
                source = "phone",
                phoneAddress = "99:88:77:66:55:44"
            )
        )!!
        val phones = SpotifyMusicPipe.phoneChoices(setup)
        assertEquals(3, phones.size)
        assertEquals("99:88:77:66:55:44", phones.last().address)
        // Already-paired phone is not duplicated.
        val paired = SpotifyMusicPipe.parseSetup(
            setupJson(
                source = "phone",
                phoneAddress = "11:22:33:44:55:66"
            )
        )!!
        assertEquals(2, SpotifyMusicPipe.phoneChoices(paired).size)
    }

    @Test
    fun settingsSearchFindsMusicPipe() {
        assertTrue(
            SettingsSearchIndex.search("spotify")
                .any { it.id == "spotify_music_pipe" }
        )
        assertTrue(
            SettingsSearchIndex.search("music pipe")
                .any { it.id == "spotify_music_pipe" }
        )
        assertTrue(
            "spotify_music_pipe" in PhoneOnlyNav.COMMA_SETTING_IDS
        )
    }

    @Test
    fun errorAndJournalLines() {
        assertEquals(
            "Put the car in Park",
            SpotifyMusicPipe.errorMessage(400, "Put the car in Park")
        )
        assertTrue(
            SpotifyMusicPipe.errorMessage(404, null).contains("no Spotify")
        )
        val setup = SpotifyMusicPipe.parseSetup(setupJson())!!
        assertEquals(
            "music pipe read: enabled=true source=spotify " +
                "output=starport parked=true",
            SpotifyMusicPipe.journalLine("read", setup)
        )
        assertEquals(
            "music pipe read: no setup reported",
            SpotifyMusicPipe.journalLine("read", null)
        )
    }
}
