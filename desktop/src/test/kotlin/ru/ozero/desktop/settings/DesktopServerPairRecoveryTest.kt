package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopServerPairRecoveryTest {
    @TempDir
    lateinit var directory: Path

    private fun row(id: String, pair: String?, protocol: String = "vless"): JSONObject = JSONObject()
        .put("id", id).put("country", "GB").put("role", "entry").put("protocol", protocol)
        .put("uri", "test-node-$id").put("port", 443).put("priority", 10)
        .put("isAlive", true).put("lastCheckedAt", 1L).put("pairId", pair ?: JSONObject.NULL)

    private fun write(vararg rows: JSONObject): Path {
        val path = directory.resolve("servers.json")
        Files.writeString(path, JSONObject().put("servers", JSONArray(rows.toList())).toString())
        DesktopPrivateFiles.secureOwnedFile(path)
        return path
    }

    @Test
    fun `repair preserves unrelated reciprocal pairs and clearing a stale half is a no-op`() {
        val file = write(row("a", "c"), row("b", "d"), row("c", "e"), row("d", "b"), row("e", "c"))
        val store = DesktopServersStore(file)
        val before = Files.readAllBytes(file)
        store.updatePair("a", "c", clear = true)
        assertArrayEquals(before, Files.readAllBytes(file))
        store.updatePair("a", "b", clear = false)
        val expected = mapOf("a" to "b", "b" to "a", "c" to "e", "d" to null, "e" to "c")
        assertEquals(expected, DesktopServersStore(file).load().associate { it.id to it.pairId })
        store.updatePair("a", "b", clear = false)
        assertEquals(expected, DesktopServersStore(file).load().associate { it.id to it.pairId })
    }

    @Test
    fun `unknown endpoint or incompatible entry cannot rewrite valid data and duplicate IDs fail before update`() {
        val file = write(row("a", null), row("b", null, protocol = "trojan"))
        val before = Files.readAllBytes(file)
        val store = DesktopServersStore(file)
        store.updatePair("a", "missing", clear = false)
        store.updatePair("b", "a", clear = false)
        assertArrayEquals(before, Files.readAllBytes(file))
        write(row("a", null), row("a", null))
        val duplicate = Files.readAllBytes(file)
        assertThrows(IllegalArgumentException::class.java) { store.updatePair("a", "b", clear = false) }
        assertArrayEquals(duplicate, Files.readAllBytes(file))
    }

    @Test
    fun `a misplaced server directory is not replaced on update`() {
        val folder = Files.createDirectory(directory.resolve("servers.json"))
        val existing = Files.writeString(folder.resolve("keep"), "unchanged")
        assertThrows(IOException::class.java) { DesktopServersStore(folder).updatePair("a", "b", clear = false) }
        assertEquals("unchanged", Files.readString(existing))
    }
}
