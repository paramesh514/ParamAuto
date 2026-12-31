package com.parampilot.auto

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface

/**
 * Glass-dark Speed Limit Sign, Blue Offset Badge, Digital Speedometer, and
 * Driving Telemetry Pill for Android Auto Canvas (Full & Compact).
 * Strictly allocation-free per steady-state frame (reusable Paints & RectFs).
 */
class CarSurfaceHudDrawer {

    private val speedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.TEXT_PRIMARY
        textSize = HudTokens.CAR_FULL.speedTextSp
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
        textAlign = Paint.Align.CENTER
    }

    private val speedUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.TEXT_SECONDARY
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val signBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.SPEED_LIMIT_BG
        style = Paint.Style.FILL
    }

    private val signBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.SPEED_LIMIT_BORDER
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }

    private val signTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.SPEED_LIMIT_BORDER
        textSize = 9f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private val signValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.SPEED_LIMIT_BORDER
        textSize = HudTokens.CAR_FULL.speedLimitTextSp
        typeface = Typeface.DEFAULT_BOLD
        fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
        textAlign = Paint.Align.CENTER
    }

    private val cardDropShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.SHADOW_PRIMARY
        style = Paint.Style.FILL
    }

    private val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.SURFACE_PRIMARY_DARK
        style = Paint.Style.FILL
    }

    private val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.BORDER_PRIMARY
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }

    private val engagementBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val offsetBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.OFFSET_BADGE_BG
        style = Paint.Style.FILL
    }

    private val offsetBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.OFFSET_BADGE_BORDER
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }

    private val offsetTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.TEXT_PRIMARY
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
        textAlign = Paint.Align.CENTER
    }

    private val drivingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.TEXT_PRIMARY
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        fontFeatureSettings = HudTokens.FONT_FEATURE_TABULAR
        textAlign = Paint.Align.LEFT
    }

    private val drivingBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.SURFACE_SECONDARY_DARK
        style = Paint.Style.FILL
    }

    private val drivingBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.BORDER_SECONDARY
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }

    private val sourceHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x73000000
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeJoin = Paint.Join.ROUND
        textSize = 11f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val sourcePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = HudTokens.TEXT_PRIMARY
        textSize = 11f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    // Reusable RectFs & FontMetrics: zero allocations in draw paths.
    private val signRect = RectF()
    private val shadowRect = RectF()
    private val offsetRect = RectF()
    private val cardRect = RectF()
    private val barRect = RectF()
    private val drivingRect = RectF()
    private val drivingFm = Paint.FontMetrics()

    private var lastModern: Boolean? = null
    private var lastNight: Boolean? = null

    private var lastSpeedMph: Int = Int.MIN_VALUE
    private var lastSpeedStr: String = "0"
    private var lastLimit: Int = Int.MIN_VALUE
    private var lastLimitStr: String = "--"
    private var lastOffsetLimitPos: Boolean = false
    private var lastOffsetVal: Int = Int.MIN_VALUE
    private var lastOffsetStr: String = "--"

    private var cachedDrivingLabel: String? = null
    private var cachedDrivingMaxW: Float = -1f
    private var cachedDrivingTextSize: Float = -1f
    private var cachedDrivingLines: List<String> = emptyList()
    private var cachedDrivingPillW: Float = 0f

    private fun syncPaintsForMode(modern: Boolean, isNight: Boolean) {
        if (lastModern == modern && lastNight == isNight) return
        val modeChanged = lastModern != modern
        lastModern = modern
        lastNight = isNight

        cardBorderPaint.color = HudTokens.borderPrimary(isNight, modern)
        if (!modeChanged) return

        val tnum = HudTokens.fontFeatureTabular(modern)
        speedPaint.fontFeatureSettings = tnum
        signValuePaint.fontFeatureSettings = tnum
        offsetTextPaint.fontFeatureSettings = tnum

        val borderColor = HudTokens.speedLimitBorder(HudTokens.FormFactor.CAR_FULL, modern)
        signBgPaint.color = HudTokens.speedLimitBg(modern)
        signBorderPaint.color = borderColor
        signBorderPaint.strokeWidth = if (modern) 2f else 2.2f
        signTitlePaint.color = borderColor
        signValuePaint.color = borderColor

        cardDropShadow.color = if (modern) HudTokens.SHADOW_PRIMARY else HudTokens.LEGACY_SHADOW_CAR

        offsetBorderPaint.color = HudTokens.offsetBadgeBorder(modern)
        offsetBorderPaint.strokeWidth = if (modern) 1f else 1.2f
        offsetTextPaint.color = HudTokens.offsetBadgeText(modern)

        sourcePaint.color = if (modern) HudTokens.TEXT_PRIMARY else 0xCCFFFFFF.toInt()
        sourcePaint.textSize = if (modern) 11f else 10f

        if (!modern) {
            signTitlePaint.textSize = 8.5f
            offsetTextPaint.textSize = 14f
            speedPaint.textSize = 30f
            speedUnitPaint.textSize = 11f
        }
    }

    fun draw(
        canvas: Canvas,
        startX: Float,
        bottomY: Float,
        speedMps: Double,
        slcLimitMph: Int?,
        slcOffsetMph: Int,
        controlsActive: Boolean,
        lateralActive: Boolean,
        longitudinalActive: Boolean,
        @Suppress("UNUSED_PARAMETER") lateralPid: Double = 0.0,
        isNight: Boolean = false,
        speedLimitSourceLabel: String? = null,
        speedLimitStale: Boolean = false,
        drivingLabel: String? = null,
        compact: Boolean = false
    ) {
        val modern = HudTokens.modernEnabled()
        syncPaintsForMode(modern, isNight)

        val rawMph = (speedMps * Units.MS_TO_MPH).coerceAtLeast(0.0)
        val speedMph = SpeedometerSmoother.filter(rawMph)
        val limit = slcLimitMph ?: 0

        val formFactor = if (compact) HudTokens.FormFactor.CAR_COMPACT else HudTokens.FormFactor.CAR_FULL
        val formSpec = HudTokens.specFor(formFactor, modern)
        val signW = formSpec.speedLimitWidthDp.toFloat()
        val signH = formSpec.speedLimitHeightDp.toFloat()
        val offsetH = formSpec.offsetBadgeHeightDp.toFloat()
        val gap = formSpec.offsetBadgeGapDp.toFloat()
        val totalSignH = signH + gap + offsetH
        val speedBoxW = formSpec.speedBoxWidthDp.toFloat()
        val speedBoxH = formSpec.speedBoxHeightDp.toFloat()
        val spacing = formSpec.speedClusterSpacingDp.toFloat()

        val signTop = bottomY - totalSignH
        drawSpeedLimitSign(
            canvas, startX, signTop, signW, signH, offsetH, gap,
            limit, slcOffsetMph, formSpec, speedLimitSourceLabel, speedLimitStale, compact, modern
        )

        val speedLeft = startX + signW + spacing
        val speedTop = bottomY - speedBoxH
        drawSpeedometerCard(
            canvas = canvas,
            x = speedLeft,
            y = speedTop,
            w = speedBoxW,
            h = speedBoxH,
            speedMph = speedMph,
            isSpeeding = !speedLimitStale && limit > 0 && speedMph > limit,
            isNight = isNight,
            controlsActive = controlsActive,
            lateralActive = lateralActive,
            longitudinalActive = longitudinalActive,
            formSpec = formSpec,
            compact = compact,
            modern = modern
        )

        // Watcher driving state + lane suggestion (Param Connect (beta)):
        // translucent glass capsule right-aligned above the speed HUD.
        if (!drivingLabel.isNullOrBlank()) {
            val padX = if (modern) 14f else 10f
            val padY = if (modern) 8f else 6f
            val drivingTextSize = if (compact) 13f else 14f
            drivingPaint.textSize = drivingTextSize
            drivingPaint.getFontMetrics(drivingFm)
            val lineH = maxOf(
                if (compact) 16f else 18f,
                drivingFm.descent - drivingFm.ascent + 2f
            )
            val baselineOffset = (lineH - (drivingFm.descent + drivingFm.ascent)) / 2f
            val right = speedLeft + speedBoxW
            val maxPillW = minOf(if (compact) 360f else 440f, right)
            val maxTextW = (maxPillW - padX * 2).coerceAtLeast(1f)
            if (drivingLabel != cachedDrivingLabel ||
                maxTextW != cachedDrivingMaxW ||
                drivingTextSize != cachedDrivingTextSize
            ) {
                cachedDrivingLabel = drivingLabel
                cachedDrivingMaxW = maxTextW
                cachedDrivingTextSize = drivingTextSize
                val ellipsisW = drivingPaint.measureText("…")
                cachedDrivingLines = drivingLabel.split("\n")
                    .map { line ->
                        if (drivingPaint.measureText(line) <= maxTextW) {
                            line
                        } else {
                            val count = drivingPaint.breakText(
                                line, true,
                                (maxTextW - ellipsisW).coerceAtLeast(1f), null
                            )
                            line.substring(0, count.coerceAtLeast(0)) + "…"
                        }
                    }
                var maxW = 0f
                for (i in cachedDrivingLines.indices) {
                    val w = drivingPaint.measureText(cachedDrivingLines[i])
                    if (w > maxW) maxW = w
                }
                cachedDrivingPillW = minOf(maxW + padX * 2, maxPillW)
            }
            val lines = cachedDrivingLines
            val pillW = cachedDrivingPillW
            val pillH = lines.size * lineH + padY * 2
            val left = maxOf(0f, right - pillW)
            val top = if (signTop - pillH - 8f >= 2f) signTop - pillH - 8f else bottomY + 16f
            val radius = if (!modern) (if (lines.size > 1) 14f else 16f) else if (lines.size > 1) 20f else 18f // modern pill
            shadowRect.set(left, top + 2f, right, top + pillH + 2f)
            canvas.drawRoundRect(shadowRect, radius, radius, cardDropShadow)
            drivingRect.set(left, top, right, top + pillH)
            drivingBgPaint.color = HudTokens.surfaceSecondary(isNight)
            canvas.drawRoundRect(drivingRect, radius, radius, drivingBgPaint)
            canvas.drawRoundRect(drivingRect, radius, radius, drivingBorderPaint)
            for (i in lines.indices) {
                canvas.drawText(
                    lines[i], left + padX,
                    top + padY + lineH * i + baselineOffset,
                    drivingPaint
                )
            }
        }
    }

    private fun drawSpeedLimitSign(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        offsetH: Float,
        gap: Float,
        limit: Int,
        offsetMph: Int,
        formSpec: HudTokens.FormFactorSpec,
        sourceLabel: String? = null,
        stale: Boolean = false,
        compact: Boolean = false,
        modern: Boolean = true
    ) {
        val alpha = if (stale) 115 else 255
        signBgPaint.alpha = if (stale) 115 else HudTokens.alphaOf(HudTokens.speedLimitBg(modern))
        signBorderPaint.alpha = alpha
        signTitlePaint.alpha = alpha
        signValuePaint.alpha = alpha
        offsetBgPaint.alpha = alpha
        offsetBorderPaint.alpha = if (modern) {
            if (stale) 40 else HudTokens.alphaOf(HudTokens.OFFSET_BADGE_BORDER)
        } else {
            alpha
        }
        offsetTextPaint.alpha = alpha

        // 1. MUTCD Main Sign
        val signRadius = formSpec.speedLimitRadiusDp.toFloat()
        signRect.set(x, y, x + w, y + h)
        shadowRect.set(x, y + 2f, x + w, y + h + 2f)
        canvas.drawRoundRect(shadowRect, signRadius, signRadius, cardDropShadow)
        canvas.drawRoundRect(signRect, signRadius, signRadius, signBgPaint)
        canvas.drawRoundRect(signRect, signRadius, signRadius, signBorderPaint)

        val cx = signRect.centerX()
        if (modern) {
            signTitlePaint.textSize = if (compact) 8f else 9f
            canvas.drawText("SPEED", cx, y + h * 0.21f, signTitlePaint)
            canvas.drawText("LIMIT", cx, y + h * 0.36f, signTitlePaint)
        } else {
            canvas.drawText("SPEED", cx, y + 13f, signTitlePaint)
            canvas.drawText("LIMIT", cx, y + 23f, signTitlePaint)
        }

        if (limit != lastLimit) {
            lastLimit = limit
            lastLimitStr = if (limit > 0) limit.toString() else "--"
        }
        if (modern) {
            signValuePaint.textSize = if (limit >= 100) {
                formSpec.speedLimitTextSp - 2f
            } else {
                formSpec.speedLimitTextSp
            }
            canvas.drawText(lastLimitStr, cx, y + h * 0.80f, signValuePaint)
        } else {
            signValuePaint.textSize = if (limit >= 100) 20f else 26f
            canvas.drawText(lastLimitStr, cx, y + 51f, signValuePaint)
        }

        // 2. Attached blue offset badge directly below the sign
        val offsetY = y + h + gap
        offsetRect.set(x, offsetY, x + w, offsetY + offsetH)
        val offsetRadius = if (modern) HudTokens.OFFSET_BADGE_RADIUS_DP.toFloat() else 4f
        canvas.drawRoundRect(offsetRect, offsetRadius, offsetRadius, offsetBgPaint)
        canvas.drawRoundRect(offsetRect, offsetRadius, offsetRadius, offsetBorderPaint)

        val limitPos = limit > 0
        if (limitPos != lastOffsetLimitPos || offsetMph != lastOffsetVal) {
            lastOffsetLimitPos = limitPos
            lastOffsetVal = offsetMph
            lastOffsetStr = if (limitPos) {
                if (offsetMph >= 0) "+$offsetMph" else offsetMph.toString()
            } else "--"
        }
        if (modern) {
            offsetTextPaint.textSize = if (compact) 13.5f else 15f
            canvas.drawText(lastOffsetStr, cx, offsetY + offsetH * 0.70f, offsetTextPaint)
        } else {
            canvas.drawText(lastOffsetStr, cx, offsetY + 18f, offsetTextPaint)
        }

        // Provenance badge under the sign ("comma" / "route" / "param")
        if (sourceLabel != null) {
            val sy = offsetY + offsetH + 13f
            if (modern) {
                canvas.drawText(sourceLabel, cx, sy, sourceHaloPaint)
            }
            canvas.drawText(sourceLabel, cx, sy, sourcePaint)
        }
    }

    private fun drawSpeedometerCard(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        speedMph: Int,
        isSpeeding: Boolean,
        isNight: Boolean,
        controlsActive: Boolean,
        lateralActive: Boolean,
        longitudinalActive: Boolean,
        formSpec: HudTokens.FormFactorSpec,
        compact: Boolean = false,
        modern: Boolean = true
    ) {
        val radius = if (!modern) 14f else if (compact) 20f else 26f // Tesla/sunny squircle
        cardRect.set(x, y, x + w, y + h)
        shadowRect.set(x, y + 2f, x + w, y + h + 2f)
        canvas.drawRoundRect(shadowRect, radius, radius, cardDropShadow)

        if (!modern) {
            cardBgPaint.color = GoogleMapsLook.speedCardBg(isNight, isSpeeding)
            canvas.drawRoundRect(cardRect, radius, radius, cardBgPaint)
            if (!isSpeeding) {
                canvas.drawRoundRect(cardRect, radius, radius, cardBorderPaint)
            }
            speedPaint.color = GoogleMapsLook.speedCardText(isNight, isSpeeding)
            speedUnitPaint.color = GoogleMapsLook.speedCardUnit(isNight, isSpeeding)
        } else if (isSpeeding) {
            cardBgPaint.color = GoogleMapsLook.speedCardBg(isNight, true)
            canvas.drawRoundRect(cardRect, radius, radius, cardBgPaint)
            speedPaint.color = GoogleMapsLook.speedCardText(isNight, true)
            speedUnitPaint.color = GoogleMapsLook.speedCardUnit(isNight, true)
        } else {
            cardBgPaint.color = HudTokens.surfacePrimary(isNight, modern = true)
            canvas.drawRoundRect(cardRect, radius, radius, cardBgPaint)
            canvas.drawRoundRect(cardRect, radius, radius, cardBorderPaint)
            speedPaint.color = HudTokens.TEXT_PRIMARY
            speedUnitPaint.color = HudTokens.TEXT_SECONDARY
        }

        val cx = cardRect.centerX()
        if (speedMph != lastSpeedMph) {
            lastSpeedMph = speedMph
            lastSpeedStr = speedMph.toString()
        }
        if (modern) {
            speedPaint.textSize = formSpec.speedTextSp
            speedUnitPaint.textSize = if (compact) 12f else 13f
            canvas.drawText(lastSpeedStr, cx, y + h * 0.56f, speedPaint)
            canvas.drawText("mph", cx, y + h * 0.80f, speedUnitPaint)
        } else {
            canvas.drawText(lastSpeedStr, cx, y + 32f, speedPaint)
            canvas.drawText("mph", cx, y + 46f, speedUnitPaint)
        }

        // Subtle engagement indicator bar at bottom of speedometer card when openpilot is active
        if (controlsActive || lateralActive || longitudinalActive) {
            engagementBarPaint.color = when {
                controlsActive && lateralActive -> 0xFF34A853.toInt() // Google Green
                lateralActive -> 0xFF4285F4.toInt()                  // Google Blue
                else -> 0xFF8AB4F8.toInt()
            }
            val barW = w * 0.45f
            barRect.set(cx - barW / 2f, y + h - 5f, cx + barW / 2f, y + h - 2f)
            canvas.drawRoundRect(barRect, 2f, 2f, engagementBarPaint)
        }
    }
}

