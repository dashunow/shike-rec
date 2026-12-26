package com.shike.rec

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream

internal object OfflineAudioEncoder {

    private const val ENCODE_CHUNK_FRAMES = 4_096

    fun encodeChannelFilesOutput(
        pending: PendingRecording,
        channelFiles: Array<File>,
        totalFrames: Long,
        sampleRateHz: Int,
        cancelToken: OfflineDeepFilterEnhancer.CancelToken,
        onEncodeProgress: (Float) -> Unit
    ) {
        val channels = channelFiles.size
        val streams = Array(channels) { ch ->
            BufferedInputStream(FileInputStream(channelFiles[ch]), OFFLINE_IO_BUFFER_BYTES)
        }
        try {
            val channelByteBufs = Array(channels) { ByteArray(ENCODE_CHUNK_FRAMES * 2) }
            val interleavedChunk = ShortArray(ENCODE_CHUNK_FRAMES * channels)

            if (pending.format == ArchiveFormat.WAV) {
                encodeWav(
                    pending = pending,
                    streams = streams,
                    channelByteBufs = channelByteBufs,
                    interleavedChunk = interleavedChunk,
                    totalFrames = totalFrames,
                    sampleRateHz = sampleRateHz,
                    channels = channels,
                    cancelToken = cancelToken,
                    onEncodeProgress = onEncodeProgress
                )
            } else {
                encodeCompressed(
                    pending = pending,
                    streams = streams,
                    channelByteBufs = channelByteBufs,
                    interleavedChunk = interleavedChunk,
                    totalFrames = totalFrames,
                    sampleRateHz = sampleRateHz,
                    channels = channels,
                    cancelToken = cancelToken,
                    onEncodeProgress = onEncodeProgress
                )
            }
        } finally {
            streams.forEach { runCatching { it.close() } }
        }
    }

    private fun encodeWav(
        pending: PendingRecording,
        streams: Array<BufferedInputStream>,
        channelByteBufs: Array<ByteArray>,
        interleavedChunk: ShortArray,
        totalFrames: Long,
        sampleRateHz: Int,
        channels: Int,
        cancelToken: OfflineDeepFilterEnhancer.CancelToken,
        onEncodeProgress: (Float) -> Unit
    ) {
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
    }

    private fun encodeCompressed(
        pending: PendingRecording,
        streams: Array<BufferedInputStream>,
        channelByteBufs: Array<ByteArray>,
        interleavedChunk: ShortArray,
        totalFrames: Long,
        sampleRateHz: Int,
        channels: Int,
        cancelToken: OfflineDeepFilterEnhancer.CancelToken,
        onEncodeProgress: (Float) -> Unit
    ) {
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
            OfflineDeepFilterEnhancer.checkCancelled(cancelToken)
            encoder.finish()
            if (!encoder.hasMuxedSamples) {
                throw IllegalStateException("音频编码未产生有效输出数据")
            }
        }
    }

    private inline fun streamInterleaveLoop(
        streams: Array<BufferedInputStream>,
        channelByteBufs: Array<ByteArray>,
        interleavedChunk: ShortArray,
        totalFrames: Long,
        channels: Int,
        cancelToken: OfflineDeepFilterEnhancer.CancelToken,
        onChunk: (chunkSamples: Int, encodedFrames: Long) -> Unit
    ) {
        var encodedFrames = 0L
        while (encodedFrames < totalFrames) {
            OfflineDeepFilterEnhancer.checkCancelled(cancelToken)
            val framesToRead = minOf(ENCODE_CHUNK_FRAMES.toLong(), totalFrames - encodedFrames).toInt()
            val bytesToRead = framesToRead * 2
            for (ch in 0 until channels) {
                OfflineAudioDecoder.readFully(streams[ch], channelByteBufs[ch], bytesToRead)
            }
            interleaveChannelBytes(channelByteBufs, interleavedChunk, framesToRead, channels)
            encodedFrames += framesToRead.toLong()
            onChunk(framesToRead * channels, encodedFrames)
        }
    }

    private fun interleaveChannelBytes(
        channelByteBufs: Array<ByteArray>,
        interleavedChunk: ShortArray,
        framesToRead: Int,
        channels: Int
    ) {
        if (channels == 1) {
            val bytes = channelByteBufs[0]
            for (f in 0 until framesToRead) {
                val lo = bytes[f * 2].toInt() and 0xFF
                val hi = bytes[f * 2 + 1].toInt() and 0xFF
                interleavedChunk[f] = ((hi shl 8) or lo).toShort()
            }
            return
        }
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
}
