package ru.ozero.desktop.settings

internal data class DesktopLogEntry(
    val source: String,
    val timestamp: String,
    val level: DesktopLogStore.Level,
    val component: String,
    val message: String,
)

internal object DesktopLogFilter {
    const val ALL = "Все"

    fun levelFilterLabel(level: String, languageTag: String = "ru"): String = when (level) {
        ALL -> DesktopStrings.get("stats_traffic_all_engines", languageTag)
        "INFO" -> DesktopStrings.get("desktop_logs_info", languageTag)
        "WARN" -> DesktopStrings.get("desktop_logs_warn", languageTag)
        "ERROR" -> DesktopStrings.get("desktop_logs_error", languageTag)
        else -> level
    }

    fun levelLabel(level: DesktopLogStore.Level, languageTag: String = "ru"): String =
        levelFilterLabel(level.name, languageTag)

    private val linePattern = Regex("^(\\S+)\\s+(INFO|WARN|ERROR)\\s+\\[([^]]+)](?:\\s(.*))?$")

    fun parse(line: String): DesktopLogEntry? {
        val sanitizedLine = DesktopLogStore.sanitizeForDisplay(line)
        val match = linePattern.matchEntire(sanitizedLine) ?: return null
        val level = runCatching { DesktopLogStore.Level.valueOf(match.groupValues[2]) }.getOrNull() ?: return null
        return DesktopLogEntry(
            source = sanitizedLine,
            timestamp = match.groupValues[1],
            level = level,
            component = match.groupValues[3],
            message = match.groupValues[4],
        )
    }

    fun components(lines: List<String>): List<String> = buildList {
        add(ALL)
        lines.mapNotNull(::parse)
            .map(DesktopLogEntry::component)
            .distinct()
            .sorted()
            .forEach(::add)
    }

    fun filter(lines: List<String>, component: String, minimumLevel: String): List<DesktopLogEntry> {
        val minSeverity = severity(minimumLevel)
        return lines.mapNotNull(::parse).filter { entry ->
            (component == ALL || entry.component == component) &&
                (minSeverity == null || severity(entry.level.name)?.let { it >= minSeverity } == true)
        }
    }

    private fun severity(level: String): Int? = when (level) {
        "INFO" -> 1
        "WARN" -> 2
        "ERROR" -> 3
        else -> null
    }
}
