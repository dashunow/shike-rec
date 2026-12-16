package com.shike.rec

/**
 * 原生 C/C++ 实时音频处理引擎 JNI 封装（WebRTC NS + WebRTC AGC + Xiph RNNoise + Butterworth 高通）。
 *
 * 在 JVM 单元测试或原生库不可用环境下自动降级：
 * [isNativeAvailable] 为 false，[processInterleavedPcm16] 返回 -1f，绝不抛出 UnsatisfiedLinkError。
 */
class NativeAudioEngine(
    sampleRateHz: Int,
    channels: Int,
    modeOrdinal: Int,
    sceneOrdinal: Int,
    enableHpf: Boolean,
    enableAgc: Boolean
) : AutoCloseable {

    val isNativeAvailable: Boolean

    private val lock = Any()
    private var nativeHandle: Long = 0L

    init {
        val loaded = nativeLibraryLoaded
        nativeHandle = if (loaded) {
            runCatching {
                nativeCreate(
                    sampleRateHz = sampleRateHz,
                    channels = channels,
                    modeOrdinal = modeOrdinal,
                    sceneOrdinal = sceneOrdinal,
                    enableHpf = enableHpf,
                    enableAgc = enableAgc
                )
            }.getOrDefault(0L)
        } else {
            0L
        }
        isNativeAvailable = loaded && nativeHandle != 0L
    }

    /**
     * 原地处理交错 PCM16 音频数据，返回归一化实时振幅 [0f..1f]；
     * 若原生引擎不可用或已关闭，返回 -1f。
     */
    fun processInterleavedPcm16(pcm: ShortArray, sampleCount: Int): Float {
        if (!isNativeAvailable) return -1f
        val safeCount = sampleCount.coerceIn(0, pcm.size)
        synchronized(lock) {
            val handle = nativeHandle
            if (handle == 0L) return -1f
            if (safeCount == 0) return 0f
            return runCatching {
                nativeProcessInterleavedPcm16(handle, pcm, safeCount)
            }.getOrDefault(-1f)
        }
    }

    /**
     * 查询原生引擎实时感知的场景编码（0=感知中, 1=远场会议, 2=近场沟通）；
     * 若原生引擎不可用或已关闭，安全返回 0。
     */
    fun getDetectedSceneCode(): Int {
        if (!isNativeAvailable) return 0
        synchronized(lock) {
            val handle = nativeHandle
            if (handle == 0L) return 0
            return runCatching {
                nativeGetDetectedSceneCode(handle)
            }.getOrDefault(0)
        }
    }

    override fun close() {
        synchronized(lock) {
            val handle = nativeHandle
            if (handle != 0L) {
                nativeHandle = 0L
                runCatching { nativeDestroy(handle) }
            }
        }
    }

    private external fun nativeCreate(
        sampleRateHz: Int,
        channels: Int,
        modeOrdinal: Int,
        sceneOrdinal: Int,
        enableHpf: Boolean,
        enableAgc: Boolean
    ): Long

    private external fun nativeProcessInterleavedPcm16(
        handle: Long,
        pcm: ShortArray,
        sampleCount: Int
    ): Float

    private external fun nativeGetDetectedSceneCode(handle: Long): Int

    private external fun nativeDestroy(handle: Long)

    companion object {
        private val nativeLibraryLoaded: Boolean = runCatching {
            System.loadLibrary("shike_audio")
            true
        }.getOrDefault(false)
    }
}
