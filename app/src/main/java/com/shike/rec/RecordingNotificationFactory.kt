package com.shike.rec

import android.app.Activity
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

internal enum class RecordingIntentAction {
    START_RECORDING,
    STOP_RECORDING,
    STOP_SELF_IF_IDLE,
    IGNORE
}

internal enum class ForegroundStartFailureKind {
    MISSING_MIC_PERMISSION,
    BACKGROUND_RESTRICTED,
    UNEXPECTED_ERROR
}

internal data class ForegroundStartFailureDecision(
    val kind: ForegroundStartFailureKind,
    val showBackgroundRecoveryNotification: Boolean,
    val errorMessage: String
)

internal object RecordingStartPolicy {
    const val ACTION_START_RECORDING = "com.shike.rec.ACTION_START_RECORDING"
    const val ACTION_STOP_RECORDING = "com.shike.rec.ACTION_STOP_RECORDING"

    fun routeIntentAction(action: String?, isRecording: Boolean): RecordingIntentAction {
        return when (action) {
            ACTION_START_RECORDING ->
                if (!isRecording) RecordingIntentAction.START_RECORDING else RecordingIntentAction.IGNORE
            ACTION_STOP_RECORDING ->
                if (isRecording) RecordingIntentAction.STOP_RECORDING else RecordingIntentAction.STOP_SELF_IF_IDLE
            else ->
                if (isRecording) RecordingIntentAction.IGNORE else RecordingIntentAction.STOP_SELF_IF_IDLE
        }
    }

    fun classifyForegroundStartFailure(error: Throwable): ForegroundStartFailureDecision {
        return when {
            error is SecurityException -> ForegroundStartFailureDecision(
                kind = ForegroundStartFailureKind.MISSING_MIC_PERMISSION,
                showBackgroundRecoveryNotification = false,
                errorMessage = "未授予麦克风权限，无法开始记录"
            )
            isBackgroundStartBlocked(error) -> ForegroundStartFailureDecision(
                kind = ForegroundStartFailureKind.BACKGROUND_RESTRICTED,
                showBackgroundRecoveryNotification = true,
                errorMessage = "系统限制后台启动麦克风：${error.javaClass.simpleName}"
            )
            else -> ForegroundStartFailureDecision(
                kind = ForegroundStartFailureKind.UNEXPECTED_ERROR,
                showBackgroundRecoveryNotification = false,
                errorMessage = "启动前台服务失败：${error.javaClass.simpleName}"
            )
        }
    }

    private fun isBackgroundStartBlocked(error: Throwable): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            error is ForegroundServiceStartNotAllowedException
        ) {
            return true
        }
        return error is IllegalStateException ||
            error.javaClass.name == "android.app.ForegroundServiceStartNotAllowedException"
    }
}

internal object RecordingNotificationFactory {
    const val LEGACY_QUIET_CHANNEL_ID = "shike_quiet_channel"
    const val CHANNEL_ID = "shike_recording_status_channel"
    const val ALERT_CHANNEL_ID = "shike_alert_channel"
    const val NOTIFICATION_ID = 1001
    const val ALERT_NOTIFICATION_ID = 1002
    const val RECORDING_CHANNEL_IMPORTANCE = NotificationManager.IMPORTANCE_DEFAULT
    const val RECORDING_FOREGROUND_BEHAVIOR = NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE
    const val RECORDING_USE_SILENT_FLAG = false

    fun buildRecordingNotification(
        context: Context,
        profileLabel: String,
        stopAction: String,
        startedAtWallClockMs: Long = System.currentTimeMillis()
    ): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        runCatching { manager?.deleteNotificationChannel(LEGACY_QUIET_CHANNEL_ID) }
        val channel = NotificationChannel(
            CHANNEL_ID,
            "拾刻录音状态指示",
            RECORDING_CHANNEL_IMPORTANCE
        ).apply {
            description = "正在录音时在系统状态栏常驻显示录音图标（静音无弹窗）"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager?.createNotificationChannel(channel)

        val openAppIntent = PendingIntent.getActivity(
            context,
            101,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            context,
            102,
            Intent(context, AudioRecorderService::class.java).apply { action = stopAction },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_recording)
            .setColor(ContextCompat.getColor(context, R.color.porcelain_vermilion))
            .setContentTitle("拾刻正在录音")
            .setContentText("$profileLabel · 点击下方按钮或再次按键结束保存")
            .setSubText("录音中")
            .setWhen(startedAtWallClockMs)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "结束并保存", stopIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setDefaults(0)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(RECORDING_FOREGROUND_BEHAVIOR)
            .build()
    }

    fun cancelRecordingNotification(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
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
