package com.parampilot.auto

import android.content.Context
import android.content.Intent
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Event-based model-catalog check (Paramesh, 2026-12-30): app on +
 * comma connected -> fetch Galaxy /api/models/manager once (throttled,
 * no polling) and notify only for models never seen in the catalog
 * before and not already installed. See [ModelCatalogPolicy].
 */
object ModelCatalogChecker {

    private const val PREFS = "model_catalog_check"
    private const val KEY_KNOWN_IDS = "known_model_ids"
    private const val KEY_BASELINED = "baselined"
    private const val MAX_NOTIFIED_NAMES = 3

    const val EXTRA_OPEN_DRIVING_MODELS = "open_driving_models"

    private val inFlight = AtomicBoolean(false)
    private val listenerRegistered = AtomicBoolean(false)
    private val gate = EventCheckGate(PREFS, ModelCatalogPolicy.CHECK_INTERVAL_MS)

    @Volatile private var wasConnected = false

    /**
     * App-scoped connection-event wiring, registered from
     * ParamAuto.onCreate so Android Auto cold starts are covered:
     * NavStateManager state changes (including presence flips while
     * the phone UI is backgrounded) drive the check, not a UI tick.
     * Registered once per process; captures only the app context.
     */
    fun init(context: Context) {
        val app = context.applicationContext
        if (!listenerRegistered.compareAndSet(false, true)) return
        NavStateManager.addListener {
            onCommaState(app, NavStateManager.isConnected)
        }
        // Catch a comma that connected before registration.
        onCommaState(app, NavStateManager.isConnected)
    }

    private data class Bases(val primary: String, val cloud: String?)

    /** Galaxy bases for the active transport, cloud kept for retry. */
    private fun resolveBases(context: Context): Bases? {
        val client = CommaClient.getInstance(context)
        val mode = NavStateManager.connectionMode
        val cloudAllowed = mode == CommaClient.MODE_AUTO ||
            mode == CommaClient.MODE_CLOUD
        val cloudBase = client.takeIf {
            cloudAllowed && it.hasDedicatedGalaxyUrl() &&
                it.isCloudConfigured()
        }?.getGalaxyCloudBase()
        if ((mode == CommaClient.MODE_CLOUD ||
                NavStateManager.activeTransport ==
                NavStateManager.TransportType.CLOUD) && cloudBase != null
        ) return Bases(cloudBase, null)
        val ip = client.commaIp ?: NavStateManager.commaIp
        val lan = ip?.takeIf { it.isNotBlank() }
            ?.let { SgGalaxyClient.baseUrlFor(it) }
        return when {
            lan != null -> Bases(lan, cloudBase)
            cloudBase != null -> Bases(cloudBase, null)
            // BLE-only: Galaxy rides the BLE bridge, same base the
            // Driving Models sheet uses.
            NavStateManager.isBleConnected ->
                Bases(SgGalaxyClient.baseUrlFor("127.0.0.1"), null)
            else -> null
        }
    }

    @Synchronized
    fun onCommaState(context: Context, connected: Boolean) {
        if (!connected) {
            wasConnected = false
            return
        }
        // No Galaxy catalog in these modes: simulation has no
        // comma, phone-only never connects, Comma Connect is
        // athena-only. Never burn checks there.
        if (SimulationEngine.isSimulating ||
            NavStateManager.connectionMode == CommaClient.MODE_PHONE_ONLY ||
            NavStateManager.connectionMode == CommaClient.MODE_COMMA_CONNECT ||
            NavStateManager.connectionMode == SunnyBle.MODE
        ) {
            wasConnected = true
            return
        }
        val transition = !wasConnected
        val app = context.applicationContext
        if (!inFlight.compareAndSet(false, true)) return
        val bases = resolveBases(app)
        if (bases == null) {
            // Endpoint not resolved yet: keep the transition
            // unconsumed, no gate/backoff burned.
            inFlight.set(false)
            return
        }
        if (!gate.tryAcquire(app, System.currentTimeMillis(), transition)) {
            inFlight.set(false)
            wasConnected = true
            return
        }
        wasConnected = true
        Thread {
            try {
                check(app, bases)
            } catch (e: Exception) {
                gate.markFailure(app)
                ConnectionJournal.record(
                    ConnectionJournal.CAT_APP,
                    "model catalog check failed: ${e.javaClass.simpleName}"
                )
            } finally {
                inFlight.set(false)
            }
        }.apply { isDaemon = true; name = "model-catalog-check"; start() }
    }

    private fun check(context: Context, bases: Bases) {
        var repo = ModelManagerRepository(SgGalaxyClient(bases.primary))
        var catalog = repo.getAllModels(force = true)
        // LAN read failed but Galaxy Cloud may still reach the
        // comma (stale LAN IP, comma on car AP): retry once via
        // cloud, same rule as the Driving Models sheet.
        if (ModelManagerRepository.shouldRetryViaCloud(
                repo.managerError,
                GalaxyCloudHost.isCloudEndpoint(bases.primary),
                bases.cloud != null
            )
        ) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP,
                "model catalog check: local read failed, retrying via cloud"
            )
            repo = ModelManagerRepository(SgGalaxyClient(bases.cloud!!))
            catalog = repo.getAllModels(force = true)
        }
        if (repo.managerError != null || catalog.isEmpty()) {
            gate.markFailure(context)
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP,
                "model catalog check: no catalog (${repo.managerError ?: "empty"})"
            )
            return
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val baselined = prefs.getBoolean(KEY_BASELINED, false)
        if (!baselined && !ModelCatalogPolicy.baselineReady(catalog)) {
            // Local-only catalog: remote manifest not populated yet.
            // Baselining now would make every model "new" later.
            gate.markFailure(context)
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP,
                "model catalog check: baseline deferred, catalog not populated"
            )
            return
        }
        val known = if (baselined) {
            prefs.getStringSet(KEY_KNOWN_IDS, emptySet()) ?: emptySet()
        } else null
        val result = ModelCatalogPolicy.evaluate(catalog, known)
        ConnectionJournal.record(
            ConnectionJournal.CAT_APP,
            "model catalog check: catalog=${catalog.size} " +
                "baseline=${result.baseline} new=${result.notify.size}" +
                if (result.notify.isEmpty()) ""
                else " ids=${result.notify.joinToString(",") { it.value }}"
        )
        var nextKnown = result.nextKnownIds
        if (result.notify.isNotEmpty() &&
            !notifyNewModels(context, result.notify)
        ) {
            // Notifications blocked: keep candidates unknown so a
            // later check can still notify after grant.
            nextKnown = nextKnown - result.notify.map { it.value }.toSet()
        }
        prefs.edit()
            .putBoolean(KEY_BASELINED, true)
            .putStringSet(KEY_KNOWN_IDS, nextKnown)
            .apply()
    }

    /** Returns true only when the notification was actually posted. */
    private fun notifyNewModels(
        context: Context, models: List<GalaxyModelItem>
    ): Boolean {
        val names = models.take(MAX_NOTIFIED_NAMES)
            .joinToString(", ") { it.displayLabel() }
        val more = models.size - MAX_NOTIFIED_NAMES
        val text = if (more > 0) {
            "$names and $more more — open Driving Models to download."
        } else {
            "$names — open Driving Models to download."
        }
        val tap = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_DRIVING_MODELS, true)
        }
        val posted = AppNotifications.post(
            context, AppNotifications.ID_MODEL,
            if (models.size == 1) "New driving model available"
            else "New driving models available",
            text, tap
        )
        ConnectionJournal.record(
            ConnectionJournal.CAT_APP, "model notification posted=$posted"
        )
        return posted
    }
}
