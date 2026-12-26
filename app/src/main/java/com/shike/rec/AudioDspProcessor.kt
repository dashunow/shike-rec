package com.shike.rec

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 纯 Kotlin 零依赖多声道 PCM16 原地音频增强兜底处理器（仅在原生引擎不可用时懒加载）：
 * 1. 80Hz 二阶 Butterworth 高通滤波器（每声道独立 Biquad 状态），抑制风噪/手持低频隆隆声；
 * 2. 自适应底噪门控与帧间平滑衰减，降低静默期环境底噪；
 * 3. 双曲正切软限幅器，防止突发大声压削波溢出；
 * 4. 返回归一化视觉振幅 [0f, 1f]。
 */
class AudioDspProcessor(
    sampleRateHz: Int,
    channels: Int,
    private val highPassEnabled: Boolean = true,
    private val noiseGateEnabled: Boolean = true,
    private val scene: RecordingScene = RecordingScene.AUTO,
    private val softLimitEnabled: Boolean = true
) {
    private val safeSampleRate = sampleRateHz.coerceAtLeast(8_000)
    private val safeChannels = channels.coerceIn(1, 2)

    // 80Hz 二阶 Butterworth 高通 Biquad 系数
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double

    // 每声道独立 Direct Form II Transposed 状态
    private val z1 = DoubleArray(safeChannels)
    private val z2 = DoubleArray(safeChannels)

    // 自适应底噪门控状态
    private var noiseFloor = INITIAL_NOISE_FLOOR
    private var currentGateGain = 1.0

    // 场景自适应估计状态（0.0=近场沟通, 1.0=远场会议）
    private var meetingWeight = initialMeetingWeight(scene)
    private var activeSpeechMs = 0.0
    private var candidateScene: DetectedScene? = null
    private var candidateHoldMs = 0.0

    @Volatile
    var detectedScene: DetectedScene = scene.initialDetectedScene()
        private set

    // 复用浮点缓冲区，稳态运行零 GC 分配
    private var scratch = DoubleArray(0)

    init {
        val cutoffHz = HIGH_PASS_CUTOFF_HZ.coerceAtMost(safeSampleRate * 0.45)
        val omega = 2.0 * PI * cutoffHz / safeSampleRate
        val cosW = cos(omega)
        val sinW = sin(omega)
        val q = 1.0 / sqrt(2.0)
        val alpha = sinW / (2.0 * q)
        val a0 = 1.0 + alpha

        b0 = (1.0 + cosW) / (2.0 * a0)
        b1 = -(1.0 + cosW) / a0
        b2 = (1.0 + cosW) / (2.0 * a0)
        a1 = (-2.0 * cosW) / a0
        a2 = (1.0 - alpha) / a0
    }

    /**
     * 原地处理 [samples] 中前 [sampleCount] 个交错 PCM16 样本，返回归一化振幅 0f..1f。
     */
    fun process(
        samples: ShortArray,
        sampleCount: Int = samples.size
    ): Float {
        val count = sampleCount.coerceIn(0, samples.size)
        val usableCount = (count / safeChannels) * safeChannels
        if (usableCount == 0) return 0f

        if (!highPassEnabled && !noiseGateEnabled && !softLimitEnabled) {
            return computeBypassVisualLevel(samples, usableCount)
        }
        if (scratch.size < usableCount) {
            scratch = DoubleArray(usableCount)
        }

        val hpfSumSq = runHighPassStage(samples, usableCount)
        val frameCount = usableCount / safeChannels
        val blockDurationMs = (frameCount * 1000.0) / safeSampleRate
        val blockRms = sqrt(hpfSumSq / usableCount)
        updateNoiseFloor(blockRms)
        updateAutoSceneEstimator(blockRms, blockDurationMs)

        val targetGateGain = if (noiseGateEnabled) computeTargetGateGain(blockRms) else 1.0
        val startGateGain = currentGateGain
        val nextGateGain = smoothGateGain(startGateGain, targetGateGain)
        currentGateGain = nextGateGain

        val outSumSq = applyGateAndSoftLimit(samples, usableCount, frameCount, startGateGain, nextGateGain)
        val visualLevel = sqrt(outSumSq / usableCount).pow(0.5).toFloat()
        return if (visualLevel.isNaN()) 0f else visualLevel.coerceIn(0f, 1f)
    }

    private fun computeBypassVisualLevel(samples: ShortArray, usableCount: Int): Float {
        var sumSq = 0.0
        for (i in 0 until usableCount) {
            val x = samples[i].toDouble() / PCM16_SCALE
            sumSq += x * x
        }
        val visualLevel = sqrt(sumSq / usableCount).pow(0.5).toFloat()
        return if (visualLevel.isNaN()) 0f else visualLevel.coerceIn(0f, 1f)
    }

    private fun runHighPassStage(samples: ShortArray, usableCount: Int): Double {
        var hpfSumSq = 0.0
        var idx = 0
        while (idx < usableCount) {
            for (ch in 0 until safeChannels) {
                val x = samples[idx].toDouble() / PCM16_SCALE
                val y = if (highPassEnabled) {
                    val out = b0 * x + z1[ch]
                    z1[ch] = b1 * x - a1 * out + z2[ch]
                    z2[ch] = b2 * x - a2 * out
                    out
                } else {
                    x
                }
                scratch[idx] = y
                hpfSumSq += y * y
                idx++
            }
        }
        return hpfSumSq
    }

    private fun applyGateAndSoftLimit(
        samples: ShortArray,
        usableCount: Int,
        frameCount: Int,
        startGateGain: Double,
        nextGateGain: Double
    ): Double {
        val invFrames = if (frameCount > 1) 1.0 / (frameCount - 1) else 0.0
        var outSumSq = 0.0
        var frame = 0
        var idx = 0
        while (idx < usableCount) {
            val t = if (frameCount > 1) frame * invFrames else 1.0
            val frameGate = startGateGain + (nextGateGain - startGateGain) * t
            for (ch in 0 until safeChannels) {
                val gated = scratch[idx] * frameGate
                val limited = if (softLimitEnabled) softLimit(gated) else gated
                outSumSq += limited * limited
                samples[idx] = (limited * PCM16_MAX_OUTPUT)
                    .roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
                idx++
            }
            frame++
        }
        return outSumSq
    }

    internal fun softLimit(x: Double): Double {
        val absX = abs(x)
        if (absX <= SOFT_LIMIT_THRESHOLD) return x
        val headroom = SOFT_LIMIT_CEILING - SOFT_LIMIT_THRESHOLD
        val compressed = SOFT_LIMIT_THRESHOLD + headroom * tanh((absX - SOFT_LIMIT_THRESHOLD) / headroom)
        return if (x >= 0.0) compressed else -compressed
    }

    private fun updateNoiseFloor(blockRms: Double) {
        if (blockRms < noiseFloor) {
            noiseFloor = 0.85 * noiseFloor + 0.15 * blockRms
        } else if (blockRms < noiseFloor * 1.8) {
            noiseFloor = 0.985 * noiseFloor + 0.015 * blockRms
        }
        noiseFloor = noiseFloor.coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR)
    }

    private fun computeTargetGateGain(blockRms: Double): Double {
        val w = meetingWeight.coerceIn(0.0, 1.0)
        val gateFloor = NEAR_FIELD_GATE_FLOOR + (MEETING_GATE_FLOOR - NEAR_FIELD_GATE_FLOOR) * w
        val gateMultiplier = NEAR_FIELD_GATE_MULTIPLIER +
            (MEETING_GATE_MULTIPLIER - NEAR_FIELD_GATE_MULTIPLIER) * w

        val gateThreshold = noiseFloor * gateMultiplier
        return if (blockRms >= gateThreshold) {
            1.0
        } else {
            val ratio = (blockRms / gateThreshold).coerceIn(0.0, 1.0)
            gateFloor + (1.0 - gateFloor) * ratio * ratio
        }
    }

    private fun updateAutoSceneEstimator(blockRms: Double, blockDurationMs: Double) {
        if (scene != RecordingScene.AUTO) return

        val speechThreshold = maxOf(noiseFloor * AUTO_SPEECH_FLOOR_RATIO, AUTO_MIN_SPEECH_RMS)
        if (blockRms < speechThreshold) {
            // 静默或纯底噪期冻结场景估计，避免静默漂移
            return
        }

        activeSpeechMs += blockDurationMs

        val rmsDbfs = 20.0 * log10(blockRms.coerceAtLeast(1e-6))
        val floorDbfs = 20.0 * log10(noiseFloor.coerceAtLeast(1e-6))
        val snrDb = (rmsDbfs - floorDbfs).coerceAtLeast(0.0)

        val levelScore = ((-18.0 - rmsDbfs) / 10.0).coerceIn(0.0, 1.0)
        val snrScore = ((26.0 - snrDb) / 12.0).coerceIn(0.0, 1.0)
        val targetMeetingWeight = 0.65 * levelScore + 0.35 * snrScore

        val alpha = (blockDurationMs / (AUTO_WEIGHT_TAU_MS + blockDurationMs)).coerceIn(0.01, 0.25)
        meetingWeight = (meetingWeight + alpha * (targetMeetingWeight - meetingWeight)).coerceIn(0.0, 1.0)

        if (activeSpeechMs < AUTO_MIN_SPEECH_MS) {
            return
        }

        val desired: DetectedScene? = when {
            meetingWeight >= AUTO_MEETING_ENTER_WEIGHT -> DetectedScene.MEETING
            meetingWeight <= AUTO_NEAR_FIELD_ENTER_WEIGHT -> DetectedScene.NEAR_FIELD
            else -> null
        }

        if (desired == null || desired == detectedScene) {
            candidateScene = null
            candidateHoldMs = 0.0
            return
        }

        if (candidateScene == desired) {
            candidateHoldMs += blockDurationMs
        } else {
            candidateScene = desired
            candidateHoldMs = blockDurationMs
        }

        val requiredHoldMs = if (detectedScene == DetectedScene.ANALYZING) {
            AUTO_INITIAL_HOLD_MS
        } else {
            AUTO_SWITCH_HOLD_MS
        }

        if (candidateHoldMs >= requiredHoldMs) {
            detectedScene = desired
            candidateScene = null
            candidateHoldMs = 0.0
        }
    }

    private fun smoothGateGain(current: Double, target: Double): Double {
        val coeff = if (target > current) GATE_ATTACK_COEFF else GATE_RELEASE_COEFF
        return current + coeff * (target - current)
    }

    companion object {
        private const val HIGH_PASS_CUTOFF_HZ = 80.0
        private const val PCM16_SCALE = 32768.0
        private const val PCM16_MAX_OUTPUT = 32767.0
        private const val SOFT_LIMIT_THRESHOLD = 0.85
        private const val SOFT_LIMIT_CEILING = 0.995

        private const val INITIAL_NOISE_FLOOR = 0.008
        private const val MIN_NOISE_FLOOR = 0.0015
        private const val MAX_NOISE_FLOOR = 0.035

        private const val MEETING_GATE_FLOOR = 0.48
        private const val MEETING_GATE_MULTIPLIER = 1.45
        private const val NEAR_FIELD_GATE_FLOOR = 0.20
        private const val NEAR_FIELD_GATE_MULTIPLIER = 1.90

        private const val GATE_ATTACK_COEFF = 0.75
        private const val GATE_RELEASE_COEFF = 0.18

        private const val AUTO_SPEECH_FLOOR_RATIO = 1.5
        private const val AUTO_MIN_SPEECH_RMS = 0.006
        private const val AUTO_WEIGHT_TAU_MS = 600.0
        private const val AUTO_MIN_SPEECH_MS = 500.0
        private const val AUTO_INITIAL_HOLD_MS = 350.0
        private const val AUTO_SWITCH_HOLD_MS = 900.0
        private const val AUTO_MEETING_ENTER_WEIGHT = 0.60
        private const val AUTO_NEAR_FIELD_ENTER_WEIGHT = 0.40

        private fun initialMeetingWeight(scene: RecordingScene): Double = when (scene) {
            RecordingScene.MEETING -> 1.0
            RecordingScene.NEAR_FIELD -> 0.0
            RecordingScene.AUTO -> 0.5
        }
    }
}
