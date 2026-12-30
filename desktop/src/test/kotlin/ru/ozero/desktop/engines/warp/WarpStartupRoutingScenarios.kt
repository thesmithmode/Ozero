package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient

internal object WarpStartupRoutingScenarios {
    fun verifyWindowsProbeGeneration() {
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
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(startupAttemptProfile(), "one").get(),
            )
            val first = checkNotNull(connection.windowsProbeLease())
            assertEquals(listOf("1.1.1.1", "2606:4700:4700::1111"), first.dnsServers)
            assertTrue(
                connection.completeWindowsProbe(first.generation, LinuxPolicyProbeResult.Unavailable("No proof")),
            )
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            connection.disconnect()
            awaitStartupAttemptSnapshot(connection) {
                it.state == DesktopWarpConnection.State.STOPPED && !it.operationPending
            }
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(startupAttemptProfile(), "two").get(),
            )
            val second = checkNotNull(connection.windowsProbeLease())
            assertFalse(connection.completeWindowsProbe(first.generation, verified))
            assertEquals(DesktopWarpConnection.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            assertTrue(connection.completeWindowsProbe(second.generation, verified))
            assertEquals(DesktopWarpConnection.State.VERIFIED, connection.snapshot().state)
            connection.disconnect()
            awaitStartupAttemptSnapshot(connection) {
                it.state == DesktopWarpConnection.State.STOPPED && !it.operationPending
            }
            assertFalse(connection.withCurrentWindowsVerifiedProbe(second.generation) { error("stale proof") })
            assertFalse(connection.completeWindowsProbe(second.generation, verified))
        } finally {
            connection.stopAndClose()
        }
    }

    fun verifyWindowsIpv4OnlyDisablesRetiredSocksRoute() {
        val config = startupAttemptProfile().config.copy(
            interfaceAddressV6 = "",
            allowedIps = listOf("0.0.0.0/0"),
        )
        val routePlan = DesktopWarpRoutePlanFactory.create(config, linux = false).routePlan

        assertFalse(shouldEnableWindowsWarpSocks(routePlan))
    }

    fun verifyWindowsIpv6OnlyDisablesRoutedSocks() {
        val config = startupAttemptProfile().config.copy(
            interfaceAddressV4 = "",
            allowedIps = listOf("::/0"),
        )
        val routePlan = DesktopWarpRoutePlanFactory.create(config, linux = false).routePlan

        assertFalse(shouldEnableWindowsWarpSocks(routePlan))
    }

    fun verifyEgressRouteOwnership() {
        val plan = DesktopWarpRoutePlanFactory.create(
            startupAttemptProfile().config, linux = true, egressOnly = true,
        ).routePlan

        assertTrue(plan.egressOnly)
        assertTrue(plan.tunnelRoutes.isEmpty())
        assertTrue(plan.bypassRoutes.isNotEmpty())
        assertTrue(plan.dnsServers.isEmpty())
    }

    fun verifyLinuxHandshakeReadiness() {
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

    fun verifyEgressTargetReadiness() {
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = WarpStartupAttemptRecordingSession(),
                    interfaceName = "ozero123456789",
                    upstreamHosts = listOf("warp.example", "198.51.100.1"),
                    peerHandshakeConfirmed = true,
                )
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(startupAttemptProfile(), "Primary").get(2, TimeUnit.SECONDS),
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

    fun verifyEgressHandoverRetry() {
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
                connection.connectEgressOnly(startupAttemptProfile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            val snapshot = connection.snapshot()
            val failure = warpStartupFailureOutcome(true, snapshot.errorMessage, snapshot.diagnosticFailure)
            assertEquals("ROUTE_CONFLICT", failure.errorCode)
            assertEquals("tun0", failure.conflictInterface)
            assertFalse(snapshot.sessionPresent)

            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connectEgressOnly(startupAttemptProfile(), "Primary", consentHandover = true)
                    .get(2, TimeUnit.SECONDS),
            )
            connection.closeEgressSession()

            assertEquals(listOf(false, true), consents)
            assertEquals(1, closeCount)
            assertFalse(connection.snapshot().sessionPresent)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    fun verifyLinuxEgressConnectorCleanup() {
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
                connection.connectEgressOnly(startupAttemptProfile(), "Primary").get(2, TimeUnit.SECONDS),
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

    fun verifyLinuxEgressIpv4Requirement() {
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
        val original = startupAttemptProfile()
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

    fun verifySocksStopsBeforeRouteLease() {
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
                connection.connectEgressOnly(startupAttemptProfile(), "Primary")
            } else {
                connection.connect(startupAttemptProfile(), "Primary")
            }
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                attempt.get(2, TimeUnit.SECONDS),
            )
            awaitStartupAttemptSnapshot(connection) {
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

    fun verifyWindowsSocksRequiresVerifiedAdapter() {
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = WarpStartupAttemptRecordingSession(),
                    routedSocksAllowed = true,
                )
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(startupAttemptProfile(), "Primary").get(2, TimeUnit.SECONDS),
            )
            awaitStartupAttemptSnapshot(connection) {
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
}

internal fun awaitStartupAttemptSnapshot(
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

internal fun startupAttemptProfile(): DesktopWarpProfile = when (
    val parsed = DesktopWarpProfile.parse(
        """
        [Interface]
        PrivateKey = ${Base64.getEncoder().encodeToString(ByteArray(32) { 1 })}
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

internal class WarpStartupAttemptRecordingSession : AutoCloseable {
    val closeCount = AtomicInteger()

    override fun close() {
        closeCount.incrementAndGet()
    }
}
