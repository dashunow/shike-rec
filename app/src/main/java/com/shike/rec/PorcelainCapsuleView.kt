package com.shike.rec

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.view.ViewCompat
import kotlin.math.PI
import kotlin.math.abs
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

    private val renderer = PorcelainCapsuleRenderer(context)
    private val density = renderer.density

    private val currentHeights = FloatArray(PorcelainCapsuleRenderer.BAR_COUNT) {
        PorcelainCapsuleRenderer.IDLE_RATIOS[it]
    }
    private val targetHeights = FloatArray(PorcelainCapsuleRenderer.BAR_COUNT) {
        PorcelainCapsuleRenderer.IDLE_RATIOS[it]
    }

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
        renderer.refreshThemeColors(context, isRecordingActive)
        updateAccessibilityState(false)
        renderer.updateTimerTypography(context, false)
    }

    val isRecording: Boolean
        get() = isRecordingActive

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
        renderer.updateTimerTypography(context, recording)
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
        latestAmplitude = if (clean > 1.5f) {
            (clean / 32767f).coerceIn(0f, 1f)
        } else {
            clean.coerceIn(0f, 1f)
        }
        if (isRecordingActive) {
            ensureLoopRunning()
        }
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
        for (i in 0 until PorcelainCapsuleRenderer.BAR_COUNT) {
            if (abs(currentHeights[i] - PorcelainCapsuleRenderer.IDLE_RATIOS[i]) > 0.006f) {
                return true
            }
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

        for (i in 0 until PorcelainCapsuleRenderer.BAR_COUNT) {
            if (isRecordingActive) {
                val wave = 0.5f + 0.5f * sin(phase * 1.55f + i * 0.72f)
                val breath = 0.014f * sin(phase * 0.85f + i * 0.45f)
                val dynamic = boosted * PorcelainCapsuleRenderer.AMP_GAIN_PROFILE[i] *
                    (0.52f + 0.48f * wave)
                targetHeights[i] = (PorcelainCapsuleRenderer.BASE_ACTIVE_PROFILE[i] + breath + dynamic)
                    .coerceIn(0.045f, 0.44f)
            } else {
                targetHeights[i] = PorcelainCapsuleRenderer.IDLE_RATIOS[i]
            }
            val rate = if (targetHeights[i] > currentHeights[i]) 0.30f else 0.16f
            currentHeights[i] += (targetHeights[i] - currentHeights[i]) * rate
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultW = (166f * density).roundToInt()
        val defaultH = (302f * density).roundToInt()
        setMeasuredDimension(
            resolveSize(defaultW, widthMeasureSpec),
            resolveSize(defaultH, heightMeasureSpec)
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        renderer.computeCapsuleBounds(w, h, paddingLeft, paddingTop, paddingRight, paddingBottom)
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        renderer.refreshThemeColors(context, isRecordingActive)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        renderer.draw(
            canvas = canvas,
            pressScale = pressScale,
            isRecordingActive = isRecordingActive,
            activeTransition = activeTransition,
            phase = phase,
            currentHeights = currentHeights,
            timerText = timerText
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !isClickable) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownInside = renderer.isPointNearCapsule(event.x, event.y)
                if (!touchDownInside) return false
                isPressed = true
                animatePressScale(0.97f, 110L, false)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val inside = renderer.isPointNearCapsule(event.x, event.y)
                if (inside != isPressed) {
                    isPressed = inside
                    animatePressScale(if (inside) 0.97f else 1f, 130L, !inside)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val shouldClick = isPressed && renderer.isPointNearCapsule(event.x, event.y)
                isPressed = false
                touchDownInside = false
                animatePressScale(1f, 230L, true)
                if (shouldClick) performClick()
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

    override fun performClick(): Boolean = super.performClick()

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

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        renderer.refreshThemeColors(context, isRecordingActive)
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
