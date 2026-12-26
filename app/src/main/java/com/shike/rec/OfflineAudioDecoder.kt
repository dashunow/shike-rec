package com.shike.rec

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InputStream

/**
 * 离线音频流式解码器门面：支持快速 RIFF/WAV 二进制直解与 MediaExtractor/MediaCodec 通用回退，
 * 统一分声道重采样输出至 48kHz PCM16 临时文件。
 */
internal object OfflineAudioDecoder {

    fun decodeTo48kChannelFiles(
        context: Context,
        item: RecordingItem,
        cancelToken: OfflineDeepFilterEnhancer.CancelToken,
        onDecodeProgress: (Float) -> Unit
    ): PreparedChannels {
        if (RecordingStorage.inferFormat(item.displayName, item.mimeType) == ArchiveFormat.WAV) {
            try {
                val wavResult = decodeWavStreamTo48kFiles(
                    context = context,
                    uri = item.uri,
                    cancelToken = cancelToken,
                    onDecodeProgress = onDecodeProgress
                )
                if (wavResult != null) {
                    return wavResult
                }
            } catch (c: EnhanceCancelledException) {
                throw c
            } catch (_: Throwable) {
                // 回退 MediaExtractor（非标准或分段 WAV）
            }
        }
        return MediaExtractorAudioDecoder.decodeTo48kFiles(
            context = context,
            uri = item.uri,
            cancelToken = cancelToken,
            onDecodeProgress = onDecodeProgress
        )
    }

    private fun decodeWavStreamTo48kFiles(
        context: Context,
        uri: Uri,
        cancelToken: OfflineDeepFilterEnhancer.CancelToken,
        onDecodeProgress: (Float) -> Unit
    ): PreparedChannels? {
        val stream = context.contentResolver.openInputStream(uri) ?: return null
        return stream.use { raw ->
            decodeWavInputStreamTo48kFiles(
                rawInput = raw,
                cacheDir = context.cacheDir,
                isCancelled = { cancelToken.isCancelled },
                onCancel = { throw EnhanceCancelledException() },
                onDecodeProgress = onDecodeProgress
            )
        }
    }

    internal fun decodeWavInputStreamTo48kFiles(
        rawInput: InputStream,
        cacheDir: File,
        isCancelled: () -> Boolean = { false },
        onCancel: () -> Nothing = { throw EnhanceCancelledException() },
        onDecodeProgress: (Float) -> Unit = {}
    ): PreparedChannels? = WavStreamDecoder.decodeWavInputStreamTo48kFiles(
        rawInput = rawInput,
        cacheDir = cacheDir,
        isCancelled = isCancelled,
        onCancel = onCancel,
        onDecodeProgress = onDecodeProgress
    )

    internal fun readFully(input: InputStream, dest: ByteArray, length: Int) {
        WavStreamDecoder.readFully(input, dest, length)
    }
}
