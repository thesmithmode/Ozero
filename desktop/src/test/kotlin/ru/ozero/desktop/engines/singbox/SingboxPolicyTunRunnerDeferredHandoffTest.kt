package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class SingboxPolicyTunRunnerDeferredHandoffTest {
    @Test
    fun `partial deferred handoff retains protection and closes targets in reverse order`() {
        val events = mutableListOf<String>()
        val snapshot = listOf("198.51.100.7/32", "2001:db8::7/128")
        val handoffFailure = IllegalStateException("second target failed")
        fun target(id: String, address: String) = PolicyTunTargetBridge(
            outboundTarget = DesktopPolicyTunBridgeTarget(id, "ozero$id", listOf(address)),
            targetOwner = AutoCloseable { events += "$id.close" },
            exited = { false },
            exit = null,
            startAfterRoutes = { routes ->
                assertEquals(snapshot, routes)
                events += "$id.start"
            },
        )
        val first = target("first", "203.0.113.1")
        val second = object : PolicyTunTarget by first {
            override val engineId = "second"
            override val upstreamHosts = listOf("203.0.113.2")
            override val isBridge = false
            override val interfaceName: String? = null
            override val host = "127.0.0.1"
            override val port = 24001
            override fun outboundJson() = JSONObject().put("type", "socks").put("tag", "engine")
                .put("server", host).put("server_port", port)

            override fun startAfterProtectedRoutes(bypassRoutes: Collection<String>) {
                assertEquals(snapshot, bypassRoutes)
                events += "second.start"
                throw handoffFailure
            }

            override fun close() {
                events += "second.close"
            }
        }
        val runner = SingboxPolicyTunRunner(
            process = RecordingProcess(events),
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.create"
                AutoCloseable { events += "device.close" }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.activate"
                ResolvedPolicyTunRouteLease(AutoCloseable { events += "routes.close" }, snapshot)
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = object : PolicyTunInterfaceProbe {
                override fun isReady(interfaceName: String) = true
                override fun isConfigured(interfaceName: String) = true
            },
        )
        val config = SingboxPolicyTunConfig.build(
            DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
            first,
            listOf(first, second),
        )
        val failure = runner.start(config, listOf(first, second)) as SingboxPolicyTunRunner.State.Failed
        assertSame(handoffFailure, failure.failure)
        assertEquals(listOf("device.create", "routes.activate", "first.start", "second.start"), events)
        assertTrue(runner.hasPendingCleanup())
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(
            listOf(
                "device.create", "routes.activate", "first.start", "second.start", "process.stop",
                "routes.close", "device.close", "second.close", "first.close",
            ),
            events,
        )
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `deferred target handoff failure retains protection until explicit cleanup`() {
        val events = mutableListOf<String>()
        val bypassRoutes = mutableListOf<String>()
        val handoffFailure = IllegalStateException("synthetic deferred target start failure")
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
            startAfterRoutes = { routes ->
                events += "target.start"
                bypassRoutes += routes
                throw handoffFailure
            },
        )
        val process = RecordingProcess(events)
        val runner = SingboxPolicyTunRunner(
            process = process,
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.create"
                AutoCloseable { events += "device.close" }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.activate"
                ResolvedPolicyTunRouteLease(
                    AutoCloseable { events += "routes.close" },
                    listOf("198.51.100.7/32"),
                )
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

        val failure = runner.start(config, listOf(target)) as SingboxPolicyTunRunner.State.Failed

        assertSame(handoffFailure, failure.failure)
        // The target must use the route lease's snapshot, even if another lookup differs.
        assertEquals(listOf("198.51.100.7/32"), bypassRoutes)
        assertEquals(listOf("device.create", "routes.activate", "target.start"), events)
        assertEquals(0, process.startCalls)
        assertTrue(runner.hasPendingCleanup())
        assertFalse(events.contains("routes.close"))
        assertFalse(events.contains("device.close"))
        assertFalse(events.contains("target.close"))

        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())

        assertEquals(
            listOf(
                "device.create",
                "routes.activate",
                "target.start",
                "process.stop",
                "routes.close",
                "device.close",
                "target.close",
            ),
            events,
        )
        assertFalse(runner.hasPendingCleanup())
    }

    private class RecordingProcess(private val events: MutableList<String>) : PolicyTunProcess {
        private var currentState: PolicyTunProcess.State = PolicyTunProcess.State.Stopped
        var startCalls = 0
            private set

        override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
            startCalls++
            events += "process.start"
            return PolicyTunProcess.State.Running(1).also { currentState = it }
        }

        override fun state(): PolicyTunProcess.State = currentState

        override fun exitSignal() = null

        override fun stop(): PolicyTunProcess.State {
            events += "process.stop"
            return PolicyTunProcess.State.Stopped.also { currentState = it }
        }
    }
}
