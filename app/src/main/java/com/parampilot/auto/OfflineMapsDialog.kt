package com.parampilot.auto

import android.app.Activity
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Offline speed-limit maps (Galaxy-parity day 8, gap #29).
 *
 * The portal's "Speed Limit Maps" panel (galaxy/web/js/
 * map-operations.js) as a native sheet: the map service's
 * setup state and disk headroom, the live download operation
 * with progress, the downloadable-region catalog with search,
 * and Review → Start download / Cancel, all against
 * GET /api/maps/setup|catalog|operation and
 * POST /api/maps/start|cancel (see [OfflineMaps]).
 *
 * Like the portal, the operation is re-polled every 2.5 s
 * while the sheet is open so progress moves without a manual
 * refresh, and the poll dies with the sheet. A start is
 * gated exactly like the portal's: the region must be
 * available and listed, the operation must be startable, and
 * the selection (generation + owner session) must still be
 * the one the review was opened against — a changed
 * selection refuses with the portal's words instead of
 * starting a download for a region the user did not review.
 * Failures surface the comma's own error text, with the
 * portal's 409 wordings for refused actions.
 *
 * The payloads are small JSON, so — unlike Sentry photos —
 * this loads over any transport, Bluetooth included. The
 * server itself enforces the parked rule for downloads.
 */
object OfflineMapsDialog {

    private const val POLL_MS = 2500L

    fun show(activity: Activity, client: CommaClient?) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()

        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        val sg = SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1"))

        val (dialog, body, pal) = M3Sheet.create(
            activity,
            "Speed Limit Maps",
            "Offline speed-limit and curve data. Download another " +
                "region to add coverage. Previously downloaded " +
                "regions stay available."
        )
        val status = TextView(activity).apply {
            text = "Loading offline maps…"
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textSecondary)
        }
        body.addView(status)
        val searchBox = EditText(activity).apply {
            hint = "Search regions"
            setHintTextColor(pal.textSecondary)
            setTextColor(pal.textPrimary)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 14f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = HudOverlay.makeCardBg(activity, pal.inputBg, 14, pal.border, 1)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            visibility = View.GONE
        }
        body.addView(searchBox)
        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listBox)

        // The sheet's live state. The poller re-reads the
        // operation; load() re-reads all three reads.
        var setup: OfflineMaps.Setup? = null
        var catalog: OfflineMaps.Catalog? = null
        var operation: OfflineMaps.Operation? = null
        var error: String? = null
        var busy = false
        var query = ""

        fun render() {
            listBox.removeAllViews()
            val currentSetup = setup
            if (currentSetup == null) {
                status.text = error ?: "Map setup is unavailable"
            } else {
                status.text = currentSetup.statusLines().first()
                for (line in currentSetup.statusLines().drop(1)) {
                    listBox.addView(detailText(activity, pal, line))
                }
            }
            error?.let { message ->
                listBox.addView(detailText(activity, pal, message))
            }
            val currentOperation = operation
            if (currentOperation != null) {
                listBox.addView(sectionHeader(activity, pal, "Operation"))
                for (line in currentOperation.detailLines()) {
                    listBox.addView(rowText(activity, pal, line))
                }
                currentOperation.selectedSnapshot?.let { snapshot ->
                    listBox.addView(
                        rowText(activity, pal, "Offline map database")
                    )
                    listBox.addView(
                        detailText(activity, pal, snapshot.detailLine())
                    )
                    listBox.addView(
                        detailText(
                            activity, pal,
                            "Package: " +
                                snapshot.generation.take(12)
                        )
                    )
                    listBox.addView(
                        detailText(
                            activity, pal,
                            "Map extent: " +
                                OfflineMaps.formatBounds(snapshot.bounds)
                        )
                    )
                }
                currentOperation.savedNote()?.let { note ->
                    listBox.addView(detailText(activity, pal, note))
                }
                currentOperation.errorCode?.let { code ->
                    listBox.addView(
                        detailText(
                            activity, pal,
                            OfflineMaps.errorLabel(code) + "."
                        )
                    )
                }
                if (currentOperation.canCancel()) {
                    val cancelBtn = M3Sheet.tonalButton(
                        activity, pal, "Cancel operation"
                    ) {
                        cancelOperation(activity, sg, currentOperation) { code, json ->
                            val fresh = OfflineMaps.parseOperation(json)
                            if (code in 200..299 && fresh != null) {
                                operation = fresh
                                error = null
                            } else {
                                error = describeActionError(code, json)
                            }
                            busy = false
                            render()
                        }
                        busy = true
                        render()
                    }
                    cancelBtn.layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, dp(8), 0, 0) }
                    listBox.addView(cancelBtn)
                }
            } else if (error == null) {
                listBox.addView(detailText(activity, pal, "Loading map operation…"))
            }

            val currentCatalog = catalog
            if (currentCatalog != null) {
                val shown = currentCatalog.regions.filter { it.matchesQuery(query) }
                searchBox.visibility = View.VISIBLE
                listBox.addView(sectionHeader(activity, pal, "Regions"))
                listBox.addView(
                    detailText(
                        activity, pal,
                        currentCatalog.summaryLine(shown.size)
                    )
                )
                renderRegions(
                    activity, pal, listBox, shown,
                    operation, busy
                ) { region ->
                    reviewRegion(
                        activity, sg, region, currentCatalog,
                        operation,
                        setBusy = { busy = it; render() }
                    ) { freshOperation, actionError ->
                        if (freshOperation != null) operation = freshOperation
                        if (actionError != null) error = actionError
                        busy = false
                        render()
                    }
                }
            } else if (setup?.packageReady == true && error == null) {
                listBox.addView(detailText(activity, pal, "Loading map catalog…"))
            }
        }

        // The operation poller lives after render() because
        // Kotlin local functions must be declared before use.
        val handler = Handler(Looper.getMainLooper())
        val poller = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                if (busy) {
                    handler.postDelayed(this, POLL_MS)
                    return
                }
                Thread {
                    val (code, json) = sg.fetchMapOperation()
                    val fresh = OfflineMaps.parseOperation(json)
                    activity.runOnUiThread {
                        if (!dialog.isShowing) return@runOnUiThread
                        if (code in 200..299 && fresh != null) {
                            operation = fresh
                            if (error?.startsWith("Couldn't load") == true) {
                                error = null
                            }
                            render()
                        } else if (code !in 200..299) {
                            error = describeReadError(code, json)
                            render()
                        }
                        handler.postDelayed(this, POLL_MS)
                    }
                }.start()
            }
        }

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString() ?: ""
                render()
            }
        })

        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Refresh") {
                    status.text = "Loading offline maps…"
                    listBox.removeAllViews()
                    error = null
                    load(activity, sg, dialog) { s, c, o, e ->
                        setup = s
                        catalog = c
                        operation = o
                        error = e
                        render()
                    }
                },
                M3Sheet.primaryButton(activity, pal, "Done") { dialog.dismiss() }
            )
        )
        DialogRegistry.show(dialog)
        dialog.setOnDismissListener { handler.removeCallbacks(poller) }

        load(activity, sg, dialog) { s, c, o, e ->
            setup = s
            catalog = c
            operation = o
            error = e
            render()
            handler.postDelayed(poller, POLL_MS)
        }
    }

    private fun renderRegions(
        activity: Activity,
        pal: M3Sheet.Palette,
        listBox: LinearLayout,
        regions: List<OfflineMaps.Region>,
        operation: OfflineMaps.Operation?,
        busy: Boolean,
        onReview: (OfflineMaps.Region) -> Unit
    ) {
        val den = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * den).roundToInt()
        val canadian = regions.filter { it.isCanadian() }
        val russian = regions.filter { it.isRussian() }
        val others = regions.filter { !it.isCanadian() && !it.isRussian() }
        val running = operation?.isRunning() == true

        fun regionRow(region: OfflineMaps.Region) {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(6), 0, dp(6))
            }
            val textBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            textBox.addView(TextView(activity).apply {
                text = region.displayName()
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(pal.textPrimary)
            })
            textBox.addView(TextView(activity).apply {
                text = region.detailLine()
                textSize = 13f
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setTextColor(pal.textSecondary)
            })
            region.unavailableLine()?.let { line ->
                textBox.addView(TextView(activity).apply {
                    text = line
                    textSize = 13f
                    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    setTextColor(pal.textSecondary)
                })
            }
            card.addView(textBox)
            val reviewBtn = TextView(activity).apply {
                text = "Review…"
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(
                    if (running || busy || !region.available || operation == null) {
                        pal.textSecondary
                    } else {
                        pal.accentBlue
                    }
                )
                setPadding(dp(12), dp(4), dp(4), dp(4))
                setOnClickListener {
                    if (!running && !busy && region.available && operation != null) {
                        onReview(region)
                    }
                }
            }
            card.addView(reviewBtn)
            listBox.addView(card)
        }

        for (region in others) regionRow(region)
        if (canadian.isNotEmpty()) {
            listBox.addView(
                sectionHeader(activity, pal, "Canada — Provinces and territories")
            )
            for (region in canadian) regionRow(region)
        }
        if (russian.isNotEmpty()) {
            listBox.addView(
                sectionHeader(activity, pal, "Russia: Districts and Moscow")
            )
            for (region in russian) regionRow(region)
        }
        if (regions.isEmpty()) {
            listBox.addView(
                detailText(activity, pal, "No regions match this search.")
            )
        }
    }

    private fun reviewRegion(
        activity: Activity,
        sg: SgGalaxyClient,
        region: OfflineMaps.Region,
        catalog: OfflineMaps.Catalog,
        operation: OfflineMaps.Operation?,
        setBusy: (Boolean) -> Unit,
        onDone: (OfflineMaps.Operation?, String?) -> Unit
    ) {
        if (operation == null) return
        val (dialog, body, pal) = M3Sheet.create(activity, "Add Offline Coverage?")
        val msg = TextView(activity).apply {
            text = OfflineMaps.reviewText(region, catalog)
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(pal.textPrimary)
        }
        body.addView(msg)
        body.addView(
            M3Sheet.buttonRow(
                activity,
                M3Sheet.tonalButton(activity, pal, "Cancel") { dialog.dismiss() },
                M3Sheet.primaryButton(activity, pal, "Start download") {
                    dialog.dismiss()
                    setBusy(true)
                    Thread {
                        // Re-read the operation so the start is
                        // checked against the live selection, not
                        // the one the review was opened against.
                        val (code, json) = sg.fetchMapOperation()
                        val fresh = OfflineMaps.parseOperation(json)
                        val actionError: String? = when {
                            code !in 200..299 ->
                                describeReadError(code, json)
                            fresh == null ->
                                "Map operation status is unavailable. " +
                                    "Refresh status."
                            !OfflineMaps.selectionMatches(
                                fresh,
                                operation.selectedGeneration,
                                operation.ownerSession
                            ) -> "Map selection changed. Review this " +
                                "region again."
                            !OfflineMaps.canStartRegion(fresh, catalog, region) ->
                                "Map operation changed. Refresh status " +
                                    "and review again."
                            else -> null
                        }
                        if (actionError != null) {
                            activity.runOnUiThread { onDone(fresh, actionError) }
                            return@Thread
                        }
                        val (postCode, postJson) = sg.postMapStart(
                            OfflineMaps.startPayload(
                                region.token,
                                catalog.maxTransferBytes,
                                catalog.maxNewDiskBytes,
                                fresh!!.selectedGeneration
                            )
                        )
                        val started = OfflineMaps.parseOperation(postJson)
                        activity.runOnUiThread {
                            when {
                                postCode in 200..299 && started != null ->
                                    onDone(started, null)
                                else -> onDone(
                                    started,
                                    describeActionError(postCode, postJson)
                                )
                            }
                        }
                    }.start()
                }
            )
        )
        DialogRegistry.show(dialog)
    }

    private fun cancelOperation(
        activity: Activity,
        sg: SgGalaxyClient,
        operation: OfflineMaps.Operation,
        onDone: (Int, JSONObject?) -> Unit
    ) {
        val operationId = operation.operationId ?: return
        Thread {
            val (code, json) = sg.postMapCancel(
                OfflineMaps.cancelPayload(operationId)
            )
            activity.runOnUiThread { onDone(code, json) }
        }.start()
    }

    private fun load(
        activity: Activity,
        sg: SgGalaxyClient,
        dialog: android.app.Dialog,
        onLoaded: (
            OfflineMaps.Setup?,
            OfflineMaps.Catalog?,
            OfflineMaps.Operation?,
            String?
        ) -> Unit
    ) {
        Thread {
            val (setupCode, setupJson) = sg.fetchMapSetup()
            val setup = OfflineMaps.parseSetup(setupJson)
            val (catalogCode, catalogJson) = sg.fetchMapCatalog()
            val catalog = OfflineMaps.parseCatalog(catalogJson)
            val (opCode, opJson) = sg.fetchMapOperation()
            val operation = OfflineMaps.parseOperation(opJson)
            val error: String? = when {
                setupCode !in 200..299 ->
                    describeReadError(setupCode, setupJson)
                setup == null -> "Map setup status is unavailable."
                catalogCode !in 200..299 ->
                    describeReadError(catalogCode, catalogJson)
                catalog == null -> "Map catalog is unavailable."
                opCode !in 200..299 ->
                    describeReadError(opCode, opJson)
                operation == null ->
                    "Map operation status is unavailable."
                else -> null
            }
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                onLoaded(setup, catalog, operation, error)
            }
        }.start()
    }

    private fun describeReadError(code: Int, json: JSONObject?): String {
        val serverError = json?.optString("error", "")?.ifEmpty { null }
        val serverCode = json?.optString("code", "")?.ifEmpty { null }
        return when {
            serverCode == "package_unavailable" ->
                "Offline map package is unavailable on this device."
            serverCode == "owner_unavailable" || serverCode == "unavailable" ->
                "Offline maps are starting up. Reconnecting automatically…"
            !serverError.isNullOrBlank() -> serverError
            code == 401 -> "Sign in to Galaxy first"
            code == 503 -> "Offline maps are unavailable. Try again shortly."
            code == SgGalaxyClient.CODE_AMBIGUOUS -> "Outcome unknown"
            code == -1 -> "Couldn't reach the comma"
            else -> "HTTP $code"
        }
    }

    private fun describeActionError(code: Int, json: JSONObject?): String {
        val serverCode = json?.optString("code", "")?.ifEmpty { null }
        OfflineMaps.actionError(serverCode)?.let { return it }
        val serverError = json?.optString("error", "")?.ifEmpty { null }
        return when {
            serverCode == "package_unavailable" ->
                "Offline map package is unavailable on this device."
            serverCode == "owner_unavailable" || serverCode == "unavailable" ->
                "Offline maps are starting up. Reconnecting automatically…"
            !serverError.isNullOrBlank() -> serverError
            code == 401 -> "Sign in to Galaxy first"
            code == SgGalaxyClient.CODE_AMBIGUOUS ->
                "Outcome unknown — the change may have run; " +
                    "reopen the list to check"
            code == -1 -> "Couldn't reach the comma"
            else -> "HTTP $code"
        }
    }

    private fun sectionHeader(
        activity: Activity,
        pal: M3Sheet.Palette,
        text: String
    ): TextView {
        val den = activity.resources.displayMetrics.density
        return TextView(activity).apply {
            this.text = text
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(pal.accentBlue)
            setPadding(0, (14 * den).roundToInt(), 0, (2 * den).roundToInt())
        }
    }

    private fun rowText(
        activity: Activity,
        pal: M3Sheet.Palette,
        text: String
    ): TextView = TextView(activity).apply {
        this.text = text
        textSize = 14f
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        setTextColor(pal.textPrimary)
        val den = activity.resources.displayMetrics.density
        setPadding(0, (3 * den).roundToInt(), 0, (3 * den).roundToInt())
    }

    private fun detailText(
        activity: Activity,
        pal: M3Sheet.Palette,
        text: String
    ): TextView = TextView(activity).apply {
        this.text = text
        textSize = 13f
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        setTextColor(pal.textSecondary)
        val den = activity.resources.displayMetrics.density
        setPadding(0, (2 * den).roundToInt(), 0, (2 * den).roundToInt())
    }
}
