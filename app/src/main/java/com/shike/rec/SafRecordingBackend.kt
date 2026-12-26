package com.shike.rec

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract

/**
 * SAF (Storage Access Framework) 自定义目录读写与碰撞检测后端。
 */
internal object SafRecordingBackend {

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

    fun createSafPendingRecording(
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

    fun listSafRecordings(
        context: Context,
        durationResolver: (uri: Uri, dateAddedSec: Long, sizeBytes: Long) -> Long
    ): List<RecordingItem> {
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
                val hasSupportedExt = RecordingFileNaming.hasSupportedAudioExtension(name)
                val isAudio = hasSupportedExt ||
                    (rawMime != null && rawMime.startsWith("audio/", ignoreCase = true))
                if (!isAudio) continue

                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                val lastModMs = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                val dateAddedSec = lastModMs / 1000L
                val itemUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                items.add(
                    RecordingItem(
                        uri = itemUri,
                        displayName = name,
                        dateAddedSec = dateAddedSec,
                        durationMs = durationResolver(itemUri, dateAddedSec, size),
                        sizeBytes = size,
                        isLegacyFile = false,
                        legacyPath = null,
                        isSafDocument = true,
                        mimeType = RecordingFileNaming.inferMimeType(name, rawMime)
                    )
                )
            }
        } ?: throw IllegalStateException("无法读取 SAF 目录内容")

        return items.sortedByDescending { it.dateAddedSec }
    }

    fun hasSafSiblingCollision(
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
}
