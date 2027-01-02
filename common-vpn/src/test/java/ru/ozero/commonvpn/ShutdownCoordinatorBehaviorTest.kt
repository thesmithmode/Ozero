package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ShutdownCoordinatorBehaviorTest {

    @Test
    fun `stopVpn is idempotent and launches shutdown once`() = runTest {
        val fixture = shutdownFixture(this)

        fixture.coordinator.stopVpn()
        fixture.coordinator.stopVpn()
        advanceUntilIdle()

        verify(exactly = 2) { fixture.statsLogger.cancel() }
        verify(exactly = 1) { fixture.engineWatchdog.cancelWatchers() }
        verify(exactly = 1) { fixture.healthMonitor.stop() }
        verify(exactly = 1) { fixture.stopForegroundRequest.invoke() }
        verify(exactly = 1) { fixture.stopSelfRequest.invoke(42) }
        assertFalse(fixture.state.stopping.get())
        assertFalse(fixture.state.stopSignal.get())
        assertIs<TunnelState.Idle>(fixture.tunnelController.state.value)
    }

    @Test
    fun `stopVpn records disconnected session using latest tunnel stats`() = runTest {
        val fixture = shutdownFixture(this, sessionId = 7L, sessionStartedAt = 1_000L)
        fixture.tunnelController.onProbing(EngineId.SINGBOX)
        fixture.tunnelController.onConnecting(EngineId.SINGBOX)
        fixture.tunnelController.onEngineStarted(EngineId.SINGBOX, 2080)
        fixture.tunnelController.updateStats(
            TunnelStats(
                txPackets = 0L,
                txBytes = 1_000L,
                rxPackets = 0L,
                rxBytes = 2_000L,
                timestampMs = 2_000L,
            ),
        )
        fixture.tunnelController.updateStats(
            TunnelStats(
                txPackets = 0L,
                txBytes = 1_250L,
                rxPackets = 0L,
                rxBytes = 2_400L,
                timestampMs = 3_000L,
            ),
        )

        fixture.coordinator.stopVpn()
        advanceUntilIdle()

        val ended = fixture.sessionRecorder.ended.single()
        assertEquals(7L, ended.id)
        assertEquals(250L, ended.txBytes)
        assertEquals(400L, ended.rxBytes)
        assertEquals(SessionStatsRecorder.Status.DISCONNECTED, ended.status)
        assertTrue(ended.durationMs >= 0L)
    }

    @Test
    fun `stopVpn records failed session when prior state is failed`() = runTest {
        val fixture = shutdownFixture(this, sessionId = 8L, sessionStartedAt = 1_000L)
        fixture.tunnelController.onProbing(EngineId.WARP)
        fixture.tunnelController.onEngineDied(EngineId.WARP, "boom")

        fixture.coordinator.stopVpn()
        advanceUntilIdle()

        assertEquals(SessionStatsRecorder.Status.FAILED, fixture.sessionRecorder.ended.single().status)
    }

    @Test
    fun `stopVpn skips session recorder when no session is active`() = runTest {
        val fixture = shutdownFixture(this)

        fixture.coordinator.stopVpn()
        advanceUntilIdle()

        assertTrue(fixture.sessionRecorder.ended.isEmpty())
    }

    @Test
    fun `stopVpn stopSelf uses stop request start id even when newer start arrives`() = runTest {
        var latestStartId = 10
        val fixture = shutdownFixture(this, latestStartIdProvider = { latestStartId })
        coEvery { fixture.chainOrchestrator.stop() } coAnswers {
            latestStartId = 77
        }

        fixture.coordinator.stopVpn()
        fixture.coordinator.stopVpn()
        advanceUntilIdle()

        verify(exactly = 1) { fixture.stopSelfRequest.invoke(10) }
    }

    @Test
    fun `a waiting newer start retains the foreground service and startup reservation`() = runTest {
        val fixture = shutdownFixture(this)
        fixture.coordinator.stopVpn()
        val queued = Job()
        fixture.state.startJobRef.set(queued)
        fixture.state.starting.set(true)
        advanceUntilIdle()
        verify(exactly = 0) { fixture.stopForegroundRequest.invoke() }
        assertTrue(fixture.state.starting.get())
        assertFalse(queued.isCancelled)
        queued.complete()
    }

    @Test
    fun `terminal stop cancels the queued replacement without a second teardown`() = runTest {
        val fixture = shutdownFixture(this)
        fixture.coordinator.stopVpn()
        val queued = Job()
        fixture.state.startJobRef.set(queued)
        fixture.coordinator.stopVpn()
        advanceUntilIdle()
        assertTrue(queued.isCancelled)
        assertEquals(null, fixture.state.startJobRef.get())
        verify(exactly = 1) { fixture.stopForegroundRequest.invoke() }
        coVerify(exactly = 1) { fixture.chainOrchestrator.stop() }
    }

    @Test
    fun `repeated newer stop terminates latest service generation after in-flight shutdown`() = runTest {
        var latestStartId = 10
        val fixture = shutdownFixture(this, latestStartIdProvider = { latestStartId })

        fixture.coordinator.stopVpn()
        latestStartId = 77
        fixture.coordinator.stopVpn()
        advanceUntilIdle()

        coVerify(exactly = 1) { fixture.chainOrchestrator.stop() }
        verify(exactly = 1) { fixture.tunnelGateway.stop() }
        verify(exactly = 1) { fixture.stopSelfRequest.invoke(77) }
        verify(exactly = 0) { fixture.stopSelfRequest.invoke(10) }
    }

    @Test
    fun `repeated non-terminal shutdown does not stop service`() = runTest {
        val fixture = shutdownFixture(this)

        fixture.coordinator.stopVpn(callStopSelf = false)
        fixture.coordinator.stopVpn(callStopSelf = false)
        advanceUntilIdle()

        coVerify(exactly = 1) { fixture.chainOrchestrator.stop() }
        verify(exactly = 1) { fixture.tunnelGateway.stop() }
        verify(exactly = 0) { fixture.stopSelfRequest.invoke(any()) }
    }

    @Test
    fun `performShutdown resets state and can skip stopSelf for onDestroy path`() = runTest {
        val fixture = shutdownFixture(this)
        fixture.state.starting.set(true)
        fixture.state.stopping.set(true)
        fixture.state.stopSignal.set(true)
        fixture.state.tunIfaceNameRef.set("tun0")

        fixture.coordinator.performShutdown(callStopSelf = false)

        coVerify(exactly = 1) { fixture.chainOrchestrator.stop() }
        verify(exactly = 1) { fixture.tunnelGateway.stop() }
        verify(exactly = 1) { fixture.stopForegroundRequest.invoke() }
        verify(exactly = 0) { fixture.stopSelfRequest.invoke(any()) }
        assertFalse(fixture.state.starting.get())
        assertFalse(fixture.state.stopping.get())
        assertFalse(fixture.state.stopSignal.get())
        assertEquals(null, fixture.state.tunIfaceNameRef.get())
        assertIs<TunnelState.Idle>(fixture.tunnelController.state.value)
    }

    @Test
    fun `onDestroy consumes only the current session elapsed anchor`() = runTest {
        val fixture = shutdownFixture(this, sessionId = 71L, sessionStartedAt = 1_000L)
        fixture.state.elapsedAnchorRef.set(SessionElapsedAnchor(71L, 0L))
        fixture.coordinator.performShutdown(callStopSelf = false)
        advanceUntilIdle()

        assertEquals(null, fixture.state.elapsedAnchorRef.get())
        assertEquals(-1L, fixture.state.sessionIdRef.get())
        assertEquals(71L, fixture.sessionRecorder.ended.single().id)
        fixture.coordinator.performShutdown(callStopSelf = false)
        advanceUntilIdle()
        assertEquals(1, fixture.sessionRecorder.ended.size)
    }

    @Test
    fun `hung start cleanup and chain stop each consume one budget before state is released`() = runTest {
        val fixture = shutdownFixture(this)
        val budget = ShutdownCoordinator.PARALLEL_STOP_TIMEOUT_MS
        val start = launch {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { delay(3 * budget) }
            }
        }
        runCurrent()
        fixture.state.startJobRef.set(start)
        fixture.state.stopping.set(true)
        val releaseChain = CompletableDeferred<Unit>()
        var chainEntered = false
        var chainFinished = false
        coEvery { fixture.chainOrchestrator.stop() } coAnswers {
            chainEntered = true
            releaseChain.await()
            chainFinished = true
        }

        try {
            fixture.coordinator.performShutdown(stopRequestStartId = 57)
            runCurrent()
            assertEquals(2 * budget, testScheduler.currentTime)
            assertTrue(start.isCancelled)
            assertFalse(start.isCompleted)
            assertTrue(chainEntered)
            assertFalse(chainFinished)
            assertFalse(fixture.state.stopping.get())
            assertEquals(null, fixture.state.startJobRef.get())
            verify(exactly = 1) { fixture.tunnelGateway.stop() }
            verify(exactly = 1) { fixture.stopSelfRequest.invoke(57) }
        } finally {
            releaseChain.complete(Unit)
        }
        advanceUntilIdle()
        assertTrue(start.isCompleted)
        assertTrue(chainFinished)
    }

    @Test
    fun `stop failures and rejected descriptor closes cannot suppress final service cleanup`() = runTest {
        val fixture = shutdownFixture(this)
        val lockdown = mockk<ParcelFileDescriptor>()
        val tun = mockk<ParcelFileDescriptor>()
        every { lockdown.close() } throws java.io.IOException("lockdown closed")
        every { tun.close() } throws java.io.IOException("tunnel closed")
        fixture.state.lockdownStartupFdRef.set(lockdown)
        fixture.state.tunFdRef.set(tun)
        fixture.state.stopSignal.set(true)
        fixture.state.tunIfaceNameRef.set("tun7")
        coEvery { fixture.chainOrchestrator.stop() } throws IllegalStateException("engine stop")
        every { fixture.tunnelGateway.stop() } throws IllegalStateException("native stop")

        fixture.coordinator.performShutdown()

        verify(exactly = 1) { lockdown.close() }
        verify(exactly = 1) { tun.close() }
        assertEquals(null, fixture.state.lockdownStartupFdRef.get())
        assertEquals(null, fixture.state.tunFdRef.get())
        assertEquals(null, fixture.state.tunIfaceNameRef.get())
        assertFalse(fixture.state.stopSignal.get())
        verify(exactly = 1) { fixture.stopForegroundRequest.invoke() }
        verify(exactly = 1) { fixture.stopSelfRequest.invoke(42) }
    }

    private fun shutdownFixture(
        scope: CoroutineScope,
        sessionId: Long = -1L,
        sessionStartedAt: Long = 0L,
        latestStartIdProvider: () -> Int = { 42 },
    ): ShutdownFixture {
        val tunnelController = TunnelController()
        val healthMonitor = mockk<HealthMonitor>(relaxed = true)
        val chainOrchestrator = mockk<ChainOrchestrator>(relaxed = true)
        val tunnelGateway = mockk<HevTunnelGateway>(relaxed = true)
        val statsLogger = mockk<TunnelStatsLogger>(relaxed = true)
        val engineWatchdog = mockk<EngineWatchdogCoordinator>(relaxed = true)
        val sessionRecorder = RecordingSessionStatsRecorder()
        val state = ShutdownState(
            tunFdRef = AtomicReference<ParcelFileDescriptor?>(null),
            tunIfaceNameRef = AtomicReference(null),
            lockdownStartupFdRef = AtomicReference(null),
            sessionStartMsRef = AtomicReference(sessionStartedAt),
            sessionIdRef = AtomicReference(sessionId),
            startJobRef = AtomicReference<Job?>(null),
            shutdownJobRef = AtomicReference<Job?>(null),
            starting = AtomicBoolean(false),
            stopping = AtomicBoolean(false),
            stopSignal = AtomicBoolean(false),
        )
        val stopForegroundRequest = mockk<() -> Unit>(relaxed = true)
        val stopSelfRequest = mockk<(Int) -> Unit>(relaxed = true)
        every { statsLogger.cancel() } returns Unit
        every { engineWatchdog.cancelWatchers() } returns Unit
        every { healthMonitor.stop() } returns Unit
        coEvery { chainOrchestrator.stop() } returns Unit
        every { tunnelGateway.stop() } returns Unit
        every { stopForegroundRequest.invoke() } returns Unit
        every { stopSelfRequest.invoke(any()) } returns Unit
        val coordinator = ShutdownCoordinator(
            scope = scope,
            deps = ShutdownCollaborators(
                tunnelController = tunnelController,
                healthMonitor = healthMonitor,
                chainOrchestrator = chainOrchestrator,
                tunnelGateway = tunnelGateway,
                statsLogger = statsLogger,
                engineWatchdog = engineWatchdog,
                sessionStatsRecorder = sessionRecorder,
            ),
            state = state,
            latestStartIdProvider = latestStartIdProvider,
            stopForegroundRequest = stopForegroundRequest,
            stopSelfRequest = stopSelfRequest,
        )
        return ShutdownFixture(
            coordinator = coordinator,
            state = state,
            tunnelController = tunnelController,
            healthMonitor = healthMonitor,
            chainOrchestrator = chainOrchestrator,
            tunnelGateway = tunnelGateway,
            statsLogger = statsLogger,
            engineWatchdog = engineWatchdog,
            sessionRecorder = sessionRecorder,
            stopForegroundRequest = stopForegroundRequest,
            stopSelfRequest = stopSelfRequest,
        )
    }

    private data class ShutdownFixture(
        val coordinator: ShutdownCoordinator,
        val state: ShutdownState,
        val tunnelController: TunnelController,
        val healthMonitor: HealthMonitor,
        val chainOrchestrator: ChainOrchestrator,
        val tunnelGateway: HevTunnelGateway,
        val statsLogger: TunnelStatsLogger,
        val engineWatchdog: EngineWatchdogCoordinator,
        val sessionRecorder: RecordingSessionStatsRecorder,
        val stopForegroundRequest: () -> Unit,
        val stopSelfRequest: (Int) -> Unit,
    )

    private class RecordingSessionStatsRecorder : SessionStatsRecorder {
        val ended = mutableListOf<EndedSession>()

        override suspend fun startSession(engineId: String, startedAt: Long): Long = -1L

        override suspend fun endSession(
            id: Long,
            endedAt: Long,
            rxBytes: Long,
            txBytes: Long,
            durationMs: Long,
            status: SessionStatsRecorder.Status,
        ) {
            ended += EndedSession(id, rxBytes, txBytes, durationMs, status)
        }
    }

    private data class EndedSession(
        val id: Long,
        val rxBytes: Long,
        val txBytes: Long,
        val durationMs: Long,
        val status: SessionStatsRecorder.Status,
    )
}
