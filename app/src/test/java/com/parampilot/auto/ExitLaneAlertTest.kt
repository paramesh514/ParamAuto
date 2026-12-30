package com.parampilot.auto

import org.junit.Assert.*
import org.junit.Test

class ExitLaneAlertTest {
    private fun exit(distM: Double, lanes: List<LaneInfo> = emptyList()) =
        NavManeuver(valid = true, type = "off ramp", modifier = "right",
            distanceM = distM, street = "Exit 12", lanes = lanes)

    private fun lanes4() = listOf(
        LaneInfo(listOf("straight"), false),
        LaneInfo(listOf("straight"), false),
        LaneInfo(listOf("straight"), false),
        LaneInfo(listOf("right"), true))

    @Test fun earlyScaledByLanes() {
        // 4 lanes, exit lane rightmost: up to 3 to cross, early 1.5mi
        val d = ExitLaneAlert.decide(exit(2400.0, lanes4()),
            BlinkerBsm.Side.OFF, BlinkerBsm.Side.OFF)!!
        assertEquals(3, d.lanesUpTo)
        assertEquals(ExitLaneAlert.Stage.EARLY, d.stage)
        assertTrue(d.voice.contains("up to 3 lanes"))
        assertTrue(d.voice.contains("Blink right."))
        assertNull(ExitLaneAlert.decide(exit(3000.0, lanes4()),
            BlinkerBsm.Side.OFF, BlinkerBsm.Side.OFF))
    }

    @Test fun occupiedBlindspotNeverPromptsMove() {
        val d = ExitLaneAlert.decide(exit(800.0, lanes4()),
            BlinkerBsm.Side.ON, BlinkerBsm.Side.OFF)!!
        assertTrue(d.blindspotOccupied)
        assertTrue(d.voice.contains("Wait"))
        assertFalse(d.voice.contains("Move right"))
    }

    @Test fun blinkerAlreadyOnNotNagged() {
        val d = ExitLaneAlert.decide(exit(800.0, lanes4()),
            BlinkerBsm.Side.OFF, BlinkerBsm.Side.ON)!!
        assertFalse(d.voice.contains("Blink"))
    }

    @Test fun noLaneDataNoInventedCount() {
        val d = ExitLaneAlert.decide(exit(1500.0),
            BlinkerBsm.Side.UNKNOWN, BlinkerBsm.Side.UNKNOWN)!!
        assertEquals(0, d.lanesUpTo)
        assertFalse(d.voice.contains("lanes"))
        assertTrue(d.voice.contains("mirror"))
    }

    @Test fun nonExitNoAlert() {
        val m = NavManeuver(valid = true, type = "turn",
            modifier = "right", distanceM = 500.0)
        assertNull(ExitLaneAlert.decide(m,
            BlinkerBsm.Side.OFF, BlinkerBsm.Side.OFF))
    }

    @Test fun stagesSpeakOnce() {
        val a = ExitLaneAnnouncer()
        assertNotNull(a.onTick(exit(2400.0, lanes4()),
            BlinkerBsm.Side.OFF, BlinkerBsm.Side.OFF))
        assertNull(a.onTick(exit(2300.0, lanes4()),
            BlinkerBsm.Side.OFF, BlinkerBsm.Side.OFF))
        assertNotNull(a.banner)
        assertNotNull(a.onTick(exit(1000.0, lanes4()),
            BlinkerBsm.Side.OFF, BlinkerBsm.Side.OFF))
    }

    @Test fun soundModes() {
        val m = VoiceGuidancePrefs.SoundMode.UNMUTE
        assertTrue(m.allowsGuidance); assertTrue(m.allowsAlert)
        val a = m.next()
        assertEquals(VoiceGuidancePrefs.SoundMode.ALERT, a)
        assertFalse(a.allowsGuidance); assertTrue(a.allowsAlert)
        val mute = a.next()
        assertEquals(VoiceGuidancePrefs.SoundMode.MUTE, mute)
        assertFalse(mute.allowsAlert)
        assertEquals(m, mute.next())
        assertEquals(VoiceGuidancePrefs.SoundMode.UNMUTE,
            VoiceGuidancePrefs.SoundMode.fromLegacy(true))
        assertEquals(VoiceGuidancePrefs.SoundMode.MUTE,
            VoiceGuidancePrefs.SoundMode.fromLegacy(false))
    }
}

class BlinkAlertTest {
    @org.junit.Test fun onlyTwoAlerts() {
        org.junit.Assert.assertEquals("Blink left.", BlinkAlert.voice(true))
        org.junit.Assert.assertEquals("Blink right.", BlinkAlert.voice(false))
        org.junit.Assert.assertEquals(true,
            BlinkAlert.sideFromMessage("Left lane clear — consider switching"))
        org.junit.Assert.assertEquals(false,
            BlinkAlert.sideFromMessage("Right lane clear — consider switching"))
        org.junit.Assert.assertNull(BlinkAlert.sideFromMessage(
            "Lead car slow — blind spots clear, consider switching lanes"))
    }
}
