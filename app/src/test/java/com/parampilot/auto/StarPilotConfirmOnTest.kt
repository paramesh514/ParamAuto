package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * StarPilot testing 610d03a (2026-12-30) added the
 * StarPortUploads switch with `confirmOn: true`: Galaxy web
 * shows the server's warning question (qlog uploads may make
 * StarPort stutter) before turning it On, while Off commits
 * directly. ParamAuto must not auto-confirm past that question.
 */
class StarPilotConfirmOnTest {

    private fun page(rows: String) = GalaxySettings.parsePage(
        JSONObject(
            """{"page":"data","title":"Data","view":"v1","rows":[$rows]}"""
        )
    )!!

    private val uploadsRow = """
        {"label":"Upload qlogs While StarPort Is Showing",
         "value":"Off","choices":["Off","On"],"available":true,
         "reason":"Uploads only qlogs while StarPort is on the car screen.",
         "confirmOn":true}
    """.trimIndent()

    @Test fun confirmOnParsesAndStillRendersAsSwitch() {
        val row = page(uploadsRow).rows.single()
        assertTrue(row.confirmOn)
        assertEquals(GalaxySettings.Control.SWITCH, GalaxySettings.control(row))
    }

    @Test fun turningOnNeedsTheServerQuestion() {
        val row = page(uploadsRow).rows.single()
        assertTrue(GalaxySettings.needsConfirmOn(row, "On"))
        assertTrue(GalaxySettings.needsConfirmOn(row, true))
        assertFalse(GalaxySettings.needsConfirmOn(row, false))
    }

    @Test fun turningOffCommitsDirectly() {
        val row = page(uploadsRow).rows.single()
        assertFalse(GalaxySettings.needsConfirmOn(row, "Off"))
    }

    @Test fun blankOrNullQuestionFallsBackNeverBlank() {
        assertTrue(GalaxySettings.confirmOnQuestion(null).isNotBlank())
        assertTrue(GalaxySettings.confirmOnQuestion("").isNotBlank())
        assertTrue(GalaxySettings.confirmOnQuestion("null").isNotBlank())
        assertTrue(GalaxySettings.confirmOnQuestion("   ").isNotBlank())
        assertEquals(
            "Only qlogs upload",
            GalaxySettings.confirmOnQuestion(" Only qlogs upload ")
        )
    }

    @Test fun confirmOnNullOrFalseParsesOff() {
        val nullRow = page(
            """{"label":"X","value":"Off","choices":["Off","On"],
                "available":true,"confirmOn":null}"""
        ).rows.single()
        assertFalse(nullRow.confirmOn)
        assertFalse(GalaxySettings.needsConfirmOn(nullRow, true))
    }

    @Test fun plainSwitchAndOldServerNeverGate() {
        val plain = page(
            """{"label":"Always Allow Uploads","value":"Off",
                "choices":["Off","On"],"available":true}"""
        ).rows.single()
        assertFalse(plain.confirmOn)
        assertFalse(GalaxySettings.needsConfirmOn(plain, "On"))
        assertFalse(GalaxySettings.needsConfirmOn(null, "On"))
    }
}
