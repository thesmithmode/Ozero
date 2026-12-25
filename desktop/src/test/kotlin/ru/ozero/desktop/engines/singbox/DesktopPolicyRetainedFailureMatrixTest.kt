package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.DesktopIpInfo
import ru.ozero.desktop.desktopPolicyTestStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection.StartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class DesktopPolicyRetainedFailureMatrixTest {
    @TempDir
    lateinit var directory: Path

    private val events = CopyOnWriteArrayList<String>()
    private val verified = LinuxPolicyProbeResult.Verified(DesktopIpInfo("192.0.2.1", null, null, null))
    private val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())

    @ParameterizedTest
    @EnumSource(ReplacementFailure::class)
    fun `an admitted replacement must pass final process interface and target checks before recovering`(
        failure: ReplacementFailure,
    ) {
        val process = RecoveryProcess()
        val lost = AtomicBoolean()
        val target = target(lost)
        val runner = runner(process, readiness = {
            if (process.restarts.get() == 0) {
                true
            } else {
                when (failure) {
                    ReplacementFailure.NO_INTERFACE -> false
                    ReplacementFailure.PROCESS_EXIT -> {
                        process.current = PolicyTunProcess.State.Failed("replacement exited")
                        true
                    }
                    ReplacementFailure.TARGET_LOST -> {
                        lost.set(true)
                        true
                    }
                }
            }
        })
        runner.use {
            assertSame(SingboxPolicyTunRunner.State.Active, runner.start(policy, listOf(target)))
            assertSame(SingboxPolicyTunRunner.State.Active, runner.recoverClassifier())
            assertEquals(0, process.restarts.get())
            process.crash()
            assertTrue(runner.canRecoverClassifier)

            val rejected = runner.recoverClassifier() as SingboxPolicyTunRunner.State.Failed
            assertTrue(rejected.message.contains("protected routes remain leased"))
            assertFalse(runner.canRecoverClassifier)
            assertSame(rejected, runner.recoverClassifier())
            assertEquals(1, process.restarts.get())
            assertEquals(listOf("masque"), runner.retainedTargetIds)
            assertTrue(runner.hasPendingCleanup())
            assertTrue(events.isEmpty())

            assertSame(SingboxPolicyTunRunner.State.Stopped, runner.stop())
            assertEquals(listOf("process", "routes", "device", "target:masque"), events)
            assertFalse(runner.hasPendingCleanup())
        }
    }

    @Test
    fun `failed replacement keeps its transport diagnostic and can be retried without new route acquisition`() {
        val transport = IOException("replacement transport failed")
        val process = RecoveryProcess(replacement = { attempt ->
            if (attempt == 1) {
                PolicyTunProcess.State.Failed("transport failed", transport)
            } else {
                PolicyTunProcess.State.Running(78)
            }
        })
        val runner = runner(process)
        runner.use {
            assertSame(SingboxPolicyTunRunner.State.Active, runner.start(policy, listOf(target())))
            process.crash()
            val failed = runner.recoverClassifier() as SingboxPolicyTunRunner.State.Failed
            assertSame(transport, failed.failure)
            assertTrue(runner.canRecoverClassifier)
            assertTrue(events.isEmpty())
            assertSame(SingboxPolicyTunRunner.State.Active, runner.recoverClassifier())
            assertFalse(runner.canRecoverClassifier)
            assertEquals(2, process.restarts.get())
            assertEquals(1, process.starts.get())
            assertTrue(events.isEmpty())
            assertEquals(listOf("masque"), runner.retainedTargetIds)
        }
        assertEquals(listOf("process", "routes", "device", "target:masque"), events)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `classifier recovery refuses an unavailable restart capability or silently lost target`(supported: Boolean) {
        val process = RecoveryProcess(supportsRetainedRestart = supported)
        val lost = AtomicBoolean()
        val runner = runner(process)
        runner.use {
            assertSame(SingboxPolicyTunRunner.State.Active, runner.start(policy, listOf(target(lost))))
            process.crash()
            lost.set(supported)
            val state = runner.state()
            assertSame(state, runner.recoverClassifier())
            assertFalse(runner.canRecoverClassifier)
            assertEquals(0, process.restarts.get())
            assertTrue(events.isEmpty())
            assertEquals(listOf("masque"), runner.retainedTargetIds)
        }
        assertEquals(listOf("process", "routes", "device", "target:masque"), events)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `classifier recovery waits for cancelled startup proof and respects Stop before replacement`(
        stopBeforeRelease: Boolean,
    ) = runBlocking {
        val process = RecoveryProcess()
        val cancellations = CopyOnWriteArrayList<Set<String>>()
        val runtime = DesktopPolicyRuntime(
            policyStore = desktopPolicyTestStore(directory.resolve("policy.json")),
            cancelPendingStarts = { cancellations += it },
            runnerFactory = { runner(process) },
        )
        runtime.use {
            assertEquals(StartOutcome.Started, runtime.startTargets(listOf(target()), false).get(5, TimeUnit.SECONDS))
            val session = checkNotNull(runtime.currentPolicySession)
            val release = CompletableDeferred<Unit>()
            val probe = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { release.await() }
                }
            }
            try {
                assertTrue(runtime.attachProbe(session, probe))
                process.crash()
                assertFalse(runtime.recheck(session))
                val pendingGeneration = runtime.snapshot().policyProofGeneration
                assertTrue(probe.isCancelled)
                assertFalse(probe.isCompleted)
                assertEquals(0, process.restarts.get())
                runtime.completeRecheck(session, probe, verified)
                assertEquals(State.FAILED, runtime.snapshot().state)
                assertTrue(events.isEmpty())
                val stopped = if (stopBeforeRelease) runtime.disconnectSession(session) else null
                if (stopped != null) {
                    assertFalse(stopped.isDone)
                    assertEquals(listOf(setOf("singbox-run")), cancellations)
                }

                release.complete(Unit)
                withTimeout(5_000) { probe.join() }
                if (stopped != null) {
                    assertTrue(stopped.get(5, TimeUnit.SECONDS))
                    assertEquals(0, process.restarts.get())
                    assertEquals(State.STOPPED, runtime.snapshot().state)
                    assertEquals(listOf("process", "routes", "device", "target:masque"), events)
                } else {
                    // Readiness can precede publication of the recovered session's new proof generation.
                    assertTrue(
                        await {
                            val snapshot = runtime.snapshot()
                            snapshot.state == State.ACTIVE_UNVERIFIED &&
                                snapshot.policyProofGeneration > pendingGeneration
                        },
                    )
                    assertEquals(1, process.restarts.get())
                    assertTrue(events.isEmpty())
                    runtime.completeRecheck(session, probe, verified)
                    assertEquals(State.ACTIVE_UNVERIFIED, runtime.snapshot().state)
                    val fresh = Job()
                    try {
                        assertTrue(runtime.recheck(session, fresh))
                        runtime.completeRecheck(session, fresh, verified)
                        assertEquals(State.VERIFIED, runtime.snapshot().state)
                    } finally {
                        fresh.complete()
                    }
                    assertTrue(runtime.disconnect().get(5, TimeUnit.SECONDS))
                    assertEquals(listOf("process", "routes", "device", "target:masque"), events)
                }
            } finally {
                release.complete(Unit)
                probe.cancel()
                probe.join()
            }
        }
    }

    @Test
    fun `repeated target loss uses one quiescence budget and retains final transport cause until Stop`() {
        val first = CompletableFuture<Int>()
        val second = CompletableFuture<Int>()
        val finalFailure = IOException("quiescence response failed")
        val process = RecoveryProcess(
            supportsRetainedQuiesce = true,
            quiesce = { worker, attempt ->
                when (attempt) {
                    1 -> throw IOException("quiescence transport disconnected")
                    2 -> worker.current = PolicyTunProcess.State.Failed("quiescence error", finalFailure)
                }
                false
            },
        )
        val runner = runner(process)
        runner.use {
            val targets = listOf(
                target(exit = first),
                target(id = "opera", port = 24002, exit = second),
            )
            assertSame(SingboxPolicyTunRunner.State.Active, runner.start(policy, targets))
            first.complete(23)
            second.completeExceptionally(IOException("second target disconnected"))
            assertTrue(
                await {
                    (runner.state() as? SingboxPolicyTunRunner.State.Failed)?.failure === finalFailure
                }
            )
            assertEquals(3, process.quiesces.get())
            assertEquals(0, process.restarts.get())
            assertFalse(runner.canRecoverClassifier)
            assertEquals(listOf("masque", "opera"), runner.retainedTargetIds)
            assertTrue(events.isEmpty())
            assertSame(SingboxPolicyTunRunner.State.Stopped, runner.stop())
            assertEquals(listOf("process", "routes", "device", "target:opera", "target:masque"), events)
        }
    }

    private fun runner(process: RecoveryProcess, readiness: () -> Boolean = { true }) = SingboxPolicyTunRunner(
        process = process,
        deviceFactory = PolicyTunDeviceLeaseFactory { AutoCloseable { events += "device" } },
        routeFactory = PolicyTunRouteLeaseFactory { _, _ -> AutoCloseable { events += "routes" } },
        privateDataDirectory = directory,
        interfaceProbe = PolicyTunInterfaceProbe { readiness() },
        startupTimeoutMillis = 0,
    )

    private fun target(
        lost: AtomicBoolean = AtomicBoolean(),
        id: String = "masque",
        port: Int = 24001,
        exit: CompletableFuture<Int>? = null,
    ): PolicyTunTarget = object : PolicyTunTarget by DesktopPolicyRuntimeTestTarget(id, port, events) {
        override fun isExited() = lost.get() || exit?.isDone == true
        override fun exitSignal() = exit
    }

    private inner class RecoveryProcess(
        override val supportsRetainedRestart: Boolean = true,
        override val supportsRetainedQuiesce: Boolean = false,
        private val replacement: (Int) -> PolicyTunProcess.State = { PolicyTunProcess.State.Running(78) },
        private val quiesce: (RecoveryProcess, Int) -> Boolean = { _, _ -> false },
    ) : PolicyTunProcess {
        @Volatile
        var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

        private var exit = CompletableFuture<Int>()
        val starts = AtomicInteger()
        val restarts = AtomicInteger()
        val quiesces = AtomicInteger()

        override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
            starts.incrementAndGet()
            return PolicyTunProcess.State.Running(77).also { current = it }
        }

        override fun state() = current
        override fun exitSignal() = exit

        fun crash() {
            current = PolicyTunProcess.State.Failed("exited")
            exit.complete(1)
        }

        override fun restartRetained(): PolicyTunProcess.State {
            exit = CompletableFuture()
            return replacement(restarts.incrementAndGet()).also { current = it }
        }

        override fun quiesceRetained() = quiesce(this, quiesces.incrementAndGet())

        override fun stop(): PolicyTunProcess.State {
            if (current != PolicyTunProcess.State.Stopped) events += "process"
            return PolicyTunProcess.State.Stopped.also { current = it }
        }
    }

    enum class ReplacementFailure {
        NO_INTERFACE,
        PROCESS_EXIT,
        TARGET_LOST,
    }

    private fun await(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }
}
