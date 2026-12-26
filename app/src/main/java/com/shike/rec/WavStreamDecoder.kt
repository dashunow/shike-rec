package com.shike.rec

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object WavStreamDecoder {

    private const val MAX_WAV_FMT_BYTES = 65_536L

    private data class WavFormat(
        val channels: Int,
        val sampleRateHz: Int
    )

    fun decodeWavInputStreamTo48kFiles(
        rawInput: InputStream,
        cacheDir: File,
        isCancelled: () -> Boolean = { false },
        onCancel: () -> Nothing = { throw EnhanceCancelledException() },
        onDecodeProgress: (Float) -> Unit = {}
    ): PreparedChannels? {
        var sink: Demuxed48kSink? = null
        var ownershipTransferred = false
        try {
            val input = BufferedInputStream(rawInput, OFFLINE_IO_BUFFER_BYTES)
            val header12 = readExactOrNull(input, 12) ?: return null
            if (ascii(header12, 0, 4) != "RIFF" || ascii(header12, 8, 4) != "WAVE") {
                return null
            }

            var format: WavFormat? = null
            var hasData = false
            var shortScratch = ShortArray(8_192)

            while (true) {
                if (isCancelled()) onCancel()
                val chunkHeader = readExactOrNull(input, 8) ?: break
                val chunkId = ascii(chunkHeader, 0, 4)
                val chunkSize = uint32Le(chunkHeader, 4)

                when (chunkId) {
                    "fmt " -> {
                        val parsed = parseFmtChunk(input, chunkSize) ?: return null
                        if (sink != null && parsed != format) return null
                        format = parsed
                    }

                    "data" -> {
                        val activeFmt = format ?: return null
                        val activeSink = sink ?: createSink(cacheDir, activeFmt).also { sink = it }
                        val (wroteData, resizedScratch) = decodeDataChunk(
                            input, chunkSize, activeFmt.channels, activeSink, shortScratch,
                            isCancelled, onCancel, onDecodeProgress
                        )
                        shortScratch = resizedScratch
                        if (wroteData) hasData = true
                    }

                    else -> skipFully(input, chunkSize)
                }

                if ((chunkSize and 1L) != 0L) skipFully(input, 1L)
            }

            val activeSink = sink ?: return null
            if (!hasData) return null
            val frames48k = activeSink.finishAndGetFrameCount()
            activeSink.close()
            if (frames48k <= 0L) return null
            ownershipTransferred = true
            return PreparedChannels(activeSink.channelFiles, frames48k)
        } finally {
            if (!ownershipTransferred) {
                sink?.deleteFiles()
            }
        }
    }

    private fun createSink(cacheDir: File, fmt: WavFormat): Demuxed48kSink =
        Demuxed48kSink(
            cacheDir = cacheDir,
            sourceSampleRateHz = fmt.sampleRateHz,
            sourceChannels = fmt.channels,
            targetChannels = fmt.channels.coerceIn(1, 2)
        )

    private fun parseFmtChunk(input: InputStream, chunkSize: Long): WavFormat? {
        if (chunkSize < 16L || chunkSize > MAX_WAV_FMT_BYTES) return null
        val fmtLen = chunkSize.toInt()
        val fmtBytes = ByteArray(fmtLen)
        readFully(input, fmtBytes, fmtLen)
        val bb = ByteBuffer.wrap(fmtBytes).order(ByteOrder.LITTLE_ENDIAN)
        val audioFormat = bb.short.toInt() and 0xFFFF
        val channels = bb.short.toInt() and 0xFFFF
        val sampleRateHz = bb.int
        bb.int // byteRate
        bb.short // blockAlign
        val bitsPerSample = bb.short.toInt() and 0xFFFF
        if (audioFormat != 1 || bitsPerSample != 16 || channels <= 0 || sampleRateHz <= 0) {
            return null
        }
        return WavFormat(channels = channels, sampleRateHz = sampleRateHz)
    }

    private fun decodeDataChunk(
        input: InputStream,
        chunkSize: Long,
        channels: Int,
        sink: Demuxed48kSink,
        initialScratch: ShortArray,
        isCancelled: () -> Boolean,
        onCancel: () -> Nothing,
        onDecodeProgress: (Float) -> Unit
    ): Pair<Boolean, ShortArray> {
        val buf = ByteArray(16_384)
        var shortScratch = initialScratch
        var remaining = chunkSize
        var carryByte = -1
        var processedBytes = 0L
        val carryShorts = ShortArray(channels)
        var carryShortCount = 0
        var wroteData = false

        while (remaining > 0L) {
            if (isCancelled()) onCancel()
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break
            remaining -= n.toLong()
            processedBytes += n.toLong()

            val neededCap = carryShortCount + (n + 1) / 2 + 1
            if (shortScratch.size < neededCap) {
                var cap = shortScratch.size.coerceAtLeast(8_192)
                while (cap < neededCap) cap *= 2
                shortScratch = ShortArray(cap)
            }

            var shortCount = 0
            for (c in 0 until carryShortCount) {
                shortScratch[shortCount++] = carryShorts[c]
            }

            val (decodedShorts, nextCarryByte) = decodePcmBytes(buf, n, carryByte, shortScratch, shortCount)
            carryByte = nextCarryByte
            shortCount += decodedShorts

            val usableShorts = (shortCount / channels) * channels
            val leftover = shortCount - usableShorts
            for (c in 0 until leftover) {
                carryShorts[c] = shortScratch[usableShorts + c]
            }
            carryShortCount = leftover

            if (usableShorts > 0) {
                sink.writeInterleaved(shortScratch, usableShorts)
                wroteData = true
            }
            if (chunkSize > 0L) {
                onDecodeProgress((processedBytes.toFloat() / chunkSize.toFloat()).coerceIn(0f, 1f))
            }
        }
        return wroteData to shortScratch
    }

    private fun decodePcmBytes(
        buf: ByteArray,
        byteCount: Int,
        carryByte: Int,
        dest: ShortArray,
        destOffset: Int
    ): Pair<Int, Int> {
        var idx = 0
        var written = 0
        var nextCarry = carryByte
        if (nextCarry >= 0 && byteCount > 0) {
            val hi = buf[0].toInt() and 0xFF
            dest[destOffset + written++] = ((hi shl 8) or nextCarry).toShort()
            nextCarry = -1
            idx = 1
        }
        while (idx + 1 < byteCount) {
            val lo = buf[idx].toInt() and 0xFF
            val hi = buf[idx + 1].toInt() and 0xFF
            dest[destOffset + written++] = ((hi shl 8) or lo).toShort()
            idx += 2
        }
        if (idx < byteCount) {
            nextCarry = buf[idx].toInt() and 0xFF
        }
        return written to nextCarry
    }

    fun readFully(input: InputStream, dest: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val n = input.read(dest, offset, length - offset)
            if (n < 0) throw EOFException("WAV 区块读取提前结束")
            offset += n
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
