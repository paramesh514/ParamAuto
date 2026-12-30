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
 * gated by the Param Connect (beta) toggle. Null fields stay honest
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

    /** Phone corner badge slot size (dp), shared with the
     *  bottom-HUD suppression check in MainActivity. The 64dp slot
     *  hosts 40dp idle / 52dp signal / 54dp BSM discs plus the 1.18x
     *  BSM expanding halo ring without clipping at view bounds. */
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

    // Dash colors (Paramesh): yellow turn arrow, red BSM car,
    // plus token-backed aliases preserved for existing callers.
    const val COLOR_BLINKER_ON = 0xFFFFC400.toInt() // yellow
    const val COLOR_BSM_ON = 0xFFE53935.toInt() // red
    const val COLOR_OFF = HudTokens.IDLE_GLYPH_WHITE
    const val COLOR_UNKNOWN = 0xFF9AA0A6.toInt()
    const val COLOR_BADGE_BG = HudTokens.SURFACE_ARMED_IDLE
    const val COLOR_BADGE_BORDER = HudTokens.BORDER_ARMED_IDLE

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

    /** Signal blink cadence: 500 ms ON / 500 ms OFF (1 Hz).
     *  Both sides share the phase (hazard reads as hazard,
     *  never alternating confusion). */
    const val SIGNAL_BLINK_PERIOD_MS = 1_000L
    const val SIGNAL_BLINK_LIT_MS = 500L

    /** Urgent BSM blink cadence: 300 ms ON / 200 ms OFF (2 Hz). */
    const val BSM_BLINK_PERIOD_MS = 500L
    const val BSM_BLINK_LIT_MS = 300L

    /** Legacy signal-cadence constants preserved for callers. */
    const val BLINK_PERIOD_MS = SIGNAL_BLINK_PERIOD_MS
    const val BLINK_LIT_MS = SIGNAL_BLINK_LIT_MS

    fun visualState(state: State, left: Boolean): HudTokens.BadgeVisualState =
        when {
            state.bsm(left) == Side.ON -> HudTokens.BadgeVisualState.BSM
            state.blinker(left) == Side.ON -> HudTokens.BadgeVisualState.SIGNAL
            else -> HudTokens.BadgeVisualState.IDLE
        }

    fun blinkLit(nowMs: Long, focus: CornerFocus): Boolean = when (focus) {
        CornerFocus.BSM ->
            Math.floorMod(nowMs, BSM_BLINK_PERIOD_MS) < BSM_BLINK_LIT_MS
        CornerFocus.SIGNAL ->
            Math.floorMod(nowMs, SIGNAL_BLINK_PERIOD_MS) < SIGNAL_BLINK_LIT_MS
    }

    fun blinkLit(nowMs: Long): Boolean =
        blinkLit(nowMs, CornerFocus.SIGNAL)

    /** 0f..1f progress through the lit phase of BSM for the expanding halo. */
    fun bsmHaloProgress(nowMs: Long): Float {
        val phase = Math.floorMod(nowMs, BSM_BLINK_PERIOD_MS)
        return if (phase < BSM_BLINK_LIT_MS) {
            phase.toFloat() / BSM_BLINK_LIT_MS.toFloat()
        } else {
            0f
        }
    }

    /** True when this side has an ON glyph that must blink
     *  (drives the phone view's invalidate loop). */
    fun sideBlinking(state: State, left: Boolean): Boolean =
        state.blinker(left) == Side.ON ||
            state.bsm(left) == Side.ON

    fun anyBlinking(state: State?): Boolean =
        state != null &&
            (sideBlinking(state, true) ||
                sideBlinking(state, false))

    /** Phone BSM lit-phase frame cadence (~30 fps) for the expanding halo. */
    const val BSM_HALO_FRAME_MS = 33L

    /** Ms until the next blink phase edge for [focus], at least 1. */
    fun nextPhaseDelayMs(nowMs: Long, focus: CornerFocus): Long {
        val period = if (focus == CornerFocus.BSM) BSM_BLINK_PERIOD_MS
            else SIGNAL_BLINK_PERIOD_MS
        val litMs = if (focus == CornerFocus.BSM) BSM_BLINK_LIT_MS
            else SIGNAL_BLINK_LIT_MS
        val phase = Math.floorMod(nowMs, period)
        return if (phase < litMs) {
            litMs - phase
        } else {
            period - phase
        }.coerceAtLeast(1L)
    }

    /** Ms until the next blink phase edge for one badge side. */
    fun nextPhaseDelayMs(nowMs: Long, state: State, left: Boolean): Long =
        nextPhaseDelayMs(nowMs, cornerFocus(state.bsm(left)))

    /**
     * Ms until the next phone-view invalidation for one badge side:
     * ticks at ~30 fps ([BSM_HALO_FRAME_MS]) clamped to the lit->dark edge
     * while BSM is actively lit so the expanding halo animates smoothly,
     * and aligns to phase edges during BSM dark phase and SIGNAL.
     */
    fun nextInvalidationDelayMs(
        nowMs: Long,
        state: State,
        left: Boolean
    ): Long {
        val focus = cornerFocus(state.bsm(left))
        val phaseDelay = nextPhaseDelayMs(nowMs, focus)
        return if (focus == CornerFocus.BSM && blinkLit(nowMs, focus)) {
            minOf(BSM_HALO_FRAME_MS, phaseDelay)
        } else {
            phaseDelay
        }
    }

    /** Ms until the next signal blink phase edge (lit->dark at
     *  500 ms, dark->lit at 1000 ms), at least 1. */
    fun nextPhaseDelayMs(nowMs: Long): Long =
        nextPhaseDelayMs(nowMs, CornerFocus.SIGNAL)
}

/**
 * Stateful corner-badge painter. NOT thread-safe by design: each
 * surface owns one instance on its own thread. Allocation-free
 * per draw for the car render loop.
 */
class BlinkerBsmPainter {

    internal companion object {
        const val ALPHA_IDLE_GLYPH = 180 // dim (~71%) clearly visible off-state, matches HudTokens.IDLE_GLYPH_WHITE
        const val ALPHA_BLINK_OFF = 64
        const val ALPHA_SIGNAL_BSM_LIT = 95
        const val COLOR_CABIN_ACTIVE = 0xFF991B1B.toInt()
        const val COLOR_CABIN_IDLE = 0xFF0F141A.toInt()
        const val COLOR_CABIN_SIGNAL_LIT = 0xFFEAB308.toInt()
        const val COLOR_SIGNAL_ARROW_DARK = 0xFF111827.toInt()
        const val COLOR_WHITE = 0xFFF8FAFC.toInt()
        const val ALPHA_UNKNOWN = 120
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val arrowPath = Path()
    private val fontMetrics = Paint.FontMetrics()
    private val scratch = RectF()
    private val radarRect = RectF()

    /**
     * Draw one circular corner badge into square [rect] (car-default
     * overload preserved for existing callers).
     */
    fun drawCorner(
        canvas: Canvas, rect: RectF, left: Boolean,
        state: BlinkerBsm.State, nowMs: Long
    ) {
        val minDim = minOf(rect.width(), rect.height())
        val formFactor = if (minDim <= 60f) {
            HudTokens.FormFactor.CAR_COMPACT
        } else {
            HudTokens.FormFactor.CAR_FULL
        }
        drawCorner(canvas, rect, left, state, nowMs, formFactor)
    }

    /**
     * Draw one circular corner badge into square [rect]:
     * [left] picks the side's signal+BSM pair. BSM on =
     * priority: red blinking car + radar waves ONLY, arrow suppressed.
     * Signal alone = amber blinking arrow + small dim BSM car.
     * Idle = compact translucent 46% disc with dim (~71% / alpha 180)
     * clearly visible outline glyphs. Allocation-free per frame.
     */
    fun drawCorner(
        canvas: Canvas, rect: RectF, left: Boolean,
        state: BlinkerBsm.State, nowMs: Long,
        formFactor: HudTokens.FormFactor
    ) {
        val blinker = state.blinker(left)
        val bsm = state.bsm(left)
        val cx = rect.centerX()
        val cy = rect.centerY()
        val slotR = minOf(rect.width(), rect.height()) / 2f
        val visualState = BlinkerBsm.visualState(state, left)
        val focus = BlinkerBsm.cornerFocus(bsm)
        val lit = BlinkerBsm.blinkLit(nowMs, focus)
        val baseR = slotR * HudTokens.badgeDrawRadiusRatio(formFactor, visualState)

        when (visualState) {
            HudTokens.BadgeVisualState.BSM ->
                drawBsmBadge(canvas, cx, cy, baseR, slotR, left, lit, nowMs, formFactor)

            HudTokens.BadgeVisualState.SIGNAL ->
                drawSignalBadge(canvas, cx, cy, baseR, slotR, left, bsm, lit, formFactor)

            HudTokens.BadgeVisualState.IDLE,
            HudTokens.BadgeVisualState.OFF ->
                drawIdleBadge(canvas, cx, cy, baseR, left, blinker, bsm)
        }
    }

    private fun drawBsmBadge(
        canvas: Canvas, cx: Float, cy: Float, r: Float, slotR: Float,
        left: Boolean, lit: Boolean, nowMs: Long,
        formFactor: HudTokens.FormFactor
    ) {
        if (lit) {
            // Tinted outer glow + expanding halo ring (1.0 -> 1.18x).
            // Clamp to view slot on Phone (accounting for stroke half-width)
            // so it never clips; Car canvas has margin around the slot.
            val haloProgress = BlinkerBsm.bsmHaloProgress(nowMs)
            val haloStrokeW = maxOf(1.5f, r * 0.08f)
            val rawHaloR = r * (1.05f + 0.13f * haloProgress)
            val rawGlowR = r * 1.10f
            val haloR = if (formFactor == HudTokens.FormFactor.PHONE) {
                minOf(rawHaloR, (slotR - haloStrokeW / 2f).coerceAtLeast(r))
            } else rawHaloR
            val glowR = if (formFactor == HudTokens.FormFactor.PHONE) {
                minOf(rawGlowR, slotR)
            } else rawGlowR
            glowPaint.color = HudTokens.GLOW_ALERT_RED
            canvas.drawCircle(cx, cy, glowR, glowPaint)
            strokePaint.color = HudTokens.HALO_ALERT_RED
            strokePaint.alpha = ((1f - haloProgress * 0.55f) * 190f).toInt()
            strokePaint.strokeWidth = haloStrokeW
            canvas.drawCircle(cx, cy, haloR, strokePaint)
        }
        fillPaint.color = if (lit) HudTokens.SURFACE_ALERT_RED
            else HudTokens.SURFACE_ALERT_RED_DIM
        canvas.drawCircle(cx, cy, r, fillPaint)
        strokePaint.color = HudTokens.BORDER_ALERT_RED
        strokePaint.alpha = if (lit) 217 else 90
        strokePaint.strokeWidth = maxOf(2f, r * 0.08f)
        canvas.drawCircle(cx, cy, r - strokePaint.strokeWidth / 2f, strokePaint)
        strokePaint.alpha = 255
        fillPaint.alpha = 255
        // BSM wins: crisp white car + radar arcs only, yellow arrow suppressed.
        drawBsmActive(canvas, cx, cy, r, left, lit)
    }

    private fun drawSignalBadge(
        canvas: Canvas, cx: Float, cy: Float, baseR: Float, slotR: Float,
        left: Boolean, bsm: BlinkerBsm.Side, lit: Boolean,
        formFactor: HudTokens.FormFactor
    ) {
        val rawPulseR = if (lit) baseR * 1.08f else baseR
        val pulseR = if (formFactor == HudTokens.FormFactor.PHONE) {
            minOf(rawPulseR, slotR)
        } else rawPulseR
        if (lit) {
            val rawGlowR = pulseR * 1.08f
            val glowR = if (formFactor == HudTokens.FormFactor.PHONE) {
                minOf(rawGlowR, slotR)
            } else rawGlowR
            glowPaint.color = HudTokens.GLOW_ALERT_AMBER
            canvas.drawCircle(cx, cy, glowR, glowPaint)
        }
        fillPaint.color = if (lit) HudTokens.SURFACE_ALERT_AMBER
            else HudTokens.SURFACE_ALERT_AMBER_DIM
        canvas.drawCircle(cx, cy, pulseR, fillPaint)
        strokePaint.color = HudTokens.BORDER_ALERT_AMBER
        strokePaint.alpha = if (lit) 217 else 90
        strokePaint.strokeWidth = maxOf(2f, pulseR * 0.08f)
        canvas.drawCircle(cx, cy, pulseR - strokePaint.strokeWidth / 2f, strokePaint)
        strokePaint.alpha = 255
        fillPaint.alpha = 255
        drawSignalArrow(canvas, cx, cy - pulseR * 0.14f, pulseR * 1.02f, left, lit)
        drawSignalSecondaryBsm(canvas, cx, cy + pulseR * 0.48f, pulseR * 0.46f, bsm, lit)
    }

    private fun drawIdleBadge(
        canvas: Canvas, cx: Float, cy: Float, r: Float,
        left: Boolean, blinker: BlinkerBsm.Side, bsm: BlinkerBsm.Side
    ) {
        // Soft key shadow under compact 46% translucent idle disc.
        glowPaint.color = HudTokens.SHADOW_ARMED_IDLE
        canvas.drawCircle(cx, cy + maxOf(1f, r * 0.06f), r, glowPaint)
        fillPaint.color = HudTokens.SURFACE_ARMED_IDLE
        canvas.drawCircle(cx, cy, r, fillPaint)
        strokePaint.color = HudTokens.BORDER_ARMED_IDLE
        strokePaint.strokeWidth = maxOf(1f, r * 0.05f)
        canvas.drawCircle(cx, cy, r - strokePaint.strokeWidth / 2f, strokePaint)
        fillPaint.alpha = 255
        strokePaint.alpha = 255
        drawIdleArrow(canvas, cx, cy - r * 0.24f, r * 0.84f, left, blinker)
        drawIdleBsmSubtle(canvas, cx, cy + r * 0.44f, r * 0.48f, bsm)
    }

    private fun buildArrowPath(cx: Float, cy: Float, size: Float, left: Boolean) {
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
    }

    private fun drawSignalArrow(
        canvas: Canvas, cx: Float, cy: Float, size: Float,
        left: Boolean, lit: Boolean
    ) {
        buildArrowPath(cx, cy, size, left)
        fillPaint.color = if (lit) COLOR_SIGNAL_ARROW_DARK else BlinkerBsm.COLOR_BLINKER_ON
        fillPaint.alpha = if (lit) 255 else ALPHA_BLINK_OFF
        canvas.drawPath(arrowPath, fillPaint)
        fillPaint.alpha = 255
    }

    private fun drawIdleArrow(
        canvas: Canvas, cx: Float, cy: Float, size: Float,
        left: Boolean, side: BlinkerBsm.Side
    ) {
        buildArrowPath(cx, cy, size, left)
        strokePaint.color = COLOR_WHITE
        strokePaint.alpha = if (side == BlinkerBsm.Side.UNKNOWN) ALPHA_UNKNOWN
            else ALPHA_IDLE_GLYPH
        strokePaint.strokeWidth = maxOf(1.2f, size * 0.08f)
        canvas.drawPath(arrowPath, strokePaint)
        strokePaint.alpha = 255
        if (side == BlinkerBsm.Side.UNKNOWN) {
            drawUnknown(canvas, cx, cy, size * 0.85f)
        }
    }

    /** Active BSM: crisp white car + blind-spot radar arcs on the outer side. */
    private fun drawBsmActive(
        canvas: Canvas, cx: Float, cy: Float, r: Float,
        left: Boolean, lit: Boolean
    ) {
        val alpha = if (lit) 255 else ALPHA_BLINK_OFF
        val carSize = r * 1.05f
        val carShiftX = if (left) r * 0.14f else -r * 0.14f
        val carCx = cx + carShiftX
        val carCy = cy - r * 0.14f
        drawCarGlyph(canvas, carCx, carCy, carSize, COLOR_WHITE, alpha, COLOR_CABIN_ACTIVE)

        // Blind-spot radar arcs radiating toward the threatened side.
        val radarX = carCx + (if (left) -carSize * 0.28f else carSize * 0.28f)
        val startAngle = if (left) 135f else -45f
        strokePaint.color = COLOR_WHITE
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = maxOf(1.6f, r * 0.075f)
        val arcR1 = carSize * 0.22f
        val arcR2 = carSize * 0.40f
        radarRect.set(radarX - arcR1, carCy - arcR1, radarX + arcR1, carCy + arcR1)
        canvas.drawArc(radarRect, startAngle, 90f, false, strokePaint)
        radarRect.set(radarX - arcR2, carCy - arcR2, radarX + arcR2, carCy + arcR2)
        canvas.drawArc(radarRect, startAngle, 90f, false, strokePaint)
        strokePaint.alpha = 255

        labelPaint.color = COLOR_WHITE
        labelPaint.alpha = alpha
        labelPaint.textSize = r * 0.34f
        canvas.drawText(
            if (left) "BSM L" else "BSM R",
            cx, cy + r * 0.66f, labelPaint
        )
        labelPaint.alpha = 255
    }

    /**
     * Secondary BSM car glyph during active SIGNAL state: stays dark-tinted
     * on the lit amber disc (with an amber window cutout instead of double-
     * darkening) and dims softly on the dark phase (never flashes white).
     */
    private fun drawSignalSecondaryBsm(
        canvas: Canvas, cx: Float, cy: Float, size: Float,
        side: BlinkerBsm.Side, lit: Boolean
    ) {
        val bodyAlpha = if (lit) ALPHA_SIGNAL_BSM_LIT else ALPHA_BLINK_OFF
        val cabinColor = if (lit) COLOR_CABIN_SIGNAL_LIT else HudTokens.SURFACE_ALERT_AMBER_DIM
        val cabinAlpha = if (lit) 220 else ALPHA_BLINK_OFF
        drawCarGlyph(
            canvas, cx, cy, size,
            COLOR_SIGNAL_ARROW_DARK, bodyAlpha,
            cabinColor, cabinAlpha
        )
        if (side == BlinkerBsm.Side.UNKNOWN) {
            drawUnknown(canvas, cx, cy, size * 0.9f)
        }
    }

    private fun drawIdleBsmSubtle(
        canvas: Canvas, cx: Float, cy: Float, size: Float,
        side: BlinkerBsm.Side
    ) {
        val alpha = if (side == BlinkerBsm.Side.UNKNOWN) ALPHA_UNKNOWN
            else ALPHA_IDLE_GLYPH
        drawCarGlyph(canvas, cx, cy, size, COLOR_WHITE, alpha, COLOR_CABIN_IDLE, alpha)
        if (side == BlinkerBsm.Side.UNKNOWN) {
            drawUnknown(canvas, cx, cy, size * 0.9f)
        }
    }

    /** Top-down car glyph: body, cabin, four wheels. */
    private fun drawCarGlyph(
        canvas: Canvas, cx: Float, cy: Float, size: Float,
        color: Int, alpha: Int, cabinColor: Int, cabinAlpha: Int = alpha
    ) {
        val w = size * 0.52f
        val h = size * 0.86f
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
        scratch.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        canvas.drawRoundRect(scratch, w * 0.34f, w * 0.34f, fillPaint)
        fillPaint.color = cabinColor
        fillPaint.alpha = cabinAlpha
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
            if (windowVisibility != VISIBLE) return
            val s = state ?: return
            if (!BlinkerBsm.sideBlinking(s, left)) return
            invalidate()
            postDelayed(
                this,
                BlinkerBsm.nextInvalidationDelayMs(
                    System.currentTimeMillis(), s, left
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
                BlinkerBsm.nextInvalidationDelayMs(
                    System.currentTimeMillis(), s, left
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
        val prevVisual = state?.let { BlinkerBsm.visualState(it, left) }
        val nextVisual = newState?.let { BlinkerBsm.visualState(it, left) }
        state = newState
        visibility = if (newState == null) GONE else VISIBLE
        // Polite live region only on active BSM/Signal state transitions.
        val alertChanged = prevVisual != nextVisual &&
            (nextVisual == HudTokens.BadgeVisualState.BSM ||
                nextVisual == HudTokens.BadgeVisualState.SIGNAL)
        accessibilityLiveRegion = if (alertChanged) {
            ACCESSIBILITY_LIVE_REGION_POLITE
        } else {
            ACCESSIBILITY_LIVE_REGION_NONE
        }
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
        if (width <= 0 || height <= 0) return
        // Use the full 64dp slot: badgeDrawRadiusRatio already insets the
        // idle/signal/BSM discs so the expanding BSM halo fits unclipped.
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        painter.drawCorner(
            canvas, rect, left, s,
            System.currentTimeMillis(),
            HudTokens.FormFactor.PHONE
        )
    }
}
