package ru.ozero.commonvpn

import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals
import kotlin.concurrent.thread
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class EngineWatchdogShutdownOwnershipTest {
    @Test
    fun `replacement during an old failure callback is not marked or stopped`() = runTest {
        val fixture = Fixture(this)
        val providerEntered = CountDownLatch(1)
        val providerContinue = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        fixture.connect(EngineId.BYEDPI)
        fixture.beforePolicyRead = {
            providerEntered.countDown()
            check(providerContinue.await(3, TimeUnit.SECONDS))
        }
        val late = thread(isDaemon = true) {
            runCatching { fixture.watchdog.handleEngineFailure(EngineId.BYEDPI, "old fixture failure") }
                .onFailure { error.set(it) }
        }
        try {
            assertTrue(providerEntered.await(3, TimeUnit.SECONDS))
            fixture.control.reset()
            fixture.connect(EngineId.FPTN)
        } finally {
            providerContinue.countDown()
            late.join(3000)
        }
        assertFalse(late.isAlive)
        assertNull(error.get())
        advanceUntilIdle()
        assertEquals(TunnelState.Connected(EngineId.FPTN, 1080), fixture.control.state.value)
        assertFalse(fixture.stopping.get())
        assertEquals(0, fixture.accepted.get())
        coVerify(exactly = 0) { fixture.chain.stop() }
        coVerify(exactly = 0) { fixture.sessionRecorder.endSession(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { fixture.stopSelf.invoke(any()) }
    }

    @Test
    fun `a reconnect using the same engine before failure publication has a new owner`() = runTest {
        val fixture = Fixture(this)
        fixture.connect(EngineId.BYEDPI)
        fixture.beforePolicyRead = {
            fixture.control.reset()
            fixture.connect(EngineId.BYEDPI)
        }
        fixture.watchdog.handleEngineFailure(EngineId.BYEDPI, "old fixture failure")
        advanceUntilIdle()
        assertEquals(TunnelState.Connected(EngineId.BYEDPI, 1080), fixture.control.state.value)
        assertFalse(fixture.stopping.get())
        assertEquals(0, fixture.accepted.get())
        coVerify(exactly = 0) { fixture.chain.stop() }
        coVerify(exactly = 0) { fixture.sessionRecorder.endSession(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `failure during connecting still stops the same attempt if it has connected meanwhile`() = runTest {
        val fixture = Fixture(this)
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        fixture.control.onProbing(EngineId.FPTN)
        fixture.control.onConnecting(EngineId.FPTN)
        fixture.beforePolicyRead = {
            entered.countDown()
            check(proceed.await(3, TimeUnit.SECONDS))
        }
        val late = thread(isDaemon = true) {
            runCatching { fixture.watchdog.handleEngineFailure(EngineId.FPTN, "current fixture failure") }
                .onFailure { error.set(it) }
        }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            fixture.control.onEngineStarted(EngineId.FPTN, 1080)
        } finally {
            proceed.countDown()
            late.join(3000)
        }
        assertFalse(late.isAlive)
        assertNull(error.get())
        assertEquals(TunnelState.Disconnecting, fixture.control.state.value)
        assertEquals(1, fixture.accepted.get())
        advanceUntilIdle()
        coVerify(exactly = 1) { fixture.chain.stop() }
        coVerify(exactly = 1) {
            fixture.sessionRecorder.endSession(77L, any(), any(), any(), any(), SessionStatsRecorder.Status.FAILED)
        }
        verify(exactly = 1) { fixture.stopSelf.invoke(10) }
    }

    @Test
    fun `replacement between recorded failure and stop admission is not stopped`() = runTest {
        val fixture = Fixture(this)
        fixture.connect(EngineId.BYEDPI)
        fixture.beforeStop = {
            fixture.control.reset()
            fixture.connect(EngineId.FPTN)
        }
        fixture.watchdog.handleEngineFailure(EngineId.BYEDPI, "fixture failure")
        advanceUntilIdle()

        assertEquals(TunnelState.Connected(EngineId.FPTN, 1080), fixture.control.state.value)
        assertFalse(fixture.stopping.get())
        assertEquals(0, fixture.accepted.get())
        coVerify(exactly = 0) { fixture.chain.stop() }
        coVerify(exactly = 0) { fixture.sessionRecorder.endSession(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { fixture.stopSelf.invoke(any()) }
    }

    @Test
    fun `current failure stops once and a repeated manual stop retains the terminal request`() = runTest {
        val fixture = Fixture(this)
        fixture.connect(EngineId.BYEDPI)
        fixture.watchdog.handleEngineFailure(EngineId.BYEDPI, "fixture failure")
        assertEquals(TunnelState.Disconnecting, fixture.control.state.value)
        assertTrue(fixture.stopping.get())
        fixture.watchdog.handleEngineFailure(EngineId.BYEDPI, "repeat fixture failure")
        assertEquals(1, fixture.accepted.get())

        fixture.latestStartId.set(11)
        fixture.shutdown.stopVpn()
        advanceUntilIdle()
        coVerify(exactly = 1) { fixture.chain.stop() }
        verify(exactly = 1) { fixture.stopSelf.invoke(11) }
        coVerify(exactly = 1) {
            fixture.sessionRecorder.endSession(77L, any(), any(), any(), any(), SessionStatsRecorder.Status.FAILED)
        }
    }

    @Test
    fun `an ordinary startup failure without a selected engine still stops once`() = runTest {
        val fixture = Fixture(this, sessionId = -1L)
        fixture.control.onProbing()
        fixture.watchdog.handleEngineFailure(EngineId.BYEDPI, "fixture startup failure")
        assertEquals(TunnelState.Disconnecting, fixture.control.state.value)
        assertEquals(1, fixture.accepted.get())
        advanceUntilIdle()
        coVerify(exactly = 1) { fixture.chain.stop() }
        verify(exactly = 1) { fixture.stopSelf.invoke(10) }
        coVerify(exactly = 0) { fixture.sessionRecorder.endSession(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `manual stop without a failure keeps its original lifecycle`() = runTest {
        val fixture = Fixture(this)
        fixture.connect(EngineId.BYEDPI)
        fixture.shutdown.stopVpn()
        assertEquals(TunnelState.Disconnecting, fixture.control.state.value)
        assertEquals(0, fixture.accepted.get())
        advanceUntilIdle()
        coVerify(exactly = 1) { fixture.chain.stop() }
        verify(exactly = 1) { fixture.stopSelf.invoke(10) }
        coVerify(exactly = 1) {
            fixture.sessionRecorder.endSession(
                77L, any(), any(), any(), any(), SessionStatsRecorder.Status.DISCONNECTED,
            )
        }
    }

    @Test
    fun `an equal failure state from a replacement session is not the old owner`() = runTest {
        val fixture = Fixture(this)
        fixture.connect(EngineId.BYEDPI)
        fixture.beforeStop = { oldFailure ->
            fixture.control.reset()
            fixture.connect(EngineId.BYEDPI)
            fixture.control.onEngineDied(EngineId.BYEDPI, oldFailure.reason)
            assertEquals(oldFailure, fixture.control.state.value)
            assertTrue(oldFailure !== fixture.control.state.value)
        }
        fixture.watchdog.handleEngineFailure(EngineId.BYEDPI, "same failure")
        advanceUntilIdle()
        assertEquals(TunnelState.Failed(EngineId.BYEDPI, "same failure"), fixture.control.state.value)
        assertFalse(fixture.stopping.get())
        assertEquals(0, fixture.accepted.get())
        coVerify(exactly = 0) { fixture.chain.stop() }
        coVerify(exactly = 0) { fixture.sessionRecorder.endSession(any(), any(), any(), any(), any(), any()) }
    }

    private class Fixture(private val scope: CoroutineScope, private val sessionId: Long = 77L) {
        val stopping = AtomicBoolean(false)
        val starting = AtomicBoolean(false)
        val control = TunnelController()
        val accepted = AtomicInteger()
        val latestStartId = AtomicInteger(10)
        val sessionRecorder = mockk<SessionStatsRecorder>(relaxed = true)
        val chain = mockk<ru.ozero.enginescore.ChainOrchestrator>(relaxed = true)
        val stopSelf = mockk<(Int) -> Unit>(relaxed = true)
        var beforeStop: (TunnelState.Failed) -> Unit = {}
        var beforePolicyRead: () -> Unit = {}
        private val health = mockk<HealthMonitor>(relaxed = true)
        private val gateway = mockk<HevTunnelGateway>(relaxed = true)
        private val stats = mockk<TunnelStatsLogger>(relaxed = true)
        private val tun = AtomicReference<android.os.ParcelFileDescriptor?>(null)
        private val lockdown = AtomicReference<android.os.ParcelFileDescriptor?>(null)

        val watchdog: EngineWatchdogCoordinator by lazy {
            EngineWatchdogCoordinator(
                scope, health, emptySet(), control, chain, gateway, mockk(), tun, lockdown,
                AtomicReference(null), stopping, starting,
                killswitchProvider = {
                    beforePolicyRead()
                    false
                },
                stopVpnRequest = { failure ->
                    beforeStop(failure)
                    shutdown.stopVpnForFailure(failure) { accepted.incrementAndGet() }
                },
            )
        }
        val shutdown: ShutdownCoordinator by lazy {
            ShutdownCoordinator(
                scope,
                ShutdownCollaborators(control, health, chain, gateway, stats, watchdog, sessionRecorder),
                ShutdownState(
                    tun, AtomicReference(null), lockdown, AtomicReference(0L), AtomicReference(sessionId),
                    AtomicReference(null), AtomicReference(null), starting, stopping, AtomicBoolean(false),
                ),
                latestStartIdProvider = latestStartId::get,
                stopForegroundRequest = {},
                stopSelfRequest = stopSelf,
            )
        }

        fun connect(engineId: EngineId) {
            control.onProbing(engineId)
            control.onConnecting(engineId)
            control.onEngineStarted(engineId, 1080)
        }
    }
}
