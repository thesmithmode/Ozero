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
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.nonExecutableRegularFile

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
        val engine = engine(availability = {
            ByeDpiDesktopCapabilities(false, false, false, "platform unavailable")
        }) { _, _, _ ->
            launches++
            FakeProcess()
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
    fun `free explicit SOCKS port reaches the launcher and session unchanged`() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        var launchedPort = 0
        engine { _, selected, _ ->
            launchedPort = selected
            FakeProcess()
        }.use { engine ->
            engine.start(JSONObject().put("socksPort", port).toString()).use {
                assertEquals(port, it.port)
                assertEquals(port, launchedPort)
            }
        }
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
        val engine = engine { _, _, _ ->
            throw ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException("занят", errorCode = "PORT_IN_USE")
        }

        val failure = assertThrows(IllegalStateException::class.java) {
            engine.start(JSONObject().put("socksPort", 0).toString())
        }

        assertTrue(failure.message.orEmpty().contains("Порт SOCKS для ByeDPI (24001) уже занят"))
        assertFalse(failure.message.orEmpty().contains("The ByeDPI SOCKS port"))
        assertEquals(ByeDpiDesktopEngine.State.Failed(failure.message.orEmpty()), engine.state())
    }

    @Test
    fun `timeout limits apply to both startup and shutdown`() {
        listOf(0L, 60001L).forEach { timeout ->
            assertThrows(IllegalArgumentException::class.java) {
                ByeDpiDesktopEngine(directory, startupTimeoutMillis = timeout)
            }
            assertThrows(IllegalArgumentException::class.java) {
                ByeDpiDesktopEngine(directory, shutdownTimeoutMillis = timeout)
            }
        }
        ByeDpiDesktopEngine(directory, 1, 60000).use {
            assertEquals(ByeDpiDesktopEngine.State.Stopped, it.state())
        }
    }

    @Test
    fun `oversized config host count and numeric overflow fail before launch`() {
        val arguments = mutableListOf<List<String>>()
        val engine = engine { _, _, args ->
            arguments += args
            FakeProcess()
        }
        val invalid = listOf(
            "{}".padEnd(65537),
            JSONObject().put("hosts", JSONArray(List(257) { "a.example" })).toString(),
            """{"socksPort":-1}""",
            """{"socksPort":4294967296}""",
            """{"socksPort":9223372036854775808}""",
            """{"socksPort":1e-500}""",
            """{"socksPort":12345.00000000000000000001}""",
        )
        invalid.forEach { config ->
            assertThrows(IllegalArgumentException::class.java) { engine.start(config) }
        }
        assertTrue(arguments.isEmpty())

        engine.start("""{"socksPort":0.0,"hostsMode":"WHITELIST","hosts":[]}""".padEnd(65536)).use {
            assertEquals(24001, it.port)
            assertFalse(arguments.single().any { argument -> argument.startsWith("-H:") })
        }
        val maximum = JSONObject().put("hostsMode", "WHITELIST").put("socksPort", 0)
            .put("hosts", JSONArray(List(256) { "a.example" }))
        engine.start(maximum.toString()).use {
            assertEquals("-H:a.example", arguments.last().last())
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `platform gate rejects unsupported systems before launch even if the binary exists`() {
        val os = System.getProperty("os.name")
        val arch = System.getProperty("os.arch")
        val binary = nonExecutableRegularFile()
        val desktop = ByeDpiDesktopEngine(binary)
        val admitted = ByeDpiDesktopEngine.forTesting(
            binary,
            processLauncher = ByeDpiProcessLauncher { _, _, _ -> error("fixture launch") },
            portAllocator = { 24_001 },
            availabilityProvider = { ByeDpiDesktopCapabilities(true, true, true, "available") },
        )
        try {
            System.setProperty("os.name", "Plan9")
            System.setProperty("os.arch", "amd64")
            assertFalse(desktop.availability().runtimePlatformSupported)
            val denial = assertThrows(IllegalStateException::class.java) { desktop.start("{}") }
            assertEquals(desktop.availability().reason, denial.message)
            assertThrows(IllegalArgumentException::class.java) { admitted.start("{}") }

            System.setProperty("os.name", "Linux")
            System.setProperty("os.arch", "aarch64")
            assertFalse(desktop.availability().runtimePlatformSupported)
            assertThrows(IllegalArgumentException::class.java) { admitted.start("{}") }
            System.setProperty("os.arch", "x86_64")
            val permissions = assertThrows(IllegalArgumentException::class.java) { admitted.start("{}") }
            assertEquals("ByeDPI executable is not executable", permissions.message)

            System.setProperty("os.name", "Windows 11")
            val launchFailure = assertThrows(IllegalStateException::class.java) {
                admitted.start("""{"socksPort":0}""")
            }
            assertEquals("fixture launch", launchFailure.cause?.message)
            val windows = desktop.availability()
            assertTrue(windows.runtimePlatformSupported)
            assertTrue(windows.localSocksSupported)
            assertFalse(windows.availableForFullTunnel)
            val noSocks = windows.copy(localSocksSupported = false, fullTunnelRoutingSupported = true)
            assertFalse(noSocks.availableForFullTunnel)
            assertThrows(IllegalStateException::class.java) { desktop.start("{}") }
        } finally {
            System.setProperty("os.name", os)
            System.setProperty("os.arch", arch)
        }
    }

    @Test
    fun `a missing runtime fails before the port allocator or launcher is called`() {
        val engine = ByeDpiDesktopEngine.forTesting(
            directory.resolve("missing"),
            processLauncher = ByeDpiProcessLauncher { _, _, _ -> error("Unexpected launch") },
            availabilityProvider = { ByeDpiDesktopCapabilities(true, true, true, "available") },
            portAllocator = { error("Unexpected allocation") },
        )
        val failure = assertThrows(IllegalArgumentException::class.java) { engine.start("""{"socksPort":0}""") }
        assertEquals("ByeDPI executable is unavailable", failure.message)
    }

    private fun engine(
        availability: () -> ByeDpiDesktopCapabilities = { ByeDpiDesktopCapabilities(true, true, true, "ready") },
        launcher: ByeDpiProcessLauncher,
    ): ByeDpiDesktopEngine {
        val executable = Files.createTempFile(directory, "ciadpi-", ".bin")
        if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            Files.setPosixFilePermissions(
                executable,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
            )
        }
        return ByeDpiDesktopEngine.forTesting(
            executable,
            startupTimeoutMillis = 50,
            shutdownTimeoutMillis = 50,
            processLauncher = launcher,
            availabilityProvider = availability,
            portAllocator = { 24_001 },
            readinessProbe = { true },
        )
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
