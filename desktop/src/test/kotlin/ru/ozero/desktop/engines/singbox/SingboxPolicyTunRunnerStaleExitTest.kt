package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

internal class SingboxPolicyTunRunnerStaleExitTest : SingboxPolicyTunRunnerTestFixture() {
    private fun process(events: MutableList<String>, processExits: MutableList<CompletableFuture<Int>>) =
        object : PolicyTunProcess {
            private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped
            override val supportsRetainedRestart = true

            override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
                processExits += CompletableFuture<Int>()
                events += "process.start"
                current = PolicyTunProcess.State.Running(12)
                return current
            }

            override fun state() = current
            override fun exitSignal() = processExits.last().minimalCompletionStage()
            override fun stop(): PolicyTunProcess.State {
                events += "process.stop"
                current = PolicyTunProcess.State.Stopped
                return current
            }
        }

    private class HevHandle(private val events: MutableList<String>) : HevProcessHandle {
        override val onExit = CompletableFuture<Int>()
        override val ownsRoutePlan = true
        override fun isAlive() = !onExit.isDone
        override fun awaitExit(timeoutMillis: Long) = onExit.isDone
        override fun exitCodeOrNull(): Int? = onExit.getNow(null)
        override fun close() {
            events += "hev.stop"
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `only current HEV exit or broker loss fails a live classifier session`(brokerLost: Boolean) {
        val events = mutableListOf<String>()
        val process = process(events, mutableListOf())
        val exits = mutableListOf<CompletableFuture<Int>>()
        val bridge = WindowsPolicyHevBridge(
            provider = HevPrivilegedProvider { HevHandle(events).also { exits += it.onExit } },
            port = 24001,
            captureLeaseVerifier = { name -> { name } },
        )
        val runner = SingboxPolicyTunRunner(
            process = process,
            deviceFactory = PolicyTunDeviceLeaseFactory { AutoCloseable { events += "device.stop" } },
            routeFactory = PolicyTunRouteLeaseFactory { config, consent ->
                val plan = SingboxPolicyTunRunner.policyRoutePlan(config, listOf("203.0.113.4/32"), false, consent)
                bridge.activate(config, plan, process.exitSignal())
            },
            privateDataDirectory = Path.of("/private"),
            windowsPolicyHev = object : WindowsPolicyTunBridge by bridge {
                override fun isReady(processPid: Long) = true
            },
        )
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        fun start() = runner.start(policy, listOf(target(events)))
        assertEquals(SingboxPolicyTunRunner.State.Active, start())
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(SingboxPolicyTunRunner.State.Active, start())
        events.clear()
        exits.first().complete(0)
        assertEquals(SingboxPolicyTunRunner.State.Active, runner.state())

        if (brokerLost) {
            exits.last().completeExceptionally(IllegalStateException("broker disconnected"))
        } else {
            exits.last().complete(23)
        }
        val failure = runner.state() as SingboxPolicyTunRunner.State.Failed
        assertTrue(failure.message.contains(if (brokerLost) "broker" else "HEV exited"))
        assertTrue(process.state() is PolicyTunProcess.State.Running)
        assertFalse(runner.canRecoverClassifier)
        assertTrue(runner.hasPendingCleanup())
        assertTrue(events.isEmpty())
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(listOf("process.stop", "hev.stop", "device.stop", "target.stop", "engine.close"), events)
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `late exits from stopped session do not fail or release replacement session`() {
        val events = mutableListOf<String>()
        val processExits = mutableListOf<CompletableFuture<Int>>()
        val process = process(events, processExits)
        val oldTargetExit = CompletableFuture<Int>()
        val newTargetExit = CompletableFuture<Int>()
        fun target(name: String, port: Int, exit: CompletableFuture<Int>) = PolicyTunTargetProxy.start(
            engine = object : DesktopProxyEngine, AutoCloseable {
                override val id = "OPERA"
                override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", port, onExit = exit) {
                    events += "$name.session.close"
                }
                override fun close() {
                    events += "$name.engine.close"
                }
            },
            configJson = "{}",
            upstreamHosts = listOf("proxy.example"),
        )
        val runner = runner(process, events)
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        val first = target("first", 24000, oldTargetExit)
        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(policy, listOf(first)))
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())

        val second = target("second", 24001, newTargetExit)
        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(policy, listOf(second)))
        val activeEvents = events.toList()
        processExits.first().complete(1)
        oldTargetExit.complete(1)
        assertEquals(SingboxPolicyTunRunner.State.Active, runner.state())
        assertEquals(activeEvents, events)
        assertTrue(runner.hasPendingCleanup())

        processExits.last().complete(2)
        assertTrue(runner.state() is SingboxPolicyTunRunner.State.Failed)
        assertEquals(activeEvents, events, "active protected resources must remain held after classifier exit")
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(1, events.count { it == "second.session.close" })
        assertEquals(1, events.count { it == "second.engine.close" })
        assertFalse(runner.hasPendingCleanup())
    }
}
