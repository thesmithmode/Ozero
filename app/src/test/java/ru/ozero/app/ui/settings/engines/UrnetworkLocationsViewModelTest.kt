package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.engineurnetwork.UrnetworkCachedLocation
import ru.ozero.engineurnetwork.UrnetworkConfig
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class UrnetworkLocationsViewModelTest : UrnetworkLocationsViewModelFixture() {
    @Test
    fun `uiState стартует как Loading`() = runTest {
        assertEquals(UrnetworkSettingsUiState.Loading, vm().uiState.value)
    }

    @Test
    fun `uiState переходит в NotConnected когда engine не активен`() = runTest {
        val v = vm(bridge = FakeUrnetworkBridge(connected = false))
        advanceUntilIdle()
        assertIs<UrnetworkSettingsUiState.NotConnected>(v.uiState.value)
    }

    @Test
    fun `initDeviceForLocations вызывается если byClientJwt задан в configStore`() = runTest {
        val bridge = FakeUrnetworkBridge(deviceAvailable = false)
        vm(bridge = bridge, store = fakeUrnetworkConfigStoreWithJwt())
        advanceUntilIdle()
        assertTrue(
            bridge.initDeviceCallCount.get() > 0,
            "initDeviceForLocations должен вызываться при byClientJwt != null",
        )
    }

    @Test
    fun `uiState переходит в Ready без VPN если initDeviceForLocations успешен`() = runTest {
        val v = vm(
            bridge = FakeUrnetworkBridge(deviceAvailable = true),
            store = fakeUrnetworkConfigStoreWithJwt(),
        )
        advanceUntilIdle()
        assertIs<UrnetworkSettingsUiState.Ready>(awaitReadyState(v))
    }

    @Test
    fun `uiState остаётся Ready при остановке VPN если isDeviceAvailable true`() = runTest {
        val tc = activeTunnel()
        val v = vm(
            bridge = FakeUrnetworkBridge(connected = true, deviceAvailable = true),
            store = fakeUrnetworkConfigStoreWithJwt(),
            tunnel = tc,
        )
        advanceUntilIdle()
        tc.onDisconnecting()
        advanceUntilIdle()
        assertIs<UrnetworkSettingsUiState.Ready>(awaitReadyState(v))
    }

    @Test
    fun `refresh не переходит в NotConnected если isRunning true даже когда isDeviceAvailable false`() = runTest {
        val v = vm(
            bridge = FakeUrnetworkBridge(connected = true, deviceAvailable = false),
            tunnel = activeTunnel(),
        )
        advanceUntilIdle()
        v.refresh()
        advanceUntilIdle()
        assertIs<UrnetworkSettingsUiState.Ready>(awaitReadyState(v))
    }

    @Test
    fun `setProvidePaused true когда engine активен — вызывает bridge и обновляет Ready providePaused`() = runTest {
        val bridge = FakeUrnetworkBridge(connected = true)
        val v = vm(bridge = bridge, tunnel = activeTunnel())
        advanceUntilIdle()
        v.refresh()
        advanceUntilIdle()
        val before = v.uiState.value
        assertIs<UrnetworkSettingsUiState.Ready>(before)
        assertEquals(false, before.providePaused)

        v.setProvidePaused(true)
        advanceUntilIdle()

        assertEquals(1, bridge.setProvidePausedCallCount.get())
        assertEquals(true, bridge.lastPausedValue)
        val after = awaitReadyState(v)
        assertIs<UrnetworkSettingsUiState.Ready>(after)
        assertEquals(true, after.providePaused)
    }

    @Test
    fun `setProvidePaused false когда engine активен — снимает паузу и обновляет state`() = runTest {
        val bridge = FakeUrnetworkBridge(connected = true)
        val v = vm(bridge = bridge, tunnel = activeTunnel())
        advanceUntilIdle()
        v.refresh()
        advanceUntilIdle()
        v.setProvidePaused(true)
        advanceUntilIdle()
        v.setProvidePaused(false)
        advanceUntilIdle()

        assertEquals(2, bridge.setProvidePausedCallCount.get())
        assertEquals(false, bridge.lastPausedValue)
        val after = awaitReadyState(v)
        assertIs<UrnetworkSettingsUiState.Ready>(after)
        assertEquals(false, after.providePaused)
    }

    @Test
    fun `setProvidePaused когда engine не активен — НЕ дёргает bridge`() = runTest {
        val bridge = FakeUrnetworkBridge(connected = false)
        val v = vm(bridge = bridge)
        advanceUntilIdle()
        v.setProvidePaused(true)
        advanceUntilIdle()
        assertEquals(
            0,
            bridge.setProvidePausedCallCount.get(),
            "bridge.setProvidePaused не должен вызываться когда isUrnetworkActive=false",
        )
        assertEquals(null, bridge.lastPausedValue)
    }

    @Test
    fun `bootstrap завершается до проверки NotConnected — нет флаша при наличии JWT`() = runTest {
        val bridge = FakeUrnetworkBridge(deviceAvailable = true)
        val store = fakeUrnetworkConfigStoreWithJwt()
        val v = vm(bridge = bridge, store = store)
        var sawNotConnected = false
        backgroundScope.launch {
            v.uiState.collect { state ->
                if (state is UrnetworkSettingsUiState.NotConnected) sawNotConnected = true
            }
        }
        advanceUntilIdle()
        kotlin.test.assertFalse(
            sawNotConnected,
            "uiState не должен переходить в NotConnected если JWT есть и initDeviceForLocations успешен",
        )
    }

    @Test
    fun `settings screen resets to NotConnected when cached locations become empty`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byClientJwt = "test-jwt",
                cachedCountries = listOf(UrnetworkCachedLocation(name = "Germany", countryCode = "DE")),
            ),
        )
        val bridge = FakeUrnetworkBridge(deviceAvailable = false, initialLocation = null)
        val v = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, idleTunnel())
        advanceUntilIdle()
        assertIs<UrnetworkSettingsUiState.Ready>(awaitReadyState(v))

        store.update {
            it.copy(
                cachedCountries = emptyList(),
                cachedRegions = emptyList(),
                cachedCities = emptyList(),
                cachedBestMatches = emptyList(),
            )
        }
        advanceUntilIdle()

        assertIs<UrnetworkSettingsUiState.NotConnected>(v.uiState.value)
    }

    @Test
    fun `setProvidePaused from NotConnected builds ready state from cached lists`() = runTest {
        val store = fakeUrnetworkConfigStore()
        val v = UrnetworkLocationsViewModel(
            FakeUrnetworkBridge(deviceAvailable = false),
            FakeSettingsRepo(),
            store,
            idleTunnel(),
        )
        advanceUntilIdle()
        assertIs<UrnetworkSettingsUiState.NotConnected>(v.uiState.value)

        v.setProvidePaused(true)
        advanceUntilIdle()

        val state = assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)
        assertTrue(state.providePaused)
        assertTrue(state.countries.isEmpty())
    }

    @Test
    fun `refresh unavailable device clears cached ready state to NotConnected`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                cachedCountries = listOf(UrnetworkCachedLocation(name = "Germany", countryCode = "DE")),
            ),
        )
        val v = UrnetworkLocationsViewModel(
            FakeUrnetworkBridge(deviceAvailable = false),
            FakeSettingsRepo(),
            store,
            idleTunnel(),
        )
        advanceUntilIdle()
        assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)

        v.refresh()
        advanceUntilIdle()

        assertIs<UrnetworkSettingsUiState.NotConnected>(v.uiState.value)
    }

    @Test
    fun `isUrnetworkActive follows only URnetwork connecting and connected states`() = runTest {
        val tunnel = idleTunnel()
        val v = vm(tunnel = tunnel)
        advanceUntilIdle()
        assertEquals(false, v.isUrnetworkActive.value)

        tunnel.onConnecting(ru.ozero.enginescore.EngineId.BYEDPI)
        advanceUntilIdle()
        assertEquals(false, v.isUrnetworkActive.value)

        tunnel.onProbing()
        advanceUntilIdle()
        tunnel.onConnecting(ru.ozero.enginescore.EngineId.URNETWORK)
        advanceUntilIdle()
        assertEquals(true, v.isUrnetworkActive.value)

        tunnel.onEngineStarted(ru.ozero.enginescore.EngineId.URNETWORK, 1080)
        advanceUntilIdle()
        assertEquals(true, v.isUrnetworkActive.value)

        tunnel.onDisconnecting()
        advanceUntilIdle()
        assertEquals(false, v.isUrnetworkActive.value)
    }

    @Test
    fun `inactive available device builds paused ready state without cache`() = runTest {
        val tunnel = activeTunnel()
        val v = UrnetworkLocationsViewModel(
            FakeUrnetworkBridge(connected = false, deviceAvailable = true),
            FakeSettingsRepo(),
            fakeUrnetworkConfigStore(),
            tunnel,
        )
        advanceUntilIdle()

        tunnel.onDisconnecting()
        advanceUntilIdle()

        val state = assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)
        assertTrue(state.providePaused)
        assertTrue(state.countries.isEmpty())
    }
}
