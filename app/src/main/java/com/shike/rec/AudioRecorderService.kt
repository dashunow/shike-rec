package com.shike.rec

import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlin.math.sqrt

class AudioRecorderService : Service() {

    private enum class VibrateOutcome { NONE, STOP_OK, ERROR }

    companion object {
        private const val ACTION_START_RECORDING = RecordingStartPolicy.ACTION_START_RECORDING
        private const val ACTION_STOP_RECORDING = RecordingStartPolicy.ACTION_STOP_RECORDING
        private const val WAKELOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
        private const val FALLBACK_AMPLITUDE_POLL_MS = 80L

        fun hasRecordPermission(context: Context): Boolean =
            SystemEnvHelper.hasRecordPermission(context)

        fun startRecording(context: Context) {
            if (!ShiKePrefs.hasAcceptedOnboarding(context)) {
                RecordingStateHolder.update { it.copy(lastError = "请先在拾刻首页阅读并同意用户协议") }
                HapticFeedbackHelper.vibrateError(context)
                return
            }
            if (!hasRecordPermission(context)) {
                RecordingStateHolder.update { it.copy(lastError = "缺少麦克风权限，请先在首页授权") }
                HapticFeedbackHelper.vibrateError(context)
                return
            }
            val intent = Intent(context, AudioRecorderService::class.java).apply { action = ACTION_START_RECORDING }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopRecording(context: Context) {
            val intent = Intent(context, AudioRecorderService::class.java).apply { action = ACTION_STOP_RECORDING }
            runCatching { context.startService(intent) }
        }

        fun showRecoveryNotification(
            context: Context,
            title: String,
            message: String,
            targetActivity: Class<out Activity> = ToggleRecordingActivity::class.java
        ) {
            RecordingNotificationFactory.showRecoveryNotification(context, title, message, targetActivity)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var enhancedRecorder: EnhancedAudioRecorder? = null
    private var mediaRecorder: MediaRecorder? = null
    private var isRecording = false
    private var currentPending: PendingRecording? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val fallbackAmplitudePoller = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val rawAmp = runCatching { mediaRecorder?.maxAmplitude ?: 0 }.getOrDefault(0)
            RecordingStateHolder.updateAmplitude(sqrt((rawAmp / 32767f).coerceIn(0f, 1f)))
            mainHandler.postDelayed(this, FALLBACK_AMPLITUDE_POLL_MS)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_START_RECORDING) RecordingStateHolder.nextStartAttemptSeq()
        when (RecordingStartPolicy.routeIntentAction(action, isRecording)) {
            RecordingIntentAction.START_RECORDING -> startQuietRecording(ShiKePrefs.getMicProfile(this))
            RecordingIntentAction.STOP_RECORDING -> stopQuietRecording(vibrate = true)
            RecordingIntentAction.STOP_SELF_IF_IDLE -> stopSelf()
            RecordingIntentAction.IGNORE -> Unit
        }
        return START_NOT_STICKY
    }

    private fun startQuietRecording(profile: MicCaptureProfile) {
        if (!hasRecordPermission(this)) {
            failStart("未授予麦克风权限，无法开始记录")
            return
        }
        if (!startForegroundSession(profile)) return
        acquireWakeLock()

        val requestedFormat = ShiKePrefs.getArchiveFormat(this)
        val noiseLevel = ShiKePrefs.getNoiseReductionLevel(this)
        val scene = ShiKePrefs.getRecordingScene(this)
        val initialDetected = if (noiseLevel == NoiseReductionLevel.OFF) DetectedScene.ANALYZING else scene.initialDetectedScene()
        val (activeProfile, engineLabel) = openRecordingTargetWithFallback(profile, requestedFormat, noiseLevel, scene) ?: return

        isRecording = true
        RecordingStateHolder.update {
            it.copy(
                isRecording = true,
                startElapsedRealtime = SystemClock.elapsedRealtime(),
                activeProfile = activeProfile,
                activeEngineLabel = engineLabel,
                activeScene = scene,
                detectedScene = initialDetected,
                amplitudeLevel = 0f,
                lastError = null
            )
        }
        if (mediaRecorder != null) mainHandler.post(fallbackAmplitudePoller)
        RecordingTileService.requestSync(this)
        HapticFeedbackHelper.vibrateStart(this)
    }

    private fun startForegroundSession(profile: MicCaptureProfile): Boolean {
        if (!hasRecordPermission(this)) {
            failStart("未授予麦克风权限，无法开始记录")
            return false
        }
        val notification = RecordingNotificationFactory.buildRecordingNotification(this, profile.label, ACTION_STOP_RECORDING)
        return try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            ServiceCompat.startForeground(this, RecordingNotificationFactory.NOTIFICATION_ID, notification, fgsType)
            true
        } catch (e: SecurityException) {
            handleForegroundStartFailure(e)
            false
        } catch (e: Exception) {
            handleForegroundStartFailure(e)
            false
        }
    }

    private fun handleForegroundStartFailure(error: Throwable) {
        val decision = RecordingStartPolicy.classifyForegroundStartFailure(error)
        if (decision.showBackgroundRecoveryNotification) {
            showRecoveryNotification(
                context = this,
                title = "点此立即开始记录",
                message = "系统限制了后台拉起麦克风，请点击本通知开始记录，并在应用权限管理中开启「后台弹出界面」或自启动权限。"
            )
        }
        failStart(decision.errorMessage)
    }

    private fun openRecordingTargetWithFallback(
        profile: MicCaptureProfile,
        requestedFormat: ArchiveFormat,
        noiseLevel: NoiseReductionLevel,
        scene: RecordingScene
    ): Pair<MicCaptureProfile?, String>? {
        var pending = try {
            RecordingStorage.createPendingRecording(this, format = requestedFormat)
        } catch (e: Exception) {
            failStart("创建记录文件失败：${e.message ?: e.javaClass.simpleName}")
            return null
        }
        currentPending = pending

        return try {
            val recorder = prepareAndStartEnhancedRecorder(pending, profile, noiseLevel, scene)
            val engineTag = if (recorder.isUsingNativeEngine) "原生引擎" else "标准引擎"
            profile to "$engineTag · ${pending.format.shortLabel}"
        } catch (_: Exception) {
            releaseRecorder()
            RecordingStorage.discardRecording(this, pending)
            pending = try {
                RecordingStorage.createPendingRecording(this, format = ArchiveFormat.M4A)
            } catch (e: Exception) {
                currentPending = null
                failStart("创建兼容记录文件失败：${e.message ?: e.javaClass.simpleName}")
                return null
            }
            currentPending = pending
            try {
                prepareAndStartFallbackMediaRecorder(pending)
                null to "基础单麦兜底 · 44.1kHz · M4A"
            } catch (fallbackErr: Exception) {
                failStart("麦克风可能被其它应用占用：${fallbackErr.message ?: fallbackErr.javaClass.simpleName}")
                null
            }
        }
    }

    private fun prepareAndStartEnhancedRecorder(
        pending: PendingRecording,
        profile: MicCaptureProfile,
        noiseLevel: NoiseReductionLevel,
        scene: RecordingScene
    ): EnhancedAudioRecorder {
        val recorder = EnhancedAudioRecorder(
            audioSource = MicArrayConfigurator.resolveAudioSource(this, profile),
            sampleRateHz = profile.sampleRateHz,
            channels = MicArrayConfigurator.effectiveMicCount(this, profile),
            bitrateBps = profile.bitrateBps,
            outputFd = pending.pfd?.fileDescriptor,
            outputPath = pending.legacyFile?.absolutePath,
            format = pending.format,
            noiseLevel = noiseLevel,
            recordingScene = scene,
            enableHighPassFilter = ShiKePrefs.isHighPassFilterEnabled(this) && noiseLevel != NoiseReductionLevel.OFF,
            enableAgc = ShiKePrefs.isAgcEnabled(this) && noiseLevel != NoiseReductionLevel.OFF,
            onAmplitude = { level -> RecordingStateHolder.updateAmplitude(level) },
            onDetectedScene = { detected -> RecordingStateHolder.updateDetectedScene(detected) },
            onError = { err ->
                mainHandler.post {
                    if (isRecording) stopQuietRecording(vibrate = true, abortError = "记录异常中断：${err.message ?: err.javaClass.simpleName}")
                }
            }
        )
        recorder.start()
        enhancedRecorder = recorder
        return recorder
    }

    private fun prepareAndStartFallbackMediaRecorder(pending: PendingRecording) {
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        MicArrayConfigurator.configureFallbackRecorder(recorder, pending)
        recorder.setOnErrorListener { _, what, extra ->
            mainHandler.post { if (isRecording) stopQuietRecording(vibrate = true, abortError = "记录异常中断 ($what/$extra)") }
        }
        recorder.prepare()
        recorder.start()
        mediaRecorder = recorder
    }

    private fun stopQuietRecording(vibrate: Boolean, abortError: String? = null) {
        val pending = currentPending
        currentPending = null
        var savedOk = false
        var errorMsg: String? = abortError
        var nonFatalError: String? = null

        try {
            val activeEnhanced = enhancedRecorder
            if (activeEnhanced != null) {
                activeEnhanced.stop()
                nonFatalError = activeEnhanced.consumeNonFatalError()
                savedOk = true
            } else {
                mediaRecorder?.stop()
                savedOk = true
            }
        } catch (e: RuntimeException) {
            errorMsg = abortError ?: e.message?.takeIf { it.isNotBlank() } ?: "记录时长过短或写入失败，已自动清理"
        } finally {
            if (pending != null) {
                if (savedOk) RecordingStorage.finalizeRecording(this, pending) else RecordingStorage.discardRecording(this, pending)
            }
            val outcome = when {
                !vibrate -> VibrateOutcome.NONE
                savedOk -> VibrateOutcome.STOP_OK
                else -> VibrateOutcome.ERROR
            }
            finishServiceSession(if (savedOk) pending?.displayName else null, errorMsg ?: nonFatalError, outcome)
        }
    }

    private fun failStart(reason: String) {
        val pending = currentPending
        currentPending = null
        RecordingStorage.discardRecording(this, pending)
        finishServiceSession(savedName = null, errorMsg = reason, vibrateOutcome = VibrateOutcome.ERROR)
    }

    private fun finishServiceSession(savedName: String?, errorMsg: String?, vibrateOutcome: VibrateOutcome) {
        mainHandler.removeCallbacks(fallbackAmplitudePoller)
        releaseRecorder()
        isRecording = false
        releaseWakeLock()
        RecordingStateHolder.update {
            it.copy(
                isRecording = false, startElapsedRealtime = 0L,
                activeProfile = null, activeEngineLabel = null, activeScene = null,
                detectedScene = DetectedScene.ANALYZING, amplitudeLevel = 0f,
                lastSavedName = savedName ?: it.lastSavedName, lastError = errorMsg
            )
        }
        RecordingTileService.requestSync(this)
        when (vibrateOutcome) {
            VibrateOutcome.STOP_OK -> HapticFeedbackHelper.vibrateStop(this)
            VibrateOutcome.ERROR -> HapticFeedbackHelper.vibrateError(this)
            VibrateOutcome.NONE -> Unit
        }
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        RecordingNotificationFactory.cancelRecordingNotification(this)
        stopSelf()
    }

    private fun releaseRecorder() {
        runCatching { enhancedRecorder?.release() }
        enhancedRecorder = null
        runCatching { mediaRecorder?.reset() }
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
    }

    private fun acquireWakeLock() {
        releaseWakeLock()
        wakeLock = SystemEnvHelper.acquirePartialWakeLock(this, "ShiKe:RecordingWakeLock", WAKELOCK_TIMEOUT_MS)
    }

    private fun releaseWakeLock() {
        SystemEnvHelper.releaseWakeLock(wakeLock)
        wakeLock = null
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(fallbackAmplitudePoller)
        if (isRecording) stopQuietRecording(vibrate = false) else releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
