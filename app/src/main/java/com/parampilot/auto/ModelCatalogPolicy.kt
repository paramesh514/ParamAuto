package com.parampilot.auto

/**
 * Pure decision logic for "new driving model available" notifications
 * (Paramesh, 2026-12-30): when the app is on and the comma connects,
 * check the model catalog and notify only for a model that was not
 * in the catalog before and is not already present/installed.
 *
 * First successful catalog read is a silent baseline — otherwise
 * every uninstalled catalog model would notify at once. A model
 * that appears before its download is ready is held out of the
 * known set, so it still notifies once downloadable.
 */
object ModelCatalogPolicy {

    const val CHECK_INTERVAL_MS = 60L * 60L * 1000L

    data class Result(
        val notify: List<GalaxyModelItem>,
        /** Known ids to persist, assuming [notify] was shown. */
        val nextKnownIds: Set<String>,
        val baseline: Boolean,
    )


    /**
     * A baseline is trustworthy only once the remote catalog has
     * populated: a local-only list (builtin/installed, nothing
     * downloadable) would make every existing model "new" later.
     */
    fun baselineReady(catalog: List<GalaxyModelItem>): Boolean =
        catalog.any {
            !it.jetsonOnly && (it.downloadAvailable || !it.builtin)
        }

    fun evaluate(catalog: List<GalaxyModelItem>, knownIds: Set<String>?): Result {
        // Jetson models are never comma downloads; installed/builtin
        // models are already present. Neither ever notifies.
        fun settled(item: GalaxyModelItem) =
            !item.jetsonOnly && item.value.isNotBlank() &&
                (item.installed || item.builtin || item.downloadAvailable)
        if (knownIds == null) {
            return Result(
                notify = emptyList(),
                nextKnownIds = catalog.filter(::settled).map { it.value }.toSet(),
                baseline = true
            )
        }
        val notify = catalog.filter {
            it.value.isNotBlank() && it.value !in knownIds &&
                !it.installed && !it.builtin &&
                !it.jetsonOnly && it.downloadAvailable
        }
        return Result(
            notify = notify,
            nextKnownIds = knownIds + catalog.filter(::settled).map { it.value },
            baseline = false
        )
    }
}
