package com.shike.rec

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 纯 Kotlin 录音文件名规范化、格式推断与扩展名判定工具（便于 JVM 单元测试）。
 */
internal object RecordingFileNaming {
    private val SUPPORTED_EXTENSIONS = setOf("m4a", "wav", "ogg")
    private val INVALID_FILENAME_CHARS = Regex("[\\u0000-\\u001F\\u007F\\\\/:*?\"<>|]")

    fun sanitizeBaseName(raw: String): String {
        return raw
            .replace(INVALID_FILENAME_CHARS, "_")
            .trim()
            .trimStart('.')
            .trim()
    }

    fun buildFileName(
        format: ArchiveFormat,
        customBaseName: String?,
        nowDate: Date = Date()
    ): String {
        if (customBaseName.isNullOrBlank()) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(nowDate)
            return "ShiKe_${stamp}.${format.ext}"
        }
        val expectedSuffix = ".${format.ext}"
        var sanitized = sanitizeBaseName(customBaseName)
        if (sanitized.endsWith(expectedSuffix, ignoreCase = true)) {
            sanitized = sanitizeBaseName(sanitized.dropLast(expectedSuffix.length))
        }
        if (sanitized.isBlank()) {
            sanitized = "ShiKe_${nowDate.time}"
        }
        return "$sanitized$expectedSuffix"
    }

    fun resolveRenameTargetDisplayName(
        currentDisplayName: String,
        mimeType: String?,
        newBaseNameRaw: String
    ): String? {
        val rawExt = currentDisplayName.substringAfterLast('.', "")
            .trim()
            .lowercase(Locale.US)
            .takeIf { it.isNotBlank() && it != currentDisplayName.lowercase(Locale.US) }
            ?: inferFormat(currentDisplayName, mimeType).ext

        var sanitizedBase = sanitizeBaseName(newBaseNameRaw)
        val expectedSuffix = ".$rawExt"
        if (sanitizedBase.endsWith(expectedSuffix, ignoreCase = true)) {
            sanitizedBase = sanitizeBaseName(sanitizedBase.dropLast(expectedSuffix.length))
        }
        if (sanitizedBase.isBlank()) return null

        return "$sanitizedBase$expectedSuffix"
    }

    fun inferMimeType(displayName: String, rawMime: String? = null): String {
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

    fun hasSupportedAudioExtension(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in SUPPORTED_EXTENSIONS
    }
}
