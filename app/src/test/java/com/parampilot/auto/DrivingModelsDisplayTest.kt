package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-19 20:08: models GETs no-answer, sheet empty. */
class DrivingModelsDisplayTest {
    @Test fun cloudRetryAfterAnyLocalFailure() {
        assertTrue(ModelManagerRepository.shouldRetryViaCloud(ModelManagerRepository.NO_ANSWER, false, true))
        assertTrue(ModelManagerRepository.shouldRetryViaCloud("comma answered HTTP 404", false, true))
        assertTrue(ModelManagerRepository.shouldRetryViaCloud("comma sent invalid model data", false, true))
        assertTrue(ModelManagerRepository.shouldRetryViaCloud("comma sent no model list", false, true))
        assertFalse(ModelManagerRepository.shouldRetryViaCloud(null, false, true))
        assertFalse(ModelManagerRepository.shouldRetryViaCloud("", false, true))
        assertFalse(ModelManagerRepository.shouldRetryViaCloud(ModelManagerRepository.NO_ANSWER, true, true))
        assertFalse(ModelManagerRepository.shouldRetryViaCloud(ModelManagerRepository.NO_ANSWER, false, false))
    }

    @Test fun readTimeoutBeatsBusyComma() {
        assertTrue(ModelManagerRepository.MODELS_READ_TIMEOUT_MS >= 15_000)
    }

    @Test fun journalLineCarriesProof() {
        assertEquals(
            "driving models: transport=CLOUD base=cloud installed=3 latest=5 lab=true error=none",
            ModelManagerRepository.journalLine("CLOUD", "cloud", 3, 5, true, null)
        )
    }
}
