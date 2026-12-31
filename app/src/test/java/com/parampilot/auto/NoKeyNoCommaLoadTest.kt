package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reviewer / fresh-install case (Paramesh, 2026-12-30): app must
 * load with no Google key, no Mapbox key, and no comma. Pieces
 * were tested separately; this pins the combined contract so a
 * regression in any one gate fails here: OSM-only providers need
 * no keys, keyless map falls back to free OSM (phone + AA plan
 * without Mapbox), no comma means no transports/Galaxy/athena,
 * and phone routing stays allowed.
 */
class NoKeyNoCommaLoadTest {

    @Test fun noCommaOsmOnlyNeedsNoKeys() {
        val providers = setOf(PhoneGoogle.SOURCE_OSM)
        assertTrue(Onboarding.providersValid(providers))
        assertEquals(emptyList<String>(), Onboarding.keysNeeded(providers))
        assertEquals(
            listOf(
                Onboarding.Step.HAVE_COMMA, Onboarding.Step.PROVIDERS,
                Onboarding.Step.PROVIDER_KEYS, Onboarding.Step.DONE
            ),
            Onboarding.stepsFor(Onboarding.Branch.NO_COMMA)
        )
    }

    @Test fun noGoogleOrMapboxKeyNeverAutoEnables() {
        // Google gate: blank/absent key never turns Google on.
        assertFalse(PhoneGoogle.migratedGateEnabled(null, false, false))
        assertFalse(PhoneGoogle.migratedGateEnabled("", false, false))
        assertFalse(PhoneGoogle.migratedGateEnabled("   ", false, false))
        // Mapbox gate: an ON toggle without a token switches back.
        assertTrue(MapboxKeyGate.mustSwitchBack(toggleOn = true, hasToken = false))
        assertFalse(MapboxKeyGate.mustSwitchBack(toggleOn = false, hasToken = false))
    }

    @Test fun keylessMapLoadsFreeOsmPhoneAndCar() {
        // Phone: every stored preference, no token, no Google
        // session, no comma LAN -> free OSM raster, never blank.
        for (pref in listOf(
            PhoneGoogle.SOURCE_GOOGLE, PhoneGoogle.SOURCE_MAPBOX,
            PhoneGoogle.SOURCE_OSM
        )) {
            assertEquals(
                "pref=$pref",
                MapSourceChoice.PhoneStyle.OSM_RASTER,
                MapSourceChoice.phoneStyle(
                    isLocalIpConnected = false,
                    hasUsableToken = false,
                    useVectorMap = false,
                    phoneMapSource = pref,
                    hasGoogleSession = false
                )
            )
        }
        // Car (AA): no token + no comma LAN -> keyless stitch only,
        // Mapbox static never planned.
        val plan = MapSourceChoice.aaPlan(isCommaLan = false, hasToken = false)
        assertEquals(listOf(MapSourceChoice.AaSource.FULL_STITCH), plan)
    }

    @Test fun noCommaNoTransportsButPhoneRoutingAllowed() {
        assertTrue(
            ConnectivityModePolicy.visibleModes(Onboarding.Branch.NO_COMMA).isEmpty()
        )
        assertTrue(
            TransportActivation.activeTransports(Onboarding.Branch.NO_COMMA).isEmpty()
        )
        assertFalse(TransportActivation.galaxyActive(Onboarding.Branch.NO_COMMA))
        assertFalse(
            ConnectivityModePolicy.athenaGate(
                ConnectivityMode.COMMA_CONNECT,
                Onboarding.Branch.NO_COMMA,
                NavTargetPreference.ATHENA,
                galaxyFresh = false,
                explicitTest = true
            ).allowed
        )
        // Phone-only routing is the whole point of the no-comma load.
        assertTrue(
            CommaConnectRoutingPolicy.phoneRoutingAllowed(CommaClient.MODE_PHONE_ONLY)
        )
    }
}
