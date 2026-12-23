package com.parampilot.auto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pins the 2026-12-23 stale-Galaxy cleanup: dead wrappers stay
 * deleted, the BLE fetch bridge asset is real (it once shipped
 * blank, silently leaving Galaxy-over-BLE untunneled), and the
 * legacy pre-SG paths stay for non-SG commas.
 */
class StaleGalaxyCleanupTest {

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
    fun bleFetchBridgeAssetIsRealAndSpeaksTheNativeProtocol() {
        // Code only: the header comment names the same strings,
        // so contains() on the raw file would pass a gutted asset.
        val js = sourceFile("src/main/assets/bluetooth-fetch.js")
            .readLines()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
        assertTrue("bridge asset must not be blank", js.isNotBlank())
        assertTrue(js.contains("window.__galaxyBleReply"))
        assertTrue(js.contains("StarPilotBLE.request"))
        assertTrue(js.contains("StarPilotBLE.cancel"))
        assertTrue(js.contains("window.fetch = function"))
        assertTrue(js.contains("/data/runtime.json"))
        assertTrue(js.contains("/api/companion/runtime"))
        assertTrue(js.contains("bluetooth_unavailable"))
        assertTrue(js.contains("/api/recordings/"))
    }

    @Test
    fun deadGalaxyWrappersStayDeleted() {
        val all = listOf(
            "SettingsRepository.kt", "ModelManagerRepository.kt",
            "NavState.kt", "SgGalaxyClient.kt", "CommaPlaceActions.kt",
            "NavigationManager.kt", "EndRouteFlow.kt"
        ).joinToString("\n") { mainSource(it) }
        for (dead in listOf(
            "getFavoriteSlots", "saveFavoriteSlot", "PATH_FAVORITES_SLOTS",
            "getFlmCalibration", "parseFlmStatus", "GalaxyFlmStatus",
            "PATH_FLM", "removeCommaRecentSg", "clearCommaRecentsSg",
            "fun removeRecent", "fun clearRecents", "fun confirmed("
        )) {
            assertFalse("dead wrapper returned: $dead", all.contains(dead))
        }
    }

    @Test
    fun legacyPreSgPathsStayForNonSgCommas() {
        // Careful non-SG: current StarPilot dropped these, but
        // pre-SG commas (and Galaxy Cloud without a paired App
        // Key) still speak only the legacy shapes.
        assertTrue(mainSource("CommaClient.kt").contains("/api/params/all"))
        assertTrue(mainSource("NavigationManager.kt").contains("\"/api/navigation\""))
        assertTrue(mainSource("NetworkScanner.kt").contains("/api/device/status"))
        // …but an SG clear must not fall back to the legacy
        // DELETE current StarPilot no longer serves.
        val nav = mainSource("NavigationManager.kt")
        val auto = nav.substringAfter("fun clearCommaNavigationAuto")
            .substringBefore("fun clearCommaNavigation(")
        assertTrue(auto.contains("clearCommaNavigationSg"))
        assertTrue(auto.contains("clearCommaNavigation(endpoint"))
        assertFalse(auto.contains("legacyOk"))
    }
}
