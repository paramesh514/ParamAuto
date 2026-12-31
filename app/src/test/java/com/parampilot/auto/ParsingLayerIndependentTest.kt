package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parsing layer alone: payloads and text in, typed values out. */
class ParsingLayerIndependentTest {
    @Test fun speedBareMph() = assertEquals(65.0 / Units.MS_TO_MPH, SpeedLimitParse.bareToMs(65.0), 0.001)
    @Test fun speedBareMs() = assertEquals(30.0, SpeedLimitParse.bareToMs(30.0), 0.001)
    @Test fun speedBareBoundary50() = assertEquals(50.0, SpeedLimitParse.bareToMs(50.0), 0.001)
    @Test fun speedFromStatusMph() =
        assertEquals(65.0 / Units.MS_TO_MPH, SpeedLimitParse.fromStatus(JSONObject("""{"speedLimit":65}""")), 0.001)
    @Test fun speedFromStatusSnake() =
        assertEquals(25.0, SpeedLimitParse.fromStatus(JSONObject("""{"speed_limit":25}""")), 0.001)
    @Test fun speedFromInstruction() =
        assertEquals(25.0, SpeedLimitParse.fromStatus(JSONObject("""{"instruction":{"maxspeed":25}}""")), 0.001)
    @Test fun speedFromStatusAbsent() = assertEquals(0.0, SpeedLimitParse.fromStatus(JSONObject("{}")), 0.001)
    @Test fun speedFromStatusZero() = assertEquals(0.0, SpeedLimitParse.fromStatus(JSONObject("""{"speedLimit":0}""")), 0.001)
    @Test fun speedFromPlotsMpsWins() =
        assertEquals(20.0, SpeedLimitParse.fromPlots(JSONObject("""{"speedLimitMps":20,"speedLimit":65}""")), 0.001)
    @Test fun speedFromPlotsNull() = assertEquals(0.0, SpeedLimitParse.fromPlots(null), 0.001)
    @Test fun speedPayloadStatusFirst() =
        assertEquals(25.0, SpeedLimitParse.payloadLimitMs(
            JSONObject("""{"speedLimit":25}"""), JSONObject("""{"speedLimitMps":20}""")), 0.001)
    @Test fun speedPayloadPlotsFallback() =
        assertEquals(20.0, SpeedLimitParse.payloadLimitMs(
            JSONObject("{}"), JSONObject("""{"speedLimitMps":20}""")), 0.001)
    @Test fun speedPayloadMph() =
        assertEquals(65, SpeedLimitParse.payloadLimitMph(JSONObject("""{"speedLimit":65}""")))
    @Test fun speedPayloadMphAbsent() = assertNull(SpeedLimitParse.payloadLimitMph(JSONObject("{}")))
    @Test fun voicePickFirst() = assertEquals("Home", VoiceQuery.pick(listOf(" Home ", "Work")))
    @Test fun voicePickSkipsBlank() = assertEquals("Work", VoiceQuery.pick(listOf(" ", "Work")))
    @Test fun voicePickEmpty() = assertNull(VoiceQuery.pick(emptyList()))
    @Test fun voicePickNull() = assertNull(VoiceQuery.pick(null))
    @Test fun branchTesting() = assertEquals(CommaBranch.TESTING, parseCommaBranch(" Testing "))
    @Test fun branchStable() = assertEquals(CommaBranch.STABLE, parseCommaBranch("stable"))
    @Test fun branchUnknown() = assertEquals(CommaBranch.UNKNOWN, parseCommaBranch("dev"))
    @Test fun branchNullUnknown() = assertEquals(CommaBranch.UNKNOWN, parseCommaBranch(null))
    @Test fun branchEffectiveUnknownStable() =
        assertEquals(CommaBranch.STABLE, effectiveCommaBranch(CommaBranch.UNKNOWN))
    @Test fun testingApiOnlyTesting() {
        assertTrue(testingApiEnabled(CommaBranch.TESTING))
        assertFalse(testingApiEnabled(CommaBranch.UNKNOWN))
    }
    @Test fun branchLabelUnknown() =
        assertEquals("Stable (assumed — not yet read)", commaChannelLabel(CommaBranch.UNKNOWN))
    @Test fun widgetRoundTrip() {
        val s = WidgetState("parked", "Home", 13.9, 123L)
        assertEquals(s, WidgetState.deserialize(s.serialize()))
    }
    @Test fun widgetDeserializeBlank() = assertNull(WidgetState.deserialize(" "))
    @Test fun widgetDeserializeGarbage() = assertNull(WidgetState.deserialize("not json"))
    @Test fun widgetChangeKeyIgnoresTime() =
        assertEquals(WidgetState("parked", "Home", 13.9, 1).changeKey(),
            WidgetState("parked", "Home", 13.9, 999).changeKey())

    @Test fun speedPayloadMphRoundsNotTruncates() {
        for (mph in listOf(52, 55, 57, 62, 65, 70, 94)) {
            assertEquals(mph, SpeedLimitParse.payloadLimitMph(
                JSONObject("{\"speedLimit\":$mph}")))
        }
    }
    @Test fun speedNegativeAbsent() =
        assertEquals(0.0, SpeedLimitParse.fromStatus(JSONObject("{\"speedLimit\":-5}")), 0.001)
    @Test fun widgetEmptyRoundTrip() =
        assertEquals(WidgetState.EMPTY, WidgetState.deserialize(WidgetState.EMPTY.serialize()))
}
