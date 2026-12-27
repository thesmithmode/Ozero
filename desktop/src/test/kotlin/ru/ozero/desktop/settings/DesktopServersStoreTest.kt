package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopServersStoreTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `missing store is empty and invalid pairs do not create it`() {
        val file = directory.resolve("servers.json")
        val store = DesktopServersStore(file)
        assertEquals(emptyList<DesktopServer>(), store.load())
        store.updatePair("a", "b", clear = false)
        assertFalse(Files.exists(file))
    }

    @Test
    fun `pair replacement and clear persist without altering unrelated server data`() {
        val file = directory.resolve("servers.json")
        val initial = listOf(
            DesktopServer("a", "A", "entry", "vless", "uri-a", 1, pairId = "c"),
            DesktopServer("b", "B", "exit", "vless", "uri-b", 2),
            DesktopServer("c", "C", "exit", "vless", "uri-c", 3, pairId = "a"),
            DesktopServer("d", "D", "exit", "trojan", "uri-d", 4),
        )
        Files.writeString(
            file,
            """
            {"servers":[
              {"id":"a","country":"A","role":"entry","protocol":"vless","uri":"uri-a","port":1,"priority":10,"isAlive":true,"lastCheckedAt":0,"pairId":"c"},
              {"id":"b","country":"B","role":"exit","protocol":"vless","uri":"uri-b","port":2,"priority":10,"isAlive":true,"lastCheckedAt":0,"pairId":null},
              {"id":"c","country":"C","role":"exit","protocol":"vless","uri":"uri-c","port":3,"priority":10,"isAlive":true,"lastCheckedAt":0,"pairId":"a"},
              {"id":"d","country":"D","role":"exit","protocol":"trojan","uri":"uri-d","port":4,"priority":10,"isAlive":true,"lastCheckedAt":0,"pairId":null}
            ]}
            """.trimIndent(),
        )
        DesktopPrivateFiles.secureOwnedFile(file)
        val store = DesktopServersStore(file)
        store.updatePair("a", "d", clear = false)
        store.updatePair("a", "a", clear = false)
        assertEquals(initial, store.load())
        store.updatePair("a", "b", clear = false)
        val saved = listOf(
            initial[0].copy(pairId = "b"), initial[1].copy(pairId = "a"),
            initial[2].copy(pairId = null), initial[3],
        )
        assertEquals(saved, DesktopServersStore(file).load())
        store.updatePair("a", "c", clear = true)
        assertEquals(saved, store.load())
        store.updatePair("a", "b", clear = true)
        assertEquals(
            saved.map { if (it.id == "a" || it.id == "b") it.copy(pairId = null) else it },
            DesktopServersStore(file).load(),
        )
    }
}
