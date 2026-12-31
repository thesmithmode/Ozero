package ru.ozero.app.ui

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.app.ui.settings.engines.FakeSettingsRepo
import ru.ozero.app.ui.settings.engines.FakeUrnetworkBridge
import ru.ozero.commonnet.IpInfo
import ru.ozero.commonnet.IpInfoProvider
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelStats
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MainConnectionRecoveryTest {
    private val tunnel = TunnelController()
    private val models = mutableListOf<MainViewModel>()
    private val attempts = mutableListOf<Int>()
    private var strategy: suspend (Int) -> ExitNodeStrategy = { ExitNodeStrategy.AutoSelected() }
    private var directRequests = 0

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        models.forEach { it.viewModelScope.cancel() }
        Dispatchers.resetMain()
    }

    private fun connect(engine: EngineId = EngineId.WARP, port: Int = 1080) {
        tunnel.onProbing(engine)
        tunnel.onConnecting(engine)
        tunnel.onEngineStarted(engine, port)
    }

    private fun model(
        engine: EngineId = EngineId.WARP,
        bridge: UrnetworkSdkBridge = FakeUrnetworkBridge(),
        controller: TunnelController = tunnel,
    ): MainViewModel {
        val plugin = mockk<EnginePlugin>()
        every { plugin.id } returns engine
        every { plugin.stats() } returns emptyFlow()
        coEvery { plugin.exitNodeStrategy(any()) } coAnswers {
            val port = firstArg<Int>()
            attempts += port
            strategy(port)
        }
        val provider = object : IpInfoProvider {
            override suspend fun fetch(): Result<IpInfo> {
                directRequests++
                return Result.failure(IOException("unexpected device IP lookup"))
            }
        }
        return MainViewModel(controller, HealthMonitor(), FakeSettingsRepo(), bridge, provider, setOf(plugin))
            .also(models::add)
    }

    private fun TestScope.observe(model: MainViewModel) {
        backgroundScope.launch { model.ipInfo.collect() }
        runCurrent()
    }

    private fun TestScope.tick(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun unrelatedConnectedEngineNeverPollsTheUrnetworkBridge() = runTest {
        var calls = 0
        val bridge = object : UrnetworkSdkBridge by FakeUrnetworkBridge() {
            override fun isRunning(): Boolean {
                calls++
                return true
            }
            override fun peerCount() = 7
        }
        connect()
        val model = model(bridge = bridge)
        backgroundScope.launch { model.urnetworkPeerCount.collect() }
        observe(model)
        tick(4_000)
        assertEquals(0, calls)
        assertEquals(0, model.urnetworkPeerCount.value)
        tunnel.onDisconnecting()
        tunnel.reset()
        connect(EngineId.URNETWORK)
        tick(2_000)
        assertTrue(calls > 0)
        assertEquals(7, model.urnetworkPeerCount.value)
    }

    @Test
    fun discoveryFailureRetriesOnlyTheTunnelAndStopsAtAutomaticSelection() = runTest {
        strategy = {
            if (attempts.size == 1) throw IOException("transport unavailable")
            ExitNodeStrategy.AutoSelected()
        }
        connect()
        val model = model()
        observe(model)
        tick(499)
        assertTrue(attempts.isEmpty())
        tick(1)
        assertEquals(listOf(1080), attempts)
        assertEquals(IpInfoState.Loading, model.ipInfo.value)
        tick(1_499)
        assertEquals(1, attempts.size)
        tick(1)
        assertEquals(IpInfoState.AutoSelected, model.ipInfo.value)
        tick(3_000)
        assertEquals(listOf(1080, 1080), attempts)
        assertEquals(0, directRequests)
    }

    @Test
    fun exhaustedExitDiscoveryCanBeRefreshedWithoutDisclosingExceptionDetails() = runTest {
        strategy = { throw IOException("sensitive provider failure") }
        connect()
        val model = model()
        observe(model)
        tick(3_500)
        assertEquals(IpInfoState.Error("exit route discovery failed (IOException)"), model.ipInfo.value)
        assertEquals(listOf(1080, 1080, 1080), attempts)
        strategy = { ExitNodeStrategy.LocationOnly("Japan", "JP") }
        model.refreshIpInfo()
        runCurrent()
        assertEquals("JP", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.countryCode)
        assertEquals(4, attempts.size)
        assertEquals(0, directRequests)
    }

    @Test
    fun disconnectedTunnelDoesNotRepublishAPendingManualLookup() = runTest {
        connect()
        val model = model()
        observe(model)
        tick(500)
        lateinit var pending: Continuation<ExitNodeStrategy>
        strategy = { suspendCoroutine { pending = it } }
        model.refreshIpInfo()
        runCurrent()
        assertEquals(IpInfoState.Loading, model.ipInfo.value)

        tunnel.onDisconnecting()
        runCurrent()
        assertEquals(IpInfoState.Idle, model.ipInfo.value)
        pending.resume(ExitNodeStrategy.ProviderLabel("old exit"))
        runCurrent()
        assertEquals(IpInfoState.Idle, model.ipInfo.value)
    }

    @Test
    fun newestManualLookupWinsEvenWhenTheOlderLookupCompletesLast() = runTest {
        connect()
        val model = model()
        observe(model)
        tick(500)
        lateinit var older: Continuation<ExitNodeStrategy>
        strategy = { suspendCoroutine { older = it } }
        model.refreshIpInfo()
        runCurrent()

        strategy = { ExitNodeStrategy.ProviderLabel("new exit") }
        model.refreshIpInfo()
        runCurrent()
        assertEquals("new exit", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)
        older.resume(ExitNodeStrategy.ProviderLabel("old exit"))
        runCurrent()
        assertEquals("new exit", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)
    }

    @Test
    fun reconnectingOnTheSamePortDoesNotWaitForOrReuseThePreviousExit() = runTest {
        lateinit var previous: Continuation<ExitNodeStrategy>
        strategy = { suspendCoroutine { previous = it } }
        connect()
        val model = model()
        observe(model)
        tick(500)
        tunnel.onDisconnecting()
        runCurrent()
        tunnel.reset()
        runCurrent()
        strategy = { ExitNodeStrategy.ProviderLabel("replacement exit") }
        connect()
        runCurrent()
        tick(500)
        assertEquals("replacement exit", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)

        previous.resume(ExitNodeStrategy.ProviderLabel("previous exit"))
        runCurrent()
        assertEquals("replacement exit", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)
    }

    @Test
    fun reconnectOnTheSamePortIsObservedEvenWhenIntermediateUiStatesAreConflated() = runTest {
        connect()
        val model = model()
        observe(model)
        tick(500)
        assertEquals(IpInfoState.AutoSelected, model.ipInfo.value)
        strategy = { ExitNodeStrategy.ProviderLabel("next session") }

        // All transitions complete before the main dispatcher can consume any of them.
        tunnel.onDisconnecting()
        tunnel.reset()
        connect()
        runCurrent()
        tick(500)
        assertEquals(listOf(1080, 1080), attempts)
        assertEquals("next session", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)
    }

    @Test
    fun replacementUrnetworkSessionNeverDisplaysThePreviousPolledCountry() = runTest {
        connect(EngineId.URNETWORK)
        strategy = { ExitNodeStrategy.ProviderLabel("old country") }
        val model = model(EngineId.URNETWORK)
        observe(model)
        tick(4_000)
        assertEquals("old country", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)

        tunnel.onDisconnecting()
        tunnel.reset()
        connect(EngineId.URNETWORK)
        strategy = { port ->
            if (port == 0) {
                ExitNodeStrategy.Unavailable("location pending")
            } else {
                ExitNodeStrategy.ProviderLabel("new country")
            }
        }
        runCurrent()
        tick(500)
        assertEquals("new country", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)
        tick(4_000)
        assertEquals("new country", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)
    }

    @Test
    fun manualUrnetworkRefreshIsNotHiddenOrOverwrittenByAnEarlierPoll() = runTest {
        connect(EngineId.URNETWORK)
        strategy = { ExitNodeStrategy.ProviderLabel("old country") }
        val model = model(EngineId.URNETWORK)
        observe(model)
        tick(4_000)
        lateinit var olderPoll: Continuation<ExitNodeStrategy>
        strategy = { suspendCoroutine { olderPoll = it } }
        tick(4_000)

        strategy = { ExitNodeStrategy.ProviderLabel("manual country") }
        model.refreshIpInfo()
        runCurrent()
        assertEquals("manual country", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)
        olderPoll.resume(ExitNodeStrategy.ProviderLabel("late country"))
        runCurrent()
        assertEquals("manual country", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)
    }

    @Test
    fun urnetworkDoesNotPollWhenNobodyIsViewingTheExitCard() = runTest {
        connect(EngineId.URNETWORK)
        val model = model(EngineId.URNETWORK)
        tick(12_000)
        assertEquals(listOf(1080), attempts)
        val observer = backgroundScope.launch { model.ipInfo.collect() }
        runCurrent()
        tick(4_000)
        assertEquals(listOf(1080, 0), attempts)
        observer.cancel()
        runCurrent()
        tick(12_000)
        assertEquals(listOf(1080, 0), attempts)
    }

    @Test
    fun cancellationIsNotRetriedAndReplacementSessionUsesItsOwnPort() = runTest {
        strategy = { throw CancellationException("session lost") }
        connect()
        val model = model()
        observe(model)
        tick(4_000)
        assertEquals(listOf(1080), attempts)
        tunnel.onDisconnecting()
        runCurrent()
        assertEquals(IpInfoState.Idle, model.ipInfo.value)
        tunnel.reset()
        runCurrent()
        strategy = { ExitNodeStrategy.ProviderLabel("recovered") }
        connect(port = 2080)
        runCurrent()
        tick(500)
        assertEquals(listOf(1080, 2080), attempts)
        assertEquals("recovered", assertIs<IpInfoState.Loaded>(model.ipInfo.value).info.country)
        assertEquals(0, directRequests)
    }

    @Test
    fun failedSessionInvalidatesItsRetryBeforeAnotherEngineStarts() = runTest {
        strategy = { ExitNodeStrategy.Unavailable("no exit yet") }
        connect()
        val model = model()
        observe(model)
        tick(500)
        tunnel.onEngineDied(EngineId.WARP, "stopped")
        runCurrent()
        assertTrue(model.isReconnecting.value)
        connect(EngineId.OPERA, 3080)
        runCurrent()
        tick(3_500)
        assertEquals(listOf(1080), attempts)
        assertEquals(IpInfoState.Error("engine plugin unavailable"), model.ipInfo.value)
        assertEquals(0, directRequests)
    }

    @Test
    fun sdkFailuresDoNotKeepStalePeersOrAccumulateSearchTimeWhileOffline() = runTest {
        var running = true
        var count = 4
        val bridge = object : UrnetworkSdkBridge by FakeUrnetworkBridge() {
            override fun isRunning(): Boolean = if (running) true else throw IOException("bridge stopped")
            override fun peerCount(): Int = if (count < 0) throw IOException("peer list unavailable") else count
        }
        connect(EngineId.URNETWORK)
        val model = model(EngineId.URNETWORK, bridge)
        backgroundScope.launch { model.urnetworkPeerCount.collect() }
        backgroundScope.launch { model.urnetworkPeerSearchSeconds.collect() }
        observe(model)
        assertEquals(4, model.urnetworkPeerCount.value)
        count = -1
        tick(12_000)
        assertEquals(0, model.urnetworkPeerCount.value)
        assertEquals(2, model.urnetworkPeerSearchSeconds.value)
        assertEquals(IpInfoState.AutoSelected, model.ipInfo.value)
        running = false
        tick(2_000)
        assertEquals(0, model.urnetworkPeerSearchSeconds.value)
        running = true
        count = 3
        tick(2_000)
        assertEquals(3, model.urnetworkPeerCount.value)
        tunnel.onDisconnecting()
        runCurrent()
        tick(2_000)
        assertEquals(0, model.urnetworkPeerCount.value)
        assertEquals(IpInfoState.Idle, model.ipInfo.value)
    }

    @Test
    fun sameEndpointReconnectBeforeAnotherFrameStartsAFreshSpeedHistory() = runTest {
        val model = model()
        connect()
        tunnel.updateStats(TunnelStats(1, 100, 1, 200, 1_000))
        runCurrent()
        tunnel.updateStats(TunnelStats(3, 600, 8, 2_200, 2_000))
        runCurrent()
        assertTrue(model.speedHistory.value.last().rxBps > 0)
        tunnel.onDisconnecting()
        tunnel.reset()
        connect()
        tunnel.updateStats(TunnelStats(1, 50, 1, 60, 3_000))
        runCurrent()
        assertEquals(listOf(0f), model.speedHistory.value.map { it.rxBps })
    }

    @Test
    fun replacementSessionAfterFailureHasNoTrafficBeforeItsFirstSample() = runTest {
        val model = model()
        connect()
        tunnel.updateStats(TunnelStats(1, 100, 1, 200, 1_000))
        runCurrent()
        assertTrue(model.speedHistory.value.isNotEmpty())
        tunnel.onEngineDied(EngineId.WARP, "session ended")
        connect()
        runCurrent()
        assertNull(tunnel.stats.value)
        assertNull(tunnel.rawStats.value)
        assertTrue(model.speedHistory.value.isEmpty())
    }

    @Test
    fun recreationDoesNotRecoverEarlierTrafficWhenTwoSessionsShareAStartTimestamp() = runTest {
        connect()
        val start = System.currentTimeMillis() - 6_000L
        val samples = MutableStateFlow<TunnelStats?>(totals(start))
        val first = restored(samples)
        runCurrent()
        assertEquals(50f, first.speedHistory.value.last().rxBps)
        tunnel.onEngineDied(EngineId.WARP, "session ended")
        connect()
        samples.value = totals(start).copy(txBytes = 0L, rxBytes = 0L, bpsIn = 0.0, bpsOut = 0.0)
        val history = restored(samples).speedHistory.value
        assertTrue(history.isNotEmpty())
        assertTrue(history.all { it.rxBps == 0f && it.txBps == 0f })
    }

    private fun restored(statsFlow: MutableStateFlow<TunnelStats?>): MainViewModel {
        val snapshot = spyk(tunnel)
        every { snapshot.stats } returns statsFlow
        return model(controller = snapshot)
    }

    private fun totals(start: Long) = TunnelStats(10, 4_000L, 20, 8_000L, start + 1_000L, 50.0, 25.0, start)

    @Test
    fun recreationReconstructsBoundedRatesThenSwitchingInvalidatesTheSessionCache() = runTest {
        connect()
        val start = System.currentTimeMillis() - 7_200_000L
        val samples = MutableStateFlow<TunnelStats?>(totals(start))
        val first = restored(samples)
        val history = first.speedHistory.value
        assertEquals(3_600, history.size)
        assertEquals(3_599_000L, history.last().tsMs - history.first().tsMs)
        val elapsed = history.last().tsMs - start
        assertTrue(history.all { it.rxBps == 8_000_000f / elapsed && it.txBps == 4_000_000f / elapsed })
        runCurrent()
        val live = first.speedHistory.value
        assertEquals(3_600, live.size)
        assertEquals(50f, live.last().rxBps)
        val recreated = restored(samples)
        assertEquals(live, recreated.speedHistory.value)
        recreated.onManualEngineSelect(EngineId.FPTN)
        runCurrent()
        assertEquals(EngineId.FPTN, tunnel.switching.value?.to)
        assertNull(tunnel.activeSocksRoute())
        assertEquals(PowerDiscState.Switching, recreated.powerDiscState.value)
        assertTrue(first.speedHistory.value.isEmpty())
        assertTrue(restored(samples).speedHistory.value.isEmpty())
        tunnel.onSwitchingFinished("switch cancelled")
        samples.value = null
        runCurrent()
        assertTrue(restored(samples).speedHistory.value.isEmpty())
    }

    @Test
    fun missingOrFutureStartTimeNeverFabricatesHistoricalRates() = runTest {
        connect()
        val samples = MutableStateFlow<TunnelStats?>(totals(0L))
        assertTrue(restored(samples).speedHistory.value.isEmpty())
        samples.value = totals(System.currentTimeMillis() + 60_000L)
        assertTrue(restored(samples).speedHistory.value.isEmpty())
        samples.value = totals(System.currentTimeMillis() - 5_000L)
        val recovered = restored(samples)
        assertTrue(recovered.speedHistory.value.size >= 5)
        runCurrent()
        tunnel.onDisconnecting()
        runCurrent()
        assertTrue(recovered.speedHistory.value.isEmpty())
    }
}
