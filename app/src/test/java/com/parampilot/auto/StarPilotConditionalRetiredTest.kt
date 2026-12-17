package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * StarPilot testing 463bf89 (2026-12-16) retired the conditional
 * driving-mode settings pages; the stop rows moved to profiles.
 */
class StarPilotConditionalRetiredTest {

    private fun sliderRow(label: String) = GalaxySettings.Row(
        label = label, value = "7.7", choices = emptyList(),
        step = 0.1, minimum = 0.0, maximum = 9.0, unit = "s",
        available = true, reason = "", page = "", action = false,
        confirm = false, repairValue = null, defaultValue = null,
        resetAvailable = false, displayScale = null, revision = null
    )

    private fun page(id: String, vararg rows: GalaxySettings.Row) =
        GalaxySettings.Page(
            page = id, title = id, subtitle = "", parked = true,
            vehicleIdentified = true, view = "v", rows = rows.toList()
        )

    @Test fun conditionalPagesGoneFromMenuAndRegistry() {
        val menuIds = GalaxySettings.SECTIONS
            .flatMap { it.second }.map { it.id }
        assertFalse("conditional" in menuIds)
        assertFalse("conditional/cem" in menuIds)
        assertFalse("conditional" in GalaxySettings.GALAXY_PAGES)
        assertFalse("conditional/cem" in GalaxySettings.GALAXY_PAGES)
        assertTrue("profiles" in menuIds)
        assertTrue(menuIds.all { it in GalaxySettings.GALAXY_PAGES })
    }

    @Test fun modelStopTimeCandidateOrder() {
        assertEquals(
            listOf("profiles", "conditional/cem", "conditional"),
            RecommendedSettings.candidatePages(
                RecommendedSettings.Item.MODEL_STOP_TIME)
        )
    }

    @Test fun modelStopTimeLabelMatches() {
        assertTrue(RecommendedSettings.matches(
            RecommendedSettings.Item.MODEL_STOP_TIME, "Model stop time"))
    }

    @Test fun locatePrefersProfiles() {
        val fetched = mutableListOf<String>()
        val located = RecommendedSettings.locateWith(
            RecommendedSettings.Item.MODEL_STOP_TIME
        ) { id ->
            fetched.add(id)
            200 to page(id, sliderRow("Model stop time"))
        }
        assertEquals("profiles", located?.pageId)
        assertEquals(listOf("profiles"), fetched)
    }

    @Test fun locateFallsBackToRetiredPageOnOldComma() {
        val located = RecommendedSettings.locateWith(
            RecommendedSettings.Item.MODEL_STOP_TIME
        ) { id ->
            when (id) {
                "profiles" -> 200 to page(id, sliderRow("Force Stop"))
                "conditional/cem" ->
                    200 to page(id, sliderRow("Model stop time"))
                else -> 404 to null
            }
        }
        assertEquals("conditional/cem", located?.pageId)
    }

    @Test fun locateSkips404AndAbortsOnAuthFailure() {
        assertNull(RecommendedSettings.locateWith(
            RecommendedSettings.Item.MODEL_STOP_TIME
        ) { 404 to null })
        val fetched = mutableListOf<String>()
        assertNull(RecommendedSettings.locateWith(
            RecommendedSettings.Item.MODEL_STOP_TIME
        ) { id -> fetched.add(id); 401 to null })
        assertEquals(listOf("profiles"), fetched)
    }

    @Test fun locateAbortsOnTransportFailure() {
        val fetched = mutableListOf<String>()
        assertNull(RecommendedSettings.locateWith(
            RecommendedSettings.Item.MODEL_STOP_TIME
        ) { id -> fetched.add(id); -1 to null })
        assertEquals(listOf("profiles"), fetched)
    }

    @Test fun forceStopCandidateOrder() {
        assertEquals(
            listOf("profiles", "personalities",
                "conditional/cem", "conditional"),
            RecommendedSettings.candidatePages(
                RecommendedSettings.Item.FORCE_STOP_ON)
        )
    }

    @Test fun locateIgnoresNonSliderLookalike() {
        val lookalike = sliderRow("Model stop time").copy(
            value = "On", choices = listOf("Off", "On"),
            step = 0.0, minimum = 0.0, maximum = 0.0, unit = ""
        )
        assertNull(RecommendedSettings.locateWith(
            RecommendedSettings.Item.MODEL_STOP_TIME
        ) { id -> 200 to page(id, lookalike) })
    }
}
