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
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess

@EnabledOnOs(OS.LINUX)
class FptnPrePublicationCleanupTest {
    private val broker = FakeBrokerProcess()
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
        verify: (FptnDesktopConnection, FptnDesktopConnection.StartAttemptResult) -> Unit,
    ) {
        val client = LinuxHelperSessionBrokerClient(launchBroker = { broker }, expectedUid = { 1000L })
        try {
            LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
                FptnDesktopConnection(tunInterfaceExists = interfaceExists, resolveServerIpv4 = { "192.0.2.1" }).use {
                    it.runnerProcessFactoryForTests = { directory ->
                        workspace = directory
                        Files.writeString(directory.resolve("fixture"), "partial")
                        launch()
                    }
                    val result = it.connectEgressAsync(
                        FptnDesktopToken(1, "user", "password", emptyList()),
                        FptnDesktopServer("test", "example.test", 443, "fingerprint", null),
                        "example.test",
                    ).get(5, TimeUnit.SECONDS)
                    verify(it, result)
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

    private class ExitingHost : Process() {
        var alive = true
        private val control = ByteArrayOutputStream()
        private val exit = CompletableFuture<Process>()
        private val events = """
            {"event":"READY","interfaceName":"ozero-fptn","mtu":1420,"addresses":["10.7.0.2/32"],"tunnelRoutes":["0.0.0.0/1","128.0.0.0/1"],"bypassRoutes":["192.0.2.1/32"],"dnsServers":["1.1.1.1","8.8.8.8"]}
        """.trimIndent().byteInputStream()
        override fun isAlive() = alive
        override fun getOutputStream() = control
        override fun getInputStream() = events
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun onExit() = exit
        override fun waitFor() = 1
        override fun exitValue() = 1
        override fun destroy() {
            alive = false
        }
    }
}
