package com.shike.rec

import android.view.KeyEvent

internal class TriggerCooldownGate {
    private var lastTriggerTimeMs = -10_000L

    fun canTrigger(nowMs: Long, cooldownMs: Long): Boolean = (nowMs - lastTriggerTimeMs) >= cooldownMs

    fun markTriggered(nowMs: Long) {
        lastTriggerTimeMs = nowMs
    }
}

internal class DoublePressDetector(
    private val clockMs: () -> Long,
    private val cooldown: TriggerCooldownGate,
    private val onTrigger: () -> Unit
) {
    private companion object {
        const val MAX_SHORT_TAP_DOWN_MS = 300L
    }

    private var firstDownTimeMs = 0L
    private var trackingFirstTap = false
    private var lastShortTapUpTimeMs = 0L
    private var swallowingSecondPress = false

    fun handle(action: Int, repeatCount: Int, isCanceled: Boolean, config: KeyEventTriggerEngine.Config): Boolean {
        val now = clockMs()
        return when (action) {
            KeyEvent.ACTION_DOWN -> handleDown(now, repeatCount, config)
            KeyEvent.ACTION_UP -> handleUp(now, isCanceled)
            else -> false
        }
    }

    private fun handleDown(now: Long, repeatCount: Int, config: KeyEventTriggerEngine.Config): Boolean {
        if (repeatCount == 0) {
            swallowingSecondPress = false
            val withinWindow = lastShortTapUpTimeMs > 0L && (now - lastShortTapUpTimeMs) <= config.doublePressWindowMs
            if (withinWindow && cooldown.canTrigger(now, config.cooldownMs)) {
                lastShortTapUpTimeMs = 0L
                trackingFirstTap = false
                swallowingSecondPress = true
                cooldown.markTriggered(now)
                onTrigger()
                return true
            }
            firstDownTimeMs = now
            trackingFirstTap = true
            return false
        }
        if (swallowingSecondPress) return true
        trackingFirstTap = false
        lastShortTapUpTimeMs = 0L
        return false
    }

    private fun handleUp(now: Long, isCanceled: Boolean): Boolean {
        if (swallowingSecondPress) {
            swallowingSecondPress = false
            return true
        }
        lastShortTapUpTimeMs = if (!isCanceled && trackingFirstTap && (now - firstDownTimeMs) < MAX_SHORT_TAP_DOWN_MS) now else 0L
        trackingFirstTap = false
        return false
    }

    fun hasActiveState(): Boolean = trackingFirstTap || swallowingSecondPress

    fun reset() {
        trackingFirstTap = false
        lastShortTapUpTimeMs = 0L
        swallowingSecondPress = false
    }
}

/**
 * 纯 Kotlin 物理按键触发状态机，解耦系统 Handler 以便进行确定性单元测试：
 * 1. 双击模式：第 1 次短按完全放行，规定窗口内第 2 次按下立即吞掉并触发。
 * 2. 长按模式：每次全新 ACTION_DOWN (repeatCount == 0) 强制复位残留状态，取消事件不误补发音量调整。
 * 3. 双音量键组合模式（上键+下键）：支持同时按住或一体跷跷板键极速交替轻按。
 * 4. 音量+电源组合模式（上键+电源 / 下键+电源）：兼容直接 KEYCODE_POWER 与系统亮/灭屏广播。
 */
class KeyEventTriggerEngine(
    scheduler: Scheduler,
    clockMs: () -> Long,
    onTrigger: () -> Unit,
    onSinglePressFallback: (keyCode: Int) -> Unit,
    onLongPressWaitingChanged: (waiting: Boolean, thresholdMs: Long) -> Unit = { _, _ -> },
    shouldTriggerNow: () -> Boolean = { true },
    onComboWaitingChanged: (waiting: Boolean, windowMs: Long) -> Unit = { _, _ -> }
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

    private val cooldownGate = TriggerCooldownGate()
    private val doublePressDetector = DoublePressDetector(clockMs, cooldownGate, onTrigger)
    private val longPressDetector = LongPressDetector(
        scheduler, clockMs, cooldownGate, shouldTriggerNow, onTrigger,
        onSinglePressFallback, onLongPressWaitingChanged, onAbortReset = { reset() }
    )
    private val volumePairDetector = VolumePairComboDetector(
        clockMs, cooldownGate, shouldTriggerNow, onTrigger, onAbortReset = { reset() }
    )
    private val volumePowerDetector = VolumePowerComboDetector(
        scheduler, clockMs, cooldownGate, shouldTriggerNow, onTrigger,
        onComboWaitingChanged, onAbortReset = { reset() }
    )

    private var activeMode: TriggerMode? = null

    fun onKeyEvent(action: Int, keyCode: Int, repeatCount: Int, isCanceled: Boolean, config: Config): Boolean {
        if (!config.enabled || config.inCallOrRinging) {
            if (hasActiveGestureState()) reset()
            return false
        }
        syncActiveMode(config.mode)
        return when (config.mode.kind) {
            TriggerKind.DOUBLE_PRESS -> {
                if (keyCode != config.mode.keyCode) false
                else doublePressDetector.handle(action, repeatCount, isCanceled, config)
            }
            TriggerKind.LONG_PRESS -> {
                if (keyCode != config.mode.keyCode) false
                else longPressDetector.handle(action, keyCode, repeatCount, isCanceled, config)
            }
            TriggerKind.VOLUME_PAIR_COMBO -> {
                if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) false
                else volumePairDetector.handle(action, keyCode, repeatCount, isCanceled, config)
            }
            TriggerKind.VOLUME_POWER_COMBO -> handleVolumePowerEvent(action, keyCode, repeatCount, isCanceled, config)
        }
    }

    private fun handleVolumePowerEvent(
        action: Int,
        keyCode: Int,
        repeatCount: Int,
        isCanceled: Boolean,
        config: Config
    ): Boolean {
        if (keyCode == KeyEvent.KEYCODE_POWER) {
            if (action == KeyEvent.ACTION_DOWN && repeatCount == 0) {
                volumePowerDetector.onDirectPowerDown(config)
            }
            // 电源键永不吞掉，确保锁屏/点亮与系统安全动作始终正常
            return false
        }
        if (keyCode != config.mode.keyCode) return false
        return volumePowerDetector.handleVolumeKey(action, repeatCount, isCanceled, config)
    }

    /**
     * 供服务在收到系统 ACTION_SCREEN_OFF / ACTION_SCREEN_ON 广播时调用，
     * 兼容绝大多数不向无障碍服务派发 KEYCODE_POWER 的 Android 设备。
     */
    fun onPowerSignal(config: Config): Boolean {
        if (!config.enabled || config.inCallOrRinging) {
            if (hasActiveGestureState()) reset()
            return false
        }
        syncActiveMode(config.mode)
        if (config.mode.kind != TriggerKind.VOLUME_POWER_COMBO) return false
        return volumePowerDetector.onPowerSignal(config)
    }

    private fun syncActiveMode(mode: TriggerMode) {
        if (activeMode != null && activeMode != mode) reset()
        activeMode = mode
    }

    private fun hasActiveGestureState(): Boolean =
        doublePressDetector.hasActiveState() ||
            longPressDetector.hasActiveState() ||
            volumePairDetector.hasActiveState() ||
            volumePowerDetector.hasActiveState()

    fun reset() {
        doublePressDetector.reset()
        longPressDetector.reset()
        volumePairDetector.reset()
        volumePowerDetector.reset()
    }
}
