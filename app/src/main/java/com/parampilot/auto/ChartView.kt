package com.parampilot.auto

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/**
 * Thin Canvas renderer for [ChartGeometry] (Galaxy-parity gap #17):
 * axes, the zero line, and one polyline per series segment. All
 * scaling decisions live in layer 2; this view only maps the
 * normalized points into its bounds. A single-point segment draws
 * a dot so a lone fresh sample is still visible.
 */
class ChartView(context: Context) : View(context) {

    private var geometry: ChartGeometry.Geometry? = null
    private var seriesColors: List<Int> = emptyList()
    private var axisColor: Int = 0xFF9AA0A6.toInt()
    private var zeroColor: Int = 0xFF5F6368.toInt()

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * resources.displayMetrics.density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    fun setChart(
        geometry: ChartGeometry.Geometry?,
        colors: List<Int>,
        axis: Int,
        zero: Int
    ) {
        this.geometry = geometry
        this.seriesColors = colors
        this.axisColor = axis
        this.zeroColor = zero
        contentDescription = if (geometry?.valid == true) {
            "Chart, range ${geometry.bottom} to ${geometry.top}"
        } else {
            "Chart, no data yet"
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val den = resources.displayMetrics.density
        val left = 4f * den
        val right = width - 4f * den
        val top = 6f * den
        val bottom = height - 6f * den
        if (right <= left || bottom <= top) return
        axisPaint.color = axisColor
        canvas.drawLine(left, top, left, bottom, axisPaint)
        canvas.drawLine(left, bottom, right, bottom, axisPaint)
        val geo = geometry ?: return
        if (!geo.valid) return
        fun px(x: Float) = left + x * (right - left)
        fun py(y: Float) = bottom - y * (bottom - top)
        axisPaint.color = zeroColor
        val zeroY = py(geo.zeroY.coerceIn(0f, 1f))
        canvas.drawLine(left, zeroY, right, zeroY, axisPaint)
        geo.segments.forEachIndexed { index, segments ->
            val color = seriesColors.getOrElse(index) { axisColor }
            linePaint.color = color
            dotPaint.color = color
            for (segment in segments) {
                if (segment.size == 1) {
                    val p = segment[0]
                    canvas.drawCircle(px(p.x), py(p.y), 2.5f * den, dotPaint)
                    continue
                }
                val path = Path()
                segment.forEachIndexed { i, p ->
                    if (i == 0) path.moveTo(px(p.x), py(p.y))
                    else path.lineTo(px(p.x), py(p.y))
                }
                canvas.drawPath(path, linePaint)
            }
        }
    }
}
