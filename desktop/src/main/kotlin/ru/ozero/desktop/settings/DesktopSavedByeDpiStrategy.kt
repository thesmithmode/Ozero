package ru.ozero.desktop.settings

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopArguments

data class DesktopSavedByeDpiStrategy(
    val id: String,
    val name: String,
    val args: String,
    val pinned: Boolean,
    val addedAtMillis: Long,
)

internal object DesktopSavedByeDpiStrategies {
    const val MAX_ENTRIES = 64
    private const val MAX_NAME_LENGTH = 80

    fun validate(entries: List<DesktopSavedByeDpiStrategy>): List<DesktopSavedByeDpiStrategy> {
        require(entries.size <= MAX_ENTRIES) { "Too many saved ByeDPI strategies" }
        require(entries.map { it.id }.distinct().size == entries.size)
        require(entries.map { it.args }.distinct().size == entries.size)
        entries.forEach { entry ->
            require(UUID.fromString(entry.id).toString() == entry.id)
            require(entry.name.length <= MAX_NAME_LENGTH && entry.name.none(Char::isISOControl))
            require(entry.name == entry.name.trim() && entry.addedAtMillis > 0)
            require(ByeDpiDesktopArguments.parseSavedCommand(entry.args)?.joinToString(" ") == entry.args)
        }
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

    fun encode(entries: List<DesktopSavedByeDpiStrategy>): JSONArray = JSONArray(
        validate(entries).map {
            JSONObject().put("id", it.id).put("name", it.name).put("args", it.args)
                .put("pinned", it.pinned).put("addedAt", it.addedAtMillis)
        }
    )

    fun decode(array: JSONArray): List<DesktopSavedByeDpiStrategy> {
        require(array.length() <= MAX_ENTRIES)
        return validate(
            (0 until array.length()).map { index ->
                val row = array.getJSONObject(index)
                require(row.keys().asSequence().toSet() == setOf("id", "name", "args", "pinned", "addedAt"))
                val timestamp = row.get("addedAt")
                require(timestamp is Long || timestamp is Int)
                DesktopSavedByeDpiStrategy(
                    row.get("id") as String, row.get("name") as String, row.get("args") as String,
                    row.get("pinned") as Boolean, (timestamp as Number).toLong(),
                )
            }
        )
    }
}
