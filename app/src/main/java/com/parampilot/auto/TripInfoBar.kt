package com.parampilot.auto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.maplibre.android.geometry.LatLng
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Official Google Maps style bottom navigation sheet.
 * Left side:
 *   - Primary line: Remaining duration in Google Maps Green (e.g. "5 min")
 *   - Secondary line: Distance • Arrival Time on a single line (e.g. "1.0 mi • 2:09 PM")
 * Right side:
 *   - Share ETA, Close (✕). Mute lives in the right control
 *     column above North (Paramesh 2026-12-14), not in the ETA bar.
 */
class TripInfoBar(
    private val ctx: Context,
    private val onCloseClick: () -> Unit,
    private val onShareClick: (() -> Unit)? = null
) {

    private val den = ctx.resources.displayMetrics.density
    private fun dp(v: Int) = (v * den).roundToInt()

    private lateinit var container: LinearLayout
    private lateinit var primaryTimeText: TextView
    private lateinit var secondaryMetaText: TextView
    private lateinit var closeBtn: CloseCircleButtonView
    private var shareBtn: TextView? = null
    private var isNight: Boolean = true
    private var appliedModern: Boolean? = null
    private var lastAnnouncedEtaMin: Int = Int.MIN_VALUE / 2

    private fun syncModernModeIfNeeded() {
        if (!::container.isInitialized) return
        val modern = HudTokens.modernEnabled()
        if (appliedModern != modern) {
            applyStyle(isNight, modern)
        }
    }

    private fun applyStyle(night: Boolean, modern: Boolean) {
        isNight = night
        appliedModern = modern
        if (!::container.isInitialized) return
        val bgCard = HudTokens.surfacePrimary(night, modern)
        val borderColor = HudTokens.borderPrimary(night, modern)
        container.background = HudOverlay.makeCardBg(
            ctx, bgCard, HudTokens.tripInfoRadiusDp(modern), borderColor, 1
        )
        container.elevation = (if (modern) 8f else 12f) * den
        if (modern) {
            container.setPadding(dp(16), dp(10), dp(12), dp(10))
        } else {
            container.setPadding(dp(20), dp(12), dp(14), dp(12))
        }

        val timeColor = if (modern || night) COLOR_GMAPS_TIME_DARK else COLOR_GMAPS_TIME_LIGHT
        val secondaryColor = HudTokens.textSecondary(night, modern)
        val tnum = HudTokens.fontFeatureTabular(modern)
        primaryTimeText.fontFeatureSettings = tnum
        primaryTimeText.setTextColor(timeColor)
        secondaryMetaText.fontFeatureSettings = tnum
        secondaryMetaText.setTextColor(secondaryColor)

        val btnSize = dp(HudTokens.tripInfoButtonSizeDp(modern))
        shareBtn?.let { btn ->
            btn.setTextColor(secondaryColor)
            val lp = btn.layoutParams as? LinearLayout.LayoutParams
            val leftM = dp(if (modern) 4 else 8)
            if (lp != null && (lp.width != btnSize || lp.height != btnSize || lp.leftMargin != leftM)) {
                lp.width = btnSize
                lp.height = btnSize
                lp.setMargins(leftM, 0, 0, 0)
                btn.layoutParams = lp
            }
        }
        val closeLp = closeBtn.layoutParams as? LinearLayout.LayoutParams
        val closeLeftM = dp(if (modern) 8 else 12)
        if (closeLp != null && (closeLp.width != btnSize || closeLp.height != btnSize || closeLp.leftMargin != closeLeftM)) {
            closeLp.width = btnSize
            closeLp.height = btnSize
            closeLp.setMargins(closeLeftM, 0, 0, 0)
            closeBtn.layoutParams = closeLp
        }
        closeBtn.applyTheme(night)
    }

    fun attachTo(dock: LinearLayout) {
        container = object : LinearLayout(ctx) {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) syncModernModeIfNeeded()
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }

        val infoCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        primaryTimeText = TextView(ctx).apply {
            text = "-- min"
            textSize = 22f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            includeFontPadding = false
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        infoCol.addView(primaryTimeText)

        secondaryMetaText = TextView(ctx).apply {
            text = "-- mi · --:--"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            setSingleLine(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        infoCol.addView(secondaryMetaText)
        container.addView(infoCol)

        // Share ETA (Google-Maps standard), left of the X.
        if (onShareClick != null) {
            shareBtn = TextView(ctx).apply {
                text = "↗"
                textSize = 20f
                gravity = Gravity.CENTER
                contentDescription = "Share ETA"
                layoutParams = LinearLayout.LayoutParams(0, 0)
                setOnClickListener { onShareClick.invoke() }
            }
            container.addView(shareBtn)
        }
        closeBtn = CloseCircleButtonView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, 0)
            setOnClickListener { onCloseClick() }
        }
        container.addView(closeBtn)

        applyStyle(isNight, HudTokens.modernEnabled())
        dock.addView(container)
    }

    fun applyTheme(night: Boolean) {
        applyStyle(night, HudTokens.modernEnabled())
    }

    /** Updates the trip info display with route duration and distance. */
    fun update(durationMin: Int, distanceMiles: Double) {
        syncModernModeIfNeeded()
        // ETA ticks must not chatter via live region;
        // the throttled announce below owns this state.
        container.accessibilityLiveRegion =
            View.ACCESSIBILITY_LIVE_REGION_NONE
        container.visibility = View.VISIBLE
        shareBtn?.visibility = View.VISIBLE

        val cal = Calendar.getInstance().apply { add(Calendar.MINUTE, durationMin) }
        val etaStr = SimpleDateFormat("h:mm a", Locale.US).format(cal.time)
        val distStr = NavFormatter.formatDistance(distanceMiles)

        primaryTimeText.text = NavFormatter.formatDuration(durationMin)
        secondaryMetaText.text = "$distStr · $etaStr"
        // I-79: announce ETA to TalkBack only when it moves by
        // 2+ minutes — a live region would chatter every tick.
        if (kotlin.math.abs(durationMin - lastAnnouncedEtaMin) >= 2) {
            lastAnnouncedEtaMin = durationMin
            container.announceForAccessibility(
                "Arrival in ${NavFormatter.formatDuration(durationMin)}, $distStr"
            )
        }
    }

    /**
     * Destination set but no ETA/distance data (yet, or the source
     * cannot provide any): the bar still shows (Addendum 174;
     * Param, 2026-12-05 — always show ETA when a destination is
     * set, even when ETA data is not available). The ETA reads as
     * unavailable rather than a fabricated time, and the exit
     * control stays reachable — hiding the bar for missing data
     * also hid the only way out of the navigation.
     */
    fun showNoEta() = showWaiting("ETA —", "Arrival time unavailable")

    /** Waiting state with reason (Comma Connect parked /
     *  no-fix / route not ready): honest, exit stays.
     *  Nothing to share yet. No-op when unchanged; TalkBack
     *  announces only on transition, never per tick. */
    fun showWaiting(primary: String, secondary: String) {
        syncModernModeIfNeeded()
        val changed = container.visibility != View.VISIBLE ||
            primaryTimeText.text != primary ||
            secondaryMetaText.text != secondary
        if (!changed) return
        // Polite live region (set before the text change)
        // announces the transition natively; replaces the
        // deprecated announceForAccessibility call. The
        // info column is weight-1 with single-line
        // ellipsized texts, so long waiting text can
        // never squeeze the fixed-size exit button.
        container.accessibilityLiveRegion =
            View.ACCESSIBILITY_LIVE_REGION_POLITE
        container.visibility = View.VISIBLE
        shareBtn?.visibility = View.GONE
        primaryTimeText.text = primary
        secondaryMetaText.text = secondary
        container.contentDescription = "$primary. $secondary"
    }

    fun show() {
        syncModernModeIfNeeded()
        container.visibility = View.VISIBLE
    }

    fun hide() { container.visibility = View.GONE }

    companion object {
        const val COLOR_GMAPS_TIME_DARK = 0xFF81C995.toInt()
        const val COLOR_GMAPS_TIME_LIGHT = 0xFF188038.toInt()
    }
}


/** Speaker icon button, 3 states (Paramesh 2026-12-30):
 *  Unmute = 2 waves, Alerts only = 1 amber wave + amber dot,
 *  Mute = red slash. Boolean icon hid Alert in 132. */
class MuteButtonView(context: Context) : View(context) {
    private var mode = VoiceGuidancePrefs.SoundMode.UNMUTE
    private var fgColor = HudTokens.TEXT_PRIMARY
    private var isNight: Boolean = true
    private var lastModern: Boolean? = null
    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = HudTokens.SURFACE_SECONDARY_DARK
    }
    private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = HudTokens.TEXT_PRIMARY
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        strokeCap = Paint.Cap.ROUND; color = HudTokens.TEXT_PRIMARY
    }
    private val slashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.ROUND; color = HudTokens.SOUND_MUTE_RED
    }
    private val alertPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; color = HudTokens.SOUND_ALERT_AMBER_NIGHT
    }
    private val speakerPath = Path()
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = HudTokens.BORDER_SECONDARY
    }

    init {
        isFocusable = true
        isClickable = true
        syncStyle(HudTokens.modernEnabled())
    }

    private fun syncStyle(modern: Boolean) {
        lastModern = modern
        // Darker amber in day for contrast (review r1).
        alertPaint.color = if (isNight) {
            HudTokens.SOUND_ALERT_AMBER_NIGHT
        } else {
            HudTokens.SOUND_ALERT_AMBER_DAY
        }
        if (modern) {
            bgPaint.color = HudTokens.surfaceSecondary(isNight, modern = true)
            borderPaint.color = HudTokens.BORDER_SECONDARY
            borderPaint.strokeWidth = 1f * density
            fgColor = HudTokens.TEXT_PRIMARY
            fgPaint.color = fgColor
            strokePaint.color = fgColor
            strokePaint.strokeWidth = 1.8f * density
            slashPaint.strokeWidth = 2.4f * density
        } else {
            bgPaint.color = HudTokens.legacyChipSurface(isNight)
            borderPaint.color = HudTokens.borderSecondary(isNight, modern = false)
            borderPaint.strokeWidth = 1.5f
            fgColor = HudTokens.legacyIconColor(isNight)
            fgPaint.color = fgColor
            strokePaint.color = fgColor
            strokePaint.strokeWidth = 2f * density
            slashPaint.strokeWidth = 2.6f * density
        }
    }

    fun setSoundMode(newMode: VoiceGuidancePrefs.SoundMode) {
        if (contentDescription != newMode.contentDescription) {
            contentDescription = newMode.contentDescription
        }
        if (mode != newMode) {
            mode = newMode
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        onDetachCallback?.invoke()
    }

    var onDetachCallback: (() -> Unit)? = null
    fun applyTheme(night: Boolean) {
        isNight = night
        syncStyle(HudTokens.modernEnabled())
        invalidate()
    }
    private class GlyphMetrics(
        val slashHalf: Float, val waveBase: Float,
        val waveStep: Float, val speakerRight: Float,
        val dotOffset: Float, val dotRadius: Float
    )

    /** 3-state glyph after speaker body: slash / waves / dot. */
    private fun drawModeGlyph(
        canvas: Canvas, cx: Float, cy: Float, unit: Float,
        m: GlyphMetrics
    ) {
        if (mode == VoiceGuidancePrefs.SoundMode.MUTE) {
            canvas.drawLine(cx - m.slashHalf * unit,
                cy + m.slashHalf * unit, cx + m.slashHalf * unit,
                cy - m.slashHalf * unit, slashPaint)
            return
        }
        strokePaint.color =
            if (mode == VoiceGuidancePrefs.SoundMode.ALERT) {
                alertPaint.color
            } else fgColor
        for (i in 1..mode.waveCount) {
            val rr = (m.waveBase + i * m.waveStep) * unit
            canvas.drawArc(cx + m.speakerRight * unit - rr, cy - rr,
                cx + m.speakerRight * unit + rr, cy + rr,
                -55f, 110f, false, strokePaint)
        }
        if (mode == VoiceGuidancePrefs.SoundMode.ALERT) {
            canvas.drawCircle(cx + m.dotOffset * unit,
                cy - m.dotOffset * unit, m.dotRadius * unit,
                alertPaint)
        }
    }

    private companion object {
        val MODERN_GLYPH = GlyphMetrics(8.5f, 3.6f, 3.1f, 1.8f, 11f, 3.2f)
        val LEGACY_GLYPH = GlyphMetrics(10f, 4f, 3.5f, 2f, 12f, 3.5f)
    }

    override fun onDraw(canvas: Canvas) {
        val modern = HudTokens.modernEnabled()
        if (lastModern != modern) syncStyle(modern)
        val cx = width / 2f; val cy = height / 2f
        val r = if (modern) {
            min(min(cx, cy) - 1.5f, (HudTokens.RAIL_BUTTON_VISUAL_DP / 2f) * density)
        } else {
            min(cx, cy) - 1f
        }
        if (r <= 0f) return
        canvas.drawCircle(cx, cy, r, bgPaint)
        canvas.drawCircle(cx, cy, r, borderPaint)
        if (modern) {
            val s = r / 22f
            val speaker = speakerPath.apply { reset()
                moveTo(cx - 8f * s, cy - 3.2f * s)
                lineTo(cx - 3.5f * s, cy - 3.2f * s)
                lineTo(cx + 1.8f * s, cy - 7.2f * s)
                lineTo(cx + 1.8f * s, cy + 7.2f * s)
                lineTo(cx - 3.5f * s, cy + 3.2f * s)
                lineTo(cx - 8f * s, cy + 3.2f * s)
                close()
            }
            canvas.drawPath(speaker, fgPaint)
            drawModeGlyph(canvas, cx, cy, s, MODERN_GLYPH)
        } else {
            val d = density
            val speaker = speakerPath.apply { reset()
                moveTo(cx - 9f * d, cy - 3.5f * d)
                lineTo(cx - 4f * d, cy - 3.5f * d)
                lineTo(cx + 2f * d, cy - 8f * d)
                lineTo(cx + 2f * d, cy + 8f * d)
                lineTo(cx - 4f * d, cy + 3.5f * d)
                lineTo(cx - 9f * d, cy + 3.5f * d)
                close()
            }
            canvas.drawPath(speaker, fgPaint)
            drawModeGlyph(canvas, cx, cy, d, LEGACY_GLYPH)
        }
    }
}

/**
 * Clean circular Close (✕) icon button matching Google Maps bottom navigation bar.
 */
class CloseCircleButtonView(context: Context) : View(context) {
    private var isNight: Boolean = true
    private var lastModern: Boolean? = null
    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x38EF4444
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x66FCA5A5
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        color = HudTokens.TEXT_PRIMARY
    }

    init {
        syncStyle(HudTokens.modernEnabled())
        contentDescription = "End navigation"
    }

    private fun syncStyle(modern: Boolean) {
        lastModern = modern
        if (modern) {
            bgPaint.color = 0x38EF4444
            borderPaint.color = 0x66FCA5A5
            borderPaint.strokeWidth = 1f * density
            crossPaint.color = HudTokens.TEXT_PRIMARY
            crossPaint.strokeWidth = 2.2f * density
        } else {
            bgPaint.color = HudTokens.legacyChipSurface(isNight)
            borderPaint.color = HudTokens.borderSecondary(isNight, modern = false)
            borderPaint.strokeWidth = 1.5f
            crossPaint.color = HudTokens.legacyIconColor(isNight)
            crossPaint.strokeWidth = 2.4f * density
        }
    }

    fun applyTheme(night: Boolean) {
        isNight = night
        syncStyle(HudTokens.modernEnabled())
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val modern = HudTokens.modernEnabled()
        if (lastModern != modern) syncStyle(modern)
        val cx = width / 2f
        val cy = height / 2f
        val r = if (modern) {
            min(min(cx, cy) - 1.5f, (HudTokens.RAIL_BUTTON_VISUAL_DP / 2f) * density)
        } else {
            min(cx, cy) - 1f
        }
        if (r <= 0f) return
        canvas.drawCircle(cx, cy, r, bgPaint)
        canvas.drawCircle(cx, cy, r, borderPaint)

        val d = r * (if (modern) 0.32f else 0.34f)
        canvas.drawLine(cx - d, cy - d, cx + d, cy + d, crossPaint)
        canvas.drawLine(cx + d, cy - d, cx - d, cy + d, crossPaint)
    }
}

/**
 * Google Maps style blue directional chevron for vehicle position.
 */
/**
 * Custom Google Maps style 3D navigation chevron arrow.
 * Rendered with authentic Google Maps depth facets, crisp white border,
 * and soft drop shadow over a fully transparent background so map tiles
 * and road geometry remain visible behind and around the vehicle.
 */
class VehicleChevron(context: Context) {

    private val density = context.resources.displayMetrics.density
    private val size = (42 * density).roundToInt()

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x4D000000
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val leftFacetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF4285F4.toInt() // Vibrant Google Blue
    }
    private val rightFacetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF1A73E8.toInt() // Deeper 3D facet
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x264285F4.toInt() // Soft pulsing navigation glow
    }

    private val outerPath = Path()
    private val leftFacetPath = Path()
    private val rightFacetPath = Path()
    private val shadowPath = Path()

    /** Creates a Bitmap of the Google Maps blue navigation chevron with transparent background. */
    fun createBitmap(rotationDegrees: Float = 0f): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f

        if (rotationDegrees != 0f) {
            canvas.save()
            canvas.rotate(rotationDegrees, cx, cy)
        }

        val arrowH = 13f * density
        val arrowHalfW = 9.5f * density
        val notchY = 3.5f * density
        val shadowDy = 1.8f * density

        // Soft glow halo centered at vehicle
        canvas.drawCircle(cx, cy, 14f * density, haloPaint)

        // Drop shadow path (offset downwards)
        shadowPath.reset()
        shadowPath.moveTo(cx, cy - arrowH + shadowDy)
        shadowPath.lineTo(cx + arrowHalfW, cy + arrowH + shadowDy)
        shadowPath.lineTo(cx, cy + notchY + shadowDy)
        shadowPath.lineTo(cx - arrowHalfW, cy + arrowH + shadowDy)
        shadowPath.close()
        canvas.drawPath(shadowPath, shadowPaint)

        // Crisp white border
        outerPath.reset()
        outerPath.moveTo(cx, cy - arrowH)
        outerPath.lineTo(cx + arrowHalfW, cy + arrowH)
        outerPath.lineTo(cx, cy + notchY)
        outerPath.lineTo(cx - arrowHalfW, cy + arrowH)
        outerPath.close()
        canvas.drawPath(outerPath, borderPaint)

        // Left facet (lighter)
        leftFacetPath.reset()
        leftFacetPath.moveTo(cx, cy - arrowH)
        leftFacetPath.lineTo(cx, cy + notchY)
        leftFacetPath.lineTo(cx - arrowHalfW, cy + arrowH)
        leftFacetPath.close()
        canvas.drawPath(leftFacetPath, leftFacetPaint)

        // Right facet (shaded 3D)
        rightFacetPath.reset()
        rightFacetPath.moveTo(cx, cy - arrowH)
        rightFacetPath.lineTo(cx + arrowHalfW, cy + arrowH)
        rightFacetPath.lineTo(cx, cy + notchY)
        rightFacetPath.close()
        canvas.drawPath(rightFacetPath, rightFacetPaint)

        if (rotationDegrees != 0f) {
            canvas.restore()
        }

        return bmp
    }

    fun getSize(): Int = size
}

/**
 * Custom Google Maps style red teardrop destination pin marker bitmap.
 */
class DestinationPin(context: Context) {
    private val density = context.resources.displayMetrics.density
    private val width = (28 * density).roundToInt()
    private val height = (38 * density).roundToInt()

    fun createBitmap(): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = width / 2f
        val headRadius = width * 0.44f
        val cy = headRadius + 2f * density

        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x44000000
            style = Paint.Style.FILL
        }
        val shadowRect = android.graphics.RectF(
            cx - width * 0.32f,
            height - 5f * density,
            cx + width * 0.32f,
            height.toFloat()
        )
        canvas.drawOval(shadowRect, shadowPaint)

        val pinPath = Path()
        val tipY = height - 4f * density
        pinPath.moveTo(cx, tipY)
        pinPath.lineTo(cx + headRadius, cy)
        pinPath.arcTo(
            android.graphics.RectF(cx - headRadius, cy - headRadius, cx + headRadius, cy + headRadius),
            0f,
            -180f,
            false
        )
        pinPath.lineTo(cx, tipY)
        pinPath.close()

        val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = HudTokens.SOUND_MUTE_RED
            style = Paint.Style.FILL
        }
        canvas.drawPath(pinPath, pinPaint)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        canvas.drawPath(pinPath, borderPaint)

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFB31412.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawCircle(cx, cy, headRadius * 0.38f, dotPaint)

        return bmp
    }
}

/**
 * Maps Mapbox congestion annotation strings to colors for route rendering.
 */
object CongestionColors {

    fun forLevel(level: String): Int = when (level) {
        "low" -> COLOR_LOW
        "moderate" -> COLOR_MODERATE
        "heavy" -> COLOR_HEAVY
        "severe" -> COLOR_SEVERE
        else -> COLOR_UNKNOWN
    }

    fun widthFor(level: String): Float = when (level) {
        "heavy", "severe" -> 1.3f
        "moderate" -> 1.1f
        else -> 1.0f
    }

    private const val COLOR_LOW = 0xFF1A73E8.toInt()
    private const val COLOR_MODERATE = 0xFFF9AB00.toInt()
    private const val COLOR_HEAVY = 0xFFE8710A.toInt()
    private const val COLOR_SEVERE = 0xFFD93025.toInt()
    private const val COLOR_UNKNOWN = 0xFF1A73E8.toInt()
}

/** Navigation display formatting utilities shared across HUD components. */
object NavFormatter {

    fun formatDuration(minutes: Int): String = when {
        minutes < 1 -> "1 min"
        minutes < 60 -> "$minutes min"
        minutes % 60 == 0 -> "${minutes / 60} hr"
        else -> "${minutes / 60} hr ${minutes % 60} min"
    }

    fun formatDistance(miles: Double): String = when {
        miles < 0.1 -> "${((miles * 5280 / 10).roundToInt() * 10).coerceAtLeast(10)} ft"
        miles < 100 -> "${"%.1f".format(miles)} mi"
        else -> "${miles.roundToInt()} mi"
    }

    fun formatEta(minutesFromNow: Int): String {
        val cal = Calendar.getInstance().apply { add(Calendar.MINUTE, minutesFromNow) }
        return SimpleDateFormat("h:mm a", Locale.US).format(cal.time)
    }

    fun speedMsToMph(ms: Double): Int = (ms * Units.MS_TO_MPH).roundToInt()

    fun metersToMiles(m: Double): Double = m * Units.METERS_TO_MILES

    fun metersToFeet(m: Double): Double = m * 3.28084
}

/**
 * Utility to track route progress during navigation.
 */
object RouteProgressHelper {

    fun findClosestIndex(route: List<LatLng>, current: LatLng): Int {
        var minDist = Double.MAX_VALUE; var idx = 0
        for (i in route.indices) {
            val d = GuidanceMath.haversineM(
                current.latitude, current.longitude,
                route[i].latitude, route[i].longitude
            )
            if (d < minDist) { minDist = d; idx = i }
        }
        return idx
    }

    fun remainingDistanceM(route: List<LatLng>, fromIndex: Int): Double {
        var total = 0.0
        for (i in fromIndex until route.size - 1) {
            total += GuidanceMath.haversineM(
                route[i].latitude, route[i].longitude,
                route[i + 1].latitude, route[i + 1].longitude
            )
        }
        return total
    }

}
