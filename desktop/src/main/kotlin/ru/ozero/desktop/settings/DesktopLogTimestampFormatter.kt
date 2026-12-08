package ru.ozero.desktop.settings

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object DesktopLogTimestampFormatter {
    fun format(
        timestamp: Instant,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(Locale.Category.FORMAT),
    ): String = runCatching {
        timestamp.atZone(zoneId).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", locale))
    }.getOrDefault(timestamp.toString())

    fun format(
        timestamp: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(Locale.Category.FORMAT),
    ): String = runCatching {
        format(Instant.parse(timestamp), zoneId, locale)
    }.getOrDefault(timestamp)
}
