package com.shike.rec

import android.content.Context
import androidx.annotation.RawRes

enum class LegalDocType(
    val title: String,
    @RawRes val rawResId: Int
) {
    TERMS_OF_USE("用户协议", R.raw.legal_terms_of_use),
    PRIVACY_OFFLINE("本地隐私与权限说明", R.raw.legal_privacy_offline),
    OPEN_SOURCE_NOTICES("开源组件许可", R.raw.legal_open_source_notices)
}

object LegalDocs {
    const val COPYRIGHT_HOLDER = "DashuNOW"
    const val COPYRIGHT_NOTICE = "Copyright © 2026 DashuNOW"
    const val PROJECT_LICENSE = "Apache License 2.0"
    const val PROJECT_HOMEPAGE_URL = "https://github.com/DashuNOW/shike-rec"
    const val PROJECT_HOMEPAGE_DISPLAY = "github.com/DashuNOW/shike-rec"

    fun loadDocumentText(context: Context, type: LegalDocType): String {
        return runCatching {
            context.resources.openRawResource(type.rawResId)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        }.getOrDefault("")
    }
}
