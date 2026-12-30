package com.parampilot.auto

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.roundToInt

/**
 * My RAV4 top-down card (Paramesh screenshot, 2026-12-26),
 * native canvas, phone only — Android Auto host/right-half
 * rules keep this off the car surface; shared state lives in
 * NavStateManager. Visible only when Param Connect (beta) is ON
 * (HudOverlay gates visibility; this view draws what it is
 * given and honest "?" for unknowns: TPMS not on CAN, only
 * FL belt proven, AC rear/fan undecoded).
 * Tap collapses to a one-line chip so it never traps the map.
 */
class Rav4TopDownView(
    context: Context,
    private val widthDp: Float = 176f,
    private val collapsible: Boolean = true
) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    var state: WatcherBodyState.State? = null
        set(value) {
            if (field != value) {
                field = value
                contentDescription = value?.let {
                    "My RAV4: doors " +
                        when (it.allClosed) {
                            true -> "all closed"
                            false -> "open"
                            null -> "unknown"
                        } +
                        ", lock ${it.lockState}, gear " +
                        "${it.gear ?: "unknown"}, odometer " +
                        "${it.odometerMiles ?: "unknown"} miles"
                } ?: "My RAV4 top-down view"
                invalidate()
            }
        }

    var collapsed: Boolean = false
        private set

    init {
        contentDescription = "My RAV4 top-down view"
        if (collapsible) {
            setOnClickListener {
                collapsed = !collapsed
                requestLayout()
                invalidate()
            }
        } else {
            isClickable = false
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var w = dp(widthDp).roundToInt()
        if (MeasureSpec.getMode(widthMeasureSpec) !=
            MeasureSpec.UNSPECIFIED
        ) {
            w = minOf(w, MeasureSpec.getSize(widthMeasureSpec))
        }
        var h = (w * (if (collapsed) 30f else 252f) / 176f)
            .roundToInt()
        if (MeasureSpec.getMode(heightMeasureSpec) ==
            MeasureSpec.AT_MOST
        ) {
            h = minOf(h, MeasureSpec.getSize(heightMeasureSpec))
        }
        setMeasuredDimension(w, h)
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = android.graphics.Typeface.create(
            "sans-serif-medium", android.graphics.Typeface.NORMAL
        )
    }

    private companion object {
        val NORMAL_TF: android.graphics.Typeface =
            android.graphics.Typeface.create(
                "sans-serif-medium",
                android.graphics.Typeface.NORMAL
            )
        val BOLD_TF: android.graphics.Typeface =
            android.graphics.Typeface.create(
                "sans-serif-medium",
                android.graphics.Typeface.BOLD
            )
    }

    private fun pill(
        c: Canvas, r: RectF, bg: Int, border: Int? = null
    ) {
        fill.color = bg
        c.drawRoundRect(r, r.height() / 2, r.height() / 2, fill)
        if (border != null) {
            stroke.color = border
            c.drawRoundRect(r, r.height() / 2, r.height() / 2, stroke)
        }
    }

    private fun label(
        c: Canvas, s: String, x: Float, y: Float,
        sizeDp: Float, color: Int, center: Boolean = true,
        bold: Boolean = false
    ) {
        text.textSize = dp(sizeDp)
        text.color = color
        text.textAlign =
            if (center) Paint.Align.CENTER else Paint.Align.LEFT
        text.typeface = if (bold) BOLD_TF else NORMAL_TF
        c.drawText(s, x, y, text)
    }

    override fun onDraw(canvas: Canvas) {
        val s = state ?: return
        // Draw in 176x252 design space, scaled to actual size.
        canvas.save()
        canvas.scale(
            width / dp(176f),
            height / dp(if (collapsed) 30f else 252f)
        )
        try {
            drawCard(canvas, s)
        } finally {
            canvas.restore()
        }
    }

    private fun drawCard(canvas: Canvas, s: WatcherBodyState.State) {
        val w = dp(176f)
        val now = System.currentTimeMillis()
        val stale = s.isStale(now)
        // Card
        pill(
            canvas, RectF(0f, 0f, w, dp(if (collapsed) 30f else 252f)),
            0xFFF7F3EE.toInt(), 0xFFE3DCD2.toInt()
        )
        if (collapsed) {
            label(
                canvas,
                "My RAV4 ${if (s.allClosed == true) "· closed" else ""} ▸",
                w / 2, dp(19f), 11f, 0xFF334155.toInt(), bold = true
            )
            return
        }
        val ink = 0xFF1E293B.toInt()
        val muted = 0xFF64748B.toInt()
        val green = 0xFF047857.toInt()
        val amber = 0xFFB45309.toInt()
        val red = 0xFFDC2626.toInt()

        // Doors pill + steering
        val doorsText = when (s.allClosed) {
            true -> "● All doors + hatch closed"
            false -> "● Door/hatch OPEN"
            null -> "● Doors unknown"
        }
        pill(
            canvas, RectF(dp(4f), dp(6f), dp(116f), dp(26f)),
            if (s.allClosed == false) 0xFFFEE2E2.toInt()
            else 0xFFD1FAE5.toInt()
        )
        label(
            canvas, doorsText, dp(60f), dp(19f), 8f,
            if (s.allClosed == false) red else green, bold = true
        )
        pill(
            canvas, RectF(dp(119f), dp(6f), dp(172f), dp(26f)),
            Color.WHITE, 0xFFE2E8F0.toInt()
        )
        val steer = s.steeringDeg?.let {
            "${it.roundToInt()}°"
        } ?: "?°"
        label(canvas, "◎ $steer", dp(145f), dp(19f), 10f, ink, bold = true)

        // Odometer + solar
        val odo = s.odometerMiles?.let {
            "%,d mi".format(java.util.Locale.US, it)
        } ?: "odo ?"
        label(canvas, odo, dp(54f), dp(42f), 14f, ink, bold = true)
        label(
            canvas, "☀ ${s.solarLabel ?: "?"}", dp(138f), dp(42f),
            8.5f, amber, bold = true
        )
        label(
            canvas,
            if (stale) "last known · ${s.ageLabel(now)}"
            else s.ageLabel(now),
            w / 2, dp(54f), 8f, if (stale) amber else muted
        )

        // TPMS corners: not on CAN, honest unknown.
        fun tpms(x: Float, y: Float, name: String) {
            pill(
                canvas, RectF(x, y, x + dp(38f), y + dp(24f)),
                Color.WHITE, 0xFFFDE68A.toInt()
            )
            label(canvas, "? $name", x + dp(19f), y + dp(11f), 9f, amber, bold = true)
            label(canvas, "psi", x + dp(19f), y + dp(20f), 7f, muted)
        }
        tpms(dp(4f), dp(60f), "FL")
        tpms(dp(134f), dp(60f), "FR")
        tpms(dp(4f), dp(202f), "RL")
        tpms(dp(134f), dp(202f), "RR")

        // PRND left
        val gears = listOf("P" to "park", "R" to "reverse",
            "N" to "neutral", "D" to "drive")
        gears.forEachIndexed { i, (letter, name) ->
            val cy = dp(102f + i * 22f)
            val active = s.gear?.lowercase() == name ||
                s.gear?.uppercase() == letter
            if (active) {
                fill.color = 0xFF1D4ED8.toInt()
                canvas.drawCircle(dp(18f), cy, dp(10f), fill)
            }
            label(
                canvas, letter, dp(18f), cy + dp(4f), 11f,
                if (active) Color.WHITE else muted, bold = active
            )
        }

        // Power / lock / parking right
        val power = when (s.ignition) {
            true -> "ON"; false -> "OFF"; null -> "?"
        }
        label(canvas, "⏻", dp(153f), dp(106f), 13f, muted, bold = true)
        label(canvas, power, dp(153f), dp(118f), 8f, muted, bold = true)
        val lockIcon = when (s.lockState) {
            "locked" -> "🔒"; "unlocked" -> "🔓"
            "partial" -> "⚠"; else -> "?"
        }
        label(
            canvas, lockIcon, dp(153f), dp(142f), 13f,
            if (s.lockState == "locked") green else amber
        )
        label(
            canvas, s.lockState, dp(153f), dp(154f), 7.5f,
            if (s.lockState == "locked") green else amber
        )
        val park = s.parkingBrake
        label(
            canvas, "(P)", dp(153f), dp(178f), 11f,
            if (park == true) green else muted, bold = park == true
        )
        label(
            canvas,
            when (park) { true -> "brake on"; false -> "brake off"; null -> "brake ?" },
            dp(153f), dp(190f), 7.5f, muted
        )

        // Car body top-down
        val car = RectF(dp(52f), dp(62f), dp(124f), dp(224f))
        fill.color = Color.WHITE
        canvas.drawRoundRect(car, dp(20f), dp(20f), fill)
        stroke.color = 0xFF94A3B8.toInt()
        canvas.drawRoundRect(car, dp(20f), dp(20f), stroke)
        // Windshield + rear glass
        fill.color = 0xFF1E293B.toInt()
        canvas.drawRoundRect(
            RectF(dp(58f), dp(96f), dp(118f), dp(114f)),
            dp(6f), dp(6f), fill
        )
        canvas.drawRoundRect(
            RectF(dp(58f), dp(192f), dp(118f), dp(208f)),
            dp(6f), dp(6f), fill
        )
        // Tail lights
        fill.color = red
        canvas.drawRoundRect(
            RectF(dp(56f), dp(214f), dp(72f), dp(221f)),
            dp(3f), dp(3f), fill
        )
        canvas.drawRoundRect(
            RectF(dp(104f), dp(214f), dp(120f), dp(221f)),
            dp(3f), dp(3f), fill
        )
        // Open-door markers (red edge)
        fill.color = red
        if (s.doorFl == true) canvas.drawRect(dp(50f), dp(118f), dp(54f), dp(146f), fill)
        if (s.doorFr == true) canvas.drawRect(dp(122f), dp(118f), dp(126f), dp(146f), fill)
        if (s.doorRl == true) canvas.drawRect(dp(50f), dp(152f), dp(54f), dp(180f), fill)
        if (s.doorRr == true) canvas.drawRect(dp(122f), dp(152f), dp(126f), dp(180f), fill)
        if (s.doorHatch == true) canvas.drawRect(dp(64f), dp(222f), dp(112f), dp(226f), fill)
        // Blind-spot mirror dots
        fun mirror(x: Float, occupied: Boolean?) {
            fill.color = when (occupied) {
                true -> amber; false -> 0xFF34D399.toInt()
                null -> 0xFFCBD5E1.toInt()
            }
            canvas.drawCircle(x, dp(112f), dp(4f), fill)
        }
        mirror(dp(48f), s.blindspotLeft)
        mirror(dp(128f), s.blindspotRight)

        // Seats: FL belt proven, others unknown.
        fun seat(
            x: Float, y: Float, name: String, belted: Boolean?,
            seatW: Float = 24f
        ) {
            val r = RectF(x, y, x + dp(seatW), y + dp(28f))
            fill.color = when (belted) {
                true -> 0xFF065F46.toInt()
                false -> 0xFF991B1B.toInt()
                null -> 0xFF334155.toInt()
            }
            canvas.drawRoundRect(r, dp(5f), dp(5f), fill)
            label(canvas, name, x + dp(seatW / 2), y + dp(11f), 8f, Color.WHITE, bold = true)
            label(
                canvas,
                when (belted) { true -> "belt"; false -> "NO belt"; null -> "?" },
                x + dp(seatW / 2), y + dp(22f), 7f, Color.WHITE
            )
        }
        seat(dp(60f), dp(120f), "FL",
            s.seatbeltFlUnlatched?.let { !it })
        seat(dp(92f), dp(120f), "FR", null)
        seat(dp(56f), dp(158f), "RL", null, seatW = 20f)
        seat(dp(78f), dp(158f), "RM", null, seatW = 20f)
        seat(dp(100f), dp(158f), "RR", null, seatW = 20f)

        // AC bottom
        pill(
            canvas, RectF(dp(6f), dp(228f), dp(170f), dp(246f)),
            0xFFE0F2FE.toInt(), 0xFF7DD3FC.toInt()
        )
        label(
            canvas,
            "❄ Front ${s.acDriverLabel ?: "?"} · " +
                "${s.acPassengerLabel ?: "?"} · Rear — fan ?",
            dp(88f), dp(240f), 8f, 0xFF0369A1.toInt(), bold = true
        )
    }
}
