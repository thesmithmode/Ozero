package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.urnetwork.UrnetworkControlPlaneEndpoint
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressMetadata
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressTarget
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopRuntimeSession
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class UrnetworkEgressPolicyLifecycleTest {
    @Test
    fun `auth failure releases the policy TUN before the URnetwork lease and retries only unfinished cleanup`() {
        for (failedStep in listOf(null, "routes", "device", "urnet")) {
            val directory = Files.createTempDirectory("ozero-urnetwork-auth-test-")
            val events = mutableListOf<String>()
            val authFailure = IllegalStateException("URnetwork authentication request failed")
            val tunnel = RecordingTunnel(events)
            var deviceReleased = false
            var retry = failedStep
            fun release(step: String) {
                events += "release:$step"
                if (retry == step) {
                    retry = null
                    error("simulated cleanup failure")
                }
            }
            val egress = UrnetworkDesktopEgressTarget(
                metadata = metadata(),
                tunnel = tunnel,
                tunLease = AutoCloseable {
                    check(deviceReleased) { "The policy TUN must be stopped before its egress target" }
                    release("urnet")
                },
                sessionFactory = { _, _ ->
                    events += "auth"
                    throw authFailure
                },
            )
            val target = PolicyTunTargetBridge.fromUrnetwork("urnetwork", egress, egress)
            val runtime = DesktopPolicyRuntime(
                policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
                runnerFactory = {
                    SingboxPolicyTunRunner(
                        process = RecordingPolicyProcess(events),
                        deviceFactory = PolicyTunDeviceLeaseFactory {
                            AutoCloseable {
                                release("device")
                                deviceReleased = true
                            }
                        },
                        routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                            ResolvedPolicyTunRouteLease(AutoCloseable { release("routes") }, metadata().bypassRoutes)
                        },
                        privateDataDirectory = directory,
                        interfaceProbe = PolicyTunInterfaceProbe { true },
                    )
                },
            )
            try {
                val result = runtime.startTargets(
                    targets = listOf(target), bypassLan = false, activeEngineId = "urnetwork",
                ).get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
                assertSame(authFailure, result.failure?.cause)
                assertSame(authFailure, egress.exitSignal().getNow(null))
                assertTrue(authFailure.suppressed.isEmpty())
                assertEquals(failedStep == null, result.cleanupComplete)
                assertFalse(events.contains("policy:process-start"))
                assertTrue(events.indexOf("policy:process-stop") in 1 until events.indexOf("release:routes"))
                if (!deviceReleased) assertEquals(0, tunnel.closeCalls)
                if (failedStep != null) {
                    assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
                    assertTrue(runtime.snapshot().reservedEngineIds.contains("urnetwork"))
                }
                assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
                assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
                assertEquals(UrnetworkDesktopEgressTarget.State.STOPPED, egress.currentState)
                val order = listOf("auth", "release:routes", "release:device", "urnet:tunnel-close", "release:urnet")
                val expected = order.flatMap { if (it == "release:$failedStep") listOf(it, it) else listOf(it) }
                assertEquals(expected, events.filterNot { it == "policy:process-stop" })
                val settled = events.toList()
                assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
                egress.close()
                assertEquals(settled, events)
            } finally {
                runtime.close()
                directory.toFile().deleteRecursively()
            }
        }
    }

    @Test
    fun `unexpected URnetwork egress exit fails policy and cleanup releases all owned layers`() {
        val directory = Files.createTempDirectory("ozero-urnetwork-policy-exit-test-")
        val events = mutableListOf<String>()
        val tunnel = RecordingTunnel(events)
        var tunLeaseClosed = 0
        var ownerClosed = 0
        val session = RecordingRuntimeSession(
            tunnel,
            AutoCloseable {
                tunLeaseClosed++
                events += "urnet:tun-close"
            },
            events,
        )
        val egress = UrnetworkDesktopEgressTarget(
            metadata = metadata(),
            tunnel = tunnel,
            tunLease = AutoCloseable {
                tunLeaseClosed++
                events += "urnet:tun-close"
            },
            sessionFactory = { _, _ ->
                events += "urnet:session-start"
                session
            },
        )
        val target = PolicyTunTargetBridge.fromUrnetwork(
            engineId = "urnetwork",
            target = egress,
            owner = AutoCloseable {
                ownerClosed++
                events += "urnet:owner-close"
                egress.close()
            },
        )
        val runtime = recordingRuntime(directory, events)
        val exitFailure = IllegalStateException("URnetwork packet path ended")

        try {
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                runtime.startTargets(
                    targets = listOf(target),
                    bypassLan = false,
                    activeEngineId = "urnetwork",
                ).get(5, TimeUnit.SECONDS),
            )
            assertEquals(UrnetworkDesktopEgressTarget.State.READY, egress.currentState)
            assertTrue(egress.isReady)
            assertTrue(events.indexOf("policy:routes-activate") < events.indexOf("urnet:session-start"))

            session.exit.complete(exitFailure)

            assertEquals(exitFailure.message, egress.exitSignal().get(1, TimeUnit.SECONDS).message)
            assertEquals(UrnetworkDesktopEgressTarget.State.FAILED, egress.currentState)
            assertFalse(egress.isReady)
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertFalse(runtime.snapshot().operationPending)

            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))

            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertEquals(1, ownerClosed)
            assertEquals(1, session.closeCalls)
            assertEquals(1, tunnel.closeCalls)
            assertEquals(1, tunLeaseClosed)
            assertTrue(events.indexOf("policy:process-stop") < events.indexOf("policy:routes-close"))
            assertTrue(events.indexOf("policy:routes-close") < events.indexOf("policy:device-close"))
            assertTrue(events.indexOf("policy:device-close") < events.indexOf("urnet:owner-close"))
            assertTrue(events.indexOf("urnet:owner-close") < events.indexOf("urnet:session-close"))
            assertTrue(events.indexOf("urnet:session-close") < events.indexOf("urnet:tunnel-close"))
            assertTrue(events.indexOf("urnet:tunnel-close") < events.indexOf("urnet:tun-close"))
            assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(1, ownerClosed)
        } finally {
            runtime.close()
            directory.toFile().deleteRecursively()
        }
    }

    private fun recordingRuntime(directory: Path, events: MutableList<String>): DesktopPolicyRuntime =
        DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("routing.json")),
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process = RecordingPolicyProcess(events),
                    deviceFactory = PolicyTunDeviceLeaseFactory {
                        events += "policy:device-create"
                        AutoCloseable { events += "policy:device-close" }
                    },
                    routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                        events += "policy:routes-activate"
                        ResolvedPolicyTunRouteLease(
                            AutoCloseable { events += "policy:routes-close" },
                            listOf("198.51.100.10/32", "2001:db8::10/128"),
                        )
                    },
                    privateDataDirectory = directory,
                    interfaceProbe = PolicyTunInterfaceProbe { true },
                    pollIntervalMillis = 1,
                )
            },
        )

    private fun metadata() = UrnetworkDesktopEgressMetadata(
        interfaceName = "ozero-urnet",
        addresses = listOf("10.88.0.2/32", "fd88::2/128"),
        mtu = 1500,
        controlPlaneEndpoints = listOf(
            UrnetworkControlPlaneEndpoint("api.bringyour.com", "198.51.100.10"),
            UrnetworkControlPlaneEndpoint("connect.bringyour.com", "2001:db8::10"),
        ),
    )

    private class RecordingTunnel(private val events: MutableList<String>) : PacketTunnelDevice {
        override val name: String = "ozero-urnet"
        var closeCalls = 0
            private set

        override fun readPacket(): ByteArray? = null
        override fun writePacket(packet: ByteArray) = Unit

        override fun close() {
            closeCalls++
            events += "urnet:tunnel-close"
        }
    }

    private class RecordingRuntimeSession(
        private val tunnel: PacketTunnelDevice,
        private val tunLease: AutoCloseable?,
        private val events: MutableList<String>,
    ) : UrnetworkDesktopRuntimeSession {
        val exit = CompletableFuture<Throwable>()
        var closeCalls = 0
            private set

        override fun isReady(): Boolean = !exit.isDone

        override fun exitSignal(): CompletableFuture<Throwable> = exit

        override fun close() {
            closeCalls++
            events += "urnet:session-close"
            tunnel.close()
            tunLease?.close()
        }
    }

    private class RecordingPolicyProcess(private val events: MutableList<String>) : PolicyTunProcess {
        @Volatile private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

        override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
            events += "policy:process-start"
            return PolicyTunProcess.State.Running(77).also { current = it }
        }

        override fun state(): PolicyTunProcess.State = current
        override fun exitSignal(): CompletionStage<Int>? = null

        override fun stop(): PolicyTunProcess.State {
            events += "policy:process-stop"
            return PolicyTunProcess.State.Stopped.also { current = it }
        }
    }
}
