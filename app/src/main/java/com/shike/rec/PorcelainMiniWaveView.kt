package com.shike.rec

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import androidx.core.content.ContextCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure-Kotlin scrub state machine for waveform seeking.
 * Distinguishes commit (`ACTION_UP`) from cancellation (`ACTION_CANCEL`) so
 * cancelled gestures restore external progress without triggering playback/seek commits.
 */
internal class WaveformScrubController(
    private val onPreview: (Float) -> Unit = {},
    private val onCommit: (Float) -> Unit = {},
    private val onCancel: () -> Unit = {}
) {
    var isScrubbing: Boolean = false
        private set
    var currentProgress: Float = 0f
        private set

    fun syncExternalProgress(progress: Float): Boolean {
        if (isScrubbing) return false
        val clamped = clampFraction(progress)
        if (abs(currentProgress - clamped) < 0.001f) return false
        currentProgress = clamped
        return true
    }

    fun onDown(fraction: Float): Float {
        isScrubbing = true
        return updateProgress(fraction)
    }

    fun onMove(fraction: Float): Float = if (isScrubbing) updateProgress(fraction) else currentProgress

    fun onUp(fraction: Float): Float {
        val wasScrubbing = isScrubbing
        val finalProgress = if (wasScrubbing) updateProgress(fraction) else currentProgress
        isScrubbing = false
        if (wasScrubbing) onCommit(finalProgress)
        return finalProgress
    }

    fun onCancel() {
        isScrubbing = false
        onCancel.invoke()
    }

    fun resetScrubbing() {
        isScrubbing = false
    }

    fun setAccessibilityProgress(fraction: Float): Float {
        val clamped = clampFraction(fraction)
        currentProgress = clamped
        onCommit(clamped)
        return clamped
    }

    private fun updateProgress(fraction: Float): Float {
        val clamped = clampFraction(fraction)
        currentProgress = clamped
        onPreview(clamped)
        return clamped
    }

    private fun clampFraction(value: Float): Float = if (value.isNaN()) 0f else value.coerceIn(0f, 1f)
}

/**
 * 列表内嵌白瓷/玄瓷迷你声波与朱砂红游标进度条：
 * - 根据文件名确定性生成自然起伏的胶囊声波纹理；
 * - 已播放部分呈现主墨色，未播放部分呈现暖银灰，当前进度绘制纤细朱砂红竖向游标；
 * - 区分实时拖拽预览（onSeekPreview）、松手提交跳转（onSeekCommit）与取消回退（onSeekCancel）。
 */
class PorcelainMiniWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val BAR_COUNT = 28
        private const val A11Y_STEP = 0.05f
    }

    private val density = resources.displayMetrics.density
    private val barHeights = FloatArray(BAR_COUNT)
    private val barRect = RectF()

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 1.8f * density
    }

    private var playedColor = 0
    private var unplayedColor = 0

    private var seedName: String = "ShiKe"

    var onSeekPreview: ((Float) -> Unit)? = null
    var onSeekCommit: ((Float) -> Unit)? = null
    var onSeekChanged: ((Float) -> Unit)? = null
    var onSeekCancel: (() -> Unit)? = null

    private val scrubController = WaveformScrubController(
        onPreview = { fraction ->
            invalidate()
            onSeekPreview?.invoke(fraction)
        },
        onCommit = { fraction ->
            onSeekCommit?.invoke(fraction)
            onSeekChanged?.invoke(fraction)
        },
        onCancel = {
            onSeekCancel?.invoke()
            invalidate()
        }
    )

    private val progress: Float
        get() = scrubController.currentProgress

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "音频播放进度"
        refreshThemeColors()
        rebuildPattern(seedName)
    }

    private fun refreshThemeColors() {
        val ctx = context
        playedColor = ContextCompat.getColor(ctx, R.color.porcelain_ink_primary)
        unplayedColor = ContextCompat.getColor(ctx, R.color.porcelain_wave_unplayed)
        cursorPaint.color = ContextCompat.getColor(ctx, R.color.porcelain_vermilion)
    }

    fun setSeedName(name: String) {
        if (seedName == name) return
        seedName = name
        rebuildPattern(name)
        invalidate()
    }

    fun setProgress(progress: Float) {
        if (scrubController.syncExternalProgress(progress)) {
            invalidate()
        }
    }

    private fun rebuildPattern(seed: String) {
        var hash = 2166136261L
        for (ch in seed) {
            hash = (hash xor ch.code.toLong()) * 16777619L
        }
        for (i in 0 until BAR_COUNT) {
            hash = (hash * 6364136223846793005L + 1442695040888963407L)
            val rand = ((hash ushr 33) and 0xFFFFL) / 65535f
            val envelope = 0.42f + 0.58f * sin((i + 1f) / (BAR_COUNT + 1f) * Math.PI).toFloat()
            val harmonic = 0.5f + 0.5f * sin(i * 0.85f + (hash and 0xFFL) * 0.05f)
            barHeights[i] = (0.20f + envelope * (0.42f * rand + 0.36f * harmonic)).coerceIn(0.18f, 0.94f)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultW = (140f * density).roundToInt()
        val defaultH = (32f * density).roundToInt()
        setMeasuredDimension(
            resolveSize(defaultW, widthMeasureSpec),
            resolveSize(defaultH, heightMeasureSpec)
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        refreshThemeColors()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshThemeColors()
    }

    override fun onDetachedFromWindow() {
        scrubController.resetScrubbing()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val availW = (width - paddingLeft - paddingRight).toFloat()
        val availH = (height - paddingTop - paddingBottom).toFloat()
        if (availW <= 0f || availH <= 0f) return

        val centerY = paddingTop + availH / 2f
        val slotW = availW / BAR_COUNT
        val barW = (slotW * 0.44f).coerceIn(1.6f * density, 2.8f * density)
        val radius = barW / 2f
        val cursorX = paddingLeft + availW * progress

        for (i in 0 until BAR_COUNT) {
            val cx = paddingLeft + slotW * (i + 0.5f)
            val barH = (availH * 0.82f * barHeights[i]).coerceAtLeast(barW * 1.3f)
            barPaint.color = if (cx <= cursorX && progress > 0.002f) playedColor else unplayedColor
            barRect.set(
                cx - barW / 2f,
                centerY - barH / 2f,
                cx + barW / 2f,
                centerY + barH / 2f
            )
            canvas.drawRoundRect(barRect, radius, radius, barPaint)
        }

        if (progress > 0.001f || hasSeekListener()) {
            val topY = paddingTop + availH * 0.08f
            val botY = height - paddingBottom - availH * 0.08f
            val clampedCursorX = cursorX.coerceIn(
                paddingLeft + density,
                width - paddingRight - density
            )
            canvas.drawLine(clampedCursorX, topY, clampedCursorX, botY, cursorPaint)
        }
    }

    private fun hasSeekListener(): Boolean {
        return onSeekPreview != null || onSeekCommit != null ||
            onSeekChanged != null || onSeekCancel != null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !hasSeekListener()) {
            return super.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                scrubController.onDown(fractionFromTouchX(event.x))
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                scrubController.onMove(fractionFromTouchX(event.x))
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                scrubController.onUp(fractionFromTouchX(event.x))
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                scrubController.onCancel()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = SeekBar::class.java.name
        info.contentDescription = "音频播放进度 ${(progress * 100f).roundToInt()}%"
        AccessibilityNodeInfoCompat.wrap(info).rangeInfo =
            AccessibilityNodeInfoCompat.RangeInfoCompat.obtain(
                AccessibilityNodeInfoCompat.RangeInfoCompat.RANGE_TYPE_PERCENT,
                0f,
                100f,
                progress * 100f
            )
        if (isEnabled && hasSeekListener()) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (!isEnabled || !hasSeekListener()) {
            return super.performAccessibilityAction(action, arguments)
        }
        val next = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> (progress + A11Y_STEP).coerceIn(0f, 1f)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> (progress - A11Y_STEP).coerceIn(0f, 1f)
            android.R.id.accessibilityActionSetProgress -> {
                val pct = arguments?.getFloat(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,
                    progress * 100f
                ) ?: (progress * 100f)
                (pct / 100f).coerceIn(0f, 1f)
            }
            else -> return super.performAccessibilityAction(action, arguments)
        }
        scrubController.setAccessibilityProgress(next)
        invalidate()
        return true
    }

    private fun fractionFromTouchX(touchX: Float): Float {
        val availW = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(1f)
        return ((touchX - paddingLeft) / availW).coerceIn(0f, 1f)
    }
}
