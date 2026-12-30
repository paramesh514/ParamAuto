package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Comma Connect connectivity mode (Param, 2026-12-25). */
class ConnectivityModeTest {

    @Test fun starPilotShowsAllModes() {
        val modes = ConnectivityModePolicy.visibleModes(
            Onboarding.Branch.STAR_PILOT, sunnyBleProven = true
        )
        assertEquals(5, modes.size)
        assertFalse(ConnectivityMode.SUNNY_BLE in modes)
    }

    @Test fun otherSoftwareCommaConnectOnly() {
        assertEquals(
            listOf(
                ConnectivityMode.AUTO, ConnectivityMode.COMMA_CONNECT
            ),
            ConnectivityModePolicy.visibleModes(
                Onboarding.Branch.NON_STAR_PILOT
            )
        )
    }

    @Test fun noCommaHidesModes() {
        assertTrue(
            ConnectivityModePolicy.visibleModes(
                Onboarding.Branch.NO_COMMA
            ).isEmpty()
        )
        assertTrue(ConnectivityModePolicy.visibleModes(null).isEmpty())
    }

    @Test fun parseDefaultsAutoAndRoundTrips() {
        assertEquals(ConnectivityMode.AUTO, ConnectivityMode.parse(null))
        assertEquals(ConnectivityMode.AUTO, ConnectivityMode.parse("bogus"))
        for (mode in ConnectivityMode.entries) {
            assertEquals(mode, ConnectivityMode.parse(mode.stored))
        }
    }

    @Test fun forcedGalaxyNeverFallsBackToAthena() {
        for (mode in ConnectivityMode.GALAXY_MODES) {
            val r = ConnectivityModePolicy.resolveTarget(
                mode, NavTargetPreference.ATHENA,
                galaxyFresh = false, athenaConfigured = true
            )
            assertEquals(NavTarget.GALAXY, r.target)
        }
    }

    @Test fun commaConnectNeverFallsBackToGalaxy() {
        val r = ConnectivityModePolicy.resolveTarget(
            ConnectivityMode.COMMA_CONNECT, NavTargetPreference.GALAXY,
            galaxyFresh = true, athenaConfigured = true
        )
        assertEquals(NavTarget.ATHENA, r.target)
        val unconfigured = ConnectivityModePolicy.resolveTarget(
            ConnectivityMode.COMMA_CONNECT, NavTargetPreference.AUTO,
            galaxyFresh = true, athenaConfigured = false
        )
        assertNull(unconfigured.target)
    }

    @Test fun autoKeepsExistingOrder() {
        assertEquals(
            NavTarget.GALAXY,
            ConnectivityModePolicy.resolveTarget(
                ConnectivityMode.AUTO, NavTargetPreference.AUTO,
                galaxyFresh = true, athenaConfigured = true
            ).target
        )
        assertEquals(
            NavTarget.ATHENA,
            ConnectivityModePolicy.resolveTarget(
                ConnectivityMode.AUTO, NavTargetPreference.AUTO,
                galaxyFresh = false, athenaConfigured = true
            ).target
        )
    }

    @Test fun starStockMatrix() {
        assertEquals(
            NavTargetPreference.GALAXY,
            ConnectivityModePolicy.navPreferenceFor(
                ConnectivityMode.GALAXY_BLUETOOTH
            )
        )
        assertEquals(
            NavTargetPreference.ATHENA,
            ConnectivityModePolicy.navPreferenceFor(
                ConnectivityMode.COMMA_CONNECT
            )
        )
        assertNull(
            ConnectivityModePolicy.navPreferenceFor(ConnectivityMode.AUTO)
        )
        assertFalse(
            ConnectivityModePolicy.galaxyFeaturesAvailable(
                ConnectivityMode.COMMA_CONNECT
            )
        )
        assertTrue(
            ConnectivityModePolicy.galaxyUnavailableReason(
                ConnectivityMode.COMMA_CONNECT
            )!!.contains("unavailable")
        )
    }

    @Test fun inferBranchExistingUsers() {
        assertEquals(
            Onboarding.Branch.STAR_PILOT,
            ConnectivityModePolicy.inferBranch(null, true, false)
        )
        assertEquals(
            Onboarding.Branch.NON_STAR_PILOT,
            ConnectivityModePolicy.inferBranch(null, false, true)
        )
        assertNull(ConnectivityModePolicy.inferBranch(null, false, false))
        assertEquals(
            Onboarding.Branch.NO_COMMA,
            ConnectivityModePolicy.inferBranch(
                Onboarding.Branch.NO_COMMA, true, true
            )
        )
    }

    @Test fun journalLineHasNoSecrets() {
        val line = ConnectivityModePolicy.journalLine(
            ConnectivityMode.COMMA_CONNECT,
            Onboarding.Branch.NON_STAR_PILOT
        )
        assertEquals(
            "connectivity mode=comma_connect branch=NON_STAR_PILOT", line
        )
    }

    @Test fun providersAreOnlyRouteMapProviders() {
        // Comma Connect is connectivity, not a provider.
        assertEquals(
            listOf("google", "mapbox", "osm"),
            Onboarding.PROVIDER_PRIORITY.map { it.lowercase() }
                .map { if (it.contains("google")) "google" else it }
        )
        assertFalse(
            Onboarding.PROVIDER_PRIORITY.any {
                it.contains("comma", true) || it.contains("athena", true)
            }
        )
    }

    @Test fun deviceDiscoveryParsesAndDedupes() {
        val body = """[{"dongle_id":"0123456789abcdef","alias":"RAV4",
            "is_online":true,"is_prime":false},
            {"dongle_id":"0123456789abcdef"},
            {"dongle_id":"bad!"},
            {"dongle_id":"fedcba9876543210","online":false}]"""
        val devices = CommaConnectClient.parseDevices(body)
        assertEquals(2, devices.size)
        assertEquals("RAV4", devices[0].alias)
        assertEquals(true, devices[0].online)
        assertTrue(devices[0].label.contains("cdef"))
    }

    @Test fun deviceDiscoveryErrors() {
        val noJwt = CommaConnectClient { _, _ ->
            error("must not call")
        }.listDevices("  ")
        assertFalse(noJwt.ok)
        val refused = CommaConnectClient { _, _ ->
            AthenaNavClient.Response(401, "{}")
        }.listDevices("token123")
        assertFalse(refused.ok)
        assertTrue(refused.userMessage.contains("401"))
    }

    @Test fun dongleLearnSources() {
        assertEquals(
            "0123456789abcdef",
            DongleLearn.dongleFromRouteId("0123456789abcdef|2026-12-25--1")
        )
        assertNull(DongleLearn.dongleFromRouteId("nope|route"))
        assertEquals("cdef", DongleLearn.suffixFromHotspotSsid("TheGalaxy-CDEF"))
        assertNull(DongleLearn.suffixFromHotspotSsid("HomeWiFi"))
        val recordings = JSONObject(
            """{"routes":[{"routeId":"0123456789abcdef|r1"}]}"""
        )
        assertEquals(
            "0123456789abcdef",
            DongleLearn.dongleFromRecordings(recordings)
        )
    }

    @Test fun dongleLearnPrecedence() {
        assertEquals(
            DongleLearn.Outcome.POPULATED,
            DongleLearn.decide(null, "0123456789abcdef")
        )
        assertEquals(
            DongleLearn.Outcome.ALREADY_KNOWN,
            DongleLearn.decide("0123456789ABCDEF", "0123456789abcdef")
        )
        assertEquals(
            DongleLearn.Outcome.CONFLICT_KEPT_USER,
            DongleLearn.decide("fedcba9876543210", "0123456789abcdef")
        )
        assertEquals(
            DongleLearn.Outcome.INVALID,
            DongleLearn.decide(null, "bad!")
        )
    }

    @Test fun suffixMatchUniqueOnly() {
        val devices = CommaConnectClient.parseDevices(
            """[{"dongle_id":"0123456789abcdef"},
                {"dongle_id":"111111111111cdef"}]"""
        )
        assertNull(DongleLearn.matchBySuffix(devices, "cdef"))
        assertEquals(
            "0123456789abcdef",
            DongleLearn.matchBySuffix(devices.take(1), "cdef")?.dongleId
        )
    }
}

class ForceOffroadTest {
    private fun status(
        mode: String = "auto", effective: String? = "onroad",
        allowed: Boolean = true
    ) = ForceOffroadPolicy.Status(
        mode, "0123456789abcdef0123456789abcdef", true,
        effective, allowed, null
    )

    @Test fun promptUnder5Fresh() {
        assertTrue(
            ForceOffroadPolicy.shouldPrompt(status(), "driving", 3.0, 1000)
        )
    }

    @Test fun noPromptAtOrOver5() {
        assertFalse(
            ForceOffroadPolicy.shouldPrompt(status(), "driving", 5.0, 1000)
        )
        assertFalse(
            ForceOffroadPolicy.shouldPrompt(status(), "driving", 30.0, 1000)
        )
    }

    @Test fun noPromptStaleOrUnknownSpeed() {
        assertFalse(
            ForceOffroadPolicy.shouldPrompt(status(), "driving", 3.0, 60_000)
        )
        assertFalse(
            ForceOffroadPolicy.shouldPrompt(status(), "driving", null, 1000)
        )
    }

    @Test fun noPromptWhenAdmissionRefusedOrAlreadyForced() {
        assertFalse(
            ForceOffroadPolicy.shouldPrompt(
                status(allowed = false), "driving", 3.0, 1000
            )
        )
        assertFalse(
            ForceOffroadPolicy.shouldPrompt(
                status(mode = "offroad", effective = "offroad"),
                "parked", 0.0, 1000
            )
        )
    }

    @Test fun clearButtonOnlyWhenForced() {
        assertTrue(
            ForceOffroadPolicy.clearButtonVisible(
                status(mode = "offroad", effective = "offroad")
            )
        )
        assertFalse(ForceOffroadPolicy.clearButtonVisible(status()))
        assertFalse(ForceOffroadPolicy.clearButtonVisible(null))
    }

    @Test fun parseStatusAndPayload() {
        val parsed = ForceOffroadPolicy.parseStatus(
            JSONObject(
                """{"mode":"offroad","revision":"abc","available":true,
                "effective":"offroad","overrideAllowed":true,
                "reason":null}"""
            )
        )
        assertEquals("offroad", parsed?.mode)
        assertTrue(parsed!!.forcedOffroad)
        val payload = ForceOffroadPolicy.actionPayload("auto", "abc")
        assertEquals("auto", payload.getString("mode"))
        assertEquals("abc", payload.getString("revision"))
    }
}

class SunnyBleGateTest {
    @Test fun gateHiddenWithoutBleProof() {
        assertFalse(SunnyBle.bleProven(false, null))
        assertFalse(SunnyBle.bleProven(false, "sunnypilot 0.9.8"))
        assertFalse(SunnyBle.bleProven(false, "2027.001.000"))
        assertFalse(SunnyBle.bleProven(false, "sunnypilot device"))
        assertFalse(SunnyBle.bleProven(false, "openpilot staging"))
        assertFalse(SunnyBle.bleProven(false, "sunnypilot non-dev"))
        assertFalse(SunnyBle.bleProven(false, "sunnypilot staging-off"))
        assertFalse(SunnyBle.bleProven(false, ""))
        assertFalse(SunnyBle.bleProven(false, "sunnypilot no dev"))
        assertFalse(SunnyBle.bleProven(false, "sunnypilot staging_off"))
        assertFalse(
            ConnectivityModePolicy.galaxyFeaturesAvailable(
                ConnectivityMode.SUNNY_BLE
            )
        )
        assertFalse(
            ConnectivityModePolicy.galaxyUnavailableReason(
                ConnectivityMode.SUNNY_BLE
            )!!.contains("Comma Connect")
        )
        val sunnyTarget = ConnectivityModePolicy.resolveTarget(
            ConnectivityMode.SUNNY_BLE,
            NavTargetPreference.ATHENA,
            galaxyFresh = true, athenaConfigured = true
        )
        assertEquals(null, sunnyTarget.target)
        assertTrue(sunnyTarget.reason.contains("pairing"))
        assertFalse(
            TransportReadiness.modeSelectable(
                SunnyBle.MODE, true, true, true, true
            )
        )
        assertTrue(
            TransportReadiness.modeBlockedReason(
                SunnyBle.MODE, true, true, true, true
            )!!.contains("pairing")
        )
        val modes = ConnectivityModePolicy.visibleModes(
            Onboarding.Branch.SUNNYPILOT, sunnyBleProven = false
        )
        assertFalse(ConnectivityMode.SUNNY_BLE in modes)
        assertTrue(ConnectivityMode.COMMA_CONNECT in modes)
    }

    @Test fun gateShownWhenBleProven() {
        assertTrue(SunnyBle.bleProven(true, null))
        assertTrue(SunnyBle.bleProven(false, "sunnypilot dev"))
        assertTrue(
            SunnyBle.bleProven(
                false, "sunnypilot v2027.001.000 (staging)"
            )
        )
        assertTrue(SunnyBle.bleProven(false, "SunnyPilot-Staging"))
        assertTrue(SunnyBle.bleProven(false, "sunnypilot dev 0.9.8"))
        val modes = ConnectivityModePolicy.visibleModes(
            Onboarding.Branch.SUNNYPILOT, sunnyBleProven = true
        )
        assertTrue(ConnectivityMode.SUNNY_BLE in modes)
        assertFalse(modes.any { it.isGalaxy })
    }

    @Test fun perSoftwareMatrixNoCrossFallback() {
        val star = ConnectivityModePolicy.visibleModes(
            Onboarding.Branch.STAR_PILOT, sunnyBleProven = true
        )
        assertFalse(ConnectivityMode.SUNNY_BLE in star)
        assertTrue(star.any { it.isGalaxy })
        val open = ConnectivityModePolicy.visibleModes(
            Onboarding.Branch.OPENPILOT, sunnyBleProven = true
        )
        assertEquals(
            listOf(
                ConnectivityMode.AUTO, ConnectivityMode.COMMA_CONNECT
            ), open
        )
        assertEquals(
            listOf(
                ConnectivityMode.SUNNY_BLE,
                ConnectivityMode.COMMA_CONNECT
            ),
            ConnectivityModePolicy.autoOrder(
                Onboarding.Branch.SUNNYPILOT
            )
        )
    }

    @Test fun destinationPayloadAndBlockedParams() {
        val payload = SunnyBle.destinationPayload(33.4, -112.0)
        val values = payload.getJSONObject("params")
            .getJSONObject("values")
        assertEquals(
            33.4,
            values.getJSONObject("NavDestination")
                .getDouble("latitude"), 0.001
        )
        assertTrue(SunnyBle.paramAllowed("NavDestination"))
        assertFalse(SunnyBle.paramAllowed("DongleId"))
        assertFalse(SunnyBle.paramAllowed("SunnylinkLocalFoo"))
    }
}

class TransportActivationTest {
    @Test fun activationPerSoftware() {
        assertTrue(
            TransportKind.GALAXY_BLE in
                TransportActivation.activeTransports(
                    Onboarding.Branch.STAR_PILOT
                )
        )
        assertFalse(
            TransportKind.SUNNY_BLE in
                TransportActivation.activeTransports(
                    Onboarding.Branch.STAR_PILOT, true
                )
        )
        assertFalse(
            TransportActivation.galaxyActive(
                Onboarding.Branch.SUNNYPILOT
            )
        )
        assertEquals(
            setOf(TransportKind.COMMA_CONNECT),
            TransportActivation.activeTransports(
                Onboarding.Branch.OPENPILOT
            )
        )
        assertTrue(
            TransportActivation.activeTransports(
                Onboarding.Branch.NO_COMMA
            ).isEmpty()
        )
    }

    @Test fun switchTearsDownOldTransports() {
        val (teardown, activate) = TransportActivation.switchDelta(
            Onboarding.Branch.STAR_PILOT,
            Onboarding.Branch.SUNNYPILOT, sunnyBleProven = true
        )
        assertTrue(TransportKind.GALAXY_BLE in teardown)
        assertTrue(TransportKind.SUNNY_BLE in activate)
    }

    @Test fun otherSoftwareCommaConnectOnly() {
        assertEquals(
            listOf(ConnectivityMode.AUTO, ConnectivityMode.COMMA_CONNECT),
            ConnectivityModePolicy.visibleModes(Onboarding.Branch.OTHER))
        assertEquals(setOf(TransportKind.COMMA_CONNECT),
            TransportActivation.activeTransports(Onboarding.Branch.OTHER))
    }
    @Test fun noCommaPhoneOnlyNoTransports() {
        assertTrue(ConnectivityModePolicy.visibleModes(
            Onboarding.Branch.NO_COMMA).isEmpty())
        assertTrue(TransportActivation.activeTransports(
            Onboarding.Branch.NO_COMMA).isEmpty())
        assertFalse(TransportActivation.galaxyActive(
            Onboarding.Branch.NO_COMMA))
    }

    @Test fun athenaGatedWhileBluetoothTransport() {
        // Screenshot case: Bluetooth transport + stored Stock
        // preference/session -> no athena call/toast.
        for (mode in listOf(
            ConnectivityMode.GALAXY_BLUETOOTH,
            ConnectivityMode.GALAXY_LAN,
            ConnectivityMode.GALAXY_CLOUD,
            ConnectivityMode.SUNNY_BLE
        )) {
            assertFalse(mode.stored, ConnectivityModePolicy.athenaGate(
                mode, Onboarding.Branch.STAR_PILOT,
                NavTargetPreference.ATHENA, galaxyFresh = true
            ).allowed)
        }
        // Auto + Galaxy fresh + Star engine: gated.
        assertFalse(ConnectivityModePolicy.athenaGate(
            ConnectivityMode.AUTO, Onboarding.Branch.STAR_PILOT,
            NavTargetPreference.AUTO, galaxyFresh = true).allowed)
        // Auto + Galaxy fresh + explicit Stock: allowed, pill
        // shows Stock nav (visibly active).
        assertTrue(ConnectivityModePolicy.athenaGate(
            ConnectivityMode.AUTO, Onboarding.Branch.STAR_PILOT,
            NavTargetPreference.ATHENA, galaxyFresh = true).allowed)
        // Comma Connect: allowed. No comma: never, even test.
        assertTrue(ConnectivityModePolicy.athenaGate(
            ConnectivityMode.COMMA_CONNECT,
            Onboarding.Branch.OPENPILOT,
            NavTargetPreference.AUTO, galaxyFresh = false).allowed)
        assertFalse(ConnectivityModePolicy.athenaGate(
            ConnectivityMode.COMMA_CONNECT,
            Onboarding.Branch.NO_COMMA,
            NavTargetPreference.ATHENA, galaxyFresh = false,
            explicitTest = true).allowed)
        // Explicit Settings test allowed in Bluetooth mode.
        assertTrue(ConnectivityModePolicy.athenaGate(
            ConnectivityMode.GALAXY_BLUETOOTH,
            Onboarding.Branch.STAR_PILOT,
            NavTargetPreference.AUTO, galaxyFresh = true,
            explicitTest = true).allowed)
    }

    @Test fun dongleLearnSuffixConflictKept() {
        // Full ID from another comma (suffix mismatch) rejected.
        assertEquals(DongleLearn.Outcome.CONFLICT_KEPT_USER,
            DongleLearn.decide(null, "0123456789abcdef",
                knownSuffix = "9999"))
        assertEquals(DongleLearn.Outcome.POPULATED,
            DongleLearn.decide(null, "0123456789abcdef",
                knownSuffix = "cdef"))
        // Unverified replacement of existing learned ID kept out.
        assertEquals(DongleLearn.Outcome.CONFLICT_KEPT_USER,
            DongleLearn.decide(null, "0123456789abcdef",
                existingLearned = "fedcba9876543210"))
    }
}
