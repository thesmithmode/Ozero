package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient

class DesktopWarpConnectionStartupAttemptTest {
    @Test
    fun `Windows proof cannot verify a replacement WARP generation`() {
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    WindowsNetworkBrokerClient.WindowsWarpBrokerSession(
                        "ozero-warp0", AutoCloseable {}, verifyLease = { "ozero-warp0" },
                    ),
                    dnsServers = listOf("1.1.1.1", "2606:4700:4700::1111"),
                )
            },
        )
        val verified = LinuxPolicyProbeResult.Verified(DesktopIpInfo("8.8.8.8", null, null, null))
        try {
            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, connection.connect(profile(), "one").get())
            val first = checkNotNull(connection.windowsProbeLease())
            assertEquals(listOf("1.1.1.1", "2606:4700:4700::1111"), first.dnsServers)
            assertTrue(
                connection.completeWindowsProbe(first.generation, LinuxPolicyProbeResult.Unavailable("No proof")),
            )
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            connection.disconnect()
            awaitSnapshot(connection) { it.state == DesktopWarpConnection.State.STOPPED && !it.operationPending }
            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, connection.connect(profile(), "two").get())
            val second = checkNotNull(connection.windowsProbeLease())
            assertFalse(connection.completeWindowsProbe(first.generation, verified))
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            assertTrue(connection.completeWindowsProbe(second.generation, verified))
            assertEquals(DesktopWarpConnection.State.VERIFIED, connection.snapshot().state)
            connection.disconnect()
            awaitSnapshot(connection) { it.state == DesktopWarpConnection.State.STOPPED && !it.operationPending }
            assertFalse(connection.withCurrentWindowsVerifiedProbe(second.generation) { error("stale proof") })
            assertFalse(connection.completeWindowsProbe(second.generation, verified))
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `Windows IPv4-only full tunnel does not activate a retired SOCKS route`() {
        val config = profile().config.copy(
            interfaceAddressV6 = "",
            allowedIps = listOf("0.0.0.0/0"),
        )
        val routePlan = DesktopWarpRoutePlanFactory.create(config, linux = false).routePlan

        assertFalse(shouldEnableWindowsWarpSocks(routePlan))
    }

    @Test
    fun `Windows IPv6-only full tunnel does not expose an IPv4-only WARP SOCKS endpoint`() {
        val config = profile().config.copy(
            interfaceAddressV4 = "",
            allowedIps = listOf("::/0"),
        )
        val routePlan = DesktopWarpRoutePlanFactory.create(config, linux = false).routePlan

        assertFalse(shouldEnableWindowsWarpSocks(routePlan))
    }

    @Test
    fun `egress route plan preserves endpoint bypass without owning system routes`() {
        val plan = DesktopWarpRoutePlanFactory.create(profile().config, linux = true, egressOnly = true).routePlan

        assertTrue(plan.egressOnly)
        assertTrue(plan.tunnelRoutes.isEmpty())
        assertTrue(plan.bypassRoutes.isNotEmpty())
        assertTrue(plan.dnsServers.isEmpty())
    }

    @Test
    fun `Linux helper readiness follows peer handshake verification`() {
        val lease = LinuxHelperSessionLease(
            leaseId = "12345678-1234-4234-8234-123456789abc",
            ready = LinuxHelperReady(ready = "READY"),
            exitSignal = CompletableFuture(),
            stopAction = {},
        )
        val session = LinuxWarpSessionProvider.LinuxWarpSession(lease)

        assertTrue(session.isAlive())
        assertTrue(session.peerHandshakeConfirmed)
    }

    @Test
    fun `egress target is published only after adapter readiness`() {
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = RecordingSession(),
                    interfaceName = "ozero123456789",
                    upstreamHosts = listOf("warp.example", "198.51.100.1"),
                    peerHandshakeConfirmed = true,
                )
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(profile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            val target = connection.egressTarget() ?: error("Expected a ready WARP egress target")
            assertEquals("ozero123456789", target.interfaceName)
            assertEquals(listOf("warp.example", "198.51.100.1"), target.upstreamHosts)
            assertTrue(target.ready)
            assertTrue(target.peerHandshakeConfirmed)
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(null, connection.egressTarget())
    }

    @Test
    fun `clean routing conflict passes consent on retry and closes the egress before returning`() {
        var closeCount = 0
        val consents = mutableListOf<Boolean>()
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, consent ->
                consents += consent
                if (consent) {
                    DesktopWarpConnection.StartupOutcome.Started(
                        session = AutoCloseable { closeCount++ },
                        interfaceName = "ozero123456789",
                        upstreamHosts = listOf("198.51.100.1"),
                    )
                } else {
                    DesktopWarpConnection.StartupOutcome.Failed(
                        LinuxHelperBrokerException(
                            "Conflict",
                            errorCode = "ROUTE_CONFLICT",
                            conflictInterface = "tun0",
                        ),
                    )
                }
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connectEgressOnly(profile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            val snapshot = connection.snapshot()
            val failure = warpStartupFailureOutcome(true, snapshot.errorMessage, snapshot.diagnosticFailure)
            assertEquals("ROUTE_CONFLICT", failure.errorCode)
            assertEquals("tun0", failure.conflictInterface)
            assertFalse(snapshot.sessionPresent)

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(profile(), "Primary", consentHandover = true).get(2, TimeUnit.SECONDS),
            )
            connection.closeEgressSession()

            assertEquals(listOf(false, true), consents)
            assertEquals(1, closeCount)
            assertFalse(connection.snapshot().sessionPresent)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `Linux egress only WARP uses broker route connector and closes its route first`() {
        val originalOsName = System.getProperty("os.name")
        val cleanup = mutableListOf<String>()
        val parentLeaseId = "12345678-1234-4234-8234-123456789abc"
        val parentLease = LinuxHelperSessionLease(
            parentLeaseId,
            LinuxHelperReady(ready = "READY"),
            CompletableFuture(),
        ) { cleanup += "warp-parent" }
        val linuxSession = LinuxWarpSessionProvider.LinuxWarpSession(parentLease)
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = linuxSession,
                    interfaceName = "ozero-warp0",
                    upstreamHosts = listOf("198.51.100.1"),
                )
            },
            linuxScopedConnectorFactory = { leaseId, interfaceName ->
                assertEquals(parentLeaseId, leaseId)
                assertEquals("ozero-warp0", interfaceName)
                object : WarpTargetSocketConnector {
                    override fun connect(
                        target: InetSocketAddress,
                        timeoutMillis: Int,
                    ): WarpTargetSocketConnection = throw IOException("no client should connect")

                    override fun close() {
                        cleanup += "telegram-route"
                    }
                }
            },
        )

        try {
            System.setProperty("os.name", "Linux")
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(profile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            val config = JSONObject(connection.createRoutedSocksConfig("{}"))
            assertTrue(config.getInt("warpSocksPort") in 1..65535)
            assertTrue(connection.stopAndClose())
            assertEquals(listOf("telegram-route", "warp-parent"), cleanup)
        } finally {
            if (originalOsName == null) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", originalOsName)
            }
            connection.stopAndClose()
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `Telegram relay refuses a Linux egress peer without complete IPv4 routing`() {
        val parent = LinuxHelperSessionLease(
            leaseId = "12345678-1234-4234-8234-123456789abc",
            ready = LinuxHelperReady(ready = "READY"),
            exitSignal = CompletableFuture(),
            stopAction = {},
        )
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = LinuxWarpSessionProvider.LinuxWarpSession(parent),
                    interfaceName = "ozero123456789",
                    upstreamHosts = listOf("198.51.100.1"),
                )
            },
            linuxScopedConnectorFactory = { _, _ -> error("No relay without IPv4 peer routing") },
        )
        val original = profile()
        val ipv6Profile = original.withConfig(original.config.copy(allowedIps = listOf("::/0")))
        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(ipv6Profile, "IPv6 only").get(2, TimeUnit.SECONDS),
            )
            for (full in listOf(false, true)) {
                val refusal = assertThrows(IllegalStateException::class.java) {
                    connection.createRoutedSocksConfig("{}", fullLinuxFallback = full)
                }
                assertEquals("WARP SOCKS requires a complete IPv4 WARP peer route.", refusal.message)
            }
            assertFalse(connection.fullLinuxFallbackIpv6Available())
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `startup future remains active after later runtime failure`() {
        val runtimeExit = CompletableFuture<Int>()
        val session = RecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = session,
                    peerHandshakeConfirmed = true,
                    onExit = runtimeExit,
                )
            },
        )

        try {
            val attempt = connection.connect(profile(), "Primary")

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                attempt.get(2, TimeUnit.SECONDS),
            )
            awaitSnapshot(connection) {
                !it.operationPending &&
                    it.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED
            }
            runtimeExit.complete(1)
            awaitSnapshot(connection) { it.state == DesktopWarpConnection.State.FAILED }

            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, attempt.getNow(null))
            assertFalse(connection.snapshot().peerHandshakeConfirmed)
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, session.closeCount.get())
    }

    @Test
    fun `successful startup future completes after the active snapshot is settled`() {
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(RecordingSession())
            },
        )

        try {
            val attempt = connection.connect(profile(), "Primary")
            val snapshotAtCompletion = attempt.thenApply { connection.snapshot() }

            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, attempt.get(2, TimeUnit.SECONDS))
            val snapshot = snapshotAtCompletion.get(2, TimeUnit.SECONDS)
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, snapshot.state)
            assertFalse(snapshot.operationPending)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `WARP SOCKS endpoint is stopped before its route lease`() {
        val port = AtomicReference<Int?>()
        val session = AutoCloseable {
            val activePort = port.get() ?: error("SOCKS endpoint was not configured")
            assertThrows(IOException::class.java) {
                Socket("127.0.0.1", activePort).use { }
            }
        }
        // Windows WARP SOCKS needs a published egress target, not just a route lease.
        // The existing egress-only provider can publish one; the SOCKS server still binds loopback.
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val connection = if (windows) {
            DesktopWarpConnection(egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = session,
                    interfaceName = "ozero123456789",
                    upstreamHosts = listOf("warp.example", "198.51.100.1"),
                    peerHandshakeConfirmed = true,
                )
            })
        } else {
            DesktopWarpConnection(startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = session,
                    routedSocksAllowed = true,
                )
            })
        }

        try {
            val attempt = if (windows) {
                connection.connectEgressOnly(profile(), "Primary")
            } else {
                connection.connect(profile(), "Primary")
            }
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                attempt.get(2, TimeUnit.SECONDS),
            )
            awaitSnapshot(connection) {
                !it.operationPending &&
                    it.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED
            }
            val config = JSONObject(connection.createRoutedSocksConfig("{}"))
            val socksPort = config.getInt("warpSocksPort")
            assertTrue(socksPort in 1..65535)
            port.set(socksPort)
            assertTrue(connection.stopAndClose())
            assertEquals(connection.snapshot(), connection.observedState.value.snapshot)
            assertFalse(connection.observedState.value.snapshot.operationPending)
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `Windows WARP SOCKS refuses without a verified WARP adapter`() {
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = RecordingSession(),
                    routedSocksAllowed = true,
                )
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            awaitSnapshot(connection) {
                !it.operationPending &&
                    it.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED
            }
            val refusal = assertThrows(IllegalStateException::class.java) {
                connection.createRoutedSocksConfig("{}")
            }
            assertEquals("A verified WARP adapter is required for WARP SOCKS on Windows.", refusal.message)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `startup failure reports cleanup complete when no cleanup lease remains`() {
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(IllegalStateException("startup failed"))
            },
        )

        try {
            val attempt = connection.connect(profile(), "Primary")

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                attempt.get(2, TimeUnit.SECONDS),
            )
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.FAILED }
            assertEquals("startup failed", connection.snapshot().diagnosticFailure?.message)
            assertFalse(connection.snapshot().sessionPresent)
            assertTrue(connection.stopAndClose())
            assertEquals(connection.snapshot(), connection.observedState.value.snapshot)
            assertFalse(connection.observedState.value.snapshot.operationPending)
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `close after disconnect is idempotent when failed startup left no session`() {
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(IllegalStateException("startup failed"))
            },
        )

        assertEquals(
            DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
            connection.connect(profile(), "Primary").get(2, TimeUnit.SECONDS),
        )
        awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.FAILED }

        try {
            connection.disconnect()
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED }
            assertFalse(connection.snapshot().sessionPresent)
            assertTrue(connection.stopAndClose())
            assertEquals(connection.snapshot(), connection.observedState.value.snapshot)
            assertFalse(connection.observedState.value.snapshot.operationPending)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `clean WARP startup failure can be retried without restarting the desktop app`() {
        val attempts = AtomicInteger()
        val retrySession = RecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                if (attempts.incrementAndGet() == 1) {
                    DesktopWarpConnection.StartupOutcome.Failed(IllegalStateException("authorization timed out"))
                } else {
                    DesktopWarpConnection.StartupOutcome.Started(retrySession)
                }
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(profile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.FAILED }
            assertFalse(connection.snapshot().sessionPresent)

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            assertEquals(2, attempts.get())
            assertEquals(null, connection.snapshot().errorMessage)
            assertTrue(connection.snapshot().diagnosticFailure == null)
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, retrySession.closeCount.get())
    }

    @Test
    fun `recoverable WARP failure clears only after cleanup completed`() {
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(IllegalStateException("startup failed"))
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(profile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.FAILED }
            assertFalse(connection.snapshot().sessionPresent)

            connection.clearRecoverableFailure()
            assertEquals(connection.snapshot(), connection.observedState.value.snapshot)
            assertFalse(connection.observedState.value.snapshot.operationPending)

            assertEquals(DesktopWarpConnection.State.STOPPED, connection.snapshot().state)
            assertEquals(null, connection.snapshot().errorMessage)
            assertEquals(null, connection.snapshot().diagnosticFailure)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `pending WARP cleanup cannot be cleared as a recoverable failure`() {
        val pendingCleanup = RecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(
                    IllegalStateException("startup failed"),
                    pendingCleanup,
                )
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                connection.connect(profile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.FAILED }
            assertTrue(connection.snapshot().sessionPresent)

            connection.clearRecoverableFailure()

            assertEquals(DesktopWarpConnection.State.FAILED, connection.snapshot().state)
            assertTrue(connection.snapshot().errorMessage.orEmpty().contains("очистить"))
            assertTrue(connection.stopAndClose())
            assertEquals(1, pendingCleanup.closeCount.get())
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `foreign routing rule failure gives safe instructions without exposing helper details`() {
        val helperFailure = RouteConfigurationException(
            "A conflicting VPN route policy is active; disconnect the other VPN and retry. " +
                "Ozero left existing routes unchanged.",
        )
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(helperFailure)
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(profile(), "Primary").get(2, TimeUnit.SECONDS),
            )

            val snapshot = connection.snapshot()
            assertTrue(snapshot.errorMessage.orEmpty().contains("Отключите другой VPN и повторите подключение"))
            assertEquals(helperFailure.message, snapshot.diagnosticFailure?.message)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `wrapped Linux handshake failure keeps its actionable presentation`() {
        val failure = LinuxHelperBrokerException(
            "The network helper could not complete the request",
            IllegalStateException("The WARP peer did not complete a handshake"),
        )
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ -> DesktopWarpConnection.StartupOutcome.Failed(failure) },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(profile(), "Primary").get(2, TimeUnit.SECONDS),
            )

            val message = connection.snapshot().errorMessage.orEmpty()
            assertTrue(message.contains("peer не ответил на handshake"))
            assertFalse(message.contains("systemd-resolved"))
            assertEquals(failure, connection.snapshot().diagnosticFailure)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `cancel during startup closes the session and finishes stopped`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = RecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                DesktopWarpConnection.StartupOutcome.Started(session, peerHandshakeConfirmed = false)
            },
        )

        try {
            val attempt = connection.connect(profile(), "Primary")
            val snapshotAtCompletion = attempt.thenApply { connection.snapshot() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()

            assertEquals(DesktopWarpConnection.StartupAttemptResult.Cancelled, attempt.get(5, TimeUnit.SECONDS))
            val snapshot = snapshotAtCompletion.get(2, TimeUnit.SECONDS)
            assertEquals(DesktopWarpConnection.State.STOPPED, snapshot.state)
            assertFalse(snapshot.operationPending)
            assertEquals(null, snapshot.errorMessage)
            assertEquals(null, snapshot.diagnosticFailure)
            assertEquals(1, session.closeCount.get())
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `cancelled startup retains a lease when cancellation cleanup fails and disconnect retries it`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closeAttempts = AtomicInteger()
        val closeFailure = IllegalStateException("private cancellation cleanup detail")
        val session = AutoCloseable {
            if (closeAttempts.incrementAndGet() == 1) throw closeFailure
        }
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                DesktopWarpConnection.StartupOutcome.Started(session)
            },
        )

        try {
            val attempt = connection.connect(profile(), "Primary")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                attempt.get(5, TimeUnit.SECONDS),
            )
            val pending = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.FAILED, pending.state)
            assertFalse(pending.operationPending)
            assertTrue(pending.sessionPresent)
            assertEquals(closeFailure, pending.diagnosticFailure)
            assertFalse(pending.errorMessage.orEmpty().contains("private cancellation cleanup detail"))

            connection.disconnect()
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED }
            assertEquals(2, closeAttempts.get())
            assertFalse(connection.snapshot().sessionPresent)
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `already exited native session settles failure before startup future completes`() {
        val exited = CompletableFuture<Int>().apply { complete(1) }
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = RecordingSession(),
                    onExit = exited,
                )
            },
        )

        try {
            val attempt = connection.connect(profile(), "Primary")
            val snapshotAtCompletion = attempt.thenApply { connection.snapshot() }

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                attempt.get(2, TimeUnit.SECONDS),
            )
            val snapshot = snapshotAtCompletion.get(2, TimeUnit.SECONDS)
            assertEquals(DesktopWarpConnection.State.FAILED, snapshot.state)
            assertFalse(snapshot.operationPending)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `first connect cancellation still cancels an active WARP transport`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = RecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                DesktopWarpConnection.StartupOutcome.Started(session, peerHandshakeConfirmed = false)
            },
        )

        try {
            val attempt = connection.connect(profile(), "First connect")
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val cancelled = cancelWarpConnectAttempt(
                cancelFirstConnect = { true },
                cancelRegistration = { false },
                cancelConnection = connection::cancelConnect,
                cancelPolicyRuntime = { false },
            )
            release.countDown()

            assertTrue(cancelled)
            assertEquals(DesktopWarpConnection.StartupAttemptResult.Cancelled, attempt.get(5, TimeUnit.SECONDS))
            assertEquals(1, session.closeCount.get())
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `cancel racing session publication agrees with the committed startup result`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val startRace = CountDownLatch(1)
        val session = RecordingSession()
        val cancelResult = AtomicReference<Boolean>()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                DesktopWarpConnection.StartupOutcome.Started(session)
            },
        )
        val attempt = connection.connect(profile(), "Primary")
        val cancelThread = Thread {
            check(startRace.await(5, TimeUnit.SECONDS))
            cancelResult.set(connection.cancelConnect())
        }.apply { start() }

        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            startRace.countDown()
            release.countDown()
            cancelThread.join(5_000)
            assertFalse(cancelThread.isAlive)
            val result = attempt.get(5, TimeUnit.SECONDS)
            val snapshot = connection.snapshot()
            assertFalse(snapshot.operationPending)
            if (cancelResult.get() == true) {
                assertEquals(DesktopWarpConnection.StartupAttemptResult.Cancelled, result)
                assertEquals(DesktopWarpConnection.State.STOPPED, snapshot.state)
                assertEquals(1, session.closeCount.get())
            } else {
                assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, result)
                assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, snapshot.state)
                assertEquals(0, session.closeCount.get())
            }
        } finally {
            release.countDown()
            cancelThread.join(1_000)
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `startup failure reports pending cleanup until disconnect closes retained lease`() {
        val lease = RecordingSession()
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Failed(
                    failure = IllegalStateException("startup failed"),
                    pendingCleanup = lease,
                )
            },
        )

        try {
            val attempt = connection.connect(profile(), "Primary")

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                attempt.get(2, TimeUnit.SECONDS),
            )
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.FAILED }
            connection.disconnect()
            awaitSnapshot(connection) { !it.operationPending && it.state == DesktopWarpConnection.State.STOPPED }

            assertEquals(1, lease.closeCount.get())
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                attempt.getNow(null),
            )
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `failed close retains the WARP lease and a later close can complete cleanup`() {
        val closeAttempts = AtomicInteger()
        val closeFailure = IllegalStateException("private helper cleanup detail")
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = AutoCloseable {
                        if (closeAttempts.incrementAndGet() == 1) throw closeFailure
                    },
                )
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            assertFalse(connection.stopAndClose())
            val failedCleanup = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.FAILED, failedCleanup.state)
            assertTrue(failedCleanup.sessionPresent)
            assertEquals(closeFailure, failedCleanup.diagnosticFailure)
            assertFalse(failedCleanup.errorMessage.orEmpty().contains("private helper cleanup detail"))

            assertTrue(connection.stopAndClose())
            val cleaned = connection.snapshot()
            assertEquals(DesktopWarpConnection.State.STOPPED, cleaned.state)
            assertFalse(cleaned.sessionPresent)
            assertEquals(2, closeAttempts.get())
        } finally {
            connection.stopAndClose()
        }
    }

    private fun awaitSnapshot(
        connection: DesktopWarpConnection,
        predicate: (DesktopWarpConnection.Snapshot) -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (predicate(connection.snapshot())) return
            Thread.sleep(10)
        }
        assertFalse(true, "Timed out waiting for WARP snapshot: ${connection.snapshot()}")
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
            Endpoint = 198.51.100.1:2408
            PersistentKeepalive = 25
            """.trimIndent(),
        )
    ) {
        is DesktopWarpProfileResult.Parsed -> parsed.profile
        else -> error("Test WARP profile must parse")
    }

    private class RecordingSession : AutoCloseable {
        val closeCount = AtomicInteger()

        override fun close() {
            closeCount.incrementAndGet()
        }
    }
}
