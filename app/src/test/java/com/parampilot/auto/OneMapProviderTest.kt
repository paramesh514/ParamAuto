package com.parampilot.auto

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * One map provider, whole car screen (Paramesh, 2026-12-19 photo:
 * left half OSM tiles, right half comma tiles). Root causes were
 * per-tile comma->OSM fallback inside one stitch and a tile disk
 * cache keyed without provider, so fallback tiles were later
 * served as comma tiles.
 */
class OneMapProviderTest {

    private lateinit var tempDir: File

    private fun fakePng(label: String): ByteArray {
        val header = byteArrayOf(
            0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
        return header + label.toByteArray() + ByteArray(64) { 0x20 }
    }

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("one_provider_test").toFile()
        CommaTileDiskCache.initForTesting(tempDir)
    }

    @After
    fun tearDown() {
        CommaTileDiskCache.clearCache()
        tempDir.deleteRecursively()
    }

    @Test
    fun commaStitchWinsOnlyWhenItCoversWholeFrame() {
        // Photo case: comma covers roughly half the frame.
        assertFalse(StitchPolicy.isUsableForSource(6, 12, requireComplete = true))
        assertFalse(StitchPolicy.isUsableForSource(11, 12, requireComplete = true))
        assertTrue(StitchPolicy.isUsableForSource(12, 12, requireComplete = true))
        assertFalse(StitchPolicy.isUsableForSource(0, 0, requireComplete = true))
    }

    @Test
    fun lastSourceKeepsHalfTilesBar() {
        assertTrue(StitchPolicy.isUsableForSource(6, 12, requireComplete = false))
        assertFalse(StitchPolicy.isUsableForSource(5, 12, requireComplete = false))
    }

    @Test
    fun diskCacheNeverServesOneProvidersTileAsAnother() {
        val commaBytes = fakePng("comma_tile")
        val osmBytes = fakePng("osm_tile")
        val z = 15; val x = 6000; val y = 13000

        CommaTileDiskCache.putTileBytes(
            z, x, y, "light", commaBytes, CommaTileDiskCache.SOURCE_COMMA)
        // Same z/x/y/theme, other provider: must miss, not return comma.
        assertNull(CommaTileDiskCache.getTileBytes(
            z, x, y, "light", CommaTileDiskCache.SOURCE_OSM))
        assertNull(CommaTileDiskCache.getTileBytes(
            z, x, y, "light", CommaTileDiskCache.SOURCE_CARTO))

        CommaTileDiskCache.putTileBytes(
            z, x, y, "light", osmBytes, CommaTileDiskCache.SOURCE_OSM)
        // Disk writes are async; poll like CommaTileDiskCacheTest.
        var commaLoaded: ByteArray? = null
        var osmLoaded: ByteArray? = null
        val deadline = System.currentTimeMillis() + 1500L
        while (System.currentTimeMillis() < deadline &&
            (commaLoaded == null || osmLoaded == null)) {
            commaLoaded = CommaTileDiskCache.getTileBytes(
                z, x, y, "light", CommaTileDiskCache.SOURCE_COMMA)
            osmLoaded = CommaTileDiskCache.getTileBytes(
                z, x, y, "light", CommaTileDiskCache.SOURCE_OSM)
            if (commaLoaded == null || osmLoaded == null) Thread.sleep(20)
        }
        assertArrayEquals(commaBytes, commaLoaded)
        assertArrayEquals(osmBytes, osmLoaded)
    }

    @Test
    fun diskFilesAreProviderScopedOnDisk() {
        val z = 15; val x = 6001; val y = 13001
        CommaTileDiskCache.putTileBytes(
            z, x, y, "light", fakePng("comma_disk"), CommaTileDiskCache.SOURCE_COMMA)
        val commaFile = File(tempDir,
            "comma_tiles_v2/comma/light/${z}_${x}_${y}.png")
        val deadline = System.currentTimeMillis() + 1500L
        while (!commaFile.exists() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertTrue("comma tile must land in comma/ scope", commaFile.exists())
        assertFalse(File(tempDir,
            "comma_tiles_v2/osm/light/${z}_${x}_${y}.png").exists())
    }

    @Test
    fun commaSourceNeverFallsBackToOsmPerTile() {
        // No comma base URL, no cached tile: COMMA must return null
        // (frame-level fallthrough), never fetch an OSM tile.
        val provider = MapTileProvider(getBaseUrl = { null })
        assertNull(provider.getTileResult(
            15, 6123, 13123, isNight = true, MapTileProvider.TileSource.COMMA))
    }

    @Test
    fun unknownProviderNeverCoercedToComma() {
        try {
            CommaTileDiskCache.getTileBytes(15, 1, 2, "light", "mapbox")
            org.junit.Assert.fail("unknown source must throw")
        } catch (expected: IllegalArgumentException) {
            // expected: no silent comma scope
        }
    }

    @Test
    fun commaPublishesOnlyCompleteFrame() {
        assertTrue(StitchPolicy.publishThresholdForSource(
            12, hasCurrentFrame = true, requireComplete = true) == 12)
        assertTrue(StitchPolicy.publishThresholdForSource(
            12, hasCurrentFrame = false, requireComplete = true) == 12)
        assertTrue(StitchPolicy.publishThresholdForSource(
            12, hasCurrentFrame = true, requireComplete = false) == 6)
    }

    @Test
    fun planFallsThroughToWholeOsmStitchAfterComma() {
        val plan = MapSourceChoice.aaPlan(isCommaLan = true, hasToken = false)
        assertTrue(plan.indexOf(MapSourceChoice.AaSource.COMMA_STITCH) <
            plan.indexOf(MapSourceChoice.AaSource.FULL_STITCH))
    }
}
