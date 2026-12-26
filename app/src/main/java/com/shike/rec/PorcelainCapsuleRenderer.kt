package com.shike.rec

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.TypedValue
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal class PorcelainCapsuleRenderer(context: Context) {

    companion object {
        const val CAPSULE_ASPECT_RATIO = 2.08f
        const val BAR_COUNT = 7
        val IDLE_RATIOS = floatArrayOf(0f, 0.072f, 0.142f, 0.214f, 0.142f, 0.072f, 0f)
        val BASE_ACTIVE_PROFILE = floatArrayOf(0.062f, 0.125f, 0.195f, 0.255f, 0.175f, 0.115f, 0.058f)
        val AMP_GAIN_PROFILE = floatArrayOf(0.075f, 0.135f, 0.175f, 0.195f, 0.165f, 0.125f, 0.070f)
    }

    val density = context.resources.displayMetrics.density
    private val shadowPadPx = 20f * density

    private val capsuleRect = RectF()
    private val highlightRect = RectF()
    private val shadowRect = RectF()
    private val barRect = RectF()

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val innerHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * density
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val barLipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val timerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        fontFeatureSettings = "tnum"
        letterSpacing = 0.06f
    }

    private val mediumTypeface: Typeface =
        runCatching { Typeface.create("sans-serif-medium", Typeface.NORMAL) }
            .getOrDefault(Typeface.DEFAULT_BOLD)
    private val regularTypeface: Typeface =
        runCatching { Typeface.create("sans-serif", Typeface.NORMAL) }
            .getOrDefault(Typeface.DEFAULT)

    private var colorCapsuleTop = 0
    private var colorCapsuleMid = 0
    private var colorCapsuleBottom = 0
    private var colorCapsuleShadow = 0
    private var colorSheenTop = 0
    private var colorSheenMid = 0
    private var colorSheenBot = 0
    private var colorInnerTop = 0
    private var colorInnerMid = 0
    private var colorInnerBot = 0
    private var colorVermilion = 0
    private var colorCoral = 0
    private var colorGrooveIdle = 0
    private var colorGrooveInner = 0
    private var colorGrooveLipBase = 0
    private var colorTimerIdle = 0
    private var colorTimerActive = 0

    fun refreshThemeColors(ctx: Context, isRecordingActive: Boolean) {
        colorCapsuleTop = ContextCompat.getColor(ctx, R.color.porcelain_capsule_top)
        colorCapsuleMid = ContextCompat.getColor(ctx, R.color.porcelain_capsule_mid)
        colorCapsuleBottom = ContextCompat.getColor(ctx, R.color.porcelain_capsule_bottom)
        colorCapsuleShadow = ContextCompat.getColor(ctx, R.color.porcelain_capsule_shadow)
        colorSheenTop = ContextCompat.getColor(ctx, R.color.porcelain_capsule_sheen_top)
        colorSheenMid = ContextCompat.getColor(ctx, R.color.porcelain_capsule_sheen_mid)
        colorSheenBot = ContextCompat.getColor(ctx, R.color.porcelain_capsule_sheen_bot)
        colorInnerTop = ContextCompat.getColor(ctx, R.color.porcelain_capsule_inner_top)
        colorInnerMid = ContextCompat.getColor(ctx, R.color.porcelain_capsule_inner_mid)
        colorInnerBot = ContextCompat.getColor(ctx, R.color.porcelain_capsule_inner_bot)
        colorVermilion = ContextCompat.getColor(ctx, R.color.porcelain_vermilion)
        colorCoral = ContextCompat.getColor(ctx, R.color.porcelain_vermilion_coral)
        colorGrooveIdle = ContextCompat.getColor(ctx, R.color.porcelain_groove_idle)
        colorGrooveInner = ContextCompat.getColor(ctx, R.color.porcelain_groove_inner)
        colorGrooveLipBase = ContextCompat.getColor(ctx, R.color.porcelain_groove_lip)
        colorTimerIdle = ContextCompat.getColor(ctx, R.color.porcelain_timer_idle)
        colorTimerActive = ContextCompat.getColor(ctx, R.color.porcelain_ink_primary)

        borderPaint.color = ContextCompat.getColor(ctx, R.color.porcelain_capsule_border)
        timerPaint.color = if (isRecordingActive) colorTimerActive else colorTimerIdle
        rebuildShaders()
    }

    fun updateTimerTypography(ctx: Context, recording: Boolean) {
        val spSize = if (recording) 13.5f else 13f
        timerPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            spSize,
            ctx.resources.displayMetrics
        )
        timerPaint.typeface = if (recording) mediumTypeface else regularTypeface
        timerPaint.color = if (recording) colorTimerActive else colorTimerIdle
    }

    fun computeCapsuleBounds(w: Int, h: Int, padL: Int, padT: Int, padR: Int, padB: Int) {
        val availW = (w - padL - padR - shadowPadPx * 2f).coerceAtLeast(40f)
        val availH = (h - padT - padB - shadowPadPx * 2f).coerceAtLeast(80f)

        val capH = min(availH, availW * CAPSULE_ASPECT_RATIO)
        val capW = capH / CAPSULE_ASPECT_RATIO

        val cx = padL + (w - padL - padR) / 2f
        val cy = padT + (h - padT - padB) / 2f - 2f * density

        capsuleRect.set(cx - capW / 2f, cy - capH / 2f, cx + capW / 2f, cy + capH / 2f)
        val inset = 1.1f * density
        highlightRect.set(
            capsuleRect.left + inset,
            capsuleRect.top + inset,
            capsuleRect.right - inset,
            capsuleRect.bottom - inset
        )
        rebuildShaders()
    }

    private fun rebuildShaders() {
        val capW = capsuleRect.width()
        val capH = capsuleRect.height()
        if (capW <= 0f || capH <= 0f) return

        bodyPaint.shader = LinearGradient(
            capsuleRect.left,
            capsuleRect.top,
            capsuleRect.right * 0.35f + capsuleRect.left * 0.65f,
            capsuleRect.bottom,
            intArrayOf(colorCapsuleTop, colorCapsuleMid, colorCapsuleBottom),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        sheenPaint.shader = LinearGradient(
            capsuleRect.left,
            capsuleRect.top,
            capsuleRect.right,
            capsuleRect.top + capH * 0.55f,
            intArrayOf(colorSheenTop, colorSheenMid, colorSheenBot),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        innerHighlightPaint.shader = LinearGradient(
            highlightRect.left,
            highlightRect.top,
            highlightRect.right,
            highlightRect.bottom,
            intArrayOf(colorInnerTop, colorInnerMid, colorInnerBot),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    fun isPointNearCapsule(x: Float, y: Float): Boolean {
        val slop = 10f * density
        return x >= capsuleRect.left - slop &&
            x <= capsuleRect.right + slop &&
            y >= capsuleRect.top - slop &&
            y <= capsuleRect.bottom + slop
    }

    fun draw(
        canvas: Canvas,
        pressScale: Float,
        isRecordingActive: Boolean,
        activeTransition: Float,
        phase: Float,
        currentHeights: FloatArray,
        timerText: String
    ) {
        if (capsuleRect.isEmpty) return

        val cx = capsuleRect.centerX()
        val cy = capsuleRect.centerY()
        val capW = capsuleRect.width()
        val capH = capsuleRect.height()
        val radius = capW / 2f

        canvas.save()
        if (pressScale != 1f) {
            canvas.scale(pressScale, pressScale, cx, cy)
        }

        drawAmbientShadows(canvas)
        canvas.drawRoundRect(capsuleRect, radius, radius, bodyPaint)
        canvas.drawRoundRect(capsuleRect, radius, radius, sheenPaint)
        val hr = highlightRect.width() / 2f
        canvas.drawRoundRect(highlightRect, hr, hr, innerHighlightPaint)
        canvas.drawRoundRect(capsuleRect, radius, radius, borderPaint)

        if (activeTransition > 0.01f) {
            drawActiveIndicatorDot(canvas, cx, capH, activeTransition, isRecordingActive, phase)
        }
        drawWaveGrooves(canvas, cx, capW, capH, activeTransition, currentHeights)
        drawTimerText(canvas, cx, capH, timerText)

        canvas.restore()
    }

    private fun drawAmbientShadows(canvas: Canvas) {
        val shadowLayers = 10
        for (layer in shadowLayers downTo 1) {
            val t = layer / shadowLayers.toFloat()
            val spread = (1.2f + 11.5f * t) * density
            val offsetY = (1.5f + 8.5f * t) * density
            val weight = 1f - t * 0.86f
            val alpha = (13f * weight * weight).roundToInt().coerceIn(2, 22)
            shadowPaint.color = withAlpha(colorCapsuleShadow, alpha)
            shadowRect.set(
                capsuleRect.left - spread * 0.72f,
                capsuleRect.top - spread * 0.32f + offsetY,
                capsuleRect.right + spread * 0.72f,
                capsuleRect.bottom + spread * 0.85f + offsetY
            )
            val sr = shadowRect.width() / 2f
            canvas.drawRoundRect(shadowRect, sr, sr, shadowPaint)
        }
    }

    private fun drawActiveIndicatorDot(
        canvas: Canvas,
        cx: Float,
        capH: Float,
        activeTransition: Float,
        isRecordingActive: Boolean,
        phase: Float
    ) {
        val dotY = capsuleRect.top + capH * 0.162f
        val pulse = if (isRecordingActive) 0.92f + 0.08f * sin(phase * 0.9f) else 1f
        val dotRadius = 3.0f * density * activeTransition.coerceIn(0.4f, 1f)
        val haloAlpha = (36f * activeTransition * pulse).roundToInt().coerceIn(0, 50)
        dotPaint.color = withAlpha(colorVermilion, haloAlpha)
        canvas.drawCircle(cx, dotY, dotRadius * 1.85f, dotPaint)

        val coreAlpha = (255f * activeTransition).roundToInt().coerceIn(0, 255)
        dotPaint.color = withAlpha(colorVermilion, coreAlpha)
        canvas.drawCircle(cx, dotY, dotRadius, dotPaint)
    }

    private fun drawWaveGrooves(
        canvas: Canvas,
        cx: Float,
        capW: Float,
        capH: Float,
        activeTransition: Float,
        currentHeights: FloatArray
    ) {
        val waveCenterY = capsuleRect.top + capH * 0.485f
        val idleStep = capW * 0.084f
        val activeStep = capW * 0.072f
        val stepX = idleStep + (activeStep - idleStep) * activeTransition
        val baseBarW = (3.1f * density).coerceAtLeast(capW * 0.026f)
        val lipBaseAlpha = Color.alpha(colorGrooveLipBase)

        for (i in 0 until BAR_COUNT) {
            val isOuter = i == 0 || i == BAR_COUNT - 1
            val ratio = currentHeights[i]
            if (isOuter && ratio < 0.012f && activeTransition < 0.05f) continue

            val distFromCenter = abs(i - 3)
            val barW = baseBarW * if (distFromCenter == 0) 1.16f else 1.0f
            val barH = (capH * ratio).coerceAtLeast(barW * 1.15f)
            val barCx = cx + (i - 3) * stepX
            val barRadius = barW / 2f
            val barAlpha = if (isOuter) (255f * activeTransition).roundToInt().coerceIn(0, 255) else 255
            if (barAlpha <= 3) continue

            barRect.set(
                barCx - barW / 2f + 0.45f * density,
                waveCenterY - barH / 2f + 0.55f * density,
                barCx + barW / 2f + 0.45f * density,
                waveCenterY + barH / 2f + 0.55f * density
            )
            barLipPaint.color = withAlpha(colorGrooveLipBase, (lipBaseAlpha * (barAlpha / 255f)).roundToInt())
            canvas.drawRoundRect(barRect, barRadius, barRadius, barLipPaint)

            val baseColor = when (distFromCenter) {
                0 -> colorVermilion
                1 -> blendColor(colorGrooveInner, colorVermilion, 0.88f * activeTransition)
                2 -> blendColor(colorGrooveIdle, colorCoral, 0.85f * activeTransition)
                else -> colorGrooveIdle
            }
            barPaint.color = withAlpha(baseColor, barAlpha)
            barRect.set(barCx - barW / 2f, waveCenterY - barH / 2f, barCx + barW / 2f, waveCenterY + barH / 2f)
            canvas.drawRoundRect(barRect, barRadius, barRadius, barPaint)
        }
    }

    private fun drawTimerText(canvas: Canvas, cx: Float, capH: Float, timerText: String) {
        val timerCenterY = capsuleRect.top + capH * 0.742f
        val fm = timerPaint.fontMetrics
        val textBaseline = timerCenterY - (fm.ascent + fm.descent) / 2f
        canvas.drawText(timerText, cx, textBaseline, timerPaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun blendColor(from: Int, to: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * f).roundToInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * f).roundToInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * f).roundToInt()
        return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
    }
}
