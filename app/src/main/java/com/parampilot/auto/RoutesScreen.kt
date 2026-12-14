package com.parampilot.auto

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * Alternate-route chooser for the car (Addendum 153, diagnosis
 * C3/C5): one row per route the comma offers, each with its
 * total time and distance, the current one marked. Tapping a
 * row selects that route through [CarRouteSelection] — the
 * same layer-2 selection the phone's routes list uses — and
 * returns to the map.
 *
 * This is the car's primary route-selection surface: the map
 * itself has no tap hit-testing for alternates, so the list is
 * how a driver picks one deliberately instead of cycling blind
 * with the Alt action.
 *
 * Full-review fixes (2026-12-12, Gemini H5 / Claude M13):
 * - Rows are capped at the host's list content limit
 *   ([ConstraintManager.CONTENT_LIMIT_TYPE_LIST], typically 6
 *   while driving); exceeding it throws in the host and crashes
 *   the car app. The current route always survives the cap.
 * - The screen live-updates: a [NavStateManager] listener
 *   invalidates it when the offered route set or the selection
 *   actually changes (reroute, phone-side pick), instead of
 *   showing a stale list whose taps select a different route
 *   than the one displayed. Registered on start, removed on stop.
 */
class RoutesScreen(
    carContext: CarContext,
    private val client: CommaClient
) : Screen(carContext), DefaultLifecycleObserver {

    /** Signature of what is currently rendered; the listener
     *  invalidates only when this changes, so per-packet
     *  telemetry notifications don't rebuild the template. */
    @Volatile
    private var renderedSignature: String? = null

    private val navListener: () -> Unit = {
        val signature = routeSignature()
        if (signature != renderedSignature) {
            ContextCompat.getMainExecutor(carContext).execute {
                try {
                    invalidate()
                } catch (e: Exception) {
                    android.util.Log.w(
                        "ParamAuto",
                        "Ignored failure: ${e.javaClass.simpleName}: ${e.message}"
                    )
                }
            }
        }
    }

    init {
        lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        NavStateManager.addListener(navListener)
        // Anything that changed while stopped is stale on screen.
        if (routeSignature() != renderedSignature) invalidate()
    }

    override fun onStop(owner: LifecycleOwner) {
        NavStateManager.removeListener(navListener)
    }

    private fun routeSignature(): String {
        val routes = NavStateManager.displayRoutes()
        return routes.joinToString(",") { "${it.id}:${it.durationMin}:${it.summary}" } +
            "|sel=${NavStateManager.effectiveSelectedRouteId()}"
    }

    /** Host list limit, with a safe fallback when the host does
     *  not report one (or reports nonsense). */
    private fun hostListLimit(): Int = try {
        val limit = carContext
            .getCarService(ConstraintManager::class.java)
            .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        if (limit > 0) limit else FALLBACK_LIST_LIMIT
    } catch (e: Exception) {
        FALLBACK_LIST_LIMIT
    }

    override fun onGetTemplate(): Template {
        val allRoutes = NavStateManager.displayRoutes()
        val selectedId = NavStateManager.effectiveSelectedRouteId()
        renderedSignature = routeSignature()
        val routes = cappedRoutes(allRoutes, selectedId, hostListLimit())
        val listBuilder = ItemList.Builder()
        if (routes.isEmpty()) {
            listBuilder.setNoItemsMessage("No routes available")
        } else {
            for (route in routes) {
                val isCurrent = route.id == selectedId
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle(RouteChoice.labelText(route))
                        .apply {
                            if (route.summary.isNotEmpty()) addText(route.summary)
                            if (isCurrent) addText("Current route")
                        }
                        .setOnClickListener {
                            if (isCurrent) {
                                popSelf()
                            } else {
                                CarRouteSelection.select(carContext, client, route) {
                                    popSelf()
                                }
                            }
                        }
                        .build()
                )
            }
        }
        return ListTemplate.Builder()
            .setTitle("Routes")
            .setHeaderAction(Action.BACK)
            .setSingleList(listBuilder.build())
            .build()
    }

    private fun popSelf() {
        try {
            // HIGH (2026-12-12): route selection completes async; if
            // the driver already pressed Back while it was in flight,
            // an unconditional pop() would pop whatever screen is
            // now on top (Search/Nav) instead of this picker. Only
            // pop when this screen is still the top of the stack.
            if (screenManager.top === this) {
                screenManager.pop()
            }
        } catch (e: Exception) {
            android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    companion object {
        /** Android Auto's usual driving list limit; used only when
         *  the host constraint query fails. */
        const val FALLBACK_LIST_LIMIT = 6

        /**
         * At most [limit] routes, in offered order — except the
         * selected route is never capped away: if it would fall
         * past the limit it takes the last slot, so the driver can
         * always see (and keep) the route they are on.
         */
        internal fun cappedRoutes(
            routes: List<RouteOption>,
            selectedId: Int,
            limit: Int
        ): List<RouteOption> {
            val cap = limit.coerceAtLeast(1)
            if (routes.size <= cap) return routes
            val head = routes.take(cap)
            if (head.any { it.id == selectedId }) return head
            val selected = routes.firstOrNull { it.id == selectedId } ?: return head
            return head.dropLast(1) + selected
        }
    }
}
