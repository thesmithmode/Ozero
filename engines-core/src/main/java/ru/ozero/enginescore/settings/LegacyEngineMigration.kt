package ru.ozero.enginescore.settings

/** Recognizes removed engine selections in old preferences and backups. */
object LegacyEngineMigration {
    fun isRemoved(id: String?): Boolean = id?.trim()?.equals("MASTERDNS", ignoreCase = true) == true

    fun cleanPriority(priority: String): String? {
        val entries = priority.split(",")
        if (entries.none(::isRemoved)) return priority
        return entries.filterNot(::isRemoved).joinToString(",").takeIf { it.isNotBlank() }
    }
}
