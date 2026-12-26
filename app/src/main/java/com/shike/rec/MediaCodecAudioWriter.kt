package com.shike.rec

import android.annotation.SuppressLint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.FileDescriptor
import java.nio.ByteOrder

/**
 * 实时录音与离线精修共用的 AAC-LC (M4A) / Opus (OGG) 原生流式编码封装器。
 * 调用前应已通过 [RecordingStorage.resolveEffectiveFormat] 完成系统版本兼容性收敛。
 */
@SuppressLint("InlinedApi")
internal class MediaCodecAudioWriter(
    format: ArchiveFormat,
    private val sampleRateHz: Int,
    private val channels: Int,
    bitrateBps: Int,
    outputFd: FileDescriptor?,
    outputPath: String?,
    maxInputBytesHint: Int = 16_384
) : AutoCloseable {

    private val ioLock = Any()
    private val frameBytes = channels * 2
    private val bufferInfo = MediaCodec.BufferInfo()
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var muxerTrackIndex = -1

    @Volatile
    private var muxerStarted = false

    @Volatile
    private var muxedSampleCount = 0

    private var totalFramesEncoded = 0L

    @Volatile
    private var closed = false

    val hasMuxedSamples: Boolean
        get() = muxerStarted && muxedSampleCount > 0

    init {
        val isOgg = format == ArchiveFormat.OGG
        val mime = if (isOgg) MediaFormat.MIMETYPE_AUDIO_OPUS else MediaFormat.MIMETYPE_AUDIO_AAC
        val effectiveBitrate = if (isOgg) bitrateBps.coerceIn(24_000, 192_000) else bitrateBps
        val muxerFormat = if (isOgg) {
            MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
        } else {
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        }
        val encodeFormat = MediaFormat.createAudioFormat(mime, sampleRateHz, channels).apply {
            if (!isOgg) {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
            setInteger(MediaFormat.KEY_BIT_RATE, effectiveBitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputBytesHint.coerceAtLeast(16_384))
        }

        try {
            codec = MediaCodec.createEncoderByType(mime).apply {
                configure(encodeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            muxer = when {
                outputFd != null -> MediaMuxer(outputFd, muxerFormat)
                outputPath != null -> MediaMuxer(outputPath, muxerFormat)
                else -> throw IllegalStateException("缺少有效的音频编码输出目标")
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    fun writePcm16(
        pcmShorts: ShortArray,
        offset: Int = 0,
        sampleCount: Int = pcmShorts.size - offset,
        shouldAbort: () -> Boolean = { false }
    ) {
        synchronized(ioLock) {
            if (closed) return
            val activeCodec = codec ?: return
            val safeOffset = offset.coerceIn(0, pcmShorts.size)
            var remainingShorts = (sampleCount.coerceIn(0, pcmShorts.size - safeOffset) / channels) * channels
            var readPos = safeOffset

            while (remainingShorts > 0 && !shouldAbort() && !closed) {
                val inIdx = activeCodec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inIdx >= 0) {
                    val inputBuffer = activeCodec.getInputBuffer(inIdx)
                    if (inputBuffer == null) {
                        activeCodec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                        continue
                    }
                    inputBuffer.clear()
                    val capacityBytes = inputBuffer.remaining()
                    if (capacityBytes < frameBytes) {
                        activeCodec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                    }
                    val shortsToCopy = computeFeedStepShorts(remainingShorts, capacityBytes, channels)
                    if (shortsToCopy > 0) {
                        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
                            .asShortBuffer()
                            .put(pcmShorts, readPos, shortsToCopy)
                        val byteCount = shortsToCopy * 2
                        val ptsUs = totalFramesEncoded * 1_000_000L / sampleRateHz
                        totalFramesEncoded += (shortsToCopy / channels)
                        activeCodec.queueInputBuffer(inIdx, 0, byteCount, ptsUs, 0)
                        readPos += shortsToCopy
                        remainingShorts -= shortsToCopy
                    } else {
                        activeCodec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                    }
                }
                drainEncoder(endOfStream = false)
            }
        }
    }

    fun finish() {
        synchronized(ioLock) {
            if (closed) return
            val activeCodec = codec ?: return
            val ptsUs = totalFramesEncoded * 1_000_000L / sampleRateHz
            var eosQueued = false
            for (attempt in 0 until 25) {
                if (closed) return
                val inIdx = activeCodec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inIdx >= 0) {
                    activeCodec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    eosQueued = true
                    break
                }
                drainEncoder(endOfStream = false)
            }
            drainEncoder(endOfStream = eosQueued)
        }
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val activeCodec = codec ?: return
        val activeMuxer = muxer ?: return
        var tryAgainCount = 0

        while (true) {
            val outIdx = activeCodec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    tryAgainCount++
                    if (tryAgainCount >= MAX_EOS_TRY_AGAIN) return
                }

                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        muxerTrackIndex = activeMuxer.addTrack(activeCodec.outputFormat)
                        activeMuxer.start()
                        muxerStarted = true
                    }
                }

                outIdx >= 0 -> {
                    tryAgainCount = 0
                    val outputBuffer = activeCodec.getOutputBuffer(outIdx)
                    if (outputBuffer != null &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                        bufferInfo.size > 0 &&
                        muxerStarted
                    ) {
                        outputBuffer.position(bufferInfo.offset)
                        outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                        activeMuxer.writeSampleData(muxerTrackIndex, outputBuffer, bufferInfo)
                        muxedSampleCount++
                    }
                    activeCodec.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        return
                    }
                }
            }
        }
    }

    override fun close() {
        synchronized(ioLock) {
            if (closed) return
            closed = true

            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null

            if (muxerStarted) {
                runCatching { muxer?.stop() }
                muxerStarted = false
            }
            runCatching { muxer?.release() }
            muxer = null
        }
    }

    companion object {
        private const val CODEC_TIMEOUT_US = 10_000L
        private const val MAX_EOS_TRY_AGAIN = 50

        internal fun computeFeedStepShorts(
            remainingShorts: Int,
            inputCapacityBytes: Int,
            channels: Int
        ): Int {
            require(channels > 0) { "channels must be positive: $channels" }
            if (remainingShorts <= 0) return 0
            val frameBytes = channels * 2
            val maxAlignedShorts = (inputCapacityBytes / frameBytes) * channels
            if (maxAlignedShorts <= 0) {
                throw IllegalStateException("编码器输入缓冲区容量不足: $inputCapacityBytes")
            }
            return (minOf(remainingShorts, maxAlignedShorts) / channels) * channels
        }
    }
}
