package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

/** Focused lifecycle/admission cases that complement the startup and cleanup failure suites. */
class SingboxPolicyTunRunnerLifecycleMatrixTest {
    @Test
    fun `active runner rejects a second start without taking ownership of its target`() {
        val events = mutableListOf<String>()
        val first = target(events, "first")
        val rejected = target(events, "rejected")
        val runner = runner(events)

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config(first), listOf(first)))
        val eventsAfterFirstStart = events.toList()

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config(rejected), listOf(rejected)))
        assertEquals(eventsAfterFirstStart, events)

        // Admission failed before the runner took ownership, so the caller still closes this target.
        rejected.close()
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(1, events.count { it == "first.session.close" })
        assertEquals(1, events.count { it == "rejected.session.close" })
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `closed runner rejects starts before taking target ownership`() {
        val events = mutableListOf<String>()
        val runner = runner(events)
        runner.close()
        val target = target(events, "after-close")

        val failure = assertThrows(IllegalStateException::class.java) {
            runner.start(config(target), listOf(target))
        }

        assertTrue(failure.message.orEmpty().contains("runner is closed"))
        assertEquals(listOf("process.stop"), events)
        target.close()
        assertEquals(1, events.count { it == "after-close.session.close" })
    }

    @Test
    fun `empty policy target list is rejected before config generation`() {
        val events = mutableListOf<String>()
        val runner = runner(events)

        val failure = assertThrows(IllegalArgumentException::class.java) {
            runner.start(DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), emptyList())
        }

        assertTrue(failure.message.orEmpty().contains("At least one live desktop engine target"))
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.state())
        assertTrue(events.isEmpty())
    }

    @Test
    fun `invalid config closes the admitted target without launching process`() {
        val events = mutableListOf<String>()
        val runner = runner(events)
        val target = target(events, "invalid")

        val failed = runner.start("not-json", listOf(target)) as SingboxPolicyTunRunner.State.Failed

        assertTrue(failed.message.isNotBlank())
        assertEquals(listOf("invalid.session.close", "invalid.engine.close"), events)
        assertFalse(runner.hasPendingCleanup())
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
    }

    @Test
    fun `launcher failure stops before route activation and releases device and target`() {
        val events = mutableListOf<String>()
        val process = object : PolicyTunProcess {
            override fun start(configJson: String, privateDataDirectory: Path) =
                PolicyTunProcess.State.Failed("fake launch failure")
            override fun state() = PolicyTunProcess.State.Stopped
            override fun exitSignal() = null
            override fun stop(): PolicyTunProcess.State.Stopped {
                events += "process.stop"
                return PolicyTunProcess.State.Stopped
            }
        }
        val runner = runner(events, process)
        val target = target(events, "launch-failed")

        val failed = runner.start(config(target), listOf(target)) as SingboxPolicyTunRunner.State.Failed

        assertTrue(failed.message.contains("fake launch failure"))
        assertEquals(
            listOf(
                "device.create",
                "process.stop",
                "device.close",
                "launch-failed.session.close",
                "launch-failed.engine.close",
            ),
            events,
        )
        assertFalse(events.contains("routes.activate"))
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `startup waits for the configured interface before activating routes`() {
        val events = mutableListOf<String>()
        val target = target(events, "ready")
        val config = config(target)
        val interfaceName = SingboxPolicyTunConfig.parse(config, target).interfaceName
        val probes = mutableListOf<String>()
        val runner = SingboxPolicyTunRunner(
            process = recordingProcess(events),
            deviceFactory = PolicyTunDeviceLeaseFactory { AutoCloseable {} },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.activate"
                AutoCloseable {}
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = PolicyTunInterfaceProbe { name ->
                assertFalse(events.contains("routes.activate"))
                probes += name
                probes.size >= 2
            },
            startupTimeoutMillis = 1_000,
            pollIntervalMillis = 1,
        )

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config, listOf(target)))
        assertEquals(listOf(interfaceName, interfaceName), probes)
        assertEquals(1, events.count { it == "routes.activate" })
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
    }

    @Test
    fun `interrupted readiness wait fails startup and restores interrupt status`() {
        val events = mutableListOf<String>()
        val probing = CountDownLatch(1)
        val runner = SingboxPolicyTunRunner(
            process = recordingProcess(events),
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
                override fun isConfigured(interfaceName: String) = true
                override fun isReady(interfaceName: String): Boolean {
                    probing.countDown()
                    return false
                }
            },
            startupTimeoutMillis = 30_000,
            pollIntervalMillis = 10_000,
        )
        val target = target(events, "cancelled")
        var result: SingboxPolicyTunRunner.State? = null
        var interruptedAfterStart = false
        val starter = Thread {
            result = runner.start(config(target), listOf(target))
            interruptedAfterStart = Thread.currentThread().isInterrupted
        }

        starter.start()
        assertTrue(probing.await(2, TimeUnit.SECONDS))
        starter.interrupt()
        starter.join(2_000)

        assertFalse(starter.isAlive)
        assertTrue(
            (result as? SingboxPolicyTunRunner.State.Failed)?.message.orEmpty().contains(
                "interface did not become ready",
            ),
        )
        assertTrue(interruptedAfterStart)
        assertFalse(runner.hasPendingCleanup())
        assertTrue(events.indexOf("process.stop") < events.indexOf("device.close"))
    }

    @Test
    fun `device cleanup failure keeps target for retry after routes are released`() {
        val events = mutableListOf<String>()
        val closeAttempts = AtomicInteger()
        val runner = SingboxPolicyTunRunner(
            process = recordingProcess(events),
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.create"
                AutoCloseable {
                    events += "device.close"
                    if (closeAttempts.incrementAndGet() == 1) error("transient device cleanup failure")
                }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.activate"
                AutoCloseable { events += "routes.close" }
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = PolicyTunInterfaceProbe { true },
        )
        val target = target(events, "retry")
        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config(target), listOf(target)))

        val firstStop = runner.stop() as SingboxPolicyTunRunner.State.Failed

        assertTrue(firstStop.message.contains("TUN device lease"))
        assertFalse(events.contains("retry.session.close"))
        assertTrue(runner.hasPendingCleanup())
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())

        assertEquals(2, events.count { it == "process.stop" })
        assertEquals(1, events.count { it == "routes.close" })
        assertEquals(2, events.count { it == "device.close" })
        assertEquals(1, events.count { it == "retry.session.close" })
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `unexpected target exit marks active runtime failed and preserves its leases`() {
        val events = mutableListOf<String>()
        val targetExit = CompletableFuture<Int>()
        val target = target(events, "watched", targetExit)
        val runner = runner(events)

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config(target), listOf(target)))
        targetExit.complete(17)

        val failed = runner.state() as SingboxPolicyTunRunner.State.Failed
        assertTrue(failed.message.contains("engine target exited unexpectedly"))
        assertTrue(runner.hasPendingCleanup())
        assertFalse(events.contains("routes.close"))
        assertFalse(events.contains("device.close"))
        assertFalse(events.contains("watched.session.close"))

        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertTrue(events.indexOf("routes.close") > events.indexOf("process.stop"))
        assertTrue(events.indexOf("device.close") > events.indexOf("routes.close"))
        assertTrue(events.indexOf("watched.session.close") > events.indexOf("device.close"))
        assertFalse(runner.hasPendingCleanup())
    }

    @Test
    fun `running process alone counts as pending cleanup`() {
        val events = mutableListOf<String>()
        val process = object : PolicyTunProcess {
            private var current: PolicyTunProcess.State = PolicyTunProcess.State.Running(42)

            override fun start(configJson: String, privateDataDirectory: Path) = current
            override fun state() = current
            override fun exitSignal() = null
            override fun stop(): PolicyTunProcess.State {
                events += "process.stop"
                return PolicyTunProcess.State.Stopped.also { current = it }
            }
        }
        val runner = runner(events, process)

        assertTrue(runner.hasPendingCleanup())
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertFalse(runner.hasPendingCleanup())
        assertEquals(listOf("process.stop"), events)
    }

    private fun runner(
        events: MutableList<String>,
        process: PolicyTunProcess = recordingProcess(events),
    ) = SingboxPolicyTunRunner(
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
            override fun isConfigured(interfaceName: String) = true
            override fun isReady(interfaceName: String) = true
        },
        startupTimeoutMillis = 100,
        pollIntervalMillis = 1,
    )

    private fun recordingProcess(events: MutableList<String>) = object : PolicyTunProcess {
        private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

        override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
            events += "process.start"
            return PolicyTunProcess.State.Running(41).also { current = it }
        }

        override fun state() = current
        override fun exitSignal() = null
        override fun stop(): PolicyTunProcess.State {
            events += "process.stop"
            return PolicyTunProcess.State.Stopped.also { current = it }
        }
    }

    private fun target(
        events: MutableList<String>,
        name: String,
        exit: CompletableFuture<Int>? = null,
    ) = PolicyTunTargetProxy.start(
        engine = object : DesktopProxyEngine, AutoCloseable {
            override val id = "OPERA"
            override fun start(configJson: String) = ProxyEngineSession(
                "127.0.0.1",
                24000,
                onExit = exit,
                closeAction = { events += "$name.session.close" },
            )

            override fun close() {
                events += "$name.engine.close"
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
