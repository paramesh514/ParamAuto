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
        // Predicted early with 1.5 mi floor when speed unknown.
        assertNotNull(ExitLaneAlert.decide(exit(2300.0, lanes4()),
            BlinkerBsm.Side.OFF, BlinkerBsm.Side.OFF))
        assertNull(ExitLaneAlert.decide(exit(2600.0, lanes4()),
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
        assertEquals(-1, d.lanesUpTo)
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


class BlinkPredictTest {
    @Test fun etaAndLead() {
        assertEquals(30.0, BlinkPredict.etaSec(900.0, 30.0)!!, 0.01)
        assertNull(BlinkPredict.etaSec(900.0, 0.0))
        assertEquals(75.0, BlinkPredict.exitLeadSec(3), 0.01)
        assertEquals(30.0, BlinkPredict.exitLeadSec(0), 0.01)
        assertEquals(60.0, BlinkPredict.exitLeadSec(-1), 0.01)
    }

    @Test fun turnWindowPredictedBySpeed() {
        // Highway 65 mph: ~30 s window, far beyond old 500 m cap.
        assertTrue(BlinkPredict.turnBlinkDistanceM(29.0) > 800.0)
        // Town: 20 s window.
        assertEquals(220.0, BlinkPredict.turnBlinkDistanceM(11.0), 0.01)
        // Lane crossing extends lead.
        assertTrue(BlinkPredict.turnBlinkDistanceM(29.0, 2) >
            BlinkPredict.turnBlinkDistanceM(29.0, 0))
        assertEquals(200.0, BlinkPredict.turnBlinkDistanceM(0.0), 0.01)
    }

    @Test fun onlyRealTurnsBlink() {
        fun m(type: String, mod: String) = NavManeuver(
            valid = true, type = type, modifier = mod, distanceM = 300.0)
        assertTrue(BlinkPredict.isBlinkTurn(m("turn", "left")))
        assertTrue(BlinkPredict.isBlinkTurn(m("turn", "sharp right")))
        assertFalse(BlinkPredict.isBlinkTurn(m("continue", "slight left")))
        assertFalse(BlinkPredict.isBlinkTurn(m("merge", "left")))
        assertFalse(BlinkPredict.isBlinkTurn(m("on ramp", "right")))
        assertFalse(BlinkPredict.isBlinkTurn(m("roundabout", "left")))
        assertFalse(BlinkPredict.isBlinkTurn(m("turn", "straight")))
    }

    @Test fun wrongDirectionSuppressed() {
        val lanesRight = listOf(
            LaneInfo(listOf("straight"), false),
            LaneInfo(listOf("right"), true))
        val m = NavManeuver(valid = true, type = "off ramp",
            modifier = "left", distanceM = 1000.0, lanes = lanesRight)
        assertFalse(BlinkPredict.directionVerified(m, true))
        assertNull(ExitLaneAlert.decide(m,
            BlinkerBsm.Side.OFF, BlinkerBsm.Side.OFF))
        assertTrue(BlinkPredict.directionVerified(
            m.copy(modifier = "right"), false))
        // No lane data: modifier stands.
        assertTrue(BlinkPredict.directionVerified(
            m.copy(lanes = emptyList()), true))
    }

    @Test fun blinkerOnNoWarningStageNotConsumed() {
        val a = ExitLaneAnnouncer()
        val exit = NavManeuver(valid = true, type = "off ramp",
            modifier = "right", distanceM = 1000.0, street = "Exit 12")
        assertNull(a.onTick(exit, BlinkerBsm.Side.OFF, BlinkerBsm.Side.ON))
        assertNull(a.banner)
        // Blinker goes off: warning still fires.
        assertNotNull(a.onTick(exit, BlinkerBsm.Side.OFF, BlinkerBsm.Side.OFF))
        assertNotNull(a.banner)
    }

    @Test fun exitStageTimeBasedAtSpeed() {
        // 75 mph, unknown lanes: early by time, final not last-second.
        assertEquals(ExitLaneAlert.Stage.EARLY,
            ExitLaneAlert.stageFor(1900.0, -1, 33.5))
        // Not far from the maneuver: no warning beyond lead time.
        assertNull(ExitLaneAlert.stageFor(3000.0, -1, 33.5))
        assertEquals(ExitLaneAlert.Stage.FINAL,
            ExitLaneAlert.stageFor(650.0, 0, 33.5))
        assertNull(ExitLaneAlert.stageFor(4000.0, -1, 33.5))
    }
}

class TurnBlinkLevelsTest {
    @Test fun threeLevelsByFeet() {
        assertNull(BlinkPredict.turnBlinkStage(100.0))
        assertEquals(BlinkPredict.TurnBlinkStage.PRE,
            BlinkPredict.turnBlinkStage(45.0))
        assertEquals(BlinkPredict.TurnBlinkStage.WARN,
            BlinkPredict.turnBlinkStage(25.0))
        assertEquals(BlinkPredict.TurnBlinkStage.FINAL,
            BlinkPredict.turnBlinkStage(12.0))
        assertEquals("Blink left in 150 feet.",
            BlinkPredict.turnBlinkVoice(
                BlinkPredict.TurnBlinkStage.PRE, true, 45.0))
        assertEquals("Blink right.",
            BlinkPredict.turnBlinkVoice(
                BlinkPredict.TurnBlinkStage.WARN, false, 25.0))
        assertEquals("Blink left. Blink left.",
            BlinkPredict.turnBlinkVoice(
                BlinkPredict.TurnBlinkStage.FINAL, true, 12.0))
    }
}

class TurnBlinkAnnouncerTest {
    @Test fun monotonicJitterAndWrongFlip() {
        val a = TurnBlinkAnnouncer()
        fun m(d: Double) = NavManeuver(valid = true, type = "turn",
            modifier = "left", distanceM = d, street = "Main")
        assertNotNull(a.onTick(m(45.0), true, false))
        assertNull(a.onTick(m(46.0), true, false))
        // Wrong blinker flip mid-level speaks at once.
        assertTrue(a.onTick(m(44.0), true, true)!!
            .contains("Wrong blinker on"))
        assertNotNull(a.onTick(m(25.0), true, false))
        assertNull(a.onTick(m(28.0), true, false))
        assertNotNull(a.onTick(m(12.0), true, false))
        // Next same-name turn far ahead re-arms.
        assertNotNull(a.onTick(m(45.0), true, false))
    }
}
