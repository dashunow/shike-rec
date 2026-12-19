package com.shike.rec

import android.view.KeyEvent

/**
 * 纯 Kotlin 物理按键触发状态机，解耦系统 Handler 以便进行确定性单元测试：
 * 1. 双击模式：第 1 次短按完全放行（不破坏长按调音量/快门/翻页），规定窗口内第 2 次按下立即吞掉并触发。
 * 2. 长按模式：每次全新 ACTION_DOWN (repeatCount == 0) 强制复位残留状态，彻底修复漏收 ACTION_UP 后卡死的问题；
 *    取消事件 (isCanceled) 不会误补发音量调整。
 * 3. 双音量键组合模式（上键+下键）：支持同时按住或一体跷跷板键极速交替轻按；仅在触发时平衡吞掉第 2 个键。
 * 4. 音量+电源组合模式（上键+电源 / 下键+电源）：同时兼容直接 KEYCODE_POWER 与系统亮/灭屏广播（ACTION_SCREEN_OFF/ON），
 *    电源键永不吞掉，250ms 内去重避免双触发。
 */
class KeyEventTriggerEngine(
    private val scheduler: Scheduler,
    private val clockMs: () -> Long,
    private val onTrigger: () -> Unit,
    private val onSinglePressFallback: (keyCode: Int) -> Unit,
    private val onLongPressWaitingChanged: (waiting: Boolean, thresholdMs: Long) -> Unit = { _, _ -> },
    private val shouldTriggerNow: () -> Boolean = { true },
    private val onComboWaitingChanged: (waiting: Boolean, windowMs: Long) -> Unit = { _, _ -> }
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
        val inCallOrRinging: Boolean = false,
        val comboWindowMs: Long = 600L
    )

    companion object {
        private const val MAX_SHORT_TAP_DOWN_MS = 300L
        private const val MAX_PAIR_SEQUENTIAL_WINDOW_MS = 350L
        private const val POWER_SIGNAL_DEDUP_MS = 250L
    }

    private var activeMode: TriggerMode? = null

    // 长按状态
    private var isHeld = false
    private var longPressTriggered = false
    private var pendingLongPressTask: Cancellable? = null

    // 双击状态
    private var firstDownTimeMs = 0L
    private var trackingFirstTap = false
    private var lastShortTapUpTimeMs = 0L
    private var swallowingSecondPress = false

    // 音量上+下组合状态
    private var pairUpHeld = false
    private var pairUpDownTimeMs = 0L
    private var pairUpHadRepeat = false
    private var pairUpLastShortUpTimeMs = 0L
    private var pairDownHeld = false
    private var pairDownDownTimeMs = 0L
    private var pairDownHadRepeat = false
    private var pairDownLastShortUpTimeMs = 0L
    private var swallowingPairKeyCode = 0

    // 音量+电源组合状态
    private var comboVolHeld = false
    private var comboVolDownTimeMs = 0L
    private var comboVolHadRepeat = false
    private var comboVolLastShortUpTimeMs = 0L
    private var lastPowerSignalTimeMs = 0L
    private var lastDirectPowerKeyTimeMs = 0L
    private var swallowingPowerComboVol = false
    private var pendingComboWaitTask: Cancellable? = null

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
        syncActiveMode(config.mode)
        return when (config.mode.kind) {
            TriggerKind.DOUBLE_PRESS -> {
                if (keyCode != config.mode.keyCode) return false
                handleDoublePress(action, repeatCount, isCanceled, config)
            }

            TriggerKind.LONG_PRESS -> {
                if (keyCode != config.mode.keyCode) return false
                handleLongPress(action, keyCode, repeatCount, isCanceled, config)
            }

            TriggerKind.VOLUME_PAIR_COMBO -> {
                if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
                    return false
                }
                handleVolumePairCombo(action, keyCode, repeatCount, isCanceled, config)
            }

            TriggerKind.VOLUME_POWER_COMBO -> {
                if (keyCode == KeyEvent.KEYCODE_POWER) {
                    if (action == KeyEvent.ACTION_DOWN && repeatCount == 0) {
                        lastDirectPowerKeyTimeMs = clockMs()
                        processPowerSignal(config)
                    }
                    // 电源键永不吞掉，确保锁屏/点亮与系统安全动作始终正常
                    return false
                }
                if (keyCode != config.mode.keyCode) return false
                handleVolumePowerComboKey(action, repeatCount, isCanceled, config)
            }
        }
    }

    /**
     * 供服务在收到系统 ACTION_SCREEN_OFF / ACTION_SCREEN_ON 广播时调用，
     * 兼容绝大多数不向无障碍服务派发 KEYCODE_POWER 的 Android 设备。
     */
    fun onPowerSignal(config: Config): Boolean {
        if (!config.enabled || config.inCallOrRinging) {
            if (hasActiveGestureState()) {
                reset()
            }
            return false
        }
        syncActiveMode(config.mode)
        if (config.mode.kind != TriggerKind.VOLUME_POWER_COMBO) {
            return false
        }
        val now = clockMs()
        if (lastDirectPowerKeyTimeMs > 0L && (now - lastDirectPowerKeyTimeMs) <= POWER_SIGNAL_DEDUP_MS) {
            return false
        }
        return processPowerSignal(config)
    }

    private fun syncActiveMode(mode: TriggerMode) {
        if (activeMode != null && activeMode != mode) {
            reset()
        }
        activeMode = mode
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

    private fun handleVolumePairCombo(
        action: Int,
        keyCode: Int,
        repeatCount: Int,
        isCanceled: Boolean,
        config: Config
    ): Boolean {
        val now = clockMs()
        val isUpKey = keyCode == KeyEvent.KEYCODE_VOLUME_UP
        val seqWindowMs = minOf(config.comboWindowMs, MAX_PAIR_SEQUENTIAL_WINDOW_MS)

        when (action) {
            KeyEvent.ACTION_DOWN -> {
                if (repeatCount == 0) {
                    if (swallowingPairKeyCode == keyCode) {
                        swallowingPairKeyCode = 0
                    }
                    val otherHeld = if (isUpKey) pairDownHeld else pairUpHeld
                    val otherHadRepeat = if (isUpKey) pairDownHadRepeat else pairUpHadRepeat
                    val otherDownTimeMs = if (isUpKey) pairDownDownTimeMs else pairUpDownTimeMs
                    val otherLastShortUpMs = if (isUpKey) pairDownLastShortUpTimeMs else pairUpLastShortUpTimeMs

                    val simultaneousMatch = otherHeld && !otherHadRepeat &&
                        (now - otherDownTimeMs) <= config.comboWindowMs
                    val sequentialMatch = otherLastShortUpMs > 0L &&
                        (now - otherLastShortUpMs) <= seqWindowMs

                    if ((simultaneousMatch || sequentialMatch) && canTrigger(now, config.cooldownMs)) {
                        if (!shouldTriggerNow()) {
                            reset()
                            return false
                        }
                        clearPairState()
                        swallowingPairKeyCode = keyCode
                        markTriggered(now)
                        onTrigger()
                        return true
                    }

                    if (isUpKey) {
                        pairUpHeld = true
                        pairUpDownTimeMs = now
                        pairUpHadRepeat = false
                        pairUpLastShortUpTimeMs = 0L
                    } else {
                        pairDownHeld = true
                        pairDownDownTimeMs = now
                        pairDownHadRepeat = false
                        pairDownLastShortUpTimeMs = 0L
                    }
                    return false
                }

                if (swallowingPairKeyCode == keyCode) {
                    return true
                }
                if (isUpKey) {
                    pairUpHadRepeat = true
                    pairUpLastShortUpTimeMs = 0L
                } else {
                    pairDownHadRepeat = true
                    pairDownLastShortUpTimeMs = 0L
                }
                return false
            }

            KeyEvent.ACTION_UP -> {
                if (swallowingPairKeyCode == keyCode) {
                    swallowingPairKeyCode = 0
                    return true
                }
                if (isUpKey) {
                    pairUpLastShortUpTimeMs = if (!isCanceled && pairUpHeld && !pairUpHadRepeat &&
                        (now - pairUpDownTimeMs) < MAX_SHORT_TAP_DOWN_MS
                    ) {
                        now
                    } else {
                        0L
                    }
                    pairUpHeld = false
                    pairUpHadRepeat = false
                } else {
                    pairDownLastShortUpTimeMs = if (!isCanceled && pairDownHeld && !pairDownHadRepeat &&
                        (now - pairDownDownTimeMs) < MAX_SHORT_TAP_DOWN_MS
                    ) {
                        now
                    } else {
                        0L
                    }
                    pairDownHeld = false
                    pairDownHadRepeat = false
                }
                return false
            }
        }
        return false
    }

    private fun handleVolumePowerComboKey(
        action: Int,
        repeatCount: Int,
        isCanceled: Boolean,
        config: Config
    ): Boolean {
        val now = clockMs()
        when (action) {
            KeyEvent.ACTION_DOWN -> {
                if (repeatCount == 0) {
                    swallowingPowerComboVol = false
                    val powerRecent = lastPowerSignalTimeMs > 0L &&
                        (now - lastPowerSignalTimeMs) <= config.comboWindowMs
                    if (powerRecent && canTrigger(now, config.cooldownMs)) {
                        if (!shouldTriggerNow()) {
                            reset()
                            return false
                        }
                        clearPowerComboTriggerState()
                        swallowingPowerComboVol = true
                        markTriggered(now)
                        onTrigger()
                        return true
                    }
                    comboVolHeld = true
                    comboVolDownTimeMs = now
                    comboVolHadRepeat = false
                    comboVolLastShortUpTimeMs = 0L
                    scheduleComboWait(config.comboWindowMs)
                    return false
                }

                if (swallowingPowerComboVol) {
                    return true
                }
                comboVolHadRepeat = true
                comboVolLastShortUpTimeMs = 0L
                return false
            }

            KeyEvent.ACTION_UP -> {
                if (swallowingPowerComboVol) {
                    swallowingPowerComboVol = false
                    return true
                }
                val wasCleanShortTap = !isCanceled && comboVolHeld && !comboVolHadRepeat &&
                    (now - comboVolDownTimeMs) < MAX_SHORT_TAP_DOWN_MS
                comboVolHeld = false
                comboVolHadRepeat = false
                if (wasCleanShortTap) {
                    comboVolLastShortUpTimeMs = now
                    scheduleComboWait(config.comboWindowMs)
                } else {
                    comboVolLastShortUpTimeMs = 0L
                    cancelComboWaitTimer()
                }
                return false
            }
        }
        return false
    }

    private fun processPowerSignal(config: Config): Boolean {
        val now = clockMs()
        val volHeldValid = comboVolHeld && !comboVolHadRepeat &&
            (now - comboVolDownTimeMs) <= config.comboWindowMs
        val volTapValid = comboVolLastShortUpTimeMs > 0L &&
            (now - comboVolLastShortUpTimeMs) <= config.comboWindowMs

        if ((volHeldValid || volTapValid) && canTrigger(now, config.cooldownMs)) {
            if (!shouldTriggerNow()) {
                reset()
                return false
            }
            clearPowerComboTriggerState()
            markTriggered(now)
            onTrigger()
            return true
        }

        if (canTrigger(now, config.cooldownMs)) {
            lastPowerSignalTimeMs = now
            scheduleComboWait(config.comboWindowMs)
        }
        return false
    }

    private fun scheduleComboWait(windowMs: Long) {
        cancelComboWaitTimer(notify = false)
        onComboWaitingChanged(true, windowMs)
        pendingComboWaitTask = scheduler.postDelayed(windowMs) {
            pendingComboWaitTask = null
            onComboWaitingChanged(false, 0L)
        }
    }

    private fun cancelComboWaitTimer(notify: Boolean = true) {
        val hadTask = pendingComboWaitTask != null
        pendingComboWaitTask?.cancel()
        pendingComboWaitTask = null
        if (notify && hadTask) {
            onComboWaitingChanged(false, 0L)
        }
    }

    private fun clearPairState() {
        pairUpHeld = false
        pairUpDownTimeMs = 0L
        pairUpHadRepeat = false
        pairUpLastShortUpTimeMs = 0L
        pairDownHeld = false
        pairDownDownTimeMs = 0L
        pairDownHadRepeat = false
        pairDownLastShortUpTimeMs = 0L
        swallowingPairKeyCode = 0
    }

    private fun clearPowerComboTriggerState() {
        comboVolHeld = false
        comboVolDownTimeMs = 0L
        comboVolHadRepeat = false
        comboVolLastShortUpTimeMs = 0L
        lastPowerSignalTimeMs = 0L
        swallowingPowerComboVol = false
        cancelComboWaitTimer()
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
            trackingFirstTap || swallowingSecondPress ||
            pairUpHeld || pairDownHeld ||
            pairUpLastShortUpTimeMs > 0L || pairDownLastShortUpTimeMs > 0L ||
            swallowingPairKeyCode != 0 ||
            comboVolHeld || comboVolLastShortUpTimeMs > 0L ||
            lastPowerSignalTimeMs > 0L || lastDirectPowerKeyTimeMs > 0L ||
            swallowingPowerComboVol || pendingComboWaitTask != null

    fun reset() {
        cancelLongPressTimer()
        cancelComboWaitTimer(notify = false)
        isHeld = false
        longPressTriggered = false
        trackingFirstTap = false
        lastShortTapUpTimeMs = 0L
        swallowingSecondPress = false
        clearPairState()
        comboVolHeld = false
        comboVolDownTimeMs = 0L
        comboVolHadRepeat = false
        comboVolLastShortUpTimeMs = 0L
        lastPowerSignalTimeMs = 0L
        lastDirectPowerKeyTimeMs = 0L
        swallowingPowerComboVol = false
        onLongPressWaitingChanged(false, 0L)
        onComboWaitingChanged(false, 0L)
    }
}
