package com.shike.rec

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlin.math.sqrt

class AudioRecorderService : Service() {

    private enum class VibrateOutcome {
        NONE,
        STOP_OK,
        ERROR
    }

    companion object {
        private const val ACTION_START_RECORDING = "com.shike.rec.ACTION_START_RECORDING"
        private const val ACTION_STOP_RECORDING = "com.shike.rec.ACTION_STOP_RECORDING"

        private const val CHANNEL_ID = "shike_quiet_channel"
        private const val ALERT_CHANNEL_ID = "shike_alert_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ALERT_NOTIFICATION_ID = 1002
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
            val intent = Intent(context, AudioRecorderService::class.java).apply {
                action = ACTION_START_RECORDING
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopRecording(context: Context) {
            val intent = Intent(context, AudioRecorderService::class.java).apply {
                action = ACTION_STOP_RECORDING
            }
            runCatching { context.startService(intent) }
        }

        fun showRecoveryNotification(
            context: Context,
            title: String,
            message: String,
            targetActivity: Class<out Activity> = ToggleRecordingActivity::class.java
        ) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                ALERT_CHANNEL_ID,
                "拾刻状态提醒",
                NotificationManager.IMPORTANCE_HIGH
            )
            manager.createNotificationChannel(channel)

            val launchIntent = Intent(context, targetActivity).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            val requestCode = if (targetActivity == MainActivity::class.java) 202 else 201
            val pendingIntent = PendingIntent.getActivity(
                context,
                requestCode,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_mic_tile)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()

            runCatching { manager.notify(ALERT_NOTIFICATION_ID, notification) }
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
            val linear = (rawAmp / 32767f).coerceIn(0f, 1f)
            RecordingStateHolder.updateAmplitude(sqrt(linear))
            mainHandler.postDelayed(this, FALLBACK_AMPLITUDE_POLL_MS)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_RECORDING -> {
                RecordingStateHolder.nextStartAttemptSeq()
                if (!isRecording) {
                    startQuietRecording(ShiKePrefs.getMicProfile(this))
                }
            }

            ACTION_STOP_RECORDING -> {
                if (isRecording) {
                    stopQuietRecording(vibrate = true)
                } else {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startQuietRecording(profile: MicCaptureProfile) {
        if (!hasRecordPermission(this)) {
            failStart("未授予麦克风权限，无法开始记录")
            return
        }

        val notification = buildMinimalNotification(profile.label)
        try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        } catch (e: Exception) {
            showRecoveryNotification(
                context = this,
                title = "点此立即开始记录",
                message = "系统限制了后台拉起麦克风，请点击本通知开始记录，并在应用权限管理中开启「后台弹出界面」或自启动权限。"
            )
            failStart("系统限制后台启动麦克风：${e.javaClass.simpleName}")
            return
        }

        acquireWakeLock()

        val requestedFormat = ShiKePrefs.getArchiveFormat(this)
        val noiseLevel = ShiKePrefs.getNoiseReductionLevel(this)
        val scene = ShiKePrefs.getRecordingScene(this)
        val initialDetected = if (noiseLevel == NoiseReductionLevel.OFF) {
            DetectedScene.ANALYZING
        } else {
            scene.initialDetectedScene()
        }

        var pending = try {
            RecordingStorage.createPendingRecording(this, format = requestedFormat)
        } catch (e: Exception) {
            failStart("创建记录文件失败：${e.message ?: e.javaClass.simpleName}")
            return
        }
        currentPending = pending

        var activeProfile: MicCaptureProfile? = profile
        val engineLabel = try {
            val recorder = prepareAndStartEnhancedRecorder(pending, profile, noiseLevel, scene)
            val engineTag = if (recorder.isUsingNativeEngine) "原生引擎" else "标准引擎"
            "$engineTag · ${pending.format.shortLabel}"
        } catch (_: Exception) {
            releaseRecorder()
            // MediaRecorder 兜底输出仅支持 M4A 容器；无条件重建干净的 M4A 目标避免残留 muxer/FD 状态
            RecordingStorage.discardRecording(this, pending)
            pending = try {
                RecordingStorage.createPendingRecording(this, format = ArchiveFormat.M4A)
            } catch (e: Exception) {
                currentPending = null
                failStart("创建兼容记录文件失败：${e.message ?: e.javaClass.simpleName}")
                return
            }
            currentPending = pending
            try {
                prepareAndStartFallbackMediaRecorder(pending)
                activeProfile = null
                "基础单麦兜底 · 44.1kHz · M4A"
            } catch (fallbackErr: Exception) {
                failStart("麦克风可能被其它应用占用：${fallbackErr.message ?: fallbackErr.javaClass.simpleName}")
                return
            }
        }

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
        if (mediaRecorder != null) {
            mainHandler.post(fallbackAmplitudePoller)
        }
        RecordingTileService.requestSync(this)
        HapticFeedbackHelper.vibrateStart(this)
    }

    private fun prepareAndStartEnhancedRecorder(
        pending: PendingRecording,
        profile: MicCaptureProfile,
        noiseLevel: NoiseReductionLevel,
        scene: RecordingScene
    ): EnhancedAudioRecorder {
        val effectiveChannels = MicArrayConfigurator.effectiveMicCount(this, profile)
        val audioSource = MicArrayConfigurator.resolveAudioSource(this, profile)
        val recorder = EnhancedAudioRecorder(
            audioSource = audioSource,
            sampleRateHz = profile.sampleRateHz,
            channels = effectiveChannels,
            bitrateBps = profile.bitrateBps,
            outputFd = pending.pfd?.fileDescriptor,
            outputPath = pending.legacyFile?.absolutePath,
            format = pending.format,
            noiseLevel = noiseLevel,
            recordingScene = scene,
            enableHighPassFilter = ShiKePrefs.isHighPassFilterEnabled(this) &&
                noiseLevel != NoiseReductionLevel.OFF,
            enableAgc = ShiKePrefs.isAgcEnabled(this) &&
                noiseLevel != NoiseReductionLevel.OFF,
            onAmplitude = { level ->
                RecordingStateHolder.updateAmplitude(level)
            },
            onDetectedScene = { detected ->
                RecordingStateHolder.updateDetectedScene(detected)
            },
            onError = { err ->
                mainHandler.post {
                    if (isRecording) {
                        val reason = "记录异常中断：${err.message ?: err.javaClass.simpleName}"
                        stopQuietRecording(vibrate = true, abortError = reason)
                    }
                }
            }
        )
        recorder.start()
        enhancedRecorder = recorder
        return recorder
    }

    private fun prepareAndStartFallbackMediaRecorder(pending: PendingRecording) {
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        MicArrayConfigurator.configureFallbackRecorder(recorder, pending)

        recorder.setOnErrorListener { _, what, extra ->
            mainHandler.post {
                if (isRecording) {
                    stopQuietRecording(vibrate = true, abortError = "记录异常中断 ($what/$extra)")
                }
            }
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
            val detail = e.message?.takeIf { it.isNotBlank() }
            errorMsg = abortError ?: detail ?: "记录时长过短或写入失败，已自动清理"
        } finally {
            if (pending != null) {
                if (savedOk) {
                    RecordingStorage.finalizeRecording(this, pending)
                } else {
                    RecordingStorage.discardRecording(this, pending)
                }
            }
            val outcome = when {
                !vibrate -> VibrateOutcome.NONE
                savedOk -> VibrateOutcome.STOP_OK
                else -> VibrateOutcome.ERROR
            }
            finishServiceSession(
                savedName = if (savedOk) pending?.displayName else null,
                errorMsg = errorMsg ?: nonFatalError,
                vibrateOutcome = outcome
            )
        }
    }

    private fun failStart(reason: String) {
        val pending = currentPending
        currentPending = null
        RecordingStorage.discardRecording(this, pending)
        finishServiceSession(
            savedName = null,
            errorMsg = reason,
            vibrateOutcome = VibrateOutcome.ERROR
        )
    }

    private fun finishServiceSession(
        savedName: String?,
        errorMsg: String?,
        vibrateOutcome: VibrateOutcome
    ) {
        mainHandler.removeCallbacks(fallbackAmplitudePoller)
        releaseRecorder()
        isRecording = false
        releaseWakeLock()
        RecordingStateHolder.update {
            it.copy(
                isRecording = false,
                startElapsedRealtime = 0L,
                activeProfile = null,
                activeEngineLabel = null,
                activeScene = null,
                detectedScene = DetectedScene.ANALYZING,
                amplitudeLevel = 0f,
                lastSavedName = savedName ?: it.lastSavedName,
                lastError = errorMsg
            )
        }
        RecordingTileService.requestSync(this)
        when (vibrateOutcome) {
            VibrateOutcome.STOP_OK -> HapticFeedbackHelper.vibrateStop(this)
            VibrateOutcome.ERROR -> HapticFeedbackHelper.vibrateError(this)
            VibrateOutcome.NONE -> Unit
        }
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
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
        wakeLock = SystemEnvHelper.acquirePartialWakeLock(
            context = this,
            tag = "ShiKe:RecordingWakeLock",
            timeoutMs = WAKELOCK_TIMEOUT_MS
        )
    }

    private fun releaseWakeLock() {
        SystemEnvHelper.releaseWakeLock(wakeLock)
        wakeLock = null
    }

    private fun buildMinimalNotification(profileLabel: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "拾刻后台记录",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager?.createNotificationChannel(channel)

        val openAppIntent = PendingIntent.getActivity(
            this,
            101,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, AudioRecorderService::class.java).apply { action = ACTION_STOP_RECORDING },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("拾刻正在后台记录")
            .setContentText("$profileLabel · 点击下方按钮或再次按键结束保存")
            .setSmallIcon(R.drawable.ic_mic_tile)
            .setContentIntent(openAppIntent)
            .addAction(0, "结束并保存", stopIntent)
            .setSilent(true)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(fallbackAmplitudePoller)
        if (isRecording) {
            stopQuietRecording(vibrate = false)
        } else {
            releaseWakeLock()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
