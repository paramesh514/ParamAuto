package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogPolicyTest {

    private fun model(
        id: String, installed: Boolean = false,
        downloadAvailable: Boolean = true, jetsonOnly: Boolean = false,
        builtin: Boolean = false,
    ) = GalaxyModelItem(
        value = id, label = id, version = "", series = "",
        installed = installed, selectable = installed,
        downloadAvailable = downloadAvailable, builtin = builtin,
        jetsonOnly = jetsonOnly
    )

    @Test fun firstCatalogIsSilentBaseline() {
        val r = ModelCatalogPolicy.evaluate(
            listOf(model("a"), model("b", installed = true)), null
        )
        assertTrue(r.baseline)
        assertTrue(r.notify.isEmpty())
        assertEquals(setOf("a", "b"), r.nextKnownIds)
    }

    @Test fun newDownloadableModelNotifies() {
        val r = ModelCatalogPolicy.evaluate(
            listOf(model("a"), model("new")), setOf("a")
        )
        assertEquals(listOf("new"), r.notify.map { it.value })
        assertEquals(setOf("a", "new"), r.nextKnownIds)
    }

    @Test fun alreadyPresentModelNeverNotifies() {
        val r = ModelCatalogPolicy.evaluate(
            listOf(model("new", installed = true)), emptySet()
        )
        assertTrue(r.notify.isEmpty())
    }

    @Test fun knownModelDoesNotRepeat() {
        val r = ModelCatalogPolicy.evaluate(listOf(model("a")), setOf("a"))
        assertTrue(r.notify.isEmpty())
    }

    @Test fun notYetDownloadableHeldForLater() {
        val held = ModelCatalogPolicy.evaluate(
            listOf(model("new", downloadAvailable = false)), emptySet()
        )
        assertTrue(held.notify.isEmpty())
        assertFalse("new" in held.nextKnownIds)
        val ready = ModelCatalogPolicy.evaluate(
            listOf(model("new", downloadAvailable = true)), held.nextKnownIds
        )
        assertEquals(listOf("new"), ready.notify.map { it.value })
    }

    @Test fun jetsonAndBuiltinNeverNotify() {
        val r = ModelCatalogPolicy.evaluate(
            listOf(
                model("j", jetsonOnly = true),
                model("b", builtin = true)
            ), emptySet()
        )
        assertTrue(r.notify.isEmpty())
    }

    @Test fun baselineNotReadyForLocalOnlyCatalog() {
        assertFalse(ModelCatalogPolicy.baselineReady(
            listOf(model("b", installed = true,
                downloadAvailable = false, builtin = true))
        ))
        // All remote models already installed: catalog is populated.
        assertTrue(ModelCatalogPolicy.baselineReady(
            listOf(model("r", installed = true, downloadAvailable = false))
        ))
        assertTrue(ModelCatalogPolicy.baselineReady(listOf(model("a"))))
    }

    @Test fun jetsonDownloadableNotInKnownIds() {
        val r = ModelCatalogPolicy.evaluate(
            listOf(model("j", jetsonOnly = true)), null
        )
        assertFalse("j" in r.nextKnownIds)
    }

}
