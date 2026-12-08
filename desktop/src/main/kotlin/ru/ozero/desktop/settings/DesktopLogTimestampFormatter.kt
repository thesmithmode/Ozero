package ru.ozero.desktop.settings

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal object DesktopLogTimestampFormatter {
    private val displayFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun format(timestamp: String, zoneId: ZoneId = ZoneId.systemDefault()): String =
        runCatching { Instant.parse(timestamp).atZone(zoneId).format(displayFormat) }.getOrDefault(timestamp)
}
