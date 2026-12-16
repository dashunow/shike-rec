package com.shike.rec

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast

/**
 * 透明无动画瞬态 Activity：
 * - 用于 Android 14/15 从无障碍服务、下拉快捷磁贴或桌面快捷方式启动记录时，
 *   短暂提供可见前台上下文以满足 while-in-use 麦克风前台服务约束。
 */
class ToggleRecordingActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            suppressLegacyTransition()
        }

        try {
            RecordingStateHolder.nextStartAttemptSeq()
            when {
                RecordingStateHolder.isRecordingNow() -> {
                    AudioRecorderService.stopRecording(this)
                }

                !ShiKePrefs.hasAcceptedOnboarding(this) -> {
                    Toast.makeText(this, "请先在拾刻首页阅读并同意用户协议", Toast.LENGTH_SHORT).show()
                    HapticFeedbackHelper.vibrateError(this)
                    startActivity(
                        Intent(this, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        }
                    )
                }

                !AudioRecorderService.hasRecordPermission(this) -> {
                    Toast.makeText(this, "请先授予拾刻麦克风权限", Toast.LENGTH_SHORT).show()
                    HapticFeedbackHelper.vibrateError(this)
                    startActivity(
                        Intent(this, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        }
                    )
                }

                else -> {
                    AudioRecorderService.startRecording(this)
                }
            }
        } finally {
            finish()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                suppressLegacyTransition()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun suppressLegacyTransition() {
        overridePendingTransition(0, 0)
    }
}
