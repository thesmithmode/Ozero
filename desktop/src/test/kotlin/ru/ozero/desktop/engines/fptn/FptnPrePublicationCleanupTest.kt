package ru.ozero.desktop.engines.fptn

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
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
                { assertEquals(listOf("start", "stop"), operations()) },
                { assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP, result) },
            )
            assertTrue(connection.stopAndClose())
            assertEquals(listOf("start", "stop"), operations())
        }
    }

    @Test
    fun `failure after publication leaves workspace and TUN with session until stop`() {
        val child = ExitingHost()
        exercise(launch = { child }, interfaceExists = {
            // The target has checked the process and is now checking its TUN. Simulate an exit
            // in the interval before the final liveness check on the published session.
            child.alive = false
            true
        }) { connection, result ->
            assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED, result)
            assertEquals(
                "FPTN host runner exited during route activation",
                connection.snapshot().diagnosticFailure?.message,
            )
            assertTrue(Files.exists(workspace.resolve("fixture")))
            assertEquals(listOf("start"), operations())
            assertTrue(connection.stopAndClose())
            assertFalse(Files.exists(workspace))
            assertEquals(listOf("start", "stop"), operations())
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
                assertFalse(::workspace.isInitialized)
                assertEquals(0, child.waits)
            }
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `refused TUN provisioning preserves the helper cleanup lease across failed rollbacks`() {
        startError = "provisioning refused"
        stopFailures = 3
        exercise(launch = { error("host must not launch") }) { connection, result ->
            assertFalse(::workspace.isInitialized)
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
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows egress uses the runner interface without requesting a Linux parent lease`() {
        val os = System.getProperty("os.name")
        val child = ExitingHost()
        try {
            System.setProperty("os.name", "Windows 11")
            FptnDesktopConnection(
                tunInterfaceExists = { error("Unexpected Linux interface probe") },
                resolveServerIpv4 = { "192.0.2.1" },
                launchRunnerProcessForTesting = {
                    workspace = it
                    child
                },
            ).use { connection ->
                val result = attempt(connection, null)
                assertEquals(FptnDesktopConnection.StartAttemptResult.ACTIVE, result)
                val target = checkNotNull(connection.activeEgressTarget())
                assertEquals(null, target.parentHelperLeaseId)
                assertTrue(target.isReady())
                assertEquals(listOf("192.0.2.1"), target.upstreamHosts)
            }
        } finally {
            System.setProperty("os.name", os)
        }
        assertFalse(Files.exists(workspace))
        assertEquals(1, child.waits)
    }

    @Test
    fun `cancellation during host launch retains the TUN and workspace until stop succeeds`() {
        stopFailures = 2
        val client = LinuxHelperSessionBrokerClient(launchBroker = { broker }, expectedUid = { 1000L })
        client.use {
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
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
                    assertEquals(FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED, result)
                    assertEquals(listOf("start", "stop"), operations())
                    assertEquals("host launch failed", connection.snapshot().diagnosticFailure?.cause?.message)
                    assertTrue(Files.isDirectory(workspace))
                    assertFalse(connection.stopAndClose())
                    assertTrue(Files.isDirectory(workspace))
                    assertTrue(connection.stopAndClose())
                    assertFalse(Files.exists(workspace))
                    assertTrue(connection.stopAndClose())
                    assertEquals(listOf("start", "stop", "stop", "stop"), operations())
                } finally {
                    connection.close()
                    if (::workspace.isInitialized) Files.deleteIfExists(workspace)
                }
            }
        }
    }

    private fun operations(): List<String> {
        val requests = broker.requestBytes.toString(Charsets.UTF_8).lineSequence()
            .filter(String::isNotBlank).map(::JSONObject).toList()
        assertEquals("fptn-tun", requests.first().getJSONObject("payload").getString("mode"))
        assertEquals(1, requests.map { it.getString("leaseId") }.distinct().size)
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

    private class ExitingHost(
        errorCode: Int? = null,
        private val waitFailures: Int = 0,
    ) : Process() {
        var waits = 0
        var alive = true
        private val control = ByteArrayOutputStream()
        private val exit = CompletableFuture<Process>()
        private val events = if (errorCode != null) {
            """{"event":"ERROR","code":$errorCode}""".byteInputStream()
        } else {
            """
            {"event":"READY","interfaceName":"ozero-fptn","mtu":1420,"addresses":["10.7.0.2/32"],"tunnelRoutes":["0.0.0.0/1","128.0.0.0/1"],"bypassRoutes":["192.0.2.1/32"],"dnsServers":["1.1.1.1","8.8.8.8"]}
            """.trimIndent().byteInputStream()
        }
        override fun isAlive() = alive
        override fun getOutputStream() = control
        override fun getInputStream() = events
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun onExit() = exit
        override fun waitFor() = 1
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            assertEquals(10L, unit.toSeconds(timeout))
            if (++waits <= waitFailures) return false
            alive = false
            return true
        }
        override fun exitValue() = 1
        override fun destroy() {
            alive = false
        }
    }
}
