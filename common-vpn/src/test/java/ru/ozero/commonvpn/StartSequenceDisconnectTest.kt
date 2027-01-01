package ru.ozero.commonvpn

import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineAttemptHistory
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StartSequenceDisconnectTest : StartSequenceFixture() {
    private val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
    private val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
    private val last = FakeEnginePlugin(EngineId.SINGBOX, capabilities = standaloneProxyCapabilities())
    private val order = listOf(first.id, second.id, last.id)
    private val history = EngineAttemptHistory { 0L }
    private var saved = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = null, engineAutoPriority = order)
    private var beforeRead: suspend () -> Unit = {}

    private suspend fun connect(): StartFixture {
        val fixture = startFixture(
            first, second, last,
            settings = saved,
            settingsFlow = flow {
                beforeRead()
                emit(saved)
            },
            history = history,
            network = { 1 },
        )
        fixture.coordinator.run()
        assertEquals(first.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
        return fixture
    }

    private fun StartFixture.assertNoFallback() {
        assertTrue(second.startedConfigs.isEmpty())
        assertTrue(last.startedConfigs.isEmpty())
        assertEquals(order, history.candidates(1, order))
        verify(exactly = 0) { engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `each successive disconnect retires one session and consumes only its remaining choices`() = runTest {
        val fixture = connect()
        for ((failed, next) in listOf(first to second, second to last)) {
            val elapsedAnchor = assertNotNull(fixture.state.elapsedAnchorRef.get())
            assertEquals(fixture.state.sessionIdRef.get(), elapsedAnchor.sessionId)
            val route = assertNotNull(fixture.tunnelController.activeSocksRoute())
            var invalidations = 0
            assertTrue(route.register { invalidations++ })
            val retry = assertNotNull(fixture.coordinator.claimConfirmedFailure(failed.id))
            assertNull(fixture.coordinator.claimConfirmedFailure(failed.id))

            retry()

            assertEquals(1, invalidations)
            assertFalse(route.register {})
            assertEquals(1, failed.stopCalls)
            assertEquals(1, next.startedConfigs.size)
            assertEquals(next.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
            assertEquals(
                SessionElapsedAnchor(
                    fixture.state.sessionIdRef.get(),
                    assertNotNull(fixture.tunnelController.connectedSession.value).elapsedStartMs,
                ),
                fixture.state.elapsedAnchorRef.get(),
            )
            assertNull(fixture.coordinator.claimConfirmedFailure(failed.id))
        }
        assertNull(fixture.coordinator.claimConfirmedFailure(last.id))
        assertEquals(listOf(last.id), history.candidates(1, order))
        assertEquals(order, history.candidates(2, order))
        assertEquals(3L, fixture.state.sessionIdRef.get())
        assertEquals(
            listOf(
                SessionEnd(1L, 0L, 0L, SessionStatsRecorder.Status.FAILED),
                SessionEnd(2L, 0L, 0L, SessionStatsRecorder.Status.FAILED),
            ),
            fixture.sessionRecorder.ends,
        )
    }

    @Test
    fun `delayed accounting for the failed session cannot close the replacement session`() = runTest {
        val fixture = connect()
        val retry = assertNotNull(fixture.coordinator.claimConfirmedFailure(first.id))
        val finish = assertNotNull(
            fixture.sessionRecorder.claimSessionEnd(
                fixture.state.sessionIdRef, fixture.state.sessionStartMsRef, fixture.tunnelController,
                SessionStatsRecorder.Status.FAILED,
                fixture.state.elapsedAnchorRef,
            ),
        )

        assertNull(fixture.state.elapsedAnchorRef.get())
        retry()
        assertTrue(fixture.sessionRecorder.ends.isEmpty())
        val replacementAnchor = assertNotNull(fixture.state.elapsedAnchorRef.get())
        assertEquals(2L, replacementAnchor.sessionId)
        finish()
        assertEquals(replacementAnchor, fixture.state.elapsedAnchorRef.get())

        assertEquals(SessionEnd(1L, 0L, 0L, SessionStatsRecorder.Status.FAILED), fixture.sessionRecorder.ends.single())
        assertEquals(2L, fixture.state.sessionIdRef.get())
        assertEquals(second.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
    }

    @Test
    fun `refused history insert does not supply the next accepted connection with an old anchor`() = runTest {
        val fixture = startFixture(
            first, second, last,
            settings = saved,
            history = history,
            network = { 1 },
        )
        fixture.sessionRecorder.refuseNextStart = true
        fixture.coordinator.run()
        val firstOwner = assertNotNull(fixture.tunnelController.connectedSession.value)
        assertEquals(-1L, fixture.state.sessionIdRef.get())
        assertNull(fixture.state.elapsedAnchorRef.get())

        val retry = assertNotNull(fixture.coordinator.claimConfirmedFailure(first.id))
        retry()
        val nextOwner = assertNotNull(fixture.tunnelController.connectedSession.value)
        assertNotSame(firstOwner, nextOwner)
        assertEquals(second.id, nextOwner.engineId)
        assertEquals(2L, fixture.state.sessionIdRef.get())
        assertEquals(SessionElapsedAnchor(2L, nextOwner.elapsedStartMs), fixture.state.elapsedAnchorRef.get())
        assertTrue(fixture.sessionRecorder.ends.isEmpty())
    }

    @Test
    fun `stop before failure claim leaves retirement to shutdown`() = runTest {
        val fixture = connect()
        fixture.state.stopping.set(true)

        assertNull(fixture.coordinator.claimConfirmedFailure(first.id))

        assertEquals(0, first.stopCalls)
        assertEquals(1L, fixture.state.sessionIdRef.get())
        fixture.assertNoFallback()
    }

    @Test
    fun `stop during settings validation does not turn user disconnect into failure`() = runTest {
        val fixture = connect()
        val retry = assertNotNull(fixture.coordinator.claimConfirmedFailure(first.id))
        beforeRead = { fixture.state.stopping.set(true) }

        retry()

        assertEquals(0, first.stopCalls)
        assertTrue(fixture.sessionRecorder.ends.isEmpty())
        fixture.assertNoFallback()
    }

    @Test
    fun `cancellation while validating retry preserves the current session for shutdown`() = runTest {
        val fixture = connect()
        val retry = assertNotNull(fixture.coordinator.claimConfirmedFailure(first.id))
        val entered = CompletableDeferred<Unit>()
        beforeRead = {
            entered.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }
        val pending = launch { retry() }
        entered.await()

        pending.cancelAndJoin()

        assertTrue(pending.isCancelled)
        assertEquals(0, first.stopCalls)
        assertEquals(1L, fixture.state.sessionIdRef.get())
        fixture.assertNoFallback()
    }

    @Test
    fun `stop while retiring monitors finishes accounting but leaves chain cleanup to shutdown`() = runTest {
        val fixture = connect()
        every { fixture.statsLogger.cancel() } answers { fixture.state.stopping.set(true) }
        val retry = assertNotNull(fixture.coordinator.claimConfirmedFailure(first.id))

        retry()

        assertEquals(SessionStatsRecorder.Status.FAILED, fixture.sessionRecorder.ends.single().status)
        assertEquals(-1L, fixture.state.sessionIdRef.get())
        assertNull(fixture.state.elapsedAnchorRef.get())
        assertEquals(0, first.stopCalls)
        fixture.assertNoFallback()
    }

    @Test
    fun `stop from route invalidation during cleanup cannot start a replacement`() = runTest {
        val fixture = connect()
        val route = assertNotNull(fixture.tunnelController.activeSocksRoute())
        assertTrue(route.register { fixture.state.stopping.set(true) })
        val retry = assertNotNull(fixture.coordinator.claimConfirmedFailure(first.id))

        retry()

        assertTrue(fixture.state.stopping.get())
        assertEquals(1, first.stopCalls)
        assertNull(fixture.tunnelController.activeSocksRoute())
        assertEquals(TunnelState.Idle, fixture.tunnelController.state.value)
        fixture.assertNoFallback()
    }

    @Test
    fun `manual selection made during route cleanup survives and applies on next explicit start`() = runTest {
        val fixture = connect()
        val route = assertNotNull(fixture.tunnelController.activeSocksRoute())
        assertTrue(route.register { saved = saved.copy(manualEngine = last.id) })
        val retry = assertNotNull(fixture.coordinator.claimConfirmedFailure(first.id))

        retry()

        assertEquals(1, first.stopCalls)
        assertTrue(second.startedConfigs.isEmpty())
        assertTrue(last.startedConfigs.isEmpty())
        assertEquals(order, history.candidates(1, order))
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(first.id, "automatic retry interrupted") }
        val restarted = startFixture(
            first, second, last, settings = saved, network = { 1 }, history = history,
        )
        restarted.coordinator.run(explicit = true)
        assertEquals(last.id, assertIs<TunnelState.Connected>(restarted.tunnelController.state.value).engineId)
        assertNull(restarted.coordinator.claimConfirmedFailure(last.id))
        assertTrue(second.startedConfigs.isEmpty())
    }
}
