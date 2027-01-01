package com.parampilot.auto

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/**
 * v7 car-screen action/row icons, drawn as clean line art
 * (no emoji, no tofu glyphs). One small canvas view per
 * circle; static drawing, zero allocation in onDraw.
 */
class CarActionIconView(
    context: Context,
    private val iconId: CarIconId
) : View(context) {

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val rect = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val def = (48 * resources.displayMetrics.density).toInt()
        setMeasuredDimension(
            resolveSize(def, widthMeasureSpec),
            resolveSize(def, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) / 2f
        // Circle backdrop (v7 dark disc, hairline ring).
        fill.color = 0xFF16202B.toInt()
        canvas.drawCircle(cx, cy, r - 1f, fill)
        // Refresh is the one tappable circle: teal ring
        // distinguishes it from status-only circles.
        stroke.color = if (iconId == CarIconId.REFRESH)
            0xFF2DD4BF.toInt() else 0xFF334155.toInt()
        stroke.strokeWidth = r * 0.035f
        canvas.drawCircle(cx, cy, r - stroke.strokeWidth / 2f, stroke)

        val u = r / 32f // design unit, icon box ~64
        stroke.strokeWidth = 3.2f * u
        when (iconId) {
            CarIconId.CLIMATE -> {
                stroke.color = 0xFF94A3B8.toInt()
                for (i in 0 until 4) {
                    val a = Math.toRadians(45.0 * i)
                    val dx = (cos(a) * 15.0 * u).toFloat()
                    val dy = (sin(a) * 15.0 * u).toFloat()
                    canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, stroke)
                }
            }
            CarIconId.LOCK -> {
                stroke.color = 0xFF2DD4BF.toInt()
                rect.set(cx - 9f * u, cy - 16f * u, cx + 9f * u, cy + 1f * u)
                canvas.drawArc(rect, 180f, 180f, false, stroke)
                stroke.color = 0xFFF8FAFC.toInt()
                rect.set(cx - 13f * u, cy - 1f * u, cx + 13f * u, cy + 16f * u)
                canvas.drawRoundRect(rect, 3f * u, 3f * u, stroke)
                fill.color = 0xFF2DD4BF.toInt()
                canvas.drawCircle(cx, cy + 7f * u, 2.6f * u, fill)
            }
            CarIconId.DOORS -> {
                stroke.color = 0xFFF8FAFC.toInt()
                rect.set(cx - 11f * u, cy - 16f * u, cx + 11f * u, cy + 16f * u)
                canvas.drawRoundRect(rect, 2f * u, 2f * u, stroke)
                stroke.color = 0xFF64748B.toInt()
                stroke.strokeWidth = 2f * u
                canvas.drawLine(cx, cy - 16f * u, cx, cy + 16f * u, stroke)
                fill.color = 0xFFF8FAFC.toInt()
                canvas.drawCircle(cx + 6f * u, cy, 2.2f * u, fill)
            }
            CarIconId.REFRESH -> {
                stroke.color = 0xFFF8FAFC.toInt()
                rect.set(cx - 14f * u, cy - 14f * u, cx + 14f * u, cy + 14f * u)
                canvas.drawArc(rect, -55f, 290f, false, stroke)
                fill.color = 0xFF2DD4BF.toInt()
                path.reset()
                path.moveTo(cx + 16f * u, cy - 17f * u)
                path.lineTo(cx + 5f * u, cy - 13f * u)
                path.lineTo(cx + 13f * u, cy - 5f * u)
                path.close()
                canvas.drawPath(path, fill)
            }
            CarIconId.SERVICE -> {
                stroke.color = 0xFFF59E0B.toInt()
                canvas.drawLine(cx - 10f * u, cy + 12f * u, cx + 7f * u, cy - 5f * u, stroke)
                canvas.drawLine(cx + 10f * u, cy + 12f * u, cx - 7f * u, cy - 5f * u, stroke)
                fill.color = 0xFFF59E0B.toInt()
                canvas.drawCircle(cx + 10f * u, cy - 9f * u, 3.4f * u, fill)
                canvas.drawCircle(cx - 10f * u, cy - 9f * u, 3.4f * u, fill)
            }
            CarIconId.FUEL -> {
                stroke.color = 0xFFF59E0B.toInt()
                rect.set(cx - 11f * u, cy - 15f * u, cx + 6f * u, cy + 15f * u)
                canvas.drawRoundRect(rect, 2f * u, 2f * u, stroke)
                canvas.drawLine(cx + 6f * u, cy - 8f * u, cx + 13f * u, cy - 14f * u, stroke)
                canvas.drawLine(cx + 13f * u, cy - 14f * u, cx + 13f * u, cy + 8f * u, stroke)
                fill.color = 0xFFF59E0B.toInt()
                canvas.drawCircle(cx - 2.5f * u, cy + 6f * u, 3f * u, fill)
            }
            CarIconId.RANGE -> {
                stroke.color = 0xFF2DD4BF.toInt()
                rect.set(cx - 15f * u, cy - 15f * u, cx + 15f * u, cy + 15f * u)
                canvas.drawArc(rect, 150f, 240f, false, stroke)
                canvas.drawLine(cx, cy + 4f * u, cx + 9f * u, cy - 8f * u, stroke)
                fill.color = 0xFF2DD4BF.toInt()
                canvas.drawCircle(cx, cy + 4f * u, 2.6f * u, fill)
            }
            CarIconId.TIRES -> {
                stroke.color = 0xFFF8FAFC.toInt()
                canvas.drawCircle(cx, cy, 14f * u, stroke)
                canvas.drawCircle(cx, cy, 6f * u, stroke)
                fill.color = 0xFF94A3B8.toInt()
                canvas.drawCircle(cx, cy, 2.4f * u, fill)
            }
            CarIconId.TELEMETRY -> {
                stroke.color = 0xFF38BDF8.toInt()
                path.reset()
                path.moveTo(cx, cy - 13f * u)
                path.lineTo(cx + 11f * u, cy)
                path.lineTo(cx, cy + 13f * u)
                path.lineTo(cx - 11f * u, cy)
                path.close()
                canvas.drawPath(path, stroke)
                fill.color = 0xFF38BDF8.toInt()
                canvas.drawCircle(cx, cy, 2.4f * u, fill)
            }
        }
    }
}
