package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tracker #15: collapsible Galaxy settings headings. A heading
 * row starts a section; a heading the comma marks collapsed
 * starts closed and hides its rows until opened — the portal's
 * rowCards/openCards behavior, pinned from Dom settings.py
 * `_projection` (heading/collapsed/id) and web/js/settings.js.
 */
class CollapsibleSettingsHeadingsTest {

    private fun row(
        label: String,
        id: String = "",
        heading: Boolean = false,
        collapsed: Boolean = false,
        level: String = "simple"
    ) = GalaxySettings.Row(
        label = label, value = "", choices = emptyList(),
        step = 0.0, minimum = 0.0, maximum = 0.0, unit = "",
        available = true, reason = "", page = "", action = false,
        confirm = false, repairValue = null, defaultValue = null,
        resetAvailable = false, displayScale = null, revision = null,
        level = level, id = id, heading = heading,
        collapsed = collapsed
    )

    // The portal's own fixture shape (test_settings.mjs).
    private val experiments = listOf(
        row("Stay on Wi-Fi"),
        row(
            "Specific car experiments", id = "heading:experiments",
            heading = true, collapsed = true
        ),
        row("Try experimental fixes")
    )

    @Test fun collapsedHeadingStartsClosedButShows() {
        assertEquals(
            listOf(0, 1),
            GalaxySettings.visibleRowIndices(
                experiments, "advanced", emptySet()
            )
        )
    }

    @Test fun openedHeadingShowsItsRows() {
        assertEquals(
            listOf(0, 1, 2),
            GalaxySettings.visibleRowIndices(
                experiments, "advanced",
                setOf("heading:experiments")
            )
        )
    }

    @Test fun plainHeadingNeverHidesRows() {
        val rows = listOf(
            row("Use VOACC"),
            row("StarPort", heading = true),
            row("Stay on Wi-Fi"),
            row("Allow H.265 video")
        )
        assertEquals(
            listOf(0, 1, 2, 3),
            GalaxySettings.visibleRowIndices(rows, "advanced", emptySet())
        )
    }

    @Test fun nextHeadingEndsTheClosedSection() {
        val rows = listOf(
            row("A", id = "heading:a", heading = true, collapsed = true),
            row("hidden"),
            row("B", heading = true),
            row("shown")
        )
        assertEquals(
            listOf(0, 2, 3),
            GalaxySettings.visibleRowIndices(rows, "advanced", emptySet())
        )
    }

    @Test fun headingWithNoVisibleRowsIsSuppressed() {
        val rows = listOf(
            row("shown"),
            row("Empty", heading = true, collapsed = true),
            row("Also empty", heading = true)
        )
        assertEquals(
            listOf(0),
            GalaxySettings.visibleRowIndices(rows, "advanced", emptySet())
        )
        // Children hidden by Simple mode suppress the heading too.
        val advancedOnly = listOf(
            row("Adv", heading = true, collapsed = true),
            row("secret", level = "advanced")
        )
        assertEquals(
            emptyList<Int>(),
            GalaxySettings.visibleRowIndices(
                advancedOnly, "simple", emptySet()
            )
        )
        assertEquals(
            listOf(0),
            GalaxySettings.visibleRowIndices(
                advancedOnly, "advanced", emptySet()
            )
        )
    }

    @Test fun levelHiddenHeadingDoesNotTrapItsRows() {
        val rows = listOf(
            row(
                "Adv heading", heading = true, collapsed = true,
                level = "advanced"
            ),
            row("simple child")
        )
        assertEquals(
            listOf(1),
            GalaxySettings.visibleRowIndices(rows, "simple", emptySet())
        )
    }

    @Test fun noHeadingsShowsEverythingAsBefore() {
        val rows = listOf(row("a"), row("b", level = "advanced"))
        assertEquals(
            listOf(0, 1),
            GalaxySettings.visibleRowIndices(rows, "advanced", emptySet())
        )
        assertEquals(
            listOf(0),
            GalaxySettings.visibleRowIndices(rows, "simple", emptySet())
        )
        assertEquals(
            emptyList<Int>(),
            GalaxySettings.visibleRowIndices(emptyList(), "simple", emptySet())
        )
    }

    @Test fun headingKeyFallsBackToLabel() {
        val noId = row("Experiments", heading = true, collapsed = true)
        assertEquals("Experiments", GalaxySettings.headingKey(noId))
        assertFalse(GalaxySettings.headingOpen(noId, emptySet()))
        assertTrue(
            GalaxySettings.headingOpen(noId, setOf("Experiments"))
        )
        assertTrue(
            GalaxySettings.headingOpen(row("Plain", heading = true), emptySet())
        )
    }

    @Test fun headingControlWinsOverOtherShapes() {
        val heading = row("H", heading = true).copy(
            page = "developer", choices = listOf("Off", "On"),
            value = "On"
        )
        assertEquals(
            GalaxySettings.Control.HEADING,
            GalaxySettings.control(heading)
        )
    }

    @Test fun parsePageReadsHeadingFieldsAndDefaultsOldServers() {
        val page = GalaxySettings.parsePage(
            JSONObject(
                """{"view":"v","page":"developer","rows":[
                  {"label":"Specific car experiments","value":"",
                   "id":"heading:experiments","heading":true,
                   "collapsed":true},
                  {"label":"Stay on Wi-Fi","value":"On"}
                ]}"""
            )
        )!!
        assertTrue(page.rows[0].heading)
        assertTrue(page.rows[0].collapsed)
        assertEquals("heading:experiments", page.rows[0].id)
        assertFalse(page.rows[1].heading)
        assertFalse(page.rows[1].collapsed)
        assertEquals("", page.rows[1].id)
    }

    @Test fun parsePageNullIdFallsBackToLabel() {
        val page = GalaxySettings.parsePage(
            JSONObject(
                """{"view":"v","rows":[
                  {"label":"Experiments","value":"","id":null,
                   "heading":true,"collapsed":true},
                  {"label":"Try fixes","value":"Off"}
                ]}"""
            )
        )!!
        assertEquals("", page.rows[0].id)
        assertEquals(
            "Experiments",
            GalaxySettings.headingKey(page.rows[0])
        )
    }

    @Test fun presentedKeepsHeadingFields() {
        val heading = experiments[1]
        val shown = GalaxySettings.presented(heading)
        assertTrue(shown.heading)
        assertTrue(shown.collapsed)
        assertEquals("heading:experiments", shown.id)
    }

    @Test fun levelHiddenHeadingAfterClosedSectionFreesRows() {
        val rows = listOf(
            row("A", id = "heading:a", heading = true, collapsed = true),
            row("hidden"),
            row(
                "Adv", heading = true, collapsed = true,
                level = "advanced"
            ),
            row("simple child"),
            row("Tail", heading = true, collapsed = true)
        )
        assertEquals(
            listOf(0, 3),
            GalaxySettings.visibleRowIndices(rows, "simple", emptySet())
        )
    }

    private fun page(rows: List<GalaxySettings.Row>, mode: String) =
        GalaxySettings.Page(
            page = "developer", title = "", subtitle = "",
            parked = true, vehicleIdentified = true, view = "v",
            rows = rows, settingsMode = mode
        )

    @Test fun emptyPageNoteNotSuppressedBySimpleMode() {
        val empty = page(emptyList(), "simple")
        assertFalse(GalaxySettings.simpleHidesAll(empty))
        assertTrue(
            GalaxySettings.showEmptyPageNote(empty, emptyList())
        )
    }

    @Test fun simpleHeadingOverAdvancedRowsIsAdvancedOnly() {
        val rows = listOf(
            row("Adv", heading = true, collapsed = true),
            row("secret", level = "advanced")
        )
        val p = page(rows, "simple")
        assertTrue(GalaxySettings.simpleHidesAll(p))
        assertFalse(
            GalaxySettings.showEmptyPageNote(
                p,
                GalaxySettings.visibleRowIndices(
                    rows, "simple", emptySet()
                )
            )
        )
        assertFalse(
            GalaxySettings.simpleHidesAll(page(rows, "advanced"))
        )
    }

    @Test fun headingsOnlyPageIsNotAdvancedOnly() {
        val rows = listOf(row("Only", heading = true, collapsed = true))
        val p = page(rows, "simple")
        assertFalse(GalaxySettings.simpleHidesAll(p))
        assertTrue(
            GalaxySettings.showEmptyPageNote(
                p,
                GalaxySettings.visibleRowIndices(
                    rows, "simple", emptySet()
                )
            )
        )
    }
}
