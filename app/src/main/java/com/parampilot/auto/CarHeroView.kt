package com.parampilot.auto

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class CarHeroView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var carKind: CarImagePolicy.Kind = CarImagePolicy.Kind.GENERIC
        set(value) {
            if (field != value) {
                field = value
                rebuildCarPaths(value)
                invalidate()
            }
        }

    var bodyColorArgb: Int = CarImagePolicy.DEFAULT_COLOR
        set(value) {
            if (field != value) {
                field = value
                updateBodyColors(value)
                invalidate()
            }
        }

    var contentLabel: String = ""
        set(value) {
            if (field != value) {
                field = value
                contentDescription = value.ifBlank { null }
            }
        }

    private val density = resources.displayMetrics.density
    private val defaultWidthPx = (DEFAULT_WIDTH_DP * density).roundToInt()
    private val maxHeightPx = (MAX_HEIGHT_DP * density).roundToInt()

    private var frontWheelX = 86f
    private var rearWheelX = 278f
    private var wheelCy = 127.5f
    private var wheelR = 24.5f

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val shadowCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wheelWellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF070C10.toInt()
    }
    private val bodyFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val bodySheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val bodyOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val creasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.0f
        strokeCap = Paint.Cap.ROUND
        color = 0x26FFFFFF
    }
    private val glassFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glassRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.85f
        strokeJoin = Paint.Join.ROUND
        color = 0x33A8DCE6
    }
    private val pillarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        strokeCap = Paint.Cap.BUTT
        color = 0xFF0F171D.toInt()
    }
    private val headlightGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.2f
        strokeJoin = Paint.Join.ROUND
        color = 0x30A6F0FF
    }
    private val headlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFEBFBFF.toInt()
    }
    private val taillightGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.0f
        strokeJoin = Paint.Join.ROUND
        color = 0x40FF3B30
    }
    private val taillightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFE63946.toInt()
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.55f
        strokeCap = Paint.Cap.ROUND
        color = 0x9ADCE9F0.toInt()
    }
    private val tirePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF141A20.toInt()
    }
    private val sidewallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f
        color = 0xFF252E37.toInt()
    }
    private val rimBarrelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF1C242C.toInt()
    }
    private val rotorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF2B3640.toInt()
    }
    private val rimRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.55f
        color = 0xFFBACAD4.toInt()
    }
    private val spokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.45f
        strokeCap = Paint.Cap.ROUND
        color = 0xFFCDE0EA.toInt()
    }
    private val hubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF141B22.toInt()
    }

    private val bodyPath = Path()
    private val glassPath = Path()
    private val pillarPath = Path()
    private val creasePath = Path()
    private val headlightPath = Path()
    private val taillightPath = Path()
    private val handlesPath = Path()

    private val glowRect = RectF(22f, 122f, 338f, 178f)
    private val shadowRect = RectF(26f, 143f, 334f, 162f)
    private val shadowCoreRect = RectF(54f, 148f, 306f, 157f)
    private val shaderMatrix = Matrix()

    init {
        setupStaticShaders()
        updateBodyColors(bodyColorArgb)
        rebuildCarPaths(carKind)
    }

    private fun setupStaticShaders() {
        val glowShader = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(0x4D14848F, 0x220E5E68, 0x0005090D),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        shaderMatrix.setScale(glowRect.width() * 0.5f, glowRect.height() * 0.5f)
        shaderMatrix.postTranslate(glowRect.centerX(), glowRect.centerY())
        glowShader.setLocalMatrix(shaderMatrix)
        glowPaint.shader = glowShader

        val shadowShader = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(0xD6000000.toInt(), 0x6E000000, 0x00000000),
            floatArrayOf(0f, 0.65f, 1f),
            Shader.TileMode.CLAMP
        )
        shaderMatrix.reset()
        shaderMatrix.setScale(shadowRect.width() * 0.5f, shadowRect.height() * 0.5f)
        shaderMatrix.postTranslate(shadowRect.centerX(), shadowRect.centerY())
        shadowShader.setLocalMatrix(shaderMatrix)
        shadowPaint.shader = shadowShader

        val coreShader = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(0xE8000000.toInt(), 0x00000000),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        shaderMatrix.reset()
        shaderMatrix.setScale(shadowCoreRect.width() * 0.5f, shadowCoreRect.height() * 0.5f)
        shaderMatrix.postTranslate(shadowCoreRect.centerX(), shadowCoreRect.centerY())
        coreShader.setLocalMatrix(shaderMatrix)
        shadowCorePaint.shader = coreShader

        bodySheenPaint.shader = LinearGradient(
            0f, 44f, 0f, 138f,
            intArrayOf(0x3DFFFFFF, 0x14FFFFFF, 0x00000000, 0x4A000000),
            floatArrayOf(0f, 0.28f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )

        glassFillPaint.shader = LinearGradient(
            0f, 48f, 0f, 92f,
            intArrayOf(0xFF1A2C36.toInt(), 0xFF0A1319.toInt()),
            null,
            Shader.TileMode.CLAMP
        )
    }

    private fun updateBodyColors(argb: Int) {
        val opaque = argb or 0xFF000000.toInt()
        bodyFillPaint.color = opaque
        // Outline floor: a black car keeps a visible edge
        // on the near-black surface (review r1).
        val dark = darkenColor(opaque, 0.55f)
        bodyOutlinePaint.color =
            if (android.graphics.Color.luminance(dark) < 0.08f)
                0xFF475569.toInt() else dark
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val measuredWidth = if (widthMode == MeasureSpec.UNSPECIFIED || widthSize <= 0) {
            defaultWidthPx
        } else {
            widthSize
        }
        val desiredHeight = min((measuredWidth * ASPECT_HEIGHT_RATIO).roundToInt(), maxHeightPx)
        val measuredHeight = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(measuredWidth, measuredHeight)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        // Transparent: composites onto panel gradient,
        // no seam (review r1).

        val scale = min(w / DESIGN_W, h / DESIGN_H)
        val dx = (w - DESIGN_W * scale) * 0.5f
        val dy = (h - DESIGN_H * scale) * 0.5f

        val rootSave = canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)

        canvas.drawOval(glowRect, glowPaint)
        canvas.drawOval(shadowRect, shadowPaint)
        canvas.drawOval(shadowCoreRect, shadowCorePaint)

        val wellR = wheelR + ARCH_CLEARANCE
        canvas.drawCircle(frontWheelX, wheelCy, wellR, wheelWellPaint)
        canvas.drawCircle(rearWheelX, wheelCy, wellR, wheelWellPaint)

        canvas.drawPath(bodyPath, bodyFillPaint)
        canvas.drawPath(bodyPath, bodySheenPaint)
        canvas.drawPath(creasePath, creasePaint)
        canvas.drawPath(bodyPath, bodyOutlinePaint)

        canvas.drawPath(glassPath, glassFillPaint)
        val glassSave = canvas.save()
        canvas.clipPath(glassPath)
        canvas.drawPath(pillarPath, pillarPaint)
        canvas.restoreToCount(glassSave)
        canvas.drawPath(glassPath, glassRimPaint)

        canvas.drawPath(headlightPath, headlightGlowPaint)
        canvas.drawPath(headlightPath, headlightPaint)
        canvas.drawPath(taillightPath, taillightGlowPaint)
        canvas.drawPath(taillightPath, taillightPaint)
        canvas.drawPath(handlesPath, handlePaint)

        drawWheel(canvas, frontWheelX, wheelCy, wheelR)
        drawWheel(canvas, rearWheelX, wheelCy, wheelR)

        canvas.restoreToCount(rootSave)
    }

    private fun drawWheel(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        canvas.drawCircle(cx, cy, r, tirePaint)
        canvas.drawCircle(cx, cy, r * 0.84f, sidewallPaint)
        canvas.drawCircle(cx, cy, r * 0.67f, rimBarrelPaint)
        canvas.drawCircle(cx, cy, r * 0.43f, rotorPaint)

        val innerR = r * 0.17f
        val outerR = r * 0.63f
        for (i in 0 until SPOKE_COUNT) {
            val cosA = SPOKE_COS[i]
            val sinA = SPOKE_SIN[i]
            canvas.drawLine(
                cx + cosA * innerR,
                cy + sinA * innerR,
                cx + cosA * outerR,
                cy + sinA * outerR,
                spokePaint
            )
        }

        canvas.drawCircle(cx, cy, r * 0.65f, rimRingPaint)
        canvas.drawCircle(cx, cy, r * 0.17f, hubPaint)
        canvas.drawCircle(cx, cy, r * 0.17f, rimRingPaint)
    }

    private fun rebuildCarPaths(kind: CarImagePolicy.Kind) {
        bodyPath.reset()
        glassPath.reset()
        pillarPath.reset()
        creasePath.reset()
        headlightPath.reset()
        taillightPath.reset()
        handlesPath.reset()

        when (kind) {
            CarImagePolicy.Kind.SUV -> buildSuv()
            CarImagePolicy.Kind.SEDAN -> buildSedan()
            CarImagePolicy.Kind.HATCH -> buildHatch()
            CarImagePolicy.Kind.TRUCK -> buildTruck()
            CarImagePolicy.Kind.VAN -> buildVan()
            CarImagePolicy.Kind.GENERIC -> buildGeneric()
        }
    }

    private fun buildSuv() {
        frontWheelX = 86f
        rearWheelX = 278f
        wheelR = 25.5f
        wheelCy = GROUND_Y - wheelR
        val sillY = 132f

        bodyPath.moveTo(26f, sillY)
        bodyPath.cubicTo(20f, 130f, 20f, 114f, 24f, 102f)
        bodyPath.cubicTo(26f, 96f, 34f, 92f, 52f, 90f)
        bodyPath.cubicTo(72f, 88f, 88f, 86f, 102f, 84f)
        bodyPath.cubicTo(118f, 70f, 132f, 56f, 148f, 50f)
        bodyPath.cubicTo(186f, 46f, 246f, 47f, 294f, 53f)
        bodyPath.cubicTo(308f, 55f, 320f, 72f, 331f, 88f)
        bodyPath.cubicTo(338f, 97f, 339f, 116f, 335f, 128f)
        bodyPath.cubicTo(333f, 131f, 330f, sillY, 326f, sillY)
        appendLowerBodyWithArches(bodyPath, frontBottomX = 26f, sillY = sillY)

        glassPath.moveTo(113f, 85f)
        glassPath.cubicTo(126f, 73f, 138f, 61f, 152f, 56f)
        glassPath.cubicTo(188f, 53f, 244f, 53f, 287f, 58f)
        glassPath.cubicTo(298f, 60f, 307f, 72f, 314f, 82f)
        glassPath.cubicTo(256f, 84f, 174f, 86f, 113f, 85f)
        glassPath.close()

        pillarPath.moveTo(196f, 51f); pillarPath.lineTo(193f, 88f)
        pillarPath.moveTo(260f, 53f); pillarPath.lineTo(266f, 86f)

        creasePath.moveTo(56f, 99f)
        creasePath.cubicTo(132f, 97f, 232f, 95f, 314f, 96f)

        addHeadlight(left = 25f, top = 98f, right = 49f, bottom = 105f)
        addTaillight(left = 316f, top = 92f, right = 335f, bottom = 100f)
        addHandle(176f, 97f)
        addHandle(241f, 96f)
    }

    private fun buildSedan() {
        frontWheelX = 86f
        rearWheelX = 278f
        wheelR = 23.5f
        wheelCy = GROUND_Y - wheelR
        val sillY = 136f

        bodyPath.moveTo(24f, sillY)
        bodyPath.cubicTo(19f, 133f, 19f, 118f, 23f, 108f)
        bodyPath.cubicTo(27f, 100f, 40f, 96f, 62f, 93f)
        bodyPath.cubicTo(82f, 91f, 96f, 90f, 109f, 88f)
        bodyPath.cubicTo(126f, 74f, 142f, 62f, 160f, 57f)
        bodyPath.cubicTo(194f, 53f, 226f, 55f, 250f, 66f)
        bodyPath.cubicTo(266f, 73f, 276f, 80f, 286f, 83f)
        bodyPath.cubicTo(306f, 84f, 324f, 85f, 334f, 89f)
        bodyPath.cubicTo(340f, 95f, 339f, 118f, 335f, 131f)
        bodyPath.cubicTo(333f, 135f, 330f, sillY, 326f, sillY)
        appendLowerBodyWithArches(bodyPath, frontBottomX = 24f, sillY = sillY)

        glassPath.moveTo(120f, 89f)
        glassPath.cubicTo(134f, 77f, 147f, 67f, 162f, 63f)
        glassPath.cubicTo(192f, 59f, 221f, 61f, 244f, 70f)
        glassPath.cubicTo(256f, 75f, 265f, 81f, 273f, 86f)
        glassPath.cubicTo(228f, 88f, 166f, 90f, 120f, 89f)
        glassPath.close()

        pillarPath.moveTo(198f, 58f); pillarPath.lineTo(195f, 91f)

        creasePath.moveTo(58f, 103f)
        creasePath.cubicTo(138f, 100f, 232f, 97f, 314f, 96f)

        addHeadlight(left = 23f, top = 104f, right = 48f, bottom = 110f)
        addTaillight(left = 315f, top = 92f, right = 336f, bottom = 99f)
        addHandle(178f, 100f)
        addHandle(236f, 99f)
    }

    private fun buildHatch() {
        frontWheelX = 86f
        rearWheelX = 280f
        wheelR = 23.5f
        wheelCy = GROUND_Y - wheelR
        val sillY = 135f

        bodyPath.moveTo(30f, sillY)
        bodyPath.cubicTo(24f, 132f, 24f, 116f, 28f, 106f)
        bodyPath.cubicTo(32f, 98f, 44f, 94f, 64f, 92f)
        bodyPath.cubicTo(82f, 90f, 96f, 88f, 108f, 86f)
        bodyPath.cubicTo(123f, 73f, 138f, 60f, 154f, 55f)
        bodyPath.cubicTo(190f, 51f, 230f, 52f, 260f, 56f)
        bodyPath.cubicTo(282f, 60f, 304f, 76f, 323f, 92f)
        bodyPath.cubicTo(332f, 100f, 332f, 118f, 328f, 131f)
        bodyPath.cubicTo(326f, 134f, 323f, sillY, 319f, sillY)
        appendLowerBodyWithArches(bodyPath, frontBottomX = 30f, sillY = sillY)

        glassPath.moveTo(118f, 87f)
        glassPath.cubicTo(131f, 75f, 143f, 65f, 157f, 61f)
        glassPath.cubicTo(189f, 58f, 224f, 58f, 253f, 62f)
        glassPath.cubicTo(271f, 65f, 286f, 75f, 300f, 85f)
        glassPath.cubicTo(244f, 87f, 174f, 88f, 118f, 87f)
        glassPath.close()

        pillarPath.moveTo(196f, 56f); pillarPath.lineTo(194f, 90f)
        pillarPath.moveTo(251f, 58f); pillarPath.lineTo(257f, 88f)

        creasePath.moveTo(60f, 102f)
        creasePath.cubicTo(136f, 100f, 226f, 97f, 306f, 97f)

        addHeadlight(left = 29f, top = 102f, right = 52f, bottom = 108f)
        addTaillight(left = 308f, top = 94f, right = 328f, bottom = 101f)
        addHandle(176f, 99f)
        addHandle(236f, 98f)
    }

    private fun buildTruck() {
        frontWheelX = 84f
        rearWheelX = 276f
        wheelR = 26f
        wheelCy = GROUND_Y - wheelR
        val sillY = 131f

        bodyPath.moveTo(24f, sillY)
        bodyPath.cubicTo(19f, 129f, 19f, 108f, 20f, 96f)
        bodyPath.cubicTo(21f, 90f, 26f, 88f, 40f, 87f)
        bodyPath.cubicTo(62f, 86f, 84f, 85f, 102f, 84f)
        bodyPath.cubicTo(114f, 70f, 126f, 56f, 140f, 50f)
        bodyPath.cubicTo(166f, 48f, 196f, 48f, 217f, 50f)
        bodyPath.cubicTo(221f, 51f, 222f, 56f, 222f, 68f)
        bodyPath.lineTo(222f, 84f)
        bodyPath.cubicTo(260f, 84f, 304f, 84f, 334f, 85f)
        bodyPath.cubicTo(338f, 86f, 339f, 90f, 339f, 104f)
        bodyPath.cubicTo(339f, 118f, 338f, 127f, 333f, 130f)
        bodyPath.lineTo(327f, sillY)
        appendLowerBodyWithArches(bodyPath, frontBottomX = 24f, sillY = sillY)

        glassPath.moveTo(112f, 84f)
        glassPath.cubicTo(122f, 72f, 132f, 61f, 143f, 56f)
        glassPath.cubicTo(166f, 55f, 192f, 55f, 212f, 56f)
        glassPath.lineTo(212f, 84f)
        glassPath.close()

        pillarPath.moveTo(172f, 53f); pillarPath.lineTo(172f, 86f)

        creasePath.moveTo(52f, 96f)
        creasePath.cubicTo(136f, 95f, 236f, 95f, 322f, 96f)

        addHeadlight(left = 21f, top = 93f, right = 40f, bottom = 102f)
        addTaillight(left = 327f, top = 90f, right = 338f, bottom = 105f)
        addHandle(154f, 95f)
        addHandle(194f, 95f)
    }

    private fun buildVan() {
        frontWheelX = 76f
        rearWheelX = 282f
        wheelR = 24f
        wheelCy = GROUND_Y - wheelR
        val sillY = 135f

        bodyPath.moveTo(25f, sillY)
        bodyPath.cubicTo(20f, 132f, 20f, 112f, 23f, 100f)
        bodyPath.cubicTo(26f, 92f, 38f, 88f, 62f, 84f)
        bodyPath.cubicTo(76f, 68f, 90f, 52f, 108f, 46f)
        bodyPath.cubicTo(164f, 43f, 260f, 44f, 320f, 47f)
        bodyPath.cubicTo(332f, 48f, 337f, 58f, 338f, 80f)
        bodyPath.cubicTo(339f, 104f, 338f, 124f, 334f, 132f)
        bodyPath.cubicTo(332f, 134f, 329f, sillY, 325f, sillY)
        appendLowerBodyWithArches(bodyPath, frontBottomX = 25f, sillY = sillY)

        glassPath.moveTo(74f, 84f)
        glassPath.cubicTo(86f, 70f, 98f, 57f, 112f, 53f)
        glassPath.cubicTo(168f, 51f, 258f, 52f, 316f, 54f)
        glassPath.cubicTo(323f, 55f, 325f, 64f, 325f, 83f)
        glassPath.cubicTo(246f, 84f, 150f, 85f, 74f, 84f)
        glassPath.close()

        pillarPath.moveTo(148f, 49f); pillarPath.lineTo(146f, 86f)
        pillarPath.moveTo(216f, 49f); pillarPath.lineTo(216f, 86f)
        pillarPath.moveTo(278f, 50f); pillarPath.lineTo(278f, 86f)

        creasePath.moveTo(54f, 98f)
        creasePath.cubicTo(142f, 97f, 236f, 96f, 322f, 96f)

        addHeadlight(left = 23f, top = 97f, right = 42f, bottom = 105f)
        addTaillight(left = 327f, top = 88f, right = 337f, bottom = 108f)
        addHandle(128f, 96f)
        addHandle(220f, 96f)
    }

    private fun buildGeneric() {
        frontWheelX = 86f
        rearWheelX = 278f
        wheelR = 24.5f
        wheelCy = GROUND_Y - wheelR
        val sillY = 134f

        bodyPath.moveTo(26f, sillY)
        bodyPath.cubicTo(20f, 131f, 20f, 116f, 24f, 104f)
        bodyPath.cubicTo(27f, 97f, 36f, 93f, 56f, 91f)
        bodyPath.cubicTo(74f, 89f, 90f, 88f, 104f, 86f)
        bodyPath.cubicTo(120f, 72f, 135f, 60f, 152f, 54f)
        bodyPath.cubicTo(188f, 51f, 238f, 52f, 278f, 57f)
        bodyPath.cubicTo(298f, 60f, 314f, 75f, 330f, 90f)
        bodyPath.cubicTo(338f, 98f, 339f, 116f, 335f, 129f)
        bodyPath.cubicTo(333f, 133f, 330f, sillY, 326f, sillY)
        appendLowerBodyWithArches(bodyPath, frontBottomX = 26f, sillY = sillY)

        glassPath.moveTo(114f, 87f)
        glassPath.cubicTo(128f, 75f, 140f, 64f, 155f, 60f)
        glassPath.cubicTo(189f, 57f, 236f, 58f, 272f, 62f)
        glassPath.cubicTo(286f, 64f, 298f, 74f, 308f, 84f)
        glassPath.cubicTo(250f, 86f, 174f, 88f, 114f, 87f)
        glassPath.close()

        pillarPath.moveTo(197f, 55f); pillarPath.lineTo(194f, 89f)
        pillarPath.moveTo(256f, 57f); pillarPath.lineTo(262f, 87f)

        creasePath.moveTo(56f, 101f)
        creasePath.cubicTo(134f, 99f, 232f, 96f, 314f, 97f)

        addHeadlight(left = 25f, top = 100f, right = 48f, bottom = 107f)
        addTaillight(left = 315f, top = 94f, right = 335f, bottom = 101f)
        addHandle(176f, 98f)
        addHandle(240f, 97f)
    }

    private fun appendLowerBodyWithArches(path: Path, frontBottomX: Float, sillY: Float) {
        val archR = wheelR + ARCH_CLEARANCE
        val k = archR * CIRCLE_KAPPA

        path.lineTo(rearWheelX + archR + 2f, sillY)
        path.lineTo(rearWheelX + archR, wheelCy)
        path.cubicTo(
            rearWheelX + archR, wheelCy - k,
            rearWheelX + k, wheelCy - archR,
            rearWheelX, wheelCy - archR
        )
        path.cubicTo(
            rearWheelX - k, wheelCy - archR,
            rearWheelX - archR, wheelCy - k,
            rearWheelX - archR, wheelCy
        )
        path.lineTo(rearWheelX - archR - 2f, sillY)

        path.lineTo(frontWheelX + archR + 2f, sillY)
        path.lineTo(frontWheelX + archR, wheelCy)
        path.cubicTo(
            frontWheelX + archR, wheelCy - k,
            frontWheelX + k, wheelCy - archR,
            frontWheelX, wheelCy - archR
        )
        path.cubicTo(
            frontWheelX - k, wheelCy - archR,
            frontWheelX - archR, wheelCy - k,
            frontWheelX - archR, wheelCy
        )
        path.lineTo(frontWheelX - archR - 2f, sillY)

        path.lineTo(frontBottomX, sillY)
        path.close()
    }

    private fun addHeadlight(left: Float, top: Float, right: Float, bottom: Float) {
        val midY = (top + bottom) * 0.5f
        headlightPath.moveTo(left, bottom)
        headlightPath.cubicTo(left + 1f, top + 1f, left + 8f, top, right, top + 1.5f)
        headlightPath.cubicTo(right - 3f, midY + 2f, left + 10f, bottom + 0.5f, left, bottom)
        headlightPath.close()
    }

    private fun addTaillight(left: Float, top: Float, right: Float, bottom: Float) {
        taillightPath.moveTo(left, top + 1.5f)
        taillightPath.cubicTo(left + 6f, top, right - 2f, top, right, top + 1f)
        taillightPath.lineTo(right - 1f, bottom)
        taillightPath.cubicTo(right - 7f, bottom, left + 4f, bottom - 0.5f, left, bottom - 1.5f)
        taillightPath.close()
    }

    private fun addHandle(x: Float, y: Float) {
        handlesPath.moveTo(x, y)
        handlesPath.lineTo(x + 13f, y)
    }

    private fun darkenColor(argb: Int, factor: Float): Int {
        val a = Color.alpha(argb)
        val r = (Color.red(argb) * factor).roundToInt().coerceIn(0, 255)
        val g = (Color.green(argb) * factor).roundToInt().coerceIn(0, 255)
        val b = (Color.blue(argb) * factor).roundToInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }

    private companion object {
        const val DESIGN_W = 360f
        const val DESIGN_H = 187f
        const val GROUND_Y = 152f
        const val ARCH_CLEARANCE = 4.2f
        const val CIRCLE_KAPPA = 0.5522848f

        const val DEFAULT_WIDTH_DP = 360f
        const val MAX_HEIGHT_DP = 230f
        const val ASPECT_HEIGHT_RATIO = 0.52f


        const val SPOKE_COUNT = 5
        val SPOKE_COS = FloatArray(SPOKE_COUNT) { i ->
            cos((i * 72.0 - 90.0) * Math.PI / 180.0).toFloat()
        }
        val SPOKE_SIN = FloatArray(SPOKE_COUNT) { i ->
            sin((i * 72.0 - 90.0) * Math.PI / 180.0).toFloat()
        }
    }
}
