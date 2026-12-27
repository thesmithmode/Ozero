package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.json.JSONArray
import org.json.JSONObject

internal data class DesktopServer(
    val id: String,
    val country: String,
    val role: String,
    val protocol: String,
    val uri: String,
    val port: Int,
    val priority: Int = 10,
    val isAlive: Boolean = true,
    val lastCheckedAt: Long = 0,
    val pairId: String? = null,
)

internal class DesktopServersStore(file: Path = DesktopPaths.current.servers()) {
    private val path = file.toAbsolutePath().normalize()

    fun load(): List<DesktopServer> = synchronized(lock) {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return@synchronized emptyList()
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw IOException("Invalid servers file")
        DesktopPrivateFiles.requirePrivateOwnedFile(path)
        val data = Files.readString(path)
        val array = JSONObject(data).getJSONArray("servers")
        val servers = (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            DesktopServer(
                item.getString("id"), item.getString("country"), item.getString("role"),
                item.getString("protocol"), item.getString("uri"), item.getInt("port"),
                item.getInt("priority"), item.getBoolean("isAlive"), item.getLong("lastCheckedAt"),
                if (item.isNull("pairId")) null else item.getString("pairId"),
            )
        }
        require(servers.map { it.id }.distinct().size == servers.size)
        servers.sortedWith(compareBy<DesktopServer> { it.priority }.thenByDescending { it.lastCheckedAt })
    }

    fun updatePair(entryId: String, exitId: String, clear: Boolean) = synchronized(lock) {
        if (entryId == exitId) return@synchronized
        val servers = load().toMutableList()
        val entry = servers.find { it.id == entryId } ?: return@synchronized
        val exit = servers.find { it.id == exitId } ?: return@synchronized
        if (clear) {
            if (entry.pairId != exitId || exit.pairId != entryId) return@synchronized
            servers.replaceAll { server ->
                if (server.id == entryId || server.id == exitId) server.copy(pairId = null) else server
            }
        } else {
            if (entry.protocol != "vless" || exit.protocol != "vless") return@synchronized
            clearPreviousPairs(servers, entry, exit, entryId, exitId)
            servers.replaceAll { server ->
                when (server.id) {
                    entryId -> entry.copy(role = "entry", pairId = exitId)
                    exitId -> exit.copy(role = "exit", pairId = entryId)
                    else -> server
                }
            }
        }
        write(servers)
    }

    private fun write(servers: List<DesktopServer>) {
        val array = JSONArray()
        servers.forEach { server ->
            array.put(
                JSONObject().put("id", server.id).put("country", server.country)
                    .put("role", server.role).put("protocol", server.protocol).put("uri", server.uri)
                    .put("port", server.port).put("priority", server.priority).put("isAlive", server.isAlive)
                    .put("lastCheckedAt", server.lastCheckedAt).put("pairId", server.pairId ?: JSONObject.NULL),
            )
        }
        val parent = requireNotNull(path.parent)
        Files.createDirectories(parent)
        DesktopPrivateFiles.restrictOwnedDirectory(parent)
        val temporary = DesktopPrivateFiles.temporary(parent, ".ozero-servers-", ".tmp")
        try {
            DesktopPrivateFiles.secureOwnedFile(temporary)
            Files.writeString(temporary, JSONObject().put("servers", array).toString())
            Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
            DesktopPrivateFiles.requirePrivateOwnedFile(path)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private companion object {
        val lock = Any()
    }
}

private fun clearPreviousPairs(
    servers: MutableList<DesktopServer>,
    entry: DesktopServer,
    exit: DesktopServer,
    entryId: String,
    exitId: String,
) {
    for (server in listOf(entry, exit)) {
        val oldId = server.pairId ?: continue
        if (oldId == entryId || oldId == exitId) continue
        servers.replaceAll { old ->
            if (old.id == oldId && old.pairId == server.id) old.copy(pairId = null) else old
        }
    }
}
