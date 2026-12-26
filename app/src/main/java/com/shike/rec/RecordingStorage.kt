package com.shike.rec

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.LruCache
import java.io.File

data class RecordingItem(
    val uri: Uri,
    val displayName: String,
    val dateAddedSec: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val isLegacyFile: Boolean,
    val legacyPath: String? = null,
    val isSafDocument: Boolean = false,
    val mimeType: String = "audio/mp4"
)

data class PendingRecording(
    val uri: Uri?,
    val pfd: ParcelFileDescriptor?,
    val legacyFile: File?,
    val displayName: String,
    val isSafDocument: Boolean = false,
    val format: ArchiveFormat = ArchiveFormat.M4A
)

object RecordingStorage {
    private const val SUB_FOLDER = "ShiKe"
    private val durationCache = LruCache<String, Long>(512)

    fun getDisplayStoragePath(context: Context): String {
        if (hasCustomDirectory(context)) {
            return ShiKePrefs.getCustomFolderDisplayName(context) ?: "自定义目录/"
        }
        return getDefaultDisplayStoragePath(context)
    }

    private fun getDefaultDisplayStoragePath(context: Context): String {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> "内部存储/Recordings/$SUB_FOLDER/"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> "内部存储/Music/$SUB_FOLDER/"
            else -> "Android/data/${context.packageName}/files/Recordings/"
        }
    }

    fun hasCustomDirectory(context: Context): Boolean =
        SafRecordingBackend.hasCustomDirectory(context)

    fun setCustomDirectory(context: Context, treeUri: Uri): Boolean =
        SafRecordingBackend.setCustomDirectory(context, treeUri)

    fun resetToDefaultDirectory(context: Context) {
        SafRecordingBackend.resetToDefaultDirectory(context)
    }

    fun resolveEffectiveFormat(format: ArchiveFormat): ArchiveFormat {
        return if (format == ArchiveFormat.OGG && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            ArchiveFormat.M4A
        } else {
            format
        }
    }

    fun createPendingRecording(
        context: Context,
        format: ArchiveFormat = ShiKePrefs.getArchiveFormat(context),
        customBaseName: String? = null
    ): PendingRecording {
        val effectiveFormat = resolveEffectiveFormat(format)
        val fileName = RecordingFileNaming.buildFileName(effectiveFormat, customBaseName)

        if (hasCustomDirectory(context)) {
            val safPending = runCatching {
                SafRecordingBackend.createSafPendingRecording(context, fileName, effectiveFormat)
            }.getOrNull()
            if (safPending != null) {
                return safPending
            }
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStoreRecordingBackend.createPendingRecording(context, fileName, effectiveFormat)
        } else {
            LegacyFileRecordingBackend.createPendingRecording(context, fileName, effectiveFormat)
        }
    }

    fun finalizeRecording(context: Context, pending: PendingRecording) {
        runCatching { pending.pfd?.close() }
        if (!pending.isSafDocument && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStoreRecordingBackend.finalizeRecording(context, pending, ::queryDurationMs)
        }
    }

    fun discardRecording(context: Context, pending: PendingRecording?) {
        if (pending == null) return
        runCatching { pending.pfd?.close() }
        when {
            pending.isSafDocument && pending.uri != null -> {
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, pending.uri) }
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pending.uri != null -> {
                MediaStoreRecordingBackend.discardRecording(context, pending.uri)
            }
            else -> {
                runCatching { pending.legacyFile?.delete() }
            }
        }
    }

    fun listRecordings(context: Context): List<RecordingItem> {
        if (hasCustomDirectory(context)) {
            val safItems = runCatching {
                SafRecordingBackend.listSafRecordings(context) { uri, dateAddedSec, sizeBytes ->
                    resolveCachedDurationMs(context, uri, dateAddedSec, sizeBytes)
                }
            }.getOrNull()
            if (safItems != null) {
                return safItems
            }
        }
        return if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            LegacyFileRecordingBackend.listRecordings(context) { uri, dateAddedSec, sizeBytes ->
                resolveCachedDurationMs(context, uri, dateAddedSec, sizeBytes)
            }
        } else {
            MediaStoreRecordingBackend.listRecordings(context) { uri, dateAddedSec, sizeBytes ->
                resolveCachedDurationMs(context, uri, dateAddedSec, sizeBytes)
            }
        }
    }

    fun deleteRecording(context: Context, item: RecordingItem): Boolean {
        return when {
            item.isSafDocument -> {
                runCatching {
                    DocumentsContract.deleteDocument(context.contentResolver, item.uri)
                }.getOrDefault(false)
            }
            item.isLegacyFile && item.legacyPath != null -> {
                LegacyFileRecordingBackend.deleteRecording(item)
            }
            else -> {
                MediaStoreRecordingBackend.deleteRecording(context, item)
            }
        }
    }

    fun renameRecording(context: Context, item: RecordingItem, newBaseNameRaw: String): Boolean {
        val targetDisplayName = RecordingFileNaming.resolveRenameTargetDisplayName(
            currentDisplayName = item.displayName,
            mimeType = item.mimeType,
            newBaseNameRaw = newBaseNameRaw
        ) ?: return false

        if (targetDisplayName == item.displayName) return true

        return when {
            item.isSafDocument -> {
                if (SafRecordingBackend.hasSafSiblingCollision(context, item.uri, targetDisplayName)) {
                    return false
                }
                runCatching {
                    DocumentsContract.renameDocument(
                        context.contentResolver,
                        item.uri,
                        targetDisplayName
                    ) != null
                }.getOrDefault(false)
            }
            item.isLegacyFile && item.legacyPath != null -> {
                LegacyFileRecordingBackend.renameRecording(item, targetDisplayName)
            }
            else -> {
                MediaStoreRecordingBackend.renameRecording(context, item, targetDisplayName)
            }
        }
    }

    fun inferFormat(displayName: String, mimeType: String? = null): ArchiveFormat =
        RecordingFileNaming.inferFormat(displayName, mimeType)

    private fun resolveCachedDurationMs(
        context: Context,
        uri: Uri,
        dateAddedSec: Long,
        sizeBytes: Long
    ): Long {
        val key = "$uri|$dateAddedSec|$sizeBytes"
        synchronized(durationCache) {
            durationCache.get(key)?.let { return it }
        }
        val duration = queryDurationMs(context, uri)
        if (duration > 0L || sizeBytes > 0L) {
            synchronized(durationCache) {
                durationCache.put(key, duration)
            }
        }
        return duration
    }

    private fun queryDurationMs(context: Context, uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }
}
