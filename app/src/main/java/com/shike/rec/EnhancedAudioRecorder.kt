package com.shike.rec

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 增强型原生音频采集与多格式编码引擎：
 * AudioRecord (PCM16)
 *   -> NativeAudioEngine (WebRTC HPF/NS/AGC + RNNoise)；仅在原生引擎不可用时回退系统硬件 NS/AGC + Kotlin AudioDspProcessor
 *   -> M4A (AAC-LC + MP4) / WAV (WavFileWriter 无损) / OGG (Opus 48kHz + OGG)
 */
class EnhancedAudioRecorder(
    private val audioSource: Int,
    private val sampleRateHz: Int,
    private val channels: Int,
    private val bitrateBps: Int,
    private val outputFd: FileDescriptor?,
    private val outputPath: String?,
    private val format: ArchiveFormat = ArchiveFormat.M4A,
    private val noiseLevel: NoiseReductionLevel = NoiseReductionLevel.STRONG,
    private val recordingScene: RecordingScene = RecordingScene.AUTO,
    private val enableHighPassFilter: Boolean = true,
    private val enableAgc: Boolean = true,
    private val onAmplitude: (Float) -> Unit = {},
    private val onDetectedScene: (DetectedScene) -> Unit = {},
    private val onError: (Throwable) -> Unit = {}
) {
    private val released = AtomicBoolean(false)

    @Volatile
    private var isStopping = false

    @Volatile
    private var workerFailure: Throwable? = null

    private val nonFatalErrorRef = AtomicReference<String?>(null)

    @Volatile
    var isUsingNativeEngine: Boolean = false
        private set

    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var automaticGainControl: AutomaticGainControl? = null
    private var nativeEngine: NativeAudioEngine? = null
    private var encodedWriter: MediaCodecAudioWriter? = null
    private var wavWriter: WavFileWriter? = null
    private var workerThread: Thread? = null

    private val wavWrittenSamples = AtomicLong(0L)

    fun consumeNonFatalError(): String? = nonFatalErrorRef.getAndSet(null)

    @SuppressLint("MissingPermission")
    fun start() {
        check(outputFd != null || outputPath != null) { "缺少有效的记录输出目标" }

        val effectiveFormat = RecordingStorage.resolveEffectiveFormat(format)
        val captureSampleRateHz = if (effectiveFormat == ArchiveFormat.OGG) {
            48_000
        } else {
            sampleRateHz
        }
        val safeChannels = channels.coerceIn(1, 2)
        val channelMask = if (safeChannels >= 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        val minBufferBytes = AudioRecord.getMinBufferSize(
            captureSampleRateHz,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufferBytes <= 0) {
            throw IllegalStateException("设备不支持当前采集参数: rate=$captureSampleRateHz, ch=$safeChannels")
        }

        val frameSamplesPerChannel = when (effectiveFormat) {
            ArchiveFormat.OGG -> OPUS_FRAME_SAMPLES
            ArchiveFormat.WAV -> (captureSampleRateHz / 50).coerceAtLeast(320)
            ArchiveFormat.M4A -> AAC_FRAME_SAMPLES
        }
        val frameSamples = frameSamplesPerChannel * safeChannels
        val frameBytes = frameSamples * 2
        val recordBufferBytes = (minBufferBytes * 2).coerceAtLeast(
            (captureSampleRateHz * safeChannels * 2) / 5
        )

        var localRecord: AudioRecord? = null
        var localNs: NoiseSuppressor? = null
        var localAgc: AutomaticGainControl? = null
        var localNative: NativeAudioEngine? = null
        var localEncodedWriter: MediaCodecAudioWriter? = null
        var localWavWriter: WavFileWriter? = null

        try {
            localNative = runCatching {
                NativeAudioEngine(
                    sampleRateHz = captureSampleRateHz,
                    channels = safeChannels,
                    modeOrdinal = noiseLevel.modeOrdinal,
                    sceneOrdinal = recordingScene.sceneOrdinal,
                    enableHpf = enableHighPassFilter,
                    enableAgc = enableAgc
                )
            }.getOrNull()?.let { engine ->
                if (engine.isNativeAvailable) {
                    engine
                } else {
                    runCatching { engine.close() }
                    null
                }
            }
            val nativeAvailable = localNative != null
            isUsingNativeEngine = nativeAvailable

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(captureSampleRateHz)
                .setChannelMask(channelMask)
                .build()

            localRecord = AudioRecord.Builder()
                .setAudioSource(audioSource)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(recordBufferBytes)
                .build()

            if (localRecord.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("AudioRecord 初始化失败 (source=$audioSource)")
            }

            MicArrayConfigurator.applySceneDirectionHint(localRecord, recordingScene)

            // 仅在 Native 引擎不可用且降噪未关闭时挂接硬件 NS/AGC，避免与原生引擎双重串联降噪
            val useHardwareNs = noiseLevel != NoiseReductionLevel.OFF && !nativeAvailable
            val useHardwareAgc = enableAgc && noiseLevel != NoiseReductionLevel.OFF && !nativeAvailable

            val sessionId = localRecord.audioSessionId
            if (useHardwareNs && runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false)) {
                localNs = runCatching {
                    NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                }.getOrNull()
            }
            if (useHardwareAgc && runCatching { AutomaticGainControl.isAvailable() }.getOrDefault(false)) {
                localAgc = runCatching {
                    AutomaticGainControl.create(sessionId)?.apply { enabled = true }
                }.getOrNull()
            }

            if (effectiveFormat == ArchiveFormat.WAV) {
                localWavWriter = if (outputFd != null) {
                    WavFileWriter(outputFd, captureSampleRateHz, safeChannels)
                } else {
                    WavFileWriter(File(checkNotNull(outputPath)), captureSampleRateHz, safeChannels)
                }
            } else {
                localEncodedWriter = MediaCodecAudioWriter(
                    format = effectiveFormat,
                    sampleRateHz = captureSampleRateHz,
                    channels = safeChannels,
                    bitrateBps = bitrateBps,
                    outputFd = outputFd,
                    outputPath = outputPath,
                    maxInputBytesHint = frameBytes
                )
            }

            localRecord.startRecording()
            if (localRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord 启动失败")
            }

            audioRecord = localRecord
            noiseSuppressor = localNs
            automaticGainControl = localAgc
            nativeEngine = localNative
            encodedWriter = localEncodedWriter
            wavWriter = localWavWriter

            // 仅当原生引擎不可用时懒加载纯 Kotlin AudioDspProcessor，消除实机常态分配浪费
            val initialFallbackDsp = if (localNative == null) {
                createFallbackDsp(captureSampleRateHz, safeChannels)
            } else {
                null
            }

            isStopping = false
            workerThread = Thread(
                {
                    runCaptureLoop(
                        record = localRecord,
                        wavOut = localWavWriter,
                        encodedOut = localEncodedWriter,
                        native = localNative,
                        initialFallbackDsp = initialFallbackDsp,
                        captureSampleRateHz = captureSampleRateHz,
                        safeChannels = safeChannels,
                        frameSamples = frameSamples
                    )
                },
                "ShiKe-AudioEngine"
            ).apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        } catch (t: Throwable) {
            runCatching { localRecord?.stop() }
            runCatching { localRecord?.release() }
            runCatching { localNs?.release() }
            runCatching { localAgc?.release() }
            runCatching { localNative?.close() }
            runCatching { localEncodedWriter?.close() }
            runCatching { localWavWriter?.close() }
            audioRecord = null
            noiseSuppressor = null
            automaticGainControl = null
            nativeEngine = null
            encodedWriter = null
            wavWriter = null
            throw t
        }
    }

    fun stop() {
        isStopping = true
        runCatching { audioRecord?.stop() }

        val thread = workerThread
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(3_500L) }
        }
        workerThread = null

        val isWavMode = wavWriter != null
        val hasAudio = if (isWavMode) {
            wavWrittenSamples.get() > 0L
        } else {
            encodedWriter?.hasMuxedSamples == true
        }
        val failure = workerFailure
        release()

        if (!hasAudio) {
            failure?.let { throw RuntimeException(it.message ?: "音频编码失败", it) }
            throw RuntimeException("记录时长过短或未采集到有效音频")
        }
        if (failure != null) {
            nonFatalErrorRef.set("记录异常中断，已保存已采集内容：${failure.message ?: failure.javaClass.simpleName}")
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        isStopping = true

        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null

        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null

        runCatching { automaticGainControl?.release() }
        automaticGainControl = null

        runCatching { nativeEngine?.close() }
        nativeEngine = null

        runCatching { wavWriter?.close() }
        wavWriter = null

        runCatching { encodedWriter?.close() }
        encodedWriter = null
    }

    private fun createFallbackDsp(captureSampleRateHz: Int, safeChannels: Int): AudioDspProcessor {
        return AudioDspProcessor(
            sampleRateHz = captureSampleRateHz,
            channels = safeChannels,
            highPassEnabled = enableHighPassFilter && noiseLevel != NoiseReductionLevel.OFF,
            noiseGateEnabled = noiseLevel != NoiseReductionLevel.OFF,
            scene = recordingScene,
            softLimitEnabled = noiseLevel != NoiseReductionLevel.OFF
        )
    }

    private fun runCaptureLoop(
        record: AudioRecord,
        wavOut: WavFileWriter?,
        encodedOut: MediaCodecAudioWriter?,
        native: NativeAudioEngine?,
        initialFallbackDsp: AudioDspProcessor?,
        captureSampleRateHz: Int,
        safeChannels: Int,
        frameSamples: Int
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val pcmShorts = ShortArray(frameSamples)
        var fallbackDsp = initialFallbackDsp
        var lastReportedScene: DetectedScene? = if (noiseLevel != NoiseReductionLevel.OFF) {
            recordingScene.initialDetectedScene().also { initial ->
                if (initial != DetectedScene.ANALYZING) {
                    onDetectedScene(initial)
                }
            }
        } else {
            null
        }
        var chunkCounter = 0

        try {
            while (!isStopping) {
                val readCount = record.read(pcmShorts, 0, pcmShorts.size, AudioRecord.READ_BLOCKING)
                if (readCount < 0) {
                    if (!isStopping) {
                        throw IllegalStateException("AudioRecord 读取异常: code=$readCount")
                    }
                    break
                }
                val usableSamples = (readCount / safeChannels) * safeChannels
                if (usableSamples == 0) continue

                val amplitude = if (native != null && native.isNativeAvailable) {
                    val nativeAmp = native.processInterleavedPcm16(pcmShorts, usableSamples)
                    if (nativeAmp >= 0f) {
                        nativeAmp
                    } else {
                        val dsp = fallbackDsp ?: createFallbackDsp(captureSampleRateHz, safeChannels).also {
                            fallbackDsp = it
                        }
                        dsp.process(pcmShorts, usableSamples)
                    }
                } else {
                    val dsp = fallbackDsp ?: createFallbackDsp(captureSampleRateHz, safeChannels).also {
                        fallbackDsp = it
                    }
                    dsp.process(pcmShorts, usableSamples)
                }
                onAmplitude(amplitude)

                if (noiseLevel != NoiseReductionLevel.OFF) {
                    chunkCounter++
                    if (chunkCounter >= SCENE_POLL_CHUNK_INTERVAL) {
                        chunkCounter = 0
                        val detected = if (native != null && native.isNativeAvailable) {
                            DetectedScene.fromCode(native.getDetectedSceneCode())
                        } else {
                            fallbackDsp?.detectedScene ?: recordingScene.initialDetectedScene()
                        }
                        if (detected != lastReportedScene) {
                            lastReportedScene = detected
                            onDetectedScene(detected)
                        }
                    }
                }

                if (wavOut != null) {
                    wavOut.writePcm16(pcmShorts, usableSamples)
                    wavWrittenSamples.addAndGet(usableSamples.toLong())
                } else if (encodedOut != null) {
                    encodedOut.writePcm16(
                        pcmShorts = pcmShorts,
                        offset = 0,
                        sampleCount = usableSamples,
                        shouldAbort = { isStopping }
                    )
                }
            }

            encodedOut?.finish()
        } catch (t: Throwable) {
            workerFailure = t
            if (!isStopping) {
                onError(t)
            }
        } finally {
            onAmplitude(0f)
        }
    }

    companion object {
        private const val AAC_FRAME_SAMPLES = 1024
        private const val OPUS_FRAME_SAMPLES = 960
        private const val SCENE_POLL_CHUNK_INTERVAL = 20
    }
}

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
                    val maxAlignedShorts = (inputBuffer.remaining() / frameBytes) * channels
                    val shortsToCopy = (minOf(remainingShorts, maxAlignedShorts) / channels) * channels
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
    }
}
