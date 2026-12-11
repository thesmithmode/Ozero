package ru.ozero.desktop.engines.byedpi

import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CompletableFuture
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ByeDpiDesktopEngineAdmissionTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `host filter modes append only validated normalized entries`() {
        val launchedArguments = mutableListOf<List<String>>()
        val processes = ArrayDeque((1..3).map { FakeProcess() })
        val engine = engine { _, _, arguments ->
            launchedArguments += arguments
            processes.removeFirst()
        }
        val cases = listOf(
            "WHITELIST" to listOf("-H:Example.com other.example"),
            "BLACKLIST" to listOf("-H:Example.com other.example", "-An"),
            "DISABLED" to emptyList(),
        )

        cases.forEach { (mode, expected) ->
            val config = JSONObject()
                .put("socksPort", 0)
                .put("hostsMode", mode)
                .put("hosts", JSONArray().put(" Example.com ").put("other.example").put("Example.com"))
            val session = engine.start(config.toString())

            assertEquals(24_001, session.port)
            session.close()
            assertEquals(expected, launchedArguments.last().takeLast(expected.size))
            if (expected.isEmpty()) assertFalse(launchedArguments.last().any { it.startsWith("-H:") })
        }
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
    }

    @Test
    fun `invalid config fields and host entries are rejected before process launch`() {
        var launches = 0
        val engine = engine { _, _, _ ->
            launches++
            FakeProcess()
        }
        val invalidConfigs = listOf(
            JSONObject().put("unexpected", true),
            JSONObject().put("socksPort", 1.5),
            JSONObject().put("hostsMode", "allow"),
            JSONObject().put("hosts", "example.org"),
            JSONObject().put("hosts", JSONArray().put("-bad.example")),
            JSONObject().put("hosts", JSONArray().put("bad..example")),
        )

        invalidConfigs.forEach { config ->
            assertThrows(IllegalArgumentException::class.java) { engine.start(config.toString()) }
        }

        assertEquals(0, launches)
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
    }

    @Test
    fun `malformed and wrongly typed config values are rejected before process launch`() {
        var launches = 0
        val engine = engine { _, _, _ ->
            launches++
            FakeProcess()
        }
        val invalidConfigs = listOf(
            "{",
            JSONObject().put("args", 7),
            JSONObject().put("args", "--not-a-supported-option"),
            JSONObject().put("socksPort", "1080"),
            JSONObject().put("socksPort", 70_000),
            JSONObject().put("hostsMode", 1),
            JSONObject().put("hosts", JSONArray().put(42)),
            JSONObject().put("hosts", JSONArray().put(" ")),
        )

        invalidConfigs.forEach { config ->
            val source = config as? String ?: config.toString()
            assertThrows(IllegalArgumentException::class.java) { engine.start(source) }
        }

        assertEquals(0, launches)
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
    }

    @Test
    fun `capability rejection records its reason and does not launch`() {
        var launches = 0
        val engine = engine { _, _, _ ->
            launches++
            FakeProcess()
        }.also {
            it.availabilityProvider = {
                ByeDpiDesktopCapabilities(false, false, false, "platform unavailable")
            }
        }

        val failure = assertThrows(IllegalStateException::class.java) {
            engine.start("{}")
        }

        assertEquals("platform unavailable", failure.message)
        assertEquals(ByeDpiDesktopEngine.State.Failed("platform unavailable"), engine.state())
        assertEquals(0, launches)
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
    }

    @Test
    fun `fixed occupied SOCKS port is rejected without launching a child`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { occupied ->
            var launches = 0
            val engine = engine { _, _, _ ->
                launches++
                FakeProcess()
            }

            val failure = assertThrows(IllegalStateException::class.java) {
                engine.start(JSONObject().put("socksPort", occupied.localPort).toString())
            }

            assertTrue(failure.message.orEmpty().contains("SOCKS port is unavailable"))
            assertEquals(0, launches)
            assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
        }
    }

    @Test
    fun `occupied port launch failure includes a safe actionable port message`() {
        val engine = engine { _, _, _ -> throw IllegalStateException("The ByeDPI SOCKS port is already in use") }

        val failure = assertThrows(IllegalStateException::class.java) {
            engine.start(JSONObject().put("socksPort", 0).toString())
        }

        assertTrue(failure.message.orEmpty().contains("Порт SOCKS для ByeDPI (24001) уже занят"))
        assertFalse(failure.message.orEmpty().contains("The ByeDPI SOCKS port"))
        assertEquals(ByeDpiDesktopEngine.State.Failed(failure.message.orEmpty()), engine.state())
    }

    private fun engine(launcher: ByeDpiProcessLauncher): ByeDpiDesktopEngine {
        val executable = Files.createTempFile(directory, "ciadpi-", ".bin")
        if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            Files.setPosixFilePermissions(
                executable,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
            )
        }
        return ByeDpiDesktopEngine(executable, startupTimeoutMillis = 50, shutdownTimeoutMillis = 50).also {
            it.processLauncher = launcher
            it.availabilityProvider = {
                ByeDpiDesktopCapabilities(
                    runtimePlatformSupported = true,
                    localSocksSupported = true,
                    fullTunnelRoutingSupported = true,
                    reason = "ready",
                )
            }
            it.portAllocator = { 24_001 }
            it.readinessProbe = { true }
        }
    }

    private class FakeProcess : ByeDpiManagedProcess {
        override val pid = 42L
        override val exitSignal = CompletableFuture<Int>()
        private var alive = true

        override fun isAlive(): Boolean = alive
        override fun drainOutputWithoutLogging() = Unit

        override fun terminate(timeoutMillis: Long): Boolean {
            alive = false
            exitSignal.complete(0)
            return true
        }
    }
}
