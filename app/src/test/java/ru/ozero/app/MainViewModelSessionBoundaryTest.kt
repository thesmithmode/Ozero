package ru.ozero.app

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.IpInfoState
import ru.ozero.app.ui.MainViewModel
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelStats
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.settings.SettingsModel
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelSessionBoundaryTest : MainViewModelFixture() {
    @Test
    fun retryFromOldSessionDoesNotMixWithNewSessionOrItsRefresh() = runTest {
        ipInfoProvider.result = Result.failure(java.io.IOException("old session"))
        tunnelController.connect()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, ipInfoProvider.calls)
        assertIs<IpInfoState.Loading>(viewModel.ipInfo.value)

        tunnelController.onDisconnecting()
        runCurrent()
        tunnelController.reset()
        ipInfoProvider.result = Result.failure(java.io.IOException("new session"))
        tunnelController.connect()
        advanceTimeBy(3_500)
        runCurrent()
        assertEquals(4, ipInfoProvider.calls)
        assertEquals("new session", assertIs<IpInfoState.Error>(viewModel.ipInfo.value).message)

        val fresh = ru.ozero.commonnet.IpInfo(
            ip = "203.0.113.2",
            country = "Netherlands",
            countryCode = "NL",
            city = null,
            fetchedAtMs = 1_700_000_000_000L,
        )
        ipInfoProvider.result = Result.success(fresh)
        viewModel.refreshIpInfo()
        runCurrent()
        assertEquals(5, ipInfoProvider.calls)
        assertEquals(fresh, assertIs<IpInfoState.Loaded>(viewModel.ipInfo.value).info)
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(5, ipInfoProvider.calls)
        assertEquals(fresh, assertIs<IpInfoState.Loaded>(viewModel.ipInfo.value).info)
    }

    @Test
    fun queuedRefreshAtConnectionDoesNotStartAnotherWarmup() = runTest {
        runCurrent()
        viewModel.refreshIpInfo()
        tunnelController.connect()
        runCurrent()
        assertIs<IpInfoState.Loaded>(viewModel.ipInfo.value)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, ipInfoProvider.calls)
    }

    @Test
    fun disconnectBetweenRefreshAndProviderDispatchPreventsTheLookup() = runTest {
        tunnelController.connect()
        runCurrent()
        assertIs<IpInfoState.Loading>(viewModel.ipInfo.value)
        viewModel.refreshIpInfo()
        launch { tunnelController.onDisconnecting() }
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(0, ipInfoProvider.calls)
        assertEquals(IpInfoState.Idle, viewModel.ipInfo.value)
    }

    @Test
    fun disconnectInsideLookupNeverPublishesTheOldAddress() = runTest {
        val states = mutableListOf<IpInfoState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.ipInfo.collect { states.add(it) }
        }
        ipInfoProvider.fetchHandler = {
            tunnelController.onDisconnecting()
            ipInfoProvider.result
        }
        tunnelController.connect()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, ipInfoProvider.calls)
        assertTrue(IpInfoState.Loading in states)
        assertTrue(states.none { it is IpInfoState.Loaded })
        assertEquals(IpInfoState.Idle, viewModel.ipInfo.value)
    }

    @Test
    fun pollingWaitsForActiveLookupAndResumesAfterItCompletes() = runTest {
        val first = CompletableDeferred<ExitNodeStrategy>()
        var calls = 0
        val vm = locationModel {
            if (++calls == 1) first.await() else location("DE")
        }
        try {
            backgroundScope.launch { vm.ipInfo.collect {} }
            tunnelController.connect(EngineId.URNETWORK)
            advanceTimeBy(4_500)
            runCurrent()
            assertEquals(1, calls)
            assertIs<IpInfoState.Loading>(vm.ipInfo.value)
            first.complete(location("NL"))
            runCurrent()
            assertEquals("NL", vm.countryCode())
            advanceTimeBy(4_000)
            runCurrent()
            assertEquals("DE", vm.countryCode())
            assertEquals(2, calls)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun latePollCannotReplaceManualRefreshOrPublishAfterUnsubscribe() = runTest {
        val stale = CompletableDeferred<ExitNodeStrategy>()
        val detached = CompletableDeferred<ExitNodeStrategy>()
        var calls = 0
        val vm = locationModel {
            when (++calls) {
                1 -> location("DE")
                2 -> stale.await()
                3 -> location("NL")
                else -> withContext(NonCancellable) { detached.await() }
            }
        }
        try {
            val observer = backgroundScope.launch { vm.ipInfo.collect {} }
            tunnelController.connect(EngineId.URNETWORK)
            advanceTimeBy(4_500)
            runCurrent()
            assertEquals(2, calls)
            vm.refreshIpInfo()
            runCurrent()
            assertEquals("NL", vm.countryCode())
            stale.complete(location("BE"))
            runCurrent()
            assertEquals("NL", vm.countryCode())

            advanceTimeBy(4_500)
            runCurrent()
            assertEquals(4, calls)
            observer.cancel()
            runCurrent()
            detached.complete(location("FR"))
            runCurrent()
            assertEquals("NL", vm.countryCode())
            assertEquals(0, ipInfoProvider.calls)
        } finally {
            detached.complete(location("FR"))
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun pollReturningDuringDisconnectDoesNotFlashAnObsoleteLocation() = runTest {
        var calls = 0
        val vm = locationModel {
            if (++calls == 1) {
                location("NL")
            } else {
                tunnelController.onDisconnecting()
                location("BE")
            }
        }
        try {
            val countries = mutableListOf<String?>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                vm.ipInfo.collect { if (it is IpInfoState.Loaded) countries.add(it.info.countryCode) }
            }
            tunnelController.connect(EngineId.URNETWORK)
            advanceTimeBy(4_500)
            runCurrent()
            assertEquals(2, calls)
            assertEquals(listOf<String?>("NL"), countries)
            assertEquals(IpInfoState.Idle, vm.ipInfo.value)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun masqueSelectionUsesStoredWarpTransportForTheVisibleTransition() = runTest {
        settingsRepository.emit(
            SettingsModel.DEFAULT.copy(manualEngine = EngineId.BYEDPI, warpTransport = EngineId.WARP),
        )
        tunnelController.onProbing(EngineId.BYEDPI)
        viewModel.onManualEngineSelect(EngineId.MASQUE)
        runCurrent()
        assertEquals(listOf<EngineId?>(EngineId.WARP), settingsRepository.manualEngineUpdates)
        val transition = requireNotNull(viewModel.switching.value)
        assertSame(tunnelController.switching.value, transition)
        assertEquals(EngineId.BYEDPI, transition.from)
        assertEquals(EngineId.WARP, transition.to)
    }

    @Test
    fun retiringAnotherSessionDoesNotEvictTheCurrentSpeedHistory() = runTest {
        val old = TunnelController()
        val previous = MainViewModel(
            old, HealthMonitor(), settingsRepository, FakeUrnetworkBridge(), ipInfoProvider, setOf(byedpiPlugin),
        )
        val sample = TunnelStats(1, 100, 2, 200, 1)
        try {
            old.connect()
            old.updateStats(sample)
            runCurrent()
            assertTrue(previous.speedHistory.value.isNotEmpty())
            tunnelController.connect()
            tunnelController.updateStats(sample)
            runCurrent()
            tunnelController.updateStats(sample.copy(timestampMs = 1001, rxBytes = 600))
            runCurrent()
            val current = viewModel.speedHistory.value
            assertTrue(current.size >= 2)

            old.onDisconnecting()
            runCurrent()
            assertTrue(previous.speedHistory.value.isEmpty())
            val recreated = newViewModel()
            try {
                assertEquals(current, recreated.speedHistory.value)
            } finally {
                recreated.viewModelScope.cancel()
            }
        } finally {
            previous.viewModelScope.cancel()
        }
    }

    private fun TunnelController.connect(engine: EngineId = EngineId.BYEDPI) {
        onProbing(engine)
        onConnecting(engine)
        onEngineStarted(engine, if (engine == EngineId.URNETWORK) 0 else 1080)
    }

    private fun locationModel(resolve: suspend () -> ExitNodeStrategy): MainViewModel {
        val plugin = object : EnginePlugin by urnetworkPlugin {
            override suspend fun exitNodeStrategy(socksPort: Int) = resolve()
        }
        return newViewModel(plugins = setOf(plugin))
    }

    private fun location(code: String) = ExitNodeStrategy.LocationOnly(code, code)

    private fun MainViewModel.countryCode() = assertIs<IpInfoState.Loaded>(ipInfo.value).info.countryCode
}
