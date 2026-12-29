package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.DesktopWarpNetworkObserver
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperDependency

@ResourceLock(Resources.SYSTEM_PROPERTIES)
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
    fun `WARP SOCKS rejects stopped and active sessions without a routed WARP lease`() {
        val stopped = DesktopWarpConnection()
        try {
            val stoppedFailure = assertThrows(IllegalStateException::class.java) {
                stopped.createRoutedSocksConfig("{}")
            }
            assertEquals("An active WARP route lease is required for WARP SOCKS.", stoppedFailure.message)
        } finally {
            assertTrue(stopped.stopAndClose())
        }

        val session = RecordingSession()
        val activeWithoutRoute = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(session) },
        )
        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                activeWithoutRoute.connect(profile(), "No routed SOCKS").get(2, TimeUnit.SECONDS),
            )
            assertThrows(IllegalStateException::class.java) {
                activeWithoutRoute.createRoutedSocksConfig("{}")
            }
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, activeWithoutRoute.snapshot().state)
        } finally {
            assertTrue(activeWithoutRoute.stopAndClose())
        }
        assertEquals(1, session.closeCalls)
    }

    @Test
    fun `physical network change un-verifies only the matching WARP generation until reconnect`() {
        val session = RecordingSession()
        DesktopWarpConnection(
            startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(session) },
        ).use { connection ->
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Physical network guard").get(5, TimeUnit.SECONDS),
            )
            val generation = checkNotNull(connection.activeNetworkGuardGeneration())
            assertTrue(connection.markVerified())
            assertFalse(connection.markPhysicalNetworkChanged(generation - 1))
            assertEquals(DesktopWarpConnection.State.VERIFIED, connection.snapshot().state)

            assertTrue(connection.markPhysicalNetworkChanged(generation))
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            assertTrue(connection.snapshot().errorMessage.orEmpty().contains("Отключите и подключите WARP снова"))
            assertFalse(connection.markVerified())
            assertFalse(connection.markPhysicalNetworkChanged(generation + 1))
        }
        assertEquals(1, session.closeCalls)
    }

    @Test
    fun `address change on the same gateway un-verifies the owned WARP session without exposing it`() = runBlocking {
        DesktopWarpConnection(
            startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Started(RecordingSession()) },
        ).use { connection ->
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Physical address change").get(5, TimeUnit.SECONDS),
            )
            val generation = checkNotNull(connection.activeNetworkGuardGeneration())
            var fingerprint = listOf("link:eth0:192.0.2.10", "gateway:192.0.2.1")
            val observer = DesktopWarpNetworkObserver(
                activeGeneration = connection::activeNetworkGuardGeneration,
                markChanged = connection::markPhysicalNetworkChanged,
                fingerprint = { fingerprint },
            )
            observer.observeSession(generation)
            assertTrue(connection.markVerified())
            observer.recheck()
            assertEquals(DesktopWarpConnection.State.VERIFIED, connection.snapshot().state)
            fingerprint = listOf("link:eth0:192.0.2.11", "gateway:192.0.2.1")
            observer.recheck()
            val snapshot = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, snapshot.state)
            assertFalse(connection.markVerified())
            assertFalse(snapshot.errorMessage.orEmpty().contains("192.0.2."))
        }
    }

    @Test
    fun `takeover cleanup atomically requires the live full tunnel generation and baseline`() {
        val closed = CountDownLatch(1)
        DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(AutoCloseable { closed.countDown() })
            },
        ).use { connection ->
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Takeover guard").get(5, TimeUnit.SECONDS),
            )
            val generation = checkNotNull(connection.activeNetworkGuardGeneration())
            assertFalse(connection.disconnectActiveNetworkGeneration(generation - 1) { true })
            assertFalse(connection.disconnectActiveNetworkGeneration(generation) { false })
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            assertTrue(connection.disconnectActiveNetworkGeneration(generation) { true })
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            assertFalse(connection.disconnectActiveNetworkGeneration(generation) { true })
        }
    }

    @Test
    fun `policy-owned WARP egress is not invalidated by the standalone physical route guard`() {
        val originalOsName = System.getProperty("os.name")
        val session = RecordingSession()
        try {
            System.setProperty("os.name", "Windows 11")
            DesktopWarpConnection(
                egressStartupOutcomeProvider = { _, _ ->
                    DesktopWarpConnection.StartupOutcome.Started(
                        session,
                        interfaceName = "ozero-warp0",
                        upstreamHosts = listOf("198.51.100.12"),
                    )
                },
            ).use { connection ->
                assertEquals(
                    DesktopWarpConnection.StartupAttemptResult.Active,
                    connection.connectEgressOnly(profile(), "Policy WARP egress").get(5, TimeUnit.SECONDS),
                )

                assertEquals(null, connection.activeNetworkGuardGeneration())
                assertFalse(connection.markPhysicalNetworkChanged(1))
                assertFalse(connection.disconnectActiveNetworkGeneration(1) { true })
                assertTrue(connection.snapshot().errorMessage == null)
                assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            }
        } finally {
            restoreProperty("os.name", originalOsName)
        }
        assertEquals(1, session.closeCalls)
    }

    @Test
    fun `Linux egress WSS requires a live helper-owned Linux session`() {
        val originalOsName = System.getProperty("os.name")
        val session = RecordingSession()
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = session,
                    interfaceName = "ozeroWarp1",
                    upstreamHosts = listOf("198.51.100.12"),
                )
            },
        )

        try {
            System.setProperty("os.name", "Linux")
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(profile(), "Linux egress").get(2, TimeUnit.SECONDS),
            )

            val failure = assertThrows(IllegalStateException::class.java) {
                connection.createRoutedSocksConfig("{}")
            }
            assertEquals("A live Linux WARP session is required for scoped egress routing.", failure.message)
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
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = session,
                    interfaceName = "ozeroWarp1",
                    upstreamHosts = listOf("198.51.100.12"),
                )
            },
        )

        try {
            System.setProperty("os.name", "Windows 11")
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(profile(), "Windows egress").get(2, TimeUnit.SECONDS),
            )

            val first = JSONObject(connection.createRoutedSocksConfig("{\"outbounds\":[]}"))
            val firstPort = first.getInt("warpSocksPort")
            assertTrue(firstPort in 1..65_535)
            assertTrue(first.getString("warpSocksUsername").isNotBlank())
            assertTrue(first.getString("warpSocksPassword").isNotBlank())

            val field = DesktopWarpConnection::class.java.getDeclaredField("routedSocksLease").apply {
                isAccessible = true
            }
            val lease = field.get(connection) as DesktopWarpRoutedSocksLease
            val closedServer = checkNotNull(lease.server)
            val repeated = JSONObject(connection.createRoutedSocksConfig("{\"outbounds\":[]}"))
            assertEquals(firstPort, repeated.getInt("warpSocksPort"))

            closedServer.close()
            val recreated = JSONObject(connection.createRoutedSocksConfig("{\"outbounds\":[]}"))
            val replacement = lease.server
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

    @Test
    fun `nested helper failures expose actionable text without leaking diagnostics`() {
        val failures = listOf(
            LinuxHelperBrokerException("private detail", missingDependency = LinuxHelperDependency.NETWORK_MANAGER) to
                "network-manager",
            LinuxHelperBrokerException("private detail", errorCode = "ROUTING_POLICY_UNVERIFIED") to
                "раннее правило маршрутизации",
            IOException("An earlier routing policy rule can bypass the Ozero tunnel: private detail") to
                "другого VPN",
        )
        for ((failure, hint) in failures) {
            val cause = IOException().apply { initCause(failure) }
            DesktopWarpConnection(
                startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Failed(cause) },
            ).use { connection ->
                val result = connection.connect(profile(), "Local").get(5, TimeUnit.SECONDS)
                assertEquals(DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete, result)
                val snapshot = connection.snapshot()
                assertEquals(cause, snapshot.diagnosticFailure)
                val message = checkNotNull(snapshot.errorMessage)
                assertTrue(hint in message)
                assertFalse("private detail" in message)
            }
        }
    }

    @Test
    fun `cyclic causes without a platform name fall back to the supported platform guidance`() {
        val cause = IOException()
        cause.initCause(IOException("private detail", cause))
        val original = System.clearProperty("os.name")
        try {
            DesktopWarpConnection(
                startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Failed(cause) },
            ).use { connection ->
                val result = connection.connect(profile(), "Local").get(5, TimeUnit.SECONDS)
                assertEquals(DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete, result)
                val message = connection.snapshot().errorMessage
                assertEquals("WARP доступен только на Linux x64 и Windows x64.", message)
            }
        } finally {
            restoreProperty("os.name", original)
        }
    }

    @Test
    fun `disconnect while egress cleanup is blocked cannot double close or reset the lease`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closes = AtomicInteger()
        val lease = AutoCloseable {
            closes.incrementAndGet()
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(lease, "ozeroWarp1", listOf("198.51.100.12"))
            },
        ).use { connection ->
            connection.disconnect()
            connection.closeEgressSession()
            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            val attempt = connection.connectEgressOnly(profile(), "Local").get(5, TimeUnit.SECONDS)
            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, attempt)
            connection.disconnect()
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val stopping = connection.observedState.value
                assertEquals(DesktopWarpConnection.State.STOPPING, stopping.snapshot.state)
                assertTrue(stopping.snapshot.sessionPresent)
                connection.clearRecoverableFailure()
                connection.disconnect()
                assertThrows(IllegalStateException::class.java) { connection.closeEgressSession() }
                assertEquals(stopping, connection.observedState.value)
            } finally {
                release.countDown()
            }
            assertTrue(connection.stopAndClose())
            connection.disconnect()
            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().sessionPresent)
            assertEquals(1, closes.get())
        }
    }

    @Test
    fun `runtime exit revokes the active relay and keeps session ownership until cleanup`() {
        val exit = CompletableFuture<Int>()
        val original = System.setProperty("os.name", "Linux")
        val session = RecordingSession()
        try {
            DesktopWarpConnection(
                startupOutcomeProvider = { _, _ ->
                    DesktopWarpConnection.StartupOutcome.Started(session, onExit = exit, routedSocksAllowed = true)
                },
            ).use { connection ->
                val attempt = connection.connect(profile(), "Local").get(5, TimeUnit.SECONDS)
                assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, attempt)
                val config = JSONObject(connection.createRoutedSocksConfig("{}"))
                assertTrue(config.getInt("warpSocksPort") in 1..65_535)
                val field = DesktopWarpConnection::class.java.getDeclaredField("routedSocksLease")
                field.isAccessible = true
                val lease = field.get(connection) as DesktopWarpRoutedSocksLease
                val server = checkNotNull(lease.server)
                assertFalse(server.isClosed())
                exit.complete(1)
                assertTrue(server.isClosed())
                assertEquals(DesktopWarpConnection.State.FAILED, connection.snapshot().state)
                assertTrue(connection.snapshot().sessionPresent)
                assertThrows(IllegalStateException::class.java) { connection.createRoutedSocksConfig("{}") }
            }
        } finally {
            restoreProperty("os.name", original)
        }
        assertEquals(1, session.closeCalls)
    }

    @Test
    fun `pending cleanup keeps platform guidance and does not expose the startup failure`() {
        val original = System.getProperty("os.name")
        val architecture = System.setProperty("os.arch", "amd64")
        try {
            for ((name, hint) in listOf("Windows 11" to "сетевые правила Windows", "Unknown" to "очистку WARP")) {
                System.setProperty("os.name", name)
                val session = RecordingSession()
                DesktopWarpConnection(
                    startupOutcomeProvider = { _, _ ->
                        DesktopWarpConnection.StartupOutcome.Failed(IOException("private detail"), session)
                    },
                ).use { connection ->
                    val result = connection.connect(profile(), "Local").get(5, TimeUnit.SECONDS)
                    assertEquals(DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending, result)
                    val message = checkNotNull(connection.snapshot().errorMessage)
                    assertTrue(hint in message)
                    assertFalse("private detail" in message)
                    assertTrue(connection.snapshot().sessionPresent)
                }
                assertEquals(1, session.closeCalls)
            }
        } finally {
            restoreProperty("os.name", original)
            restoreProperty("os.arch", architecture)
        }
    }

    private fun profile(): DesktopWarpProfile = when (
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = ${java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 1 })}
            Address = 10.64.0.2/32, fd00::2/128
            DNS = 1.1.1.1
            MTU = 1280

            [Peer]
            PublicKey = ${java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 1 })}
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
