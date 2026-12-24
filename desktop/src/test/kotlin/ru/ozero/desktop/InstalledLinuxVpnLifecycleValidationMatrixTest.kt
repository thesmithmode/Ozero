package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController

class InstalledLinuxVpnLifecycleValidationMatrixTest {
    @Test
    fun `isolated lab checks restoration even when the exercise fails`() {
        for (invalidSnapshot in listOf(false, true)) {
            val dependencies = FakeRunDependencies()
            val primary = IllegalStateException("exercise failed")
            val failure = assertThrows(IllegalStateException::class.java) {
                verifyIsolatedNetworkRestoration(dependencies, "Policy") {
                    dependencies.invalidSnapshot = invalidSnapshot
                    throw primary
                }
            }
            assertSame(primary, failure)
            assertEquals(2, dependencies.ipCalls.count { it == listOf("-j", "link", "show") })
            assertEquals(if (invalidSnapshot) 1 else 0, failure.suppressed.size)
        }
    }

    @Test
    fun `missing broker and failed restoration are both reported`() {
        val dependencies = FakeRunDependencies()
        val failure = assertThrows(IllegalStateException::class.java) {
            verifyIsolatedNetworkRestoration(dependencies, "IPv6") {
                dependencies.invalidSnapshot = true
                null
            }
        }
        assertEquals("IPv6 helper broker did not exit", failure.message)
        assertEquals(1, failure.suppressed.size)
        assertEquals(2, dependencies.ipCalls.count { it == listOf("-j", "link", "show") })
    }

    @Test
    fun `installed broker accepts only the packaged helper session for either authorization path`() {
        val helper = "/usr/libexec/ozero/ozero-net-helper"
        val expected = listOf("/usr/libexec/ozero/ozero-auth-agent")
        assertEquals(
            listOf("/usr/bin/pkexec", "--disable-internal-agent", helper, "session"),
            InstalledLinuxVpnLifecycleSmoke.brokerCommand(expected, true, 1000),
        )
        assertEquals(
            listOf("/usr/bin/sudo", "-n", "/usr/bin/env", "PKEXEC_UID=1000", helper, "session"),
            InstalledLinuxVpnLifecycleSmoke.brokerCommand(expected, false, 1000),
        )
        for (authorized in listOf(true, false)) {
            assertEquals(
                expected,
                InstalledLinuxVpnLifecycleSmoke.brokerCommand(
                    expected, authorized, 1000, requireRealPolkitAgent = true,
                ),
            )
        }
        val alternate = listOf("/usr/bin/pkexec", helper, "session")
        for (command in listOf(emptyList(), expected + "extra", alternate, listOf("ozero-auth-agent"))) {
            for (authorized in listOf(true, false)) {
                for (realPolkit in listOf(false, true)) {
                    val failure = assertThrows(IllegalStateException::class.java) {
                        InstalledLinuxVpnLifecycleSmoke.brokerCommand(command, authorized, 1000, realPolkit)
                    }
                    assertEquals(
                        "Installed helper broker did not request the standard authentication agent",
                        failure.message,
                    )
                }
            }
        }
    }

    @Test
    fun `authentic loopback lane never performs the generic authorization probe or sudo fallback`() {
        val dependencies = FakeRunDependencies()
        val authentic = object : InstalledLinuxVpnLifecycleSmoke.RunDependencies by dependencies {
            override val realPolkitRequired = true
            override fun pkexecAuthorizationAvailable(): Boolean = error("Generic noninteractive probe is forbidden")
        }
        InstalledLinuxVpnLifecycleSmoke.run(authentic)
        assertTrue(dependencies.opened)
        assertFalse(dependencies.openedAuthorized)
        assertEquals(2, dependencies.session.connectCount)
        assertEquals(
            "OZERO_INSTALLED_VPN_CODE AUTH_AGENT_REQUEST_REJECTED",
            InstalledLinuxVpnLifecycleSmoke.typedFailureCodeMarker(
                DesktopEngineStartOutcome.Failed(true, "synthetic refusal", errorCode = "AUTH_AGENT_REQUEST_REJECTED"),
            ),
        )
    }

    @Test
    fun `a reconnect rejection retains the diagnostic and never reuses the first cycle probes`() {
        val failures = listOf(
            DesktopEngineStartOutcome.Cancelled,
            DesktopEngineStartOutcome.Rejected,
            DesktopEngineStartOutcome.Failed(true, "second start failed"),
            DesktopEngineStartOutcome.Failed(false, "second start failed", errorCode = "ROUTING_POLICY_UNVERIFIED"),
        )
        for (outcome in failures) {
            for (available in listOf(false, true)) {
                val dependencies = FakeRunDependencies()
                val session = dependencies.session
                session.connectOutcomes += listOf(DesktopEngineStartOutcome.Started, outcome)
                session.helperDiagnosticAvailable = available
                val failure = assertThrows(IllegalStateException::class.java) {
                    InstalledLinuxVpnLifecycleSmoke.run(dependencies)
                }
                assertEquals("fake diagnostic", failure.cause?.message)
                assertTrue(failure.message.orEmpty().contains("did not complete its normal VPN connect path"))
                assertEquals(2, session.connectCount)
                assertEquals(1, session.disconnectCount)
                assertEquals(1, session.awaitDisconnectCount)
                assertEquals(2, session.directProbeCount)
                assertEquals(listOf("ipv4", "ipv6"), session.markerRequests.map { it.second })
                assertEquals(listOf("203.0.113.7"), session.dnsRequests)
                assertEquals(0, session.awaitRequestsCount)
                assertEquals(1, session.stopCount)
                assertEquals(1, session.closeResourcesCount)
                assertFalse(session.connected)
            }
        }
    }

    @Test
    fun `reconnect faults stop at the current probe and close the second session exactly once`() {
        val cases = listOf(
            ReconnectFault("active VPN session", 0) { activeState = DesktopVpnController.State.STOPPED },
            ReconnectFault("not routed through the HEV tunnel", 0) { badIpv4TunnelRoute = true },
            ReconnectFault("IPv6 profile destination", 0) { badIpv6TunnelRoute = true },
            ReconnectFault("marker response", 1) { badIpv4Marker = true },
            ReconnectFault("IPv6 marker response", 2) { badIpv6Marker = true },
            ReconnectFault("fake DNS failure", 2, dns = true) { failureAt = "dns" },
            ReconnectFault("did not restore", 2, dns = true) { changedSnapshotWhenDisconnected = true },
            ReconnectFault("destination remained routed", 2, dns = true) { leaveIpv4Route = true },
            ReconnectFault("IPv6 VPN destination remained", 2, dns = true) { leaveIpv6Route = true },
            ReconnectFault("interface remained", 2, dns = true) { leaveTunnel = true },
            ReconnectFault("not available after VPN disconnect", 2, dns = true) { directResponseAfterDisconnect = "" },
        )
        for (case in cases) {
            val dependencies = FakeRunDependencies()
            val session = dependencies.session
            val secondCycle = object : InstalledLinuxVpnLifecycleSmoke.LifecycleSession by session {
                override fun connect(): DesktopEngineStartOutcome {
                    if (session.connectCount == 1) session.apply(case.inject)
                    return session.connect()
                }
            }
            val run = object : InstalledLinuxVpnLifecycleSmoke.RunDependencies by dependencies {
                override fun openSession(
                    initialNetwork: List<String>,
                    pkexecAuthorized: Boolean,
                ): InstalledLinuxVpnLifecycleSmoke.LifecycleSession = secondCycle
            }
            val failure = assertThrows(IllegalStateException::class.java) {
                InstalledLinuxVpnLifecycleSmoke.run(run)
            }
            assertTrue(failure.message.orEmpty().contains(case.message), failure.message)
            assertEquals(2, session.connectCount, case.message)
            assertEquals(2, session.disconnectCount, case.message)
            assertEquals(2, session.awaitDisconnectCount, case.message)
            assertEquals(2 + case.markers, session.markerRequests.size, case.message)
            assertEquals(if (case.dns) 2 else 1, session.dnsRequests.size, case.message)
            assertEquals(0, session.awaitRequestsCount, case.message)
            assertEquals(1, session.stopCount, case.message)
            assertEquals(1, session.closeResourcesCount, case.message)
            assertFalse(session.connected, case.message)
        }
    }

    private data class ReconnectFault(
        val message: String,
        val markers: Int,
        val dns: Boolean = false,
        val inject: FakeLifecycleSession.() -> Unit,
    )

    @Test
    fun `loopback namespace accepts only loopback without destination routes`() {
        InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
            linksExitCode = 0,
            linksOutput = "1: lo: <LOOPBACK,UP> mtu 65536 qdisc noqueue state UNKNOWN mode DEFAULT group default",
            ipv4RouteExitCode = 2,
            ipv6RouteExitCode = 2,
        )
    }

    @Test
    fun `loopback namespace rejects failed inspection malformed links and external interfaces`() {
        assertRejectedNamespace(linksExitCode = 1, links = "")
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
                linksExitCode = 0,
                linksOutput = "not an ip link record",
                ipv4RouteExitCode = 2,
                ipv6RouteExitCode = 2,
            )
        }
        assertRejectedNamespace(
            linksExitCode = 0,
            links = "1: lo: <LOOPBACK>\n2: eth0: <UP>",
        )
    }

    @Test
    fun `loopback namespace refuses preexisting IPv4 and IPv6 destination routes`() {
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
                linksExitCode = 0,
                linksOutput = "1: lo: <LOOPBACK>",
                ipv4RouteExitCode = 0,
                ipv6RouteExitCode = 2,
            )
        }
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
                linksExitCode = 0,
                linksOutput = "1: lo: <LOOPBACK>",
                ipv4RouteExitCode = 2,
                ipv6RouteExitCode = 0,
            )
        }
    }

    @Test
    fun `active tunnel resolver requires exactly one Ozero interface`() {
        val links = "1: lo: <LOOPBACK>\n2: eth0: <UP>\n3: ozero123: <POINTOPOINT,UP>"
        assertEquals("ozero123", InstalledLinuxVpnLifecycleSmoke.findActiveTunnelInterface(links))

        listOf(
            "1: lo: <LOOPBACK>\n2: eth0: <UP>",
            "1: lo: <LOOPBACK>\n2: ozero123: <UP>\n3: ozero456: <UP>",
        ).forEach { invalid ->
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxVpnLifecycleSmoke.findActiveTunnelInterface(invalid)
            }
        }
    }

    @Test
    fun `disconnect waiter handles immediate and eventual stop`() {
        val stopped = snapshot(DesktopVpnController.State.STOPPED)
        InstalledLinuxVpnLifecycleSmoke.awaitDisconnected({ stopped }, timeoutMillis = 50, sleep = {})

        var reads = 0
        InstalledLinuxVpnLifecycleSmoke.awaitDisconnected(
            snapshotProvider = {
                reads++
                if (reads == 1) {
                    snapshot(DesktopVpnController.State.STOPPING, operationPending = true)
                } else {
                    stopped
                }
            },
            timeoutMillis = 50,
            sleep = {},
        )
        assertEquals(2, reads)
    }

    @Test
    fun `disconnect waiter matrix requires both a stopped state and completed operation`() {
        val sequences = listOf(
            listOf(
                snapshot(DesktopVpnController.State.STOPPED, operationPending = true),
                snapshot(DesktopVpnController.State.STOPPED),
            ),
            listOf(
                snapshot(
                    DesktopVpnController.State.FAILED,
                    operationPending = true,
                    errorMessage = "transient cancellation state",
                ),
                snapshot(DesktopVpnController.State.STOPPING, operationPending = false),
                snapshot(DesktopVpnController.State.STOPPED),
            ),
            listOf(
                snapshot(DesktopVpnController.State.ACTIVE_UNVERIFIED, operationPending = true),
                snapshot(DesktopVpnController.State.STOPPED),
            ),
        )

        sequences.forEach { sequence ->
            var reads = 0
            InstalledLinuxVpnLifecycleSmoke.awaitDisconnected(
                snapshotProvider = { sequence[reads.coerceAtMost(sequence.lastIndex)].also { reads++ } },
                timeoutMillis = 50,
                sleep = {},
            )
            assertEquals(sequence.size, reads, "Expected every nonterminal status to be polled: $sequence")
        }
    }

    @Test
    fun `disconnect waiter fails on terminal failure and timeout`() {
        val cleanupCause = ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException(
            "controlled cleanup failure", errorCode = "DNS_REDIRECT_FAILED",
        )
        val terminal = snapshot(
            DesktopVpnController.State.FAILED,
            operationPending = false,
            errorMessage = "cleanup failed",
        ).copy(diagnosticFailure = cleanupCause)
        val failure = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.awaitDisconnected({ terminal }, timeoutMillis = 50, sleep = {})
        }
        assertTrue(failure.message.orEmpty().contains("cleanup failed"))
        assertSame(cleanupCause, failure.cause)

        val timeout = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.awaitDisconnected(
                snapshotProvider = { snapshot(DesktopVpnController.State.ACTIVE_UNVERIFIED) },
                timeoutMillis = 0,
                sleep = {},
            )
        }
        assertTrue(timeout.message.orEmpty().contains("did not reach STOPPED"))
    }

    @Test
    fun `run stops at each host helper namespace and snapshot gate`() {
        val nonLinux = FakeRunDependencies().apply { osName = "Windows" }
        assertFails(nonLinux, "available only on Linux")
        assertEquals(0, nonLinux.ipCalls.size)

        val missingHelper = FakeRunDependencies().apply { helperAvailable = false }
        assertFails(missingHelper, "helper is unavailable")
        assertEquals(0, missingHelper.ipCalls.size)

        val failedInspection = FakeRunDependencies().apply { linksExitCode = 1 }
        assertFails(failedInspection, "Could not inspect")
        assertFalse(failedInspection.opened)

        val malformedLinks = FakeRunDependencies().apply { links = "bad row" }
        assertFails(malformedLinks, "Could not parse")
        assertFalse(malformedLinks.opened)

        val outsideInterface = FakeRunDependencies().apply { links = "1: lo: <LOOPBACK>\n2: eth0: <UP>" }
        assertFails(outsideInterface, "loopback-only namespace")
        assertFalse(outsideInterface.opened)

        val ipv4Occupied = FakeRunDependencies().apply { ipv4PreflightExitCode = 0 }
        assertFails(ipv4Occupied, "pre-existing IPv4 route")
        assertFalse(ipv4Occupied.opened)

        val ipv6Occupied = FakeRunDependencies().apply { ipv6PreflightExitCode = 0 }
        assertFails(ipv6Occupied, "pre-existing IPv6 route")
        assertFalse(ipv6Occupied.opened)

        val snapshotFailure = FakeRunDependencies().apply { snapshotExitCode = 1 }
        assertFails(snapshotFailure, "Isolated ip inspection failed")
        assertFalse(snapshotFailure.opened)
        val malformedSnapshot = FakeRunDependencies().apply { invalidSnapshot = true }
        assertThrows(RuntimeException::class.java) { InstalledLinuxVpnLifecycleSmoke.run(malformedSnapshot) }
        assertFalse(malformedSnapshot.opened)
    }

    @Test
    fun `route enumeration may change order after disconnect without hiding route changes`() {
        val dependencies = FakeRunDependencies().apply { reorderRoutesAfterDisconnect = true }
        InstalledLinuxVpnLifecycleSmoke.run(dependencies)
        assertEquals(2, dependencies.session.disconnectCount)
        assertEquals(1, dependencies.session.awaitHelperExitCount)
    }

    @Test
    fun `run completes two connect and disconnect cycles and restores all resources`() {
        val dependencies = FakeRunDependencies()

        InstalledLinuxVpnLifecycleSmoke.run(dependencies)

        assertTrue(dependencies.opened)
        assertTrue(dependencies.openedAuthorized)
        assertEquals(2, dependencies.session.connectCount)
        assertEquals(2, dependencies.session.disconnectCount)
        assertEquals(2, dependencies.session.awaitDisconnectCount)
        assertEquals(4, dependencies.session.markerRequests.size)
        assertEquals(2, dependencies.session.dnsRequests.size)
        assertEquals(3, dependencies.session.directProbeCount)
        assertEquals(1, dependencies.session.awaitRequestsCount)
        assertEquals(1, dependencies.session.stopCount)
        assertEquals(1, dependencies.session.closeResourcesCount)
        assertEquals(1, dependencies.session.awaitHelperExitCount)
        assertFalse(dependencies.session.connected)

        val sudoFallback = FakeRunDependencies().apply { authorizationAvailable = false }
        InstalledLinuxVpnLifecycleSmoke.run(sudoFallback, "0") { _, _ ->
            error("A disabled policy lab must only exercise the loopback session")
        }
        assertEquals(2, sudoFallback.session.connectCount)
        assertEquals(1, sudoFallback.session.closeResourcesCount)
        assertFalse(sudoFallback.openedAuthorized)
    }

    @Test
    fun `run failure matrix cleans up resources and disconnects only after successful connect`() {
        val cases = listOf(
            FailureCase("direct probe", { directResponse = "wrong" }, expectedDisconnects = 0),
            FailureCase(
                "connect result",
                { connectOutcomes += DesktopEngineStartOutcome.Failed(true, "failed") },
                expectedDisconnects = 0,
            ),
            FailureCase(
                "rejected connect result",
                { connectOutcomes += DesktopEngineStartOutcome.Rejected },
                expectedDisconnects = 0,
            ),
            FailureCase(
                "typed failed connect result",
                {
                    connectOutcomes += DesktopEngineStartOutcome.Failed(
                        cleanupComplete = true,
                        message = "policy rejected",
                        errorCode = "ROUTING_POLICY_UNVERIFIED",
                    )
                    helperDiagnosticAvailable = false
                },
                expectedDisconnects = 0,
            ),
            FailureCase(
                "active snapshot",
                { activeState = DesktopVpnController.State.FAILED },
                expectedDisconnects = 1,
            ),
            FailureCase("missing tunnel route", { badIpv4TunnelRoute = true }, expectedDisconnects = 1),
            FailureCase("missing IPv6 tunnel route", { badIpv6TunnelRoute = true }, expectedDisconnects = 1),
            FailureCase("wrong IPv4 route device", { wrongDeviceFor = "203.0.113.7" }, expectedDisconnects = 1),
            FailureCase("wrong IPv6 route device", { wrongDeviceFor = "2001:db8::7" }, expectedDisconnects = 1),
            FailureCase("IPv4 marker", { badIpv4Marker = true }, expectedDisconnects = 1),
            FailureCase("IPv6 marker", { badIpv6Marker = true }, expectedDisconnects = 1),
            FailureCase("DNS probe", { failureAt = "dns" }, expectedDisconnects = 1),
            FailureCase("disconnect waiter", { failureAt = "await-disconnect" }, expectedDisconnects = 2),
            FailureCase(
                "network snapshot restore",
                { changedSnapshotWhenDisconnected = true },
                expectedDisconnects = 1,
            ),
            FailureCase("IPv4 route cleanup", { leaveIpv4Route = true }, expectedDisconnects = 1),
            FailureCase("IPv6 route cleanup", { leaveIpv6Route = true }, expectedDisconnects = 1),
            FailureCase("tunnel cleanup", { leaveTunnel = true }, expectedDisconnects = 1),
            FailureCase(
                "direct probe after disconnect",
                { directResponseAfterDisconnect = "wrong" },
                expectedDisconnects = 1,
            ),
            FailureCase("upstream completion", { failureAt = "await-requests" }, expectedDisconnects = 2),
        )

        cases.forEach { case ->
            val dependencies = FakeRunDependencies()
            case.configure(dependencies.session)
            val failure = assertThrows(IllegalStateException::class.java) {
                InstalledLinuxVpnLifecycleSmoke.run(dependencies)
            }
            assertNotNull(failure.message, case.label)
            assertEquals(case.expectedDisconnects, dependencies.session.disconnectCount, case.label)
            assertEquals(1, dependencies.session.stopCount, case.label)
            assertEquals(1, dependencies.session.closeResourcesCount, case.label)
            assertFalse(dependencies.session.connected, case.label)
        }
    }

    @Test
    fun `run verifies post-finally stop helper and residual network outcomes`() {
        val stopFailure = FakeRunDependencies().apply { session.stopResult = false }
        assertFails(stopFailure, "could not cleanly stop")
        assertEquals(1, stopFailure.session.closeResourcesCount)
        assertEquals(0, stopFailure.session.awaitHelperExitCount)

        val helperFailure = FakeRunDependencies().apply { session.helperExit = false }
        assertFails(helperFailure, "broker remained alive")
        assertEquals(1, helperFailure.session.closeResourcesCount)
        assertEquals(1, helperFailure.session.awaitHelperExitCount)

        val residualNetwork = FakeRunDependencies().apply { changedFinalSnapshot = true }
        assertFails(residualNetwork, "left network routes")
        assertEquals(1, residualNetwork.session.closeResourcesCount)

        val stopThrows = FakeRunDependencies().apply { session.stopThrows = true }
        assertFails(stopThrows, "stop failure")
        assertEquals(1, stopThrows.session.closeResourcesCount)
        assertEquals(0, stopThrows.session.awaitHelperExitCount)

        val resourceCloseThrows = FakeRunDependencies().apply { session.closeThrows = true }
        assertFails(resourceCloseThrows, "resource close failure")
        assertEquals(1, resourceCloseThrows.session.closeResourcesCount)
        assertEquals(0, resourceCloseThrows.session.awaitHelperExitCount)

        val disconnectThrows = FakeRunDependencies().apply {
            session.badIpv4Marker = true
            session.failureAt = "disconnect"
        }
        val markerFailure = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.run(disconnectThrows)
        }
        assertEquals("The marker response did not return through the installed HEV tunnel", markerFailure.message)
        assertEquals("fake disconnect failure", markerFailure.suppressed.single().message)
        assertEquals(1, disconnectThrows.session.disconnectCount)
        assertEquals(1, disconnectThrows.session.stopCount)
        assertEquals(1, disconnectThrows.session.closeResourcesCount)
    }

    @Test
    fun `a failed probe retains all subsequent cleanup errors in order`() {
        val dependencies = FakeRunDependencies()
        val session = dependencies.session.apply {
            badIpv6Marker = true
            failureAt = "await-disconnect"
            stopThrows = true
            closeThrows = true
        }
        val failure = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.run(dependencies)
        }
        assertEquals("The IPv6 marker response did not return through the installed HEV tunnel", failure.message)
        assertEquals(
            listOf("fake await failure", "fake stop failure", "fake resource close failure"),
            failure.suppressed.map { it.message },
        )
        assertEquals(1, session.disconnectCount)
        assertEquals(1, session.awaitDisconnectCount)
        assertEquals(1, session.stopCount)
        assertEquals(1, session.closeResourcesCount)
        assertEquals(0, session.awaitHelperExitCount)
    }

    @Test
    fun `failed stop remains the first failure if resource closure also fails`() {
        val dependencies = FakeRunDependencies().apply {
            session.stopResult = false
            session.closeThrows = true
        }
        val failure = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.run(dependencies)
        }
        assertEquals("Installed VPN smoke could not cleanly stop the app connection", failure.message)
        assertEquals("fake resource close failure", failure.suppressed.single().message)
        assertEquals(1, dependencies.session.closeResourcesCount)
    }

    private fun assertFails(dependencies: FakeRunDependencies, message: String) {
        val failure = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.run(dependencies)
        }
        assertTrue(failure.message.orEmpty().contains(message), "Expected '$message', got '${failure.message}'")
    }

    private data class FailureCase(
        val label: String,
        val configure: FakeLifecycleSession.() -> Unit,
        val expectedDisconnects: Int,
    )

    private class FakeRunDependencies : InstalledLinuxVpnLifecycleSmoke.RunDependencies {
        override var osName = "Linux"
        override var helperAvailable = true
        var links = "1: lo: <LOOPBACK,UP>"
        var linksExitCode = 0
        var ipv4PreflightExitCode = 2
        var ipv6PreflightExitCode = 2
        var snapshotExitCode = 0
        var invalidSnapshot = false
        var reorderRoutesAfterDisconnect = false
        var authorizationAvailable = true
        var changedFinalSnapshot = false
        var opened = false
        var openedAuthorized = false
        val ipCalls = mutableListOf<List<String>>()
        val session = FakeLifecycleSession(this)

        override fun ip(vararg arguments: String): InstalledLinuxVpnLifecycleSmoke.CommandResult {
            val args = arguments.toList()
            ipCalls += args
            return when {
                args == listOf("-o", "link", "show") -> result(linksExitCode, links)
                args == listOf("-4", "route", "get", "203.0.113.7") -> tunnelRoute(
                    ipv4PreflightExitCode,
                    session.leaveIpv4Route,
                    session.badIpv4TunnelRoute,
                    "203.0.113.7",
                )
                args == listOf("-6", "route", "get", "2001:db8::7") -> tunnelRoute(
                    ipv6PreflightExitCode,
                    session.leaveIpv6Route,
                    session.badIpv6TunnelRoute,
                    "2001:db8::7",
                )
                args == listOf("link", "show", "dev", "ozero-test") ->
                    result(if (session.connected || session.leaveTunnel) 0 else 2, "")
                args.firstOrNull() == "-j" -> networkSnapshot(args)
                args.take(2) == listOf("-4", "-j") || args.take(2) == listOf("-6", "-j") -> networkSnapshot(args)
                args.firstOrNull() == "-4" && args.contains("route") -> remainingRoute(session.leaveIpv4Route)
                args.firstOrNull() == "-6" && args.contains("route") -> remainingRoute(session.leaveIpv6Route)
                else -> result(0, "")
            }
        }

        private fun tunnelRoute(
            preflightCode: Int,
            leftover: Boolean,
            badRoute: Boolean,
            address: String,
        ) = when {
            !session.connected && session.connectCount == 0 -> result(preflightCode, "")
            !session.connected -> result(if (leftover) 0 else 2, "")
            badRoute -> result(2, "unrouted")
            address == session.wrongDeviceFor -> result(0, "$address dev lo")
            else -> result(0, "$address dev ozero-test")
        }

        private fun networkSnapshot(args: List<String>): InstalledLinuxVpnLifecycleSmoke.CommandResult {
            val changed = (changedFinalSnapshot && session.awaitHelperExitCount > 0) ||
                (session.changedSnapshotWhenDisconnected && session.connectCount > 0 && !session.connected)
            val output = when {
                invalidSnapshot -> "not json"
                changed -> "[{\"changed\":true}]"
                reorderRoutesAfterDisconnect && args == listOf("-4", "-j", "route", "show", "table", "all") -> {
                    val routes = listOf("{\"dst\":\"a\"}", "{\"dst\":\"b\"}")
                    val ordered = if (session.connectCount > 0 && !session.connected) routes.reversed() else routes
                    ordered.joinToString(prefix = "[", postfix = "]")
                }
                else -> snapshotKey(args)
            }
            return result(snapshotExitCode, output)
        }

        private fun remainingRoute(leftover: Boolean) = if (leftover) result(0, "leftover") else result(2, "")

        override fun pkexecAuthorizationAvailable() = authorizationAvailable
        override fun openSession(
            initialNetwork: List<String>,
            pkexecAuthorized: Boolean,
        ): InstalledLinuxVpnLifecycleSmoke.LifecycleSession {
            opened = true
            openedAuthorized = pkexecAuthorized
            return session
        }

        private fun snapshotKey(args: List<String>) = "[{\"snapshot\":\"${args.joinToString(" ")}\"}]"
        private fun result(code: Int, output: String) = InstalledLinuxVpnLifecycleSmoke.CommandResult(code, output)
    }

    private class FakeLifecycleSession(
        private val dependencies: FakeRunDependencies,
    ) : InstalledLinuxVpnLifecycleSmoke.LifecycleSession {
        var directResponse = "OZERO_INSTALLED_VPN_DIRECT_MARKER"
        var directResponseAfterDisconnect: String? = null
        var directProbeCount = 0
        var connectCount = 0
        var disconnectCount = 0
        var awaitDisconnectCount = 0
        var awaitRequestsCount = 0
        var stopCount = 0
        var closeResourcesCount = 0
        var awaitHelperExitCount = 0
        var connected = false
        var stopResult = true
        var stopThrows = false
        var closeThrows = false
        var helperExit = true
        var helperDiagnosticAvailable = true
        var activeState = DesktopVpnController.State.ACTIVE_UNVERIFIED
        var wrongDeviceFor: String? = null
        var badIpv4TunnelRoute = false
        var badIpv6TunnelRoute = false
        var badIpv4Marker = false
        var badIpv6Marker = false
        var leaveIpv4Route = false
        var leaveIpv6Route = false
        var leaveTunnel = false
        var changedSnapshotWhenDisconnected = false
        var failureAt: String? = null
        val connectOutcomes = mutableListOf<DesktopEngineStartOutcome>()
        val markerRequests = mutableListOf<Pair<String, String>>()
        val dnsRequests = mutableListOf<String>()

        override fun directProbeRequest(): String {
            directProbeCount++
            if (!connected && connectCount > 0) return directResponseAfterDisconnect ?: directResponse
            return directResponse
        }
        override fun connect(): DesktopEngineStartOutcome {
            connectCount++
            val outcome = connectOutcomes.removeFirstOrNull() ?: DesktopEngineStartOutcome.Started
            if (outcome == DesktopEngineStartOutcome.Started) connected = true
            return outcome
        }
        override fun snapshot() = SingboxDesktopConnection.Snapshot(
            state = activeState,
            operationPending = false,
            disconnecting = false,
            errorMessage = "fake state error",
            diagnosticFailure = IllegalStateException("fake diagnostic"),
        )
        override fun awaitHelperDiagnostic() = helperDiagnosticAvailable
        override fun activeTunnelInterface() = "ozero-test"
        override fun requestThroughTunnel(destination: String, addressFamily: String): String {
            markerRequests += destination to addressFamily
            val wrongMarker = when (addressFamily) {
                "ipv4" -> badIpv4Marker
                "ipv6" -> badIpv6Marker
                else -> false
            }
            return if (wrongMarker) "wrong marker" else "marker OZERO_INSTALLED_VPN_TUNNEL_MARKER"
        }
        override fun verifyDns(destination: String) {
            dnsRequests += destination
            if (failureAt == "dns") error("fake DNS failure")
        }
        override fun disconnect() {
            disconnectCount++
            connected = false
            if (failureAt == "disconnect") error("fake disconnect failure")
        }
        override fun awaitDisconnected() {
            awaitDisconnectCount++
            if (failureAt == "await-disconnect") error("fake await failure")
        }
        override fun awaitRequests() {
            awaitRequestsCount++
            if (failureAt == "await-requests") error("fake upstream failure")
        }
        override fun stopAndClose(): Boolean {
            stopCount++
            if (stopThrows) error("fake stop failure")
            return stopResult
        }
        override fun closeResources() {
            closeResourcesCount++
            if (closeThrows) error("fake resource close failure")
        }
        override fun awaitHelperExit(): Boolean {
            awaitHelperExitCount++
            if (changedSnapshotWhenDisconnected) dependencies.changedFinalSnapshot = true
            return helperExit
        }
    }

    private fun assertRejectedNamespace(
        linksExitCode: Int,
        links: String,
    ) {
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
                linksExitCode = linksExitCode,
                linksOutput = links,
                ipv4RouteExitCode = 2,
                ipv6RouteExitCode = 2,
            )
        }
    }

    private fun snapshot(
        state: DesktopVpnController.State,
        operationPending: Boolean = false,
        errorMessage: String? = null,
    ) = SingboxDesktopConnection.Snapshot(
        state = state,
        operationPending = operationPending,
        disconnecting = operationPending,
        errorMessage = errorMessage,
    )
}
