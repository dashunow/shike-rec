package com.shike.rec

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Plan A V1.0 1:2.08 一体瓷竖向胶囊主控视图（支持浅色暖白瓷与深色玄瓷主题）：
 * - 视图自带 20dp 柔和阴影留白，确保多层环境落影绝不被裁切；
 * - 待命态：居中 5 道微凹槽（4 银灰 + 1 朱砂红芯）+ 下方丝印小字号等宽数字（00:00:00）；
 * - 录音态：上方微亮朱砂红圆点 + 7 道灵动声纹凹槽 + 13.5sp 等宽计时数字；
 * - 轻触弹性缩放反馈，点击胶囊本身直接触发开始/结束录音。
 */
class PorcelainCapsuleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val CAPSULE_ASPECT_RATIO = 2.08f
        private const val BAR_COUNT = 7
        private val IDLE_RATIOS = floatArrayOf(0f, 0.072f, 0.142f, 0.214f, 0.142f, 0.072f, 0f)
        private val BASE_ACTIVE_PROFILE = floatArrayOf(0.062f, 0.125f, 0.195f, 0.255f, 0.175f, 0.115f, 0.058f)
        private val AMP_GAIN_PROFILE = floatArrayOf(0.075f, 0.135f, 0.175f, 0.195f, 0.165f, 0.125f, 0.070f)
    }

    private val density = resources.displayMetrics.density
    private val shadowPadPx = 20f * density

    private val capsuleRect = RectF()
    private val highlightRect = RectF()
    private val shadowRect = RectF()
    private val barRect = RectF()

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val innerHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * density
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barLipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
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

    private val currentHeights = FloatArray(BAR_COUNT) { IDLE_RATIOS[it] }
    private val targetHeights = FloatArray(BAR_COUNT) { IDLE_RATIOS[it] }

    private var isRecordingActive = false
    private var activeTransition = 0f
    private var timerText = "00:00:00"
    private var latestAmplitude = 0f
    private var phase = 0f
    private var isLoopRunning = false

    private var pressScale = 1f
    private var touchDownInside = false
    private var scaleAnimator: ValueAnimator? = null

    private val frameTicker = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) {
                isLoopRunning = false
                return
            }
            stepSimulation()
            invalidate()
            if (isRecordingActive || hasPendingTransition()) {
                postOnAnimation(this)
            } else {
                isLoopRunning = false
            }
        }
    }

    init {
        isClickable = true
        isFocusable = true
        refreshThemeColors()
        updateAccessibilityState(false)
        updateTimerTypography(false)
    }

    val isRecording: Boolean
        get() = isRecordingActive

    private fun refreshThemeColors() {
        val ctx = context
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

    private fun updateAccessibilityState(recording: Boolean) {
        contentDescription = if (recording) "录音中，点按结束并保存" else "点按开始记录"
        ViewCompat.setStateDescription(this, if (recording) "正在录音" else "待命")
    }

    fun setRecordingState(recording: Boolean) {
        if (isRecordingActive == recording) return
        isRecordingActive = recording
        if (!recording) {
            latestAmplitude = 0f
        }
        updateAccessibilityState(recording)
        updateTimerTypography(recording)
        ensureLoopRunning()
        invalidate()
    }

    fun setTimerText(text: String) {
        if (timerText == text) return
        timerText = text
        invalidate()
    }

    fun updateAmplitude(level: Float) {
        val clean = if (level.isNaN() || level < 0f) 0f else level
        val normalized = if (clean > 1.5f) {
            (clean / 32767f).coerceIn(0f, 1f)
        } else {
            clean.coerceIn(0f, 1f)
        }
        latestAmplitude = normalized
        if (isRecordingActive) {
            ensureLoopRunning()
        }
    }

    private fun updateTimerTypography(recording: Boolean) {
        val spSize = if (recording) 13.5f else 13f
        timerPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            spSize,
            resources.displayMetrics
        )
        timerPaint.typeface = if (recording) mediumTypeface else regularTypeface
        timerPaint.color = if (recording) colorTimerActive else colorTimerIdle
    }

    private fun ensureLoopRunning() {
        if (!isLoopRunning && isAttachedToWindow) {
            isLoopRunning = true
            postOnAnimation(frameTicker)
        }
    }

    private fun hasPendingTransition(): Boolean {
        val targetTrans = if (isRecordingActive) 1f else 0f
        if (abs(activeTransition - targetTrans) > 0.01f) return true
        for (i in 0 until BAR_COUNT) {
            if (abs(currentHeights[i] - IDLE_RATIOS[i]) > 0.006f) return true
        }
        return false
    }

    private fun stepSimulation() {
        phase += 0.14f
        if (phase > (2f * PI).toFloat()) {
            phase -= (2f * PI).toFloat()
        }

        val targetTrans = if (isRecordingActive) 1f else 0f
        activeTransition += (targetTrans - activeTransition) * 0.18f

        val boosted = sqrt(latestAmplitude.toDouble()).toFloat().coerceIn(0f, 1f)

        for (i in 0 until BAR_COUNT) {
            if (isRecordingActive) {
                val wave = 0.5f + 0.5f * sin(phase * 1.55f + i * 0.72f)
                val breath = 0.014f * sin(phase * 0.85f + i * 0.45f)
                val dynamic = boosted * AMP_GAIN_PROFILE[i] * (0.52f + 0.48f * wave)
                targetHeights[i] = (BASE_ACTIVE_PROFILE[i] + breath + dynamic).coerceIn(0.045f, 0.44f)
            } else {
                targetHeights[i] = IDLE_RATIOS[i]
            }
            val rate = if (targetHeights[i] > currentHeights[i]) 0.30f else 0.16f
            currentHeights[i] += (targetHeights[i] - currentHeights[i]) * rate
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultW = (166f * density).roundToInt()
        val defaultH = (302f * density).roundToInt()
        val resolvedW = resolveSize(defaultW, widthMeasureSpec)
        val resolvedH = resolveSize(defaultH, heightMeasureSpec)
        setMeasuredDimension(resolvedW, resolvedH)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeCapsuleBounds(w, h)
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        refreshThemeColors()
        invalidate()
    }

    private fun computeCapsuleBounds(w: Int, h: Int) {
        val availW = (w - paddingLeft - paddingRight - shadowPadPx * 2f).coerceAtLeast(40f)
        val availH = (h - paddingTop - paddingBottom - shadowPadPx * 2f).coerceAtLeast(80f)

        val capH = min(availH, availW * CAPSULE_ASPECT_RATIO)
        val capW = capH / CAPSULE_ASPECT_RATIO

        val cx = paddingLeft + (w - paddingLeft - paddingRight) / 2f
        val cy = paddingTop + (h - paddingTop - paddingBottom) / 2f - 2f * density

        capsuleRect.set(
            cx - capW / 2f,
            cy - capH / 2f,
            cx + capW / 2f,
            cy + capH / 2f
        )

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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (capsuleRect.isEmpty) return

        val cx = capsuleRect.centerX()
        val cy = capsuleRect.centerY()

        canvas.save()
        if (pressScale != 1f) {
            canvas.scale(pressScale, pressScale, cx, cy)
        }

        val capW = capsuleRect.width()
        val capH = capsuleRect.height()
        val radius = capW / 2f

        // 1. 多层柔和环境投影（无硬件裁切）
        val shadowLayers = 10
        for (layer in shadowLayers downTo 1) {
            val t = layer / shadowLayers.toFloat()
            val spread = (1.2f + 11.5f * t) * density
            val offsetY = (1.5f + 8.5f * t) * density
            val weight = (1f - t * 0.86f)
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

        // 2. 瓷体、顶光釉面高光与微倒角边缘
        canvas.drawRoundRect(capsuleRect, radius, radius, bodyPaint)
        canvas.drawRoundRect(capsuleRect, radius, radius, sheenPaint)
        val hr = highlightRect.width() / 2f
        canvas.drawRoundRect(highlightRect, hr, hr, innerHighlightPaint)
        canvas.drawRoundRect(capsuleRect, radius, radius, borderPaint)

        // 3. 录音态顶部朱砂红微点
        if (activeTransition > 0.01f) {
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

        // 4. 中央蚀刻竖向声纹凹槽（待命 5 道 -> 录音 7 道平滑过渡）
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
            val wScale = if (distFromCenter == 0) 1.16f else 1.0f
            val barW = baseBarW * wScale
            val barH = (capH * ratio).coerceAtLeast(barW * 1.15f)
            val barCx = cx + (i - 3) * stepX
            val barRadius = barW / 2f

            val barAlpha = if (isOuter) {
                (255f * activeTransition).roundToInt().coerceIn(0, 255)
            } else {
                255
            }
            if (barAlpha <= 3) continue

            // 微凹底唇光泽，塑造瓷体浮雕凹槽质感
            barRect.set(
                barCx - barW / 2f + 0.45f * density,
                waveCenterY - barH / 2f + 0.55f * density,
                barCx + barW / 2f + 0.45f * density,
                waveCenterY + barH / 2f + 0.55f * density
            )
            barLipPaint.color = withAlpha(
                colorGrooveLipBase,
                (lipBaseAlpha * (barAlpha / 255f)).roundToInt()
            )
            canvas.drawRoundRect(barRect, barRadius, barRadius, barLipPaint)

            val baseColor = when (distFromCenter) {
                0 -> colorVermilion
                1 -> blendColor(colorGrooveInner, colorVermilion, 0.88f * activeTransition)
                2 -> blendColor(colorGrooveIdle, colorCoral, 0.85f * activeTransition)
                else -> colorGrooveIdle
            }
            barPaint.color = withAlpha(baseColor, barAlpha)
            barRect.set(
                barCx - barW / 2f,
                waveCenterY - barH / 2f,
                barCx + barW / 2f,
                waveCenterY + barH / 2f
            )
            canvas.drawRoundRect(barRect, barRadius, barRadius, barPaint)
        }

        // 5. 下三分之一处克制丝印小字号计时数字
        val timerCenterY = capsuleRect.top + capH * 0.742f
        val fm = timerPaint.fontMetrics
        val textBaseline = timerCenterY - (fm.ascent + fm.descent) / 2f
        canvas.drawText(timerText, cx, textBaseline, timerPaint)

        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !isClickable) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownInside = isPointNearCapsule(event.x, event.y)
                if (!touchDownInside) return false
                isPressed = true
                animatePressScale(0.97f, 110L, false)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val inside = isPointNearCapsule(event.x, event.y)
                if (inside != isPressed) {
                    isPressed = inside
                    animatePressScale(if (inside) 0.97f else 1f, 130L, !inside)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val shouldClick = isPressed && isPointNearCapsule(event.x, event.y)
                isPressed = false
                touchDownInside = false
                animatePressScale(1f, 230L, true)
                if (shouldClick) {
                    performClick()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                touchDownInside = false
                animatePressScale(1f, 200L, false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    private fun isPointNearCapsule(x: Float, y: Float): Boolean {
        val slop = 10f * density
        return x >= capsuleRect.left - slop &&
            x <= capsuleRect.right + slop &&
            y >= capsuleRect.top - slop &&
            y <= capsuleRect.bottom + slop
    }

    private fun animatePressScale(target: Float, durationMs: Long, overshoot: Boolean) {
        scaleAnimator?.cancel()
        scaleAnimator = ValueAnimator.ofFloat(pressScale, target).apply {
            duration = durationMs
            interpolator = if (overshoot) OvershootInterpolator(2.1f) else DecelerateInterpolator()
            addUpdateListener { anim ->
                pressScale = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(
            alpha.coerceIn(0, 255),
            Color.red(color),
            Color.green(color),
            Color.blue(color)
        )
    }

    private fun blendColor(from: Int, to: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * f).roundToInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * f).roundToInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * f).roundToInt()
        return Color.rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshThemeColors()
        if (isRecordingActive || hasPendingTransition()) {
            ensureLoopRunning()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameTicker)
        scaleAnimator?.cancel()
        scaleAnimator = null
        pressScale = 1f
        isPressed = false
        isLoopRunning = false
        super.onDetachedFromWindow()
    }
}
