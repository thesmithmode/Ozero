package ru.ozero.desktop

import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntimeFakeProcess
import ru.ozero.desktop.engines.singbox.PolicyTunDeviceLeaseFactory
import ru.ozero.desktop.engines.singbox.PolicyTunInterfaceProbe
import ru.ozero.desktop.engines.singbox.PolicyTunRouteLeaseFactory
import ru.ozero.desktop.engines.singbox.ResolvedPolicyTunRouteLease
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunRunner
import ru.ozero.desktop.engines.urnetwork.UrnetworkControlPlaneEndpoint
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressMetadata
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressTarget
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopRuntimeSession
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

internal class DesktopUrnetworkStarterRecoveryTest : MainDesktopActionFixture() {
    private val events = CopyOnWriteArrayList<String>()
    private val instances = List(2) { RecordingEgress(it, events) }
    private var next = 0
    private var failPreparationWithoutMessage = false

    override fun createUrnetworkConnection() = UrnetworkDesktopConnection(
        UrnetworkDesktopHostAdapter(home.resolve("urnetwork"), "desktop-test"),
        prepareTarget = {
            if (failPreparationWithoutMessage) {
                failPreparationWithoutMessage = false
                throw IllegalStateException()
            }
            instances[next++].target
        },
    )

    override fun createPolicyRuntime(store: DesktopRoutingPolicyStore) = DesktopPolicyRuntime(
        policyStore = store,
        cancelPendingStarts = { error("Unexpected pending native start") },
        runnerFactory = {
            SingboxPolicyTunRunner(
                process = DesktopPolicyRuntimeFakeProcess(events),
                deviceFactory = PolicyTunDeviceLeaseFactory {
                    AutoCloseable { events += "device:close" }
                },
                routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                    ResolvedPolicyTunRouteLease(
                        AutoCloseable { events += "routes:close" },
                        listOf("198.51.100.10/32", "2001:db8::10/128"),
                    )
                },
                privateDataDirectory = Files.createDirectories(home.resolve("policy")),
                interfaceProbe = PolicyTunInterfaceProbe { true },
                pollIntervalMillis = 1,
            )
        },
    )

    @Test
    fun `owned egress exit reports failure and a later start owns only the replacement session`() {
        with(desktop) {
            userPreferences = userPreferences.copy(
                manualEngineId = "URNETWORK", splitTunnelMode = DesktopSplitTunnelMode.ALL,
            )
            assertEquals(DesktopEngineStartOutcome.Started, startUrnetworkAttempt())
            val firstPolicy = checkNotNull(policyRuntime.currentPolicySession)
            assertTrue(instances[0].target.isReady)

            val failure = IllegalStateException("URnetwork packet path ended")
            instances[0].exit.complete(failure)
            SwingUtilities.invokeAndWait {}
            assertEquals(failure.message, profileError)
            assertEquals(DesktopVpnController.State.FAILED, policyRuntime.snapshot().state)
            assertFalse(instances[0].target.isReady)
            assertTrue(policyRuntime.disconnect().get(5, TimeUnit.SECONDS))
            assertNull(policyRuntime.currentPolicySession)
            assertEquals(UrnetworkDesktopConnection.State.STOPPED, urNetworkConnection.snapshot().state)
            assertEquals(1, events.count { it == "lease:close:0" })
            assertTrue(events.indexOf("routes:close") in 0 until events.indexOf("lease:close:0"))

            assertEquals(DesktopEngineStartOutcome.Started, startUrnetworkAttempt())
            assertNotSame(firstPolicy, policyRuntime.currentPolicySession)
            assertNotNull(policyRuntime.currentPolicySession)
            assertTrue(instances[1].target.isReady)
            assertFalse(instances[0].target.isReady)
            assertEquals(1, events.count { it == "lease:close:0" })
            assertTrue(policyRuntime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(1, events.count { it == "lease:close:1" })
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    @Test
    fun `preparation failure without diagnostic has a safe explanation and leaves a clean retry`() {
        with(desktop) {
            userPreferences = userPreferences.copy(
                manualEngineId = "URNETWORK", splitTunnelMode = DesktopSplitTunnelMode.ALL,
            )
            failPreparationWithoutMessage = true
            assertEquals(
                DesktopEngineStartOutcome.Failed(true, "Не удалось безопасно очистить URnetwork-сеанс."),
                startUrnetworkAttempt(),
            )
            assertTrue(urNetworkConnection.startupCleanupComplete())
            assertNull(policyRuntime.currentPolicySession)
            assertTrue(events.isEmpty())

            assertEquals(DesktopEngineStartOutcome.Started, startUrnetworkAttempt())
            assertTrue(instances[0].target.isReady)
            assertTrue(policyRuntime.disconnect().get(5, TimeUnit.SECONDS))
            assertEquals(1, events.count { it == "lease:close:0" })
            assertNull(policyRuntime.currentPolicySession)
        }
    }

    private fun DesktopAppState.startUrnetworkAttempt(): DesktopEngineStartOutcome =
        startIdleDesktopEngineAttempt(
            "URNETWORK", consentHandover = false, warpProfileForAttempt = null, cancellation = null,
        ).get(5, TimeUnit.SECONDS)

    private class RecordingEgress(index: Int, events: MutableList<String>) : UrnetworkDesktopRuntimeSession {
        val exit = CompletableFuture<Throwable>()
        private val tunnel = object : PacketTunnelDevice {
            override val name = "ozero-urnet"

            override fun readPacket(): ByteArray? = null

            override fun writePacket(packet: ByteArray) = Unit

            override fun close() = Unit
        }
        private val lease = AutoCloseable { events += "lease:close:$index" }
        val target = UrnetworkDesktopEgressTarget(
            metadata = UrnetworkDesktopEgressMetadata(
                interfaceName = tunnel.name,
                addresses = listOf("10.88.0.2/32", "fd88::2/128"),
                mtu = 1500,
                controlPlaneEndpoints = listOf(
                    UrnetworkControlPlaneEndpoint("api.bringyour.com", "198.51.100.10"),
                    UrnetworkControlPlaneEndpoint("connect.bringyour.com", "2001:db8::10"),
                ),
            ),
            tunnel = tunnel,
            tunLease = lease,
            sessionFactory = { _, _ -> this },
        )

        override fun isReady(): Boolean = !exit.isDone

        override fun exitSignal(): CompletableFuture<Throwable> = exit

        override fun close() {
            tunnel.close()
            lease.close()
        }
    }
}
