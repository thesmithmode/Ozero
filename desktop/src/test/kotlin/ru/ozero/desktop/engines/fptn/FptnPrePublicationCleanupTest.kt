package ru.ozero.desktop.engines.fptn

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

@EnabledOnOs(OS.LINUX)
class FptnPrePublicationCleanupTest {
    private var deniedMode: String? = null
    private val broker by lazy {
        if (deniedMode == null) {
            FakeBrokerProcess(startError = startError, stopFailureCount = stopFailures)
        } else {
            FakeBrokerProcess(responseOverride = { request ->
                val denied = request.optJSONObject("payload")?.optString("mode") == deniedMode
                JSONObject().put("requestId", request.getString("requestId")).put("ok", !denied).apply {
                    if (denied) put("error", "provisioning refused") else put("result", JSONObject())
                }
            })
        }
    }
    private var startError: String? = null
    private var stopFailures = 0
    private lateinit var workspace: Path

    @Test
    fun `process launch failure releases TUN and removes partially staged workspace before completion`() {
        val failure = IOException("host launch failed")
        exercise(launch = { throw failure }) { connection, result ->
            assertAll(
                { assertSame(failure, connection.snapshot().diagnosticFailure) },
                { assertFalse(Files.exists(workspace), "staged FPTN files remained after failed launch") },
                { assertEquals(emptyList<String>(), operations()) },
                { assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result) },
            )
            assertTrue(connection.stopAndClose())
            assertEquals(emptyList<String>(), operations())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["not-json", "{}", """{"event":"UNKNOWN"}""", ""])
    fun `invalid readiness frames release the host workspace and TUN`(frame: String) {
        val child = ExitingHost(eventStream = frame.byteInputStream())
        exercise(launch = { child }) { connection, result ->
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result)
            assertFalse(child.isAlive)
            assertEquals(1, child.waits)
            assertFalse(Files.exists(workspace))
            assertEquals(emptyList<String>(), operations())
            assertEquals(null, connection.activeEgressTarget())
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `exit before publication immediately releases workspace and TUN`() {
        val child = ExitingHost()
        exercise(launch = { child }, interfaceExists = {
            // The target has checked the process and is now checking its TUN. Simulate an exit
            // in the interval before the final liveness check and publication.
            child.alive = false
            true
        }) { connection, result ->
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result)
            assertEquals(
                "FPTN host runner exited during route activation",
                connection.snapshot().diagnosticFailure?.message,
            )
            assertFalse(Files.exists(workspace))
            assertEquals(listOf("start", "stop"), operations())
            assertTrue(connection.stopAndClose())
            assertFalse(Files.exists(workspace))
            assertEquals(listOf("start", "stop"), operations())
        }
    }

    @Test
    fun `fast native rejection reports its safe cause after the process has already exited`() {
        val frame = """{"event":"ERROR","code":3,"message":"private native detail"}""" + "\n"
        val child = ExitingHost(eventStream = frame.byteInputStream()).apply { alive = false }
        exercise(launch = { child }) { connection, result ->
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result)
            assertEquals("Проверьте токен и выбранный сервер FPTN.", connection.snapshot().errorMessage)
            assertEquals("FPTN authentication failed", connection.snapshot().diagnosticFailure?.message)
            assertEquals(emptyList<String>(), operations())
            assertFalse(Files.exists(workspace))
        }
    }

    @Test
    fun `live authentication rejection retires the child before requesting a tunnel`() {
        val child = ExitingHost(
            eventStream = "{\"event\":\"ERROR\",\"code\":3}\n".byteInputStream(),
        )
        exercise(launch = { child }) { connection, result ->
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result)
            assertEquals("FPTN authentication failed", connection.snapshot().diagnosticFailure?.message)
            assertTrue(child.request().getBoolean("preflight"))
            assertEquals(emptyList<String>(), operations())
            assertFalse(child.isAlive)
            assertFalse(Files.exists(workspace))
        }
    }

    @Test
    fun `native credential rejection remains typed and retires the host without acquiring a tunnel`() {
        val child = ExitingHost(eventStream = "{\"event\":\"ERROR\",\"code\":10}\n".byteInputStream())
        exercise(launch = { child }) { connection, result ->
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result)
            assertTrue(connection.snapshot().diagnosticFailure is FptnCredentialRejected)
            assertEquals(emptyList<String>(), operations())
            assertFalse(child.isAlive)
            assertFalse(Files.exists(workspace))
        }
    }

    @ParameterizedTest
    @CsvSource("2,0,0", "3,1,0", "5,0,1", "9,1,1", "3,2,2")
    fun `native error retains a retryable process and tunnel until both acknowledge shutdown`(
        code: Int,
        processFailures: Int,
        helperFailures: Int,
    ) {
        stopFailures = helperFailures
        val child = ExitingHost(code, processFailures)
        exercise(launch = { child }) { connection, result ->
            val retained = processFailures + helperFailures > 0
            val expected = if (retained) {
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED
            } else {
                FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP
            }
            assertEquals(expected, result)
            assertEquals(retained, Files.exists(workspace))
            val diagnostic = requireNotNull(connection.snapshot().diagnosticFailure)
            val nativeFailure = if (retained) requireNotNull(diagnostic.cause) else diagnostic
            assertEquals(if (retained) 1 else 0, nativeFailure.suppressed.size)
            val message = when (code) {
                2 -> "FPTN server could not be reached"
                3 -> "FPTN authentication failed"
                5 -> "FPTN tunnel could not start"
                else -> "FPTN connection failed"
            }
            assertEquals(message, nativeFailure.message)
            repeat((processFailures + helperFailures - 1).coerceAtLeast(0)) {
                assertFalse(connection.stopAndClose())
                assertTrue(Files.exists(workspace))
            }
            assertTrue(connection.stopAndClose())
            assertFalse(Files.exists(workspace))
            assertEquals(processFailures + 1, child.waits)
            assertEquals(listOf("start") + List(helperFailures + 1) { "stop" }, operations())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `full tunnel releases the negotiated routes before returning the helper owned interface`(bypass: Boolean) {
        val child = ExitingHost()
        exercise(launch = { child }, fullTunnel = bypass) { connection, result ->
            assertEquals(FptnDesktopConnection.StartAttemptResult.ACTIVE, result)
            assertTrue(connection.markVerified())
            assertEquals(null, connection.activeEgressTarget())
            assertTrue(connection.stopAndClose())
            val frames = broker.requestBytes.toString(Charsets.UTF_8).lineSequence()
                .filter(String::isNotBlank).map(::JSONObject).toList()
            assertEquals(listOf("start", "start", "stop", "stop"), frames.map { it.getString("operation") })
            val ids = frames.map { it.getString("leaseId") }
            assertEquals(2, ids.distinct().size)
            assertEquals(ids.take(2).reversed(), ids.takeLast(2))
            assertEquals(1, child.waits)
            assertFalse(Files.exists(workspace))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["fptn-tun", "routes"])
    fun `refused provisioning rolls back only acquired resources before reporting failure`(mode: String) {
        deniedMode = mode
        val child = ExitingHost()
        exercise(launch = { child }, fullTunnel = false) { connection, result ->
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result)
            assertTrue(connection.snapshot().diagnosticFailure is RouteConfigurationException)
            val frames = broker.requestBytes.toString(Charsets.UTF_8).lineSequence()
                .filter(String::isNotBlank).map(::JSONObject).toList()
            val starts = frames.filter { it.getString("operation") == "start" }
            val stops = frames.filter { it.getString("operation") == "stop" }
            assertEquals(mode, starts.last().getJSONObject("payload").getString("mode"))
            assertEquals(starts.map { it.getString("leaseId") }.reversed(), stops.map { it.getString("leaseId") })
            if (mode == "routes") {
                assertEquals(1, child.waits)
                assertFalse(Files.exists(workspace))
            } else {
                assertFalse(Files.exists(workspace))
                assertEquals(1, child.waits)
            }
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `refused TUN provisioning preserves the helper cleanup lease across failed rollbacks`() {
        startError = "provisioning refused"
        stopFailures = 3
        exercise(launch = { ExitingHost() }) { connection, result ->
            assertTrue(Files.exists(workspace))
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED, result)
            assertEquals(listOf("start", "stop", "stop", "stop"), operations())
            assertTrue(connection.stopAndClose())
            assertEquals(listOf("start", "stop", "stop", "stop", "stop"), operations())
        }
    }

    @Test
    fun `egress startup exposes a helper bound target and closes the TUN after the host stops`() {
        val child = ExitingHost()
        exercise(launch = { child }) { connection, result ->
            assertEquals(FptnDesktopConnection.StartAttemptResult.ACTIVE, result)
            val hostRequest = child.request()
            assertEquals("192.0.2.1", hostRequest.getString("serverHost"))
            assertEquals(443, hostRequest.getInt("serverPort"))
            assertEquals("example.test", hostRequest.getString("sni"))
            assertTrue(hostRequest.getBoolean("preflight"))
            assertEquals("CONTINUE", child.controlLines()[1])
            val target = checkNotNull(connection.activeEgressTarget())
            val request = JSONObject(broker.requestBytes.toString(Charsets.UTF_8))
            assertEquals(request.getString("leaseId"), target.parentHelperLeaseId)
            assertTrue(target.isReady())
            assertTrue(connection.markVerified())
            assertSame(target, connection.activeEgressTarget())
            assertTrue(connection.stopAndClose())
            assertFalse(target.isReady())
            assertEquals(1, child.waits)
            assertFalse(Files.exists(workspace))
            assertEquals(listOf("start", "stop"), operations())
        }
    }

    @Test
    fun `authentication failure can disconnect and reconnect with a fresh host and TUN`() {
        val rejected = ExitingHost(errorCode = 3)
        val connected = ExitingHost()
        val children = ArrayDeque(listOf(rejected, connected))
        exercise(launch = { children.removeFirst() }) { connection, result ->
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result)
            val failedWorkspace = workspace
            assertFalse(Files.exists(failedWorkspace))
            connection.disconnect()
            runBlocking {
                withTimeout(5_000) {
                    connection.observedState.first {
                        it.snapshot.state == DesktopVpnController.State.STOPPED && !it.snapshot.operationPending
                    }
                }
            }
            assertEquals(FptnDesktopConnection.StartAttemptResult.ACTIVE, attempt(connection, null))
            assertTrue(connection.markVerified())
            assertTrue(connection.stopAndClose())
            assertFalse(Files.exists(workspace))
            assertEquals(listOf("start", "stop", "start", "stop"), operations(expectedLeases = 2))
            assertEquals(1, rejected.waits)
            assertEquals(1, connected.waits)
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows authentication rejection never starts the tunnel or relay`() {
        val os = System.getProperty("os.name")
        val child = ExitingHost(
            eventStream = "{\"event\":\"ERROR\",\"code\":3}\n".byteInputStream(),
        )
        try {
            System.setProperty("os.name", "Windows 11")
            FptnDesktopConnection.forWindowsPacketTesting(
                tunInterfaceExists = { false },
                resolveServerIpv4 = { "192.0.2.1" },
                launch = {
                    workspace = it
                    child
                },
                tunnelFactory = { error("tunnel created before authentication") },
                relayFactory = { _, _ -> error("relay created before authentication") },
            ).use { connection ->
                assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, attempt(connection, null))
                assertFalse(child.isAlive)
                assertFalse(Files.exists(workspace))
            }
        } finally {
            System.setProperty("os.name", os)
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows egress uses the runner interface without requesting a Linux parent lease`() {
        val os = System.getProperty("os.name")
        val child = ExitingHost()
        val boundary = mutableListOf<String>()
        val device = object : PacketTunnelDevice {
            override val name = "ozero-fptn"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() = Unit
        }
        try {
            System.setProperty("os.name", "Windows 11")
            FptnDesktopConnection.forWindowsPacketTesting(
                tunInterfaceExists = { error("Unexpected Linux interface probe") },
                resolveServerIpv4 = { "192.0.2.1" },
                launch = {
                    workspace = it
                    child
                },
                tunnelFactory = {
                    assertTrue(child.request().getBoolean("preflight"))
                    assertEquals(1, child.controlLines().size)
                    boundary += "service-tunnel"
                    WindowsFptnTunnel(device, AutoCloseable { boundary += "service-close" })
                },
                relayFactory = { observedDevice, observedChild ->
                    assertSame(device, observedDevice)
                    assertSame(child, observedChild)
                    boundary += "relay-start"
                    object : WindowsFptnRelay {
                        override val port = 24001
                        override val failure = CompletableFuture<Throwable>()
                        override fun secretHex() = "a".repeat(64)
                        override fun close() {
                            boundary += "relay-close"
                        }
                    }
                },
            ).use { connection ->
                val result = attempt(connection, null)
                assertEquals(FptnDesktopConnection.StartAttemptResult.ACTIVE, result)
                val target = checkNotNull(connection.activeEgressTarget())
                assertEquals(null, target.parentHelperLeaseId)
                assertTrue(target.isReady())
                assertEquals(listOf("192.0.2.1"), target.upstreamHosts)
                assertTrue(child.request().getBoolean("preflight"))
                assertFalse(child.request().has("packetSecret"))
                assertEquals(24001, child.continuation().getInt("packetPort"))
                assertEquals("a".repeat(64), child.continuation().getString("packetSecret"))
            }
        } finally {
            System.setProperty("os.name", os)
        }
        assertFalse(Files.exists(workspace))
        assertEquals(1, child.waits)
        assertEquals(listOf("service-tunnel", "relay-start", "relay-close", "service-close"), boundary)
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows automatic selection retires losing process before creating tunnel`() {
        val os = System.getProperty("os.name")
        val launched = CountDownLatch(2)
        val loser = ExitingHost(
            eventStream = object : InputStream() {
                override fun read(): Int {
                    launched.await()
                    CountDownLatch(1).await()
                    return -1
                }
            },
        )
        val ready = (
            """{"event":"AUTHENTICATED"}
{"event":"READY","interfaceName":"ozero-fptn","mtu":1420,"addresses":["10.7.0.2/32"],"tunnelRoutes":["0.0.0.0/1","128.0.0.0/1"],"bypassRoutes":["192.0.2.1/32"],"dnsServers":["1.1.1.1","8.8.8.8"]}
"""
            ).byteInputStream()
        val winner = ExitingHost(
            eventStream = object : InputStream() {
                override fun read(): Int {
                    launched.await()
                    return ready.read()
                }
            },
        )
        val children = java.util.concurrent.ConcurrentLinkedQueue(listOf(loser, winner))
        val device = object : PacketTunnelDevice {
            override val name = "ozero-fptn"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = Unit
            override fun close() = Unit
        }
        try {
            System.setProperty("os.name", "Windows 11")
            FptnDesktopConnection.forWindowsPacketTesting(
                tunInterfaceExists = { false },
                resolveServerIpv4 = { "192.0.2.1" },
                launch = {
                    launched.countDown()
                    checkNotNull(children.poll())
                },
                tunnelFactory = {
                    assertFalse(loser.isAlive)
                    assertTrue(winner.isAlive)
                    WindowsFptnTunnel(device, AutoCloseable {})
                },
                relayFactory = { _, observed ->
                    assertSame(winner, observed)
                    object : WindowsFptnRelay {
                        override val port = 24001
                        override val failure = CompletableFuture<Throwable>()
                        override fun secretHex() = "a".repeat(64)
                        override fun close() = Unit
                    }
                },
            ).use { connection ->
                val token = FptnDesktopToken(1, "user", "password", emptyList())
                val server = FptnDesktopServer("one", "one.test", 443, "fingerprint", null)
                val result = connection.connectEgressAsync(
                    token, listOf(server, server.copy(name = "two")), "example.test", automatic = true,
                ).get(5, TimeUnit.SECONDS)
                assertEquals(FptnDesktopConnection.StartAttemptResult.ACTIVE, result)
                assertEquals(1, loser.controlLines().size)
                assertEquals(2, winner.controlLines().size)
                assertEquals(10_000, winner.request().getInt("loginTimeoutMs"))
            }
        } finally {
            System.setProperty("os.name", os)
        }
    }

    @Test
    fun `manual selection retries an early host EOF before creating a tunnel`() {
        val first = ExitingHost(eventStream = InputStream.nullInputStream())
        val second = ExitingHost()
        val children = java.util.concurrent.ConcurrentLinkedQueue(listOf(first, second))
        val client = LinuxHelperSessionBrokerClient(launchBroker = { broker }, expectedUid = { 1000L })
        try {
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                FptnDesktopConnection(
                    tunInterfaceExists = { true },
                    resolveServerIpv4 = { "192.0.2.1" },
                    launchRunnerProcessForTesting = { checkNotNull(children.poll()) },
                ).use { connection ->
                    assertEquals(FptnDesktopConnection.StartAttemptResult.ACTIVE, attempt(connection, null))
                    assertFalse(first.isAlive)
                    assertEquals(1, first.controlLines().size)
                    assertEquals(2, second.controlLines().size)
                }
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `cancellation during host launch leaves no TUN lease`() {
        val client = LinuxHelperSessionBrokerClient(launchBroker = { broker }, expectedUid = { 1000L })
        client.use {
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                verifyFailedLaunchCleanup()
            }
        }
    }

    @Test
    fun `cancellation while waiting for authentication releases the host without acquiring a TUN`() {
        val client = LinuxHelperSessionBrokerClient(launchBroker = { broker }, expectedUid = { 1000L })
        lateinit var connection: FptnDesktopConnection
        val events = object : InputStream() {
            override fun read(): Int {
                assertTrue(connection.cancelConnect())
                CountDownLatch(1).await()
                return -1
            }
        }
        val child = ExitingHost(eventStream = events, exitOnDestroy = false)
        try {
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                connection = FptnDesktopConnection(
                    resolveServerIpv4 = { "192.0.2.1" },
                    launchRunnerProcessForTesting = {
                        workspace = it
                        child
                    },
                )
                connection.use {
                    assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, attempt(it, null))
                    assertFalse(child.isAlive)
                    // readFptnEvent and retire may both wait for the same process.
                    assertTrue(child.waits in 1..2)
                    assertFalse(Files.exists(workspace))
                    assertEquals(emptyList<String>(), operations())
                    assertTrue(it.stopAndClose())
                }
            }
        } finally {
            client.close()
        }
    }

    private fun verifyFailedLaunchCleanup() {
        lateinit var connection: FptnDesktopConnection
        connection = FptnDesktopConnection(
            resolveServerIpv4 = { "192.0.2.1" },
            launchRunnerProcessForTesting = { directory ->
                workspace = directory
                assertTrue(connection.cancelConnect())
                throw IOException("host launch failed")
            },
        )
        try {
            val result = attempt(connection, null)
            assertEquals(FptnDesktopConnection.StartAttemptResult.CANCELLED, result)
            assertEquals(emptyList<String>(), operations())
            assertFalse(Files.exists(workspace))
            assertTrue(connection.stopAndClose())
            assertEquals(emptyList<String>(), operations())
        } finally {
            connection.close()
            if (::workspace.isInitialized) Files.deleteIfExists(workspace)
        }
    }

    private fun operations(expectedLeases: Int = 1): List<String> {
        val requests = broker.requestBytes.toString(Charsets.UTF_8).lineSequence()
            .filter(String::isNotBlank).map(::JSONObject).toList()
        if (requests.isNotEmpty()) {
            assertEquals("fptn-tun", requests.first().getJSONObject("payload").getString("mode"))
            assertEquals(expectedLeases, requests.map { it.getString("leaseId") }.distinct().size)
        }
        return requests.map { it.getString("operation") }
    }

    private fun exercise(
        launch: () -> Process,
        interfaceExists: () -> Boolean = { true },
        fullTunnel: Boolean? = null,
        verify: (FptnDesktopConnection, FptnDesktopConnection.StartAttemptResult) -> Unit,
    ) {
        val client = LinuxHelperSessionBrokerClient(launchBroker = { broker }, expectedUid = { 1000L })
        try {
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                FptnDesktopConnection(
                    tunInterfaceExists = interfaceExists,
                    resolveServerIpv4 = { "192.0.2.1" },
                    launchRunnerProcessForTesting = { directory ->
                        workspace = directory
                        Files.writeString(directory.resolve("fixture"), "partial")
                        launch()
                    },
                ).use {
                    verify(it, attempt(it, fullTunnel))
                }
            }
        } finally {
            client.close()
            if (::workspace.isInitialized) {
                Files.deleteIfExists(workspace.resolve("fixture"))
                Files.deleteIfExists(workspace)
            }
        }
    }

    private fun attempt(
        connection: FptnDesktopConnection,
        fullTunnel: Boolean?,
    ): FptnDesktopConnection.StartAttemptResult {
        val token = FptnDesktopToken(1, "user", "password", emptyList())
        val server = FptnDesktopServer("test", "example.test", 443, "fingerprint", null)
        return if (fullTunnel == null) {
            connection.connectEgressAsync(token, server, "example.test")
        } else {
            connection.connectAsync(token, server, "example.test", bypassLan = fullTunnel)
        }.get(5, TimeUnit.SECONDS)
    }
}

private class ExitingHost(
    errorCode: Int? = null,
    private val waitFailures: Int = 0,
    eventStream: InputStream? = null,
    private val exitOnDestroy: Boolean = true,
) : Process() {
    @Volatile var waits = 0

    @Volatile var alive = true
    private val control = ByteArrayOutputStream()
    fun request(): JSONObject = JSONObject(control.toString(Charsets.UTF_8).substringBefore('\n'))
    fun controlLines(): List<String> =
        control.toString(Charsets.UTF_8).lineSequence().filter(String::isNotEmpty).toList()
    fun continuation(): JSONObject =
        JSONObject(control.toString(Charsets.UTF_8).substringAfter('\n').substringBefore('\n'))
    private val exit = CompletableFuture<Process>()
    private val events = eventStream ?: if (errorCode != null) {
        ("""{"event":"AUTHENTICATED"}""" + "\n" + """{"event":"ERROR","code":$errorCode}""").byteInputStream()
    } else {
        """
        {"event":"AUTHENTICATED"}
        {"event":"READY","interfaceName":"ozero-fptn","mtu":1420,"addresses":["10.7.0.2/32"],"tunnelRoutes":["0.0.0.0/1","128.0.0.0/1"],"bypassRoutes":["192.0.2.1/32"],"dnsServers":["1.1.1.1","8.8.8.8"]}
        """.trimIndent().byteInputStream()
    }
    override fun isAlive() = alive
    override fun getOutputStream() = control
    override fun getInputStream() = events
    override fun getErrorStream(): InputStream = InputStream.nullInputStream()
    override fun onExit() = exit
    override fun waitFor() = 1

    @Synchronized override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
        assertEquals(10L, unit.toSeconds(timeout))
        if (++waits <= waitFailures) return false
        alive = false
        return true
    }
    override fun exitValue() = 1
    override fun destroy() {
        if (exitOnDestroy) alive = false
    }
}
