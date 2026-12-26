package com.shike.rec

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineAudioPipelineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun readPcm16Le(file: File): ShortArray {
        val bytes = file.readBytes()
        assertEquals("PCM16 byte length must be even", 0, bytes.size % 2)
        val shorts = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        return shorts
    }

    private fun computeRms(samples: ShortArray, fromIndex: Int = 0): Double {
        var sumSq = 0.0
        var count = 0
        for (i in fromIndex until samples.size) {
            val v = samples[i].toDouble() / 32768.0
            sumSq += v * v
            count++
        }
        return if (count == 0) 0.0 else sqrt(sumSq / count)
    }

    private fun buildStereoWavWithOddJunkChunk(
        sampleRateHz: Int,
        frameCount: Int,
        leftSample: (Int) -> Short,
        rightSample: (Int) -> Short
    ): ByteArray {
        val junkPayload = byteArrayOf('A'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte()) // odd size = 3
        val dataBytes = frameCount * 2 * 2
        val totalRiffPayload = 4 + (8 + junkPayload.size + 1) + (8 + 16) + (8 + dataBytes)
        val out = ByteArrayOutputStream(8 + totalRiffPayload)

        fun writeAscii(text: String) = out.write(text.toByteArray(Charsets.US_ASCII))
        fun writeU32Le(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun writeU16Le(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }

        writeAscii("RIFF")
        writeU32Le(totalRiffPayload)
        writeAscii("WAVE")

        // Odd-sized JUNK chunk with 1-byte RIFF padding
        writeAscii("JUNK")
        writeU32Le(junkPayload.size)
        out.write(junkPayload)
        out.write(0)

        // Standard PCM16 stereo fmt chunk
        writeAscii("fmt ")
        writeU32Le(16)
        writeU16Le(1) // PCM
        writeU16Le(2) // Stereo
        writeU32Le(sampleRateHz)
        writeU32Le(sampleRateHz * 2 * 2)
        writeU16Le(4)
        writeU16Le(16)

        // Interleaved stereo data chunk
        writeAscii("data")
        writeU32Le(dataBytes)
        for (f in 0 until frameCount) {
            val l = leftSample(f).toInt()
            val r = rightSample(f).toInt()
            writeU16Le(l)
            writeU16Le(r)
        }
        return out.toByteArray()
    }

    private class MaxChunkInputStream(
        delegate: InputStream,
        private val maxChunkBytes: Int
    ) : FilterInputStream(delegate) {
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            return super.read(b, off, minOf(len, maxChunkBytes))
        }
    }

    @Test
    fun streamingResampler_48kPassthrough_isBitExact() {
        val outFile = File(tempFolder.root, "passthrough_48k.pcm")
        val chunk1 = DoubleArray(128) { i -> ((i * 211) % 30_000 - 15_000).toDouble() }
        val chunk2 = DoubleArray(257) { i -> ((i * 173) % 40_000 - 20_000).toDouble() }
        val expected = ShortArray(chunk1.size + chunk2.size) { idx ->
            if (idx < chunk1.size) chunk1[idx].toInt().toShort()
            else chunk2[idx - chunk1.size].toInt().toShort()
        }

        val resampler = StreamingChannelResampler(48_000, 48_000, outFile)
        resampler.use {
            it.writeSamples(chunk1, chunk1.size)
            it.writeSamples(chunk2, chunk2.size)
            it.finish()
        }

        assertEquals(expected.size.toLong(), resampler.writtenFrames48k)
        assertArrayEquals(expected, readPcm16Le(outFile))
    }

    @Test
    fun streamingResampler_16kTo48kUpsample_maintainsSeamlessContinuityAcrossChunks() {
        val sourceRate = 16_000
        val targetRate = 48_000
        val totalInput = 1_599
        val input = DoubleArray(totalInput) { i ->
            sin(2.0 * PI * 1000.0 * i / sourceRate) * 16_000.0
        }

        val singleShotFile = File(tempFolder.root, "upsample_single.pcm")
        val singleShot = StreamingChannelResampler(sourceRate, targetRate, singleShotFile)
        singleShot.use {
            it.writeSamples(input, input.size)
            it.finish()
        }

        val chunkedFile = File(tempFolder.root, "upsample_chunked.pcm")
        val chunked = StreamingChannelResampler(sourceRate, targetRate, chunkedFile)
        val chunkSizes = intArrayOf(137, 509, 953)
        chunked.use {
            var offset = 0
            for (size in chunkSizes) {
                val slice = input.copyOfRange(offset, offset + size)
                it.writeSamples(slice, slice.size)
                offset += size
            }
            it.finish()
        }

        val singlePcm = readPcm16Le(singleShotFile)
        val chunkedPcm = readPcm16Le(chunkedFile)
        assertEquals(singleShot.writtenFrames48k, chunked.writtenFrames48k)
        assertTrue(
            "Expected ~3x upsampled frames, actual=${chunked.writtenFrames48k}",
            chunked.writtenFrames48k in (totalInput * 3L - 3L)..(totalInput * 3L + 3L)
        )
        assertArrayEquals(singlePcm, chunkedPcm)

        val rms = computeRms(chunkedPcm)
        assertTrue("1kHz upsampled RMS should remain strong, actual=$rms", rms > 0.30)

        var maxStep = 0
        for (i in 1 until chunkedPcm.size) {
            val step = abs(chunkedPcm[i].toInt() - chunkedPcm[i - 1].toInt())
            if (step > maxStep) maxStep = step
        }
        assertTrue("Upsampled 1kHz sine should have no boundary click, maxStep=$maxStep", maxStep < 2_500)
    }

    @Test
    fun streamingResampler_96kTo48kDownsample_attenuatesUltrasonicAliasingAndPreserves1kHz() {
        val sourceRate = 96_000
        val targetRate = 48_000
        val inputCount = 4_800

        val ultrasonic = DoubleArray(inputCount) { i ->
            sin(2.0 * PI * 32_000.0 * i / sourceRate) * 16_000.0
        }
        val ultrasonicBackup = ultrasonic.copyOf()
        val speech = DoubleArray(inputCount) { i ->
            sin(2.0 * PI * 1_000.0 * i / sourceRate) * 16_000.0
        }

        val ultraOut = File(tempFolder.root, "down_ultra.pcm")
        StreamingChannelResampler(sourceRate, targetRate, ultraOut).use {
            it.writeSamples(ultrasonic, ultrasonic.size)
            it.finish()
        }

        // Verify caller's input array was not mutated by anti-alias filtering
        assertArrayEquals(ultrasonicBackup, ultrasonic, 0.0)

        val speechOut = File(tempFolder.root, "down_speech.pcm")
        StreamingChannelResampler(sourceRate, targetRate, speechOut).use {
            it.writeSamples(speech, speech.size)
            it.finish()
        }

        val ultraPcm = readPcm16Le(ultraOut)
        val speechPcm = readPcm16Le(speechOut)
        val ultraRms = computeRms(ultraPcm, fromIndex = 200)
        val speechRms = computeRms(speechPcm, fromIndex = 200)

        assertTrue("1kHz speech should be preserved after 96k->48k downsample, rms=$speechRms", speechRms > 0.30)
        assertTrue(
            "32kHz ultrasonic signal should be attenuated relative to 1kHz, ultra=$ultraRms speech=$speechRms",
            ultraRms < speechRms * 0.55
        )
    }

    @Test
    fun wavStreamDecoder_parsesStandardAndExtraOddSizedChunks_andOddReadBoundaries() {
        val frameCount = 480
        val wavBytes = buildStereoWavWithOddJunkChunk(
            sampleRateHz = 48_000,
            frameCount = frameCount,
            leftSample = { f -> (f * 31 - 8_000).toShort() },
            rightSample = { f -> (12_000 - f * 23).toShort() }
        )
        val smallChunkStream = MaxChunkInputStream(ByteArrayInputStream(wavBytes), maxChunkBytes = 7)

        val prepared = OfflineAudioDecoder.decodeWavInputStreamTo48kFiles(
            rawInput = smallChunkStream,
            cacheDir = tempFolder.root
        )
        assertNotNull("WAV stream should decode successfully", prepared)
        val result = prepared!!
        try {
            assertEquals(2, result.channelFiles.size)
            assertEquals(frameCount.toLong(), result.frames48k)

            val leftPcm = readPcm16Le(result.channelFiles[0])
            val rightPcm = readPcm16Le(result.channelFiles[1])
            assertEquals(frameCount, leftPcm.size)
            assertEquals(frameCount, rightPcm.size)

            for (f in 0 until frameCount) {
                assertEquals("Left mismatch at frame $f", (f * 31 - 8_000).toShort(), leftPcm[f])
                assertEquals("Right mismatch at frame $f", (12_000 - f * 23).toShort(), rightPcm[f])
            }
        } finally {
            result.channelFiles.forEach { it.delete() }
        }
    }

    @Test
    fun wavStreamDecoder_malformedTrailingFmtAfterData_returnsNullAndDeletesTempFiles() {
        val validWav = buildStereoWavWithOddJunkChunk(
            sampleRateHz = 48_000,
            frameCount = 128,
            leftSample = { it.toShort() },
            rightSample = { (-it).toShort() }
        )
        // Append a malformed trailing "fmt " chunk with chunkSize = 8 (< 16)
        val malformedOut = ByteArrayOutputStream(validWav.size + 16)
        malformedOut.write(validWav)
        malformedOut.write("fmt ".toByteArray(Charsets.US_ASCII))
        malformedOut.write(byteArrayOf(8, 0, 0, 0))
        malformedOut.write(ByteArray(8))

        val decoded = OfflineAudioDecoder.decodeWavInputStreamTo48kFiles(
            rawInput = ByteArrayInputStream(malformedOut.toByteArray()),
            cacheDir = tempFolder.root
        )
        assertNull("Malformed trailing fmt chunk must fail decoding", decoded)

        val leftoverPcm = tempFolder.root.listFiles { _, name -> name.endsWith(".pcm") }.orEmpty()
        assertTrue(
            "All temporary .pcm files must be deleted on late failure, found=${leftoverPcm.map { it.name }}",
            leftoverPcm.isEmpty()
        )
    }

    @Test
    fun decoderFrameBuffer_guardsMidStreamFormatChangeAndCarriesOddBytes() {
        val fb = DecoderFrameBuffer()
        fb.onOutputFormatChanged(newSampleRateHz = 44_100, newChannels = 1, sinkCreated = false)
        assertEquals(44_100, fb.sampleRateHz)
        assertEquals(1, fb.channels)
        assertEquals(1, fb.residualCapacity)

        // Before sinkCreated, channel/sample-rate update resizes cleanly
        fb.onOutputFormatChanged(newSampleRateHz = 48_000, newChannels = 2, sinkCreated = false)
        assertEquals(48_000, fb.sampleRateHz)
        assertEquals(2, fb.channels)
        assertEquals(2, fb.residualCapacity)

        // Once sinkCreated == true, identical format is allowed; mid-stream mutation throws
        fb.onOutputFormatChanged(newSampleRateHz = 48_000, newChannels = 2, sinkCreated = true)
        assertThrows(IllegalStateException::class.java) {
            fb.onOutputFormatChanged(newSampleRateHz = 48_000, newChannels = 1, sinkCreated = true)
        }
        assertThrows(IllegalStateException::class.java) {
            fb.onOutputFormatChanged(newSampleRateHz = 44_100, newChannels = 2, sinkCreated = true)
        }

        // Test odd-byte carry + odd-short stereo frame alignment:
        // Frame 0 = (0x1234, -0x0100 = 0xFF00), Frame 1 = (0x0055, 0x0607)
        val chunk1 = byteArrayOf(0x34, 0x12, 0x00) // 1.5 shorts (incomplete right sample)
        val chunk2 = byteArrayOf(0xFF.toByte(), 0x55, 0x00, 0x07) // completes frame 0 + 1.5 shorts of frame 1
        val chunk3 = byteArrayOf(0x06) // completes frame 1

        assertEquals(0, fb.appendLeBytes(chunk1))
        assertEquals(2, fb.appendLeBytes(chunk2))
        assertEquals(0x1234.toShort(), fb.bufferArray()[0])
        assertEquals(0xFF00.toShort(), fb.bufferArray()[1])

        assertEquals(2, fb.appendLeBytes(chunk3))
        assertEquals(0x0055.toShort(), fb.bufferArray()[0])
        assertEquals(0x0607.toShort(), fb.bufferArray()[1])
    }

    @Test
    fun resamplerAndLowPass_rejectNonPositiveRatesAndClampNonFiniteSamples() {
        val dummyFile = File(tempFolder.root, "invalid_rate.pcm")
        assertThrows(IllegalArgumentException::class.java) {
            StreamingChannelResampler(0, 48_000, dummyFile)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StreamingChannelResampler(48_000, -1, dummyFile)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BiquadLowPass(0, 1000.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BiquadLowPass(48_000, 0.0)
        }

        val nonFiniteSamples = doubleArrayOf(
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
            1234.4
        )
        val passthroughOut = File(tempFolder.root, "nonfinite_48k.pcm")
        StreamingChannelResampler(48_000, 48_000, passthroughOut).use {
            it.writeSamples(nonFiniteSamples, nonFiniteSamples.size)
            it.finish()
        }
        assertArrayEquals(
            shortArrayOf(0, Short.MAX_VALUE, Short.MIN_VALUE, 1234),
            readPcm16Le(passthroughOut)
        )

        val upsampleOut = File(tempFolder.root, "nonfinite_16k.pcm")
        StreamingChannelResampler(16_000, 48_000, upsampleOut).use {
            it.writeSamples(nonFiniteSamples, nonFiniteSamples.size)
            it.finish()
        }
        assertTrue(readPcm16Le(upsampleOut).isNotEmpty())
    }

    @Test
    fun mediaCodecAudioWriter_computeFeedStepShorts_guardsZeroCapacitySpin() {
        assertThrows(IllegalStateException::class.java) {
            MediaCodecAudioWriter.computeFeedStepShorts(
                remainingShorts = 16,
                inputCapacityBytes = 3,
                channels = 2 // frameBytes = 4
            )
        }
        assertThrows(IllegalStateException::class.java) {
            MediaCodecAudioWriter.computeFeedStepShorts(
                remainingShorts = 4,
                inputCapacityBytes = 1,
                channels = 1 // frameBytes = 2
            )
        }

        assertEquals(
            0,
            MediaCodecAudioWriter.computeFeedStepShorts(
                remainingShorts = 0,
                inputCapacityBytes = 0,
                channels = 2
            )
        )
        assertEquals(
            4,
            MediaCodecAudioWriter.computeFeedStepShorts(
                remainingShorts = 10,
                inputCapacityBytes = 10,
                channels = 2 // max 2 frames = 4 shorts
            )
        )
    }
}
