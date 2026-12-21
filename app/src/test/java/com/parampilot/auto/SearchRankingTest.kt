package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Param, 2026-12-20 (photo): exact typed address rendered LAST,
 * below favorites matching only "Ave"/"Phoenix" — favorites were
 * prepended unconditionally and the phone list distance-sorted
 * with no relevance term. Exact must lead; favorites tie-break
 * inside their tier only.
 */
class SearchRankingTest {

    private val home = NavDestination(
        "Home", "100 N 1st Ave, Phoenix, AZ 85003", 33.66, -112.10,
        source = "comma", commaId = "h", commaLabel = "home"
    )
    private val office = NavDestination(
        "Office", "200 N 2nd Ave, Phoenix, AZ 85012", 33.67, -112.09,
        source = "comma", commaId = "o", commaLabel = "work"
    )
    private val exact = NavDestination(
        "Some Temple", "2804 W Maryland Ave, Phoenix, AZ 85017",
        33.53, -112.12, source = "google"
    )
    private val query = "2804 W Maryland Ave, Phoenix, AZ 85017"

    @Test fun exactAddressFirstDespiteFavoritesAndDistance() {
        // Phone position next to Home: distance alone put the far
        // exact address last, favorites prepend put it below them.
        val merged = SearchOrdering.mergeFavorites(
            query, listOf(home, office), listOf(exact), 33.66, -112.10
        )
        assertEquals("Some Temple", merged[0].name)
        // Address query: favorites matching only city/suffix are
        // not injected at all (the photo's six rows above exact).
        assertEquals(1, merged.size)
        assertEquals(SearchOrdering.TIER_EXACT, SearchOrdering.tier(query, exact))
        assertTrue(SearchOrdering.tier(query, home) > SearchOrdering.TIER_STRONG)
    }

    @Test fun standaloneStateNameMatchesPoiName() {
        val center = NavDestination(
            "Arizona Science Center", "600 E Washington St, Phoenix, AZ 85004",
            33.45, -112.07
        )
        assertTrue(
            SearchOrdering.tier("Arizona", center) <= SearchOrdering.TIER_STRONG
        )
        val pizza = NavDestination(
            "New York Pizza", "100 Main St, Phoenix, AZ 85003", 33.45, -112.07
        )
        assertEquals(
            SearchOrdering.TIER_EXACT, SearchOrdering.tier("New York", pizza)
        )
        val university = NavDestination(
            "University of Arizona", "1200 E University Blvd, Tucson, AZ 85721",
            32.23, -110.95
        )
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("University of Arizona", university)
        )
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("the Arizona", center.copy(name = "Arizona"))
        )
        val bank = NavDestination(
            "Bank of New York", "100 Main St, Phoenix, AZ 85003", 33.45, -112.07
        )
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("Bank of New York", bank)
        )
        val merged = SearchOrdering.mergeFavorites(
            "Arizona", listOf(home), listOf(center), 33.66, -112.10
        )
        assertEquals("Arizona Science Center", merged[0].name)
        // Address context still collapses state names.
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier(
                "2804 W Maryland Ave, Phoenix, Arizona 85017", exact
            )
        )
    }

    @Test fun exactMatchesAcrossAbbreviations() {
        val spelled = NavDestination(
            "Some Temple", "2804 West Maryland Avenue, Phoenix, AZ 85017",
            33.53, -112.12
        )
        assertEquals(
            SearchOrdering.TIER_EXACT, SearchOrdering.tier(query, spelled)
        )
        val ranked = SearchOrdering.rank(query, listOf(home, spelled))
        assertEquals("Some Temple", ranked[0].name)
    }

    @Test fun coordinateLessExactSuggestionFirst() {
        val suggestion = NavDestination(
            "2804 W Maryland Ave", "Phoenix, AZ 85017", 0.0, 0.0,
            source = "google", googlePlaceId = "g1"
        )
        val merged = SearchOrdering.mergeFavorites(
            query, listOf(home, office), listOf(suggestion)
        )
        assertEquals("2804 W Maryland Ave", merged[0].name)
    }

    @Test fun favoriteThatIsExactMatchLeadsOnce() {
        val favoriteExact = exact.copy(
            name = "Temple", source = "comma", commaId = "t"
        )
        val merged = SearchOrdering.mergeFavorites(
            query, listOf(home, favoriteExact), listOf(exact, office)
        )
        assertEquals("Temple", merged[0].name)
        assertEquals(1, merged.count { it.placeName == exact.placeName })
    }

    @Test fun voiceChunkFavoritesStillOffered() {
        val tejas = NavDestination(
            "Tejas", "1 School Rd, Phoenix, AZ", 33.66, -112.10,
            source = "comma", commaId = "tj"
        )
        val riverside = NavDestination(
            "Riverside School", "2 River Rd, Phoenix, AZ", 33.65, -112.11,
            source = "comma", commaId = "rv"
        )
        val network = NavDestination(
            "Tejas School", "3 Main St, Phoenix, AZ", 33.64, -112.12
        )
        val merged = SearchOrdering.mergeFavorites(
            "Tejas school", listOf(tejas, riverside), listOf(network)
        )
        // Exact network name first; chunk favorites still offered.
        assertEquals(
            listOf("Tejas School", "Tejas", "Riverside School"),
            merged.map { it.name }
        )
        // No network result: favorites keep coverage order.
        val favoritesOnly = SearchOrdering.mergeFavorites(
            "Tejas school", listOf(tejas, riverside), emptyList()
        )
        assertEquals(listOf("Tejas", "Riverside School"), favoritesOnly.map { it.name })
    }

    @Test fun distanceOrdersInsideTierOnly() {
        val nearPartial = NavDestination(
            "Maryland Market", "10 W Maryland Ave, Phoenix, AZ", 33.66, -112.10
        )
        val farPartial = NavDestination(
            "Maryland Pharmacy", "20 W Maryland Ave, Phoenix, AZ", 33.50, -112.20
        )
        val ranked = SearchOrdering.rank(
            query, listOf(farPartial, exact, nearPartial), 33.66, -112.10
        )
        assertEquals(
            listOf("Some Temple", "Maryland Market", "Maryland Pharmacy"),
            ranked.map { it.name }
        )
    }

    @Test fun singleTokenExactBeatsNamePrefix() {
        val depot = NavDestination(
            "Home Depot", "300 W Bell Rd, Phoenix, AZ", 33.64, -112.08
        )
        val merged = SearchOrdering.mergeFavorites(
            "Home", listOf(home), listOf(depot), 33.64, -112.08
        )
        assertEquals(listOf("Home", "Home Depot"), merged.map { it.name })
    }

    @Test fun stateNameAndCountryNormalizeToExact() {
        val provider = NavDestination(
            "Some Temple",
            "2804 W Maryland Ave, Phoenix, AZ 85017, USA",
            33.53, -112.12
        )
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier(
                "2804 W Maryland Ave, Phoenix, Arizona 85017", provider
            )
        )
    }

    @Test fun suggestionDuplicatesFavoriteAddressOnce() {
        val favorite = exact.copy(name = "Temple", commaId = "t")
        val suggestion = NavDestination(
            "2804 W Maryland Ave", "Phoenix, AZ 85017", 0.0, 0.0,
            source = "google", googlePlaceId = "g1"
        )
        // Favorite placeName is the full address; suggestion splits
        // street/city across name/placeName — same token set.
        val merged = SearchOrdering.mergeFavorites(
            query, listOf(favorite), listOf(suggestion)
        )
        assertEquals(1, merged.size)
        assertEquals("Temple", merged[0].name)
    }

    @Test fun stripMallPoisAtSameAddressStaySeparate() {
        val target = NavDestination(
            "Target", "1000 E Camelback Rd, Phoenix, AZ 85014", 33.51, -112.06
        )
        val optical = NavDestination(
            "Target Optical", "1000 E Camelback Rd, Phoenix, AZ 85014",
            33.51, -112.05
        )
        val merged = SearchOrdering.mergeFavorites(
            "Target Camelback", listOf(home), listOf(target, optical)
        )
        assertEquals(2, merged.count { it.name.startsWith("Target") })
    }

    @Test fun differentStreetsSameZipStaySeparate() {
        val a = NavDestination(
            "2804 W Maryland Ave", "Phoenix, AZ 85017", 0.0, 0.0,
            source = "google", googlePlaceId = "a"
        )
        val b = NavDestination(
            "2810 W Camelback Rd", "Phoenix, AZ 85017", 0.0, 0.0,
            source = "google", googlePlaceId = "b"
        )
        val merged = SearchOrdering.mergeFavorites(query, listOf(home), listOf(a, b))
        assertEquals(2, merged.size)
        assertEquals(a.name, merged[0].name)
    }

    @Test fun stateAbbreviationAndNameMatch() {
        val ct = NavDestination("Place", "1 Main St, Hartford, CT 06103", 41.7, -72.6)
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("1 Main St, Hartford, Connecticut 06103", ct)
        )
        val ny = NavDestination("Place", "1 Main St, Albany, NY 12207", 42.6, -73.7)
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("1 Main St, Albany, New York 12207", ny)
        )
        // Street named after a state is not the state.
        val wash = NavDestination(
            "Place", "100 Washington Ave, Phoenix, AZ", 33.4, -112.0
        )
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("100 Washington Ave, Phoenix, AZ", wash)
        )
    }

    @Test fun voicePrefixAndNumericPoi() {
        val merged = SearchOrdering.mergeFavorites(
            "Navigate to $query", listOf(home, office), listOf(exact)
        )
        assertEquals("Some Temple", merged[0].name)
        val ranch = NavDestination(
            "Ranch Market", "5 W Bell Rd, Phoenix, AZ", 33.64, -112.08,
            source = "comma", commaId = "r"
        )
        val poi = SearchOrdering.mergeFavorites(
            "99 Ranch Market", listOf(ranch), emptyList()
        )
        assertEquals(listOf("Ranch Market"), poi.map { it.name })
    }

    @Test fun trailingCourtAndNortheastAreNotStates() {
        val court = NavDestination("Place", "100 Oak Ct, Phoenix, AZ", 33.4, -112.0)
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("100 Oak Ct", court)
        )
        val ne = NavDestination("Place", "100 1st Ave NE, Phoenix, AZ", 33.4, -112.0)
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("100 1st Ave NE", ne)
        )
        val hartford = NavDestination(
            "Place", "1 Main St, Hartford, CT 06103", 41.7, -72.6
        )
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("1 Main St, Hartford, CT 06103", hartford)
        )
    }

    @Test fun voiceStopWordsDoNotDemoteExact() {
        val school = NavDestination(
            "Tejas School", "3 Main St, Phoenix, AZ", 33.64, -112.12
        )
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("Take me to the Tejas school", school)
        )
        assertEquals(
            SearchOrdering.TIER_NONE,
            SearchOrdering.tier("navigate to", school)
        )
    }

    @Test fun coordLessStripMallPoisStaySeparate() {
        val target = NavDestination(
            "Target", "1000 E Camelback Rd, Phoenix, AZ 85014", 0.0, 0.0,
            source = "google", googlePlaceId = "t"
        )
        val optical = NavDestination(
            "Target Optical", "1000 E Camelback Rd, Phoenix, AZ 85014",
            0.0, 0.0, source = "google", googlePlaceId = "o"
        )
        val merged = SearchOrdering.mergeFavorites(
            "Target Camelback", listOf(home), listOf(target, optical)
        )
        assertEquals(2, merged.count { it.name.startsWith("Target") })
    }

    @Test fun multiWordCourtAndCityState() {
        val court = NavDestination(
            "Place", "100 Old Oak Court, Phoenix, AZ", 33.4, -112.0
        )
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("100 Old Oak Ct", court)
        )
        val omaha = NavDestination("Place", "Omaha, Nebraska", 41.2, -95.9)
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("Omaha, NE", omaha)
        )
    }

    @Test fun midPhraseStopWordsAreName() {
        val jack = NavDestination(
            "Jack in the Box", "5 W Bell Rd, Phoenix, AZ", 33.64, -112.08
        )
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier("Jack in the Box", jack)
        )
    }

    @Test fun dcAndZipPlus4() {
        val dc = NavDestination(
            "Place", "1600 Pennsylvania Ave, Washington, DC 20500",
            38.89, -77.03
        )
        assertEquals(
            SearchOrdering.TIER_EXACT,
            SearchOrdering.tier(
                "1600 Pennsylvania Ave, Washington, District of Columbia 20500-0003",
                dc
            )
        )
    }

    @Test fun emptyQueryKeepsOrder() {
        val list = listOf(office, home)
        assertEquals(list, SearchOrdering.rank("", list, 33.66, -112.10))
        assertEquals(
            list,
            SearchOrdering.mergeFavorites("", listOf(office), listOf(home))
        )
    }
}
