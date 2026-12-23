package com.parampilot.auto

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Model Laboratory pair (tracker idea #18, 2026-12-19):
 * GET/POST /api/models/laboratory, contract verified against
 * StarPilot models/laboratory.py.
 */
class ModelLaboratoryTest {

    private fun modelJson(
        value: String,
        small: Boolean = true,
        eligible: Boolean = true,
        chestnut: Boolean = true,
        available: Boolean = true,
        installed: Boolean = true,
        checking: Boolean = false
    ) = JSONObject()
        .put("value", value)
        .put("label", value.uppercase())
        .put("version", "v14")
        .put("small", small)
        .put("modelLabEligible", eligible)
        .put("modelLabChestnut", chestnut)
        .put("modelLabArtifactAvailable", available)
        .put("modelLabArtifactInstalled", installed)
        .put("checking", checking)
        .put("modelLabStatus", "installed")
        .put("modelLabReason", "")
        .put("artifactSize", 123_000_000L)

    private fun snapshotJson(
        enabled: Boolean = false,
        lateral: String = "",
        longitudinal: String = "",
        runtimeSupported: Boolean = true,
        chestnutReady: Boolean = true,
        downloading: Boolean = false,
        models: List<JSONObject> = listOf(
            modelJson("small-a"),
            modelJson("big-b", small = false),
            modelJson("big-c", small = false),
            modelJson("plain-d", chestnut = false),
            modelJson("plain-e", chestnut = false),
            modelJson("missing-f", installed = false),
            modelJson("old-g", eligible = false)
        )
    ): JSONObject {
        val arr = org.json.JSONArray()
        models.forEach { arr.put(it) }
        return JSONObject()
            .put("schemaVersion", 1)
            .put("chestnutReady", chestnutReady)
            .put("isOnroad", false)
            .put(
                "configuration", JSONObject()
                    .put("enabled", enabled)
                    .put("lateralModel", lateral)
                    .put("longitudinalModel", longitudinal)
            )
            .put("configurationError", "")
            .put("runtimeSupported", runtimeSupported)
            .put(
                "runtimeUnavailableReason",
                if (runtimeSupported) "" else "Pair inference is not available in this build yet."
            )
            .put(
                "runtime", JSONObject()
                    .put("requested", enabled)
                    .put("active", false)
                    .put("error", "")
            )
            .put(
                "download", JSONObject()
                    .put("model", if (downloading) "small-a" else "")
                    .put("progress", if (downloading) "42%" else "")
                    .put("downloading", downloading)
            )
            .put("models", arr)
    }

    private fun snapshot(
        enabled: Boolean = false,
        lateral: String = "",
        longitudinal: String = "",
        runtimeSupported: Boolean = true,
        chestnutReady: Boolean = true,
        downloading: Boolean = false
    ) = ModelLaboratory.parse(
        snapshotJson(
            enabled, lateral, longitudinal,
            runtimeSupported, chestnutReady, downloading
        )
    )!!

    @Test fun parseReadsPairAndModels() {
        val s = snapshot(enabled = true, lateral = "small-a", longitudinal = "big-b")
        assertTrue(s.enabled)
        assertEquals("small-a", s.lateralModel)
        assertEquals("big-b", s.longitudinalModel)
        assertTrue(s.chestnutReady)
        assertTrue(s.runtimeSupported)
        assertEquals(7, s.models.size)
        assertTrue(s.model("small-a")!!.ready)
        assertFalse(s.model("missing-f")!!.ready)
        assertEquals("Pair on: SMALL-A + BIG-B", ModelLaboratory.summaryLine(s))
    }

    @Test fun canCancelDownloadNeedsJobAndCapability() {
        // Downloading with no jobId: no cancel button, and the
        // blocker must not point at one.
        val noJob = snapshot(downloading = true)
        assertFalse(noJob.canCancelDownload)
        assertEquals(
            "Wait for the model download to finish, then tap Refresh",
            ModelLaboratory.configureBlocker(noJob, true, "small-a", "big-b")
        )
        val json = snapshotJson(downloading = true)
        json.getJSONObject("download").put("jobId", "job-1")
        val withJob = ModelLaboratory.parse(json)!!
        assertTrue(withJob.canCancelDownload)
        assertEquals(
            "Wait for the model download to finish or cancel it, then tap Refresh",
            ModelLaboratory.configureBlocker(withJob, true, "small-a", "big-b")
        )
        json.put("capabilities", JSONObject().put("cancel", false))
        assertFalse(ModelLaboratory.parse(json)!!.canCancelDownload)
    }

    @Test fun parseRejectsAbsentOrShapelessPayloads() {
        assertNull(ModelLaboratory.parse(null))
        assertNull(ModelLaboratory.parse(JSONObject("{}")))
        assertNull(ModelLaboratory.parse(JSONObject("""{"error":"nope"}""")))
        // A stringly enabled never invents a live pair.
        val stringly = snapshotJson()
        stringly.getJSONObject("configuration").put("enabled", "true")
        assertFalse(ModelLaboratory.parse(stringly)!!.enabled)
    }

    @Test fun jsonNullsNeverBecomeTheStringNull() {
        val json = JSONObject(
            """
            {"chestnutReady":true,"runtimeSupported":true,
             "configuration":{"enabled":false,"lateralModel":null,
               "longitudinalModel":null},
             "configurationError":null,"runtimeUnavailableReason":null,
             "runtime":{"active":false,"error":null},
             "download":{"model":null,"progress":null,"downloading":false},
             "models":[{"value":"small-a","label":null,"small":true,
               "modelLabEligible":true,"modelLabChestnut":true,
               "modelLabArtifactAvailable":true,
               "modelLabArtifactInstalled":true}]}
            """.trimIndent()
        )
        val s = ModelLaboratory.parse(json)!!
        assertEquals("", s.lateralModel)
        assertEquals("", s.longitudinalModel)
        assertEquals("", s.configurationError)
        assertEquals("", s.runtimeError)
        assertEquals("", s.downloadModel)
        assertEquals("small-a", s.model("small-a")!!.label)
        assertEquals("No pair saved", ModelLaboratory.summaryLine(s))
        // A 2xx reply carrying "error": null is not an error.
        assertNull(ModelLaboratory.serverError(JSONObject("""{"error":null}""")))
        assertNull(ModelLaboratory.serverError(JSONObject("{}")))
        assertEquals(
            "boom",
            ModelLaboratory.serverError(JSONObject("""{"error":" boom "}"""))
        )
    }

    @Test fun duplicateModelsKeepFirstOnly() {
        val s = ModelLaboratory.parse(
            snapshotJson(models = listOf(modelJson("small-a"), modelJson("small-a")))
        )!!
        assertEquals(1, s.models.size)
    }

    @Test fun unpublishedArtifactBlockerAndLabels() {
        val s = ModelLaboratory.parse(
            snapshotJson(
                models = listOf(
                    modelJson("small-a"),
                    modelJson("big-b", small = false, available = false, installed = false)
                )
            )
        )!!
        val blocker = ModelLaboratory.configureBlocker(s, true, "small-a", "big-b")
        assertTrue(blocker!!.startsWith("No laboratory artifact is published"))
        assertTrue(ModelLaboratory.downloadable(s, "small-a", "big-b").isEmpty())
        assertEquals(
            "Small · Chestnut · ready", s.model("small-a")!!.stateLabel()
        )
        assertEquals("123 MB", s.model("small-a")!!.sizeLabel())
    }

    @Test fun turnOffClearsIneligiblePicksOnly() {
        val s = snapshot()
        assertEquals(
            "small-a" to "big-b",
            ModelLaboratory.turnOffSelection(s, "small-a", "big-b")
        )
        // Saved model left the catalog / became ineligible: cleared,
        // so disabling is never trapped.
        assertEquals(
            "" to "big-b",
            ModelLaboratory.turnOffSelection(s, "old-g", "big-b")
        )
        assertEquals(
            "" to "",
            ModelLaboratory.turnOffSelection(s, "gone", "")
        )
    }

    @Test fun downloadReconciledByRunningOrInstalled() {
        assertTrue(
            ModelLaboratory.downloadReconciled(
                snapshot(downloading = true), "small-a"
            )
        )
        assertFalse(
            ModelLaboratory.downloadReconciled(
                snapshot(downloading = true), "missing-f"
            )
        )
        assertTrue(ModelLaboratory.downloadReconciled(snapshot(), "small-a"))
        assertFalse(ModelLaboratory.downloadReconciled(snapshot(), "missing-f"))
        assertFalse(ModelLaboratory.downloadReconciled(null, "small-a"))
    }

    @Test fun mixedMissingNamesOnlyBlockingBucket() {
        // Checking + unpublished: permanent blocker wins, named alone.
        val mixed = ModelLaboratory.parse(
            snapshotJson(
                models = listOf(
                    modelJson("small-a", checking = true),
                    modelJson(
                        "big-b", small = false,
                        available = false, installed = false
                    )
                )
            )
        )!!
        assertEquals(
            "No laboratory artifact is published for BIG-B yet",
            ModelLaboratory.configureBlocker(mixed, true, "small-a", "big-b")
        )
        // Whitespace-padded ids resolve like trimmed ones.
        assertEquals(
            "No laboratory artifact is published for BIG-B yet",
            ModelLaboratory.configureBlocker(mixed, true, " small-a ", " big-b ")
        )
    }

    @Test fun parseEdgeCases() {
        // enabled: null is not enabled; non-object model rows and
        // negative sizes are dropped/clamped, never crash.
        val json = JSONObject(
            """
            {"configuration":{"enabled":null,"lateralModel":"  ",
               "longitudinalModel":""},
             "models":[42,"x",null,
               {"value":"small-a","small":true,"modelLabEligible":true,
                "modelLabChestnut":true,"modelLabArtifactAvailable":true,
                "modelLabArtifactInstalled":true,"artifactSize":-5}]}
            """.trimIndent()
        )
        val s = ModelLaboratory.parse(json)!!
        assertFalse(s.enabled)
        assertEquals("", s.lateralModel)
        assertEquals(1, s.models.size)
        assertEquals(0L, s.model("small-a")!!.artifactSizeBytes)
        assertEquals("", s.model("small-a")!!.sizeLabel())
    }

    @Test fun sizeLabelBoundaries() {
        fun label(bytes: Long) = ModelLaboratory.LabModel(
            value = "x", label = "X", version = "", small = true,
            eligible = true, chestnut = true, artifactAvailable = true,
            artifactInstalled = true, checking = false, status = "",
            reason = "", artifactSizeBytes = bytes
        ).sizeLabel()
        assertEquals("", label(0L))
        assertEquals("<1 MB", label(499_999L))
        assertEquals("<1 MB", label(999_999L))
        assertEquals("1 MB", label(1_000_000L))
        assertEquals("2 MB", label(1_500_000L))
    }

    @Test fun payloadsCarryExactlyTheServerKeys() {
        val body = ModelLaboratory.configureBody(true, " small-a ", "big-b")
        assertEquals(3, body.length())
        assertTrue(body.getBoolean("enabled"))
        assertEquals("small-a", body.getString("lateralModel"))
        assertEquals("big-b", body.getString("longitudinalModel"))
        val dl = ModelLaboratory.downloadBody(" missing-f ")
        assertEquals(1, dl.length())
        assertEquals("missing-f", dl.getString("model"))
    }

    @Test fun enableHappyPathHasNoBlocker() {
        assertNull(
            ModelLaboratory.configureBlocker(
                snapshot(), true, "small-a", "big-b"
            )
        )
        // One Big + one Small with a Chestnut variant, either order.
        assertNull(
            ModelLaboratory.configureBlocker(
                snapshot(), true, "big-b", "small-a"
            )
        )
    }

    @Test fun enableBlockersMirrorServerRules() {
        val s = snapshot()
        assertEquals(
            "Choose a lateral and a longitudinal model",
            ModelLaboratory.configureBlocker(s, true, "", "big-b")
        )
        assertEquals(
            "Choose two different models",
            ModelLaboratory.configureBlocker(s, true, "small-a", "small-a")
        )
        assertEquals(
            "Choose supported models for the laboratory pair",
            ModelLaboratory.configureBlocker(s, true, "old-g", "big-b")
        )
        assertEquals(
            "Choose supported models for the laboratory pair",
            ModelLaboratory.configureBlocker(s, true, "nope", "big-b")
        )
        assertEquals(
            ModelLaboratory.BIG_PAIR_UNAVAILABLE,
            ModelLaboratory.configureBlocker(s, true, "big-b", "big-c")
        )
        assertEquals(
            "Choose at least one model with a Chestnut variant",
            ModelLaboratory.configureBlocker(s, true, "plain-d", "plain-e")
        )
        assertEquals(
            "Pair inference is not available in this build yet.",
            ModelLaboratory.configureBlocker(
                snapshot(runtimeSupported = false), true, "small-a", "big-b"
            )
        )
        assertEquals(
            "Connect a firmware-ready Chestnut to enable this pair",
            ModelLaboratory.configureBlocker(
                snapshot(chestnutReady = false), true, "small-a", "big-b"
            )
        )
        val missing = ModelLaboratory.configureBlocker(
            s, true, "small-a", "missing-f"
        )
        assertEquals("Download and verify MISSING-F first", missing)
    }

    @Test fun checkingArtifactSaysWaitNotDownload() {
        val checking = ModelLaboratory.parse(
            snapshotJson(
                models = listOf(
                    modelJson("small-a"),
                    modelJson("big-b", small = false, checking = true)
                )
            )
        )!!
        val blocker = ModelLaboratory.configureBlocker(
            checking, true, "small-a", "big-b"
        )
        assertTrue(blocker!!.startsWith("Still checking"))
        assertTrue(
            ModelLaboratory.downloadable(checking, "small-a", "big-b").isEmpty()
        )
    }

    @Test fun saveOffOnlyRequiresSupportedModels() {
        val s = snapshot()
        assertNull(ModelLaboratory.configureBlocker(s, false, "", ""))
        assertNull(
            ModelLaboratory.configureBlocker(s, false, "big-b", "big-c")
        )
        assertNull(
            ModelLaboratory.configureBlocker(s, false, "small-a", "small-a")
        )
        assertEquals(
            "Choose supported models for the laboratory pair",
            ModelLaboratory.configureBlocker(s, false, "old-g", "")
        )
    }

    @Test fun downloadBlocksAnyConfigure() {
        val s = snapshot(downloading = true)
        assertEquals(
            "Wait for the model download to finish, then tap Refresh",
            ModelLaboratory.configureBlocker(s, false, "small-a", "big-b")
        )
        assertEquals(
            "Wait for the model download to finish, then tap Refresh",
            ModelLaboratory.configureBlocker(s, true, "small-a", "big-b")
        )
    }

    @Test fun downloadableNamesOnlyMissingPublishedArtifacts() {
        val s = snapshot()
        assertEquals(
            listOf("missing-f"),
            ModelLaboratory.downloadable(s, "small-a", "missing-f")
                .map { it.value }
        )
        assertTrue(ModelLaboratory.downloadable(s, "small-a", "big-b").isEmpty())
        // Same model in both roles downloads once.
        assertEquals(
            1,
            ModelLaboratory.downloadable(s, "missing-f", "missing-f").size
        )
        // Nothing downloads while a download already runs.
        assertTrue(
            ModelLaboratory.downloadable(
                snapshot(downloading = true), "small-a", "missing-f"
            ).isEmpty()
        )
    }

    @Test fun pickableIsEligibleReadyFirst() {
        val pickable = snapshot().pickable()
        assertFalse(pickable.any { it.value == "old-g" })
        assertEquals("missing-f", pickable.last().value)
        assertTrue(pickable.first().ready)
    }

    @Test fun matchesAndSummaryAndJournal() {
        val s = snapshot(enabled = false, lateral = "small-a", longitudinal = "big-b")
        assertTrue(ModelLaboratory.matches(s, false, "small-a", "big-b"))
        assertFalse(ModelLaboratory.matches(s, true, "small-a", "big-b"))
        assertFalse(ModelLaboratory.matches(null, false, "small-a", "big-b"))
        assertEquals(
            "Pair saved (off): SMALL-A + BIG-B",
            ModelLaboratory.summaryLine(s)
        )
        assertEquals(
            "No pair saved",
            ModelLaboratory.summaryLine(snapshot())
        )
        assertEquals(
            "Pair saved (off): lateral SMALL-A",
            ModelLaboratory.summaryLine(snapshot(lateral = "small-a"))
        )
        assertEquals(
            "Pair saved (off): longitudinal BIG-B",
            ModelLaboratory.summaryLine(snapshot(longitudinal = "big-b"))
        )
        assertEquals(
            "model laboratory pair saved: enabled=true " +
                "lateral=small-a longitudinal=big-b",
            ModelLaboratory.journalLine(true, "small-a", "big-b")
        )
    }
}
