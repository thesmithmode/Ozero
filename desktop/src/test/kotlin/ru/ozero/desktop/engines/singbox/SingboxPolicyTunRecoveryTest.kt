package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.PolicyTunProcess.State as Child
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunRunner.State as Runner
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class SingboxPolicyTunRecoveryTest {
    @Test
    fun `deferred startup refuses a missing helper interface before route activation`() {
        val fixture = Fixture()
        fixture.configured = false

        val failure = fixture.start() as Runner.Failed

        assertTrue(failure.message.contains("helper-owned"))
        assertEquals(listOf("device", "stop", "release device", "release target"), fixture.events)
        assertFalse(fixture.runner.hasPendingCleanup())
    }

    @Test
    fun `lost deferred engine prevents process start and rolls back protected routes`() {
        for (throwOnCheck in listOf(false, true)) {
            val fixture = Fixture()
            fixture.afterHandoff = {
                fixture.exited = {
                    if (throwOnCheck) error("interface lost")
                    true
                }
            }

            val failure = fixture.start() as Runner.Failed

            assertTrue(failure.message.contains("target exited"))
            assertEquals(
                listOf("device", "routes", "handoff", "stop", "release routes", "release device", "release target"),
                fixture.events,
            )
            assertFalse(fixture.runner.hasPendingCleanup())
        }
    }

    @Test
    fun `process rejection preserves its diagnostic cause and releases leases in reverse order`() {
        val cause = IllegalStateException("invalid config")
        for (result in listOf(Child.Stopped, Child.Failed("config rejected", cause))) {
            val fixture = Fixture()
            fixture.processStart = { result }

            val failure = fixture.start() as Runner.Failed

            assertEquals(if (result == Child.Stopped) "sing-box did not start." else "config rejected", failure.message)
            assertSame(if (result == Child.Stopped) null else cause, failure.failure?.cause)
            assertEquals(
                listOf("stop", "release routes", "release device", "release target"),
                fixture.events.takeLast(4),
            )
            assertFalse(fixture.runner.hasPendingCleanup())
        }
    }

    @Test
    fun `readiness failure keeps every unreleased lease until a successful retry`() {
        val teardown = listOf("stop", "release routes", "release device", "release target")
        for (step in teardown) {
            val fixture = Fixture()
            fixture.ready = { false }
            val cleanup = IllegalStateException(step)
            fixture.failOnce[step] = cleanup

            val failure = fixture.start() as Runner.Failed

            assertTrue(failure.message.contains("did not become ready"))
            assertSame(cleanup, failure.failure!!.suppressed.single())
            assertEquals(teardown.takeWhile { it != step } + step, fixture.events.dropWhile { it != "stop" })
            assertTrue(fixture.runner.hasPendingCleanup())
            val before = fixture.events.toList()
            assertSame(failure, fixture.start())
            assertEquals(before, fixture.events)
            assertEquals(Runner.Stopped, fixture.runner.stop())
            assertEquals(
                listOf("stop") + teardown.drop(maxOf(1, teardown.indexOf(step))),
                fixture.events.drop(before.size),
            )
            assertFalse(fixture.runner.hasPendingCleanup())
        }
    }

    @Test
    fun `stop reporting a live or failed process keeps protection during startup and explicit cleanup`() {
        for (outcome in listOf(Child.Running(7), Child.Failed("shutdown refused"))) {
            val fixture = Fixture()
            fixture.ready = { false }
            fixture.stopResult = outcome
            val reason = if (outcome is Child.Failed) outcome.failure else "sing-box did not stop."

            val startup = fixture.start() as Runner.Failed
            assertEquals(reason, startup.failure!!.suppressed.single().message)
            val retry = fixture.runner.stop() as Runner.Failed
            assertEquals(reason, retry.failure!!.message)
            assertTrue(fixture.events.none { it.startsWith("release") })
            fixture.stopResult = Child.Stopped
            assertEquals(Runner.Stopped, fixture.runner.stop())
            assertFalse(fixture.runner.hasPendingCleanup())
        }
    }

    @Test
    fun `exit during final readiness retains protection even when process reported successful startup`() {
        for (processLost in listOf(false, true)) {
            val fixture = Fixture()
            fixture.ready = {
                if (processLost) fixture.current = Child.Stopped else fixture.exited = { true }
                true
            }

            val failed = fixture.start() as Runner.Failed

            assertTrue(failed.message.contains("during route activation"))
            assertTrue(fixture.runner.hasPendingCleanup())
            assertTrue(fixture.events.none { it.startsWith("release") })
            fixture.exit.complete(9)
            assertSame(failed, fixture.runner.state())
            assertEquals(Runner.Stopped, fixture.runner.stop())
        }
    }

    @Test
    fun `reentrant start observes starting state and late exit cannot revive closed runner`() {
        val fixture = Fixture()
        fixture.afterHandoff = { assertEquals(Runner.Starting, fixture.start()) }
        assertEquals(Runner.Active, fixture.start())
        assertEquals(1, fixture.events.count { it == "handoff" })

        fixture.runner.close()
        fixture.exit.completeExceptionally(IllegalStateException("late exit"))

        assertEquals(Runner.Stopped, fixture.runner.state())
        assertFalse(fixture.runner.hasPendingCleanup())
    }

    @Test
    fun `empty raw target list cannot acquire resources`() {
        val fixture = Fixture()
        assertThrows(IllegalArgumentException::class.java) { fixture.runner.start("{}", emptyList()) }
        assertTrue(fixture.events.isEmpty())
    }

    @Test
    fun `immediate process crash before route activation unwinds device and proxy in order`() {
        for (stage in listOf("await", "activate", "target")) {
            val fixture = Fixture(timeout = 10_000)
            val exit = CompletableFuture<Int>()
            val target = fixture.proxy(exit)
            if (stage == "await") fixture.onState = { Child.Stopped }
            fixture.ready = {
                if (stage == "activate") fixture.current = Child.Stopped
                if (stage == "target") exit.complete(1)
                true
            }

            val failure = fixture.startProxy(target) as Runner.Failed

            assertTrue(failure.message.contains(if (stage == "await") "did not become ready" else "exited before"))
            assertEquals(listOf("device", "start", "stop", "release device", "release proxy"), fixture.events)
            assertFalse(fixture.runner.hasPendingCleanup())
        }
    }

    @Test
    fun `process start exception retains primary failure while pre-route cleanup is retried`() {
        for (step in listOf("running", "failed", "device", "target", "same", "duplicate")) {
            val fixture = Fixture()
            val startup = IllegalStateException("primary")
            val cleanup = IllegalStateException("secondary")
            fixture.processStart = { throw startup }
            when (step) {
                "running" -> fixture.stopResult = Child.Running(7)
                "failed" -> fixture.stopResult = Child.Failed("refused")
                "device" -> fixture.failOnce["release device"] = cleanup
                "target" -> fixture.failOnce["release proxy"] = cleanup
                "same" -> fixture.failOnce["stop"] = startup
                "duplicate" -> {
                    startup.addSuppressed(cleanup)
                    fixture.failOnce["stop"] = cleanup
                }
            }

            val failure = fixture.startProxy(fixture.proxy(CompletableFuture())) as Runner.Failed

            assertSame(startup, failure.failure)
            assertTrue(fixture.runner.hasPendingCleanup())
            assertFalse("routes" in fixture.events)
            when (step) {
                "running" -> assertEquals("sing-box did not stop.", startup.suppressed.single().message)
                "failed" -> assertEquals("refused", startup.suppressed.single().message)
                "same" -> assertTrue(startup.suppressed.isEmpty())
                "target" -> assertSame(cleanup, startup.suppressed.single().cause)
                else -> assertSame(cleanup, startup.suppressed.single())
            }
            fixture.stopResult = Child.Stopped
            assertEquals(Runner.Stopped, fixture.runner.stop())
            assertEquals("release proxy", fixture.events.last())
            assertFalse(fixture.runner.hasPendingCleanup())
        }
    }

    private class Fixture(timeout: Long = 0) : PolicyTunProcess {
        val events = mutableListOf<String>()
        val failOnce = mutableMapOf<String, Exception>()
        val exit = CompletableFuture<Int>()
        var configured = true
        var ready: () -> Boolean = { true }
        var exited: () -> Boolean = { false }
        var afterHandoff: () -> Unit = {}
        var current: Child = Child.Stopped
        var onState: () -> Child = { current }
        var processStart: () -> Child = { Child.Running(7) }
        var stopResult: Child = Child.Stopped
        private val outbound = DesktopPolicyTunBridgeTarget("FPTN", "ozero-fptn", listOf("203.0.113.4"))
        private val config = SingboxPolicyTunConfig.build(
            DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
            outbound,
        )
        private val target = PolicyTunTargetBridge(
            outbound, AutoCloseable { record("release target") }, { exited() }, null,
        ) { routes ->
            assertTrue("203.0.113.4/32" in routes)
            record("handoff")
            afterHandoff()
        }
        val runner = SingboxPolicyTunRunner(
            process = this,
            deviceFactory = PolicyTunDeviceLeaseFactory {
                record("device")
                AutoCloseable { record("release device") }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, consent ->
                assertTrue(consent)
                record("routes")
                ResolvedPolicyTunRouteLease(
                    AutoCloseable { record("release routes") },
                    listOf("203.0.113.4/32"),
                )
            },
            privateDataDirectory = Path.of("private"),
            interfaceProbe = object : PolicyTunInterfaceProbe {
                override fun isConfigured(interfaceName: String) = configured
                override fun isReady(interfaceName: String) = ready()
            },
            startupTimeoutMillis = timeout,
            pollIntervalMillis = 5,
        )

        fun proxy(exit: CompletableFuture<Int>) = PolicyTunTargetProxy.start(
            object : DesktopProxyEngine {
                override val id = "OPERA"
                override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 24000, exit) {
                    record("release proxy")
                }
            },
            "{}",
            listOf("192.0.2.1"),
        )

        fun startProxy(proxy: PolicyTunTargetProxy) = runner.start(
            SingboxPolicyTunConfig.build(DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), proxy),
            proxy,
            consentHandover = true,
        )

        fun start() = runner.start(config, listOf(target), consentHandover = true)

        override fun start(configJson: String, privateDataDirectory: Path): Child {
            record("start")
            return processStart().also { current = it }
        }

        override fun stop(): Child {
            record("stop")
            return stopResult.also { current = it }
        }

        override fun state() = onState()
        override fun exitSignal() = exit

        private fun record(step: String) {
            events += step
            failOnce.remove(step)?.let { throw it }
        }
    }
}
