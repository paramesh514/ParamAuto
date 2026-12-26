package com.parampilot.auto

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/**
 * Blinker + blind-spot (BSM) indicators, shared phone + car
 * (Paramesh, 2026-12-26: "Show blinker/BSM on phone and car
 * screen").
 *
 * One shared business-layer state feeds both surfaces: the
 * watcher driving state (comma:8080, Local/Bluetooth only),
 * gated by the Bogala Connect toggle. Null fields stay honest
 * unknown ("?"), stale state hides the row entirely — never a
 * fabricated off/clear. The arrow is steady while the watcher
 * reports the indicator on: the 10 s poll cannot reproduce the
 * lamp's blink phase, so no artificial flashing is added.
 *
 * This object is stateless; drawing state lives in
 * [BlinkerBsmPainter], one instance per surface thread (phone
 * UI thread vs car render thread must never share Paint/Path).
 */
object BlinkerBsm {

    /** Tri-state per side: watcher true/false/null. */
    enum class Side { ON, OFF, UNKNOWN }

    data class State(
        val blinkerLeft: Side,
        val blinkerRight: Side,
        val bsmLeft: Side,
        val bsmRight: Side
    )

    private fun sideOf(v: Boolean?): Side = when (v) {
        true -> Side.ON
        false -> Side.OFF
        null -> Side.UNKNOWN
    }

    /**
     * Display state, or null = show nothing (toggle off, no
     * state, stale, or all four fields unknown — the watcher
     * exposes none of these signals, so no [? ? ? ?] clutter).
     * Fresh state with some unknown fields still shows, with
     * "?" per unknown side.
     */
    fun from(
        driving: WatcherSpeedLimit.DrivingState?,
        bogalaConnectOn: Boolean,
        nowMs: Long
    ): State? {
        if (!bogalaConnectOn || driving == null) return null
        if (!WatcherSpeedLimit.isDrivingFresh(driving, nowMs)) {
            return null
        }
        if (driving.indicatorLeft == null &&
            driving.indicatorRight == null &&
            driving.blindspotLeft == null &&
            driving.blindspotRight == null
        ) return null
        return State(
            blinkerLeft = sideOf(driving.indicatorLeft),
            blinkerRight = sideOf(driving.indicatorRight),
            bsmLeft = sideOf(driving.blindspotLeft),
            bsmRight = sideOf(driving.blindspotRight)
        )
    }

    // Dash colors: green turn arrows, amber BSM (Toyota BSM
    // mirror lamp), muted grey off, hollow "?" unknown.
    const val COLOR_BLINKER_ON = 0xFF34A853.toInt()
    const val COLOR_BSM_ON = 0xFFF9AB00.toInt()
    const val COLOR_OFF = 0xFF5F6368.toInt()
    const val COLOR_UNKNOWN = 0xFF9AA0A6.toInt()
    const val COLOR_PILL_BG = 0xCC202124.toInt()
    const val COLOR_PILL_BORDER = 0xFF3C4043.toInt()

    /** Spoken/accessibility summary, same state both screens. */
    fun describe(state: State): String {
        fun word(s: Side) = when (s) {
            Side.ON -> "on"
            Side.OFF -> "off"
            Side.UNKNOWN -> "unknown"
        }
        return "Left blinker ${word(state.blinkerLeft)}, " +
            "right blinker ${word(state.blinkerRight)}, " +
            "left blind spot ${word(state.bsmLeft)}, " +
            "right blind spot ${word(state.bsmRight)}"
    }
}

/**
 * Stateful pill painter. NOT thread-safe by design: each
 * surface owns one instance on its own thread. Allocation-free
 * per draw for the car render loop.
 */
class BlinkerBsmPainter {

    private companion object {
        const val ALPHA_OFF = 110
        const val ALPHA_OFF_LABEL = 160
        const val ALPHA_UNKNOWN = 75
        const val ALPHA_OFF_STROKE = 130
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val arrowPath = Path()
    private val fontMetrics = Paint.FontMetrics()
    private val scratch = RectF()

    /**
     * Draw the indicator pill into [rect]: left blinker arrow,
     * left BSM, right BSM, right blinker arrow — mirror order,
     * so the side lit is the side of the car it describes.
     * All sizes scale from the rect (phone dp vs car px).
     */
    fun draw(canvas: Canvas, rect: RectF, state: BlinkerBsm.State) {
        val radius = rect.height() / 2f
        // COLOR_PILL_BG carries its own 0xCC alpha.
        fillPaint.color = BlinkerBsm.COLOR_PILL_BG
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        strokePaint.color = BlinkerBsm.COLOR_PILL_BORDER
        strokePaint.alpha = 255
        strokePaint.strokeWidth =
            maxOf(1.5f, rect.height() * 0.035f)
        canvas.drawRoundRect(rect, radius, radius, strokePaint)

        val cellW = rect.width() / 4f
        val cy = rect.centerY()
        val glyph = minOf(cellW * 0.62f, rect.height() * 0.70f)
        drawArrow(
            canvas, rect.left + cellW * 0.5f, cy, glyph,
            left = true, side = state.blinkerLeft
        )
        drawBsm(
            canvas, rect.left + cellW * 1.5f, cy, glyph,
            label = "L", side = state.bsmLeft
        )
        drawBsm(
            canvas, rect.left + cellW * 2.5f, cy, glyph,
            label = "R", side = state.bsmRight
        )
        drawArrow(
            canvas, rect.left + cellW * 3.5f, cy, glyph,
            left = false, side = state.blinkerRight
        )
    }

    private fun colorFor(
        side: BlinkerBsm.Side, onColor: Int
    ): Int = when (side) {
        BlinkerBsm.Side.ON -> onColor
        BlinkerBsm.Side.OFF -> BlinkerBsm.COLOR_OFF
        BlinkerBsm.Side.UNKNOWN -> BlinkerBsm.COLOR_UNKNOWN
    }

    private fun drawArrow(
        canvas: Canvas, cx: Float, cy: Float, size: Float,
        left: Boolean, side: BlinkerBsm.Side
    ) {
        val dir = if (left) -1f else 1f
        val tipX = cx + dir * size * 0.5f
        val tailX = cx - dir * size * 0.5f
        val headX = cx + dir * size * 0.08f
        arrowPath.reset()
        arrowPath.moveTo(tipX, cy)
        arrowPath.lineTo(headX, cy - size * 0.42f)
        arrowPath.lineTo(headX, cy - size * 0.18f)
        arrowPath.lineTo(tailX, cy - size * 0.18f)
        arrowPath.lineTo(tailX, cy + size * 0.18f)
        arrowPath.lineTo(headX, cy + size * 0.18f)
        arrowPath.lineTo(headX, cy + size * 0.42f)
        arrowPath.close()
        fillPaint.color = colorFor(side, BlinkerBsm.COLOR_BLINKER_ON)
        fillPaint.alpha = when (side) {
            BlinkerBsm.Side.ON -> 255
            BlinkerBsm.Side.OFF -> ALPHA_OFF
            BlinkerBsm.Side.UNKNOWN -> ALPHA_UNKNOWN
        }
        canvas.drawPath(arrowPath, fillPaint)
        fillPaint.alpha = 255
        if (side == BlinkerBsm.Side.UNKNOWN) {
            drawUnknown(canvas, cx, cy, size)
        }
    }

    /** BSM: mirror-outline rounded rect, amber dot when a
     *  vehicle is in that blind spot, side label under it. */
    private fun drawBsm(
        canvas: Canvas, cx: Float, cy: Float, size: Float,
        label: String, side: BlinkerBsm.Side
    ) {
        val w = size * 0.92f
        val h = size * 0.56f
        scratch.set(cx - w / 2f, cy - h / 2f - size * 0.18f,
            cx + w / 2f, cy + h / 2f - size * 0.18f)
        strokePaint.color = colorFor(side, BlinkerBsm.COLOR_BSM_ON)
        strokePaint.strokeWidth = maxOf(1.5f, size * 0.07f)
        strokePaint.alpha = when (side) {
            BlinkerBsm.Side.ON -> 255
            BlinkerBsm.Side.OFF -> ALPHA_OFF_STROKE
            BlinkerBsm.Side.UNKNOWN -> ALPHA_UNKNOWN
        }
        canvas.drawRoundRect(
            scratch, h * 0.32f, h * 0.32f, strokePaint
        )
        strokePaint.alpha = 255
        if (side == BlinkerBsm.Side.ON) {
            fillPaint.color = BlinkerBsm.COLOR_BSM_ON
            fillPaint.alpha = 255
            canvas.drawCircle(
                cx, scratch.centerY(), size * 0.16f, fillPaint
            )
        } else if (side == BlinkerBsm.Side.UNKNOWN) {
            drawUnknown(canvas, cx, scratch.centerY(), size * 0.8f)
        }
        labelPaint.color = colorFor(side, BlinkerBsm.COLOR_BSM_ON)
        labelPaint.alpha = if (side == BlinkerBsm.Side.ON) {
            255
        } else {
            ALPHA_OFF_LABEL
        }
        labelPaint.textSize = size * 0.36f
        canvas.drawText(
            "BSM $label", cx, cy + size * 0.48f, labelPaint
        )
        labelPaint.alpha = 255
    }

    private fun drawUnknown(
        canvas: Canvas, cx: Float, cy: Float, size: Float
    ) {
        labelPaint.color = BlinkerBsm.COLOR_UNKNOWN
        labelPaint.alpha = 255
        labelPaint.textSize = size * 0.62f
        labelPaint.getFontMetrics(fontMetrics)
        val fm = fontMetrics
        canvas.drawText(
            "?", cx, cy - (fm.ascent + fm.descent) / 2f, labelPaint
        )
    }
}

/**
 * Phone HUD pill hosting [BlinkerBsmPainter]; hidden (GONE)
 * when the shared state is null (toggle off / stale / none).
 */
class BlinkerBsmView(context: Context) : View(context) {

    private val painter = BlinkerBsmPainter()
    private var state: BlinkerBsm.State? = null
    private val rect = RectF()

    init {
        visibility = GONE
    }

    fun setState(newState: BlinkerBsm.State?) {
        if (newState == state) return
        state = newState
        visibility = if (newState == null) GONE else VISIBLE
        contentDescription =
            newState?.let { BlinkerBsm.describe(it) }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val s = state ?: return
        // Inset by half the border stroke so it is not clipped.
        val inset = maxOf(
            1f, kotlin.math.ceil(
                maxOf(1.5f, height * 0.035f) * 0.5f
            )
        )
        if (width <= inset * 2 || height <= inset * 2) return
        rect.set(inset, inset, width - inset, height - inset)
        painter.draw(canvas, rect, s)
    }
}
