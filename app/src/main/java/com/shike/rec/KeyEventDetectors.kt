package com.shike.rec

import android.view.KeyEvent

internal class LongPressDetector(
    private val scheduler: KeyEventTriggerEngine.Scheduler,
    private val clockMs: () -> Long,
    private val cooldown: TriggerCooldownGate,
    private val shouldTriggerNow: () -> Boolean,
    private val onTrigger: () -> Unit,
    private val onSinglePressFallback: (keyCode: Int) -> Unit,
    private val onWaitingChanged: (waiting: Boolean, thresholdMs: Long) -> Unit,
    private val onAbortReset: () -> Unit
) {
    private var isHeld = false
    private var longPressTriggered = false
    private var pendingTask: KeyEventTriggerEngine.Cancellable? = null

    fun handle(action: Int, keyCode: Int, repeatCount: Int, isCanceled: Boolean, config: KeyEventTriggerEngine.Config): Boolean {
        return when (action) {
            KeyEvent.ACTION_DOWN -> {
                if (repeatCount == 0) scheduleLongPress(config)
                true
            }
            KeyEvent.ACTION_UP -> {
                cancelTimer()
                val wasTriggered = longPressTriggered
                val wasHeld = isHeld
                isHeld = false
                longPressTriggered = false
                onWaitingChanged(false, 0L)
                if (wasHeld && !wasTriggered && !isCanceled) onSinglePressFallback(keyCode)
                true
            }
            else -> false
        }
    }

    private fun scheduleLongPress(config: KeyEventTriggerEngine.Config) {
        cancelTimer()
        isHeld = true
        longPressTriggered = false
        onWaitingChanged(true, config.longPressThresholdMs)
        pendingTask = scheduler.postDelayed(config.longPressThresholdMs) {
            if (isHeld && !longPressTriggered) {
                if (!shouldTriggerNow()) {
                    onAbortReset()
                    return@postDelayed
                }
                longPressTriggered = true
                onWaitingChanged(false, 0L)
                val now = clockMs()
                if (cooldown.canTrigger(now, config.cooldownMs)) {
                    cooldown.markTriggered(now)
                    onTrigger()
                }
            }
        }
    }

    private fun cancelTimer() {
        pendingTask?.cancel()
        pendingTask = null
    }

    fun hasActiveState(): Boolean = isHeld || longPressTriggered || pendingTask != null

    fun reset() {
        cancelTimer()
        isHeld = false
        longPressTriggered = false
        onWaitingChanged(false, 0L)
    }
}

internal class VolumePairComboDetector(
    private val clockMs: () -> Long,
    private val cooldown: TriggerCooldownGate,
    private val shouldTriggerNow: () -> Boolean,
    private val onTrigger: () -> Unit,
    private val onAbortReset: () -> Unit
) {
    private companion object {
        const val MAX_SHORT_TAP_DOWN_MS = 300L
        const val MAX_PAIR_SEQUENTIAL_WINDOW_MS = 350L
    }

    private class PairSideState(
        var held: Boolean = false,
        var downTimeMs: Long = 0L,
        var hadRepeat: Boolean = false,
        var lastShortUpTimeMs: Long = 0L
    ) {
        fun clear() {
            held = false; downTimeMs = 0L; hadRepeat = false; lastShortUpTimeMs = 0L
        }
    }

    private val upSide = PairSideState()
    private val downSide = PairSideState()
    private var swallowingKeyCode = 0

    fun handle(action: Int, keyCode: Int, repeatCount: Int, isCanceled: Boolean, config: KeyEventTriggerEngine.Config): Boolean {
        val now = clockMs()
        val current = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) upSide else downSide
        val other = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) downSide else upSide
        return when (action) {
            KeyEvent.ACTION_DOWN -> handleDown(now, keyCode, repeatCount, current, other, config)
            KeyEvent.ACTION_UP -> handleUp(now, keyCode, isCanceled, current)
            else -> false
        }
    }

    private fun handleDown(
        now: Long,
        keyCode: Int,
        repeatCount: Int,
        current: PairSideState,
        other: PairSideState,
        config: KeyEventTriggerEngine.Config
    ): Boolean {
        if (repeatCount == 0) {
            if (swallowingKeyCode == keyCode) swallowingKeyCode = 0
            val seqWindowMs = minOf(config.comboWindowMs, MAX_PAIR_SEQUENTIAL_WINDOW_MS)
            val simultaneous = other.held && !other.hadRepeat && (now - other.downTimeMs) <= config.comboWindowMs
            val sequential = other.lastShortUpTimeMs > 0L && (now - other.lastShortUpTimeMs) <= seqWindowMs
            if ((simultaneous || sequential) && cooldown.canTrigger(now, config.cooldownMs)) {
                if (!shouldTriggerNow()) {
                    onAbortReset()
                    return false
                }
                reset()
                swallowingKeyCode = keyCode
                cooldown.markTriggered(now)
                onTrigger()
                return true
            }
            current.held = true; current.downTimeMs = now; current.hadRepeat = false; current.lastShortUpTimeMs = 0L
            return false
        }
        if (swallowingKeyCode == keyCode) return true
        current.hadRepeat = true
        current.lastShortUpTimeMs = 0L
        return false
    }

    private fun handleUp(now: Long, keyCode: Int, isCanceled: Boolean, current: PairSideState): Boolean {
        if (swallowingKeyCode == keyCode) {
            swallowingKeyCode = 0
            return true
        }
        current.lastShortUpTimeMs = if (!isCanceled && current.held && !current.hadRepeat && (now - current.downTimeMs) < MAX_SHORT_TAP_DOWN_MS) now else 0L
        current.held = false
        current.hadRepeat = false
        return false
    }

    fun hasActiveState(): Boolean =
        upSide.held || downSide.held || upSide.lastShortUpTimeMs > 0L || downSide.lastShortUpTimeMs > 0L || swallowingKeyCode != 0

    fun reset() {
        upSide.clear()
        downSide.clear()
        swallowingKeyCode = 0
    }
}

internal class VolumePowerComboDetector(
    private val scheduler: KeyEventTriggerEngine.Scheduler,
    private val clockMs: () -> Long,
    private val cooldown: TriggerCooldownGate,
    private val shouldTriggerNow: () -> Boolean,
    private val onTrigger: () -> Unit,
    private val onComboWaitingChanged: (waiting: Boolean, windowMs: Long) -> Unit,
    private val onAbortReset: () -> Unit
) {
    private companion object {
        const val MAX_SHORT_TAP_DOWN_MS = 300L
        const val POWER_SIGNAL_DEDUP_MS = 250L
    }

    private var volHeld = false
    private var volDownTimeMs = 0L
    private var volHadRepeat = false
    private var volLastShortUpTimeMs = 0L
    private var lastPowerSignalTimeMs = 0L
    private var lastDirectPowerKeyTimeMs = 0L
    private var swallowingVol = false
    private var pendingWaitTask: KeyEventTriggerEngine.Cancellable? = null

    fun onDirectPowerDown(config: KeyEventTriggerEngine.Config) {
        lastDirectPowerKeyTimeMs = clockMs()
        processPowerSignal(config)
    }

    fun onPowerSignal(config: KeyEventTriggerEngine.Config): Boolean {
        val now = clockMs()
        if (lastDirectPowerKeyTimeMs > 0L && (now - lastDirectPowerKeyTimeMs) <= POWER_SIGNAL_DEDUP_MS) return false
        return processPowerSignal(config)
    }

    fun handleVolumeKey(action: Int, repeatCount: Int, isCanceled: Boolean, config: KeyEventTriggerEngine.Config): Boolean {
        val now = clockMs()
        return when (action) {
            KeyEvent.ACTION_DOWN -> handleVolumeDown(now, repeatCount, config)
            KeyEvent.ACTION_UP -> handleVolumeUp(now, isCanceled, config)
            else -> false
        }
    }

    private fun handleVolumeDown(now: Long, repeatCount: Int, config: KeyEventTriggerEngine.Config): Boolean {
        if (repeatCount == 0) {
            swallowingVol = false
            val powerRecent = lastPowerSignalTimeMs > 0L && (now - lastPowerSignalTimeMs) <= config.comboWindowMs
            if (powerRecent && cooldown.canTrigger(now, config.cooldownMs)) {
                if (!shouldTriggerNow()) {
                    onAbortReset()
                    return false
                }
                clearTriggerState()
                swallowingVol = true
                cooldown.markTriggered(now)
                onTrigger()
                return true
            }
            volHeld = true; volDownTimeMs = now; volHadRepeat = false; volLastShortUpTimeMs = 0L
            scheduleWait(config.comboWindowMs)
            return false
        }
        if (swallowingVol) return true
        volHadRepeat = true
        volLastShortUpTimeMs = 0L
        return false
    }

    private fun handleVolumeUp(now: Long, isCanceled: Boolean, config: KeyEventTriggerEngine.Config): Boolean {
        if (swallowingVol) {
            swallowingVol = false
            return true
        }
        val cleanShortTap = !isCanceled && volHeld && !volHadRepeat && (now - volDownTimeMs) < MAX_SHORT_TAP_DOWN_MS
        volHeld = false
        volHadRepeat = false
        if (cleanShortTap) {
            volLastShortUpTimeMs = now
            scheduleWait(config.comboWindowMs)
        } else {
            volLastShortUpTimeMs = 0L
            cancelWaitTimer()
        }
        return false
    }

    private fun processPowerSignal(config: KeyEventTriggerEngine.Config): Boolean {
        val now = clockMs()
        val volHeldValid = volHeld && !volHadRepeat && (now - volDownTimeMs) <= config.comboWindowMs
        val volTapValid = volLastShortUpTimeMs > 0L && (now - volLastShortUpTimeMs) <= config.comboWindowMs
        if ((volHeldValid || volTapValid) && cooldown.canTrigger(now, config.cooldownMs)) {
            if (!shouldTriggerNow()) {
                onAbortReset()
                return false
            }
            clearTriggerState()
            cooldown.markTriggered(now)
            onTrigger()
            return true
        }
        if (cooldown.canTrigger(now, config.cooldownMs)) {
            lastPowerSignalTimeMs = now
            scheduleWait(config.comboWindowMs)
        }
        return false
    }

    private fun scheduleWait(windowMs: Long) {
        cancelWaitTimer(notify = false)
        onComboWaitingChanged(true, windowMs)
        pendingWaitTask = scheduler.postDelayed(windowMs) {
            pendingWaitTask = null
            onComboWaitingChanged(false, 0L)
        }
    }

    private fun cancelWaitTimer(notify: Boolean = true) {
        val hadTask = pendingWaitTask != null
        pendingWaitTask?.cancel()
        pendingWaitTask = null
        if (notify && hadTask) onComboWaitingChanged(false, 0L)
    }

    private fun clearTriggerState() {
        volHeld = false; volDownTimeMs = 0L; volHadRepeat = false
        volLastShortUpTimeMs = 0L; lastPowerSignalTimeMs = 0L; swallowingVol = false
        cancelWaitTimer()
    }

    fun hasActiveState(): Boolean =
        volHeld || volLastShortUpTimeMs > 0L || lastPowerSignalTimeMs > 0L ||
            lastDirectPowerKeyTimeMs > 0L || swallowingVol || pendingWaitTask != null

    fun reset() {
        cancelWaitTimer(notify = false)
        volHeld = false; volDownTimeMs = 0L; volHadRepeat = false; volLastShortUpTimeMs = 0L
        lastPowerSignalTimeMs = 0L; lastDirectPowerKeyTimeMs = 0L; swallowingVol = false
        onComboWaitingChanged(false, 0L)
    }
}
