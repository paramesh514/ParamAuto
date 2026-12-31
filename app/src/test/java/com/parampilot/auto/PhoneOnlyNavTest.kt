package com.parampilot.auto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneOnlyNavTest {
    @Test fun commaOfflinePhoneOnline() {
        assertTrue(PhoneOnlyNav.shouldUsePhoneOnly("offline", true, null))
        assertTrue(PhoneOnlyNav.shouldUsePhoneOnly("OFFLINE", true, null))
    }
    @Test fun presenceNeedsFreshContact() {
        val now = 1_000_000L
        // Saved endpoint + stale found flag, no contact: standalone.
        assertFalse(CommaPresence.isPresent(false, false, true, 0L, now, false))
        // Contact 60s ago on cloud: stale, hide comma UI.
        assertFalse(CommaPresence.isPresent(false, false, true, now - 60_000, now, false))
        // Fresh heartbeat, endpoint known: present even if a
        // single poll just flipped commaFound false (blip).
        assertTrue(CommaPresence.isPresent(false, false, true, now - 2_000, now, false))
        // BLE window is longer.
        assertTrue(CommaPresence.isPresent(false, true, false, now - 40_000, now, true))
        assertFalse(CommaPresence.isPresent(false, true, false, now - 60_000, now, true))
        // No endpoint, however fresh: absent. Simulation: present.
        assertFalse(CommaPresence.isPresent(false, false, false, now, now, false))
        assertTrue(CommaPresence.isPresent(true, false, false, 0L, now, false))
        // Background BLE in AUTO is not presence (review HIGH):
        // dropped Local/Cloud + GATT-connected maintainer + 30s-old
        // non-BT contact must read standalone, not 45s-alive.
        assertFalse(CommaPresence.isPresent(false, true, true, now - 30_000, now, false))
        assertFalse(CommaPresence.isPresent(false, true, true, now - 30_000, now, false))
        // Exact freshness boundaries are inclusive.
        assertTrue(CommaPresence.isPresent(false, false, true, now - 20_000, now, false))
        assertFalse(CommaPresence.isPresent(false, false, true, now - 20_001, now, false))
        assertTrue(CommaPresence.isPresent(false, true, false, now - 45_000, now, true))
        assertFalse(CommaPresence.isPresent(false, true, false, now - 45_001, now, true))
        // Backward clock step: future-stamped contact is fresh.
        assertTrue(CommaPresence.isPresent(false, false, true, now + 5_000, now, false))
        // r4 HIGH: Bluetooth transport + BLE disconnected + saved
        // LAN endpoint + fresh contact is NOT present.
        assertFalse(CommaPresence.isPresent(false, false, true, now - 1_000, now, true))
    }

    @Test fun heartbeatBeforeTransportSwitchStillPresents() {
        // r4 HIGH: contact stamped for IP while activeTransport is
        // still NONE; adopting IP must immediately read present
        // (setActiveTransport refreshes presence), no ticker wait.
        NavStateManager.clearCommaContact()
        NavStateManager.commaIp = "192.168.1.50"
        NavStateManager.setActiveTransport(
            NavStateManager.TransportType.NONE, TransportArbiter.Source.MANUAL)
        try {
            NavStateManager.noteCommaContact(NavStateManager.TransportType.IP)
            assertFalse(NavStateManager.isConnected)
            NavStateManager.setActiveTransport(
                NavStateManager.TransportType.IP, TransportArbiter.Source.HEARTBEAT)
            assertTrue(NavStateManager.isConnected)
        } finally {
            NavStateManager.clearCommaContact()
            NavStateManager.commaIp = null
            NavStateManager.setActiveTransport(
                NavStateManager.TransportType.NONE, TransportArbiter.Source.MANUAL)
        }
    }
    @Test fun disconnectClearsInternetReports() {
        val networks = GalaxyNetworks(
            editable = true, prefer = "wifi", pauseHotspot = true,
            cellularEnabled = false, cellularConnected = false,
            cellularType = "", cellularOperator = "", link = "wifi",
            linkChangedAt = 0.0, networks = emptyList(),
            available = emptyList(), lastJoin = null)
        try {
            NavStateManager.commaNetwork = "unknown"
            NavStateManager.commaNetworks = networks
            val epoch = NavStateManager.commaConnectionEpoch
            NavStateManager.clearCommaContact()
            org.junit.Assert.assertNull(NavStateManager.commaNetwork)
            org.junit.Assert.assertNull(NavStateManager.commaNetworks)
            // Stale-epoch store rejected; current epoch accepted.
            org.junit.Assert.assertFalse(
                NavStateManager.storeCommaNetworks(networks, epoch))
            org.junit.Assert.assertNull(NavStateManager.commaNetworks)
            org.junit.Assert.assertTrue(NavStateManager.storeCommaNetworks(
                networks, NavStateManager.commaConnectionEpoch))
        } finally {
            NavStateManager.clearCommaInternetReports()
        }
    }
    @Test fun otherwiseNormalSend() {
        assertFalse(PhoneOnlyNav.shouldUsePhoneOnly("online", true, null))
        assertFalse(PhoneOnlyNav.shouldUsePhoneOnly("unknown", true, null))
        assertFalse(PhoneOnlyNav.shouldUsePhoneOnly(null, true, null))
        assertFalse(PhoneOnlyNav.shouldUsePhoneOnly("offline", false, null))
        // Link none + snapshot unknown agrees with Net pill: offline.
        assertTrue(PhoneOnlyNav.shouldUsePhoneOnly("unknown", true, "none"))
        assertFalse(PhoneOnlyNav.shouldUsePhoneOnly("unknown", true, "wifi"))
    }
    @Test fun noCommaHidesConnectionModeUi() {
        // Branch signal, mode signal, and both hide it.
        assertTrue(PhoneOnlyNav.isNoComma(
            Onboarding.Branch.NO_COMMA, CommaClient.MODE_AUTO))
        assertTrue(PhoneOnlyNav.isNoComma(
            Onboarding.Branch.STAR_PILOT, CommaClient.MODE_PHONE_ONLY))
        assertTrue(PhoneOnlyNav.isNoComma(null, "none"))
        assertFalse(PhoneOnlyNav.connectionModeUiVisible(
            Onboarding.Branch.NO_COMMA, CommaClient.MODE_PHONE_ONLY))
        // Comma software keeps connection mode, connected or not.
        assertTrue(PhoneOnlyNav.connectionModeUiVisible(
            Onboarding.Branch.STAR_PILOT, CommaClient.MODE_AUTO))
        assertTrue(PhoneOnlyNav.connectionModeUiVisible(
            Onboarding.Branch.OPENPILOT, CommaClient.MODE_COMMA_CONNECT))
        assertTrue(PhoneOnlyNav.connectionModeUiVisible(null, null))
        // Search: connection_mode hidden only in No comma;
        // phone settings stay, comma settings need a comma.
        assertFalse(PhoneOnlyNav.settingVisible(
            "connection_mode", commaConnected = false, noComma = true))
        assertFalse(PhoneOnlyNav.settingVisible(
            "connection_mode", commaConnected = true, noComma = true))
        assertTrue(PhoneOnlyNav.settingVisible(
            "connection_mode", commaConnected = false, noComma = false))
        assertTrue(PhoneOnlyNav.settingVisible(
            "phone_data", commaConnected = false, noComma = true))
        assertFalse(PhoneOnlyNav.settingVisible(
            "software", commaConnected = false, noComma = true))
        // Branch alone (mode still auto) hides; simulation
        // (commaConnected=true) must not leak comma settings.
        assertFalse(PhoneOnlyNav.connectionModeUiVisible(
            Onboarding.Branch.NO_COMMA, CommaClient.MODE_AUTO))
        assertFalse(PhoneOnlyNav.settingVisible(
            "software", commaConnected = true, noComma = true))
        assertFalse(PhoneOnlyNav.commaSettingsVisible(
            commaConnected = true, noComma = true))
        assertTrue(PhoneOnlyNav.settingVisible(
            "software_type", commaConnected = false, noComma = true))
        // Search way-back finds software type, not connection.
        for (q in listOf("no comma", "phone only")) {
            val ids = SettingsSearchIndex.search(q).map { it.id }
            assertTrue(ids.contains("software_type"))
        }
    }
    @Test fun commaConnectModeNeverStandalone() {
        // Central gate (review 6): no comma + phone online
        // would standalone in auto, never in comma_connect.
        assertTrue(PhoneOnlyNav.shouldNavigateStandalone(
            connectionMode = "auto", commaConnected = false,
            commaNetwork = null, commaLink = null,
            phoneInternet = true))
        assertFalse(PhoneOnlyNav.shouldNavigateStandalone(
            connectionMode = CommaClient.MODE_COMMA_CONNECT,
            commaConnected = false, commaNetwork = null,
            commaLink = null, phoneInternet = true))
    }
}
