package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tracker idea #13 (2026-12-17): StarPort car-specific fix
 * suggestions surface in the app through the starport_options
 * Galaxy settings page — the "Try experimental fixes" master
 * switch and the per-rule experiment switches the comma serves
 * as ordinary settings rows.
 */
class StarPortFixSuggestionsTest {

    @Test
    fun starportPageIsInMenuExactlyOnce() {
        val entries = GalaxySettings.SECTIONS.flatMap { it.second }
        assertEquals(1, entries.count { it.id == "starport_options" })
        // Own single-page section: the menu row reads "StarPort"
        // directly and opening it fetches only its page.
        val section = GalaxySettings.SECTIONS.single { (_, es) ->
            es.any { it.id == "starport_options" }
        }
        assertEquals(1, section.second.size)
        assertEquals("StarPort", section.second.single().title)
    }

    @Test
    fun settingsSearchFindsStarportFixes() {
        for (query in listOf(
            "starport", "experimental fixes", "fix suggestions",
            "head unit", "head-unit"
        )) {
            assertTrue(
                "query '$query' should land on Comma settings",
                SettingsSearchIndex.search(query)
                    .any { it.id == "comma_settings" }
            )
        }
    }

    private fun pageJson(rows: String): JSONObject = JSONObject(
        """{"page":"starport_options","title":"StarPort",""" +
            """"subtitle":"","parked":true,""" +
            """"vehicleIdentified":true,"view":"v1",""" +
            """"settingsMode":"advanced","rows":[$rows]}"""
    )

    @Test
    fun experimentSwitchRowsParseAndCount() {
        val page = GalaxySettings.parsePage(
            pageJson(
                """
                {"label":"Try experimental fixes","value":"Off",
                 "choices":["Off","On"],"available":true,
                 "reason":"Per-car head-unit fixes",
                 "id":"StarPortHeadUnitExperiments",
                 "level":"advanced"},
                {"label":"Fix: keep-alive ping","value":"On",
                 "choices":["Off","On"],"available":true,
                 "reason":"","id":"StarPortExperiment:keepalive",
                 "level":"advanced"},
                {"label":"Projection","value":"On",
                 "choices":["Off","On"],"available":true,
                 "reason":"","id":"StarPortProjection",
                 "level":"simple"}
                """.trimIndent()
            )
        )!!
        assertEquals(2, GalaxySettings.starportFixRowCount(page))
        assertEquals(
            GalaxySettings.Control.SWITCH,
            GalaxySettings.control(page.rows[0])
        )
        assertEquals(
            GalaxySettings.Control.SWITCH,
            GalaxySettings.control(page.rows[1])
        )
    }

    @Test
    fun labelFallbackCountsWhenServerOmitsIds() {
        val page = GalaxySettings.parsePage(
            pageJson(
                """
                {"label":"Try experimental fixes","value":"Off",
                 "choices":["Off","On"],"available":true,
                 "reason":"","level":"advanced"}
                """.trimIndent()
            )
        )!!
        assertEquals(1, GalaxySettings.starportFixRowCount(page))
    }

    @Test
    fun pageWithoutFixRowsCountsZero() {
        val page = GalaxySettings.parsePage(
            pageJson(
                """
                {"label":"Projection","value":"On",
                 "choices":["Off","On"],"available":true,
                 "reason":"","level":"simple"}
                """.trimIndent()
            )
        )!!
        assertEquals(0, GalaxySettings.starportFixRowCount(page))
    }

    @Test
    fun entryHiddenWhenHubOmitsStarportPage() {
        // Older comma: hub served pageLevels without the page.
        assertFalse(
            GalaxySettings.starportEntryVisible(
                mapOf("lane" to listOf("simple")), "advanced"
            )
        )
        // No map at all (older hub): keep the entry.
        assertTrue(
            GalaxySettings.starportEntryVisible(emptyMap(), "simple")
        )
        // Advanced-only page hides in Simple, shows in Advanced.
        val levels = mapOf(
            "starport_options" to listOf("advanced")
        )
        assertFalse(
            GalaxySettings.starportEntryVisible(levels, "simple")
        )
        assertTrue(
            GalaxySettings.starportEntryVisible(levels, "advanced")
        )
    }

    @Test
    fun simpleModeMixedPageHidesSome() {
        val page = GalaxySettings.parsePage(
            JSONObject(
                """{"page":"starport_options","title":"StarPort",""" +
                    """"subtitle":"","parked":true,""" +
                    """"vehicleIdentified":true,"view":"v1",""" +
                    """"settingsMode":"simple","rows":[""" +
                    """{"label":"Projection","value":"On",""" +
                    """"choices":["Off","On"],"available":true,""" +
                    """"reason":"","level":"simple"},""" +
                    """{"label":"Try experimental fixes",""" +
                    """"value":"Off","choices":["Off","On"],""" +
                    """"available":true,"reason":"",""" +
                    """"level":"advanced"}]}"""
            )
        )!!
        assertTrue(GalaxySettings.simpleHidesSome(page))
        assertFalse(GalaxySettings.simpleHidesAll(page))
    }

    @Test
    fun journalLineCoversSuccessFailureAndOtherPages() {
        val page = GalaxySettings.parsePage(pageJson(""))!!
        assertEquals(
            "starport_options loaded: 0 rows, " +
                "0 experimental-fix rows",
            GalaxySettings.starportJournalLine(
                "starport_options", 200, page
            )
        )
        assertEquals(
            "starport_options unavailable: HTTP 404",
            GalaxySettings.starportJournalLine(
                "starport_options", 404, null
            )
        )
        assertNull(
            GalaxySettings.starportJournalLine("lane", 200, page)
        )
        assertEquals(
            "starport_options unparseable response: HTTP 200",
            GalaxySettings.starportJournalLine(
                "starport_options", 200, null
            )
        )
        assertEquals(
            "starport_options unavailable: no response",
            GalaxySettings.starportJournalLine(
                "starport_options", 0, null
            )
        )
    }

    @Test
    fun readoutMentioningExperimentalFixIsNotCounted() {
        val page = GalaxySettings.parsePage(
            pageJson(
                """
                {"label":"Experimental fixes status","value":"None",
                 "choices":[],"available":true,"reason":"",
                 "level":"advanced"}
                """.trimIndent()
            )
        )!!
        assertEquals(0, GalaxySettings.starportFixRowCount(page))
    }
}
