package com.shike.rec

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer

/**
 * 纯 Kotlin 解码帧对齐与声道一致性守卫：
 * - 支持跨缓冲区奇数字节拼接（carryByte）与非帧对齐样本暂存（residualShorts）；
 * - 若在创建 [Demuxed48kSink] 前收到格式变更，自动重建缓冲区；
 * - 若在 [Demuxed48kSink] 创建后声道数或采样率中途突变，立即抛错中止。
 */
internal class DecoderFrameBuffer(initialChannels: Int = 0, initialSampleRateHz: Int = 0) {

    var channels: Int = initialChannels.coerceAtLeast(0)
        private set
    var sampleRateHz: Int = initialSampleRateHz.coerceAtLeast(0)
        private set

    private var residualShorts = ShortArray(channels)
    private var residualCount = 0
    private var hasCarryByte = false
    private var carryByte = 0
    private var scratch = ShortArray(8_192)
    private var byteScratch = ByteArray(16_384)

    val residualCapacity: Int
        get() = residualShorts.size

    fun onOutputFormatChanged(newSampleRateHz: Int, newChannels: Int, sinkCreated: Boolean) {
        if (sinkCreated) {
            if (newChannels > 0 && channels > 0 && newChannels != channels) {
                throw IllegalStateException("解码流声道数中途变更: $channels -> $newChannels")
            }
            if (newSampleRateHz > 0 && sampleRateHz > 0 && newSampleRateHz != sampleRateHz) {
                throw IllegalStateException("解码流采样率中途变更: $sampleRateHz -> $newSampleRateHz")
            }
            return
        }
        if (newSampleRateHz > 0) {
            sampleRateHz = newSampleRateHz
        }
        if (newChannels > 0 && newChannels != channels) {
            channels = newChannels
            residualShorts = ShortArray(newChannels)
            residualCount = 0
            hasCarryByte = false
            carryByte = 0
        }
    }

    fun appendLeByteBuffer(buffer: ByteBuffer, byteCount: Int): Int {
        if (byteCount <= 0) return 0
        if (byteScratch.size < byteCount) {
            var cap = byteScratch.size.coerceAtLeast(16_384)
            while (cap < byteCount) cap *= 2
            byteScratch = ByteArray(cap)
        }
        buffer.get(byteScratch, 0, byteCount)
        return appendLeBytes(byteScratch, 0, byteCount)
    }

    fun appendLeBytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        require(channels > 0) { "channels must be positive before appending samples: $channels" }
        if (length <= 0) return 0

        val maxNewShorts = (length + if (hasCarryByte) 1 else 0) / 2
        val needed = residualCount + maxNewShorts
        if (scratch.size < needed) {
            var cap = scratch.size.coerceAtLeast(8_192)
            while (cap < needed) cap *= 2
            scratch = ShortArray(cap)
        }

        for (i in 0 until residualCount) {
            scratch[i] = residualShorts[i]
        }

        var idx = offset
        val end = offset + length
        var totalShorts = residualCount

        if (hasCarryByte && idx < end) {
            val hi = bytes[idx++].toInt() and 0xFF
            scratch[totalShorts++] = ((hi shl 8) or carryByte).toShort()
            hasCarryByte = false
        }
        while (idx + 1 < end) {
            val lo = bytes[idx].toInt() and 0xFF
            val hi = bytes[idx + 1].toInt() and 0xFF
            scratch[totalShorts++] = ((hi shl 8) or lo).toShort()
            idx += 2
        }
        if (idx < end) {
            carryByte = bytes[idx].toInt() and 0xFF
            hasCarryByte = true
        }

        val usableShorts = (totalShorts / channels) * channels
        val leftover = totalShorts - usableShorts
        for (i in 0 until leftover) {
            residualShorts[i] = scratch[usableShorts + i]
        }
        residualCount = leftover
        return usableShorts
    }

    fun bufferArray(): ShortArray = scratch
}

internal object MediaExtractorAudioDecoder {

    private const val CODEC_TIMEOUT_US = 10_000L
    private const val MAX_DECODE_EOS_TRY_AGAIN = 100

    private data class AudioTrackSelection(
        val trackIndex: Int,
        val format: MediaFormat,
        val mime: String,
        val sampleRateHz: Int,
        val channels: Int,
        val durationUs: Long
    )

    fun decodeTo48kFiles(
        context: Context,
        uri: Uri,
        cancelToken: OfflineDeepFilterEnhancer.CancelToken,
        onDecodeProgress: (Float) -> Unit
    ): PreparedChannels {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var sink: Demuxed48kSink? = null
        var ownershipTransferred = false
        try {
            extractor.setDataSource(context, uri, null)
            val track = selectAudioTrack(extractor)
            extractor.selectTrack(track.trackIndex)
            codec = MediaCodec.createDecoderByType(track.mime).apply {
                configure(track.format, null, null, 0)
                start()
            }

            val activeSink = runDecodeLoop(
                context = context,
                extractor = extractor,
                codec = codec,
                track = track,
                cancelToken = cancelToken,
                onDecodeProgress = onDecodeProgress,
                onSinkCreated = { sink = it }
            ) ?: throw IllegalStateException("记录文件为空或无法解码有效音频")

            val frames48k = activeSink.finishAndGetFrameCount()
            activeSink.close()
            if (frames48k <= 0L) {
                throw IllegalStateException("记录文件为空或无法解码有效音频")
            }
            ownershipTransferred = true
            return PreparedChannels(activeSink.channelFiles, frames48k)
        } finally {
            if (!ownershipTransferred) {
                sink?.deleteFiles()
            }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun selectAudioTrack(extractor: MediaExtractor): AudioTrackSelection {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/", ignoreCase = true)) {
                val sampleRate = fmt.getIntOrZero(MediaFormat.KEY_SAMPLE_RATE)
                val channels = fmt.getIntOrZero(MediaFormat.KEY_CHANNEL_COUNT)
                val durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                    fmt.getLong(MediaFormat.KEY_DURATION)
                } else {
                    0L
                }
                return AudioTrackSelection(i, fmt, mime, sampleRate, channels, durationUs)
            }
        }
        throw IllegalStateException("未在文件中找到音频轨")
    }

    private fun runDecodeLoop(
        context: Context,
        extractor: MediaExtractor,
        codec: MediaCodec,
        track: AudioTrackSelection,
        cancelToken: OfflineDeepFilterEnhancer.CancelToken,
        onDecodeProgress: (Float) -> Unit,
        onSinkCreated: (Demuxed48kSink) -> Unit
    ): Demuxed48kSink? {
        val bufferInfo = MediaCodec.BufferInfo()
        val frameBuffer = DecoderFrameBuffer(track.channels, track.sampleRateHz)
        var sink: Demuxed48kSink? = null
        var sawInputEos = false
        var sawOutputEos = false
        var eosTryAgainCount = 0

        while (!sawOutputEos) {
            if (cancelToken.isCancelled) throw EnhanceCancelledException()
            if (!sawInputEos) {
                sawInputEos = feedInputBuffer(extractor, codec)
            }

            val outIdx = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (sawInputEos && ++eosTryAgainCount >= MAX_DECODE_EOS_TRY_AGAIN) {
                        sawOutputEos = true
                    }
                }

                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    eosTryAgainCount = 0
                    val outFmt = codec.outputFormat
                    frameBuffer.onOutputFormatChanged(
                        newSampleRateHz = outFmt.getIntOrZero(MediaFormat.KEY_SAMPLE_RATE),
                        newChannels = outFmt.getIntOrZero(MediaFormat.KEY_CHANNEL_COUNT),
                        sinkCreated = sink != null
                    )
                }

                outIdx >= 0 -> {
                    eosTryAgainCount = 0
                    sink = drainDecodedOutputBuffer(
                        context = context,
                        codec = codec,
                        outIdx = outIdx,
                        bufferInfo = bufferInfo,
                        frameBuffer = frameBuffer,
                        currentSink = sink,
                        durationUs = track.durationUs,
                        onSinkCreated = onSinkCreated,
                        onDecodeProgress = onDecodeProgress
                    )
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        sawOutputEos = true
                    }
                }
            }
        }
        return sink
    }

    private fun feedInputBuffer(extractor: MediaExtractor, codec: MediaCodec): Boolean {
        val inIdx = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
        if (inIdx < 0) return false
        val inBuf = codec.getInputBuffer(inIdx)
        if (inBuf == null) {
            codec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
            return false
        }
        val sampleSize = extractor.readSampleData(inBuf, 0)
        if (sampleSize < 0) {
            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            return true
        }
        val pts = extractor.sampleTime.coerceAtLeast(0L)
        codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
        extractor.advance()
        return false
    }

    private fun drainDecodedOutputBuffer(
        context: Context,
        codec: MediaCodec,
        outIdx: Int,
        bufferInfo: MediaCodec.BufferInfo,
        frameBuffer: DecoderFrameBuffer,
        currentSink: Demuxed48kSink?,
        durationUs: Long,
        onSinkCreated: (Demuxed48kSink) -> Unit,
        onDecodeProgress: (Float) -> Unit
    ): Demuxed48kSink? {
        val outBuf = codec.getOutputBuffer(outIdx) ?: return currentSink
        if (bufferInfo.size <= 0 || frameBuffer.sampleRateHz <= 0 || frameBuffer.channels <= 0) {
            return currentSink
        }
        val activeSink = currentSink ?: Demuxed48kSink(
            cacheDir = context.cacheDir,
            sourceSampleRateHz = frameBuffer.sampleRateHz,
            sourceChannels = frameBuffer.channels,
            targetChannels = frameBuffer.channels.coerceIn(1, 2)
        ).also(onSinkCreated)

        outBuf.position(bufferInfo.offset)
        outBuf.limit(bufferInfo.offset + bufferInfo.size)
        val usableShorts = frameBuffer.appendLeByteBuffer(outBuf, bufferInfo.size)
        if (usableShorts > 0) {
            activeSink.writeInterleaved(frameBuffer.bufferArray(), usableShorts)
        }
        if (durationUs > 0L) {
            onDecodeProgress(
                (bufferInfo.presentationTimeUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f)
            )
        }
        return activeSink
    }

    private fun MediaFormat.getIntOrZero(key: String): Int =
        if (containsKey(key)) getInteger(key) else 0
}
