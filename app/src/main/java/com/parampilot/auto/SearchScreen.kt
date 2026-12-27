package com.parampilot.auto

import android.util.Log
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Native Android Auto destination search screen.
 *
 * Quota discipline (Mapbox SearchBox has a tight session limit):
 * - Typing NEVER triggers a network search. While typing, only results that
 *   are already in the local [SearchCache] are shown (pure local filtering).
 * - A network search runs ONLY on explicit submit (Search button / IME search
 *   action), and the cache is checked first — a hit renders instantly with no
 *   network call and no loading spinner. Misses go to Mapbox SearchBox with
 *   the Photon fallback, and successful results are written to the cache.
 * - With an empty query, the screen opens on Home / Work shortcuts and the
 *   comma's own favorites and recents (from the latest nav snapshot) —
 *   all zero-network. Saved places live on the comma (Addendum 158);
 *   the phone keeps no places memory of its own.
 */
class SearchScreen(
    carContext: CarContext,
    private val client: CommaClient
) : Screen(carContext), SearchTemplate.SearchCallback {

    private val navManager = NavigationManager()
    private var searchQuery: String = ""
    private var isLoading: Boolean = false
    private val searchResults = mutableListOf<NavDestination>()

    /**
     * Addendum 185: when non-null ("home" / "work"), this screen is
     * picking a place to SAVE under that label instead of routing to
     * it — the in-car set flow. Play's vc66 review flagged the old
     * behavior ("Set Work in ParamAuto on your phone") under the
     * visual-info-on-phone rule: no feature may send the driver to
     * the phone, so Home/Work are set right here, through the same
     * comma favorite write the phone uses. Set by whoever pushes the
     * screen, or by tapping an unset Home/Work row below.
     */
    var pickLabel: String? = null

    // Auto-search after the text settles (voice fix, Param 2026-11-21):
    // Android Auto delivers a completed voice search as a text change
    // with no submission, so waiting for onSearchSubmitted left voice
    // searches with no results at all. When the text has been stable
    // for AUTO_SEARCH_DELAY_MS, the real search runs — the same
    // debounce discipline as the phone's search bar.
    private val autoSearchHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingAutoSearch: Runnable? = null

    /** Incremented by every performSearch; a completion whose
     * generation is stale (a newer search superseded it) is dropped. */
    @Volatile private var searchGeneration = 0

    /** Query whose explicit search came back empty (drives the "No results" row). */
    private var noResultsForQuery: String? = null

    /** The comma search's own error for the last empty completion
     * (Addendum 142): lets the empty row say the search FAILED
     * instead of claiming no results exist. */
    private var lastSearchCommaError: String? = null

    /** True while a typed query's NETWORK search is in flight
     * (Addendum 154, A2): the list keeps showing the local
     * matches plus a "Searching…" row instead of the template's
     * full-screen loading state, which hid everything and read
     * as broken. The full-screen state ([isLoading]) now belongs
     * only to a destination send. */
    private var searchPending: Boolean = false

    /** The last query whose network search completed (hit or
     * miss). A typed query that differs from it still has its
     * search to come — during the debounce, or in flight — so
     * the list shows "Searching…" rather than a bare empty
     * state (Addendum 154, A2). */
    private var searchSettledQuery: String? = null

    /** Remaining count the budget warning was last journaled for
     *  (tracker idea #7): onGetTemplate runs on every invalidate,
     *  so the verification line logs once per distinct count,
     *  not once per render. */
    private var budgetWarningLoggedRemaining: Int? = null

    /** True while the box text arrived as a whole phrase (voice/
     *  paste, tracker idea #7): only then is a leading voice
     *  instruction stripped before searching, so typed place
     *  names starting with instruction words stay verbatim. */
    private var voiceArrival: Boolean = false

    init {
        // Backstop: if this screen is torn down mid-entry (popped, session
        // ended), destination entry is over — stop feeding phone GPS.
        // (car-app 1.7 Screen has no onStop override; lifecycle is exposed
        // via getLifecycle().)
        lifecycle.addObserver(androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) PhoneGpsFeeder.stopEntrySession()
        })
    }

    /** Entry-session teardown shared by clear-to-empty and
     *  whitespace-only clears: stop feeding phone GPS and tell
     *  the comma the destination entry ended. */
    private fun stopEntrySession() {
        PhoneGpsFeeder.stopEntrySession()
        if (NavStateManager.isSgGalaxy) {
            val target = client.getEffectiveNavigationEndpoint()
            if (!target.isNullOrBlank()) {
                Thread {
                    navManager.cancelCommaSearchSg(
                        SgGalaxyClient.baseUrlFor(target),
                        NavStateManager.sgRevision
                    )
                }.start()
            }
        }
    }

    override fun onSearchTextChanged(searchText: String) {
        // Whitespace-only text is a cleared box, not a query:
        // every template branch needs length >= 2 or empty, so
        // a single space rendered a blank list. Settle to the
        // search home and stop the entry feeder exactly like
        // clearing the box does below.
        if (searchText.isNotEmpty() && searchText.isBlank()) {
            cancelPendingAutoSearch()
            // Supersede any in-flight search so its callback
            // cannot repaint stale rows over the search home.
            searchGeneration++
            if (searchQuery.isNotEmpty()) stopEntrySession()
            searchQuery = ""
            searchSettledQuery = ""
            noResultsForQuery = null
            lastSearchCommaError = null
            searchResults.clear()
            isLoading = false
            searchPending = false
            voiceArrival = false
            invalidate()
            return
        }
        // Local cached matches render instantly; the network search
        // follows automatically once the text settles (see
        // scheduleAutoSearch) — that is also what makes voice search
        // work, since voice arrives as a text change with no submit.
        // Tracker idea #7: journal a whole-phrase arrival (voice
        // or paste) so the voice path is verifiable from the app
        // journal on the car — word count only, never the text.
        // searchQuery still holds the PREVIOUS text here; it is
        // assigned further down.
        val arrivedAsPhrase =
            VoiceChunkSearch.arrivedAsFullPhrase(searchQuery, searchText)
        voiceArrival = VoiceChunkSearch.nextVoiceArrival(
            voiceArrival, searchQuery, searchText, arrivedAsPhrase
        )
        if (arrivedAsPhrase) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "car search text arrived as full phrase (voice/paste): " +
                    "words=${VoiceChunkSearch.wordCount(searchText)}"
            )
        }
        // Typing a destination is when the comma needs the phone's position:
        // start feeding on the empty -> non-empty transition. The feeder's
        // 120 s cap and the stop() in onDestinationSelected bound the session.
        if (searchQuery.isEmpty() && searchText.isNotEmpty()) {
            // A fresh destination entry starts a fresh comma search session.
            NavigationManager.beginCommaSearchSession()
            val feederEndpoint = client.commaIp ?: NavStateManager.commaIp
            if (!feederEndpoint.isNullOrBlank()) PhoneGpsFeeder.start(feederEndpoint)
        } else if (searchQuery.isNotEmpty() && searchText.isEmpty()) {
            stopEntrySession()
        }
        searchQuery = searchText
        noResultsForQuery = null
        if (searchText.isEmpty()) {
            isLoading = false
            searchPending = false
        }
        searchResults.clear()
        if (searchText.length >= 2) {
            // Instant local rows are the comma's own places
            // (Addendum 158): favorites + recents, text-matched.
            // I-48: chunk matching, so a voice phrase ("Tejas
            // school") offers favorites matching either word,
            // ranked by coverage — whole-phrase matching found
            // neither.
            // Voice arrival: instant rows key on the destination
            // phrase, same as performSearch, so cached/favorite
            // hits show during the debounce, not after it.
            val instantQuery = if (voiceArrival) {
                VoiceChunkSearch.destinationPhrase(searchText)
                    .ifBlank { searchText }
            } else {
                searchText
            }
            val localMatches = VoiceChunkSearch.matchFavorites(
                NavStateManager.commaFavorites + NavStateManager.commaRecents, instantQuery
            )
            val instantFavorites = localMatches
            // HIGH (2026-12-12): the instant-results cache scope must
            // be the SAME scope performSearch writes/looks up
            // (SearchCache.commaScopeForContext). This used to build
            // "comma:<ip>" by hand, which never matched the stored
            // scope, so comma-cached results never appeared while
            // typing.
            val useCommaSearch = ConnectivityMatrix.useCommaSearch(
                ConnectivityMatrix.current(), NavStateManager.usePhoneSearch
            )
            val cached = SearchCache.filterCached(
                carContext, instantQuery,
                scope = if (useCommaSearch) {
                    SearchCache.commaScopeForContext(carContext)
                } else {
                    "phone"
                }
            ).let { list ->
                if (!useCommaSearch) list else list.filter { it.source == "comma" }
            }
            // Ranked merge even for instant rows (review 2026-12-20):
            // favorites must not sit above a cached exact address
            // while the network search is still pending, and
            // coordinate-less cached suggestions must not collapse
            // into one 0.0,0.0 row.
            val gps = NavStateManager.currentGps
            searchResults.addAll(
                SearchOrdering.mergeFavorites(
                    instantQuery, instantFavorites, cached,
                    gps?.latitude, gps?.longitude
                )
            )
        }
        scheduleAutoSearch(searchText)
        invalidate()
    }

    /**
     * Runs the real search once the text has been stable for
     * [AUTO_SEARCH_DELAY_MS]. Voice input lands here: Android Auto
     * delivers the recognized text as a text change and never submits
     * it, so without this the voice search showed only local matches
     * (usually none) forever (Param, 2026-11-21).
     */
    private fun scheduleAutoSearch(text: String) {
        cancelPendingAutoSearch()
        if (text.length < 2) return
        val runnable = Runnable {
            pendingAutoSearch = null
            if (searchQuery == text) performSearch(text)
        }
        pendingAutoSearch = runnable
        autoSearchHandler.postDelayed(runnable, AUTO_SEARCH_DELAY_MS)
    }

    private fun cancelPendingAutoSearch() {
        pendingAutoSearch?.let { autoSearchHandler.removeCallbacks(it) }
        pendingAutoSearch = null
    }

    override fun onSearchSubmitted(searchTerm: String) {
        searchQuery = searchTerm
        if (searchTerm.isNotEmpty()) {
            performSearch(searchTerm)
        }
    }

    /** Explicit user-initiated search: cache first, network only on a miss. */
    private fun performSearch(rawQuery: String) {
        cancelPendingAutoSearch()
        // Tracker idea #7 (AA voice search): a spoken instruction
        // ("navigate to Tejas school") searches its destination
        // phrase first — cache, provider, favorites and ranking
        // all key on it — instead of spending a provider call on
        // the whole sentence and chunking only after it fails
        // (I-48 fallback below stays for phrases that still miss).
        // Stripping applies only to voice-arrived text: a typed
        // place name starting with instruction words is searched
        // verbatim, as before.
        // Screen state (settled / no-results) keeps the RAW text,
        // which is what the search box shows.
        val trimmedRaw = rawQuery.trim()
        val destinationQuery = if (voiceArrival) {
            VoiceChunkSearch.destinationPhrase(rawQuery)
        } else {
            trimmedRaw
        }
        if (destinationQuery != trimmedRaw) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "car search: instruction stripped, " +
                    "destination words=${VoiceChunkSearch.wordCount(destinationQuery)}"
            )
        }
        if (destinationQuery.isEmpty()) {
            // Whitespace-only submit: settle without spending a
            // provider call on an empty search. Supersede any
            // in-flight search and clear its stale rows/error.
            searchGeneration++
            searchResults.clear()
            noResultsForQuery = null
            lastSearchCommaError = null
            isLoading = false
            searchPending = false
            // Blank query settles to the search home; keeping the
            // whitespace as searchQuery rendered a 0-row list.
            searchQuery = ""
            searchSettledQuery = ""
            voiceArrival = false
            invalidate()
            return
        }
        val generation = ++searchGeneration
        val scenario = ConnectivityMatrix.current()
        val useComma = ConnectivityMatrix.useCommaSearch(
            scenario, NavStateManager.usePhoneSearch
        )
        val cacheScope = if (useComma) {
            SearchCache.commaScopeForContext(carContext)
        } else {
            "phone"
        }
        // ONE proximity anchor for lookup AND put (review H4).
        val cacheAnchorDest = NavStateManager.commaHome?.takeIf { it.hasCoordinates }
            ?: NavStateManager.activeDestination?.takeIf { it.hasCoordinates }
        val cacheLat = NavStateManager.currentGps?.latitude
            ?: cacheAnchorDest?.latitude
        val cacheLng = NavStateManager.currentGps?.longitude
            ?: cacheAnchorDest?.longitude
        // Lookup the destination phrase, then the raw phrase: a
        // raw-fallback hit caches under the raw text (below), so
        // a repeat "Go To Pizza" must find it without re-spending
        // provider searches.
        fun cacheLookup(q: String) = SearchCache.lookup(
            carContext, q, cacheLat, cacheLng, cacheScope
        )?.takeIf { results ->
            // Empty entries are misses (they fall through to the
            // network / raw-key lookup, never block it).
            results.isNotEmpty() &&
                (!useComma || results.all { it.source == "comma" })
        }
        val cached = cacheLookup(destinationQuery)
            ?: if (destinationQuery != trimmedRaw) {
                cacheLookup(trimmedRaw)
            } else {
                null
            }
        if (cached != null && cached.isNotEmpty()) {
            // Cache hit: render instantly, no spinner, no network.
            // An EMPTY cached entry falls through instead (I-48):
            // the chunk fallback below may resolve a voice phrase
            // the whole-phrase search once failed on.
            searchResults.clear()
            searchResults.addAll(
                SearchOrdering.mergeFavorites(
                    destinationQuery,
                    VoiceChunkSearch.matchFavorites(
                        NavStateManager.commaFavorites +
                            NavStateManager.commaRecents, destinationQuery
                    ),
                    cached, cacheLat, cacheLng
                )
            )
            if (searchResults.isNotEmpty()) {
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "search ranking (car cache): results=${searchResults.size} " +
                        "exact=${SearchOrdering.exactCount(destinationQuery, searchResults)} " +
                        "topTier=${SearchOrdering.tier(destinationQuery, searchResults.first())}"
                )
            }
            noResultsForQuery =
                if (searchResults.isEmpty()) rawQuery else null
            lastSearchCommaError = null
            isLoading = false
            searchPending = false
            searchSettledQuery = rawQuery
            invalidate()
            return
        }

        // Connectivity matrix (Addendum 143): scenario 4 (both
        // sides offline) has no network search to run — land on
        // the empty state at once; the row names the blocker.
        // Scenario 2 forces the comma branch below.
        if (!ConnectivityMatrix.searchAllowed(scenario)) {
            searchResults.clear()
            noResultsForQuery = rawQuery
            lastSearchCommaError = null
            isLoading = false
            searchPending = false
            searchSettledQuery = rawQuery
            invalidate()
            return
        }

        // Network phase (A2): NOT the template's full-screen
        // loading state — the local matches stay on screen with
        // a "Searching…" row under them until this completes.
        searchPending = true
        invalidate()
        Thread {
            val token = client.mapboxToken ?: NavStateManager.mapboxToken
                ?: carContext.getSharedPreferences("comma_client", android.content.Context.MODE_PRIVATE).getString("mapbox_token", null)
            // Proximity anchor when there is no GPS: the comma's
            // Home coordinates when it has one labeled, else the
            // active destination, else none (NaN — providers omit
            // the bias; I-18 removed the hard-coded Phoenix anchor).
            // Same anchor the cache lookup used.
            val lat = cacheLat
            val lng = cacheLng

            var source = "photon"
            val commaEndpoint = client.commaIp ?: NavStateManager.commaIp

            fun searchOnce(q: String): List<NavDestination> = if (
                ConnectivityMatrix.useCommaSearch(scenario, NavStateManager.usePhoneSearch)
            ) {
                source = "comma"
                if (!commaEndpoint.isNullOrBlank()) {
                    navManager.searchPlacesCommaSg(q, SgGalaxyClient.baseUrlFor(commaEndpoint))
                } else {
                    emptyList()
                }
            } else if (!token.isNullOrBlank()) {
                val r = navManager.searchPlaces(q, lat, lng, token)
                if (r.isNotEmpty()) {
                    source = "mapbox"
                    r
                } else {
                    source = "photon"
                    navManager.searchPlacesPhoton(q, lat, lng)
                }
            } else {
                source = "photon"
                navManager.searchPlacesPhoton(q, lat, lng)
            }

            // Fresh error state for this search: a stale error
            // from an earlier search must not stop fallbacks,
            // and a fresh comma failure must (below).
            if (useComma) NavigationManager.lastCommaSearchError = null
            var results: List<NavDestination> = searchOnce(destinationQuery)
            // Cache key for [results]: the destination phrase,
            // unless the raw phrase produced them (see fallback
            // loop) — "Go To Pizza" must not poison "Pizza".
            var resultsQuery = destinationQuery
            // I-48: a voice phrase the whole-phrase search cannot
            // resolve is retried chunk by chunk ("Tejas", then
            // "school", then pairs) through the same provider;
            // the first chunk with results wins and the user
            // picks. Single-word queries have no fallbacks.
            if (results.isEmpty()) {
                // Raw phrase first, then chunk fallbacks: a typed
                // place that really starts with instruction words
                // ("Go To Pizza") gets its exact search before
                // single-word chunks can win with junk (and burn
                // budget). A genuine voice instruction pays one
                // extra miss before chunking.
                val fallbacks =
                    (if (destinationQuery != trimmedRaw) {
                        listOf(trimmedRaw)
                    } else {
                        emptyList()
                    }) + VoiceChunkSearch.fallbackQueries(destinationQuery)
                for (fallback in fallbacks) {
                    if (generation != searchGeneration) break
                    // Comma already failed (budget/offline/5xx):
                    // raw + chunk retries would only spend more
                    // failing requests before the error row.
                    if (source == "comma" &&
                        NavigationManager.lastCommaSearchError != null
                    ) break
                    results = searchOnce(fallback)
                    if (results.isNotEmpty()) {
                        // Raw-phrase hits cache under the raw text
                        // (never poison the stripped key); chunk
                        // hits cache under the destination phrase
                        // so repeating it hits the cache.
                        if (fallback == trimmedRaw) {
                            resultsQuery = fallback
                        }
                        break
                    }
                }
            }
            // Favorites matching any chunk are offered with the
            // network results instead of being cleared by them —
            // ranked, not prepended (Param, 2026-12-20: an exact
            // typed address rendered last below favorites matching
            // only "Ave"/"Phoenix"; exact now leads, favorites
            // tie-break inside their relevance tier).
            // Cache the RAW network results first: caching the
            // merged list would persist favorites (stripped of
            // comma id/label) as network results for the 7-day
            // TTL, and an empty network answer plus favorites
            // would block future network searches (review High).
            if (results.isNotEmpty()) {
                val putScope = if (source == "comma") SearchCache.commaScopeForContext(carContext) else "phone"
                SearchCache.put(
                    carContext, resultsQuery, results, source, lat, lng, putScope
                )
                for (d in results) {
                    if (d.hasCoordinates) {
                        SearchCache.putResolved(carContext, d)
                    }
                }
            }
            val favoriteMatches = VoiceChunkSearch.matchFavorites(
                NavStateManager.commaFavorites + NavStateManager.commaRecents, destinationQuery
            )
            results = SearchOrdering.mergeFavorites(
                destinationQuery, favoriteMatches, results, lat, lng
            )
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                // A newer search superseded this one while it ran —
                // its results own the screen now.
                if (generation == searchGeneration) {
                    if (source == "comma" && results.isEmpty()) {
                        NavigationManager.lastCommaSearchError?.let { err ->
                            CarToast.makeText(carContext, "Comma search: $err", CarToast.LENGTH_LONG).show()
                        }
                    }
                    searchResults.clear()
                    searchResults.addAll(results)
                    if (results.isNotEmpty()) {
                        ConnectionJournal.record(
                            ConnectionJournal.CAT_NAV,
                            "search ranking (car): results=${results.size} " +
                                "exact=${SearchOrdering.exactCount(destinationQuery, results)} " +
                                "topTier=${SearchOrdering.tier(destinationQuery, results.first())}"
                        )
                    }
                    noResultsForQuery = if (results.isEmpty()) rawQuery else null
                    lastSearchCommaError =
                        if (results.isEmpty() && source == "comma") {
                            NavigationManager.lastCommaSearchError
                        } else {
                            null
                        }
                    isLoading = false
                    searchPending = false
                    searchSettledQuery = rawQuery
                    invalidate()
                }
            }
        }.start()
    }

    /**
     * Addendum 185: saves [dest] as the comma favorite labeled
     * [label] ("home"/"work") — the same write the phone's set flow
     * uses (NavigationManager.favoriteCommaPlaceSg) — then pops back
     * with a confirmation. A failure keeps the screen open and says
     * why, from the send error the write recorded.
     */
    private fun saveAsLabel(dest: NavDestination, label: String) {
        val labelName = label.replaceFirstChar { it.uppercase() }
        val target = client.getEffectiveNavigationEndpoint()
        if (target.isNullOrBlank()) {
            CarToast.makeText(
                carContext,
                "Connect to your comma to set $labelName",
                CarToast.LENGTH_LONG
            ).show()
            return
        }
        // Review fix (Addendum 185): an in-flight search completion
        // must not clear this save's loading state — invalidate its
        // generation before the save starts. The search is abandoned
        // for the save, so its pending state settles here too (a
        // dropped completion must not leave "Searching…" up forever
        // — delta review). This runs only once the save will
        // actually start, so an early return leaves the search
        // untouched.
        cancelPendingAutoSearch()
        searchGeneration++
        searchPending = false
        searchSettledQuery = searchQuery
        isLoading = true
        invalidate()
        Thread {
            val token = client.mapboxToken ?: NavStateManager.mapboxToken
                ?: carContext.getSharedPreferences("comma_client", android.content.Context.MODE_PRIVATE).getString("mapbox_token", null)
            // Review fix (Addendum 185): resolve first, exactly as
            // the routing path does — a raw Mapbox suggestion has no
            // coordinates and favoriteCommaPlaceSg can only save a
            // comma suggestion or a place with coordinates.
            val resolved = resolveForSave(dest, target, token)
            val ok = navManager.favoriteCommaPlaceSg(
                SgGalaxyClient.baseUrlFor(target), resolved, label
            )
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                isLoading = false
                if (ok) {
                    CarToast.makeText(
                        carContext,
                        "$labelName set to ${dest.name}",
                        CarToast.LENGTH_LONG
                    ).show()
                    popSelf()
                } else {
                    CarToast.makeText(
                        carContext,
                        NavigationManager.lastSendError
                            ?: "Couldn't set $labelName — try again",
                        CarToast.LENGTH_LONG
                    ).show()
                    invalidate()
                }
            }
        }.start()
    }

    /**
     * Review fix (Addendum 185): resolves a picked search result to
     * a saveable place, mirroring the routing path's resolution in
     * [onDestinationSelected]: comma suggestions pass through (the
     * favorite write resolves them server-side), then the resolved
     * cache, then a Mapbox retrieve when a token exists, then the
     * comma's own search as the fallback. Whatever cannot be
     * resolved comes back as-is and the favorite write reports the
     * honest "no coordinates" error.
     */
    private fun resolveForSave(
        dest: NavDestination,
        target: String,
        token: String?
    ): NavDestination {
        val candidate = SearchCache.applyResolved(dest)
        val isCommaSuggestion = NavStateManager.isSgGalaxy && candidate.source == "comma" &&
            candidate.mapboxId != null && candidate.sessionToken != null && !candidate.hasCoordinates
        if (isCommaSuggestion || candidate.hasCoordinates) return candidate
        SearchCache.findResolved(carContext, candidate)?.takeIf { it.hasCoordinates }
            ?.let { return it }
        val tk = token?.takeIf { it.isNotBlank() }
        if (tk != null) {
            navManager.retrievePlace(candidate, tk)
                ?.takeIf { it.hasCoordinates }?.let { return it }
        }
        if (NavStateManager.isSgGalaxy) {
            val matches = navManager.searchPlacesCommaSg(
                candidate.name, SgGalaxyClient.baseUrlFor(target)
            )
            CommaPlaces.bestMatch(matches, candidate.name)?.let { return it }
        }
        return candidate
    }

    /**
     * Pop only when this screen is still on top (full-review fix,
     * same guard as RoutesScreen.popSelf): async completions
     * (destination send, Home/Work save) land after the driver may
     * already have pressed Back — an unconditional pop() would
     * then pop whatever screen replaced this one (Nav/Search).
     * Callers reset [isLoading] before calling, so a guarded-out
     * pop never strands this screen on its spinner.
     */
    private fun popSelf() {
        try {
            if (screenManager.top === this) {
                screenManager.pop()
            }
        } catch (e: Exception) {
            android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun onDestinationSelected(dest: NavDestination) {
        // Addendum 185: in pick mode a tap saves the place under the
        // label instead of routing to it — and the destination queue
        // lock below does not apply (nothing is being routed).
        pickLabel?.let { label ->
            saveAsLabel(dest, label)
            return
        }
        cancelPendingAutoSearch()
        // Queue lock (Param, 2026-11-21): while a destination is
        // queued, no NEW destination is accepted — the queued one
        // must be sent or cancelled first.
        val queuedNow = NavStateManager.queuedDestination
            ?: DestinationQueue.loadEntry(carContext)?.displayDestination()
        if (queuedNow != null && !queuedNow.name.equals(dest.name, ignoreCase = true)) {
            CarToast.makeText(
                carContext,
                "A destination is already queued — it must be sent or cancelled before choosing another",
                CarToast.LENGTH_LONG
            ).show()
            return
        }
        NavStateManager.markDestinationSelected(dest,
            NavStateManager.NavStartSource.CAR_SEARCH)
        val feederTarget = client.getEffectiveNavigationEndpoint()
        if (NavStateManager.usePhoneLocationToComma && !feederTarget.isNullOrBlank()) {
            PhoneGpsFeeder.start(feederTarget)
        }
        isLoading = true
        invalidate()
        Thread {
            val token = client.mapboxToken ?: NavStateManager.mapboxToken
                ?: carContext.getSharedPreferences("comma_client", android.content.Context.MODE_PRIVATE).getString("mapbox_token", null)
            // SG comma suggestion (temporary, no coordinates of its own):
            // the comma retrieves the place itself via selectPlace — never
            // resolve it through Mapbox. source="comma" is load-bearing:
            // Mapbox suggestions carry Mapbox ids in the same two fields.
            val target = client.getEffectiveNavigationEndpoint()
            val resolvedCandidate = SearchCache.applyResolved(dest)
            val isCommaSuggestion = NavStateManager.isSgGalaxy && resolvedCandidate.source == "comma" &&
                resolvedCandidate.mapboxId != null && resolvedCandidate.sessionToken != null && !resolvedCandidate.hasCoordinates
            val resolved: NavDestination
            val sendOk: Boolean
            // standalone means ONLY phone routing. The
            // Comma Connect unconfigured case is its own
            // outcome: no phone route, no Galaxy send, and
            // no second "waiting for guidance" toast
            // (re-review HIGH 1).
            var standalone = false
            var commaConnectUnconfigured = false
            if (isCommaSuggestion) {
                resolved = resolvedCandidate
                sendOk = navManager.selectCommaPlaceSg(
                    SgGalaxyClient.baseUrlFor(target), resolvedCandidate, NavStateManager.sgRevision
                )
            } else {
                // If this place was resolved before, its coordinates are in the
                // cache — reuse them and skip the billable retrievePlace call.
                val cachedResolved = if (resolvedCandidate.hasCoordinates) resolvedCandidate else {
                    SearchCache.findResolved(carContext, resolvedCandidate)?.takeIf { it.hasCoordinates }
                }
                var res: NavDestination = cachedResolved
                    ?: if (!resolvedCandidate.hasCoordinates && !token.isNullOrBlank()) {
                        navManager.retrievePlace(resolvedCandidate, token) ?: resolvedCandidate
                    } else {
                        resolvedCandidate
                    }
                var ok: Boolean? = null
                if (!res.hasCoordinates && NavStateManager.isSgGalaxy) {
                    // Same fallback as the phone (same logic in both
                    // displays): a selection the phone side cannot
                    // resolve — e.g. a cached Mapbox suggestion with no
                    // phone token set — is resolved by the comma's own
                    // search + selectPlace, never sent coordinate-less.
                    val matches = navManager.searchPlacesCommaSg(
                        resolvedCandidate.name, SgGalaxyClient.baseUrlFor(target)
                    )
                    val match = CommaPlaces.bestMatch(matches, resolvedCandidate.name)
                    if (match != null) {
                        res = match
                        ok = navManager.selectCommaPlaceSg(
                            SgGalaxyClient.baseUrlFor(target), match, NavStateManager.sgRevision
                        )
                    } else {
                        NavigationManager.noteSendError(
                            "could not resolve ${resolvedCandidate.name} — the comma found no match, and no phone Mapbox token is set"
                        )
                        ok = false
                    }
                }
                if (ok == null && res.hasCoordinates &&
                    AthenaNavSender.resolution(carContext).target ==
                        NavTarget.ATHENA
                ) {
                    // openpilot/sunnypilot car search: athena
                    // destination-only, phone guidance fallback.
                    val plan = NavTargetPolicy.collapseDestination(
                        res, WaypointQueue.peek(carContext))
                    val gen = NavStateManager.destinationGeneration
                    val sent = AthenaNavSender.send(
                        carContext, plan.sendDest,
                        isStale = {
                            NavStateManager.destinationGeneration != gen
                        })
                    // AthenaNavSender already cleared contact on
                    // failure (central gate).
                    NavStateManager.isPhoneOnlyNav =
                        !sent.ok && !NavStateManager.commaConnectMode
                    if (!sent.ok || plan.note != null) {
                        android.os.Handler(
                            android.os.Looper.getMainLooper()).post {
                            CarToast.makeText(carContext,
                                listOfNotNull(plan.note,
                                    if (sent.ok) null
                                    else sent.userMessage)
                                    .joinToString(" "),
                                CarToast.LENGTH_LONG).show()
                        }
                    }
                    standalone = true
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "car search athena send ok=${sent.ok}"
                    )
                    ok = true
                }
                if (ok == null && res.hasCoordinates &&
                    PhoneOnlyNav.shouldNavigateStandalone(
                        connectionMode = NavStateManager.connectionMode,
                        commaConnected = NavStateManager.isConnected,
                        commaNetwork = NavStateManager.commaNetwork,
                        commaLink = NavStateManager.commaNetworks?.link,
                        phoneInternet = NavStateManager.phoneInternet,
                        simulating = SimulationEngine.isSimulating
                    )
                ) {
                    // Standalone: phone navigates, nothing sent/queued.
                    standalone = true
                    NavStateManager.isPhoneOnlyNav = true
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "standalone car search navigation to '${res.name}'"
                    )
                    ok = true
                }
                if (ok == null && res.hasCoordinates &&
                    NavStateManager.commaConnectMode
                ) {
                    // Athena not attempted (unconfigured) and
                    // phone routing is suppressed in Comma
                    // Connect mode: say so, keep dest waiting
                    // for comma guidance, never Galaxy-send.
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "car search: comma connect not set up, " +
                            "phone fallback suppressed dest=${res.name}"
                    )
                    NavStateManager.isPhoneOnlyNav = false
                    android.os.Handler(
                        android.os.Looper.getMainLooper()).post {
                        CarToast.makeText(carContext,
                            "Comma Connect not set up — no phone " +
                                "route. Add JWT + dongle in phone Settings.",
                            CarToast.LENGTH_LONG).show()
                    }
                    commaConnectUnconfigured = true
                    ok = true
                }
                if (ok == null) {
                    // Send to comma first before recording history or changing active state (H17)
                    ok = if (NavStateManager.isSgGalaxy) {
                        navManager.sendToCommaSg(
                            SgGalaxyClient.baseUrlFor(target), res, NavStateManager.sgRevision
                        )
                    } else {
                        val cookie = client.getGalaxyCookie()
                        navManager.sendToComma(target, res, cookie)
                    }
                }
                resolved = res
                sendOk = ok == true
            }
            if (sendOk && !standalone && !commaConnectUnconfigured &&
                !target.isNullOrBlank()) {
                PhoneGpsFeeder.startNavigationSession(target)
            } else if (standalone || commaConnectUnconfigured) {
                PhoneGpsFeeder.stopEntrySession(
                    if (commaConnectUnconfigured)
                        "comma connect not set up"
                    else "standalone phone navigation")
            } else if (!sendOk) {
                PhoneGpsFeeder.stopIfNothingNeedsSharing("car search send failed", includeEntry = true)
            }

            android.os.Handler(android.os.Looper.getMainLooper()).post {
                // The send is over either way: never leave the
                // loading spinner set — if popSelf() is guarded
                // out (driver already backed out), this screen
                // must not come back stranded on "loading".
                isLoading = false
                if (sendOk) {
                    // A live send of the queued destination itself
                    // clears the queue — it is no longer waiting.
                    if (NavStateManager.queuedDestination?.isSameAs(resolved) == true) {
                        DestinationQueue.clear(carContext)
                        NavStateManager.queuedDestination = null
                        NavStateManager.queuedOutOfSync = false
                    }
                    NavStateManager.activeDestination = resolved
                    NavStateManager.setNavClearedByUser(false)
                    NavStateManager.activeTurnCue =
                        if (NavStateManager.commaConnectMode) null
                        else "Head toward ${resolved.name}"
                    NavStateManager.notifyChanged()

                    if (!standalone && !commaConnectUnconfigured) {
                        NavigationManager.startNavigationRefresh { client.getEffectiveNavigationEndpoint() }
                    }
                    try {
                        val carNavManager = carContext.getCarService(androidx.car.app.navigation.NavigationManager::class.java)
                        carNavManager.navigationStarted()
                    } catch (e: Exception) {
                        Log.w("SearchScreen", "Failed to start car navigation: ${e.message}")
                    }
                    // Unconfigured Comma Connect already
                    // toasted the setup problem; a second
                    // "waiting for guidance" toast would
                    // promise guidance that cannot arrive.
                    if (!commaConnectUnconfigured) {
                        CarToast.makeText(
                            carContext,
                            if (NavStateManager.commaConnectMode)
                                "Waiting for comma guidance to ${resolved.name}"
                            else if (standalone) "Navigating on phone to ${resolved.name}"
                            else "Navigating to ${resolved.name}",
                            CarToast.LENGTH_SHORT
                        ).show()
                    }
                    popSelf()
                } else {
                    // Addendum 122/123: queue on ANY send failure —
                    // offline, or connected but not accepted (out of
                    // sync). The flush retries every 15 s while the
                    // comma is connected.
                    val outOfSync = DestinationQueue.sendWasAnswered(NavigationManager.lastSendCode)
                    var queued = false
                    if (resolved.hasCoordinates) {
                        DestinationQueue.save(carContext, resolved)
                        NavStateManager.queuedDestination = resolved
                        NavStateManager.queuedOutOfSync = outOfSync
                        NavStateManager.notifyChanged()
                        queued = true
                    } else if (isCommaSuggestion) {
                        val id = resolvedCandidate.mapboxId?.takeIf { it.isNotBlank() }
                        val query = searchQuery.trim().ifEmpty { null }
                        if (id != null || query != null) {
                            DestinationQueue.saveCommaPlace(carContext, resolvedCandidate.name, resolvedCandidate.placeName, id, query)
                            NavStateManager.queuedDestination = resolvedCandidate
                            NavStateManager.queuedOutOfSync = outOfSync
                            NavStateManager.notifyChanged()
                            queued = true
                        }
                    }
                    if (queued) {
                        CarToast.makeText(
                            carContext,
                            CarScreenNotice.capForCar(
                                DestinationQueue.label(resolved, outOfSync, NavStateManager.commaNetworks)
                            ),
                            CarToast.LENGTH_LONG
                        ).show()
                        popSelf()
                    } else {
                        // Addendum 154 (D1): this branch used to
                        // leave isLoading set, stranding the
                        // template on its loading spinner — the
                        // destination had no coordinates and was
                        // not a comma suggestion, so nothing was
                        // queued and only this toast ran — until
                        // the user happened to edit the search
                        // text. The send is over; the spinner must
                        // end with it.
                        isLoading = false
                        invalidate()
                        CarToast.makeText(
                            carContext,
                            "Destination NOT accepted by the comma — ${NavigationManager.lastSendError ?: "not connected"}",
                            CarToast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }.start()
    }

    /**
     * Subtitle for a Home/Work shortcut row: "~<eta> min · <dist> mi" with
     * the distance measured by haversine from the current GPS and the ETA a
     * plain estimate at an assumed 25 mph (hence the "~"). Returns null
     * when there is no GPS — the row then shows just its name, with no
     * invented numbers.
     */
    private fun shortcutSubtitle(gps: GpsPosition?, dest: NavDestination): String? {
        if (gps == null || !dest.hasCoordinates) return null
        // The one shared estimate (SearchRowText, Addendum 154):
        // the search result rows now show the same line, computed
        // the same way.
        return SearchRowText.etaDistanceText(
            GuidanceMath.haversineM(gps.latitude, gps.longitude, dest.latitude, dest.longitude)
        )
    }


    /** Budget warning gated on comma Mapbox search being the
     *  active path (not standalone / phone search / comma
     *  Google) — the usage snapshot survives disconnect.
     *  Place search follows routeProvider (GoogleNav
     *  googleRoutingActive: "routing/search"), not map tiles. */
    private fun activeBudgetWarning(): MapboxUsage.Warning? {
        val useComma = ConnectivityMatrix.useCommaSearch(
            ConnectivityMatrix.current(), NavStateManager.usePhoneSearch
        )
        val commaUsesGoogle =
            NavStateManager.commaNavProviders?.googleRoutingActive == true
        return MapboxUsage.warningForActiveSearch(
            NavStateManager.mapboxUsage, useComma, commaUsesGoogle
        )
    }

    /** Journals the budget warning once per distinct remaining
     *  count (onGetTemplate runs on every invalidate). */
    private fun logBudgetWarningOnce(remaining: Int) {
        if (budgetWarningLoggedRemaining == remaining) return
        budgetWarningLoggedRemaining = remaining
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "car search budget warning shown: remaining=$remaining"
        )
    }

    /** The "Searching…" row shown while a typed query's network
     *  search is pending (Addendum 154, A2). */
    private fun searchingRow(): Row = Row.Builder()
        .setTitle("Searching…")
        .build()

    override fun onGetTemplate(): Template {
        val listBuilder = ItemList.Builder()

        // Addendum 154 (A4): the always-on Mapbox budget meter
        // row stays GONE from the car search home — it was a dead
        // row in the prime slot above Home/Work on every search
        // open. Tracker idea #7 adds back only the LOW/exhausted
        // warning (below Home/Work, home state only): healthy or
        // unknown budget renders nothing.

        // Queue lock visibility (Addendum 154, A6): while a
        // destination is queued, its row — with the cancel
        // action — rides at the top of EVERY state of this
        // screen, typed results included. Before, it only existed
        // on the empty-query home, so a driver looking at results
        // got every tap refused with a transient toast and no
        // visible reason or remedy.
        val queuedDest = NavStateManager.queuedDestination
        if (queuedDest != null) {
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(CarScreenNotice.capForCar(DestinationQueue.label(queuedDest, NavStateManager.queuedOutOfSync, NavStateManager.commaNetworks)))
                    .addText("Tap to cancel")
                    .setOnClickListener {
                        DestinationQueue.clear(carContext)
                        NavStateManager.queuedDestination = null
                        NavStateManager.queuedOutOfSync = false
                        NavStateManager.notifyChanged()
                        CarToast.makeText(carContext, "Queued destination cancelled", CarToast.LENGTH_SHORT).show()
                        invalidate()
                    }
                    .build()
            )
        }

        if (searchResults.isNotEmpty()) {
            // Result rows (Addendum 154, A3): the place's own
            // address — never the literal placeholder "Location"
            // — plus the same distance + ETA line the Home/Work
            // rows show, computed from the current GPS for
            // coordinate-bearing results (comma suggestions carry
            // no coordinates; their source distance is used when
            // present). Tapping a row opens the place preview
            // (A1); nothing reaches the comma until Navigate.
            val gps = NavStateManager.currentGps
            for (dest in searchResults.take(MAX_RESULTS)) {
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle(dest.name)
                        .apply {
                            SearchRowText.addressLine(dest.placeName, dest.name)
                                ?.let { addText(it) }
                            val etaText = when {
                                dest.hasCoordinates && gps != null ->
                                    SearchRowText.etaDistanceText(
                                        GuidanceMath.haversineM(
                                            gps.latitude, gps.longitude,
                                            dest.latitude, dest.longitude
                                        )
                                    )
                                dest.distanceM != null ->
                                    SearchRowText.etaDistanceText(dest.distanceM!!)
                                else -> null
                            }
                            etaText?.let { addText(it) }
                        }
                        .setOnClickListener {
                            // Review fix (Addendum 185): in pick mode
                            // there is no navigation preview — its
                            // "Navigate" confirm would save instead.
                            // A tap saves the place directly.
                            if (pickLabel != null) {
                                onDestinationSelected(dest)
                            } else {
                                screenManager.push(
                                    PlacePreviewScreen(carContext, dest) { chosen ->
                                        onDestinationSelected(chosen)
                                    }
                                )
                            }
                        }
                        .build()
                )
            }
            if (searchPending || searchQuery != searchSettledQuery) {
                listBuilder.addItem(searchingRow())
            }
        } else if (!isLoading && noResultsForQuery != null && noResultsForQuery == searchQuery) {
            // No results (Addendum 154, A5): the row itself is
            // the retry — tapping re-runs the search — instead of
            // a dead end whose only exit was retyping.
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(
                        CarScreenNotice.searchEmptyText(
                            searchQuery,
                            NavStateManager.phoneInternet,
                            lastSearchCommaError
                        )
                    )
                    .addText("Tap to retry")
                    .apply {
                        // Tracker idea #7: when the budget is out
                        // and the comma search failed, say why —
                        // the failure state is when the driver
                        // wonders (still A4-clean: failure only).
                        val warning = activeBudgetWarning()
                        if (warning != null && warning.remaining == 0 &&
                            lastSearchCommaError != null
                        ) {
                            // Second (last allowed) text line:
                            // the title names the exhausted budget.
                            addText(warning.title)
                        }
                    }
                    .setOnClickListener { performSearch(searchQuery) }
                    .build()
            )
        } else if (!isLoading && searchQuery.length >= 2 && searchQuery != searchSettledQuery) {
            // A fresh query whose search has not landed yet
            // (Addendum 154, A2): say so. This state used to add
            // NO rows at all — a bare empty list that read as
            // "search is broken".
            listBuilder.addItem(searchingRow())
        } else if (searchQuery.isEmpty() && !isLoading) {
            // Search home: shortcuts first, then the comma's saved
            // places and recents — all from the latest snapshot.
            // Home/Work are the comma favorites labeled "home"/"work"
            // (Addendum 158); the subtitle is a real haversine
            // distance from the current GPS (with a clearly-marked
            // "~" ETA estimate), never a canned value.
            if (pickLabel != null) {
                // Addendum 185: pick mode explains itself at the top.
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("Pick a place to save as ${pickLabel!!.replaceFirstChar { it.uppercase() }}")
                        .addText("Search above, then tap the place")
                        .build()
                )
            }
            val homeDest = NavStateManager.commaHome
            val isHomeConfigured = homeDest != null
            val officeDest = NavStateManager.commaWork
            val isOfficeConfigured = officeDest != null
            val shortcutGps = NavStateManager.currentGps

            // Review fix (Addendum 185): the Home/Work rows are route
            // shortcuts — in pick mode they are hidden entirely, so
            // a tap can never save one label as the other by mistake.
            if (pickLabel == null) {
            // Home Row
            if (isHomeConfigured && homeDest != null) {
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("Home")
                        .apply { shortcutSubtitle(shortcutGps, homeDest)?.let { addText(it) } }
                        .setOnClickListener { onDestinationSelected(homeDest) }
                        .build()
                )
            } else {
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("Home")
                        .addText("Tap to set")
                        .setOnClickListener {
                            // Addendum 185: set it here, in the car —
                            // never send the driver to the phone.
                            pickLabel = "home"
                            CarToast.makeText(carContext, "Search for your home, then tap the place to set it", CarToast.LENGTH_LONG).show()
                            invalidate()
                        }
                        .build()
                )
            }

            // Work Row
            if (isOfficeConfigured && officeDest != null) {
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("Work")
                        .apply { shortcutSubtitle(shortcutGps, officeDest)?.let { addText(it) } }
                        .setOnClickListener { onDestinationSelected(officeDest) }
                        .build()
                )
            } else {
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("Work")
                        .addText("Tap to set")
                        .setOnClickListener {
                            // Addendum 185: set it here, in the car —
                            // never send the driver to the phone.
                            pickLabel = "work"
                            CarToast.makeText(carContext, "Search for your work, then tap the place to set it", CarToast.LENGTH_LONG).show()
                            invalidate()
                        }
                        .build()
                )
            }
            }

            // Tracker idea #7: low/exhausted comma search-budget
            // warning. Below Home/Work (never the prime slot, A4),
            // above the categories that would spend a search: on
            // hosts that truncate the list tail (the pre-existing
            // behavior saved/recents already live with), the
            // warning outranks a quick-filter row. Non-clickable
            // by design: it is a warning, and the remedy — saved
            // places / cached results — is already on this screen.
            val budgetWarning = activeBudgetWarning()
            if (budgetWarning == null) budgetWarningLoggedRemaining = null
            budgetWarning?.let { warning ->
                logBudgetWarningOnce(warning.remaining)
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle(warning.title)
                        .addText(warning.detail)
                        .build()
                )
            }

            // Quick Filter Category Rows (I-38: shared with the
            // phone chips; EV/Parking now exist on both surfaces).
            for (category in PoiCategories.all) {
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle(category.label)
                        .setOnClickListener {
                            // Category query is not voice text.
                            voiceArrival = false
                            searchQuery = category.query
                            performSearch(category.query)
                        }
                        .build()
                )
            }

            // Saved places: the comma's favorites without a Home/Work
            // label (the labeled ones are the shortcut rows above).
            val saved = NavStateManager.commaFavorites.filter { it.commaLabel == null }
            if (saved.isNotEmpty()) {
                for (dest in saved.take(4)) {
                    listBuilder.addItem(
                        Row.Builder()
                            .setTitle(dest.name)
                            .apply {
                                val sub = dest.placeName.takeIf { it.isNotEmpty() && it != dest.name }
                                if (sub != null) addText(sub)
                            }
                            .setOnClickListener { onDestinationSelected(dest) }
                            .build()
                    )
                }
            }

            // The comma's recent destinations, deduplicated against
            // its favorites (shown above in their own sections).
            val commaRecents = NavStateManager.commaRecents.filter { r ->
                NavStateManager.commaFavorites.none { it.isSameAs(r) }
            }
            if (commaRecents.isNotEmpty()) {
                for (dest in commaRecents.take(3)) {
                    listBuilder.addItem(
                        Row.Builder()
                            .setTitle(dest.name)
                            .apply {
                                val sub = dest.placeName.takeIf { it.isNotEmpty() && it != dest.name } ?: "From comma"
                                addText(sub)
                            }
                            .setOnClickListener { onDestinationSelected(dest) }
                            .build()
                    )
                }
            }
        }

        val builder = SearchTemplate.Builder(this)
            .setHeaderAction(Action.BACK)
            // Tracker idea #7: the host keyboard's mic is the car
            // voice-search entry (car-app has no voice trigger of
            // its own); the hint names it so it is discoverable.
            .setSearchHint("Search or say a destination…")
            .setInitialSearchText(searchQuery)

        if (isLoading) {
            builder.setLoading(true)
        } else {
            builder.setItemList(listBuilder.build())
        }

        return builder.build()
    }

    companion object {
        /** How long the search text must be stable before the
         * auto-search runs (voice completion + typing pauses). */
        const val AUTO_SEARCH_DELAY_MS = 400L // I-71 responsiveness

        /** Result rows shown at once (Addendum 154, A3): raised
         * from 6 — the SearchTemplate's ItemList carries no
         * lower cap in the car-app library, and hosts that
         * render fewer rows truncate the tail themselves. */
        const val MAX_RESULTS = 10
    }
}
