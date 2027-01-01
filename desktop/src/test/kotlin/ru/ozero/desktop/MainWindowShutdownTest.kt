package ru.ozero.desktop

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopHostAdapter
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopRuntimeSession
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.settings.DesktopSessionStatus
import ru.ozero.desktop.settings.DesktopTrafficSessionObservation
import ru.ozero.desktop.settings.DesktopTrafficSessionPhase
import ru.ozero.desktop.settings.DesktopTrafficStatsStore
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.linux.LinuxDesktopVpnRuntime

@OptIn(ExperimentalTestApi::class)
internal class MainWindowShutdownTest : MainOrchestrationFixture() {
    private inner class Window(
        val worker: ShutdownWorker = ShutdownWorker(),
        onClose: () -> Unit = {},
    ) : AutoCloseable {
        val exits = AtomicInteger()
        val traffic = DesktopTrafficStatsStore(home.resolve("traffic.json"), now = { 1_500L })
        val coordinatorWorker = Executors.newSingleThreadExecutor()
        private val coordinator = DesktopAutoConnectCoordinator(coordinatorWorker)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val state = mutableStateOf(DesktopShutdownUiState.IDLE)
        val phase get() = state.value.toString()
        private val policy = DesktopPolicyRuntime(desktopPolicyTestStore())
        private val singbox = SingboxDesktopConnection()
        private val warp = DesktopWarpConnection()
        private val proxy = DesktopProxyConnection()
        private val fptn = FptnDesktopConnection()
        private val byeDpi = LinuxDesktopVpnRuntime()
        val ur = UrnetworkDesktopConnection(UrnetworkDesktopHostAdapter(home, "test")) {
            object : UrnetworkDesktopRuntimeSession {
                override fun isReady() = true
                override fun exitSignal() = CompletableFuture<Throwable>()
                override fun close() = onClose()
            }
        }

        init {
            traffic.load()
            traffic.startSession("FPTN", 1_000L)
            traffic.sessionRecorder().observe(
                listOf(DesktopTrafficSessionObservation("policy", "WARP", DesktopTrafficSessionPhase.ACTIVE, 71, 23)),
                2_000L,
                elapsedNow = 3_000L,
            )
            assertEquals(UrnetworkDesktopConnection.ConnectResult.CONNECTED, ur.connect())
        }

        private val shutdown = DesktopShutdownController(
            state = state,
            scope = scope,
            executor = worker,
            blocked = { false },
            beginShutdown = coordinator::beginShutdown,
            closeCoordinator = coordinator::close,
            stop = {
                DesktopShutdownSequence(
                    stopPolicy = { policy.stopAndClose() },
                    stopEngines = listOf(
                        singbox::stopAndClose,
                        warp::stopAndClose,
                        proxy::stopAndClose,
                        {
                            byeDpi.close()
                            true
                        },
                        fptn::stopAndClose,
                        ur::stopAndClose,
                    ),
                    finishTrafficHistory = { stopped ->
                        traffic.finishOnShutdown(failed = !stopped, elapsedEndedAt = 10_000L)
                    },
                ).stop()
            },
            exit = { exits.incrementAndGet() },
        )

        fun dispatch(name: String) {
            when (name) {
                "requestShutdown" -> shutdown.requestShutdown()
                "leaveWithLeaseWarning" -> shutdown.leaveWithLeaseWarning()
                else -> error("Unknown shutdown action $name")
            }
        }

        fun awaitDecision() = runBlocking {
            withTimeout(10_000) { scope.coroutineContext.job.children.toList().joinAll() }
        }

        override fun close() {
            scope.cancel()
            worker.shutdownNow()
            coordinator.close()
            policy.stopAndClose()
            singbox.stopAndClose()
            warp.stopAndClose()
            proxy.stopAndClose()
            fptn.stopAndClose()
            byeDpi.close()
            ur.stopAndClose()
        }
    }

    private class ShutdownWorker(
        private val executor: ExecutorService = Executors.newSingleThreadExecutor(),
    ) : ExecutorService by executor {
        val submissions = AtomicInteger()
        var waitFailure: Exception? = null
        var waiting: Future<*>? = null

        override fun <T> submit(task: Callable<T>): Future<T> {
            submissions.incrementAndGet()
            val failure = waitFailure ?: return executor.submit(task)
            waitFailure = null
            return object : FutureTask<T>(task) {
                override fun get(timeout: Long, unit: TimeUnit): T {
                    check(unit.toSeconds(timeout) == 60L)
                    throw failure
                }
            }.also { waiting = it }
        }
    }

    @Test
    fun repeatedWindowCloseWhileStoppingOnlyClosesOnceAndFlushesPendingTraffic() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        Window {
            calls.incrementAndGet()
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS))
        }.use { window ->
            val started = window.traffic.load().associateBy { it.engineId }
            try {
                window.dispatch("requestShutdown")
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertEquals("STOPPING", window.phase)
                window.dispatch("leaveWithLeaseWarning")
                window.dispatch("requestShutdown")
                assertEquals(1, window.worker.submissions.get())
                assertEquals(0, window.exits.get())
            } finally {
                release.countDown()
            }
            window.awaitDecision()
            assertEquals(1, calls.get())
            assertEquals(1, window.exits.get())
            assertTrue(window.worker.isShutdown)
            assertTrue(window.coordinatorWorker.isShutdown)
            val sessions = DesktopTrafficStatsStore(home.resolve("traffic.json")).load()
            assertEquals(2, sessions.size)
            assertTrue(sessions.all { it.status == DesktopSessionStatus.DISCONNECTED })
            val warp = sessions.single { it.engineId == "WARP" }
            assertEquals(71L, warp.rxBytes)
            assertEquals(23L, warp.txBytes)
            assertEquals(started.getValue("WARP").id, warp.id)
            assertEquals(2_000L, warp.endedAt)
            assertEquals(7_000L, warp.durationMs)
            val orphan = sessions.single { it.engineId == "FPTN" }
            assertEquals(started.getValue("FPTN").id, orphan.id)
            assertEquals(500L, orphan.durationMs)
        }
    }

    @Test
    fun retryAfterInterruptedCleanupPreservesFailedHistoryAndClosesTheRetainedSession() {
        val calls = AtomicInteger()
        Window {
            if (calls.incrementAndGet() == 1) throw InterruptedException("interrupted cleanup")
        }.use { window ->
            window.dispatch("requestShutdown")
            window.awaitDecision()
            assertEquals("FAILED", window.phase)
            assertEquals(0, window.exits.get())
            assertFalse(window.worker.isShutdown)
            assertFalse(window.coordinatorWorker.isShutdown)
            assertTrue(window.ur.snapshot().cleanupPending)
            val failed = window.traffic.load()
            assertEquals(2, failed.size)
            assertTrue(failed.all { it.status == DesktopSessionStatus.FAILED })
            window.dispatch("requestShutdown")
            window.awaitDecision()
            assertEquals(2, calls.get())
            assertFalse(window.ur.snapshot().cleanupPending)
            assertEquals(1, window.exits.get())
            assertEquals(failed, window.traffic.load())
        }
    }

    @Test
    fun timeoutCancelsQueuedStopAndWaitsForExplicitExitAcknowledgement() {
        Window().use { window ->
            window.worker.waitFailure = TimeoutException()
            window.dispatch("requestShutdown")
            window.awaitDecision()
            assertTrue(checkNotNull(window.worker.waiting).isCancelled)
            assertEquals("FAILED", window.phase)
            assertEquals(0, window.exits.get())
            assertFalse(window.coordinatorWorker.isShutdown)
            assertTrue(window.traffic.load().all { it.status == DesktopSessionStatus.RUNNING })
            window.dispatch("leaveWithLeaseWarning")
            assertEquals(1, window.exits.get())
            assertTrue(window.worker.isShutdown)
            assertTrue(window.coordinatorWorker.isShutdown)
            val afterRestart = DesktopTrafficStatsStore(home.resolve("traffic.json")).load()
            assertEquals(2, afterRestart.size)
            assertTrue(afterRestart.all { it.status == DesktopSessionStatus.FAILED })
        }
    }

    @Test
    fun `interruption leaves the warning visible and retry closes the retained session`() {
        Window().use { window ->
            runComposeUiTest {
                mainClock.autoAdvance = false
                setContent {
                    DesktopShutdownDialog(
                        window.state.value,
                        onRetry = { window.dispatch("requestShutdown") },
                        onLeave = { window.dispatch("leaveWithLeaseWarning") },
                    )
                }
                settle()
                onNodeWithText("Повторить остановку").assertDoesNotExist()
                window.worker.waitFailure = InterruptedException()
                window.dispatch("requestShutdown")
                window.awaitDecision()
                settle()
                assertEquals(0, window.exits.get())
                onNodeWithText("защитный сетевой lease", substring = true).assertExists()
                click("Повторить остановку")
                onNodeWithText("Останавливаю подключения").assertExists()
                onNodeWithText("Закрыть приложение").assertDoesNotExist()
                window.awaitDecision()
                assertEquals(2, window.worker.submissions.get())
                assertEquals(1, window.exits.get())
                assertFalse(window.ur.snapshot().cleanupPending)
            }
        }
    }

    @Test
    fun `a failed worker permits explicit exit only after the lease warning`() {
        Window().use { window ->
            window.dispatch("leaveWithLeaseWarning")
            assertEquals(0, window.exits.get())
            assertFalse(window.worker.isShutdown)
            window.worker.waitFailure = ExecutionException(IllegalStateException("worker stopped"))
            window.dispatch("requestShutdown")
            window.awaitDecision()
            assertEquals(0, window.exits.get())
            runComposeUiTest {
                setContent {
                    DesktopShutdownDialog(
                        window.state.value,
                        onRetry = { error("Unexpected retry") },
                        onLeave = { window.dispatch("leaveWithLeaseWarning") },
                    )
                }
                onNodeWithText("Не удалось полностью остановить подключения").assertExists()
                click("Закрыть приложение")
                window.dispatch("leaveWithLeaseWarning")
                window.dispatch("requestShutdown")
                assertEquals(1, window.exits.get())
                assertEquals(1, window.worker.submissions.get())
                assertTrue(window.worker.isShutdown)
            }
        }
    }
}
