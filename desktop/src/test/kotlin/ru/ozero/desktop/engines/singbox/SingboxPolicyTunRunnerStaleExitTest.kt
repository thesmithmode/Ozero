package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

internal class SingboxPolicyTunRunnerStaleExitTest : SingboxPolicyTunRunnerTestFixture() {
    @Test
    fun `late exits from stopped session do not fail or release replacement session`() {
        val events = mutableListOf<String>()
        val processExits = mutableListOf<CompletableFuture<Int>>()
        val process = object : PolicyTunProcess {
            private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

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
