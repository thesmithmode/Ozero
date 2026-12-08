package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.fptn.FptnDesktopServer

class FptnDesktopServerSelectionTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `server id is stable and does not persist server text`() {
        val server = server("North", "north.example", 443)

        val id = FptnDesktopServerSelection.serverId(server)

        assertEquals(id, FptnDesktopServerSelection.serverId(server))
        assertTrue(id.matches(Regex("fptn-[a-f0-9]{64}")))
        assertFalse(id.contains(server.name))
        assertFalse(id.contains(server.host))
        assertEquals(id, FptnDesktopServerSelection.serverId(server.copy(name = "Changed", countryCode = "CA")))
        assertNotEquals(id, FptnDesktopServerSelection.serverId(server.copy(host = "south.example")))
    }

    @Test
    fun `selection resolves valid id and falls back for missing or stale id`() {
        val first = server("North", "north.example", 443)
        val second = server("South", "south.example", 8443)
        val secondId = FptnDesktopServerSelection.serverId(second)

        assertEquals(
            FptnServerSelectionResolution(second, secondId),
            FptnDesktopServerSelection.resolve(secondId, listOf(first, second)),
        )
        assertEquals(
            FptnServerSelectionResolution(first, FptnDesktopServerSelection.serverId(first)),
            FptnDesktopServerSelection.resolve(null, listOf(first, second)),
        )
        assertEquals(
            FptnServerSelectionResolution(first, FptnDesktopServerSelection.serverId(first)),
            FptnDesktopServerSelection.resolve("fptn-${"0".repeat(64)}", listOf(first, second)),
        )
        assertEquals(
            FptnServerSelectionResolution(null, null),
            FptnDesktopServerSelection.resolve(secondId, emptyList()),
        )
    }

    @Test
    fun `preferences store only the opaque selection id`() {
        val server = server("Private label", "private.example", 443)
        val id = FptnDesktopServerSelection.serverId(server)
        val file = directory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(file)

        store.save(DesktopUserPreferences(fptnServerId = id))

        val contents = Files.readString(file)
        assertTrue(contents.contains("fptnServerId=$id"))
        assertFalse(contents.contains(server.name))
        assertFalse(contents.contains(server.host))
        assertEquals(id, store.load().fptnServerId)
    }

    private fun server(name: String, host: String, port: Int) =
        FptnDesktopServer(name, host, port, "fingerprint-$name", "US")
}
