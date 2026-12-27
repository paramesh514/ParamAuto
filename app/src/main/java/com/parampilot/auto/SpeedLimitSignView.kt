package com.parampilot.auto

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Authentic MUTCD Speed Limit sign matching SVG:
 * <svg viewBox="0 0 118 148">
 *   <rect x="5" y="5" width="108" height="138" rx="11" fill="#ffffff" stroke="#151515" stroke-width="5"/>
 *   <text x="59" y="40">SPEED</text>
 *   <text x="59" y="63">LIMIT</text>
 *   <text x="59" y="122">35</text>
 * </svg>
 */
class SpeedLimitSignView(context: Context) : View(context) {

    var speedLimit: Int = 0
        private set

    var slcOffset: Int = 0
        private set

    private val signRect = RectF(5f, 4f, 113f, 144f)
    private val offsetRect = RectF(5f, 159f, 113f, 244f)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = HudTokens.SPEED_LIMIT_BG
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        color = HudTokens.SPEED_LIMIT_BORDER
    }
    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.SPEED_LIMIT_BORDER
        textAlign = Paint.Align.CENTER
        textSize = 19f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        letterSpacing = 0.05f
    }
    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.SPEED_LIMIT_BORDER
        textAlign = Paint.Align.CENTER
        textSize = 54f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
    }
    private val offsetBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.OFFSET_BADGE_BG
        style = Paint.Style.FILL
    }
    private val offsetBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.OFFSET_BADGE_BORDER
        strokeWidth = 2.5f
        style = Paint.Style.STROKE
    }
    private val offsetTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.TEXT_PRIMARY
        textAlign = Paint.Align.CENTER
        textSize = 38f
        typeface = Typeface.DEFAULT_BOLD
        fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
    }

    init {
        contentDescription = "Speed limit unknown"
    }

    fun setLimit(limitMph: Int) {
        setLimitAndOffset(limitMph, slcOffset)
    }

    fun setLimitAndOffset(limitMph: Int, offsetMph: Int) {
        if (speedLimit != limitMph || slcOffset != offsetMph) {
            speedLimit = limitMph
            slcOffset = offsetMph
            contentDescription = if (limitMph > 0) {
                val off = if (offsetMph >= 0) "+$offsetMph" else "$offsetMph"
                "Speed limit $limitMph mph, offset $off"
            } else {
                "Speed limit unknown"
            }
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        val defaultWidth = (HudTokens.RAIL_BUTTON_TOUCH_DP * density).roundToInt()
        val defaultHeight = ((HudTokens.PHONE.speedLimitHeightDp +
            HudTokens.OFFSET_BADGE_GAP_DP +
            HudTokens.OFFSET_BADGE_HEIGHT_DP) * density).roundToInt()
        setMeasuredDimension(
            resolveSize(defaultWidth, widthMeasureSpec),
            resolveSize(defaultHeight, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        // Virtual coordinate space: 118 x 248 (matches 46x56 sign + 6dp gap + 46x34 blue badge).
        val scale = min(w / 118f, h / 248f)
        canvas.save()
        canvas.translate((w - 118f * scale) / 2f, (h - 248f * scale) / 2f)
        canvas.scale(scale, scale)

        // Main MUTCD Speed Limit Sign (8dp radius -> ~20px in 118-wide space)
        canvas.drawRoundRect(signRect, 20f, 20f, bgPaint)
        canvas.drawRoundRect(signRect, 20f, 20f, strokePaint)
        canvas.drawText("SPEED", 59f, 36f, headerPaint)
        canvas.drawText("LIMIT", 59f, 58f, headerPaint)

        val text = if (speedLimit > 0) "$speedLimit" else "--"
        numberPaint.textSize = if (speedLimit >= 100) 44f else 54f
        canvas.drawText(text, 59f, 120f, numberPaint)

        // Attached blue offset metric pill-squircle (10dp radius -> ~25px in 118-wide space)
        canvas.drawRoundRect(offsetRect, 25f, 25f, offsetBgPaint)
        canvas.drawRoundRect(offsetRect, 25f, 25f, offsetBorderPaint)

        val offsetStr = if (speedLimit > 0) {
            if (slcOffset >= 0) "+$slcOffset" else "$slcOffset"
        } else "--"
        canvas.drawText(offsetStr, 59f, 215f, offsetTextPaint)

        canvas.restore()
    }
}

/**
 * Google Maps style rotating compass button.
 * Renders a circular card with red (North) and silver (South) needle,
 * rotating smoothly with map bearing.
 */
class CompassView(context: Context) : View(context) {

    private var bearingDeg: Double = 0.0
    private val density = resources.displayMetrics.density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = HudTokens.SURFACE_SECONDARY_DARK
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = HudTokens.BORDER_SECONDARY
    }
    private val northPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFEA4335.toInt()
    }
    private val southPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFCBD5E1.toInt()
    }
    private val pivotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF0F141A.toInt()
    }
    private val path = Path()

    init {
        contentDescription = "Compass"
    }

    fun setBearing(bearing: Double) {
        if (bearingDeg != bearing) {
            bearingDeg = bearing
            rotation = -bearing.toFloat()
        }
    }

    fun applyTheme(isNight: Boolean) {
        bgPaint.color = HudTokens.surfaceSecondary(isNight)
        borderPaint.color = HudTokens.BORDER_SECONDARY
        southPaint.color = 0xFFCBD5E1.toInt()
        pivotPaint.color = 0xFF0F141A.toInt()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (HudTokens.RAIL_BUTTON_TOUCH_DP * density).roundToInt()
        setMeasuredDimension(
            resolveSize(size, widthMeasureSpec),
            resolveSize(size, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(min(cx, cy) - 1.5f, (HudTokens.RAIL_BUTTON_VISUAL_DP / 2f) * density)
        if (radius <= 0f) return

        canvas.drawCircle(cx, cy, radius, bgPaint)
        canvas.drawCircle(cx, cy, radius, borderPaint)

        val needleLen = radius * 0.56f
        val halfW = radius * 0.20f

        // North pointer (Google Red)
        path.reset()
        path.moveTo(cx, cy - needleLen)
        path.lineTo(cx - halfW, cy)
        path.lineTo(cx + halfW, cy)
        path.close()
        canvas.drawPath(path, northPaint)

        // South pointer (Google Grey)
        path.reset()
        path.moveTo(cx, cy + needleLen)
        path.lineTo(cx - halfW, cy)
        path.lineTo(cx + halfW, cy)
        path.close()
        canvas.drawPath(path, southPaint)

        canvas.drawCircle(cx, cy, radius * 0.10f, pivotPaint)
    }
}

/**
 * Google Maps style Alternate Routes button with branching Y-shape and dual arrows.
 * Tapping toggles alternate routes overview showing all possible paths on the full map.
 */
class AltRouteView(context: Context) : View(context) {

    private var isOverviewActive: Boolean = false
    private var isNight: Boolean = true
    private val density = resources.displayMetrics.density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = HudTokens.SURFACE_SECONDARY_DARK
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = HudTokens.BORDER_SECONDARY
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = HudTokens.TEXT_PRIMARY
    }
    private val arrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL_AND_STROKE
        strokeWidth = 1.1f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = HudTokens.TEXT_PRIMARY
    }
    private val path = Path()

    init {
        contentDescription = "Alternate routes"
    }

    fun applyTheme(night: Boolean) {
        isNight = night
        updateColors()
        invalidate()
    }

    fun setOverviewActive(active: Boolean) {
        if (isOverviewActive != active) {
            isOverviewActive = active
            updateColors()
            invalidate()
        }
    }

    private fun updateColors() {
        val activeBlue = 0xFF8AB4F8.toInt()
        val col = if (isOverviewActive) activeBlue else HudTokens.TEXT_PRIMARY
        iconPaint.color = col
        arrowFillPaint.color = col
        borderPaint.color = if (isOverviewActive) activeBlue else HudTokens.BORDER_SECONDARY
        bgPaint.color = if (isOverviewActive) {
            0xD61A2B4C.toInt()
        } else {
            HudTokens.surfaceSecondary(isNight)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (HudTokens.RAIL_BUTTON_TOUCH_DP * density).roundToInt()
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(min(cx, cy) - 1.5f, (HudTokens.RAIL_BUTTON_VISUAL_DP / 2f) * density)
        if (r <= 0f) return

        canvas.drawCircle(cx, cy, r, bgPaint)
        canvas.drawCircle(cx, cy, r, borderPaint)

        // Draw Google Maps Y-shape with dual arrows
        val stemStartY = cy + r * 0.42f
        val forkY = cy + r * 0.04f
        val leftX = cx - r * 0.36f
        val leftY = cy - r * 0.36f
        val rightX = cx + r * 0.36f
        val rightY = cy - r * 0.36f

        path.reset()
        path.moveTo(cx, stemStartY)
        path.lineTo(cx, forkY)
        path.quadTo(cx, cy - r * 0.14f, leftX, leftY)
        path.moveTo(cx, forkY)
        path.quadTo(cx, cy - r * 0.14f, rightX, rightY)
        canvas.drawPath(path, iconPaint)

        val arrLen = r * 0.20f
        path.reset()
        path.moveTo(leftX, leftY)
        path.lineTo(leftX + arrLen, leftY)
        path.lineTo(leftX, leftY + arrLen)
        path.close()
        canvas.drawPath(path, arrowFillPaint)

        path.reset()
        path.moveTo(rightX, rightY)
        path.lineTo(rightX - arrLen, rightY)
        path.lineTo(rightX, rightY + arrLen)
        path.close()
        canvas.drawPath(path, arrowFillPaint)
    }
}


/**
 * Material 3 GPS Sharing indicator button.
 * Renders a satellite in the middle with expanding radio signal waves
 * radiating outward, shown on top of the North-Up / Heading-Up icon
 * when the phone is actively feeding GPS fixes to the comma.
 */
class GpsSharingView(context: Context) : View(context) {

    private var isNight: Boolean = true
    private val density = resources.displayMetrics.density
    private val scratchRect = RectF()
    private val waveRatios = floatArrayOf(0.24f, 0.44f, 0.64f)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xD61A2B4C.toInt()
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0xFF8AB4F8.toInt()
    }
    private val panelFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF263E69.toInt()
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xFF8AB4F8.toInt()
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.9f * density
        strokeCap = Paint.Cap.ROUND
        color = 0xFF8AB4F8.toInt()
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF8AB4F8.toInt()
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        strokeCap = Paint.Cap.ROUND
        color = 0xFF8AB4F8.toInt()
    }

    private val pulseRunnable = object : Runnable {
        override fun run() {
            if (visibility == VISIBLE) {
                invalidate()
                postDelayed(this, 150L)
            }
        }
    }

    init {
        updateColors()
        contentDescription = "Sharing phone GPS with comma"
    }

    fun applyTheme(night: Boolean) {
        isNight = night
        updateColors()
        invalidate()
    }

    private fun updateColors() {
        val accent = 0xFF8AB4F8.toInt()
        val bgCol = if (isNight) 0xD61A2B4C.toInt() else 0xC81A2B4C.toInt()
        val panelCol = 0xFF263E69.toInt()
        bgPaint.color = bgCol
        borderPaint.color = accent
        panelFillPaint.color = panelCol
        iconPaint.color = accent
        gridPaint.color = accent
        dotPaint.color = accent
        wavePaint.color = accent
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            removeCallbacks(pulseRunnable)
            post(pulseRunnable)
        } else {
            removeCallbacks(pulseRunnable)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE) {
            post(pulseRunnable)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(pulseRunnable)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (HudTokens.RAIL_BUTTON_TOUCH_DP * density).roundToInt()
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(min(cx, cy) - 1.5f, (HudTokens.RAIL_BUTTON_VISUAL_DP / 2f) * density)
        if (r <= 0f) return

        // Card background circle & border
        canvas.drawCircle(cx, cy, r, bgPaint)
        canvas.drawCircle(cx, cy, r, borderPaint)

        // Pulsing alpha for radiating signal waves (Param, 2026-11-04)
        val now = System.currentTimeMillis()
        val pulseAlpha = GpsFeedIndicator.alpha(now)
        wavePaint.alpha = pulseAlpha

        val satCy = cy - r * 0.08f
        val bodyW = r * 0.28f
        val bodyH = r * 0.36f

        // 1. Solar Panels & Struts
        val pw = r * 0.38f
        val ph = r * 0.24f
        val strutLen = r * 0.08f

        canvas.drawLine(cx - bodyW / 2f, satCy, cx - bodyW / 2f - strutLen, satCy, iconPaint)
        canvas.drawLine(cx + bodyW / 2f, satCy, cx + bodyW / 2f + strutLen, satCy, iconPaint)

        // Left solar panel
        val leftX2 = cx - bodyW / 2f - strutLen
        val leftX1 = leftX2 - pw
        scratchRect.set(leftX1, satCy - ph / 2f, leftX2, satCy + ph / 2f)
        canvas.drawRoundRect(scratchRect, r * 0.03f, r * 0.03f, panelFillPaint)
        canvas.drawRoundRect(scratchRect, r * 0.03f, r * 0.03f, iconPaint)
        canvas.drawLine((leftX1 + leftX2) / 2f, scratchRect.top, (leftX1 + leftX2) / 2f, scratchRect.bottom, gridPaint)
        canvas.drawLine(scratchRect.left, satCy, scratchRect.right, satCy, gridPaint)

        // Right solar panel
        val rightX1 = cx + bodyW / 2f + strutLen
        val rightX2 = rightX1 + pw
        scratchRect.set(rightX1, satCy - ph / 2f, rightX2, satCy + ph / 2f)
        canvas.drawRoundRect(scratchRect, r * 0.03f, r * 0.03f, panelFillPaint)
        canvas.drawRoundRect(scratchRect, r * 0.03f, r * 0.03f, iconPaint)
        canvas.drawLine((rightX1 + rightX2) / 2f, scratchRect.top, (rightX1 + rightX2) / 2f, scratchRect.bottom, gridPaint)
        canvas.drawLine(scratchRect.left, satCy, scratchRect.right, satCy, gridPaint)

        // 2. Central Satellite Body
        val bodyTop = satCy - bodyH / 2f
        val bodyBottom = satCy + bodyH / 2f
        scratchRect.set(cx - bodyW / 2f, bodyTop, cx + bodyW / 2f, bodyBottom)
        canvas.drawRoundRect(scratchRect, r * 0.06f, r * 0.06f, bgPaint)
        canvas.drawRoundRect(scratchRect, r * 0.06f, r * 0.06f, iconPaint)
        canvas.drawCircle(cx, satCy, r * 0.055f, dotPaint)

        // 3. Top Sensor Antenna
        val topAntennaLen = r * 0.15f
        canvas.drawLine(cx, bodyTop, cx, bodyTop - topAntennaLen, iconPaint)
        canvas.drawCircle(cx, bodyTop - topAntennaLen, r * 0.035f, dotPaint)

        // 4. Bottom Dish Antenna
        val txY = bodyBottom + r * 0.08f
        scratchRect.set(cx - r * 0.10f, bodyBottom - r * 0.03f, cx + r * 0.10f, txY)
        canvas.drawArc(scratchRect, 15f, 150f, false, iconPaint)
        canvas.drawCircle(cx, txY, r * 0.03f, dotPaint)

        // 5. Signal waves radiating downward and outward (allocation-free)
        for (ratio in waveRatios) {
            val wr = r * ratio
            scratchRect.set(cx - wr, txY - wr, cx + wr, txY + wr)
            canvas.drawArc(scratchRect, 42f, 96f, false, wavePaint)
        }
    }
}
