package ru.ozero.app

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.IpInfoState
import ru.ozero.commonnet.IpInfo
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.ExitNodeStrategy
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelIpRefreshRaceTest : MainViewModelFixture() {
    @Test
    fun lateManualRefreshCannotReplaceNewerRefreshInSameSession() = runTest {
        val delayed = CompletableDeferred<Result<IpInfo>>()
        val initial = ipInfoProvider.result.getOrThrow()
        val newest = initial.copy(ip = "203.0.113.3", city = "Amsterdam")
        ipInfoProvider.fetchHandler = {
            when (ipInfoProvider.fetchCalls) {
                1 -> Result.success(initial)
                2 -> withContext(NonCancellable) { delayed.await() }
                else -> Result.success(newest)
            }
        }
        try {
            backgroundScope.launch { viewModel.ipInfo.collect {} }
            tunnelController.onProbing(EngineId.BYEDPI)
            tunnelController.onConnecting(EngineId.BYEDPI)
            tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
            advanceTimeBy(500)
            runCurrent()
            assertEquals(initial, assertIs<IpInfoState.Loaded>(viewModel.ipInfo.value).info)
            viewModel.refreshIpInfo()
            runCurrent()
            assertIs<IpInfoState.Loading>(viewModel.ipInfo.value)
            viewModel.refreshIpInfo()
            runCurrent()
            assertEquals(newest, assertIs<IpInfoState.Loaded>(viewModel.ipInfo.value).info)
            delayed.complete(Result.success(initial.copy(ip = "203.0.113.2")))
            runCurrent()
            assertEquals(newest, assertIs<IpInfoState.Loaded>(viewModel.ipInfo.value).info)
            assertEquals(3, ipInfoProvider.fetchCalls)
        } finally {
            delayed.complete(Result.success(initial))
        }
    }

    @Test
    fun locationPollKeepsLastResultOnFailureAndAcceptsPartialThenCompleteLocation() = runTest {
        var calls = 0
        val plugin = object : EnginePlugin by urnetworkPlugin {
            override suspend fun exitNodeStrategy(socksPort: Int): ExitNodeStrategy = when (++calls) {
                1 -> ExitNodeStrategy.LocationOnly("Germany", "DE")
                2 -> ExitNodeStrategy.Unavailable("temporarily unavailable")
                3 -> ExitNodeStrategy.LocationOnly("Netherlands", null)
                else -> ExitNodeStrategy.LocationOnly("Netherlands", "NL")
            }
        }
        val vm = newViewModel(plugins = setOf(plugin))
        try {
            backgroundScope.launch { vm.ipInfo.collect {} }
            tunnelController.onProbing(EngineId.URNETWORK)
            tunnelController.onConnecting(EngineId.URNETWORK)
            tunnelController.onEngineStarted(EngineId.URNETWORK, 0)
            advanceTimeBy(500)
            runCurrent()
            assertEquals("DE", assertIs<IpInfoState.Loaded>(vm.ipInfo.value).info.countryCode)
            advanceTimeBy(3_500)
            runCurrent()
            assertEquals("DE", assertIs<IpInfoState.Loaded>(vm.ipInfo.value).info.countryCode)
            advanceTimeBy(4_000)
            runCurrent()
            val partial = assertIs<IpInfoState.Loaded>(vm.ipInfo.value).info
            assertEquals("Netherlands", partial.country)
            assertNull(partial.countryCode)
            advanceTimeBy(4_000)
            runCurrent()
            assertEquals("NL", assertIs<IpInfoState.Loaded>(vm.ipInfo.value).info.countryCode)
            assertEquals(4, calls)
            assertEquals(0, ipInfoProvider.calls)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun activeManualLocationLookupOwnsResultAcrossPeriodicPolls() = runTest {
        val manualLocation = CompletableDeferred<ExitNodeStrategy>()
        var calls = 0
        val plugin = object : EnginePlugin by urnetworkPlugin {
            override suspend fun exitNodeStrategy(socksPort: Int): ExitNodeStrategy = when (++calls) {
                1 -> ExitNodeStrategy.LocationOnly("Germany", "DE")
                2 -> manualLocation.await()
                else -> ExitNodeStrategy.LocationOnly("Sweden", "SE")
            }
        }
        val vm = newViewModel(plugins = setOf(plugin))
        try {
            backgroundScope.launch { vm.ipInfo.collect {} }
            tunnelController.onProbing(EngineId.URNETWORK)
            tunnelController.onConnecting(EngineId.URNETWORK)
            tunnelController.onEngineStarted(EngineId.URNETWORK, 0)
            advanceTimeBy(500)
            runCurrent()
            assertEquals("DE", assertIs<IpInfoState.Loaded>(vm.ipInfo.value).info.countryCode)

            vm.refreshIpInfo()
            runCurrent()
            assertIs<IpInfoState.Loading>(vm.ipInfo.value)
            assertEquals(2, calls)
            advanceTimeBy(7_500)
            runCurrent()
            assertEquals(2, calls)
            assertIs<IpInfoState.Loading>(vm.ipInfo.value)

            manualLocation.complete(ExitNodeStrategy.LocationOnly("Norway", "NO"))
            runCurrent()
            assertEquals("NO", assertIs<IpInfoState.Loaded>(vm.ipInfo.value).info.countryCode)
            advanceTimeBy(4_000)
            runCurrent()
            assertEquals("SE", assertIs<IpInfoState.Loaded>(vm.ipInfo.value).info.countryCode)
            assertEquals(3, calls)
            assertEquals(0, ipInfoProvider.calls)
        } finally {
            manualLocation.cancel()
            vm.viewModelScope.cancel()
        }
    }
}
