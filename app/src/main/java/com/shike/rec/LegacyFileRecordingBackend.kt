package com.shike.rec

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

internal object LegacyFileRecordingBackend {

    fun resolveStorageDir(externalDir: File?, filesDir: File): File =
        externalDir ?: File(filesDir, "Recordings")

    fun createPendingRecording(
        context: Context,
        fileName: String,
        format: ArchiveFormat
    ): PendingRecording {
        val dir = resolveStorageDir(
            externalDir = context.getExternalFilesDir("Recordings"),
            filesDir = context.filesDir
        ).apply { mkdirs() }
        val file = uniqueLegacyFile(dir, fileName)
        return PendingRecording(
            uri = null,
            pfd = null,
            legacyFile = file,
            displayName = file.name,
            isSafDocument = false,
            format = format
        )
    }

    fun listRecordings(
        context: Context,
        durationResolver: (uri: Uri, dateAddedSec: Long, sizeBytes: Long) -> Long
    ): List<RecordingItem> {
        val dir = resolveStorageDir(
            externalDir = context.getExternalFilesDir("Recordings"),
            filesDir = context.filesDir
        )
        if (!dir.exists()) return emptyList()
        return dir.listFiles { f -> f.isFile && RecordingFileNaming.hasSupportedAudioExtension(f.name) }
            ?.sortedByDescending { it.lastModified() }
            ?.map { file ->
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                val dateAddedSec = file.lastModified() / 1000L
                val sizeBytes = file.length()
                RecordingItem(
                    uri = uri,
                    displayName = file.name,
                    dateAddedSec = dateAddedSec,
                    durationMs = durationResolver(uri, dateAddedSec, sizeBytes),
                    sizeBytes = sizeBytes,
                    isLegacyFile = true,
                    legacyPath = file.absolutePath,
                    isSafDocument = false,
                    mimeType = RecordingFileNaming.inferMimeType(file.name)
                )
            } ?: emptyList()
    }

    fun deleteRecording(item: RecordingItem): Boolean {
        val path = item.legacyPath ?: return false
        return runCatching { File(path).delete() }.getOrDefault(false)
    }

    fun renameRecording(item: RecordingItem, targetDisplayName: String): Boolean {
        val path = item.legacyPath ?: return false
        return runCatching {
            val oldFile = File(path)
            val parent = oldFile.parentFile ?: return@runCatching false
            val newFile = File(parent, targetDisplayName)
            if (newFile.exists() && !targetDisplayName.equals(item.displayName, ignoreCase = true)) {
                return@runCatching false
            }
            oldFile.renameTo(newFile)
        }.getOrDefault(false)
    }

    private fun uniqueLegacyFile(dir: File, fileName: String): File {
        val candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate

        val dotIndex = fileName.lastIndexOf('.')
        val base = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
        val ext = if (dotIndex > 0) fileName.substring(dotIndex) else ""
        var index = 1
        while (true) {
            val numbered = File(dir, "${base}_$index$ext")
            if (!numbered.exists()) return numbered
            index++
        }
    }
}
