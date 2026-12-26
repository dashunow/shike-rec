package com.shike.rec

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object RecordingsRowMapper {

    fun mapItems(
        items: List<RecordingItem>,
        locale: Locale = Locale.getDefault()
    ): List<RecordingRowModel> {
        val dateFormat = SimpleDateFormat("MM-dd HH:mm", locale)
        return items.map { item -> buildRowModel(item, dateFormat, locale) }
    }

    fun buildRowModel(
        item: RecordingItem,
        dateFormat: SimpleDateFormat,
        locale: Locale = Locale.getDefault()
    ): RecordingRowModel {
        val format = RecordingStorage.inferFormat(item.displayName, item.mimeType)
        val isRefined = item.displayName.contains("_精修")
        val shortExt = RecordingSpecCatalog.conciseFormatLabel(format)
        val badgeText = if (isRefined) "精修 · $shortExt" else shortExt
        val formattedDate = dateFormat.format(Date(item.dateAddedSec * 1000L))
        val durText = if (item.durationMs > 0L) {
            PorcelainFormatters.formatShortDuration(item.durationMs)
        } else {
            "--:--"
        }
        val sizeText = PorcelainFormatters.formatConciseSize(item.sizeBytes)
        return RecordingRowModel(
            item = item,
            formattedDate = formattedDate,
            searchDateLower = formattedDate.lowercase(locale),
            searchNameLower = item.displayName.lowercase(locale),
            baseDurationText = durText,
            metaText = "$formattedDate · $durText · $sizeText",
            badgeText = badgeText,
            isRefined = isRefined
        )
    }

    fun filterRows(
        models: List<RecordingRowModel>,
        rawQuery: String,
        locale: Locale = Locale.getDefault()
    ): List<RecordingRowModel> {
        val query = rawQuery.trim().lowercase(locale)
        if (query.isEmpty()) return models
        return models.filter { model ->
            model.searchNameLower.contains(query) || model.searchDateLower.contains(query)
        }
    }
}
