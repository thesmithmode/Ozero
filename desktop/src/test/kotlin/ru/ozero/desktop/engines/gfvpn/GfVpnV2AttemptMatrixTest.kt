package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class GfVpnV2AttemptMatrixTest {
    @Test
    @EnabledOnOs(OS.LINUX)
    fun `failed attempts alternate selected hosts and clean each private config before retry`(@TempDir temp: Path) {
        val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
        val links = listOf(
            "vless://$id@alpha.example:443?type=tcp&security=none#DE-one",
            "vless://$id@beta.example:443?type=tcp&security=none#DE-two",
            "vless://$id@gamma.example:443?type=tcp&security=none#US-three",
        )
        val attempts = mutableListOf<String>()
        val directories = mutableListOf<Path>()
        val engine = GfVpnV2Engine(
            binaries = { Path.of("/bin/true") },
            workingRoot = temp,
            latencyProbe = GfVpnLatencyProbe { 1L },
            ipv4Hosts = mapOf(
                "alpha.example" to listOf("192.0.2.1", "192.0.2.2"),
                "beta.example" to listOf("198.51.100.1"),
                "gamma.example" to listOf("203.0.113.1"),
            ),
            maxAttempts = 3,
            processStarter = { builder ->
                val dir = builder.directory().toPath()
                directories.add(dir)
                val config = JSONObject(Files.readString(dir.resolve("config.json")))
                val outbound = config.getJSONArray("outbounds").getJSONObject(0)
                val destination = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
                attempts += destination.getString("address")
                throw IOException("private diagnostic $id")
            },
        )
        val config = GfVpnV2Engine.configJson(links + links.first() + "invalid", "country:DE")
        repeat(2) { round ->
            val failure = assertThrows(IllegalStateException::class.java) { engine.start(config) }
            assertEquals("Не удалось подключиться к серверу gfVPN: ошибка запуска runtime", failure.message)
            assertNull(failure.cause)
            assertNull(engine.activeNode)
            assertEquals(List(round + 1) { listOf("192.0.2.1", "198.51.100.1", "192.0.2.2") }.flatten(), attempts)
            assertTrue(directories.none { Files.exists(it) })
            assertTrue(Files.list(temp).use { it.findAny().isEmpty })
        }
    }
}
