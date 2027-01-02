package ru.ozero.commonvpn

import io.mockk.coVerify
import io.mockk.verify
import java.io.IOException
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class StartSequencePendingSessionAccountingTest : StartSequenceFixture() {
    @Test
    fun lateAcceptedReceiptSettlesFrozenEndWithoutChangingNextOwner() = exercise(failFirst = false)

    @Test
    fun lateFailedInsertDoesNotClearNextOwner() = exercise(failFirst = true)

    @Test
    fun knownPrivateIdIsClaimedBeforeNormalWaiterCanPublishIt() = exercisePrivateReceipt(fail = false)

    @Test
    fun knownFailedPrivateReceiptDoesNotCreateAnEndOrRepublishId() = exercisePrivateReceipt(fail = true)

    @Test
    fun rejectedConnectionDoesNotOpenHistoryOrReplaceAcceptedId() = runTest {
        val writes = SessionEndWriteQueue(backgroundScope)
        val a = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val b = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val settings = MutableStateFlow(SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = a.id))
        val f = startFixture(a, b, settings = settings.value, settingsFlow = settings, accountingWrites = writes)
        f.coordinator.run()
        val id = f.state.sessionIdRef.get()
        val anchor = assertNotNull(f.state.elapsedAnchorRef.get())
        assertIs<TunnelState.Connected>(f.tunnelController.state.value)

        // Ordinary admitted START during a prior STOP's publication gap sees Disconnecting.
        f.tunnelController.onDisconnecting()
        settings.value = settings.value.copy(manualEngine = b.id)
        f.coordinator.run()

        assertEquals(1, b.startedConfigs.size)
        assertIs<TunnelState.Disconnecting>(f.tunnelController.state.value)
        assertEquals(listOf("BYEDPI:PROXY"), f.sessionRecorder.startedEngines)
        assertEquals(id, f.state.sessionIdRef.get())
        assertEquals(anchor, f.state.elapsedAnchorRef.get())
    }

    private fun exercise(failFirst: Boolean) = runTest {
        val writes = SessionEndWriteQueue(backgroundScope)
        val recorder = GatedStartRecorder(failFirst)
        val engine = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val chain = ChainOrchestrator(setOf(engine))
        val f = startFixture(
            engine, settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = engine.id),
            chainOrchestrator = chain, sessionRecorderOverride = recorder, accountingWrites = writes,
        )
        val s = f.state
        val startJob = AtomicReference<Job?>(null)
        val stopJob = AtomicReference<Job?>(null)
        val shutdown = ShutdownCoordinator(
            this,
            ShutdownCollaborators(
                f.tunnelController, f.healthMonitor, chain, f.tunnelGateway,
                f.statsLogger, f.engineWatchdog, recorder,
            ),
            ShutdownState(
                s.tunFdRef, s.tunIfaceNameRef, s.lockdownStartupFdRef, s.sessionStartMsRef,
                s.sessionIdRef, startJob, stopJob, AtomicBoolean(false), s.stopping, AtomicBoolean(false),
                s.elapsedAnchorRef, s.sessionStartAccounting,
            ),
            latestStartIdProvider = { 1 }, stopForegroundRequest = {}, stopSelfRequest = {}, sessionEndWrites = writes,
        )
        fun start(): Job = launch(start = CoroutineStart.LAZY) { f.coordinator.run() }
            .also {
                startJob.set(it)
                it.start()
            }
        val old = start()
        runCurrent()
        assertTrue(recorder.firstEntered.isCompleted)
        assertIs<TunnelState.Connected>(f.tunnelController.state.value)
        f.tunnelController.updateStats(TunnelStats(1, 100, 2, 200, System.currentTimeMillis()))
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(15))
        f.tunnelController.updateStats(TunnelStats(3, 500, 4, 1000, System.currentTimeMillis()))
        val beforeStop = System.currentTimeMillis()
        shutdown.stopVpn()
        val afterStop = System.currentTimeMillis()
        shutdown.stopVpn()
        runCurrent()
        assertTrue(old.isCancelled)
        assertTrue(assertNotNull(stopJob.get()).isCompleted)
        assertFalse(recorder.releaseFirst.isCompleted)
        assertIs<TunnelState.Idle>(f.tunnelController.state.value)
        coVerify(exactly = 0) { f.healthMonitor.start(any()) }
        verify(exactly = 0) { f.engineWatchdog.startHealthKillswitchWatcher(any()) }
        verify(exactly = 0) { f.statsLogger.start() }

        start()
        runCurrent()
        assertEquals(2L, s.sessionIdRef.get())
        val newAnchor = assertNotNull(s.elapsedAnchorRef.get())
        f.tunnelController.updateStats(TunnelStats(8, 1000, 9, 2000, System.currentTimeMillis()))
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(20))
        f.tunnelController.updateStats(TunnelStats(10, 1111, 11, 2222, System.currentTimeMillis()))
        val newStats = assertNotNull(f.tunnelController.stats.value)
        recorder.releaseFirst.complete(Unit)
        runCurrent()
        assertEquals(2L, s.sessionIdRef.get())
        assertEquals(newAnchor, s.elapsedAnchorRef.get())
        assertEquals(newStats, f.tunnelController.stats.value)
        assertFirstTerminal(recorder, failFirst, beforeStop..afterStop)
        shutdown.stopVpn()
        runCurrent()
        assertEquals(if (failFirst) listOf(2L) else listOf(1L, 2L), recorder.ends.map { it.id })
        val nextEnd = recorder.ends.last()
        assertEquals(
            End(2L, nextEnd.endedAt, 111L, 222L, 20_000L, SessionStatsRecorder.Status.DISCONNECTED), nextEnd,
        )
    }

    private fun exercisePrivateReceipt(fail: Boolean) = runTest {
        val writes = SessionEndWriteQueue(backgroundScope)
        val recorder = GatedStartRecorder(fail)
        recorder.releaseFirst.complete(Unit)
        val id = AtomicReference(-1L)
        val wall = AtomicReference(0L)
        val anchor = AtomicReference<SessionElapsedAnchor?>(null)
        val accounting = SessionStartAccounting(id, wall, anchor, writes)
        val controller = TunnelController()
        controller.onProbing(EngineId.WARP)
        controller.onConnecting(EngineId.WARP)
        val owner = assertNotNull(controller.onEngineStarted(EngineId.WARP, 1080))
        val steps = OneStepDispatcher()
        val waiter = launch(steps) {
            accounting.recordStart(recorder, "WARP:PROXY", System.currentTimeMillis(), owner.elapsedStartMs) {
                controller.connectedSession.value === owner
            }
        }
        try {
            steps.runNext() // Register and wait.
            steps.runNext() // Independent storage result is now known, caller continuation still queued.
            assertTrue(recorder.firstEntered.isCompleted)
            assertTrue(waiter.isActive)
            assertEquals(-1L, id.get())
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(10))
            val beforeStop = System.currentTimeMillis()
            assertTrue(accounting.endPending(recorder, controller, SessionStatsRecorder.Status.FAILED))
            val afterStop = System.currentTimeMillis()
            controller.onDisconnecting()
            steps.runNext() // Normal join return can occur before the caller is canceled by transport STOP.
            assertTrue(waiter.isCompleted)
            assertFalse(waiter.isCancelled)
            assertEquals(-1L, id.get())
            assertNull(anchor.get())
            assertFalse(accounting.endPending(recorder, controller, SessionStatsRecorder.Status.FAILED))
            runCurrent()
            if (fail) {
                assertTrue(recorder.ends.isEmpty())
            } else {
                assertEquals(1, recorder.ends.size)
                val end = recorder.ends.single()
                assertEquals(End(1L, end.endedAt, 0L, 0L, 10_000L, SessionStatsRecorder.Status.FAILED), end)
                assertTrue(end.endedAt in beforeStop..afterStop)
            }
        } finally {
            waiter.cancel()
            steps.drain()
        }
    }

    private class OneStepDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }

        fun runNext() = tasks.removeFirst().run()

        fun drain() {
            while (tasks.isNotEmpty()) runNext()
        }
    }

    private fun assertFirstTerminal(recorder: GatedStartRecorder, failed: Boolean, stopInterval: LongRange) {
        if (failed) {
            assertTrue(recorder.ends.isEmpty())
        } else {
            assertEquals(1, recorder.ends.size)
            val end = recorder.ends.single()
            assertEquals(
                End(1L, end.endedAt, 400L, 800L, 15_000L, SessionStatsRecorder.Status.DISCONNECTED), end,
            )
            assertTrue(end.endedAt in stopInterval)
        }
    }

    private data class End(
        val id: Long,
        val endedAt: Long,
        val tx: Long,
        val rx: Long,
        val duration: Long,
        val status: SessionStatsRecorder.Status,
    )

    private class GatedStartRecorder(
        private val failFirst: Boolean,
    ) : SessionStatsRecorder by SessionStatsRecorder.NoOp {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val ends = mutableListOf<End>()
        private var starts = 0L

        override suspend fun startSession(engineId: String, startedAt: Long): Long {
            val id = ++starts
            if (id == 1L) {
                firstEntered.complete(Unit)
                releaseFirst.await()
                if (failFirst) throw IOException("local insert failure")
            }
            return id
        }

        override suspend fun endSession(
            id: Long,
            endedAt: Long,
            rxBytes: Long,
            txBytes: Long,
            durationMs: Long,
            status: SessionStatsRecorder.Status,
        ) {
            ends += End(id, endedAt, txBytes, rxBytes, durationMs, status)
        }
    }
}
