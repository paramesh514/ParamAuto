package com.parampilot.auto

/**
 * How search results are shaped before they are shown (Param,
 * 2026-11-20, from the field: "search resulting only one business
 * address instead of multiple (like Costco)" and "always sort
 * search results by distance of Phone location").
 *
 * Dedupe: results used to be de-duplicated by "latitude,longitude"
 * alone. Suggestions from Google, Mapbox and the comma carry NO
 * coordinates until one is picked (they sit at 0.0, 0.0), so every
 * suggestion shared one key and all but the first were dropped —
 * a chain like Costco collapsed to a single row. Now only results
 * that actually have coordinates dedupe by position; suggestions
 * dedupe by their own identity (source + place id, else name and
 * address), so every location survives.
 *
 * Ordering: relevance first, distance inside a relevance tier.
 * Param, 2026-12-20: an exact typed address ("... Ave, Phoenix,
 * AZ 85017") rendered LAST, below every favorite whose address
 * merely contained "Ave"/"Phoenix" — favorites matching any query
 * chunk were unconditionally prepended, and the phone list was
 * distance-sorted with no relevance term, so the far exact match
 * sank. Now [rank]/[mergeFavorites] put an exact name/address
 * match first, then all-token matches, then strong partials
 * (house number + street, or every distinctive token); a favorite
 * only breaks ties INSIDE its tier, never above a more exact
 * network result. Distance (2026-11-20 rule) orders rows within
 * a tier; provider order breaks remaining ties.
 */
object SearchOrdering {

    /** Exact normalized query phrase in the name or address. */
    const val TIER_EXACT = 0
    /** Every query token present in name + address. */
    const val TIER_ALL_TOKENS = 1
    /** House number + distinctive token, or all distinctive tokens. */
    const val TIER_STRONG = 2
    /** At least one distinctive token (name/street/city/ZIP). */
    const val TIER_PARTIAL = 3
    /** Only generic tokens (Ave, Phoenix-state, directions...). */
    const val TIER_GENERIC = 4
    /** No query token present. */
    const val TIER_NONE = 5

    fun dedupe(results: List<NavDestination>): List<NavDestination> =
        results.distinctBy { key(it) }

    private fun key(dest: NavDestination): String =
        if (dest.hasCoordinates) {
            "geo:${dest.latitude},${dest.longitude}"
        } else {
            "sug:${dest.source}:" +
                (dest.googlePlaceId ?: dest.mapboxId
                    ?: "${dest.name}|${dest.placeName}")
        }

    fun sortByDistance(
        results: List<NavDestination>,
        fromLat: Double,
        fromLng: Double
    ): List<NavDestination> = results.sortedBy { distanceM(it, fromLat, fromLng) }

    private fun distanceM(
        dest: NavDestination,
        fromLat: Double?,
        fromLng: Double?
    ): Double = when {
        // I-08: unresolved suggestions with a known distance
        // interleave by that distance instead of every coordinate
        // result sorting ahead of every suggestion.
        dest.hasCoordinates && fromLat != null && fromLng != null ->
            GuidanceMath.haversineM(fromLat, fromLng, dest.latitude, dest.longitude)
        dest.distanceM != null -> dest.distanceM
        else -> Double.MAX_VALUE
    }

    /**
     * Relevance tier of [dest] for [query]; lower is better.
     * Abbreviations expand on both sides (Ave == Avenue, W == West)
     * so a typed address matches the provider's spelling.
     */
    fun tier(query: String, dest: NavDestination): Int {
        val queryTokens = queryTokens(query)
        if (queryTokens.isEmpty()) return TIER_NONE
        return tier(queryTokens, dest)
    }

    private fun tier(queryTokens: List<String>, dest: NavDestination): Int {
        if (queryTokens.isEmpty()) return TIER_NONE
        val name = tokens(dest.name, stateNames = false)
        val address = tokens(dest.placeName)
        val combined = name + address
        if (combined.isEmpty()) return TIER_NONE
        val label = dest.commaLabel?.lowercase()
        if (queryTokens.size == 1) {
            if (name == queryTokens || address == queryTokens ||
                label == queryTokens[0]
            ) {
                return TIER_EXACT
            }
        } else if (containsPhrase(name, queryTokens) ||
            containsPhrase(address, queryTokens) ||
            containsPhrase(combined, queryTokens)
        ) {
            return TIER_EXACT
        }
        val present = combined.toSet() + listOfNotNull(dest.commaLabel?.lowercase())
        if (queryTokens.all { it in present }) return TIER_ALL_TOKENS
        val distinctive = queryTokens.filter { it !in GENERIC_TOKENS }
        val houseNumber = queryTokens.firstOrNull()?.takeIf { it.all(Char::isDigit) }
        val distinctiveHit = distinctive.count { it in present }
        if (distinctive.isNotEmpty() && distinctiveHit == distinctive.size) {
            return TIER_STRONG
        }
        if (houseNumber != null && houseNumber in present) {
            // House number + a street-name token (between the
            // number and the suffix): same number + same city on
            // a different street is only a partial match.
            val suffixIndex = queryTokens.indexOfFirst { it in STREET_SUFFIXES }
            val streetTokens = if (suffixIndex > 1) {
                queryTokens.subList(1, suffixIndex)
                    .filter { it !in GENERIC_TOKENS }
            } else {
                emptyList()
            }
            if (streetTokens.any { it in present } ||
                (streetTokens.isEmpty() &&
                    distinctive.count { it != houseNumber && it in present } >= 2)
            ) {
                return TIER_STRONG
            }
        }
        if (distinctiveHit > 0) return TIER_PARTIAL
        if (queryTokens.any { it in present }) return TIER_GENERIC
        return TIER_NONE
    }

    /**
     * [results] ranked for [query]: tier, then distance from
     * ([fromLat], [fromLng]) when known, then original order.
     * An empty query keeps provider order.
     */
    fun rank(
        query: String,
        results: List<NavDestination>,
        fromLat: Double? = null,
        fromLng: Double? = null
    ): List<NavDestination> {
        val queryTokens = queryTokens(query)
        if (queryTokens.isEmpty() || results.size < 2) return results
        return results.withIndex()
            .map {
                Scored(it.value, false, tier(queryTokens, it.value),
                    distanceM(it.value, fromLat, fromLng), it.index)
            }
            .sortedWith(SCORED_ORDER)
            .map { it.dest }
    }

    /**
     * Network [results] with chunk-matched [favorites] folded in:
     * one ranked list, favorites winning only same-tier ties (so a
     * favorite that IS the exact match leads, and one matching
     * only "Ave"/"Phoenix" sits below the exact address). A
     * favorite duplicating a result's location replaces it — the
     * starred comma row is the one to tap — at the exact tier's
     * position, never as a second copy.
     */
    fun mergeFavorites(
        query: String,
        favorites: List<NavDestination>,
        results: List<NavDestination>,
        fromLat: Double? = null,
        fromLng: Double? = null
    ): List<NavDestination> {
        val queryTokens = queryTokens(query)
        if (queryTokens.isEmpty()) return dedupe(favorites + results)
        if (favorites.isEmpty()) return rank(query, dedupe(results), fromLat, fromLng)
        // A typed street address is not a request for saved
        // places: favorites below STRONG (they matched only the
        // city/suffix/ZIP) are not injected — the photo's list
        // was six of them above the exact row. Address shape =
        // leading house number + street suffix or ZIP, so
        // numeric POIs ("7 Eleven", "99 Ranch Market") keep
        // their chunk favorites. Generic/no-match favorites are
        // never injected on any query.
        val addressQuery = isAddressQuery(queryTokens)
        val favoriteCeiling = if (addressQuery) TIER_STRONG else TIER_PARTIAL
        val usableFavorites = favorites.filter {
            tier(queryTokens, it) <= favoriteCeiling
        }
        val kept = ArrayList<Pair<NavDestination, Boolean>>()
        for ((dest, isFavorite) in usableFavorites.map { it to true } + results.map { it to false }) {
            val dupIndex = kept.indexOfFirst { (other, _) ->
                key(other) == key(dest) ||
                    CommaPlaces.sameLocation(other, dest) ||
                    sameAddressText(other, dest)
            }
            if (dupIndex < 0) {
                kept.add(dest to isFavorite)
            }
            // Favorites are kept first, so a duplicate network row
            // never replaces the starred favorite row.
        }
        if (queryTokens.isEmpty()) return kept.map { it.first }
        return kept.withIndex()
            .map {
                Scored(it.value.first, it.value.second,
                    tier(queryTokens, it.value.first),
                    distanceM(it.value.first, fromLat, fromLng), it.index)
            }
            .sortedWith(SCORED_ORDER)
            .map { it.dest }
    }

    private data class Scored(
        val dest: NavDestination,
        val isFavorite: Boolean,
        val tier: Int,
        val distanceM: Double,
        val index: Int
    )

    private val SCORED_ORDER = compareBy<Scored> { it.tier }
        .thenBy { it.distanceM }
        .thenByDescending { it.isFavorite }
        .thenBy { it.index }

    /** Count of [results] at [TIER_EXACT] for [query] (journal). */
    fun exactCount(query: String, results: List<NavDestination>): Int {
        val queryTokens = queryTokens(query)
        if (queryTokens.isEmpty()) return 0
        return results.count { tier(queryTokens, it) == TIER_EXACT }
    }

    /**
     * Same street address as text: a coordinate-less suggestion
     * ("2804 W Maryland Ave" / "Phoenix, AZ 85017") against the
     * geocoded favorite of that address. Name+address token sets
     * equal, or the address token sequence equal and non-trivial.
     */
    private fun sameAddressText(a: NavDestination, b: NavDestination): Boolean {
        // Only a coordinate-less suggestion needs text identity;
        // two geocoded POIs at one plaza address are distinct
        // rows unless sameLocation already merged them.
        if (a.hasCoordinates && b.hasCoordinates) return false
        val aAddress = tokens(a.placeName)
        val bAddress = tokens(b.placeName)
        val aAll = (tokens(a.name, stateNames = false) + aAddress).toSet()
        val bAll = (tokens(b.name, stateNames = false) + bAddress).toSet()
        if (aAll.size >= 3 && aAll == bAll) return true
        // Favorite carries its own name ("Temple") where the
        // suggestion carries only the address: one-token
        // difference over a shared house-number address is the
        // same place; two different POI names at one address
        // (strip mall) differ by more and stay separate rows.
        val shared = aAll intersect bAll
        val differing = (aAll union bAll) - shared
        // The differing token must be a saved name against an
        // address-only suggestion name ("2804 W Maryland Ave"),
        // not two distinct POI names ("Target" / "Target Optical").
        val addressOnlyName = listOf(
            a to aAddress, b to bAddress
        ).any { (dest, addressTokens) ->
            val nameTokens = tokens(dest.name, stateNames = false)
            nameTokens.isEmpty() ||
                nameTokens.first().all(Char::isDigit) ||
                nameTokens.all { it in addressTokens }
        }
        return addressOnlyName && shared.size >= 5 && differing.size <= 1 &&
            shared.any { it.all(Char::isDigit) && it.length >= 2 }
    }

    private fun containsPhrase(tokens: List<String>, needle: List<String>): Boolean {
        if (needle.isEmpty() || needle.size > tokens.size) return false
        for (start in 0..tokens.size - needle.size) {
            if (tokens.subList(start, start + needle.size) == needle) return true
        }
        return false
    }

    /** Normalized tokens: lowercase, punctuation split, abbreviations expanded. */
    private fun tokens(text: String, stateNames: Boolean = true): List<String> {
        val raw = text.lowercase()
            .split(TOKEN_SPLIT_REGEX)
            .filter { it.isNotEmpty() }
        // Trailing country ("..., USA" / "..., United States")
        // carries no identity; providers append it, users don't.
        val trimmed = when {
            raw.takeLast(2) == listOf("united", "states") -> raw.dropLast(2)
            raw.lastOrNull() == "usa" -> raw.dropLast(1)
            else -> raw
        }
        // State names/abbreviations only in state position (last
        // token, or before a trailing ZIP): "Maryland Ave" and
        // "100 Washington Ave" are streets, not states; "CT"/"NE"
        // there are states, not court/northeast. Two-word states
        // ("New York", "North Carolina") collapse first.
        // ZIP+4: the +4 carries no identity vs 5-digit results.
        val noPlus4 = if (zipTailCount(trimmed) == 2) {
            trimmed.dropLast(1)
        } else {
            trimmed
        }
        // "D.C." splits to d/c; collapse at the state slot.
        val dcCollapsed = if (stateNames && noPlus4.size >= 2 &&
            noPlus4.takeLast(2) == listOf("d", "c")
        ) {
            noPlus4.dropLast(2) + "dc"
        } else {
            noPlus4
        }
        val collapsed = collapseTwoWordState(dcCollapsed, stateNames, ',' in text)
        val zipTail = zipTailCount(collapsed)
        return collapsed.mapIndexed { index, token ->
            val atStateSlot = stateNames &&
                index == collapsed.size - 1 - zipTail
            // "ct"/"ne" are also court/northeast: state only with
            // city context ("Hartford, CT"), not street-final
            // ("100 Oak Ct", "100 1st Ave NE").
            val ambiguous = token == "ct" || token == "ne"
            // State when a ZIP follows, when a street suffix
            // already ended earlier ("100 Main St Hartford CT"),
            // or city+state alone ("Omaha NE"). Street-final
            // after a house number with no earlier suffix is
            // court/northeast ("100 Old Oak Ct", "100 1st Ave NE"
            // — prev is the suffix there).
            val prev = collapsed.getOrNull(index - 1)
            val earlierSuffix = collapsed.subList(0, maxOf(0, index - 1))
                .any { it in STREET_SUFFIXES || ABBREVIATIONS[it] in STREET_SUFFIXES }
            val inStatePosition = atStateSlot && (!ambiguous ||
                zipTail > 0 ||
                (prev != null && prev !in STREET_SUFFIXES &&
                    ABBREVIATIONS[prev] !in STREET_SUFFIXES &&
                    (earlierSuffix ||
                        collapsed.firstOrNull()?.any { !it.isDigit() } == true)))
            // A state name in a POI search ("Arizona",
            // "University of Arizona") is not an address state
            // slot: collapsing it to the generic abbreviation
            // loses the name match. Collapse only with address
            // structure: ZIP, comma, city+state, or street suffix.
            val stateNameNeedsContext = token in STATE_NAMES &&
                !hasStateSlotContext(
                    collapsed.subList(0, index), zipTail, ',' in text
                )
            if (inStatePosition && !stateNameNeedsContext) {
                STATE_NAMES[token] ?: token
            } else {
                ABBREVIATIONS[token] ?: token
            }
        }
    }

    private val TOKEN_SPLIT_REGEX = Regex("[^\\p{L}\\p{N}]+")

    private val STREET_SUFFIXES = setOf(
        "avenue", "street", "road", "drive", "lane", "boulevard",
        "highway", "parkway", "court", "place", "circle", "terrace",
        "trail"
    )

    private val VOICE_PREFIXES = listOf(
        "navigate to", "directions to", "take me to", "drive to",
        "go to", "route to", "find", "search for", "search"
    )

    /** Query tokens with a voice instruction prefix stripped. */
    private fun queryTokens(query: String): List<String> {
        var rest = query.trim()
        val lower = rest.lowercase()
        for (phrase in VOICE_PREFIXES) {
            if (lower == phrase) return emptyList()
            if (lower.startsWith("$phrase ")) {
                rest = rest.substring(phrase.length).trim()
                break
            }
        }
        // Voice framing at the edges only ("take me to the Tejas
        // school", "Costco near me") — mid-phrase stop words are
        // part of real names ("Jack in the Box", "100 A St").
        // Strip edge stop words before state collapsing, so
        // "the Arizona" stays a POI query, not state slot "az".
        val words = rest.split(Regex("\\s+")).filter { it.isNotEmpty() }
            .toMutableList()
        while (words.isNotEmpty() &&
            words.first().lowercase().trim(',', '.') in LEADING_STOP_WORDS
        ) words.removeAt(0)
        while (words.isNotEmpty() &&
            words.last().lowercase().trim(',', '.') in TRAILING_STOP_WORDS
        ) words.removeAt(words.lastIndex)
        var result = tokens(words.joinToString(" "))
        while (result.isNotEmpty() && result.first() in LEADING_STOP_WORDS) {
            result = result.drop(1)
        }
        while (result.isNotEmpty() && result.last() in TRAILING_STOP_WORDS) {
            result = result.dropLast(1)
        }
        return result
    }

    private val LEADING_STOP_WORDS = setOf("the", "a", "an", "please")
    private val TRAILING_STOP_WORDS = setOf("near", "me", "please")

    private fun isZip5(token: String): Boolean =
        token.length == 5 && token.all(Char::isDigit)

    /** Trailing ZIP (1) or ZIP+4 split as 5+4 digits (2). */
    private fun zipTailCount(tokens: List<String>): Int = when {
        tokens.size >= 2 && isZip5(tokens[tokens.size - 2]) &&
            tokens.last().let { it.length == 4 && it.all(Char::isDigit) } -> 2
        tokens.isNotEmpty() && isZip5(tokens.last()) -> 1
        else -> 0
    }

    /** Leading house number + street suffix or trailing ZIP. */
    private fun isAddressQuery(queryTokens: List<String>): Boolean {
        if (queryTokens.size < 3) return false
        if (queryTokens.first().any { !it.isDigit() }) return false
        val hasSuffix = queryTokens.any { it in STREET_SUFFIXES }
        val hasZip = zipTailCount(queryTokens) > 0
        return hasSuffix || hasZip
    }

    /** "new york" -> "ny" etc., only at the end / before ZIP. */
    private fun hasStateSlotContext(
        prefix: List<String>,
        zipTail: Int,
        hasComma: Boolean
    ): Boolean = zipTail > 0 || hasComma || prefix.size == 1 ||
        prefix.any { it in STREET_SUFFIXES || ABBREVIATIONS[it] in STREET_SUFFIXES }

    private fun collapseTwoWordState(
        tokens: List<String>,
        stateNames: Boolean,
        hasComma: Boolean = false
    ): List<String> {
        if (!stateNames || tokens.size < 2) return tokens
        val zipTail = zipTailCount(tokens)
        val stateEnd = tokens.size - zipTail
        // "District of Columbia" -> dc (three tokens), only in
        // an address state slot, not a standalone POI query.
        if (stateEnd >= 3 &&
            hasStateSlotContext(tokens.subList(0, stateEnd - 3), zipTail, hasComma) &&
            tokens.subList(stateEnd - 3, stateEnd) ==
            listOf("district", "of", "columbia")
        ) {
            return tokens.subList(0, stateEnd - 3) + "dc" +
                tokens.subList(stateEnd, tokens.size)
        }
        val pairEnd = stateEnd
        if (pairEnd < 2) return tokens
        // "New York" / "Bank of New York" are POI queries, not a
        // state slot; collapse only with address structure.
        if (!hasStateSlotContext(
                tokens.subList(0, pairEnd - 2), zipTail, hasComma
            )
        ) return tokens
        val pair = "${tokens[pairEnd - 2]} ${tokens[pairEnd - 1]}"
        val abbrev = TWO_WORD_STATES[pair] ?: return tokens
        return tokens.subList(0, pairEnd - 2) + abbrev +
            tokens.subList(pairEnd, tokens.size)
    }

    private val TWO_WORD_STATES = mapOf(
        "new hampshire" to "nh", "new jersey" to "nj",
        "new mexico" to "nm", "new york" to "ny",
        "north carolina" to "nc", "north dakota" to "nd",
        "rhode island" to "ri", "south carolina" to "sc",
        "south dakota" to "sd", "west virginia" to "wv",
        "district columbia" to "dc"
    )

    private val ABBREVIATIONS = mapOf(
        "ave" to "avenue", "av" to "avenue",
        "st" to "street", "str" to "street",
        "rd" to "road", "dr" to "drive", "ln" to "lane",
        "blvd" to "boulevard", "hwy" to "highway",
        "pkwy" to "parkway", "ct" to "court", "pl" to "place",
        "cir" to "circle", "ter" to "terrace", "trl" to "trail",
        "n" to "north", "s" to "south", "e" to "east", "w" to "west",
        "ne" to "northeast", "nw" to "northwest",
        "se" to "southeast", "sw" to "southwest"
    )

    /** State names normalize to the abbreviation providers use. */
    private val STATE_NAMES = mapOf(
        "alabama" to "al", "alaska" to "ak", "arizona" to "az",
        "arkansas" to "ar", "california" to "ca", "colorado" to "co",
        "connecticut" to "ct", "delaware" to "de", "florida" to "fl",
        "georgia" to "ga", "hawaii" to "hi", "idaho" to "id",
        "illinois" to "il", "indiana" to "in", "iowa" to "ia",
        "kansas" to "ks", "kentucky" to "ky", "louisiana" to "la",
        "maine" to "me", "maryland" to "md", "massachusetts" to "ma",
        "michigan" to "mi", "minnesota" to "mn", "mississippi" to "ms",
        "missouri" to "mo", "montana" to "mt", "nebraska" to "ne",
        "nevada" to "nv", "ohio" to "oh", "oklahoma" to "ok",
        "oregon" to "or", "pennsylvania" to "pa", "tennessee" to "tn",
        "texas" to "tx", "utah" to "ut", "vermont" to "vt",
        "virginia" to "va", "washington" to "wa", "wisconsin" to "wi",
        "wyoming" to "wy"
    )

    /**
     * Tokens carrying no place identity: street suffixes,
     * directions, and state abbreviations. A favorite matching
     * only these ("Ave", "AZ") is a generic match, not a reason
     * to lead the list. City/street names stay distinctive.
     */
    private val GENERIC_TOKENS = setOf(
        "avenue", "street", "road", "drive", "lane", "boulevard",
        "highway", "parkway", "court", "place", "circle", "terrace",
        "trail", "north", "south", "east", "west", "northeast",
        "northwest", "southeast", "southwest",
        "al", "ak", "az", "ar", "ca", "co", "ct", "de", "fl", "ga",
        "hi", "id", "il", "in", "ia", "ks", "ky", "la", "me", "md",
        "ma", "mi", "mn", "ms", "mo", "mt", "ne", "nv", "nh", "nj",
        "nm", "ny", "nc", "nd", "oh", "ok", "or", "pa", "ri", "sc",
        "sd", "tn", "tx", "ut", "vt", "va", "wa", "wv", "wi", "wy",
        "dc", "usa", "us"
    )
}
