package com.shike.rec

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal const val OFFLINE_TARGET_SAMPLE_RATE = 48_000
internal const val OFFLINE_IO_BUFFER_BYTES = 65_536

internal class EnhanceCancelledException : RuntimeException("已取消离线精修")

internal data class PreparedChannels(
    val channelFiles: Array<File>,
    val frames48k: Long
)

/**
 * 二阶 Butterworth 低通滤波器，用于 >48kHz 音频下采样前的抗混叠预滤波。
 */
internal class BiquadLowPass(sampleRateHz: Int, cutoffHz: Double) {
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double
    private var z1 = 0.0
    private var z2 = 0.0

    init {
        require(sampleRateHz > 0) { "sampleRateHz must be positive: $sampleRateHz" }
        require(cutoffHz > 0.0 && cutoffHz.isFinite()) { "cutoffHz must be positive and finite: $cutoffHz" }
        val safeCutoff = cutoffHz.coerceAtMost(sampleRateHz * 0.45)
        val omega = 2.0 * PI * safeCutoff / sampleRateHz
        val cosW = cos(omega)
        val sinW = sin(omega)
        val q = 1.0 / sqrt(2.0)
        val alpha = sinW / (2.0 * q)
        val a0 = 1.0 + alpha

        b0 = (1.0 - cosW) / (2.0 * a0)
        b1 = (1.0 - cosW) / a0
        b2 = (1.0 - cosW) / (2.0 * a0)
        a1 = (-2.0 * cosW) / a0
        a2 = (1.0 - alpha) / a0
    }

    fun process(input: Double): Double {
        val out = b0 * input + z1
        z1 = b1 * input - a1 * out + z2
        z2 = b2 * input - a2 * out
        return out
    }
}

/**
 * 跨分块无缝流式重采样器（支持 48kHz 直通、上采样线性插值及 >48kHz 抗混叠低通下采样），
 * 直接写入 48kHz Little-Endian PCM16 临时文件，且不修改调用方传入的样本数组。
 */
internal class StreamingChannelResampler(
    private val sourceRate: Int,
    private val targetRate: Int,
    outFile: File
) : AutoCloseable {
    private val step: Double = run {
        require(sourceRate > 0 && targetRate > 0) {
            "Sample rates must be positive: sourceRate=$sourceRate, targetRate=$targetRate"
        }
        sourceRate.toDouble() / targetRate.toDouble()
    }
    private val output = BufferedOutputStream(FileOutputStream(outFile), OFFLINE_IO_BUFFER_BYTES)
    private val antiAliasFilter = if (sourceRate > targetRate) {
        BiquadLowPass(sourceRate, targetRate * 0.45)
    } else {
        null
    }
    private var filteredScratch = DoubleArray(0)
    private var byteScratch = ByteArray(16_384)
    private var hasPrevSample = false
    private var prevSample = 0.0
    private var totalInputSamples = 0L
    private var lastPosAfterChunk = 0.0
    var writtenFrames48k: Long = 0L
        private set

    fun writeSamples(samples: DoubleArray, count: Int) {
        if (count <= 0) return
        if (sourceRate == targetRate) {
            writePassthroughSamples(samples, count)
        } else {
            resampleChunk(samples, count)
        }
    }

    private fun writePassthroughSamples(samples: DoubleArray, count: Int) {
        val byteCount = count * 2
        ensureScratch(byteCount)
        for (i in 0 until count) {
            val s = clampToPcm16(samples[i])
            byteScratch[i * 2] = (s and 0xFF).toByte()
            byteScratch[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        output.write(byteScratch, 0, byteCount)
        writtenFrames48k += count.toLong()
        totalInputSamples += count.toLong()
    }

    private fun prepareResampleSource(samples: DoubleArray, count: Int): DoubleArray {
        val filter = antiAliasFilter ?: return samples
        if (filteredScratch.size < count) {
            var newCap = filteredScratch.size.coerceAtLeast(4_096)
            while (newCap < count) newCap *= 2
            filteredScratch = DoubleArray(newCap)
        }
        for (i in 0 until count) {
            filteredScratch[i] = filter.process(samples[i])
        }
        return filteredScratch
    }

    private fun resampleChunk(samples: DoubleArray, count: Int) {
        val src = prepareResampleSource(samples, count)
        if (!hasPrevSample) {
            prevSample = src[0]
            hasPrevSample = true
        }

        val chunkStartGlobal = totalInputSamples.toDouble()
        val estimatedOut = ((count / step) + 4).toInt().coerceAtLeast(16)
        ensureScratch(estimatedOut * 2)
        var outBytes = 0

        while (true) {
            val globalPos = (writtenFrames48k.toDouble() * sourceRate.toDouble()) / targetRate.toDouble()
            val pos = globalPos - chunkStartGlobal
            if (pos >= count - 1) {
                lastPosAfterChunk = pos - count.toDouble()
                break
            }
            val s0: Double
            val s1: Double
            val frac: Double
            if (pos < 0.0) {
                s0 = prevSample
                s1 = src[0]
                frac = pos + 1.0
            } else {
                val idx0 = pos.toInt()
                s0 = src[idx0]
                s1 = src[idx0 + 1]
                frac = pos - idx0
            }
            val interp = clampToPcm16(s0 + (s1 - s0) * frac)
            if (outBytes + 2 > byteScratch.size) {
                ensureScratch(byteScratch.size * 2)
            }
            byteScratch[outBytes++] = (interp and 0xFF).toByte()
            byteScratch[outBytes++] = ((interp ushr 8) and 0xFF).toByte()
            writtenFrames48k++
        }

        prevSample = src[count - 1]
        totalInputSamples += count.toLong()
        if (outBytes > 0) {
            output.write(byteScratch, 0, outBytes)
        }
    }

    fun finish() {
        if (sourceRate != targetRate && hasPrevSample && lastPosAfterChunk < 0.0) {
            val s = clampToPcm16(prevSample)
            output.write(s and 0xFF)
            output.write((s ushr 8) and 0xFF)
            writtenFrames48k++
        }
        output.flush()
    }

    override fun close() {
        runCatching { output.close() }
    }

    private fun ensureScratch(minBytes: Int) {
        if (byteScratch.size < minBytes) {
            var newCap = byteScratch.size.coerceAtLeast(16_384)
            while (newCap < minBytes) newCap *= 2
            byteScratch = ByteArray(newCap)
        }
    }

    private fun clampToPcm16(value: Double): Int {
        if (value.isNaN()) return 0
        if (value >= Short.MAX_VALUE.toDouble()) return Short.MAX_VALUE.toInt()
        if (value <= Short.MIN_VALUE.toDouble()) return Short.MIN_VALUE.toInt()
        return value.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
    }
}

/**
 * 将交错 PCM16 样本按声道分流到独立 48kHz 临时文件，避免大文件解码 OOM。
 */
internal class Demuxed48kSink(
    cacheDir: File,
    sourceSampleRateHz: Int,
    private val sourceChannels: Int,
    private val targetChannels: Int
) : AutoCloseable {
    val channelFiles: Array<File> = Array(targetChannels) { ch ->
        File.createTempFile("shike_df_in_ch${ch}_", ".pcm", cacheDir)
    }
    private val resamplers = Array(targetChannels) { ch ->
        StreamingChannelResampler(sourceSampleRateHz, OFFLINE_TARGET_SAMPLE_RATE, channelFiles[ch])
    }
    private var channelScratch = Array(targetChannels) { DoubleArray(4_096) }

    fun writeInterleaved(interleaved: ShortArray, sampleCount: Int) {
        val frameCount = sampleCount / sourceChannels
        if (frameCount <= 0) return
        if (channelScratch[0].size < frameCount) {
            channelScratch = Array(targetChannels) { DoubleArray(frameCount) }
        }
        for (f in 0 until frameCount) {
            val base = f * sourceChannels
            for (ch in 0 until targetChannels) {
                channelScratch[ch][f] = interleaved[base + ch].toDouble()
            }
        }
        for (ch in 0 until targetChannels) {
            resamplers[ch].writeSamples(channelScratch[ch], frameCount)
        }
    }

    fun finishAndGetFrameCount(): Long {
        var minFrames = Long.MAX_VALUE
        for (ch in 0 until targetChannels) {
            resamplers[ch].finish()
            minFrames = minOf(minFrames, resamplers[ch].writtenFrames48k)
        }
        return if (minFrames == Long.MAX_VALUE) 0L else minFrames
    }

    override fun close() {
        resamplers.forEach { runCatching { it.close() } }
    }

    fun deleteFiles() {
        close()
        channelFiles.forEach { runCatching { it.delete() } }
    }
}
