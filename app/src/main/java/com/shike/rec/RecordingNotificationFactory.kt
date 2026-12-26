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
    const val CHANNEL_ID = "shike_quiet_channel"
    const val ALERT_CHANNEL_ID = "shike_alert_channel"
    const val NOTIFICATION_ID = 1001
    const val ALERT_NOTIFICATION_ID = 1002

    fun buildRecordingNotification(
        context: Context,
        profileLabel: String,
        stopAction: String
    ): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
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
            .setContentTitle("拾刻正在后台记录")
            .setContentText("$profileLabel · 点击下方按钮或再次按键结束保存")
            .setSmallIcon(R.drawable.ic_mic_tile)
            .setContentIntent(openAppIntent)
            .addAction(0, "结束并保存", stopIntent)
            .setSilent(true)
            .setOngoing(true)
            .build()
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
