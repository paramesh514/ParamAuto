package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapSourceChoiceTest {

    @Test
    fun aaPlan_ordersMapboxThenCommaThenFullStitch() {
        assertEquals(
            listOf(
                MapSourceChoice.AaSource.MAPBOX_STATIC,
                MapSourceChoice.AaSource.COMMA_STITCH,
                MapSourceChoice.AaSource.FULL_STITCH
            ),
            MapSourceChoice.aaPlan(isCommaLan = true, hasToken = true)
        )
    }

    @Test
    fun aaPlan_withoutCommaLan_omitsCommaStitch() {
        assertEquals(
            listOf(
                MapSourceChoice.AaSource.MAPBOX_STATIC,
                MapSourceChoice.AaSource.FULL_STITCH
            ),
            MapSourceChoice.aaPlan(isCommaLan = false, hasToken = true)
        )
    }

    @Test
    fun aaPlan_withoutToken_omitsMapbox() {
        assertEquals(
            listOf(
                MapSourceChoice.AaSource.COMMA_STITCH,
                MapSourceChoice.AaSource.FULL_STITCH
            ),
            MapSourceChoice.aaPlan(isCommaLan = true, hasToken = false)
        )
        assertEquals(
            listOf(MapSourceChoice.AaSource.FULL_STITCH),
            MapSourceChoice.aaPlan(isCommaLan = false, hasToken = false)
        )
    }

    @Test
    fun carTileSourceJournalLine_mapboxActiveOnCommaLan() {
        val line = MapSourceChoice.carTileSourceJournalLine(
            bitmapSource = "MAPBOX",
            hasToken = true,
            usePhoneMapboxKey = true,
            isCommaLan = true
        )
        assertEquals(
            "car map tile source=MAPBOX plan=[MAPBOX_STATIC,COMMA_STITCH,FULL_STITCH] " +
                "hasToken=true usePhoneMapboxKey=true isCommaLan=true",
            line
        )
    }

    @Test
    fun carTileSourceJournalLine_mapboxSkippedBecauseKeyToggleOff_fallsBackToOsm() {
        val line = MapSourceChoice.carTileSourceJournalLine(
            bitmapSource = "OSM",
            hasToken = false,
            usePhoneMapboxKey = false,
            isCommaLan = false
        )
        assertEquals(
            "car map tile source=OSM plan=[FULL_STITCH] " +
                "hasToken=false usePhoneMapboxKey=false isCommaLan=false",
            line
        )
    }

    @Test
    fun carTileSourceJournalLine_mapboxKeyToggleOnButNoToken_fallsBackToCommaLocal() {
        val line = MapSourceChoice.carTileSourceJournalLine(
            bitmapSource = "COMMA_LOCAL",
            hasToken = false,
            usePhoneMapboxKey = true,
            isCommaLan = true
        )
        assertEquals(
            "car map tile source=COMMA_LOCAL plan=[COMMA_STITCH,FULL_STITCH] " +
                "hasToken=false usePhoneMapboxKey=true isCommaLan=true",
            line
        )
    }

    @Test
    fun carTileSourceJournalLine_mapboxInPlanButFellBackToOsm() {
        val line = MapSourceChoice.carTileSourceJournalLine(
            bitmapSource = "OSM",
            hasToken = true,
            usePhoneMapboxKey = true,
            isCommaLan = false
        )
        assertEquals(
            "car map tile source=OSM plan=[MAPBOX_STATIC,FULL_STITCH] " +
                "hasToken=true usePhoneMapboxKey=true isCommaLan=false",
            line
        )
    }

    @Test
    fun carTileSourceJournalLine_noneAndBlankBitmapSourceNormalized() {
        val explicitNone = MapSourceChoice.carTileSourceJournalLine(
            bitmapSource = "NONE",
            hasToken = false,
            usePhoneMapboxKey = false,
            isCommaLan = false
        )
        val blankSource = MapSourceChoice.carTileSourceJournalLine(
            bitmapSource = "   ",
            hasToken = false,
            usePhoneMapboxKey = false,
            isCommaLan = false
        )
        val paddedSource = MapSourceChoice.carTileSourceJournalLine(
            bitmapSource = " MAPBOX ",
            hasToken = true,
            usePhoneMapboxKey = true,
            isCommaLan = false
        )
        assertEquals(
            "car map tile source=NONE plan=[FULL_STITCH] " +
                "hasToken=false usePhoneMapboxKey=false isCommaLan=false",
            explicitNone
        )
        assertEquals(explicitNone, blankSource)
        assertTrue(paddedSource.startsWith("car map tile source=MAPBOX "))
    }

    @Test
    fun carTileSourceJournalLine_acceptsExplicitPlanIncludingEmpty() {
        val emptyPlan = MapSourceChoice.carTileSourceJournalLine(
            bitmapSource = "NONE",
            hasToken = false,
            usePhoneMapboxKey = false,
            isCommaLan = false,
            plan = emptyList()
        )
        assertEquals(
            "car map tile source=NONE plan=[] " +
                "hasToken=false usePhoneMapboxKey=false isCommaLan=false",
            emptyPlan
        )
    }

    @Test
    fun carTileSourceJournalLine_reportsPresenceOnlyNotTokenValues() {
        val line = MapSourceChoice.carTileSourceJournalLine(
            bitmapSource = "MAPBOX",
            hasToken = true,
            usePhoneMapboxKey = true,
            isCommaLan = false
        )
        assertTrue(line.contains("hasToken=true"))
        assertTrue(line.contains("usePhoneMapboxKey=true"))
        assertFalse(line.contains("pk."))
        assertFalse(line.contains("sk."))
        assertFalse(line.contains("access_token"))
    }

    @Test
    fun carMapboxFailureJournalLine_formatsHttpCodeWithoutSecrets() {
        assertEquals(
            "car map mapbox fetch failed: http=401",
            MapSourceChoice.carMapboxFailureJournalLine(401)
        )
        assertEquals(
            "car map mapbox fetch failed: http=429",
            MapSourceChoice.carMapboxFailureJournalLine(429)
        )
        assertEquals(
            "car map mapbox fetch failed: http=503",
            MapSourceChoice.carMapboxFailureJournalLine(503)
        )
    }

    @Test
    fun mapboxRetryDue_respectsTokenSourceAndInterval() {
        assertFalse(
            MapSourceChoice.mapboxRetryDue(
                hasToken = false,
                currentIsMapbox = false,
                msSinceLastAttempt = null
            )
        )
        assertFalse(
            MapSourceChoice.mapboxRetryDue(
                hasToken = true,
                currentIsMapbox = true,
                msSinceLastAttempt = null
            )
        )
        assertTrue(
            MapSourceChoice.mapboxRetryDue(
                hasToken = true,
                currentIsMapbox = false,
                msSinceLastAttempt = null
            )
        )
        assertFalse(
            MapSourceChoice.mapboxRetryDue(
                hasToken = true,
                currentIsMapbox = false,
                msSinceLastAttempt = MapSourceChoice.RETRY_INTERVAL_MS - 1L
            )
        )
        assertTrue(
            MapSourceChoice.mapboxRetryDue(
                hasToken = true,
                currentIsMapbox = false,
                msSinceLastAttempt = MapSourceChoice.RETRY_INTERVAL_MS
            )
        )
    }
}
