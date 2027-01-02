package com.parampilot.auto

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Google Material 3 Settings & Configuration Sheets.
 *
 * Replaces legacy Android AlertDialogs with adaptive Light/Dark Material 3
 * bottom-sheet style cards, grouped sections, inline segmented theme controls,
 * custom Canvas vector icons, and clean single-line typography.
 */
class SettingsDialogs(private val activity: Activity) {

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).roundToInt()

    /** No comma: connection-mode UI/labels hide (Param,
     *  2026-12-30); software-type row stays as the way back. */
    private fun isNoComma(client: CommaClient?): Boolean =
        PhoneOnlyNav.isNoComma(
            Onboarding.savedBranch(activity),
            client?.getConnectionMode()
                ?: CommaClient.savedConnectionMode(activity)
        )

    /**
     * Async workers reopen sheets via runOnUiThread; if the user
     * backed out meanwhile, showDialogSafely(dialog) on a finishing/destroyed
     * activity throws BadTokenException. Every sheet in this class
     * shows through here.
     */
    private fun showDialogSafely(dialog: Dialog) {
        if (activity.isFinishing || activity.isDestroyed) return
        // VI-1: no interactive dialog windows while driving.
        DialogRegistry.show(dialog)
    }

    private val modelLaboratoryLoading = AtomicBoolean(false)

    /** One alert preview at a time, across both settings editors. */
    private val soundPreviewBusy = AtomicBoolean(false)

    /**
     * Sounds page Test alert (POST /api/sounds/preview): plays
     * [key] on the comma at its saved volume. Parked + row
     * available only, mirroring the web row's locked state;
     * status goes to the caller's status line, never a toast
     * stack. [parked] is the page's own parked flag.
     */
    private fun testAlertSound(
        sgClient: SgGalaxyClient,
        row: GalaxySettings.Row,
        parked: Boolean,
        status: (String) -> Unit
    ) {
        val key = row.previewSound ?: return
        if (!parked) {
            status("Shift into Park to test alert sounds")
            return
        }
        if (!row.available) {
            status(row.reason.ifEmpty { "That alert sound is unavailable" })
            return
        }
        if (!soundPreviewBusy.compareAndSet(false, true)) {
            status("Playing on your comma…")
            return
        }
        status("Playing ${row.label} on your comma at saved volume…")
        Thread {
            val res = try {
                ModelManagerRepository(sgClient)
                    .previewSound(key, null)
            } finally {
                soundPreviewBusy.set(false)
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) {
                    return@runOnUiThread
                }
                res.onSuccess {
                    status("Played ${row.label} on your comma")
                }.onFailure { e ->
                    status(e.message ?: "The alert could not be played")
                }
            }
        }.start()
    }
    companion object {
        private const val ACTION_MOVE_UP = 0x5041
        private const val ACTION_MOVE_DOWN = 0x5042
        fun dismissActive() = DialogRegistry.dismissAll()
    }
    private fun TextView.dpText(sizeDp: Float) = setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp)

    private data class M3Palette(
        val isNight: Boolean,
        val sheetBg: Int,
        val cardBg: Int,
        val inputBg: Int,
        val border: Int,
        val divider: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val accentBlue: Int,
        val accentBlueTonalBg: Int,
        val accentGreen: Int,
        val accentGreenTonalBg: Int,
        val accentAmber: Int,
        val accentAmberTonalBg: Int
    )

    private fun palette(): M3Palette {
        val night = ThemeManager.isNightMode(activity)
        return if (night) {
            M3Palette(
                isNight = true,
                sheetBg = 0xFF131314.toInt(),
                cardBg = 0xFF1E1F20.toInt(),
                inputBg = 0xFF28292A.toInt(),
                border = 0xFF3C4043.toInt(),
                divider = 0xFF2D2E30.toInt(),
                textPrimary = 0xFFE3E3E3.toInt(),
                textSecondary = 0xFF9AA0A6.toInt(),
                accentBlue = 0xFFA8C7FA.toInt(),
                accentBlueTonalBg = 0xFF172B4D.toInt(),
                accentGreen = 0xFF81C995.toInt(),
                accentGreenTonalBg = 0xFF0D3B22.toInt(),
                accentAmber = 0xFFFDD663.toInt(),
                accentAmberTonalBg = 0xFF4D3800.toInt()
            )
        } else {
            M3Palette(
                isNight = false,
                sheetBg = 0xFFF2F4F8.toInt(),
                cardBg = 0xFFFFFFFF.toInt(),
                inputBg = 0xFFF1F3F4.toInt(),
                border = 0xFFDADCE0.toInt(),
                divider = 0xFFECEDEF.toInt(),
                textPrimary = 0xFF1F1F1F.toInt(),
                textSecondary = 0xFF5F6368.toInt(),
                accentBlue = 0xFF1A73E8.toInt(),
                accentBlueTonalBg = 0xFFE8F0FE.toInt(),
                accentGreen = 0xFF188038.toInt(),
                accentGreenTonalBg = 0xFFE6F4EA.toInt(),
                accentAmber = 0xFFB06000.toInt(),
                accentAmberTonalBg = 0xFFFEF7E0.toInt()
            )
        }
    }

    /**
     * Creates a Google Material 3 bottom-anchored modal dialog card with a drag handle,
     * header title, and circular close button.
     */
    private fun createM3Dialog(
        title: String,
        subtitle: String? = null,
        maxHeightRatio: Float = 0.86f
    ): Triple<Dialog, LinearLayout, M3Palette> {
        val pal = palette()
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val outerWrapper = FrameLayout(activity).apply {
            setPadding(dp(8), dp(20), dp(8), dp(10))
        }

        val sheetCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = HudOverlay.makeCardBg(activity, pal.sheetBg, 28, pal.border, 1)
            elevation = 16f * density
            setPadding(dp(16), dp(10), dp(16), dp(16))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }
        }

        // Top drag handle pill
        val handle = View(activity).apply {
            background = HudOverlay.makeCardBg(activity, pal.border, 3)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(2), 0, dp(10))
            }
        }
        sheetCard.addView(handle)

        // Header Row: Title (+ optional subtitle) on left, Close circle button on right
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(2), dp(10))
        }

        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleTv = TextView(activity).apply {
            text = title
            dpText(20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.textPrimary)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(titleTv)

        if (!subtitle.isNullOrEmpty()) {
            val subTv = TextView(activity).apply {
                text = subtitle
                dpText(13f)
                setTextColor(pal.textSecondary)
                // Addendum 133: wrap instead of cutting to one line —
                // sheet subtitles carry real explanations.
                setSingleLine(false)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            }
            titleCol.addView(subTv)
        }
        headerRow.addView(titleCol)

        val closeBtn = CloseCircleButtonView(activity).apply {
            applyTheme(pal.isNight)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(closeBtn)
        sheetCard.addView(headerRow)

        val contentBody = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        val scrollView = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val ratioCap = (activity.resources.displayMetrics.heightPixels * maxHeightRatio).toInt()
                // Honour a tighter parent offer (space left after handle,
                // header and paddings): overriding it with the ratio cap
                // alone made tall sheets overflow the dialog window, so
                // their last rows sat in the clipped zone and could never
                // be scrolled into view (Param, 2026-11-03).
                val offered = if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                    MeasureSpec.getSize(heightMeasureSpec)
                } else {
                    -1
                }
                val cappedSpec = MeasureSpec.makeMeasureSpec(
                    sheetScrollCap(ratioCap, offered), MeasureSpec.AT_MOST
                )
                super.onMeasure(widthMeasureSpec, cappedSpec)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(contentBody)
        }

        sheetCard.addView(scrollView)
        outerWrapper.addView(sheetCard)
        dialog.setContentView(outerWrapper)

        // Edge-to-edge (targetSdk 35+): this bottom-anchored sheet would
        // otherwise rest under the system navigation bar, and its last row
        // could never be scrolled into view (Param, 2026-11-03: "Can't see
        // last item in settings"). Lift the wrapper's bottom padding past
        // the nav-bar inset; the authored 10dp stays the floor. Same rule
        // as the HUD's bottom row (liftedBottomMargin in InsetsMath.kt).
        val baseBottomPad = dp(10)
        outerWrapper.setOnApplyWindowInsetsListener { v, insets ->
            val navBottom = if (android.os.Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
            } else {
                @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            }
            v.setPadding(
                v.paddingLeft, v.paddingTop, v.paddingRight,
                liftedBottomMargin(baseBottomPad, navBottom)
            )
            insets
        }

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            decorView.setPadding(0, 0, 0, 0)
            // I-78: cap sheet width on tablets/foldables instead
            // of stretching full width.
            val maxSheetPx = (640 * activity.resources.displayMetrics.density).toInt()
            setLayout(
                minOf(activity.resources.displayMetrics.widthPixels, maxSheetPx),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            attributes = attributes?.apply {
                dimAmount = 0.45f
            }
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }

        return Triple(dialog, contentBody, pal)
    }

    /** I-77: theme ripple for pressed/focused feedback. */
    private fun rippleForeground(): android.graphics.drawable.Drawable? {
        val out = android.util.TypedValue()
        return if (activity.theme.resolveAttribute(
                android.R.attr.selectableItemBackgroundBorderless, out, true
            )
        ) activity.getDrawable(out.resourceId) else null
    }

    private fun createSectionHeader(title: String, pal: M3Palette): TextView {
        return TextView(activity).apply {
            text = title
            dpText(11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(pal.accentBlue)
            letterSpacing = 0.05f
            setPadding(dp(8), dp(11), dp(8), dp(5))
        }
    }

    /**
     * A Galaxy settings section heading (tracker #15): the
     * portal's card header. A collapsed heading is a toggle —
     * 48dp target, ripple, chevron, TalkBack expanded/collapsed
     * state — and its rows stay hidden until opened; a plain
     * heading is a static section label. Tagged with its heading
     * key so focus can return here after the toggle re-render.
     */
    private fun createHeadingHeader(
        row: GalaxySettings.Row,
        open: Boolean,
        pal: M3Palette,
        tagKey: Any,
        onToggle: () -> Unit
    ): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(14), dp(8), dp(5))
        tag = tagKey
        androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
        androidx.core.view.ViewCompat.setScreenReaderFocusable(this, true)
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(TextView(activity).apply {
                text = row.label
                dpText(12.5f)
                typeface = Typeface.create(
                    "sans-serif-medium", Typeface.BOLD
                )
                setTextColor(pal.accentBlue)
                letterSpacing = 0.05f
            })
            if (row.reason.isNotEmpty()) {
                addView(TextView(activity).apply {
                    text = row.reason
                    dpText(12f)
                    setTextColor(pal.textSecondary)
                })
            }
        })
        if (row.collapsed) {
            minimumHeight = dp(48)
            foreground = rippleForeground()
            addView(TextView(activity).apply {
                text = if (open) "▾" else "▸"
                dpText(16f)
                setTextColor(pal.textSecondary)
                importantForAccessibility =
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            isClickable = true
            isFocusable = true
            contentDescription = headingDescription(row)
            androidx.core.view.ViewCompat.setStateDescription(
                this, if (open) "Expanded" else "Collapsed"
            )
            androidx.core.view.ViewCompat.replaceAccessibilityAction(
                this,
                if (open) {
                    androidx.core.view.accessibility
                        .AccessibilityNodeInfoCompat
                        .AccessibilityActionCompat.ACTION_COLLAPSE
                } else {
                    androidx.core.view.accessibility
                        .AccessibilityNodeInfoCompat
                        .AccessibilityActionCompat.ACTION_EXPAND
                },
                null
            ) { _, _ -> onToggle(); true }
            setOnClickListener { onToggle() }
        } else {
            contentDescription = headingDescription(row)
        }
    }

    /** What TalkBack speaks for a heading: label plus its reason. */
    private fun headingDescription(row: GalaxySettings.Row): String =
        if (row.reason.isEmpty()) row.label
        else "${row.label}, ${row.reason}"

    /** One heading header wired into [content] (both editors). */
    private fun addHeadingHeader(
        content: LinearLayout,
        pageId: String,
        row: GalaxySettings.Row,
        openHeadings: Set<String>,
        openByPage: MutableMap<String, MutableSet<String>>,
        pal: M3Palette,
        onRerender: () -> Unit
    ) {
        val key = GalaxySettings.headingKey(row)
        val tagKey = pageId to key
        content.addView(
            createHeadingHeader(
                row,
                GalaxySettings.headingOpen(row, openHeadings),
                pal,
                tagKey
            ) {
                toggleHeading(
                    openByPage.getOrPut(pageId) { HashSet() },
                    pageId, key
                )
                onRerender()
                refocusHeading(content, tagKey)
            }
        )
    }

    /** Toggle [key] in [openSet] and journal the new state. */
    private fun toggleHeading(
        openSet: MutableSet<String>,
        pageId: String,
        key: String
    ) {
        val opened = openSet.add(key)
        if (!opened) openSet.remove(key)
        ConnectionJournal.record(
            ConnectionJournal.CAT_APP,
            "settings heading $pageId/$key " +
                if (opened) "expanded" else "collapsed"
        )
    }

    /**
     * After a heading toggle re-renders the dialog, put focus
     * back on the rebuilt header so TalkBack and scroll position
     * stay where the user tapped (review 2026-12-15).
     */
    private fun refocusHeading(root: View, tagKey: Any) {
        val header = root.findViewWithTag<View>(tagKey) ?: return
        // Post-layout, and accessibility focus (what TalkBack
        // tracks), not input focus — requestFocus is a no-op in
        // touch mode.
        header.post {
            header.performAccessibilityAction(
                android.view.accessibility.AccessibilityNodeInfo
                    .ACTION_ACCESSIBILITY_FOCUS,
                null
            )
        }
    }

    /**
     * Settings-menu category header (Addendum 121): the category's
     * icon in its category tint beside the name. The three menu
     * categories — Connectivity (blue), Maps & Navigation (green),
     * Comma Settings (amber) — each carry one colour, used on the
     * header and on every row's icon tile in the group, so a
     * setting's family is visible at a glance. Colour is always a
     * second cue beside the label, never the only signal.
     */
    private fun createCategoryHeader(
        title: String,
        iconKind: SettingsIconView.Kind,
        iconTint: Int,
        iconTileBg: Int,
        pal: M3Palette
    ): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(13), dp(8), dp(6))
            addView(SettingsIconView(activity, iconKind, iconTint, iconTileBg).apply {
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply {
                    setMargins(0, 0, dp(9), 0)
                }
            })
            addView(TextView(activity).apply {
                text = title
                dpText(13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.textPrimary)
                letterSpacing = 0.04f
            })
        }
    }

    private fun createGroupCard(pal: M3Palette): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = HudOverlay.makeCardBg(activity, pal.cardBg, 18, pal.border, 1)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, dp(2))
            }
        }
    }

    private fun createDivider(pal: M3Palette): View {
        return View(activity).apply {
            setBackgroundColor(pal.divider)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                setMargins(dp(54), 0, dp(14), 0)
            }
        }
    }

    private fun createSettingsRow(
        iconKind: SettingsIconView.Kind,
        title: String,
        subtitle: String,
        badgeText: String? = null,
        badgeActive: Boolean = false,
        iconTint: Int? = null,
        iconTileBg: Int? = null,
        trailingActionText: String? = null,
        onTrailingAction: (() -> Unit)? = null,
        enabled: Boolean = true,
        pal: M3Palette,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(11), dp(12), dp(11))
            // Disabled rows (e.g. model actions during a download)
            // dim and take no taps — row or trailing pill.
            alpha = if (enabled) 1f else 0.45f
            isEnabled = enabled
            isClickable = enabled
            isFocusable = enabled
            // I-77: pressed/focused ripple feedback.
            foreground = rippleForeground()
            if (enabled) setOnClickListener { onClick() }

            val iconView = SettingsIconView(
                activity, iconKind,
                iconTint ?: pal.accentBlue, iconTileBg ?: pal.accentBlueTonalBg
            ).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                    setMargins(0, 0, dp(12), 0)
                }
            }
            addView(iconView)

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val titleTv = TextView(activity).apply {
                text = title
                dpText(15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(pal.textPrimary)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(titleTv)

            val subTv = TextView(activity).apply {
                text = subtitle
                dpText(12.5f)
                setTextColor(pal.textSecondary)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(1), 0, 0)
            }
            textCol.addView(subTv)
            addView(textCol)

            if (!badgeText.isNullOrEmpty()) {
                val pillBg = if (badgeActive) pal.accentGreenTonalBg else pal.inputBg
                val pillFg = if (badgeActive) pal.accentGreen else pal.textSecondary
                val badgeTv = TextView(activity).apply {
                    text = badgeText
                    dpText(11.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(pillFg)
                    background = HudOverlay.makeCardBg(activity, pillBg, 11)
                    setPadding(dp(9), dp(3), dp(9), dp(3))
                    layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                        setMargins(dp(6), 0, dp(4), 0)
                    }
                }
                addView(badgeTv)
            }

            // Addendum 137: an optional trailing action pill (e.g. a
            // model's Delete button). It carries its own click
            // listener, so tapping it never fires the row's action;
            // when present it replaces the chevron.
            if (!trailingActionText.isNullOrEmpty() && onTrailingAction != null) {
                val actionTv = TextView(activity).apply {
                    text = trailingActionText
                    dpText(12f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setTextColor(if (pal.isNight) 0xFFF2B8B5.toInt() else 0xFFB3261E.toInt())
                    background = HudOverlay.makeCardBg(activity, pal.inputBg, 11)
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    isEnabled = enabled
                    isClickable = enabled
                    isFocusable = enabled
                    if (enabled) setOnClickListener { onTrailingAction() }
                    layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                        setMargins(dp(6), 0, dp(2), 0)
                    }
                }
                addView(actionTv)
            } else {
                val chevron = TextView(activity).apply {
                    text = "›"
                    dpText(19f)
                    setTextColor(pal.textSecondary)
                    setPadding(dp(4), 0, dp(2), 0)
                }
                addView(chevron)
            }
        }
    }

    /** The subtitle TextView inside a [createSettingsRow] row (title column, second child). */
    private fun rowSubtitle(row: LinearLayout): TextView? =
        (row.getChildAt(1) as? LinearLayout)?.getChildAt(1) as? TextView

    /**
     * Menu row with a trailing M3-styled switch (PHONE DATA section).
     * The switch itself is non-clickable: the whole row is the tap target and
     * flips the switch, so the checked-change listener fires exactly once per
     * tap (no double-fire from switch + row both handling the touch).
     */
    private fun createSwitchRow(
        iconKind: SettingsIconView.Kind,
        title: String,
        subtitle: String,
        initialChecked: Boolean,
        pal: M3Palette,
        subtitleMaxLines: Int = 1,
        onChange: (Boolean) -> Unit
    ): LinearLayout {
        val toggle = Switch(activity).apply {
            isChecked = initialChecked
            isClickable = false
            isFocusable = false
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(pal.accentBlue, pal.divider)
            )
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.WHITE, pal.textSecondary)
            )
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(11), dp(12), dp(11))
            isClickable = true
            isFocusable = true
            setOnClickListener { toggle.isChecked = !toggle.isChecked }

            val iconView = SettingsIconView(activity, iconKind, pal.accentBlue, pal.accentBlueTonalBg).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                    setMargins(0, 0, dp(12), 0)
                }
            }
            addView(iconView)

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleTv = TextView(activity).apply {
                text = title
                dpText(15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(pal.textPrimary)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(titleTv)
            val subTv = TextView(activity).apply {
                text = subtitle
                dpText(12.5f)
                setTextColor(pal.textSecondary)
                if (subtitleMaxLines > 1) {
                    setSingleLine(false)
                    maxLines = subtitleMaxLines
                } else {
                    setSingleLine(true)
                }
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(1), 0, 0)
            }
            textCol.addView(subTv)
            addView(textCol)

            addView(toggle)
        }
    }

    // --- Lazy permissions (Param, 2026-11-02) ------------------------------
    // A system permission is requested ONLY when the user turns on (or taps
    // into) the feature that needs it, and always after an in-app
    // explanation of why. With every Phone Data toggle off (the default)
    // no permission is requested at all.

    private fun hasLocationPermission(): Boolean =
        activity.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED ||
            activity.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /** The switch inside a [createSwitchRow] row (icon, text column, switch). */
    private fun rowSwitch(row: LinearLayout?): Switch? = row?.getChildAt(2) as? Switch

    /**
     * Gate for a Phone Data toggle that needs Location: [apply] runs at
     * once when the permission is already granted. Otherwise the switch is
     * put back off, an explanation of why is shown, and the setting applies
     * only if the user grants the permission in the system prompt that
     * follows the explanation.
     */
    private fun gateLocationToggle(row: LinearLayout?, featureTitle: String, why: String, apply: () -> Unit) {
        if (hasLocationPermission()) {
            apply()
            return
        }
        rowSwitch(row)?.isChecked = false
        showSheetConfirm(
            title = "Location permission needed",
            message = "$featureTitle needs this phone's location.\n\nWhy: $why\n\nParamAuto asks for a permission only when you turn on a feature that needs it. With Phone Data off, no permission is required and the comma is the only data source.",
            negativeLabel = "Not now",
            positiveLabel = "Continue",
            onNegative = {
                Toast.makeText(activity, "$featureTitle stayed off - no permission requested", Toast.LENGTH_SHORT).show()
            },
            onPositive = {
                PermissionFlow.onLocationGranted = {
                    // Re-flip the switch; its listener now finds the
                    // permission granted and applies the setting.
                    rowSwitch(row)?.isChecked = true
                }
                PermissionFlow.onLocationDenied = {
                    Toast.makeText(activity, "Location not granted - $featureTitle stayed off", Toast.LENGTH_LONG).show()
                }
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(
                        android.Manifest.permission.ACCESS_FINE_LOCATION,
                        android.Manifest.permission.ACCESS_COARSE_LOCATION
                    ),
                    PermissionFlow.REQUEST_LOCATION
                )
            }
        )
    }

    /**
     * Same pattern for Bluetooth: explain why first, then request;
     * [onGranted] runs immediately when the permission is already held,
     * otherwise only after the user grants it in the system prompt.
     */
    private fun ensureBluetoothPermission(why: String, onGranted: () -> Unit) {
        val missing = BleBridgeClient.missingPermissions(activity)
        if (missing.isEmpty()) {
            onGranted()
            return
        }
        showSheetConfirm(
            title = "Bluetooth permission needed",
            message = "Why: $why\n\nParamAuto asks for a permission only when you use a feature that needs it.",
            negativeLabel = "Not now",
            positiveLabel = "Continue",
            onPositive = {
                PermissionFlow.onBluetoothGranted = onGranted
                PermissionFlow.onBluetoothDenied = {
                    Toast.makeText(activity, "Bluetooth not granted - Bluetooth stays unavailable", Toast.LENGTH_LONG).show()
                }
                ActivityCompat.requestPermissions(activity, missing.toTypedArray(), PermissionFlow.REQUEST_BLUETOOTH)
            }
        )
    }

    private fun createPrimaryButton(label: String, pal: M3Palette, onClick: () -> Unit): TextView {
        val btnBg = if (pal.isNight) 0xFF8AB4F8.toInt() else 0xFF1A73E8.toInt()
        val btnFg = if (pal.isNight) 0xFF062E6F.toInt() else Color.WHITE
        return TextView(activity).apply {
            text = label
            dpText(14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(btnFg)
            gravity = Gravity.CENTER
            background = HudOverlay.makeCardBg(activity, btnBg, 22)
            setPadding(dp(20), dp(11), dp(20), dp(11))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private fun createTonalButton(
        label: String,
        pal: M3Palette,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): TextView {
        return TextView(activity).apply {
            text = label
            dpText(14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(pal.textPrimary)
            gravity = Gravity.CENTER
            background = HudOverlay.makeCardBg(activity, pal.inputBg, 22, pal.border, 1)
            foreground = rippleForeground()
            setPadding(dp(16), dp(11), dp(16), dp(11))
            alpha = if (enabled) 1f else 0.45f
            isEnabled = enabled
            isClickable = enabled
            isFocusable = enabled
            if (enabled) setOnClickListener { onClick() }
        }
    }

    private fun createDangerButton(label: String, pal: M3Palette, onClick: () -> Unit): TextView {
        val btnBg = if (pal.isNight) 0xFFF2B8B5.toInt() else 0xFFB3261E.toInt()
        val btnFg = if (pal.isNight) 0xFF601410.toInt() else Color.WHITE
        return TextView(activity).apply {
            text = label
            dpText(14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(btnFg)
            gravity = Gravity.CENTER
            background = HudOverlay.makeCardBg(activity, btnBg, 22)
            setPadding(dp(20), dp(11), dp(20), dp(11))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    /**
     * Addendum 133: an M3-sheet confirmation, replacing the legacy
     * AlertDialog confirms. Follows the Material 3 dialog spec
     * (m3.material.io/components/dialogs/specs): supporting text is
     * body-medium (14sp) in the secondary color, actions are
     * end-aligned with 8dp between them and 24dp above them.
     * Either button dismisses the sheet first, then runs its action —
     * the same order the AlertDialog buttons had.
     */
    private fun showSheetConfirm(
        title: String,
        message: String?,
        positiveLabel: String,
        negativeLabel: String = "Cancel",
        danger: Boolean = false,
        content: View? = null,
        onNegative: (() -> Unit)? = null,
        onDismissWithoutChoice: (() -> Unit)? = null,
        onPositive: () -> Unit
    ) {
        val (dialog, body, pal) = createM3Dialog(title)
        var choiceMade = false
        if (onDismissWithoutChoice != null) {
            dialog.setOnDismissListener {
                if (!choiceMade) onDismissWithoutChoice()
            }
        }
        if (!message.isNullOrEmpty()) {
            body.addView(TextView(activity).apply {
                text = message
                dpText(14f)
                setTextColor(pal.textSecondary)
                setPadding(dp(4), 0, dp(4), 0)
            })
        }
        if (content != null) body.addView(content)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(24), 0, 0) }
        }
        row.addView(createTonalButton(negativeLabel, pal) {
            choiceMade = true
            dialog.dismiss()
            onNegative?.invoke()
        })
        val posBtn = if (danger) {
            createDangerButton(positiveLabel, pal) {
                choiceMade = true
                dialog.dismiss()
                onPositive()
            }
        } else {
            createPrimaryButton(positiveLabel, pal) {
                choiceMade = true
                dialog.dismiss()
                onPositive()
            }
        }
        posBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(dp(8), 0, 0, 0) }
        row.addView(posBtn)
        body.addView(row)
        showDialogSafely(dialog)
        if (!dialog.isShowing && !choiceMade) {
            // Suppressed (lockout/finishing): dismiss listener
            // will never fire, run the cleanup now.
            onDismissWithoutChoice?.invoke()
        }
    }

    /**
     * Addendum 133: an M3-sheet single-choice picker, replacing the
     * legacy setSingleChoiceItems dialogs. The current option is
     * marked with a check in the accent color; tapping a different
     * option picks it, tapping the current one just closes.
     */
    private fun showSheetListPicker(
        title: String,
        options: List<String>,
        current: String,
        label: (String) -> String = { it },
        onPick: (String) -> Unit
    ) {
        val (dialog, body, pal) = createM3Dialog(title)
        for (option in options) {
            val isCurrent = option == current
            val row = TextView(activity).apply {
                text = if (isCurrent) "✓  ${label(option)}" else "     ${label(option)}"
                dpText(15f)
                typeface = Typeface.create(
                    if (isCurrent) "sans-serif-medium" else "sans-serif",
                    Typeface.NORMAL
                )
                setTextColor(if (isCurrent) pal.accentBlue else pal.textPrimary)
                setPadding(dp(4), dp(13), dp(4), dp(13))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    if (!isCurrent) onPick(option)
                }
            }
            body.addView(row)
        }
        showDialogSafely(dialog)
    }

    private fun createInputBox(initialText: String, hintText: String, pal: M3Palette, isPassword: Boolean = false): EditText {
        return EditText(activity).apply {
            setText(initialText)
            if (initialText.isNotEmpty()) setSelection(initialText.length)
            hint = hintText
            setHintTextColor(pal.textSecondary)
            setTextColor(pal.textPrimary)
            dpText(14f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = HudOverlay.makeCardBg(activity, pal.inputBg, 14, pal.border, 1)
            if (isPassword) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                transformationMethod = PasswordTransformationMethod.getInstance()
            } else {
                setSingleLine(true)
            }
        }
    }

    fun showSettingsMenu(
        client: CommaClient?,
        onCenterVehicle: () -> Unit,
        onOpenExternalMap: () -> Unit,
        onStatusRefresh: () -> Unit,
        onPowerRefresh: (PowerState?) -> Unit,
        onThemeChanged: () -> Unit,
        onToggleSimulation: () -> Unit
    ) {
        val (dialog, body, pal) = createM3Dialog("Settings")
        val noComma = isNoComma(client)

        // 1. Sleek single-row inline Material 3 Segmented Theme Bar (Appearance: Light | Dark | Auto)
        val themeCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = HudOverlay.makeCardBg(activity, pal.cardBg, 18, pal.border, 1)
            setPadding(dp(14), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, dp(2))
            }
        }
        val themeHeader = TextView(activity).apply {
            text = "Appearance"
            dpText(14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(pal.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        themeCard.addView(themeHeader)

        val segRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = HudOverlay.makeCardBg(activity, pal.inputBg, 14, pal.border, 1)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(dp(198), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val currentTheme = ThemeManager.getTheme(activity)
        val themeOptions = listOf(
            ThemeManager.AppTheme.LIGHT to "Light",
            ThemeManager.AppTheme.DARK to "Dark",
            ThemeManager.AppTheme.SYSTEM to "Auto"
        )
        // Theme chips carry a small preview swatch (Addendum 121):
        // appearance is the one visual setting, so it shows the
        // result — light, dark, or half-and-half for Auto — instead
        // of only naming it.
        fun themeSwatch(theme: ThemeManager.AppTheme): View {
            return object : View(activity) {
                override fun onDraw(canvas: Canvas) {
                    val w = width.toFloat()
                    val h = height.toFloat()
                    val radius = 4f * dp(1)
                    val light = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL; color = 0xFFF8F9FA.toInt()
                    }
                    val dark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL; color = 0xFF202124.toInt()
                    }
                    val lineLight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL; color = 0xFFBDC1C6.toInt()
                    }
                    val lineDark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL; color = 0xFF5F6368.toInt()
                    }
                    val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = 1f * dp(1)
                        color = 0xFF9AA0A6.toInt()
                    }
                    val bounds = RectF(1f, 1f, w - 1f, h - 1f)
                    when (theme) {
                        ThemeManager.AppTheme.LIGHT ->
                            canvas.drawRoundRect(bounds, radius, radius, light)
                        ThemeManager.AppTheme.DARK ->
                            canvas.drawRoundRect(bounds, radius, radius, dark)
                        ThemeManager.AppTheme.SYSTEM -> {
                            canvas.drawRoundRect(bounds, radius, radius, light)
                            canvas.save()
                            canvas.clipRect(w / 2f, 0f, w, h)
                            canvas.drawRoundRect(bounds, radius, radius, dark)
                            canvas.restore()
                        }
                    }
                    // Two "text" lines in the swatch's own contrast.
                    val linePaint =
                        if (theme == ThemeManager.AppTheme.DARK) lineDark else lineLight
                    val lineH = 2f * dp(1)
                    canvas.drawRoundRect(
                        RectF(w * 0.16f, h * 0.3f, w * 0.68f, h * 0.3f + lineH),
                        lineH / 2, lineH / 2, linePaint
                    )
                    canvas.drawRoundRect(
                        RectF(w * 0.16f, h * 0.58f, w * 0.48f, h * 0.58f + lineH),
                        lineH / 2, lineH / 2, linePaint
                    )
                    canvas.drawRoundRect(bounds, radius, radius, borderPaint)
                }
            }
        }

        for ((themeOpt, label) in themeOptions) {
            val isSel = currentTheme == themeOpt
            val chipBg = if (isSel) pal.cardBg else Color.TRANSPARENT
            val chipFg = if (isSel) pal.accentBlue else pal.textSecondary
            val chip = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = if (isSel) HudOverlay.makeCardBg(activity, chipBg, 11, pal.border, 1) else null
                setPadding(0, dp(6), 0, dp(6))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (currentTheme != themeOpt) {
                        ThemeManager.setTheme(activity, themeOpt)
                        onThemeChanged()
                        dialog.dismiss()
                        showSettingsMenu(
                            client, onCenterVehicle, onOpenExternalMap, onStatusRefresh,
                            onPowerRefresh, onThemeChanged, onToggleSimulation
                        )
                    }
                }
                addView(themeSwatch(themeOpt).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(30), dp(18)).apply {
                        setMargins(0, 0, 0, dp(4))
                    }
                })
                addView(TextView(activity).apply {
                    text = label
                    dpText(13f)
                    typeface = Typeface.create("sans-serif-medium", if (isSel) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(chipFg)
                    gravity = Gravity.CENTER
                })
            }
            segRow.addView(chip)
        }
        themeCard.addView(segRow)
        body.addView(themeCard)

        // Settings overview (redesign, Addendum 175): search with
        // user-language aliases, a stable frequently-used block, and
        // group rows that open per-group subscreens — two levels max.
        // The evidence (see the settings-ux research): a long flat
        // scroll is the problem, not the number of settings; people
        // also rarely guess the developer's word for a setting, so
        // search matches aliases, not just titles.
        val searchResultsCard = createGroupCard(pal).apply { visibility = View.GONE }
        fun renderSearch(query: String) {
            searchResultsCard.removeAllViews()
            // Standalone: comma-specific settings are hidden
            // (search included) until a comma is connected.
            val hits = SettingsSearchIndex.search(query).filter {
                PhoneOnlyNav.settingVisible(
                    it.id, NavStateManager.isConnected, noComma)
            }
            if (query.isBlank()) {
                searchResultsCard.visibility = View.GONE
                return
            }
            searchResultsCard.visibility = View.VISIBLE
            if (hits.isEmpty()) {
                searchResultsCard.addView(TextView(activity).apply {
                    text = "No setting matches \u201C$query\u201D — try another word, e.g. offline, wifi, update"
                    dpText(13f)
                    setTextColor(pal.textSecondary)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                })
                return
            }
            hits.forEachIndexed { index, entry ->
                if (index > 0) searchResultsCard.addView(createDivider(pal))
                searchResultsCard.addView(
                    createSettingsRow(
                        iconKind = when (entry.group) {
                            "Comma" -> SettingsIconView.Kind.HUB
                            "Maps" -> SettingsIconView.Kind.MAP
                            else -> SettingsIconView.Kind.TUNE
                        },
                        title = entry.title,
                        subtitle = entry.group,
                        pal = pal
                    ) {
                        dialog.dismiss()
                        openSettingsEntry(entry.id, client, onStatusRefresh, onThemeChanged, onToggleSimulation)
                    }
                )
            }
        }
        val searchInput = createInputBox("", "Search settings", pal)
        searchInput.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, dp(8), 0, dp(2)) }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { renderSearch(s?.toString().orEmpty()) }
        })
        body.addView(searchInput)
        body.addView(searchResultsCard)

        // Frequently used — stable copies (never reordered, never
        // adaptive): the four entries Param reaches for most.
        body.addView(
            createCategoryHeader(
                "FREQUENTLY USED", SettingsIconView.Kind.SPARK,
                pal.accentBlue, pal.accentBlueTonalBg, pal
            )
        )
        val frequentCard = createGroupCard(pal)
        if (!noComma) {
            frequentCard.addView(
                createSettingsRow(
                    iconKind = SettingsIconView.Kind.HUB,
                    title = "Connection mode",
                    subtitle = "Connections in priority order — drag to rearrange",
                    pal = pal
                ) {
                    dialog.dismiss()
                    openSettingsEntry("connection_mode", client, onStatusRefresh, onThemeChanged, onToggleSimulation)
                }
            )
            frequentCard.addView(createDivider(pal))
        }
        frequentCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.PHONE,
                title = "Phone data",
                subtitle = "Phone-sourced fallbacks for maps & navigation",
                pal = pal
            ) {
                dialog.dismiss()
                openSettingsEntry("phone_data", client, onStatusRefresh, onThemeChanged, onToggleSimulation)
            }
        )
        frequentCard.addView(createDivider(pal))
        frequentCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.MAP,
                title = "Map providers",
                subtitle = "Google · Mapbox · OSM — priority & related settings",
                pal = pal
            ) {
                dialog.dismiss()
                openSettingsEntry("providers", client, onStatusRefresh, onThemeChanged, onToggleSimulation)
            }
        )
        if (PhoneOnlyNav.commaSettingsVisible(NavStateManager.isConnected, noComma)) {
        frequentCard.addView(createDivider(pal))
        frequentCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.UPDATE,
                title = "Comma Software",
                subtitle = "Version, updates & reboot",
                pal = pal
            ) {
                dialog.dismiss()
                openSettingsEntry("software", client, onStatusRefresh, onThemeChanged, onToggleSimulation)
            }
        )
        }
        body.addView(frequentCard)

        // Groups — each row opens a subscreen with the same title
        // and that group's full row list (the builders below).
        body.addView(
            createCategoryHeader(
                "ALL SETTINGS", SettingsIconView.Kind.TUNE,
                pal.accentBlue, pal.accentBlueTonalBg, pal
            )
        )
        // Two main settings only (Paramesh, 2026-12-31): Maps
        // and Comma. Connection lives under Comma.
        val groupsCard = createGroupCard(pal)
        groupsCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.MAP,
                title = "Maps",
                subtitle = "Map providers \u00b7 priority \u00b7 phone data \u00b7 speed limit",
                pal = pal
            ) {
                dialog.dismiss()
                showSettingsGroupDialog("Maps") { gBody, gHost, gPal ->
                    buildMapsSection(gBody, gHost, gPal, client, onStatusRefresh, onThemeChanged, onToggleSimulation)
                }
            }
        )
        groupsCard.addView(createDivider(pal))
        groupsCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.HUB,
                title = "Comma",
                subtitle = if (noComma)
                    "Comma software type \u2014 No comma"
                else
                    "Connection \u00b7 settings \u00b7 driving \u00b7 software \u00b7 health & more",
                pal = pal
            ) {
                dialog.dismiss()
                showSettingsGroupDialog("Comma") { gBody, gHost, gPal ->
                    // Connection first, under Comma; comma device
                    // settings follow when a comma is connected.
                    buildConnectivitySection(
                        gBody, gHost, gPal, client, onStatusRefresh)
                    if (PhoneOnlyNav.commaSettingsVisible(
                            NavStateManager.isConnected, noComma)) {
                        buildCommaSection(
                            gBody, gHost, gPal, client,
                            onStatusRefresh)
                    }
                }
            }
        )
        body.addView(groupsCard)

        showDialogSafely(dialog)
    }

    /**
     * Opens one settings entry by its SettingsSearchIndex id — the
     * same dialogs the group rows open (Addendum 175). Used by
     * search results and the frequently-used copies.
     */
    private fun openSettingsEntry(
        id: String,
        client: CommaClient?,
        onStatusRefresh: () -> Unit,
        onThemeChanged: () -> Unit,
        onToggleSimulation: () -> Unit
    ) {
        val noComma = isNoComma(client)
        if (!PhoneOnlyNav.settingVisible(
                id, NavStateManager.isConnected, noComma)) {
            Toast.makeText(
                activity,
                if (noComma)
                    "No comma — change comma software type first"
                else "Connect a comma to open its settings",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        when (id) {
            "software_type" -> showSoftwareTypeDialog(client, onStatusRefresh)
            "connection_mode" -> showConnectionModeDialog(client, onUpdated = onStatusRefresh)
            "wifi_networks" -> showNetworksDialog(client, onStatusRefresh)
            "bluetooth_devices" -> BluetoothDevicesDialog.show(activity, client)
            "map_keys" -> showMapKeysDialog(client, onStatusRefresh)
            "providers" -> showProvidersDialog(client, onUpdated = onStatusRefresh, onThemeChanged = onThemeChanged)
            "phone_data" -> showPhoneDataDialog(client, onThemeChanged, onToggleSimulation)
            "speed_limit" -> showSlcOffsetDialog(client)
            "offline_maps" -> showMapboxTokenDialog(client, onStatusRefresh)
            "map_notifications" -> showMapNotificationsDialog()
            "voice_guidance" -> {
                val soundMode = VoiceGuidancePrefs.cycle(
                    activity, VoiceGuidancePrefs.Source.SETTINGS)
                Toast.makeText(
                    activity,
                    "Sound: ${soundMode.label}",
                    Toast.LENGTH_SHORT
                ).show()
                onStatusRefresh()
            }
            "usage" -> showUsageCountersDialog()
            "simulation" -> onToggleSimulation()
            "comma_settings" -> showCommaSettingsListDialog(client, onStatusRefresh)
            "personality" -> showPersonalityProfileDialog(client)
            "models_audio" -> showModelLaboratoryDialog(client)
            "spotify_music_pipe" -> SpotifyMusicPipeDialog.show(activity, client)
            "software" -> showSoftwareUpdateDialog(client)
            "health" -> HealthDialog.show(activity, client)
            "recordings" -> RecordingsDialog.show(activity, client)
            "cameras" -> showCamerasDialog(client)
            "sentry" -> SentryEventsDialog.show(activity, client)
            "crash_reports" -> CrashReportsDialog.show(activity, client)
            "drive_history" -> DriveHistoryDialog.show(activity, client)
            "live_charts" -> LiveChartsDialog.show(activity, client)
            "backup" -> SettingsBackupDialog.show(activity, client)
            "speed_limit_maps" -> OfflineMapsDialog.show(activity, client)
            "starpilot_lab" -> StarPilotLabDialog.show(activity, client)
            "recommended_settings" -> RecommendedSettingsDialog.show(activity, client)
        }
    }

    /** A settings subscreen: title matches the group row that opened it. */
    private fun showSettingsGroupDialog(
        title: String,
        build: (LinearLayout, Dialog, M3Palette) -> Unit
    ) {
        val (dialog, body, pal) = createM3Dialog(title)
        build(body, dialog, pal)
        showDialogSafely(dialog)
    }


    private fun buildConnectivitySection(
        body: LinearLayout, host: Dialog, pal: M3Palette,
        client: CommaClient?, onStatusRefresh: () -> Unit
    ) {
        // 2. CONNECTION & VEHICLE LINK
        body.addView(
            createCategoryHeader(
                "CONNECTION", SettingsIconView.Kind.HUB,
                pal.accentBlue, pal.accentBlueTonalBg, pal
            )
        )
        val connCard = createGroupCard(pal)
        // No comma: only software type remains —
        // connection mode / Comma Connect rows hide.
        val noComma = isNoComma(client)

        // Priority order of enabled connections (drag order).
        val modeText = if (noComma) "" else {
            val enabled = ParallelTransportPolicy.byPriority(
                NavStateManager.parallelTransportOrder,
                NavStateManager.parallelTransports.filter {
                    it in ParallelTransportPolicy.available(
                        Onboarding.savedBranch(activity))
                }
            )
            enabled.take(3).joinToString(" \u2192 ") { it.label } +
                if (enabled.size > 3) " \u2026" else ""
        }.ifEmpty { "All off" }
        val isConnected = NavStateManager.isConnected
        val voltStr = NavStateManager.latestPower?.voltageV
            ?.takeIf { it > 1.0 }?.let { "${"%.1f".format(it)}V" }
        // The comma's IP rides the row subtitle too (Param,
        // 2026-11-27): the address in use, or the learned local
        // address while Bluetooth or Cloud serves (Addendum 157).
        val rowIp = if (noComma) null else ConnectionIpDisplay.rowIp(
            transport = NavStateManager.activeTransport,
            activeIp = client?.commaIp,
            learnedIp = client?.getLearnedLocalIp()
                ?: client?.getLastScannedIp()
                ?: client?.getUserLocalIp()
                ?: client?.getSavedIp()
        )

        val connMode = client?.getConnectionMode() ?: CommaClient.MODE_AUTO
        val hasAuthError = !GalaxyCloudSession.hasPassword() || GalaxyCloudSession.authFailed
        val badgeLabel = if (noComma) "" else when {
            connMode == CommaClient.MODE_CLOUD && hasAuthError -> "Config Error"
            connMode == CommaClient.MODE_COMMA_CONNECT ->
                if (AthenaNavStore.create(activity).isConfigured()) "Stock" else "Not set up"
            isConnected -> "Online"
            else -> "Offline"
        }

        // FIRST Connectivity setting (Param, 2026-12-25):
        // comma software type, before connectivity mode.
        // Modes below rebuild from this selection.
        connCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.HUB,
                title = "Comma software type",
                subtitle = Onboarding.softwareLabel(activity) +
                    if (noComma)
                        " — phone-only, no comma connection"
                    else " — connectivity options for this software",
                badgeText = Onboarding.softwareLabel(activity),
                badgeActive = Onboarding.savedBranch(activity) != null,
                pal = pal
            ) {
                host.dismiss()
                showSoftwareTypeDialog(client, onStatusRefresh)
            }
        )
        if (!noComma) {
            connCard.addView(createDivider(pal))
            connCard.addView(
                createSettingsRow(
                    iconKind = SettingsIconView.Kind.HUB,
                    title = "Connection mode",
                    subtitle = listOfNotNull(
                        modeText,
                        rowIp?.takeIf { it != modeText },
                        voltStr
                    ).joinToString(" · "),
                    badgeText = badgeLabel,
                    badgeActive = isConnected,
                    pal = pal
                ) {
                    host.dismiss()
                    showConnectionModeDialog(client, onUpdated = onStatusRefresh)
                }
            )
        }
        if (PhoneOnlyNav.commaSettingsVisible(
                NavStateManager.isConnected, noComma)) {
        connCard.addView(createDivider(pal))

        // Wi-Fi manager (Param, 2026-11-19): the comma's saved Wi-Fi
        // networks, cellular data and link preference, via the Galaxy
        // Networks endpoint the Dom build added. The Galaxy hotspot
        // toggle moved into this page too (Param, 2026-11-20).
        val connectedNet = NavStateManager.commaNetworks?.networks
            ?.firstOrNull { it.connected }?.name
        connCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.WIFI_LINK,
                title = "Wi-Fi networks",
                subtitle = "Comma's Wi-Fi, cellular, hotspot & saved networks",
                badgeText = connectedNet,
                badgeActive = connectedNet != null,
                pal = pal
            ) {
                host.dismiss()
                showNetworksDialog(client, onStatusRefresh)
            }
        )
        connCard.addView(createDivider(pal))

        // Bluetooth devices + Uniden radar detector (Galaxy-parity gap #24):
        // GET /api/bluetooth/status, POST /api/bluetooth/action, POST /api/bluetooth/uniden.
        connCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.BLUETOOTH,
                title = "Bluetooth devices",
                subtitle = "Pair & manage comma Bluetooth · Uniden radar",
                pal = pal
            ) {
                host.dismiss()
                BluetoothDevicesDialog.show(activity, client)
            }
        )
        }
        // No comma (Paramesh, 2026-12-31): only the software-type
        // row above — no comma setup/connection UI at all.
        if (!noComma) {
        connCard.addView(createDivider(pal))
        connCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.NAVIGATION,
                title = "Setup flow",
                subtitle = "Redo comma + provider setup",
                badgeText = Onboarding.savedBranch(activity)?.name
                    ?.replace('_', ' ')?.lowercase()
                    ?.replaceFirstChar { it.uppercase() },
                badgeActive = Onboarding.savedBranch(activity) != null,
                pal = pal
            ) {
                host.dismiss()
                showOnboardingDialog(client, onStatusRefresh)
            }
        )
        }
        body.addView(connCard)

    }


    private fun buildMapsSection(
        body: LinearLayout, host: Dialog, pal: M3Palette,
        client: CommaClient?, onStatusRefresh: () -> Unit,
        onThemeChanged: () -> Unit, onToggleSimulation: () -> Unit
    ) {
        // 3. MAPS & NAVIGATION — comma and phone together (Param,
        // 2026-11-20: Settings regrouped into Connectivity /
        // Maps & Navigation / Comma Settings).
        body.addView(
            createCategoryHeader(
                "MAPS", SettingsIconView.Kind.MAP,
                pal.accentGreen, pal.accentGreenTonalBg, pal
            )
        )
        val navCard = createGroupCard(pal)

        // Map keys & usage (Param, 2026-11-20): the Mapbox and
        // Google keys — comma and phone — with usage, or how-to-get
        // instructions when no key is saved.
        val mapboxKeySet = !client?.mapboxToken.isNullOrEmpty()
        val googleKeySet = !client?.googleApiKey.isNullOrEmpty()
        navCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.MAP,
                title = "Map providers",
                subtitle = "Google · Mapbox · OSM — priority & related settings",
                badgeText = NavStateManager.phoneProviderOrder
                    .joinToString(" › ") { PhoneSourceOrder.label(it) },
                badgeActive = true, // OSM always usable
                iconTint = pal.accentGreen,
                iconTileBg = pal.accentGreenTonalBg,
                pal = pal
            ) {
                host.dismiss()
                showProvidersDialog(client, onUpdated = onStatusRefresh, onThemeChanged = onThemeChanged)
            }
        )
        navCard.addView(createDivider(pal))

        val activeCount = listOf(
            NavStateManager.usePhoneSpeed,
            NavStateManager.usePhoneLocation,
            NavStateManager.usePhoneLocationToComma,
            NavStateManager.usePhoneRoute
        ).count { it }
        val isSimRunning = SimulationEngine.isSimulating
        val badge = when {
            isSimRunning -> "Sim running"
            activeCount > 0 -> "$activeCount active"
            else -> null
        }
        navCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.PHONE,
                title = "Phone data",
                subtitle = "Phone-sourced fallbacks for maps & navigation",
                badgeText = badge,
                badgeActive = isSimRunning || activeCount > 0,
                iconTint = pal.accentGreen,
                iconTileBg = pal.accentGreenTonalBg,
                pal = pal
            ) {
                host.dismiss()
                showPhoneDataDialog(client, onThemeChanged, onToggleSimulation)
            }
        )
        if (PhoneOnlyNav.commaSettingsVisible(
                NavStateManager.isConnected, isNoComma(client))) {
        navCard.addView(createDivider(pal))

        navCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.SPEED,
                title = "Speed limit assist",
                subtitle = "Offsets, sources & confirmation — on the comma",
                iconTint = pal.accentGreen,
                iconTileBg = pal.accentGreenTonalBg,
                pal = pal
            ) {
                host.dismiss()
                showSlcOffsetDialog(client)
            }
        )
        navCard.addView(createDivider(pal))
        // All map settings under Maps (Paramesh, 2026-12-31):
        // Speed Limit Maps moved here from Comma; Comma keeps
        // all other comma settings.
        navCard.addView(createSettingsRow(
            iconKind = SettingsIconView.Kind.MAP,
            title = "Speed Limit Maps",
            subtitle = "Offline speed-limit & curve maps · download regions",
            iconTint = pal.accentGreen,
            iconTileBg = pal.accentGreenTonalBg,
            pal = pal
        ) {
            host.dismiss()
            OfflineMapsDialog.show(activity, client)
        })
        }
        navCard.addView(createDivider(pal))

        val mapNotifOn = MapNotificationListenerService.isEnabled(activity)
        navCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.MAP,
                title = "Other map apps",
                subtitle = "Pick up navigation from Google Maps / Waze notifications",
                badgeText = if (mapNotifOn) "On" else "Off",
                badgeActive = mapNotifOn,
                iconTint = pal.accentGreen,
                iconTileBg = pal.accentGreenTonalBg,
                pal = pal
            ) {
                showMapNotificationsDialog()
            }
        )
        navCard.addView(createDivider(pal))

        val voiceMode = VoiceGuidancePrefs.mode(activity)
        val voiceOn = voiceMode.allowsGuidance
        navCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.MAP,
                title = "Sound",
                subtitle = "Mute / Alerts only / Unmute — exit lane alert is an alert",
                badgeText = voiceMode.label,
                badgeActive = voiceMode.allowsAlert,
                iconTint = pal.accentGreen,
                iconTileBg = pal.accentGreenTonalBg,
                pal = pal
            ) {
                val newMode = VoiceGuidancePrefs.cycle(
                    activity, VoiceGuidancePrefs.Source.SETTINGS)
                Toast.makeText(
                    activity.applicationContext,
                    "Sound: ${newMode.label}",
                    Toast.LENGTH_SHORT).show()
                host.dismiss()
                onStatusRefresh()
            }
        )
        navCard.addView(createDivider(pal))

        navCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.PLAY,
                title = "Route simulation",
                subtitle = if (isSimRunning) "Tap to stop active simulation" else "Simulate turn-by-turn drive",
                badgeText = if (isSimRunning) "Running" else null,
                badgeActive = isSimRunning,
                iconTint = pal.accentGreen,
                iconTileBg = pal.accentGreenTonalBg,
                pal = pal
            ) {
                host.dismiss()
                onToggleSimulation()
            }
        )
        body.addView(navCard)

    }


    private fun buildCommaSection(
        body: LinearLayout, host: Dialog, pal: M3Palette,
        client: CommaClient?, onStatusRefresh: () -> Unit
    ) {
        // 4. COMMA SETTINGS
        body.addView(
            createCategoryHeader(
                "COMMA SETTINGS", SettingsIconView.Kind.TUNE,
                pal.accentAmber, pal.accentAmberTonalBg, pal
            )
        )
        val driveCard = createGroupCard(pal)

        // Comma settings (Param, 2026-11-20): the Galaxy settings
        // pages — lane, torque, display and the rest — as native app
        // pages, edited through Galaxy's own preview/confirm flow.
        driveCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.TUNE,
                title = "Comma settings",
                subtitle = "Lane, torque, display & more — from Galaxy",
                iconTint = pal.accentAmber,
                iconTileBg = pal.accentAmberTonalBg,
                pal = pal
            ) {
                host.dismiss()
                showCommaSettingsListDialog(client, onStatusRefresh)
            }
        )
        driveCard.addView(createDivider(pal))
        driveCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.MAP,
                title = "Car color",
                subtitle = "Color of the car on the non-map car screen",
                badgeText = CarImagePolicy.colorName(
                    NavStateManager.carColorArgb),
                badgeActive = true,
                iconTint = pal.accentAmber,
                iconTileBg = pal.accentAmberTonalBg,
                pal = pal
            ) {
                host.dismiss()
                showCarColorDialog(client)
            }
        )
        driveCard.addView(createDivider(pal))

        driveCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.WHEEL,
                title = "Driving personality",
                subtitle = "Aggressive, Standard, or Relaxed follow profile",
                iconTint = pal.accentAmber,
                iconTileBg = pal.accentAmberTonalBg,
                pal = pal
            ) {
                host.dismiss()
                showPersonalityProfileDialog(client)
            }
        )
        driveCard.addView(createDivider(pal))

        driveCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.TUNE,
                title = "Recommended comma settings",
                subtitle = "Force Stop · SLC offsets · model stop time — parked only",
                iconTint = pal.accentAmber,
                iconTileBg = pal.accentAmberTonalBg,
                pal = pal
            ) {
                host.dismiss()
                RecommendedSettingsDialog.show(activity, client)
            }
        )
        driveCard.addView(createDivider(pal))

        driveCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.SPARK,
                title = "Driving models & audio",
                subtitle = NavStateManager.activeModelName?.let { "Active model: $it" }
                    ?: "Switch active AI model or sound theme",
                iconTint = pal.accentAmber,
                iconTileBg = pal.accentAmberTonalBg,
                pal = pal
            ) {
                host.dismiss()
                showModelLaboratoryDialog(client)
            }
        )
        driveCard.addView(createDivider(pal))

        // Spotify & Music Pipe (tracker idea #17, 2026-12-21): the
        // comma's Spotify / phone-audio routing natively —
        // GET /api/spotify/setup, POST .../enable|preferences.
        // Install/API-key stay in Galaxy; routing lives here.
        driveCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.PLAY,
                title = "Spotify & Music Pipe",
                subtitle = "Spotify or phone music through the comma to the car",
                iconTint = pal.accentAmber,
                iconTileBg = pal.accentAmberTonalBg,
                pal = pal
            ) {
                host.dismiss()
                SpotifyMusicPipeDialog.show(activity, client)
            }
        )
        driveCard.addView(createDivider(pal))

        driveCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.UPDATE,
                title = "Comma Software",
                subtitle = "Version, updates & reboot",
                badgeText = if (NavStateManager.softwareUpdateReady) "Update ready" else null,
                badgeActive = NavStateManager.softwareUpdateReady,
                iconTint = pal.accentAmber,
                iconTileBg = pal.accentAmberTonalBg,
                pal = pal
            ) {
                host.dismiss()
                showSoftwareUpdateDialog(client)
            }
        )
        driveCard.addView(createDivider(pal))

        driveCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.PULSE,
                title = "Comma health & caches",
                subtitle = "Transport, tile cache, system monitor",
                iconTint = pal.accentAmber,
                iconTileBg = pal.accentAmberTonalBg,
                pal = pal
            ) {
                host.dismiss()
                HealthDialog.show(activity, client)
            }
        )
        driveCard.addView(createDivider(pal))

        driveCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.VIDEO,
                title = "Recordings on comma",
                subtitle = "Drives stored on the comma · local connection only",
                iconTint = pal.accentAmber,
                iconTileBg = pal.accentAmberTonalBg,
                pal = pal
            ) {
                host.dismiss()
                RecordingsDialog.show(activity, client)
            }
        )
        driveCard.addView(createDivider(pal))

        // Comma cameras (Day 6, 2026-11-05): parked snapshots from the
        // comma's own cameras, served by /api/cameras/snapshot. The
        // dialog does the capture; failures show the comma's own words.
        driveCard.addView(createSettingsRow(
            iconKind = SettingsIconView.Kind.CAMERA,
            title = "Comma cameras",
            subtitle = "Parked snapshots & cabin white balance",
            iconTint = pal.accentAmber,
            iconTileBg = pal.accentAmberTonalBg,
            pal = pal
        ) { host.dismiss(); showCamerasDialog(client) })
        driveCard.addView(createDivider(pal))

        // Sentry events (Galaxy-parity day 4, gap #19): the comma's
        // stored Sentry motion events with their photos, delete, and
        // notification state — GET /api/sentry/events (+ image,
        // delete, notifications). The dialog loads nothing over
        // Bluetooth, like the Galaxy portal.
        driveCard.addView(createSettingsRow(
            iconKind = SettingsIconView.Kind.CAMERA,
            title = "Sentry events",
            subtitle = "Motion events from the parked car · photos & delete",
            iconTint = pal.accentAmber,
            iconTileBg = pal.accentAmberTonalBg,
            pal = pal
        ) {
            host.dismiss()
            SentryEventsDialog.show(activity, client)
        })
        driveCard.addView(createDivider(pal))

        // Crash reports (Galaxy-parity, gap #21): the comma's stored
        // crash logs — list, text preview, delete one / delete all —
        // GET /api/crash-reports (+ /<token>, POST .../delete). The
        // preview rides HTTP only, like the Galaxy portal's sizes.
        driveCard.addView(createSettingsRow(
            iconKind = SettingsIconView.Kind.PULSE,
            title = "Crash reports",
            subtitle = "Crash logs stored on the comma · view & delete",
            iconTint = pal.accentAmber,
            iconTileBg = pal.accentAmberTonalBg,
            pal = pal
        ) {
            host.dismiss()
            CrashReportsDialog.show(activity, client)
        })
        driveCard.addView(createDivider(pal))

        // Drive history & statistics (Galaxy-parity day 5, gap #15):
        // the comma's analyzed drive history — totals, week, recent
        // drives with ignore/include, personal records and model
        // totals — GET /api/drives/stats + POST /api/drives/ignore.
        driveCard.addView(createSettingsRow(
            iconKind = SettingsIconView.Kind.CHART,
            title = "Drive history",
            subtitle = "Totals, records & recent drives · ignore drives",
            iconTint = pal.accentAmber,
            iconTileBg = pal.accentAmberTonalBg,
            pal = pal
        ) {
            host.dismiss()
            DriveHistoryDialog.show(activity, client)
        })
        driveCard.addView(createDivider(pal))

        // Live plots & monitor charts (Galaxy-parity, gap #17): the
        // portal's Plots & Analysis + System Monitor pages natively
        // — lateral/longitudinal accel charts with 30 s match
        // quality, controller terms, CPU/memory history, top
        // processes — GET /api/plots/live + /api/system/monitor,
        // polled only while the sheet is open.
        driveCard.addView(createSettingsRow(
            iconKind = SettingsIconView.Kind.CHART,
            title = "Live plots & monitor",
            subtitle = "Control plots, match quality & system activity",
            iconTint = pal.accentAmber,
            iconTileBg = pal.accentAmberTonalBg,
            pal = pal
        ) {
            host.dismiss()
            LiveChartsDialog.show(activity, client)
        })
        driveCard.addView(createDivider(pal))

        // Settings backup & restore (Galaxy-parity day 7, gap #9):
        // the comma's portable toggle backup, restore from a file,
        // and the changed-settings list with reset to defaults —
        // GET /api/settings/backup, POST /api/settings/restore,
        // GET /api/settings/non-defaults, recovery preview/confirm.
        driveCard.addView(createSettingsRow(
            iconKind = SettingsIconView.Kind.DOWNLOAD,
            title = "Settings backup & restore",
            subtitle = "Back up toggles · restore a backup · reset changed settings",
            iconTint = pal.accentAmber,
            iconTileBg = pal.accentAmberTonalBg,
            pal = pal
        ) {
            host.dismiss()
            SettingsBackupDialog.show(activity, client)
        })
        driveCard.addView(createDivider(pal))

        // StarPilot lab (2026-12-29): read-only slice of testing's
        // newest Galaxy endpoints — experimental navigation
        // setup, home-link status, ZeroG appearance. Older builds
        // answer 404 per section, shown honestly, never blank.
        driveCard.addView(createSettingsRow(
            iconKind = SettingsIconView.Kind.PULSE,
            title = "StarPilot lab",
            subtitle = "Experimental nav · home link · ZeroG · read-only",
            iconTint = pal.accentAmber,
            iconTileBg = pal.accentAmberTonalBg,
            pal = pal
        ) {
            host.dismiss()
            StarPilotLabDialog.show(activity, client)
        })
        body.addView(driveCard)


    }


    /**
     * Opens the Galaxy web UI over Bluetooth (companion-style
     * WebView transport). Addendum 181: the page shell is loaded
     * from the comma's CURRENT local address — never from the
     * active transport's endpoint (on Bluetooth that endpoint is
     * the bridge's 127.0.0.1 pseudo-address, the phone's own
     * loopback, where nothing listens). Only the page's API
     * traffic rides the BLE bridge after load.
     */
    private fun openGalaxyWeb(client: CommaClient?) {
        // verifiedLocalIp() only (agy round-3 F3): a stale
        // home-LAN address — persisted endpoint or previously
        // learned — must not shadow the hotspot gateway when the
        // phone is on the comma's hotspot, which is the usual
        // Bluetooth case. Only a transport-proven address opens
        // the shell directly; otherwise the gateway answers.
        val shell = GalaxyLinks.shellUrl(client?.verifiedLocalIp())
        GalaxyWebActivity.start(
            activity, BleBridgeClient.hasPairingKey(activity), shell
        )
    }

    /** Galaxy at the comma's LAN address, no Bluetooth bridge (Addendum 119). */
    private fun openGalaxyLocal(client: CommaClient?) {
        // Addendum 181: the URL is constructed from the comma's
        // CURRENT IP (the transport layer's live Local address
        // first) — the pre-fix order preferred a manually saved
        // IP, which DHCP churn made a dead address. Every
        // candidate is validated through GalaxyLinks (agy review:
        // a saved string carrying a scheme, port or loopback must
        // never reach the URL builder), and in MODE_LOCAL — where
        // background beats don't run to prove the transport
        // address — the user's own entered IP goes first.
        val manualFirst = client?.getConnectionMode() == CommaClient.MODE_LOCAL
        val candidates = if (manualFirst) {
            listOf(
                client?.getUserLocalIp(), client?.currentLocalIp(),
                client?.getLastScannedIp(), client?.getSavedIp(),
                NavStateManager.commaIp
            )
        } else {
            listOf(
                client?.currentLocalIp(), client?.getUserLocalIp(),
                client?.getLastScannedIp(), client?.getSavedIp(),
                NavStateManager.commaIp
            )
        }
        val url = candidates.firstNotNullOfOrNull { GalaxyLinks.localUrl(it) }
        if (url == null) {
            Toast.makeText(
                activity,
                "No local address known yet — join the comma's Wi-Fi or hotspot once",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        GalaxyWebActivity.start(activity, false, url)
    }

    /** Galaxy through the cloud link, no Bluetooth bridge (Addendum 119). */
    private fun openGalaxyCloud(client: CommaClient?) {
        val url = client?.getGalaxyCloudBase() ?: CommaClient.DEFAULT_GALAXY_URL
        GalaxyWebActivity.start(activity, false, if (url.endsWith("/")) url else "$url/")
    }


    /**
     * Comma cameras dialog (Day 6, 2026-11-05): one chip per camera;
     * tapping captures a fresh parked snapshot from the comma and
     * shows it. The comma can take ~12 s (24 s cabin) and refuses
     * unless parked — its refusal text is what the user reads.
     */
    fun showCamerasDialog(client: CommaClient?) {
        val (dialog, body, pal) = createM3Dialog(
            "Comma cameras",
            "A fresh snapshot from the comma — it only serves one while parked"
        )
        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        val camClient = SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1"))

        val statusTv = TextView(activity).apply {
            text = "Pick a camera. Capturing can take up to ~15 seconds."
            dpText(12.5f)
            setTextColor(pal.textSecondary)
            setPadding(0, dp(8), 0, 0)
        }
        val imageView = ImageView(activity).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            minimumHeight = dp(160)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        var capturing = false
        val chipRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(8))
        }
        for (cam in CommaCameras.ALL) {
            val chip = Button(activity).apply {
                text = cam.label
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { setMargins(dp(3), 0, dp(3), 0) }
                setOnClickListener {
                    if (capturing) return@setOnClickListener
                    capturing = true
                    statusTv.text = "Capturing ${cam.label}…"
                    Thread {
                        val (code, jpeg, serverErr) = camClient.fetchCameraSnapshot(cam.id)
                        activity.runOnUiThread {
                            capturing = false
                            val bmp = if (code in 200..299 && CommaCameras.isJpeg(jpeg)) {
                                jpeg?.let {
                                    android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size)
                                }
                            } else {
                                null
                            }
                            if (bmp != null) {
                                imageView.setImageBitmap(bmp)
                                statusTv.text = "${cam.label} · just now"
                            } else {
                                val msg = CommaCameras.errorMessage(code, serverErr)
                                statusTv.text = msg
                                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                            }
                        }
                    }.start()
                }
            }
            chipRow.addView(chip)
        }
        body.addView(chipRow)
        body.addView(imageView)
        body.addView(statusTv)

        // Cabin white balance (tracker idea #12, 2026-12-16): the
        // comma's CabinWhiteBalance switch, read on open and set on
        // tap via POST /api/cameras/white-balance — no Galaxy web UI
        // trip. The switch only ever shows a state the comma itself
        // reported (no optimistic flip); until a read lands it stays
        // disabled, and tapping the row retries the read. An
        // ambiguous write (no answer; may have executed) is
        // reconciled with one read instead of showing stale state.
        val wbStatusTv = TextView(activity).apply {
            text = "Reading cabin white balance from the comma…"
            dpText(12.5f)
            setTextColor(pal.textSecondary)
            setPadding(0, dp(2), 0, 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        var wbKnown: Boolean? = null
        var wbBusy = false
        val wbSwitch = Switch(activity).apply {
            isChecked = false
            isEnabled = false
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            alpha = 0.45f
            trackTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(pal.accentBlue, pal.divider)
            )
            thumbTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(android.graphics.Color.WHITE, pal.textSecondary)
            )
        }
        lateinit var wbRow: LinearLayout
        fun wbShow(note: String) {
            val known = wbKnown
            // Unknown shows unchecked+dimmed, never a stale position.
            wbSwitch.isChecked = known == true
            wbSwitch.isEnabled = known != null && !wbBusy
            wbSwitch.alpha = if (wbSwitch.isEnabled) 1f else 0.45f
            wbStatusTv.text = note
            wbRow.contentDescription = when {
                wbBusy -> "Cabin white balance, waiting for the comma"
                known == null -> "Cabin white balance, state unknown, tap to retry"
                else -> "Cabin white balance ${CommaCameras.whiteBalanceLabel(known)}, " +
                    "tap to turn ${CommaCameras.whiteBalanceLabel(!known)}"
            }
        }
        fun wbRequest(
            target: Boolean?,
            pendingNote: String? = null,
            pendingTarget: Boolean? = null,
            userInitiated: Boolean = false
        ) {
            if (wbBusy) return
            wbBusy = true
            wbShow(
                pendingNote ?: if (target == null) {
                    "Reading cabin white balance from the comma…"
                } else {
                    "Setting cabin white balance ${CommaCameras.whiteBalanceLabel(target)}…"
                }
            )
            Thread {
                val (code, reported, serverErr) = if (target == null) {
                    camClient.readCabinWhiteBalance()
                } else {
                    camClient.setCabinWhiteBalance(target)
                }
                ConnectionJournal.record(
                    ConnectionJournal.CAT_APP,
                    "cabin white balance " +
                        (if (target == null) "read" else "set ${CommaCameras.whiteBalanceLabel(target)}") +
                        " -> " + camClient.describeCode(code) +
                        (reported?.let { ", comma reports ${CommaCameras.whiteBalanceLabel(it)}" } ?: "")
                )
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) {
                        wbBusy = false
                        return@runOnUiThread
                    }
                    wbBusy = false
                    when {
                        code in 200..299 && reported != null -> {
                            wbKnown = reported
                            val expected = pendingTarget ?: target
                            wbShow(
                                when {
                                    expected == null ->
                                        "Comma reports cabin white balance: ${CommaCameras.whiteBalanceLabel(reported)}"
                                    reported == expected ->
                                        "Applied — comma reports cabin white balance: ${CommaCameras.whiteBalanceLabel(reported)}"
                                    else ->
                                        "Change didn't apply — comma reports cabin white balance: " +
                                            "${CommaCameras.whiteBalanceLabel(reported)}. Tap to retry"
                                }
                            )
                        }
                        CommaCameras.whiteBalanceNeedsReconcile(code, target != null) -> {
                            // May have executed (ambiguous, 5xx, or a
                            // 2xx with no state): never show the stale
                            // pre-write state — reconcile with a read.
                            wbKnown = null
                            wbRequest(
                                null,
                                pendingNote = "Not sure the change applied — checking the comma's current state…",
                                pendingTarget = target
                            )
                        }
                        else -> {
                            val msg = if (code in 200..299) {
                                "Comma answered without a white-balance state"
                            } else {
                                CommaCameras.whiteBalanceErrorMessage(code, serverErr)
                            }
                            if (target == null) wbKnown = null
                            val shown = if (pendingTarget != null) {
                                "Change outcome unknown. $msg"
                            } else {
                                msg
                            }
                            wbShow(if (wbKnown == null) "$shown — tap to retry" else shown)
                            // No toast for the automatic open/reconcile
                            // read; the status line already says it.
                            if (userInitiated) {
                                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }.start()
        }
        wbRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(2))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                wbRequest(wbKnown?.let { !it }, userInitiated = true)
            }
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            textCol.addView(TextView(activity).apply {
                text = "Cabin white balance"
                dpText(15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(pal.textPrimary)
            })
            textCol.addView(wbStatusTv)
            addView(textCol)
            addView(wbSwitch)
        }
        body.addView(wbRow)
        wbShow("Reading cabin white balance from the comma…")
        showDialogSafely(dialog)
        // Only read once the dialog actually shows (lockout/finishing
        // must not fire a network request for a dialog nobody sees).
        if (dialog.isShowing) wbRequest(null)
    }


    /**
     * Parked-gated request intercept (Param, 2026-12-25): onroad
     * at fresh <5 mph, prompt to force offroad; yes forces,
     * confirms, retries [retry] once. No/stale/>=5 keeps the
     * existing parked message via [onDeclined].
     */
    fun promptForceOffroad(
        client: CommaClient?, actionName: String,
        onDeclined: () -> Unit, retry: () -> Unit
    ) {
        val endpoint = client?.commaIp
        if (endpoint.isNullOrBlank()) { onDeclined(); return }
        Thread {
            val sg = SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint))
            val status = ForceOffroadPolicy.parseStatus(
                sg.fetchDriveStateStatus()
            )
            val speedMph = NavStateManager.latestPacket?.speedMs
                ?.times(Units.MS_TO_MPH)
            val ageMs = System.currentTimeMillis() -
                NavStateManager.lastPacketReceivedAtMs
            val prompt = ForceOffroadPolicy.shouldPrompt(
                status, NavStateManager.deviceState, speedMph, ageMs
            )
            activity.runOnUiThread {
                if (!prompt || speedMph == null) {
                    onDeclined(); return@runOnUiThread
                }
                ConnectionJournal.record(
                    ConnectionJournal.CAT_APP,
                    "force offroad prompt action=$actionName " +
                        "speedMph=${"%.1f".format(speedMph)}"
                )
                android.app.AlertDialog.Builder(activity)
                    .setTitle("Force offroad?")
                    .setMessage(
                        ForceOffroadPolicy.promptText(actionName, speedMph)
                    )
                    .setNegativeButton("No") { _, _ ->
                        ConnectionJournal.record(
                            ConnectionJournal.CAT_APP,
                            "force offroad declined action=$actionName"
                        )
                        onDeclined()
                    }
                    .setPositiveButton("Force offroad") { _, _ ->
                        Thread {
                            val outcome = ForceOffroadFlow.forceOffroad(
                                sg, actionName
                            )
                            activity.runOnUiThread {
                                Toast.makeText(
                                    activity, outcome.message,
                                    Toast.LENGTH_LONG
                                ).show()
                                if (outcome.ok) retry() else onDeclined()
                            }
                        }.start()
                    }
                    .create().also { DialogRegistry.show(it) }
            }
        }.start()
    }


    /** Comma software type selector: No comma / StarPilot /
     *  OpenPilot / SunnyPilot / Other (text box). Changing
     *  rebuilds visible connectivity modes and activates only
     *  that software's transports. */
    fun showSoftwareTypeDialog(client: CommaClient?, onUpdated: () -> Unit) {
        activity.runOnUiThread {
            val (dialog, body, pal) = createM3Dialog(
                "Comma software type",
                "First setting — connectivity modes follow this")
            var selected = Onboarding.savedBranch(activity)
                ?: Onboarding.Branch.STAR_PILOT
            if (selected == Onboarding.Branch.NON_STAR_PILOT) {
                selected = Onboarding.Branch.OTHER
            }
            val options = listOf(
                Onboarding.Branch.NO_COMMA to
                    ("No comma" to "Phone-only — do not connect to any comma"),
                Onboarding.Branch.STAR_PILOT to
                    ("StarPilot" to "Galaxy Bluetooth/Local/Cloud + Comma Connect"),
                Onboarding.Branch.OPENPILOT to
                    ("OpenPilot" to "Comma Connect"),
                Onboarding.Branch.SUNNYPILOT to
                    ("SunnyPilot" to "Comma Connect + Sunny BLE (dev/staging, when proven)"),
                Onboarding.Branch.OTHER to
                    ("Other" to "Comma Connect; name your software below")
            )
            val card = createGroupCard(pal)
            val badges = mutableMapOf<Onboarding.Branch, TextView>()
            val otherInput = createInputBox(
                Onboarding.otherSoftwareName(activity),
                "Custom software name", pal)
            otherInput.visibility =
                if (selected == Onboarding.Branch.OTHER)
                    View.VISIBLE else View.GONE
            fun refresh() {
                badges.forEach { (b, badge) ->
                    badge.text = if (b == selected) "Selected" else ""
                    badge.visibility =
                        if (b == selected) View.VISIBLE else View.GONE
                }
                otherInput.visibility =
                    if (selected == Onboarding.Branch.OTHER)
                        View.VISIBLE else View.GONE
            }
            options.forEachIndexed { idx, (branch, labels) ->
                if (idx > 0) card.addView(createDivider(pal))
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    isClickable = true; isFocusable = true
                }
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(activity).apply {
                    text = labels.first; dpText(15f)
                    setTextColor(pal.textPrimary)
                })
                col.addView(TextView(activity).apply {
                    text = labels.second; dpText(12.5f)
                    setTextColor(pal.textSecondary)
                })
                row.addView(col)
                val badge = TextView(activity).apply {
                    text = "Selected"; dpText(11.5f)
                    setTextColor(pal.accentBlue)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                }
                badges[branch] = badge
                row.addView(badge)
                row.setOnClickListener { selected = branch; refresh() }
                card.addView(row)
            }
            body.addView(card)
            body.addView(otherInput)
            refresh()
            val actions = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(16), 0, 0)
            }
            actions.addView(createTonalButton("Cancel", pal) {
                dialog.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(-2, -2)
                    .apply { setMargins(0, 0, dp(10), 0) }
            })
            actions.addView(createPrimaryButton("Apply", pal) {
                val branch = selected
                val otherName = otherInput.text.toString().trim()
                dialog.dismiss()
                Thread({
                    Onboarding.saveSoftwareType(activity, branch, otherName)
                    val sunnyGateOpen =
                        branch == Onboarding.Branch.SUNNYPILOT &&
                            SunnyBle.gateOpen(activity)
                    ConnectionJournal.record(ConnectionJournal.CAT_APP,
                        TransportActivation.journalLine(branch,
                            sunnyGateOpen))
                    when (branch) {
                        Onboarding.Branch.NO_COMMA -> {
                            // Phone-only: all comma transports
                            // off, mode itself phone_only;
                            // connection-mode UI/labels hide,
                            // Galaxy loop gated by branch/mode.
                            if (client != null) {
                                client.setConnectionMode(
                                    CommaClient.MODE_PHONE_ONLY)
                            } else {
                                CommaClient.saveConnectionMode(
                                    activity,
                                    CommaClient.MODE_PHONE_ONLY)
                                BleBridgeClient.stopMaintainer()
                                AthenaNavSync.stop("no comma selected")
                                CommaConnectStatus.stop()
                                NavStateManager.commaFound = false
                            }
                        }
                        Onboarding.Branch.STAR_PILOT -> {
                            val curMode = client?.getConnectionMode()
                                ?: CommaClient.savedConnectionMode(
                                    activity)
                            if (curMode == CommaClient.MODE_PHONE_ONLY ||
                                curMode == "none" ||
                                curMode == SunnyBle.MODE) {
                                if (client != null) {
                                    client.setConnectionMode(
                                        CommaClient.MODE_AUTO)
                                } else {
                                    CommaClient.saveConnectionMode(
                                        activity,
                                        CommaClient.MODE_AUTO)
                                }
                            }
                            CommaConnectStatus.start(activity)
                            AthenaNavSync.startIfCommaConnect(activity)
                            if (BleBridgeClient.hasPairingKey(activity)) {
                                BleBridgeClient.startIfPaired(activity)
                            }
                        }
                        else -> {
                            // OpenPilot/SunnyPilot/Other: Comma
                            // Connect (+ Sunny BLE dev/staging gate),
                            // Galaxy transports off.
                            BleBridgeClient.stopMaintainer()
                            // Unconditional: a leftover Galaxy mode
                            // must not keep Galaxy transports alive
                            // for non-Star software, configured or
                            // not (setup prompt shows in mode).
                            if (client != null) {
                                client.setConnectionMode(
                                    CommaClient.MODE_COMMA_CONNECT)
                            } else {
                                CommaClient.saveConnectionMode(
                                    activity,
                                    CommaClient.MODE_COMMA_CONNECT)
                            }
                            CommaConnectStatus.start(activity)
                            AthenaNavSync.startIfCommaConnect(activity)
                        }
                    }
                    // Car redraw even if branch/mode signals
                    // individually didn't flip (client == null).
                    NavStateManager.notifyChanged()
                    activity.runOnUiThread { onUpdated() }
                }, "apply-software-type").start()
            })
            body.addView(actions)
            showDialogSafely(dialog)
        }
    }

    fun showConnectionModeDialog(client: CommaClient?, initialViewMode: String? = null, onUpdated: () -> Unit) {
        if (isNoComma(client)) {
            android.widget.Toast.makeText(activity,
                "No comma — phone only. Change comma software type " +
                    "first to connect a comma.",
                android.widget.Toast.LENGTH_LONG).show()
            return
        }
        client?.migratePinnedGalaxyModeToAuto()
        activity.runOnUiThread {
            val (dialog, body, pal) = createM3Dialog(
                "Connection mode",
                "All run in parallel · drag \u2261 to set priority · " +
                    "tap a connection for its settings"
            )
            var hasBleKey = BleBridgeClient.hasPairingKey(activity)
            var hasGalaxyUrl = client?.hasDedicatedGalaxyUrl() ?: false
            var hasGalaxyPassword = GalaxyCloudSession.hasPassword()
            // Paramesh, 2026-12-31: Primary Galaxy Route removed
            // entirely. The parallel transports list IS the
            // connection list: drag (\u2261) sets priority — same
            // data over multiple transports uses the highest
            // priority — tap shows that connection's settings
            // below, On/Off toggles it without touching others.
            val branch = ConnectivityModePolicy.inferBranch(
                saved = Onboarding.savedBranch(activity),
                galaxyKnown = NavStateManager.isConnected ||
                    hasBleKey || hasGalaxyUrl,
                athenaConfigured = AthenaNavStore.create(activity)
                    .isConfigured()
            )
            var priorityOrder: List<ParallelTransport> =
                ParallelTransportPolicy.normalizeOrder(
                    NavStateManager.parallelTransportOrder, branch)
            var viewedTransport: ParallelTransport? =
                when (initialViewMode) {
                    CommaClient.MODE_COMMA_CONNECT ->
                        ParallelTransport.COMMA_CONNECT
                    CommaClient.MODE_BLUETOOTH ->
                        ParallelTransport.GALAXY_BLE
                    CommaClient.MODE_LOCAL ->
                        ParallelTransport.GALAXY_LOCAL
                    CommaClient.MODE_CLOUD ->
                        ParallelTransport.GALAXY_CLOUD
                    else -> null
                }?.takeIf { it in priorityOrder }
            lateinit var refreshRelated: () -> Unit
            val currentIp = client?.getUserLocalIp()
                ?: client?.getLastScannedIp()
                ?: client?.getSavedIp()?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
                ?: GalaxyLinks.HOTSPOT_GATEWAY

            val ipSection = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(10), dp(4), dp(4))
                visibility = View.GONE
            }
            val ipLabel = TextView(activity).apply {
                text = "Comma LAN IP address"
                dpText(12.5f)
                setTextColor(pal.textSecondary)
                setPadding(dp(4), 0, 0, dp(6))
            }
            val ipInput = createInputBox(currentIp, "e.g. 192.168.1.50", pal)
            ipSection.addView(ipLabel)
            ipSection.addView(ipInput)

            val cloudSection = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(10), dp(4), dp(4))
                // Shown for Cloud mode, and whenever Cloud is not
                // configured yet — this section is where it gets set up.
visibility = View.GONE
            }
            val cloudLabel = TextView(activity).apply {
                text = "Galaxy Cloud endpoint URL"
                dpText(12.5f)
                setTextColor(pal.textSecondary)
                setPadding(dp(4), 0, 0, dp(6))
            }
            val currentCloudUrl = client?.getGalaxyCloudBase() ?: CommaClient.DEFAULT_GALAXY_URL
            val cloudInput = createInputBox(currentCloudUrl, "https://galaxy.firestar.link/<slug>", pal)
            cloudSection.addView(cloudLabel)
            cloudSection.addView(cloudInput)

            // "User can use scan to configure Galaxy" (Param, 2026-11-04):
            // the scan finds the comma on this Wi-Fi and fetches its
            // Galaxy link from it — no typing the link by hand.
            val galaxyScanStatus = TextView(activity).apply {
                text = if (TransportReadiness.cloudReady(hasGalaxyUrl, hasGalaxyPassword)) {
                    "Galaxy link and password are configured — Cloud is ready."
                } else {
                    "Not configured yet. Scan finds your comma on this Wi-Fi and fetches its Galaxy link from it."
                }
                dpText(12.5f)
                setTextColor(pal.textSecondary)
                setPadding(dp(4), dp(8), dp(4), 0)
            }
            val galaxyScanButton = createTonalButton("Scan local network to configure Galaxy", pal) {
                val scanClient = client
                if (scanClient == null) {
                    galaxyScanStatus.text = "App is still starting — try Scan again in a moment."
                } else {
                    galaxyScanStatus.text = "Scanning local network for your comma…"
                    scanClient.configureGalaxyFromScan { _, msg ->
                        galaxyScanStatus.text = msg
                        cloudInput.setText(scanClient.getGalaxyCloudBase())
                        hasGalaxyUrl = scanClient.hasDedicatedGalaxyUrl()
                        hasGalaxyPassword = GalaxyCloudSession.hasPassword()
                        refreshRelated()
                        onUpdated()
                    }
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(10), 0, 0) }
            }
            cloudSection.addView(galaxyScanButton)
            cloudSection.addView(galaxyScanStatus)

            val sectionViews = mutableMapOf<ConnectionModeSelection.ModeSection, LinearLayout>()
            var athenaBuilt = false
            // Related settings only: the tapped connection's
            // section shows below the transports list.
            refreshRelated = {
                val section = viewedTransport?.let {
                    ConnectionModeSelection.sectionForTransport(it)
                }
                ipSection.visibility =
                    if (section == ConnectionModeSelection.ModeSection.LOCAL) View.VISIBLE else View.GONE
                cloudSection.visibility =
                    if (section == ConnectionModeSelection.ModeSection.CLOUD) View.VISIBLE else View.GONE
                sectionViews.forEach { (key, view) ->
                    view.visibility =
                        if (key == section) View.VISIBLE else View.GONE
                }
                if (section == ConnectionModeSelection.ModeSection.COMMA_CONNECT && !athenaBuilt) {
                    athenaBuilt = true
                    buildAthenaSection(
                        sectionViews.getValue(ConnectionModeSelection.ModeSection.COMMA_CONNECT), pal, client
                    ) {
                        if (activity.isFinishing ||
                            activity.isDestroyed) return@buildAthenaSection
                        onUpdated()
                        dialog.dismiss()
                        showConnectionModeDialog(
                            client, CommaClient.MODE_COMMA_CONNECT,
                            onUpdated
                        )
                    }
                }
            }

            // Parallel transports (Paramesh 2026-12-30/31): all
            // run together; drag \u2261 reorders priority; tap a
            // connection for its settings; On/Off toggles only it.
            body.addView(createSectionHeader(
                "CONNECTIONS \u2014 ALL RUN IN PARALLEL", pal))
            val transportCard = createGroupCard(pal)
            val transportRowViews =
                mutableMapOf<ParallelTransport, LinearLayout>()
            val transportHandleViews =
                mutableMapOf<ParallelTransport, TextView>()
            val transportBadgeViews =
                mutableMapOf<ParallelTransport, TextView>()
            lateinit var renderTransportRows:
                (ParallelTransport?, String?) -> Unit
            fun commitPriorityOrder(
                next: List<ParallelTransport>,
                focusTransport: ParallelTransport? = null
            ) {
                val c = client
                if (c == null) {
                    Toast.makeText(activity.applicationContext,
                        "App is still starting \u2014 try again",
                        Toast.LENGTH_SHORT).show()
                    renderTransportRows(null, null)
                    return
                }
                priorityOrder = next
                c.setParallelTransportOrder(next, branch)
                renderTransportRows(focusTransport, "handle")
            }
            renderTransportRows = { focusTransport, focusKind ->
                transportCard.removeAllViews()
                transportRowViews.clear()
                transportHandleViews.clear()
                transportBadgeViews.clear()
                priorityOrder.forEachIndexed { idx, transport ->
                    if (idx > 0) transportCard.addView(
                        createDivider(pal))
                    val on = transport in
                        NavStateManager.parallelTransports
                    val badge = TextView(activity).apply {
                        text = if (on) "On" else "Off"
                        dpText(11.5f)
                        typeface = Typeface.create(
                            "sans-serif-medium", Typeface.BOLD)
                        setTextColor(
                            if (on) pal.accentBlue
                            else pal.textSecondary)
                        background = HudOverlay.makeCardBg(
                            activity,
                            if (on) pal.accentBlueTonalBg
                            else pal.inputBg, 12)
                        setPadding(dp(10), dp(4), dp(10), dp(4))
                        isClickable = true; isFocusable = true
                        minimumHeight = dp(48)
                        minWidth = dp(48)
                        gravity = Gravity.CENTER
                        contentDescription = transport.label +
                            " transport " +
                            (if (on) "on" else "off") +
                            ", tap to toggle"
                        setOnClickListener {
                            val c = client
                            if (c == null) {
                                Toast.makeText(
                                    activity.applicationContext,
                                    "App is still starting \u2014 " +
                                        "try again",
                                    Toast.LENGTH_SHORT).show()
                            } else if (!on &&
                                transport ==
                                ParallelTransport.GALAXY_BLE) {
                                // Enabling Bluetooth asks for its
                                // permission with the why first.
                                ensureBluetoothPermission(
                                    "so ParamAuto can talk to your " +
                                        "comma over Bluetooth when " +
                                        "Wi-Fi is not available."
                                ) {
                                    c.toggleParallelTransport(
                                        transport)
                                    renderTransportRows(
                                        transport, "badge")
                                }
                            } else {
                                c.toggleParallelTransport(transport)
                                renderTransportRows(
                                    transport, "badge")
                            }
                        }
                    }
                    val handle = TextView(activity).apply {
                        // Three horizontal bars: drag to rearrange.
                        text = "\u2261"
                        dpText(22f)
                        setTextColor(pal.textSecondary)
                        gravity = Gravity.CENTER
                        isFocusable = true
                        contentDescription = "Drag, or Alt plus " +
                            "arrow keys, to reorder " +
                            transport.label + ", priority " +
                            (idx + 1) + " of " + priorityOrder.size
                        layoutParams = LinearLayout.LayoutParams(
                            dp(48), dp(56))
                    }
                    transportHandleViews[transport] = handle
                    transportBadgeViews[transport] = badge
                    handle.accessibilityDelegate =
                        object : View.AccessibilityDelegate() {
                            override fun onInitializeAccessibilityNodeInfo(
                                host: View,
                                info: android.view.accessibility
                                    .AccessibilityNodeInfo
                            ) {
                                super.onInitializeAccessibilityNodeInfo(
                                    host, info)
                                val at = priorityOrder
                                    .indexOf(transport)
                                if (at > 0) {
                                    info.addAction(
                                        android.view.accessibility
                                            .AccessibilityNodeInfo
                                            .AccessibilityAction(
                                                ACTION_MOVE_UP,
                                                "Move up in priority"))
                                }
                                if (at in 0 until
                                    priorityOrder.lastIndex) {
                                    info.addAction(
                                        android.view.accessibility
                                            .AccessibilityNodeInfo
                                            .AccessibilityAction(
                                                ACTION_MOVE_DOWN,
                                                "Move down in priority"))
                                }
                            }
                            override fun performAccessibilityAction(
                                host: View, action: Int,
                                args: android.os.Bundle?
                            ): Boolean {
                                val from = priorityOrder
                                    .indexOf(transport)
                                return when (action) {
                                    ACTION_MOVE_UP -> {
                                        if (from > 0) {
                                            commitPriorityOrder(
                                                ParallelTransportPolicy
                                                    .move(priorityOrder,
                                                        from, from - 1),
                                                transport)
                                        }
                                        true
                                    }
                                    ACTION_MOVE_DOWN -> {
                                        if (from <
                                            priorityOrder.lastIndex) {
                                            commitPriorityOrder(
                                                ParallelTransportPolicy
                                                    .move(priorityOrder,
                                                        from, from + 1),
                                                transport)
                                        }
                                        true
                                    }
                                    else -> super
                                        .performAccessibilityAction(
                                            host, action, args)
                                }
                            }
                        }
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(4), 0, dp(16), 0)
                        isClickable = true; isFocusable = true
                        minimumHeight = dp(56)
                        contentDescription = transport.label +
                            ", priority " + (idx + 1) +
                            ", tap for settings"
                        background = if (transport == viewedTransport)
                            HudOverlay.makeCardBg(
                                activity, pal.accentBlueTonalBg, 12)
                        else null
                        if (android.os.Build.VERSION.SDK_INT >= 30) {
                            stateDescription =
                                if (transport == viewedTransport)
                                    "Showing settings" else null
                        }
                    }
                    transportRowViews[transport] = row
                    // Drag by the \u2261 handle: the row follows the
                    // finger (translation only, GPU), neighbours
                    // slide aside, release commits the new priority.
                    var dragStartY = 0f
                    var dragFrom = idx
                    var dragTarget = idx
                    var dragPitch = dp(56).toFloat()
                    handle.setOnTouchListener { view, event ->
                        val rowHeight = dragPitch
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                dragStartY = event.rawY
                                dragFrom = priorityOrder
                                    .indexOf(transport)
                                if (dragFrom < 0) {
                                    return@setOnTouchListener false
                                }
                                dragTarget = dragFrom
                                // Measured slot pitch (row +
                                // divider, font-scale proof),
                                // never a hardcoded height.
                                val tops = priorityOrder.mapNotNull {
                                    transportRowViews[it]?.top
                                }
                                val measured = if (tops.size > 1) {
                                    (tops.last() - tops.first())
                                        .toFloat() / (tops.size - 1)
                                } else {
                                    row.height.toFloat()
                                }
                                dragPitch = if (measured > 1f) {
                                    measured
                                } else {
                                    dp(56).toFloat()
                                }
                                var parent = view.parent
                                while (parent != null) {
                                    parent.requestDisallowInterceptTouchEvent(true)
                                    parent = parent.parent
                                }
                                row.elevation = dp(6).toFloat()
                                true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                if (rowHeight <= 0f) {
                                    return@setOnTouchListener true
                                }
                                val dy = event.rawY - dragStartY
                                val maxDy = (priorityOrder.size - 1 -
                                    dragFrom) * rowHeight
                                val minDy = -dragFrom * rowHeight
                                row.translationY =
                                    dy.coerceIn(minDy, maxDy)
                                dragTarget = (dragFrom +
                                    (row.translationY / rowHeight)
                                        .roundToInt())
                                    .coerceIn(priorityOrder.indices)
                                priorityOrder.forEachIndexed {
                                        otherIdx, other ->
                                    if (other == transport) {
                                        return@forEachIndexed
                                    }
                                    val otherRow =
                                        transportRowViews[other]
                                            ?: return@forEachIndexed
                                    otherRow.translationY = when {
                                        dragTarget > dragFrom &&
                                            otherIdx in
                                            (dragFrom + 1)..dragTarget ->
                                            -rowHeight
                                        dragTarget < dragFrom &&
                                            otherIdx in
                                            dragTarget until dragFrom ->
                                            rowHeight
                                        else -> 0f
                                    }
                                }
                                true
                            }
                            MotionEvent.ACTION_UP,
                            MotionEvent.ACTION_CANCEL -> {
                                var parent = view.parent
                                while (parent != null) {
                                    parent.requestDisallowInterceptTouchEvent(false)
                                    parent = parent.parent
                                }
                                row.elevation = 0f
                                transportRowViews.values.forEach {
                                    it.translationY = 0f
                                }
                                if (event.actionMasked ==
                                    MotionEvent.ACTION_UP &&
                                    dragTarget != dragFrom) {
                                    commitPriorityOrder(
                                        ParallelTransportPolicy.move(
                                            priorityOrder,
                                            dragFrom, dragTarget
                                        ), transport
                                    )
                                }
                                // No-op/cancel: translations already
                                // reset above; no view rebuild.
                                true
                            }
                            else -> false
                        }
                    }
                    // Keyboard / switch-access reorder on the handle.
                    handle.setOnKeyListener { _, keyCode, event ->
                        // Bare DPAD navigates focus; Alt+DPAD
                        // reorders (never traps focus).
                        if (event.action != KeyEvent.ACTION_DOWN ||
                            !event.isAltPressed) {
                            return@setOnKeyListener false
                        }
                        val from = priorityOrder.indexOf(transport)
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP -> {
                                if (from > 0) commitPriorityOrder(
                                    ParallelTransportPolicy.move(
                                        priorityOrder, from, from - 1
                                    ), transport
                                )
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> {
                                if (from < priorityOrder.lastIndex) {
                                    commitPriorityOrder(
                                        ParallelTransportPolicy.move(
                                            priorityOrder,
                                            from, from + 1
                                        ), transport
                                    )
                                }
                                true
                            }
                            else -> false
                        }
                    }
                    row.addView(handle)
                    val textCol = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    textCol.addView(TextView(activity).apply {
                        text = (idx + 1).toString() + " \u00b7 " +
                            transport.label
                        dpText(15f)
                        setTextColor(pal.textPrimary)
                    })
                    textCol.addView(TextView(activity).apply {
                        text = if (idx == 0) {
                            "Highest priority \u00b7 tap for settings"
                        } else {
                            "Priority " + (idx + 1) +
                                " \u00b7 tap for settings"
                        }
                        dpText(12f)
                        setTextColor(pal.textSecondary)
                    })
                    row.addView(textCol)
                    row.addView(badge)
                    row.setOnClickListener {
                        viewedTransport = transport
                        renderTransportRows(transport, "row")
                        refreshRelated()
                    }
                    transportCard.addView(row)
                }
                if (focusTransport != null) {
                    val target = when (focusKind) {
                        "badge" ->
                            transportBadgeViews[focusTransport]
                        "row" -> transportRowViews[focusTransport]
                        else ->
                            transportHandleViews[focusTransport]
                    }
                    target?.let {
                        it.requestFocus()
                        it.post {
                            if (it.isAttachedToWindow) {
                                it.performAccessibilityAction(
                                    android.view.accessibility
                                        .AccessibilityNodeInfo
                                        .ACTION_ACCESSIBILITY_FOCUS,
                                    null)
                            }
                        }
                    }
                }
            }
            renderTransportRows(null, null)
            body.addView(transportCard)
            body.addView(TextView(activity).apply {
                text = "Drag \u2261 to rearrange priority. When the " +
                    "same data can come over multiple connections, " +
                    "the highest-priority one that can serve it wins."
                dpText(12.5f)
                setTextColor(pal.textSecondary)
                setPadding(dp(4), dp(8), dp(4), 0)
            })
            // Related settings of the tapped connection, directly
            // below the list.
            val relatedContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            body.addView(relatedContainer)

            // The comma's IP, displayed (Param, 2026-11-27): the
            // address in use while Local serves, or the learned
            // local address (Addendum 156) while Bluetooth or Cloud
            // serves — the address the Local probe will try. Read
            // from the existing holders at open time; this dialog
            // does not re-render on state changes today, and display
            // never fetches — the heartbeat/learn paths own freshness.
            val ipStatusText = ConnectionIpDisplay.statusText(
                transport = NavStateManager.activeTransport,
                activeIp = client?.commaIp,
                learnedIp = client?.getLearnedLocalIp()
                    ?: client?.getLastScannedIp()
                    ?: client?.getUserLocalIp()
                    ?: client?.getSavedIp(),
                savedIp = client?.getLastScannedIp()
                    ?: client?.getUserLocalIp()
                    ?: client?.getSavedIp()
            )
            if (ipStatusText != null) {
                ipSection.addView(TextView(activity).apply {
                    text = ipStatusText
                    dpText(12.5f)
                    setTextColor(pal.textSecondary)
                    setPadding(dp(4), dp(10), dp(4), 0)
                })
            }
            relatedContainer.addView(ipSection)
            relatedContainer.addView(cloudSection)

            // Related settings only (Param, 2026-12-30): each
            // connection's section shows only while it is viewed.
            fun modeSection(key: ConnectionModeSelection.ModeSection): LinearLayout {
                val section = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                }
                sectionViews[key] = section
                relatedContainer.addView(section)
                return section
            }
            val paramSection = modeSection(
                ConnectionModeSelection.ModeSection.PARAM_CONNECT)
            buildParamConnectSection(paramSection, pal, client)
            val paramBleSection = modeSection(
                ConnectionModeSelection.ModeSection.PARAM_BLE)
            paramBleSection.addView(createSectionHeader(
                "PARAM BLE", pal))
            paramBleSection.addView(TextView(activity).apply {
                text = "Param BLE client is not built yet \u2014 the " +
                    "toggle above records enablement only, no fake " +
                    "connection. Watcher data today comes via Param " +
                    "Local / Param Connect."
                dpText(12.5f)
                setTextColor(pal.textSecondary)
                setPadding(dp(4), dp(6), dp(4), 0)
            })
            modeSection(ConnectionModeSelection.ModeSection.COMMA_CONNECT)
            val btSection = modeSection(ConnectionModeSelection.ModeSection.BLUETOOTH)
            btSection.addView(createSectionHeader("BLUETOOTH BRIDGE", pal))
            val btStatus = TextView(activity).apply {
                text = "${NavStateManager.bleStatus} · " +
                    if (BleBridgeClient.hasPairingKey(activity)) "Key saved" else "No key"
                dpText(12.5f)
                setTextColor(pal.textSecondary)
                setPadding(dp(4), 0, 0, dp(6))
            }
            btSection.addView(btStatus)
            buildBluetoothSection(btSection, pal, client) { dialog.dismiss() }

            val cloudRelated = modeSection(ConnectionModeSelection.ModeSection.CLOUD)
            cloudRelated.addView(createSectionHeader("GALAXY CLOUD & WEB", pal))
            buildGalaxySection(cloudRelated, pal, client, onUpdated, embedded = true) { dialog.dismiss() }
            cloudRelated.addView(createSectionHeader("OPEN GALAXY", pal))
            val openCard = createGroupCard(pal)
            openCard.addView(
                createSettingsRow(
                    iconKind = SettingsIconView.Kind.CLOUD,
                    title = "Galaxy over Cloud",
                    subtitle = "Web console through galaxy.firestar.link",
                    pal = pal
                ) {
                    dialog.dismiss()
                    openGalaxyCloud(client)
                }
            )
            cloudRelated.addView(openCard)
            btSection.addView(createSectionHeader("OPEN GALAXY", pal))
            btSection.addView(createSettingsRow(
                iconKind = SettingsIconView.Kind.BLUETOOTH,
                title = "Galaxy over Bluetooth",
                subtitle = "Web console through the BLE bridge",
                pal = pal
            ) {
                dialog.dismiss()
                openGalaxyWeb(client)
            })
            val localSection = modeSection(ConnectionModeSelection.ModeSection.LOCAL)
            localSection.addView(createSectionHeader("OPEN GALAXY", pal))
            localSection.addView(createSettingsRow(
                iconKind = SettingsIconView.Kind.WIFI_LINK,
                title = "Galaxy over Local network",
                subtitle = "Web console at the comma's LAN address",
                pal = pal
            ) {
                dialog.dismiss()
                openGalaxyLocal(client)
            })
            refreshRelated()

            val actionsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(16), 0, 0)
            }
            actionsRow.addView(createTonalButton("Close", pal) { dialog.dismiss() }.apply {
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, 0, dp(10), 0) }
            })
            actionsRow.addView(
                createPrimaryButton("Save IP / URL", pal) {
                val ip = ipInput.text.toString().trim()
                val url = cloudInput.text.toString().trim()
                val changed = ip != currentIp ||
                    (url.isNotEmpty() && url != currentCloudUrl)
                val ipValid = ip.isEmpty() ||
                    (ip.contains('.') && ip.matches(Regex(
                        "^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$")) &&
                        !ip.contains(".."))
                val urlValid = url.isEmpty() || (
                    url.startsWith("https://", ignoreCase = true) &&
                    !url.substringAfter("://")
                        .substringBefore('/').contains('@') &&
                    GalaxyCloudHost.isCloudEndpoint(url))
                if (!ipValid || !urlValid) {
                    Toast.makeText(activity.applicationContext,
                        "Check the IP / URL \u2014 IP is a LAN " +
                            "address, URL is your " +
                            "galaxy.firestar.link link",
                        Toast.LENGTH_LONG).show()
                    return@createPrimaryButton
                }
                val c = client
                if (changed && c == null) {
                    Toast.makeText(activity.applicationContext,
                        "App is still starting \u2014 try again",
                        Toast.LENGTH_SHORT).show()
                    return@createPrimaryButton
                }
                try {
                    if (ip != currentIp) {
                        // Blank clears back to auto-scan.
                        c?.saveUserLocalIp(ip.ifEmpty { null })
                    }
                    if (url.isNotEmpty() && url != currentCloudUrl) {
                        c?.saveGalaxyCloudBase("https://" + url.substring(8))
                    }
                } catch (e: Exception) {
                    Log.e("SettingsDialogs",
                        "endpoint save failed", e)
                    Toast.makeText(activity.applicationContext,
                        "Save failed: " +
                            (e.message ?: "unknown error"),
                        Toast.LENGTH_LONG).show()
                    return@createPrimaryButton
                }
                dialog.dismiss()
            })
            body.addView(actionsRow)
            // Drag/toggle persist immediately; parent summary
            // refreshes however the sheet is closed.
            dialog.setOnDismissListener { onUpdated() }
            showDialogSafely(dialog)
        }
    }


    fun showBluetoothDialog(client: CommaClient? = null) {
        val hasKey = BleBridgeClient.hasPairingKey(activity)
        val statusSub = "${NavStateManager.bleStatus} · ${if (hasKey) "Key saved" else "No key"}"
        val (dialog, body, pal) = createM3Dialog("Bluetooth bridge", statusSub)
        buildBluetoothSection(body, pal, client) { dialog.dismiss() }
        showDialogSafely(dialog)
    }

    /**
     * The Bluetooth bridge controls, shared by the standalone dialog
     * and the Connection hub (Addendum 119). [dismiss] closes the
     * hosting dialog after a successful Save.
     */
    private fun buildBluetoothSection(
        body: LinearLayout,
        pal: M3Palette,
        client: CommaClient?,
        dismiss: () -> Unit
    ) {
        val hasKey = BleBridgeClient.hasPairingKey(activity)
        val savedHex = BleBridgeClient.savedKeyHex(activity)

        val input = createInputBox(savedHex ?: "", "Pairing JSON or 64-char hex key", pal, isPassword = true)
        body.addView(input)

        // I-18: saved address or the generic hotspot gateway,
        // never a personal LAN address.
        val commaIp = client?.commaIp ?: activity.getSharedPreferences("comma_client", Context.MODE_PRIVATE)
            .getString("comma_ip", null) ?: GalaxyLinks.HOTSPOT_GATEWAY

        val btControlRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(4))
        }
        btControlRow.addView(createTonalButton("Bluetooth ON", pal) {
            Toast.makeText(activity, "Turning Comma Bluetooth ON...", Toast.LENGTH_SHORT).show()
            Thread {
                val ok = LanPairing.setBluetoothPower(commaIp, true)
                activity.runOnUiThread {
                    Toast.makeText(activity, if (ok) "Comma Bluetooth turned ON" else "Could not reach Comma over Wi-Fi", Toast.LENGTH_SHORT).show()
                }
            }.start()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(6), 0)
            }
        })

        btControlRow.addView(createTonalButton("Bluetooth OFF", pal) {
            Toast.makeText(activity, "Turning Comma Bluetooth OFF...", Toast.LENGTH_SHORT).show()
            Thread {
                val ok = LanPairing.setBluetoothPower(commaIp, false)
                activity.runOnUiThread {
                    Toast.makeText(activity, if (ok) "Comma Bluetooth turned OFF" else "Could not reach Comma over Wi-Fi", Toast.LENGTH_SHORT).show()
                }
            }.start()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(6), 0)
            }
        })

        btControlRow.addView(createTonalButton("Pair phone", pal) {
            ensureBluetoothPermission("so ParamAuto can pair with your comma over Bluetooth.") {
                Toast.makeText(activity, "Opening Comma pairing window...", Toast.LENGTH_SHORT).show()
                Thread {
                    val opened = LanPairing.openPairingWindow(commaIp)
                    activity.runOnUiThread {
                        if (opened) {
                            Toast.makeText(activity, "Pairing window open (120s) · claiming key...", Toast.LENGTH_SHORT).show()
                        }
                    }
                    val key = BleBridgeClient.fetchAndSaveKeyFromComma(activity, commaIp)
                    activity.runOnUiThread {
                        if (!key.isNullOrBlank()) {
                            input.setText(key)
                            Toast.makeText(activity, "Paired! Key fetched and saved", Toast.LENGTH_SHORT).show()
                        } else if (!opened) {
                            Toast.makeText(activity, "Could not reach Comma over Wi-Fi", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(activity, "Pairing window open on Comma, but BLE claim timed out", Toast.LENGTH_SHORT).show()
                        }
                    }
                }.start()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        body.addView(btControlRow)

        val fetchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
        }
        fetchRow.addView(createTonalButton("Fetch key from car Wi-Fi", pal) {
            ensureBluetoothPermission("so ParamAuto can fetch the Bluetooth key from your comma.") {
                Toast.makeText(activity, "Fetching key from car...", Toast.LENGTH_SHORT).show()
                Thread {
                    val key = BleBridgeClient.fetchAndSaveKeyFromComma(activity, commaIp)
                    activity.runOnUiThread {
                        if (!key.isNullOrBlank()) {
                            input.setText(key)
                            Toast.makeText(activity, "Key fetched and saved", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(activity, "Could not fetch key over Wi-Fi", Toast.LENGTH_SHORT).show()
                        }
                    }
                }.start()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(8), 0)
            }
        })

        fetchRow.addView(createTonalButton("Clear key", pal) {
            BleBridgeClient.saveKeyHex(activity, null)
            BleBridgeClient.getSharedClient(activity).disconnect()
            NavStateManager.setBleStatus("Off")
            input.setText("")
            Toast.makeText(activity, "Pairing key cleared", Toast.LENGTH_SHORT).show()
        })
        body.addView(fetchRow)

        fun saveEnteredKey(): Boolean {
            val entered = input.text.toString().trim()
            if (entered.isEmpty()) return hasKey
            return try {
                val key = GalaxyBle.parsePairingKey(entered)
                BleBridgeClient.saveKeyHex(activity, GalaxyBle.bytesToHex(key))
                true
            } catch (e: Exception) {
                Toast.makeText(activity, e.message ?: "Invalid pairing key", Toast.LENGTH_LONG).show()
                false
            }
        }

        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(14), 0, 0)
        }
        actionsRow.addView(createTonalButton("Test link", pal) {
            if (saveEnteredKey()) {
                ensureBluetoothPermission("so ParamAuto can test the direct Bluetooth bridge between this phone and your comma.") {
                    Toast.makeText(activity, "Testing Bluetooth bridge...", Toast.LENGTH_SHORT).show()
                    Thread {
                        val bleClient = BleBridgeClient.getSharedClient(activity)
                        try {
                            val health = bleClient.connectAndHealth()
                            activity.runOnUiThread {
                                Toast.makeText(
                                    activity,
                                    "Connected · protocol ${health.optInt("protocol")}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        } catch (e: Exception) {
                            NavStateManager.setBleStatus("Failed: ${e.message}")
                            activity.runOnUiThread {
                                Toast.makeText(activity, "Bluetooth failed: ${e.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }.start()
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, 0, dp(10), 0) }
        })

        actionsRow.addView(createPrimaryButton("Save", pal) {
            if (saveEnteredKey()) {
                NavStateManager.setBleStatus("Paired (key saved)")
                dismiss()
            }
        })
        body.addView(actionsRow)
    }

    fun showGalaxySessionDialog(client: CommaClient?, onUpdated: () -> Unit) {
        val (dialog, body, pal) = createM3Dialog("Galaxy Cloud & Web", "App Key pairing and web console")
        buildGalaxySection(body, pal, client, onUpdated, embedded = false) { dialog.dismiss() }
        showDialogSafely(dialog)
    }

    /**
     * The Galaxy Cloud & Web controls, shared by the standalone
     * dialog and the Connection hub (Addendum 119). Embedded in the
     * hub, the web-console button and the Cancel/Save row drop out —
     * the hub supplies its own Open Galaxy buttons, and the URL gets
     * a Save button that does not close the hub.
     */
    private fun buildGalaxySection(
        body: LinearLayout,
        pal: M3Palette,
        client: CommaClient?,
        onUpdated: () -> Unit,
        embedded: Boolean,
        dismiss: () -> Unit
    ) {
        val pairStatus = TextView(activity).apply {
            text = if (client?.isGalaxyPaired() == true) {
                "App Key: paired (no password needed)"
            } else {
                "App Key: not paired - open the app once on the comma's Wi-Fi / hotspot and it pairs automatically"
            }
            dpText(12.5f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), 0, 0, dp(6))
        }
        body.addView(pairStatus)
        if (client?.isGalaxyPaired() == true) {
            body.addView(createTonalButton("Unpair", pal) {
                client.unpairGalaxy()
                pairStatus.text = "App Key: not paired - open the app once on the comma's Wi-Fi / hotspot and it pairs automatically"
                onUpdated()
            })
        }

        val urlLabel = TextView(activity).apply {
            text = "Galaxy Cloud URL (auto-grabbed on Wi-Fi)"
            dpText(12.5f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(12), 0, dp(6))
        }
        body.addView(urlLabel)
        val currentCloudUrl = client?.getGalaxyCloudBase() ?: CommaClient.DEFAULT_GALAXY_URL
        val urlInput = createInputBox(currentCloudUrl, "https://galaxy.firestar.link/<slug>", pal)
        body.addView(urlInput)

        if (!embedded) {
            val webBtn = createTonalButton("Open Galaxy web console", pal) {
                dismiss()
                openGalaxyWeb(client)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(0, dp(12), 0, 0)
                }
            }
            body.addView(webBtn)

            val actionsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(16), 0, 0)
            }
            actionsRow.addView(createTonalButton("Cancel", pal) { dismiss() }.apply {
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, 0, dp(10), 0) }
            })
            actionsRow.addView(createPrimaryButton("Save", pal) {
                val enteredUrl = urlInput.text.toString().trim()
                if (enteredUrl.isNotEmpty()) {
                    client?.saveGalaxyCloudBase(enteredUrl)
                }
                onUpdated()
                dismiss()
            })
            body.addView(actionsRow)
        } else {
            body.addView(createPrimaryButton("Save Galaxy URL", pal) {
                val enteredUrl = urlInput.text.toString().trim()
                if (enteredUrl.isNotEmpty()) {
                    client?.saveGalaxyCloudBase(enteredUrl)
                }
                onUpdated()
                Toast.makeText(activity, "Galaxy URL saved", Toast.LENGTH_SHORT).show()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(0, dp(12), 0, 0)
                }
            })
        }
    }

    fun showMapboxTokenDialog(client: CommaClient?, onUpdated: () -> Unit) {
        val (dialog, body, pal) = createM3Dialog(
            "Maps & offline data",
            "Offline map pack — keys live in Map providers"
        )

        val offlineBtn = createTonalButton("Download Phoenix metro offline map", pal) {
            dialog.dismiss()
            downloadOfflinePhoenixMap()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, 0, 0, dp(14))
            }
        }
        body.addView(offlineBtn)

        // The Mapbox token and Google key fields moved to Settings
        // -> Map keys & usage (Param, 2026-11-20), where each
        // provider tab also shows usage — or setup instructions when
        // no key is saved yet.
        val note = TextView(activity).apply {
            text = "Map keys moved: the Mapbox token and the Google " +
                "keys now live in Map providers, with usage and " +
                "setup instructions."
            dpText(13.5f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(2), dp(4), dp(6))
        }
        body.addView(note)

        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(10), 0, 0)
        }
        actionsRow.addView(createTonalButton("Done", pal) { dialog.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, 0, dp(10), 0) }
        })
        actionsRow.addView(createPrimaryButton("Map keys & usage", pal) {
            dialog.dismiss()
            showMapKeysDialog(client, onUpdated)
        })
        body.addView(actionsRow)
        showDialogSafely(dialog)
    }

    fun showUsageCountersDialog() {
        val snapshot = UsageCounters.snapshot()
        val tileCount = CommaTileDiskCache.getCachedTileCount()
        val tileMb = CommaTileDiskCache.getCacheSizeBytes() / (1024 * 1024)
        val (dialog, body, pal) = createM3Dialog("Data & cache usage", "Monthly API calls and local map storage")

        val cacheCard = createGroupCard(pal)
        val cacheStats = listOf(
            "Cached map tiles" to "$tileCount ($tileMb MB)",
            "Disk cache hits" to "${CommaTileDiskCache.hitCount.get()}",
            "Network tile fetches" to "${CommaTileDiskCache.missCount.get()}"
        )
        cacheStats.forEachIndexed { idx, (label, value) ->
            if (idx > 0) cacheCard.addView(createDivider(pal))
            cacheCard.addView(createKeyValueRow(label, value, pal))
        }
        body.addView(cacheCard)

        body.addView(createSectionHeader("MONTHLY REQUESTS", pal))
        val apiCard = createGroupCard(pal)
        val labels = listOf(
            UsageCounters.MAPBOX_SUGGEST to "Mapbox search",
            UsageCounters.MAPBOX_DIRECTIONS to "Mapbox routes",
            UsageCounters.PHOTON_SEARCH to "Photon search (free)",
            UsageCounters.OSRM_DIRECTIONS to "OSRM routes (free)",
            UsageCounters.SYSTEM_MONITOR to "System Monitor (12V)",
            UsageCounters.GALAXY_POLL to "Galaxy status polls"
        )
        labels.forEachIndexed { idx, (key, label) ->
            if (idx > 0) apiCard.addView(createDivider(pal))
            apiCard.addView(createKeyValueRow(label, "${snapshot[key] ?: 0L}", pal))
        }
        body.addView(apiCard)

        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(14), 0, 0)
        }
        actionsRow.addView(createTonalButton("Reset counters", pal) {
            UsageCounters.reset()
            dialog.dismiss()
            showUsageCountersDialog()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, 0, dp(10), 0) }
        })
        actionsRow.addView(createPrimaryButton("Done", pal) { dialog.dismiss() })
        body.addView(actionsRow)
        showDialogSafely(dialog)
    }

    private fun createKeyValueRow(label: String, value: String, pal: M3Palette): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addView(TextView(activity).apply {
                text = label
                dpText(14f)
                setTextColor(pal.textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(activity).apply {
                text = value
                dpText(14f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(pal.textSecondary)
            })
        }
    }

    /**
     * A slim usage bar for a real quantity (Addendum 121): the
     * filled fraction of a monthly allowance — blue under the 95%
     * switch line, amber at/above it. Only ever built from a
     * measured Budget fraction; never decorative.
     */
    private fun createUsageBar(fraction: Double, pal: M3Palette): LinearLayout {
        val clamped = fraction.coerceIn(0.0, 1.0)
        val fillColor = if (clamped >= 0.95) pal.accentAmber else pal.accentBlue
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(4)
            ).apply { setMargins(dp(16), 0, dp(16), dp(10)) }
            background = HudOverlay.makeCardBg(activity, pal.inputBg, 2)
            addView(View(activity).apply {
                background = HudOverlay.makeCardBg(activity, fillColor, 2)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT,
                    (clamped * 1000).toFloat()
                )
            })
            addView(View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT,
                    ((1.0 - clamped) * 1000).toFloat()
                )
            })
        }
    }

    fun downloadOfflinePhoenixMap() {
        Toast.makeText(activity, "Downloading offline Phoenix map...", Toast.LENGTH_SHORT).show()
        var lastToastedQuarter = 0
        OfflineTiles.downloadPhoenixMetro(
            activity,
            ThemeManager.getDayStyleUrl(),
            onProgress = { percent ->
                activity.runOnUiThread {
                    val quarter = percent / 25
                    if (quarter in 1..3 && quarter > lastToastedQuarter) {
                        lastToastedQuarter = quarter
                        Toast.makeText(activity, "Offline map: $percent%", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onComplete = { _, message ->
                activity.runOnUiThread {
                    Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    /**
     * Wi-Fi networks (Param, 2026-11-19): the comma's Galaxy Networks
     * page brought into Settings — saved Wi-Fi networks in priority
     * order with their per-network choices, scan + join (including
     * hidden networks), the Wi-Fi/cellular preference, the cellular
     * data switch and the hotspot-pause choice. Every change is one
     * POST to /api/galaxy/networks via
     * [NavigationManager.applyNetworksActionSg]; the comma locks
     * changes unless parked (the snapshot's editable flag) and its
     * error text is surfaced verbatim. See [GalaxyNetworks] for the
     * pinned contract.
     */
    fun showNetworksDialog(
        client: CommaClient?,
        onUpdated: () -> Unit,
        onDismiss: (() -> Unit)? = null
    ) {
        val (dialog, body, pal) = createM3Dialog(
            "Wi-Fi networks",
            "Saved Wi-Fi, cellular data & link preference on the comma"
        )
        val endpoint = client?.getEffectiveNavigationEndpoint()
        val baseUrl = SgGalaxyClient.baseUrlFor(endpoint ?: GalaxyLinks.HOTSPOT_GATEWAY)
        val navManager = NavigationManager()
        val joinPollHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var forgetArmedUuid: String? = null
        var lastNetworks: GalaxyNetworks? = null
        var hotspotState: HotspotState? = null
        val hsClient = SgGalaxyClient(baseUrl)

        val statusLine = TextView(activity).apply {
            dpText(13f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(12), dp(4), 0)
        }
        body.addView(statusLine)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(content)

        fun noteView(text: String): TextView = TextView(activity).apply {
            this.text = text
            dpText(13.5f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }

        lateinit var render: (GalaxyNetworks) -> Unit

        // One action round-trip: busy text in the status line, the
        // comma's fresh snapshot re-rendered on success, its own error
        // text on failure (re-rendering the last known state too, so a
        // rejected switch snaps back instead of lying).
        fun runAction(actionBody: JSONObject, busyText: String, successText: String?) {
            statusLine.text = busyText
            Thread {
                val result = navManager.applyNetworksActionSg(baseUrl, actionBody)
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (result.code == 200 && result.state != null) {
                        statusLine.text = ""
                        forgetArmedUuid = null
                        if (successText != null) {
                            Toast.makeText(
                                activity, successText, Toast.LENGTH_SHORT
                            ).show()
                        }
                        onUpdated()
                        render(result.state)
                    } else {
                        statusLine.text = result.error
                            ?: "Comma answered HTTP ${result.code}"
                        NavStateManager.commaNetworks?.let { render(it) }
                    }
                }
            }.start()
        }

        fun pickFromList(
            title: String,
            options: List<String>,
            current: String,
            onPick: (String) -> Unit
        ) {
            showSheetListPicker(title, options, current, onPick = onPick)
        }

        fun promptJoin(fixedSsid: String?, hidden: Boolean) {
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            val ssidInput = if (hidden) {
                createInputBox("", "Network name (SSID)", pal).also {
                    container.addView(it)
                }
            } else {
                null
            }
            val passwordInput = createInputBox(
                "",
                if (hidden) {
                    "Password (blank if open)"
                } else {
                    "Password · 8–64 characters"
                },
                pal, isPassword = true
            )
            container.addView(passwordInput)
            showSheetConfirm(
                title = if (hidden) "Join hidden network" else "Join $fixedSsid",
                message = "Joining pauses the Galaxy hotspot for up to 30 " +
                    "seconds. If your phone is on it, it reconnects " +
                    "afterwards.",
                positiveLabel = "Join",
                content = container,
                onPositive = {
                    val ssid = if (hidden) {
                        ssidInput?.text?.toString()?.trim() ?: ""
                    } else {
                        fixedSsid ?: ""
                    }
                    val password = passwordInput.text.toString()
                    when {
                        !GalaxyNetworks.isValidSsid(ssid) ->
                            statusLine.text =
                                "Enter a network name (1–64 characters)."
                        !GalaxyNetworks.isValidPassword(password) ->
                            statusLine.text =
                                "Enter an 8–64 character password, or " +
                                    "leave it blank for an open network."
                        else -> runAction(
                            GalaxyNetworks.joinAction(ssid, password, hidden),
                            "Joining $ssid…",
                            null
                        )
                    }
                }
            )
        }

        fun refresh(showLoading: Boolean) {
            if (showLoading) {
                content.removeAllViews()
                content.addView(noteView("Loading network settings…"))
            }
            Thread {
                val state = navManager.fetchNetworksSg(baseUrl)
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (state != null) {
                        render(state)
                    } else if (showLoading) {
                        content.removeAllViews()
                        content.addView(
                            noteView(
                                "Couldn't read network settings from the " +
                                    "comma. It may not run a StarPilot " +
                                    "build with the Networks page yet, or " +
                                    "the connection dropped."
                            )
                        )
                    }
                }
            }.start()
        }

        // Galaxy hotspot (moved into this page from the Settings
        // CONNECTION card, Param, 2026-11-20): the toggle POSTs the
        // revision-checked payload, then trusts the re-read state,
        // never the request — the same receipt discipline the old
        // Settings row used.
        fun toggleHotspot() {
            val current = hotspotState
            val payload = current?.togglePayload()
            if (current == null || payload == null) {
                statusLine.text =
                    "Hotspot state isn't available yet — check the connection"
                return
            }
            statusLine.text = "Changing the hotspot…"
            Thread {
                val (code, resp) = hsClient.postHotspot(payload)
                val confirmed = if (code in 200..299) {
                    HotspotState.parse(hsClient.fetchHotspot())
                        ?: HotspotState.parse(resp)
                } else {
                    null
                }
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (code in 200..299) {
                        if (confirmed != null) hotspotState = confirmed
                        statusLine.text = ""
                        Toast.makeText(
                            activity,
                            confirmed?.label() ?: "Hotspot updated",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        statusLine.text =
                            resp?.optString("error", "")?.ifEmpty { null }
                                ?: "Hotspot change failed — HTTP $code"
                    }
                    lastNetworks?.let { render(it) }
                }
            }.start()
        }

        fun refreshHotspot() {
            Thread {
                val fetched = HotspotState.parse(hsClient.fetchHotspot())
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (fetched != null && fetched != hotspotState) {
                        hotspotState = fetched
                        lastNetworks?.let { render(it) }
                    }
                }
            }.start()
        }

        render = { state ->
            content.removeAllViews()
            lastNetworks = state
            val editable = state.editable

            if (!editable) {
                content.addView(
                    noteView(
                        "Park before changing network settings — the " +
                            "comma locks changes while driving. Everything " +
                            "here stays viewable."
                    )
                )
                content.addView(createTonalButton(
                    "Force offroad to edit", pal
                ) {
                    promptForceOffroad(
                        client, "change network settings",
                        onDeclined = {},
                        retry = { refresh(true) }
                    )
                })
            }

            state.lastJoin?.let { join ->
                content.addView(
                    noteView(
                        when (join.state) {
                            "joining" ->
                                "Joining ${join.ssid}… The Galaxy hotspot " +
                                    "pauses briefly; your phone should " +
                                    "reconnect on its own."
                            "joined" -> "Joined ${join.ssid}."
                            else ->
                                "Couldn't join ${join.ssid}. ${join.error}"
                        }
                    )
                )
                if (join.state == "joining") {
                    joinPollHandler.postDelayed({
                        if (dialog.isShowing) refresh(false)
                    }, 3000)
                }
            }

            // ---- Connection: current link, preference, cellular ----
            content.addView(createSectionHeader("CONNECTION", pal))
            val connCard = createGroupCard(pal)
            val linkText = GalaxyNetworks.linkLabel(state.link) +
                if (state.linkChangedAt > 0) {
                    " · since " + java.text.SimpleDateFormat(
                        "h:mm a", java.util.Locale.US
                    ).format(
                        java.util.Date((state.linkChangedAt * 1000).toLong())
                    )
                } else {
                    ""
                }
            connCard.addView(createKeyValueRow("Current link", linkText, pal))
            connCard.addView(createDivider(pal))
            connCard.addView(
                createSettingsRow(
                    iconKind = SettingsIconView.Kind.WIFI_LINK,
                    title = "Prefer",
                    subtitle = "Used when both are available; apps " +
                        "reconnect automatically",
                    badgeText = GalaxyNetworks.preferLabel(state.prefer),
                    badgeActive = true,
                    pal = pal
                ) {
                    if (!editable) {
                        statusLine.text =
                            "Park before changing network settings."
                    } else {
                        pickFromList(
                            "Prefer",
                            listOf("Wi-Fi", "Cellular"),
                            GalaxyNetworks.preferLabel(state.prefer)
                        ) { picked ->
                            runAction(
                                GalaxyNetworks.preferAction(
                                    if (picked == "Cellular") {
                                        GalaxyNetworks.PREFER_CELLULAR
                                    } else {
                                        GalaxyNetworks.PREFER_WIFI
                                    }
                                ),
                                "Saving the link preference…",
                                "Saved on the comma"
                            )
                        }
                    }
                }
            )
            connCard.addView(createDivider(pal))
            if (editable) {
                connCard.addView(
                    createSwitchRow(
                        iconKind = SettingsIconView.Kind.CLOUD,
                        title = "Cellular data",
                        subtitle = state.cellularDetail(),
                        initialChecked = state.cellularEnabled,
                        pal = pal,
                        subtitleMaxLines = 2
                    ) { checked ->
                        runAction(
                            GalaxyNetworks.cellularAction(checked),
                            "Saving cellular data…",
                            "Saved on the comma"
                        )
                    }
                )
            } else {
                connCard.addView(
                    createSettingsRow(
                        iconKind = SettingsIconView.Kind.CLOUD,
                        title = "Cellular data",
                        subtitle = state.cellularDetail(),
                        badgeText = if (state.cellularEnabled) "On" else "Off",
                        badgeActive = state.cellularEnabled,
                        pal = pal
                    ) {
                        statusLine.text =
                            "Park before changing network settings."
                    }
                )
            }
            content.addView(connCard)

            // ---- Saved Wi-Fi networks, in priority order ----
            content.addView(createSectionHeader("SAVED WI-FI NETWORKS", pal))
            if (state.networks.isEmpty()) {
                content.addView(
                    noteView(
                        "No saved Wi-Fi networks yet. Scan for nearby " +
                            "networks below to join one."
                    )
                )
            } else {
                content.addView(
                    noteView("Joined in priority order when in range.")
                )
                state.networks.forEachIndexed { index, network ->
                    val card = createGroupCard(pal)
                    val header = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(16), dp(10), dp(8), dp(10))
                    }
                    val headerText = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                        )
                    }
                    headerText.addView(TextView(activity).apply {
                        text = "${index + 1}. ${network.name}"
                        dpText(15f)
                        typeface = Typeface.create(
                            "sans-serif-medium", Typeface.NORMAL
                        )
                        setTextColor(pal.textPrimary)
                        setSingleLine(true)
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    headerText.addView(TextView(activity).apply {
                        text = GalaxyNetworks.networkSummary(network)
                        dpText(12.5f)
                        setTextColor(pal.textSecondary)
                    })
                    header.addView(headerText)
                    if (editable && state.networks.size > 1) {
                        if (index > 0) {
                            header.addView(
                                createTonalButton("↑", pal) {
                                    val uuids = GalaxyNetworks.reorderedUuids(
                                        state.networks, index, -1
                                    )
                                    if (uuids != null) {
                                        runAction(
                                            GalaxyNetworks.orderAction(uuids),
                                            "Reordering networks…",
                                            "Saved on the comma"
                                        )
                                    }
                                }
                            )
                        }
                        if (index < state.networks.size - 1) {
                            header.addView(
                                createTonalButton("↓", pal) {
                                    val uuids = GalaxyNetworks.reorderedUuids(
                                        state.networks, index, 1
                                    )
                                    if (uuids != null) {
                                        runAction(
                                            GalaxyNetworks.orderAction(uuids),
                                            "Reordering networks…",
                                            "Saved on the comma"
                                        )
                                    }
                                }
                            )
                        }
                    }
                    card.addView(header)
                    card.addView(createDivider(pal))
                    if (editable) {
                        card.addView(
                            createSwitchRow(
                                iconKind = SettingsIconView.Kind.WIFI_LINK,
                                title = "Join automatically",
                                subtitle = "Join this network when in range",
                                initialChecked = network.autoJoin,
                                pal = pal
                            ) { checked ->
                                runAction(
                                    GalaxyNetworks.networkBoolAction(
                                        network.uuid, "autoJoin", checked
                                    ),
                                    "Saving ${network.name}…",
                                    "Saved on the comma"
                                )
                            }
                        )
                    } else {
                        card.addView(
                            createSettingsRow(
                                iconKind = SettingsIconView.Kind.WIFI_LINK,
                                title = "Join automatically",
                                subtitle = "Join this network when in range",
                                badgeText = if (network.autoJoin) "On" else "Off",
                                badgeActive = network.autoJoin,
                                pal = pal
                            ) {
                                statusLine.text =
                                    "Park before changing network settings."
                            }
                        )
                    }
                    card.addView(createDivider(pal))
                    val drivingRow = if (editable) {
                        createSwitchRow(
                            iconKind = SettingsIconView.Kind.TUNE,
                            title = "Join while StarPort is on",
                            subtitle = "When off, stays on the current " +
                                "connection until the drive ends",
                            initialChecked = network.whileDriving,
                            pal = pal,
                            subtitleMaxLines = 2
                        ) { checked ->
                            runAction(
                                GalaxyNetworks.networkBoolAction(
                                    network.uuid, "whileDriving", checked
                                ),
                                "Saving ${network.name}…",
                                "Saved on the comma"
                            )
                        }
                    } else {
                        createSettingsRow(
                            iconKind = SettingsIconView.Kind.TUNE,
                            title = "Join while StarPort is on",
                            subtitle = "When off, stays on the current " +
                                "connection until the drive ends",
                            badgeText = if (network.whileDriving) "On" else "Off",
                            badgeActive = network.whileDriving,
                            pal = pal
                        ) {
                            statusLine.text =
                                "Park before changing network settings."
                        }
                    }
                    if (editable && !network.autoJoin) {
                        drivingRow.alpha = 0.45f
                        drivingRow.isClickable = false
                    }
                    card.addView(drivingRow)
                    card.addView(createDivider(pal))
                    card.addView(
                        createSettingsRow(
                            iconKind = SettingsIconView.Kind.MAP,
                            title = "Data limit",
                            subtitle = "Metered networks skip large uploads",
                            badgeText = network.metered,
                            badgeActive = true,
                            pal = pal
                        ) {
                            if (!editable) {
                                statusLine.text =
                                    "Park before changing network settings."
                            } else {
                                pickFromList(
                                    "Data limit",
                                    GalaxyNetworks.METERED_OPTIONS,
                                    network.metered
                                ) { picked ->
                                    runAction(
                                        GalaxyNetworks.networkMeteredAction(
                                            network.uuid, picked
                                        ),
                                        "Saving ${network.name}…",
                                        "Saved on the comma"
                                    )
                                }
                            }
                        }
                    )
                    if (editable) {
                        card.addView(createDivider(pal))
                        val actions = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.END
                            setPadding(dp(12), dp(10), dp(12), dp(10))
                        }
                        if (!network.connected && network.signal != null) {
                            actions.addView(
                                createTonalButton("Connect", pal) {
                                    runAction(
                                        GalaxyNetworks.connectAction(
                                            network.uuid
                                        ),
                                        "Connecting to ${network.name}…",
                                        null
                                    )
                                }.apply {
                                    layoutParams = LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams.WRAP_CONTENT,
                                        ViewGroup.LayoutParams.WRAP_CONTENT
                                    ).apply { setMargins(0, 0, dp(10), 0) }
                                }
                            )
                        }
                        val armed = forgetArmedUuid == network.uuid
                        actions.addView(
                            createTonalButton(
                                if (armed) "Confirm forget" else "Forget",
                                pal
                            ) {
                                if (!armed) {
                                    forgetArmedUuid = network.uuid
                                    statusLine.text =
                                        if (network.connected) {
                                            "The comma will leave " +
                                                "${network.name} now. Tap " +
                                                "Confirm forget to go ahead."
                                        } else {
                                            "Tap Confirm forget to remove " +
                                                "${network.name} from the comma."
                                        }
                                    render(state)
                                } else {
                                    runAction(
                                        GalaxyNetworks.forgetAction(
                                            network.uuid
                                        ),
                                        "Forgetting ${network.name}…",
                                        "Removed from the comma"
                                    )
                                }
                            }
                        )
                        card.addView(actions)
                    }
                    content.addView(card)
                }
            }
            if (editable) {
                content.addView(
                    createSwitchRow(
                        iconKind = SettingsIconView.Kind.TUNE,
                        title = "Pause Galaxy hotspot while joining Wi-Fi",
                        subtitle = "Briefly pauses the hotspot during a " +
                            "drive so joining Wi-Fi does not disturb " +
                            "StarPort",
                        initialChecked = state.pauseHotspot,
                        pal = pal,
                        subtitleMaxLines = 2
                    ) { checked ->
                        runAction(
                            GalaxyNetworks.pauseHotspotAction(checked),
                            "Saving the hotspot choice…",
                            "Saved on the comma"
                        )
                    }
                )
            } else {
                content.addView(
                    createSettingsRow(
                        iconKind = SettingsIconView.Kind.TUNE,
                        title = "Pause Galaxy hotspot while joining Wi-Fi",
                        subtitle = "Briefly pauses the hotspot during a " +
                            "drive so joining Wi-Fi does not disturb " +
                            "StarPort",
                        badgeText = if (state.pauseHotspot) "On" else "Off",
                        badgeActive = state.pauseHotspot,
                        pal = pal
                    ) {
                        statusLine.text =
                            "Park before changing network settings."
                    }
                )
            }

            // ---- Nearby networks: scan + join ----
            content.addView(createSectionHeader("NEARBY NETWORKS", pal))
            if (!editable) {
                content.addView(
                    noteView("Park to scan for and join Wi-Fi networks.")
                )
            } else {
                val scanRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding(0, dp(2), 0, dp(6))
                }
                scanRow.addView(
                    createTonalButton("Scan for networks", pal) {
                        runAction(
                            GalaxyNetworks.scanAction(),
                            "Scanning for nearby Wi-Fi…",
                            null
                        )
                    }
                )
                content.addView(scanRow)
                if (state.available.isEmpty()) {
                    content.addView(
                        noteView(
                            "No new Wi-Fi networks found. Scan to look " +
                                "again."
                        )
                    )
                } else {
                    val nearbyCard = createGroupCard(pal)
                    state.available.forEachIndexed { i, found ->
                        if (i > 0) nearbyCard.addView(createDivider(pal))
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(16), dp(10), dp(8), dp(10))
                        }
                        val texts = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(
                                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                            )
                        }
                        texts.addView(TextView(activity).apply {
                            text = found.ssid
                            dpText(15f)
                            typeface = Typeface.create(
                                "sans-serif-medium", Typeface.NORMAL
                            )
                            setTextColor(pal.textPrimary)
                            setSingleLine(true)
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        texts.addView(TextView(activity).apply {
                            text = "Signal ${found.signal}% · " +
                                when (found.security) {
                                    "open" -> "Open"
                                    "unsupported" ->
                                        "Enterprise Wi-Fi (unsupported)"
                                    else -> "Password required"
                                }
                            dpText(12.5f)
                            setTextColor(pal.textSecondary)
                        })
                        row.addView(texts)
                        if (found.security != "unsupported") {
                            row.addView(
                                createTonalButton("Join", pal) {
                                    if (found.security == "open") {
                                        runAction(
                                            GalaxyNetworks.joinAction(
                                                found.ssid, "", false
                                            ),
                                            "Joining ${found.ssid}…",
                                            null
                                        )
                                    } else {
                                        promptJoin(found.ssid, false)
                                    }
                                }
                            )
                        }
                        nearbyCard.addView(row)
                    }
                    content.addView(nearbyCard)
                }
                val hiddenRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding(0, dp(8), 0, 0)
                }
                hiddenRow.addView(
                    createTonalButton("Join hidden network", pal) {
                        promptJoin(null, true)
                    }
                )
                content.addView(hiddenRow)
            }

            // ---- Galaxy hotspot (moved here from the Settings
            // CONNECTION card, Param, 2026-11-20) ----
            content.addView(createSectionHeader("GALAXY HOTSPOT", pal))
            val hs = hotspotState
            val hsCard = createGroupCard(pal)
            val hsSubtitle = when {
                hs == null ->
                    "State unavailable — check the connection"
                hs.enabled ->
                    "On · ${hs.ssid} — join it from a phone to reach " +
                        "the comma"
                else ->
                    "Off — turn on to reach the comma when there's " +
                        "no Wi-Fi"
            }
            if (hs != null && editable) {
                hsCard.addView(
                    createSwitchRow(
                        iconKind = SettingsIconView.Kind.WIFI_LINK,
                        title = "Galaxy hotspot",
                        subtitle = hsSubtitle,
                        initialChecked = hs.enabled,
                        pal = pal,
                        subtitleMaxLines = 2
                    ) { toggleHotspot() }
                )
            } else {
                hsCard.addView(
                    createSettingsRow(
                        iconKind = SettingsIconView.Kind.WIFI_LINK,
                        title = "Galaxy hotspot",
                        subtitle = hsSubtitle,
                        badgeText = hs?.let {
                            if (it.enabled) "On" else "Off"
                        },
                        badgeActive = hs?.enabled == true,
                        pal = pal
                    ) {
                        if (hs == null) {
                            refreshHotspot()
                        } else {
                            statusLine.text =
                                "Park before changing the Galaxy hotspot."
                        }
                    }
                )
            }
            content.addView(hsCard)
        }

        val cached = NavStateManager.commaNetworks
        if (cached != null) render(cached)
        refresh(cached == null)
        refreshHotspot()
        if (onDismiss != null) {
            dialog.setOnDismissListener { onDismiss() }
        }
        showDialogSafely(dialog)
    }

    /**
     * Map keys & usage (Param, 2026-11-20): one page for the Mapbox
     * and Google keys, replacing the key + usage blocks that lived in
     * Phone Data (Addendum 107) and the phone keys that lived in Maps
     * & offline data. Two tabs, one per provider; a tab shows usage
     * when a key is configured and plain how-to-get-a-key
     * instructions when it is not ([ProviderGuide]). The comma's keys
     * are written through the navigation configure action and the
     * comma's refusals are shown in its own words; the phone's keys
     * save locally. After a comma key change the tab re-renders once
     * the next status snapshot lands, so the Saved state and usage
     * reflect the comma, not the request.
     */
    fun showMapKeysDialog(
        client: CommaClient?,
        onUpdated: () -> Unit,
        initialTab: String = ProviderGuide.TAB_MAPBOX
    ) {
        val (dialog, body, pal) = createM3Dialog(
            "Map keys & usage",
            "Mapbox and Google keys — usage, or how to get one"
        )
        val baseUrl = SgGalaxyClient.baseUrlFor(
            client?.getEffectiveNavigationEndpoint() ?: GalaxyLinks.HOTSPOT_GATEWAY
        )
        var tab = initialTab
        var mapboxDraft: String? = null
        var mapboxStatus: String? = null
        var googleDraft: String? = null
        var googlePhoneDraft: String? = null
        var googleStatus: String? = null
        var googlePhoneStatus: String? = null

        fun fieldLabel(text: String): TextView = TextView(activity).apply {
            this.text = text
            dpText(12.5f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(12), 0, dp(6))
        }

        fun noteView(text: String): TextView = TextView(activity).apply {
            this.text = text
            dpText(13.5f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }

        fun statusView(text: String): TextView = TextView(activity).apply {
            this.text = text
            dpText(13f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(8), dp(4), 0)
        }

        fun actionRow(): LinearLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }

        fun trailingMargin(view: View) {
            view.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, dp(10), 0) }
        }

        // One comma configure round-trip on a worker thread; the
        // callback runs on the UI thread while the dialog is up.
        fun commaPatch(patch: JSONObject, onDone: (Int, String?) -> Unit) {
            Thread {
                val (code, error) = NavigationManager()
                    .configureNavSettingsSg(baseUrl, patch)
                activity.runOnUiThread {
                    if (dialog.isShowing) onDone(code, error)
                }
            }.start()
        }

        val mapboxContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val googleContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        lateinit var renderMapbox: () -> Unit
        lateinit var renderGoogle: () -> Unit
        lateinit var styleTabs: () -> Unit

        fun refreshGoogleSoon() {
            android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed({
                    if (dialog.isShowing) renderGoogle()
                }, 1500)
        }

        renderMapbox = {
            mapboxContent.removeAllViews()
            val savedToken = (client?.mapboxToken
                ?: NavStateManager.mapboxToken)?.takeIf { it.isNotBlank() }
            val card = createGroupCard(pal)
            card.addView(
                createKeyValueRow(
                    "Token",
                    if (savedToken != null) "Saved" else "Not saved",
                    pal
                )
            )
            mapboxContent.addView(card)
            if (ProviderGuide.panelFor(savedToken != null) ==
                ProviderGuide.Panel.USAGE
            ) {
                val mb = NavStateManager.commaNavProviders?.mapboxUsage
                if (mb != null) {
                    mapboxContent.addView(
                        createSectionHeader("USAGE — ON THE COMMA", pal)
                    )
                    val mbCard = createGroupCard(pal)
                    val mbRows = listOfNotNull(
                        mb.searchSessions?.let {
                            Triple("Search sessions", it.label(), it.monthFraction())
                        },
                        mb.geocoding?.let {
                            Triple("Address lookups", it.label(), it.monthFraction())
                        },
                        mb.staticTiles?.let {
                            Triple("Map views", it.label(), it.monthFraction())
                        },
                        mb.directions?.let {
                            Triple("Routes", it.label(), it.monthFraction())
                        }
                    )
                    mbRows.forEachIndexed { idx, (label, value, fraction) ->
                        if (idx > 0) mbCard.addView(createDivider(pal))
                        mbCard.addView(createKeyValueRow(label, value, pal))
                        if (fraction != null) {
                            mbCard.addView(createUsageBar(fraction, pal))
                        }
                    }
                    mapboxContent.addView(mbCard)
                    mapboxContent.addView(
                        noteView(
                            "Counted on the comma for this month (UTC). " +
                                "Each flow stops at 99% of its free " +
                                "allowance; use of the same token " +
                                "elsewhere isn't counted."
                        )
                    )
                } else {
                    mapboxContent.addView(
                        noteView("Usage shows here once the comma reports it.")
                    )
                }
            } else {
                mapboxContent.addView(noteView(ProviderGuide.MAPBOX_STEPS))
            }
            mapboxContent.addView(fieldLabel("Mapbox public token (pk.…)"))
            val input = createInputBox(
                mapboxDraft ?: savedToken ?: "", "pk.…", pal,
                isPassword = true
            )
            mapboxContent.addView(input)
            mapboxStatus?.let { mapboxContent.addView(statusView(it)) }
            val actions = actionRow()
            if (savedToken != null) {
                actions.addView(createTonalButton("Clear", pal) {
                    mapboxDraft = ""
                    client?.setMapboxToken(null)
                    onUpdated()
                    // Always attempt the comma leg (Param, 2026-11-30:
                    // a key entered in the app saves to both homes);
                    // commaPatch surfaces the comma's real answer
                    // instead of a silent phone-only skip.
                    mapboxStatus = "Clearing the token on the comma…"
                    renderMapbox()
                    commaPatch(GoogleNav.tokenPatch("")) { code, error ->
                        mapboxStatus = if (code == 200) {
                            "Cleared on this phone and on the comma."
                        } else {
                            "Cleared on this phone. The comma said: " +
                                (error ?: "HTTP $code")
                        }
                        renderMapbox()
                    }
                }.apply { trailingMargin(this) })
                actions.addView(createTonalButton("🔄", pal) {
                    val saved = client?.mapboxToken?.trim()
                        ?.takeIf { it.isNotEmpty() }
                    if (saved == null) {
                        mapboxStatus =
                            "No token saved on this phone to sync."
                        renderMapbox()
                        return@createTonalButton
                    }
                    mapboxStatus = "Syncing the token to the comma…"
                    renderMapbox()
                    commaPatch(GoogleNav.tokenPatch(saved)) { code, error ->
                        mapboxStatus = if (code == 200) {
                            "Token synced to the comma."
                        } else {
                            "The comma said: " +
                                (error ?: "HTTP $code")
                        }
                        renderMapbox()
                    }
                }.apply { trailingMargin(this) })
            }
            actions.addView(createPrimaryButton("Save token", pal) {
                val entered = input.text.toString().trim()
                if (entered.isEmpty()) {
                    mapboxStatus =
                        "Paste a token first — or Clear to remove the saved one."
                    renderMapbox()
                    return@createPrimaryButton
                }
                mapboxDraft = entered
                client?.setMapboxToken(entered)
                onUpdated()
                // Always attempt the comma leg (Param, 2026-11-30) —
                // see the Clear handler above.
                mapboxStatus = "Saving the token on the comma…"
                renderMapbox()
                commaPatch(GoogleNav.tokenPatch(entered)) { code, error ->
                    mapboxStatus = if (code == 200) {
                        "Saved on this phone and on the comma."
                    } else {
                        "Saved on this phone. The comma said: " +
                            (error ?: "HTTP $code")
                    }
                    renderMapbox()
                }
            })
            mapboxContent.addView(actions)
            mapboxContent.addView(
                noteView(
                    "One token, two homes: it's used on this phone, and " +
                        "saved to the comma for its maps too. Saving on " +
                        "the comma needs the car parked. 🔄 re-sends the " +
                        "saved token to the comma on demand."
                )
            )
        }

        renderGoogle = {
            googleContent.removeAllViews()
            val state = NavStateManager.commaNavProviders
            googleContent.addView(
                createSectionHeader("GOOGLE KEY — ON THE COMMA", pal)
            )
            if (state == null) {
                googleContent.addView(
                    noteView(
                        "This comma hasn't reported provider settings " +
                            "yet. Once it runs the StarPilot build with " +
                            "Google support and ParamAuto has heard a " +
                            "status update from it, the comma's Google " +
                            "key can be set here."
                    )
                )
                googleContent.addView(noteView(ProviderGuide.GOOGLE_STEPS))
            } else {
                val keyCard = createGroupCard(pal)
                keyCard.addView(
                    createKeyValueRow(
                        "Key on comma",
                        if (state.hasGoogleKey) "Saved" else "Not saved",
                        pal
                    )
                )
                googleContent.addView(keyCard)
                if (ProviderGuide.panelFor(state.hasGoogleKey) ==
                    ProviderGuide.Panel.USAGE
                ) {
                    if (state.hasAnyBudget) {
                        googleContent.addView(
                            createSectionHeader("USAGE — ON THE COMMA", pal)
                        )
                        val usageCard = createGroupCard(pal)
                        val usageRows = listOfNotNull(
                            state.mapUsage?.let {
                                Triple("Map tiles", it.label(), it.monthFraction())
                            },
                            state.routesUsage?.let {
                                Triple("Routes (traffic-aware)", it.label(), it.monthFraction())
                            },
                            state.routesEssentials?.let {
                                Triple("Routes (basic)", it.label(), it.monthFraction())
                            },
                            state.placesUsage?.let {
                                Triple("Place searches", it.label(), it.monthFraction())
                            },
                            state.placesSuggestions?.let {
                                Triple("Search suggestions", it.label(), it.monthFraction())
                            },
                            state.mapFailure?.let { Triple("Map problem", it, null) },
                            state.routesFailure?.let { Triple("Routing problem", it, null) }
                        )
                        usageRows.forEachIndexed { idx, (label, value, fraction) ->
                            if (idx > 0) usageCard.addView(createDivider(pal))
                            usageCard.addView(
                                createKeyValueRow(label, value, pal)
                            )
                            if (fraction != null) {
                                usageCard.addView(createUsageBar(fraction, pal))
                            }
                        }
                        googleContent.addView(usageCard)
                        val pct = state.maxBudgetFraction?.let {
                            (it * 100 + 0.5).toInt()
                        }
                        googleContent.addView(
                            noteView(
                                if (state.budgetSwitchDue()) {
                                    "A Google free limit is at " +
                                        "${pct ?: 100}% — the app and this " +
                                        "comma have switched to Mapbox " +
                                        "until the counters reset."
                                } else {
                                    "At 95% of any free limit, the app " +
                                        "and this comma switch to Mapbox " +
                                        "automatically."
                                }
                            )
                        )
                    } else {
                        googleContent.addView(
                            noteView(
                                "Usage shows here once the comma reports it."
                            )
                        )
                    }
                } else {
                    googleContent.addView(noteView(ProviderGuide.GOOGLE_STEPS))
                }
                googleContent.addView(
                    fieldLabel(
                        "Google Maps API key (from your Google Cloud project)"
                    )
                )
                val input = createInputBox(
                    googleDraft ?: "", "AIza…", pal, isPassword = true
                )
                googleContent.addView(input)
                googleStatus?.let { googleContent.addView(statusView(it)) }
                val actions = actionRow()
                actions.addView(createTonalButton("Test key", pal) {
                    val entered = input.text.toString().trim()
                    googleDraft = entered
                    if (entered.isNotEmpty() &&
                        !GoogleNav.isValidGoogleKey(entered)
                    ) {
                        googleStatus =
                            "That doesn't look like a Google API key — " +
                                "20–128 characters: letters, digits, - and _."
                        renderGoogle()
                        return@createTonalButton
                    }
                    googleStatus = "Testing the key with Google…"
                    renderGoogle()
                    Thread {
                        val (code, resp) = NavigationManager()
                            .testGoogleKeySg(baseUrl, entered.ifEmpty { null })
                        val lines = GoogleNav.parseKeyTest(resp)
                        activity.runOnUiThread {
                            if (!dialog.isShowing) return@runOnUiThread
                            googleStatus = when {
                                code == 200 && lines.isNotEmpty() ->
                                    lines.joinToString("\n") { line ->
                                        if (line.ok) {
                                            "${line.label}: works"
                                        } else {
                                            "${line.label}: " +
                                                (line.message ?: "failed")
                                        }
                                    }
                                else -> resp?.optString("error", "")
                                    ?.ifEmpty { null }
                                    ?: "Key test failed — comma answered HTTP $code"
                            }
                            renderGoogle()
                        }
                    }.start()
                }.apply { trailingMargin(this) })
                if (state.hasGoogleKey) {
                    actions.addView(createTonalButton("Clear key", pal) {
                        googleStatus = "Clearing the key on the comma…"
                        renderGoogle()
                        commaPatch(GoogleNav.keyPatch("")) { code, error ->
                            googleStatus = if (code == 200) {
                                "Cleared on the comma."
                            } else {
                                error ?: "Comma answered HTTP $code"
                            }
                            renderGoogle()
                            refreshGoogleSoon()
                        }
                    }.apply { trailingMargin(this) })
                }
                actions.addView(createPrimaryButton("Save key", pal) {
                    val entered = input.text.toString().trim()
                    googleDraft = entered
                    if (entered.isEmpty() ||
                        !GoogleNav.isValidGoogleKey(entered)
                    ) {
                        googleStatus =
                            "Enter a valid Google Maps API key — " +
                                "20–128 characters: letters, digits, - and _."
                        renderGoogle()
                        return@createPrimaryButton
                    }
                    googleStatus = "Saving the key on the comma…"
                    renderGoogle()
                    commaPatch(GoogleNav.keyPatch(entered)) { code, error ->
                        googleStatus = if (code == 200) {
                            "Saved on the comma."
                        } else {
                            error ?: "Comma answered HTTP $code"
                        }
                        renderGoogle()
                        refreshGoogleSoon()
                    }
                })
                googleContent.addView(actions)
            }

            googleContent.addView(
                createSectionHeader("GOOGLE KEY — ON THIS PHONE", pal)
            )
            googleContent.addView(fieldLabel("Google API key (AIza…)"))
            val phoneInput = createInputBox(
                googlePhoneDraft ?: client?.googleApiKey ?: "", "AIza…",
                pal, isPassword = true
            )
            googleContent.addView(phoneInput)
            googlePhoneStatus?.let { googleContent.addView(statusView(it)) }
            val phoneActions = actionRow()
            phoneActions.addView(createTonalButton("🔄", pal) {
                val saved = client?.googleApiKey?.trim()
                    ?.takeIf { it.isNotEmpty() }
                if (saved == null) {
                    googlePhoneStatus =
                        "No key saved on this phone to sync."
                    renderGoogle()
                    return@createTonalButton
                }
                if (!GoogleNav.isValidGoogleKey(saved)) {
                    googlePhoneStatus =
                        "The saved key is malformed — enter a valid " +
                            "key below and save it first."
                    renderGoogle()
                    return@createTonalButton
                }
                googlePhoneStatus = "Syncing the key to the comma…"
                renderGoogle()
                commaPatch(GoogleNav.keyPatch(saved)) { code, error ->
                    googlePhoneStatus = if (code == 200) {
                        "Key synced to the comma."
                    } else {
                        "The comma said: " + (error ?: "HTTP $code")
                    }
                    renderGoogle()
                    refreshGoogleSoon()
                }
            }.apply { trailingMargin(this) })
            phoneActions.addView(createPrimaryButton("Save key", pal) {
                val entered = phoneInput.text.toString().trim()
                googlePhoneDraft = entered
                if (entered.isNotEmpty() &&
                    !GoogleNav.isValidGoogleKey(entered)
                ) {
                    // Never save (or report success for) a key
                    // every Google call would silently skip.
                    googlePhoneStatus =
                        "That doesn't look like a Google API key — " +
                            "20–128 characters: letters, digits, - " +
                            "and _. Nothing was saved."
                    renderGoogle()
                    return@createPrimaryButton
                }
                client?.setGoogleApiKey(entered.ifEmpty { null })
                onUpdated()
                if (entered.isEmpty()) {
                    googlePhoneStatus = "Cleared on this phone."
                    renderGoogle()
                    return@createPrimaryButton
                }
                // A key entered in the app saves to both homes
                // (Param, 2026-11-30): the phone copy is saved
                // above; this is the comma leg, with its real
                // answer surfaced either way.
                googlePhoneStatus =
                    "Saved on this phone. Saving the key on the comma…"
                renderGoogle()
                commaPatch(GoogleNav.keyPatch(entered)) { code, error ->
                    googlePhoneStatus = if (code == 200) {
                        "Saved on this phone and on the comma."
                    } else {
                        "Saved on this phone. The comma said: " +
                            (error ?: "HTTP $code")
                    }
                    renderGoogle()
                    refreshGoogleSoon()
                }
            })
            googleContent.addView(phoneActions)
            googleContent.addView(
                noteView(
                    "Used for this phone's Google maps, search, routes " +
                        "and speed limits. Saving a valid key turns " +
                        "\"Use phone Google key\" on automatically " +
                        "(turn it off any time in Phone Data). Saving " +
                        "here also saves the key on the comma; 🔄 " +
                        "re-sends the saved key on demand."
                )
            )
        }

        // Tabs (Material 3): equal-width labels at a 48dp touch
        // height, the selected tab in accent with a 3dp underline
        // indicator, and a divider under the row.
        fun tabView(
            label: String, target: String
        ): Pair<LinearLayout, Pair<TextView, View>> {
            val labelTv = TextView(activity).apply {
                text = label
                dpText(14f)
                typeface = Typeface.create(
                    "sans-serif-medium", Typeface.NORMAL
                )
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(14), dp(16), dp(11))
            }
            val indicator = View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(3)
                )
            }
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                isClickable = true
                isFocusable = true
                addView(labelTv)
                addView(indicator)
                setOnClickListener {
                    if (tab != target) {
                        tab = target
                        styleTabs()
                    }
                }
            }
            return container to (labelTv to indicator)
        }
        val (mapboxTab, mapboxTabParts) =
            tabView("Mapbox", ProviderGuide.TAB_MAPBOX)
        val (googleTab, googleTabParts) =
            tabView("Google", ProviderGuide.TAB_GOOGLE)
        val tabRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(mapboxTab)
            addView(googleTab)
        }
        body.addView(tabRow)
        body.addView(createDivider(pal))
        body.addView(mapboxContent)
        body.addView(googleContent)

        styleTabs = {
            val mapboxSelected = tab == ProviderGuide.TAB_MAPBOX
            mapboxTabParts.first.setTextColor(
                if (mapboxSelected) pal.accentBlue else pal.textSecondary
            )
            mapboxTabParts.second.setBackgroundColor(
                if (mapboxSelected) {
                    pal.accentBlue
                } else {
                    android.graphics.Color.TRANSPARENT
                }
            )
            val googleSelected = tab == ProviderGuide.TAB_GOOGLE
            googleTabParts.first.setTextColor(
                if (googleSelected) pal.accentBlue else pal.textSecondary
            )
            googleTabParts.second.setBackgroundColor(
                if (googleSelected) {
                    pal.accentBlue
                } else {
                    android.graphics.Color.TRANSPARENT
                }
            )
            mapboxContent.visibility =
                if (mapboxSelected) View.VISIBLE else View.GONE
            googleContent.visibility =
                if (googleSelected) View.VISIBLE else View.GONE
        }

        renderMapbox()
        renderGoogle()
        styleTabs()
        showDialogSafely(dialog)
    }

    /**
     * New-user setup flow (Param, 2026-12-25): have comma? ->
     * which one -> Galaxy (StarPilot) and/or comma connect
     * dongle+JWT -> provider multi-select checkboxes (OSM/Mapbox/
     * Google) for BOTH branches -> keys only for checked providers.
     * Existing configured users never see it on update
     * ([Onboarding.shouldShow]); Settings → Connectivity re-runs it.
     */
    fun showOnboardingDialog(
        client: CommaClient?,
        onStatusRefresh: () -> Unit,
        step: Onboarding.Step = Onboarding.Step.HAVE_COMMA,
        branch: Onboarding.Branch? = null,
        providers: Set<String> = Onboarding.savedProviders(activity)
            .ifEmpty { setOf(PhoneGoogle.SOURCE_OSM) }
    ) {
        val (dialog, body, pal) = createM3Dialog(
            "Welcome to ParamAuto", "Quick setup — change any time in Settings"
        )
        var advancing = false
        // Only StarPilot has an engine choice; resolve once.
        val navPref: NavTargetPreference by
            lazy(LazyThreadSafetyMode.NONE) {
                if (branch == Onboarding.Branch.STAR_PILOT) {
                    AthenaNavStore.create(activity).preference()
                } else {
                    NavTargetPreference.AUTO
                }
            }
        dialog.setOnDismissListener {
            if (!advancing) Onboarding.markDone(activity)
        }
        fun noteView(text: String): TextView = TextView(activity).apply {
            this.text = text
            dpText(13.5f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        fun fullWidth(view: View, topMarginDp: Int) {
            view.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(topMarginDp), 0, 0) }
        }
        fun go(
            next: Onboarding.Step,
            nextBranch: Onboarding.Branch? = branch,
            nextProviders: Set<String> = providers
        ) {
            advancing = true
            dialog.dismiss()
            showOnboardingDialog(
                client, onStatusRefresh, next, nextBranch, nextProviders
            )
        }
        fun finish(selected: Set<String>) {
            val chosenBranch = branch ?: Onboarding.Branch.NO_COMMA
            Onboarding.orderedProviders(selected).firstOrNull()?.let {
                client?.setPhoneMapSource(it)
            }
            Onboarding.saveChoice(activity, chosenBranch, selected)
            // Connectivity modes (Param, 2026-12-25): other
            // software is Comma Connect only; StarPilot keeps Auto
            // (all modes available in Settings).
            when (chosenBranch) {
                Onboarding.Branch.NO_COMMA -> {
                    if (client != null) client.setConnectionMode(
                        CommaClient.MODE_PHONE_ONLY)
                    else CommaClient.saveConnectionMode(
                        activity, CommaClient.MODE_PHONE_ONLY)
                    BleBridgeClient.stopMaintainer()
                    AthenaNavSync.stop("no comma selected")
                    CommaConnectStatus.stop()
                    NavStateManager.commaFound = false
                }
                Onboarding.Branch.STAR_PILOT -> {
                    // Way back from No comma: clear phone-only.
                    val cur = client?.getConnectionMode()
                        ?: CommaClient.savedConnectionMode(activity)
                    if (cur == CommaClient.MODE_PHONE_ONLY ||
                        cur == "none" || cur == SunnyBle.MODE) {
                        if (client != null) client.setConnectionMode(
                            CommaClient.MODE_AUTO)
                        else CommaClient.saveConnectionMode(
                            activity, CommaClient.MODE_AUTO)
                    }
                }
                else ->
                    if (client != null) client.setConnectionMode(
                        CommaClient.MODE_COMMA_CONNECT)
                    else CommaClient.saveConnectionMode(
                        activity, CommaClient.MODE_COMMA_CONNECT)
            }
            advancing = true
            dialog.dismiss()
            Toast.makeText(
                activity, "You're set — everything else lives in Settings",
                Toast.LENGTH_LONG
            ).show()
            onStatusRefresh()
        }

        when (step) {
            Onboarding.Step.HAVE_COMMA -> {
                body.addView(createSectionHeader("DO YOU HAVE A COMMA?", pal))
                body.addView(noteView(
                    "ParamAuto works with or without one. With a comma " +
                        "it sends destinations to the car; without, the " +
                        "phone navigates by itself."
                ))
                body.addView(createPrimaryButton("Yes, I have a comma", pal) {
                    go(Onboarding.Step.WHICH_COMMA)
                }.apply { fullWidth(this, 14) })
                body.addView(createTonalButton("No comma — phone only", pal) {
                    go(
                        Onboarding.Step.PROVIDERS,
                        Onboarding.Branch.NO_COMMA
                    )
                }.apply { fullWidth(this, 10) })
                body.addView(createTonalButton("Skip setup", pal) {
                    Onboarding.markDone(activity)
                    advancing = true
                    dialog.dismiss()
                }.apply { fullWidth(this, 10) })
            }
            Onboarding.Step.WHICH_COMMA -> {
                body.addView(createSectionHeader("WHICH COMMA SOFTWARE?", pal))
                val card = createGroupCard(pal)
                card.addView(createSettingsRow(
                    iconKind = SettingsIconView.Kind.NAVIGATION,
                    title = "StarPilot",
                    subtitle = "All connectivity modes: Auto, Galaxy " +
                        "Bluetooth/LAN/Cloud, Comma Connect",
                    pal = pal
                ) {
                    go(Onboarding.Step.NAV_ENGINE, Onboarding.Branch.STAR_PILOT)
                })
                card.addView(createDivider(pal))
                card.addView(createSettingsRow(
                    iconKind = SettingsIconView.Kind.NAVIGATION,
                    title = "sunnypilot",
                    subtitle = "Auto, Sunny BLE (dev/staging-gated), " +
                        "Comma Connect — no Galaxy modes",
                    pal = pal
                ) {
                    go(
                        Onboarding.Step.COMMA_CONNECT,
                        Onboarding.Branch.SUNNYPILOT
                    )
                })
                card.addView(createDivider(pal))
                card.addView(createSettingsRow(
                    iconKind = SettingsIconView.Kind.NAVIGATION,
                    title = "openpilot / other",
                    subtitle = "Comma Connect mode only " +
                        "(Navigation alpha destination + sync)",
                    pal = pal
                ) {
                    go(
                        Onboarding.Step.COMMA_CONNECT,
                        Onboarding.Branch.OPENPILOT
                    )
                })
                body.addView(card)
                body.addView(noteView(Onboarding.whichCommaNote()))
                body.addView(createTonalButton("Back", pal) {
                    go(Onboarding.Step.HAVE_COMMA, null)
                }.apply { fullWidth(this, 10) })
            }
            Onboarding.Step.NAV_ENGINE -> {
                body.addView(createSectionHeader(
                    "NAVIGATION ENGINE", pal
                ))
                body.addView(noteView(
                    "StarPilot can navigate two ways. Star " +
                        "navigation (Galaxy) is the default: exact " +
                        "route, multi-stop, offline. Stock " +
                        "navigation uses openpilot Navigation " +
                        "(alpha) via comma connect, with live " +
                        "sync back to ParamAuto.\n\n" +
                        "If you choose Stock navigation: " +
                        Onboarding.NAVIGATION_ALPHA_MAPBOX_NOTE +
                        "\n\nChange any time in Settings → Connectivity."
                ))
                body.addView(createPrimaryButton(
                    "Star navigation (Galaxy) — recommended", pal
                ) {
                    AthenaNavSender.setEngine(
                        activity, NavTargetPreference.GALAXY
                    )
                    go(Onboarding.Step.GALAXY)
                }.apply { fullWidth(this, 14) })
                body.addView(createTonalButton(
                    "Stock navigation (Navigation alpha)", pal
                ) {
                    AthenaNavSender.setEngine(
                        activity, NavTargetPreference.ATHENA
                    )
                    go(Onboarding.Step.COMMA_CONNECT)
                }.apply { fullWidth(this, 10) })
                body.addView(createTonalButton("Back", pal) {
                    go(Onboarding.Step.WHICH_COMMA, null)
                }.apply { fullWidth(this, 10) })
            }
            Onboarding.Step.GALAXY -> {
                body.addView(createSectionHeader(
                    "STAR PILOT · GALAXY FIRST", pal
                ))
                body.addView(noteView(
                    "Navigation is enabled using Galaxy — no manual " +
                        "steps on the comma. Galaxy is primary: exact " +
                        "route, multi-stop and offline guidance. Pair " +
                        "here, then add comma connect as fallback."
                ))
                body.addView(createPrimaryButton("Join the same Wi-Fi", pal) {
                    advancing = true
                    dialog.dismiss()
                    showNetworksDialog(client, onStatusRefresh) {
                        showOnboardingDialog(
                            client, onStatusRefresh,
                            Onboarding.Step.COMMA_CONNECT,
                            Onboarding.Branch.STAR_PILOT, providers
                        )
                    }
                }.apply { fullWidth(this, 14) })
                body.addView(createTonalButton("Continue", pal) {
                    go(Onboarding.Step.COMMA_CONNECT)
                }.apply { fullWidth(this, 10) })
                body.addView(createTonalButton("Back", pal) {
                    go(Onboarding.Step.NAV_ENGINE)
                }.apply { fullWidth(this, 10) })
            }
            Onboarding.Step.COMMA_CONNECT -> {
                val store = AthenaNavStore.create(activity)
                body.addView(createSectionHeader(
                    Onboarding.commaConnectTitle(branch, navPref), pal
                ))
                body.addView(noteView(
                    Onboarding.commaConnectNote(branch, navPref)
                ))
                val dongleInput = createInputBox(
                    store.dongleId() ?: "", "Dongle ID", pal
                )
                body.addView(dongleInput)
                val jwtInput = createInputBox(
                    "",
                    if (store.hasJwt()) "JWT saved — paste to replace"
                    else "Paste JWT",
                    pal, isPassword = true
                )
                body.addView(jwtInput)
                val status = noteView("")
                body.addView(status)
                body.addView(createPrimaryButton("Save & continue", pal) {
                    val dongle = dongleInput.text.toString().trim()
                    val jwt = jwtInput.text.toString().trim()
                    when {
                        !AthenaNavClient.validDongleId(dongle) ->
                            status.text = "Dongle ID looks wrong."
                        jwt.any { it.isWhitespace() } ->
                            status.text = "JWT has spaces/line breaks."
                        jwt.isEmpty() && !store.hasJwt() ->
                            status.text = "Paste the JWT, or Skip for now."
                        else -> {
                            store.setDongleId(dongle)
                            if (jwt.isNotEmpty() && !store.setJwt(jwt)) {
                                status.text = "Could not encrypt the JWT."
                            } else {
                                AthenaNavSender.resetCapabilities()
                                go(Onboarding.Step.PROVIDERS)
                            }
                        }
                    }
                }.apply { fullWidth(this, 14) })
                body.addView(createTonalButton("Test send / clear", pal) {
                    val dongle = dongleInput.text.toString().trim()
                    val jwt = jwtInput.text.toString().trim()
                    if (!AthenaNavClient.validDongleId(dongle)) {
                        status.text = "Enter the dongle ID first."
                        return@createTonalButton
                    }
                    store.setDongleId(dongle)
                    if (jwt.isNotEmpty() && !store.setJwt(jwt)) {
                        status.text = "Could not encrypt the JWT."
                        return@createTonalButton
                    }
                    if (!store.isConfigured()) {
                        status.text = "Paste the JWT first."
                        return@createTonalButton
                    }
                    status.text = "Testing…"
                    Thread {
                        val gps = NavStateManager.currentGps
                        val result = if (gps != null && gps.hasFix) {
                            AthenaNavSender.send(
                                activity.applicationContext,
                                NavDestination(
                                    "Test destination", "Test destination",
                                    gps.latitude, gps.longitude
                                ),
                                markSession = false,
                                explicitTest = true
                            )
                        } else {
                            AthenaNavSender.clear(
                                activity.applicationContext
                            )
                        }
                        activity.runOnUiThread {
                            if (!activity.isFinishing &&
                                !activity.isDestroyed
                            ) {
                                status.text = result.detail
                            }
                        }
                    }.start()
                }.apply { fullWidth(this, 10) })
                body.addView(createTonalButton("Skip for now", pal) {
                    go(Onboarding.Step.PROVIDERS)
                }.apply { fullWidth(this, 10) })
                body.addView(createTonalButton("Back", pal) {
                    go(
                        if (branch == Onboarding.Branch.STAR_PILOT) {
                            Onboarding.Step.NAV_ENGINE
                        } else {
                            Onboarding.Step.WHICH_COMMA
                        }
                    )
                }.apply { fullWidth(this, 10) })
            }
            Onboarding.Step.PROVIDERS -> {
                body.addView(createSectionHeader(
                    "MAP & ROUTE PROVIDERS", pal
                ))
                body.addView(noteView(
                    "Pick any combination — they form the fallback set " +
                        "(Google → Mapbox → OSM). OSM is free, no key. " +
                        "Keys are asked only for providers you check."
                ))
                val selected = providers.toMutableSet()
                val status = noteView("")
                for (source in Onboarding.PROVIDER_PRIORITY) {
                    val check = android.widget.CheckBox(activity).apply {
                        text = when (source) {
                            PhoneGoogle.SOURCE_GOOGLE ->
                                "Google (needs Google API key)"
                            PhoneGoogle.SOURCE_MAPBOX ->
                                Onboarding.mapboxProviderLabel(branch, navPref)
                            else -> "OSM (free, no key)"
                        }
                        isChecked = source in selected
                        setTextColor(pal.textPrimary)
                        dpText(15f)
                        setPadding(dp(4), dp(10), dp(4), dp(10))
                        setOnCheckedChangeListener { _, checked ->
                            if (checked) selected.add(source)
                            else selected.remove(source)
                        }
                    }
                    body.addView(check)
                }
                body.addView(status)
                body.addView(createPrimaryButton("Continue", pal) {
                    if (!Onboarding.providersValid(selected)) {
                        status.text = "Pick at least one provider."
                    } else if (Onboarding.keysNeeded(selected).isEmpty()) {
                        finish(selected)
                    } else {
                        go(Onboarding.Step.PROVIDER_KEYS, branch, selected)
                    }
                }.apply { fullWidth(this, 14) })
                body.addView(createTonalButton("Back", pal) {
                    go(
                        when (branch) {
                            Onboarding.Branch.NO_COMMA ->
                                Onboarding.Step.HAVE_COMMA
                            else -> Onboarding.Step.COMMA_CONNECT
                        }
                    )
                }.apply { fullWidth(this, 10) })
            }
            Onboarding.Step.PROVIDER_KEYS -> {
                body.addView(createSectionHeader("PROVIDER KEYS", pal))
                body.addView(noteView(
                    "Only for the providers you checked. Keys save to " +
                        "the existing Map keys settings."
                ))
                var mapboxInput: EditText? = null
                var googleInput: EditText? = null
                if (PhoneGoogle.SOURCE_MAPBOX in providers) {
                    val mapboxLabelView = noteView(
                        Onboarding.mapboxKeyLabel(branch, navPref)
                    )
                    val input = createInputBox(
                        client?.mapboxToken ?: "", "pk.…", pal,
                        isPassword = true
                    ).apply { id = View.generateViewId() }
                    mapboxLabelView.labelFor = input.id
                    mapboxInput = input
                    body.addView(mapboxLabelView)
                    body.addView(input)
                }
                if (PhoneGoogle.SOURCE_GOOGLE in providers) {
                    val googleLabelView =
                        noteView("Google API key (AIza…)")
                    val input = createInputBox(
                        client?.googleApiKey ?: "", "AIza…", pal,
                        isPassword = true
                    ).apply { id = View.generateViewId() }
                    googleLabelView.labelFor = input.id
                    googleInput = input
                    body.addView(googleLabelView)
                    body.addView(input)
                }
                val status = noteView("")
                body.addView(status)
                body.addView(createPrimaryButton("Save & finish", pal) {
                    val mapbox = mapboxInput?.text?.toString()?.trim()
                    val google = googleInput?.text?.toString()?.trim()
                    when {
                        !mapbox.isNullOrEmpty() &&
                            !mapbox.startsWith("pk.") ->
                            status.text = "Mapbox token should start pk.…"
                        !google.isNullOrEmpty() &&
                            client?.setGoogleApiKey(google) == false ->
                            status.text = "Google key looks malformed."
                        else -> {
                            if (!mapbox.isNullOrEmpty()) {
                                client?.setMapboxToken(mapbox)
                            client?.setUsePhoneMapboxKey(true)
                            }
                            finish(providers)
                        }
                    }
                }.apply { fullWidth(this, 14) })
                body.addView(createTonalButton("Skip keys & finish", pal) {
                    finish(providers)
                }.apply { fullWidth(this, 10) })
                body.addView(createTonalButton("Back", pal) {
                    go(Onboarding.Step.PROVIDERS)
                }.apply { fullWidth(this, 10) })
            }
            Onboarding.Step.DONE -> finish(providers)
        }
        showDialogSafely(dialog)
    }

    /**
     * Restart-needed banner (Galaxy restart-needs): saved
     * settings waiting for a car/comma restart, at the top of
     * Comma settings and of each settings editor — the web
     * banner's native twin (see [RestartNeeds]). Polls every
     * 15 s while the dialog shows, refreshes on demand after a
     * save (the returned lambda), and offers Restart comma with
     * the web confirm only when the car is confirmed off.
     * Older commas (404) and failed reads show nothing / keep
     * the last list without offering a restart, like the web.
     */
    private fun addRestartNeedsBanner(
        body: LinearLayout,
        dialog: Dialog,
        pal: M3Palette,
        sgClient: SgGalaxyClient
    ): () -> Unit {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            accessibilityLiveRegion =
                View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        body.addView(box)
        var state: RestartNeeds.State? = null
        var restartState = "" // "", "sending", "requested"
        var errorNote: String? = null
        var lastJournal: String? = null
        var inFlight = false
        var again = false
        var unsupported = false
        var lastRendered: Triple<RestartNeeds.State?, String, String?>? =
            null
        var restartTimeout: Runnable? = null
        val handler = Handler(Looper.getMainLooper())

        fun render() {
            // Skip identical rebuilds: a 15 s poll must not
            // re-announce the banner to TalkBack or drop the
            // Restart button's focus when nothing changed.
            val key = Triple(state, restartState, errorNote)
            if (key == lastRendered) return
            lastRendered = key
            box.removeAllViews()
            val current = state ?: return
            for (line in RestartNeeds.lines(current)) {
                val card = createGroupCard(pal)
                card.background = HudOverlay.makeCardBg(
                    activity, pal.accentAmberTonalBg, 18, pal.border, 1
                )
                card.setPadding(dp(14), dp(11), dp(14), dp(11))
                card.addView(TextView(activity).apply {
                    text = line.title
                    dpText(14.5f)
                    typeface = Typeface.create(
                        "sans-serif-medium", Typeface.BOLD
                    )
                    setTextColor(pal.textPrimary)
                })
                for (item in line.items) {
                    card.addView(TextView(activity).apply {
                        text = "•  " + item.label
                        dpText(13.5f)
                        setTextColor(pal.textSecondary)
                        setPadding(dp(4), dp(2), 0, 0)
                    })
                }
                if (line.kind == "comma") {
                    val note = when {
                        restartState == "requested" ->
                            "Restart requested. Galaxy will " +
                                "reconnect when the comma is back online."
                        errorNote != null -> errorNote
                        else -> RestartNeeds.commaNote(current)
                    }
                    if (note != null) {
                        card.addView(TextView(activity).apply {
                            text = note
                            dpText(13f)
                            setTextColor(pal.textSecondary)
                            setPadding(0, dp(6), 0, 0)
                        })
                    }
                    if (restartState != "requested") {
                        val btn = createTonalButton(
                            if (restartState == "sending") {
                                "Requesting restart…"
                            } else {
                                "Restart comma"
                            },
                            pal
                        ) {
                            if (!RestartNeeds.canRestart(current) ||
                                restartState.isNotEmpty()
                            ) {
                                return@createTonalButton
                            }
                            showSheetConfirm(
                                title = "Restart the comma?",
                                message = "Galaxy will disconnect " +
                                    "briefly. If an update is ready, " +
                                    "it may install during the restart.",
                                positiveLabel = "Restart comma",
                                onPositive = {
                                    if (!dialog.isShowing ||
                                        restartState.isNotEmpty()
                                    ) {
                                        return@showSheetConfirm
                                    }
                                    // Re-check live state: the car
                                    // may have turned on while the
                                    // confirm was open.
                                    val live = state
                                    if (live == null ||
                                        !RestartNeeds.canRestart(live)
                                    ) {
                                        errorNote =
                                            RestartNeeds.commaNote(
                                                live ?: current
                                            )
                                        render()
                                        return@showSheetConfirm
                                    }
                                    restartState = "sending"
                                    errorNote = null
                                    render()
                                    Thread {
                                        val (code, resp) = try {
                                            sgClient.postRestartComma()
                                        } catch (_: Exception) {
                                            -1 to null
                                        }
                                        activity.runOnUiThread {
                                            if (!dialog.isShowing) {
                                                return@runOnUiThread
                                            }
                                            if (code == 200 &&
                                                RestartNeeds
                                                    .restartAccepted(resp)
                                            ) {
                                                restartState = "requested"
                                                restartTimeout?.let {
                                                    handler.removeCallbacks(it)
                                                }
                                                val timeout = Runnable {
                                                    if (dialog.isShowing &&
                                                        restartState ==
                                                        "requested"
                                                    ) {
                                                        // Still waiting
                                                        // after 90 s:
                                                        // offer retry
                                                        // (web checkRestart).
                                                        restartState = ""
                                                        errorNote =
                                                            "The comma has " +
                                                                "not restarted. " +
                                                                "Try again."
                                                        render()
                                                    }
                                                }
                                                restartTimeout = timeout
                                                handler.postDelayed(
                                                    timeout,
                                                    RestartNeeds.RESTART_WAIT_MS
                                                )
                                                ConnectionJournal.record(
                                                    ConnectionJournal.CAT_APP,
                                                    "restart-needs: " +
                                                        "comma restart requested"
                                                )
                                            } else {
                                                restartState = ""
                                                errorNote =
                                                    RestartNeeds.errorMessage(
                                                        code, resp
                                                    )
                                            }
                                            render()
                                        }
                                    }.start()
                                }
                            )
                        }
                        btn.isEnabled =
                            RestartNeeds.canRestart(current) &&
                                restartState.isEmpty()
                        btn.alpha = if (btn.isEnabled) 1f else 0.45f
                        btn.layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, dp(10), 0, 0) }
                        card.addView(btn)
                    }
                }
                box.addView(card)
            }
        }

        fun refresh(force: Boolean = false) {
            if (unsupported) return
            // A save-forced refresh asked for while one is in
            // flight runs again afterwards, so a save is never
            // answered by an older read (web
            // refreshRestartNeeds); a poll tick just skips.
            if (inFlight) {
                if (force) again = true
                return
            }
            inFlight = true
            Thread {
                val (code, resp) = try {
                    sgClient.fetchRestartNeeds()
                } catch (_: Exception) {
                    -1 to null
                }
                activity.runOnUiThread {
                    inFlight = false
                    if (!dialog.isShowing) return@runOnUiThread
                    val parsed = if (code == 200) {
                        RestartNeeds.parse(resp)
                    } else {
                        null
                    }
                    if (code == 404) unsupported = true
                    if (parsed != null) {
                        val changed = parsed != state
                        state = parsed
                        if (changed && restartState != "requested") {
                            errorNote = null
                        }
                        if (!RestartNeeds.hasComma(parsed)) {
                            restartState = ""
                            errorNote = null
                            restartTimeout?.let {
                                handler.removeCallbacks(it)
                            }
                            restartTimeout = null
                        }
                        val line = RestartNeeds.journalLine(parsed)
                        if (line != lastJournal) {
                            lastJournal = line
                            ConnectionJournal.record(
                                ConnectionJournal.CAT_APP, line
                            )
                        }
                    } else if (state != null) {
                        // Keep the last list, but don't offer a
                        // restart on stale state (web behavior).
                        state = state!!.copy(carOn = null)
                    }
                    render()
                    if (again) {
                        again = false
                        refresh(force = true)
                    }
                }
            }.start()
        }

        val poll = object : Runnable {
            override fun run() {
                if (!dialog.isShowing || unsupported) return
                refresh()
                handler.postDelayed(this, RestartNeeds.POLL_MS)
            }
        }
        // Detach, not Dialog.setOnDismissListener (single slot,
        // would clobber / be clobbered by other cleanup).
        box.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {}
                override fun onViewDetachedFromWindow(v: View) {
                    handler.removeCallbacksAndMessages(null)
                }
            }
        )
        refresh()
        handler.postDelayed(poll, RestartNeeds.POLL_MS)
        return { refresh(force = true) }
    }

    /**
     * Comma settings — the section list (Param, 2026-11-20): the
     * Galaxy settings pages, grouped the way the app's Settings
     * menu groups everything else. Each section opens as ONE
     * combined visual scene over all its pages (Addendum 152);
     * a one-page section opens that page's visual editor.
     */

    fun showCommaSettingsListDialog(client: CommaClient?, onUpdated: () -> Unit) {
        val (dialog, body, pal) = createM3Dialog(
            "Comma settings",
            "StarPilot settings from Galaxy — saved on the comma"
        )
        val intro = TextView(activity).apply {
            text = "Changes go through the comma's own preview and " +
                "confirm, most need the car parked, and settings need " +
                "a local or Bluetooth connection."
            dpText(13.5f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(8), dp(4), dp(4))
        }
        body.addView(intro)
        val refreshRestartNeeds = addRestartNeedsBanner(
            body, dialog, pal,
            SgGalaxyClient(
                SgGalaxyClient.baseUrlFor(
                    client?.getEffectiveNavigationEndpoint()
                        ?: GalaxyLinks.HOTSPOT_GATEWAY
                )
            )
        )

        // Settings mode (Addendum 175): the comma's own Simple /
        // Advanced switch — Galaxy's SettingsAdvanced param, read
        // and written through /api/settings/mode. The card stays
        // hidden until the comma answers: older builds without the
        // endpoint keep today's behavior (every row shown, no
        // toggle). A failed save keeps the shown mode, like the
        // portal — only the comma's own answer updates the badge.
        val modeCard = createGroupCard(pal).apply { visibility = View.GONE }
        body.addView(modeCard)
        // The mode and the hub's page levels together decide which
        // sections and pages show (agy review, 2026-12-05):
        // renderSections is assigned once the sections container
        // exists below, and the async fetches re-render through it
        // when they land. Until both answers arrive — and on commas
        // without the feature — everything shows, as before.
        var currentMode: String? = null
        var pageLevels: Map<String, List<String>> = emptyMap()
        var renderSections: (() -> Unit)? = null
        run {
            val modeBaseUrl = SgGalaxyClient.baseUrlFor(
                client?.getEffectiveNavigationEndpoint() ?: GalaxyLinks.HOTSPOT_GATEWAY
            )
            val modeClient = SgGalaxyClient(modeBaseUrl)
            var modeSaveInFlight = false
            fun renderModeRow() {
                modeCard.removeAllViews()
                val current = currentMode ?: return
                modeCard.addView(
                    createSettingsRow(
                        iconKind = SettingsIconView.Kind.TUNE,
                        title = "Settings mode",
                        subtitle = "Simple shows everyday settings, Advanced shows everything — the comma's own split",
                        badgeText = if (current == "advanced") "Advanced" else "Simple",
                        badgeActive = current == "advanced",
                        pal = pal
                    ) {
                        // In-flight guard (agy review, 2026-12-05):
                        // a double-tap must not race two mode saves.
                        if (modeSaveInFlight) return@createSettingsRow
                        modeSaveInFlight = true
                        val target =
                            if (current == "advanced") "simple" else "advanced"
                        Thread {
                            val (code, resp) = modeClient.postSettingsMode(
                                GalaxySettings.modeBody(target)
                            )
                            val saved = GalaxySettings.parseMode(resp)
                            activity.runOnUiThread {
                                modeSaveInFlight = false
                                if (!dialog.isShowing) return@runOnUiThread
                                if (code == 200 && saved != null) {
                                    currentMode = saved
                                    refreshRestartNeeds()
                                    renderModeRow()
                                    renderSections?.invoke()
                                    Toast.makeText(
                                        activity,
                                        "Settings mode saved on the comma — pages reopen in the new mode",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } else {
                                    // Same wording as the page
                                    // editor's errorText: a no-answer
                                    // failure reads as a connection
                                    // problem, never a raw "HTTP -1".
                                    val server = resp?.optString("error", "")
                                        ?.ifEmpty { null }
                                    val msg = when {
                                        code == 401 ->
                                            (server ?: "Sign in to Galaxy") +
                                                " — settings need a local or Bluetooth connection"
                                        server != null -> server
                                        code == -1 || code == 0 ->
                                            "The comma didn't answer — check the connection"
                                        else ->
                                            "The comma didn't save the mode (HTTP $code)"
                                    }
                                    Toast.makeText(
                                        activity,
                                        msg,
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }.start()
                    }
                )
            }
            Thread {
                val (code, resp) = modeClient.fetchSettingsMode()
                val fetched = GalaxySettings.parseMode(resp)
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (code == 200 && fetched != null) {
                        currentMode = fetched
                        modeCard.visibility = View.VISIBLE
                        renderModeRow()
                        renderSections?.invoke()
                    }
                }
            }.start()
            // The hub page carries each page's levels: in Simple
            // mode a page with no simple rows is hidden from this
            // list entirely, like the portal (agy review,
            // 2026-12-05). A failed fetch leaves every page shown.
            Thread {
                val (code, resp) = modeClient.fetchSettingsPage("hub")
                val levels = if (code == 200) {
                    GalaxySettings.parsePageLevels(resp)
                } else {
                    emptyMap()
                }
                if (levels.isNotEmpty()) {
                    activity.runOnUiThread {
                        if (!dialog.isShowing) return@runOnUiThread
                        pageLevels = levels
                        renderSections?.invoke()
                    }
                }
            }.start()
        }

        val sectionsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(sectionsBox)
        renderSections = {
            sectionsBox.removeAllViews()
            val mode = currentMode ?: ""
            for ((section, entries) in GalaxySettings.SECTIONS) {
                val visible = entries.filter {
                    GalaxySettings.entryVisible(
                        it.id, pageLevels, mode
                    )
                }
                if (visible.isEmpty()) continue
                sectionsBox.addView(createSectionHeader(section, pal))
                val card = createGroupCard(pal)
                val only = visible.singleOrNull()
                card.addView(
                    createSettingsRow(
                        iconKind = SettingsIconView.Kind.TUNE,
                        title = only?.title ?: "All in one scene",
                        subtitle = only?.blurb
                            ?: visible.joinToString(" · ") { it.title },
                        pal = pal
                    ) {
                        dialog.dismiss()
                        if (only?.id == StarPortGuided.PAGE_ID) {
                            // Tracker #157: the guided ladder card
                            // lives in the classic page editor,
                            // above the starport_options rows.
                            showSettingsPageDialog(
                                client, only.id, only.title, onUpdated
                            )
                        } else {
                            showVisualSettingsSectionDialog(
                                client, section, visible, onUpdated
                            )
                        }
                    }
                )
                sectionsBox.addView(card)
            }
        }
        renderSections?.invoke()
        showDialogSafely(dialog)
    }

    /**
     * One Galaxy settings page as a native editor. Rows render by
     * the web UI's own control rules ([GalaxySettings.control]):
     * subpage links, switches, dropdowns, numeric steppers (with the
     * lane-strength 1–10 scale and Auto where the comma offers them),
     * action buttons and readouts. Value edits preview + confirm in
     * one go like the web UI; actions and resets show the comma's own
     * question first. Every failure shows the comma's error text, and
     * a stale view (they live 60 s) refreshes the page instead of
     * failing silently.
     */
    fun showSettingsPageDialog(
        client: CommaClient?,
        pageId: String,
        fallbackTitle: String,
        onUpdated: () -> Unit
    ) {
        val (dialog, body, pal) = createM3Dialog(
            fallbackTitle,
            "Comma setting — saved on the comma"
        )
        val baseUrl = SgGalaxyClient.baseUrlFor(
            client?.getEffectiveNavigationEndpoint() ?: GalaxyLinks.HOTSPOT_GATEWAY
        )
        val sgClient = SgGalaxyClient(baseUrl)
        var currentPage: GalaxySettings.Page? = null
        // Collapsed headings the user opened in this dialog
        // (tracker #15), page-scoped; survives the re-render
        // after each save.
        val openByPage = HashMap<String, MutableSet<String>>()

        val statusLine = TextView(activity).apply {
            dpText(13f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(12), dp(4), 0)
        }
        body.addView(statusLine)
        val refreshRestartNeeds =
            addRestartNeedsBanner(body, dialog, pal, sgClient)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(content)

        fun noteView(text: String): TextView = TextView(activity).apply {
            this.text = text
            dpText(13.5f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }

        fun errorText(resp: JSONObject?, code: Int): String {
            val server = resp?.optString("error", "")?.ifEmpty { null }
            return when {
                code == 401 ->
                    (server ?: "Sign in to Galaxy") +
                        " — settings need a local or Bluetooth connection"
                server != null -> server
                code == -1 || code == 0 ->
                    "The comma didn't answer — check the connection"
                else -> "Comma answered HTTP $code"
            }
        }

        // Tracker idea #157: StarPort guided setup ladder card
        // above the starport_options rows — handshake steps,
        // round, exhausted/restart notices, Continue
        // (continue_ladder) and the car-specific fix suggestion
        // with Not now (dismiss_fix_suggestion). Polls the
        // runtime every 5 s like the Galaxy portal while the
        // sheet is open; older commas without the runtime
        // simply show no card.
        val guidedBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            accessibilityLiveRegion =
                View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        if (pageId == StarPortGuided.PAGE_ID) {
            body.addView(guidedBox, 1)
        }
        var guidedRuntime: StarPortGuided.Runtime? = null
        var guidedBusy = false
        var guidedInFlight = false
        var guidedEpoch = 0
        var guidedJournaled = ""
        var guidedStatusText = ""
        var guidedStatusAtMs = 0L
        var guidedRendered: Pair<StarPortGuided.Runtime?, Boolean>? =
            null
        var startGuided: (() -> Unit)? = null
        val guidedHandler = Handler(Looper.getMainLooper())
        val guidedExecutor =
            if (pageId == StarPortGuided.PAGE_ID) {
                Executors.newSingleThreadExecutor()
            } else null

        fun journalGuided(event: String, runtime: StarPortGuided.Runtime?) {
            val line = StarPortGuided.journalLine(event, runtime)
            if (line == guidedJournaled) return
            guidedJournaled = line
            ConnectionJournal.record(ConnectionJournal.CAT_APP, line)
        }

        lateinit var fetchGuided: () -> Unit
        lateinit var renderGuided: () -> Unit

        fun guidedAction(
            payload: JSONObject, event: String, busyText: String
        ) {
            if (guidedBusy) return
            guidedBusy = true
            guidedEpoch++
            guidedStatusText = busyText
            guidedStatusAtMs = SystemClock.elapsedRealtime()
            statusLine.text = busyText
            renderGuided()
            try { guidedExecutor?.execute {
                val (code, resp) = try {
                    sgClient.postStarPortControl(payload)
                } catch (_: Exception) {
                    -1 to null
                }
                val fresh = StarPortGuided.parseControlResponse(resp)
                activity.runOnUiThread {
                    guidedBusy = false
                    guidedEpoch++
                    if (!dialog.isShowing || activity.isFinishing ||
                        activity.isDestroyed
                    ) return@runOnUiThread
                    if (code == 200 && fresh == null) {
                        // Action landed, status shape unexpected:
                        // refresh instead of erroring on HTTP 200.
                        guidedStatusText = ""
                        statusLine.text = ""
                        renderGuided()
                        fetchGuided()
                    } else if (code == 200 && fresh != null) {
                        guidedRuntime = fresh
                        guidedStatusText = ""
                        statusLine.text = ""
                        journalGuided(event, fresh)
                        renderGuided()
                    } else {
                        guidedStatusText =
                            StarPortGuided.errorMessage(code, resp)
                        guidedStatusAtMs =
                            SystemClock.elapsedRealtime()
                        statusLine.text = guidedStatusText
                        ConnectionJournal.record(
                            ConnectionJournal.CAT_APP,
                            "starport guided $event failed: " +
                                sgClient.describeCode(code)
                        )
                        renderGuided()
                        fetchGuided()
                    }
                }
            } } catch (_: Exception) {
                guidedBusy = false
                guidedEpoch++
            }
        }

        renderGuided = {
            val snapshot = guidedRuntime to guidedBusy
            if (snapshot != guidedRendered) {
            guidedRendered = snapshot
            guidedBox.removeAllViews()
            val runtime = guidedRuntime
            if (runtime != null && runtime.hasGuidance) {
                val card = createGroupCard(pal)
                card.setPadding(dp(16), dp(12), dp(16), dp(12))
                fun guidedText(
                    text: String, size: Float, primary: Boolean,
                    topPad: Int = 0, description: String? = null
                ) {
                    card.addView(TextView(activity).apply {
                        this.text = text
                        contentDescription = description ?: text
                        dpText(size)
                        setTextColor(
                            if (primary) pal.textPrimary
                            else pal.textSecondary
                        )
                        setPadding(0, dp(topPad), 0, 0)
                    })
                }
                fun guidedButton(label: String, onClick: () -> Unit) {
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dp(10), 0, 0)
                        addView(
                            createTonalButton(
                                label, pal, enabled = !guidedBusy
                            ) { onClick() }
                        )
                    }
                    card.addView(row)
                }
                val ladder = runtime.ladder
                guidedText(
                    StarPortGuided.cardTitle(runtime),
                    15f, primary = true
                )
                if (!runtime.canContinue &&
                    runtime.detail.isNotBlank()
                ) {
                    guidedText(
                        runtime.detail, 13f,
                        primary = false, topPad = 4
                    )
                }
                if (runtime.canContinue) {
                    guidedText(
                        StarPortGuided.RESTART_DETAIL, 13f,
                        primary = false, topPad = 4
                    )
                    guidedButton("Continue") {
                        guidedAction(
                            StarPortGuided.continuePayload(),
                            "continue_ladder", "Continuing…"
                        )
                    }
                }
                val steps = ladder?.visibleSteps.orEmpty()
                if (steps.isNotEmpty()) {
                    guidedText(
                        "What we are trying", 13f,
                        primary = false, topPad = 10
                    )
                    for (step in steps) {
                        guidedText(
                            StarPortGuided.stepTitle(step),
                            14f, primary = true, topPad = 6,
                            description =
                                if (step.state.isNotBlank()) {
                                    "${step.label}: ${step.state}"
                                } else step.label
                        )
                        val detail = StarPortGuided.stepDetail(step)
                        if (detail.isNotEmpty()) {
                            guidedText(
                                detail, 12.5f,
                                primary = false, topPad = 1
                            )
                        }
                    }
                }
                if (ladder?.exhausted == true) {
                    guidedText(
                        StarPortGuided.EXHAUSTED_NOTICE, 13f,
                        primary = false, topPad = 10
                    )
                }
                runtime.suggestion?.let { suggestion ->
                    guidedText(
                        suggestion.detail, 13.5f,
                        primary = true, topPad = 10
                    )
                    guidedButton("Not now") {
                        guidedAction(
                            StarPortGuided.dismissPayload(
                                suggestion.rule
                            ),
                            "dismiss_fix_suggestion", "Dismissing…"
                        )
                    }
                }
                (card.layoutParams as? LinearLayout.LayoutParams)
                    ?.setMargins(0, dp(8), 0, dp(10))
                guidedBox.addView(card)
            }
            }
        }

        fetchGuided = {
            if (pageId == StarPortGuided.PAGE_ID &&
                dialog.isShowing && !guidedInFlight && !guidedBusy
            ) {
                guidedInFlight = true
                val epoch = guidedEpoch
                try { guidedExecutor?.execute {
                    val (code, resp) = try {
                        sgClient.fetchStarPortStatus()
                    } catch (_: Exception) {
                        -1 to null
                    }
                    val runtime =
                        StarPortGuided.parseStatusResponse(resp)
                    activity.runOnUiThread {
                        guidedInFlight = false
                        if (!dialog.isShowing ||
                            activity.isFinishing ||
                            activity.isDestroyed
                        ) return@runOnUiThread
                        // A control action landed while this GET
                        // was in flight: its snapshot is stale.
                        if (epoch != guidedEpoch || guidedBusy) {
                            return@runOnUiThread
                        }
                        when {
                            code == 200 && runtime != null -> {
                                // Clear a stale guided error on
                                // poll recovery, but never the
                                // immediate post-failure refresh
                                // (error must stay readable).
                                if (guidedStatusText.isNotEmpty() &&
                                    statusLine.text.toString() ==
                                    guidedStatusText &&
                                    SystemClock.elapsedRealtime() -
                                    guidedStatusAtMs > 4_000
                                ) {
                                    guidedStatusText = ""
                                    statusLine.text = ""
                                }
                                guidedRuntime = runtime
                                journalGuided("status", runtime)
                                renderGuided()
                            }
                            code == 200 || code in 400..499 ||
                                code == 503 -> {
                                // Comma explicitly has no runtime
                                // (or no session/service): clear
                                // any stale actionable card.
                                if (guidedRuntime != null) {
                                    guidedRuntime = null
                                    renderGuided()
                                }
                                journalGuided(
                                    "status-unavailable", null
                                )
                            }
                            else -> {
                                // Transient no-answer: keep the
                                // last card, journal once.
                                journalGuided(
                                    "status-unreachable", null
                                )
                            }
                        }
                    }
                } } catch (_: Exception) {
                    guidedInFlight = false
                }
            }
        }

        if (pageId == StarPortGuided.PAGE_ID) {
            val poll = object : Runnable {
                override fun run() {
                    if (!dialog.isShowing) return
                    fetchGuided()
                    guidedHandler.postDelayed(this, 5_000)
                }
            }
            dialog.setOnDismissListener {
                guidedHandler.removeCallbacks(poll)
                guidedExecutor?.shutdownNow()
            }
            // Started after showDialogSafely below, so the first
            // fetch callback sees a showing dialog.
            startGuided = {
                fetchGuided()
                guidedHandler.postDelayed(poll, 5_000)
            }
        }

        lateinit var render: (GalaxySettings.Page) -> Unit

        fun journalStarport(code: Int, page: GalaxySettings.Page?) {
            // Tracker idea #13 verification log: one line per
            // StarPort page open, success or failure, so the
            // journal proves whether this comma serves the
            // fix-suggestion rows.
            val line = GalaxySettings.starportJournalLine(
                pageId, code, page
            ) ?: return
            ConnectionJournal.record(
                ConnectionJournal.CAT_APP, line
            )
        }
        fun refresh(clearStatus: Boolean) {
            Thread {
                val (code, resp) = sgClient.fetchSettingsPage(pageId)
                val page = GalaxySettings.parsePage(resp)
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (code == 200 && page != null) {
                        if (clearStatus) statusLine.text = ""
                        journalStarport(code, page)
                        render(page)
                    } else if (currentPage == null) {
                        journalStarport(code, page)
                        content.removeAllViews()
                        content.addView(
                            noteView(
                                "Couldn't load this page from the comma. " +
                                    errorText(resp, code)
                            )
                        )
                    }
                }
            }.start()
        }

        fun confirmIntent(intent: String) {
            statusLine.text = "Saving…"
            Thread {
                val (code, resp) = sgClient.postSettingsConfirm(
                    GalaxySettings.confirmBody(intent, pageId)
                )
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (code == 200 &&
                        resp?.optBoolean("saved", false) == true
                    ) {
                        statusLine.text = ""
                        Toast.makeText(
                            activity, "Saved on the comma",
                            Toast.LENGTH_SHORT
                        ).show()
                        onUpdated()
                        refreshRestartNeeds()
                        val fresh = GalaxySettings.parsePage(
                            resp.optJSONObject("page")
                        )
                        if (fresh != null) {
                            render(fresh)
                        } else {
                            refresh(clearStatus = true)
                        }
                    } else {
                        statusLine.text = errorText(resp, code)
                        if (code == 409) {
                            refresh(clearStatus = false)
                        } else {
                            currentPage?.let { render(it) }
                        }
                    }
                }
            }.start()
        }

        fun previewFailed(resp: JSONObject?, code: Int) {
            statusLine.text = errorText(resp, code)
            if (code == 409) {
                refresh(clearStatus = false)
            } else {
                currentPage?.let { render(it) }
            }
        }

        fun askQuestion(
            rowLabel: String,
            question: String?,
            intent: String
        ) {
            showSheetConfirm(
                title = rowLabel,
                message = question?.ifEmpty { null } ?: "Apply this change?",
                positiveLabel = "Confirm",
                onNegative = { currentPage?.let { render(it) } },
                // Back/tap-outside must also restore the
                // switch to server state, not leave it On.
                onDismissWithoutChoice = {
                    currentPage?.let { render(it) }
                },
                onPositive = { confirmIntent(intent) }
            )
        }

        fun commitValue(index: Int, value: Any) {
            val page = currentPage ?: return
            val row = page.rows.getOrNull(index)
            statusLine.text = "Saving…"
            Thread {
                val (code, resp) = sgClient.postSettingsPreview(
                    GalaxySettings.previewValueBody(page.view, index, value)
                )
                val intent = resp?.optString("intent", "")?.ifEmpty { null }
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (code == 200 && intent != null &&
                        GalaxySettings.needsConfirmOn(row, value) &&
                        currentPage?.view != page.view
                    ) {
                        // Page refreshed under us; the preview
                        // intent is bound to the old view.
                        statusLine.text = "Settings changed, try again"
                        currentPage?.let { render(it) }
                    } else if (code == 200 && intent != null &&
                        GalaxySettings.needsConfirmOn(row, value)
                    ) {
                        val question = GalaxySettings.confirmOnQuestion(
                            if (resp?.isNull("question") == true) null
                            else resp?.optString("question", "")
                        )
                        // confirmOn row (e.g. StarPortUploads):
                        // show the comma's warning question
                        // before confirming On, like Galaxy web.
                        ConnectionJournal.record(
                            ConnectionJournal.CAT_APP,
                            "confirmOn question shown for " +
                                (row?.label?.ifBlank { "settings row" } ?: "settings row")
                        )
                        statusLine.text = ""
                        askQuestion(
                            row?.label?.ifBlank { "Settings" } ?: "Settings", question, intent
                        )
                    } else if (code == 200 && intent != null) {
                        confirmIntent(intent)
                    } else {
                        previewFailed(resp, code)
                    }
                }
            }.start()
        }

        fun reviewAction(index: Int, row: GalaxySettings.Row) {
            val page = currentPage ?: return
            statusLine.text = "Asking the comma…"
            Thread {
                val (code, resp) = sgClient.postSettingsPreview(
                    GalaxySettings.previewDirectionBody(
                        page.view, index, if (row.confirm) 0 else 1
                    )
                )
                val intent = resp?.optString("intent", "")?.ifEmpty { null }
                val question = resp?.optString("question", "")
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (code == 200 && intent != null) {
                        statusLine.text = ""
                        askQuestion(row.label, question, intent)
                    } else {
                        previewFailed(resp, code)
                    }
                }
            }.start()
        }

        fun resetDefault(index: Int, row: GalaxySettings.Row) {
            val page = currentPage ?: return
            statusLine.text = "Asking the comma…"
            Thread {
                val (code, resp) = sgClient.postSettingsResetDefault(
                    GalaxySettings.resetDefaultBody(page.view, index)
                )
                val intent = resp?.optString("intent", "")?.ifEmpty { null }
                val question = resp?.optString("question", "")
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (code == 200 && intent != null) {
                        statusLine.text = ""
                        askQuestion(
                            "Reset ${row.label}", question, intent
                        )
                    } else {
                        previewFailed(resp, code)
                    }
                }
            }.start()
        }

        fun pickFromList(
            title: String,
            options: List<String>,
            current: String,
            onPick: (String) -> Unit
        ) {
            showSheetListPicker(title, options, current, onPick = onPick)
        }

        // Galaxy rows carry no icons; these mirror the app's row
        // typography and badge/switch styling without the icon tile.
        fun textCol(label: String, reason: String): LinearLayout =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                addView(TextView(activity).apply {
                    text = label
                    dpText(15f)
                    typeface = Typeface.create(
                        "sans-serif-medium", Typeface.NORMAL
                    )
                    setTextColor(pal.textPrimary)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                })
                if (reason.isNotEmpty()) {
                    addView(TextView(activity).apply {
                        text = reason
                        dpText(12.5f)
                        setTextColor(pal.textSecondary)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(1), 0, 0)
                    })
                }
            }

        fun badgeView(text: String, active: Boolean): TextView =
            TextView(activity).apply {
                this.text = text
                dpText(11.5f)
                typeface = Typeface.create(
                    "sans-serif-medium", Typeface.BOLD
                )
                setTextColor(
                    if (active) pal.accentGreen else pal.textSecondary
                )
                background = HudOverlay.makeCardBg(
                    activity,
                    if (active) pal.accentGreenTonalBg else pal.inputBg,
                    11
                )
                setPadding(dp(9), dp(3), dp(9), dp(3))
            }

        fun plainRow(
            label: String,
            reason: String,
            badgeText: String?,
            badgeActive: Boolean,
            chevron: Boolean,
            onClick: () -> Unit
        ): LinearLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(11), dp(12), dp(11))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            addView(textCol(label, reason))
            if (!badgeText.isNullOrEmpty()) {
                addView(badgeView(badgeText, badgeActive).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(dp(6), 0, dp(4), 0) }
                })
            }
            if (chevron) {
                addView(TextView(activity).apply {
                    text = "›"
                    dpText(19f)
                    setTextColor(pal.textSecondary)
                    setPadding(dp(4), 0, dp(2), 0)
                })
            }
        }

        fun plainSwitchRow(
            label: String,
            reason: String,
            checked: Boolean,
            onToggle: (Boolean) -> Unit
        ): LinearLayout {
            val toggle = Switch(activity).apply {
                isChecked = checked
                isClickable = false
                isFocusable = false
                trackTintList = android.content.res.ColorStateList(
                    arrayOf(
                        intArrayOf(android.R.attr.state_checked),
                        intArrayOf()
                    ),
                    intArrayOf(pal.accentBlue, pal.divider)
                )
                thumbTintList = android.content.res.ColorStateList(
                    arrayOf(
                        intArrayOf(android.R.attr.state_checked),
                        intArrayOf()
                    ),
                    intArrayOf(
                        android.graphics.Color.WHITE, pal.textSecondary
                    )
                )
                setOnCheckedChangeListener { _, now -> onToggle(now) }
            }
            return LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(11), dp(12), dp(11))
                isClickable = true
                isFocusable = true
                setOnClickListener { toggle.isChecked = !toggle.isChecked }
                addView(textCol(label, reason))
                addView(toggle)
            }
        }

        fun sliderCard(
            index: Int,
            rawRow: GalaxySettings.Row,
            row: GalaxySettings.Row
        ): LinearLayout {
            val bounds = GalaxySettings.numericBounds(row)!!
            val hasAuto = row.choices.contains("Auto")
            val numericMax = GalaxySettings.snapNumeric(
                bounds.second, bounds.first, bounds.second, bounds.third
            )
            val isLane = rawRow.displayScale == "lane-strength"

            fun commitDisplay(displayValue: Double) {
                if (isLane) {
                    val saved = GalaxySettings.laneStrengthSaved(
                        displayValue, rawRow.minimum, rawRow.maximum
                    )
                    if (saved == null) {
                        statusLine.text = "Pick a value from 1 to 10"
                    } else {
                        commitValue(index, saved)
                    }
                } else {
                    commitValue(index, displayValue)
                }
            }

            fun stepBy(dir: Int) {
                if (!row.available) return
                if (row.value == "Auto") {
                    if (dir < 0) {
                        commitValue(index, numericMax)
                    } else {
                        statusLine.text = "Already Auto"
                    }
                    return
                }
                val current = row.value.toDoubleOrNull() ?: return
                if (dir > 0 && hasAuto && current >= numericMax) {
                    commitValue(index, "Auto")
                    return
                }
                val target = GalaxySettings.snapNumeric(
                    current + dir * bounds.third,
                    bounds.first, bounds.second, bounds.third
                )
                if (target == current) {
                    statusLine.text = if (dir > 0) {
                        "Already at the maximum"
                    } else {
                        "Already at the minimum"
                    }
                    return
                }
                commitDisplay(target)
            }

            fun promptTyped() {
                val container = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(8), 0, 0)
                }
                val input = createInputBox(
                    if (row.value == "Auto") "" else row.value,
                    "Value", pal
                )
                input.inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or
                    android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
                container.addView(input)
                showSheetConfirm(
                    title = row.label,
                    message = null,
                    positiveLabel = "Save",
                    content = container,
                    onPositive = {
                        val text = input.text.toString().trim()
                        when {
                            hasAuto && text.equals("Auto", true) ->
                                commitValue(index, "Auto")
                            else -> {
                                val parsed = text.toDoubleOrNull()
                                if (parsed == null) {
                                    statusLine.text = "Enter a number" +
                                        if (hasAuto) " — or Auto" else ""
                                } else if (isLane) {
                                    commitDisplay(
                                        parsed.coerceIn(1.0, 10.0)
                                    )
                                } else {
                                    commitValue(
                                        index,
                                        GalaxySettings.snapNumeric(
                                            parsed, bounds.first,
                                            bounds.second, bounds.third
                                        )
                                    )
                                }
                            }
                        }
                    }
                )
            }

            val card = createGroupCard(pal)
            val header = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(16), 0)
                addView(textCol(row.label, ""))
                addView(TextView(activity).apply {
                    text = GalaxySettings.valueWithUnit(row)
                    dpText(15f)
                    typeface = Typeface.create(
                        "sans-serif-medium", Typeface.NORMAL
                    )
                    setTextColor(pal.accentBlue)
                    isClickable = row.available
                    setOnClickListener { if (row.available) promptTyped() }
                })
            }
            card.addView(header)
            if (row.reason.isNotEmpty()) {
                card.addView(TextView(activity).apply {
                    text = row.reason
                    dpText(12.5f)
                    setTextColor(pal.textSecondary)
                    setPadding(dp(16), dp(2), dp(16), 0)
                })
            }
            val stepper = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(12))
                addView(createTonalButton("−", pal) { stepBy(-1) }.apply {
                    isEnabled = row.available
                })
                addView(View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, 1, 1f
                    )
                })
                if (hasAuto && row.value != "Auto") {
                    addView(
                        createTonalButton("Auto", pal) {
                            commitValue(index, "Auto")
                        }.apply {
                            isEnabled = row.available
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { setMargins(0, 0, dp(10), 0) }
                        }
                    )
                }
                addView(createTonalButton("+", pal) { stepBy(1) }.apply {
                    isEnabled = row.available
                })
            }
            card.addView(stepper)
            if (rawRow.previewSound != null) {
                card.addView(createTonalButton("Test alert", pal) {
                    testAlertSound(
                        sgClient, rawRow,
                        currentPage?.parked == true
                    ) { statusLine.text = it }
                }.apply {
                    isEnabled = row.available
                    contentDescription = "Test alert, ${row.label}"
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(dp(12), 0, dp(12), dp(12)) }
                })
            }
            if (!row.available) card.alpha = 0.55f
            return card
        }

        render = { page ->
            currentPage = page
            content.removeAllViews()
            if (page.subtitle.isNotEmpty()) {
                content.addView(noteView(page.subtitle))
            }
            if (!page.parked) {
                content.addView(
                    noteView(
                        "You're on a drive — most settings lock until " +
                            "you park. You can look; the comma refuses " +
                            "changes in its own words."
                    )
                )
            }
            var card: LinearLayout? = null
            var cardRows = 0
            fun addSimple(view: View) {
                if (card == null) {
                    val fresh = createGroupCard(pal)
                    content.addView(fresh)
                    card = fresh
                    cardRows = 0
                }
                if (cardRows > 0) card!!.addView(createDivider(pal))
                card!!.addView(view)
                cardRows++
            }
            fun addResetRow(index: Int, row: GalaxySettings.Row) {
                val defaultText = row.defaultValue?.let {
                    GalaxySettings.valueWithUnit(row.copy(value = it))
                }
                addSimple(
                    plainRow(
                        label = "Reset to default",
                        reason = if (defaultText != null) {
                            "${row.label} · default $defaultText"
                        } else {
                            row.label
                        },
                        badgeText = null,
                        badgeActive = false,
                        chevron = false
                    ) { resetDefault(index, row) }
                )
            }

            // Simple mode hides Advanced rows (Addendum 175) and
            // closed collapsed headings hide their rows (tracker
            // #15); indices stay the page's own for edits.
            val openHeadings = openByPage[pageId] ?: emptySet()
            val visibleIndices = GalaxySettings.visibleRowIndices(
                page.rows, page.settingsMode, openHeadings
            )
            for (index in visibleIndices) {
                val rawRow = page.rows[index]
                val row = GalaxySettings.presented(rawRow)
                when (GalaxySettings.control(row)) {
                    GalaxySettings.Control.HEADING -> {
                        // Headings break the grouped card: rows
                        // under a heading start a fresh card.
                        card = null
                        addHeadingHeader(
                            content, pageId, row, openHeadings,
                            openByPage, pal
                        ) { render(page) }
                    }
                    GalaxySettings.Control.GROUP -> addSimple(
                        plainRow(
                            row.label, row.reason,
                            row.value.ifEmpty { null },
                            badgeActive = false, chevron = true
                        ) {
                            showSettingsPageDialog(
                                client, rawRow.page, rawRow.label,
                                onUpdated
                            )
                        }
                    )
                    GalaxySettings.Control.SWITCH ->
                        if (row.available) {
                            addSimple(
                                plainSwitchRow(
                                    row.label, row.reason,
                                    row.value == "On"
                                ) { checked ->
                                    commitValue(
                                        index,
                                        if (checked) "On" else "Off"
                                    )
                                }
                            )
                            if (rawRow.resetAvailable &&
                                !GalaxySettings.isAtDefault(row)
                            ) {
                                addResetRow(index, row)
                            }
                        } else {
                            addSimple(
                                plainRow(
                                    row.label, row.reason,
                                    if (row.value == "On") {
                                        "On"
                                    } else {
                                        "Off"
                                    },
                                    badgeActive = row.value == "On",
                                    chevron = false
                                ) {
                                    if (row.reason.isNotEmpty()) {
                                        statusLine.text = row.reason
                                    }
                                }.apply { alpha = 0.55f }
                            )
                        }
                    GalaxySettings.Control.SELECT ->
                        if (row.available) {
                            addSimple(
                                plainRow(
                                    row.label, row.reason, row.value,
                                    badgeActive = true, chevron = true
                                ) {
                                    pickFromList(
                                        row.label, row.choices, row.value
                                    ) { picked ->
                                        commitValue(index, picked)
                                    }
                                }
                            )
                            if (rawRow.resetAvailable &&
                                !GalaxySettings.isAtDefault(row)
                            ) {
                                addResetRow(index, row)
                            }
                        } else {
                            addSimple(
                                plainRow(
                                    row.label, row.reason, row.value,
                                    badgeActive = false, chevron = false
                                ) {
                                    if (row.reason.isNotEmpty()) {
                                        statusLine.text = row.reason
                                    }
                                }.apply { alpha = 0.55f }
                            )
                        }
                    GalaxySettings.Control.SLIDER -> {
                        card = null
                        content.addView(sliderCard(index, rawRow, row))
                        if (rawRow.resetAvailable &&
                            !GalaxySettings.isAtDefault(row)
                        ) {
                            addResetRow(index, row)
                        }
                    }
                    GalaxySettings.Control.ACTION -> {
                        val container = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(16), dp(11), dp(12), dp(11))
                            addView(textCol(row.label, row.reason))
                            addView(
                                createTonalButton(
                                    GalaxySettings.actionLabel(row), pal
                                ) {
                                    reviewAction(index, row)
                                }.apply { isEnabled = row.available }
                            )
                            if (!row.available) alpha = 0.55f
                        }
                        addSimple(container)
                    }
                    GalaxySettings.Control.READOUT -> addSimple(
                        plainRow(
                            row.label, row.reason,
                            GalaxySettings.valueWithUnit(row)
                                .ifEmpty { null },
                            badgeActive = false, chevron = false
                        ) {
                            if (row.reason.isNotEmpty()) {
                                statusLine.text = row.reason
                            }
                        }
                    )
                }
            }
            GalaxySettings.visibilityNote(
                page, visibleIndices, includeMixedHint = true
            )?.let { content.addView(noteView(it)) }
        }

        content.addView(noteView("Loading settings…"))
        refresh(clearStatus = true)
        showDialogSafely(dialog)
        if (dialog.isShowing) {
            startGuided?.invoke()
        } else {
            guidedExecutor?.shutdownNow()
        }
    }

    /**
     * One Galaxy settings page in VISUAL form (Addendum 148, Param
     * 2026-11-26: "Turn comma settings into visual format"). A live
     * road scene ([RoadSceneView]) at the top reflects the page's
     * real values — following gap, lane-centering strength, curve
     * bend, speed sign — and every row renders as a visual card:
     * sliders as gauges with steppers, selects as choice chips,
     * switches as big toggles, sub-pages as scene nav cards. The
     * plumbing is the classic editor's, unchanged: same fetch, same
     * preview + confirm per edit in one session, same comma
     * questions for actions and resets, same error text. A "Classic
     * view" footer reopens the row editor for the same page.
     */
    fun showVisualSettingsPageDialog(
        client: CommaClient?,
        pageId: String,
        fallbackTitle: String,
        onUpdated: () -> Unit
    ) {
        val entry = GalaxySettings.PageEntry(pageId, fallbackTitle, "")
        showVisualSettingsCombinedDialog(
            client, listOf(entry), fallbackTitle,
            classicEntry = entry, onUpdated = onUpdated
        )
    }

    /**
     * A whole settings SECTION as ONE combined visual scene
     * (Addendum 152, Param 2026-11-27: "Instead of one image per
     * setting. Combined multiple settings into images"). The
     * section's pages share a single dialog and a single road
     * scene drawn from the union of all their rows; the cards stay
     * grouped under a subhead per page, and each card still saves
     * through its own page's preview + confirm. A one-page section
     * behaves exactly like that page's own visual dialog, Classic
     * view footer included.
     */
    fun showVisualSettingsSectionDialog(
        client: CommaClient?,
        section: String,
        entries: List<GalaxySettings.PageEntry>,
        onUpdated: () -> Unit
    ) {
        val title = section.split(" ").joinToString(" ") { word ->
            word.lowercase().replaceFirstChar { c -> c.uppercaseChar() }
        }
        showVisualSettingsCombinedDialog(
            client, entries, title,
            classicEntry = entries.singleOrNull(),
            onUpdated = onUpdated
        )
    }

    /**
     * The combined visual editor behind both entry points above:
     * one [RoadSceneView] over the union of [entries]' rows, the
     * pages' cards grouped under per-page subheads, and per-page
     * preview + confirm plumbing inside one Galaxy session.
     * [classicEntry], when given, adds the "Classic view" footer
     * reopening that page's row editor; a multi-page section has
     * no single classic editor, so it gets no footer.
     */
    private fun showVisualSettingsCombinedDialog(
        client: CommaClient?,
        entries: List<GalaxySettings.PageEntry>,
        dialogTitle: String,
        classicEntry: GalaxySettings.PageEntry?,
        onUpdated: () -> Unit
    ) {
        val (dialog, body, pal) = createM3Dialog(
            dialogTitle,
            "Visual settings — saved on the comma"
        )
        val baseUrl = SgGalaxyClient.baseUrlFor(
            client?.getEffectiveNavigationEndpoint() ?: GalaxyLinks.HOTSPOT_GATEWAY
        )
        val sgClient = SgGalaxyClient(baseUrl)
        val pages = LinkedHashMap<String, GalaxySettings.Page>()
        val loadErrors = HashMap<String, String>()
        // Collapsed headings opened in this dialog (tracker
        // #15), page-scoped so sections cannot collide; survives
        // the re-render after each save.
        val openByPage = HashMap<String, MutableSet<String>>()

        val statusLine = TextView(activity).apply {
            dpText(13f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(12), dp(4), 0)
        }
        body.addView(statusLine)
        val refreshRestartNeeds =
            addRestartNeedsBanner(body, dialog, pal, sgClient)
        val sceneView = RoadSceneView(activity).apply {
            accentColor = pal.accentBlue
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(168)
            ).apply { setMargins(0, dp(10), 0, dp(4)) }
        }
        body.addView(sceneView)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(content)
        if (classicEntry != null) {
            body.addView(TextView(activity).apply {
                text = "Classic view"
                dpText(13.5f)
                setTextColor(pal.accentBlue)
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(14), dp(4), dp(2))
                setOnClickListener {
                    dialog.dismiss()
                    showSettingsPageDialog(
                        client, classicEntry.id, classicEntry.title,
                        onUpdated
                    )
                }
            })
        }

        fun noteView(text: String): TextView = TextView(activity).apply {
            this.text = text
            dpText(13.5f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }

        fun errorText(resp: JSONObject?, code: Int): String {
            val server = resp?.optString("error", "")?.ifEmpty { null }
            return when {
                code == 401 ->
                    (server ?: "Sign in to Galaxy") +
                        " — settings need a local or Bluetooth connection"
                server != null -> server
                code == -1 || code == 0 ->
                    "The comma didn't answer — check the connection"
                else -> "Comma answered HTTP $code"
            }
        }

        lateinit var render: () -> Unit

        fun refresh(pageId: String, clearStatus: Boolean) {
            Thread {
                val (code, resp) = sgClient.fetchSettingsPage(pageId)
                val page = GalaxySettings.parsePage(resp)
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (code == 200 && page != null) {
                        if (clearStatus) statusLine.text = ""
                        pages[pageId] = page
                        loadErrors.remove(pageId)
                        render()
                    } else if (!pages.containsKey(pageId)) {
                        loadErrors[pageId] = errorText(resp, code)
                        render()
                    }
                }
            }.start()
        }

        /** First load: every page of the section, fetched one
         *  after another on a single thread so they all share the
         *  one Galaxy session. A page that fails keeps a visible
         *  error note under its subhead while the others render. */
        fun loadAll() {
            Thread {
                val loaded = LinkedHashMap<String, GalaxySettings.Page>()
                val failed = HashMap<String, String>()
                for (entry in entries) {
                    val (code, resp) = sgClient.fetchSettingsPage(entry.id)
                    val page = GalaxySettings.parsePage(resp)
                    // Tracker idea #13 verification log, in the
                    // loader the menu actually reaches.
                    GalaxySettings.starportJournalLine(
                        entry.id, code, page
                    )?.let { line ->
                        ConnectionJournal.record(
                            ConnectionJournal.CAT_APP, line
                        )
                    }
                    if (code == 200 && page != null) {
                        loaded[entry.id] = page
                    } else {
                        failed[entry.id] = errorText(resp, code)
                    }
                }
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    pages.putAll(loaded)
                    loadErrors.putAll(failed)
                    render()
                }
            }.start()
        }

        fun confirmIntent(pageId: String, intent: String) {
            statusLine.text = "Saving…"
            Thread {
                val (code, resp) = sgClient.postSettingsConfirm(
                    GalaxySettings.confirmBody(intent, pageId)
                )
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (code == 200 &&
                        resp?.optBoolean("saved", false) == true
                    ) {
                        statusLine.text = ""
                        Toast.makeText(
                            activity, "Saved on the comma",
                            Toast.LENGTH_SHORT
                        ).show()
                        onUpdated()
                        refreshRestartNeeds()
                        val fresh = GalaxySettings.parsePage(
                            resp.optJSONObject("page")
                        )
                        if (fresh != null) {
                            pages[pageId] = fresh
                            render()
                        } else {
                            refresh(pageId, clearStatus = true)
                        }
                    } else {
                        statusLine.text = errorText(resp, code)
                        if (code == 409) {
                            refresh(pageId, clearStatus = false)
                        } else {
                            render()
                        }
                    }
                }
            }.start()
        }

        fun previewFailed(pageId: String, resp: JSONObject?, code: Int) {
            statusLine.text = errorText(resp, code)
            if (code == 409) {
                refresh(pageId, clearStatus = false)
            } else {
                render()
            }
        }

        fun askQuestion(
            pageId: String,
            rowLabel: String,
            question: String?,
            intent: String
        ) {
            showSheetConfirm(
                title = rowLabel,
                message = question?.ifEmpty { null } ?: "Apply this change?",
                positiveLabel = "Confirm",
                onNegative = { render() },
                onDismissWithoutChoice = { render() },
                onPositive = { confirmIntent(pageId, intent) }
            )
        }

        fun commitValue(pageId: String, index: Int, value: Any) {
            val page = pages[pageId] ?: return
            val row = page.rows.getOrNull(index)
            statusLine.text = "Saving…"
            Thread {
                val (code, resp) = sgClient.postSettingsPreview(
                    GalaxySettings.previewValueBody(page.view, index, value)
                )
                val intent = resp?.optString("intent", "")?.ifEmpty { null }
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (code == 200 && intent != null &&
                        GalaxySettings.needsConfirmOn(row, value) &&
                        pages[pageId]?.view != page.view
                    ) {
                        statusLine.text = "Settings changed, try again"
                        render()
                    } else if (code == 200 && intent != null &&
                        GalaxySettings.needsConfirmOn(row, value)
                    ) {
                        val question = GalaxySettings.confirmOnQuestion(
                            if (resp?.isNull("question") == true) null
                            else resp?.optString("question", "")
                        )
                        ConnectionJournal.record(
                            ConnectionJournal.CAT_APP,
                            "confirmOn question shown for " +
                                (row?.label?.ifBlank { "settings row" } ?: "settings row")
                        )
                        statusLine.text = ""
                        askQuestion(
                            pageId, row?.label?.ifBlank { "Settings" } ?: "Settings",
                            question, intent
                        )
                    } else if (code == 200 && intent != null) {
                        confirmIntent(pageId, intent)
                    } else {
                        previewFailed(pageId, resp, code)
                    }
                }
            }.start()
        }

        fun reviewAction(pageId: String, index: Int, row: GalaxySettings.Row) {
            val page = pages[pageId] ?: return
            statusLine.text = "Asking the comma…"
            Thread {
                val (code, resp) = sgClient.postSettingsPreview(
                    GalaxySettings.previewDirectionBody(
                        page.view, index, if (row.confirm) 0 else 1
                    )
                )
                val intent = resp?.optString("intent", "")?.ifEmpty { null }
                val question = resp?.optString("question", "")
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (code == 200 && intent != null) {
                        statusLine.text = ""
                        askQuestion(pageId, row.label, question, intent)
                    } else {
                        previewFailed(pageId, resp, code)
                    }
                }
            }.start()
        }

        fun resetDefault(pageId: String, index: Int, row: GalaxySettings.Row) {
            val page = pages[pageId] ?: return
            statusLine.text = "Asking the comma…"
            Thread {
                val (code, resp) = sgClient.postSettingsResetDefault(
                    GalaxySettings.resetDefaultBody(page.view, index)
                )
                val intent = resp?.optString("intent", "")?.ifEmpty { null }
                val question = resp?.optString("question", "")
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (code == 200 && intent != null) {
                        statusLine.text = ""
                        askQuestion(
                            pageId, "Reset ${row.label}", question, intent
                        )
                    } else {
                        previewFailed(pageId, resp, code)
                    }
                }
            }.start()
        }

        /** The presented rows of every loaded page, in section
         *  order — the union the one combined scene is drawn from
         *  (Addendum 152). */
        fun combinedRows(): List<GalaxySettings.Row> =
            entries.flatMap { entry ->
                pages[entry.id]?.rows?.map {
                    GalaxySettings.presented(it)
                } ?: emptyList()
            }

        /** Recompute the scene with one row's value swapped in, so
         *  the road reacts the moment a control is touched — before
         *  the comma's confirm comes back. */
        fun previewScene(pageId: String, changedIndex: Int, newValue: String) {
            val rows = entries.flatMap { entry ->
                val page = pages[entry.id]
                    ?: return@flatMap emptyList<GalaxySettings.Row>()
                page.rows.mapIndexed { i, r ->
                    val presented = GalaxySettings.presented(r)
                    if (entry.id == pageId && i == changedIndex) {
                        presented.copy(value = newValue)
                    } else {
                        presented
                    }
                }
            }
            sceneView.update(SettingsScene.from(rows))
        }

        fun cardShell(): LinearLayout = createGroupCard(pal).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(5), 0, dp(5)) }
        }

        fun cardLabel(row: GalaxySettings.Row): TextView =
            TextView(activity).apply {
                text = row.label
                dpText(15f)
                typeface = Typeface.create(
                    "sans-serif-medium", Typeface.NORMAL
                )
                setTextColor(pal.textPrimary)
                setPadding(dp(16), dp(12), dp(16), 0)
            }

        fun cardReason(row: GalaxySettings.Row): TextView =
            TextView(activity).apply {
                text = row.reason
                dpText(12.5f)
                setTextColor(pal.textSecondary)
                setPadding(dp(16), dp(2), dp(16), 0)
            }

        /** One page's cards, rendered into the shared content
         *  column under its subhead. The two-argument helpers below
         *  bind this page's id, so the card code itself is the
         *  single-page editor's, unchanged — every save still goes
         *  through this page's own view, preview and confirm. */
        fun renderPageCards(pageId: String, page: GalaxySettings.Page) {
            fun commitValue(index: Int, value: Any) =
                commitValue(pageId, index, value)
            fun previewScene(index: Int, newValue: String) =
                previewScene(pageId, index, newValue)
            fun reviewAction(index: Int, row: GalaxySettings.Row) =
                reviewAction(pageId, index, row)
            fun resetDefault(index: Int, row: GalaxySettings.Row) =
                resetDefault(pageId, index, row)
            // Simple mode hides Advanced rows (Addendum 175) and
            // closed collapsed headings hide their rows (tracker
            // #15); indices stay the page's own for edits. Open
            // state is page-scoped here (combined sections).
            val pageOpen = openByPage[pageId] ?: emptySet()
            val visibleIndices = GalaxySettings.visibleRowIndices(
                page.rows, page.settingsMode, pageOpen
            )
            if (page.subtitle.isNotEmpty()) {
                content.addView(noteView(page.subtitle))
            }
            if (!page.parked) {
                content.addView(
                    noteView(
                        "You're on a drive — most settings lock until " +
                            "you park. You can look; the comma refuses " +
                            "changes in its own words."
                    )
                )
            }
            GalaxySettings.visibilityNote(
                page, visibleIndices,
                includeMixedHint = entries.size == 1
            )?.let { content.addView(noteView(it)) }

            fun addResetRow(index: Int, row: GalaxySettings.Row) {
                val defaultText = row.defaultValue?.let {
                    GalaxySettings.valueWithUnit(row.copy(value = it))
                }
                content.addView(TextView(activity).apply {
                    text = "Reset to default" +
                        (defaultText?.let { " · $it" } ?: "")
                    dpText(13f)
                    setTextColor(pal.accentBlue)
                    setPadding(dp(20), dp(2), dp(16), dp(8))
                    setOnClickListener { resetDefault(index, row) }
                })
            }

            for (index in visibleIndices) {
                val rawRow = page.rows[index]
                val row = GalaxySettings.presented(rawRow)
                when (GalaxySettings.control(row)) {
                    GalaxySettings.Control.HEADING ->
                        addHeadingHeader(
                            content, pageId, row, pageOpen,
                            openByPage, pal
                        ) { render() }
                    GalaxySettings.Control.GROUP -> {
                        val card = cardShell()
                        val inner = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(16), dp(14), dp(12), dp(14))
                            addView(LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(
                                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                                )
                                addView(TextView(activity).apply {
                                    text = row.label
                                    dpText(15.5f)
                                    typeface = Typeface.create(
                                        "sans-serif-medium", Typeface.NORMAL
                                    )
                                    setTextColor(pal.textPrimary)
                                })
                                if (row.value.isNotEmpty()) {
                                    addView(TextView(activity).apply {
                                        text = row.value
                                        dpText(12.5f)
                                        setTextColor(pal.textSecondary)
                                    })
                                }
                            })
                            addView(TextView(activity).apply {
                                text = "›"
                                dpText(22f)
                                setTextColor(pal.textSecondary)
                            })
                        }
                        inner.setOnClickListener {
                            showVisualSettingsPageDialog(
                                client, rawRow.page, rawRow.label,
                                onUpdated
                            )
                        }
                        card.addView(inner)
                        content.addView(card)
                    }
                    GalaxySettings.Control.SWITCH -> {
                        val card = cardShell()
                        val inner = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(16), dp(10), dp(12), dp(10))
                            addView(LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(
                                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                                )
                                addView(TextView(activity).apply {
                                    text = row.label
                                    dpText(15.5f)
                                    typeface = Typeface.create(
                                        "sans-serif-medium", Typeface.NORMAL
                                    )
                                    setTextColor(pal.textPrimary)
                                })
                                if (row.reason.isNotEmpty()) {
                                    addView(TextView(activity).apply {
                                        text = row.reason
                                        dpText(12.5f)
                                        setTextColor(pal.textSecondary)
                                        maxLines = 2
                                        ellipsize = TextUtils.TruncateAt.END
                                    })
                                }
                            })
                            val toggle = Switch(activity).apply {
                                isChecked = row.value == "On"
                                isEnabled = row.available
                                scaleX = 1.25f
                                scaleY = 1.25f
                            }
                            toggle.setOnCheckedChangeListener { _, checked ->
                                previewScene(
                                    index, if (checked) "On" else "Off"
                                )
                                commitValue(
                                    index, if (checked) "On" else "Off"
                                )
                            }
                            addView(toggle)
                        }
                        if (!row.available) card.alpha = 0.55f
                        card.addView(inner)
                        content.addView(card)
                        if (row.available && rawRow.resetAvailable &&
                            !GalaxySettings.isAtDefault(row)
                        ) {
                            addResetRow(index, row)
                        }
                    }
                    GalaxySettings.Control.SELECT -> {
                        if (!row.available) {
                            val card = cardShell()
                            card.addView(cardLabel(row))
                            card.addView(TextView(activity).apply {
                                text = row.value
                                dpText(19f)
                                typeface = Typeface.create(
                                    "sans-serif-medium", Typeface.NORMAL
                                )
                                setTextColor(pal.textSecondary)
                                setPadding(dp(16), dp(2), dp(16), dp(12))
                            })
                            card.alpha = 0.55f
                            content.addView(card)
                        } else if (row.choices.size <= 8) {
                            val card = cardShell()
                            card.addView(cardLabel(row))
                            if (row.reason.isNotEmpty()) {
                                card.addView(cardReason(row))
                            }
                            val chipRow = LinearLayout(activity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                setPadding(dp(12), dp(10), dp(12), dp(12))
                            }
                            for (choice in row.choices) {
                                val selected = choice == row.value
                                chipRow.addView(TextView(activity).apply {
                                    text = choice
                                    dpText(14f)
                                    typeface = Typeface.create(
                                        "sans-serif-medium", Typeface.NORMAL
                                    )
                                    setTextColor(
                                        if (selected) {
                                            android.graphics.Color.WHITE
                                        } else {
                                            pal.textPrimary
                                        }
                                    )
                                    setPadding(
                                        dp(14), dp(8), dp(14), dp(8)
                                    )
                                    background = GradientDrawable().apply {
                                        cornerRadius = dp(16).toFloat()
                                        setColor(
                                            if (selected) {
                                                pal.accentBlue
                                            } else {
                                                pal.inputBg
                                            }
                                        )
                                        if (!selected) {
                                            setStroke(dp(1), pal.border)
                                        }
                                    }
                                    layoutParams =
                                        LinearLayout.LayoutParams(
                                            ViewGroup.LayoutParams.WRAP_CONTENT,
                                            ViewGroup.LayoutParams.WRAP_CONTENT
                                        ).apply {
                                            setMargins(0, 0, dp(8), 0)
                                        }
                                    setOnClickListener {
                                        previewScene(index, choice)
                                        commitValue(index, choice)
                                    }
                                })
                            }
                            card.addView(HorizontalScrollView(activity).apply {
                                isHorizontalScrollBarEnabled = false
                                addView(chipRow)
                            })
                            content.addView(card)
                            if (rawRow.resetAvailable &&
                                !GalaxySettings.isAtDefault(row)
                            ) {
                                addResetRow(index, row)
                            }
                        } else {
                            val card = cardShell()
                            card.addView(cardLabel(row))
                            card.addView(TextView(activity).apply {
                                text = row.value + "  ›"
                                dpText(17f)
                                typeface = Typeface.create(
                                    "sans-serif-medium", Typeface.NORMAL
                                )
                                setTextColor(pal.accentBlue)
                                setPadding(dp(16), dp(2), dp(16), dp(12))
                                setOnClickListener {
                                    showSheetListPicker(
                                        row.label, row.choices, row.value
                                    ) { picked ->
                                        previewScene(index, picked)
                                        commitValue(index, picked)
                                    }
                                }
                            })
                            content.addView(card)
                            if (rawRow.resetAvailable &&
                                !GalaxySettings.isAtDefault(row)
                            ) {
                                addResetRow(index, row)
                            }
                        }
                    }
                    GalaxySettings.Control.SLIDER -> {
                        val bounds = GalaxySettings.numericBounds(row)!!
                        val hasAuto = row.choices.contains("Auto")
                        val numericMax = GalaxySettings.snapNumeric(
                            bounds.second, bounds.first,
                            bounds.second, bounds.third
                        )
                        val isLane = rawRow.displayScale == "lane-strength"
                        val card = cardShell()
                        val gauge = GaugeView(activity).apply {
                            accentColor = pal.accentBlue
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply {
                                setMargins(dp(16), dp(2), dp(16), 0)
                            }
                        }
                        fun gaugeFor(display: Double) {
                            gauge.setValue(
                                (display - bounds.first) /
                                    (bounds.second - bounds.first),
                                ((bounds.second - bounds.first) /
                                    bounds.third).roundToInt()
                            )
                        }
                        fun commitDisplay(displayValue: Double) {
                            if (isLane) {
                                val saved = GalaxySettings.laneStrengthSaved(
                                    displayValue, rawRow.minimum,
                                    rawRow.maximum
                                )
                                if (saved == null) {
                                    statusLine.text =
                                        "Pick a value from 1 to 10"
                                } else {
                                    // The scene reads presented
                                    // (display-scale) values.
                                    previewScene(
                                        index,
                                        GalaxySettings.formatNumber(
                                            displayValue
                                        )
                                    )
                                    commitValue(index, saved)
                                }
                            } else {
                                previewScene(
                                    index,
                                    GalaxySettings.formatNumber(displayValue)
                                )
                                commitValue(index, displayValue)
                            }
                        }
                        fun stepBy(dir: Int) {
                            if (!row.available) return
                            if (row.value == "Auto") {
                                if (dir < 0) {
                                    gaugeFor(numericMax)
                                    commitDisplay(numericMax)
                                } else {
                                    statusLine.text = "Already Auto"
                                }
                                return
                            }
                            val current = row.value.toDoubleOrNull()
                                ?: return
                            if (dir > 0 && hasAuto &&
                                current >= numericMax
                            ) {
                                previewScene(index, "Auto")
                                commitValue(index, "Auto")
                                return
                            }
                            val target = GalaxySettings.snapNumeric(
                                current + dir * bounds.third,
                                bounds.first, bounds.second, bounds.third
                            )
                            if (target == current) {
                                statusLine.text = if (dir > 0) {
                                    "Already at the maximum"
                                } else {
                                    "Already at the minimum"
                                }
                                return
                            }
                            gaugeFor(target)
                            commitDisplay(target)
                        }
                        val header = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(16), dp(12), dp(16), 0)
                            addView(LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(
                                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                                )
                                addView(TextView(activity).apply {
                                    text = row.label
                                    dpText(15f)
                                    typeface = Typeface.create(
                                        "sans-serif-medium", Typeface.NORMAL
                                    )
                                    setTextColor(pal.textPrimary)
                                })
                            })
                            addView(TextView(activity).apply {
                                text = GalaxySettings.valueWithUnit(row)
                                dpText(19f)
                                typeface = Typeface.create(
                                    "sans-serif-medium", Typeface.NORMAL
                                )
                                setTextColor(pal.accentBlue)
                                isClickable = row.available
                                setOnClickListener {
                                    if (!row.available) {
                                        return@setOnClickListener
                                    }
                                    val container =
                                        LinearLayout(activity).apply {
                                            orientation =
                                                LinearLayout.VERTICAL
                                            setPadding(0, dp(8), 0, 0)
                                        }
                                    val input = createInputBox(
                                        if (row.value == "Auto") {
                                            ""
                                        } else {
                                            row.value
                                        },
                                        "Value", pal
                                    )
                                    input.inputType =
                                        InputType.TYPE_CLASS_NUMBER or
                                        InputType.TYPE_NUMBER_FLAG_DECIMAL or
                                        InputType.TYPE_NUMBER_FLAG_SIGNED
                                    container.addView(input)
                                    showSheetConfirm(
                                        title = row.label,
                                        message = null,
                                        positiveLabel = "Save",
                                        content = container,
                                        onPositive = {
                                            val text = input.text
                                                .toString().trim()
                                            when {
                                                hasAuto && text.equals(
                                                    "Auto", true
                                                ) -> {
                                                    previewScene(
                                                        index, "Auto"
                                                    )
                                                    commitValue(
                                                        index, "Auto"
                                                    )
                                                }
                                                else -> {
                                                    val parsed =
                                                        text.toDoubleOrNull()
                                                    if (parsed == null) {
                                                        statusLine.text =
                                                            "Enter a number" +
                                                            if (hasAuto) {
                                                                " — or Auto"
                                                            } else {
                                                                ""
                                                            }
                                                    } else if (isLane) {
                                                        commitDisplay(
                                                            parsed.coerceIn(
                                                                1.0, 10.0
                                                            )
                                                        )
                                                    } else {
                                                        commitDisplay(
                                                            GalaxySettings
                                                                .snapNumeric(
                                                                    parsed,
                                                                    bounds.first,
                                                                    bounds.second,
                                                                    bounds.third
                                                                )
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    )
                                }
                            })
                        }
                        card.addView(header)
                        if (row.reason.isNotEmpty()) {
                            card.addView(cardReason(row))
                        }
                        row.value.toDoubleOrNull()?.let { gaugeFor(it) }
                        card.addView(gauge)
                        val stepper = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(12), dp(4), dp(12), dp(12))
                            addView(createTonalButton("−", pal) {
                                stepBy(-1)
                            }.apply { isEnabled = row.available })
                            addView(View(activity).apply {
                                layoutParams = LinearLayout.LayoutParams(
                                    0, 1, 1f
                                )
                            })
                            if (hasAuto && row.value != "Auto") {
                                addView(
                                    createTonalButton("Auto", pal) {
                                        previewScene(index, "Auto")
                                        commitValue(index, "Auto")
                                    }.apply {
                                        isEnabled = row.available
                                        layoutParams =
                                            LinearLayout.LayoutParams(
                                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                                ViewGroup.LayoutParams.WRAP_CONTENT
                                            ).apply {
                                                setMargins(0, 0, dp(10), 0)
                                            }
                                    }
                                )
                            }
                            addView(createTonalButton("+", pal) {
                                stepBy(1)
                            }.apply { isEnabled = row.available })
                        }
                        card.addView(stepper)
                        if (pageId == "sounds" &&
                            rawRow.previewSound != null
                        ) {
                            card.addView(
                                createTonalButton("Test alert", pal) {
                                    testAlertSound(
                                        sgClient, rawRow, page.parked
                                    ) { statusLine.text = it }
                                }.apply {
                                    isEnabled = row.available
                                    contentDescription =
                                        "Test ${row.label} alert"
                                    layoutParams =
                                        LinearLayout.LayoutParams(
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                            ViewGroup.LayoutParams.WRAP_CONTENT
                                        ).apply {
                                            setMargins(
                                                dp(12), 0, dp(12), dp(12)
                                            )
                                        }
                                }
                            )
                        }
                        if (!row.available) card.alpha = 0.55f
                        content.addView(card)
                        if (rawRow.resetAvailable &&
                            !GalaxySettings.isAtDefault(row)
                        ) {
                            addResetRow(index, row)
                        }
                    }
                    GalaxySettings.Control.ACTION -> {
                        val card = cardShell()
                        val inner = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(16), dp(11), dp(12), dp(11))
                            addView(LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(
                                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                                )
                                addView(TextView(activity).apply {
                                    text = row.label
                                    dpText(15f)
                                    typeface = Typeface.create(
                                        "sans-serif-medium", Typeface.NORMAL
                                    )
                                    setTextColor(pal.textPrimary)
                                })
                                if (row.reason.isNotEmpty()) {
                                    addView(TextView(activity).apply {
                                        text = row.reason
                                        dpText(12.5f)
                                        setTextColor(pal.textSecondary)
                                        maxLines = 2
                                        ellipsize = TextUtils.TruncateAt.END
                                    })
                                }
                            })
                            addView(
                                createTonalButton(
                                    GalaxySettings.actionLabel(row), pal
                                ) {
                                    reviewAction(index, row)
                                }.apply { isEnabled = row.available }
                            )
                        }
                        if (!row.available) card.alpha = 0.55f
                        card.addView(inner)
                        content.addView(card)
                    }
                    GalaxySettings.Control.READOUT -> {
                        val card = cardShell()
                        card.addView(cardLabel(row))
                        card.addView(TextView(activity).apply {
                            text = GalaxySettings.valueWithUnit(row)
                                .ifEmpty { "—" }
                            dpText(21f)
                            typeface = Typeface.create(
                                "sans-serif-medium", Typeface.NORMAL
                            )
                            setTextColor(pal.accentBlue)
                            setPadding(dp(16), dp(2), dp(16), dp(12))
                        })
                        if (row.reason.isNotEmpty()) {
                            card.addView(cardReason(row).apply {
                                setPadding(dp(16), 0, dp(16), dp(10))
                            })
                        }
                        content.addView(card)
                    }
                }
            }
        }

        render = {
            sceneView.update(SettingsScene.from(combinedRows()))
            content.removeAllViews()
            val combined = entries.size > 1
            for (entry in entries) {
                val loaded = pages[entry.id]
                // In a multi-page section, a page the comma marks
                // advanced-only is hidden entirely in Simple mode
                // (agy review, 2026-12-05) — the portal's split.
                // A single-page section keeps the "Advanced
                // setting" note instead: the user opened that page
                // deliberately from the list.
                if (combined && loaded != null &&
                    !GalaxySettings.pageVisible(loaded.levels, loaded.settingsMode)
                ) {
                    continue
                }
                if (combined) {
                    content.addView(createSectionHeader(entry.title, pal))
                }
                if (loaded == null) {
                    content.addView(
                        noteView(
                            loadErrors[entry.id]?.let { err ->
                                "Couldn't load this page from the " +
                                    "comma. " + err
                            } ?: "Loading settings…"
                        )
                    )
                } else {
                    renderPageCards(entry.id, loaded)
                }
            }
        }

        content.addView(noteView("Loading settings…"))
        loadAll()
        showDialogSafely(dialog)
    }

    /**
     * Providers (Addendum 119): the Maps & Directions dropdowns that
     * used to sit inside Phone Data — the comma's map/route sources
     * and this phone's base map, together under Maps & Navigation.
     * A pick is written to the comma through the navigation
     * configure action; success reopens this dialog on the fresh
     * state, failure shows the comma's own error and changes nothing.
     */
    /** Permission flow for reading other map apps' navigation
     *  notifications. Only map packages are read (privacy).
     *  Google Maps destination auto-shares to the comma when
     *  ParamAuto has no destination (toggle, default on);
     *  other map apps only offer their destination here. */
    fun showMapNotificationsDialog() {
        val enabled = MapNotificationListenerService.isEnabled(activity)
        val autoShare = ExternalMapAutoSharePrefs.isEnabled(activity)
        val (dialog, body, pal) = createM3Dialog("Other map apps")
        fun summary(auto: Boolean): String = when {
                enabled && auto ->
                    "On. Google Maps destinations are shared to " +
                        "the comma automatically when ParamAuto " +
                        "has no destination. On the comma, set " +
                        "Navigation to Nav share first. Waze and other map " +
                        "apps only offer their destination here — " +
                        "nothing is sent until you accept. Only " +
                        "map apps' navigation notifications are read."
                enabled ->
                    "On. Destinations from Google Maps, Waze and " +
                        "other map apps are offered here; nothing " +
                        "is shared until you accept. Only map " +
                        "apps' navigation notifications are read."
                else ->
                    "Let ParamAuto pick up the destination from " +
                        "Google Maps or Waze notifications. Only " +
                        "map apps are read; nothing else. Android " +
                        "will ask you to allow notification access " +
                        "for ParamAuto. Auto-share below takes " +
                        "effect only after you allow access, and " +
                        "only for Google Maps."
        }
        val summaryView = TextView(activity).apply {
            text = summary(autoShare)
            dpText(14f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), 0, dp(4), 0)
        }
        body.addView(summaryView)
        val card = createGroupCard(pal)
        card.addView(createSwitchRow(
            SettingsIconView.Kind.MAP,
            "Auto-share Google Maps destination",
            "On: send it to the comma automatically when " +
                "ParamAuto has no destination (comma " +
                "Navigation must be set to Nav share). " +
                "Off: ask here first, like Waze and other map apps.",
            autoShare, pal, subtitleMaxLines = Int.MAX_VALUE
        ) { on ->
            ExternalMapAutoSharePrefs.setEnabled(activity, on)
            summaryView.text = summary(on)
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV,
                "phone nav auto-share toggle: $on"
            )
        })
        body.addView(card)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(24), 0, 0) }
        }
        row.addView(createTonalButton("Close", pal) {
            dialog.dismiss()
        })
        row.addView(createPrimaryButton(
            if (enabled) "Manage" else "Allow", pal
        ) {
            dialog.dismiss()
            try {
                activity.startActivity(
                    Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                )
            } catch (e: Exception) {
                Toast.makeText(
                    activity, "Open Settings > Notifications > Device & app notifications",
                    Toast.LENGTH_LONG
                ).show()
            }
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)
                ?.setMargins(dp(8), 0, 0, 0)
                ?: run {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(dp(8), 0, 0, 0) }
                }
        })
        body.addView(row)
        showDialogSafely(dialog)
    }

    /**
     * Map providers (Paramesh, 2026-12-31): ONE place for the 3
     * providers. Drag ≡ to rearrange priority (directions + speed
     * limit try in that order); tap a provider to view only its
     * related settings below (key/usage, phone-key gate, traffic /
     * vector / signals, offline). Comma Maps/Directions kept above.
     * Nothing dropped: keys, offline, usage, phone toggles that
     * used to live in Map keys / Phone data / Maps & offline /
     * Data & cache are reachable from the viewed provider.
     */
    fun showProvidersDialog(
        client: CommaClient?,
        viewed: PhoneSourceOrder.Source =
            NavStateManager.phoneProviderOrder.first(),
        onUpdated: () -> Unit = {},
        onThemeChanged: () -> Unit = {}
    ) {
        val (dialog, body, pal) = createM3Dialog(
            "Map providers",
            "Drag ≡ for priority · tap a provider for its settings"
        )
        var reverting = false
        if (client == null) Toast.makeText(activity,
            "Comma client unavailable — reopen Settings.",
            Toast.LENGTH_SHORT).show()
        val hasMapboxToken = !(client?.mapboxToken ?: NavStateManager.mapboxToken).isNullOrBlank()
        val navState = NavStateManager.commaNavProviders
        fun reopen(v: PhoneSourceOrder.Source = viewed) {
            dialog.dismiss(); showProvidersDialog(client, v, onUpdated, onThemeChanged)
        }
        fun applyProviderPatch(patch: JSONObject) {
            val endpoint = client?.getEffectiveNavigationEndpoint()
            val baseUrl = SgGalaxyClient.baseUrlFor(endpoint ?: GalaxyLinks.HOTSPOT_GATEWAY)
            Thread {
                val (code, error) = NavigationManager()
                    .configureNavSettingsSg(baseUrl, patch)
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed ||
                        !dialog.isShowing) return@runOnUiThread
                    if (code == 200) {
                        Toast.makeText(activity, "Saved on the comma",
                            Toast.LENGTH_SHORT).show(); reopen()
                    } else Toast.makeText(activity,
                        error ?: "Comma answered HTTP $code",
                        Toast.LENGTH_LONG).show()
                }
            }.start()
        }
        val noComma = isNoComma(client)
        // Comma providers (unchanged functionality); hidden in
        // No comma — phone-only shows no comma controls.
        if (!noComma) {
        body.addView(createSectionHeader("COMMA", pal))
        val commaCard = createGroupCard(pal)
        for ((title, sub, current, isMap) in listOf(
            arrayOf("Maps", "Map tiles drawn by the comma",
                navState?.mapProvider ?: "", "map"),
            arrayOf("Directions", "Routes & place search used by the comma",
                navState?.routeProvider ?: "", "route"))) {
            if (commaCard.childCount > 0) commaCard.addView(createDivider(pal))
            commaCard.addView(createSettingsRow(
                iconKind = SettingsIconView.Kind.MAP, title = title,
                subtitle = if (navState != null) sub
                    else "Comma hasn't reported map settings yet",
                badgeText = navState?.let { GoogleNav.providerLabel(current) },
                badgeActive = navState != null, pal = pal) {
                if (navState == null) Toast.makeText(activity,
                    "This comma hasn't reported provider settings yet",
                    Toast.LENGTH_LONG).show()
                else showSheetListPicker(title,
                    listOf(GoogleNav.MAPBOX, GoogleNav.GOOGLE), current,
                    { GoogleNav.providerLabel(it) }) { picked ->
                    applyProviderPatch(GoogleNav.providerPatch(
                        mapProvider = if (isMap == "map") picked else null,
                        routeProvider = if (isMap == "route") picked else null))
                }
            })
        }
        body.addView(commaCard)
        }

        // Phone providers, drag priority.
        body.addView(createSectionHeader(
            "PHONE PROVIDERS — PRIORITY ORDER", pal))
        val order = NavStateManager.phoneProviderOrder
        val enabled = NavStateManager.phoneDirectionProviders
        val phoneMapPref = PhoneGoogle.sanitizeMapSource(NavStateManager.phoneMapSource)
        val card = createGroupCard(pal)
        order.forEachIndexed { index, src ->
            if (index > 0) card.addView(createDivider(pal))
            val label = PhoneSourceOrder.label(src)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(11), dp(12), dp(11))
                isClickable = true; isFocusable = true
                foreground = rippleForeground()
                contentDescription = "$label, priority ${index + 1}" +
                    if (src == viewed) ", settings shown below" else ""
                setOnClickListener { if (src != viewed) reopen(src) }
            }
            var downY = 0f
            val handle = TextView(activity).apply {
                text = "≡"; dpText(22f); setTextColor(pal.textSecondary)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                contentDescription =
                    "Drag to rearrange $label priority, or tap to move up"
                setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            downY = e.rawY
                            v.parent?.requestDisallowInterceptTouchEvent(true); true
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            row.translationY = e.rawY - downY; true
                        }
                        android.view.MotionEvent.ACTION_UP -> {
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                            row.translationY = 0f
                            val dy = e.rawY - downY
                            val slop = android.view.ViewConfiguration
                                .get(activity).scaledTouchSlop
                            val steps = if (kotlin.math.abs(dy) <= slop) 0
                                else kotlin.math.round(dy /
                                    row.height.coerceAtLeast(1).toFloat()).toInt()
                            val target = when {
                                steps != 0 -> (index + steps)
                                    .coerceIn(order.indices)
                                kotlin.math.abs(dy) <= slop && index > 0 ->
                                    index - 1 // tap = move up
                                else -> index
                            }
                            if (target != index) {
                                if (client == null) Toast.makeText(activity,
                                    "Comma client unavailable — reopen Settings.",
                                    Toast.LENGTH_SHORT).show()
                                else {
                                    client.setPhoneProviderOrder(
                                        PhoneSourceOrder.move(order, index, target))
                                    reopen(src)
                                }
                            }
                            true
                        }
                        android.view.MotionEvent.ACTION_CANCEL -> {
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                            row.translationY = 0f; true
                        }
                        else -> false
                    }
                }
            }
            row.addView(handle)
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(activity).apply {
                text = "${index + 1}. $label" +
                    if (src == viewed) "  ▾" else ""
                dpText(15f); setTextColor(pal.textPrimary)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            col.addView(TextView(activity).apply {
                text = when (src) {
                    PhoneSourceOrder.Source.GOOGLE ->
                        if (PhoneGoogle.effectiveGoogleKey() != null)
                            "Key active" else "Key off / not saved"
                    PhoneSourceOrder.Source.MAPBOX ->
                        if (hasMapboxToken) "Token saved" else "No token saved"
                    PhoneSourceOrder.Source.OSM -> "Free, no key"
                } + if (phoneMapPref == when (src) {
                        PhoneSourceOrder.Source.GOOGLE -> PhoneGoogle.SOURCE_GOOGLE
                        PhoneSourceOrder.Source.MAPBOX -> PhoneGoogle.SOURCE_MAPBOX
                        PhoneSourceOrder.Source.OSM -> PhoneGoogle.SOURCE_OSM
                    }) " · phone map" else ""
                dpText(12.5f); setTextColor(pal.textSecondary)
            })
            row.addView(col)
            row.addView(TextView(activity).apply {
                val on = src in enabled
                text = if (on) "Routes on" else "Routes off"; dpText(11.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(if (on) pal.accentGreen else pal.textSecondary)
                background = HudOverlay.makeCardBg(activity,
                    if (on) pal.accentGreenTonalBg else pal.inputBg, 11)
                setPadding(dp(9), dp(3), dp(9), dp(3))
            })
            card.addView(row)
        }
        body.addView(card)
        body.addView(TextView(activity).apply {
            text = "Tap Google/Mapbox for key, usage & offline maps; " +
                "tap OSM for vector/signals. Priority drives phone " +
                "directions + speed limit."
            dpText(12.5f); setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(6), dp(4), 0)
        })

        // Related settings for the viewed provider only.
        body.addView(createSectionHeader(
            "${PhoneSourceOrder.label(viewed).uppercase()} SETTINGS", pal))
        val rel = createGroupCard(pal)
        fun addRow(v: View) {
            if (rel.childCount > 0) rel.addView(createDivider(pal)); rel.addView(v)
        }
        // Directions on/off (at least one, existing rule).
        addRow(createSwitchRow(SettingsIconView.Kind.ROUTES,
            "Use for phone directions",
            "Off skips ${PhoneSourceOrder.label(viewed)} for phone routes; priority is the order above.",
            viewed in enabled, pal, 4) { on ->
            val next = if (on) enabled + viewed else enabled - viewed
            if (next.isEmpty()) {
                Toast.makeText(activity,
                    "Keep at least one phone directions provider",
                    Toast.LENGTH_SHORT).show(); reopen()
            } else { client?.setPhoneDirectionProviders(next); reopen() }
        })
        // Phone base map choice (existing preference, preserved).
        val srcName = when (viewed) {
            PhoneSourceOrder.Source.GOOGLE -> PhoneGoogle.SOURCE_GOOGLE
            PhoneSourceOrder.Source.MAPBOX -> PhoneGoogle.SOURCE_MAPBOX
            PhoneSourceOrder.Source.OSM -> PhoneGoogle.SOURCE_OSM
        }
        addRow(createSettingsRow(SettingsIconView.Kind.MAP,
            "Use for phone map",
            "Base map shown on this phone (falls back if unusable)",
            if (phoneMapPref == srcName) "Selected" else null,
            phoneMapPref == srcName, pal = pal) {
            client?.setPhoneMapSource(srcName)
            Toast.makeText(activity,
                "Phone map: ${PhoneGoogle.sourceLabel(srcName)}",
                Toast.LENGTH_SHORT).show(); reopen()
        })
        when (viewed) {
            PhoneSourceOrder.Source.GOOGLE -> {
                addRow(createSettingsRow(SettingsIconView.Kind.KEY,
                    "Google key & usage",
                    "Comma + phone keys, usage, setup help", pal = pal) {
                    dialog.dismiss()
                    showMapKeysDialog(client, onUpdated, ProviderGuide.TAB_GOOGLE)
                })
                var r: LinearLayout? = null
                r = createSwitchRow(SettingsIconView.Kind.MAP,
                    "Use phone Google key",
                    "Why: Google phone maps, search, routes and speed limits. Saving a valid key turns this on automatically.",
                    NavStateManager.usePhoneGoogleKey, pal, 6) { on ->
                    if (reverting) return@createSwitchRow
                    val saved = (client?.googleApiKey
                        ?: NavStateManager.googleApiKey)?.trim()
                    when {
                        on && saved.isNullOrBlank() -> {
                            reverting = true; rowSwitch(r)?.isChecked = false; reverting = false
                            Toast.makeText(activity,
                                "No Google API key saved — add it in Google key & usage first.",
                                Toast.LENGTH_LONG).show()
                        }
                        on && !GoogleNav.isValidGoogleKey(saved.orEmpty()) -> {
                            reverting = true; rowSwitch(r)?.isChecked = false; reverting = false
                            Toast.makeText(activity,
                                "Saved Google API key is malformed — re-enter it in Google key & usage first.",
                                Toast.LENGTH_LONG).show()
                        }
                        else -> { client?.setUsePhoneGoogleKey(on); onThemeChanged(); reopen() }
                    }
                }
                addRow(r)
            }
            PhoneSourceOrder.Source.MAPBOX -> {
                addRow(createSettingsRow(SettingsIconView.Kind.KEY,
                    "Mapbox key & usage",
                    "Comma + phone token, usage, setup help", pal = pal) {
                    dialog.dismiss()
                    showMapKeysDialog(client, onUpdated, ProviderGuide.TAB_MAPBOX)
                })
                var r: LinearLayout? = null
                r = createSwitchRow(SettingsIconView.Kind.MAP,
                    "Use phone Mapbox key",
                    "Why: uses the Mapbox key saved in this app for map tiles.",
                    NavStateManager.usePhoneMapboxKey, pal, 4) { on ->
                    if (reverting) return@createSwitchRow
                    if (on && !hasMapboxToken) {
                        reverting = true; rowSwitch(r)?.isChecked = false; reverting = false
                        Toast.makeText(activity, MapboxKeyGate.ERROR_MESSAGE,
                            Toast.LENGTH_LONG).show()
                    } else { client?.setUsePhoneMapboxKey(on); onThemeChanged(); reopen() }
                }
                addRow(r)
                var t: LinearLayout? = null
                t = createSwitchRow(SettingsIconView.Kind.MAP, "Traffic",
                    "Why: live traffic colors on Mapbox maps (phone + Auto). Needs your Mapbox key.",
                    NavStateManager.usePhoneTraffic, pal, 4) { on ->
                    if (reverting) return@createSwitchRow
                    if (on && !hasMapboxToken) {
                        reverting = true; rowSwitch(t)?.isChecked = false; reverting = false
                        Toast.makeText(activity, MapboxKeyGate.ERROR_MESSAGE,
                            Toast.LENGTH_LONG).show()
                    } else { client?.setUsePhoneTraffic(on); onThemeChanged(); reopen() }
                }
                addRow(t)
                addRow(createSettingsRow(SettingsIconView.Kind.DOWNLOAD,
                    "Maps & offline data",
                    "Offline map pack download", pal = pal) {
                    dialog.dismiss(); showMapboxTokenDialog(client, onUpdated)
                })
            }
            PhoneSourceOrder.Source.OSM -> {
                addRow(createSwitchRow(SettingsIconView.Kind.MAP,
                    "Use phone vector map (OpenFreeMap)",
                    "Why: on streams OpenFreeMap vector tiles, off uses plain OpenStreetMap raster. Both free, no key.",
                    NavStateManager.usePhoneVectorMap, pal, 6) { on ->
                    client?.setUsePhoneVectorMap(on); onThemeChanged(); reopen()
                })
                addRow(createSwitchRow(SettingsIconView.Kind.MAP,
                    "Traffic signals on map",
                    "Why: traffic-light markers from OpenStreetMap (locations only, patchy coverage).",
                    NavStateManager.usePhoneSignals, pal, 4) { on ->
                    client?.setUsePhoneSignals(on)
                })
                addRow(createSwitchRow(SettingsIconView.Kind.MAP,
                    "Stop signs on map",
                    "Why: stop-sign markers from OpenStreetMap (patchy coverage).",
                    NavStateManager.usePhoneStops, pal, 4) { on ->
                    client?.setUsePhoneStops(on)
                })
            }
        }
        body.addView(rel)

        // Shared across providers (moved from Phone data).
        body.addView(createSectionHeader("ALL PROVIDERS", pal))
        val all = createGroupCard(pal)
        all.addView(createSwitchRow(SettingsIconView.Kind.SPEED,
            "Use phone speed limit",
            "Why: limit from providers in priority order when the watcher has no fresh reading.",
            NavStateManager.usePhoneSpeedLimit, pal, 4) { on ->
            client?.setUsePhoneSpeedLimit(on)
            if (!on && !NavStateManager.watcherSpeedLimitFresh())
                NavStateManager.speedLimitMph = 0
            reopen()
        })
        all.addView(createDivider(pal))
        all.addView(createSwitchRow(SettingsIconView.Kind.MAP,
            "Use phone search",
            "Why: searches from the phone — off searches on the comma only.",
            NavStateManager.usePhoneSearch, pal, 4) { on ->
            client?.setUsePhoneSearch(on); reopen()
        })
        all.addView(createDivider(pal))
        all.addView(createSettingsRow(SettingsIconView.Kind.CHART,
            "Data & cache usage", "Cached tiles · API counters",
            pal = pal) {
            dialog.dismiss(); showUsageCountersDialog()
        })
        body.addView(all)

        // Status: who serves speed limit/search now (kept).
        val status = StringBuilder()
        val speedPlan = PhoneSourceOrder.plan(
            googleUsable = PhoneGoogle.effectiveGoogleKey() != null,
            mapboxUsable = hasMapboxToken, phoneDataAllowed = true,
            order = NavStateManager.phoneProviderOrder)
        status.append(when {
            !NavStateManager.usePhoneSpeedLimit ->
                if (noComma) "Speed limit: off" else "Speed limit: off — comma only"
            else -> "Speed limit: " + when (speedPlan.firstOrNull()) {
                PhoneSourceOrder.Source.GOOGLE -> "Google (Roads)"
                PhoneSourceOrder.Source.MAPBOX -> "Mapbox (Directions)"
                else -> "OpenStreetMap (free fallback)"
            } + if (NavStateManager.googleBudgetExhausted &&
                NavStateManager.usePhoneGoogleKey &&
                order.firstOrNull() == PhoneSourceOrder.Source.GOOGLE)
                " (Google budget at 95%+)" else ""
        }).append("\n").append(when {
            !NavStateManager.usePhoneSearch ->
                if (noComma) "Search: off" else "Search: comma"
            PhoneGoogle.effectiveGoogleKey() != null -> "Search: Google Places"
            NavStateManager.googleBudgetExhausted &&
                NavStateManager.usePhoneGoogleKey && hasMapboxToken ->
                "Search: Mapbox (Google budget at 95%+)"
            hasMapboxToken -> "Search: Mapbox"
            else -> "Search: Photon (OSM)"
        })
        if (!noComma) navState?.maxBudgetFraction?.let { f ->
            val pct = (f * 100 + 0.5).toInt()
            status.append("\n").append(if (navState.budgetSwitchDue())
                "Comma Google usage: $pct% of a free limit — switched to Mapbox (95% rule)"
            else "Comma Google usage: $pct% of a free limit — switches to Mapbox at 95%")
        }
        if (!noComma && navState != null && navState.routeProvider == GoogleNav.GOOGLE &&
            !navState.hasGoogleKey) status.append(
            "\nGoogle directions start once a Google key is saved on the " +
            "comma (Mapbox/Google key & usage above) — until then the " +
            "comma keeps routing with Mapbox.")
        body.addView(TextView(activity).apply {
            text = status.toString(); dpText(12.5f)
            setTextColor(pal.textSecondary); setPadding(dp(4), dp(8), dp(4), 0)
        })
        showDialogSafely(dialog)
    }

    /**
     * openpilot/sunnypilot Navigation (alpha) setup (Param,
     * 2026-12-25): JWT from jwt.comma.ai (Keystore-encrypted, never
     * logged), manual dongle ID, target override, test send/clear
     * with confirmation. Warnings stay visible: Navigation (alpha)
     * On, onroad guidance only, clears offroad, multi-stop collapses
     * to the final stop, comma routing may 403 without a Mapbox
     * token / comma API entitlement.
     */
    /** Moved into Connection mode (Param, 2026-12-30): shown
     * only while Comma Connect is the viewed connection. */
    fun showAthenaNavDialog(
        client: CommaClient?, onUpdated: () -> Unit = {}
    ) {
        showConnectionModeDialog(
            client, CommaClient.MODE_COMMA_CONNECT, onUpdated
        )
    }

    private fun buildAthenaSection(
        body: LinearLayout, pal: M3Palette,
        client: CommaClient?, onReopen: () -> Unit
    ) {
        val store = AthenaNavStore.create(activity)
        body.addView(createSectionHeader(
            "OPENPILOT DESTINATION", pal))
        fun note(text: String) = TextView(activity).apply {
            this.text = text
            dpText(12.5f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(8), dp(4), 0)
        }
        fun label(text: String) = TextView(activity).apply {
            this.text = text
            dpText(13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(pal.textPrimary)
            setPadding(dp(4), dp(12), dp(4), dp(4))
        }

        // Assigned below once inputs exist; picker saves typed
        // fields before reopening so nothing typed is lost.
        lateinit var saveInputsRef: () -> Boolean
        val card = createGroupCard(pal)
        card.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.NAVIGATION,
                title = "Navigation engine",
                subtitle = "Star (Galaxy) or Stock (Navigation alpha) on StarPilot; Auto defaults Star",
                badgeText = store.preference().label,
                badgeActive = true,
                pal = pal
            ) {
                showSheetListPicker(
                    "Send destinations to",
                    NavTargetPreference.entries.map { it.name },
                    store.preference().name,
                    { NavTargetPreference.parse(it).label }
                ) { picked ->
                    // Keep typed-but-unsaved fields: save first, then
                    // reopen on the new preference.
                    if (!saveInputsRef()) return@showSheetListPicker
                    val engine = NavTargetPreference.parse(picked)
                    val midTrip = NavStateManager.activeDestination != null ||
                        AthenaNavSender.sessionActive(activity)
                    fun applyEngine() {
                        AthenaNavSender.setEngine(activity, engine)
                        onReopen()
                    }
                    if (midTrip && engine != store.preference()) {
                        android.app.AlertDialog.Builder(activity)
                            .setTitle("Switch navigation engine?")
                            .setMessage(
                                "A trip is active. Switching clears " +
                                    "the previous engine's destination " +
                                    "so both never navigate together. " +
                                    "Pick the destination again after " +
                                    "switching."
                            )
                            .setNegativeButton("Keep current", null)
                            .setPositiveButton("Switch") { _, _ ->
                                applyEngine()
                            }
                            .create().also { DialogRegistry.show(it) }
                    } else applyEngine()
                }
            }
        )
        body.addView(card)

        body.addView(label("Dongle ID"))
        val dongleInput = createInputBox(
            store.dongleId() ?: "", "e.g. 0123456789abcdef", pal
        )
        body.addView(dongleInput)
        body.addView(label("Comma JWT (from jwt.comma.ai)"))
        val jwtInput = createInputBox(
            "", if (store.hasJwt()) "Saved — paste to replace" else "Paste JWT",
            pal, isPassword = true
        )
        body.addView(jwtInput)
        body.addView(note(
            "Stored encrypted (Android Keystore), never logged. Use the " +
                "account this comma is paired to."
        ))
        body.addView(createTonalButton(
            "Find my comma on comma connect", pal
        ) {
            if (!saveInputsRef()) return@createTonalButton
            val jwt = store.jwt().orEmpty()
            if (jwt.isBlank()) {
                Toast.makeText(activity, "Paste the JWT first, then find devices", Toast.LENGTH_SHORT).show()
                return@createTonalButton
            }
            Toast.makeText(activity, "Asking comma connect…", Toast.LENGTH_SHORT).show()
            Thread {
                val result = CommaConnectClient().listDevices(jwt)
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "comma connect devices ok=${result.ok} " +
                        "count=${result.devices.size}"
                )
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) {
                        return@runOnUiThread
                    }
                    Toast.makeText(activity, result.userMessage, Toast.LENGTH_LONG).show()
                    // Galaxy-learned suffix uniquely matching an
                    // account device auto-populates the dongle.
                    val suffixMatch = if (result.ok) {
                        DongleLearn.matchBySuffix(
                            result.devices,
                            store.learnedDongleSuffix()
                        )
                    } else null
                    if (suffixMatch != null &&
                        store.manualDongleId() == null
                    ) {
                        DongleLearn.learnFull(
                            activity, suffixMatch.dongleId,
                            "comma-connect-suffix-match"
                        )
                        dongleInput.setText(suffixMatch.dongleId)
                        if (saveInputsRef()) {
                            Toast.makeText(
                                activity,
                                "Dongle auto-populated from Galaxy " +
                                    "suffix match",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } else if (result.ok) {
                        showSheetListPicker(
                            "Pick your comma",
                            result.devices.map { it.dongleId },
                            store.dongleId() ?: "",
                            { id ->
                                result.devices.firstOrNull {
                                    it.dongleId == id
                                }?.label ?: id
                            }
                        ) { picked ->
                            dongleInput.setText(picked)
                            if (saveInputsRef()) {
                                Toast.makeText(
                                    activity,
                                    "Dongle saved from comma connect",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }
            }.start()
        })
        body.addView(label("Mapbox token (optional, pk.…)"))
        val mapboxInput = createInputBox(
            "", if (store.hasMapboxToken()) "Saved — paste to replace"
                else "Optional — fork builds only",
            pal, isPassword = true
        )
        body.addView(mapboxInput)
        body.addView(note(
            "Only nav-alpha fork builds can receive this (setMapboxToken); " +
                "stock openpilot/sunnypilot cannot, and it is never " +
                "required to send a destination. Without prime, guidance " +
                "needs a valid token on the device or a fork build."
        ))

        val status = note("").apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        fun saveInputs(): Boolean {
            // Validate everything before mutating the store.
            val dongle = dongleInput.text.toString().trim()
            val jwt = jwtInput.text.toString().trim()
            val mapbox = mapboxInput.text.toString().trim()
            if (dongle.isNotEmpty() && !AthenaNavClient.validDongleId(dongle)) {
                status.text = "Dongle ID looks wrong — short letters/digits only."
                return false
            }
            if (jwt.any { it.isWhitespace() }) {
                status.text = "JWT has spaces/line breaks — paste as one line."
                return false
            }
            if (mapbox.isNotEmpty() && !mapbox.startsWith("pk.")) {
                status.text = "Mapbox token should start with pk.…"
                return false
            }
            if (jwt.isNotEmpty() && !store.setJwt(jwt)) {
                status.text = "Could not encrypt the JWT — nothing saved."
                return false
            }
            if (mapbox.isNotEmpty() && !store.setMapboxToken(mapbox)) {
                status.text = "Could not encrypt the Mapbox token."
                return false
            }
            store.setDongleId(dongle.ifEmpty { null })
            jwtInput.setText("")
            mapboxInput.setText("")
            if (store.hasJwt()) jwtInput.hint = "Saved — paste to replace"
            if (store.hasMapboxToken()) {
                mapboxInput.hint = "Saved — paste to replace"
            }
            AthenaNavSender.resetCapabilities()
            return true
        }
        saveInputsRef = { saveInputs() }

        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        actions.addView(createTonalButton("Clear setup", pal) {
            android.app.AlertDialog.Builder(activity)
                .setTitle("Clear openpilot setup?")
                .setMessage(
                    "Removes the saved dongle ID, JWT and Mapbox token " +
                        "from this phone and resets the target to Auto."
                )
                .setNegativeButton("Keep", null)
                .setPositiveButton("Clear") { _, _ ->
                    store.clearAll()
                    AthenaNavSender.clearSession(activity)
                    AthenaNavSender.resetCapabilities()
                    onReopen()
                }
                .create().also { DialogRegistry.show(it) }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, dp(8), 0) }
        })
        actions.addView(createPrimaryButton("Save", pal) {
            if (saveInputs()) {
                status.text = if (store.isConfigured()) {
                    "Saved. Test send below, then pick a destination normally."
                } else {
                    "Saved, but setup is incomplete — dongle ID and JWT both needed."
                }
            }
        })
        body.addView(actions)

        val testActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
        }
        fun runTest(send: Boolean) {
            if (!saveInputs()) return
            if (!store.isConfigured()) {
                status.text = "Save a dongle ID and JWT first."
                return
            }
            val gps = NavStateManager.currentGps
            if (send && (gps == null || !gps.hasFix)) {
                status.text = "No GPS fix yet — test send uses your current " +
                    "location as the destination."
                return
            }
            android.app.AlertDialog.Builder(activity)
                .setTitle(if (send) "Test-send destination?" else "Test-clear destination?")
                .setMessage(
                    if (send) {
                        "Sends your current location to the comma as its " +
                            "destination. Navigation (alpha) must be On; " +
                            "guidance shows while driving."
                    } else {
                        "Clears the comma's Navigation (alpha) destination."
                    }
                )
                .setNegativeButton("Cancel", null)
                .setPositiveButton(if (send) "Send" else "Clear") { _, _ ->
                    status.text = if (send) "Sending…" else "Clearing…"
                    Thread {
                        val result = if (send) {
                            AthenaNavSender.send(
                                activity.applicationContext,
                                NavDestination(
                                    "Test destination", "Test destination",
                                    gps!!.latitude, gps.longitude
                                ),
                                markSession = false,
                                explicitTest = true
                            )
                        } else {
                            AthenaNavSender.clear(activity.applicationContext)
                        }
                        activity.runOnUiThread {
                            if (!activity.isFinishing && !activity.isDestroyed) {
                                status.text = result.detail
                            }
                        }
                    }.start()
                }
                .create().also { DialogRegistry.show(it) }
        }
        if (store.hasMapboxToken()) {
            testActions.addView(createTonalButton("Clear Mapbox token", pal) {
                store.setMapboxToken(null)
                AthenaNavSender.resetCapabilities()
                mapboxInput.setText("")
                mapboxInput.hint = "Optional — fork builds only"
                status.text = "Mapbox token removed from this phone."
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, dp(8), 0) }
            })
        }
        testActions.addView(createTonalButton("Test clear", pal) {
            runTest(send = false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, dp(8), 0) }
        })
        testActions.addView(createTonalButton("Test send", pal) {
            runTest(send = true)
        })
        body.addView(testActions)
        body.addView(status)
        body.addView(note(
            "Before sending: on the comma, Settings → Developer → " +
                "Navigation (alpha) must be On, and the comma must be " +
                "online. Guidance shows only while driving (onroad); the " +
                "destination clears when parked/offroad, so send after " +
                "you start driving. Multi-stop trips send only the final " +
                "stop. \"Sent\" only means the comma accepted the " +
                "destination — guidance can still fail on the comma: " +
                "403 = comma API denied (no entitlement), 401 = its " +
                "Mapbox token is invalid/revoked, or it has no Mapbox " +
                "token. Stock navd reads only its own MAPBOX_TOKEN, " +
                "not a Galaxy/StarPilot token, and ParamAuto cannot " +
                "fix comma routing from the phone."
        ))
        // ---- Comma Connect data: every documented endpoint ----
        // (Param 2026-12-27). Read endpoints merge into the
        // offline snapshot; destructive/payment endpoints are
        // confirmation-gated and never auto-called.
        body.addView(label("Comma Connect data"))
        val apiStatus = note(
            CommaConnectOfflineData.cached(activity)
                ?.displayLines(System.currentTimeMillis())
                ?.joinToString("\n")
                ?: "No Comma Connect data fetched yet — Refresh " +
                    "fetches device, last GPS, stats, routes, " +
                    "saved places and prime from comma cloud, " +
                    "even when the comma is offline."
        ).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        fun apiCreds(): Pair<String, String>? {
            if (!saveInputs()) return null
            val jwt = store.jwt().orEmpty()
            val dongle = store.dongleId().orEmpty()
            if (jwt.isBlank() ||
                !AthenaNavClient.validDongleId(dongle)
            ) {
                apiStatus.text =
                    "Save dongle ID + JWT first."
                return null
            }
            return jwt to dongle
        }
        fun runApi(
            working: String,
            block: (CommaApiClient, String, String) -> String
        ) {
            val creds = apiCreds() ?: return
            apiStatus.text = working
            Thread {
                val text = try {
                    block(CommaApiClient(), creds.first, creds.second)
                } catch (e: Exception) {
                    "Failed: ${e.javaClass.simpleName}"
                }
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        apiStatus.text = text
                    }
                }
            }.start()
        }
        fun confirmApi(
            title: String, message: String, positive: String,
            block: (CommaApiClient, String, String) -> String
        ) {
            android.app.AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setNegativeButton("Cancel", null)
                .setPositiveButton(positive) { _, _ ->
                    runApi("Working…", block)
                }
                .create().also { DialogRegistry.show(it) }
        }
        fun apiButton(text: String, onClick: () -> Unit) {
            body.addView(createTonalButton(text, pal) { onClick() })
        }

        apiButton("Refresh Comma Connect data (all read endpoints)") {
            if (apiCreds() == null) return@apiButton
            apiStatus.text = "Fetching from comma cloud…"
            CommaConnectOfflineData.fetchAsync(
                activity, force = true
            ) { snap ->
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        apiStatus.text = snap
                            ?.displayLines(System.currentTimeMillis())
                            ?.joinToString("\n")
                            ?: "Fetch failed — see journal."
                    }
                }
            }
        }
        apiButton("Account, device, location, stats, users") {
            runApi("Fetching…") { api, jwt, dongle ->
                val lines = ArrayList<String>()
                api.profile(jwt).value?.let {
                    lines.add(
                        "Account: ${it.username ?: "?"} · " +
                            "${it.points ?: 0} points"
                    )
                }
                api.device(jwt, dongle).value?.let {
                    lines.add("Device: ${it.label}")
                    lines.add(
                        "openpilot ${it.openpilotVersion ?: "?"} · " +
                            "prime=${it.prime} · owner=${it.isOwner}"
                    )
                    it.lastAthenaPingSec?.let { ping ->
                        lines.add(
                            "Last athena ping " +
                                CommaConnectOfflineData.formatAge(
                                    System.currentTimeMillis() -
                                        ping * 1000L
                                ) + " ago"
                        )
                    }
                }
                val loc = api.deviceLocation(jwt, dongle)
                lines.add(
                    if (loc.ok) {
                        "Live location received " +
                            "(comma online)"
                    } else {
                        "Live location unavailable — comma " +
                            "offline, last GPS in snapshot above"
                    }
                )
                api.deviceStats(jwt, dongle).value?.let { s ->
                    lines.add(
                        "All-time ${s.all?.distanceMiles ?: 0} mi / " +
                            "${s.all?.routes ?: 0} routes · week " +
                            "${s.week?.distanceMiles ?: 0} mi"
                    )
                }
                api.deviceUsers(jwt, dongle).value?.let { users ->
                    lines.add(
                        "Users: " + users.joinToString {
                            "${it.email} (${it.permission})"
                        }
                    )
                }
                lines.ifEmpty { listOf("No data — see journal.") }
                    .joinToString("\n")
            }
        }
        apiButton("Boot/crash logs, segments, offline queue") {
            runApi("Fetching…") { api, jwt, dongle ->
                val boot = api.bootlogs(jwt, dongle).value.orEmpty()
                val crash = api.crashlogs(jwt, dongle).value.orEmpty()
                val now = System.currentTimeMillis()
                val segments = api.segments(
                    jwt, dongle, now - 7L * 86_400_000L, now
                ).value.orEmpty()
                val queue = api.athenaOfflineQueue(jwt, dongle)
                    .value.orEmpty()
                val latest = segments
                    .maxByOrNull { it.startTimeUtcMillis ?: 0L }
                buildString {
                    append("Bootlogs ${boot.size} · crashlogs ")
                    append("${crash.size} · segments(7d) ")
                    append("${segments.size} · offline queue ")
                    append("${queue.size}")
                    latest?.canonicalRouteName?.let {
                        append("\nLatest route: $it")
                    }
                    latest?.url?.let { url ->
                        CommaApiClient.routeSignature(url)?.let { sig ->
                            append(
                                "\nRear HLS: " +
                                    CommaApiClient.rearCameraHlsUrl(
                                        dongle, sig
                                    )
                            )
                            append(
                                "\nFront HLS: " +
                                    CommaApiClient.frontCameraHlsUrl(
                                        dongle, sig
                                    )
                            )
                        }
                        CommaApiClient.gpsPathUrl(url)?.let {
                            append("\nGPS path available")
                        }
                        CommaApiClient.eventsUrl(url)?.let {
                            append("\nEvents available")
                        }
                    }
                }
            }
        }
        val routeInput = createInputBox(
            "", "Route name dongle|YYYY-MM-DD--HH-MM-SS", pal
        )
        body.addView(routeInput)
        apiButton("Route info, segments, files") {
            val route = routeInput.text.toString().trim()
            if (route.isEmpty()) {
                apiStatus.text = "Enter a route name first."
                return@apiButton
            }
            runApi("Fetching route…") { api, jwt, _ ->
                val info = api.route(jwt, route)
                val segs = api.routeSegments(jwt, route)
                val files = api.routeFiles(jwt, route)
                buildString {
                    info.value?.let {
                        append(
                            "${it.platform ?: "Route"} · " +
                                "${it.lengthMiles ?: 0} mi · " +
                                "openpilot ${it.version ?: "?"}"
                        )
                    } ?: append(info.userMessage)
                    append(
                        "\nSegments ${segs.value?.size ?: 0} · " +
                            "cameras ${files.value?.cameras?.size ?: 0} · " +
                            "logs ${files.value?.logs?.size ?: 0} " +
                            "(signed URLs valid ~1h, not journaled)"
                    )
                }
            }
        }
        apiButton("Saved places (comma cloud)") {
            runApi("Fetching places…") { api, jwt, dongle ->
                val places = api.navLocations(jwt, dongle)
                places.value?.joinToString("\n") { p ->
                    "• ${p.placeName} — ${p.placeDetails}" +
                        (p.label?.let { " ($it)" } ?: "") +
                        " [${p.saveType ?: "?"} id=${p.id}]"
                } ?: places.userMessage
            }
        }
        val placeNameInput = createInputBox("", "Place name", pal)
        val placeDetailsInput = createInputBox(
            "", "Place details / address", pal
        )
        val placeLatLngInput = createInputBox(
            "", "Latitude, longitude", pal
        )
        body.addView(placeNameInput)
        body.addView(placeDetailsInput)
        body.addView(placeLatLngInput)
        apiButton("Save place to comma cloud") {
            val parts = placeLatLngInput.text.toString()
                .split(",").map { it.trim().toDoubleOrNull() }
            if (parts.size != 2 || parts.any { it == null }) {
                apiStatus.text = "Enter latitude, longitude."
                return@apiButton
            }
            runApi("Saving place…") { api, jwt, dongle ->
                val r = api.saveNavLocation(
                    jwt, dongle,
                    CommaApiClient.NavPlace(
                        id = null, dongleId = dongle,
                        placeName = placeNameInput.text.toString(),
                        placeDetails =
                            placeDetailsInput.text.toString(),
                        latitude = parts[0]!!, longitude = parts[1]!!,
                        saveType = "favorite", label = null,
                        modified = null
                    )
                )
                if (r.ok && r.value?.success == true) {
                    "Place saved to comma cloud."
                } else r.userMessage
            }
        }
        val placeIdInput = createInputBox(
            "", "Saved place id (from list above)", pal
        )
        body.addView(placeIdInput)
        apiButton("Label place home/work") {
            val id = placeIdInput.text.toString().trim().toLongOrNull()
            if (id == null) {
                apiStatus.text = "Enter saved place id."
                return@apiButton
            }
            showSheetListPicker(
                "Label", listOf("home", "work"), "home", { it }
            ) { picked ->
                runApi("Labeling…") { api, jwt, dongle ->
                    val r = api.updateNavLocation(
                        jwt, dongle, id, "favorite", picked
                    )
                    if (r.ok) "Labeled $picked." else r.userMessage
                }
            }
        }
        apiButton("Delete saved place") {
            val id = placeIdInput.text.toString().trim().toLongOrNull()
            if (id == null) {
                apiStatus.text = "Enter saved place id."
                return@apiButton
            }
            confirmApi(
                "Delete saved place?",
                "Removes place id $id from comma cloud.",
                "Delete"
            ) { api, jwt, dongle ->
                val r = api.deleteNavLocation(
                    jwt, dongle, id, "favorite", null
                )
                if (r.ok) "Place deleted." else r.userMessage
            }
        }
        apiButton("Check saved-next destination (consumes it)") {
            confirmApi(
                "Retrieve saved-next destination?",
                "This REMOVES the saved destination from comma " +
                    "cloud, so the comma will not get it on boot. " +
                    "Only do this to inspect/clear it.",
                "Retrieve and remove"
            ) { api, jwt, dongle ->
                val r = api.nextDestination(jwt, dongle)
                when {
                    !r.ok -> r.userMessage
                    r.value == null -> "No saved-next destination."
                    else -> {
                        store.setSavedNextPending(false)
                        "Saved-next was: ${r.value.placeName} — " +
                            "${r.value.placeDetails} (now removed)"
                    }
                }
            }
        }
        apiButton("Prime subscription + payment source") {
            runApi("Fetching prime…") { api, jwt, dongle ->
                val sub = api.subscription(jwt, dongle)
                val pay = api.paymentSource(jwt)
                buildString {
                    sub.value?.let {
                        append(
                            "Prime amount ${it.amountCents ?: "?"}¢/mo" +
                                " · trial claimable=" +
                                "${it.trialClaimable}"
                        )
                    } ?: append(sub.userMessage)
                    pay.value?.let {
                        append(
                            "\nPayment: ${it.brand} •••• ${it.last4} " +
                                "exp ${it.expMonth}/${it.expYear}"
                        )
                    }
                }
            }
        }
        val stripeInput = createInputBox(
            "", "Stripe token (tok_…/pm_…, never card number)",
            pal, isPassword = true
        )
        val simInput = createInputBox(
            "", "SIM id (optional, prime data plan)", pal
        )
        body.addView(stripeInput)
        body.addView(simInput)
        apiButton("Set payment source (Stripe token)") {
            val token = stripeInput.text.toString().trim()
            if (!CommaApiClient.validStripeToken(token)) {
                apiStatus.text = "Enter a Stripe token " +
                    "(tok_…/pm_…), never a card number."
                return@apiButton
            }
            confirmApi(
                "Update payment source?",
                "Sends the Stripe token to comma billing. " +
                    "Never enter a card number here.",
                "Update"
            ) { api, jwt, _ ->
                val r = api.setPaymentSource(jwt, token)
                r.value?.let {
                    "Payment: ${it.brand} •••• ${it.last4}"
                } ?: r.userMessage
            }
        }
        apiButton("Activate prime subscription") {
            val token = stripeInput.text.toString().trim()
            if (!CommaApiClient.validStripeToken(token)) {
                apiStatus.text = "Enter a Stripe token " +
                    "(tok_…/pm_…), never a card number."
                return@apiButton
            }
            confirmApi(
                "Activate prime?",
                "Starts a paid prime subscription for this " +
                    "comma using the Stripe token above.",
                "Activate and pay"
            ) { api, jwt, dongle ->
                val r = api.activateSubscription(
                    jwt, dongle,
                    simInput.text.toString().trim().ifEmpty { null },
                    token
                )
                if (r.ok && r.value?.success == true) {
                    "Prime activated."
                } else {
                    r.value?.error ?: r.userMessage
                }
            }
        }
        apiButton("Cancel prime subscription") {
            confirmApi(
                "Cancel prime?",
                "Cancels prime for this comma at comma billing.",
                "Cancel prime"
            ) { api, jwt, dongle ->
                val r = api.cancelSubscription(jwt, dongle)
                if (r.ok) "Prime cancelled." else r.userMessage
            }
        }
        val aliasInput = createInputBox("", "New device alias", pal)
        val emailInput = createInputBox(
            "", "User email (add/remove access)", pal
        )
        body.addView(aliasInput)
        body.addView(emailInput)
        apiButton("Rename device (alias)") {
            val alias = aliasInput.text.toString().trim()
            if (alias.isEmpty()) {
                apiStatus.text = "Enter alias first."
                return@apiButton
            }
            runApi("Renaming…") { api, jwt, dongle ->
                val r = api.updateDeviceAlias(jwt, dongle, alias)
                r.value?.let { "Device: ${it.label}" }
                    ?: r.userMessage
            }
        }
        apiButton("Add device user (read access)") {
            val email = emailInput.text.toString().trim()
            if (!email.contains("@")) {
                apiStatus.text = "Enter user email."
                return@apiButton
            }
            confirmApi(
                "Add device user?",
                "Grants $email read access to this comma.",
                "Add user"
            ) { api, jwt, dongle ->
                val r = api.addDeviceUser(jwt, dongle, email)
                if (r.ok) "User added." else r.userMessage
            }
        }
        apiButton("Remove device user") {
            val email = emailInput.text.toString().trim()
            if (!email.contains("@")) {
                apiStatus.text = "Enter user email."
                return@apiButton
            }
            confirmApi(
                "Remove device user?",
                "Removes $email access to this comma.",
                "Remove user"
            ) { api, jwt, dongle ->
                val r = api.removeDeviceUser(jwt, dongle, email)
                if (r.ok) "User removed." else r.userMessage
            }
        }
        apiButton("Unpair device") {
            confirmApi(
                "Unpair this comma?",
                "Removes this device from your comma account. " +
                    "You will need to pair it again to use " +
                    "Comma Connect.",
                "Unpair"
            ) { api, jwt, dongle ->
                val r = api.unpairDevice(jwt, dongle)
                if (r.ok) {
                    "Device unpaired."
                } else r.userMessage
            }
        }
        val pairTokenInput = createInputBox(
            "", "Pair token (from device pairing QR/code)",
            pal, isPassword = true
        )
        body.addView(pairTokenInput)
        apiButton("Pair device to account") {
            val token = pairTokenInput.text.toString().trim()
            if (token.isEmpty()) {
                apiStatus.text = "Enter pair token first."
                return@apiButton
            }
            confirmApi(
                "Pair device?",
                "Pairs the device that issued this token to " +
                    "your comma account.",
                "Pair"
            ) { api, jwt, _ ->
                val r = api.pilotPair(jwt, token)
                if (r.ok) "Device paired." else r.userMessage
            }
        }
        body.addView(note(
            "Device-key endpoints (pilotauth, upload_url, " +
                "upload_urls) and the athena websocket are " +
                "device-side: they need a token signed by the " +
                "comma's private key, not your user JWT, so " +
                "ParamAuto never calls them with your JWT. " +
                "Typed client support exists for audit/tests."
        ))
        body.addView(apiStatus)
    }

    /**
     * Param Connect (beta) related settings (Paramesh,
     * 2026-12-31): moved out of Phone data into Connection mode —
     * shown when the Param Connect (or Param Local) connection is
     * tapped. Toggle + optional watcher token + slow-lead
     * threshold, unchanged behavior/persistence.
     */
    private fun buildParamConnectSection(
        container: LinearLayout,
        pal: M3Palette,
        client: CommaClient?
    ) {
        // Comma watcher (Paramesh, 2026-12-26): comma:8080/api
        // LAN-only no auth, Local/Bluetooth only — Cloud and
        // Comma Connect keep existing behavior, no bogala.in
        // fetch. Speed limit ungated; driving state + lead-lane
        // suggestion gated by Param Connect (beta) (default OFF).
        container.addView(createSectionHeader("COMMA WATCHER (8080)", pal))
        val watcherCard = createGroupCard(pal)
        watcherCard.addView(
            createSwitchRow(
                iconKind = SettingsIconView.Kind.NAVIGATION,
                title = "Param Connect (beta)",
                subtitle = "Why: the On/Off badge above is the " +
                    "connection; this beta switch gates the " +
                    "watcher overlay. Shows driving state " +
                    "(indicators, blind spot, lead car) and the " +
                    "slow-lead lane suggestion and the My RAV4 car " +
                    "icon/top-down popup via Param Local / " +
                    "Param Connect. " +
                    "Off = none of those applied/displayed. " +
                    "Speed limit reads either way.",
                initialChecked = NavStateManager.bogalaConnectEnabled,
                pal = pal,
                subtitleMaxLines = 6
            ) { enabled ->
                if (client == null) {
                    Toast.makeText(
                        activity,
                        "Comma client unavailable — reopen Settings.",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    client.setBogalaConnect(enabled)
                }
            }
        )
        watcherCard.addView(createDivider(pal))
        fun watcherNote(text: String): TextView =
            TextView(activity).apply {
                this.text = text
                dpText(13.5f)
                setTextColor(pal.textSecondary)
                setPadding(dp(4), dp(6), dp(4), dp(6))
            }
        val watcherStatus = watcherNote(
            if (client?.hasWatcherSpeedLimitToken() == true) {
                "Optional token saved. Via Param Local the " +
                    "app reads comma:8080 (event stream); a " +
                    "fresh " +
                    "watcher limit shows as “param” and wins " +
                    "over the phone route limit."
            } else {
                "LAN no-auth: the app reads comma:8080 " +
                    "(event stream); a fresh watcher limit " +
                    "shows as “param”. Token below is optional, " +
                    "only if the watcher re-enables auth."
            }
        )
        watcherCard.addView(watcherStatus)
        watcherStatus.accessibilityLiveRegion =
            View.ACCESSIBILITY_LIVE_REGION_POLITE
        val watcherInput = createInputBox(
            "", "Watcher token", pal, isPassword = true
        ).apply {
            // A bearer token is not a password-manager credential.
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        watcherCard.addView(watcherInput)
        val watcherActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(dp(4), dp(8), dp(4), dp(4))
        }
        watcherActions.addView(createTonalButton("Clear", pal) {
            when {
                client == null -> watcherStatus.text =
                    "Comma client unavailable — reopen Settings."
                client.setWatcherSpeedLimitToken(null) -> {
                    watcherInput.setText("")
                    watcherStatus.text =
                        "Token cleared — 8080 polls unauthenticated (LAN)."
                }
                else -> watcherStatus.text =
                    "Could not clear the token."
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, dp(8), 0) }
        })
        watcherActions.addView(createPrimaryButton("Save token", pal) {
            val entered = watcherInput.text.toString().trim()
            when {
                entered.isEmpty() -> watcherStatus.text =
                    "Paste the optional watcher token first — " +
                        "or Clear to remove the saved one."
                client == null -> watcherStatus.text =
                    "Comma client unavailable — reopen Settings."
                WatcherSpeedLimit.sanitizeToken(entered) == null ->
                    watcherStatus.text =
                        "That token has spaces/control characters " +
                            "inside it — paste the token only."
                client.setWatcherSpeedLimitToken(entered) -> {
                    watcherInput.setText("")
                    watcherStatus.text =
                        "Token saved. Watcher limit reads via " +
                            "Param Local (source “param”)."
                }
                else -> watcherStatus.text =
                    "Could not encrypt/save the token."
            }
        })
        watcherCard.addView(watcherActions)
        watcherCard.addView(createDivider(pal))
        watcherCard.addView(watcherNote(
            "Slow-lead lane suggestion: suggest switching lanes " +
                "when lead speed is below limit minus this many " +
                "mph (Param Connect (beta) on, 60s cooldown)."
        ))
        val thresholdInput = createInputBox(
            NavStateManager.leadLaneThresholdMph.toString(),
            "Threshold mph (default 5)", pal
        ).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        watcherCard.addView(thresholdInput)
        val thresholdActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(dp(4), dp(8), dp(4), dp(4))
        }
        thresholdActions.addView(
            createPrimaryButton("Save threshold", pal) {
                val value = thresholdInput.text.toString()
                    .trim().toIntOrNull()
                when {
                    client == null -> watcherStatus.text =
                        "Comma client unavailable — reopen Settings."
                    value == null || value !in 0..20 -> {
                        thresholdInput.error =
                            "Threshold must be 0–20 mph"
                        watcherStatus.text =
                            "Threshold must be 0–20 mph."
                    }
                    client.setLeadLaneThresholdMph(value) -> {
                        thresholdInput.error = null
                        watcherStatus.text =
                            "Lane suggestion threshold saved: " +
                                "${value} mph below limit."
                    }
                    else -> watcherStatus.text =
                        "Could not save the threshold."
                }
            }
        )
        watcherCard.addView(thresholdActions)
        container.addView(watcherCard)
    }

    fun showPhoneDataDialog(
        client: CommaClient?,
        onThemeChanged: () -> Unit,
        onToggleSimulation: () -> Unit
    ) {
        val (dialog, body, pal) = createM3Dialog(
            "Phone data",
            "Phone fallbacks only — provider keys, priority, traffic, search and speed limit live in Map providers. Turning one on explains and asks for exactly the permission it needs."
        )

        // Mapbox key gate (Param, 2026-11-04): "If Mapbox function
        // toggles are on and the Mapbox key is not there — throw error
        // and switch back." A saved ON state with no token saved is
        // switched back off here, before the rows are built, so the
        // switches below start from the corrected state.
        val hasMapboxToken = !(client?.mapboxToken ?: NavStateManager.mapboxToken).isNullOrBlank()
        var revertedAny = false
        if (MapboxKeyGate.mustSwitchBack(NavStateManager.usePhoneMapboxKey, hasMapboxToken)) {
            client?.setUsePhoneMapboxKey(false)
            revertedAny = true
        }
        // Speed limit is NOT Mapbox-gated: Google Roads and the
        // key-free OSM fallback serve it without a Mapbox token.
        // Gating it here forced the toggle off and "--" on screen.
        if (MapboxKeyGate.mustSwitchBack(NavStateManager.usePhoneTraffic, hasMapboxToken)) {
            client?.setUsePhoneTraffic(false)
            revertedAny = true
        }
        if (revertedAny) {
            Toast.makeText(activity, MapboxKeyGate.ERROR_MESSAGE, Toast.LENGTH_LONG).show()
        }

        // 1. Phone Data Fallbacks
        body.addView(createSectionHeader("PHONE FALLBACKS", pal))
        val card = createGroupCard(pal)
        var speedRow: LinearLayout? = null
        speedRow = createSwitchRow(
            iconKind = SettingsIconView.Kind.SPEED,
            title = "Use phone speed",
            subtitle = "Why: phone GPS speed fills the readout when the comma provides none. Needs Location permission - asked only if you turn this on.",
            initialChecked = NavStateManager.usePhoneSpeed,
            pal = pal,
            subtitleMaxLines = 6
        ) { enabled ->
            if (enabled) {
                gateLocationToggle(speedRow, "Use phone speed", "phone GPS speed fills the speed readout when the comma provides none.") {
                    client?.setUsePhoneSpeed(true)
                    (activity as? MainActivity)?.refreshPhoneLocationRegistration()
                }
            } else {
                client?.setUsePhoneSpeed(false)
                (activity as? MainActivity)?.refreshPhoneLocationRegistration()
            }
        }
        card.addView(speedRow)
        card.addView(createDivider(pal))
        var locationRow: LinearLayout? = null
        locationRow = createSwitchRow(
            iconKind = SettingsIconView.Kind.NAVIGATION,
            title = "Use phone location",
            subtitle = "Why: phone GPS positions the map when the comma has no fix. Needs Location permission - asked only if you turn this on.",
            initialChecked = NavStateManager.usePhoneLocation,
            pal = pal,
            subtitleMaxLines = 6
        ) { enabled ->
            if (enabled) {
                gateLocationToggle(locationRow, "Use phone location", "phone GPS positions the map when the comma has no fix.") {
                    client?.setUsePhoneLocation(true)
                    (activity as? MainActivity)?.refreshPhoneLocationRegistration()
                }
            } else {
                client?.setUsePhoneLocation(false)
                (activity as? MainActivity)?.refreshPhoneLocationRegistration()
            }
        }
        card.addView(locationRow)
        card.addView(createDivider(pal))
        var toCommaRow: LinearLayout? = null
        toCommaRow = createSwitchRow(
            iconKind = SettingsIconView.Kind.NAVIGATION,
            title = "Phone location → Comma",
            subtitle = "Why: sends phone GPS to the comma while you set a destination, so routing starts from where you are. Needs Location permission - asked only if you turn this on.",
            initialChecked = NavStateManager.usePhoneLocationToComma,
            pal = pal,
            subtitleMaxLines = 6
        ) { enabled ->
            if (enabled) {
                gateLocationToggle(toCommaRow, "Phone location to Comma", "it sends phone GPS to the comma while you set a destination, so routing starts from where you are.") {
                    client?.setUsePhoneLocationToComma(true)
                    (activity as? MainActivity)?.refreshPhoneLocationRegistration()
                }
            } else {
                client?.setUsePhoneLocationToComma(false)
                (activity as? MainActivity)?.refreshPhoneLocationRegistration()
            }
        }
        card.addView(toCommaRow)
        card.addView(createDivider(pal))
        card.addView(
            createSwitchRow(
                iconKind = SettingsIconView.Kind.NAVIGATION,
                title = "Use phone route & steps",
                subtitle = "Why: derives turn steps from the comma's route on this phone - off shows only the comma's own maneuvers. No system permission needed.",
                initialChecked = NavStateManager.usePhoneRoute,
                pal = pal,
                subtitleMaxLines = 6
            ) { enabled ->
                client?.setUsePhoneRoute(enabled)
            }
        )
        body.addView(card)

        showDialogSafely(dialog)
    }


    /** Car color picker (Paramesh, 2026-12-31), under Comma. */
    private fun showCarColorDialog(client: CommaClient?) {
        val (dialog, body, pal) = createM3Dialog(
            "Car color", "Paints the car on the non-map car screen")
        val card = createGroupCard(pal)
        body.addView(card)
        val colorStatus = TextView(activity).apply {
            text = "Car color: " + CarImagePolicy.colorName(
                NavStateManager.carColorArgb)
            dpText(13.5f)
            setTextColor(pal.textSecondary)
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        card.addView(colorStatus)
        val colorRows = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        var colorRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        colorRows.addView(colorRow)
        val colorButtons = mutableListOf<Pair<Int, TextView>>()
        fun refreshColorSelection() {
            for ((argb, btn) in colorButtons) {
                val selected =
                    NavStateManager.carColorArgb == argb
                btn.isSelected = selected
                val name = CarImagePolicy.colorName(argb)
                btn.contentDescription = "Car color $name" +
                    if (selected) ", selected" else ""
            }
        }
        for ((index, pair) in CarImagePolicy.COLORS.withIndex()) {
            val (name, argb) = pair
            if (index == 3) {
                colorRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                colorRows.addView(colorRow)
            }
            colorRow.addView(createTonalButton(name, pal) {
                if (client == null) {
                    colorStatus.text =
                        "Comma client unavailable — reopen Settings."
                } else {
                    client.setCarColor(argb)
                    colorStatus.text = "Car color: $name"
                    refreshColorSelection()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { setMargins(dp(2), 0, dp(2), 0) }
            }.also { colorButtons.add(argb to it) })
        }
        refreshColorSelection()
        card.addView(colorRows)
        showDialogSafely(dialog)
    }

    /**
     * SLC offsets glance (Feature 19): the comma's current offset table,
     * read fresh on open, read-only. When the comma's page projection
     * doesn't expose the offsets (the known current-Dom behavior),
     * [OffsetsGlance] renders the honest not-reported line instead of a
     * fabricated table. A live drift recorded by the watchdog (F12) adds
     * its warning with both tables.
     */
    fun showOffsetsGlanceDialog(client: CommaClient?) {
        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        val sg = SgGalaxyClient(SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1"))
        val (dialog, body, pal) = createM3Dialog(
            "Speed limit assist",
            "Read from the comma just now · read-only"
        )
        val loading = TextView(activity).apply {
            text = "Reading offsets…"
            dpText(14f)
            setTextColor(pal.textSecondary)
        }
        body.addView(loading)
        showDialogSafely(dialog)
        Thread {
            val offsetRows = try {
                sg.fetchSlcOffsetRows()
            } catch (_: Exception) {
                null
            }
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                body.removeAllViews()
                for (line in OffsetsGlance.labeledRows(offsetRows)) {
                    body.addView(TextView(activity).apply {
                        text = line
                        dpText(15f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(pal.textPrimary)
                        setPadding(0, dp(4), 0, dp(4))
                    })
                }
            }
        }.start()
    }

    fun showPersonalityProfileDialog(client: CommaClient?) {
        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        val baseUrl = SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1")
        val repo = SettingsRepository(SgGalaxyClient(baseUrl))
        // Display state only, from memory: isVehicleParked() would
        // fetch /api/device/state synchronously on the UI thread
        // when deviceState is null. Mutations re-check fresh state
        // on their worker thread (null below).
        val isParked = NavStateManager.deviceState?.lowercase()?.trim() == "parked"

        val sub = if (isParked) "Vehicle parked · Ready to apply" else "Shift into Park to modify"
        val (dialog, body, pal) = createM3Dialog("Driving personality", sub)

        val profiles = listOf(
            "Aggressive" to "Tighter follow distance and quicker lane response",
            "Standard" to "Balanced highway and city cruising",
            "Relaxed" to "Smooth acceleration and 1.8s follow distance",
            "Traffic" to "Low-speed traffic following, blends toward Relaxed as speed rises"
        )
        val card = createGroupCard(pal)
        profiles.forEachIndexed { idx, (name, desc) ->
            if (idx > 0) card.addView(createDivider(pal))
            card.addView(
                createSettingsRow(
                    iconKind = SettingsIconView.Kind.TUNE,
                    title = name,
                    subtitle = desc,
                    pal = pal
                ) {
                    if (!isParked) {
                        Toast.makeText(activity, "Shift into Park to change driving personality", Toast.LENGTH_SHORT).show()
                        return@createSettingsRow
                    }
                    dialog.dismiss()
                    Thread {
                        val result = repo.updatePersonalityProfile("profiles", name, null)
                        activity.runOnUiThread {
                            result.onSuccess {
                                // Feature 1: show the read-back receipt
                                // (the value the comma actually holds now)
                                // when the commit produced one.
                                val receipts = repo.lastReceipts
                                if (receipts.isNotEmpty()) {
                                    Toast.makeText(
                                        activity,
                                        receipts.joinToString("\n"),
                                        Toast.LENGTH_LONG
                                    ).show()
                                } else {
                                    Toast.makeText(activity, "Personality: $name", Toast.LENGTH_SHORT).show()
                                }
                            }.onFailure { err ->
                                Toast.makeText(activity, "Failed: ${err.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }.start()
                }
            )
        }
        body.addView(card)
        // Addendum 150 (2026-11-27, Galaxy-parity mandate): the
        // switcher above only picks the active profile — the
        // per-profile tuning (follow/jerk numbers, acceleration /
        // braking / following presets and custom curves) lives on
        // the Galaxy personalities page, opened here in the visual
        // page editor like every other Comma settings page.
        val tuneCard = createGroupCard(pal)
        tuneCard.addView(
            createSettingsRow(
                iconKind = SettingsIconView.Kind.TUNE,
                title = "Tune profiles",
                subtitle = "Following, jerk & presets for each profile",
                pal = pal
            ) {
                dialog.dismiss()
                showVisualSettingsPageDialog(
                    client, "personalities", "Driving Personalities"
                ) {}
            }
        )
        body.addView(tuneCard)
        showDialogSafely(dialog)
    }

    fun showModelLaboratoryDialog(client: CommaClient?) {
        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        if (endpoint.isNullOrBlank() && !NavStateManager.isBleConnected) {
            Toast.makeText(activity, "Connect to Comma first", Toast.LENGTH_SHORT).show()
            return
        }

        // Follow the heartbeat-identified transport: when it is
        // Cloud, the LAN endpoint may be stale/unreachable (comma
        // on car AP) — models must ride the cloud base that the
        // heartbeat just proved, not the saved LAN IP.
        val cloudBase = client?.takeIf {
            it.hasDedicatedGalaxyUrl() && it.isCloudConfigured() &&
                NavStateManager.connectionMode == CommaClient.MODE_AUTO
        }
            ?.getGalaxyCloudBase()
        val baseUrl = if (
            NavStateManager.activeTransport ==
                NavStateManager.TransportType.CLOUD && cloudBase != null
        ) cloudBase else SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1")
        var effectiveBase = baseUrl
        var repo = ModelManagerRepository(SgGalaxyClient(baseUrl))
        val devState = NavStateManager.deviceState?.lowercase()?.trim()

        if (!modelLaboratoryLoading.compareAndSet(false, true)) {
            Toast.makeText(activity, "Loading models...", Toast.LENGTH_SHORT).show()
            return
        }
        val loadThread = Thread {
            val isParked: Boolean
            val latestModels: List<GalaxyModelItem>
            val allModels: List<GalaxyModelItem>
            val actives: ActiveModel.ManagerActives
            val activeModel: Pair<String, String>?
            val downloadState: ModelDownloadState?
            val soundPacks: SoundPacks.Snapshot?
            val managerError: String?
            val laboratorySnapshot: ModelLaboratory.Snapshot?
            val displayModels: List<GalaxyModelItem>
            try {
                // Model Laboratory pair (tracker idea #18) loads in
                // parallel on its own client, so a slow/older comma
                // without the endpoint never delays the existing sheet.
                var laboratory: ModelLaboratory.Snapshot? = null
                var cloudLaboratory: ModelLaboratory.Snapshot? = null
                var labThread = Thread {
                    laboratory = ModelManagerRepository(
                        SgGalaxyClient(baseUrl)
                    ).getLaboratory()
                }.apply { start() }
                var retriedViaCloud = false
                var models = repo.getInstalledModels()
                // LAN read failed but heartbeat/cloud may still reach
                // the comma: retry once via Galaxy Cloud before
                // showing an empty sheet.
                if (ModelManagerRepository.shouldRetryViaCloud(
                        repo.managerError,
                        GalaxyCloudHost.isCloudEndpoint(baseUrl),
                        cloudBase != null
                    )
                ) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_HTTP,
                        "driving models: local read failed, retrying via cloud"
                    )
                    retriedViaCloud = true
                    effectiveBase = cloudBase!!
                    repo = ModelManagerRepository(SgGalaxyClient(cloudBase))
                    // Separate slot: never join/stall on the local
                    // lab thread; cloud lab runs parallel to manager.
                    labThread = Thread {
                        cloudLaboratory = ModelManagerRepository(
                            SgGalaxyClient(cloudBase)
                        ).getLaboratory()
                    }.apply { start() }
                    models = repo.getInstalledModels()
                }
                isParked = if (repo.managerError == null) {
                    repo.isVehicleParked(devState)
                } else devState == "parked"
                latestModels =
                    if (repo.managerError == null) repo.getLatestModels(5)
                    else emptyList()
                allModels =
                    if (repo.managerError == null) repo.getAllModels()
                    else emptyList()
                // Unreachable comma: don't stack more 20 s timeouts.
                actives = repo.getManagerActives()
                activeModel = if (
                    repo.managerError == null &&
                    actives.current == null && actives.activeSmall == null &&
                    actives.activeBig == null
                ) repo.getActiveModel(
                    ModelManagerRepository.MODELS_READ_TIMEOUT_MS) else null
                downloadState = repo.getDownloadState()
                soundPacks =
                    if (repo.managerError == null) {
                        repo.getSoundPacksSnapshot()
                    } else {
                        null
                    }
                managerError = repo.managerError
                // Null on a comma build without the endpoint — the pair
                // card is then omitted, everything else unchanged.
                if (managerError == null) {
                    labThread.join()
                } else {
                    labThread.join(2000L)
                }
                laboratorySnapshot = if (labThread.isAlive) {
                    null
                } else {
                    if (managerError != null) labThread.join()
                    if (retriedViaCloud) cloudLaboratory else laboratory
                }
                ConnectionJournal.record(
                    ConnectionJournal.CAT_APP,
                    ModelManagerRepository.journalLine(
                        NavStateManager.activeTransport.name,
                        if (GalaxyCloudHost.isCloudEndpoint(effectiveBase)) "cloud" else "local",
                        models.size, latestModels.size,
                        laboratorySnapshot != null, managerError
                    )
                )
                // The Active badge needs a row to land on: if an active pick
                // (e.g. the built-in default) is filtered out of the installed
                // list, add its entry from the full catalog.
                displayModels = models.toMutableList().also { list ->
                    val present = list.map { it.value }.toSet()
                    for (id in listOf(actives.current, actives.activeSmall, actives.activeBig)) {
                        if (id != null && id !in present) {
                            allModels.firstOrNull { it.value == id }?.let { list.add(it) }
                        }
                    }
                }
            } catch (t: Throwable) {
                modelLaboratoryLoading.set(false)
                throw t
            }

            val showSheet = Runnable {
                modelLaboratoryLoading.set(false)
                if (activity.isFinishing || activity.isDestroyed) {
                    return@Runnable
                }
                val activeLabel = actives.current?.let { id ->
                    allModels.firstOrNull { it.value == id }?.displayLabel() ?: id
                } ?: actives.activeSmall?.let { id ->
                    allModels.firstOrNull { it.value == id }?.displayLabel() ?: id
                } ?: actives.activeBig?.let { id ->
                    allModels.firstOrNull { it.value == id }?.displayLabel() ?: id
                } ?: activeModel?.second?.ifEmpty { null }
                    ?: activeModel?.first?.ifEmpty { null }
                    ?: if (managerError != null) "unavailable" else "Default"
                val (dialog, body, pal) = createM3Dialog(
                    "Driving models",
                    "Active: $activeLabel · ${when {
                        managerError == ModelManagerRepository.NO_ANSWER ->
                            "Comma unreachable"
                        managerError != null -> "Comma error"
                        isParked -> "Parked"
                        else -> "Locked while driving"
                    }}" +
                        if (downloadState != null) " · Downloading — set/download/delete disabled" else ""
                )

                // Addendum 135: a model download running on the comma
                // gets a live banner at the top — until now the app
                // never read the manager payload's download fields, so
                // a download in progress looked like nothing was
                // happening. The value is refreshed every 3 s while
                // the sheet stays open (see the loop after show()).
                var downloadValueView: TextView? = null
                // While the cancel confirm/request is in flight the
                // 3 s poll must not dismiss/reopen under it.
                val cancelFlowActive = AtomicBoolean(false)
                if (downloadState != null) {
                    val dlCard = createGroupCard(pal)
                    val dlRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(16), dp(12), dp(16), dp(12))
                    }
                    dlRow.addView(TextView(activity).apply {
                        text = "Downloading model"
                        dpText(14f)
                        setTextColor(pal.textPrimary)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    val valueView = TextView(activity).apply {
                        text = downloadState.displayText()
                        dpText(14f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(pal.textSecondary)
                    }
                    dlRow.addView(valueView)
                    downloadValueView = valueView
                    dlCard.addView(dlRow)
                    // Galaxy audit 2026-12-23: cancel the running
                    // download natively. Allowed while driving
                    // (upstream permits cancel onroad); behind a
                    // confirm so a stray tap can't kill a nearly
                    // finished download.
                    var cancelling = false
                    if (downloadState.cancelAvailable != false) {
                    dlCard.addView(createTonalButton(
                        "Cancel download", pal
                    ) {
                        if (cancelling ||
                            !cancelFlowActive.compareAndSet(false, true)
                        ) {
                            return@createTonalButton
                        }
                        showSheetConfirm(
                            title = "Cancel download",
                            message = "Stop downloading " +
                                "${(allModels.firstOrNull { it.value == downloadState.model }?.displayLabel() ?: downloadState.model).ifBlank { "this model" }}? " +
                                "You can download it again later.",
                            positiveLabel = "Cancel download",
                            negativeLabel = "Keep downloading",
                            danger = true,
                            onNegative = {
                                cancelFlowActive.set(false)
                            },
                            onDismissWithoutChoice = {
                                cancelFlowActive.set(false)
                            },
                            onPositive = {
                                if (cancelling) return@showSheetConfirm
                                cancelling = true
                                Toast.makeText(
                                    activity, "Cancelling download…",
                                    Toast.LENGTH_SHORT
                                ).show()
                                Thread {
                                    val res = repo.cancelManagerDownload(
                                        downloadState.model,
                                        downloadState.jobId
                                    )
                                    activity.runOnUiThread {
                                        cancelling = false
                                        cancelFlowActive.set(false)
                                        if (activity.isFinishing ||
                                            activity.isDestroyed
                                        ) {
                                            return@runOnUiThread
                                        }
                                        res.onSuccess { msg ->
                                            Toast.makeText(
                                                activity, msg,
                                                Toast.LENGTH_SHORT
                                            ).show()
                                            if (dialog.isShowing) {
                                                dialog.dismiss()
                                                showModelLaboratoryDialog(client)
                                            }
                                        }.onFailure { e ->
                                            Toast.makeText(
                                                activity,
                                                "Failed: ${e.message}",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }
                                }.start()
                            }
                        )
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            setMargins(dp(12), 0, dp(12), dp(12))
                        }
                    })
                    }
                    body.addView(dlCard)
                }

                // Addendum 137: per-model Delete button (Param,
                // 2026-11-22) — always behind a confirmation, same
                // wording and flow as the delete-models list.
                // While a model download is in progress, set /
                // download / delete are all disabled (Param,
                // 2026-12-11): the comma cannot do any of them
                // mid-download. Rows dim and take no taps; the
                // handlers below also guard, so a stale sheet can
                // never fire one. The 3 s poll reopens this dialog
                // when the download ends, re-enabling everything.
                val downloadInProgress = downloadState != null
                val confirmDeleteModel: (GalaxyModelItem) -> Unit = { m ->
                    if (downloadInProgress) {
                        Toast.makeText(activity, "Model download in progress — wait for it to finish", Toast.LENGTH_SHORT).show()
                    } else if (!isParked) {
                        Toast.makeText(activity, "Shift into Park to delete models", Toast.LENGTH_SHORT).show()
                    } else {
                        showSheetConfirm(
                            title = "Delete model",
                            message = "Delete ${m.displayLabel()} from the comma? You can download it again later.",
                            positiveLabel = "Delete",
                            danger = true,
                            onPositive = {
                                Thread {
                                    val res = repo.deleteModel(m.value, null)
                                    activity.runOnUiThread {
                                        res.onSuccess {
                                            Toast.makeText(activity, "Deleted: ${m.displayLabel()}", Toast.LENGTH_SHORT).show()
                                            dialog.dismiss()
                                            showModelLaboratoryDialog(client)
                                        }.onFailure { e ->
                                            Toast.makeText(activity, "Failed: ${e.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }.start()
                            }
                        )
                    }
                }

                val card = createGroupCard(pal)
                if (displayModels.isEmpty()) {
                    card.addView(createKeyValueRow(
                        "Installed models",
                        managerError ?: "None reported",
                        pal
                    ))
                } else {
                    displayModels.forEachIndexed { idx, m ->
                        if (idx > 0) card.addView(createDivider(pal))
                        val badge = ActiveModel.badgeFor(m.value, actives)
                        card.addView(
                            createSettingsRow(
                                iconKind = SettingsIconView.Kind.SPARK,
                                title = m.displayLabel(),
                                subtitle = ActiveModel.subtitleFor(m, actives.jetlinkBig),
                                badgeText = badge,
                                badgeActive = badge != null,
                                trailingActionText = if (m.isDeletable()) "Delete" else null,
                                onTrailingAction = { confirmDeleteModel(m) },
                                enabled = !downloadInProgress,
                                pal = pal
                            ) {
                                if (downloadInProgress) {
                                    Toast.makeText(activity, "Model download in progress — wait for it to finish", Toast.LENGTH_SHORT).show()
                                    return@createSettingsRow
                                }
                                if (!isParked) {
                                    Toast.makeText(activity, "Shift into Park to switch models", Toast.LENGTH_SHORT).show()
                                    return@createSettingsRow
                                }
                                // Jetlink mode: Chestnut big rows are
                                // shown for delete/visibility but the
                                // comma rejects selecting them now.
                                ActiveModel.notSelectableReason(m, actives.jetlinkBig)?.let { reason ->
                                    Toast.makeText(activity, reason, Toast.LENGTH_LONG).show()
                                    return@createSettingsRow
                                }
                                dialog.dismiss()
                                Thread {
                                    val res = repo.activateModel(m.value, m.small, null)
                                    activity.runOnUiThread {
                                        res.onSuccess {
                                            Toast.makeText(activity, "Set for next drive: ${m.displayLabel()}", Toast.LENGTH_SHORT).show()
                                        }.onFailure { e ->
                                            Toast.makeText(activity, "Failed: ${e.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }.start()
                            }
                        )
                    }
                }
                body.addView(card)
                if (managerError != null) {
                    val retryBtn = createTonalButton("Retry", pal) {
                        dialog.dismiss()
                        showModelLaboratoryDialog(client)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, dp(10), 0, 0) }
                    }
                    body.addView(retryBtn)
                }

                if (latestModels.isNotEmpty()) {
                    val latestLabel = TextView(activity).apply {
                        text = "Latest models"
                        dpText(13f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(pal.textSecondary)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(dp(2), dp(12), 0, dp(6)) }
                    }
                    body.addView(latestLabel)

                    val latestCard = createGroupCard(pal)
                    latestModels.forEachIndexed { idx, m ->
                        if (idx > 0) latestCard.addView(createDivider(pal))
                        val sizeMb = if (m.artifactSizeBytes > 0) {
                            (m.artifactSizeBytes / 1_000_000.0).roundToInt()
                        } else 0
                        val subtitleParts = mutableListOf<String>()
                        if (m.released.isNotEmpty()) subtitleParts.add("Released ${m.released}")
                        if (sizeMb > 0) subtitleParts.add("$sizeMb MB")
                        subtitleParts.add(ActiveModel.sizeClass(m.small))
                        val dlThis = if (downloadState != null && downloadState.model == m.value) downloadState else null
                        val isDownloadingThis = dlThis != null
                        if (dlThis != null) subtitleParts.add(dlThis.displayText())
                        if (m.installed || !m.downloadAvailable) {
                            ActiveModel.notSelectableReason(m, actives.jetlinkBig)
                                ?.let { subtitleParts.add(it) }
                        }
                        val latestSubtitle = subtitleParts.joinToString(" · ")
                        val activeBadge = ActiveModel.badgeFor(m.value, actives)
                        val latestBadge = activeBadge ?: when {
                            isDownloadingThis -> "Downloading"
                            m.installed -> "Downloaded"
                            m.downloadAvailable -> "Download"
                            else -> m.unavailableReason
                        }
                        latestCard.addView(
                            createSettingsRow(
                                iconKind = SettingsIconView.Kind.SPARK,
                                title = m.displayLabel(),
                                subtitle = latestSubtitle,
                                badgeText = latestBadge,
                                badgeActive = activeBadge != null || m.installed,
                                trailingActionText = if (m.isDeletable()) "Delete" else null,
                                onTrailingAction = { confirmDeleteModel(m) },
                                enabled = !downloadInProgress,
                                pal = pal
                            ) {
                                when {
                                    downloadInProgress -> {
                                        Toast.makeText(activity, "Model download in progress — wait for it to finish", Toast.LENGTH_SHORT).show()
                                    }
                                    isDownloadingThis -> {
                                        Toast.makeText(activity, "Already downloading — ${dlThis?.displayText() ?: "Downloading…"}", Toast.LENGTH_SHORT).show()
                                    }
                                    !m.installed && m.downloadAvailable -> {
                                        if (!isParked) {
                                            Toast.makeText(activity, "Shift into Park to download models", Toast.LENGTH_SHORT).show()
                                            return@createSettingsRow
                                        }
                                        val sizeText = if (sizeMb > 0) " ($sizeMb MB)" else ""
                                        showSheetConfirm(
                                            title = "Download model",
                                            message = "Download ${m.displayLabel()}$sizeText to the comma now?",
                                            positiveLabel = "Download",
                                            onPositive = {
                                                // Close the lab sheet while the
                                                // download POST is in flight so
                                                // no second action can fire
                                                // (agy review); it reopens with
                                                // actions disabled on success.
                                                dialog.dismiss()
                                                Thread {
                                                    val res = repo.downloadModel(m.value, null)
                                                    activity.runOnUiThread {
                                                        res.onSuccess {
                                                            Toast.makeText(activity, "Download started: ${m.displayLabel()}", Toast.LENGTH_SHORT).show()
                                                            dialog.dismiss()
                                                            showModelLaboratoryDialog(client)
                                                        }.onFailure { e ->
                                                            Toast.makeText(activity, "Failed: ${e.message}", Toast.LENGTH_LONG).show()
                                                        }
                                                    }
                                                }.start()
                                            }
                                        )
                                    }
                                    m.installed && m.selectable -> {
                                        if (!isParked) {
                                            Toast.makeText(activity, "Shift into Park to switch models", Toast.LENGTH_SHORT).show()
                                            return@createSettingsRow
                                        }
                                        dialog.dismiss()
                                        Thread {
                                            val res = repo.activateModel(m.value, m.small, null)
                                            activity.runOnUiThread {
                                                res.onSuccess {
                                                    Toast.makeText(activity, "Set for next drive: ${m.displayLabel()}", Toast.LENGTH_SHORT).show()
                                                }.onFailure { e ->
                                                    Toast.makeText(activity, "Failed: ${e.message}", Toast.LENGTH_LONG).show()
                                                }
                                            }
                                        }.start()
                                    }
                                    m.installed && m.builtin -> {
                                        Toast.makeText(activity, "${m.displayLabel()} is built into the comma", Toast.LENGTH_SHORT).show()
                                    }
                                    else -> {
                                        val reason = ActiveModel.notSelectableReason(m, actives.jetlinkBig)
                                        if (!reason.isNullOrEmpty()) {
                                            Toast.makeText(activity, reason, Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                            }
                        )
                    }
                    body.addView(latestCard)
                }

                if (laboratorySnapshot != null) {
                    val labCard = createGroupCard(pal).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, dp(10), 0, 0) }
                    }
                    labCard.addView(
                        createSettingsRow(
                            iconKind = SettingsIconView.Kind.SPARK,
                            title = "Model Laboratory pair",
                            subtitle = ModelLaboratory.summaryLine(laboratorySnapshot) +
                                if (laboratorySnapshot.chestnutReady) " · Chestnut ready"
                                else " · Chestnut not ready",
                            badgeText = if (laboratorySnapshot.enabled) "On" else "Off",
                            badgeActive = laboratorySnapshot.enabled,
                            pal = pal
                        ) {
                            dialog.dismiss()
                            showModelLabPairDialog(
                                repo, client, laboratorySnapshot,
                                isParked && !laboratorySnapshot.isOnroad
                            )
                        }
                    )
                    body.addView(labCard)
                }

                val deletableModels = allModels.filter { it.isDeletable() }
                if (deletableModels.isNotEmpty()) {
                    val deleteBtn = createTonalButton(
                        "Delete downloaded models", pal,
                        enabled = !downloadInProgress
                    ) {
                        dialog.dismiss()
                        showDeleteModelsDialog(repo, client, deletableModels, isParked, downloadInProgress)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            setMargins(0, dp(10), 0, 0)
                        }
                    }
                    body.addView(deleteBtn)
                }

                val soundSnapshot = soundPacks
                if (soundSnapshot != null &&
                    soundSnapshot.packs.isNotEmpty()
                ) {
                    val soundBtn = createTonalButton("Audio themes", pal) {
                        dialog.dismiss()
                        showSoundPacksDialog(
                            repo, soundSnapshot, isParked
                        )
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            setMargins(0, dp(10), 0, 0)
                        }
                    }
                    body.addView(soundBtn)
                }
                showDialogSafely(dialog)
                if (downloadState != null && dialog.isShowing) {
                    // Addendum 135: keep the banner current while the
                    // sheet stays open. When the download ends, reopen
                    // once so the model lands in its installed state.
                    // The loop dies with the sheet (isShowing checks).
                    val handler = android.os.Handler(android.os.Looper.getMainLooper())
                    val refresh = object : Runnable {
                        override fun run() {
                            if (!dialog.isShowing) return
                            if (cancelFlowActive.get()) {
                                // Cancel confirm/request in flight:
                                // keep polling later, touch nothing.
                                handler.postDelayed(this, 3000L)
                                return
                            }
                            Thread {
                                repo.getAllModels(force = true)
                                val fresh = repo.getDownloadState()
                                val fetchError = repo.managerError
                                activity.runOnUiThread {
                                    if (!dialog.isShowing ||
                                        activity.isFinishing ||
                                        activity.isDestroyed
                                    ) return@runOnUiThread
                                    if (cancelFlowActive.get()) {
                                        // Poll was in flight when
                                        // cancel started: touch
                                        // nothing, retry later.
                                        handler.postDelayed(this, 3000L)
                                        return@runOnUiThread
                                    }
                                    when {
                                        fetchError != null -> {
                                            consecutiveFailures =
                                                (consecutiveFailures + 1).coerceAtMost(4)
                                            downloadValueView?.text =
                                                "Checking download status… ($fetchError)"
                                            val delayMs =
                                                (3000L shl consecutiveFailures).coerceAtMost(15_000L)
                                            handler.postDelayed(this, delayMs)
                                        }
                                        fresh == null ||
                                            fresh.model !=
                                                downloadState.model ||
                                            fresh.jobId !=
                                                downloadState.jobId ||
                                            fresh.cancelAvailable !=
                                                downloadState.cancelAvailable -> {
                                            dialog.dismiss()
                                            showModelLaboratoryDialog(client)
                                        }
                                        else -> {
                                            consecutiveFailures = 0
                                            downloadValueView?.text = fresh.displayText()
                                            handler.postDelayed(this, 3000L)
                                        }
                                    }
                                }
                            }.start()
                        }

                        private var consecutiveFailures = 0
                    }
                    dialog.setOnDismissListener {
                        handler.removeCallbacksAndMessages(null)
                    }
                    handler.postDelayed(refresh, 3000L)
                }
            }
            var postedToUi = false
            try {
                postedToUi = Handler(Looper.getMainLooper()).post(showSheet)
            } finally {
                if (!postedToUi) modelLaboratoryLoading.set(false)
            }
        }
        try {
            Toast.makeText(activity, "Loading models...", Toast.LENGTH_SHORT).show()
            loadThread.start()
        } catch (t: Throwable) {
            modelLaboratoryLoading.set(false)
            throw t
        }
    }

    /**
     * Model Laboratory pair sheet (tracker idea #18): pick the
     * lateral (steering) and longitudinal (speed) models, download
     * any missing laboratory artifact, save the pair off, enable
     * it, update an enabled pair, or turn it off. Enable blockers
     * mirror the comma's own rules
     * ([ModelLaboratory.configureBlocker]), are shown inline above
     * the action, and the comma re-checks every rule on the write.
     * Mutations are parked-only, like every other driving-model
     * change in this sheet.
     */
    private fun showModelLabPairDialog(
        repo: ModelManagerRepository,
        client: CommaClient?,
        snapshot: ModelLaboratory.Snapshot,
        isParked: Boolean,
        chosenLateral: String = snapshot.lateralModel,
        chosenLongitudinal: String = snapshot.longitudinalModel
    ) {
        val (dialog, body, pal) = createM3Dialog(
            "Model Laboratory pair",
            "One model for steering (lateral), one for speed (longitudinal)" +
                if (isParked) "" else " · Shift into Park to change the pair"
        )
        var busy = false
        // Double-tap guard: a second tap while a picker/confirm is
        // opening must not stack a duplicate modal.
        var lastModalAtMs = 0L
        fun modalTapAllowed(): Boolean {
            val now = SystemClock.uptimeMillis()
            if (now - lastModalAtMs < 700L) return false
            lastModalAtMs = now
            return true
        }
        // Download poll: cancelled when a child modal opens (the
        // poll must never replace the sheet under a picker/confirm)
        // and on dismiss.
        var pollHandler: Handler? = null
        fun cancelPoll() {
            pollHandler?.removeCallbacksAndMessages(null)
            pollHandler = null
        }
        fun spaced(view: View): View = view.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, 0) }
        }
        fun parkedToast(action: String): Boolean {
            if (isParked) return false
            Toast.makeText(
                activity, "Shift into Park to $action", Toast.LENGTH_SHORT
            ).show()
            return true
        }

        lateinit var schedulePoll: (String, String) -> Unit
        fun reopenFresh(lat: String, lon: String) {
            Thread {
                val fresh = repo.getLaboratory()
                val parkedNow = repo.isVehicleParked(null) &&
                    fresh?.isOnroad != true
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed ||
                        !dialog.isShowing
                    ) {
                        return@runOnUiThread
                    }
                    if (fresh != null) {
                        dialog.dismiss()
                        showModelLabPairDialog(repo, client, fresh, parkedNow, lat, lon)
                    } else {
                        // Stay on this sheet; Refresh can retry. A
                        // running download keeps polling through a
                        // transient read failure.
                        busy = false
                        Toast.makeText(
                            activity,
                            "Couldn't read the Model Laboratory from the comma",
                            Toast.LENGTH_LONG
                        ).show()
                        if (dialog.isShowing) schedulePoll(lat, lon)
                    }
                }
            }.start()
        }

        schedulePoll = { lat, lon ->
            if (snapshot.downloading) {
            cancelPoll()
            val handler = Handler(Looper.getMainLooper())
            pollHandler = handler
            handler.postDelayed({
                if (dialog.isShowing && !busy &&
                    !activity.isFinishing && !activity.isDestroyed
                ) {
                    busy = true
                    reopenFresh(lat, lon)
                }
            }, 4000L)
            }
        }

        fun configure(
            enabled: Boolean,
            lat: String = chosenLateral,
            lon: String = chosenLongitudinal
        ) {
            if (busy) return
            if (parkedToast("change the model pair")) return
            ModelLaboratory.configureBlocker(snapshot, enabled, lat, lon)?.let {
                Toast.makeText(activity, it, Toast.LENGTH_LONG).show()
                return
            }
            busy = true
            Toast.makeText(
                activity,
                if (enabled) "Enabling model pair…" else "Saving model pair…",
                Toast.LENGTH_SHORT
            ).show()
            // Sheet stays open (busy-guarded) until the comma
            // answers; it never vanishes mid-request.
            Thread {
                val res = repo.configureLaboratory(enabled, lat, lon, null)
                val parkedNow = res.getOrNull()?.let {
                    repo.isVehicleParked(null) && !it.isOnroad
                } ?: isParked
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) {
                        return@runOnUiThread
                    }
                    res.onSuccess { confirmed ->
                        Toast.makeText(
                            activity,
                            if (enabled) "Model pair on" else "Model pair saved (off)",
                            Toast.LENGTH_SHORT
                        ).show()
                        dialog.dismiss()
                        showModelLabPairDialog(
                            repo, client, confirmed, parkedNow,
                            confirmed.lateralModel, confirmed.longitudinalModel
                        )
                    }.onFailure { e ->
                        busy = false
                        Toast.makeText(
                            activity, "Failed: ${e.message}", Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.start()
        }

        fun confirmEnable(label: String) {
            if (busy || !modalTapAllowed()) return
            if (parkedToast("change the model pair")) return
            ModelLaboratory.configureBlocker(
                snapshot, true, chosenLateral, chosenLongitudinal
            )?.let {
                Toast.makeText(activity, it, Toast.LENGTH_LONG).show()
                return
            }
            cancelPoll()
            showSheetConfirm(
                title = "$label model pair",
                message = "Run ${snapshot.labelFor(chosenLateral)} " +
                    "for steering and " +
                    "${snapshot.labelFor(chosenLongitudinal)} for " +
                    "speed as a Model Laboratory pair?",
                positiveLabel = "$label pair",
                onPositive = {
                    if (dialog.isShowing) configure(enabled = true)
                }
            )
        }

        val statusCard = createGroupCard(pal)
        statusCard.addView(
            createKeyValueRow(
                "Pair",
                when {
                    snapshot.enabled && snapshot.runtimeActive -> "On · running"
                    snapshot.enabled -> "On"
                    else -> "Off"
                },
                pal
            )
        )
        statusCard.addView(createDivider(pal))
        statusCard.addView(
            createKeyValueRow(
                "Chestnut",
                if (snapshot.chestnutReady) "Ready" else "Not ready",
                pal
            )
        )
        statusCard.addView(createDivider(pal))
        statusCard.addView(
            createKeyValueRow(
                "Pair runtime",
                if (snapshot.runtimeSupported) "Supported"
                else snapshot.runtimeUnavailableReason.ifEmpty { "Unavailable" },
                pal
            )
        )
        val statusNote = listOf(
            snapshot.configurationError, snapshot.runtimeError
        ).firstOrNull { it.isNotEmpty() }
        if (statusNote != null) {
            statusCard.addView(createDivider(pal))
            statusCard.addView(createKeyValueRow("Comma says", statusNote, pal))
        }
        if (snapshot.downloading) {
            statusCard.addView(createDivider(pal))
            statusCard.addView(
                createKeyValueRow(
                    "Downloading",
                    listOf(
                        snapshot.labelFor(snapshot.downloadModel),
                        snapshot.downloadProgress
                    ).filter { it.isNotEmpty() }.joinToString(" · "),
                    pal
                )
            )
        }
        body.addView(statusCard)

        if (snapshot.canCancelDownload) {
            // Cancel the laboratory artifact download natively
            // (POST /api/models/cancel {jobId}); allowed onroad
            // upstream, behind a confirm.
            body.addView(spaced(createTonalButton(
                "Cancel download", pal
            ) {
                if (busy || !modalTapAllowed()) return@createTonalButton
                cancelPoll()
                showSheetConfirm(
                    title = "Cancel download",
                    message = "Stop downloading the " +
                        "${snapshot.labelFor(snapshot.downloadModel)} " +
                        "laboratory artifact? You can download it " +
                        "again later.",
                    positiveLabel = "Cancel download",
                    negativeLabel = "Keep downloading",
                    danger = true,
                    onNegative = {
                        schedulePoll(chosenLateral, chosenLongitudinal)
                    },
                    onDismissWithoutChoice = {
                        schedulePoll(chosenLateral, chosenLongitudinal)
                    },
                    onPositive = {
                        if (busy || !dialog.isShowing) {
                            return@showSheetConfirm
                        }
                        busy = true
                        Toast.makeText(
                            activity, "Cancelling download…",
                            Toast.LENGTH_SHORT
                        ).show()
                        Thread {
                            val res = repo.cancelLaboratoryDownload(
                                snapshot.downloadJobId
                            )
                            activity.runOnUiThread {
                                if (activity.isFinishing ||
                                    activity.isDestroyed
                                ) {
                                    return@runOnUiThread
                                }
                                res.onSuccess { msg ->
                                    Toast.makeText(
                                        activity, msg,
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    reopenFresh(
                                        chosenLateral, chosenLongitudinal
                                    )
                                }.onFailure { e ->
                                    busy = false
                                    Toast.makeText(
                                        activity, "Failed: ${e.message}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                    schedulePoll(
                                        chosenLateral, chosenLongitudinal
                                    )
                                }
                            }
                        }.start()
                    }
                )
            }))
        }

        fun pickRole(isLateral: Boolean) {
            if (busy || !modalTapAllowed()) return
            val pickable = snapshot.pickable()
            val current = if (isLateral) chosenLateral else chosenLongitudinal
            if (pickable.isEmpty() && current.isEmpty()) {
                Toast.makeText(
                    activity,
                    "No combinable models in this comma's catalog",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            cancelPoll()
            showSheetListPicker(
                title = if (isLateral) "Lateral (steering) model"
                else "Longitudinal (speed) model",
                // "" clears the slot — also the escape hatch when a
                // saved model left the catalog.
                options = listOf("") + pickable.map { it.value },
                current = if (isLateral) chosenLateral else chosenLongitudinal,
                label = { value ->
                    if (value.isEmpty()) "None (clear)"
                    else snapshot.model(value)?.let { m ->
                        val base = "${m.label} (${m.stateLabel()})"
                        if (!m.ready && m.reason.isNotEmpty()) {
                            "$base — ${m.reason}"
                        } else base
                    } ?: value
                },
                onPick = { value ->
                    if (!dialog.isShowing || activity.isFinishing ||
                        activity.isDestroyed
                    ) {
                        return@showSheetListPicker
                    }
                    dialog.dismiss()
                    showModelLabPairDialog(
                        repo, client, snapshot, isParked,
                        chosenLateral = if (isLateral) value else chosenLateral,
                        chosenLongitudinal =
                            if (isLateral) chosenLongitudinal else value
                    )
                }
            )
        }

        val pickCard = createGroupCard(pal)
        fun roleRow(title: String, chosen: String, isLateral: Boolean): View {
            val model = snapshot.model(chosen)
            return createSettingsRow(
                iconKind = SettingsIconView.Kind.SPARK,
                title = title,
                subtitle = when {
                    model != null && model.eligible ->
                        "${model.label} · ${model.stateLabel()}"
                    chosen.isNotEmpty() ->
                        "$chosen · not available — choose another"
                    else -> "Tap to choose"
                },
                badgeText = model?.takeIf { it.ready }?.let { "Ready" },
                badgeActive = model?.ready == true,
                pal = pal
            ) { pickRole(isLateral) }
        }
        pickCard.addView(roleRow("Lateral (steering)", chosenLateral, true))
        pickCard.addView(createDivider(pal))
        pickCard.addView(roleRow("Longitudinal (speed)", chosenLongitudinal, false))
        body.addView(spaced(pickCard))

        for (model in ModelLaboratory.downloadable(
            snapshot, chosenLateral, chosenLongitudinal
        )) {
            val size = model.sizeLabel()
            val sizeText = if (size.isEmpty()) "" else " ($size)"
            body.addView(spaced(createTonalButton(
                "Download ${model.label} artifact$sizeText", pal
            ) {
                if (busy || !modalTapAllowed()) return@createTonalButton
                if (parkedToast("download models")) return@createTonalButton
                cancelPoll()
                showSheetConfirm(
                    title = "Download laboratory artifact",
                    message = "Download the ${model.label} laboratory " +
                        "artifact$sizeText to the comma now?",
                    positiveLabel = "Download",
                    onPositive = {
                        if (busy || !dialog.isShowing) return@showSheetConfirm
                        busy = true
                        Toast.makeText(
                            activity, "Starting download…", Toast.LENGTH_SHORT
                        ).show()
                        Thread {
                            val res = repo.downloadLaboratoryModel(model.value, null)
                            activity.runOnUiThread {
                                if (activity.isFinishing || activity.isDestroyed) {
                                    return@runOnUiThread
                                }
                                res.onSuccess {
                                    Toast.makeText(
                                        activity,
                                        "Download started: ${model.label}",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    reopenFresh(chosenLateral, chosenLongitudinal)
                                }.onFailure { e ->
                                    busy = false
                                    Toast.makeText(
                                        activity, "Failed: ${e.message}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }.start()
                    }
                )
            }))
        }

        body.addView(spaced(createTonalButton("Refresh", pal) {
            if (busy || !modalTapAllowed()) return@createTonalButton
            busy = true
            reopenFresh(chosenLateral, chosenLongitudinal)
        }))

        val changed = chosenLateral != snapshot.lateralModel ||
            chosenLongitudinal != snapshot.longitudinalModel
        if (!snapshot.enabled && changed) {
            body.addView(spaced(createTonalButton("Save pair (off)", pal) {
                if (!busy && modalTapAllowed()) configure(enabled = false)
            }))
        }
        // Inline enable blocker: the reason is readable on the
        // sheet, not only in a transient toast after a tap.
        val enableBlocker = ModelLaboratory.configureBlocker(
            snapshot, true, chosenLateral, chosenLongitudinal
        )
        if (!snapshot.enabled || changed) {
            enableBlocker?.let { blocker ->
                body.addView(TextView(activity).apply {
                    text = blocker
                    dpText(13f)
                    setTextColor(pal.textSecondary)
                    setPadding(dp(4), dp(10), dp(4), 0)
                    accessibilityLiveRegion =
                        View.ACCESSIBILITY_LIVE_REGION_POLITE
                })
            }
        }
        if (snapshot.enabled && changed) {
            body.addView(spaced(createPrimaryButton("Update pair", pal) {
                confirmEnable("Update")
            }.apply {
                if (enableBlocker != null) {
                    alpha = 0.45f
                    isEnabled = false
                }
            }))
        }
        if (snapshot.enabled && snapshot.downloading) {
            body.addView(TextView(activity).apply {
                text = ModelLaboratory.downloadWaitMessage(snapshot)
                dpText(13f)
                setTextColor(pal.textSecondary)
                setPadding(dp(4), dp(10), dp(4), 0)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
        }
        if (snapshot.enabled) {
            body.addView(spaced(createTonalButton("Turn pair off", pal) {
                if (busy || !modalTapAllowed()) return@createTonalButton
                // Turning off preserves the SAVED pair (unsaved pick
                // edits are not silently saved); a saved pick that
                // left the catalog is cleared so disabling can never
                // be trapped by an ineligible model.
                val (lat, lon) = ModelLaboratory.turnOffSelection(
                    snapshot, snapshot.lateralModel, snapshot.longitudinalModel
                )
                configure(enabled = false, lat = lat, lon = lon)
            }))
        } else {
            body.addView(spaced(createPrimaryButton("Enable pair", pal) {
                confirmEnable("Enable")
            }.apply {
                if (enableBlocker != null) {
                    alpha = 0.45f
                    isEnabled = false
                }
            }))
        }
        showDialogSafely(dialog)
        dialog.setOnDismissListener { cancelPoll() }
        if (snapshot.downloading) {
            // Poll while a download runs so progress/completion
            // lands without a manual Refresh; cancelled on dismiss
            // and when a child modal opens.
            schedulePoll(chosenLateral, chosenLongitudinal)
        }
    }

    private fun showDeleteModelsDialog(
        repo: ModelManagerRepository,
        client: CommaClient?,
        deletable: List<GalaxyModelItem>,
        isParked: Boolean,
        downloadInProgress: Boolean = false
    ) {
        val (dialog, body, pal) = createM3Dialog(
            "Delete downloaded models",
            when {
                downloadInProgress -> "Model download in progress — delete disabled"
                isParked -> "Tap a model to delete it from the comma"
                else -> "Parked only"
            }
        )
        val card = createGroupCard(pal)
        deletable.forEachIndexed { idx, m ->
            if (idx > 0) card.addView(createDivider(pal))
            val sizeMb = if (m.artifactSizeBytes > 0) {
                (m.artifactSizeBytes / 1_000_000.0).roundToInt()
            } else 0
            card.addView(
                createSettingsRow(
                    iconKind = SettingsIconView.Kind.SPARK,
                    title = m.displayLabel(),
                    subtitle = if (sizeMb > 0) "$sizeMb MB" else m.value,
                    badgeText = null,
                    badgeActive = false,
                    enabled = !downloadInProgress,
                    pal = pal
                ) {
                    if (downloadInProgress) {
                        Toast.makeText(activity, "Model download in progress — wait for it to finish", Toast.LENGTH_SHORT).show()
                        return@createSettingsRow
                    }
                    if (!isParked) {
                        Toast.makeText(activity, "Shift into Park to delete models", Toast.LENGTH_SHORT).show()
                        return@createSettingsRow
                    }
                    showSheetConfirm(
                        title = "Delete model",
                        message = "Delete ${m.displayLabel()} from the comma? You can download it again later.",
                        positiveLabel = "Delete",
                        danger = true,
                        onPositive = {
                            Thread {
                                val res = repo.deleteModel(m.value, null)
                                activity.runOnUiThread {
                                    res.onSuccess {
                                        Toast.makeText(activity, "Deleted: ${m.displayLabel()}", Toast.LENGTH_SHORT).show()
                                        dialog.dismiss()
                                        showModelLaboratoryDialog(client)
                                    }.onFailure { e ->
                                        Toast.makeText(activity, "Failed: ${e.message}", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }.start()
                        }
                    )
                }
            )
        }
        body.addView(card)
        showDialogSafely(dialog)
    }

    /**
     * Audio themes: download a pack, delete an installed one
     * (Galaxy audit 2026-12-23 — delete was web-only). Parked
     * only; a running job shows its progress line and blocks
     * both actions. Downloading does not select the pack (that
     * stays on the Sounds settings page), and deleting the
     * selected pack is refused by the comma in its own words.
     * Every action reopens on a fresh snapshot.
     */
    private fun showSoundPacksDialog(
        repo: ModelManagerRepository,
        snapshot: SoundPacks.Snapshot,
        isParked: Boolean
    ) {
        val parked = isParked && snapshot.parked != false
        val (dialog, body, pal) = createM3Dialog(
            "Audio themes",
            if (parked) {
                "Download or delete sound packs"
            } else {
                "Parked only"
            }
        )
        var busy = false
        var lastModalAtMs = 0L
        fun modalTapAllowed(): Boolean {
            val now = SystemClock.uptimeMillis()
            if (now - lastModalAtMs < 700L) return false
            lastModalAtMs = now
            return true
        }
        val jobRunning = snapshot.job?.running == true
        fun reopen(prefetched: SoundPacks.Snapshot? = null) {
            Thread {
                val fresh = prefetched ?: repo.getSoundPacksSnapshot()
                val parkedNow = fresh?.parked
                    ?: repo.isVehicleParked(null)
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed ||
                        !dialog.isShowing
                    ) {
                        return@runOnUiThread
                    }
                    if (fresh != null) {
                        dialog.dismiss()
                        showSoundPacksDialog(repo, fresh, parkedNow)
                    } else {
                        busy = false
                        Toast.makeText(
                            activity,
                            "Couldn't read the sound packs from the comma",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.start()
        }
        fun act(
            busyText: String,
            doneText: String,
            run: () -> Result<Boolean>
        ) {
            if (busy) return
            busy = true
            Toast.makeText(activity, busyText, Toast.LENGTH_SHORT).show()
            Thread {
                val res = run()
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) {
                        return@runOnUiThread
                    }
                    res.onSuccess {
                        Toast.makeText(
                            activity, doneText, Toast.LENGTH_SHORT
                        ).show()
                        if (dialog.isShowing) reopen()
                    }.onFailure { e ->
                        busy = false
                        Toast.makeText(
                            activity, "Failed: ${e.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.start()
        }
        var jobValueView: TextView? = null
        SoundPacks.jobLine(snapshot)?.let { line ->
            val jobCard = createGroupCard(pal)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                addView(TextView(activity).apply {
                    text = "Sound pack"
                    dpText(14f)
                    setTextColor(pal.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                })
                val value = TextView(activity).apply {
                    text = line
                    dpText(14f)
                    typeface = Typeface.create(
                        "sans-serif-medium", Typeface.BOLD
                    )
                    setTextColor(pal.textSecondary)
                }
                jobValueView = value
                addView(value)
            }
            jobCard.addView(row)
            body.addView(jobCard)
        }
        val card = createGroupCard(pal).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, 0) }
        }
        if (snapshot.packs.isEmpty()) {
            card.addView(
                createKeyValueRow("Sound packs", "None reported", pal)
            )
        }
        snapshot.packs.forEachIndexed { idx, pack ->
            if (idx > 0) card.addView(createDivider(pal))
            card.addView(
                createSettingsRow(
                    iconKind = SettingsIconView.Kind.SPARK,
                    title = pack.name,
                    subtitle = if (pack.installed) {
                        "Installed on device"
                    } else {
                        "Tap to download"
                    },
                    badgeText = if (pack.installed) "Installed" else null,
                    badgeActive = pack.installed,
                    trailingActionText = if (pack.installed) {
                        "Delete"
                    } else {
                        null
                    },
                    onTrailingAction = {
                        if (busy || !modalTapAllowed()) {
                            // Double-tap guard.
                        } else if (!parked) {
                            Toast.makeText(
                                activity,
                                "Shift into Park to delete sound packs",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            showSheetConfirm(
                                title = "Delete sound pack",
                                message = "Delete ${pack.name} from " +
                                    "the comma? If it is the selected " +
                                    "pack, choose another one first. " +
                                    "You can download it again later.",
                                positiveLabel = "Delete",
                                danger = true,
                                onPositive = {
                                    act(
                                        "Deleting ${pack.name}…",
                                        "Deleted: ${pack.name}"
                                    ) {
                                        repo.deleteSoundPack(pack.id, null)
                                    }
                                }
                            )
                        }
                    },
                    enabled = !jobRunning,
                    pal = pal
                ) {
                    when {
                        busy || !modalTapAllowed() -> Unit
                        !parked -> Toast.makeText(
                            activity,
                            "Shift into Park to change audio theme",
                            Toast.LENGTH_SHORT
                        ).show()
                        pack.installed -> Toast.makeText(
                            activity,
                            "${pack.name} is installed — choose it " +
                                "on the Sounds page",
                            Toast.LENGTH_LONG
                        ).show()
                        else -> showSheetConfirm(
                            title = "Download sound pack",
                            message = "Download ${pack.name} to " +
                                "the comma now?",
                            positiveLabel = "Download",
                            onPositive = {
                                act(
                                    "Downloading ${pack.name}…",
                                    "Download started: ${pack.name}"
                                ) {
                                    repo.downloadSoundPack(pack.id, null)
                                }
                            }
                        )
                    }
                }
            )
        }
        body.addView(card)
        body.addView(createTonalButton("Refresh", pal) {
            if (!busy && modalTapAllowed()) {
                busy = true
                reopen()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, 0) }
        })
        showDialogSafely(dialog)
        if (jobRunning && dialog.isShowing) {
            // Keep the progress line current in place (no dialog
            // churn/flicker); reopen once when the job ends.
            // Re-arms on transient read failure; dies with sheet.
            val handler = Handler(Looper.getMainLooper())
            dialog.setOnDismissListener {
                handler.removeCallbacksAndMessages(null)
            }
            lateinit var tick: Runnable
            tick = Runnable {
                if (!dialog.isShowing || activity.isFinishing ||
                    activity.isDestroyed
                ) {
                    return@Runnable
                }
                if (busy) {
                    handler.postDelayed(tick, 2000L)
                    return@Runnable
                }
                Thread {
                    val fresh = repo.getSoundPacksSnapshot()
                    activity.runOnUiThread {
                        if (!dialog.isShowing ||
                            activity.isFinishing ||
                            activity.isDestroyed
                        ) {
                            return@runOnUiThread
                        }
                        when {
                            fresh == null ->
                                handler.postDelayed(tick, 2000L)
                            fresh.job?.running == true -> {
                                jobValueView?.text =
                                    SoundPacks.jobLine(fresh)
                                handler.postDelayed(tick, 2000L)
                            }
                            else -> {
                                if (!busy) {
                                    busy = true
                                    reopen(fresh)
                                }
                            }
                        }
                    }
                }.start()
            }
            handler.postDelayed(tick, 2000L)
        }
    }

    /**
     * Addendum 126: while an install is pending, the software dialog is
     * local-only — the quiet rule (connectivity checks only) forbids
     * the status fetch, and the user must be able to cancel even with
     * the comma unreachable.
     */
    fun showPendingSoftwareUpdateDialog(client: CommaClient?) {
        val (dialog, body, pal) = createM3Dialog("Comma software", "Update install pending")
        val card = createGroupCard(pal)
        card.addView(
            createKeyValueRow(
                "Install",
                "Pending — will install when the comma is available",
                pal
            )
        )
        body.addView(card)
        val cancelBtn = createTonalButton("Cancel pending update", pal) {
            SoftwareUpdateIntentStore.clear(activity)
            NavStateManager.softwareUpdatePending = false
            dialog.dismiss()
            Toast.makeText(activity, "Pending update cancelled", Toast.LENGTH_SHORT).show()
            showSoftwareUpdateDialog(client)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, 0) }
        }
        body.addView(cancelBtn)
        showDialogSafely(dialog)
    }

    fun showSoftwareUpdateDialog(client: CommaClient?) {
        // Addendum 126: a pending install short-circuits to the
        // local-only dialog — no comma requests while updating.
        if (SoftwareUpdateIntentStore.load(activity) != null) {
            showPendingSoftwareUpdateDialog(client)
            return
        }
        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        if (endpoint.isNullOrBlank() && !NavStateManager.isBleConnected) {
            Toast.makeText(activity, "Connect to Comma first", Toast.LENGTH_SHORT).show()
            return
        }
        val baseUrl = SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1")
        val updater = CommaSoftwareUpdate(SgGalaxyClient(baseUrl))

        Toast.makeText(activity, "Checking comma software...", Toast.LENGTH_SHORT).show()
        Thread {
            val status = updater.fetchStatus()
            activity.runOnUiThread {
                if (status == null) {
                    Toast.makeText(activity, "Could not read comma software status (SecretGoodStarPilot only)", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val subtitle = when {
                    status.updateReady -> "Update ready to install"
                    status.updateAvailable -> "Update available"
                    else -> "Up to date"
                }
                val (dialog, body, pal) = createM3Dialog("Comma software", subtitle)

                val card = createGroupCard(pal)
                val rows = mutableListOf(
                    "Installed" to "${status.installedDisplayVersion} (${status.installedVersion})",
                    "Branch" to status.branch.ifEmpty { "—" },
                    "Commit" to status.commitShort.ifEmpty { "—" },
                    "Update" to when {
                        status.updateReady -> "Ready to install"
                        status.updateAvailable -> "Available — not downloaded yet"
                        else -> "Up to date"
                    },
                    "Last checked" to status.lastCheckedAt.ifEmpty { "—" }
                )
                if (status.progressText.isNotEmpty()) {
                    rows.add("Progress" to status.progressText)
                }
                rows.forEachIndexed { idx, (label, value) ->
                    if (idx > 0) card.addView(createDivider(pal))
                    card.addView(createKeyValueRow(label, value, pal))
                }
                body.addView(card)

                val autoCard = createGroupCard(pal)
                autoCard.addView(
                    createSettingsRow(
                        iconKind = SettingsIconView.Kind.CLOUD,
                        title = "Download updates automatically",
                        subtitle = "The comma stages new Dom builds while parked",
                        badgeText = when (status.autoDownloads) {
                            true -> "On"
                            false -> "Off"
                            null -> "Unknown"
                        },
                        badgeActive = status.autoDownloads == true,
                        pal = pal
                    ) {
                        val current = status.autoDownloads
                        if (current == null) {
                            Toast.makeText(
                                activity,
                                "This comma build doesn't report the auto-download state — set it in the Galaxy portal for now.",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            val target = !current
                            showSheetConfirm(
                                title = "Download updates automatically",
                                message = if (target) {
                                    "The comma will download new Dom builds as they appear and mark them ready to install."
                                } else {
                                    "The comma will only download updates when you check manually."
                                },
                                positiveLabel = if (target) "Turn on" else "Turn off",
                                onPositive = {
                                    dialog.dismiss()
                                    Thread {
                                        val (code, resp) = updater.postPreferences(target)
                                        activity.runOnUiThread {
                                            if (code in 200..299) {
                                                val reported = resp?.let { CommaSoftwareUpdate.parseStatus(it).autoDownloads }
                                                val nowOn = reported ?: target
                                                Toast.makeText(
                                                    activity,
                                                    if (nowOn) "Automatic downloads on" else "Automatic downloads off",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                                showSoftwareUpdateDialog(client)
                                            } else {
                                                Toast.makeText(activity, CommaSoftwareUpdate.errorText(code, resp), Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }.start()
                                }
                            )
                        }
                    }
                )
                body.addView(autoCard)

                // Branch the updater targets; falls back to the installed branch.
                val actionBranch = status.targetBranch.ifEmpty { status.branch }
                val fullWidth = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(10), 0, 0) }

                val checkBtn = createTonalButton("Check for updates", pal) {
                    dialog.dismiss()
                    Thread {
                        val (code, resp) = updater.postAction("check", null)
                        activity.runOnUiThread {
                            if (code in 200..299 && resp != null) {
                                val fresh = CommaSoftwareUpdate.parseStatus(resp)
                                Toast.makeText(
                                    activity,
                                    if (fresh.updateAvailable || fresh.updateReady) "Update available" else "Comma is up to date",
                                    Toast.LENGTH_SHORT
                                ).show()
                                showSoftwareUpdateDialog(client)
                            } else {
                                Toast.makeText(activity, CommaSoftwareUpdate.errorText(code, resp), Toast.LENGTH_LONG).show()
                            }
                        }
                    }.start()
                }.apply { layoutParams = fullWidth }
                body.addView(checkBtn)

                // Galaxy-parity day 6 (gap #10): the versions list,
                // download-a-specific-version and rollback live in
                // their own dialog — the portal's Software & Updates
                // versions section, in app form.
                val versionsBtn = createTonalButton("Versions & rollback", pal) {
                    dialog.dismiss()
                    showSoftwareVersionsDialog(client, status)
                }.apply { layoutParams = fullWidth }
                body.addView(versionsBtn)

                if (status.updateAvailable && !status.updateReady) {
                    val downloadBtn = createTonalButton("Download update", pal) {
                        showSheetConfirm(
                            title = "Download update",
                            message = "Download the update for branch $actionBranch now?",
                            positiveLabel = "Download",
                            onPositive = {
                                dialog.dismiss()
                                Thread {
                                    val (code, resp) = updater.postAction("download", actionBranch.ifEmpty { null })
                                    activity.runOnUiThread {
                                        if (code in 200..299) {
                                            Toast.makeText(activity, "Download started — reopen to check progress", Toast.LENGTH_SHORT).show()
                                            showSoftwareUpdateDialog(client)
                                        } else {
                                            Toast.makeText(activity, CommaSoftwareUpdate.errorText(code, resp), Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }.start()
                            }
                        )
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, dp(10), 0, 0) }
                    }
                    body.addView(downloadBtn)
                }

                if (status.updateReady) {
                    val installBtn = createTonalButton("Install update", pal) {
                        showSheetConfirm(
                            title = "Install update",
                            message = "Install the downloaded update now? The comma will reboot and driving assistance will be unavailable until it restarts. The car must be parked.",
                            positiveLabel = "Install",
                            onPositive = {
                                // Addendum 126: record the intent FIRST, so
                                // the install keeps retrying (and survives
                                // an app restart) until the comma finishes
                                // it — the slow poll drives the retries.
                                val newPending = SoftwareUpdatePending(
                                    baseCommit = status.commitShort,
                                    branch = actionBranch,
                                    requestedAtMs = System.currentTimeMillis(),
                                    lastAttemptMs = 0L
                                )
                                SoftwareUpdateIntentStore.save(activity, newPending)
                                NavStateManager.softwareUpdatePending = true
                                dialog.dismiss()
                                Thread {
                                    val parked = SettingsRepository(SgGalaxyClient(baseUrl)).isVehicleParked(null)
                                    if (!parked) {
                                        activity.runOnUiThread {
                                            Toast.makeText(activity, "Update saved — will install once parked, when the comma is reachable", Toast.LENGTH_LONG).show()
                                        }
                                    } else {
                                        val (code, resp) = updater.postAction("install", actionBranch.ifEmpty { null })
                                        val attemptAt = System.currentTimeMillis()
                                        // Addendum 134: no answer back
                                        // (transport failure / ambiguous)
                                        // means the install may already
                                        // be running — the comma reboots
                                        // before the response survives.
                                        // Record the attempt unconfirmed
                                        // so the engine completes it from
                                        // the reboot cycle instead of
                                        // re-installing forever.
                                        val unconfirmed =
                                            code == -1 || code == SgGalaxyClient.CODE_AMBIGUOUS
                                        // Addendum 160: a refusal whose
                                        // reason says the updater is busy
                                        // / a request is pending means
                                        // the install is already running
                                        // server-side — record it so the
                                        // engine waits on status instead
                                        // of re-POSTing into refusals.
                                        val reason = resp?.optString("error", "")
                                            ?.ifEmpty { null }
                                        val busyRefusal =
                                            SoftwareUpdatePlan.classifyAttempt(code, reason) ==
                                                SoftwareUpdatePlan.AttemptOutcome.BUSY_REFUSAL
                                        // Addendum 184: a no-answer POST
                                        // is not the last word — the
                                        // comma answers status reads
                                        // even while its updater copies
                                        // files, so one status read
                                        // settles what the POST could
                                        // not (field case 2026-12-08:
                                        // the app said "no answer back
                                        // (may already be rebooting)"
                                        // while the comma sat visibly
                                        // mid-finalize). reconcile()
                                        // maps the facts to running /
                                        // landed / not started / nothing
                                        // left; the saved record and
                                        // the message both come from
                                        // them. Only when the status
                                        // read ALSO fails is the outcome
                                        // genuinely unknown.
                                        val confirm = if (unconfirmed) {
                                            val fresh = try {
                                                updater.fetchStatus()
                                            } catch (e: Exception) {
                                                null
                                            }
                                            fresh?.let { st ->
                                                SoftwareUpdatePlan.reconcile(
                                                    newPending,
                                                    SoftwareUpdatePlan.StatusFacts(
                                                        installedCommit = st.commitShort,
                                                        updaterIdle = SoftwareUpdatePlan.isIdleUpdaterState(st.updaterState),
                                                        requestPending = st.requestPending,
                                                        finalizedReady = st.updateReady
                                                    )
                                                )
                                            }
                                        } else {
                                            null
                                        }
                                        when {
                                            code in 200..299 -> {
                                                // Review fix (Addendum 184):
                                                // merge with whatever the
                                                // engine wrote while this
                                                // thread was on the network
                                                // (and skip the save if the
                                                // intent was cleared or
                                                // replaced meanwhile).
                                                SoftwareUpdatePlan.mergeEngineState(
                                                    newPending.copy(
                                                        lastAttemptMs = attemptAt,
                                                        acceptedAtMs = attemptAt
                                                    ),
                                                    SoftwareUpdateIntentStore.load(activity)
                                                )?.let { merged ->
                                                    SoftwareUpdateIntentStore.save(activity, merged)
                                                }
                                                activity.runOnUiThread {
                                                    Toast.makeText(activity, "Install started — the comma will reboot", Toast.LENGTH_LONG).show()
                                                }
                                            }
                                            confirm == SoftwareUpdatePlan.Reconcile.WAIT -> {
                                                // The comma's own status
                                                // says the install is
                                                // already running.
                                                SoftwareUpdatePlan.mergeEngineState(
                                                    newPending.copy(
                                                        lastAttemptMs = attemptAt,
                                                        serverBusy = true
                                                    ),
                                                    SoftwareUpdateIntentStore.load(activity)
                                                )?.let { merged ->
                                                    SoftwareUpdateIntentStore.save(activity, merged)
                                                }
                                                activity.runOnUiThread {
                                                    Toast.makeText(activity, "Install started — the comma is updating", Toast.LENGTH_LONG).show()
                                                }
                                            }
                                            confirm == SoftwareUpdatePlan.Reconcile.COMPLETE_COMMIT_CHANGED -> {
                                                SoftwareUpdateIntentStore.clear(activity)
                                                NavStateManager.softwareUpdatePending = false
                                                NavStateManager.softwareUpdateCompletionNote = "Comma software updated"
                                                activity.runOnUiThread {
                                                    Toast.makeText(activity, "Comma software updated", Toast.LENGTH_LONG).show()
                                                }
                                            }
                                            confirm == SoftwareUpdatePlan.Reconcile.COMPLETE_NOTHING_LEFT -> {
                                                SoftwareUpdateIntentStore.clear(activity)
                                                NavStateManager.softwareUpdatePending = false
                                                NavStateManager.softwareUpdateCompletionNote = "Update state cleared — reopen Comma software to check"
                                                activity.runOnUiThread {
                                                    Toast.makeText(activity, "Update state cleared — reopen Comma software to check", Toast.LENGTH_LONG).show()
                                                }
                                            }
                                            else -> {
                                                // Review fix (Addendum 184):
                                                // a PROCEED confirm PROVED
                                                // the install never
                                                // started, so the record
                                                // is a plain failed
                                                // attempt (cadence retry),
                                                // not an unconfirmed one;
                                                // a truly unknown outcome
                                                // anchors its streak at
                                                // this attempt instead of
                                                // leaving the anchor at 0
                                                // for a later retry to
                                                // slide forward.
                                                val provenNotStarted =
                                                    confirm == SoftwareUpdatePlan.Reconcile.PROCEED
                                                SoftwareUpdatePlan.mergeEngineState(
                                                    newPending.copy(
                                                        lastAttemptMs = attemptAt,
                                                        attemptUnconfirmed = unconfirmed && !provenNotStarted,
                                                        unconfirmedSinceMs = if (unconfirmed && !provenNotStarted) {
                                                            attemptAt
                                                        } else {
                                                            0L
                                                        },
                                                        serverBusy = busyRefusal
                                                    ),
                                                    SoftwareUpdateIntentStore.load(activity)
                                                )?.let { merged ->
                                                    SoftwareUpdateIntentStore.save(activity, merged)
                                                }
                                                activity.runOnUiThread {
                                                    if (unconfirmed) {
                                                        Toast.makeText(
                                                            activity,
                                                            if (confirm == SoftwareUpdatePlan.Reconcile.PROCEED) {
                                                                "Install sent — the comma hasn't started it yet; the app will keep trying"
                                                            } else {
                                                                "Install sent — no answer back yet; the app will keep checking"
                                                            },
                                                            Toast.LENGTH_LONG
                                                        ).show()
                                                    } else {
                                                        Toast.makeText(activity, CommaSoftwareUpdate.errorText(code, resp) + " — update saved, will keep trying", Toast.LENGTH_LONG).show()
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }.start()
                            }
                        )
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, dp(10), 0, 0) }
                    }
                    body.addView(installBtn)
                }

                val rebootBtn = createTonalButton("Reboot comma", pal) {
                    showSheetConfirm(
                        title = "Reboot comma",
                        message = "Reboot the comma now? It must be parked.",
                        positiveLabel = "Reboot",
                        onPositive = {
                            dialog.dismiss()
                            Thread {
                                val parked = SettingsRepository(SgGalaxyClient(baseUrl)).isVehicleParked(null)
                                if (!parked) {
                                    activity.runOnUiThread {
                                        Toast.makeText(activity, "Shift into Park to reboot the comma", Toast.LENGTH_LONG).show()
                                    }
                                } else {
                                    val (code, resp) = updater.postAction("reboot", null)
                                    activity.runOnUiThread {
                                        if (code in 200..299) {
                                            Toast.makeText(activity, "Comma rebooting", Toast.LENGTH_SHORT).show()
                                        } else {
                                            Toast.makeText(activity, CommaSoftwareUpdate.errorText(code, resp), Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                            }.start()
                        }
                    )
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, dp(10), 0, 0) }
                }
                body.addView(rebootBtn)

                showDialogSafely(dialog)
            }
        }.start()
    }

    /**
     * Software versions & rollback (Galaxy-parity day 6, gap #10):
     * the portal's Software & Updates versions list — installed,
     * previous and recent builds on the installed branch, from
     * GET /api/software/status with history. Tapping a recent
     * version downloads exactly that build (POST download-version);
     * tapping the previous version offers the rollback (POST
     * rollback). A downloaded version installs from the Comma
     * Software dialog — it is the finalized update by then.
     * Branch switching stays a portal job: this list is for the
     * installed branch only.
     */
    fun showSoftwareVersionsDialog(client: CommaClient?, status: SoftwareUpdateStatus) {
        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        if (endpoint.isNullOrBlank() && !NavStateManager.isBleConnected) {
            Toast.makeText(activity, "Connect to Comma first", Toast.LENGTH_SHORT).show()
            return
        }
        val baseUrl = SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1")
        val updater = CommaSoftwareUpdate(SgGalaxyClient(baseUrl))
        val (dialog, body, pal) = createM3Dialog(
            "Software versions",
            "Versions on ${status.branch.ifEmpty { "the installed branch" }} — tap one to download it"
        )

        val statusTv = TextView(activity).apply {
            text = "Loading versions…"
            dpText(13f)
            setTextColor(pal.textSecondary)
        }
        body.addView(statusTv)
        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listBox)

        // The status the list was last rendered from; the refresh
        // button and the row actions post against it.
        var current = status

        fun sectionLabel(text: String): TextView = TextView(activity).apply {
            this.text = text
            dpText(13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(pal.accentBlue)
            setPadding(0, dp(14), 0, dp(2))
        }

        fun versionRow(entry: SoftwareVersions.VersionEntry, onClick: () -> Unit): LinearLayout =
            createSettingsRow(
                iconKind = when (entry.badge) {
                    SoftwareVersions.Badge.INSTALLED -> SettingsIconView.Kind.UPDATE
                    SoftwareVersions.Badge.PREVIOUS -> SettingsIconView.Kind.UPDATE
                    else -> SettingsIconView.Kind.DOWNLOAD
                },
                title = SoftwareVersions.displayLine(entry.row),
                subtitle = SoftwareVersions.detailLine(entry.row),
                badgeText = when (entry.badge) {
                    SoftwareVersions.Badge.INSTALLED -> "Installed"
                    SoftwareVersions.Badge.DOWNLOADED -> "Downloaded"
                    SoftwareVersions.Badge.PREVIOUS -> "Previous"
                    SoftwareVersions.Badge.NONE -> null
                },
                badgeActive = entry.badge == SoftwareVersions.Badge.INSTALLED ||
                    entry.badge == SoftwareVersions.Badge.DOWNLOADED,
                pal = pal
            ) { onClick() }

        fun askDownload(fresh: SoftwareUpdateStatus, entry: SoftwareVersions.VersionEntry) {
            val history = fresh.history ?: return
            if (fresh.installedCommit.isEmpty()) {
                Toast.makeText(
                    activity,
                    "Can't download — the installed version didn't report its commit",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            if (!SoftwareVersions.isSelectable(entry.row, history, fresh.branch, fresh.branch)) {
                Toast.makeText(
                    activity,
                    "This version isn't available to download — refresh versions and try again",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            showSheetConfirm(
                title = "Download ${SoftwareVersions.displayLine(entry.row)}?",
                message = "Download ${SoftwareVersions.displayLine(entry.row)} " +
                    "(${SoftwareVersions.shortHash(entry.row.hash)}) for branch " +
                    "${fresh.branch}? It will be staged for install.",
                positiveLabel = "Download",
                onPositive = {
                    dialog.dismiss()
                    Thread {
                        val (code, resp) = updater.postDownloadVersion(
                            fresh.branch, fresh.installedCommit, entry.row.hash
                        )
                        activity.runOnUiThread {
                            if (code in 200..299) {
                                Toast.makeText(
                                    activity,
                                    "Download started — reopen to check progress",
                                    Toast.LENGTH_SHORT
                                ).show()
                                showSoftwareUpdateDialog(client)
                            } else {
                                Toast.makeText(
                                    activity,
                                    CommaSoftwareUpdate.errorText(code, resp),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }.start()
                }
            )
        }

        fun askRollback(fresh: SoftwareUpdateStatus, entry: SoftwareVersions.VersionEntry) {
            if (!fresh.canRollback) {
                Toast.makeText(
                    activity,
                    "Rollback isn't available — no previous version is saved on the comma",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            if (fresh.branch.isEmpty()) {
                Toast.makeText(activity, "Couldn't determine the installed branch", Toast.LENGTH_LONG).show()
                return
            }
            showSheetConfirm(
                title = "Previous version",
                message = "Restore the previous installed version " +
                    "(${SoftwareVersions.displayLine(entry.row)}, " +
                    "${SoftwareVersions.shortHash(entry.row.hash)}) and restart? " +
                    "Automatic downloads will be turned off.",
                positiveLabel = "Restore previous version",
                danger = true,
                onPositive = {
                    dialog.dismiss()
                    Thread {
                        val parked = SettingsRepository(SgGalaxyClient(baseUrl)).isVehicleParked(null)
                        if (!parked) {
                            activity.runOnUiThread {
                                Toast.makeText(activity, "Shift into Park to roll back the comma", Toast.LENGTH_LONG).show()
                            }
                        } else {
                            val (code, resp) = updater.postRollback(fresh.branch)
                            activity.runOnUiThread {
                                if (code in 200..299) {
                                    Toast.makeText(activity, "Rollback started — the comma will reboot", Toast.LENGTH_LONG).show()
                                    showSoftwareUpdateDialog(client)
                                } else {
                                    Toast.makeText(activity, CommaSoftwareUpdate.errorText(code, resp), Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }.start()
                }
            )
        }

        fun render(fresh: SoftwareUpdateStatus) {
            current = fresh
            statusTv.text = "Installed ${fresh.installedDisplayVersion} (${fresh.installedVersion})"
            listBox.removeAllViews()
            val history = fresh.history
            if (history == null) {
                listBox.addView(TextView(activity).apply {
                    text = "Version history isn't reported by this comma build — " +
                        "tap Refresh versions to ask the comma for its list."
                    dpText(14f)
                    setTextColor(pal.textSecondary)
                    setPadding(0, dp(8), 0, 0)
                })
                return
            }
            val entries = SoftwareVersions.mergedEntries(
                history, fresh.installedCommit, fresh.branch,
                // Portal rule: the downloaded row only counts when the
                // finalized update is for this branch.
                downloadedReady = fresh.updateReady &&
                    fresh.targetBranch == fresh.branch &&
                    (fresh.selectedTarget.isEmpty() || fresh.selectedTarget == fresh.branch)
            )
            val installedEntry = entries.firstOrNull { it.badge == SoftwareVersions.Badge.INSTALLED }
            val previousEntry = entries.firstOrNull { it.badge == SoftwareVersions.Badge.PREVIOUS }
            val recentEntries = entries.filter {
                it.badge == SoftwareVersions.Badge.NONE ||
                    it.badge == SoftwareVersions.Badge.DOWNLOADED
            }
            installedEntry?.let { entry ->
                listBox.addView(sectionLabel("Installed"))
                val card = createGroupCard(pal)
                card.addView(versionRow(entry) {
                    Toast.makeText(activity, "Already installed", Toast.LENGTH_SHORT).show()
                })
                listBox.addView(card)
            }
            previousEntry?.let { entry ->
                listBox.addView(sectionLabel("Previous version"))
                val card = createGroupCard(pal)
                card.addView(versionRow(entry) { askRollback(fresh, entry) })
                listBox.addView(card)
            }
            listBox.addView(sectionLabel("Recent versions"))
            if (recentEntries.isEmpty()) {
                listBox.addView(TextView(activity).apply {
                    text = "No versions saved."
                    dpText(14f)
                    setTextColor(pal.textSecondary)
                    setPadding(0, dp(4), 0, 0)
                })
            } else {
                val card = createGroupCard(pal)
                recentEntries.forEachIndexed { idx, entry ->
                    if (idx > 0) card.addView(createDivider(pal))
                    card.addView(versionRow(entry) {
                        when (entry.badge) {
                            SoftwareVersions.Badge.DOWNLOADED -> {
                                dialog.dismiss()
                                showSoftwareUpdateDialog(client)
                            }
                            else -> askDownload(fresh, entry)
                        }
                    })
                }
                listBox.addView(card)
            }
        }

        fun load() {
            Thread {
                val fresh = updater.fetchStatus(withHistory = true)
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (fresh == null) {
                        statusTv.text = "Couldn't read comma software status"
                        listBox.removeAllViews()
                    } else {
                        render(fresh)
                    }
                }
            }.start()
        }

        val refreshBtn = createTonalButton("Refresh versions", pal) {
            Thread {
                val (code, resp) = updater.postVersions(current.branch)
                activity.runOnUiThread {
                    if (code in 200..299) {
                        statusTv.text = "Loading versions…"
                        listBox.removeAllViews()
                        load()
                    } else {
                        Toast.makeText(activity, CommaSoftwareUpdate.errorText(code, resp), Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, 0) }
        }
        body.addView(refreshBtn)

        showDialogSafely(dialog)
        load()
    }

    fun showSlcOffsetDialog(client: CommaClient?) {
        val endpoint = client?.commaIp ?: NavStateManager.commaIp
        val baseUrl = SgGalaxyClient.baseUrlFor(endpoint ?: "127.0.0.1")
        val repo = SettingsRepository(SgGalaxyClient(baseUrl))
        val currentOffsets = NavStateManager.sgOffsetsMph
        if (currentOffsets == null) {
            Toast.makeText(activity, "Fetching speed limit assist from device...", Toast.LENGTH_SHORT).show()
            Thread {
                val fetched = SgGalaxyClient(baseUrl).fetchSlcOffsets()
                activity.runOnUiThread {
                    if (fetched != null) {
                        NavStateManager.sgOffsetsMph = fetched
                        showSlcOffsetDialog(client)
                    } else {
                        Toast.makeText(activity, "Offsets unavailable. Connect to car to view.", Toast.LENGTH_SHORT).show()
                    }
                }
            }.start()
            return
        }
        // Display state only, from memory: isVehicleParked() would
        // fetch /api/device/state synchronously on the UI thread
        // when deviceState is null. Mutations re-check fresh state
        // on their worker thread (null below).
        val isParked = NavStateManager.deviceState?.lowercase()?.trim() == "parked"

        val (dialog, body, pal) = createM3Dialog(
            "Speed limit assist",
            if (isParked) "Tap a speed band to adjust offset" else "Shift into Park to modify"
        )

        // The comma's own band labels (Galaxy's slc page, current
        // Dom): inclusive whole-number ranges. No road-type subtitles
        // — the device has none; every row is a speed limit offset.
        val bands = listOf(
            "0–25 mph", "26–34 mph", "35–43 mph", "44–53 mph",
            "54–63 mph", "64–74 mph", "75–98 mph"
        )
        val card = createGroupCard(pal)
        bands.forEachIndexed { idx, range ->
            if (idx > 0) card.addView(createDivider(pal))
            val cur = currentOffsets.getOrElse(idx) { 0.0 }.roundToInt()
            val sign = if (cur >= 0) "+$cur mph" else "$cur mph"
            card.addView(
                createSettingsRow(
                    iconKind = SettingsIconView.Kind.SPEED,
                    title = range,
                    subtitle = "Speed limit offset",
                    badgeText = sign,
                    badgeActive = true,
                    pal = pal
                ) {
                    if (!isParked) {
                        Toast.makeText(activity, "Shift into Park to change offsets", Toast.LENGTH_SHORT).show()
                        return@createSettingsRow
                    }
                    dialog.dismiss()
                    showBandAdjustmentDialog(repo, currentOffsets, idx, range, isParked, client)
                }
            )
        }
        body.addView(card)
        // Addendum 139: the rest of Galaxy's Speed Limit Controller
        // page (the controller toggle, sign display, confirmation
        // policy, source pickers, reset) loads under the band card.
        attachSlcAssistExtras(client, baseUrl, body, pal, dialog)
        showDialogSafely(dialog)
    }

    /** The comma's own error words for a settings call, as in the generic page dialog. */
    private fun slcErrorText(resp: JSONObject?, code: Int): String {
        val server = resp?.optString("error", "")?.ifEmpty { null }
        return when {
            code == 401 ->
                (server ?: "Sign in to Galaxy") +
                    " — settings need a local or Bluetooth connection"
            server != null -> server
            code == -1 || code == 0 ->
                "The comma didn't answer — check the connection"
            else -> "Comma answered HTTP $code"
        }
    }

    /**
     * Addendum 139: fetch the comma's slc page in one Galaxy session
     * and append its non-offset settings as a second card in the
     * Speed limit assist sheet. Writes run the preview -> confirm
     * flow in that same session (a preview intent is bound to the
     * session that created it); success and failure both land back
     * on a freshly opened sheet, and failures surface the comma's
     * own error first.
     */
    private fun attachSlcAssistExtras(
        client: CommaClient?,
        baseUrl: String,
        body: LinearLayout,
        pal: M3Palette,
        dialog: Dialog
    ) {
        val sgClient = SgGalaxyClient(baseUrl)
        Thread {
            val (code, resp) = sgClient.fetchSettingsPage("slc")
            val page = GalaxySettings.parsePage(resp)
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                if (code != 200 || page == null) {
                    body.addView(TextView(activity).apply {
                        text = "The comma's other speed-limit settings " +
                            "couldn't load (${slcErrorText(resp, code)})."
                        dpText(13f)
                        setTextColor(pal.textSecondary)
                        setPadding(dp(4), dp(10), dp(4), 0)
                    })
                    return@runOnUiThread
                }
                val extras = GalaxySettings.slcAssistExtras(page)
                if (extras.isEmpty()) return@runOnUiThread
                val card = createGroupCard(pal)
                extras.forEachIndexed { pos, (index, rawRow) ->
                    if (pos > 0) card.addView(createDivider(pal))
                    card.addView(
                        slcExtraRow(
                            client, sgClient, page, index,
                            GalaxySettings.presented(rawRow), pal, dialog
                        )
                    )
                }
                body.addView(card)
            }
        }.start()
    }

    /** One non-offset slc row in the assist sheet, by control type. */
    private fun slcExtraRow(
        client: CommaClient?,
        sgClient: SgGalaxyClient,
        page: GalaxySettings.Page,
        index: Int,
        row: GalaxySettings.Row,
        pal: M3Palette,
        dialog: Dialog
    ): View {
        if (!row.available) {
            return createSettingsRow(
                iconKind = SettingsIconView.Kind.SPEED,
                title = row.label,
                subtitle = row.reason,
                badgeText = GalaxySettings.valueWithUnit(row).ifEmpty { null },
                badgeActive = false,
                pal = pal
            ) {
                if (row.reason.isNotEmpty()) {
                    Toast.makeText(activity, row.reason, Toast.LENGTH_LONG).show()
                }
            }.apply { alpha = 0.55f }
        }
        return when (GalaxySettings.control(row)) {
            GalaxySettings.Control.SWITCH -> createSwitchRow(
                iconKind = SettingsIconView.Kind.SPEED,
                title = row.label,
                subtitle = row.reason,
                initialChecked = row.value == "On",
                pal = pal,
                subtitleMaxLines = 2
            ) { checked ->
                commitSlcExtraValue(
                    client, sgClient, page, index,
                    if (checked) "On" else "Off", dialog
                )
            }
            GalaxySettings.Control.SELECT -> createSettingsRow(
                iconKind = SettingsIconView.Kind.SPEED,
                title = row.label,
                subtitle = row.reason,
                badgeText = row.value.ifEmpty { null },
                badgeActive = true,
                pal = pal
            ) {
                showSheetListPicker(row.label, row.choices, row.value) { picked ->
                    commitSlcExtraValue(client, sgClient, page, index, picked, dialog)
                }
            }
            GalaxySettings.Control.ACTION -> createSettingsRow(
                iconKind = SettingsIconView.Kind.SPEED,
                title = row.label,
                subtitle = row.reason,
                badgeText = GalaxySettings.actionLabel(row),
                badgeActive = false,
                pal = pal
            ) {
                reviewSlcExtraAction(client, sgClient, page, index, row, dialog)
            }
            else -> createSettingsRow(
                iconKind = SettingsIconView.Kind.SPEED,
                title = row.label,
                subtitle = row.reason,
                badgeText = GalaxySettings.valueWithUnit(row).ifEmpty { null },
                badgeActive = false,
                pal = pal
            ) {}
        }
    }

    /** Preview -> confirm for one assist-sheet value edit. */
    private fun commitSlcExtraValue(
        client: CommaClient?,
        sgClient: SgGalaxyClient,
        page: GalaxySettings.Page,
        index: Int,
        value: Any,
        dialog: Dialog
    ) {
        Thread {
            val (code, resp) = sgClient.postSettingsPreview(
                GalaxySettings.previewValueBody(page.view, index, value)
            )
            val intent = resp?.optString("intent", "")?.ifEmpty { null }
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                if (code == 200 && intent != null) {
                    confirmSlcExtraIntent(client, sgClient, intent, dialog)
                } else {
                    Toast.makeText(
                        activity, slcErrorText(resp, code), Toast.LENGTH_LONG
                    ).show()
                    dialog.dismiss()
                    showSlcOffsetDialog(client)
                }
            }
        }.start()
    }

    /** Direction preview for an assist-sheet action row, then the comma's own question. */
    private fun reviewSlcExtraAction(
        client: CommaClient?,
        sgClient: SgGalaxyClient,
        page: GalaxySettings.Page,
        index: Int,
        row: GalaxySettings.Row,
        dialog: Dialog
    ) {
        Thread {
            val (code, resp) = sgClient.postSettingsPreview(
                GalaxySettings.previewDirectionBody(
                    page.view, index, if (row.confirm) 0 else 1
                )
            )
            val intent = resp?.optString("intent", "")?.ifEmpty { null }
            val question = resp?.optString("question", "")
            activity.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                if (code == 200 && intent != null) {
                    showSheetConfirm(
                        title = row.label,
                        message = question?.ifEmpty { null } ?: "Apply this change?",
                        positiveLabel = "Confirm",
                        onPositive = {
                            confirmSlcExtraIntent(client, sgClient, intent, dialog)
                        }
                    )
                } else {
                    Toast.makeText(
                        activity, slcErrorText(resp, code), Toast.LENGTH_LONG
                    ).show()
                    dialog.dismiss()
                    showSlcOffsetDialog(client)
                }
            }
        }.start()
    }

    /** Confirm a previewed assist-sheet intent; land back on the fresh sheet either way. */
    private fun confirmSlcExtraIntent(
        client: CommaClient?,
        sgClient: SgGalaxyClient,
        intent: String,
        dialog: Dialog
    ) {
        Thread {
            val (code, resp) = sgClient.postSettingsConfirm(
                GalaxySettings.confirmBody(intent, "slc")
            )
            activity.runOnUiThread {
                if (code == 200 && resp?.optBoolean("saved", false) == true) {
                    Toast.makeText(
                        activity, "Saved on the comma", Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        activity, slcErrorText(resp, code), Toast.LENGTH_LONG
                    ).show()
                }
                if (dialog.isShowing) dialog.dismiss()
                showSlcOffsetDialog(client)
            }
        }.start()
    }

    private fun showBandAdjustmentDialog(
        repo: SettingsRepository,
        offsets: DoubleArray,
        bandIdx: Int,
        bandName: String,
        isParked: Boolean = true,
        client: CommaClient? = null
    ) {
        val (dialog, body, pal) = createM3Dialog("Adjust offset", bandName)
        val options = listOf(-5, -2, 0, 2, 3, 5, 7, 8, 10, 12, 15)
        val currentVal = offsets.getOrElse(bandIdx) { 0.0 }.roundToInt()
        val card = createGroupCard(pal)

        options.forEachIndexed { idx, opt ->
            if (idx > 0) card.addView(createDivider(pal))
            val label = if (opt >= 0) "+$opt mph" else "$opt mph"
            val isSel = opt == currentVal
            card.addView(
                createSettingsRow(
                    iconKind = SettingsIconView.Kind.SPEED,
                    title = label,
                    subtitle = if (opt == 0) "Match posted speed limit" else "Offset from posted limit",
                    badgeText = if (isSel) "Current" else null,
                    badgeActive = isSel,
                    pal = pal
                ) {
                    val updated = offsets.clone()
                    if (bandIdx in updated.indices) updated[bandIdx] = opt.toDouble()
                    dialog.dismiss()
                    Thread {
                        val res = repo.updateSlcOffsets(updated, null)
                        activity.runOnUiThread {
                            // No success toast (Param, 2026-11-20): after a
                            // change, land back on the offsets summary, which
                            // shows the table the comma now holds. Failures
                            // still surface as an error before returning.
                            res.onFailure { e ->
                                Toast.makeText(activity, "Failed: ${e.message}", Toast.LENGTH_LONG).show()
                            }
                            showSlcOffsetDialog(client)
                        }
                    }.start()
                }
            )
        }
        body.addView(card)
        showDialogSafely(dialog)
    }
}

/**
 * Clean Material 3 circular tonal icon view drawn with crisp Canvas vectors.
 */
class SettingsIconView(
    context: Context,
    private val kind: Kind,
    private val iconColor: Int,
    private val circleBgColor: Int
) : View(context) {

    enum class Kind {
        WIFI_LINK,
        BLUETOOTH,
        CLOUD,
        BATTERY,
        TUNE,
        SPARK,
        SPEED,
        NAVIGATION,
        MAP,
        STORAGE,
        HUB,
        KEY,
        ROUTES,
        PHONE,
        DOWNLOAD,
        CHART,
        PLAY,
        UPDATE,
        PULSE,
        VIDEO,
        CAMERA,
        WHEEL
    }

    private val density = context.resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = circleBgColor
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.9f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = iconColor
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = iconColor
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f
        canvas.drawCircle(cx, cy, r, bgPaint)

        val s = r * 0.46f
        when (kind) {
            Kind.WIFI_LINK -> {
                val arc1 = RectF(cx - s, cy - s * 0.6f, cx + s, cy + s * 1.4f)
                val arc2 = RectF(cx - s * 0.62f, cy - s * 0.15f, cx + s * 0.62f, cy + s * 1.1f)
                canvas.drawArc(arc1, 220f, 100f, false, strokePaint)
                canvas.drawArc(arc2, 220f, 100f, false, strokePaint)
                canvas.drawCircle(cx, cy + s * 0.65f, 1.8f * density, fillPaint)
            }
            Kind.BLUETOOTH -> {
                val path = Path().apply {
                    moveTo(cx - s * 0.45f, cy - s * 0.45f)
                    lineTo(cx + s * 0.45f, cy + s * 0.45f)
                    lineTo(cx, cy + s * 0.95f)
                    lineTo(cx, cy - s * 0.95f)
                    lineTo(cx + s * 0.45f, cy - s * 0.45f)
                    lineTo(cx - s * 0.45f, cy + s * 0.45f)
                }
                canvas.drawPath(path, strokePaint)
            }
            Kind.CLOUD -> {
                val rect = RectF(cx - s * 0.85f, cy - s * 0.35f, cx + s * 0.85f, cy + s * 0.55f)
                canvas.drawRoundRect(rect, s * 0.45f, s * 0.45f, strokePaint)
            }
            Kind.BATTERY -> {
                val body = RectF(cx - s * 0.6f, cy - s * 0.7f, cx + s * 0.6f, cy + s * 0.85f)
                canvas.drawRoundRect(body, 2f * density, 2f * density, strokePaint)
                canvas.drawLine(cx - s * 0.25f, cy - s * 0.92f, cx + s * 0.25f, cy - s * 0.92f, strokePaint)
            }
            Kind.TUNE -> {
                canvas.drawLine(cx - s * 0.8f, cy - s * 0.45f, cx + s * 0.8f, cy - s * 0.45f, strokePaint)
                canvas.drawCircle(cx - s * 0.25f, cy - s * 0.45f, s * 0.24f, fillPaint)
                canvas.drawLine(cx - s * 0.8f, cy + s * 0.45f, cx + s * 0.8f, cy + s * 0.45f, strokePaint)
                canvas.drawCircle(cx + s * 0.25f, cy + s * 0.45f, s * 0.24f, fillPaint)
            }
            Kind.SPARK -> {
                val path = Path().apply {
                    moveTo(cx, cy - s)
                    quadTo(cx, cy, cx + s, cy)
                    quadTo(cx, cy, cx, cy + s)
                    quadTo(cx, cy, cx - s, cy)
                    quadTo(cx, cy, cx, cy - s)
                    close()
                }
                canvas.drawPath(path, strokePaint)
            }
            Kind.SPEED -> {
                val arc = RectF(cx - s * 0.9f, cy - s * 0.75f, cx + s * 0.9f, cy + s * 1.05f)
                canvas.drawArc(arc, 165f, 210f, false, strokePaint)
                canvas.drawLine(cx, cy + s * 0.2f, cx + s * 0.48f, cy - s * 0.28f, strokePaint)
            }
            Kind.NAVIGATION -> {
                val path = Path().apply {
                    moveTo(cx, cy - s * 0.9f)
                    lineTo(cx + s * 0.7f, cy + s * 0.8f)
                    lineTo(cx, cy + s * 0.42f)
                    lineTo(cx - s * 0.7f, cy + s * 0.8f)
                    close()
                }
                canvas.drawPath(path, strokePaint)
            }
            Kind.MAP -> {
                val rect = RectF(cx - s * 0.8f, cy - s * 0.65f, cx + s * 0.8f, cy + s * 0.65f)
                canvas.drawRoundRect(rect, 2f * density, 2f * density, strokePaint)
                canvas.drawLine(cx - s * 0.25f, cy - s * 0.65f, cx - s * 0.25f, cy + s * 0.65f, strokePaint)
                canvas.drawLine(cx + s * 0.25f, cy - s * 0.65f, cx + s * 0.25f, cy + s * 0.65f, strokePaint)
            }
            Kind.STORAGE -> {
                val top = RectF(cx - s * 0.8f, cy - s * 0.7f, cx + s * 0.8f, cy - s * 0.1f)
                val bot = RectF(cx - s * 0.8f, cy + s * 0.1f, cx + s * 0.8f, cy + s * 0.7f)
                canvas.drawRoundRect(top, 2.5f * density, 2.5f * density, strokePaint)
                canvas.drawRoundRect(bot, 2.5f * density, 2.5f * density, strokePaint)
            }
            Kind.HUB -> {
                // Connection hub: a centre node linked to three endpoints.
                val nodes = listOf(
                    cx to cy - s * 0.8f,
                    cx - s * 0.75f to cy + s * 0.65f,
                    cx + s * 0.75f to cy + s * 0.65f
                )
                for ((nx, ny) in nodes) {
                    canvas.drawLine(cx, cy, nx, ny, strokePaint)
                }
                for ((nx, ny) in nodes) {
                    canvas.drawCircle(nx, ny, s * 0.2f, fillPaint)
                }
                canvas.drawCircle(cx, cy, s * 0.26f, fillPaint)
            }
            Kind.KEY -> {
                canvas.drawCircle(cx - s * 0.32f, cy - s * 0.1f, s * 0.45f, strokePaint)
                canvas.drawLine(cx + s * 0.02f, cy + s * 0.22f, cx + s * 0.82f, cy - s * 0.62f, strokePaint)
                canvas.drawLine(cx + s * 0.5f, cy - s * 0.3f, cx + s * 0.72f, cy - s * 0.08f, strokePaint)
                canvas.drawLine(cx + s * 0.82f, cy - s * 0.62f, cx + s * 0.98f, cy - s * 0.46f, strokePaint)
            }
            Kind.ROUTES -> {
                val path = Path().apply {
                    moveTo(cx - s * 0.62f, cy + s * 0.62f)
                    cubicTo(cx - s * 0.62f, cy - s * 0.5f, cx + s * 0.62f, cy + s * 0.5f, cx + s * 0.62f, cy - s * 0.62f)
                }
                canvas.drawPath(path, strokePaint)
                canvas.drawCircle(cx - s * 0.62f, cy + s * 0.62f, 2.2f * density, fillPaint)
                canvas.drawCircle(cx + s * 0.62f, cy - s * 0.62f, 2.2f * density, fillPaint)
            }
            Kind.PHONE -> {
                val body = RectF(cx - s * 0.5f, cy - s * 0.85f, cx + s * 0.5f, cy + s * 0.85f)
                canvas.drawRoundRect(body, 3f * density, 3f * density, strokePaint)
                canvas.drawLine(cx - s * 0.16f, cy + s * 0.58f, cx + s * 0.16f, cy + s * 0.58f, strokePaint)
            }
            Kind.DOWNLOAD -> {
                canvas.drawLine(cx, cy - s * 0.8f, cx, cy + s * 0.25f, strokePaint)
                canvas.drawLine(cx, cy + s * 0.25f, cx - s * 0.36f, cy - s * 0.12f, strokePaint)
                canvas.drawLine(cx, cy + s * 0.25f, cx + s * 0.36f, cy - s * 0.12f, strokePaint)
                canvas.drawLine(cx - s * 0.72f, cy + s * 0.45f, cx - s * 0.72f, cy + s * 0.78f, strokePaint)
                canvas.drawLine(cx - s * 0.72f, cy + s * 0.78f, cx + s * 0.72f, cy + s * 0.78f, strokePaint)
                canvas.drawLine(cx + s * 0.72f, cy + s * 0.45f, cx + s * 0.72f, cy + s * 0.78f, strokePaint)
            }
            Kind.CHART -> {
                canvas.drawLine(cx - s * 0.85f, cy + s * 0.8f, cx + s * 0.85f, cy + s * 0.8f, strokePaint)
                val barW = s * 0.3f
                canvas.drawRoundRect(
                    RectF(cx - s * 0.62f - barW / 2, cy + s * 0.15f, cx - s * 0.62f + barW / 2, cy + s * 0.8f),
                    1.5f * density, 1.5f * density, fillPaint
                )
                canvas.drawRoundRect(
                    RectF(cx - barW / 2, cy - s * 0.25f, cx + barW / 2, cy + s * 0.8f),
                    1.5f * density, 1.5f * density, fillPaint
                )
                canvas.drawRoundRect(
                    RectF(cx + s * 0.62f - barW / 2, cy - s * 0.65f, cx + s * 0.62f + barW / 2, cy + s * 0.8f),
                    1.5f * density, 1.5f * density, fillPaint
                )
            }
            Kind.PLAY -> {
                val path = Path().apply {
                    moveTo(cx - s * 0.42f, cy - s * 0.62f)
                    lineTo(cx + s * 0.68f, cy)
                    lineTo(cx - s * 0.42f, cy + s * 0.62f)
                    close()
                }
                canvas.drawPath(path, strokePaint)
            }
            Kind.UPDATE -> {
                val arc = RectF(cx - s * 0.68f, cy - s * 0.68f, cx + s * 0.68f, cy + s * 0.68f)
                canvas.drawArc(arc, -80f, 290f, false, strokePaint)
                val hx = cx + s * 0.68f * 0.1736f
                val hy = cy - s * 0.68f * 0.9848f
                val head = Path().apply {
                    moveTo(hx, hy - s * 0.3f)
                    lineTo(hx - s * 0.26f, hy + s * 0.14f)
                    lineTo(hx + s * 0.26f, hy + s * 0.14f)
                    close()
                }
                canvas.drawPath(head, fillPaint)
            }
            Kind.PULSE -> {
                val path = Path().apply {
                    moveTo(cx - s * 0.9f, cy)
                    lineTo(cx - s * 0.32f, cy)
                    lineTo(cx - s * 0.12f, cy - s * 0.58f)
                    lineTo(cx + s * 0.16f, cy + s * 0.58f)
                    lineTo(cx + s * 0.36f, cy)
                    lineTo(cx + s * 0.9f, cy)
                }
                canvas.drawPath(path, strokePaint)
            }
            Kind.VIDEO -> {
                val body = RectF(cx - s * 0.95f, cy - s * 0.5f, cx + s * 0.12f, cy + s * 0.5f)
                canvas.drawRoundRect(body, 3f * density, 3f * density, strokePaint)
                val wedge = Path().apply {
                    moveTo(cx + s * 0.12f, cy - s * 0.08f)
                    lineTo(cx + s * 0.92f, cy - s * 0.52f)
                    lineTo(cx + s * 0.92f, cy + s * 0.52f)
                    lineTo(cx + s * 0.12f, cy + s * 0.08f)
                    close()
                }
                canvas.drawPath(wedge, strokePaint)
            }
            Kind.CAMERA -> {
                val body = RectF(cx - s * 0.88f, cy - s * 0.42f, cx + s * 0.88f, cy + s * 0.62f)
                canvas.drawRoundRect(body, 3f * density, 3f * density, strokePaint)
                canvas.drawLine(cx - s * 0.28f, cy - s * 0.42f, cx - s * 0.28f, cy - s * 0.68f, strokePaint)
                canvas.drawLine(cx - s * 0.28f, cy - s * 0.68f, cx + s * 0.28f, cy - s * 0.68f, strokePaint)
                canvas.drawLine(cx + s * 0.28f, cy - s * 0.68f, cx + s * 0.28f, cy - s * 0.42f, strokePaint)
                canvas.drawCircle(cx, cy + s * 0.1f, s * 0.33f, strokePaint)
            }
            Kind.WHEEL -> {
                canvas.drawCircle(cx, cy, s * 0.88f, strokePaint)
                canvas.drawCircle(cx, cy, s * 0.24f, strokePaint)
                canvas.drawLine(cx, cy, cx - s * 0.72f, cy + s * 0.5f, strokePaint)
                canvas.drawLine(cx, cy, cx + s * 0.72f, cy + s * 0.5f, strokePaint)
                canvas.drawLine(cx - s * 0.2f, cy - s * 0.12f, cx - s * 0.82f, cy - s * 0.3f, strokePaint)
                canvas.drawLine(cx + s * 0.2f, cy - s * 0.12f, cx + s * 0.82f, cy - s * 0.3f, strokePaint)
            }
        }
    }
}
