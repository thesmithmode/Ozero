package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class SingboxPolicyTunRunnerStopFailureTest {
    @Test
    fun `interruption after device acquisition releases it before starting routes or process`() {
        val events = mutableListOf<String>()
        val target = target(events)
        val runner = SingboxPolicyTunRunner(
            process = process(events) {},
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.create"
                Thread.currentThread().interrupt()
                AutoCloseable { events += "device.close" }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.activate"
                AutoCloseable { events += "routes.close" }
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = PolicyTunInterfaceProbe { true },
        )
        val result = try {
            runner.start(config(target), listOf(target))
        } finally {
            Thread.interrupted()
        }
        assertTrue(result is SingboxPolicyTunRunner.State.Failed)
        assertFalse(events.contains("process.start"))
        assertFalse(events.contains("routes.activate"))
        assertEquals(1, events.count { it == "device.close" })
        assertEquals(1, events.count { it == "target.close" })
        assertFalse(runner.hasPendingCleanup())
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
    }

    @Test
    fun `process stop failure retains every lease until process stop succeeds`() {
        val events = mutableListOf<String>()
        val stopAttempts = AtomicInteger()
        val target = target(events)
        val runner = runner(
            events = events,
            process = process(events) {
                if (stopAttempts.incrementAndGet() == 1) error("process still running")
            },
        )

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config(target), listOf(target)))
        val failure = runner.stop() as SingboxPolicyTunRunner.State.Failed

        assertTrue(failure.message.contains("route protection remains active"))
        assertFalse(events.contains("routes.close"))
        assertFalse(events.contains("device.close"))
        assertFalse(events.contains("session.close"))
        assertFalse(events.contains("target.close"))
        assertTrue(runner.hasPendingCleanup())

        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(2, stopAttempts.get())
        assertTrue(events.indexOf("routes.close") > events.lastIndexOf("process.stop"))
        assertTrue(events.indexOf("device.close") > events.indexOf("routes.close"))
        assertEquals(1, events.count { it == "session.close" })
        assertTrue(events.indexOf("target.close") > events.indexOf("device.close"))
        assertEquals(1, events.count { it == "target.close" })
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `device close retry does not repeat route release or lose target ownership`() {
        val events = mutableListOf<String>()
        val deviceCloseAttempts = AtomicInteger()
        val target = target(events)
        val runner = runner(
            events = events,
            process = process(events) {},
            deviceClose = {
                if (deviceCloseAttempts.incrementAndGet() == 1) error("device lease busy")
            },
        )

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config(target), listOf(target)))
        val failure = runner.stop() as SingboxPolicyTunRunner.State.Failed

        assertTrue(failure.message.contains("device lease could not be released"))
        assertEquals(1, events.count { it == "routes.close" })
        assertEquals(0, events.count { it == "session.close" })
        assertEquals(0, events.count { it == "target.close" })
        assertTrue(runner.hasPendingCleanup())

        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(1, events.count { it == "routes.close" })
        assertEquals(2, events.count { it == "device.close" })
        assertEquals(1, events.count { it == "session.close" })
        assertEquals(1, events.count { it == "target.close" })
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `bundled runtime removal failure is retried by a later close`() {
        val events = mutableListOf<String>()
        val ownerAttempts = AtomicInteger()
        val target = target(events)
        val runner = SingboxPolicyTunRunner(
            process = process(events) {},
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.create"
                AutoCloseable { events += "device.close" }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.activate"
                AutoCloseable { events += "routes.close" }
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = PolicyTunInterfaceProbe { true },
            runtimeOwner = AutoCloseable {
                events += "runtime.close"
                if (ownerAttempts.incrementAndGet() == 1) error("runtime busy")
            },
        )

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config(target), listOf(target)))
        runner.close()

        assertTrue(runner.state() is SingboxPolicyTunRunner.State.Failed)
        assertFalse(runner.hasPendingCleanup())
        assertEquals(1, events.count { it == "runtime.close" })

        runner.close()

        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.state())
        assertEquals(2, events.count { it == "runtime.close" })
    }

    private fun runner(
        events: MutableList<String>,
        process: PolicyTunProcess,
        deviceClose: () -> Unit = {},
    ) = SingboxPolicyTunRunner(
        process = process,
        deviceFactory = PolicyTunDeviceLeaseFactory {
            events += "device.create"
            AutoCloseable {
                events += "device.close"
                deviceClose()
            }
        },
        routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
            events += "routes.activate"
            AutoCloseable { events += "routes.close" }
        },
        privateDataDirectory = Path.of("/private"),
        interfaceProbe = PolicyTunInterfaceProbe { true },
    )

    private fun process(events: MutableList<String>, stopAction: () -> Unit) = object : PolicyTunProcess {
        private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

        override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
            events += "process.start"
            return PolicyTunProcess.State.Running(19).also { current = it }
        }

        override fun state(): PolicyTunProcess.State = current
        override fun exitSignal() = null

        override fun stop(): PolicyTunProcess.State {
            events += "process.stop"
            stopAction()
            return PolicyTunProcess.State.Stopped.also { current = it }
        }
    }

    private fun target(events: MutableList<String>) = PolicyTunTargetProxy.start(
        engine = object : DesktopProxyEngine, AutoCloseable {
            override val id: String = "OPERA"
            override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 24000) {
                events += "session.close"
            }

            override fun close() {
                events += "target.close"
            }
        },
        configJson = "{}",
        upstreamHosts = listOf("proxy.example"),
    )

    private fun config(target: PolicyTunTargetProxy) = SingboxPolicyTunConfig.build(
        DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
        target,
    )
}
