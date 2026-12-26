package com.shike.rec

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore

internal object MediaStoreRecordingBackend {
    private const val SUB_FOLDER = "ShiKe"

    fun resolveEffectiveDurationMs(
        reportedDurationMs: Long,
        fallbackResolver: () -> Long
    ): Long = if (reportedDurationMs > 0L) reportedDurationMs else fallbackResolver()

    fun relativeDir(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "${Environment.DIRECTORY_RECORDINGS}/$SUB_FOLDER"
        } else {
            "${Environment.DIRECTORY_MUSIC}/$SUB_FOLDER"
        }
    }

    fun createPendingRecording(
        context: Context,
        fileName: String,
        format: ArchiveFormat
    ): PendingRecording {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Audio.Media.MIME_TYPE, format.mimeType)
            put(MediaStore.Audio.Media.RELATIVE_PATH, relativeDir())
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore 创建记录文件失败")
        val pfd = try {
            resolver.openFileDescriptor(uri, "rw")
                ?: throw IllegalStateException("无法打开 MediaStore 文件描述符")
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return PendingRecording(
            uri = uri,
            pfd = pfd,
            legacyFile = null,
            displayName = fileName,
            isSafDocument = false,
            format = format
        )
    }

    fun finalizeRecording(
        context: Context,
        pending: PendingRecording,
        durationResolver: (Context, Uri) -> Long
    ) {
        val uri = pending.uri ?: return
        val durationMs = durationResolver(context, uri)
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.IS_PENDING, 0)
            if (durationMs > 0L) {
                put(MediaStore.Audio.Media.DURATION, durationMs)
            }
        }
        runCatching {
            context.contentResolver.update(uri, values, null, null)
        }
    }

    fun discardRecording(context: Context, uri: Uri) {
        runCatching { context.contentResolver.delete(uri, null, null) }
    }

    fun listRecordings(
        context: Context,
        durationResolver: (uri: Uri, dateAddedSec: Long, sizeBytes: Long) -> Long
    ): List<RecordingItem> {
        val items = mutableListOf<RecordingItem>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.RELATIVE_PATH
        )
        val trackedDirs = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add("${Environment.DIRECTORY_RECORDINGS}/$SUB_FOLDER")
            }
            add("${Environment.DIRECTORY_MUSIC}/$SUB_FOLDER")
        }
        val folderSelection = trackedDirs.joinToString(" OR ") {
            "(${MediaStore.Audio.Media.RELATIVE_PATH} = ? OR ${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?)"
        }
        val selection = "($folderSelection) AND ${MediaStore.Audio.Media.IS_PENDING} = 0"
        val selectionArgs = trackedDirs.flatMap { listOf(it, "$it/%") }.toTypedArray()
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                readItemsFromCursor(cursor, items, durationResolver)
            }
        }
        return items
    }

    private fun readItemsFromCursor(
        cursor: Cursor,
        outItems: MutableList<RecordingItem>,
        durationResolver: (uri: Uri, dateAddedSec: Long, sizeBytes: Long) -> Long
    ) {
        val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
        val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
        val mimeCol = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
        val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
        val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
        val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)

        while (cursor.moveToNext()) {
            val id = cursor.getLong(idCol)
            val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
            val name = cursor.getString(nameCol) ?: "ShiKe.m4a"
            val rawMime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
            if (!RecordingFileNaming.hasSupportedAudioExtension(name) &&
                rawMime?.startsWith("audio/", ignoreCase = true) != true
            ) {
                continue
            }
            val dateAdded = if (dateCol >= 0 && !cursor.isNull(dateCol)) cursor.getLong(dateCol) else 0L
            val reportedDuration = if (durCol >= 0 && !cursor.isNull(durCol)) cursor.getLong(durCol) else 0L
            val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
            val effectiveDuration = resolveEffectiveDurationMs(reportedDuration) {
                durationResolver(uri, dateAdded, size)
            }
            outItems.add(
                RecordingItem(
                    uri = uri,
                    displayName = name,
                    dateAddedSec = dateAdded,
                    durationMs = effectiveDuration,
                    sizeBytes = size,
                    isLegacyFile = false,
                    isSafDocument = false,
                    mimeType = RecordingFileNaming.inferMimeType(name, rawMime)
                )
            )
        }
    }

    fun deleteRecording(context: Context, item: RecordingItem): Boolean {
        return runCatching {
            context.contentResolver.delete(item.uri, null, null) > 0
        }.getOrDefault(false)
    }

    fun renameRecording(context: Context, item: RecordingItem, targetDisplayName: String): Boolean {
        if (hasSiblingCollision(context, item.uri, targetDisplayName)) {
            return false
        }
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, targetDisplayName)
        }
        return runCatching {
            context.contentResolver.update(item.uri, values, null, null) > 0
        }.getOrDefault(false)
    }

    private fun hasSiblingCollision(
        context: Context,
        itemUri: Uri,
        targetDisplayName: String
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val resolver = context.contentResolver
        val itemId = runCatching { ContentUris.parseId(itemUri) }.getOrNull() ?: return false
        val relPath = queryRelativePath(context, itemUri) ?: return false

        return runCatching {
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME),
                "${MediaStore.Audio.Media.RELATIVE_PATH} = ? AND ${MediaStore.Audio.Media._ID} != ?",
                arrayOf(relPath, itemId.toString()),
                null
            )?.use { cursor ->
                val nameCol = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val existingName = if (nameCol >= 0) cursor.getString(nameCol) else null
                    if (existingName != null && existingName.equals(targetDisplayName, ignoreCase = true)) {
                        return@use true
                    }
                }
                false
            } ?: false
        }.getOrDefault(false)
    }

    private fun queryRelativePath(context: Context, itemUri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                itemUri,
                arrayOf(MediaStore.Audio.Media.RELATIVE_PATH),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val col = cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                    if (col >= 0) cursor.getString(col) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }
}
