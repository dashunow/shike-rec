package com.shike.rec

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * 针对设备线性马达优化的短脉冲触觉反馈：
 * - Android 13+ 使用 USAGE_ACCESSIBILITY 震动属性，确保静音/勿扰模式下同样震动生效。
 */
object HapticFeedbackHelper {

    private fun getVibrator(context: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private fun vibrateEffect(context: Context, effect: VibrationEffect) {
        if (!ShiKePrefs.isVibrationEnabled(context)) return
        val vibrator = getVibrator(context) ?: return
        if (!vibrator.hasVibrator()) return

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_ACCESSIBILITY)
                    .build()
                vibrator.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect)
            }
        }
    }

    /** 开始记录：单次 65ms 干脆震动 */
    fun vibrateStart(context: Context) {
        vibrateEffect(context, VibrationEffect.createOneShot(65L, 235))
    }

    /** 结束保存：两次 55ms 短震动（哒-哒） */
    fun vibrateStop(context: Context) {
        val timings = longArrayOf(0L, 55L, 85L, 55L)
        val amplitudes = intArrayOf(0, 235, 0, 235)
        vibrateEffect(context, VibrationEffect.createWaveform(timings, amplitudes, -1))
    }

    /** 失败/缺权限：三次短促微震提示 */
    fun vibrateError(context: Context) {
        val timings = longArrayOf(0L, 30L, 55L, 30L, 55L, 30L)
        val amplitudes = intArrayOf(0, 200, 0, 200, 0, 200)
        vibrateEffect(context, VibrationEffect.createWaveform(timings, amplitudes, -1))
    }
}
