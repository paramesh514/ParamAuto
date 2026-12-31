package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Connection priority (Paramesh, 2026-12-31): drag order decides
 * which transport serves data that multiple transports can
 * provide — Galaxy health selection, rescue, and Auto ranking.
 */
class ConnectionPriorityTest {

    private fun healthyTable(now: Long): TransportHealth.Table {
        var table = TransportHealth.Table()
        for (path in TransportHealth.Path.values()) {
            table = TransportHealth.onConfigured(table, path, true)
            table = TransportHealth.onBeat(table, path, true, now)
        }
        return table
    }

    @Test fun healthSelectionUsesUserPriority() {
        val now = 100_000L
        val table = healthyTable(now)
        // Default: Local first.
        assertEquals(TransportHealth.Path.LOCAL,
            TransportHealth.select(table, now))
        // User dragged Cloud above Local: Cloud serves the data.
        val cloudFirst = listOf(
            TransportHealth.Path.CLOUD,
            TransportHealth.Path.LOCAL,
            TransportHealth.Path.BLUETOOTH
        )
        assertEquals(TransportHealth.Path.CLOUD,
            TransportHealth.select(table, now, cloudFirst))
        assertEquals(cloudFirst,
            TransportHealth.healthyPaths(table, now, cloudFirst))
        // Rescue after Cloud fails goes to next priority, Local.
        assertEquals(TransportHealth.Path.LOCAL,
            TransportHealth.rescuePath(
                table, TransportHealth.Path.CLOUD, now, cloudFirst))
    }

    @Test fun offTransportNeverServes() {
        val now = 100_000L
        val table = healthyTable(now)
        // Only Cloud eligible (Local/BLE toggled Off): only Cloud.
        assertEquals(listOf(TransportHealth.Path.CLOUD),
            TransportHealth.healthyPaths(
                table, now, listOf(TransportHealth.Path.CLOUD)))
        assertEquals(null, TransportHealth.select(
            table, now, emptyList()))
    }

    @Test fun autoOrderAndRankUseUserPriority() {
        val cloudFirst = listOf(
            CommaClient.MODE_CLOUD,
            CommaClient.MODE_LOCAL,
            CommaClient.MODE_BLUETOOTH
        )
        assertEquals(cloudFirst, TransportReadiness.autoOrder(
            hasPairingKey = true, hasGalaxyUrl = true,
            hasPassword = true, priorityModes = cloudFirst))
        assertEquals("Galaxy -> Local -> Bluetooth",
            TransportReadiness.autoOrderText(
                true, true, true, cloudFirst))
        // Unready transports still held back, order preserved.
        assertEquals(
            listOf(CommaClient.MODE_CLOUD, CommaClient.MODE_LOCAL),
            TransportReadiness.autoOrder(
                hasPairingKey = false, hasGalaxyUrl = true,
                hasPassword = true, priorityModes = cloudFirst))
        assertTrue(TransportReadiness.outranks(
            NavStateManager.TransportType.CLOUD,
            NavStateManager.TransportType.IP, cloudFirst))
        assertFalse(TransportReadiness.outranks(
            NavStateManager.TransportType.IP,
            NavStateManager.TransportType.CLOUD, cloudFirst))
        assertEquals(NavStateManager.TransportType.CLOUD,
            TransportReadiness.autoChoice(
                localAvailable = true, bleConnected = true,
                cloudConfigured = true, priorityModes = cloudFirst))
        // Default priority unchanged.
        assertEquals(NavStateManager.TransportType.IP,
            TransportReadiness.autoChoice(
                localAvailable = true, bleConnected = true,
                cloudConfigured = true))
    }

    @Test fun arbiterPromotionFollowsUserPriority() {
        val cloudFirst = listOf(
            CommaClient.MODE_CLOUD,
            CommaClient.MODE_LOCAL,
            CommaClient.MODE_BLUETOOTH
        )
        // Cloud above Local: Local -> Cloud is a promotion now.
        assertTrue(TransportArbiter.decide(
            current = NavStateManager.TransportType.IP,
            proposed = NavStateManager.TransportType.CLOUD,
            source = TransportArbiter.Source.SELECTION,
            previous = null, lastChangeMs = 0, nowMs = 10_000,
            priorityModes = cloudFirst
        ).accept)
        // And Cloud -> Local is downward under this order.
        assertFalse(TransportArbiter.decide(
            current = NavStateManager.TransportType.CLOUD,
            proposed = NavStateManager.TransportType.IP,
            source = TransportArbiter.Source.SELECTION,
            previous = null, lastChangeMs = 0, nowMs = 10_000,
            priorityModes = cloudFirst
        ).accept)
    }

    @Test fun arbiterRejectsOffTransportFromNone() {
        // Local toggled Off (absent from priority): never serves,
        // even from NONE.
        assertFalse(TransportArbiter.decide(
            current = NavStateManager.TransportType.NONE,
            proposed = NavStateManager.TransportType.IP,
            source = TransportArbiter.Source.SELECTION,
            previous = null, lastChangeMs = 0, nowMs = 10_000,
            priorityModes = listOf(CommaClient.MODE_CLOUD)
        ).accept)
        assertTrue(TransportArbiter.decide(
            current = NavStateManager.TransportType.NONE,
            proposed = NavStateManager.TransportType.CLOUD,
            source = TransportArbiter.Source.SELECTION,
            previous = null, lastChangeMs = 0, nowMs = 10_000,
            priorityModes = listOf(CommaClient.MODE_CLOUD)
        ).accept)
    }
    @Test fun arbiterDwellBypassedWhenCurrentToggledOff() {
        // Current (IP) toggled Off: switching back to previous
        // (CLOUD) inside flap dwell must still be accepted.
        assertTrue(TransportArbiter.decide(
            current = NavStateManager.TransportType.IP,
            proposed = NavStateManager.TransportType.CLOUD,
            source = TransportArbiter.Source.SELECTION,
            previous = NavStateManager.TransportType.CLOUD,
            lastChangeMs = 9_000, nowMs = 10_000,
            priorityModes = listOf(CommaClient.MODE_CLOUD)
        ).accept)
        // Heartbeat cannot reactivate an Off transport.
        assertFalse(TransportArbiter.decide(
            current = NavStateManager.TransportType.NONE,
            proposed = NavStateManager.TransportType.IP,
            source = TransportArbiter.Source.HEARTBEAT,
            previous = null, lastChangeMs = 0, nowMs = 10_000,
            priorityModes = listOf(CommaClient.MODE_CLOUD)
        ).accept)
    }
}
