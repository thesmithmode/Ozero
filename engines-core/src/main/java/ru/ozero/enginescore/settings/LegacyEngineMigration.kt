package ru.ozero.enginescore.settings

/** Recognizes removed engine selections in old preferences and backups. */
object LegacyEngineMigration {
    private val retired = setOf("MASTERDNS", "TGWSS", "TELEGRAM WSS")

    fun isRemoved(id: String?): Boolean = id?.trim()?.uppercase().orEmpty() in retired

    /** An empty migrated Auto list must not silently grant consent to the default engines. */
    fun removedSelection(manual: String?, priority: String?): Boolean =
        isRemoved(manual) || (manual.isNullOrBlank() && priority != null && cleanPriority(priority) == null)

    fun cleanPriority(priority: String): String? {
        val entries = priority.split(",")
        if (entries.none(::isRemoved)) return priority
        return entries.filterNot(::isRemoved).takeIf { it.any(String::isNotBlank) }?.joinToString(",")
    }
}
