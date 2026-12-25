package ru.ozero.desktop.engines.gfvpn

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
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
    fun `reliable mode reserves attempts for independent IPs while fast mode follows latency`(@TempDir temp: Path) {
        val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
        val links = (1..3).map { "vless://$id@node$it.example:443?security=tls#Node$it" }
        val hosts = mapOf(
            "node1.example" to listOf("192.0.2.1"),
            "node2.example" to listOf("192.0.2.1"),
            "node3.example" to listOf("192.0.2.3"),
        )
        fun attempts(mode: String): List<String> {
            val observed = mutableListOf<String>()
            val engine = GfVpnV2Engine(
                binaries = { Path.of("/bin/true") },
                workingRoot = temp,
                maxAttempts = 2,
                latencyProbe = GfVpnLatencyProbe { node -> node.name.last().digitToInt().toLong() },
                ipv4Hosts = hosts,
                processStarter = { builder ->
                    val config = JSONObject(Files.readString(builder.directory().toPath().resolve("config.json")))
                    observed += config.getJSONArray("outbounds").getJSONObject(0)
                        .getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getString("address")
                    throw IOException("Stop before connecting")
                },
            )
            assertThrows(IllegalStateException::class.java) { engine.start(GfVpnV2Engine.configJson(links, mode)) }
            assertNull(engine.activeNode)
            assertTrue(Files.list(temp).use { it.findAny().isEmpty })
            return observed
        }
        assertEquals(listOf("192.0.2.1", "192.0.2.1"), attempts("performance"))
        assertEquals(listOf("192.0.2.1", "192.0.2.3"), attempts("reliability"))
        assertTrue(attempts("whitelist-ru").isEmpty())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `mixed ranking rotates completed failures and preserves unmeasured candidates`(@TempDir temp: Path) {
        val links = listOf("down", "reachable", "unknown", "later").map { "trojan://fixture@$it.example:443#$it" }
        val nodes = links.map(GfVpnShareLinks::parse)
        val history = GfVpnAttemptHistory()
        val engine = GfVpnV2Engine(
            binaries = { Path.of("/bin/true") },
            workingRoot = temp,
            maxAttempts = 1,
            latencyProbe = GfVpnLatencyProbe { node ->
                when (node.name) {
                    "down" -> null
                    "unknown" -> error("probe unavailable")
                    else -> 1L
                }
            },
            processStarter = { throw IOException("synthetic runtime failure") },
        ).also { it.attemptHistory = history }

        assertThrows(IllegalStateException::class.java) { engine.start(GfVpnV2Engine.configJson(links.take(3))) }

        assertEquals(nodes.drop(2) + nodes.take(2), history.prioritizeCandidates(nodes))
        assertTrue(Files.list(temp).use { it.findAny().isEmpty })
    }

    @Test
    fun `fully unreachable TCP window rotates candidates and success clears its recent failure`() {
        var time = 1L
        val history = GfVpnAttemptHistory { time }
        val nodes = (0 until 20).map { index ->
            GfVpnNode(GfVpnProtocol.TROJAN, "Node$index", "node$index.example", 443, "fixture")
        }
        val firstWindow = nodes.take(8)

        history.begin(firstWindow, GfVpnNodeSelector.AUTO, true, null).unreachable(firstWindow)

        assertEquals(nodes.drop(8) + firstWindow, history.prioritizeCandidates(nodes))
        val successful = firstWindow[4]
        history.begin(listOf(successful), GfVpnNodeSelector.AUTO, true, null).succeeded(successful, successful)
        assertEquals(successful, history.prioritizeCandidates(nodes).first())

        time += TimeUnit.MINUTES.toNanos(11)
        assertEquals(nodes, history.prioritizeCandidates(nodes))
    }

    @Test
    fun `candidate failure cache remains bounded and expires`() {
        var time = 1L
        val history = GfVpnAttemptHistory { time }
        val nodes = (0 until 5_000).map { index ->
            GfVpnNode(GfVpnProtocol.TROJAN, "Node$index", "node$index.example", 443, "fixture")
        }

        history.markUnresolved(nodes, emptySet())

        val reverse = nodes.reversed()
        assertEquals(nodes.take(904).reversed(), history.prioritizeCandidates(reverse).take(904))
        time += TimeUnit.MINUTES.toNanos(11)
        assertEquals(reverse, history.prioritizeCandidates(reverse))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `startup attempts use the reachable IP that ranked each node`(@TempDir temp: Path) {
        val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
        val hosts = (1..5).map { "node$it.example" }
        val links = hosts.map { "vless://$id@$it:443?type=tcp&security=none#$it" }
        val attempted = mutableListOf<String>()
        val good = (1..5).map { "198.51.100.$it" }
        val addresses = hosts.mapIndexed { index, host ->
            host to listOf("192.0.2.${index + 1}", good[index])
        }.toMap()
        val engine = GfVpnV2Engine(
            binaries = { Path.of("/bin/true") },
            workingRoot = temp,
            latencyProbe = GfVpnLatencyProbe { node -> if (node.host in good) 1L else null },
            ipv4Hosts = addresses,
            processStarter = { builder ->
                val config = JSONObject(Files.readString(builder.directory().toPath().resolve("config.json")))
                attempted += config.getJSONArray("outbounds").getJSONObject(0)
                    .getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getString("address")
                throw IOException("Stop after observing each actual dial address")
            },
        )
        assertThrows(IllegalStateException::class.java) { engine.start(GfVpnV2Engine.configJson(links)) }
        assertEquals(good, attempted)
        assertTrue(Files.list(temp).use { it.findAny().isEmpty })
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a new retry reaches secondary addresses instead of repeating all fastest failed IPs`(@TempDir temp: Path) {
        val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
        val hosts = (1..5).map { "node$it.example" }
        val links = hosts.map { "vless://$id@$it:443?type=tcp&security=none#$it" }
        val first = (1..5).map { "192.0.2.$it" }
        val second = (1..5).map { "198.51.100.$it" }
        val addresses = hosts.mapIndexed { index, host -> host to listOf(first[index], second[index]) }.toMap()
        val history = GfVpnAttemptHistory()
        val observed = mutableListOf<String>()
        repeat(3) {
            val engine = GfVpnV2Engine(
                binaries = { Path.of("/bin/true") },
                workingRoot = temp,
                latencyProbe = GfVpnLatencyProbe { node -> if (node.host in first) 1L else 100L },
                ipv4Hosts = addresses,
                processStarter = { builder ->
                    val config = JSONObject(Files.readString(builder.directory().toPath().resolve("config.json")))
                    observed += config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("settings")
                        .getJSONArray("vnext").getJSONObject(0).getString("address")
                    throw IOException("Synthetic full runtime handshake failed")
                },
            ).also { it.attemptHistory = history }
            assertThrows(IllegalStateException::class.java) { engine.start(GfVpnV2Engine.configJson(links)) }
            assertTrue(Files.list(temp).use { it.findAny().isEmpty })
        }
        assertEquals(first + second + first, observed)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `new runtime after failed attempts visits later candidates with the same budget`(@TempDir temp: Path) {
        val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
        val hosts = (1..13).map { "node$it.example" }
        val links = hosts.map { "vless://$id@$it:443?type=tcp&security=none#$it" }
        val addresses = hosts.mapIndexed { index, host -> host to listOf("192.0.2.${index + 1}") }.toMap()
        val observed = mutableListOf<String>()
        val history = GfVpnAttemptHistory()
        repeat(4) {
            val engine = GfVpnV2Engine(
                binaries = { Path.of("/bin/true") },
                workingRoot = temp,
                latencyProbe = GfVpnLatencyProbe { 1L },
                ipv4Hosts = addresses,
                processStarter = { builder ->
                    val config = JSONObject(Files.readString(builder.directory().toPath().resolve("config.json")))
                    observed += config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("settings")
                        .getJSONArray("vnext").getJSONObject(0).getString("address")
                    throw IOException("Synthetic transport failed")
                },
            ).also { it.attemptHistory = history }
            val before = observed.size
            assertThrows(IllegalStateException::class.java) { engine.start(GfVpnV2Engine.configJson(links)) }
            assertEquals(GfVpnV2Engine.DEFAULT_MAX_ATTEMPTS, observed.size - before)
            assertTrue(Files.list(temp).use { it.findAny().isEmpty })
        }
        assertEquals((1..13).map { "192.0.2.$it" }, observed.take(13))
        assertEquals((1..5).map { "192.0.2.$it" }, observed.takeLast(5))
    }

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
