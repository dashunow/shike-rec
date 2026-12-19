package com.shike.rec

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat

class VolumeKeyAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var keyWakeLock: PowerManager.WakeLock? = null
    private var pendingBridgeFallbackCheck: Runnable? = null
    private var isScreenReceiverRegistered = false

    private val scheduler = object : KeyEventTriggerEngine.Scheduler {
        override fun postDelayed(delayMs: Long, action: () -> Unit): KeyEventTriggerEngine.Cancellable {
            val runnable = Runnable { action() }
            mainHandler.postDelayed(runnable, delayMs)
            return object : KeyEventTriggerEngine.Cancellable {
                override fun cancel() {
                    mainHandler.removeCallbacks(runnable)
                }
            }
        }
    }

    private val triggerEngine = KeyEventTriggerEngine(
        scheduler = scheduler,
        clockMs = { SystemClock.elapsedRealtime() },
        onTrigger = { handleTriggerRecording() },
        onSinglePressFallback = { keyCode -> adjustSystemVolume(keyCode) },
        onLongPressWaitingChanged = { waiting, thresholdMs ->
            if (waiting) {
                acquireShortKeyWakeLock(thresholdMs + 500L)
            } else {
                releaseShortKeyWakeLock()
            }
        },
        shouldTriggerNow = { ShiKePrefs.isVolumeKeyEnabled(this) && !isInCallOrRinging() },
        onComboWaitingChanged = { waiting, windowMs ->
            if (waiting) {
                acquireShortKeyWakeLock(windowMs + 500L)
            } else {
                releaseShortKeyWakeLock()
            }
        }
    )

    private val screenEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_OFF || action == Intent.ACTION_SCREEN_ON) {
                triggerEngine.onPowerSignal(currentTriggerConfig())
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(
            this,
            screenEventReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        isScreenReceiverRegistered = true
    }

    private fun currentTriggerConfig(): KeyEventTriggerEngine.Config =
        KeyEventTriggerEngine.Config(
            enabled = ShiKePrefs.isVolumeKeyEnabled(this),
            mode = ShiKePrefs.getTriggerMode(this),
            longPressThresholdMs = ShiKePrefs.getLongPressThresholdMs(this),
            inCallOrRinging = isInCallOrRinging(),
            comboWindowMs = ShiKePrefs.getComboWindowMs(this)
        )

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP &&
            keyCode != KeyEvent.KEYCODE_VOLUME_DOWN &&
            keyCode != KeyEvent.KEYCODE_POWER
        ) {
            return false
        }

        val handled = triggerEngine.onKeyEvent(
            action = event.action,
            keyCode = keyCode,
            repeatCount = event.repeatCount,
            isCanceled = event.isCanceled,
            config = currentTriggerConfig()
        )
        return if (keyCode == KeyEvent.KEYCODE_POWER) false else handled
    }

    private fun isInCallOrRinging(): Boolean {
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager
        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        return mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun handleTriggerRecording() {
        if (RecordingStateHolder.isRecordingNow()) {
            cancelPendingBridgeFallback()
            AudioRecorderService.stopRecording(this)
            return
        }

        if (!ShiKePrefs.isVolumeKeyEnabled(this) || isInCallOrRinging()) {
            return
        }

        if (!ShiKePrefs.hasAcceptedOnboarding(this)) {
            RecordingStateHolder.update { it.copy(lastError = "请先在首页阅读并同意用户协议") }
            HapticFeedbackHelper.vibrateError(this)
            AudioRecorderService.showRecoveryNotification(
                context = this,
                title = "请先完成拾刻首次启动确认",
                message = "请点击进入首页查看纯本地无网声明并同意用户协议后再使用快捷记录。",
                targetActivity = MainActivity::class.java
            )
            return
        }

        if (!AudioRecorderService.hasRecordPermission(this)) {
            RecordingStateHolder.update { it.copy(lastError = "未授予麦克风权限，无法开始记录") }
            HapticFeedbackHelper.vibrateError(this)
            AudioRecorderService.showRecoveryNotification(
                context = this,
                title = "拾刻缺少麦克风权限",
                message = "请点击进入首页授权麦克风后再使用物理按键快捷记录。",
                targetActivity = MainActivity::class.java
            )
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14/15：通过透明瞬态 Activity 满足 while-in-use 麦克风前台服务要求
            val attemptSeq = RecordingStateHolder.currentStartAttemptSeq()
            val bridgeIntent = Intent(this, ToggleRecordingActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            }
            runCatching { startActivity(bridgeIntent) }
            scheduleBridgeFallbackCheck(attemptSeq)
        } else {
            AudioRecorderService.startRecording(this)
        }
    }

    private fun scheduleBridgeFallbackCheck(expectedAttemptSeq: Long) {
        cancelPendingBridgeFallback()
        val check = Runnable {
            pendingBridgeFallbackCheck = null
            if (!RecordingStateHolder.isRecordingNow() &&
                RecordingStateHolder.currentStartAttemptSeq() == expectedAttemptSeq &&
                ShiKePrefs.isVolumeKeyEnabled(this) &&
                !isInCallOrRinging()
            ) {
                // 若系统限制了“后台弹出界面”，先尝试直接启动一次（部分固件对无障碍服务豁免）
                runCatching {
                    AudioRecorderService.startRecording(this)
                }.onFailure {
                    HapticFeedbackHelper.vibrateError(this)
                    AudioRecorderService.showRecoveryNotification(
                        context = this,
                        title = "未能从后台启动记录",
                        message = "请在系统应用权限管理中为「拾刻」开启「后台弹出界面」，或点此直接开始记录。"
                    )
                }
            }
        }
        pendingBridgeFallbackCheck = check
        mainHandler.postDelayed(check, 450L)
    }

    private fun cancelPendingBridgeFallback() {
        pendingBridgeFallbackCheck?.let { mainHandler.removeCallbacks(it) }
        pendingBridgeFallbackCheck = null
    }

    private fun adjustSystemVolume(keyCode: Int) {
        val audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        val direction = if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            AudioManager.ADJUST_LOWER
        } else {
            AudioManager.ADJUST_RAISE
        }
        audioManager.adjustSuggestedStreamVolume(
            direction,
            AudioManager.USE_DEFAULT_STREAM_TYPE,
            AudioManager.FLAG_SHOW_UI
        )
    }

    private fun acquireShortKeyWakeLock(timeoutMs: Long) {
        releaseShortKeyWakeLock()
        keyWakeLock = SystemEnvHelper.acquirePartialWakeLock(
            context = this,
            tag = "ShiKe:KeyWaitWakeLock",
            timeoutMs = timeoutMs
        )
    }

    private fun releaseShortKeyWakeLock() {
        SystemEnvHelper.releaseWakeLock(keyWakeLock)
        keyWakeLock = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 不监听窗口界面变化，待机 CPU 占用保持 0%
    }

    override fun onInterrupt() {
        triggerEngine.reset()
        cancelPendingBridgeFallback()
        releaseShortKeyWakeLock()
    }

    override fun onDestroy() {
        if (isScreenReceiverRegistered) {
            runCatching { unregisterReceiver(screenEventReceiver) }
            isScreenReceiverRegistered = false
        }
        triggerEngine.reset()
        cancelPendingBridgeFallback()
        releaseShortKeyWakeLock()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
