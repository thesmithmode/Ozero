package ru.ozero.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.IpInfoState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.ExitNodeStrategy
import ru.ozero.enginescore.IpProbeRoute
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelIpInfoTest : MainViewModelFixture() {
    @Test
    fun ipInfoInitiallyIdle() {
        assertIs<IpInfoState.Idle>(viewModel.ipInfo.value)
    }

    @Test
    fun ipInfoFetchesRealIpForByedpiConnected() = runTest {
        backgroundScope.launch { viewModel.ipInfo.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        advanceUntilIdle()
        kotlinx.coroutines.delay(2_500)
        advanceUntilIdle()
        val s = viewModel.ipInfo.value
        assertIs<IpInfoState.Loaded>(s)
        assertEquals("203.0.113.1", s.info.ip)
        assertEquals("Germany", s.info.country)
        assertEquals(1, ipInfoProvider.calls)
        assertEquals(1, ipInfoProvider.fetchCalls)
        assertEquals(0, ipInfoProvider.fetchViaCalls)
        assertNull(ipInfoProvider.lastSocksHost)
        assertNull(ipInfoProvider.lastSocksPort)
    }

    @Test
    fun ipInfoStaticLocationForWarp() = runTest {
        backgroundScope.launch { viewModel.ipInfo.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.WARP)
        tunnelController.onEngineStarted(EngineId.WARP, 0)
        advanceUntilIdle()
        kotlinx.coroutines.delay(2_500)
        advanceUntilIdle()
        val s = viewModel.ipInfo.value
        val loaded = assertIs<IpInfoState.Loaded>(
            s,
            "WARP — ipProbeRoute=StaticLocation('Cloudflare WARP') → IpInfoState.Loaded без HTTP fetch. " +
                "Архитектура: excludeSelf=true для всех движков (split tunnel ALL должен работать) → " +
                "self-fetch бы вернул реальный IP устройства, поэтому WARP override'ит ipProbeRoute " +
                "на StaticLocation вместо Default. Регрессия commit 5a8089dd: WARP полагался на " +
                "excludeSelf=false для self-traffic через TUN → ломал per-app VPN mode.",
        )
        assertEquals("Cloudflare WARP", loaded.info.country)
        assertEquals(0, ipInfoProvider.fetchCalls)
        assertEquals(0, ipInfoProvider.fetchViaCalls)
        assertNull(ipInfoProvider.lastSocksHost)
    }

    @Test
    fun ipInfoErrorForUrnetworkWhenLocationUnavailable() = runTest {
        backgroundScope.launch { viewModel.ipInfo.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.URNETWORK)
        tunnelController.onEngineStarted(EngineId.URNETWORK, 0)
        runCurrent()
        // 3000ms warmup + 2×1500ms retry delays = 6000ms total
        advanceTimeBy(7_000)
        runCurrent()
        val s = viewModel.ipInfo.value
        assertIs<IpInfoState.Error>(
            s,
            "URnetwork без selectedLocation → ipProbeRoute.Unavailable → IpInfoState.Error. " +
                "Sentinel: 0 HTTP вызовов, error.message содержит причину.",
        )
        assertEquals(0, ipInfoProvider.calls)
    }

    @Test
    fun ipInfoStaticLocationForUrnetworkWhenLocationKnown() = runTest {
        val staticUrnetwork = FakeEnginePlugin(EngineId.URNETWORK, route = {
            IpProbeRoute.StaticLocation(country = "Germany", countryCode = "DE")
        })
        val vm = newViewModel(plugins = setOf(byedpiPlugin, warpPlugin, staticUrnetwork))
        backgroundScope.launch { vm.ipInfo.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.URNETWORK)
        tunnelController.onEngineStarted(EngineId.URNETWORK, 0)
        runCurrent()
        advanceTimeBy(4_500)
        runCurrent()
        val s = vm.ipInfo.value
        assertIs<IpInfoState.Loaded>(s)
        assertEquals("", s.info.ip, "StaticLocation не несёт IP — только страну.")
        assertEquals("Germany", s.info.country)
        assertEquals("DE", s.info.countryCode)
        assertEquals(0, ipInfoProvider.calls, "StaticLocation не должен делать HTTP запросов.")
    }

    @Test
    fun ipInfoUpdatesWhenUrnetworkLocationChangesDuringSession() = runTest {
        var countryCode = "US"
        val dynamicUrnetwork = FakeEnginePlugin(EngineId.URNETWORK, route = {
            IpProbeRoute.StaticLocation(country = "Country", countryCode = countryCode)
        })
        val vm = newViewModel(plugins = setOf(byedpiPlugin, warpPlugin, dynamicUrnetwork))
        backgroundScope.launch { vm.ipInfo.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.URNETWORK)
        tunnelController.onEngineStarted(EngineId.URNETWORK, 0)
        runCurrent()
        advanceTimeBy(4_500)
        runCurrent()
        assertEquals("US", (vm.ipInfo.value as IpInfoState.Loaded).info.countryCode)
        countryCode = "DE"
        advanceTimeBy(4_000)
        runCurrent()
        val s = vm.ipInfo.value
        assertIs<IpInfoState.Loaded>(s)
        assertEquals("DE", s.info.countryCode)
        assertEquals(0, ipInfoProvider.calls, "StaticLocation — нет HTTP запросов.")
    }

    @Test
    fun ipInfoBackToIdleOnDisconnect() = runTest {
        backgroundScope.launch { viewModel.ipInfo.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        advanceUntilIdle()
        kotlinx.coroutines.delay(2_500)
        advanceUntilIdle()
        tunnelController.onEngineDied(EngineId.BYEDPI, "test disconnect")
        advanceUntilIdle()
        assertIs<IpInfoState.Idle>(viewModel.ipInfo.value)
    }

    @Test
    fun ipInfoErrorOnProviderFailure() = runTest {
        val directWarp = FakeEnginePlugin(EngineId.WARP, route = { IpProbeRoute.Default })
        val vm = newViewModel(plugins = setOf(byedpiPlugin, directWarp, urnetworkPlugin))
        backgroundScope.launch { vm.ipInfo.collect {} }
        ipInfoProvider.result = Result.failure(java.io.IOException("network down"))
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.WARP)
        tunnelController.onEngineStarted(EngineId.WARP, 0)
        advanceUntilIdle()
        kotlinx.coroutines.delay(6_000)
        advanceUntilIdle()
        val s = vm.ipInfo.value
        assertIs<IpInfoState.Error>(s)
        assertEquals("network down", s.message)
    }

    @Test
    fun missingEnginePluginReportsUnavailableWithoutDirectLookup() = runTest {
        val vm = newViewModel(plugins = emptySet())
        backgroundScope.launch { vm.ipInfo.collect {} }
        tunnelController.onProbing(EngineId.WARP)
        tunnelController.onConnecting(EngineId.WARP)
        tunnelController.onEngineStarted(EngineId.WARP, 0)
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()

        val error = assertIs<IpInfoState.Error>(vm.ipInfo.value)
        assertEquals("engine plugin unavailable", error.message)
        assertEquals(0, ipInfoProvider.calls)
    }

    @Test
    fun autoSelectedExitDoesNotProbeDirectConnection() = runTest {
        val autoWarp = FakeEnginePlugin(EngineId.WARP, route = { IpProbeRoute.AutoSelected })
        val vm = newViewModel(plugins = setOf(autoWarp))
        backgroundScope.launch { vm.ipInfo.collect {} }
        tunnelController.onProbing(EngineId.WARP)
        tunnelController.onConnecting(EngineId.WARP)
        tunnelController.onEngineStarted(EngineId.WARP, 0)
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(IpInfoState.AutoSelected, vm.ipInfo.value)
        assertEquals(0, ipInfoProvider.calls)
    }

    @Test
    fun exitStrategyFailureIsReportedWithoutDirectLookup() = runTest {
        val failingWarp = FakeEnginePlugin(
            id = EngineId.WARP,
            route = { IpProbeRoute.Default },
            strategy = { throw IllegalStateException("route unavailable") },
        )
        val vm = newViewModel(plugins = setOf(failingWarp))
        backgroundScope.launch { vm.ipInfo.collect {} }
        tunnelController.onProbing(EngineId.WARP)
        tunnelController.onConnecting(EngineId.WARP)
        tunnelController.onEngineStarted(EngineId.WARP, 0)
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()

        val error = assertIs<IpInfoState.Error>(vm.ipInfo.value)
        assertEquals("exit route discovery failed (IllegalStateException)", error.message)
        assertEquals(0, ipInfoProvider.calls)
    }

    @Test
    fun ipInfoRecoversAfterTemporaryStrategyFailures() = runTest {
        var attempts = 0
        val recoveringWarp = FakeEnginePlugin(
            id = EngineId.WARP,
            route = { IpProbeRoute.Default },
            strategy = {
                attempts++
                if (attempts < 3) {
                    ExitNodeStrategy.Unavailable("temporarily unavailable")
                } else {
                    ExitNodeStrategy.DirectHttp
                }
            },
        )
        val vm = newViewModel(plugins = setOf(recoveringWarp))
        backgroundScope.launch { vm.ipInfo.collect {} }
        tunnelController.onProbing(EngineId.WARP)
        tunnelController.onConnecting(EngineId.WARP)
        tunnelController.onEngineStarted(EngineId.WARP, 0)
        runCurrent()
        advanceTimeBy(4_000)
        runCurrent()

        assertIs<IpInfoState.Loaded>(vm.ipInfo.value)
        assertEquals(3, attempts)
        assertEquals(1, ipInfoProvider.fetchCalls)
        assertEquals(0, ipInfoProvider.fetchViaCalls)
    }

    @Test
    fun ipInfoNotRefetchedOnSameSession() = runTest {
        val directWarp = FakeEnginePlugin(EngineId.WARP, route = { IpProbeRoute.Default })
        val vm = newViewModel(plugins = setOf(byedpiPlugin, directWarp, urnetworkPlugin))
        backgroundScope.launch { vm.ipInfo.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.WARP)
        tunnelController.onEngineStarted(EngineId.WARP, 0)
        advanceUntilIdle()
        kotlinx.coroutines.delay(2_500)
        advanceUntilIdle()
        assertEquals(1, ipInfoProvider.calls)
    }

    @Test
    fun refreshIpInfoForcesRefetch() = runTest {
        backgroundScope.launch { viewModel.ipInfo.collect {} }
        tunnelController.onProbing(EngineId.BYEDPI)
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        advanceUntilIdle()
        ipInfoProvider.calls = 0

        viewModel.refreshIpInfo()
        advanceUntilIdle()

        val s = viewModel.ipInfo.value
        assertIs<IpInfoState.Loaded>(s)
        assertEquals(1, ipInfoProvider.calls)
    }

    @Test
    fun refreshIpInfoDoesNotUseDirectHttpDuringSwitchingIdle() = runTest {
        backgroundScope.launch { viewModel.ipInfo.collect {} }
        tunnelController.onSwitchingStarted(from = EngineId.BYEDPI, to = EngineId.WARP)
        viewModel.refreshIpInfo()
        advanceUntilIdle()
        assertIs<IpInfoState.Idle>(viewModel.ipInfo.value)
        assertEquals(0, ipInfoProvider.calls)
        assertEquals(0, ipInfoProvider.fetchCalls)
        assertEquals(0, ipInfoProvider.fetchViaCalls)
    }

    @Test
    fun lateIpResponseFromCancelledSessionCannotReplaceReconnectedSession() = runTest {
        val firstResponse = CompletableDeferred<Result<ru.ozero.commonnet.IpInfo>>()
        val freshInfo = ipInfoProvider.result.getOrThrow().copy(ip = "203.0.113.2")
        ipInfoProvider.fetchHandler = {
            if (ipInfoProvider.fetchCalls == 1) {
                withContext(NonCancellable) { firstResponse.await() }
            } else {
                Result.success(freshInfo)
            }
        }
        backgroundScope.launch { viewModel.ipInfo.collect {} }
        tunnelController.onProbing(EngineId.BYEDPI)
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        runCurrent()
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(1, ipInfoProvider.fetchCalls)
        assertIs<IpInfoState.Loading>(viewModel.ipInfo.value)

        tunnelController.onDisconnecting()
        runCurrent()
        assertIs<IpInfoState.Idle>(viewModel.ipInfo.value)
        tunnelController.reset()
        tunnelController.onProbing(EngineId.BYEDPI)
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        runCurrent()
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(2, ipInfoProvider.fetchCalls)
        assertEquals(freshInfo, assertIs<IpInfoState.Loaded>(viewModel.ipInfo.value).info)

        assertTrue(firstResponse.complete(ipInfoProvider.result))
        runCurrent()
        assertEquals(freshInfo, assertIs<IpInfoState.Loaded>(viewModel.ipInfo.value).info)
    }

    @Test
    fun refreshIpInfoWhileConnectingDoesNotProbeDirectly() = runTest {
        backgroundScope.launch { viewModel.ipInfo.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        advanceUntilIdle()

        viewModel.refreshIpInfo()
        advanceUntilIdle()

        assertIs<IpInfoState.Idle>(viewModel.ipInfo.value)
        assertEquals(0, ipInfoProvider.calls)
    }
}
