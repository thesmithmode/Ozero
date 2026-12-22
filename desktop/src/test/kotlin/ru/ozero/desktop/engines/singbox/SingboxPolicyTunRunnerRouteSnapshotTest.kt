package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class SingboxPolicyTunRunnerRouteSnapshotTest {
    @Test
    fun `missing route snapshot rejects deferred start and retains leases until cleanup`() {
        val events = mutableListOf<String>()
        val outbound = DesktopPolicyTunBridgeTarget(
            engineId = "FPTN",
            interfaceName = "ozero-fptn",
            upstreamHosts = listOf("203.0.113.4"),
        )
        val target = PolicyTunTargetBridge(
            outboundTarget = outbound,
            targetOwner = AutoCloseable { events += "target.close" },
            exited = { false },
            exit = null,
            startAfterRoutes = { events += "target.start" },
        )
        val process = object : PolicyTunProcess {
            override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
                events += "process.start"
                return PolicyTunProcess.State.Running(1)
            }

            override fun state(): PolicyTunProcess.State = PolicyTunProcess.State.Stopped
            override fun exitSignal() = null
            override fun stop(): PolicyTunProcess.State {
                events += "process.stop"
                return PolicyTunProcess.State.Stopped
            }
        }
        val runner = SingboxPolicyTunRunner(
            process = process,
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.create"
                AutoCloseable { events += "device.close" }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.activate"
                AutoCloseable { events += "routes.close" }
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = object : PolicyTunInterfaceProbe {
                override fun isReady(interfaceName: String): Boolean = false
                override fun isConfigured(interfaceName: String): Boolean = true
            },
        )
        val config = SingboxPolicyTunConfig.build(
            DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
            outbound,
        )

        val result = runner.start(config, listOf(target))

        assertTrue(result is SingboxPolicyTunRunner.State.Failed)
        assertEquals(listOf("device.create", "routes.activate"), events)
        assertTrue(runner.hasPendingCleanup())
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(
            listOf("device.create", "routes.activate", "process.stop", "routes.close", "device.close", "target.close"),
            events,
        )
        assertFalse(runner.hasPendingCleanup())
    }
}
