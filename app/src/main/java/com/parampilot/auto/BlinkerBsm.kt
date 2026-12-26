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
 * unknown ("?"), stale state hides the badges entirely — never
 * a fabricated off/clear. Style (Paramesh, 2026-12-26):
 * yellow blinking turn arrow; red blinking car for BSM.
 * Blink phase is local (watcher poll cannot carry lamp
 * phase) and runs only while that side is ON and fresh —
 * off/unknown/stale never blink.
 *
 * Placement (Paramesh correction, 2026-12-26, red circles on
 * the phone render): one circular badge per top corner —
 * left corner = left signal + BSM L, right corner = right
 * signal + BSM R — NOT a bottom pill. Blind spot is priority:
 * BSM on that side shows the red blinking car ONLY (yellow
 * arrow suppressed that side, even if signal also on);
 * signal alone gets the large yellow blinking arrow with a
 * small dim BSM car glyph.
 *
 * This object is stateless; drawing state lives in
 * [BlinkerBsmPainter], one instance per surface thread (phone
 * UI thread vs car render thread must never share Paint/Path).
 */
object BlinkerBsm {

    /** Phone corner badge size (dp), shared with the
     *  bottom-HUD suppression check in MainActivity. */
    const val BADGE_SIZE_DP = 64

    /** Tri-state per side: watcher true/false/null. */
    enum class Side { ON, OFF, UNKNOWN }

    data class State(
        val blinkerLeft: Side,
        val blinkerRight: Side,
        val bsmLeft: Side,
        val bsmRight: Side
    ) {
        fun blinker(left: Boolean): Side =
            if (left) blinkerLeft else blinkerRight
        fun bsm(left: Boolean): Side =
            if (left) bsmLeft else bsmRight
    }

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

    // Dash colors (Paramesh): yellow turn arrow, red BSM
    // car, muted grey off, hollow "?" unknown.
    const val COLOR_BLINKER_ON = 0xFFFFC400.toInt() // yellow
    const val COLOR_BSM_ON = 0xFFE53935.toInt() // red
    const val COLOR_OFF = 0xFF5F6368.toInt()
    const val COLOR_UNKNOWN = 0xFF9AA0A6.toInt()
    const val COLOR_BADGE_BG = 0xCC202124.toInt()
    const val COLOR_BADGE_BORDER = 0xFF3C4043.toInt()

    private fun sideWord(s: Side): String = when (s) {
        Side.ON -> "on"
        Side.OFF -> "off"
        Side.UNKNOWN -> "unknown"
    }

    /** Per-side accessibility summary for one corner badge. */
    fun describeSide(state: State, left: Boolean): String {
        val side = if (left) "Left" else "Right"
        return "$side blinker ${sideWord(state.blinker(left))}, " +
            "$side blind spot ${sideWord(state.bsm(left))}"
    }

    /** Which glyph dominates a corner badge. Blind spot is
     *  priority (Paramesh): BSM on wins over the signal on
     *  the same side; otherwise the signal is primary. */
    enum class CornerFocus { BSM, SIGNAL }

    fun cornerFocus(bsm: Side): CornerFocus =
        if (bsm == Side.ON) CornerFocus.BSM
        else CornerFocus.SIGNAL

    /**
     * Phone corner-badge top (px): below the search stack AND
     * the turn/comma banner, whichever ends lower, plus [gapPx];
     * [defaultTopPx] when neither is on screen. Pure so the
     * never-cover-search/banner rule is unit-testable.
     */
    fun cornerTopPx(
        searchBottomPx: Int, bannerBottomPx: Int,
        defaultTopPx: Int, gapPx: Int
    ): Int {
        val occupied = maxOf(searchBottomPx, bannerBottomPx)
        return if (occupied > 0) occupied + gapPx
        else defaultTopPx
    }

    /** Blink phase for ON glyphs: 1 s period, lit 600 ms.
     *  Both sides share the phase (hazard reads as hazard,
     *  never alternating confusion). */
    const val BLINK_PERIOD_MS = 1_000L
    const val BLINK_LIT_MS = 600L

    fun blinkLit(nowMs: Long): Boolean =
        Math.floorMod(nowMs, BLINK_PERIOD_MS) < BLINK_LIT_MS

    /** True when this side has an ON glyph that must blink
     *  (drives the phone view's invalidate loop). */
    fun sideBlinking(state: State, left: Boolean): Boolean =
        state.blinker(left) == Side.ON ||
            state.bsm(left) == Side.ON

    fun anyBlinking(state: State?): Boolean =
        state != null &&
            (sideBlinking(state, true) ||
                sideBlinking(state, false))

    /** Ms until the next blink phase edge (lit->dark at
     *  600 ms, dark->lit at 1000 ms), at least 1. */
    fun nextPhaseDelayMs(nowMs: Long): Long {
        val phase = Math.floorMod(nowMs, BLINK_PERIOD_MS)
        return if (phase < BLINK_LIT_MS) {
            BLINK_LIT_MS - phase
        } else {
            BLINK_PERIOD_MS - phase
        }.coerceAtLeast(1L)
    }
}

/**
 * Stateful corner-badge painter. NOT thread-safe by design: each
 * surface owns one instance on its own thread. Allocation-free
 * per draw for the car render loop.
 */
class BlinkerBsmPainter {

    private companion object {
        const val ALPHA_OFF = 110
        const val ALPHA_BLINK_OFF = 35
        const val COLOR_CABIN = 0xFF202124.toInt()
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
     * Draw one circular corner badge into square [rect]:
     * [left] picks the side's signal+BSM pair. BSM on =
     * priority: red blinking car ONLY, arrow suppressed.
     * Otherwise large yellow blinking arrow, small
     * dim/unknown BSM car underneath. [nowMs] drives the
     * blink phase. Sizes scale from the rect.
     */
    fun drawCorner(
        canvas: Canvas, rect: RectF, left: Boolean,
        state: BlinkerBsm.State, nowMs: Long
    ) {
        val blinker = state.blinker(left)
        val bsm = state.bsm(left)
        val cx = rect.centerX()
        val cy = rect.centerY()
        val r = minOf(rect.width(), rect.height()) / 2f
        val bsmPriority =
            BlinkerBsm.cornerFocus(bsm) ==
                BlinkerBsm.CornerFocus.BSM
        // Badge disc + ring (red/thick when BSM priority,
        // yellow when signal on, muted otherwise).
        // COLOR_BADGE_BG carries 0xCC alpha: translucent disc
        // so route shows underneath (review r6).
        fillPaint.color = BlinkerBsm.COLOR_BADGE_BG
        canvas.drawCircle(cx, cy, r, fillPaint)
        fillPaint.alpha = 255
        strokePaint.color = when {
            bsmPriority -> BlinkerBsm.COLOR_BSM_ON
            blinker == BlinkerBsm.Side.ON ->
                BlinkerBsm.COLOR_BLINKER_ON
            else -> BlinkerBsm.COLOR_BADGE_BORDER
        }
        strokePaint.alpha = 255
        strokePaint.strokeWidth = maxOf(
            1.5f, r * if (bsmPriority) 0.11f else 0.05f
        )
        canvas.drawCircle(
            cx, cy, r - strokePaint.strokeWidth / 2f, strokePaint
        )
        val lit = BlinkerBsm.blinkLit(nowMs)
        if (bsmPriority) {
            // BSM wins: red blinking car only, yellow arrow
            // suppressed this side (Paramesh).
            drawBsm(canvas, cx, cy - r * 0.10f, r * 1.15f,
                left, bsm, lit, showLabel = true)
        } else {
            drawArrow(canvas, cx, cy - r * 0.30f, r * 0.92f,
                left, blinker, lit)
            drawBsm(canvas, cx, cy + r * 0.48f, r * 0.52f,
                left, bsm, lit, showLabel = false)
        }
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
        left: Boolean, side: BlinkerBsm.Side, lit: Boolean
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
            // Yellow arrow blinks only while ON.
            BlinkerBsm.Side.ON -> if (lit) 255 else ALPHA_BLINK_OFF
            BlinkerBsm.Side.OFF -> ALPHA_OFF
            BlinkerBsm.Side.UNKNOWN -> ALPHA_UNKNOWN
        }
        canvas.drawPath(arrowPath, fillPaint)
        fillPaint.alpha = 255
        if (side == BlinkerBsm.Side.UNKNOWN) {
            drawUnknown(canvas, cx, cy, size)
        }
    }

    /** BSM: red blinking car glyph when a vehicle is in
     *  that blind spot, side label under it; dim grey car
     *  off, "?" unknown. Never blinks off/unknown. */
    private fun drawBsm(
        canvas: Canvas, cx: Float, cy: Float, size: Float,
        left: Boolean, side: BlinkerBsm.Side, lit: Boolean,
        showLabel: Boolean
    ) {
        val alpha = when (side) {
            BlinkerBsm.Side.ON ->
                if (lit) 255 else ALPHA_BLINK_OFF
            BlinkerBsm.Side.OFF -> ALPHA_OFF_STROKE
            BlinkerBsm.Side.UNKNOWN -> ALPHA_UNKNOWN
        }
        drawCarGlyph(
            canvas, cx, cy - size * 0.16f, size,
            colorFor(side, BlinkerBsm.COLOR_BSM_ON), alpha
        )
        if (side == BlinkerBsm.Side.UNKNOWN) {
            drawUnknown(canvas, cx, cy - size * 0.16f, size * 0.8f)
        }
        labelPaint.color = colorFor(side, BlinkerBsm.COLOR_BSM_ON)
        labelPaint.alpha = when (side) {
            BlinkerBsm.Side.ON -> if (lit) 255 else ALPHA_BLINK_OFF
            else -> ALPHA_OFF_LABEL
        }
        labelPaint.textSize = size * 0.34f
        // Label only in BSM-priority mode (legible size,
        // density-consistent); secondary micro-label omitted.
        if (showLabel) {
            canvas.drawText(
                if (left) "BSM L" else "BSM R",
                cx, cy + size * 0.52f, labelPaint
            )
        }
        labelPaint.alpha = 255
    }

    /** Top-down car glyph: body, cabin, four wheels. */
    private fun drawCarGlyph(
        canvas: Canvas, cx: Float, cy: Float, size: Float,
        color: Int, alpha: Int
    ) {
        val w = size * 0.52f
        val h = size * 0.86f
        // Wheels first, peeking out at the corners.
        fillPaint.color = color
        fillPaint.alpha = alpha
        val wheelW = size * 0.13f
        val wheelH = size * 0.22f
        for (i in 0 until 4) {
            val sx = if (i % 2 == 0) -1f else 1f
            val sy = if (i < 2) -1f else 1f
            val wx = cx + sx * (w / 2f + wheelW * 0.18f)
            val wy = cy + sy * h * 0.30f
            scratch.set(
                wx - wheelW / 2f, wy - wheelH / 2f,
                wx + wheelW / 2f, wy + wheelH / 2f
            )
            canvas.drawRoundRect(
                scratch, wheelW * 0.4f, wheelW * 0.4f,
                fillPaint
            )
        }
        // Body + cabin (cabin cut in badge-bg color).
        scratch.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        canvas.drawRoundRect(scratch, w * 0.34f, w * 0.34f, fillPaint)
        fillPaint.color = COLOR_CABIN
        fillPaint.alpha = 255
        scratch.set(
            cx - w * 0.27f, cy - h * 0.16f,
            cx + w * 0.27f, cy + h * 0.18f
        )
        canvas.drawRoundRect(scratch, w * 0.22f, w * 0.22f, fillPaint)
        fillPaint.alpha = 255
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
 * Phone top-corner badge hosting [BlinkerBsmPainter] for one
 * side; hidden (GONE) when the shared state is null (toggle
 * off / stale / none). Display-only: never intercepts touches
 * meant for the map/search underneath its corner.
 */
class BlinkerBsmCornerView(
    context: Context, private val left: Boolean
) : View(context) {

    private val painter = BlinkerBsmPainter()
    private var state: BlinkerBsm.State? = null
    private val rect = RectF()
    private val blinkTick = object : Runnable {
        override fun run() {
            val s = state ?: return
            if (!BlinkerBsm.sideBlinking(s, left)) return
            invalidate()
            postDelayed(
                this,
                BlinkerBsm.nextPhaseDelayMs(
                    System.currentTimeMillis()
                )
            )
        }
    }

    private fun scheduleBlink() {
        removeCallbacks(blinkTick)
        if (windowVisibility != VISIBLE) return
        val s = state ?: return
        if (BlinkerBsm.sideBlinking(s, left)) {
            postDelayed(
                blinkTick,
                BlinkerBsm.nextPhaseDelayMs(
                    System.currentTimeMillis()
                )
            )
        }
    }

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
    }

    fun setState(newState: BlinkerBsm.State?) {
        if (newState == state) return
        state = newState
        visibility = if (newState == null) GONE else VISIBLE
        contentDescription =
            newState?.let { BlinkerBsm.describeSide(it, left) }
        scheduleBlink()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scheduleBlink()
        invalidate()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            scheduleBlink()
            invalidate()
        } else {
            removeCallbacks(blinkTick)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(blinkTick)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val s = state ?: return
        val inset = maxOf(1f, height * 0.03f)
        if (width <= inset * 2 || height <= inset * 2) return
        rect.set(inset, inset, width - inset, height - inset)
        painter.drawCorner(canvas, rect, left, s,
            System.currentTimeMillis())
    }
}
