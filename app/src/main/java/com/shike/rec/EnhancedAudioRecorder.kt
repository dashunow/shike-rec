package com.shike.rec

import android.annotation.SuppressLint
import android.media.AudioRecord
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import java.io.FileDescriptor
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

        val config = AudioCaptureSetupHelper.resolveCaptureConfig(format, sampleRateHz, channels)
        val handles = AudioCaptureSetupHelper.openSession(
            config = config,
            audioSource = audioSource,
            bitrateBps = bitrateBps,
            outputFd = outputFd,
            outputPath = outputPath,
            noiseLevel = noiseLevel,
            recordingScene = recordingScene,
            enableHighPassFilter = enableHighPassFilter,
            enableAgc = enableAgc
        )

        isUsingNativeEngine = handles.nativeEngine != null
        audioRecord = handles.audioRecord
        noiseSuppressor = handles.noiseSuppressor
        automaticGainControl = handles.automaticGainControl
        nativeEngine = handles.nativeEngine
        encodedWriter = handles.encodedWriter
        wavWriter = handles.wavWriter

        // 仅当原生引擎不可用时懒加载纯 Kotlin AudioDspProcessor，消除实机常态分配浪费
        val initialFallbackDsp = if (handles.nativeEngine == null) {
            createFallbackDsp(config.captureSampleRateHz, config.safeChannels)
        } else {
            null
        }

        isStopping = false
        workerThread = Thread(
            {
                runCaptureLoop(
                    handles = handles,
                    initialFallbackDsp = initialFallbackDsp,
                    captureSampleRateHz = config.captureSampleRateHz,
                    safeChannels = config.safeChannels,
                    frameSamples = config.frameSamples
                )
            },
            "ShiKe-AudioEngine"
        ).apply {
            priority = Thread.MAX_PRIORITY
            start()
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
        handles: CaptureSessionHandles,
        initialFallbackDsp: AudioDspProcessor?,
        captureSampleRateHz: Int,
        safeChannels: Int,
        frameSamples: Int
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val pcmShorts = ShortArray(frameSamples)
        var fallbackDsp = initialFallbackDsp
        var lastReportedScene = emitInitialSceneIfNeeded()
        var chunkCounter = 0

        try {
            while (!isStopping) {
                val readCount = handles.audioRecord.read(pcmShorts, 0, pcmShorts.size, AudioRecord.READ_BLOCKING)
                if (readCount < 0) {
                    if (!isStopping) throw IllegalStateException("AudioRecord 读取异常: code=$readCount")
                    break
                }
                val usableSamples = (readCount / safeChannels) * safeChannels
                if (usableSamples == 0) continue

                val (amplitude, usedFallback) = processChunkDsp(
                    pcmShorts = pcmShorts,
                    usableSamples = usableSamples,
                    native = handles.nativeEngine,
                    currentFallback = fallbackDsp,
                    captureSampleRateHz = captureSampleRateHz,
                    safeChannels = safeChannels
                )
                fallbackDsp = usedFallback
                onAmplitude(amplitude)

                if (noiseLevel != NoiseReductionLevel.OFF && ++chunkCounter >= SCENE_POLL_CHUNK_INTERVAL) {
                    chunkCounter = 0
                    lastReportedScene = pollAndEmitScene(handles.nativeEngine, fallbackDsp, lastReportedScene)
                }

                writeProcessedChunk(handles.wavWriter, handles.encodedWriter, pcmShorts, usableSamples)
            }

            handles.encodedWriter?.finish()
        } catch (t: Throwable) {
            workerFailure = t
            if (!isStopping) onError(t)
        } finally {
            onAmplitude(0f)
        }
    }

    private fun emitInitialSceneIfNeeded(): DetectedScene? {
        if (noiseLevel == NoiseReductionLevel.OFF) return null
        return recordingScene.initialDetectedScene().also { initial ->
            if (initial != DetectedScene.ANALYZING) {
                onDetectedScene(initial)
            }
        }
    }

    private fun processChunkDsp(
        pcmShorts: ShortArray,
        usableSamples: Int,
        native: NativeAudioEngine?,
        currentFallback: AudioDspProcessor?,
        captureSampleRateHz: Int,
        safeChannels: Int
    ): Pair<Float, AudioDspProcessor?> {
        if (native != null && native.isNativeAvailable) {
            val nativeAmp = native.processInterleavedPcm16(pcmShorts, usableSamples)
            if (nativeAmp >= 0f) {
                return nativeAmp to currentFallback
            }
        }
        val dsp = currentFallback ?: createFallbackDsp(captureSampleRateHz, safeChannels)
        return dsp.process(pcmShorts, usableSamples) to dsp
    }

    private fun pollAndEmitScene(
        native: NativeAudioEngine?,
        fallbackDsp: AudioDspProcessor?,
        lastReported: DetectedScene?
    ): DetectedScene? {
        val detected = if (native != null && native.isNativeAvailable) {
            DetectedScene.fromCode(native.getDetectedSceneCode())
        } else {
            fallbackDsp?.detectedScene ?: recordingScene.initialDetectedScene()
        }
        if (detected != lastReported) {
            onDetectedScene(detected)
            return detected
        }
        return lastReported
    }

    private fun writeProcessedChunk(
        wavOut: WavFileWriter?,
        encodedOut: MediaCodecAudioWriter?,
        pcmShorts: ShortArray,
        usableSamples: Int
    ) {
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

    companion object {
        private const val SCENE_POLL_CHUNK_INTERVAL = 20
    }
}
