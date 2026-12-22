package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

class SingboxPolicyTunRunnerAdmissionTest {
    @Test
    fun `invalid config retains target when failure cleanup throws and stop retries only target cleanup`() {
        val events = mutableListOf<String>()
        val sessionCloseAttempts = AtomicInteger()
        val target = target(events, sessionClose = {
            if (sessionCloseAttempts.incrementAndGet() == 1) error("session close failed")
        })
        val runner = runner(events)

        val failure = runner.start("{}", listOf(target)) as SingboxPolicyTunRunner.State.Failed

        assertTrue(failure.message.isNotBlank())
        assertEquals(1, failure.failure?.suppressed?.size)
        assertEquals(1, sessionCloseAttempts.get())
        assertTrue(runner.hasPendingCleanup())
        assertFalse(events.contains("device.create"))
        assertFalse(events.contains("process.start"))

        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(2, sessionCloseAttempts.get())
        assertEquals(2, events.count { it == "engine.close" })
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `stale helper interface fails before route or process activation and releases device target`() {
        val events = mutableListOf<String>()
        val outbound = DesktopPolicyTunBridgeTarget("FPTN", "ozero-fptn", listOf("203.0.113.4"))
        val target = bridge(events)
        val runner = runner(events, configured = false)

        val failure = runner.start(SingboxPolicyTunConfig.build(policy(), outbound), listOf(target))
            as SingboxPolicyTunRunner.State.Failed

        assertTrue(failure.message.contains("helper-owned policy TUN interface"))
        assertEquals(
            listOf("device.create", "process.stop", "device.close", "target.close"),
            events,
        )
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `target exiting while interface becomes ready prevents protected route activation`() {
        val events = mutableListOf<String>()
        val targetExit = CompletableFuture<Int>()
        val target = target(events, onExit = targetExit)
        val runner = SingboxPolicyTunRunner(
            process = process(events),
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.create"
                AutoCloseable { events += "device.close" }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.activate"
                AutoCloseable { events += "routes.close" }
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = PolicyTunInterfaceProbe {
                targetExit.complete(1)
                true
            },
            startupTimeoutMillis = 100,
            pollIntervalMillis = 1,
        )

        val failure = runner.start(validConfig(target), listOf(target)) as SingboxPolicyTunRunner.State.Failed

        assertTrue(failure.message.contains("exited before protected routes"))
        assertEquals(
            listOf(
                "device.create",
                "process.start",
                "process.stop",
                "device.close",
                "session.close",
                "engine.close",
            ),
            events,
        )
        assertFalse(events.contains("routes.activate"))
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `route activation failure retains helper cleanup lease before process startup`() {
        val events = mutableListOf<String>()
        val pendingCleanup = AutoCloseable { events += "routes.pending-close" }
        val outbound = DesktopPolicyTunBridgeTarget("FPTN", "ozero-fptn", listOf("203.0.113.4"))
        val target = bridge(events)
        val runner = SingboxPolicyTunRunner(
            process = process(events),
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.create"
                AutoCloseable { events += "device.close" }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.activate"
                throw RouteConfigurationException("partial helper route setup", pendingCleanup = pendingCleanup)
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = object : PolicyTunInterfaceProbe {
                override fun isConfigured(interfaceName: String) = true
                override fun isReady(interfaceName: String) = true
            },
        )

        val failed = runner.start(SingboxPolicyTunConfig.build(policy(), outbound), listOf(target))
            as SingboxPolicyTunRunner.State.Failed

        assertTrue(failed.message.contains("protected route or device lease remains"))
        assertTrue(runner.hasPendingCleanup())
        assertFalse(events.contains("process.start"))
        assertFalse(events.contains("process.stop"))
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(
            listOf(
                "device.create", "routes.activate", "process.stop", "routes.pending-close", "device.close",
                "target.close",
            ),
            events,
        )
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `thrown process start retains device and target when compensating stop fails`() {
        val events = mutableListOf<String>()
        val startFailure = IllegalStateException("process launch failed")
        val stopAttempts = AtomicInteger()
        val process = object : PolicyTunProcess {
            override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
                events += "process.start"
                throw startFailure
            }

            override fun state() = PolicyTunProcess.State.Stopped
            override fun exitSignal() = null
            override fun stop(): PolicyTunProcess.State {
                events += "process.stop"
                if (stopAttempts.incrementAndGet() == 1) error("process cleanup failed")
                return PolicyTunProcess.State.Stopped
            }
        }
        val runner = runner(events, vpnProcess = process)
        val target = target(events)

        val failed = runner.start(validConfig(target), listOf(target)) as SingboxPolicyTunRunner.State.Failed

        assertTrue(failed.failure === startFailure)
        assertEquals(1, failed.failure?.suppressed?.size)
        assertTrue(runner.hasPendingCleanup())
        assertFalse(events.contains("device.close"))
        assertFalse(events.contains("engine.close"))
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(2, stopAttempts.get())
        assertTrue(events.indexOf("device.close") > events.lastIndexOf("process.stop"))
        assertTrue(events.indexOf("engine.close") > events.indexOf("device.close"))
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `delayed process and target exits cannot fail a replacement session`() {
        val events = mutableListOf<String>()
        val previousProcess = CompletableFuture<Int>()
        var processExit = previousProcess
        val process = object : PolicyTunProcess by process(events) {
            override fun exitSignal() = processExit
        }
        val previousTarget = CompletableFuture<Int>()
        val currentTarget = CompletableFuture<Int>()
        runner(events, vpnProcess = process).use { runner ->
            val first = target(events, previousTarget)
            assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(validConfig(first), first))
            assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
            processExit = CompletableFuture()
            val second = target(events, currentTarget)
            assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(validConfig(second), second))
            previousProcess.complete(1)
            previousTarget.completeExceptionally(IllegalStateException("old session"))
            assertEquals(SingboxPolicyTunRunner.State.Active, runner.state())
            currentTarget.complete(1)
            assertTrue(runner.state() is SingboxPolicyTunRunner.State.Failed)
            assertEquals(1, events.count { it == "routes.close" })
        }
        assertEquals(2, events.count { it == "routes.close" })
    }

    @Test
    fun `a target close callback cannot start another session while route teardown is in progress`() {
        val events = mutableListOf<String>()
        val runner = runner(events)
        val replacement = target(events)
        var duringStop: SingboxPolicyTunRunner.State? = null
        val first = target(events) {
            duringStop = runner.start(validConfig(replacement), replacement)
        }
        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(validConfig(first), first))
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(SingboxPolicyTunRunner.State.Stopping, duringStop)
        assertFalse(runner.hasPendingCleanup())
        assertEquals(1, events.count { it == "process.start" })
        replacement.close()
    }

    @Test
    fun `bridge reports owner probe failure as exited and still closes its owner`() {
        val events = mutableListOf<String>()
        val target = PolicyTunTargetBridge(
            outboundTarget = DesktopPolicyTunBridgeTarget("FPTN", "ozero-fptn", listOf("203.0.113.4")),
            targetOwner = AutoCloseable { events += "target.close" },
            exited = { error("probe unavailable") },
            exit = null,
        )
        assertTrue(target.isExited())
        assertFalse(target.startsAfterProtectedRoutes)
        target.startAfterProtectedRoutes(emptyList())
        target.close()
        assertEquals(listOf("target.close"), events)
    }

    private fun runner(
        events: MutableList<String>,
        configured: Boolean = true,
        vpnProcess: PolicyTunProcess = process(events),
    ) = SingboxPolicyTunRunner(
        process = vpnProcess,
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
            override fun isConfigured(interfaceName: String): Boolean = configured
            override fun isReady(interfaceName: String): Boolean = true
        },
        startupTimeoutMillis = 100,
        pollIntervalMillis = 1,
    )

    private fun process(events: MutableList<String>) = object : PolicyTunProcess {
        private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

        override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
            events += "process.start"
            return PolicyTunProcess.State.Running(7).also { current = it }
        }

        override fun state(): PolicyTunProcess.State = current
        override fun exitSignal() = null

        override fun stop(): PolicyTunProcess.State {
            events += "process.stop"
            return PolicyTunProcess.State.Stopped.also { current = it }
        }
    }

    private fun target(
        events: MutableList<String>,
        onExit: CompletableFuture<Int>? = null,
        sessionClose: () -> Unit = {},
    ) = PolicyTunTargetProxy.start(
        engine = object : DesktopProxyEngine, AutoCloseable {
            override val id: String = "OPERA"
            override fun start(configJson: String) = ProxyEngineSession(
                "127.0.0.1",
                24000,
                onExit = onExit,
                closeAction = {
                    events += "session.close"
                    sessionClose()
                },
            )

            override fun close() {
                events += "engine.close"
            }
        },
        configJson = "{}",
        upstreamHosts = listOf("proxy.example"),
    )

    private fun bridge(events: MutableList<String>) = PolicyTunTargetBridge(
        outboundTarget = DesktopPolicyTunBridgeTarget("FPTN", "ozero-fptn", listOf("203.0.113.4")),
        targetOwner = AutoCloseable { events += "target.close" },
        exited = { false },
        exit = null,
    )

    private fun policy() = ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy(
        ru.ozero.desktop.vpn.routing.DesktopRoutingAction.ENGINE,
        emptyList(),
    )

    private fun validConfig(target: PolicyTunTargetProxy) = SingboxPolicyTunConfig.build(
        policy(),
        target,
    )
}
