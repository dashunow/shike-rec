package com.shike.rec

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import java.io.File
import java.io.FileDescriptor

internal data class CaptureConfig(
    val effectiveFormat: ArchiveFormat,
    val captureSampleRateHz: Int,
    val safeChannels: Int,
    val channelMask: Int,
    val frameSamples: Int,
    val frameBytes: Int,
    val recordBufferBytes: Int
)

internal data class CaptureSessionHandles(
    val audioRecord: AudioRecord,
    val noiseSuppressor: NoiseSuppressor?,
    val automaticGainControl: AutomaticGainControl?,
    val nativeEngine: NativeAudioEngine?,
    val encodedWriter: MediaCodecAudioWriter?,
    val wavWriter: WavFileWriter?
)

internal object AudioCaptureSetupHelper {

    private const val AAC_FRAME_SAMPLES = 1024
    private const val OPUS_FRAME_SAMPLES = 960

    fun resolveCaptureConfig(
        format: ArchiveFormat,
        sampleRateHz: Int,
        channels: Int
    ): CaptureConfig {
        val effectiveFormat = RecordingStorage.resolveEffectiveFormat(format)
        val captureSampleRateHz = if (effectiveFormat == ArchiveFormat.OGG) 48_000 else sampleRateHz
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
        return CaptureConfig(
            effectiveFormat = effectiveFormat,
            captureSampleRateHz = captureSampleRateHz,
            safeChannels = safeChannels,
            channelMask = channelMask,
            frameSamples = frameSamples,
            frameBytes = frameBytes,
            recordBufferBytes = recordBufferBytes
        )
    }

    @SuppressLint("MissingPermission")
    fun openSession(
        config: CaptureConfig,
        audioSource: Int,
        bitrateBps: Int,
        outputFd: FileDescriptor?,
        outputPath: String?,
        noiseLevel: NoiseReductionLevel,
        recordingScene: RecordingScene,
        enableHighPassFilter: Boolean,
        enableAgc: Boolean
    ): CaptureSessionHandles {
        var localRecord: AudioRecord? = null
        var localNs: NoiseSuppressor? = null
        var localAgc: AutomaticGainControl? = null
        var localNative: NativeAudioEngine? = null
        var localEncodedWriter: MediaCodecAudioWriter? = null
        var localWavWriter: WavFileWriter? = null

        try {
            localNative = tryCreateNativeEngine(config, noiseLevel, recordingScene, enableHighPassFilter, enableAgc)
            localRecord = buildAudioRecord(config, audioSource)
            MicArrayConfigurator.applySceneDirectionHint(localRecord, recordingScene)

            val (ns, agc) = attachHardwareEffects(
                sessionId = localRecord.audioSessionId,
                noiseLevel = noiseLevel,
                enableAgc = enableAgc,
                nativeAvailable = localNative != null
            )
            localNs = ns
            localAgc = agc

            val (wav, encoded) = createOutputWriter(config, bitrateBps, outputFd, outputPath)
            localWavWriter = wav
            localEncodedWriter = encoded

            localRecord.startRecording()
            if (localRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord 启动失败")
            }

            return CaptureSessionHandles(
                audioRecord = localRecord,
                noiseSuppressor = localNs,
                automaticGainControl = localAgc,
                nativeEngine = localNative,
                encodedWriter = localEncodedWriter,
                wavWriter = localWavWriter
            )
        } catch (t: Throwable) {
            runCatching { localRecord?.stop() }
            runCatching { localRecord?.release() }
            runCatching { localNs?.release() }
            runCatching { localAgc?.release() }
            runCatching { localNative?.close() }
            runCatching { localEncodedWriter?.close() }
            runCatching { localWavWriter?.close() }
            throw t
        }
    }

    private fun tryCreateNativeEngine(
        config: CaptureConfig,
        noiseLevel: NoiseReductionLevel,
        recordingScene: RecordingScene,
        enableHighPassFilter: Boolean,
        enableAgc: Boolean
    ): NativeAudioEngine? {
        val engine = runCatching {
            NativeAudioEngine(
                sampleRateHz = config.captureSampleRateHz,
                channels = config.safeChannels,
                modeOrdinal = noiseLevel.modeOrdinal,
                sceneOrdinal = recordingScene.sceneOrdinal,
                enableHpf = enableHighPassFilter,
                enableAgc = enableAgc
            )
        }.getOrNull() ?: return null

        return if (engine.isNativeAvailable) {
            engine
        } else {
            runCatching { engine.close() }
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun buildAudioRecord(config: CaptureConfig, audioSource: Int): AudioRecord {
        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(config.captureSampleRateHz)
            .setChannelMask(config.channelMask)
            .build()

        val record = AudioRecord.Builder()
            .setAudioSource(audioSource)
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(config.recordBufferBytes)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            throw IllegalStateException("AudioRecord 初始化失败 (source=$audioSource)")
        }
        return record
    }

    private fun attachHardwareEffects(
        sessionId: Int,
        noiseLevel: NoiseReductionLevel,
        enableAgc: Boolean,
        nativeAvailable: Boolean
    ): Pair<NoiseSuppressor?, AutomaticGainControl?> {
        // 仅在 Native 引擎不可用且降噪未关闭时挂接硬件 NS/AGC，避免与原生引擎双重串联降噪
        val useHardwareNs = noiseLevel != NoiseReductionLevel.OFF && !nativeAvailable
        val useHardwareAgc = enableAgc && noiseLevel != NoiseReductionLevel.OFF && !nativeAvailable

        val ns = if (useHardwareNs && runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false)) {
            runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
        } else {
            null
        }
        val agc = if (useHardwareAgc && runCatching { AutomaticGainControl.isAvailable() }.getOrDefault(false)) {
            runCatching { AutomaticGainControl.create(sessionId)?.apply { enabled = true } }.getOrNull()
        } else {
            null
        }
        return ns to agc
    }

    private fun createOutputWriter(
        config: CaptureConfig,
        bitrateBps: Int,
        outputFd: FileDescriptor?,
        outputPath: String?
    ): Pair<WavFileWriter?, MediaCodecAudioWriter?> {
        if (config.effectiveFormat == ArchiveFormat.WAV) {
            val wav = if (outputFd != null) {
                WavFileWriter(outputFd, config.captureSampleRateHz, config.safeChannels)
            } else {
                WavFileWriter(File(checkNotNull(outputPath)), config.captureSampleRateHz, config.safeChannels)
            }
            return wav to null
        }
        val encoded = MediaCodecAudioWriter(
            format = config.effectiveFormat,
            sampleRateHz = config.captureSampleRateHz,
            channels = config.safeChannels,
            bitrateBps = bitrateBps,
            outputFd = outputFd,
            outputPath = outputPath,
            maxInputBytesHint = config.frameBytes
        )
        return null to encoded
    }
}
