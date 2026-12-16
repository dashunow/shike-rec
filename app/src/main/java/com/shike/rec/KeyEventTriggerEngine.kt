package com.shike.rec

import android.view.KeyEvent

/**
 * 纯 Kotlin 物理按键触发状态机，解耦系统 Handler 以便进行确定性单元测试：
 * 1. 双击模式：第 1 次短按完全放行（不破坏长按调音量/快门/翻页），规定窗口内第 2 次按下立即吞掉并触发。
 * 2. 长按模式：每次全新 ACTION_DOWN (repeatCount == 0) 强制复位残留状态，彻底修复漏收 ACTION_UP 后卡死的问题；
 *    取消事件 (isCanceled) 不会误补发音量调整。
 */
class KeyEventTriggerEngine(
    private val scheduler: Scheduler,
    private val clockMs: () -> Long,
    private val onTrigger: () -> Unit,
    private val onSinglePressFallback: (keyCode: Int) -> Unit,
    private val onLongPressWaitingChanged: (waiting: Boolean, thresholdMs: Long) -> Unit = { _, _ -> },
    private val shouldTriggerNow: () -> Boolean = { true }
) {
    interface Cancellable {
        fun cancel()
    }

    interface Scheduler {
        fun postDelayed(delayMs: Long, action: () -> Unit): Cancellable
    }

    data class Config(
        val enabled: Boolean,
        val mode: TriggerMode,
        val longPressThresholdMs: Long = 600L,
        val doublePressWindowMs: Long = 450L,
        val cooldownMs: Long = 800L,
        val inCallOrRinging: Boolean = false
    )

    companion object {
        private const val MAX_SHORT_TAP_DOWN_MS = 300L
    }

    // 长按状态
    private var isHeld = false
    private var longPressTriggered = false
    private var pendingLongPressTask: Cancellable? = null

    // 双击状态
    private var firstDownTimeMs = 0L
    private var trackingFirstTap = false
    private var lastShortTapUpTimeMs = 0L
    private var swallowingSecondPress = false

    private var lastTriggerTimeMs = -10_000L

    fun onKeyEvent(
        action: Int,
        keyCode: Int,
        repeatCount: Int,
        isCanceled: Boolean,
        config: Config
    ): Boolean {
        if (!config.enabled || config.inCallOrRinging) {
            if (hasActiveGestureState()) {
                reset()
            }
            return false
        }
        if (keyCode != config.mode.keyCode) {
            return false
        }
        return if (config.mode.isDoublePress) {
            handleDoublePress(action, repeatCount, isCanceled, config)
        } else {
            handleLongPress(action, keyCode, repeatCount, isCanceled, config)
        }
    }

    private fun handleDoublePress(
        action: Int,
        repeatCount: Int,
        isCanceled: Boolean,
        config: Config
    ): Boolean {
        val now = clockMs()
        when (action) {
            KeyEvent.ACTION_DOWN -> {
                if (repeatCount == 0) {
                    // 每次新按下都重置上一次可能残留的吞键状态，避免漏收 UP 导致卡死
                    swallowingSecondPress = false
                    val withinWindow = lastShortTapUpTimeMs > 0L &&
                        (now - lastShortTapUpTimeMs) <= config.doublePressWindowMs
                    if (withinWindow && canTrigger(now, config.cooldownMs)) {
                        lastShortTapUpTimeMs = 0L
                        trackingFirstTap = false
                        swallowingSecondPress = true
                        markTriggered(now)
                        onTrigger()
                        return true
                    }
                    firstDownTimeMs = now
                    trackingFirstTap = true
                    return false
                }
                if (swallowingSecondPress) {
                    return true
                }
                // 用户长按连续调节音量时，取消作为双击第 1 下记录
                trackingFirstTap = false
                lastShortTapUpTimeMs = 0L
                return false
            }

            KeyEvent.ACTION_UP -> {
                if (swallowingSecondPress) {
                    swallowingSecondPress = false
                    return true
                }
                if (!isCanceled && trackingFirstTap && (now - firstDownTimeMs) < MAX_SHORT_TAP_DOWN_MS) {
                    lastShortTapUpTimeMs = now
                } else {
                    lastShortTapUpTimeMs = 0L
                }
                trackingFirstTap = false
                return false
            }
        }
        return false
    }

    private fun handleLongPress(
        action: Int,
        keyCode: Int,
        repeatCount: Int,
        isCanceled: Boolean,
        config: Config
    ): Boolean {
        when (action) {
            KeyEvent.ACTION_DOWN -> {
                if (repeatCount == 0) {
                    cancelLongPressTimer()
                    isHeld = true
                    longPressTriggered = false
                    onLongPressWaitingChanged(true, config.longPressThresholdMs)
                    pendingLongPressTask = scheduler.postDelayed(config.longPressThresholdMs) {
                        if (isHeld && !longPressTriggered) {
                            if (!shouldTriggerNow()) {
                                reset()
                                return@postDelayed
                            }
                            longPressTriggered = true
                            onLongPressWaitingChanged(false, 0L)
                            val now = clockMs()
                            if (canTrigger(now, config.cooldownMs)) {
                                markTriggered(now)
                                onTrigger()
                            }
                        }
                    }
                }
                return true
            }

            KeyEvent.ACTION_UP -> {
                cancelLongPressTimer()
                val wasTriggered = longPressTriggered
                val wasHeld = isHeld
                isHeld = false
                longPressTriggered = false
                onLongPressWaitingChanged(false, 0L)
                if (wasHeld && !wasTriggered && !isCanceled) {
                    onSinglePressFallback(keyCode)
                }
                return true
            }
        }
        return false
    }

    private fun canTrigger(nowMs: Long, cooldownMs: Long): Boolean =
        (nowMs - lastTriggerTimeMs) >= cooldownMs

    private fun markTriggered(nowMs: Long) {
        lastTriggerTimeMs = nowMs
    }

    private fun cancelLongPressTimer() {
        pendingLongPressTask?.cancel()
        pendingLongPressTask = null
    }

    private fun hasActiveGestureState(): Boolean =
        isHeld || longPressTriggered || pendingLongPressTask != null ||
            trackingFirstTap || swallowingSecondPress

    fun reset() {
        cancelLongPressTimer()
        isHeld = false
        longPressTriggered = false
        trackingFirstTap = false
        lastShortTapUpTimeMs = 0L
        swallowingSecondPress = false
        onLongPressWaitingChanged(false, 0L)
    }
}
