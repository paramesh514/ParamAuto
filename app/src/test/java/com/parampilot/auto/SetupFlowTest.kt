package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** New-user setup flow (Param, 2026-12-25): branch steps,
 *  provider multi-select, existing-user skip. */
class SetupFlowTest {

    @Test fun noCommaGoesStraightToProviders() {
        assertEquals(
            listOf(
                Onboarding.Step.HAVE_COMMA, Onboarding.Step.PROVIDERS,
                Onboarding.Step.PROVIDER_KEYS, Onboarding.Step.DONE
            ),
            Onboarding.stepsFor(Onboarding.Branch.NO_COMMA)
        )
    }

    @Test fun nonStarPilotAsksOnlyCommaConnectThenProviders() {
        val steps = Onboarding.stepsFor(Onboarding.Branch.NON_STAR_PILOT)
        assertEquals(
            listOf(
                Onboarding.Step.HAVE_COMMA, Onboarding.Step.WHICH_COMMA,
                Onboarding.Step.COMMA_CONNECT, Onboarding.Step.PROVIDERS,
                Onboarding.Step.PROVIDER_KEYS, Onboarding.Step.DONE
            ), steps
        )
        assertFalse(steps.contains(Onboarding.Step.GALAXY))
    }

    @Test fun starPilotGalaxyFirstThenCommaConnectThenProviders() {
        val steps = Onboarding.stepsFor(Onboarding.Branch.STAR_PILOT)
        assertTrue(
            steps.indexOf(Onboarding.Step.GALAXY) <
                steps.indexOf(Onboarding.Step.COMMA_CONNECT)
        )
        assertTrue(
            steps.indexOf(Onboarding.Step.COMMA_CONNECT) <
                steps.indexOf(Onboarding.Step.PROVIDERS)
        )
    }

    @Test fun providersMultiSelectPriorityAndKeys() {
        val all = setOf(
            PhoneGoogle.SOURCE_OSM, PhoneGoogle.SOURCE_MAPBOX,
            PhoneGoogle.SOURCE_GOOGLE
        )
        assertTrue(Onboarding.providersValid(all))
        assertEquals(
            listOf("google", "mapbox", "osm"),
            Onboarding.orderedProviders(all)
        )
        assertEquals(
            listOf("google", "mapbox"), Onboarding.keysNeeded(all)
        )
        assertEquals(
            emptyList<String>(),
            Onboarding.keysNeeded(setOf(PhoneGoogle.SOURCE_OSM))
        )
        assertEquals(
            listOf("mapbox"),
            Onboarding.keysNeeded(
                setOf(PhoneGoogle.SOURCE_OSM, PhoneGoogle.SOURCE_MAPBOX)
            )
        )
        assertFalse(Onboarding.providersValid(emptySet()))
        assertFalse(Onboarding.providersValid(setOf("bogus")))
    }

    @Test fun existingConfiguredUsersSkipWizard() {
        assertTrue(Onboarding.isExistingConfigured(
            onboardingDone = true, hasComma = false,
            hasProviderKey = false, athenaConfigured = false))
        assertTrue(Onboarding.isExistingConfigured(
            onboardingDone = false, hasComma = true,
            hasProviderKey = false, athenaConfigured = false))
        assertTrue(Onboarding.isExistingConfigured(
            onboardingDone = false, hasComma = false,
            hasProviderKey = true, athenaConfigured = false))
        assertTrue(Onboarding.isExistingConfigured(
            onboardingDone = false, hasComma = false,
            hasProviderKey = false, athenaConfigured = true))
        assertFalse(Onboarding.isExistingConfigured(
            onboardingDone = false, hasComma = false,
            hasProviderKey = false, athenaConfigured = false))
    }
}
