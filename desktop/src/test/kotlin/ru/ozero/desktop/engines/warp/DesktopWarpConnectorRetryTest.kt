package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease
import ru.ozero.desktop.vpn.linux.LinuxTelegramRelayStartupFailure
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider

class DesktopWarpConnectorRetryTest {
    @Test
    fun `a failed Linux connector allocation can be retried without losing the parent lease`() {
        val osName = System.getProperty("os.name")
        val cleanup = mutableListOf<String>()
        val parentId = "12345678-1234-4234-8234-123456789abc"
        val lease = LinuxHelperSessionLease(parentId, LinuxHelperReady("READY"), CompletableFuture()) {
            cleanup += "parent"
        }
        var allocations = 0
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    LinuxWarpSessionProvider.LinuxWarpSession(lease),
                    "ozero-warp0",
                    listOf("198.51.100.1"),
                )
            },
            linuxTelegramConnectorFactory = { id, name ->
                assertEquals(parentId, id)
                assertEquals("ozero-warp0", name)
                if (++allocations == 1) throw IOException("connector unavailable")
                object : WarpTargetSocketConnector {
                    override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection =
                        error("no client is expected")

                    override fun close() {
                        cleanup += "connector"
                    }
                }
            },
        )
        try {
            System.setProperty("os.name", "Linux")
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(profile(), "Egress").get(3, TimeUnit.SECONDS),
            )
            assertThrows(IOException::class.java) { connection.createTelegramWssEngineConfig("{}") }
            assertTrue(connection.egressTarget()?.ready == true)
            assertTrue(cleanup.isEmpty())
            assertThrows(JSONException::class.java) { connection.createTelegramWssEngineConfig("{") }
            val config = JSONObject(connection.createTelegramWssEngineConfig("{}"))
            assertTrue(config.getInt("warpSocksPort") in 1..65535)
            val repeated = JSONObject(connection.createTelegramWssEngineConfig("{}"))
            assertEquals(config.getInt("warpSocksPort"), repeated.getInt("warpSocksPort"))
            assertEquals(2, allocations)
            assertTrue(connection.stopAndClose())
            assertEquals(listOf("connector", "parent"), cleanup)
        } finally {
            connection.stopAndClose()
            if (osName == null) System.clearProperty("os.name") else System.setProperty("os.name", osName)
        }
    }

    @Test
    fun `failed startup relay cleanup is retired before the owning WARP parent and prevents retry`() {
        val osName = System.getProperty("os.name")
        val events = mutableListOf<String>()
        val parentId = "12345678-1234-4234-8234-123456789abc"
        val lease = LinuxHelperSessionLease(parentId, LinuxHelperReady("READY"), CompletableFuture()) {
            events += "parent"
        }
        var allocations = 0
        var cleanupAttempts = 0
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    LinuxWarpSessionProvider.LinuxWarpSession(lease), "ozero-warp0", listOf("198.51.100.1"),
                )
            },
            linuxTelegramConnectorFactory = { id, _ ->
                assertEquals(parentId, id)
                allocations++
                throw LinuxTelegramRelayStartupFailure(
                    IOException("Relay did not become ready"),
                    AutoCloseable {
                        events += "relay"
                        if (++cleanupAttempts == 1) throw IOException("relay cleanup pending")
                    },
                )
            },
        )
        try {
            System.setProperty("os.name", "Linux")
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(profile(), "Egress").get(3, TimeUnit.SECONDS),
            )
            assertThrows(LinuxTelegramRelayStartupFailure::class.java) {
                connection.createTelegramWssEngineConfig("{}")
            }
            assertThrows(IllegalStateException::class.java) { connection.createTelegramWssEngineConfig("{}") }
            assertEquals(1, allocations)
            assertFalse(connection.stopAndClose())
            assertEquals(listOf("relay"), events)
            assertTrue(connection.stopAndClose())
            assertEquals(listOf("relay", "relay", "parent"), events)
        } finally {
            connection.stopAndClose()
            if (osName == null) System.clearProperty("os.name") else System.setProperty("os.name", osName)
        }
    }

    @Test
    fun `failed SOCKS construction retains the allocated connector for exact cleanup`() {
        val osName = System.getProperty("os.name")
        val events = mutableListOf<String>()
        val parentId = "12345678-1234-4234-8234-123456789abc"
        val lease = LinuxHelperSessionLease(parentId, LinuxHelperReady("READY"), CompletableFuture()) {
            events += "parent"
        }
        var allocations = 0
        var cleanupAttempts = 0
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    LinuxWarpSessionProvider.LinuxWarpSession(lease), "ozero-warp0", listOf("198.51.100.1"),
                )
            },
            linuxTelegramConnectorFactory = { id, _ ->
                assertEquals(parentId, id)
                allocations++
                object : WarpTargetSocketConnector {
                    override val supportsFullFallback: Boolean
                        get() = throw IOException("SOCKS initialization failed")

                    override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection =
                        error("no client is expected")

                    override fun close() {
                        events += "connector"
                        if (++cleanupAttempts == 1) throw IOException("connector still busy")
                    }
                }
            },
        )
        try {
            System.setProperty("os.name", "Linux")
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(profile(), "Egress").get(3, TimeUnit.SECONDS),
            )
            val failure = assertThrows(IOException::class.java) { connection.createTelegramWssEngineConfig("{}") }
            assertEquals("SOCKS initialization failed", failure.message)
            assertEquals("connector still busy", failure.suppressed.single().message)
            assertThrows(IllegalStateException::class.java) { connection.createTelegramWssEngineConfig("{}") }
            assertEquals(1, allocations)
            assertEquals(listOf("connector"), events)
            assertTrue(connection.stopAndClose())
            assertEquals(listOf("connector", "connector", "parent"), events)
        } finally {
            connection.stopAndClose()
            if (osName == null) System.clearProperty("os.name") else System.setProperty("os.name", osName)
        }
    }

    private fun profile(): DesktopWarpProfile {
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        )
        check(parsed is DesktopWarpProfileResult.Parsed)
        return parsed.profile
    }
}
