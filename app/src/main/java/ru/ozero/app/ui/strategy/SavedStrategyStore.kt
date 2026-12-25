package ru.ozero.app.ui.strategy

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

interface SavedStrategyStore {
    fun load(): List<SavedStrategy>
    fun loadForBackup(): List<SavedStrategy> = throw IOException("Local saved-strategy backup read is unavailable")
    fun save(strategies: List<SavedStrategy>)
    fun prepareBackupWrite(strategies: List<SavedStrategy>): PreparedStrategyBackupWrite =
        throw IOException("Local saved-strategy backup snapshot is unavailable")
    fun update(transform: (List<SavedStrategy>) -> List<SavedStrategy>): List<SavedStrategy> {
        val updated = transform(load())
        save(updated)
        return updated
    }
}

class FileSavedStrategyStore(
    filesDir: File,
    fileName: String = "saved_strategies.json",
    private val maxUnpinned: Int = 40,
) : SavedStrategyStore {

    private val file = File(filesDir, fileName)
    private val backupFile = StrategyBackupFile(file, this)

    @Synchronized
    override fun update(transform: (List<SavedStrategy>) -> List<SavedStrategy>): List<SavedStrategy> =
        backupFile.writeCommitted { before ->
            val current = before?.let(::decodeOwnedUpdate).orEmpty()
            val payload = serialize(transform(current)).toByteArray(Charsets.UTF_8)
            payload to decodeOwnedUpdate(payload)
        }

    private fun decodeOwnedUpdate(bytes: ByteArray): List<SavedStrategy> = try {
        decode(decodeStrategyBackupArray(bytes), strict = true)
    } catch (_: Exception) {
        // A user edit is not explicit repair of an unreadable or malformed collection.
        throw IOException("Cannot read local saved strategy update source")
    }

    @Synchronized
    override fun load(): List<SavedStrategy> {
        if (!file.exists()) return emptyList()
        return runCatching { decode(JSONArray(file.readText()), strict = false) }.getOrDefault(emptyList())
    }

    @Synchronized
    override fun loadForBackup(): List<SavedStrategy> =
        readStrategyBackupArray(file)?.let { decode(it, strict = true) }.orEmpty()

    private fun decode(array: JSONArray, strict: Boolean): List<SavedStrategy> =
        (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            if (strict) {
                require(o.opt("id") is String && o.opt("command") is String)
                require(!o.has("name") || o.isNull("name") || o.opt("name") is String)
                require(!o.has("isPinned") || o.opt("isPinned") is Boolean)
            }
            SavedStrategy(
                id = o.getString("id"),
                command = o.getString("command"),
                name = o.optString("name").takeIf { it.isNotBlank() && (!strict || !o.isNull("name")) },
                isPinned = o.optBoolean("isPinned", false),
                addedAt = o.optLong("addedAt", 0L),
                lastVerifiedAtMs = o.optLong("lastVerifiedAtMs", 0L),
                bestNetworks = o.optJSONArray("bestNetworks")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }.toSet()
                } ?: emptySet(),
            )
        }

    @Synchronized
    override fun save(strategies: List<SavedStrategy>) {
        val payload = serialize(strategies)
        backupFile.markInteractiveWrite()
        runCatching { file.writeText(payload) }
    }

    override fun prepareBackupWrite(strategies: List<SavedStrategy>): PreparedStrategyBackupWrite =
        backupFile.prepare(serialize(strategies).toByteArray(Charsets.UTF_8))

    private fun serialize(strategies: List<SavedStrategy>): String {
        val trimmed = trimToLimit(strategies)
        val array = JSONArray()
        trimmed.forEach { s ->
            array.put(
                JSONObject()
                    .put("id", s.id)
                    .put("command", s.command)
                    .put("name", s.name ?: "")
                    .put("isPinned", s.isPinned)
                    .put("addedAt", s.addedAt)
                    .put("lastVerifiedAtMs", s.lastVerifiedAtMs)
                    .put("bestNetworks", JSONArray(s.bestNetworks.toList())),
            )
        }
        return array.toString()
    }

    private fun trimToLimit(strategies: List<SavedStrategy>): List<SavedStrategy> {
        val pinned = strategies.filter { it.isPinned }
        val unpinned = strategies.filter { !it.isPinned }
        val trimmedUnpinned = if (unpinned.size > maxUnpinned) {
            unpinned.sortedBy { it.addedAt }.drop(unpinned.size - maxUnpinned)
        } else {
            unpinned
        }
        return pinned + trimmedUnpinned
    }
}

fun SavedStrategyStore.add(command: String): List<SavedStrategy> = update { existing ->
    if (existing.any { it.command == command }) {
        existing
    } else {
        existing + SavedStrategy(id = UUID.randomUUID().toString(), command = command)
    }
}

fun SavedStrategyStore.pin(id: String): List<SavedStrategy> = update { list ->
    list.map { if (it.id == id) it.copy(isPinned = true) else it }
}

fun SavedStrategyStore.unpin(id: String): List<SavedStrategy> = update { list ->
    list.map { if (it.id == id) it.copy(isPinned = false) else it }
}

fun SavedStrategyStore.rename(id: String, name: String): List<SavedStrategy> = update { list ->
    list.map { if (it.id == id) it.copy(name = name.takeIf { it.isNotBlank() }) else it }
}

fun SavedStrategyStore.delete(id: String): List<SavedStrategy> = update { list ->
    list.filter { it.id != id }
}

fun SavedStrategyStore.markVerified(commands: Set<String>, nowMs: Long): List<SavedStrategy> = update { list ->
    list.map { s -> if (commands.contains(s.command)) s.copy(lastVerifiedAtMs = nowMs) else s }
}

fun SavedStrategyStore.addWithName(name: String, command: String): List<SavedStrategy> = update { existing ->
    if (existing.any { it.command == command }) {
        existing
    } else {
        existing + SavedStrategy(
            id = UUID.randomUUID().toString(),
            command = command,
            name = name.takeIf { it.isNotBlank() },
        )
    }
}

fun SavedStrategyStore.editStrategy(id: String, name: String, command: String): List<SavedStrategy> = update { list ->
    list.map { if (it.id == id) it.copy(name = name.takeIf { it.isNotBlank() }, command = command.trim()) else it }
}

fun SavedStrategyStore.markBestOnNetwork(
    commands: Set<String>,
    networkId: String,
): List<SavedStrategy> = update { list ->
    list.map { s ->
        if (commands.contains(s.command)) s.copy(bestNetworks = s.bestNetworks + networkId) else s
    }
}
