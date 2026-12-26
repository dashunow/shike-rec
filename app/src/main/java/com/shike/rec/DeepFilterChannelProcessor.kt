package com.shike.rec

import android.content.Context
import com.kaleyra.noise_filter.DeepFilterNet
import com.kaleyra.noise_filter.model_loader.DeepFilterModelLoader
import com.rikorose.deepfilternet.NativeDeepFilterNet
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * 单次精修任务内复用模型二进制字节流，避免双声道重复读取 7.98MB raw 模型文件，
 * 同时确保每个声道创建各自独立的 [NativeDeepFilterNet] 推理状态实例，防止跨声道隐状态污染。
 */
internal class CachingDeepFilterModelLoader : DeepFilterModelLoader {
    private val lock = Any()

    @Volatile
    private var cachedModelBytes: ByteArray? = null

    override suspend fun load(context: Context): ByteArray {
        cachedModelBytes?.let { return it }
        return synchronized(lock) {
            cachedModelBytes ?: context.resources
                .openRawResource(com.kaleyra.noise_filter.R.raw.deep_filter_mobile_model)
                .use { it.readBytes() }
                .also { cachedModelBytes = it }
        }
    }
}

internal object DeepFilterChannelProcessor {

    private const val MODEL_LOAD_TIMEOUT_MS = 20_000L

    private class LoadedModelHandle(
        private val model: DeepFilterNet
    ) : AutoCloseable {
        val instance: DeepFilterNet
            get() = model

        override fun close() {
            runCatching { model.release() }
        }
    }

    fun processChannelFile(
        context: Context,
        inputPcmFile: File,
        outputPcmFile: File,
        totalSamples: Long,
        attenuationLimitDb: Float,
        modelLoader: DeepFilterModelLoader,
        channelIndex: Int,
        totalChannels: Int,
        percentStart: Int,
        percentEnd: Int,
        cancelToken: OfflineDeepFilterEnhancer.CancelToken,
        onProgress: (Int, String) -> Unit
    ) {
        if (totalSamples <= 0L) return

        val stageTitle = if (totalChannels > 1) {
            "正在进行 AI 精修（声道 ${channelIndex + 1}/$totalChannels）..."
        } else {
            "正在加载 DeepFilterNet 模型..."
        }
        onProgress(percentStart, stageTitle)

        loadModelWithTimeout(
            context = context,
            attenuationLimitDb = attenuationLimitDb,
            modelLoader = modelLoader,
            cancelToken = cancelToken
        ).use { handle ->
            val workingLabel = if (totalChannels > 1) {
                "正在 AI 精修（声道 ${channelIndex + 1}/$totalChannels）..."
            } else {
                "正在进行 DeepFilterNet AI 降噪..."
            }
            onProgress(percentStart + 2, workingLabel)

            runInferenceLoop(
                model = handle.instance,
                inputPcmFile = inputPcmFile,
                outputPcmFile = outputPcmFile,
                totalSamples = totalSamples,
                percentStart = percentStart + 2,
                percentEnd = percentEnd,
                workingLabel = workingLabel,
                cancelToken = cancelToken,
                onProgress = onProgress
            )
        }
    }

    private fun loadModelWithTimeout(
        context: Context,
        attenuationLimitDb: Float,
        modelLoader: DeepFilterModelLoader,
        cancelToken: OfflineDeepFilterEnhancer.CancelToken
    ): LoadedModelHandle {
        var dfWrapper: NativeDeepFilterNet? = null
        val modelRef = AtomicReference<DeepFilterNet?>(null)
        val aborted = AtomicBoolean(false)
        try {
            val latch = CountDownLatch(1)
            dfWrapper = NativeDeepFilterNet(
                context = context,
                attenuationLimit = attenuationLimitDb,
                modelLoader = modelLoader
            )
            dfWrapper.onModelLoaded { model ->
                if (aborted.get() || cancelToken.isCancelled) {
                    runCatching { model.release() }
                    latch.countDown()
                    return@onModelLoaded
                }
                if (!modelRef.compareAndSet(null, model)) {
                    runCatching { model.release() }
                }
                latch.countDown()
            }

            var waitedMs = 0L
            while (!latch.await(100L, TimeUnit.MILLISECONDS)) {
                OfflineDeepFilterEnhancer.checkCancelled(cancelToken)
                waitedMs += 100L
                if (waitedMs >= MODEL_LOAD_TIMEOUT_MS) {
                    throw IllegalStateException("DeepFilterNet 模型加载超时")
                }
            }

            val model = modelRef.get() ?: throw IllegalStateException("DeepFilterNet 模型初始化失败")
            return LoadedModelHandle(model)
        } catch (t: Throwable) {
            aborted.set(true)
            val leaked = modelRef.getAndSet(null)
            runCatching { leaked?.release() }
            if (leaked == null) {
                runCatching { dfWrapper?.release() }
            }
            throw t
        }
    }

    private fun runInferenceLoop(
        model: DeepFilterNet,
        inputPcmFile: File,
        outputPcmFile: File,
        totalSamples: Long,
        percentStart: Int,
        percentEnd: Int,
        workingLabel: String,
        cancelToken: OfflineDeepFilterEnhancer.CancelToken,
        onProgress: (Int, String) -> Unit
    ) {
        val frameLengthBytes = model.frameLength.toInt()
        if (frameLengthBytes <= 0 || frameLengthBytes % 2 != 0) {
            throw IllegalStateException("DeepFilterNet 帧长度异常: $frameLengthBytes")
        }
        val frameSamples = frameLengthBytes / 2
        val directBuffer = ByteBuffer.allocateDirect(frameLengthBytes).apply {
            order(ByteOrder.LITTLE_ENDIAN)
        }
        val ioFrameBytes = ByteArray(frameLengthBytes)
        val totalFrames = ((totalSamples + frameSamples - 1L) / frameSamples).coerceAtLeast(1L)

        BufferedInputStream(FileInputStream(inputPcmFile), OFFLINE_IO_BUFFER_BYTES).use { inStream ->
            BufferedOutputStream(FileOutputStream(outputPcmFile), OFFLINE_IO_BUFFER_BYTES).use { outStream ->
                var processedSamples = 0L
                var frameIndex = 0L
                var lastReportedPercent = percentStart

                while (processedSamples < totalSamples) {
                    OfflineDeepFilterEnhancer.checkCancelled(cancelToken)
                    val validSamples = minOf(frameSamples.toLong(), totalSamples - processedSamples).toInt()
                    processFrameWindow(model, inStream, outStream, directBuffer, ioFrameBytes, validSamples * 2, frameLengthBytes)
                    processedSamples += validSamples.toLong()
                    frameIndex++

                    if ((frameIndex and 0x0FL) == 0L || processedSamples >= totalSamples) {
                        val ratio = frameIndex.toFloat() / totalFrames.toFloat()
                        val pct = (percentStart + ((percentEnd - percentStart) * ratio)).roundToInt()
                        if (pct > lastReportedPercent) {
                            lastReportedPercent = pct
                            onProgress(pct, workingLabel)
                        }
                    }
                }
                outStream.flush()
            }
        }
    }

    private fun processFrameWindow(
        model: DeepFilterNet,
        inStream: BufferedInputStream,
        outStream: BufferedOutputStream,
        directBuffer: ByteBuffer,
        ioFrameBytes: ByteArray,
        validBytes: Int,
        frameLengthBytes: Int
    ) {
        OfflineAudioDecoder.readFully(inStream, ioFrameBytes, validBytes)
        if (validBytes < frameLengthBytes) {
            ioFrameBytes.fill(0, validBytes, frameLengthBytes)
        }

        directBuffer.clear()
        directBuffer.put(ioFrameBytes, 0, frameLengthBytes)
        directBuffer.flip()

        model.processFrame(directBuffer)

        directBuffer.rewind()
        directBuffer.get(ioFrameBytes, 0, validBytes)
        outStream.write(ioFrameBytes, 0, validBytes)
    }
}
