package com.parampilot.auto

import androidx.core.content.ContextCompat
import androidx.car.app.CarContext
import androidx.car.app.CarToast

/**
 * Route selection from the car screens — the one path both the
 * NavScreen Alt action and the Routes chooser go through.
 *
 * Fully transactional (2026-12-12 batch, routes-picker rollback):
 * the local selection is NOT changed — and the picker is not
 * dismissed ([onDone] not called) — until the comma confirms the
 * pick via [NavigationManager.selectRouteSg]. On rejection or no
 * answer, the previous selection simply stands (it was never
 * left) and the comma's error is shown, so the car never displays
 * a route the comma refused, not even briefly. A second pick
 * while one is in flight is refused.
 */
object CarRouteSelection {

    // Shared with the phone picker: one pick in flight, period.
    private val transaction get() = RoutePickCoordinator.transaction

    fun select(
        carContext: CarContext,
        client: CommaClient,
        route: RouteOption,
        onDone: () -> Unit
    ) {
        // Phone alternate (no comma routes): swap locally.
        if (NavStateManager.commaRoutesForActiveTrip().isEmpty() &&
            NavStateManager.phoneGuidanceRoute() != null
        ) {
            if (route.id == NavStateManager.phoneGuidanceRoute()?.id) {
                onDone()
                return
            }
            if (!NavStateManager.selectPhoneAlternate(route.id)) {
                CarToast.makeText(
                    carContext, "Alternate route no longer available",
                    CarToast.LENGTH_SHORT
                ).show()
                return
            }
            CarToast.makeText(
                carContext, "Alternate route: ${route.durationMin} min",
                CarToast.LENGTH_SHORT
            ).show()
            onDone()
            return
        }
        val previousId = NavStateManager.selectedRouteId
        // Ownership token (full-review ABA fix): a late settle
        // from an expired pick must not settle its replacement.
        val pickToken = transaction.beginTicket(previousId, route.id)
        if (pickToken == null) {
            CarToast.makeText(
                carContext,
                "Route change already in progress…",
                CarToast.LENGTH_SHORT
            ).show()
            return
        }
        val ip = NavStateManager.commaIp ?: client.commaIp
        if (ip.isNullOrBlank()) {
            // No comma to confirm with: the pick never applies.
            transaction.settle(pickToken, confirmed = false)
            CarToast.makeText(
                carContext,
                "Route not changed — comma not connected",
                CarToast.LENGTH_LONG
            ).show()
            // Picker stays open: the pick was NOT applied.
            return
        }
        // Capture trip identity + revision on the calling thread.
        val destAtPick = NavStateManager.activeDestination
        val revisionAtPick = NavStateManager.sgRevision
        CarToast.makeText(carContext, "Selecting route…", CarToast.LENGTH_SHORT).show()
        Thread {
            var ok = false
            var standing: Int? = null
            try {
                ok = NavigationManager().selectRouteSg(
                    SgGalaxyClient.baseUrlFor(ip), route.id, revisionAtPick
                )
            } catch (e: Throwable) {
                ok = false
            } finally {
                // Settle on the worker, never only in a UI post.
                standing = transaction.settle(pickToken, confirmed = ok)
                if (ok && standing != null &&
                    NavStateManager.activeDestination == destAtPick) {
                    NavStateManager.selectedRouteId = standing!!
                    NavStateManager.notifyChanged()
                }
            }
            val stale = NavStateManager.activeDestination != destAtPick
            ContextCompat.getMainExecutor(carContext).execute {
                when {
                    ok && standing != null && !stale -> onDone()
                    ok && stale -> Unit // trip changed; shared state already guarded
                    ok -> CarToast.makeText(carContext,
                        "Route change already settled", CarToast.LENGTH_SHORT).show()
                    else -> CarToast.makeText(
                        carContext,
                        "Route change rejected — " +
                            (NavigationManager.lastSendError ?: "comma didn't answer"),
                        CarToast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }
}
