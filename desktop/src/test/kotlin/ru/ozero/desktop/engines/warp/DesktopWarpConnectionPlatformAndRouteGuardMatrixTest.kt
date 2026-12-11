package ru.ozero.desktop.engines.warp

import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopWarpConnectionPlatformAndRouteGuardMatrixTest {
    @Test
    fun `unsupported host reports a safe startup failure without platform runtime access`() {
        val originalOsName = System.getProperty("os.name")
        val connection = DesktopWarpConnection()

        try {
            System.setProperty("os.name", "Plan 9")

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(profile(), "Unsupported host").get(2, TimeUnit.SECONDS),
            )

            val snapshot = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.FAILED, snapshot.state)
            assertFalse(snapshot.operationPending)
            assertFalse(snapshot.sessionPresent)
            assertEquals("WARP доступен только на Linux x64 и Windows x64.", snapshot.errorMessage)
            assertTrue(snapshot.diagnosticFailure is UnsupportedOperationException)
        } finally {
            assertTrue(connection.stopAndClose())
            restoreProperty("os.name", originalOsName)
        }
    }

    @Test
    fun `Telegram WSS rejects stopped and active sessions without a routed WARP lease`() {
        val stopped = DesktopWarpConnection()
        try {
            val stoppedFailure = assertThrows(IllegalStateException::class.java) {
                stopped.createTelegramWssEngineConfig("{}")
            }
            assertEquals("An active WARP route lease is required for Telegram WSS.", stoppedFailure.message)
        } finally {
            assertTrue(stopped.stopAndClose())
        }

        val session = RecordingSession()
        val activeWithoutRoute = DesktopWarpConnection().apply {
            startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(session) }
        }
        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                activeWithoutRoute.connect(profile(), "No routed SOCKS").get(2, TimeUnit.SECONDS),
            )
            assertThrows(IllegalStateException::class.java) {
                activeWithoutRoute.createTelegramWssEngineConfig("{}")
            }
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, activeWithoutRoute.snapshot().state)
        } finally {
            assertTrue(activeWithoutRoute.stopAndClose())
        }
        assertEquals(1, session.closeCalls)
    }

    @Test
    fun `Linux egress WSS requires a live helper-owned Linux session`() {
        val originalOsName = System.getProperty("os.name")
        val session = RecordingSession()
        val connection = DesktopWarpConnection().apply {
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = session,
                    interfaceName = "ozeroWarp1",
                    upstreamHosts = listOf("198.51.100.12"),
                )
            }
        }

        try {
            System.setProperty("os.name", "Linux")
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(profile(), "Linux egress").get(2, TimeUnit.SECONDS),
            )

            val failure = assertThrows(IllegalStateException::class.java) {
                connection.createTelegramWssEngineConfig("{}")
            }
            assertEquals("A live Linux WARP session is required for Telegram egress routing.", failure.message)
            assertTrue(connection.snapshot().sessionPresent)
        } finally {
            assertTrue(connection.stopAndClose())
            restoreProperty("os.name", originalOsName)
        }
        assertEquals(1, session.closeCalls)
    }

    @Test
    fun `Windows egress WSS config is stable while lease lives and recreates a closed local server`() {
        val originalOsName = System.getProperty("os.name")
        val session = RecordingSession()
        val connection = DesktopWarpConnection().apply {
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = session,
                    interfaceName = "ozeroWarp1",
                    upstreamHosts = listOf("198.51.100.12"),
                )
            }
        }

        try {
            System.setProperty("os.name", "Windows 11")
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(profile(), "Windows egress").get(2, TimeUnit.SECONDS),
            )

            val first = JSONObject(connection.createTelegramWssEngineConfig("{\"outbounds\":[]}"))
            val firstPort = first.getInt("warpSocksPort")
            assertTrue(firstPort in 1..65_535)
            assertTrue(first.getString("warpSocksUsername").isNotBlank())
            assertTrue(first.getString("warpSocksPassword").isNotBlank())

            val field = DesktopWarpConnection::class.java.getDeclaredField("routedSocksServer").apply {
                isAccessible = true
            }
            val closedServer = field.get(connection) as WarpRoutedSocksServer
            val repeated = JSONObject(connection.createTelegramWssEngineConfig("{\"outbounds\":[]}"))
            assertEquals(firstPort, repeated.getInt("warpSocksPort"))

            closedServer.close()
            val recreated = JSONObject(connection.createTelegramWssEngineConfig("{\"outbounds\":[]}"))
            val replacement = field.get(connection)
            assertNotNull(replacement)
            assertNotSame(closedServer, replacement)
            assertTrue(recreated.getInt("warpSocksPort") in 1..65_535)
            assertTrue(connection.snapshot().sessionPresent)
        } finally {
            assertTrue(connection.stopAndClose())
            restoreProperty("os.name", originalOsName)
        }
        assertEquals(1, session.closeCalls)
    }

    private fun profile(): DesktopWarpProfile = when (
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32, fd00::2/128
            DNS = 1.1.1.1
            MTU = 1280

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 198.51.100.12:2408
            PersistentKeepalive = 25
            """.trimIndent(),
        )
    ) {
        is DesktopWarpProfileResult.Parsed -> parsed.profile
        else -> error("Test WARP profile must parse")
    }

    private fun restoreProperty(name: String, value: String?) {
        if (value == null) System.clearProperty(name) else System.setProperty(name, value)
    }

    private class RecordingSession : AutoCloseable {
        var closeCalls = 0
            private set

        override fun close() {
            closeCalls++
        }
    }
}
