package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Tracker idea #157: StarPort guided ladder — continue_ladder /
 * dismiss_fix_suggestion payloads and runtime parsing mirror
 * the Galaxy portal (starport-guided.js) semantics.
 */
class StarPortGuidedTest {

    private fun runtimeJson(extra: String = ""): JSONObject = JSONObject(
        """{"state":"connecting_bluetooth","running":true,""" +
            """"label":"Connecting","detail":"Keep screen on",""" +
            """"hangups":2,"setup_ladder":{"current":"other_reply",""" +
            """"learned":false,"exhausted":false,"passes":1,""" +
            """"max_passes":3,"successes":0,"steps":[""" +
            """{"id":"standard","label":"Standard","state":"failed",""" +
            """"description":"First try","tries":2,"reason":"timeout"},""" +
            """{"id":"other_reply","label":"Other reply",""" +
            """"state":"current","description":"","tries":1,""" +
            """"reason":""}]},"fix_suggestion":{"rule":"fix_x",""" +
            """"detail":"Try the fix for your car"}$extra}"""
    )

    @Test
    fun parsesRuntimeFromStatusAndControlAnswers() {
        val fromStatus = StarPortGuided.parseStatusResponse(
            JSONObject().put("runtime", runtimeJson())
        )!!
        assertEquals("connecting_bluetooth", fromStatus.state)
        assertTrue(fromStatus.running)
        assertEquals(2, fromStatus.hangups)
        assertEquals("fix_x", fromStatus.suggestion?.rule)
        assertEquals(2, fromStatus.ladder?.visibleSteps?.size)
        assertEquals("Round 2 of 3", fromStatus.ladder?.roundLabel)
        assertFalse(fromStatus.canContinue)
        assertTrue(fromStatus.hasGuidance)

        val fromControl = StarPortGuided.parseControlResponse(
            JSONObject().put("status", runtimeJson())
        )!!
        assertEquals(fromStatus.state, fromControl.state)

        assertNull(StarPortGuided.parseStatusResponse(null))
        assertNull(StarPortGuided.parseStatusResponse(JSONObject()))
        assertNull(
            StarPortGuided.parseControlResponse(
                JSONObject("""{"status":null}""")
            )
        )
    }

    @Test
    fun uninterestingLadderHidesStepsAndRound() {
        val runtime = StarPortGuided.parseRuntime(
            JSONObject(
                """{"state":"streaming","running":true,"hangups":0,""" +
                    """"setup_ladder":{"current":"standard",""" +
                    """"learned":false,"exhausted":false,"passes":0,""" +
                    """"max_passes":3,"successes":1,"steps":[""" +
                    """{"id":"standard","label":"Standard",""" +
                    """"state":"pending","tries":0}]}}"""
            )
        )!!
        assertTrue(runtime.ladder!!.visibleSteps.isEmpty())
        assertFalse(runtime.hasGuidance)

        val learned = StarPortGuided.parseRuntime(
            JSONObject(
                """{"state":"streaming","setup_ladder":{""" +
                    """"current":"standard","learned":true,""" +
                    """"exhausted":false,"passes":3,"max_passes":3,""" +
                    """"steps":[{"id":"standard","label":"Standard",""" +
                    """"state":"worked","tries":1}]}}"""
            )
        )!!
        assertEquals(1, learned.ladder!!.visibleSteps.size)
        assertEquals("", learned.ladder!!.roundLabel)
    }

    @Test
    fun continueOnlyInDongleRestart() {
        val restart = StarPortGuided.parseRuntime(
            JSONObject(
                """{"state":"dongle_restart","running":true,""" +
                    """"hangups":9}"""
            )
        )!!
        assertTrue(restart.canContinue)
        assertTrue(restart.hasGuidance)
    }

    @Test
    fun payloadsAreExactKeySets() {
        val cont = StarPortGuided.continuePayload()
        assertEquals(setOf("action"), cont.keys().asSequence().toSet())
        assertEquals("continue_ladder", cont.getString("action"))

        val dismiss = StarPortGuided.dismissPayload("fix_x")
        assertEquals(
            setOf("action", "rule"),
            dismiss.keys().asSequence().toSet()
        )
        assertEquals(
            "dismiss_fix_suggestion", dismiss.getString("action")
        )
        assertEquals("fix_x", dismiss.getString("rule"))

        for (bad in listOf("", "x".repeat(65))) {
            try {
                StarPortGuided.dismissPayload(bad)
                fail("rule '$bad' should be refused")
            } catch (expected: IllegalArgumentException) {
                // refused, never silently truncated
            }
        }
    }

    @Test
    fun malformedPiecesDropWithoutLosingRuntime() {
        val runtime = StarPortGuided.parseRuntime(
            JSONObject(
                """{"state":"idle","running":"yes","hangups":-4,""" +
                    """"setup_ladder":{"steps":"nope"},""" +
                    """"fix_suggestion":{"rule":42,"detail":"x"}}"""
            )
        )!!
        assertEquals("idle", runtime.state)
        assertFalse(runtime.running)
        assertEquals(0, runtime.hangups)
        assertNull(runtime.suggestion)
        assertTrue(runtime.ladder!!.steps.isEmpty())
        assertFalse(runtime.hasGuidance)

        val longRule = StarPortGuided.parseRuntime(
            JSONObject(
                """{"state":"idle","fix_suggestion":{""" +
                    """"rule":"${"x".repeat(65)}","detail":"d"}}"""
            )
        )!!
        assertNull(longRule.suggestion)
    }

    @Test
    fun journalAndErrorText() {
        val runtime = StarPortGuided.parseRuntime(runtimeJson())!!
        val line = StarPortGuided.journalLine("status", runtime)
        assertTrue(line.contains("state=connecting_bluetooth"))
        assertTrue(line.contains("ladder=other_reply"))
        assertTrue(line.contains("suggestion=fix_x"))
        assertTrue(line.contains("canContinue=false"))
        assertEquals(
            "starport guided status: no runtime",
            StarPortGuided.journalLine("status", null)
        )

        assertEquals(
            "Enable StarPort first",
            StarPortGuided.errorMessage(
                409, JSONObject("""{"error":"Enable StarPort first"}""")
            )
        )
        assertTrue(
            StarPortGuided.errorMessage(401, null)
                .contains("Sign in to Galaxy")
        )
        assertTrue(
            StarPortGuided.errorMessage(-1, null)
                .contains("didn't answer")
        )
    }

    @Test
    fun exhaustedAndRoundClamp() {
        val exhausted = StarPortGuided.parseRuntime(
            JSONObject(
                """{"state":"backoff","setup_ladder":{""" +
                    """"current":"standard","learned":false,""" +
                    """"exhausted":true,"passes":9,"max_passes":3,""" +
                    """"steps":[]}}"""
            )
        )!!
        assertTrue(exhausted.hasGuidance)
        assertEquals("", exhausted.ladder!!.roundLabel)
        assertEquals(
            "StarPort setup", StarPortGuided.cardTitle(exhausted)
        )

        val clamped = StarPortGuided.parseRuntime(
            JSONObject(
                """{"state":"connecting_tcp","setup_ladder":{""" +
                    """"current":"standard","learned":false,""" +
                    """"exhausted":false,"passes":9,"max_passes":3,""" +
                    """"steps":[{"id":"standard","label":"Standard",""" +
                    """"state":"failed","tries":3}]}}"""
            )
        )!!
        assertEquals("Round 3 of 3", clamped.ladder!!.roundLabel)
        assertEquals(
            "StarPort setup · Round 3 of 3",
            StarPortGuided.cardTitle(clamped)
        )
    }

    @Test
    fun blankRuleAndErrorCodes() {
        assertNull(
            StarPortGuided.parseRuntime(
                JSONObject(
                    """{"state":"idle","fix_suggestion":{""" +
                        """"rule":"   ","detail":"d"}}"""
                )
            )!!.suggestion
        )
        assertTrue(
            StarPortGuided.errorMessage(503, null)
                .contains("unavailable")
        )
        assertTrue(
            StarPortGuided.errorMessage(200, null)
                .contains("Unexpected")
        )
        assertEquals(
            "Comma answered HTTP 500",
            StarPortGuided.errorMessage(
                500, JSONObject("""{"error":"   "}""")
            )
        )
    }

    @Test
    fun stepPresentation() {
        assertEquals("✓", StarPortGuided.stepMark("worked"))
        assertEquals("✕", StarPortGuided.stepMark("failed"))
        assertEquals("○", StarPortGuided.stepMark("pending"))
        val step = StarPortGuided.LadderStep(
            "standard", "Standard", "failed", "First try", 2, "timeout"
        )
        assertEquals(
            "First try · 2 tries · last: timeout",
            StarPortGuided.stepDetail(step)
        )
        assertEquals(
            "",
            StarPortGuided.stepDetail(
                step.copy(description = "", tries = 0, reason = "")
            )
        )
    }
}
