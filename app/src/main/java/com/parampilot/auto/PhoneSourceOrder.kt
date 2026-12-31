package com.parampilot.auto

/**
 * Layer 2: THE order in which phone-sourced road data tries its
 * providers (Addendum 161, Param 2026-11-28: "Speed limit also
 * follow same order as maps. Google -> Mapbox -> OpenStreetMap";
 * "Non comma navigation also same order").
 *
 * One ordering policy, shared by every phone-side fetch that picks
 * a provider — today the speed-limit series fetch and the
 * phone-side routing selection — so the chains can never drift
 * apart. A provider is only in the plan when it is USABLE under its
 * existing gate, resolved by the caller through the existing
 * helpers (Google: PhoneGoogle.effectiveGoogleKey — "Use phone
 * Google key" toggle + saved, well-formed key; Mapbox:
 * MapSourceChoice.effectiveMapboxToken — "Use phone Mapbox key"
 * toggle + saved token). OSM is key-free: it is always the last
 * resort. And the whole plan is empty when phone data is not
 * allowed at all — a policy input the callers resolve; since
 * Addendum 176 (Param, 2026-12-05) phone-side navigation passes
 * "allowed" on every transport, because the Cloud rule gates only
 * data sent TO the comma, never the phone's own navigation.
 *
 * Pure: booleans in, ordered plan out; the fetches live in
 * NavigationManager, the callers in CommaClient.
 */
object PhoneSourceOrder {

    enum class Source { GOOGLE, MAPBOX, OSM }

    /** Default order, most preferred first (user-rearrangeable). */
    val ORDER: List<Source> = listOf(Source.GOOGLE, Source.MAPBOX, Source.OSM)

    /** Sanitizes a persisted/user order: known sources once, in
     *  given order, missing appended in default order. Always all 3. */
    fun sanitizeOrderNames(names: Collection<String>?): List<Source> {
        val byName = ORDER.associateBy { it.name }
        val out = ArrayList<Source>(ORDER.size)
        names?.forEach { n ->
            val src = byName[n.trim().uppercase(java.util.Locale.ROOT)]
            if (src != null && src !in out) out.add(src)
        }
        ORDER.forEach { if (it !in out) out.add(it) }
        return java.util.Collections.unmodifiableList(out)
    }

    fun sanitizeOrder(order: List<Source>?): List<Source> {
        if (order != null && order.size == ORDER.size &&
            order.toSet().size == ORDER.size)
            return java.util.Collections.unmodifiableList(ArrayList(order))
        val out = ArrayList<Source>(ORDER.size)
        order?.forEach { if (it !in out) out.add(it) }
        ORDER.forEach { if (it !in out) out.add(it) }
        return java.util.Collections.unmodifiableList(out)
    }

    /** Drag-reorder move; out-of-range is a no-op (sanitized). */
    fun move(order: List<Source>, from: Int, to: Int): List<Source> {
        val clean = sanitizeOrder(order)
        if (from !in clean.indices || to !in clean.indices || from == to) return clean
        return java.util.Collections.unmodifiableList(
            clean.toMutableList().apply { add(to, removeAt(from)) })
    }

    fun label(source: Source): String = when (source) {
        Source.GOOGLE -> "Google"; Source.MAPBOX -> "Mapbox"; Source.OSM -> "OSM"
    }

    /**
     * The ordered providers a phone-side fetch may try: each gated
     * provider only when usable, OSM always last, nothing at all
     * when phone data is not allowed on the current transport.
     */
    fun plan(
        googleUsable: Boolean,
        mapboxUsable: Boolean,
        phoneDataAllowed: Boolean,
        enabled: Set<Source> = ORDER.toSet(),
        order: List<Source> = ORDER
    ): List<Source> {
        if (!phoneDataAllowed) return emptyList()
        // Unchecked providers are skipped; checked ones try in the
        // user's drag-rearranged priority. Empty set is invalid UI
        // state; treat as all (never no-route). OSM is key-free.
        val allowed = enabled.ifEmpty { ORDER.toSet() }
        return sanitizeOrder(order).filter { src ->
            src in allowed && when (src) {
                Source.GOOGLE -> googleUsable
                Source.MAPBOX -> mapboxUsable
                Source.OSM -> true
            }
        }
    }

    /**
     * The phone-side ROUTING selection: while the comma is guiding,
     * the comma's route is the route and no phone provider is
     * consulted at all (comma-led navigation is untouched by this
     * order). Only when the phone itself is the navigator does the
     * shared plan apply.
     */
    fun routingPlan(
        commaGuiding: Boolean,
        googleUsable: Boolean,
        mapboxUsable: Boolean,
        phoneDataAllowed: Boolean,
        enabled: Set<Source> = ORDER.toSet(),
        order: List<Source> = ORDER
    ): List<Source> {
        if (commaGuiding) return emptyList()
        return plan(googleUsable, mapboxUsable, phoneDataAllowed, enabled, order)
    }

    /** The provenance string NavStateManager.routeLimitSource carries for a series from [source]. */
    fun limitSourceLabel(source: Source): String = when (source) {
        Source.GOOGLE -> "google"
        Source.MAPBOX -> "mapbox"
        Source.OSM -> "osm"
    }
}
