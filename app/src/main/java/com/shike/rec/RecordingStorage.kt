package com.shike.rec

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    private val SUPPORTED_EXTENSIONS = setOf("m4a", "wav", "ogg")
    private val INVALID_FILENAME_CHARS = Regex("[\\u0000-\\u001F\\u007F\\\\/:*?\"<>|]")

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

    fun hasCustomDirectory(context: Context): Boolean {
        val treeUri = ShiKePrefs.getCustomTreeUri(context) ?: return false
        return context.contentResolver.persistedUriPermissions.any { perm ->
            perm.uri == treeUri && perm.isReadPermission && perm.isWritePermission
        }
    }

    fun setCustomDirectory(context: Context, treeUri: Uri): Boolean {
        val oldUri = ShiKePrefs.getCustomTreeUri(context)
        val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val alreadyPersisted = context.contentResolver.persistedUriPermissions.any { perm ->
            perm.uri == treeUri && perm.isReadPermission && perm.isWritePermission
        }
        val granted = runCatching {
            context.contentResolver.takePersistableUriPermission(treeUri, takeFlags)
            true
        }.getOrDefault(false)
        if (!granted) return false

        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (treeDocId == null) {
            if (!alreadyPersisted) {
                runCatching { context.contentResolver.releasePersistableUriPermission(treeUri, takeFlags) }
            }
            return false
        }
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)

        val isValidDir = runCatching {
            context.contentResolver.query(
                rootDocUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                mime == null || mime == DocumentsContract.Document.MIME_TYPE_DIR
            } ?: false
        }.getOrDefault(false)

        if (!isValidDir) {
            if (!alreadyPersisted) {
                runCatching { context.contentResolver.releasePersistableUriPermission(treeUri, takeFlags) }
            }
            return false
        }

        if (oldUri != null && oldUri != treeUri) {
            runCatching { context.contentResolver.releasePersistableUriPermission(oldUri, takeFlags) }
        }

        val displayName = resolveTreeDisplayName(context, treeUri, treeDocId, rootDocUri)
        ShiKePrefs.setCustomTreeUri(context, treeUri)
        ShiKePrefs.setCustomFolderDisplayName(context, displayName)
        return true
    }

    fun resetToDefaultDirectory(context: Context) {
        val existingUri = ShiKePrefs.getCustomTreeUri(context)
        if (existingUri != null) {
            val releaseFlags =
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching {
                context.contentResolver.releasePersistableUriPermission(existingUri, releaseFlags)
            }
        }
        ShiKePrefs.setCustomTreeUri(context, null)
        ShiKePrefs.setCustomFolderDisplayName(context, null)
    }

    private fun resolveTreeDisplayName(
        context: Context,
        treeUri: Uri,
        treeDocId: String,
        rootDocUri: Uri
    ): String {
        if (treeDocId.startsWith("primary:", ignoreCase = true)) {
            val subPath = treeDocId.substringAfter(':').trim('/')
            return if (subPath.isEmpty()) "内部存储/" else "内部存储/$subPath/"
        }

        val queriedName = querySafDisplayName(context, rootDocUri)
        if (!queriedName.isNullOrBlank()) {
            return "自定义目录/$queriedName/"
        }

        val fallback = treeUri.lastPathSegment?.substringAfter(':')?.trim('/')
        return if (!fallback.isNullOrBlank()) "自定义目录/$fallback/" else "自定义目录/"
    }

    private fun relativeDir(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "${Environment.DIRECTORY_RECORDINGS}/$SUB_FOLDER"
        } else {
            "${Environment.DIRECTORY_MUSIC}/$SUB_FOLDER"
        }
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
        val fileName = buildFileName(effectiveFormat, customBaseName)

        if (hasCustomDirectory(context)) {
            val safPending = runCatching {
                createSafPendingRecording(context, fileName, effectiveFormat)
            }.getOrNull()
            if (safPending != null) {
                return safPending
            }
        }

        return createDefaultPendingRecording(context, fileName, effectiveFormat)
    }

    private fun sanitizeBaseName(raw: String): String {
        return raw
            .replace(INVALID_FILENAME_CHARS, "_")
            .trim()
            .trimStart('.')
            .trim()
    }

    private fun buildFileName(format: ArchiveFormat, customBaseName: String?): String {
        if (customBaseName.isNullOrBlank()) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            return "ShiKe_${stamp}.${format.ext}"
        }
        val expectedSuffix = ".${format.ext}"
        var sanitized = sanitizeBaseName(customBaseName)
        if (sanitized.endsWith(expectedSuffix, ignoreCase = true)) {
            sanitized = sanitizeBaseName(sanitized.dropLast(expectedSuffix.length))
        }
        if (sanitized.isBlank()) {
            sanitized = "ShiKe_${System.currentTimeMillis()}"
        }
        return "$sanitized$expectedSuffix"
    }

    private fun createSafPendingRecording(
        context: Context,
        fileName: String,
        format: ArchiveFormat
    ): PendingRecording {
        val treeUri = ShiKePrefs.getCustomTreeUri(context)
            ?: throw IllegalStateException("未设置自定义目录")
        val resolver = context.contentResolver
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )
        val docUri = DocumentsContract.createDocument(resolver, parentDocUri, format.mimeType, fileName)
            ?: throw IllegalStateException("SAF 创建记录文件失败")

        val pfd = try {
            runCatching { resolver.openFileDescriptor(docUri, "rw") }.getOrNull()
                ?: resolver.openFileDescriptor(docUri, "w")
                ?: throw IllegalStateException("无法打开 SAF 文件描述符")
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, docUri) }
            throw e
        }

        val actualName = querySafDisplayName(context, docUri) ?: fileName
        return PendingRecording(
            uri = docUri,
            pfd = pfd,
            legacyFile = null,
            displayName = actualName,
            isSafDocument = true,
            format = format
        )
    }

    private fun querySafDisplayName(context: Context, docUri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val col = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (col >= 0) cursor.getString(col) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun createDefaultPendingRecording(
        context: Context,
        fileName: String,
        format: ArchiveFormat
    ): PendingRecording {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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
        } else {
            val dir = File(context.getExternalFilesDir("Recordings"), "").apply { mkdirs() }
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

    fun finalizeRecording(context: Context, pending: PendingRecording) {
        runCatching { pending.pfd?.close() }
        if (!pending.isSafDocument && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pending.uri != null) {
            val durationMs = queryDurationMs(context, pending.uri)
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
                if (durationMs > 0L) {
                    put(MediaStore.Audio.Media.DURATION, durationMs)
                }
            }
            runCatching {
                context.contentResolver.update(pending.uri, values, null, null)
            }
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
                runCatching { context.contentResolver.delete(pending.uri, null, null) }
            }
            else -> {
                runCatching { pending.legacyFile?.delete() }
            }
        }
    }

    fun listRecordings(context: Context): List<RecordingItem> {
        if (hasCustomDirectory(context)) {
            val safItems = runCatching { listSafRecordings(context) }.getOrNull()
            if (safItems != null) {
                return safItems
            }
        }
        return listDefaultRecordings(context)
    }

    private fun listSafRecordings(context: Context): List<RecordingItem> {
        val treeUri = ShiKePrefs.getCustomTreeUri(context) ?: return emptyList()
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE
        )

        val items = mutableListOf<RecordingItem>()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val modCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)

            while (cursor.moveToNext()) {
                val docId = cursor.getString(idCol) ?: continue
                val rawMime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                if (rawMime == DocumentsContract.Document.MIME_TYPE_DIR) continue

                val name = if (nameCol >= 0) cursor.getString(nameCol) ?: "ShiKe.m4a" else "ShiKe.m4a"
                val hasSupportedExt = hasSupportedAudioExtension(name)
                val isAudio = hasSupportedExt ||
                    (rawMime != null && rawMime.startsWith("audio/", ignoreCase = true))
                if (!isAudio) continue

                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                val lastModMs = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                val itemUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                items.add(
                    RecordingItem(
                        uri = itemUri,
                        displayName = name,
                        dateAddedSec = lastModMs / 1000L,
                        durationMs = queryDurationMs(context, itemUri),
                        sizeBytes = size,
                        isLegacyFile = false,
                        legacyPath = null,
                        isSafDocument = true,
                        mimeType = inferMimeType(name, rawMime)
                    )
                )
            }
        } ?: throw IllegalStateException("无法读取 SAF 目录内容")

        return items.sortedByDescending { it.dateAddedSec }
    }

    private fun listDefaultRecordings(context: Context): List<RecordingItem> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val dir = File(context.getExternalFilesDir("Recordings"), "")
            if (!dir.exists()) return emptyList()
            return dir.listFiles { f -> f.isFile && hasSupportedAudioExtension(f.name) }
                ?.sortedByDescending { it.lastModified() }
                ?.map { file ->
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    RecordingItem(
                        uri = uri,
                        displayName = file.name,
                        dateAddedSec = file.lastModified() / 1000L,
                        durationMs = queryDurationMs(context, uri),
                        sizeBytes = file.length(),
                        isLegacyFile = true,
                        legacyPath = file.absolutePath,
                        isSafDocument = false,
                        mimeType = inferMimeType(file.name)
                    )
                } ?: emptyList()
        }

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
                    if (!hasSupportedAudioExtension(name) && rawMime?.startsWith("audio/", ignoreCase = true) != true) {
                        continue
                    }
                    val dateAdded = cursor.getLong(dateCol)
                    val duration = cursor.getLong(durCol)
                    val size = cursor.getLong(sizeCol)
                    items.add(
                        RecordingItem(
                            uri = uri,
                            displayName = name,
                            dateAddedSec = dateAdded,
                            durationMs = duration,
                            sizeBytes = size,
                            isLegacyFile = false,
                            isSafDocument = false,
                            mimeType = inferMimeType(name, rawMime)
                        )
                    )
                }
            }
        }
        return items
    }

    fun deleteRecording(context: Context, item: RecordingItem): Boolean {
        return when {
            item.isSafDocument -> {
                runCatching {
                    DocumentsContract.deleteDocument(context.contentResolver, item.uri)
                }.getOrDefault(false)
            }
            item.isLegacyFile && item.legacyPath != null -> {
                runCatching { File(item.legacyPath).delete() }.getOrDefault(false)
            }
            else -> {
                runCatching { context.contentResolver.delete(item.uri, null, null) > 0 }.getOrDefault(false)
            }
        }
    }

    fun renameRecording(context: Context, item: RecordingItem, newBaseNameRaw: String): Boolean {
        val rawExt = item.displayName.substringAfterLast('.', "")
            .trim()
            .lowercase(Locale.US)
            .takeIf { it.isNotBlank() && it != item.displayName.lowercase(Locale.US) }
            ?: inferFormat(item.displayName, item.mimeType).ext

        var sanitizedBase = sanitizeBaseName(newBaseNameRaw)
        val expectedSuffix = ".$rawExt"
        if (sanitizedBase.endsWith(expectedSuffix, ignoreCase = true)) {
            sanitizedBase = sanitizeBaseName(sanitizedBase.dropLast(expectedSuffix.length))
        }
        if (sanitizedBase.isBlank()) return false

        val targetDisplayName = "$sanitizedBase$expectedSuffix"
        if (targetDisplayName == item.displayName) return true

        return when {
            item.isSafDocument -> {
                if (hasSafSiblingCollision(context, item.uri, targetDisplayName)) {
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
                runCatching {
                    val oldFile = File(item.legacyPath)
                    val parent = oldFile.parentFile ?: return@runCatching false
                    val newFile = File(parent, targetDisplayName)
                    if (newFile.exists() && !targetDisplayName.equals(item.displayName, ignoreCase = true)) {
                        return@runCatching false
                    }
                    oldFile.renameTo(newFile)
                }.getOrDefault(false)
            }
            else -> {
                if (hasMediaStoreSiblingCollision(context, item.uri, targetDisplayName)) {
                    return false
                }
                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, targetDisplayName)
                }
                runCatching {
                    context.contentResolver.update(item.uri, values, null, null) > 0
                }.getOrDefault(false)
            }
        }
    }

    private fun hasSafSiblingCollision(
        context: Context,
        itemUri: Uri,
        targetDisplayName: String
    ): Boolean {
        val treeUri = ShiKePrefs.getCustomTreeUri(context) ?: return false
        val itemDocId = runCatching { DocumentsContract.getDocumentId(itemUri) }.getOrNull()
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return false
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        return runCatching {
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
                ),
                null,
                null,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val docId = if (idCol >= 0) cursor.getString(idCol) else null
                    val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                    if (name != null &&
                        name.equals(targetDisplayName, ignoreCase = true) &&
                        docId != itemDocId
                    ) {
                        return@use true
                    }
                }
                false
            } ?: false
        }.getOrDefault(false)
    }

    private fun hasMediaStoreSiblingCollision(
        context: Context,
        itemUri: Uri,
        targetDisplayName: String
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val resolver = context.contentResolver
        val itemId = runCatching { ContentUris.parseId(itemUri) }.getOrNull() ?: return false
        val relPath = runCatching {
            resolver.query(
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
        }.getOrNull() ?: return false

        return runCatching {
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.DISPLAY_NAME
                ),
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

    private fun inferMimeType(displayName: String, rawMime: String? = null): String {
        if (hasSupportedAudioExtension(displayName)) {
            return inferFormat(displayName, rawMime).mimeType
        }
        return rawMime?.takeIf { it.startsWith("audio/", ignoreCase = true) }
            ?: ArchiveFormat.M4A.mimeType
    }

    fun inferFormat(displayName: String, mimeType: String? = null): ArchiveFormat {
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US)
        return when {
            ext == "wav" || mimeType.equals(ArchiveFormat.WAV.mimeType, ignoreCase = true) ||
                mimeType.equals("audio/x-wav", ignoreCase = true) -> ArchiveFormat.WAV
            ext == "ogg" || mimeType.equals(ArchiveFormat.OGG.mimeType, ignoreCase = true) -> ArchiveFormat.OGG
            else -> ArchiveFormat.M4A
        }
    }

    private fun hasSupportedAudioExtension(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in SUPPORTED_EXTENSIONS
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
