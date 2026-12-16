package com.shike.rec

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDspProcessorTest {

    private fun generateSineBlock(
        freqHz: Double,
        sampleRateHz: Int,
        numSamples: Int,
        amplitude: Double,
        startSampleIndex: Int = 0
    ): ShortArray {
        return ShortArray(numSamples) { i ->
            val t = (startSampleIndex + i).toDouble() / sampleRateHz
            (sin(2.0 * PI * freqHz * t) * amplitude * 32767.0).toInt().toShort()
        }
    }

    private fun computeRms(samples: ShortArray, fromIndex: Int = 0, step: Int = 1): Double {
        var sumSq = 0.0
        var count = 0
        var i = fromIndex
        while (i < samples.size) {
            val v = samples[i].toDouble() / 32768.0
            sumSq += v * v
            count++
            i += step
        }
        return if (count == 0) 0.0 else sqrt(sumSq / count)
    }

    @Test
    fun highPass80Hz_attenuates30HzNoise_andPreserves1kHzSignal() {
        val sampleRate = 48_000
        val blockSize = 1024

        // 1) 30Hz 低频风噪/隆隆声应被 80Hz 高通显著衰减（理论 >15dB，即输出 RMS < 25%）
        val hpfLow = AudioDspProcessor(sampleRateHz = sampleRate, channels = 1, highPassEnabled = true, noiseGateEnabled = true)
        var inputLowRmsSum = 0.0
        var outputLowRmsSum = 0.0
        var steadyBlocks = 0
        for (b in 0 until 30) {
            val block = generateSineBlock(30.0, sampleRate, blockSize, amplitude = 0.4, startSampleIndex = b * blockSize)
            val inRms = computeRms(block)
            hpfLow.process(block)
            val outRms = computeRms(block)
            if (b >= 10) {
                inputLowRmsSum += inRms
                outputLowRmsSum += outRms
                steadyBlocks++
            }
        }
        val lowRatio = (outputLowRmsSum / steadyBlocks) / (inputLowRmsSum / steadyBlocks)
        assertTrue("30Hz 信号应被显著衰减，实际保留比例=$lowRatio", lowRatio < 0.25)

        // 2) 1kHz 人声主频段应几乎无损保留（输出 RMS > 95%）
        val hpfSpeech = AudioDspProcessor(sampleRateHz = sampleRate, channels = 1, highPassEnabled = true, noiseGateEnabled = true)
        var inputMidRmsSum = 0.0
        var outputMidRmsSum = 0.0
        steadyBlocks = 0
        for (b in 0 until 20) {
            val block = generateSineBlock(1000.0, sampleRate, blockSize, amplitude = 0.4, startSampleIndex = b * blockSize)
            val inRms = computeRms(block)
            hpfSpeech.process(block)
            val outRms = computeRms(block)
            if (b >= 5) {
                inputMidRmsSum += inRms
                outputMidRmsSum += outRms
                steadyBlocks++
            }
        }
        val midRatio = (outputMidRmsSum / steadyBlocks) / (inputMidRmsSum / steadyBlocks)
        assertTrue("1kHz 信号应基本无损保留，实际比例=$midRatio", midRatio > 0.95)
    }

    @Test
    fun multiChannel_maintainsIndependentFilterStatesPerChannel() {
        val sampleRate = 48_000
        val frames = 1024
        val dsp = AudioDspProcessor(sampleRateHz = sampleRate, channels = 2, highPassEnabled = true, noiseGateEnabled = false)

        var leftRatioSum = 0.0
        var rightRatioSum = 0.0
        var steady = 0

        for (b in 0 until 25) {
            val interleaved = ShortArray(frames * 2)
            for (f in 0 until frames) {
                val t = (b * frames + f).toDouble() / sampleRate
                // 左声道 30Hz 杂音，右声道 1kHz 有效信号
                interleaved[f * 2] = (sin(2.0 * PI * 30.0 * t) * 0.4 * 32767.0).toInt().toShort()
                interleaved[f * 2 + 1] = (sin(2.0 * PI * 1000.0 * t) * 0.4 * 32767.0).toInt().toShort()
            }
            val inLeftRms = computeRms(interleaved, fromIndex = 0, step = 2)
            val inRightRms = computeRms(interleaved, fromIndex = 1, step = 2)

            dsp.process(interleaved)

            val outLeftRms = computeRms(interleaved, fromIndex = 0, step = 2)
            val outRightRms = computeRms(interleaved, fromIndex = 1, step = 2)

            if (b >= 10) {
                leftRatioSum += outLeftRms / inLeftRms
                rightRatioSum += outRightRms / inRightRms
                steady++
            }
        }

        assertTrue("立体声左声道 30Hz 应衰减", (leftRatioSum / steady) < 0.25)
        assertTrue("立体声右声道 1kHz 应保留", (rightRatioSum / steady) > 0.95)
    }

    @Test
    fun softLimiter_preventsOverflow_andKeepsBoundsWithinPcm16() {
        val dsp = AudioDspProcessor(sampleRateHz = 48_000, channels = 1, highPassEnabled = false, noiseGateEnabled = false)

        // 直接验证软限幅曲线：超过 0.85 后平滑压限，永不达到或超过 ±1.0
        assertEquals(0.5, dsp.softLimit(0.5), 1e-6)
        assertEquals(-0.5, dsp.softLimit(-0.5), 1e-6)
        val hotPositive = dsp.softLimit(5.0)
        val hotNegative = dsp.softLimit(-5.0)
        assertTrue("正向过载应被压缩在 (0.85, 1.0)，实际=$hotPositive", hotPositive in 0.85..0.999999)
        assertTrue("负向过载应被压缩在 (-1.0, -0.85)，实际=$hotNegative", hotNegative in -0.999999..-0.85)

        // 对超过阈值 (0.85) 的高电平输入执行 process，验证软压限生效且无符号翻转
        val block = generateSineBlock(1000.0, 48_000, 1024, amplitude = 0.98)
        val rawPeak = block.maxOf { abs(it.toInt()) }
        val amp = dsp.process(block)
        val limitedPeak = block.maxOf { abs(it.toInt()) }
        assertTrue("振幅必须在 [0f, 1f] 内，实际=$amp", amp in 0f..1f)
        assertTrue("高电平峰值应被软限幅平滑压低: raw=$rawPeak, limited=$limitedPeak", limitedPeak in 27_850 until rawPeak)

        for (i in block.indices) {
            val expectedSign = sin(2.0 * PI * 1000.0 * i / 48_000)
            if (expectedSign > 0.2) {
                assertTrue("高电平正半周不应溢出翻负: idx=$i, val=${block[i]}", block[i] > 0)
            } else if (expectedSign < -0.2) {
                assertTrue("高电平负半周不应溢出翻正: idx=$i, val=${block[i]}", block[i] < 0)
            }
            assertTrue(abs(block[i].toInt()) <= Short.MAX_VALUE.toInt())
        }
    }

    @Test
    fun process_returnsNormalizedAmplitudeInZeroToOne() {
        val dsp = AudioDspProcessor(sampleRateHz = 48_000, channels = 2)

        val silence = ShortArray(2048)
        val silenceAmp = dsp.process(silence)
        assertEquals(0f, silenceAmp, 1e-5f)

        val speech = generateSineBlock(1000.0, 48_000, 2048, amplitude = 0.35)
        val speechAmp = dsp.process(speech)
        assertTrue("语音振幅应大于静音且在 [0f, 1f] 内，实际=$speechAmp", speechAmp > 0.1f && speechAmp <= 1f)

        val fullScale = ShortArray(2048) { idx -> if (idx % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE }
        val fullAmp = dsp.process(fullScale)
        assertTrue("满幅信号振幅应在 [0f, 1f] 内，实际=$fullAmp", fullAmp in 0f..1f)
    }

    @Test
    fun meetingScene_preservesWeakFarFieldSignal_betterThanNearField() {
        val sampleRate = 48_000
        val blockSize = 1024
        val meetingDsp = AudioDspProcessor(
            sampleRateHz = sampleRate,
            channels = 1,
            highPassEnabled = true,
            noiseGateEnabled = true,
            scene = RecordingScene.MEETING
        )
        val nearFieldDsp = AudioDspProcessor(
            sampleRateHz = sampleRate,
            channels = 1,
            highPassEnabled = true,
            noiseGateEnabled = true,
            scene = RecordingScene.NEAR_FIELD
        )

        // 1) 先以相同环境底噪建立一致的噪声底估计
        for (b in 0 until 20) {
            val bedA = generateSineBlock(300.0, sampleRate, blockSize, amplitude = 0.0085, startSampleIndex = b * blockSize)
            val bedB = bedA.copyOf()
            meetingDsp.process(bedA)
            nearFieldDsp.process(bedB)
        }

        // 2) 输入远场微弱人声，验证 MEETING 场景保留度显著高于 NEAR_FIELD
        var inputRmsSum = 0.0
        var meetingOutSum = 0.0
        var nearFieldOutSum = 0.0
        var measured = 0
        for (b in 0 until 20) {
            val weakSpeechA = generateSineBlock(1000.0, sampleRate, blockSize, amplitude = 0.0135, startSampleIndex = b * blockSize)
            val weakSpeechB = weakSpeechA.copyOf()
            val inRms = computeRms(weakSpeechA)
            meetingDsp.process(weakSpeechA)
            nearFieldDsp.process(weakSpeechB)
            if (b >= 6) {
                inputRmsSum += inRms
                meetingOutSum += computeRms(weakSpeechA)
                nearFieldOutSum += computeRms(weakSpeechB)
                measured++
            }
        }

        val meetingRatio = (meetingOutSum / measured) / (inputRmsSum / measured)
        val nearFieldRatio = (nearFieldOutSum / measured) / (inputRmsSum / measured)
        assertTrue(
            "远场会议应比近场模式更好保留弱人声: meetingRatio=$meetingRatio, nearFieldRatio=$nearFieldRatio",
            meetingRatio > nearFieldRatio * 1.15
        )
        assertTrue("远场会议应高比例保留弱人声，实际比例=$meetingRatio", meetingRatio > 0.85)
    }

    @Test
    fun nearFieldScene_suppressesLowLevelNoise_moreTightlyThanMeeting() {
        val sampleRate = 48_000
        val blockSize = 1024
        val meetingDsp = AudioDspProcessor(
            sampleRateHz = sampleRate,
            channels = 1,
            highPassEnabled = true,
            noiseGateEnabled = true,
            scene = RecordingScene.MEETING
        )
        val nearFieldDsp = AudioDspProcessor(
            sampleRateHz = sampleRate,
            channels = 1,
            highPassEnabled = true,
            noiseGateEnabled = true,
            scene = RecordingScene.NEAR_FIELD
        )

        // 先输入背景噪声再进入低电平稳态残噪，验证 NEAR_FIELD 门控收紧更彻底
        for (b in 0 until 10) {
            val warmA = generateSineBlock(400.0, sampleRate, blockSize, amplitude = 0.010, startSampleIndex = b * blockSize)
            val warmB = warmA.copyOf()
            meetingDsp.process(warmA)
            nearFieldDsp.process(warmB)
        }

        var inNoiseSum = 0.0
        var meetingNoiseSum = 0.0
        var nearFieldNoiseSum = 0.0
        var measured = 0
        for (b in 0 until 25) {
            val lowNoiseA = generateSineBlock(400.0, sampleRate, blockSize, amplitude = 0.0025, startSampleIndex = b * blockSize)
            val lowNoiseB = lowNoiseA.copyOf()
            val inRms = computeRms(lowNoiseA)
            meetingDsp.process(lowNoiseA)
            nearFieldDsp.process(lowNoiseB)
            if (b >= 12) {
                inNoiseSum += inRms
                meetingNoiseSum += computeRms(lowNoiseA)
                nearFieldNoiseSum += computeRms(lowNoiseB)
                measured++
            }
        }

        val meetingNoiseRatio = (meetingNoiseSum / measured) / (inNoiseSum / measured)
        val nearFieldNoiseRatio = (nearFieldNoiseSum / measured) / (inNoiseSum / measured)
        assertTrue(
            "近场模式应比远场会议更紧压制低电平底噪: nearField=$nearFieldNoiseRatio, meeting=$meetingNoiseRatio",
            nearFieldNoiseRatio < meetingNoiseRatio * 0.75
        )
        assertTrue("近场模式低电平底噪保留比例应低于 0.55，实际=$nearFieldNoiseRatio", nearFieldNoiseRatio < 0.55)
    }

    @Test
    fun autoScene_detectsFarFieldAndNearField_withHysteresisAndSilenceFreeze() {
        val sampleRate = 48_000
        val blockSize = 1024

        // 手动模式立即锁定对应检测结果且不漂移
        val manualMeeting = AudioDspProcessor(sampleRate, channels = 1, scene = RecordingScene.MEETING)
        val manualNear = AudioDspProcessor(sampleRate, channels = 1, scene = RecordingScene.NEAR_FIELD)
        assertEquals(DetectedScene.MEETING, manualMeeting.detectedScene)
        assertEquals(DetectedScene.NEAR_FIELD, manualNear.detectedScene)

        // AUTO 模式从 ANALYZING 起步，静默期间冻结不漂移
        val autoDsp = AudioDspProcessor(sampleRate, channels = 1, scene = RecordingScene.AUTO)
        assertEquals(DetectedScene.ANALYZING, autoDsp.detectedScene)
        repeat(50) {
            autoDsp.process(ShortArray(blockSize))
        }
        assertEquals(DetectedScene.ANALYZING, autoDsp.detectedScene)

        // 持续远场微弱人声 (~2.5s) -> 切换为 MEETING
        for (b in 0 until 120) {
            val farSpeech = generateSineBlock(1000.0, sampleRate, blockSize, amplitude = 0.025, startSampleIndex = b * blockSize)
            autoDsp.process(farSpeech)
        }
        assertEquals(DetectedScene.MEETING, autoDsp.detectedScene)

        // 中途静默 (~1.2s) -> 冻结保持 MEETING
        repeat(60) {
            autoDsp.process(ShortArray(blockSize))
        }
        assertEquals(DetectedScene.MEETING, autoDsp.detectedScene)

        // 持续近场较强人声 (~3.4s) -> 平滑切换为 NEAR_FIELD
        for (b in 0 until 160) {
            val nearSpeech = generateSineBlock(1000.0, sampleRate, blockSize, amplitude = 0.35, startSampleIndex = b * blockSize)
            autoDsp.process(nearSpeech)
        }
        assertEquals(DetectedScene.NEAR_FIELD, autoDsp.detectedScene)

        // 短暂微弱波动 (~170ms) -> 滞回保护，不震荡切回 MEETING
        for (b in 0 until 8) {
            val briefQuiet = generateSineBlock(1000.0, sampleRate, blockSize, amplitude = 0.025, startSampleIndex = b * blockSize)
            autoDsp.process(briefQuiet)
        }
        assertEquals(DetectedScene.NEAR_FIELD, autoDsp.detectedScene)
    }

    @Test
    fun nativeAudioEngine_degradesGracefullyOnJvmWithoutNativeLibrary() {
        val engine = NativeAudioEngine(
            sampleRateHz = 48_000,
            channels = 2,
            modeOrdinal = NoiseReductionLevel.STRONG.modeOrdinal,
            sceneOrdinal = RecordingScene.AUTO.sceneOrdinal,
            enableHpf = true,
            enableAgc = true
        )
        assertFalse("JVM 环境下原生引擎应安全降级不可用", engine.isNativeAvailable)
        assertEquals(0, engine.getDetectedSceneCode())

        val pcm = shortArrayOf(120, -240, 360, -480)
        val original = pcm.copyOf()
        val amp = engine.processInterleavedPcm16(pcm, pcm.size)
        assertEquals(-1f, amp, 1e-6f)
        assertArrayEquals("不可用时不应改动 PCM 缓冲区", original, pcm)

        engine.close()
        assertEquals(0, engine.getDetectedSceneCode())
        assertEquals(-1f, engine.processInterleavedPcm16(pcm, pcm.size), 1e-6f)
    }

    @Test
    fun offModeBypass_leavesHotPcmBitExactAndReturnsAmplitude() {
        val dsp = AudioDspProcessor(
            sampleRateHz = 48_000,
            channels = 2,
            highPassEnabled = false,
            noiseGateEnabled = false,
            softLimitEnabled = false
        )
        val hot = generateSineBlock(1000.0, 48_000, 2048, amplitude = 0.99)
        val expected = hot.copyOf()
        val amp = dsp.process(hot)
        assertArrayEquals("OFF 模式旁路不应修改任何 PCM 样本", expected, hot)
        assertTrue("OFF 模式应返回有效归一化振幅，实际=$amp", amp in 0.5f..1f)
    }
}
