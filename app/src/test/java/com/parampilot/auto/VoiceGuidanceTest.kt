package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceGuidanceTest {

    private fun turn(dist: Double, street: String = "Main St") = NavManeuver(
        valid = true, type = "turn", modifier = "right",
        distanceM = dist, street = street
    )

    @Test fun stagesSpeakOnceEach() {
        val a = VoiceGuidanceAnnouncer()
        assertNull(a.onManeuver(turn(5000.0), 10.0))
        assertEquals("In 1 mile, turn right onto Main St.", a.onManeuver(turn(1610.0), 30.0))
        assertNull(a.onManeuver(turn(1500.0), 30.0))
        assertTrue(a.onManeuver(turn(300.0), 30.0)!!.contains("turn right"))
        assertEquals("Turn right onto Main St.", a.onManeuver(turn(40.0), 10.0))
        assertNull(a.onManeuver(turn(20.0), 10.0))
    }

    @Test fun arriveWithMissingDistanceSilent() {
        val a = VoiceGuidanceAnnouncer()
        val arrive = NavManeuver(valid = true, type = "arrive",
            modifier = "", distanceM = 0.0, street = "")
        assertNull(a.onManeuver(arrive, 10.0))
        assertEquals(
            "You have arrived at your destination.",
            a.onManeuver(arrive.copy(distanceM = 30.0), 10.0)
        )
    }

    @Test fun jumpToNowNoBurst() {
        val a = VoiceGuidanceAnnouncer()
        assertEquals("Turn right onto Main St.", a.onManeuver(turn(30.0), 10.0))
        assertNull(a.onManeuver(turn(200.0), 10.0))
    }

    @Test fun newManeuverResetsAndPassThroughSilent() {
        val a = VoiceGuidanceAnnouncer()
        a.onManeuver(turn(30.0), 10.0)
        val left = NavManeuver(valid = true, type = "turn", modifier = "left",
            distanceM = 30.0, street = "Oak Ave")
        assertEquals("Turn left onto Oak Ave.", a.onManeuver(left, 10.0))
        val cont = NavManeuver(valid = true, type = "continue", modifier = "straight",
            distanceM = 30.0, street = "Oak Ave")
        assertNull(a.onManeuver(cont, 10.0))
    }

    @Test fun arrivalOnce() {
        val a = VoiceGuidanceAnnouncer()
        val arrive = NavManeuver(valid = true, type = "arrive", distanceM = 200.0)
        assertNull(a.onManeuver(arrive, 5.0))
        assertTrue(a.onManeuver(arrive.copy(distanceM = 50.0), 5.0)!!.contains("arrived"))
        assertNull(a.onManeuver(arrive.copy(distanceM = 10.0), 5.0))
    }

    @Test fun exitAndDistancePhrases() {
        val exit = NavManeuver(valid = true, type = "off ramp", modifier = "right",
            distanceM = 800.0, street = "I-17 South")
        assertTrue(VoiceGuidanceAnnouncer.instruction(exit).contains("exit on the right"))
        assertEquals("In 500 feet", VoiceGuidanceAnnouncer.distancePhrase(152.0))
        assertEquals("In 2 miles", VoiceGuidanceAnnouncer.distancePhrase(3219.0))
    }

    @Test fun distancePhraseBucketsMatchBanner() {
        // Review HIGH: 900 ft..0.999 mi all said "a quarter mile".
        assertEquals("In 1 mile", VoiceGuidanceAnnouncer.distancePhrase(1550.0))
        assertEquals("In half a mile", VoiceGuidanceAnnouncer.distancePhrase(800.0))
        assertEquals("In 0.4 miles", VoiceGuidanceAnnouncer.distancePhrase(640.0))
        assertEquals("In 0.9 miles", VoiceGuidanceAnnouncer.distancePhrase(1450.0))
        assertEquals("In a quarter mile", VoiceGuidanceAnnouncer.distancePhrase(402.0))
        assertEquals("In 1000 feet", VoiceGuidanceAnnouncer.distancePhrase(305.0))
        assertEquals("In 900 feet", VoiceGuidanceAnnouncer.distancePhrase(274.0))
    }

    @Test fun onRampIsNotExitAndGuards() {
        val onRamp = NavManeuver(valid = true, type = "on ramp", modifier = "right",
            distanceM = 800.0, street = "I-17 North")
        assertTrue(VoiceGuidanceAnnouncer.instruction(onRamp).contains("ramp on the right"))
        val a = VoiceGuidanceAnnouncer()
        assertNull(a.onManeuver(turn(0.0), 10.0)) // missing distance != turn now
        assertNull(a.onManeuver(turn(Double.NaN), 10.0))
        // NaN speed must not silently disable prepare/approach.
        assertTrue(a.onManeuver(turn(400.0), Double.NaN) != null)
    }

    @Test fun consecutiveIdenticalTurnsBothAnnounce() {
        val a = VoiceGuidanceAnnouncer()
        val unnamed = turn(30.0, street = "")
        assertEquals("Turn right.", a.onManeuver(unnamed, 10.0))
        // Second identical unnamed right turn, farther ahead.
        val second = a.onManeuver(unnamed.copy(distanceM = 900.0), 20.0)
        assertTrue(second != null && second.contains("turn right"))
        assertEquals("Turn right.", a.onManeuver(unnamed.copy(distanceM = 30.0), 10.0))
    }

    @Test fun muteJournalDetailPerSource() {
        assertEquals(
            "sound tapped (phone): Mute",
            VoiceGuidancePrefs.journalDetail(
                VoiceGuidancePrefs.Source.PHONE,
                VoiceGuidancePrefs.SoundMode.MUTE))
        assertEquals(
            "sound tapped (car): Unmute",
            VoiceGuidancePrefs.journalDetail(
                VoiceGuidancePrefs.Source.CAR,
                VoiceGuidancePrefs.SoundMode.UNMUTE))
        assertEquals(
            "sound tapped (settings): Alerts only",
            VoiceGuidancePrefs.journalDetail(
                VoiceGuidancePrefs.Source.SETTINGS,
                VoiceGuidancePrefs.SoundMode.ALERT))
    }

    @Test fun etaShareText() {
        val t = EtaShare.text("Home", 25, 12.34, "7:39 PM")
        assertTrue(t.contains("Home") && t.contains("25 min") &&
            t.contains("7:39 PM") && t.contains("12.3 mi"))
        assertTrue(EtaShare.text("", 0, 0.0, "").contains("my destination"))
    }

    @Test fun soundModeUiIsThreeDistinctStates() {
        // 132 bug: cycle/journal were 3-state, icon was boolean,
        // so Alerts only looked like Mute (phone) / Mute (car).
        val modes = VoiceGuidancePrefs.SoundMode.values()
        assertEquals(3, modes.size)
        assertEquals(
            listOf("Mute", "Alert", "Unmute"),
            modes.map { it.shortLabel })
        assertEquals(0, VoiceGuidancePrefs.SoundMode.MUTE.waveCount)
        assertEquals(1, VoiceGuidancePrefs.SoundMode.ALERT.waveCount)
        assertEquals(2, VoiceGuidancePrefs.SoundMode.UNMUTE.waveCount)
        assertEquals("Sound: Mute",
            VoiceGuidancePrefs.SoundMode.MUTE.contentDescription)
        assertEquals("Sound: Alerts only",
            VoiceGuidancePrefs.SoundMode.ALERT.contentDescription)
        assertEquals("Sound: Unmute",
            VoiceGuidancePrefs.SoundMode.UNMUTE.contentDescription)
        assertEquals(
            VoiceGuidancePrefs.SoundMode.ALERT,
            VoiceGuidancePrefs.SoundMode.UNMUTE.next())
        assertEquals(
            VoiceGuidancePrefs.SoundMode.MUTE,
            VoiceGuidancePrefs.SoundMode.ALERT.next())
        assertEquals(
            VoiceGuidancePrefs.SoundMode.UNMUTE,
            VoiceGuidancePrefs.SoundMode.MUTE.next())
    }
}
