package com.shike.rec

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WavFileWriterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun headerIsValid44ByteRiffWavePcm16() {
        val wavFile = File(tempFolder.root, "test_stereo.wav")
        val sampleRate = 48_000
        val channels = 2
        val totalSamples = 4800 * channels // 100ms stereo = 9600 shorts = 19200 bytes
        val samples = ShortArray(totalSamples) { idx -> ((idx * 37) % 10_000 - 5_000).toShort() }

        WavFileWriter(wavFile, sampleRateHz = sampleRate, channels = channels).use { writer ->
            writer.writePcm16(samples)
        }

        val expectedDataBytes = totalSamples * 2
        val raw = wavFile.readBytes()
        assertEquals(44 + expectedDataBytes, raw.size)

        val header = ByteBuffer.wrap(raw, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(raw, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + expectedDataBytes, header.getInt(4))
        assertEquals("WAVE", String(raw, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(raw, 12, 4, Charsets.US_ASCII))
        assertEquals(16, header.getInt(16))
        assertEquals(1.toShort(), header.getShort(20)) // PCM
        assertEquals(channels.toShort(), header.getShort(22))
        assertEquals(sampleRate, header.getInt(24))
        assertEquals(sampleRate * channels * 2, header.getInt(28))
        assertEquals((channels * 2).toShort(), header.getShort(32))
        assertEquals(16.toShort(), header.getShort(34))
        assertEquals("data", String(raw, 36, 4, Charsets.US_ASCII))
        assertEquals(expectedDataBytes, header.getInt(40))

        val payload = ByteBuffer.wrap(raw, 44, expectedDataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in samples.indices) {
            assertEquals("PCM sample mismatch at $i", samples[i], payload.short)
        }
    }

    @Test
    fun periodicHeaderUpdate_updatesFileSizesOnDiskBeforeClose() {
        val wavFile = File(tempFolder.root, "periodic.wav")
        val chunkSamples = 4800 // 9600 bytes per chunk
        val chunk = ShortArray(chunkSamples) { it.toShort() }

        val writer = WavFileWriter(
            file = wavFile,
            sampleRateHz = 48_000,
            channels = 1,
            headerUpdateIntervalMs = 0L,
            headerUpdateIntervalBytes = 9_600L
        )
        try {
            writer.writePcm16(chunk)
            val firstBytes = wavFile.readBytes()
            val expectedFirstData = chunkSamples * 2
            val firstHeader = ByteBuffer.wrap(firstBytes, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(36 + expectedFirstData, firstHeader.getInt(4))
            assertEquals(expectedFirstData, firstHeader.getInt(40))

            writer.writePcm16(chunk)
            writer.writePcm16(chunk)

            // 尚未 close()，直接读取磁盘头校验大小是否已实时刷新
            val midBytes = wavFile.readBytes()
            val expectedMidData = chunkSamples * 3 * 2
            assertEquals(44 + expectedMidData, midBytes.size)
            val midHeader = ByteBuffer.wrap(midBytes, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(36 + expectedMidData, midHeader.getInt(4))
            assertEquals(expectedMidData, midHeader.getInt(40))

            // 再写入一小段（未达单次字节阈值）并关闭
            writer.writePcm16(ShortArray(100) { 42 })
        } finally {
            writer.close()
        }

        val finalBytes = wavFile.readBytes()
        val expectedFinalData = chunkSamples * 3 * 2 + 200
        assertEquals(44 + expectedFinalData, finalBytes.size)
        val finalHeader = ByteBuffer.wrap(finalBytes, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + expectedFinalData, finalHeader.getInt(4))
        assertEquals(expectedFinalData, finalHeader.getInt(40))
    }

    @Test
    fun fileDescriptorConstructor_andOffsetSliceWrite_writesExactSamples() {
        val wavFile = File(tempFolder.root, "fd_offset.wav")
        val source = ShortArray(1_000) { idx -> (idx * 13 - 3_000).toShort() }
        val sliceOffset = 200
        val sliceCount = 500

        FileOutputStream(wavFile).use { fos ->
            WavFileWriter(fd = fos.fd, sampleRateHz = 48_000, channels = 2).use { writer ->
                writer.writePcm16(samples = source, sampleCount = sliceCount, offset = sliceOffset)
            }
        }

        val expectedDataBytes = sliceCount * 2
        val raw = wavFile.readBytes()
        assertEquals(44 + expectedDataBytes, raw.size)

        val header = ByteBuffer.wrap(raw, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(raw, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + expectedDataBytes, header.getInt(4))
        assertEquals(2.toShort(), header.getShort(22))
        assertEquals(48_000, header.getInt(24))
        assertEquals(expectedDataBytes, header.getInt(40))

        val payload = ByteBuffer.wrap(raw, 44, expectedDataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sliceCount) {
            assertEquals("Slice PCM mismatch at $i", source[sliceOffset + i], payload.short)
        }
    }

    @Test
    fun largeChunkWrite_slicesCleanlyWithoutOverflow() {
        val wavFile = File(tempFolder.root, "large_chunk.wav")
        val totalSamples = 70_000 // > MAX_CHUNK_SHORTS (65_536)
        val samples = ShortArray(totalSamples) { idx -> ((idx * 17) % 20_000 - 10_000).toShort() }

        WavFileWriter(wavFile, sampleRateHz = 48_000, channels = 1).use { writer ->
            writer.writePcm16(samples)
        }

        val expectedDataBytes = totalSamples * 2
        val raw = wavFile.readBytes()
        assertEquals(44 + expectedDataBytes, raw.size)
        val header = ByteBuffer.wrap(raw, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + expectedDataBytes, header.getInt(4))
        assertEquals(expectedDataBytes, header.getInt(40))

        val payload = ByteBuffer.wrap(raw, 44, expectedDataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in samples.indices) {
            assertEquals("Large chunk PCM mismatch at $i", samples[i], payload.short)
        }
    }
}
