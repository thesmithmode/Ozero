package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.CommandResult
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.LifecycleSession
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.startSelfParentBoundLinuxProcess
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.currentLinuxUid
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails
import ru.ozero.desktop.vpn.linux.linuxLocalAuthorizationErrorCodes

private const val TEST_DESTINATION = "203.0.113.7"
private const val TEST_DESTINATION_IPV6 = "2001:db8::7"
private const val HTTP_MARKER = "OZERO_INSTALLED_VPN_TUNNEL_MARKER"
private const val DIRECT_MARKER = "OZERO_INSTALLED_VPN_DIRECT_MARKER"

/** Installed HEV smoke uses only loopback. Policy TUN needs an isolated, non-loopback peer. */
internal object InstalledLinuxVpnLifecycleSmoke {
    private const val HELPER_PATH = "/usr/libexec/ozero/ozero-net-helper"
    private const val TEST_PORT = 18_080
    private const val CONNECTION_CYCLES = 2

    fun run() {
        val dependencies = RealRunDependencies()
        if (dependencies.realPolkitRequired) {
            check(
                System.getenv("OZERO_INSTALLED_POLICY_LAB") != "1" &&
                    System.getenv("OZERO_INSTALLED_IPV6_BLOCK_LAB") != "1",
            ) {
                "The authentic Polkit lab accepts only the loopback VPN lifecycle"
            }
        }
        if (System.getenv("OZERO_INSTALLED_IPV6_BLOCK_LAB") != "1") {
            return run(dependencies, System.getenv("OZERO_INSTALLED_POLICY_LAB"), ::exercisePolicy)
        }
        InstalledLinuxIpv6BlockSmoke.requirePrivateLab(dependencies)
        verifyIsolatedNetworkRestoration(dependencies, "IPv6") {
            exercisePolicy(dependencies, dependencies.pkexecAuthorizationAvailable())
        }
        println("OZERO_INSTALLED_LINUX_IPV6_BLOCK_OK")
    }

    internal fun run(
        dependencies: RunDependencies,
        policyLab: String?,
        exercise: (RunDependencies, Boolean) -> Process?,
    ) {
        if (policyLab != "1") return run(dependencies)
        InstalledLinuxPolicyTunSmoke.requireIsolatedLab(dependencies)
        verifyIsolatedNetworkRestoration(dependencies, "Policy") {
            exercise(dependencies, dependencies.pkexecAuthorizationAvailable())
        }
        println("OZERO_INSTALLED_LINUX_POLICY_TUN_OK")
    }

    private fun exercisePolicy(dependencies: RunDependencies, pkexecAuthorized: Boolean): Process? {
        val helper = AtomicReference<Process?>()
        val client = createInstalledBrokerClient(
            helper,
            pkexecAuthorized,
            InstalledHelperDiagnosticCapture(),
        )
        LinuxHelperSessionBroker.installClientForPackageSmoke(client).use {
            client.use {
                if (System.getenv("OZERO_INSTALLED_IPV6_BLOCK_LAB") == "1") {
                    InstalledLinuxIpv6BlockSmoke.exercise(dependencies)
                } else {
                    InstalledLinuxPolicyTunSmoke.exercise(dependencies)
                }
            }
        }
        return helper.get()
    }

    internal fun run(dependencies: RunDependencies) {
        reportStage("startup")
        check(dependencies.osName.startsWith("Linux", ignoreCase = true)) {
            "Installed Linux VPN smoke is available only on Linux"
        }
        check(dependencies.helperAvailable) { "Installed Linux network helper is unavailable" }
        requireLoopbackOnlyNetworkNamespace(dependencies)
        reportStage("loopback-namespace-validated")
        val pkexecAuthorized = !dependencies.realPolkitRequired && dependencies.pkexecAuthorizationAvailable()
        reportStage(
            if (dependencies.realPolkitRequired) {
                "real-polkit-agent-required"
            } else if (pkexecAuthorized) {
                "pkexec-authorization-available"
            } else {
                "pkexec-authorization-unavailable"
            },
        )

        val initialNetwork = networkSnapshot(dependencies::ip)
        reportStage("initial-network-snapshot-captured")
        val session = dependencies.openSession(initialNetwork, pkexecAuthorized)
        var connected = false
        withSmokeCleanup(
            {
                if (connected) {
                    session.disconnect()
                    session.awaitDisconnected()
                }
            },
            { check(session.stopAndClose()) { "Installed VPN smoke could not cleanly stop the app connection" } },
            session::closeResources,
        ) {
            check(session.directProbeRequest() == DIRECT_MARKER) {
                "Ordinary loopback network failed before the installed VPN connection"
            }
            reportStage("direct-loopback-probe-passed")
            repeat(CONNECTION_CYCLES) { cycle ->
                reportStage(if (cycle == 0) "initial-cycle" else "reconnect-cycle")
                reportStage("connect-started")
                val outcome = session.connect()
                if (outcome != DesktopEngineStartOutcome.Started) {
                    failConnection(outcome, session)
                }
                connected = true
                reportStage("connect-completed")
                reportStage("bundled-sing-box-connected")
                check(
                    session.snapshot().state ==
                        ru.ozero.desktop.vpn.core.DesktopVpnController.State.ACTIVE_UNVERIFIED,
                ) {
                    "Installed app did not retain an active VPN session after connect"
                }

                val tunnelInterface = session.activeTunnelInterface()
                verifyTunnelTraffic(dependencies, session, tunnelInterface)

                session.disconnect()
                session.awaitDisconnected()
                connected = false
                reportStage("disconnect-completed")
                verifyNetworkRestoration(dependencies, session, initialNetwork, tunnelInterface)
            }
            session.awaitRequests()
            reportStage("reconnect-and-cleanup-verified")
        }
        check(session.awaitHelperExit()) {
            "Installed helper broker remained alive after VPN disconnect"
        }
        reportStage("helper-process-exit-verified")
        val finalNetwork = networkSnapshot(dependencies::ip)
        reportNetworkMismatch(initialNetwork, finalNetwork)
        check(finalNetwork == initialNetwork) {
            "Installed VPN smoke left network routes, rules, or interfaces behind: " +
                networkSnapshotDifference(initialNetwork, finalNetwork)
        }
        reportStage("cleanup-verified")
        println("OZERO_INSTALLED_LINUX_VPN_LIFECYCLE_OK")
    }

    internal fun routeUsesInterface(result: CommandResult, interfaceName: String): Boolean {
        if (result.exitCode != 0 || interfaceName.isBlank()) return false
        val fields = result.stdout.trim().split(Regex("\\s+"))
        val devicePositions = fields.indices.filter { fields[it] == "dev" }
        return devicePositions.size == 1 && fields.getOrNull(devicePositions.single() + 1) == interfaceName
    }

    internal interface RunDependencies {
        val osName: String
        val helperAvailable: Boolean
        val realPolkitRequired: Boolean get() = false
        val labFiles: InstalledLinuxPolicyTunSmoke.LabFiles get() = InstalledLinuxPolicyTunSmoke.SystemLabFiles
        fun ip(vararg arguments: String): CommandResult
        fun pkexecAuthorizationAvailable(): Boolean
        fun openSession(initialNetwork: List<String>, pkexecAuthorized: Boolean): LifecycleSession
    }

    internal interface LifecycleSession {
        fun directProbeRequest(): String
        fun connect(): DesktopEngineStartOutcome
        fun snapshot(): SingboxDesktopConnection.Snapshot
        fun awaitHelperDiagnostic(): Boolean
        fun activeTunnelInterface(): String
        fun requestThroughTunnel(destination: String, addressFamily: String): String
        fun verifyDns(destination: String)
        fun disconnect()
        fun awaitDisconnected()
        fun awaitRequests()
        fun stopAndClose(): Boolean
        fun closeResources()
        fun awaitHelperExit(): Boolean
    }

    internal class RealRunDependencies(
        override val realPolkitRequired: Boolean = System.getenv("OZERO_INSTALLED_REAL_POLKIT_LAB") == "1",
        private val launch: (ProcessBuilder) -> Process = { it.start() },
    ) : RunDependencies {
        override val osName: String get() = System.getProperty("os.name")
        override val helperAvailable: Boolean get() = Files.isExecutable(Path.of(HELPER_PATH))
        override fun ip(vararg arguments: String): CommandResult = runIp(*arguments)
        override fun pkexecAuthorizationAvailable(): Boolean = probePkexecAuthorization()

        override fun openSession(initialNetwork: List<String>, pkexecAuthorized: Boolean): LifecycleSession {
            val upstream = ControlledSocksUpstream(
                TEST_DESTINATION,
                TEST_PORT,
                HTTP_MARKER,
                CONNECTION_CYCLES,
                ipv6Destination = TEST_DESTINATION_IPV6,
            )
            val profile = SingboxDesktopProfile.parse(socksProfile(upstream.port))
            val helperProcess = AtomicReference<Process?>()
            val helperDiagnostics = InstalledHelperDiagnosticCapture()
            val brokerClient = createInstalledBrokerClient(
                helperProcess, pkexecAuthorized, helperDiagnostics, requireRealPolkitAgent = realPolkitRequired,
            )
            val brokerScope = LinuxHelperSessionBroker.installClientForPackageSmoke(brokerClient)
            val connection = SingboxDesktopConnection()
            val directProbe = DirectProbeServer(DIRECT_MARKER, probes = CONNECTION_CYCLES + 1)
            return object : LifecycleSession {
                override fun directProbeRequest() = directProbe.request()
                override fun connect() = connection.connectWithOutcome(profile).get(75, TimeUnit.SECONDS)
                override fun snapshot() = connection.snapshot()
                override fun awaitHelperDiagnostic() = helperDiagnostics.await()
                override fun activeTunnelInterface() = this@RealRunDependencies.activeTunnelInterface()
                override fun requestThroughTunnel(destination: String, addressFamily: String) =
                    this@InstalledLinuxVpnLifecycleSmoke.requestThroughTunnel(destination, addressFamily)
                override fun verifyDns(destination: String) = InstalledDnsProbe.verify(destination)
                override fun disconnect(): Unit = connection.disconnect()
                override fun awaitDisconnected() =
                    this@InstalledLinuxVpnLifecycleSmoke.awaitDisconnected(connection::snapshot)
                override fun awaitRequests() = upstream.awaitRequests()
                override fun stopAndClose() = connection.stopAndClose()
                override fun closeResources() {
                    withSmokeCleanup(
                        upstream::close,
                        {
                            reportStage("helper-broker-close-started")
                            try {
                                brokerClient.close()
                            } finally {
                                helperProcess.get()?.let { process ->
                                    val status = if (process.isAlive) {
                                        "helper-process-still-running"
                                    } else {
                                        "helper-process-exit-status-${process.exitValue()}"
                                    }
                                    reportStage(status)
                                }
                            }
                            reportStage("helper-broker-close-completed")
                        },
                        brokerScope::close,
                    ) {
                        directProbe.close()
                    }
                }
                override fun awaitHelperExit() = helperProcess.get()?.waitFor(5, TimeUnit.SECONDS) == true
            }
        }

        private fun socksProfile(upstreamPort: Int): String =
            """
                {
                  "inbounds": [{"type": "socks", "tag": "ozero-smoke-in", "listen": "127.0.0.1", "listen_port": 1080}],
                  "outbounds": [
                    {
                      "type": "socks",
                      "tag": "ozero-smoke-upstream",
                      "server": "127.0.0.1",
                      "server_port": $upstreamPort
                    }
                  ],
                  "route": {"final": "ozero-smoke-upstream"}
                }
            """.trimIndent()

        private fun probePkexecAuthorization(): Boolean = runCatching {
            val command = ProcessBuilder(
                "/usr/bin/pkexec",
                "--disable-internal-agent",
                "/usr/bin/true",
            ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            val probe = launch(command)
            if (!probe.waitFor(5, TimeUnit.SECONDS)) {
                probe.destroyForcibly()
                probe.waitFor(2, TimeUnit.SECONDS)
                false
            } else {
                probe.exitValue() == 0
            }
        }.getOrDefault(false)

        private fun runIp(vararg arguments: String): CommandResult {
            val process = launch(ProcessBuilder("/usr/sbin/ip", *arguments).redirectErrorStream(true))
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor(10, TimeUnit.SECONDS)) { "Isolated ip inspection did not finish" }
            return CommandResult(process.exitValue(), output)
        }

        private fun activeTunnelInterface(): String {
            val links = runIp("-o", "link", "show").requireSuccess()
            return findActiveTunnelInterface(links)
        }
    }

    private fun failConnection(outcome: DesktopEngineStartOutcome, session: LifecycleSession): Nothing {
        typedFailureCodeMarker(outcome)?.let(::println)
        System.out.flush()
        reportStage("connect-failed")
        reportStage(
            if (session.awaitHelperDiagnostic()) "helper-diagnostic-captured" else "helper-diagnostic-unavailable",
        )
        throw IllegalStateException(
            "Installed app did not complete its normal VPN connect path: $outcome",
            session.snapshot().diagnosticFailure,
        )
    }

    internal fun typedFailureCodeMarker(outcome: DesktopEngineStartOutcome): String? =
        failureCodeMarker((outcome as? DesktopEngineStartOutcome.Failed)?.errorCode)

    private fun createInstalledBrokerClient(
        helperProcess: AtomicReference<Process?>,
        pkexecAuthorized: Boolean,
        helperDiagnostics: InstalledHelperDiagnosticCapture,
        requireRealPolkitAgent: Boolean = false,
    ): ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient {
        val helperPath = Path.of(HELPER_PATH)
        val uid = currentLinuxUid()
        return LinuxHelperSessionBroker.createClient(
            helperPath = helperPath,
            startupTimeoutMillis = 15_000,
            defaultRequestTimeoutMillis = 30_000,
            shutdownTimeoutMillis = 30_000,
            processLauncher = { command ->
                val builder = ProcessBuilder(
                    brokerCommand(command, pkexecAuthorized, uid, requireRealPolkitAgent),
                )
                // Authentic package lane must exercise the same stable native
                // parent as production, not the retiring connection worker.
                val process = if (requireRealPolkitAgent) {
                    startSelfParentBoundLinuxProcess(builder)
                } else {
                    builder.start()
                }
                process.also(helperProcess::set)
            },
            diagnosticLogger = helperDiagnostics::record,
        )
    }

    internal fun brokerCommand(
        command: List<String>,
        pkexecAuthorized: Boolean,
        uid: Long,
        requireRealPolkitAgent: Boolean = false,
    ): List<String> {
        val expected = listOf("/usr/libexec/ozero/ozero-auth-agent")
        check(command == expected) {
            "Installed helper broker did not request the standard authentication agent"
        }
        // The authentic PAM/seat lab must exercise the real installed agent. It
        // must never fall back to sudo or the unrelated /usr/bin/true probe.
        if (requireRealPolkitAgent) return command
        return if (pkexecAuthorized) {
            listOf("/usr/bin/pkexec", "--disable-internal-agent", HELPER_PATH, "session")
        } else {
            listOf("/usr/bin/sudo", "-n", "/usr/bin/env", "PKEXEC_UID=$uid", HELPER_PATH, "session")
        }
    }

    private class InstalledHelperDiagnosticCapture {
        private val received = CountDownLatch(1)
        private val firstDetail = AtomicReference<String?>()

        fun record(message: String, failure: Throwable) {
            if (message != "Linux helper reported a failed operation") return
            val detail = buildString {
                append(failure.message ?: failure.javaClass.simpleName)
                failure.stackTrace.asSequence()
                    .filter { it.className == "ozero.helper" }
                    .take(12)
                    .forEach { frame ->
                        append("\n  at ")
                            .append(frame.methodName)
                            .append('(')
                            .append(frame.fileName ?: "unknown")
                            .append(':')
                            .append(frame.lineNumber)
                            .append(')')
                    }
            }
            val safeDetail = DesktopLogStore.sanitizeForDisplay(detail).take(MAX_DIAGNOSTIC_CHARS)
            if (firstDetail.compareAndSet(null, safeDetail)) {
                System.out.println("OZERO_INSTALLED_LINUX_HELPER_DIAGNOSTIC=$safeDetail")
                System.out.flush()
            }
            received.countDown()
        }

        fun await(): Boolean = received.await(DIAGNOSTIC_WAIT_MILLIS, TimeUnit.MILLISECONDS)

        private companion object {
            const val MAX_DIAGNOSTIC_CHARS = 4_000
            const val DIAGNOSTIC_WAIT_MILLIS = 3_000L
        }
    }

    internal fun validateLoopbackOnlyNetworkNamespace(
        linksExitCode: Int,
        linksOutput: String,
        ipv4RouteExitCode: Int,
        ipv6RouteExitCode: Int,
    ) {
        check(linksExitCode == 0) { "Could not inspect the installed VPN smoke network namespace" }
        val names = linksOutput.lineSequence().filter(String::isNotBlank).map { line ->
            Regex("^\\d+: ([^:@]+)").find(line)?.groupValues?.get(1)
                ?: error("Could not parse an interface name in the isolated smoke namespace")
        }.toList()
        check(names == listOf("lo")) {
            "Installed VPN smoke requires a loopback-only namespace and refuses external interfaces"
        }
        check(ipv4RouteExitCode != 0) {
            "Installed VPN smoke refuses a namespace with a pre-existing IPv4 route to its test destination"
        }
        check(ipv6RouteExitCode != 0) {
            "Installed VPN smoke refuses a namespace with a pre-existing IPv6 route to its test destination"
        }
    }

    internal fun findActiveTunnelInterface(links: String): String {
        val names = links.lineSequence().filter(String::isNotBlank).mapNotNull { line ->
            Regex("^\\d+: ([^:@]+)").find(line)?.groupValues?.get(1)
        }.filter { it.startsWith("ozero") && it != "lo" }.toList()
        check(names.size == 1) { "Installed app did not create exactly one Ozero tunnel interface" }
        return names.single()
    }

    private fun requestThroughTunnel(destination: String, addressFamily: String): String =
        requestInstalledHttpMarker(
            destination = destination,
            port = TEST_PORT,
            onConnected = { reportStage("$addressFamily-marker-socket-connected") },
            reportStage = { reportStage("$addressFamily-$it") },
        )

    internal fun isTerminalDisconnectFailure(snapshot: SingboxDesktopConnection.Snapshot): Boolean =
        !snapshot.operationPending &&
            snapshot.state == ru.ozero.desktop.vpn.core.DesktopVpnController.State.FAILED

    internal fun awaitDisconnected(
        snapshotProvider: () -> SingboxDesktopConnection.Snapshot,
        timeoutMillis: Long = 30_000,
        sleep: (Long) -> Unit = Thread::sleep,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            val snapshot = snapshotProvider()
            if (!snapshot.operationPending &&
                snapshot.state == ru.ozero.desktop.vpn.core.DesktopVpnController.State.STOPPED
            ) {
                return
            }
            if (isTerminalDisconnectFailure(snapshot)) {
                reportStage("disconnect-failed")
                val failure = snapshot.diagnosticFailure
                failureCodeMarker(linuxHelperFailureDetails(failure)?.errorCode)?.let(::println)
                println("OZERO_INSTALLED_VPN_STOP_KIND ${disconnectFailureKind(failure)}")
                System.out.flush()
                throw IllegalStateException("Installed VPN disconnect failed: ${snapshot.errorMessage}", failure)
            }
            sleep(25)
        }
        error("Installed VPN disconnect did not reach STOPPED within 30 seconds")
    }

    internal data class CommandResult(val exitCode: Int, val stdout: String)
}

private fun verifyTunnelTraffic(dependencies: RunDependencies, session: LifecycleSession, tunnelInterface: String) {
    val activeRoute = dependencies.ip("-4", "route", "get", TEST_DESTINATION)
    check(InstalledLinuxVpnLifecycleSmoke.routeUsesInterface(activeRoute, tunnelInterface)) {
        "The controlled profile destination is not routed through the HEV tunnel"
    }
    reportStage("tunnel-route-verified")
    val activeRouteIpv6 = dependencies.ip("-6", "route", "get", TEST_DESTINATION_IPV6)
    check(InstalledLinuxVpnLifecycleSmoke.routeUsesInterface(activeRouteIpv6, tunnelInterface)) {
        "The controlled IPv6 profile destination is not routed through the HEV tunnel"
    }
    reportStage("ipv6-tunnel-route-verified")
    reportStage("ipv4-marker-request-started")
    val tunneledResponse = session.requestThroughTunnel(TEST_DESTINATION, "ipv4")
    check(tunneledResponse.contains(HTTP_MARKER)) {
        "The marker response did not return through the installed HEV tunnel"
    }
    reportStage("ipv4-marker-response-verified")
    reportStage("ipv6-marker-request-started")
    val tunneledIpv6Response = session.requestThroughTunnel(TEST_DESTINATION_IPV6, "ipv6")
    check(tunneledIpv6Response.contains(HTTP_MARKER)) {
        "The IPv6 marker response did not return through the installed HEV tunnel"
    }
    reportStage("ipv6-marker-response-verified")

    reportStage("marker-traffic-through-tunnel-verified")
    reportStage("dns-request-started")
    session.verifyDns(TEST_DESTINATION)
    reportStage("dns-tcp-through-tunnel-verified")
}

private fun verifyNetworkRestoration(
    dependencies: RunDependencies,
    session: LifecycleSession,
    initialNetwork: List<String>,
    tunnelInterface: String,
) {
    val restoredNetwork = networkSnapshot(dependencies::ip)
    reportNetworkMismatch(initialNetwork, restoredNetwork)
    check(restoredNetwork == initialNetwork) {
        "Disconnect did not restore the isolated network: " +
            networkSnapshotDifference(initialNetwork, restoredNetwork)
    }
    check(dependencies.ip("-4", "route", "get", TEST_DESTINATION).exitCode != 0) {
        "The VPN destination remained routed after disconnect"
    }
    check(dependencies.ip("-6", "route", "get", TEST_DESTINATION_IPV6).exitCode != 0) {
        "The IPv6 VPN destination remained routed after disconnect"
    }
    check(dependencies.ip("link", "show", "dev", tunnelInterface).exitCode != 0) {
        "The HEV tunnel interface remained after disconnect"
    }
    check(session.directProbeRequest() == DIRECT_MARKER) {
        "Ordinary loopback network was not available after VPN disconnect"
    }
    reportStage("network-restoration-verified")
}

private fun failureCodeMarker(errorCode: String?): String? {
    return errorCode
        ?.takeIf {
            it in linuxLocalAuthorizationErrorCodes ||
                it in setOf(
                    "ROUTING_POLICY_UNVERIFIED", "SESSION_ACTIVE", "STALE_SESSION", "INSTALLATION_INVALID",
                    "ENGINE_START_FAILED", "VPN_HANDOVER_FAILED", "ROUTE_SETUP_FAILED", "TUN_UNAVAILABLE",
                    "FPTN_TUN_ADDRESS_CONFLICT",
                    "ROUTES_UNAVAILABLE", "STATE_UNAVAILABLE", "DNS_SETUP_FAILED", "START_CANCELLED",
                    "ROUTE_CONFLICT", "RESOLVER_ACCESS_DENIED", "RESOLVER_UNAVAILABLE", "TOOL_UNSUPPORTED",
                    "WORKER_START_FAILED", "DNS_REVERSE_MAPPING_INVALID", "SYSTEM_DIRECTORY_UNAVAILABLE",
                    "SYSTEM_COMPONENT_UNTRUSTED", "SYSTEM_COMPONENT_UNAVAILABLE", "ROUTE_TABLE_IN_USE",
                    "PORT_IN_USE", "DEPENDENCY_MISSING", "DNS_REDIRECT_FAILED", "HELPER_FAILED",
                    "WARP_HANDSHAKE_TIMEOUT",
                )
        }
        ?.let { "OZERO_INSTALLED_VPN_CODE $it" }
}

private fun disconnectFailureKind(failure: Throwable?): String = when (failure) {
    null -> "unavailable"
    is java.io.IOException -> "io"
    is IllegalStateException -> "state"
    is InterruptedException -> "interrupted"
    else -> "other"
}

private fun requireLoopbackOnlyNetworkNamespace(dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies) {
    val links = dependencies.ip("-o", "link", "show")
    val ipv4Preflight = dependencies.ip("-4", "route", "get", TEST_DESTINATION)
    val ipv6Preflight = dependencies.ip("-6", "route", "get", TEST_DESTINATION_IPV6)
    InstalledLinuxVpnLifecycleSmoke.validateLoopbackOnlyNetworkNamespace(
        linksExitCode = links.exitCode,
        linksOutput = links.stdout,
        ipv4RouteExitCode = ipv4Preflight.exitCode,
        ipv6RouteExitCode = ipv6Preflight.exitCode,
    )
}

private fun reportStage(stage: String) {
    println("OZERO_INSTALLED_LINUX_VPN_STAGE=$stage")
    System.out.flush()
}

private fun reportNetworkMismatch(before: List<String>, after: List<String>) {
    networkMismatchStages(before, after).forEach(::reportStage)
}

internal fun verifyIsolatedNetworkRestoration(
    dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies,
    label: String,
    exercise: () -> Process?,
) {
    val before = networkSnapshot(dependencies::ip)
    var completed = false
    var helper: Process? = null
    withSmokeCleanup(
        {
            if (completed) {
                check(helper?.waitFor(10, TimeUnit.SECONDS) == true) { "$label helper broker did not exit" }
            }
        },
        {
            val after = networkSnapshot(dependencies::ip)
            reportNetworkMismatch(before, after)
            check(after == before) {
                "$label smoke did not restore the isolated network: ${networkSnapshotDifference(before, after)}"
            }
        },
    ) {
        helper = exercise()
        completed = true
    }
}

internal fun networkSnapshot(ip: (Array<out String>) -> CommandResult): List<String> = listOf(
    canonicalNetworkEntries(ip(arrayOf("-j", "link", "show")).requireSuccess(), false),
    canonicalNetworkEntries(ip(arrayOf("-4", "-j", "route", "show", "table", "all")).requireSuccess(), true),
    canonicalNetworkEntries(ip(arrayOf("-6", "-j", "route", "show", "table", "all")).requireSuccess(), true),
    canonicalNetworkEntries(ip(arrayOf("-4", "-j", "rule", "show")).requireSuccess(), false),
    canonicalNetworkEntries(ip(arrayOf("-6", "-j", "rule", "show")).requireSuccess(), false),
)

internal fun networkMismatchStages(before: List<String>, after: List<String>): List<String> {
    val stages = listOf(
        "network-mismatch-links",
        "network-mismatch-ipv4-routes",
        "network-mismatch-ipv6-routes",
        "network-mismatch-ipv4-rules",
        "network-mismatch-ipv6-rules",
    )
    require(before.size == stages.size && after.size == stages.size)
    return stages.indices.filter { before[it] != after[it] }.map(stages::get)
}

internal fun canonicalNetworkEntries(json: String, routes: Boolean): String {
    val tokens = JSONTokener(json)
    val entries = tokens.nextValue() as? JSONArray ?: error("Invalid network snapshot")
    check(tokens.nextClean() == '\u0000') { "Invalid network snapshot" }
    val objects = (0 until entries.length()).map { index ->
        entries.opt(index) as? JSONObject ?: error("Invalid network snapshot entry")
    }
    val ordered = if (routes) {
        objects.forEach { entry ->
            check(!entry.has("dst") || entry.opt("dst") is String) { "Invalid network snapshot route destination" }
        }
        objects.sortedBy { entry ->
            if (!entry.has("dst")) {
                "default"
            } else {
                entry.opt("dst") as? String ?: error("Invalid network snapshot route destination")
            }
        }
    } else {
        objects
    }
    return ordered.joinToString(prefix = "[", postfix = "]", separator = ",") { canonicalJson(it) }
}

private fun canonicalJson(value: Any): String = when (value) {
    is JSONObject -> value.keySet().sorted().joinToString(prefix = "{", postfix = "}", separator = ",") { key ->
        "${JSONObject.quote(key)}:${canonicalJson(value.get(key))}"
    }
    is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]", separator = ",") {
        canonicalJson(value.get(it))
    }
    is String -> JSONObject.quote(value)
    is Number -> JSONObject.numberToString(value)
    is Boolean -> value.toString()
    JSONObject.NULL -> "null"
    else -> error("Invalid network snapshot value")
}

internal fun networkSnapshotDifference(before: List<String>, after: List<String>): String {
    val names = listOf("links", "ipv4-routes", "ipv6-routes", "ipv4-rules", "ipv6-rules")
    return names.indices.filter { before[it] != after[it] }.joinToString("; ") { index ->
        val detail = runCatching {
            val old = JSONArray(before[index])
            val new = JSONArray(after[index])
            val fields = mutableSetOf<String>()
            for (row in 0 until maxOf(old.length(), new.length())) {
                val left = old.optJSONObject(row)
                val right = new.optJSONObject(row)
                val keys = left?.keySet().orEmpty() + right?.keySet().orEmpty()
                for (key in keys) {
                    if (left?.opt(key)?.toString() != right?.opt(key)?.toString()) fields.add(key)
                }
            }
            val safeFields = fields.filter { it.matches(Regex("[a-zA-Z0-9_]{1,40}")) }.sorted()
            "entries=${old.length()}->${new.length()}, fields=${safeFields.joinToString(",")}"
        }.getOrDefault("unavailable")
        "${names[index]} ($detail)"
    }
}

private fun CommandResult.requireSuccess(): String {
    check(exitCode == 0) { "Isolated ip inspection failed: ${stdout.take(500)}" }
    return stdout
}

internal fun withSmokeCleanup(vararg cleanup: () -> Unit, exercise: () -> Unit) {
    var failure = runCatching(exercise).exceptionOrNull()
    for (action in cleanup) {
        val next = runCatching(action).exceptionOrNull() ?: continue
        val primary = failure
        if (primary == null) {
            failure = next
        } else if (primary !== next) {
            primary.addSuppressed(next)
        }
    }
    failure?.let { throw it }
}
