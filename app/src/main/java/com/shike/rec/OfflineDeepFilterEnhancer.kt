package com.shike.rec

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import kotlin.math.roundToInt

/**
 * 基于 DeepFilterNet (48kHz 单声道神经降噪) 的流式离线音质精修引擎：
 * 流式解码 (.wav/.m4a/.ogg) -> 分声道流式重采样至 48kHz（临时 PCM 文件，恒定低内存）
 * -> 逐声道独立 DeepFilterNet 实例推理 -> 流式交错编码另存为 `<原名>_精修.<ext>`。
 */
object OfflineDeepFilterEnhancer {

    class CancelToken {
        @Volatile
        var isCancelled: Boolean = false
            private set

        fun cancel() {
            isCancelled = true
        }
    }

    interface Callback {
        fun onProgress(percent: Int, stageLabel: String)
        fun onSuccess(outputDisplayName: String)
        fun onError(message: String)
    }

    fun targetFormatFor(sourceFormat: ArchiveFormat): ArchiveFormat =
        RecordingStorage.resolveEffectiveFormat(sourceFormat)

    fun enhanceAsync(
        context: Context,
        item: RecordingItem,
        attenuationLimitDb: Float = 50f,
        cancelToken: CancelToken,
        callback: Callback
    ) {
        val appContext = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        val postProgress: (Int, String) -> Unit = { percent, stageLabel ->
            mainHandler.post { callback.onProgress(percent.coerceIn(0, 100), stageLabel) }
        }

        Thread({
            var pending: PendingRecording? = null
            val tempFiles = ArrayList<File>(4)
            try {
                pending = runEnhancePipeline(
                    appContext = appContext,
                    item = item,
                    attenuationLimitDb = attenuationLimitDb,
                    cancelToken = cancelToken,
                    tempFiles = tempFiles,
                    postProgress = postProgress
                )
                val finalized = pending
                pending = null
                postProgress(100, "精修完成")
                mainHandler.post { callback.onSuccess(finalized.displayName) }
            } catch (_: EnhanceCancelledException) {
                RecordingStorage.discardRecording(appContext, pending)
                mainHandler.post { callback.onError("已取消精修") }
            } catch (t: Throwable) {
                RecordingStorage.discardRecording(appContext, pending)
                val message = t.message?.takeIf { it.isNotBlank() } ?: "离线精修失败"
                mainHandler.post { callback.onError(message) }
            } finally {
                tempFiles.forEach { runCatching { it.delete() } }
            }
        }, "ShiKe-DeepFilter").start()
    }

    private fun runEnhancePipeline(
        appContext: Context,
        item: RecordingItem,
        attenuationLimitDb: Float,
        cancelToken: CancelToken,
        tempFiles: MutableList<File>,
        postProgress: (Int, String) -> Unit
    ): PendingRecording {
        checkCancelled(cancelToken)
        postProgress(2, "正在解码并重采样至 48kHz...")
        val prepared = OfflineAudioDecoder.decodeTo48kChannelFiles(
            context = appContext,
            item = item,
            cancelToken = cancelToken,
            onDecodeProgress = { ratio ->
                val pct = 2 + (ratio * 20f).roundToInt()
                postProgress(pct, "正在解码并重采样至 48kHz...")
            }
        )
        prepared.channelFiles.forEach { tempFiles.add(it) }
        if (prepared.frames48k <= 0L) {
            throw IllegalStateException("记录文件为空或无法解码有效音频")
        }

        val enhancedFiles = enhanceChannels(
            appContext = appContext,
            prepared = prepared,
            attenuationLimitDb = attenuationLimitDb.coerceIn(0f, 100f),
            cancelToken = cancelToken,
            tempFiles = tempFiles,
            postProgress = postProgress
        )

        checkCancelled(cancelToken)
        postProgress(86, "正在编码保存精修文件...")
        val pending = createTargetPendingRecording(appContext, item)
        try {
            OfflineAudioEncoder.encodeChannelFilesOutput(
                pending = pending,
                channelFiles = enhancedFiles,
                totalFrames = prepared.frames48k,
                sampleRateHz = OFFLINE_TARGET_SAMPLE_RATE,
                cancelToken = cancelToken,
                onEncodeProgress = { ratio ->
                    val pct = 86 + (ratio * 13f).roundToInt()
                    postProgress(pct, "正在编码保存精修文件...")
                }
            )
            checkCancelled(cancelToken)
            RecordingStorage.finalizeRecording(appContext, pending)
            return pending
        } catch (t: Throwable) {
            RecordingStorage.discardRecording(appContext, pending)
            throw t
        }
    }

    private fun enhanceChannels(
        appContext: Context,
        prepared: PreparedChannels,
        attenuationLimitDb: Float,
        cancelToken: CancelToken,
        tempFiles: MutableList<File>,
        postProgress: (Int, String) -> Unit
    ): Array<File> {
        val channels = prepared.channelFiles.size
        val enhancedFiles = Array(channels) { ch ->
            File.createTempFile("shike_df_out_ch${ch}_", ".pcm", appContext.cacheDir)
                .also { tempFiles.add(it) }
        }
        val sharedModelLoader = CachingDeepFilterModelLoader()
        for (ch in 0 until channels) {
            checkCancelled(cancelToken)
            val chPercentStart = 24 + (ch * 60) / channels
            val chPercentEnd = 24 + ((ch + 1) * 60) / channels
            DeepFilterChannelProcessor.processChannelFile(
                context = appContext,
                inputPcmFile = prepared.channelFiles[ch],
                outputPcmFile = enhancedFiles[ch],
                totalSamples = prepared.frames48k,
                attenuationLimitDb = attenuationLimitDb,
                modelLoader = sharedModelLoader,
                channelIndex = ch,
                totalChannels = channels,
                percentStart = chPercentStart,
                percentEnd = chPercentEnd,
                cancelToken = cancelToken,
                onProgress = postProgress
            )
            runCatching { prepared.channelFiles[ch].delete() }
        }
        return enhancedFiles
    }

    private fun createTargetPendingRecording(appContext: Context, item: RecordingItem): PendingRecording {
        val sourceFormat = RecordingStorage.inferFormat(item.displayName, item.mimeType)
        val targetFormat = targetFormatFor(sourceFormat)
        val rawBaseName = item.displayName.substringBeforeLast('.', item.displayName)
            .ifBlank { "ShiKe" }
        return RecordingStorage.createPendingRecording(
            context = appContext,
            format = targetFormat,
            customBaseName = "${rawBaseName}_精修"
        )
    }

    internal fun checkCancelled(cancelToken: CancelToken) {
        if (cancelToken.isCancelled) {
            throw EnhanceCancelledException()
        }
    }
}
