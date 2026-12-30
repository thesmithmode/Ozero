package ru.ozero.desktop.settings

import java.util.UUID
import org.json.JSONArray
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopArguments
import ru.ozero.enginescore.ByeDpiSavedStrategies
import ru.ozero.enginescore.ByeDpiSavedStrategy

data class DesktopSavedByeDpiStrategy(
    val id: String,
    val name: String,
    val args: String,
    val pinned: Boolean,
    val addedAtMillis: Long,
)

internal object DesktopSavedByeDpiStrategies {
    const val MAX_ENTRIES = ByeDpiSavedStrategies.MAX_ENTRIES

    fun validate(entries: List<DesktopSavedByeDpiStrategy>): List<DesktopSavedByeDpiStrategy> {
        ByeDpiSavedStrategies.validate(entries.map { it.toPortable() })
        return entries
    }

    fun edit(
        entries: List<DesktopSavedByeDpiStrategy>,
        id: String?,
        name: String,
        command: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<DesktopSavedByeDpiStrategy> {
        val args = ByeDpiDesktopArguments.parse(command)?.joinToString(" ")
            ?: throw IllegalArgumentException("Unsupported ByeDPI arguments")
        val current = id?.let { selected -> entries.single { it.id == selected } }
        val entry = current?.copy(name = name.trim(), args = args) ?: DesktopSavedByeDpiStrategy(
            UUID.randomUUID().toString(), name.trim(), args, pinned = false, addedAtMillis = nowMillis,
        )
        return validate(if (current == null) entries + entry else entries.map { if (it.id == id) entry else it })
    }

    fun encode(entries: List<DesktopSavedByeDpiStrategy>): JSONArray =
        ByeDpiSavedStrategies.encode(entries.map { it.toPortable() })

    fun decode(array: JSONArray): List<DesktopSavedByeDpiStrategy> =
        ByeDpiSavedStrategies.decode(array).map {
            DesktopSavedByeDpiStrategy(it.id, it.name, it.args, it.pinned, it.addedAtMillis)
        }

    private fun DesktopSavedByeDpiStrategy.toPortable() =
        ByeDpiSavedStrategy(id, name, args, pinned, addedAtMillis)
}
