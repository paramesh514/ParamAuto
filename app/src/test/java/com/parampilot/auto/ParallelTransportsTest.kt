package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parallel transports (Paramesh, 2026-12-30): all 7 run together. */
class ParallelTransportsTest {
    private val star = Onboarding.Branch.STAR_PILOT

    @Test fun starPilotHasAllSevenNamedTransports() {
        assertEquals(
            listOf("Comma Connect", "Galaxy BLE", "Galaxy Local",
                "Galaxy Cloud", "Param BLE", "Param Local",
                "Param Connect"),
            ParallelTransportPolicy.available(star).map { it.label })
    }

    @Test fun defaultsAllOnParallel() {
        assertEquals(7, ParallelTransportPolicy.defaults(star).size)
    }

    @Test fun toggleOneNeverDeselectsOthers() {
        var enabled = ParallelTransportPolicy.defaults(star)
        enabled = ParallelTransportPolicy.toggle(
            enabled, ParallelTransport.GALAXY_BLE, star)
        assertEquals(6, enabled.size)
        assertTrue(ParallelTransport.COMMA_CONNECT in enabled)
        assertTrue(ParallelTransport.PARAM_LOCAL in enabled)
        enabled = ParallelTransportPolicy.toggle(
            enabled, ParallelTransport.GALAXY_BLE, star)
        assertEquals(7, enabled.size)
    }

    @Test fun noCommaNoneAvailableOrTogglable() {
        assertTrue(ParallelTransportPolicy.available(
            Onboarding.Branch.NO_COMMA).isEmpty())
        assertTrue(ParallelTransportPolicy.toggle(
            emptySet(), ParallelTransport.COMMA_CONNECT,
            Onboarding.Branch.NO_COMMA).isEmpty())
    }

    @Test fun nonStarNoGalaxyButParamAndCommaConnect() {
        val avail = ParallelTransportPolicy.available(
            Onboarding.Branch.OPENPILOT)
        assertFalse(avail.any { it.isGalaxy })
        assertTrue(ParallelTransport.COMMA_CONNECT in avail)
        assertTrue(ParallelTransport.PARAM_CONNECT in avail)
    }

    @Test fun encodeDecodeRoundTripAndAllOff() {
        val set = setOf(ParallelTransport.COMMA_CONNECT,
            ParallelTransport.PARAM_LOCAL)
        assertEquals(set, ParallelTransportPolicy.decode(
            ParallelTransportPolicy.encode(set), star))
        assertTrue(ParallelTransportPolicy.decode("", star).isEmpty())
        assertEquals(7, ParallelTransportPolicy.decode(null, star).size)
        // Unknown / unavailable stored values dropped, never crash.
        assertEquals(setOf(ParallelTransport.COMMA_CONNECT),
            ParallelTransportPolicy.decode(
                "comma_connect,bogus,galaxy_ble",
                Onboarding.Branch.OPENPILOT))
    }

    @Test fun athenaRunsAlongsideGalaxy() {
        val all = ParallelTransportPolicy.defaults(star)
        assertTrue(ParallelTransportPolicy.athenaGate(all, star).allowed)
        val noCommaConnect = all - ParallelTransport.COMMA_CONNECT
        assertFalse(ParallelTransportPolicy.athenaGate(
            noCommaConnect, star).allowed)
        assertFalse(ParallelTransportPolicy.athenaGate(
            all, Onboarding.Branch.NO_COMMA).allowed)
    }

    @Test fun nullBranchDefaultsAllAndToggles() {
        assertEquals(7, ParallelTransportPolicy.decode(null, null).size)
        assertEquals(setOf(ParallelTransport.COMMA_CONNECT),
            ParallelTransportPolicy.decode("comma_connect", null))
        assertEquals(6, ParallelTransportPolicy.toggle(
            ParallelTransportPolicy.decode(null, null),
            ParallelTransport.GALAXY_BLE, null).size)
        assertTrue(ParallelTransportPolicy.athenaGate(
            emptySet(), null, explicitTest = true).allowed)
    }

    @Test fun paramGatesIndependent() {
        val set = ParallelTransportPolicy.defaults(star) -
            ParallelTransport.PARAM_LOCAL
        assertFalse(ParallelTransportPolicy.paramLocalEnabled(set))
        assertTrue(ParallelTransportPolicy.paramConnectEnabled(set))
        assertTrue(ParallelTransportPolicy.galaxyEnabled(set))
    }

    @Test fun priorityOrderDefaultsToListedOrder() {
        assertEquals(
            ParallelTransport.entries.toList(),
            ParallelTransportPolicy.decodeOrder(null, star))
        assertEquals(
            listOf(ParallelTransport.COMMA_CONNECT,
                ParallelTransport.PARAM_BLE,
                ParallelTransport.PARAM_LOCAL,
                ParallelTransport.PARAM_CONNECT),
            ParallelTransportPolicy.decodeOrder(
                null, Onboarding.Branch.OPENPILOT))
    }

    @Test fun priorityOrderDecodeDedupesAndAppendsMissing() {
        val order = ParallelTransportPolicy.decodeOrder(
            "param_local,comma_connect,param_local,bogus", star)
        assertEquals(ParallelTransport.PARAM_LOCAL, order[0])
        assertEquals(ParallelTransport.COMMA_CONNECT, order[1])
        assertEquals(7, order.size)
        assertEquals(7, order.distinct().size)
        // Unavailable stored transports dropped on software switch.
        val nonStar = ParallelTransportPolicy.decodeOrder(
            "galaxy_ble,param_connect",
            Onboarding.Branch.OPENPILOT)
        assertEquals(ParallelTransport.PARAM_CONNECT, nonStar[0])
        assertFalse(nonStar.any { it.isGalaxy })
    }

    @Test fun priorityMoveDragReorder() {
        val order = ParallelTransportPolicy.defaultOrder(star)
        val moved = ParallelTransportPolicy.move(order, 6, 0)
        assertEquals(ParallelTransport.PARAM_CONNECT, moved[0])
        assertEquals(ParallelTransport.COMMA_CONNECT, moved[1])
        assertEquals(order.toSet(), moved.toSet())
        // Clamped, never crashes.
        assertEquals(order,
            ParallelTransportPolicy.move(order, 0, 0))
        assertEquals(ParallelTransport.COMMA_CONNECT,
            ParallelTransportPolicy.move(order, 0, 99).last())
        assertTrue(ParallelTransportPolicy.move(
            emptyList(), 0, 1).isEmpty())
    }

    @Test fun sameDataUsesHighestPriorityTransport() {
        val order = listOf(
            ParallelTransport.PARAM_CONNECT,
            ParallelTransport.GALAXY_CLOUD,
            ParallelTransport.GALAXY_LOCAL,
            ParallelTransport.COMMA_CONNECT
        )
        // Data available via Cloud + Local: Cloud is higher here.
        assertEquals(ParallelTransport.GALAXY_CLOUD,
            ParallelTransportPolicy.highestPriority(order, setOf(
                ParallelTransport.GALAXY_LOCAL,
                ParallelTransport.GALAXY_CLOUD)))
        assertEquals(
            listOf(ParallelTransport.GALAXY_CLOUD,
                ParallelTransport.GALAXY_LOCAL),
            ParallelTransportPolicy.byPriority(order, setOf(
                ParallelTransport.GALAXY_LOCAL,
                ParallelTransport.GALAXY_CLOUD)))
        // Candidate missing from a stale order still serves.
        assertEquals(ParallelTransport.PARAM_BLE,
            ParallelTransportPolicy.highestPriority(
                order, setOf(ParallelTransport.PARAM_BLE)))
        assertEquals(null,
            ParallelTransportPolicy.highestPriority(
                order, emptySet()))
        // Galaxy routing follows the same drag order.
        assertEquals(
            listOf(ParallelTransport.GALAXY_CLOUD,
                ParallelTransport.GALAXY_LOCAL,
                ParallelTransport.GALAXY_BLE),
            ParallelTransportPolicy.galaxyByPriority(order))
    }

    @Test fun priorityOrderEncodeRoundTrip() {
        val order = ParallelTransportPolicy.move(
            ParallelTransportPolicy.defaultOrder(star), 4, 1)
        assertEquals(order, ParallelTransportPolicy.decodeOrder(
            ParallelTransportPolicy.encodeOrder(order), star))
    }
}
