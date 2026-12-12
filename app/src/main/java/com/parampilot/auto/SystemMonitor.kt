package com.parampilot.auto

import org.json.JSONObject

/**
 * Layer 2: the comma's system monitor snapshot + history
 * (Galaxy-parity gap #17).
 *
 * Contract pinned from StarPilot testing source (galaxy/server.py
 * GET /api/system/monitor + web/js/system-monitor-data.js
 * normalizeSnapshot / vital, 2026-12-11). The portal normalizes
 * defensively: out-of-range percents become null (shown as "—",
 * never clamped into a plausible lie), used>total invalidates the
 * pair, and temperatures render only while their age budget is
 * positive. This parser follows the same rules; a payload that is
 * not a schema-1 local-runtime snapshot is rejected whole.
 */
object SystemMonitor {

    const val MAX_HISTORY = 120
    const val GAP_MS = 6000L

    data class ProcessRow(
        val pid: Long,
        val name: String,
        val user: String,
        val kernel: Boolean,
        val state: String,
        val cpuPercent: Double?,
        val memoryMiB: Double?
    )

    data class Snapshot(
        val sampledAtSeconds: Double,
        val cpuPercent: Double?,
        val coreCount: Int,
        val memoryPercent: Double?,
        val memoryUsedMiB: Double?,
        val memoryTotalMiB: Double?,
        val storageUsedGiB: Double?,
        val storageTotalGiB: Double?,
        val storageFreeGiB: Double?,
        val cpuTempC: Double?,
        val gpuTempC: Double?,
        val batteryVoltage: Double?,
        val uptimeSeconds: Double?,
        val processCount: Long?,
        val processes: List<ProcessRow>,
        /** Client observation time; set when appended to history. */
        val atMs: Long = 0L
    ) {
        /** Top processes by CPU; null-CPU rows sort last (portal). */
        fun topProcesses(limit: Int = 5): List<ProcessRow> =
            processes.sortedWith(
                compareBy<ProcessRow> { it.cpuPercent == null }
                    .thenByDescending { it.cpuPercent ?: 0.0 }
                    .thenBy { it.pid }
            ).take(limit)
    }

    private fun number(obj: JSONObject?, key: String): Double? {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null
        val v = obj.opt(key) as? Number ?: return null
        val d = v.toDouble()
        return if (d.isFinite() && d >= 0) d else null
    }

    private fun percent(obj: JSONObject?, key: String): Double? =
        number(obj, key)?.takeIf { it <= 100.0 }

    fun parse(json: JSONObject?): Snapshot? {
        if (json == null) return null
        if ((json.opt("mode") as? String) != "local-runtime") return null
        val schema = json.opt("schemaVersion") as? Number ?: return null
        if (schema.toDouble() != 1.0) return null
        val sampledAt = number(json, "sampledAt")?.takeIf { it >= 1 } ?: return null
        val source = json.opt("source") as? String ?: return null
        if (source.isBlank()) return null
        val cores = json.optJSONArray("cores") ?: return null
        val processesJson = json.optJSONArray("processes") ?: return null
        val memory = json.optJSONObject("memory") ?: return null
        val storage = json.optJSONObject("storage") ?: return null

        val memoryTotal = number(memory, "totalMiB")?.takeIf { it >= 0.01 }
        var memoryUsed = number(memory, "usedMiB")
        var memoryPercent = percent(memory, "percent")
        val memoryAvailable = number(memory, "availableMiB")
        // A present-but-unusable total (zero/corrupt) contradicts
        // used/percent; an absent total does not — the portal keeps
        // a valid percent then, and so do we.
        val hasTotal = memory.has("totalMiB") && !memory.isNull("totalMiB")
        if ((hasTotal && memoryTotal == null) ||
            (memoryTotal != null &&
                ((memoryUsed != null && memoryUsed > memoryTotal) ||
                    (memoryAvailable != null &&
                        memoryAvailable > memoryTotal)))
        ) {
            memoryUsed = null
            memoryPercent = null
        }

        var storageUsed = number(storage, "usedGiB")
        val storageTotal = number(storage, "totalGiB")
        var storageFree = number(storage, "freeGiB")
        if (storageTotal != null && storageUsed != null &&
            storageUsed > storageTotal
        ) storageUsed = null
        if (storageTotal != null && storageFree != null &&
            storageFree > storageTotal
        ) storageFree = null

        val vitals = json.optJSONObject("vitals")
        fun vital(field: String, budget: String): Double? {
            val budgetMs = number(vitals, budget) ?: return null
            if (budgetMs <= 0) return null
            // Temperatures may be negative (cold-soaked device);
            // number()'s >= 0 rule must not drop them.
            if (vitals == null || !vitals.has(field) ||
                vitals.isNull(field)
            ) return null
            val v = vitals.opt(field) as? Number ?: return null
            return v.toDouble().takeIf { it.isFinite() }
        }

        val processes = mutableListOf<ProcessRow>()
        val seenPids = HashSet<Long>()
        for (i in 0 until processesJson.length()) {
            val p = processesJson.optJSONObject(i) ?: return null
            val pidNum = p.opt("pid") as? Number ?: return null
            val pid = pidNum.toLong()
            if (pid < 1 || pidNum.toDouble() != pid.toDouble()) return null
            if (!seenPids.add(pid)) return null
            val name = p.opt("name") as? String ?: return null
            val user = p.opt("user") as? String ?: return null
            val kernel = p.opt("kernel") as? Boolean ?: return null
            val state = p.opt("state") as? String ?: return null
            if (name.isBlank() || user.isBlank() || state.isBlank()) return null
            processes.add(
                ProcessRow(
                    pid, name, user, kernel, state,
                    percent(p, "cpu"), number(p, "memoryMiB")
                )
            )
        }
        val coreNames = HashSet<String>()
        for (i in 0 until cores.length()) {
            val core = cores.optJSONObject(i) ?: return null
            val name = core.opt("name") as? String ?: return null
            if (name.isBlank() || !coreNames.add(name)) return null
        }
        val processCount = (json.opt("processCount") as? Number)
            ?.takeIf { it.toDouble() >= 0 && it.toDouble() == it.toLong().toDouble() }
            ?.toLong()
        return Snapshot(
            sampledAtSeconds = sampledAt,
            cpuPercent = percent(json, "cpuPercent"),
            coreCount = cores.length(),
            memoryPercent = memoryPercent,
            memoryUsedMiB = memoryUsed,
            memoryTotalMiB = memoryTotal,
            storageUsedGiB = storageUsed,
            storageTotalGiB = storageTotal,
            storageFreeGiB = storageFree,
            cpuTempC = vital("cpuTempC", "onboardMaxAgeMs"),
            gpuTempC = vital("gpuTempC", "onboardMaxAgeMs"),
            batteryVoltage = number(json, "batteryVoltage")
                ?.takeIf { it in 0.01..60.0 },
            uptimeSeconds = number(json, "uptimeSeconds"),
            processCount = processCount,
            processes = processes
        )
    }

    /**
     * Append a snapshot to the chart history: a repeated sampledAt
     * (the same comma sample re-read) is ignored; capped at
     * [MAX_HISTORY] (~4 min at the portal's 2 s cadence).
     */
    fun append(
        history: List<Snapshot>,
        snapshot: Snapshot,
        observedAtMs: Long
    ): List<Snapshot> {
        if (history.lastOrNull()?.sampledAtSeconds == snapshot.sampledAtSeconds) {
            return history
        }
        return (history + snapshot.copy(atMs = observedAtMs))
            .takeLast(MAX_HISTORY)
    }

    fun processStateLabel(state: String): String = when (state) {
        "R" -> "Running"
        "S" -> "Sleeping"
        "D" -> "Waiting"
        "T" -> "Stopped"
        "t" -> "Tracing"
        "Z" -> "Zombie"
        "I" -> "Idle"
        else -> state
    }
}
