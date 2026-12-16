package com.shike.rec

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MicrophoneDirection
import android.media.MicrophoneInfo
import android.os.Build
import java.util.Locale
import kotlin.math.abs

/**
 * 通用多麦克风阵列与采样规格配置器：
 * 1. 自动探测物理麦克风节点并去重（过滤非内置、外设及同物理节点重复 HAL 路由）。
 * 2. 实际启用麦数严格遵循 min(允许配置声道数, 实机物理麦数)。
 * 3. 探测原生采样率与 UNPROCESSED 音源支持能力。
 */
enum class MicCaptureProfile(
    val channels: Int,
    val sampleRateHz: Int,
    val bitrateBps: Int,
    val audioSource: Int,
    val label: String
) {
    STUDIO_MAX(
        channels = 2,
        sampleRateHz = 48_000,
        bitrateBps = 192_000,
        audioSource = MediaRecorder.AudioSource.UNPROCESSED,
        label = "最高标准"
    ),
    HIGH_CLARITY_STEREO(
        channels = 2,
        sampleRateHz = 48_000,
        bitrateBps = 128_000,
        audioSource = MediaRecorder.AudioSource.CAMCORDER,
        label = "标准清晰"
    ),
    VOICE_BALANCED(
        channels = 1,
        sampleRateHz = 32_000,
        bitrateBps = 64_000,
        audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
        label = "人声均衡"
    ),
    ULTRA_SAVER(
        channels = 1,
        sampleRateHz = 16_000,
        bitrateBps = 24_000,
        audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
        label = "轻量省电"
    )
}

data class RawMicEndpoint(
    val id: Int,
    val type: Int,
    val location: Int,
    val directionality: Int,
    val description: String,
    val address: String,
    val x: Float,
    val y: Float,
    val z: Float
)

data class MicNodeInfo(
    val id: Int
)

data class MicHardwareInfo(
    val physicalMicCount: Int,
    val supportsUnprocessed: Boolean,
    val nativeSampleRateHz: Int
)

object MicArrayConfigurator {

    val DEFAULT_PROFILE: MicCaptureProfile = MicCaptureProfile.STUDIO_MAX

    private const val MAX_REASONABLE_COORD_METERS = 10f
    private const val ZERO_COORD_EPSILON = 1e-4f
    private const val SAME_MIC_DISTANCE_METERS = 0.005f
    private const val SAME_MIC_DISTANCE_SQ = SAME_MIC_DISTANCE_METERS * SAME_MIC_DISTANCE_METERS

    fun computeEffectiveMicCount(allowedChannels: Int, physicalMicCount: Int): Int =
        minOf(allowedChannels, physicalMicCount).coerceAtLeast(1)

    internal fun resolveFallbackMicCount(builtinDeviceCount: Int, maxReportedChannels: Int): Int =
        maxOf(builtinDeviceCount, maxReportedChannels, 1)

    fun deduplicatePhysicalMics(
        rawNodes: List<RawMicEndpoint>,
        maxBuiltinDeviceCount: Int? = null
    ): List<MicNodeInfo> {
        val builtinNodes = rawNodes.filter { node ->
            node.type == AudioDeviceInfo.TYPE_BUILTIN_MIC &&
                node.location != MicrophoneInfo.LOCATION_PERIPHERAL
        }
        if (builtinNodes.isEmpty()) return emptyList()

        val anyValidCoords = builtinNodes.any { hasValidPosition(it) }
        val keptPositions = ArrayList<RawMicEndpoint>()
        val seenAddresses = HashSet<String>()
        val seenMetaKeys = HashSet<String>()
        val result = ArrayList<MicNodeInfo>()

        for (node in builtinNodes) {
            val normalizedAddress = node.address.trim().lowercase(Locale.US)
            val metaKey = "${node.location}:${node.directionality}:${normalizeDescription(node.description)}"
            val hasCoords = hasValidPosition(node)

            val isDuplicate = when {
                hasCoords -> {
                    val nearExisting = keptPositions.any { existing ->
                        val dx = node.x - existing.x
                        val dy = node.y - existing.y
                        val dz = node.z - existing.z
                        (dx * dx + dy * dy + dz * dz) < SAME_MIC_DISTANCE_SQ
                    }
                    val sameAddress = normalizedAddress.isNotEmpty() && normalizedAddress in seenAddresses
                    val dup = nearExisting || sameAddress
                    if (!dup) {
                        keptPositions.add(node)
                        if (normalizedAddress.isNotEmpty()) {
                            seenAddresses.add(normalizedAddress)
                        } else {
                            seenMetaKeys.add(metaKey)
                        }
                    }
                    dup
                }
                normalizedAddress.isNotEmpty() -> !seenAddresses.add(normalizedAddress)
                else -> !seenMetaKeys.add(metaKey)
            }

            if (!isDuplicate) {
                result.add(MicNodeInfo(id = node.id))
            }
        }

        // 若原始节点全部缺少有效三维位置信息且去重后仍超出内置麦克风设备数，按系统输入设备数兜底收敛
        if (!anyValidCoords && maxBuiltinDeviceCount != null && maxBuiltinDeviceCount > 0 && result.size > maxBuiltinDeviceCount) {
            return result.take(maxBuiltinDeviceCount)
        }
        return result
    }

    private fun hasValidPosition(node: RawMicEndpoint): Boolean {
        val coords = floatArrayOf(node.x, node.y, node.z)
        for (c in coords) {
            if (!c.isFinite()) return false
            if (c == Float.MIN_VALUE || c == -Float.MAX_VALUE || c == Float.MAX_VALUE) return false
            if (abs(c) > MAX_REASONABLE_COORD_METERS) return false
        }
        val allZero = abs(node.x) < ZERO_COORD_EPSILON &&
            abs(node.y) < ZERO_COORD_EPSILON &&
            abs(node.z) < ZERO_COORD_EPSILON
        return !allZero
    }

    private fun normalizeDescription(description: String): String {
        return description.trim()
            .lowercase(Locale.US)
            .replace(Regex("\\s+"), " ")
    }

    private fun isUnprocessedSupported(audioManager: AudioManager?): Boolean =
        audioManager?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"

    private fun detectPhysicalMicCount(audioManager: AudioManager?): Int {
        val rawMics = runCatching { audioManager?.microphones.orEmpty() }.getOrDefault(emptyList())
        val builtinInputs = runCatching {
            audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                ?.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                .orEmpty()
        }.getOrDefault(emptyList())
        val builtinInputDevicesCount = builtinInputs.size

        val rawEndpoints = rawMics.map { mic ->
            val pos = runCatching { mic.position }.getOrNull()
            RawMicEndpoint(
                id = mic.id,
                type = mic.type,
                location = mic.location,
                directionality = mic.directionality,
                description = mic.description.orEmpty(),
                address = mic.address.orEmpty(),
                x = pos?.x ?: -Float.MAX_VALUE,
                y = pos?.y ?: -Float.MAX_VALUE,
                z = pos?.z ?: -Float.MAX_VALUE
            )
        }

        val nodes = deduplicatePhysicalMics(
            rawNodes = rawEndpoints,
            maxBuiltinDeviceCount = builtinInputDevicesCount.takeIf { it > 0 }
        )

        if (nodes.isNotEmpty()) return nodes.size

        val maxReportedChannels = builtinInputs
            .flatMap { dev -> runCatching { dev.channelCounts.asList() }.getOrDefault(emptyList()) }
            .maxOrNull()
            ?: 1
        return resolveFallbackMicCount(builtinInputDevicesCount, maxReportedChannels)
    }

    fun inspectHardware(context: Context): MicHardwareInfo {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val physicalMicCount = detectPhysicalMicCount(audioManager)
        val supportsUnprocessed = isUnprocessedSupported(audioManager)
        val nativeSampleRateHz =
            audioManager?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                ?.toIntOrNull()
                ?.takeIf { it > 0 }
                ?: 48_000

        return MicHardwareInfo(
            physicalMicCount = physicalMicCount,
            supportsUnprocessed = supportsUnprocessed,
            nativeSampleRateHz = nativeSampleRateHz
        )
    }

    fun effectiveMicCount(hw: MicHardwareInfo, profile: MicCaptureProfile): Int =
        computeEffectiveMicCount(profile.channels, hw.physicalMicCount)

    fun effectiveMicCount(context: Context, profile: MicCaptureProfile): Int {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        return computeEffectiveMicCount(profile.channels, detectPhysicalMicCount(audioManager))
    }

    fun resolveAudioSource(context: Context, profile: MicCaptureProfile): Int {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        return if (profile.audioSource == MediaRecorder.AudioSource.UNPROCESSED &&
            !isUnprocessedSupported(audioManager)
        ) {
            MediaRecorder.AudioSource.CAMCORDER
        } else {
            profile.audioSource
        }
    }

    @SuppressLint("InlinedApi")
    fun resolveSceneDirectionParams(scene: RecordingScene): Pair<Int, Float> {
        return when (scene) {
            RecordingScene.MEETING -> Pair(MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED, -1.0f)
            RecordingScene.NEAR_FIELD -> Pair(MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER, 0.5f)
            RecordingScene.AUTO -> Pair(MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED, 0.0f)
        }
    }

    fun applySceneDirectionHint(record: AudioRecord, scene: RecordingScene) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val (direction, fieldDimension) = resolveSceneDirectionParams(scene)
        runCatching {
            record.setPreferredMicrophoneDirection(direction)
            record.setPreferredMicrophoneFieldDimension(fieldDimension)
        }
    }

    fun configureFallbackRecorder(
        recorder: MediaRecorder,
        pending: PendingRecording
    ) {
        recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        recorder.setAudioChannels(1)
        recorder.setAudioSamplingRate(44_100)
        recorder.setAudioEncodingBitRate(64_000)
        val fd = pending.pfd?.fileDescriptor
        val legacyPath = pending.legacyFile?.absolutePath
        when {
            fd != null -> recorder.setOutputFile(fd)
            legacyPath != null -> recorder.setOutputFile(legacyPath)
            else -> throw IllegalStateException("缺少有效的记录输出目标")
        }
    }
}
