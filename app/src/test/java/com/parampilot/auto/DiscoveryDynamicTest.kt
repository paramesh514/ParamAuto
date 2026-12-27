package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pins Paramesh's 2026-12-26 rule: "fixed IP in code get rid of
 * it" — discovery is dynamic only (learned/last-known/user/ARP/
 * dynamic gateway, then the full 1..254 subnet scan in
 * discover(); quickCheck is learned/ARP/dynamic gateway only).
 * No historical fixed host-suffix candidate list may return, and
 * no personal-LAN subnet may appear in main or test sources.
 * Standard protocol gateways (172.31.254.1 comma hotspot,
 * 192.168.43.1 Android tethering) are not a personal LAN and
 * stay.
 */
class DiscoveryDynamicTest {

    private fun sourceFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate
            val appCandidate = File(dir, "app/$relative")
            if (appCandidate.isFile) return appCandidate
            dir = dir.parentFile
        }
        error("not found from ${System.getProperty("user.dir")}: $relative")
    }

    private fun mainSource(name: String): String =
        sourceFile("src/main/java/com/parampilot/auto/$name").readText()

    @Test
    fun networkScannerHasNoFixedHostSuffixCandidates() {
        val src = mainSource("NetworkScanner.kt")
        // "$base.21" style fixed suffixes and the 3..30 fast loop.
        assertFalse(
            Regex("[$]base[.]\\d").containsMatchIn(
                src.replace("\"Scanning subnet " + '$' + "base.0/24", "")
            )
        )
        assertFalse(src.contains("fastCandidates"))
        assertFalse(src.contains("3..30"))
    }

    @Test
    fun discoverStillFullScansWholeSubnet() {
        val src = mainSource("NetworkScanner.kt")
        assertTrue(src.contains("(1..254)"))
        assertTrue(src.contains("getArpClients()"))
        assertTrue(src.contains("getWifiGateway()"))
    }

    @Test
    fun noPersonalLanSubnetInScannerOrLearnedHost() {
        assertFalse(mainSource("NetworkScanner.kt").contains("192.168." + "68."))
        assertFalse(mainSource("LearnedCommaHost.kt").contains("192.168." + "68."))
    }

    @Test
    fun standardProtocolGatewaysKept() {
        assertEquals("172.31.254.1", GalaxyLinks.HOTSPOT_GATEWAY)
        assertTrue(mainSource("BleBridgeClient.kt").contains("192.168.43.1"))
    }

    @Test
    fun firstTryOrderLearnedScopesBeforeExtras() {
        val plan = LanScanScope.plan(
            wifiOn = true, hotspotOn = false,
            ifaces = listOf(LanScanScope.Iface("wlan0", "192.168.1.50"))
        )
        assertEquals(
            listOf("192.168.1.14", "192.168.1.9", "192.168.1.20"),
            LanScanScope.firstTryIps(
                plan, "192.168.1.14", null,
                listOf("192.168.1.9", "192.168.1.14", "192.168.1.20")
            )
        )
    }

    @Test
    fun firstTryDropsCloudAndMalformed() {
        val plan = LanScanScope.plan(
            wifiOn = true, hotspotOn = false,
            ifaces = listOf(LanScanScope.Iface("wlan0", "192.168.1.50"))
        )
        assertEquals(
            listOf("192.168.1.14"),
            LanScanScope.firstTryIps(
                plan, null, null,
                listOf("https://galaxy.firestar.link", "junk", "192.168.1.14")
            )
        )
    }
}
