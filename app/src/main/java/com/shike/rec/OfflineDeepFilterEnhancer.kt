package com.shike.rec

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.kaleyra.noise_filter.DeepFilterNet
import com.kaleyra.noise_filter.model_loader.DeepFilterModelLoader
import com.rikorose.deepfilternet.NativeDeepFilterNet
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 基于 DeepFilterNet (48kHz 单声道神经降噪) 的流式离线音质精修引擎：
 * 流式解码 (.wav/.m4a/.ogg) -> 分声道流式重采样至 48kHz（临时 PCM 文件，恒定低内存）
 * -> 逐声道独立 DeepFilterNet 实例推理 -> 流式交错编码另存为 `<原名>_精修.<ext>`。
 */
object OfflineDeepFilterEnhancer {

    private const val TARGET_SAMPLE_RATE = 48_000
    private const val CODEC_TIMEOUT_US = 10_000L
    private const val MAX_DECODE_EOS_TRY_AGAIN = 100
    private const val MODEL_LOAD_TIMEOUT_MS = 20_000L
    private const val ENCODE_CHUNK_FRAMES = 4_096
    private const val IO_BUFFER_BYTES = 65_536
    private const val MAX_WAV_FMT_BYTES = 65_536L

    class CancelToken {
        @Volatile
        var isCancelled: Boolean = false
            private set

        fun cancel() {
            isCancelled = true
        }
    }

    interface Callback {
        fun onProgress(percent: Int, stageLabel: String)
        fun onSuccess(outputDisplayName: String)
        fun onError(message: String)
    }

    fun targetFormatFor(sourceFormat: ArchiveFormat): ArchiveFormat =
        RecordingStorage.resolveEffectiveFormat(sourceFormat)

    private class CancelledException : RuntimeException("已取消离线精修")

    /**
     * 单次精修任务内复用模型二进制字节流，避免双声道重复读取 7.98MB raw 模型文件，
     * 同时确保每个声道创建各自独立的 [NativeDeepFilterNet] 推理状态实例，防止跨声道隐状态污染。
     */
    private class CachingDeepFilterModelLoader : DeepFilterModelLoader {
        private val lock = Any()

        @Volatile
        private var cachedModelBytes: ByteArray? = null

        override suspend fun load(context: Context): ByteArray {
            cachedModelBytes?.let { return it }
            return synchronized(lock) {
                cachedModelBytes ?: context.resources
                    .openRawResource(com.kaleyra.noise_filter.R.raw.deep_filter_mobile_model)
                    .use { it.readBytes() }
                    .also { cachedModelBytes = it }
            }
        }
    }

    /**
     * 二阶 Butterworth 低通滤波器，用于 >48kHz 音频下采样前的抗混叠预滤波。
     */
    private class BiquadLowPass(sampleRateHz: Int, cutoffHz: Double) {
        private val b0: Double
        private val b1: Double
        private val b2: Double
        private val a1: Double
        private val a2: Double
        private var z1 = 0.0
        private var z2 = 0.0

        init {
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
     * 直接写入 48kHz Little-Endian PCM16 临时文件。
     */
    private class StreamingChannelResampler(
        private val sourceRate: Int,
        private val targetRate: Int,
        outFile: File
    ) : AutoCloseable {
        private val output = BufferedOutputStream(FileOutputStream(outFile), IO_BUFFER_BYTES)
        private val step = sourceRate.toDouble() / targetRate.toDouble()
        private val antiAliasFilter = if (sourceRate > targetRate) {
            BiquadLowPass(sourceRate, targetRate * 0.45)
        } else {
            null
        }
        private var byteScratch = ByteArray(16_384)
        private var hasPrevSample = false
        private var prevSample = 0.0
        private var pos = 0.0
        var writtenFrames48k: Long = 0L
            private set

        fun writeSamples(samples: DoubleArray, count: Int) {
            if (count <= 0) return

            if (sourceRate == targetRate) {
                val byteCount = count * 2
                ensureScratch(byteCount)
                for (i in 0 until count) {
                    val s = clampToPcm16(samples[i])
                    byteScratch[i * 2] = (s and 0xFF).toByte()
                    byteScratch[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
                }
                output.write(byteScratch, 0, byteCount)
                writtenFrames48k += count.toLong()
                return
            }

            if (antiAliasFilter != null) {
                for (i in 0 until count) {
                    samples[i] = antiAliasFilter.process(samples[i])
                }
            }

            if (!hasPrevSample) {
                prevSample = samples[0]
                hasPrevSample = true
                pos = 0.0
            }

            val estimatedOut = ((count / step) + 4).toInt().coerceAtLeast(16)
            ensureScratch(estimatedOut * 2)
            var outBytes = 0

            while (pos < count - 1) {
                val s0: Double
                val s1: Double
                val frac: Double
                if (pos < 0.0) {
                    s0 = prevSample
                    s1 = samples[0]
                    frac = pos + 1.0
                } else {
                    val idx0 = pos.toInt()
                    s0 = samples[idx0]
                    s1 = samples[idx0 + 1]
                    frac = pos - idx0
                }
                val interp = clampToPcm16(s0 + (s1 - s0) * frac)
                if (outBytes + 2 > byteScratch.size) {
                    ensureScratch(byteScratch.size * 2)
                }
                byteScratch[outBytes++] = (interp and 0xFF).toByte()
                byteScratch[outBytes++] = ((interp ushr 8) and 0xFF).toByte()
                writtenFrames48k++
                pos += step
            }

            prevSample = samples[count - 1]
            pos -= count.toDouble()
            if (outBytes > 0) {
                output.write(byteScratch, 0, outBytes)
            }
        }

        fun finish() {
            if (sourceRate != targetRate && hasPrevSample && pos < 0.0) {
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

        private fun clampToPcm16(value: Double): Int =
            value.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
    }

    /**
     * 将交错 PCM16 样本按声道分流到独立 48kHz 临时文件，避免大文件解码 OOM。
     */
    private class Demuxed48kSink(
        private val cacheDir: File,
        private val sourceSampleRateHz: Int,
        private val sourceChannels: Int,
        val targetChannels: Int
    ) : AutoCloseable {
        val channelFiles: Array<File> = Array(targetChannels) { ch ->
            File.createTempFile("shike_df_in_ch${ch}_", ".pcm", cacheDir)
        }
        private val resamplers = Array(targetChannels) { ch ->
            StreamingChannelResampler(sourceSampleRateHz, TARGET_SAMPLE_RATE, channelFiles[ch])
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

    private data class PreparedChannels(
        val channelFiles: Array<File>,
        val frames48k: Long
    )

    fun enhanceAsync(
        context: Context,
        item: RecordingItem,
        attenuationLimitDb: Float = 50f,
        cancelToken: CancelToken,
        callback: Callback
    ) {
        val appContext = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())

        fun postProgress(percent: Int, stageLabel: String) {
            mainHandler.post { callback.onProgress(percent.coerceIn(0, 100), stageLabel) }
        }

        fun postSuccess(outputName: String) {
            mainHandler.post { callback.onSuccess(outputName) }
        }

        fun postError(message: String) {
            mainHandler.post { callback.onError(message) }
        }

        Thread({
            var pending: PendingRecording? = null
            val tempFiles = ArrayList<File>(4)
            try {
                checkCancelled(cancelToken)
                postProgress(2, "正在解码并重采样至 48kHz...")
                val prepared = decodeTo48kChannelFiles(
                    context = appContext,
                    item = item,
                    cancelToken = cancelToken,
                    onDecodeProgress = { ratio ->
                        val pct = 2 + (ratio * 20f).roundToInt()
                        postProgress(pct, "正在解码并重采样至 48kHz...")
                    }
                )
                prepared.channelFiles.forEach { tempFiles.add(it) }
                if (prepared.frames48k <= 0L) {
                    throw IllegalStateException("记录文件为空或无法解码有效音频")
                }

                val channels = prepared.channelFiles.size
                val enhancedFiles = Array(channels) { ch ->
                    File.createTempFile("shike_df_out_ch${ch}_", ".pcm", appContext.cacheDir)
                        .also { tempFiles.add(it) }
                }

                val clampedAttenuation = attenuationLimitDb.coerceIn(0f, 100f)
                val sharedModelLoader = CachingDeepFilterModelLoader()
                for (ch in 0 until channels) {
                    checkCancelled(cancelToken)
                    val chPercentStart = 24 + (ch * 60) / channels
                    val chPercentEnd = 24 + ((ch + 1) * 60) / channels
                    processChannelFileWithDeepFilter(
                        context = appContext,
                        inputPcmFile = prepared.channelFiles[ch],
                        outputPcmFile = enhancedFiles[ch],
                        totalSamples = prepared.frames48k,
                        attenuationLimitDb = clampedAttenuation,
                        modelLoader = sharedModelLoader,
                        channelIndex = ch,
                        totalChannels = channels,
                        percentStart = chPercentStart,
                        percentEnd = chPercentEnd,
                        cancelToken = cancelToken,
                        onProgress = { pct, label -> postProgress(pct, label) }
                    )
                    // 单声道推理完成后立即清理对应输入临时文件，最小化磁盘占用
                    runCatching { prepared.channelFiles[ch].delete() }
                }

                checkCancelled(cancelToken)
                postProgress(86, "正在编码保存精修文件...")

                val sourceFormat = RecordingStorage.inferFormat(item.displayName, item.mimeType)
                val targetFormat = targetFormatFor(sourceFormat)
                val rawBaseName = item.displayName.substringBeforeLast('.', item.displayName)
                    .ifBlank { "ShiKe" }
                val outputBaseName = "${rawBaseName}_精修"

                pending = RecordingStorage.createPendingRecording(
                    context = appContext,
                    format = targetFormat,
                    customBaseName = outputBaseName
                )

                encodeChannelFilesOutput(
                    pending = pending,
                    channelFiles = enhancedFiles,
                    totalFrames = prepared.frames48k,
                    sampleRateHz = TARGET_SAMPLE_RATE,
                    cancelToken = cancelToken,
                    onEncodeProgress = { ratio ->
                        val pct = 86 + (ratio * 13f).roundToInt()
                        postProgress(pct, "正在编码保存精修文件...")
                    }
                )

                checkCancelled(cancelToken)
                RecordingStorage.finalizeRecording(appContext, pending)
                val savedName = pending.displayName
                pending = null
                postProgress(100, "精修完成")
                postSuccess(savedName)
            } catch (_: CancelledException) {
                RecordingStorage.discardRecording(appContext, pending)
                pending = null
                postError("已取消精修")
            } catch (t: Throwable) {
                RecordingStorage.discardRecording(appContext, pending)
                pending = null
                postError(t.message?.takeIf { it.isNotBlank() } ?: "离线精修失败")
            } finally {
                tempFiles.forEach { runCatching { it.delete() } }
            }
        }, "ShiKe-DeepFilter").start()
    }

    private fun checkCancelled(cancelToken: CancelToken) {
        if (cancelToken.isCancelled) {
            throw CancelledException()
        }
    }

    private fun decodeTo48kChannelFiles(
        context: Context,
        item: RecordingItem,
        cancelToken: CancelToken,
        onDecodeProgress: (Float) -> Unit
    ): PreparedChannels {
        if (RecordingStorage.inferFormat(item.displayName, item.mimeType) == ArchiveFormat.WAV) {
            try {
                val wavResult = decodeWavStreamTo48kFiles(
                    context = context,
                    uri = item.uri,
                    cancelToken = cancelToken,
                    onDecodeProgress = onDecodeProgress
                )
                if (wavResult != null) {
                    return wavResult
                }
            } catch (c: CancelledException) {
                throw c
            } catch (_: Throwable) {
                // 回退 MediaExtractor（非标准或分段 WAV）
            }
        }
        return decodeWithMediaExtractorTo48kFiles(
            context = context,
            uri = item.uri,
            cancelToken = cancelToken,
            onDecodeProgress = onDecodeProgress
        )
    }

    private fun decodeWavStreamTo48kFiles(
        context: Context,
        uri: Uri,
        cancelToken: CancelToken,
        onDecodeProgress: (Float) -> Unit
    ): PreparedChannels? {
        val stream = context.contentResolver.openInputStream(uri) ?: return null
        var sink: Demuxed48kSink? = null
        return try {
            stream.use { raw ->
                val input = BufferedInputStream(raw, IO_BUFFER_BYTES)
                val header12 = readExactOrNull(input, 12) ?: return null
                if (ascii(header12, 0, 4) != "RIFF" || ascii(header12, 8, 4) != "WAVE") {
                    return null
                }

                var audioFormat = -1
                var channels = 0
                var sampleRateHz = 0
                var bitsPerSample = 0
                var shortScratch = ShortArray(8_192)
                var hasData = false

                while (true) {
                    checkCancelled(cancelToken)
                    val chunkHeader = readExactOrNull(input, 8) ?: break
                    val chunkId = ascii(chunkHeader, 0, 4)
                    val chunkSize = uint32Le(chunkHeader, 4)

                    when (chunkId) {
                        "fmt " -> {
                            if (chunkSize < 16L || chunkSize > MAX_WAV_FMT_BYTES) {
                                return null
                            }
                            val fmtLen = chunkSize.toInt()
                            val fmtBytes = ByteArray(fmtLen)
                            readFully(input, fmtBytes, fmtLen)
                            val bb = ByteBuffer.wrap(fmtBytes).order(ByteOrder.LITTLE_ENDIAN)
                            audioFormat = bb.short.toInt() and 0xFFFF
                            channels = bb.short.toInt() and 0xFFFF
                            sampleRateHz = bb.int
                            bb.int // byteRate
                            bb.short // blockAlign
                            bitsPerSample = bb.short.toInt() and 0xFFFF
                            if (audioFormat != 1 || bitsPerSample != 16 || channels <= 0 || sampleRateHz <= 0) {
                                return null
                            }
                        }

                        "data" -> {
                            if (audioFormat != 1 || channels <= 0 || sampleRateHz <= 0) return null
                            val activeSink = sink ?: Demuxed48kSink(
                                cacheDir = context.cacheDir,
                                sourceSampleRateHz = sampleRateHz,
                                sourceChannels = channels,
                                targetChannels = channels.coerceIn(1, 2)
                            ).also { sink = it }

                            val buf = ByteArray(16_384)
                            var remaining = chunkSize
                            var carryByte: Int? = null
                            var processedBytes = 0L
                            var carryShorts = ShortArray(channels)
                            var carryShortCount = 0

                            while (remaining > 0L) {
                                checkCancelled(cancelToken)
                                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                val n = input.read(buf, 0, toRead)
                                if (n <= 0) break
                                remaining -= n.toLong()
                                processedBytes += n.toLong()

                                var idx = 0
                                var shortCount = 0
                                if (carryShortCount > 0) {
                                    for (c in 0 until carryShortCount) {
                                        shortScratch[shortCount++] = carryShorts[c]
                                    }
                                    carryShortCount = 0
                                }
                                if (carryByte != null) {
                                    val hi = buf[0].toInt() and 0xFF
                                    shortScratch[shortCount++] = ((hi shl 8) or carryByte).toShort()
                                    carryByte = null
                                    idx = 1
                                }
                                while (idx + 1 < n) {
                                    val lo = buf[idx].toInt() and 0xFF
                                    val hi = buf[idx + 1].toInt() and 0xFF
                                    if (shortCount >= shortScratch.size) {
                                        shortScratch = shortScratch.copyOf(shortScratch.size * 2)
                                    }
                                    shortScratch[shortCount++] = ((hi shl 8) or lo).toShort()
                                    idx += 2
                                }
                                if (idx < n) {
                                    carryByte = buf[idx].toInt() and 0xFF
                                }

                                val usableShorts = (shortCount / channels) * channels
                                val leftover = shortCount - usableShorts
                                if (leftover > 0) {
                                    for (c in 0 until leftover) {
                                        carryShorts[c] = shortScratch[usableShorts + c]
                                    }
                                    carryShortCount = leftover
                                }
                                if (usableShorts > 0) {
                                    activeSink.writeInterleaved(shortScratch, usableShorts)
                                    hasData = true
                                }
                                if (chunkSize > 0L) {
                                    onDecodeProgress((processedBytes.toFloat() / chunkSize.toFloat()).coerceIn(0f, 1f))
                                }
                            }
                        }

                        else -> {
                            skipFully(input, chunkSize)
                        }
                    }

                    if ((chunkSize and 1L) != 0L) {
                        skipFully(input, 1L)
                    }
                }

                val activeSink = sink ?: return null
                if (!hasData) {
                    activeSink.deleteFiles()
                    return null
                }
                val frames48k = activeSink.finishAndGetFrameCount()
                activeSink.close()
                if (frames48k <= 0L) {
                    activeSink.deleteFiles()
                    return null
                }
                PreparedChannels(activeSink.channelFiles, frames48k)
            }
        } catch (t: Throwable) {
            sink?.deleteFiles()
            throw t
        }
    }

    private fun decodeWithMediaExtractorTo48kFiles(
        context: Context,
        uri: Uri,
        cancelToken: CancelToken,
        onDecodeProgress: (Float) -> Unit
    ): PreparedChannels {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var sink: Demuxed48kSink? = null
        try {
            extractor.setDataSource(context, uri, null)
            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/", ignoreCase = true)) {
                    audioTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || trackFormat == null) {
                throw IllegalStateException("未在文件中找到音频轨")
            }

            val mime = trackFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("未知音频编码格式")
            var currentSampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                0
            }
            var currentChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                0
            }
            val durationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                trackFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }

            extractor.selectTrack(audioTrackIndex)
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(trackFormat, null, null, 0)
                start()
            }

            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false
            var eosTryAgainCount = 0
            var shortScratch = ShortArray(8_192)
            var residualShorts = ShortArray(0)
            var residualCount = 0

            while (!sawOutputEos) {
                checkCancelled(cancelToken)
                if (!sawInputEos) {
                    val inIdx = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf == null) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                        } else {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                sawInputEos = true
                            } else {
                                val pts = extractor.sampleTime.coerceAtLeast(0L)
                                codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (sawInputEos) {
                            eosTryAgainCount++
                            if (eosTryAgainCount >= MAX_DECODE_EOS_TRY_AGAIN) {
                                sawOutputEos = true
                            }
                        }
                    }

                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        eosTryAgainCount = 0
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            currentSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            currentChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }

                    outIdx >= 0 -> {
                        eosTryAgainCount = 0
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0 && currentSampleRate > 0 && currentChannels > 0) {
                            val activeSink = sink ?: Demuxed48kSink(
                                cacheDir = context.cacheDir,
                                sourceSampleRateHz = currentSampleRate,
                                sourceChannels = currentChannels,
                                targetChannels = currentChannels.coerceIn(1, 2)
                            ).also {
                                sink = it
                                residualShorts = ShortArray(currentChannels)
                            }

                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val bufShorts = bufferInfo.size / 2
                            val totalShorts = residualCount + bufShorts
                            if (shortScratch.size < totalShorts) {
                                var cap = shortScratch.size.coerceAtLeast(8_192)
                                while (cap < totalShorts) cap *= 2
                                shortScratch = ShortArray(cap)
                            }
                            for (i in 0 until residualCount) {
                                shortScratch[i] = residualShorts[i]
                            }
                            val ordered = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            ordered.get(shortScratch, residualCount, bufShorts)

                            val usableShorts = (totalShorts / currentChannels) * currentChannels
                            val leftover = totalShorts - usableShorts
                            if (leftover > 0) {
                                for (i in 0 until leftover) {
                                    residualShorts[i] = shortScratch[usableShorts + i]
                                }
                            }
                            residualCount = leftover
                            if (usableShorts > 0) {
                                activeSink.writeInterleaved(shortScratch, usableShorts)
                            }

                            if (durationUs > 0L) {
                                onDecodeProgress((bufferInfo.presentationTimeUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f))
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEos = true
                        }
                    }
                }
            }

            val activeSink = sink ?: throw IllegalStateException("记录文件为空或无法解码有效音频")
            val frames48k = activeSink.finishAndGetFrameCount()
            activeSink.close()
            if (frames48k <= 0L) {
                activeSink.deleteFiles()
                throw IllegalStateException("记录文件为空或无法解码有效音频")
            }
            return PreparedChannels(activeSink.channelFiles, frames48k)
        } catch (t: Throwable) {
            sink?.deleteFiles()
            throw t
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun processChannelFileWithDeepFilter(
        context: Context,
        inputPcmFile: File,
        outputPcmFile: File,
        totalSamples: Long,
        attenuationLimitDb: Float,
        modelLoader: DeepFilterModelLoader,
        channelIndex: Int,
        totalChannels: Int,
        percentStart: Int,
        percentEnd: Int,
        cancelToken: CancelToken,
        onProgress: (Int, String) -> Unit
    ) {
        if (totalSamples <= 0L) return

        val stageTitle = if (totalChannels > 1) {
            "正在进行 AI 精修（声道 ${channelIndex + 1}/$totalChannels）..."
        } else {
            "正在加载 DeepFilterNet 模型..."
        }
        onProgress(percentStart, stageTitle)

        var dfWrapper: NativeDeepFilterNet? = null
        val modelRef = AtomicReference<DeepFilterNet?>(null)
        val closedOrCancelled = AtomicBoolean(false)
        try {
            val latch = CountDownLatch(1)
            dfWrapper = NativeDeepFilterNet(
                context = context,
                attenuationLimit = attenuationLimitDb,
                modelLoader = modelLoader
            )
            dfWrapper.onModelLoaded { model ->
                if (closedOrCancelled.get() || cancelToken.isCancelled) {
                    runCatching { model.release() }
                    latch.countDown()
                    return@onModelLoaded
                }
                if (!modelRef.compareAndSet(null, model)) {
                    runCatching { model.release() }
                }
                latch.countDown()
            }

            var waitedMs = 0L
            while (!latch.await(100L, TimeUnit.MILLISECONDS)) {
                checkCancelled(cancelToken)
                waitedMs += 100L
                if (waitedMs >= MODEL_LOAD_TIMEOUT_MS) {
                    throw IllegalStateException("DeepFilterNet 模型加载超时")
                }
            }

            val model = modelRef.get() ?: throw IllegalStateException("DeepFilterNet 模型初始化失败")
            val frameLengthBytes = model.frameLength.toInt()
            if (frameLengthBytes <= 0 || frameLengthBytes % 2 != 0) {
                throw IllegalStateException("DeepFilterNet 帧长度异常: $frameLengthBytes")
            }
            val frameSamples = frameLengthBytes / 2
            val directBuffer = ByteBuffer.allocateDirect(frameLengthBytes).apply {
                order(ByteOrder.LITTLE_ENDIAN)
            }
            val ioFrameBytes = ByteArray(frameLengthBytes)

            val totalFrames = ((totalSamples + frameSamples - 1L) / frameSamples).coerceAtLeast(1L)
            val workingLabel = if (totalChannels > 1) {
                "正在 AI 精修（声道 ${channelIndex + 1}/$totalChannels）..."
            } else {
                "正在进行 DeepFilterNet AI 降噪..."
            }
            onProgress(percentStart + 2, workingLabel)

            BufferedInputStream(FileInputStream(inputPcmFile), IO_BUFFER_BYTES).use { inStream ->
                BufferedOutputStream(FileOutputStream(outputPcmFile), IO_BUFFER_BYTES).use { outStream ->
                    var processedSamples = 0L
                    var frameIndex = 0L
                    var lastReportedPercent = percentStart + 2

                    while (processedSamples < totalSamples) {
                        checkCancelled(cancelToken)
                        val validSamples = minOf(frameSamples.toLong(), totalSamples - processedSamples).toInt()
                        val validBytes = validSamples * 2
                        readFully(inStream, ioFrameBytes, validBytes)
                        if (validBytes < frameLengthBytes) {
                            ioFrameBytes.fill(0, validBytes, frameLengthBytes)
                        }

                        directBuffer.clear()
                        directBuffer.put(ioFrameBytes, 0, frameLengthBytes)
                        directBuffer.flip()

                        model.processFrame(directBuffer)

                        directBuffer.rewind()
                        directBuffer.get(ioFrameBytes, 0, validBytes)
                        outStream.write(ioFrameBytes, 0, validBytes)

                        processedSamples += validSamples.toLong()
                        frameIndex++

                        if ((frameIndex and 0x0FL) == 0L || processedSamples >= totalSamples) {
                            val ratio = frameIndex.toFloat() / totalFrames.toFloat()
                            val pct = (percentStart + 2 + ((percentEnd - percentStart - 2) * ratio)).roundToInt()
                            if (pct > lastReportedPercent) {
                                lastReportedPercent = pct
                                onProgress(pct, workingLabel)
                            }
                        }
                    }
                    outStream.flush()
                }
            }
        } finally {
            closedOrCancelled.set(true)
            val model = modelRef.getAndSet(null)
            runCatching { model?.release() }
            if (model == null) {
                runCatching { dfWrapper?.release() }
            }
        }
    }

    private fun encodeChannelFilesOutput(
        pending: PendingRecording,
        channelFiles: Array<File>,
        totalFrames: Long,
        sampleRateHz: Int,
        cancelToken: CancelToken,
        onEncodeProgress: (Float) -> Unit
    ) {
        val channels = channelFiles.size
        val streams = Array(channels) { ch ->
            BufferedInputStream(FileInputStream(channelFiles[ch]), IO_BUFFER_BYTES)
        }
        try {
            val channelByteBufs = Array(channels) { ByteArray(ENCODE_CHUNK_FRAMES * 2) }
            val interleavedChunk = ShortArray(ENCODE_CHUNK_FRAMES * channels)

            if (pending.format == ArchiveFormat.WAV) {
                val writer = when {
                    pending.pfd != null -> WavFileWriter(pending.pfd.fileDescriptor, sampleRateHz, channels)
                    pending.legacyFile != null -> WavFileWriter(pending.legacyFile, sampleRateHz, channels)
                    else -> throw IllegalStateException("缺少有效的精修输出目标")
                }
                writer.use { wav ->
                    streamInterleaveLoop(
                        streams = streams,
                        channelByteBufs = channelByteBufs,
                        interleavedChunk = interleavedChunk,
                        totalFrames = totalFrames,
                        channels = channels,
                        cancelToken = cancelToken
                    ) { chunkSamples, encodedFrames ->
                        wav.writePcm16(interleavedChunk, chunkSamples, 0)
                        onEncodeProgress(encodedFrames.toFloat() / totalFrames.coerceAtLeast(1L))
                    }
                }
                return
            }

            val bitrate = when (pending.format) {
                ArchiveFormat.OGG -> if (channels >= 2) 128_000 else 64_000
                else -> if (channels >= 2) 192_000 else 128_000
            }

            MediaCodecAudioWriter(
                format = pending.format,
                sampleRateHz = sampleRateHz,
                channels = channels,
                bitrateBps = bitrate,
                outputFd = pending.pfd?.fileDescriptor,
                outputPath = pending.legacyFile?.absolutePath
            ).use { encoder ->
                streamInterleaveLoop(
                    streams = streams,
                    channelByteBufs = channelByteBufs,
                    interleavedChunk = interleavedChunk,
                    totalFrames = totalFrames,
                    channels = channels,
                    cancelToken = cancelToken
                ) { chunkSamples, encodedFrames ->
                    encoder.writePcm16(
                        pcmShorts = interleavedChunk,
                        offset = 0,
                        sampleCount = chunkSamples,
                        shouldAbort = { cancelToken.isCancelled }
                    )
                    onEncodeProgress(encodedFrames.toFloat() / totalFrames.coerceAtLeast(1L))
                }
                checkCancelled(cancelToken)
                encoder.finish()
                if (!encoder.hasMuxedSamples) {
                    throw IllegalStateException("音频编码未产生有效输出数据")
                }
            }
        } finally {
            streams.forEach { runCatching { it.close() } }
        }
    }

    private inline fun streamInterleaveLoop(
        streams: Array<BufferedInputStream>,
        channelByteBufs: Array<ByteArray>,
        interleavedChunk: ShortArray,
        totalFrames: Long,
        channels: Int,
        cancelToken: CancelToken,
        onChunk: (chunkSamples: Int, encodedFrames: Long) -> Unit
    ) {
        var encodedFrames = 0L
        while (encodedFrames < totalFrames) {
            checkCancelled(cancelToken)
            val framesToRead = minOf(ENCODE_CHUNK_FRAMES.toLong(), totalFrames - encodedFrames).toInt()
            val bytesToRead = framesToRead * 2
            for (ch in 0 until channels) {
                readFully(streams[ch], channelByteBufs[ch], bytesToRead)
            }
            if (channels == 1) {
                val bytes = channelByteBufs[0]
                for (f in 0 until framesToRead) {
                    val lo = bytes[f * 2].toInt() and 0xFF
                    val hi = bytes[f * 2 + 1].toInt() and 0xFF
                    interleavedChunk[f] = ((hi shl 8) or lo).toShort()
                }
            } else {
                for (f in 0 until framesToRead) {
                    val base = f * channels
                    val byteIdx = f * 2
                    for (ch in 0 until channels) {
                        val bytes = channelByteBufs[ch]
                        val lo = bytes[byteIdx].toInt() and 0xFF
                        val hi = bytes[byteIdx + 1].toInt() and 0xFF
                        interleavedChunk[base + ch] = ((hi shl 8) or lo).toShort()
                    }
                }
            }
            encodedFrames += framesToRead.toLong()
            onChunk(framesToRead * channels, encodedFrames)
        }
    }

    private fun readExactOrNull(input: InputStream, count: Int): ByteArray? {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(buf, offset, count - offset)
            if (n < 0) {
                return if (offset == 0) null else throw EOFException("WAV 数据不完整")
            }
            offset += n
        }
        return buf
    }

    private fun readFully(input: InputStream, dest: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val n = input.read(dest, offset, length - offset)
            if (n < 0) throw EOFException("WAV 区块读取提前结束")
            offset += n
        }
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        var remaining = bytes
        val scratch = ByteArray(4096)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val n = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                if (n < 0) break
                remaining -= n.toLong()
            }
        }
    }

    private fun ascii(bytes: ByteArray, offset: Int, len: Int): String =
        String(bytes, offset, len, Charsets.US_ASCII)

    private fun uint32Le(bytes: ByteArray, offset: Int): Long {
        val b0 = bytes[offset].toLong() and 0xFFL
        val b1 = bytes[offset + 1].toLong() and 0xFFL
        val b2 = bytes[offset + 2].toLong() and 0xFFL
        val b3 = bytes[offset + 3].toLong() and 0xFFL
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }
}
