package com.shike.rec

import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 标准 44 字节 RIFF/WAVE (PCM16 Little-Endian) 写入器：
 * - 初始化即写入占位 44 字节头；
 * - 录制过程中按时间/字节阈值定期回写文件头大小，异常中断仍可正常播放；
 * - close() 时最终刷新数据长度并安全关闭通道。
 */
class WavFileWriter private constructor(
    private val channel: FileChannel,
    private val closeableOwner: Closeable,
    private val sampleRateHz: Int,
    private val channels: Int,
    private val headerUpdateIntervalMs: Long,
    private val headerUpdateIntervalBytes: Long
) : Closeable {

    private val ioLock = Any()
    private val closed = AtomicBoolean(false)
    private var byteScratch = ByteArray(0)
    private var totalAudioBytes: Long = 0L
    private var bytesSinceLastHeaderUpdate: Long = 0L
    private var lastHeaderUpdateTimeNs: Long = System.nanoTime()

    init {
        try {
            require(sampleRateHz > 0) { "sampleRateHz must be positive: $sampleRateHz" }
            require(channels in 1..8) { "channels must be in 1..8: $channels" }
            val initialHeader = ByteBuffer.wrap(buildHeader(sampleRateHz, channels, 0L))
            writeFully(initialHeader)
        } catch (t: Throwable) {
            closed.set(true)
            runCatching { closeableOwner.close() }
            throw t
        }
    }

    constructor(
        file: File,
        sampleRateHz: Int,
        channels: Int,
        headerUpdateIntervalMs: Long = DEFAULT_HEADER_UPDATE_INTERVAL_MS,
        headerUpdateIntervalBytes: Long = (sampleRateHz.toLong() * channels * BYTES_PER_SAMPLE).coerceAtLeast(1L)
    ) : this(
        raf = openTruncatedRaf(file),
        sampleRateHz = sampleRateHz,
        channels = channels,
        headerUpdateIntervalMs = headerUpdateIntervalMs,
        headerUpdateIntervalBytes = headerUpdateIntervalBytes
    )

    private constructor(
        raf: RandomAccessFile,
        sampleRateHz: Int,
        channels: Int,
        headerUpdateIntervalMs: Long,
        headerUpdateIntervalBytes: Long
    ) : this(
        channel = raf.channel,
        closeableOwner = raf,
        sampleRateHz = sampleRateHz,
        channels = channels,
        headerUpdateIntervalMs = headerUpdateIntervalMs,
        headerUpdateIntervalBytes = headerUpdateIntervalBytes
    )

    constructor(
        fd: FileDescriptor,
        sampleRateHz: Int,
        channels: Int,
        headerUpdateIntervalMs: Long = DEFAULT_HEADER_UPDATE_INTERVAL_MS,
        headerUpdateIntervalBytes: Long = (sampleRateHz.toLong() * channels * BYTES_PER_SAMPLE).coerceAtLeast(1L)
    ) : this(
        fos = FileOutputStream(fd),
        sampleRateHz = sampleRateHz,
        channels = channels,
        headerUpdateIntervalMs = headerUpdateIntervalMs,
        headerUpdateIntervalBytes = headerUpdateIntervalBytes
    )

    private constructor(
        fos: FileOutputStream,
        sampleRateHz: Int,
        channels: Int,
        headerUpdateIntervalMs: Long,
        headerUpdateIntervalBytes: Long
    ) : this(
        channel = fos.channel,
        closeableOwner = fos,
        sampleRateHz = sampleRateHz,
        channels = channels,
        headerUpdateIntervalMs = headerUpdateIntervalMs,
        headerUpdateIntervalBytes = headerUpdateIntervalBytes
    )

    fun writePcm16(
        samples: ShortArray,
        sampleCount: Int = samples.size,
        offset: Int = 0
    ) {
        synchronized(ioLock) {
            check(!closed.get()) { "WavFileWriter already closed" }
            val safeOffset = offset.coerceIn(0, samples.size)
            val totalCount = sampleCount.coerceIn(0, samples.size - safeOffset)
            if (totalCount == 0) return

            var pos = safeOffset
            var remaining = totalCount
            while (remaining > 0) {
                val chunkSamples = minOf(remaining, MAX_CHUNK_SHORTS)
                val byteCount = chunkSamples * BYTES_PER_SAMPLE
                if (byteScratch.size < byteCount) {
                    byteScratch = ByteArray(byteCount)
                }
                for (i in 0 until chunkSamples) {
                    val s = samples[pos + i].toInt()
                    byteScratch[i * 2] = (s and 0xFF).toByte()
                    byteScratch[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
                }
                writePcm16Bytes(byteScratch, byteCount)
                pos += chunkSamples
                remaining -= chunkSamples
            }
        }
    }

    private fun writePcm16Bytes(bytes: ByteArray, length: Int) {
        if (length <= 0) return
        val buf = ByteBuffer.wrap(bytes, 0, length)
        writeFully(buf)
        totalAudioBytes += length.toLong()
        bytesSinceLastHeaderUpdate += length.toLong()

        val nowNs = System.nanoTime()
        val intervalNs = headerUpdateIntervalMs * 1_000_000L
        val timeDue = headerUpdateIntervalMs > 0L && (nowNs - lastHeaderUpdateTimeNs) >= intervalNs
        val bytesDue = headerUpdateIntervalBytes > 0L && bytesSinceLastHeaderUpdate >= headerUpdateIntervalBytes
        if (timeDue || bytesDue) {
            updateHeader()
            lastHeaderUpdateTimeNs = nowNs
            bytesSinceLastHeaderUpdate = 0L
        }
    }

    private fun updateHeader() {
        val header = ByteBuffer.wrap(buildHeader(sampleRateHz, channels, totalAudioBytes))
        runCatching {
            var pos = 0L
            while (header.hasRemaining()) {
                val written = channel.write(header, pos)
                if (written <= 0) break
                pos += written.toLong()
            }
        }
    }

    override fun close() {
        synchronized(ioLock) {
            if (!closed.compareAndSet(false, true)) return
            try {
                updateHeader()
                runCatching { channel.force(false) }
            } finally {
                runCatching { closeableOwner.close() }
            }
        }
    }

    private fun writeFully(buffer: ByteBuffer) {
        while (buffer.hasRemaining()) {
            channel.write(buffer)
        }
    }

    companion object {
        private const val HEADER_SIZE = 44
        private const val BYTES_PER_SAMPLE = 2
        private const val BITS_PER_SAMPLE = 16
        private const val DEFAULT_HEADER_UPDATE_INTERVAL_MS = 1_000L
        private const val MAX_CHUNK_SHORTS = 65_536
        private const val MAX_UINT32 = 0xFFFF_FFFFL

        private fun openTruncatedRaf(file: File): RandomAccessFile {
            val raf = RandomAccessFile(file, "rw")
            try {
                raf.setLength(0L)
                return raf
            } catch (t: Throwable) {
                runCatching { raf.close() }
                throw t
            }
        }

        private fun buildHeader(sampleRateHz: Int, channels: Int, dataByteCount: Long): ByteArray {
            val safeDataBytes = dataByteCount.coerceIn(0L, MAX_UINT32 - 36L)
            val riffChunkSize = safeDataBytes + 36L
            val blockAlign = channels * BYTES_PER_SAMPLE
            val byteRate = sampleRateHz.toLong() * blockAlign

            val buffer = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            // RIFF header
            buffer.put('R'.code.toByte())
            buffer.put('I'.code.toByte())
            buffer.put('F'.code.toByte())
            buffer.put('F'.code.toByte())
            buffer.putInt(riffChunkSize.toInt())
            buffer.put('W'.code.toByte())
            buffer.put('A'.code.toByte())
            buffer.put('V'.code.toByte())
            buffer.put('E'.code.toByte())
            // fmt subchunk
            buffer.put('f'.code.toByte())
            buffer.put('m'.code.toByte())
            buffer.put('t'.code.toByte())
            buffer.put(' '.code.toByte())
            buffer.putInt(16) // PCM subchunk size
            buffer.putShort(1.toShort()) // AudioFormat = 1 (PCM)
            buffer.putShort(channels.toShort())
            buffer.putInt(sampleRateHz)
            buffer.putInt(byteRate.toInt())
            buffer.putShort(blockAlign.toShort())
            buffer.putShort(BITS_PER_SAMPLE.toShort())
            // data subchunk
            buffer.put('d'.code.toByte())
            buffer.put('a'.code.toByte())
            buffer.put('t'.code.toByte())
            buffer.put('a'.code.toByte())
            buffer.putInt(safeDataBytes.toInt())
            return buffer.array()
        }
    }
}
