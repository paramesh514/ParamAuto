package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Galaxy audit 2026-12-23: models cancel, sounds preview and
 * sounds delete go native. Contracts pinned from StarPilot
 * web/js/models.js, web/js/sound-packs.js, web/js/settings.js
 * testAlert, galaxy/settings.py previewSound and
 * galaxy/tests/test_sound_downloads.py.
 */
class ModelsSoundsCancelPreviewDeleteTest {

    // ---- models cancel ----

    @Test
    fun managerCancelBodyIsEmptyOrViewOnly() {
        assertEquals(0, ModelDownload.cancelBody(null, null).length())
        assertEquals(0, ModelDownload.cancelBody("", "  ").length())
        val withView = ModelDownload.cancelBody(null, "tok123")
        assertEquals(1, withView.length())
        assertEquals("tok123", withView.getString("view"))
    }

    @Test
    fun laboratoryCancelBodyNamesJobOnly() {
        val body = ModelDownload.cancelBody("job-9", "tok123")
        assertEquals(1, body.length())
        assertEquals("job-9", body.getString("jobId"))
    }

    @Test
    fun downloadStateParsesJobIdNullSafe() {
        val manager = JSONObject()
            .put("downloading", true)
            .put("modelToDownload", "fairy")
            .put(
                "downloadProgress", JSONObject()
                    .put("phase", "downloading")
                    .put("received", 50L)
                    .put("total", 100L)
                    .put("jobId", "job-1")
            )
        val state = ModelDownload.parse(manager)!!
        assertEquals("job-1", state.jobId)
        assertEquals(50, state.percent)

        val nullJob = JSONObject()
            .put("downloading", true)
            .put(
                "downloadProgress", JSONObject()
                    .put("jobId", JSONObject.NULL)
            )
        assertEquals("", ModelDownload.parse(nullJob)!!.jobId)
        assertNull(
            ModelDownload.parse(JSONObject().put("downloading", false))
        )
    }

    @Test
    fun laboratorySnapshotParsesDownloadJobId() {
        val snap = ModelLaboratory.parse(
            JSONObject()
                .put("configuration", JSONObject().put("enabled", false))
                .put("models", JSONArray())
                .put(
                    "download", JSONObject()
                        .put("downloading", true)
                        .put("model", "fairy")
                        .put("jobId", "lab-7")
                )
        )!!
        assertTrue(snap.downloading)
        assertEquals("lab-7", snap.downloadJobId)
    }

    // ---- sounds snapshot / delete / download ----

    private fun sounds(
        parked: Any? = true,
        job: JSONObject? = null,
        installed: Boolean = true
    ): JSONObject {
        val json = JSONObject().put(
            "packs", JSONArray()
                .put(
                    JSONObject().put("id", "duck").put("name", "Duck")
                        .put("installed", installed)
                )
                .put(
                    JSONObject().put("id", "duck").put("name", "Dupe")
                        .put("installed", false)
                )
                .put(JSONObject().put("id", " ").put("name", "Blank"))
                .put(
                    JSONObject().put("id", "stock")
                        .put("installed", false)
                )
        )
        if (parked != null) json.put("parked", parked)
        if (job != null) json.put("job", job)
        return json
    }

    @Test
    fun soundSnapshotParsesPacksParkedJob() {
        val snap = SoundPacks.parse(
            sounds(
                job = JSONObject().put("id", "j1").put("pack", "stock")
                    .put("state", "downloading")
                    .put("bytes", 25L).put("total", 100L)
            )
        )!!
        assertEquals(listOf("duck", "stock"), snap.packs.map { it.id })
        assertEquals("stock", snap.packs[1].name)
        assertEquals(true, snap.parked)
        assertTrue(snap.job!!.running)
        assertEquals(25, snap.job!!.percent)
        assertEquals("Downloading stock · 25%", SoundPacks.jobLine(snap))
    }

    @Test
    fun soundSnapshotOldCommaParkedUnknown() {
        val snap = SoundPacks.parse(sounds(parked = null))!!
        assertNull(snap.parked)
        assertNull(snap.job)
        // Unknown parked must not block behind the app gate.
        assertNull(SoundPacks.deleteBlocker(snap, "duck"))
    }

    @Test
    fun soundSnapshotRejectsNoPacksArray() {
        assertNull(SoundPacks.parse(null))
        assertNull(SoundPacks.parse(JSONObject().put("error", "x")))
        val empty = SoundPacks.parse(
            JSONObject().put("packs", JSONArray())
        )!!
        assertTrue(empty.packs.isEmpty())
    }

    @Test
    fun deleteBlockerMirrorsServerRules() {
        assertNull(SoundPacks.deleteBlocker(
            SoundPacks.parse(sounds())!!, "duck"
        ))
        assertTrue(
            SoundPacks.deleteBlocker(
                SoundPacks.parse(sounds(parked = false))!!, "duck"
            )!!.contains("parked")
        )
        assertTrue(
            SoundPacks.deleteBlocker(
                SoundPacks.parse(sounds(installed = false))!!, "duck"
            )!!.contains("not installed")
        )
        val running = SoundPacks.parse(
            sounds(
                job = JSONObject().put("pack", "stock")
                    .put("state", "verifying")
            )
        )!!
        assertTrue(
            SoundPacks.deleteBlocker(running, "duck")!!
                .contains("running")
        )
        assertTrue(
            SoundPacks.deleteBlocker(
                SoundPacks.parse(sounds())!!, "gone"
            )!!.contains("no longer")
        )
    }

    @Test
    fun downloadBlockerMirrorsServerRules() {
        val snap = SoundPacks.parse(sounds())!!
        assertNull(SoundPacks.downloadBlocker(snap, "stock"))
        assertTrue(
            SoundPacks.downloadBlocker(snap, "duck")!!
                .contains("already installed")
        )
        assertTrue(
            SoundPacks.downloadBlocker(
                SoundPacks.parse(sounds(parked = false))!!, "stock"
            )!!.contains("parked")
        )
    }

    @Test
    fun packAndPreviewBodiesAreExact() {
        val pack = SoundPacks.packBody(" duck ")
        assertEquals(1, pack.length())
        assertEquals("duck", pack.getString("pack"))
        val preview = SoundPacks.previewBody(" EngageVolume ")
        assertEquals(1, preview.length())
        assertEquals("EngageVolume", preview.getString("key"))
    }

    @Test
    fun jobLineStates() {
        fun line(state: String, error: String = ""): String? =
            SoundPacks.jobLine(
                SoundPacks.parse(
                    sounds(
                        job = JSONObject().put("pack", "duck")
                            .put("state", state).put("error", error)
                    )
                )!!
            )
        assertEquals("Verifying Duck", line("verifying"))
        assertEquals("Duck installed", line("complete"))
        assertEquals("Download cancelled", line("cancelled"))
        assertEquals("Download failed: boom", line("failed", "boom"))
        assertNull(line("mystery"))
    }

    // ---- sounds preview row ----

    @Test
    fun settingsRowParsesPreviewSound() {
        val page = GalaxySettings.parsePage(
            JSONObject()
                .put("page", "sounds")
                .put("view", "v1")
                .put(
                    "rows", JSONArray()
                        .put(
                            JSONObject()
                                .put("label", "Engage volume")
                                .put("value", "50")
                                .put("available", true)
                                .put("previewSound", "EngageVolume")
                        )
                        .put(
                            JSONObject()
                                .put("label", "Sound Pack")
                                .put("value", "Stock")
                                .put("available", true)
                                .put("previewSound", JSONObject.NULL)
                        )
                )
        )!!
        assertEquals("EngageVolume", page.rows[0].previewSound)
        assertNull(page.rows[1].previewSound)
        assertFalse(page.rows[0].heading)
    }

    @Test
    fun cancelOutcomeNeverConfirmsRejection() {
        val amb = SgGalaxyClient.CODE_AMBIGUOUS
        // 4xx / never-sent: rejected even if download ended.
        assertEquals(
            ModelDownload.CancelOutcome.REJECTED,
            ModelDownload.cancelOutcome(409, "no", false, amb)
        )
        assertEquals(
            ModelDownload.CancelOutcome.REJECTED,
            ModelDownload.cancelOutcome(-1, null, false, amb)
        )
        assertEquals(
            ModelDownload.CancelOutcome.CONFIRMED,
            ModelDownload.cancelOutcome(200, null, false, amb)
        )
        assertEquals(
            ModelDownload.CancelOutcome.ACCEPTED_UNVERIFIED,
            ModelDownload.cancelOutcome(200, null, null, amb)
        )
        assertEquals(
            ModelDownload.CancelOutcome.UNCONFIRMED,
            ModelDownload.cancelOutcome(200, null, true, amb)
        )
        assertEquals(
            ModelDownload.CancelOutcome.CONFIRMED,
            ModelDownload.cancelOutcome(amb, null, false, amb)
        )
        assertEquals(
            ModelDownload.CancelOutcome.UNCONFIRMED,
            ModelDownload.cancelOutcome(500, null, true, amb)
        )
        assertEquals(
            ModelDownload.CancelOutcome.UNCONFIRMED,
            ModelDownload.cancelOutcome(amb, null, null, amb)
        )
    }

    @Test
    fun mutateOutcomeNeverConfirmsRejection() {
        val amb = SgGalaxyClient.CODE_AMBIGUOUS
        assertEquals(
            SoundPacks.MutateOutcome.REJECTED,
            SoundPacks.mutateOutcome(409, "selected", true, amb)
        )
        assertEquals(
            SoundPacks.MutateOutcome.CONFIRMED,
            SoundPacks.mutateOutcome(200, null, true, amb)
        )
        assertEquals(
            SoundPacks.MutateOutcome.UNCONFIRMED,
            SoundPacks.mutateOutcome(200, null, false, amb)
        )
        assertEquals(
            SoundPacks.MutateOutcome.CONFIRMED,
            SoundPacks.mutateOutcome(amb, null, true, amb)
        )
        assertEquals(
            SoundPacks.MutateOutcome.UNCONFIRMED,
            SoundPacks.mutateOutcome(500, null, false, amb)
        )
    }

    @Test
    fun outcomeExtraRowsAndCancelAvailableParse() {
        val amb = SgGalaxyClient.CODE_AMBIGUOUS
        assertEquals(
            ModelDownload.CancelOutcome.REJECTED,
            ModelDownload.cancelOutcome(200, "err", false, amb)
        )
        assertEquals(
            ModelDownload.CancelOutcome.REJECTED,
            ModelDownload.cancelOutcome(404, null, false, amb)
        )
        assertEquals(
            ModelDownload.CancelOutcome.CONFIRMED,
            ModelDownload.cancelOutcome(500, null, false, amb)
        )
        assertEquals(
            SoundPacks.MutateOutcome.REJECTED,
            SoundPacks.mutateOutcome(409, null, false, amb)
        )
        assertEquals(
            SoundPacks.MutateOutcome.CONFIRMED,
            SoundPacks.mutateOutcome(500, null, true, amb)
        )
        val noCancel = ModelDownload.parse(
            JSONObject().put("downloading", true)
                .put(
                    "capabilities",
                    JSONObject().put("cancel", false)
                )
        )!!
        assertEquals(false, noCancel.cancelAvailable)
        val unknown = ModelDownload.parse(
            JSONObject().put("downloading", true)
                .put(
                    "capabilities",
                    JSONObject().put("cancel", "yes")
                )
        )!!
        assertNull(unknown.cancelAvailable)
    }

    @Test
    fun laboratoryCancelRequiresJobId() {
        val repo = ModelManagerRepository(
            SgGalaxyClient("http://127.0.0.1:8082")
        )
        val res = repo.cancelLaboratoryDownload("  ")
        assertTrue(res.isFailure)
        assertTrue(
            res.exceptionOrNull()?.message
                ?.contains("doesn't name") == true
        )
    }

    @Test
    fun previewAndDeleteBlockedWhenDriving() {
        val repo = ModelManagerRepository(
            SgGalaxyClient("http://127.0.0.1:8082")
        )
        val preview = repo.previewSound("EngageVolume", "driving")
        assertTrue(preview.isFailure)
        assertEquals(
            "Vehicle must be parked to test alert sounds.",
            preview.exceptionOrNull()?.message
        )
        val delete = repo.deleteSoundPack("duck", "driving")
        assertTrue(delete.isFailure)
        assertEquals(
            "Vehicle must be parked to delete sound packs.",
            delete.exceptionOrNull()?.message
        )
        assertTrue(repo.previewSound("  ", "parked").isFailure)
    }
}
