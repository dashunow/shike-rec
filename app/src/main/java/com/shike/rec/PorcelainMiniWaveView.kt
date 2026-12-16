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
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 列表内嵌白瓷/玄瓷迷你声波与朱砂红游标进度条：
 * - 根据文件名确定性生成自然起伏的胶囊声波纹理；
 * - 已播放部分呈现主墨色，未播放部分呈现暖银灰，当前进度绘制纤细朱砂红竖向游标；
 * - 区分实时拖拽预览（onSeekPreview）与松手提交跳转（onSeekCommit），避免拖动过程中重建列表。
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
    private var progress: Float = 0f
    private var isScrubbing: Boolean = false

    var onSeekPreview: ((Float) -> Unit)? = null
    var onSeekCommit: ((Float) -> Unit)? = null
    var onSeekChanged: ((Float) -> Unit)? = null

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
        if (isScrubbing) return
        val clamped = if (progress.isNaN()) 0f else progress.coerceIn(0f, 1f)
        if (abs(this.progress - clamped) < 0.001f) return
        this.progress = clamped
        invalidate()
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
        isScrubbing = false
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
        return onSeekPreview != null || onSeekCommit != null || onSeekChanged != null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !hasSeekListener()) {
            return super.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isScrubbing = true
                parent?.requestDisallowInterceptTouchEvent(true)
                updateScrubFromTouch(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                updateScrubFromTouch(event.x)
                return true
            }
            MotionEvent.ACTION_UP -> {
                val finalProgress = updateScrubFromTouch(event.x)
                isScrubbing = false
                parent?.requestDisallowInterceptTouchEvent(false)
                onSeekCommit?.invoke(finalProgress)
                onSeekChanged?.invoke(finalProgress)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isScrubbing = false
                parent?.requestDisallowInterceptTouchEvent(false)
                onSeekCommit?.invoke(progress)
                onSeekChanged?.invoke(progress)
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
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT,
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
        progress = next
        invalidate()
        onSeekCommit?.invoke(next)
        onSeekChanged?.invoke(next)
        return true
    }

    private fun updateScrubFromTouch(touchX: Float): Float {
        val availW = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(1f)
        val next = ((touchX - paddingLeft) / availW).coerceIn(0f, 1f)
        progress = next
        invalidate()
        onSeekPreview?.invoke(next)
        return next
    }
}
