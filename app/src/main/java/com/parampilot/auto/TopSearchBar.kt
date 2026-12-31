package com.parampilot.auto

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Google Maps Material 3 floating search bar with quick shortcut chips and
 * clean vector-icon suggestion rows.
 */
class TopSearchBar(
    private val context: Context,
    private val onSearchQuery: (String) -> Unit,
    private val onDestinationSelected: (NavDestination) -> Unit,
    private val onConfigureHomeRequested: () -> Unit = {},
    private val onConfigureOfficeRequested: () -> Unit = {},
    private val onStarDestinationClicked: (NavDestination) -> Unit = {},
    private val onVoiceSearchRequested: () -> Unit = {}
) {

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).roundToInt()
    private val typefaceMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val typefaceNormal: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)

    private fun updateLinearLayoutParams(
        view: View,
        width: Int,
        height: Int,
        leftMargin: Int = 0,
        topMargin: Int = 0,
        rightMargin: Int = 0,
        bottomMargin: Int = 0
    ) {
        val lp = view.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.width != width || lp.height != height ||
            lp.leftMargin != leftMargin || lp.topMargin != topMargin ||
            lp.rightMargin != rightMargin || lp.bottomMargin != bottomMargin
        ) {
            lp.width = width
            lp.height = height
            lp.setMargins(leftMargin, topMargin, rightMargin, bottomMargin)
            view.layoutParams = lp
        }
    }

    private fun updateFrameLayoutParams(view: View, width: Int, height: Int) {
        val lp = view.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != width || lp.height != height) {
            lp.width = width
            lp.height = height
            view.layoutParams = lp
        }
    }

    private lateinit var searchIconView: PlaceVectorIconView
    private lateinit var searchIconWrapper: FrameLayout
    private lateinit var searchInput: EditText
    private lateinit var clearBtn: TextView
    private lateinit var micBtn: PlaceVectorIconView
    private lateinit var micBtnWrapper: FrameLayout
    private lateinit var queuedRow: LinearLayout
    private lateinit var queuedLabel: TextView
    private var queuedDestShown: NavDestination? = null
    private var queuedShownSync: Boolean = false
    private var onQueuedCancel: (() -> Unit)? = null
    private lateinit var quickChipsRow: LinearLayout
    private lateinit var quickChipsScroll: android.widget.HorizontalScrollView
    private lateinit var resultsCard: ScrollView
    private lateinit var resultsList: LinearLayout
    private lateinit var searchLoadingRow: LinearLayout
    private lateinit var searchLoadingText: TextView

    /** True while a network search is in flight: the spinner row sits
     * above any interim (cached / starred) rows so they are not
     * mistaken for the final results (Param, 2026-11-21). */
    private var searchLoading: Boolean = false
    private lateinit var searchBarLayout: LinearLayout

    private var isUserTyping: Boolean = false
    private var isProgrammaticUpdate: Boolean = false
    private lateinit var rootContainer: LinearLayout
    private var appliedModern: Boolean? = null
    private var currentNight: Boolean = true

    private fun syncModernModeIfNeeded() {
        if (!::searchBarLayout.isInitialized) return
        val modern = HudTokens.modernEnabled()
        if (appliedModern != modern) {
            applyStyle(currentNight, modern)
        }
    }

    private var lastRenderedResults: List<NavDestination> = emptyList()

    /** Fired when the search stack bounds/visibility change so
     *  overlays below search can reposition (live bug 124). */
    var onBoundsChanged: (() -> Unit)? = null

    /** The destination the bar currently stands for (via [setDestination] or a [collapse] that restored one); closing the search restores its name in the field. */
    private var currentDest: NavDestination? = null

    private val searchHandler = Handler(Looper.getMainLooper())
    private var pendingSearch: Runnable? = null

    private fun cancelPendingSearch() {
        pendingSearch?.let { searchHandler.removeCallbacks(it) }
        pendingSearch = null
    }

    private fun scheduleSearch(query: String) {
        cancelPendingSearch()
        val runnable = Runnable { onSearchQuery(query) }
        pendingSearch = runnable
        searchHandler.postDelayed(runnable, SEARCH_DEBOUNCE_MS)
    }

    fun attachTo(root: FrameLayout) {
        val isNight = ThemeManager.isNightMode(context)
        currentNight = isNight
        val modern = HudTokens.modernEnabled()

        rootContainer = object : LinearLayout(context) {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) syncModernModeIfNeeded()
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(0, dp(42), 0, 0)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP
            }
        }

        // 1. Floating Pill Search Bar (modern: 48dp/24dp glass; legacy: 50dp/25dp opaque)
        val searchBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 8f * density
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0
            )
            setOnClickListener {
                searchInput.requestFocus()
                if (searchInput.text.isNullOrEmpty()) {
                    showInitialSuggestions()
                }
            }
        }
        searchBarLayout = searchBar

        searchIconView = PlaceVectorIconView(context, PlaceVectorIconView.IconKind.SEARCH, withCircle = false).apply {
            layoutParams = FrameLayout.LayoutParams(0, 0).apply {
                gravity = Gravity.CENTER
            }
            isClickable = false
            isFocusable = false
        }
        searchIconWrapper = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 0)
            contentDescription = "Search destinations"
            isClickable = true
            isFocusable = true
            addView(searchIconView)
            setOnClickListener {
                // In BACK mode the leading icon is the search's close
                // button; in SEARCH mode it just focuses the field.
                if (searchIconView.kind == PlaceVectorIconView.IconKind.BACK) {
                    closeSearch()
                } else {
                    searchInput.requestFocus()
                }
            }
        }
        searchBar.addView(searchIconWrapper)

        searchInput = EditText(context).apply {
            hint = "Search here"
            contentDescription = "Search here"
            background = null
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f)

            setOnClickListener {
                if (text.isNullOrEmpty()) {
                    showInitialSuggestions()
                }
            }

            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus && text.isNullOrEmpty()) {
                    showInitialSuggestions()
                }
                refreshSearchChrome()
            }

            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_GO) {
                    cancelPendingSearch()
                    val q = text.toString().trim()
                    if (q.isNotEmpty()) onSearchQuery(q)
                    hideKeyboard()
                    true
                } else false
            }

            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (isProgrammaticUpdate) return
                    val hasText = !s.isNullOrEmpty()
                    isUserTyping = hasFocus() && hasText
                    refreshSearchChrome()
                    if (isUserTyping && s!!.length >= 2) {
                        scheduleSearch(s.toString().trim())
                    } else if (s.isNullOrEmpty()) {
                        cancelPendingSearch()
                        if (hasFocus()) {
                            showInitialSuggestions()
                        } else {
                            hideResults()
                        }
                    } else {
                        cancelPendingSearch()
                    }
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        searchBar.addView(searchInput)

        clearBtn = TextView(context).apply {
            text = "✕"
            textSize = 15f
            contentDescription = "Clear or close search"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            visibility = View.GONE
            setOnClickListener {
                if (searchInput.text.isNullOrEmpty()) {
                    // Nothing to clear: the ✕ is the close button
                    // while the suggestions panel is open.
                    closeSearch()
                } else {
                    searchInput.setText("")
                    searchInput.requestFocus()
                    showInitialSuggestions()
                }
            }
        }
        searchBar.addView(clearBtn)

        // Voice search (Feature 18): modern 24dp mic inside 48dp touch target;
        // legacy 26dp mic directly; hidden when no recognizer is installed.
        micBtn = PlaceVectorIconView(context, PlaceVectorIconView.IconKind.MIC, withCircle = false).apply {
            layoutParams = FrameLayout.LayoutParams(0, 0).apply {
                gravity = Gravity.CENTER
            }
            isClickable = false
            isFocusable = false
        }
        micBtnWrapper = FrameLayout(context).apply {
            contentDescription = "Voice search"
            layoutParams = LinearLayout.LayoutParams(0, 0)
            isClickable = true
            isFocusable = true
            // I-33: queryIntentActivities is a binder round-trip;
            // keep it off the startup/main-thread path. The mic
            // appears a frame later when a recognizer exists.
            visibility = View.GONE
            addView(micBtn)
            setOnClickListener { onVoiceSearchRequested() }
        }
        Thread {
            val available = VoiceSearch.isAvailable(context)
            micBtnWrapper.post {
                micBtnWrapper.visibility = if (available) View.VISIBLE else View.GONE
            }
        }.start()
        searchBar.addView(micBtnWrapper)
        rootContainer.addView(searchBar)

        // 1c. Offline queue chip (Feature 10): the destination waiting to
        // be sent when the comma reconnects; tapping cancels the queue.
        queuedRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 6f * density
            setPadding(dp(12), dp(7), dp(8), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(2), dp(8), dp(2), 0)
            }
            visibility = View.GONE
            setOnClickListener { onQueuedCancel?.invoke() }
        }
        queuedLabel = TextView(context).apply {
            textSize = 13f
            typeface = typefaceMedium
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f)
        }
        queuedRow.addView(queuedLabel)
        queuedRow.addView(TextView(context).apply {
            text = "✕"
            textSize = 14f
            setTextColor(HudOverlay.COLOR_ACCENT_AMBER)
            setPadding(dp(10), dp(4), dp(8), dp(4))
            setOnClickListener { onQueuedCancel?.invoke() }
        })
        rootContainer.addView(queuedRow)

        // 2. Quick Shortcut Chips Row
        quickChipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        quickChipsScroll = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(quickChipsRow)
        }
        rootContainer.addView(quickChipsScroll)

        // 3. Google Maps Suggestions Dropdown Sheet
        resultsList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        // Search-in-flight row (Param, 2026-11-21): a spinner +
        // "Searching…" pinned above the result rows while the network
        // search runs, so fast cached/starred rows are visibly interim.
        // It lives OUTSIDE resultsList (which showResults clears) in a
        // shared column inside the card.
        searchLoadingText = TextView(context).apply {
            text = "Searching…"
            textSize = 13f
        }
        searchLoadingRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(16), dp(10), dp(16), dp(4))
            addView(
                ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                        setMargins(0, 0, dp(10), 0)
                    }
                }
            )
            addView(searchLoadingText)
        }
        val resultsColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(searchLoadingRow)
            addView(resultsList)
        }
        resultsCard = ScrollView(context).apply {
            elevation = 10f * density
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, dp(8), 0, 0)
            }
            addView(resultsColumn)
        }
        rootContainer.addView(resultsCard)

        applyStyle(isNight, modern)

        rootContainer.addOnLayoutChangeListener { v, _, top, _, bottom,
                _, oldTop, _, oldBottom ->
            if (top != oldTop || bottom != oldBottom) {
                // Post: sibling layout must not mutate mid-pass.
                v.post { onBoundsChanged?.invoke() }
            }
        }
        root.addView(rootContainer)
    }

    private fun rebuildQuickChips(
        isNight: Boolean = ThemeManager.isNightMode(context),
        modern: Boolean = HudTokens.modernEnabled()
    ) {
        if (!::quickChipsRow.isInitialized) return
        quickChipsRow.removeAllViews()
        val chipBg = HudTokens.surfaceSecondary(isNight, modern)
        val chipBorder = HudTokens.borderSecondary(isNight, modern)
        val chipText = HudTokens.textPrimarySoft(isNight, modern)
        val chipRadius = HudTokens.quickChipRadiusDp(modern)

        fun makeQuickChip(label: String, kind: PlaceVectorIconView.IconKind, onClick: () -> Unit): View {
            if (!modern) {
                return LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = HudOverlay.makeCardBg(context, chipBg, chipRadius, chipBorder, 1)
                    elevation = 4f * density
                    setPadding(dp(12), dp(6), dp(14), dp(6))
                    layoutParams = LinearLayout.LayoutParams(-2, dp(HudTokens.LEGACY_QUICK_CHIP_HEIGHT_DP)).apply {
                        setMargins(0, 0, dp(8), 0)
                    }
                    addView(PlaceVectorIconView(context, kind, withCircle = false).apply {
                        applyTheme(isNight)
                        layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                            setMargins(0, 0, dp(6), 0)
                        }
                    })
                    addView(TextView(context).apply {
                        text = label
                        textSize = 13f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(chipText)
                        setSingleLine(true)
                        includeFontPadding = false
                    })
                    contentDescription = label
                    setOnClickListener { onClick() }
                }
            }
            val visualPill = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = HudOverlay.makeCardBg(
                    context, chipBg, chipRadius, chipBorder, 1
                )
                elevation = 4f * density
                setPadding(dp(12), 0, dp(12), 0)
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    dp(HudTokens.QUICK_CHIP_HEIGHT_DP)
                ).apply {
                    gravity = Gravity.CENTER_VERTICAL
                }
                addView(PlaceVectorIconView(context, kind, withCircle = false).apply {
                    applyTheme(isNight)
                    layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                        setMargins(0, 0, dp(6), 0)
                    }
                })
                addView(TextView(context).apply {
                    text = label
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(chipText)
                    setSingleLine(true)
                    includeFontPadding = false
                })
            }
            // 48dp touch target around 34dp visual pill (Spec Section 2 & 7).
            return FrameLayout(context).apply {
                clipToPadding = false
                setPadding(0, dp(7), dp(8), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(HudTokens.PHONE.minTouchTargetDp)
                )
                contentDescription = label
                isClickable = true
                isFocusable = true
                addView(visualPill)
                setOnClickListener { onClick() }
            }
        }

        // Home / Work / saved chips read the comma's own favorites
        // (Addendum 158): Home and Work are the favorites labeled
        // "home" / "work" in the latest snapshot; the saved chip is
        // the first unlabeled favorite.
        val homeDest = NavStateManager.commaHome
        quickChipsRow.addView(makeQuickChip("Home", PlaceVectorIconView.IconKind.HOME) {
            if (homeDest != null) {
                selectDestinationDirect(homeDest)
            } else {
                hideResults()
                hideKeyboard()
                onConfigureHomeRequested()
            }
        })

        val officeDest = NavStateManager.commaWork
        quickChipsRow.addView(makeQuickChip("Work", PlaceVectorIconView.IconKind.WORK) {
            if (officeDest != null) {
                selectDestinationDirect(officeDest)
            } else {
                hideResults()
                hideKeyboard()
                onConfigureOfficeRequested()
            }
        })

        val firstSaved = NavStateManager.commaFavorites.firstOrNull { it.commaLabel == null }
        if (firstSaved != null) {
            quickChipsRow.addView(makeQuickChip(firstSaved.name.take(14), PlaceVectorIconView.IconKind.STAR_FILLED) {
                selectDestinationDirect(firstSaved)
            })
        }

        // I-38: POI category chips (Gas/Coffee/EV/Parking),
        // shared with the car SearchScreen rows. A tap runs the
        // category query through the normal search path.
        for (category in PoiCategories.all) {
            quickChipsRow.addView(
                makeQuickChip(category.label, PlaceVectorIconView.IconKind.PIN) {
                    submitExternalQuery(category.query)
                }
            )
        }
    }

    fun showInitialSuggestions() {
        syncModernModeIfNeeded()
        renderInitialSuggestions(ThemeManager.isNightMode(context), HudTokens.modernEnabled())
    }

    private fun renderInitialSuggestions(isNight: Boolean, modern: Boolean) {
        // The suggestions home replaces any search state — a spinner
        // left over from an abandoned query must not hang over it.
        searchLoading = false
        if (::searchLoadingRow.isInitialized) searchLoadingRow.visibility = View.GONE
        resultsList.removeAllViews()
        val textPrimary = HudTokens.textPrimarySoft(isNight, modern)
        val textMuted = HudTokens.textSecondary(isNight, modern)
        val accentBlue = HudTokens.accentBlue(isNight, modern)

        val gps = NavStateManager.currentGps

        // The comma's own places (Feature 8; Addendum 158: the ONLY
        // places store — the phone's starred/recents memory is gone):
        // favorites lead, recents follow, deduplicated against each
        // other, so a place never appears twice in the dropdown.
        val commaFavorites = NavStateManager.commaFavorites
        val commaRecents = NavStateManager.commaRecents.filter { r ->
            commaFavorites.none { it.isSameAs(r) }
        }
        val commaPlaces = commaFavorites + commaRecents

        // 1. Home Row — the comma favorite labeled "home".
        val homeDest = NavStateManager.commaHome
        val isHomeConfigured = homeDest != null
        val homeSubtitle = if (isHomeConfigured && homeDest != null) {
            val distStr = shortcutSubtitle(gps, homeDest)
            val addr = homeDest.placeName.ifEmpty { "Saved address" }
            if (distStr != null) "$addr · $distStr" else addr
        } else {
            "Set location"
        }

        resultsList.addView(
            createShortcutRow(
                kind = PlaceVectorIconView.IconKind.HOME,
                title = "Home",
                subtitle = homeSubtitle,
                isConfigured = isHomeConfigured,
                isNight = isNight,
                textPrimary = textPrimary,
                textMuted = textMuted,
                accentColor = accentBlue,
                onRowClick = {
                    if (isHomeConfigured && homeDest != null) {
                        selectDestinationDirect(homeDest)
                    } else {
                        hideResults()
                        hideKeyboard()
                        onConfigureHomeRequested()
                    }
                },
                onEditClick = {
                    hideResults()
                    hideKeyboard()
                    onConfigureHomeRequested()
                }
            )
        )

        // 2. Work Row — the comma favorite labeled "work".
        val officeDest = NavStateManager.commaWork
        val isOfficeConfigured = officeDest != null
        val officeSubtitle = if (isOfficeConfigured && officeDest != null) {
            val distStr = shortcutSubtitle(gps, officeDest)
            val addr = officeDest.placeName.ifEmpty { "Saved address" }
            if (distStr != null) "$addr · $distStr" else addr
        } else {
            "Set location"
        }

        resultsList.addView(
            createShortcutRow(
                kind = PlaceVectorIconView.IconKind.WORK,
                title = "Work",
                subtitle = officeSubtitle,
                isConfigured = isOfficeConfigured,
                isNight = isNight,
                textPrimary = textPrimary,
                textMuted = textMuted,
                accentColor = accentBlue,
                onRowClick = {
                    if (isOfficeConfigured && officeDest != null) {
                        selectDestinationDirect(officeDest)
                    } else {
                        hideResults()
                        hideKeyboard()
                        onConfigureOfficeRequested()
                    }
                },
                onEditClick = {
                    hideResults()
                    hideKeyboard()
                    onConfigureOfficeRequested()
                }
            )
        )

        // 3. From your comma — the device's own favorites, then recents.
        // Rows carry real coordinates, so a tap flows through the normal
        // device-confirmed send like any other destination.
        // ONE star per row (Param, 2026-12-05): the trailing star is
        // the only star — filled yellow when the place is bookmarked
        // (a comma favorite), outline when it is not. Favorites used
        // to also carry a filled star as their leading icon, which
        // read as two competing stars; the leading icon is the pin
        // for every row here now.
        if (commaPlaces.isNotEmpty()) {
            resultsList.addView(createSectionHeader("From your comma", textMuted))
            for (dest in commaFavorites) {
                resultsList.addView(
                    createDestinationRow(
                        dest = dest,
                        kind = PlaceVectorIconView.IconKind.PIN,
                        isStarred = true,
                        isNight = isNight,
                        textPrimary = textPrimary,
                        textMuted = textMuted,
                        onRowClick = { selectDestinationDirect(dest) },
                        onStarClick = { onStarDestinationClicked(dest) }
                    )
                )
            }
            for (dest in commaRecents) {
                resultsList.addView(
                    createDestinationRow(
                        dest = dest,
                        kind = PlaceVectorIconView.IconKind.PIN,
                        isStarred = CommaPlaces.isFavorite(commaFavorites, dest),
                        isNight = isNight,
                        textPrimary = textPrimary,
                        textMuted = textMuted,
                        onRowClick = { selectDestinationDirect(dest) },
                        onStarClick = { onStarDestinationClicked(dest) }
                    )
                )
            }
        }

        resultsCard.visibility = View.VISIBLE
        quickChipsScroll.visibility = View.GONE
        refreshSearchChrome()
    }

    private fun createShortcutRow(
        kind: PlaceVectorIconView.IconKind,
        title: String,
        subtitle: String,
        isConfigured: Boolean,
        isNight: Boolean,
        textPrimary: Int,
        textMuted: Int,
        accentColor: Int,
        onRowClick: () -> Unit,
        onEditClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isClickable = true
            isFocusable = true

            val iconView = PlaceVectorIconView(context, kind, withCircle = true).apply {
                applyTheme(isNight)
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                    setMargins(0, 0, dp(12), 0)
                }
            }
            addView(iconView)

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f)

                val titleTv = TextView(context).apply {
                    text = title
                    textSize = 15f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(textPrimary)
                    setSingleLine(true)
                }
                addView(titleTv)

                val subTv = TextView(context).apply {
                    text = subtitle
                    textSize = 13f
                    setTextColor(if (isConfigured) textMuted else accentColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(1), 0, 0)
                }
                addView(subTv)
            }
            addView(textCol)

            if (isConfigured) {
                val editTv = TextView(context).apply {
                    text = "Edit"
                    textSize = 12f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(textMuted)
                    setPadding(dp(10), dp(6), dp(6), dp(6))
                    setOnClickListener { onEditClick() }
                }
                addView(editTv)
            }

            setOnClickListener { onRowClick() }
        }
    }

    private fun createSectionHeader(title: String, color: Int): TextView {
        return TextView(context).apply {
            text = title
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(color)
            setPadding(dp(16), dp(10), dp(16), dp(4))
        }
    }

    private fun createDestinationRow(
        dest: NavDestination,
        kind: PlaceVectorIconView.IconKind,
        isStarred: Boolean,
        isNight: Boolean,
        textPrimary: Int,
        textMuted: Int,
        onRowClick: () -> Unit,
        onStarClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(10), dp(10))
            isClickable = true
            isFocusable = true

            val iconView = PlaceVectorIconView(context, kind, withCircle = true).apply {
                applyTheme(isNight)
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                    setMargins(0, 0, dp(12), 0)
                }
            }
            addView(iconView)

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f)

                val titleTv = TextView(context).apply {
                    text = dest.name
                    textSize = 15f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(textPrimary)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                addView(titleTv)

                val distText = dest.distanceM?.let { distM ->
                    if (distM < 300) "${(distM * 3.28084).roundToInt()} ft"
                    else "%.1f mi".format(distM * Units.METERS_TO_MILES)
                }
                val cleanSub = dest.placeName.takeIf { it.isNotEmpty() && it != dest.name }
                val combinedSub = when {
                    distText != null && cleanSub != null -> "$distText · $cleanSub"
                    distText != null -> distText
                    cleanSub != null -> cleanSub
                    else -> ""
                }

                if (combinedSub.isNotEmpty()) {
                    val subTv = TextView(context).apply {
                        text = combinedSub
                        textSize = 13f
                        setTextColor(textMuted)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(1), 0, 0)
                    }
                    addView(subTv)
                }
            }
            addView(textCol)

            val starIcon = PlaceVectorIconView(
                context,
                if (isStarred) PlaceVectorIconView.IconKind.STAR_FILLED else PlaceVectorIconView.IconKind.STAR_OUTLINE,
                withCircle = false
            ).apply {
                applyTheme(isNight)
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                    setMargins(dp(4), 0, dp(2), 0)
                }
                setPadding(dp(6), dp(6), dp(6), dp(6))
                isClickable = true
                isFocusable = true
                setOnClickListener { onStarClick() }
            }
            addView(starIcon)

            setOnClickListener { onRowClick() }
        }
    }

    private fun selectDestinationDirect(dest: NavDestination) {
        NavStateManager.markDestinationSelected(dest)
        val feederTarget = NavStateManager.commaIp
        if (NavStateManager.usePhoneLocationToComma && !feederTarget.isNullOrBlank()) {
            PhoneGpsFeeder.start(feederTarget)
        }
        cancelPendingSearch()
        val exact = dest.name.ifEmpty { dest.placeName }
        isProgrammaticUpdate = true
        isUserTyping = false
        searchInput.setText(exact)
        clearBtn.visibility = View.VISIBLE
        searchInput.clearFocus()
        hideKeyboard()
        hideResults()
        resultsList.removeAllViews()
        isProgrammaticUpdate = false
        onDestinationSelected(dest)
    }

    /**
     * Shows/hides the search-in-flight spinner (Param, 2026-11-21).
     * While loading, the results card stays open even with no rows
     * yet, so the user sees that fresh results are still coming.
     */
    fun setSearchLoading(loading: Boolean) {
        searchLoading = loading
        if (!::searchLoadingRow.isInitialized) return
        searchLoadingRow.visibility = if (loading) View.VISIBLE else View.GONE
        if (loading && isUserTyping) {
            resultsCard.visibility = View.VISIBLE
            quickChipsScroll.visibility = View.GONE
        }
    }

    fun showResults(destinations: List<NavDestination>) {
        showResultsInternal(
            destinations,
            ThemeManager.isNightMode(context),
            HudTokens.modernEnabled()
        )
    }

    private fun showResultsInternal(
        destinations: List<NavDestination>,
        isNight: Boolean,
        modern: Boolean
    ) {
        // I-48: favorites/recents matching any word chunk of the
        // typed/voice query are offered with the network results —
        // and still offered when the whole-phrase network search
        // found nothing. Param, 2026-12-20: they no longer ride
        // ON TOP unconditionally (an exact typed address rendered
        // last, below favorites matching only "Ave"/"Phoenix");
        // SearchOrdering ranks exact first, favorites tie-break
        // inside their relevance tier.
        val queryText = if (::searchInput.isInitialized) {
            searchInput.text?.toString().orEmpty()
        } else {
            ""
        }
        val favoriteMatches = VoiceChunkSearch.matchFavorites(
            NavStateManager.commaFavorites + NavStateManager.commaRecents, queryText
        )
        val gps = NavStateManager.currentGps
        val merged = SearchOrdering.mergeFavorites(
            queryText, favoriteMatches, destinations,
            gps?.latitude, gps?.longitude
        )
        if (isUserTyping && merged != lastRenderedResults && merged.isNotEmpty()) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "search ranking: results=${merged.size} " +
                    "exact=${SearchOrdering.exactCount(queryText, merged)} " +
                    "topTier=" +
                    SearchOrdering.tier(queryText, merged.first())
            )
        }
        lastRenderedResults = merged
        if (!isUserTyping) {
            hideResults()
            resultsList.removeAllViews()
            return
        }
        if (merged.isEmpty()) {
            resultsList.removeAllViews()
            // A search still in flight keeps the card open with just
            // the spinner — an empty card here would read as "no
            // results" while the real answer is still coming.
            if (searchLoading) {
                resultsCard.visibility = View.VISIBLE
                quickChipsScroll.visibility = View.GONE
            } else {
                hideResults()
            }
            return
        }

        renderResultRows(merged, isNight, modern)
        resultsCard.visibility = View.VISIBLE
        quickChipsScroll.visibility = View.GONE
        refreshSearchChrome()
    }

    private fun renderResultRows(
        destinations: List<NavDestination>,
        isNight: Boolean,
        modern: Boolean
    ) {
        resultsList.removeAllViews()
        val textPrimary = HudTokens.textPrimarySoft(isNight, modern)
        val textMuted = HudTokens.textSecondary(isNight, modern)

        for (dest in destinations) {
            // Star state = saved on the comma (Addendum 158).
            val isStarred = CommaPlaces.isFavorite(NavStateManager.commaFavorites, dest)
            val row = createDestinationRow(
                dest = dest,
                kind = PlaceVectorIconView.IconKind.PIN,
                isStarred = isStarred,
                isNight = isNight,
                textPrimary = textPrimary,
                textMuted = textMuted,
                onRowClick = { selectDestinationDirect(dest) },
                onStarClick = { onStarDestinationClicked(dest) }
            )
            resultsList.addView(row)
        }
    }

    /** Feature 10: the offline-queue chip; null hides it. Tapping it (or its ✕) cancels via [onCancel]. */
    fun setQueuedDestination(dest: NavDestination?, outOfSync: Boolean, onCancel: () -> Unit) {
        if (!::queuedRow.isInitialized) return
        onQueuedCancel = onCancel
        if (dest == null) {
            queuedDestShown = null
            queuedRow.visibility = View.GONE
            return
        }
        val label = DestinationQueue.label(dest, outOfSync, NavStateManager.commaNetworks)
        if (queuedDestShown?.isSameAs(dest) == true && queuedShownSync == outOfSync &&
            queuedLabel.text.toString() == label && queuedRow.visibility == View.VISIBLE
        ) return
        queuedDestShown = dest
        queuedShownSync = outOfSync
        queuedLabel.text = label
        queuedRow.visibility = View.VISIBLE
    }

    fun refreshSuggestions(isNight: Boolean = ThemeManager.isNightMode(context)) {
        val modern = HudTokens.modernEnabled()
        if (::searchBarLayout.isInitialized && appliedModern != modern) {
            applyStyle(isNight, modern)
            return
        }
        refreshRenderedPanel(isNight, modern)
    }

    private fun refreshRenderedPanel(isNight: Boolean, modern: Boolean) {
        // Addendum 183 (agy F3): callable before attachTo() (e.g. the
        // onStart catch-up) — rebuildQuickChips already guards itself;
        // the panel reads below need their own guards.
        rebuildQuickChips(isNight, modern)
        if (!::searchInput.isInitialized || !::resultsCard.isInitialized) return
        val hasQueryText = !searchInput.text.isNullOrEmpty()
        if (!hasQueryText) {
            if (resultsCard.visibility == View.VISIBLE || searchInput.hasFocus()) {
                renderInitialSuggestions(isNight, modern)
            }
            // Addendum 183 (agy F3): while a search is in flight the
            // card shows "Searching…" — re-rendering the PREVIOUS
            // query's results under the spinner is stale; however, if
            // interim rows are already displayed we re-bind them so
            // theme/mode toggles never leave stale text colors.
        } else if (HudTokens.shouldRerenderActiveSearchResults(
                resultsVisible = resultsCard.visibility == View.VISIBLE,
                hasQueryText = hasQueryText,
                hasCachedResults = lastRenderedResults.isNotEmpty(),
                searchLoading = searchLoading,
                renderedRowCount = resultsList.childCount
            )
        ) {
            if (isUserTyping && !searchLoading) {
                showResultsInternal(lastRenderedResults, isNight, modern)
            } else if (resultsList.childCount > 0) {
                renderResultRows(lastRenderedResults, isNight, modern)
            }
        }
    }

    fun isShowingSuggestions(): Boolean {
        return ::resultsCard.isInitialized &&
            resultsCard.isShown
    }

    fun isTouchInside(rawX: Float, rawY: Float): Boolean {
        if (!isShowingSuggestions()) return false
        val outRect = Rect()
        val loc = IntArray(2)

        if (::searchBarLayout.isInitialized && searchBarLayout.visibility == View.VISIBLE) {
            searchBarLayout.getLocationOnScreen(loc)
            outRect.set(loc[0], loc[1], loc[0] + searchBarLayout.width, loc[1] + searchBarLayout.height)
            if (outRect.contains(rawX.toInt(), rawY.toInt())) return true
        }

        if (::resultsCard.isInitialized && resultsCard.visibility == View.VISIBLE) {
            resultsCard.getLocationOnScreen(loc)
            outRect.set(loc[0], loc[1], loc[0] + resultsCard.width, loc[1] + resultsCard.height)
            if (outRect.contains(rawX.toInt(), rawY.toInt())) return true
        }

        return false
    }

    /**
     * Closes the search UI (Param, 2026-12-03: with the suggestions
     * panel open and an empty query there was no visible way out —
     * the ✕ only appeared once text was typed, and closing meant
     * finding the system Back or a sliver of map to tap). While the
     * panel is open or the field is focused, the leading icon is a
     * back arrow and the ✕ stays visible; both close through here,
     * restoring the active destination's name in the bar exactly
     * like the tap-outside and system-back paths do.
     */
    fun closeSearch() {
        collapse(currentDest)
    }

    private fun refreshSearchChrome() {
        if (!::searchIconView.isInitialized || !::searchInput.isInitialized) return
        val searching = isShowingSuggestions() || searchInput.hasFocus()
        searchIconView.kind = if (searching) {
            PlaceVectorIconView.IconKind.BACK
        } else {
            PlaceVectorIconView.IconKind.SEARCH
        }
        if (::clearBtn.isInitialized) {
            val hasText = !searchInput.text.isNullOrEmpty()
            clearBtn.visibility =
                if (hasText || isShowingSuggestions()) View.VISIBLE else View.GONE
        }
    }

    fun collapse(activeDest: NavDestination? = null) {
        if (activeDest != null) currentDest = activeDest
        cancelPendingSearch()
        cancelPendingFocus()
        isUserTyping = false
        hideResults()
        hideKeyboard()
        if (::searchInput.isInitialized) {
            isProgrammaticUpdate = true
            if (activeDest != null) {
                val display = activeDest.name.ifEmpty { activeDest.placeName }
                searchInput.setText(display)
                clearBtn.visibility = View.VISIBLE
            } else {
                searchInput.setText("")
                clearBtn.visibility = View.GONE
            }
            isProgrammaticUpdate = false
            searchInput.clearFocus()
        }
        refreshSearchChrome()
        // Single dismissal point: close icon, tap-outside and
        // system Back all collapse through here.
        onSearchClosed?.invoke()
    }

    fun hideResults() {
        // Dismissing the results ends any search-in-flight display too.
        searchLoading = false
        if (::searchLoadingRow.isInitialized) searchLoadingRow.visibility = View.GONE
        resultsCard.visibility = View.GONE
        if (::quickChipsScroll.isInitialized) {
            quickChipsScroll.visibility = View.VISIBLE
        }
        refreshSearchChrome()
    }

    fun setDestination(dest: NavDestination?) {
        if (dest != null) {
            currentDest = dest
            cancelPendingSearch()
            val display = dest.name.ifEmpty { dest.placeName }
            isProgrammaticUpdate = true
            isUserTyping = false
            searchInput.setText(display)
            clearBtn.visibility = View.VISIBLE
            searchInput.clearFocus()
            hideResults()
            hideKeyboard()
            resultsList.removeAllViews()
            isProgrammaticUpdate = false
        }
    }

    fun setVisible(vis: Boolean) {
        if (!vis) cancelPendingFocus()
        if (vis) syncModernModeIfNeeded()
        val target = if (vis) View.VISIBLE else View.GONE
        if (rootContainer.visibility == target) return
        rootContainer.visibility = target
        onBoundsChanged?.invoke()
    }

    private var pendingFocusRunnable: Runnable? = null
    private fun cancelPendingFocus() {
        pendingFocusRunnable?.let {
            if (::searchInput.isInitialized) {
                searchInput.removeCallbacks(it)
            }
        }
        pendingFocusRunnable = null
    }
    private fun postFocusAndIme(after: () -> Unit) {
        cancelPendingFocus()
        val r = Runnable {
            pendingFocusRunnable = null
            if (!::searchInput.isInitialized ||
                !searchInput.isShown) return@Runnable
            if (!searchInput.requestFocus()) return@Runnable
            val imm = context.getSystemService(
                android.content.Context.INPUT_METHOD_SERVICE
            ) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(
                searchInput,
                android.view.inputmethod.InputMethodManager
                    .SHOW_IMPLICIT
            )
            after()
        }
        pendingFocusRunnable = r
        searchInput.post(r)
    }

    /** Search dismissed (close/collapse/back paths). */
    var onSearchClosed: (() -> Unit)? = null
    /** External share/VIEW query submitted. */
    var onExternalQuery: (() -> Unit)? = null

    /** Reveal + focus search (car-screen "Where to?" tap). */
    fun focusSearch() {
        setVisible(true)
        if (::searchInput.isInitialized) {
            // Post: container may flip GONE->VISIBLE this frame;
            // focusing synchronously can skip the IME. Guarded
            // + cancellable: mode switch/teardown cancels it.
            postFocusAndIme {
                if (searchInput.text.isNullOrEmpty()) {
                    showInitialSuggestions()
                }
            }
        }
    }

    fun isBarVisible(): Boolean =
        ::rootContainer.isInitialized &&
            rootContainer.visibility == View.VISIBLE

    /** Bottom edge (px, parent coords) of the whole search stack
     *  — search bar + queued row + chips + open results — so an
     *  overlay banner can sit below it instead of covering
     *  search (live bug 124). 0 when hidden/not laid out yet. */
    fun occupiedBottomPx(): Int =
        if (isBarVisible()) rootContainer.bottom else 0

    /**
     * Runs a query that arrived from outside the bar (Feature 11 share):
     * shows the bar, puts the text in the field as if typed, and runs the
     * normal search path.
     */
    fun submitExternalQuery(query: String) {
        val q = query.trim()
        if (q.isEmpty() || !::searchInput.isInitialized) return
        onExternalQuery?.invoke()
        setVisible(true)
        isProgrammaticUpdate = false
        isUserTyping = true
        searchInput.setText(q)
        searchInput.setSelection(q.length)
        clearBtn.visibility = View.VISIBLE
        // Same guarded post as focusSearch: container may
        // have flipped GONE->VISIBLE this frame (CAR screen).
        postFocusAndIme {
            if (q.length >= 2) scheduleSearch(q)
            else showInitialSuggestions()
        }
    }

    fun clearSearch() {
        currentDest = null
        cancelPendingSearch()
        isUserTyping = false
        searchInput.setText("")
        hideResults()
        hideKeyboard()
    }

    /**
     * True while the user has a search in progress — text in the
     * field that they typed and haven't submitted or cleared. A
     * route ending checks this before resetting the search state,
     * so an in-progress search for the next destination survives
     * the previous trip's end (Param, 2026-11-20).
     */
    fun isSearchInProgress(): Boolean =
        ::searchInput.isInitialized && isUserTyping &&
            !searchInput.text.isNullOrBlank()

    fun hideKeyboard() {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
    }

    private fun applyStyle(night: Boolean, modern: Boolean) {
        currentNight = night
        appliedModern = modern
        if (!::searchBarLayout.isInitialized) return
        val widthDp = (context.resources.displayMetrics.widthPixels / density).roundToInt()
        val sideM = dp(HudTokens.phoneSideMarginDp(widthDp, modern))
        rootContainer.setPadding(sideM, rootContainer.paddingTop, sideM, rootContainer.paddingBottom)

        val barBg = HudTokens.surfacePrimary(night, modern)
        val border = HudTokens.borderPrimary(night, modern)
        searchBarLayout.background = HudOverlay.makeCardBg(
            context, barBg, HudTokens.searchBarRadiusDp(modern), border, 1
        )
        updateLinearLayoutParams(
            searchBarLayout,
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(HudTokens.searchBarHeightDp(modern))
        )
        if (modern) {
            searchBarLayout.setPadding(dp(2), 0, dp(4), 0)
        } else {
            searchBarLayout.setPadding(dp(14), 0, dp(12), 0)
        }

        if (::searchIconWrapper.isInitialized) {
            val wrapPx = dp(if (modern) HudTokens.PHONE.minTouchTargetDp else 24)
            updateLinearLayoutParams(
                searchIconWrapper,
                wrapPx,
                wrapPx,
                rightMargin = if (modern) 0 else dp(10)
            )
            val iconPx = dp(if (modern) 20 else 24)
            updateFrameLayoutParams(searchIconView, iconPx, iconPx)
        }
        searchIconView.applyTheme(night)

        searchInput.setTextColor(HudTokens.textPrimarySoft(night, modern))
        searchInput.setHintTextColor(HudTokens.textMuted(night, modern))
        searchInput.textSize = if (modern) 15f else 16f
        searchInput.typeface = if (modern) typefaceMedium else typefaceNormal
        updateLinearLayoutParams(
            searchInput,
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            rightMargin = if (modern) dp(4) else 0
        )

        if (::clearBtn.isInitialized) {
            clearBtn.setTextColor(if (modern) HudTokens.TEXT_SECONDARY else HudOverlay.COLOR_TEXT_MUTED)
            if (modern) {
                val touchTargetPx = dp(HudTokens.PHONE.minTouchTargetDp)
                clearBtn.gravity = Gravity.CENTER
                clearBtn.setPadding(0, 0, 0, 0)
                updateLinearLayoutParams(clearBtn, touchTargetPx, touchTargetPx)
            } else {
                clearBtn.gravity = Gravity.TOP or Gravity.START
                clearBtn.setPadding(dp(10), dp(8), dp(8), dp(8))
                updateLinearLayoutParams(
                    clearBtn,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
        }

        if (::micBtnWrapper.isInitialized && ::micBtn.isInitialized) {
            val wrapPx = dp(if (modern) HudTokens.PHONE.minTouchTargetDp else 26)
            updateLinearLayoutParams(
                micBtnWrapper,
                wrapPx,
                wrapPx,
                leftMargin = if (modern) 0 else dp(2)
            )
            val micPx = dp(if (modern) 24 else 26)
            updateFrameLayoutParams(micBtn, micPx, micPx)
            micBtn.applyTheme(night)
        }

        if (::quickChipsScroll.isInitialized) {
            // Modern: 1dp + 7dp top touch padding inside each chip wrapper = 8dp visual gap.
            updateLinearLayoutParams(
                quickChipsScroll,
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                leftMargin = if (modern) 0 else dp(2),
                topMargin = dp(if (modern) 1 else 8),
                rightMargin = if (modern) 0 else dp(2)
            )
        }

        if (::searchLoadingText.isInitialized) {
            searchLoadingText.setTextColor(
                if (modern) HudTokens.TEXT_SECONDARY else HudOverlay.COLOR_TEXT_MUTED
            )
        }

        resultsCard.background = HudOverlay.makeCardBg(
            context, barBg, 20, border, 1
        )
        if (::queuedRow.isInitialized) {
            val queuedBg = if (modern) barBg else HudOverlay.COLOR_SURFACE_DARK
            queuedRow.background = HudOverlay.makeCardBg(
                context, queuedBg, 16, HudOverlay.COLOR_ACCENT_AMBER, 1
            )
        }
        if (::queuedLabel.isInitialized) {
            queuedLabel.setTextColor(
                if (modern) HudTokens.TEXT_PRIMARY else HudTokens.LEGACY_TEXT_PRIMARY_DARK_SOFT
            )
        }
        refreshRenderedPanel(night, modern)
    }

    fun applyTheme(night: Boolean) {
        applyStyle(night, HudTokens.modernEnabled())
    }

    private fun shortcutSubtitle(gps: GpsPosition?, dest: NavDestination): String? {
        if (gps == null || !dest.hasCoordinates) return null
        // I-34: one shared ETA/distance estimate (SearchRowText),
        // the same line the car search rows show.
        return SearchRowText.etaDistanceText(
            GuidanceMath.haversineM(
                gps.latitude, gps.longitude, dest.latitude, dest.longitude
            )
        )
    }


    private companion object {
        const val SEARCH_DEBOUNCE_MS = 350L
    }
}

/**
 * Crisp Google Material 3 vector icons drawn on Canvas for search rows & chips.
 */
class PlaceVectorIconView(
    context: Context,
    kind: IconKind,
    private val withCircle: Boolean
) : View(context) {

    enum class IconKind {
        SEARCH, BACK, HOME, WORK, RECENT, PIN, STAR_FILLED, STAR_OUTLINE, MIC
    }

    /** The icon drawn; reassigning re-themes and redraws (the search bar swaps SEARCH ↔ BACK). */
    var kind: IconKind = kind
        set(value) {
            field = value
            applyTheme(isNight)
        }

    private var isNight: Boolean = true
    private var lastModern: Boolean? = null
    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF28292A.toInt()
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xFF9AA0A6.toInt()
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF9AA0A6.toInt()
    }
    private val path = Path()
    private val rectScratch = RectF()

    private fun syncColors(modern: Boolean) {
        lastModern = modern
        circlePaint.color = if (modern) 0x26FFFFFF else HudTokens.legacyChipSurface(isNight)
        val baseCol = when (kind) {
            IconKind.HOME, IconKind.WORK -> HudTokens.accentBlue(isNight, modern)
            IconKind.STAR_FILLED -> 0xFFFBBC04.toInt()
            else -> HudTokens.textSecondary(isNight, modern)
        }
        strokePaint.color = baseCol
        fillPaint.color = baseCol
    }

    fun applyTheme(night: Boolean) {
        isNight = night
        syncColors(HudTokens.modernEnabled())
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val modern = HudTokens.modernEnabled()
        if (lastModern != modern) syncColors(modern)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy)
        if (withCircle) {
            canvas.drawCircle(cx, cy, r, circlePaint)
        }
        val s = if (withCircle) r * 0.45f else r * 0.72f

        when (kind) {
            IconKind.SEARCH -> {
                val cr = s * 0.68f
                canvas.drawCircle(cx - s * 0.15f, cy - s * 0.15f, cr, strokePaint)
                canvas.drawLine(
                    cx + cr * 0.5f,
                    cy + cr * 0.5f,
                    cx + s * 0.75f,
                    cy + s * 0.75f,
                    strokePaint
                )
            }
            IconKind.BACK -> {
                // Left arrow: shaft plus a two-stroke chevron head.
                canvas.drawLine(cx - s * 0.8f, cy, cx + s * 0.8f, cy, strokePaint)
                canvas.drawLine(cx - s * 0.8f, cy, cx - s * 0.22f, cy - s * 0.58f, strokePaint)
                canvas.drawLine(cx - s * 0.8f, cy, cx - s * 0.22f, cy + s * 0.58f, strokePaint)
            }
            IconKind.HOME -> {
                path.reset()
                path.moveTo(cx - s, cy - s * 0.1f)
                path.lineTo(cx, cy - s * 0.9f)
                path.lineTo(cx + s, cy - s * 0.1f)
                canvas.drawPath(path, strokePaint)
                rectScratch.set(cx - s * 0.68f, cy - s * 0.15f, cx + s * 0.68f, cy + s * 0.85f)
                canvas.drawRect(rectScratch, strokePaint)
            }
            IconKind.WORK -> {
                rectScratch.set(cx - s * 0.85f, cy - s * 0.45f, cx + s * 0.85f, cy + s * 0.80f)
                canvas.drawRoundRect(rectScratch, s * 0.2f, s * 0.2f, strokePaint)
                rectScratch.set(cx - s * 0.35f, cy - s * 0.85f, cx + s * 0.35f, cy - s * 0.45f)
                canvas.drawRect(rectScratch, strokePaint)
            }
            IconKind.RECENT -> {
                canvas.drawCircle(cx, cy, s * 0.85f, strokePaint)
                canvas.drawLine(cx, cy, cx, cy - s * 0.48f, strokePaint)
                canvas.drawLine(cx, cy, cx + s * 0.38f, cy + s * 0.22f, strokePaint)
            }
            IconKind.PIN -> {
                val headR = s * 0.62f
                val headY = cy - s * 0.22f
                canvas.drawCircle(cx, headY, headR, strokePaint)
                path.reset()
                path.moveTo(cx - headR * 0.75f, headY + headR * 0.5f)
                path.lineTo(cx, cy + s * 0.95f)
                path.lineTo(cx + headR * 0.75f, headY + headR * 0.5f)
                canvas.drawPath(path, strokePaint)
            }
            IconKind.MIC -> {
                // Capsule body, cradle arc, stem and base — a microphone.
                rectScratch.set(cx - s * 0.34f, cy - s * 0.78f, cx + s * 0.34f, cy + s * 0.12f)
                canvas.drawRoundRect(rectScratch, s * 0.34f, s * 0.34f, strokePaint)
                rectScratch.set(cx - s * 0.58f, cy - s * 0.42f, cx + s * 0.58f, cy + s * 0.42f)
                canvas.drawArc(rectScratch, 0f, 180f, false, strokePaint)
                canvas.drawLine(cx, cy + s * 0.42f, cx, cy + s * 0.78f, strokePaint)
                canvas.drawLine(cx - s * 0.38f, cy + s * 0.78f, cx + s * 0.38f, cy + s * 0.78f, strokePaint)
            }
            IconKind.STAR_FILLED, IconKind.STAR_OUTLINE -> {
                path.reset()
                val outerR = s * 0.9f
                val innerR = s * 0.38f
                for (i in 0 until 10) {
                    val rad = if (i % 2 == 0) outerR else innerR
                    val ang = Math.toRadians(-90.0 + i * 36.0)
                    val px = cx + (rad * cos(ang)).toFloat()
                    val py = cy + (rad * sin(ang)).toFloat()
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
                if (kind == IconKind.STAR_FILLED) {
                    canvas.drawPath(path, fillPaint)
                } else {
                    canvas.drawPath(path, strokePaint)
                }
            }
        }
    }
}
