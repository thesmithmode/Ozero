package ru.ozero.desktop

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetBridge
import ru.ozero.desktop.engines.urnetwork.URNETWORK_MTU
import ru.ozero.desktop.engines.urnetwork.URNETWORK_TUN_ADDRESSES
import ru.ozero.desktop.engines.urnetwork.UrnetworkControlPlaneEndpoint
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressMetadata
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressTarget
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopRuntimeSession
import ru.ozero.desktop.engines.urnetwork.UrnetworkPacketBatchCodec
import ru.ozero.desktop.engines.urnetwork.UrnetworkPacketBatchPort
import ru.ozero.desktop.engines.urnetwork.UrnetworkPacketTunnelBridge
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxTunDevice
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.LinuxRouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

/** Installed URnetwork packet bridge against a local fixture, not a provider or SDK session. */
internal object InstalledLinuxUrnetworkPacketFixtureSmoke {
    private const val PEER = "192.0.2.130"
    private const val PORT = 19443
    private const val DESTINATION = "203.0.113.20"
    private val peerAddress = InetAddress.getByName(PEER)

    internal fun acceptsPeerDatagram(packet: DatagramPacket): Boolean =
        packet.address == peerAddress && packet.port == PORT

    fun exercise(dependencies: RunDependencies) {
        stage("entry")
        check(System.getenv("OZERO_INSTALLED_URNETWORK_FIXTURE_HTTPS_LAB") == "1")
        stage("lab_validation")
        InstalledLinuxPolicyTunSmoke.requireIsolatedLab(dependencies)
        stage("tun_lease")
        val lease = LinuxRouteConfigurator().createUrnetworkTunLease(URNETWORK_TUN_ADDRESSES, URNETWORK_MTU)
        stage("tun_open")
        val tunnel = try {
            LinuxTunDevice.open("ozero-urnet")
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        }
        stage("metadata")
        val metadata = UrnetworkDesktopEgressMetadata(
            interfaceName = tunnel.name,
            addresses = URNETWORK_TUN_ADDRESSES,
            mtu = URNETWORK_MTU,
            controlPlaneEndpoints = listOf(
                UrnetworkControlPlaneEndpoint("api.bringyour.com", PEER),
                UrnetworkControlPlaneEndpoint("connect.bringyour.com", PEER),
            ),
            parentHelperLeaseId = lease.leaseId,
        )
        stage("target")
        val egress = UrnetworkDesktopEgressTarget(metadata, tunnel, lease) { device, tunLease ->
            stage("fixture_session")
            FixtureSession(device, checkNotNull(tunLease)).also { stage("fixture_bridge_ready") }
        }
        val target = PolicyTunTargetBridge.fromUrnetwork("urnetwork", egress, egress)
        stage("bundle")
        BundledSingboxRuntime.extract().use { bundle ->
            val store = InstalledLinuxPolicyTunSmoke.createLabPolicyStore(
                bundle.runtimeDirectory.resolve("urnetwork-fixture-policy.json"),
            )
            DesktopPolicyRuntime(store).use { runtime ->
                InstalledLinuxPolicyGroupsSmoke.verifyAndDisconnect(
                    disconnect = { runtime.disconnect().get(60, TimeUnit.SECONDS) },
                    stopped = { runtime.snapshot().state == DesktopVpnController.State.STOPPED },
                ) {
                    val logBefore = runCatching { DesktopLogStore().readRecent() }.getOrDefault(emptyList())
                    stage("policy_start")
                    val result = runtime.startTargets(
                        listOf(target), bypassLan = false, ipv6Enabled = false, dnsServerAddress = "1.1.1.1",
                    ).get(100, TimeUnit.SECONDS)
                    stage(
                        when (result) {
                            DesktopProxyConnection.StartOutcome.Started -> "policy_started"
                            DesktopProxyConnection.StartOutcome.Rejected -> "policy_rejected"
                            DesktopProxyConnection.StartOutcome.Cancelled -> "policy_cancelled"
                            is DesktopProxyConnection.StartOutcome.Failed -> "policy_failed"
                        },
                    )
                    if (result is DesktopProxyConnection.StartOutcome.Failed) {
                        reportFailure(result)
                        reportHelperLocation(logBefore)
                    }
                    check(result == DesktopProxyConnection.StartOutcome.Started)
                    check(runtime.snapshot().state == DesktopVpnController.State.ACTIVE_UNVERIFIED)
                    stage("route_check")
                    InstalledLinuxPolicyTunSmoke.requireRoute(
                        dependencies, DESTINATION, RoutePlan.SINGBOX_LINUX_INTERFACE,
                    )
                    InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, PEER, "lab0")
                    stage("await_https")
                    awaitInstalledHttpsProbe(
                        "OZERO_INSTALLED_URNETWORK_FIXTURE_HTTPS_LAB",
                        "urnetwork-fixture-https-control",
                        "URnetwork fixture",
                    )
                }
            }
        }
        println("OZERO_INSTALLED_URNETWORK_PACKET_FIXTURE_CLEANUP_OK")
    }

    private fun reportFailure(result: DesktopProxyConnection.StartOutcome.Failed) {
        val causes = generateSequence(result.failure) { it.cause }.take(8).toList()
        val helper = causes.filterIsInstance<LinuxHelperBrokerException>().firstOrNull()
        val allowed = setOf(
            "ROUTE_CONFLICT", "ROUTE_SETUP_FAILED", "TUN_UNAVAILABLE", "ENGINE_START_FAILED",
            "ROUTING_POLICY_UNVERIFIED", "RESOLVER_UNAVAILABLE", "SESSION_ACTIVE", "STALE_SESSION",
            "INSTALLATION_INVALID", "HELPER_FAILED",
        )
        val code = helper?.errorCode?.let { if (it in allowed) it else "OTHER" } ?: "NONE"
        val category = when {
            helper != null -> "helper"
            causes.any { it is RouteConfigurationException } -> "route"
            causes.any { it is IllegalArgumentException } -> "argument"
            causes.any { it is java.io.IOException } -> "io"
            causes.isEmpty() -> "none"
            else -> "other"
        }
        println("OZERO_URNETWORK_FIXTURE_FAILURE=$code:$category:${result.cleanupComplete}")
        System.out.flush()
    }

    private fun reportHelperLocation(before: List<String>) {
        val functions = setOf(
            "start_session_lease", "start_singbox_tun", "validate_singbox_parent_lease",
            "validate_singbox_parent_group", "policy_native_states", "native_parent_identity_current",
            "validate_session_start_payload", "startup_guard_for_broker", "owned_startup_guard",
            "require_startup_guard_blocked", "start_singbox_run_lease", "start_routes", "run_ip",
            "validate_tun_device_access", "find_active_urnetwork_tun_lease", "ensure_singbox_tun_interface",
            "validate_bridge_return_ports_available", "planned_bridge_return_guards",
        )
        val pattern = Regex("ozero\\.helper\\.([a-z_]+)\\(ozero-net-helper:([0-9]{1,6})\\)")
        var lastFrame: String? = null
        var lastReason: String? = null
        var unchanged = 0
        for (attempt in 0 until 40) {
            val lines = runCatching { DesktopLogStore().readRecent() }.getOrDefault(emptyList())
            val overlap = (minOf(before.size, lines.size) downTo 1)
                .firstOrNull { before.takeLast(it) == lines.take(it) }
            val fresh = when {
                before.isEmpty() -> lines
                overlap != null -> lines.drop(overlap)
                else -> emptyList()
            }
            val frame = fresh.asReversed().firstNotNullOfOrNull { line ->
                val match = pattern.find(line) ?: return@firstNotNullOfOrNull null
                val function = match.groupValues[1]
                val lineNumber = match.groupValues[2].toIntOrNull()
                if (function in functions && lineNumber != null && lineNumber in 1..100_000) {
                    "$function:$lineNumber"
                } else {
                    null
                }
            }
            val reason = fresh.asReversed().firstNotNullOfOrNull(::helperFailureReason)
            unchanged = if (frame != null && frame == lastFrame && reason == lastReason) unchanged + 1 else 0
            lastFrame = frame
            lastReason = reason
            if (unchanged >= 5) break
            Thread.sleep(50)
        }
        println("OZERO_URNETWORK_FIXTURE_HELPER_LOCATION=${lastFrame ?: "unavailable"}")
        println("OZERO_URNETWORK_FIXTURE_HELPER_REASON=${lastReason ?: "unavailable"}")
        System.out.flush()
    }

    private fun helperFailureReason(line: String): String? {
        val known = mapOf(
            "The policy TUN target lease is unavailable" to "parent_unavailable",
            "The policy TUN target lease is not active for this user" to "parent_inactive",
            "The policy TUN target must be an active egress-only WARP, FPTN, or URnetwork lease" to "parent_identity",
            "Only the selected egress-only target may coexist with a policy TUN" to "foreign_lease",
            "A policy TUN target lease is required when another Ozero session is active" to "parent_required",
            "Startup protection requires a separately scoped native target" to "guard_parent_conflict",
            "The startup guard belongs to another broker session" to "guard_owner",
            "The startup guard lease is unavailable" to "guard_unavailable",
            "A reserved sing-box Bridge return address is already routed" to "bridge_return_in_use",
        )
        if ("Remote helper start" !in line) return null
        return known.entries.firstOrNull { (message, _) -> message in line }?.value
    }

    private fun stage(name: String) {
        println("OZERO_URNETWORK_FIXTURE_APP_STAGE=$name")
        System.out.flush()
    }

    private class FixtureSession(device: PacketTunnelDevice, private val lease: AutoCloseable) :
        UrnetworkDesktopRuntimeSession {
        private val socket = DatagramSocket().apply {
            connect(InetSocketAddress(PEER, PORT))
            soTimeout = 100
        }
        private val running = AtomicBoolean(true)
        private val exit = CompletableFuture<Throwable>()
        private val port = FixturePort(socket, running, exit)
        private val bridge = UrnetworkPacketTunnelBridge(device, port)

        init {
            try {
                bridge.start().thenAccept { failure -> exit.complete(failure) }
            } catch (failure: Throwable) {
                running.set(false)
                socket.close()
                throw failure
            }
        }

        override fun isReady(): Boolean = running.get() && bridge.isHealthy() && !exit.isDone
        override fun exitSignal(): CompletableFuture<Throwable> = exit

        override fun close() {
            running.set(false)
            bridge.close()
            socket.close()
            lease.close()
        }
    }

    private class FixturePort(
        private val socket: DatagramSocket,
        private val running: AtomicBoolean,
        private val exit: CompletableFuture<Throwable>,
    ) : UrnetworkPacketBatchPort {
        override fun send(batch: ByteArray): Int {
            val packets = UrnetworkPacketBatchCodec.decode(batch)
            packets.forEach { packet -> socket.send(DatagramPacket(packet, packet.size)) }
            return packets.size
        }

        override fun subscribe(onBatch: (ByteArray) -> Unit): AutoCloseable {
            val receiver = Thread({
                val buffer = ByteArray(65_535)
                while (running.get()) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        if (!acceptsPeerDatagram(packet)) continue
                        onBatch(UrnetworkPacketBatchCodec.encode(listOf(packet.data.copyOf(packet.length))))
                    } catch (_: SocketTimeoutException) {
                        // Poll for orderly shutdown.
                    } catch (failure: Exception) {
                        if (running.get()) exit.complete(failure)
                        return@Thread
                    }
                }
            }, "ozero-urnetwork-fixture-receiver").apply {
                isDaemon = true
                start()
            }
            return AutoCloseable {
                receiver.join(2_000)
                check(!receiver.isAlive) { "URnetwork fixture receiver did not stop" }
            }
        }
    }
}
