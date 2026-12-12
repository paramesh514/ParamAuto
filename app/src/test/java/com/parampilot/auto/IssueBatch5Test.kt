package com.parampilot.auto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** I-07 private-host scoping + I-17 coordinate identity edge cases. */
class IssueBatch5Test {

    @Test
    fun privateLanHostsAccepted() {
        for (h in listOf(
            "192.168.1.10", "10.0.0.5", "172.16.0.1", "172.31.255.254",
            "127.0.0.1", "localhost", "::1"
        )) assertTrue(h, PrivateHostPolicy.isPrivateLanHost(h))
    }

    @Test
    fun public172AndLookalikesRejected() {
        for (h in listOf(
            "172.32.0.1", "172.255.0.1", "172.15.0.1", "8.8.8.8",
            "192.169.1.1", "evil192.168.1.1.com", "192.168.1.999",
            "example.com", "", null
        )) assertFalse("$h", PrivateHostPolicy.isPrivateLanHost(h))
    }

    @Test
    fun galaxyHostsScoped() {
        assertTrue(PrivateHostPolicy.isGalaxyBridgeHostAllowed("galaxy.firestar.link"))
        assertTrue(PrivateHostPolicy.isGalaxyBridgeHostAllowed("192.168.68.9"))
        assertFalse(PrivateHostPolicy.isGalaxyBridgeHostAllowed("abc.firestar.link"))
        assertFalse(PrivateHostPolicy.isGalaxyBridgeHostAllowed("evilfirestar.link"))
        assertFalse(PrivateHostPolicy.isGalaxyBridgeHostAllowed(".firestar.link"))
        assertFalse(PrivateHostPolicy.isGalaxyBridgeHostAllowed("172.100.0.1"))
        // Navigation: tunnel HTTPS only, LAN http/https.
        assertTrue(PrivateHostPolicy.isGalaxyNavigationAllowed("https", "galaxy.firestar.link"))
        assertFalse(PrivateHostPolicy.isGalaxyNavigationAllowed("http", "galaxy.firestar.link"))
        assertTrue(PrivateHostPolicy.isGalaxyNavigationAllowed("http", "192.168.68.9"))
        assertFalse(PrivateHostPolicy.isGalaxyNavigationAllowed("https", "example.com"))
        assertFalse(PrivateHostPolicy.isGalaxyNavigationAllowed("file", "192.168.68.9"))
    }

    @Test
    fun octalAndSignedOctetsRejected() {
        // Browsers parse leading-zero octets as octal: 010.0.0.1
        // is public 8.0.0.1, 0172.020.0.1 is public 122.16.0.1.
        for (h in listOf("010.0.0.1", "0172.020.0.1", "+10.0.0.1", "-10.0.0.1", "192.168.01.1"))
            assertFalse(h, PrivateHostPolicy.isPrivateLanHost(h))
        assertTrue(PrivateHostPolicy.isPrivateLanHost("[::1]"))
        assertTrue(PrivateHostPolicy.isPrivateLanHost("100.100.1.2"))
        assertTrue(PrivateHostPolicy.isPrivateLanHost("169.254.1.2"))
    }

    @Test
    fun singleZeroCoordinateIsValid() {
        // Greenwich meridian / equator destinations (I-17).
        assertTrue(NavDestination("Greenwich", "", 51.47, 0.0).hasCoordinates)
        assertTrue(NavDestination("Equator", "", 0.0, -78.5).hasCoordinates)
        // Both-zero stays the unset sentinel; out-of-range rejected.
        assertFalse(NavDestination("Unset", "", 0.0, 0.0).hasCoordinates)
        assertFalse(NavDestination("Bad", "", 91.0, 10.0).hasCoordinates)
        assertFalse(NavDestination("Bad", "", 10.0, 181.0).hasCoordinates)
        assertFalse(NavDestination("Bad", "", Double.NaN, 10.0).hasCoordinates)
    }
}
