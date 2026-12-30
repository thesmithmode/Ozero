package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionStarting
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient

class DesktopWarpPlatformStartupMatrixTest {
    @Test
    fun `Linux cancellation before lease dispatch skips handover and allows a clean retry`() {
        val originalOs = System.getProperty("os.name")
        val originalArch = System.getProperty("os.arch")
        var starts = 0
        val cancellations = mutableListOf<Boolean>()
        val tokens = mutableListOf<AtomicBoolean>()
        lateinit var connection: DesktopWarpConnection
        connection = DesktopWarpConnection(
            linuxWarpSessionProviderFactory = { cancelRequested ->
                tokens += cancelRequested
                if (cancellations.isEmpty()) check(connection.cancelConnect())
                cancellations += cancelRequested.get()
                object : LinuxWarpSessionStarting {
                    override fun takePendingCleanupSession(): AutoCloseable? = null
                    override fun start(configIni: String, routePlan: RoutePlan, dnsServers: List<String>) =
                        linuxSession(CompletableFuture()).also { starts++ }
                }
            },
        )
        try {
            System.setProperty("os.name", "Linux")
            System.setProperty("os.arch", "amd64")
            val cancelled = connection.connectEgressOnly(profile(), "Cancelled", consentHandover = true)
            assertEquals(DesktopWarpConnection.StartupAttemptResult.Cancelled, cancelled.get(2, TimeUnit.SECONDS))
            assertEquals(listOf(true), cancellations)
            assertEquals(0, starts)
            assertFalse(connection.snapshot().sessionPresent)
            assertNull(connection.egressTarget())
            val retry = connection.connectEgressOnly(profile(), "Retry")
            assertEquals(DesktopWarpConnection.StartupAttemptResult.Active, retry.get(2, TimeUnit.SECONDS))
            assertEquals(listOf(true, false), cancellations)
            assertNotSame(tokens[0], tokens[1])
            assertEquals(1, starts)
        } finally {
            restoreProperty("os.name", originalOs)
            restoreProperty("os.arch", originalArch)
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `both platforms restrict routed SOCKS to IPv4 without a complete IPv6 route`() {
        val originalOs = System.getProperty("os.name")
        val originalArch = System.getProperty("os.arch")
        try {
            System.setProperty("os.arch", "amd64")
            for (os in listOf("Linux", "Windows 11")) {
                System.setProperty("os.name", os)
                for (ipv6Enabled in listOf(false, true)) {
                    assertRoutedSocksForPlatform(os, ipv6Enabled)
                }
            }
        } finally {
            restoreProperty("os.name", originalOs)
            restoreProperty("os.arch", originalArch)
        }
    }

    private fun assertRoutedSocksForPlatform(os: String, ipv6Enabled: Boolean) {
        var ipv4Only: Boolean? = null
        val connection = DesktopWarpConnection(
            linuxWarpSessionProviderFactory = {
                object : LinuxWarpSessionStarting {
                    override fun takePendingCleanupSession(): AutoCloseable? = null
                    override fun start(configIni: String, routePlan: RoutePlan, dnsServers: List<String>) =
                        linuxSession(CompletableFuture())
                }
            },
            windowsWarpSessionStarter = { _, _, _, _ ->
                WindowsNetworkBrokerClient.WindowsWarpBrokerSession("ozero-warp0", RecordingSession())
            },
            startupOutcomeDecorator = { _, _, outcome ->
                ipv4Only = (outcome as DesktopWarpConnection.StartupOutcome.Started).routedSocksIpv4Only
                outcome
            },
        )
        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                connection.connect(profile(), "dual stack", ipv6Enabled = ipv6Enabled).get(2, TimeUnit.SECONDS),
            )
            assertEquals(!ipv6Enabled, ipv4Only, os)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `platform routing selects supported runtime only for x64 hosts`() {
        val originalOsName = System.getProperty("os.name")
        val originalArchitecture = System.getProperty("os.arch")
        val cases = listOf(
            PlatformCase(
                "Linux",
                "amd64",
                "Подключение WARP не удалось. Проверьте " +
                    "nftables или работу службы systemd-resolved, " +
                    "установку helper/runtime и права pkexec.",
            ),
            PlatformCase(
                "Windows 11",
                "x86_64",
                "Подключение WARP не удалось. Проверьте установленную " +
                    "системную VPN-службу Windows и профиль.",
            ),
            PlatformCase("Linux", "aarch64", "WARP доступен только на Linux x64 и Windows x64."),
            PlatformCase("Windows 11", "arm64", "WARP доступен только на Linux x64 и Windows x64."),
            PlatformCase("Plan 9", "amd64", "WARP доступен только на Linux x64 и Windows x64."),
        )

        try {
            cases.forEach { case ->
                System.setProperty("os.name", case.osName)
                System.setProperty("os.arch", case.architecture)
                val connection = DesktopWarpConnection(
                    startupOutcomeProvider = { _, _ ->
                        DesktopWarpConnection.StartupOutcome.Failed(IOException("synthetic runtime failure"))
                    },
                )

                try {
                    assertEquals(
                        DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                        connection.connect(profile(), "${case.osName} ${case.architecture}").get(2, TimeUnit.SECONDS),
                    )
                    val snapshot = connection.snapshot()
                    assertEquals(case.expectedFailureText, snapshot.errorMessage)
                    assertTrue(snapshot.diagnosticFailure is IOException)
                    assertFalse(snapshot.operationPending)
                    assertFalse(snapshot.sessionPresent)
                } finally {
                    assertTrue(connection.stopAndClose())
                }
            }
        } finally {
            restoreProperty("os.name", originalOsName)
            restoreProperty("os.arch", originalArchitecture)
        }
    }

    @Test
    fun `Linux startup matrix passes normalized route request and publishes handshake state`() {
        val originalOsName = System.getProperty("os.name")
        val originalArchitecture = System.getProperty("os.arch")
        val dualStack = profile()
        val fullRoutes = setOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1")
        val rows = listOf(
            LinuxCase("full route", false, false, fullRoutes, true),
            LinuxCase(
                "IPv4 peer routes only",
                false,
                false,
                setOf("0.0.0.0/1", "128.0.0.0/1"),
                true,
                dualStack.withConfig(dualStack.config.copy(allowedIps = listOf("0.0.0.0/0"))),
            ),
            LinuxCase(
                "full routes without IPv6 tunnel address",
                false,
                false,
                fullRoutes,
                true,
                dualStack.withConfig(dualStack.config.copy(interfaceAddressV6 = "")),
            ),
            LinuxCase("LAN bypass", true, false, null, false),
            LinuxCase("egress only", false, true, emptySet(), false),
        )

        try {
            System.setProperty("os.name", "Linux")
            System.setProperty("os.arch", "x86_64")
            rows.forEach(::verifyLinuxStartup)
        } finally {
            restoreProperty("os.name", originalOsName)
            restoreProperty("os.arch", originalArchitecture)
        }
    }

    @Test
    fun `a dead Linux helper cannot authorize Telegram while its exit notification is pending`() {
        val helperExit = CompletableFuture<Int>()
        val notification = CompletableFuture<Int>()
        val connection = DesktopWarpConnection(
            egressStartupOutcomeProvider = { _, _ ->
                DesktopWarpConnection.StartupOutcome.Started(
                    session = linuxSession(helperExit),
                    interfaceName = "ozero123456789",
                    upstreamHosts = listOf("198.51.100.1"),
                    onExit = notification,
                )
            },
            linuxScopedConnectorFactory = { _, _ -> error("dead helper must not allocate a relay") },
        )
        connection.use {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                it.connectEgressOnly(profile(), "Egress").get(3, TimeUnit.SECONDS),
            )
            helperExit.complete(1)
            assertTrue(it.egressTarget()?.ready == true)
            val rejected = assertThrows(IllegalStateException::class.java) {
                connection.createRoutedSocksConfig("{}")
            }
            assertEquals("An active WARP route lease is required for WARP SOCKS.", rejected.message)
            it.closeEgressSession()
            val stopped = it.observedState.value
            notification.complete(1)
            assertEquals(DesktopWarpConnection.State.STOPPED, stopped.snapshot.state)
            assertEquals(stopped, it.observedState.value)
            assertNull(it.egressTarget())
        }
    }

    private fun verifyLinuxStartup(row: LinuxCase) {
        val exitSignal = CompletableFuture<Int>()
        val session = linuxSession(exitSignal)
        val started = mutableListOf<StartedLinuxRequest>()
        var ipv4Only: Boolean? = null
        val connection = DesktopWarpConnection(
            startupOutcomeDecorator = { _, _, outcome ->
                ipv4Only = (outcome as DesktopWarpConnection.StartupOutcome.Started).routedSocksIpv4Only
                outcome
            },
            linuxWarpSessionProviderFactory = {
                object : LinuxWarpSessionStarting {
                    override fun takePendingCleanupSession(): AutoCloseable? = null

                    override fun start(configIni: String, routePlan: RoutePlan, dnsServers: List<String>) =
                        session.also { started += StartedLinuxRequest(configIni, routePlan, dnsServers) }
                }
            },
            linuxScopedConnectorFactory = { leaseId, interfaceName ->
                assertEquals("12345678-1234-4234-8234-123456789abc", leaseId, row.name)
                assertTrue(interfaceName.startsWith("ozero"), row.name)
                object : WarpTargetSocketConnector {
                    override fun connect(
                        target: java.net.InetSocketAddress,
                        timeoutMillis: Int,
                    ): WarpTargetSocketConnection = error("The matrix does not open a Telegram connection")

                    override fun close() = Unit
                }
            },
        )

        try {
            val result = if (row.egressOnly) {
                connection.connectEgressOnly(profile(), row.name)
            } else {
                connection.connect(row.customProfile ?: profile(), row.name, bypassLan = row.bypassLan)
            }
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                result.get(2, TimeUnit.SECONDS),
                row.name,
            )
            val request = started.single()
            assertTrue(request.configIni.contains("PrivateKey"), row.name)
            assertEquals(438, request.routePlan.fwmark, row.name)
            assertEquals(row.egressOnly, request.routePlan.egressOnly, row.name)
            if (row.expectedRoutes == null) {
                assertFalse(request.routePlan.tunnelRoutes.contains("0.0.0.0/1"), row.name)
                assertFalse(request.routePlan.tunnelRoutes.contains("128.0.0.0/1"), row.name)
                assertTrue(request.routePlan.tunnelRoutes.contains("2000::/3"), row.name)
            } else {
                assertEquals(row.expectedRoutes, request.routePlan.tunnelRoutes.toSet(), row.name)
            }
            assertEquals(listOf("1.1.1.1"), request.dnsServers, row.name)
            assertTrue(connection.snapshot().peerHandshakeConfirmed, row.name)
            assertEquals(row.name, connection.snapshot().activeProfileName)
            if (row.name in setOf("full route", "IPv4 peer routes only", "full routes without IPv6 tunnel address")) {
                assertEquals(row.name != "full route", ipv4Only, row.name)
            }
            if (row.shouldEnableRoutedSocks || row.egressOnly) {
                assertTrue(connection.createRoutedSocksConfig("{}").isNotBlank(), row.name)
            } else {
                assertThrows(IllegalStateException::class.java) {
                    connection.createRoutedSocksConfig("{}")
                }
            }
            verifyLinuxEgressTarget(row, request, connection)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    private fun verifyLinuxEgressTarget(
        row: LinuxCase,
        request: StartedLinuxRequest,
        connection: DesktopWarpConnection,
    ) {
        if (row.egressOnly) {
            val target = connection.egressTarget()
            assertNotNull(target)
            assertTrue(target!!.interfaceName.matches(Regex("ozero[a-f0-9]{9}")), row.name)
            assertEquals(request.routePlan.interfaceName, target.interfaceName, row.name)
            assertNotNull(target.parentHelperLeaseId)
        } else {
            assertNull(connection.egressTarget())
        }
    }

    @Test
    fun `Windows startup matrix passes route flags reports stages and keeps service interface identity`() {
        val originalOsName = System.getProperty("os.name")
        val originalArchitecture = System.getProperty("os.arch")
        val rows = listOf(
            WindowsCase("normal route", false, false),
            WindowsCase("LAN bypass", true, false),
            WindowsCase("egress route", false, true),
        )

        try {
            System.setProperty("os.name", "Windows 11")
            System.setProperty("os.arch", "amd64")
            rows.forEach(::verifyWindowsStartup)
        } finally {
            restoreProperty("os.name", originalOsName)
            restoreProperty("os.arch", originalArchitecture)
        }
    }

    private fun verifyWindowsStartup(row: WindowsCase) {
        val stages = mutableListOf<String>()
        val brokerStages = mutableListOf<String>()
        val session = RecordingSession()
        var request: WindowsStartRequest? = null
        val connection = DesktopWarpConnection(
            windowsWarpSessionStarter = { configIni, bypassLan, egressOnly, onStage ->
                request = WindowsStartRequest(configIni, bypassLan, egressOnly)
                onStage("fake-broker-ready")
                WindowsNetworkBrokerClient.WindowsWarpBrokerSession("ozero-warp0", session)
            },
            windowsStartupStageReporter = { stage ->
                stages += stage
                if (stage == "fake-broker-ready") brokerStages += stage
                if (stage == "route-plan-built") throw IOException("observer failure is isolated")
            },
        )

        try {
            val result = if (row.egressOnly) {
                connection.connectEgressOnly(profile(), row.name)
            } else {
                connection.connect(profile(), row.name, bypassLan = row.bypassLan)
            }
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.Active,
                result.get(2, TimeUnit.SECONDS),
                row.name,
            )
            val started = requireNotNull(request)
            assertTrue(started.configIni.contains("PrivateKey"), row.name)
            assertEquals(row.bypassLan, started.bypassLan, row.name)
            assertEquals(row.egressOnly, started.egressOnly, row.name)
            assertTrue(
                stages.containsAll(
                    listOf("route-plan-build-started", "route-plan-built", "runtime-config-built"),
                ),
            )
            assertEquals(listOf("fake-broker-ready"), brokerStages)
            assertTrue(connection.snapshot().sessionPresent)
            if (row.egressOnly) {
                assertEquals("ozero-warp0", connection.egressTarget()?.interfaceName)
            } else {
                assertNull(connection.egressTarget())
            }
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, session.closeCalls)
    }

    @Test
    fun `route planning and runtime failures preserve cleanup semantics and safe platform messages`() {
        val originalOsName = System.getProperty("os.name")
        val originalArchitecture = System.getProperty("os.arch")

        try {
            listOf("Linux", "Windows 11").forEach(::verifyInvalidRouteRejectsRuntime)
            verifyLinuxStartupFailureRetainsCleanup()
            verifyWindowsStartupFailurePresentsSafeMessage()
        } finally {
            restoreProperty("os.name", originalOsName)
            restoreProperty("os.arch", originalArchitecture)
        }
    }

    private fun verifyInvalidRouteRejectsRuntime(osName: String) {
        System.setProperty("os.name", osName)
        System.setProperty("os.arch", "amd64")
        var runtimeCalls = 0
        val connection = DesktopWarpConnection(
            linuxWarpSessionProviderFactory = {
                runtimeCalls++
                object : LinuxWarpSessionStarting {
                    override fun takePendingCleanupSession(): AutoCloseable? = null
                    override fun start(configIni: String, routePlan: RoutePlan, dnsServers: List<String>) =
                        error("A route without configured prefixes must not start a runtime")
                }
            },
            windowsWarpSessionStarter = { _, _, _, _ ->
                runtimeCalls++
                error("A route without configured prefixes must not start a runtime")
            },
        )

        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                connection.connect(
                    profile().withConfig(profile().config.copy(allowedIps = emptyList())),
                    "Invalid route",
                ).get(2, TimeUnit.SECONDS),
            )
            assertEquals(0, runtimeCalls)
            assertFalse(connection.snapshot().sessionPresent)
            assertTrue(connection.snapshot().diagnosticFailure is IllegalArgumentException)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    private fun verifyLinuxStartupFailureRetainsCleanup() {
        System.setProperty("os.name", "Linux")
        val pendingCleanup = RecordingSession()
        val failedLinuxStart = DesktopWarpConnection(
            linuxWarpSessionProviderFactory = {
                object : LinuxWarpSessionStarting {
                    override fun takePendingCleanupSession(): AutoCloseable = pendingCleanup
                    override fun start(configIni: String, routePlan: RoutePlan, dnsServers: List<String>):
                        LinuxWarpSessionProvider.LinuxWarpSession = throw IOException("synthetic helper failure")
                }
            },
        )
        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending,
                failedLinuxStart.connect(profile(), "Linux cleanup pending").get(2, TimeUnit.SECONDS),
            )
            assertTrue(failedLinuxStart.snapshot().sessionPresent)
            assertEquals(DesktopWarpConnection.State.FAILED, failedLinuxStart.snapshot().state)
            failedLinuxStart.disconnect()
            awaitSnapshot(failedLinuxStart) {
                it.state == DesktopWarpConnection.State.STOPPED && !it.operationPending
            }
            assertEquals(1, pendingCleanup.closeCalls)
        } finally {
            assertTrue(failedLinuxStart.stopAndClose())
        }
    }

    private fun verifyWindowsStartupFailurePresentsSafeMessage() {
        System.setProperty("os.name", "Windows 11")
        val failedWindowsStart = DesktopWarpConnection(
            windowsWarpSessionStarter = { _, _, _, _ -> throw IOException("synthetic service failure") },
        )
        try {
            assertEquals(
                DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete,
                failedWindowsStart.connect(profile(), "Windows service failed").get(2, TimeUnit.SECONDS),
            )
            assertEquals(
                "Подключение WARP не удалось. Проверьте установленную " +
                    "системную VPN-службу Windows и профиль.",
                failedWindowsStart.snapshot().errorMessage,
            )
            assertTrue(failedWindowsStart.snapshot().diagnosticFailure is IOException)
            assertFalse(failedWindowsStart.snapshot().sessionPresent)
        } finally {
            assertTrue(failedWindowsStart.stopAndClose())
        }
    }

    private fun profile(): DesktopWarpProfile = when (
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

    private fun linuxSession(exitSignal: CompletableFuture<Int>): LinuxWarpSessionProvider.LinuxWarpSession =
        LinuxWarpSessionProvider.LinuxWarpSession(
            LinuxHelperSessionLease(
                leaseId = "12345678-1234-4234-8234-123456789abc",
                ready = LinuxHelperReady(ready = "READY"),
                exitSignal = exitSignal,
                stopAction = {},
            ),
        )

    private fun awaitSnapshot(
        connection: DesktopWarpConnection,
        predicate: (DesktopWarpConnection.Snapshot) -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (predicate(connection.snapshot())) return
            Thread.sleep(10)
        }
        assertTrue(predicate(connection.snapshot()), "Timed out waiting for WARP state: ${connection.snapshot()}")
    }

    private fun restoreProperty(name: String, value: String?) {
        if (value == null) System.clearProperty(name) else System.setProperty(name, value)
    }

    private data class PlatformCase(val osName: String, val architecture: String, val expectedFailureText: String)

    private data class LinuxCase(
        val name: String,
        val bypassLan: Boolean,
        val egressOnly: Boolean,
        val expectedRoutes: Set<String>?,
        val shouldEnableRoutedSocks: Boolean,
        val customProfile: DesktopWarpProfile? = null,
    )

    private data class WindowsCase(val name: String, val bypassLan: Boolean, val egressOnly: Boolean)

    private data class StartedLinuxRequest(
        val configIni: String,
        val routePlan: RoutePlan,
        val dnsServers: List<String>,
    )

    private data class WindowsStartRequest(val configIni: String, val bypassLan: Boolean, val egressOnly: Boolean)

    private class RecordingSession : AutoCloseable {
        var closeCalls = 0
            private set

        override fun close() {
            closeCalls++
        }
    }
}
