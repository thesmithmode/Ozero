package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease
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
