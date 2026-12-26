package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

class DesktopPolicyRuntimeClassifierRecoveryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `recovered classifier retains routes and targets and requires fresh traffic evidence`() {
        val fixture = Fixture()
        fixture.runtime.use { runtime ->
            val session = fixture.start()
            val oldExit = fixture.process.exit
            assertTrue(runtime.markVerified(session))
            fixture.process.crash()
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertFalse(runtime.recheck(session))
            check(await { runtime.snapshot().state == DesktopVpnController.State.ACTIVE_UNVERIFIED })
            assertEquals(1, fixture.process.restarts.get())
            assertTrue(fixture.events.isEmpty())
            assertEquals(0, fixture.target.closeCount.get())
            assertTrue(oldExit.isDone)
            assertFalse(fixture.process.exit.isDone)
            assertEquals(listOf("masque"), runtime.snapshot().reservedEngineIds)

            check(await { runtime.recheck(session) })
            val probe = Job()
            assertTrue(runtime.recheck(session, probe))
            runtime.completeRecheck(
                session, probe, LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null)),
            )
            probe.complete()
            assertEquals(DesktopVpnController.State.VERIFIED, runtime.snapshot().state)
            assertTrue(runtime.disconnect().get(3, TimeUnit.SECONDS))
            assertEquals(listOf("process", "routes", "device", "target:masque"), fixture.events)
        }
    }

    @Test
    fun `explicit stop cancels an ongoing classifier retry before its only cleanup`() {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val fixture = Fixture(
            beforeRestart = {
                entered.countDown()
                check(cancelled.await(3, TimeUnit.SECONDS))
                false
            },
            onCancel = { ids ->
                assertEquals(setOf("singbox-run"), ids)
                cancelled.countDown()
            },
        )
        fixture.runtime.use { runtime ->
            val session = fixture.start()
            fixture.process.crash()
            assertFalse(runtime.recheck(session))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(fixture.events.isEmpty())
            assertTrue(runtime.disconnect().get(4, TimeUnit.SECONDS))
            assertFalse(runtime.recheck(session))
            assertEquals(DesktopVpnController.State.STOPPED, runtime.snapshot().state)
            assertEquals(listOf("process", "routes", "device", "target:masque"), fixture.events)
            assertEquals(1, fixture.process.restarts.get())
        }
    }

    @Test
    fun `sibling exit on the broker reader cannot block a pending restart response`() {
        val entered = CountDownLatch(1)
        val reply = CountDownLatch(1)
        val fixture = Fixture(beforeRestart = {
            entered.countDown()
            check(reply.await(3, TimeUnit.SECONDS))
            true
        })
        val targetExit = CompletableFuture<Int>()
        val target = object : PolicyTunTarget by fixture.target {
            override fun exitSignal() = targetExit
            override fun isExited() = targetExit.isDone
        }
        fixture.runtime.use { runtime ->
            val session = fixture.start(target)
            fixture.process.crash()
            assertFalse(runtime.recheck(session))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val reader = Thread {
                targetExit.complete(2)
                // The same helper reader can only deliver READY once the
                // previous exit notification has returned.
                reply.countDown()
            }.apply { start() }
            try {
                reader.join(1_000)
                assertFalse(reader.isAlive)
                assertTrue(reply.await(1, TimeUnit.SECONDS))
                assertTrue(
                    await {
                        val processState = fixture.process.state() as? PolicyTunProcess.State.Failed
                        fixture.events == listOf("quiesce") && processState?.failure == "quiesced"
                    },
                )
                assertEquals(1, fixture.process.quiesces.get())
                assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
                assertEquals(listOf("quiesce"), fixture.events)
                assertTrue(runtime.disconnect().get(3, TimeUnit.SECONDS))
                assertEquals(listOf("quiesce", "process", "routes", "device", "target:masque"), fixture.events)
            } finally {
                reply.countDown()
                reader.join(1_000)
            }
        }
    }

    @Test
    fun `a failed engine target cannot be repaired by replacing only the classifier`() {
        val fixture = Fixture()
        val targetExit = CompletableFuture<Int>()
        val target = object : PolicyTunTarget by fixture.target {
            override fun exitSignal() = targetExit
            override fun isExited() = targetExit.isDone
        }
        fixture.runtime.use { runtime ->
            val session = fixture.start(target)
            targetExit.complete(2)
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertFalse(runtime.recheck(session))
            assertEquals(0, fixture.process.restarts.get())
            assertTrue(await { fixture.process.quiesces.get() == 1 })
            assertTrue(fixture.process.state() is PolicyTunProcess.State.Failed)
            assertEquals(listOf("quiesce"), fixture.events)
            assertEquals(listOf("masque"), runtime.snapshot().reservedEngineIds)
            assertTrue(runtime.disconnect().get(3, TimeUnit.SECONDS))
            assertEquals(listOf("quiesce", "process", "routes", "device", "target:masque"), fixture.events)
        }
    }

    @Test
    fun `a target exit during explicit Stop cannot queue a stale quiescence`() {
        val stopping = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture = Fixture(beforeStop = {
            stopping.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            true
        })
        val targetExit = CompletableFuture<Int>()
        val target = object : PolicyTunTarget by fixture.target {
            override fun exitSignal() = targetExit
            override fun isExited() = targetExit.isDone
        }
        fixture.runtime.use { runtime ->
            fixture.start(target)
            val stop = runtime.disconnect()
            try {
                assertTrue(stopping.await(2, TimeUnit.SECONDS))
                targetExit.complete(2)
                release.countDown()
                assertTrue(stop.get(3, TimeUnit.SECONDS))
                assertEquals(0, fixture.process.quiesces.get())
                assertEquals(listOf("process", "routes", "device", "target:masque"), fixture.events)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `target loss retries transient quiescence without releasing protection`() {
        val fixture = Fixture(beforeQuiesce = { attempt -> attempt > 1 })
        val targetExit = CompletableFuture<Int>()
        val target = object : PolicyTunTarget by fixture.target {
            override fun exitSignal() = targetExit
            override fun isExited() = targetExit.isDone
        }
        fixture.runtime.use { runtime ->
            fixture.start(target)
            targetExit.complete(2)
            assertTrue(await { fixture.events == listOf("quiesce") })
            assertEquals(2, fixture.process.quiesces.get())
            assertEquals(0, fixture.process.restarts.get())
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertEquals(listOf("masque"), runtime.snapshot().reservedEngineIds)
            assertTrue(runtime.disconnect().get(3, TimeUnit.SECONDS))
            assertEquals(listOf("quiesce", "process", "routes", "device", "target:masque"), fixture.events)
        }
    }

    @Test
    fun `failed explicit stop retains target exit observation and exact quiescence`() {
        val stopAttempts = AtomicInteger()
        val fixture = Fixture(beforeStop = { stopAttempts.incrementAndGet() > 1 })
        val targetExit = CompletableFuture<Int>()
        val target = object : PolicyTunTarget by fixture.target {
            override fun exitSignal() = targetExit
            override fun isExited() = targetExit.isDone
        }
        fixture.runtime.use { runtime ->
            fixture.start(target)
            assertFalse(runtime.disconnect().get(3, TimeUnit.SECONDS))
            assertTrue(fixture.events.isEmpty())
            targetExit.complete(2)
            assertTrue(await { fixture.events == listOf("quiesce") })
            assertEquals(1, fixture.process.quiesces.get())
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertEquals(listOf("masque"), runtime.snapshot().reservedEngineIds)
            assertTrue(runtime.disconnect().get(3, TimeUnit.SECONDS))
            assertEquals(listOf("quiesce", "process", "routes", "device", "target:masque"), fixture.events)
        }
    }

    @Test
    fun `exhausted target quiescence remains failed and retains every protected resource`() {
        val fixture = Fixture(beforeQuiesce = { false })
        val targetExit = CompletableFuture<Int>()
        val target = object : PolicyTunTarget by fixture.target {
            override fun exitSignal() = targetExit
            override fun isExited() = targetExit.isDone
        }
        fixture.runtime.use { runtime ->
            val session = fixture.start(target)
            targetExit.complete(2)
            assertTrue(
                await {
                    val failure = fixture.runner.state() as? SingboxPolicyTunRunner.State.Failed
                    failure?.message.orEmpty().contains("quiescence failed")
                },
            )
            assertEquals(3, fixture.process.quiesces.get())
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertTrue(fixture.events.isEmpty())
            assertEquals(listOf("masque"), runtime.snapshot().reservedEngineIds)
            assertFalse(runtime.recheck(session))
            assertEquals(0, fixture.process.restarts.get())
            assertTrue(runtime.disconnect().get(3, TimeUnit.SECONDS))
            assertEquals(listOf("process", "routes", "device", "target:masque"), fixture.events)
        }
    }

    @Test
    fun `probe claim does not initiate classifier recovery or promote stale evidence`() {
        val fixture = Fixture()
        fixture.runtime.use { runtime ->
            val session = fixture.start()
            fixture.process.crash()
            val probe = Job()
            try {
                assertFalse(runtime.recheck(session, probe))
                runtime.completeRecheck(
                    session, probe, LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null)),
                )
                assertEquals(0, fixture.process.restarts.get())
                assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            } finally {
                probe.cancel()
            }
            assertFalse(runtime.recheck(session))
            assertTrue(await { runtime.snapshot().state == DesktopVpnController.State.ACTIVE_UNVERIFIED })
            assertEquals(1, fixture.process.restarts.get())
            assertTrue(fixture.events.isEmpty())
            assertTrue(runtime.disconnect().get(3, TimeUnit.SECONDS))
            assertEquals(listOf("process", "routes", "device", "target:masque"), fixture.events)
        }
    }

    @Test
    fun `target loss following failed classifier restart cannot authorize another restart`() {
        val fixture = Fixture(beforeRestart = { false })
        val targetExit = CompletableFuture<Int>()
        val target = object : PolicyTunTarget by fixture.target {
            override fun exitSignal() = targetExit
            override fun isExited() = targetExit.isDone
        }
        fixture.runtime.use { runtime ->
            val session = fixture.start(target)
            fixture.process.crash()
            assertFalse(runtime.recheck(session))
            assertTrue(
                await {
                    val failure = fixture.runner.state() as? SingboxPolicyTunRunner.State.Failed
                    failure?.message.orEmpty().contains("Classifier recovery failed")
                },
            )
            assertEquals(1, fixture.process.restarts.get())
            assertTrue(fixture.events.isEmpty())

            targetExit.complete(2)
            assertTrue(await { fixture.events == listOf("quiesce") })
            assertFalse(runtime.recheck(session))
            assertEquals(1, fixture.process.restarts.get())
            assertEquals(DesktopVpnController.State.FAILED, runtime.snapshot().state)
            assertEquals(listOf("masque"), runtime.snapshot().reservedEngineIds)
            assertTrue(runtime.disconnect().get(3, TimeUnit.SECONDS))
            assertEquals(listOf("quiesce", "process", "routes", "device", "target:masque"), fixture.events)
        }
    }

    private inner class Fixture(
        beforeRestart: () -> Boolean = { true },
        onCancel: (Set<String>) -> Unit = {},
        beforeStop: () -> Boolean = { true },
        beforeQuiesce: (Int) -> Boolean = { true },
    ) {
        val events = CopyOnWriteArrayList<String>()
        val target = DesktopPolicyRuntimeTestTarget("masque", 24001, events)
        val process = RecoverableProcess(events, beforeRestart, beforeStop, beforeQuiesce)
        lateinit var runner: SingboxPolicyTunRunner
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            cancelPendingStarts = onCancel,
            runnerFactory = {
                SingboxPolicyTunRunner(
                    process,
                    PolicyTunDeviceLeaseFactory { AutoCloseable { events += "device" } },
                    PolicyTunRouteLeaseFactory { _, _ -> AutoCloseable { events += "routes" } },
                    directory,
                    interfaceProbe = PolicyTunInterfaceProbe { true },
                ).also { runner = it }
            },
        )

        fun start(actualTarget: PolicyTunTarget = target): DesktopPolicyRuntime.PolicySession {
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                runtime.startTargets(listOf(actualTarget), false).get(3, TimeUnit.SECONDS),
            )
            return checkNotNull(runtime.currentPolicySession)
        }
    }

    private class RecoverableProcess(
        private val events: MutableList<String>,
        private val beforeRestart: () -> Boolean,
        private val beforeStop: () -> Boolean,
        private val beforeQuiesce: (Int) -> Boolean,
    ) : PolicyTunProcess {
        @Volatile private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

        @Volatile var exit = CompletableFuture<Int>()
        val restarts = AtomicInteger()
        val quiesces = AtomicInteger()

        override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State =
            PolicyTunProcess.State.Running(77).also { current = it }

        override fun state() = current
        override fun exitSignal() = exit
        override val supportsRetainedRestart = true
        override val supportsRetainedQuiesce = true

        override fun quiesceRetained(): Boolean {
            if (!beforeQuiesce(quiesces.incrementAndGet())) return false
            events += "quiesce"
            current = PolicyTunProcess.State.Failed("quiesced")
            exit.complete(-15)
            return true
        }

        override fun restartRetained(): PolicyTunProcess.State {
            restarts.incrementAndGet()
            if (!beforeRestart()) return PolicyTunProcess.State.Failed("cancelled").also { current = it }
            exit = CompletableFuture()
            return PolicyTunProcess.State.Running(78).also { current = it }
        }

        fun crash() {
            current = PolicyTunProcess.State.Failed("exited")
            exit.complete(17)
        }

        override fun stop(): PolicyTunProcess.State {
            if (!beforeStop()) return PolicyTunProcess.State.Failed("stop failed")
            events += "process"
            return PolicyTunProcess.State.Stopped.also { current = it }
        }
    }

    private fun await(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }
}
