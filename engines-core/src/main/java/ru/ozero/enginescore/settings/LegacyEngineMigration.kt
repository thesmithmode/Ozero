package ru.ozero.enginescore.settings

import ru.ozero.enginescore.EngineId

/** Recognizes removed engine selections in old preferences and backups. */
object LegacyEngineMigration {
    private val retired = setOf("MASTERDNS", "TGWSS", "TELEGRAM WSS")

    fun isRemoved(id: String?): Boolean = id?.trim()?.uppercase().orEmpty() in retired

    /** An empty migrated Auto list must not silently grant consent to the default engines. */
    fun removedSelection(manual: String?, priority: String?, operaEnabled: Boolean = true): Boolean {
        if (isRemoved(manual)) return true
        if (priority == null || EngineId.entries.any { it.name == manual }) return false
        val names = priority.split(",").map(String::trim)
        return names.any(::isRemoved) &&
            EngineId.entries.none { engine ->
                engine.name in names && (engine != EngineId.OPERA || operaEnabled)
            }
    }

    fun cleanPriority(priority: String): String? {
        val entries = priority.split(",")
        if (entries.none(::isRemoved)) return priority
        return entries.filterNot(::isRemoved).takeIf { it.any(String::isNotBlank) }?.joinToString(",")
    }
}
