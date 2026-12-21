package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * StarPilot 2026-12-19 (testing f3c459c): Jetlink's big models moved
 * to a separate `jetsonModels` list in /api/models/manager, catalog
 * big models stopped being selectable while Jetlink chooses the big
 * model, and `activeBigModel` can name a `jetlink:<hash>` id.
 */
class ModelManagerParseTest {

    private fun catalogModel(
        value: String,
        small: Boolean,
        installed: Boolean,
        selectable: Boolean?
    ): JSONObject {
        val m = JSONObject()
            .put("value", value)
            .put("label", value.uppercase())
            .put("version", "v1")
            .put("series", "")
            .put("released", "2026-12-01")
            .put("installed", installed)
            .put("downloadAvailable", true)
            .put("artifactSize", 100L)
            .put("small", small)
            .put("unavailableReason", "")
        if (selectable != null) m.put("selectable", selectable)
        return m
    }

    private fun jetsonModel(selectable: Boolean, where: String) = JSONObject()
        .put("value", "jetlink:0123456789abcdef")
        .put("label", "Jetson Big")
        .put("version", "v2")
        .put("series", "")
        .put("released", "2026-12-10")
        .put("installed", false)
        .put("selectable", selectable)
        .put("downloadAvailable", false)
        .put("deletable", false)
        .put("artifactSize", 0L)
        .put("small", false)
        .put("chestnut", false)
        .put("jetsonOnly", true)
        .put("jetson", JSONObject().put("where", where).put("size", 766_000_000L))
        .put("unavailableReason", "")

    private fun payload(jetlinkBig: Boolean): JSONObject = JSONObject()
        .put(
            "models", JSONArray()
                .put(catalogModel("small-a", small = true, installed = true, selectable = true))
                // Chestnut big: installed but not selectable under Jetlink.
                .put(catalogModel("big-b", small = false, installed = true, selectable = !jetlinkBig))
        )
        .put("jetsonModels", JSONArray().put(jetsonModel(jetlinkBig, "download")))
        .put("activeSmallModel", "small-a")
        .put("activeBigModel", if (jetlinkBig) "jetlink:0123456789abcdef" else "big-b")
        .put("currentModel", "small-a")
        .put("jetlinkBig", jetlinkBig)
        .put("bigTarget", if (jetlinkBig) "jetlink" else "chestnut")

    @Test
    fun jetsonModelsMergeIntoThePickList() {
        val items = ModelManagerRepository.parseModels(payload(jetlinkBig = true))
        assertEquals(listOf("small-a", "big-b", "jetlink:0123456789abcdef"), items.map { it.value })
        val jetson = items.last()
        assertTrue(jetson.jetsonOnly)
        assertFalse(jetson.small)
        assertFalse(jetson.installed)
        assertTrue(jetson.selectable)
        assertEquals("download", jetson.jetsonWhere)
        // The installed/selectable pick list now offers the Jetson model.
        assertTrue(items.filter { it.installed || it.selectable }.contains(jetson))
    }

    @Test
    fun activeJetsonPickResolvesLabelAndBadge() {
        val json = payload(jetlinkBig = true)
        val actives = ActiveModel.actives(json)
        assertEquals("jetlink:0123456789abcdef", actives.activeBig)
        assertEquals("Jetson Big", ActiveModel.labelForValue(json, actives.activeBig!!))
        assertEquals("Active Big", ActiveModel.badgeFor(actives.activeBig!!, actives))
    }

    @Test
    fun chestnutBigUnderJetlinkExplainsInsteadOfActivating() {
        val items = ModelManagerRepository.parseModels(payload(jetlinkBig = true))
        val chestnut = items.first { it.value == "big-b" }
        assertFalse(chestnut.selectable)
        assertEquals(
            "Jetlink chooses the big model — pick a Jetson model instead",
            ActiveModel.notSelectableReason(chestnut, jetlinkBig = true)
        )
        // Without Jetlink choosing Big, that explanation would be wrong.
        assertEquals(
            "This model cannot be selected right now",
            ActiveModel.notSelectableReason(chestnut, jetlinkBig = false)
        )
        assertTrue(
            ActiveModel.subtitleFor(chestnut, jetlinkBig = true)
                .endsWith("Not selectable while Jetlink chooses Big")
        )
        // Server-supplied unavailableReason takes priority in both subtitle and toast reason.
        val chestnutWithReason = chestnut.copy(unavailableReason = "Model incompatible")
        assertEquals(
            "Model incompatible",
            ActiveModel.notSelectableReason(chestnutWithReason, jetlinkBig = true)
        )
        assertTrue(
            ActiveModel.subtitleFor(chestnutWithReason, jetlinkBig = true)
                .endsWith("Model incompatible")
        )
        assertNull(ActiveModel.notSelectableReason(items.last(), jetlinkBig = true))
    }

    @Test
    fun jetsonRowWithoutJetlinkExplains() {
        val items = ModelManagerRepository.parseModels(payload(jetlinkBig = false))
        val jetson = items.last()
        assertFalse(jetson.selectable)
        assertEquals(
            "Turn on Jetlink to use this Jetson model",
            ActiveModel.notSelectableReason(jetson, jetlinkBig = false)
        )
        assertEquals("Big · Jetson · Jetson downloads it if needed · Not selectable", ActiveModel.subtitleFor(jetson))
        assertEquals("small-a · Small", ActiveModel.subtitleFor(items.first()))
    }

    @Test
    fun extractFindsActiveJetsonModelAndIgnoresJsonNull() {
        val json = payload(jetlinkBig = true)
        json.put("currentModel", JSONObject.NULL)
        json.getJSONArray("jetsonModels").getJSONObject(0)
            .put("active", true)
        assertEquals("Jetson Big", ActiveModel.extract(json))
        // Unselectable Jetson rows stay in the pick list.
        val items = ModelManagerRepository.parseModels(
            payload(jetlinkBig = false)
        )
        assertTrue(
            ModelManagerRepository.pickListModels(items)
                .any { it.jetsonOnly && !it.selectable }
        )
    }

    @Test
    fun oldServerWithoutJetsonListParsesAsBefore() {
        val json = JSONObject().put(
            "models", JSONArray()
                .put(catalogModel("small-a", small = true, installed = true, selectable = null))
                .put(catalogModel("big-b", small = false, installed = false, selectable = null))
                .put(JSONObject().put("value", ""))
        )
        val items = ModelManagerRepository.parseModels(json)
        assertEquals(listOf("small-a", "big-b"), items.map { it.value })
        // No selectable field: installed meant selectable on old builds.
        assertTrue(items[0].selectable)
        assertFalse(items[1].selectable)
        assertTrue(items.none { it.jetsonOnly })
    }

    @Test
    fun jsonNullsAndMissingJetsonFieldsAreSafe() {
        val jetson = jetsonModel(selectable = true, where = "jetson")
            .put("unavailableReason", JSONObject.NULL)
            .put("label", JSONObject.NULL)
        jetson.remove("small")
        val json = JSONObject()
            .put("models", JSONArray())
            .put("jetsonModels", JSONArray().put(jetson))
            .put("activeBigModel", "jetlink:0123456789abcdef")
        val item = ModelManagerRepository.parseModels(json).single()
        assertNull(item.unavailableReason)
        assertEquals("", item.label)
        assertEquals("jetlink:0123456789abcdef", item.displayLabel())
        assertEquals("Custom", item.copy(label = "Custom").displayLabel())
        assertFalse(item.small)
        assertEquals(766_000_000L, item.artifactSizeBytes)
        assertNull(ActiveModel.labelForValue(json, "jetlink:0123456789abcdef"))
        assertEquals("Built on the Jetson", ActiveModel.jetsonWhereText("jetson"))
        assertEquals("Already on the comma", ActiveModel.jetsonWhereText("comma"))
        assertNull(ActiveModel.jetsonWhereText("future-value"))
        assertNull(ActiveModel.jetsonWhereText(null))
        assertEquals(
            "Big · Jetson",
            ActiveModel.subtitleFor(item.copy(jetsonWhere = "future-value"))
        )
        // A server-supplied reason wins over the generic explanations.
        assertEquals(
            "Download required",
            ActiveModel.notSelectableReason(
                item.copy(selectable = false, unavailableReason = "Download required"),
                jetlinkBig = true
            )
        )
        assertTrue(ActiveModel.actives(payload(jetlinkBig = true)).jetlinkBig)
        assertFalse(ActiveModel.actives(payload(jetlinkBig = false)).jetlinkBig)
    }

    @Test
    fun latestModelsExcludeJetsonAndUnselectableJetsonUnderJetlinkExplains() {
        val items = ModelManagerRepository.parseModels(payload(jetlinkBig = true))
        // Jetson entry has the newest date but must not flood "latest".
        assertEquals(
            listOf("small-a", "big-b"),
            ModelManagerRepository.latestModels(items, 5).map { it.value }
        )
        val jetson = items.last().copy(selectable = false)
        assertEquals(
            "This Jetson model cannot be selected right now",
            ActiveModel.notSelectableReason(jetson, jetlinkBig = true)
        )
        assertTrue(
            ActiveModel.subtitleFor(jetson, jetlinkBig = true)
                .endsWith("Not selectable")
        )
    }

    @Test
    fun duplicateIdsKeepTheCatalogEntryAndNullIsEmpty() {
        val json = payload(jetlinkBig = true)
        json.getJSONArray("jetsonModels").put(catalogModel("big-b", false, false, true))
        val items = ModelManagerRepository.parseModels(json)
        assertEquals(3, items.size)
        assertFalse(items.first { it.value == "big-b" }.jetsonOnly)
        assertTrue(ModelManagerRepository.parseModels(null).isEmpty())
        assertTrue(ModelManagerRepository.parseModels(JSONObject()).isEmpty())
    }

    @Test
    fun jetsonModelsOnlyPayloadWithoutCatalogArrayParses() {
        val json = JSONObject()
            .put("jetsonModels", JSONArray().put(jetsonModel(selectable = true, where = "comma")))
            .put("activeBigModel", "jetlink:0123456789abcdef")
            .put("jetlinkBig", true)
        val items = ModelManagerRepository.parseModels(json)
        assertEquals(1, items.size)
        val jetson = items.single()
        assertEquals("jetlink:0123456789abcdef", jetson.value)
        assertTrue(jetson.jetsonOnly)
        assertFalse(jetson.small)
        assertEquals("comma", jetson.jetsonWhere)
        assertEquals("Jetson Big", ActiveModel.labelForValue(json, jetson.value))
        assertTrue(ModelManagerRepository.latestModels(items, 5).isEmpty())
    }

    @Test
    fun latestModelsHandlesUndatedEntriesWithoutError() {
        val dated = ModelManagerRepository.parseModels(
            JSONObject().put(
                "models", JSONArray()
                    .put(catalogModel("undated-a", small = true, installed = false, selectable = false).put("released", ""))
                    .put(catalogModel("dated-b", small = true, installed = false, selectable = false).put("released", "2026-12-15"))
            )
        )
        assertEquals(
            listOf("dated-b", "undated-a"),
            ModelManagerRepository.latestModels(dated, 5).map { it.value }
        )
    }

    @Test
    fun jetsonEntryWithSmallTrueStillParsesAsBig() {
        val json = JSONObject()
            .put(
                "models",
                JSONArray().put(
                    catalogModel("jetson-cat", small = true, installed = false, selectable = true)
                        .put("jetsonOnly", true)
                )
            )
            .put(
                "jetsonModels",
                JSONArray().put(jetsonModel(selectable = true, where = "jetson").put("small", true))
            )
        val items = ModelManagerRepository.parseModels(json)
        assertEquals(2, items.size)
        assertTrue(items.all { it.jetsonOnly && !it.small })
    }
}
