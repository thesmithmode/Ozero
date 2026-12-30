package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.engineurnetwork.UrnetworkCachedLocation
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkLocationSelection
import ru.ozero.engineurnetwork.selectedLocation
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class UrnetworkLocationSelectionViewModelTest : UrnetworkLocationsViewModelFixture() {
    @Test
    fun `switchingCountry стартует с false`() = runTest {
        assertEquals(false, vm().switchingCountry.value)
    }

    @Test
    fun `selectLocation активирует switchingCountry когда страна меняется`() = runTest {
        val locA = FakeLocationToken("US")
        val locB = FakeLocationToken("DE")
        val bridge = FakeUrnetworkBridge(connected = true, initialLocation = locA, peerCountValue = 0)
        val v = vm(bridge = bridge, tunnel = activeTunnel())
        runCurrent()
        v.selectLocation(locB)
        runCurrent()
        assertEquals(true, v.switchingCountry.value)
    }

    @Test
    fun `switchingCountry очищается после 15s budget когда peers не появились`() = runTest {
        val locA = FakeLocationToken("US")
        val locB = FakeLocationToken("DE")
        val bridge = FakeUrnetworkBridge(connected = true, initialLocation = locA, peerCountValue = 0)
        val v = vm(bridge = bridge, tunnel = activeTunnel())
        runCurrent()
        v.selectLocation(locB)
        runCurrent()
        assertEquals(true, v.switchingCountry.value)
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(false, v.switchingCountry.value)
    }

    @Test
    fun `selectLocation обновляет selectedLocation в uiState`() = runTest {
        val locA = FakeLocationToken("US")
        val locB = FakeLocationToken("DE")
        val bridge = FakeUrnetworkBridge(connected = true, initialLocation = locA)
        val v = vm(bridge = bridge, tunnel = activeTunnel())
        advanceUntilIdle()
        v.refresh()
        advanceUntilIdle()
        val before = v.uiState.value
        if (before is UrnetworkSettingsUiState.Ready) {
            v.selectLocation(locB)
            runCurrent()
            val after = awaitReadyState(v)
            if (after is UrnetworkSettingsUiState.Ready) {
                assertEquals(locB, after.selectedLocation)
            }
        }
    }

    @Test
    fun `selectLocation persists countryCode в settings когда engine не активен`() = runTest {
        val locB = FakeLocationToken("DE")
        val bridge = FakeUrnetworkBridge(deviceAvailable = true)
        val settings = FakeSettingsRepo()
        val v = UrnetworkLocationsViewModel(bridge, settings, fakeUrnetworkConfigStoreWithJwt(), idleTunnel())
        advanceUntilIdle()
        v.selectLocation(locB)
        advanceUntilIdle()
        assertTrue(
            settings.countryCodeUpdates.contains("DE"),
            "selectLocation обязан вызывать setUrnetworkCountryCode даже когда URnetwork не активен",
        )
    }

    @Test
    fun `selectLocation НЕ вызывает connectTo когда engine не активен`() = runTest {
        val locB = FakeLocationToken("DE")
        val bridge = FakeUrnetworkBridge(deviceAvailable = true)
        val v = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), fakeUrnetworkConfigStoreWithJwt(), idleTunnel())
        advanceUntilIdle()
        v.selectLocation(locB)
        runCurrent()
        assertEquals(
            0,
            bridge.connectToCallCount.get(),
            "bridge.connectTo не должен вызываться пока URnetwork не активен",
        )
    }

    @Test
    fun `selectLocation обновляет selectedLocation в Ready state когда engine не активен`() = runTest {
        val locB = FakeLocationToken("DE")
        val bridge = FakeUrnetworkBridge(deviceAvailable = true)
        val v = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), fakeUrnetworkConfigStoreWithJwt(), idleTunnel())
        advanceUntilIdle()
        assertIs<UrnetworkSettingsUiState.Ready>(awaitReadyState(v))
        v.selectLocation(locB)
        runCurrent()
        val after = awaitReadyState(v)
        assertIs<UrnetworkSettingsUiState.Ready>(after)
        assertEquals(locB, after.selectedLocation)
    }

    @Test
    fun `selectLocation persists countryCode in engine configStore for backup and next start`() = runTest {
        val store = fakeUrnetworkConfigStoreWithJwt()
        val bridge = FakeUrnetworkBridge(deviceAvailable = true)
        val v = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, idleTunnel())
        advanceUntilIdle()
        v.selectLocation(FakeLocationToken("DE"))
        advanceUntilIdle()
        assertEquals("DE", store.selectedLocation().first().countryCode)
    }

    @Test
    fun `settings screen shows stored country before SDK selectedLocation is available`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byClientJwt = "test-jwt",
                selectedLocation = UrnetworkLocationSelection(countryCode = "DE", region = null, city = null),
                cachedCountries = listOf(UrnetworkCachedLocation(name = "Germany", countryCode = "DE")),
            ),
        )
        val bridge = FakeUrnetworkBridge(deviceAvailable = true, initialLocation = null)
        val v = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, idleTunnel())
        advanceUntilIdle()
        val state = assertIs<UrnetworkSettingsUiState.Ready>(awaitReadyState(v))
        assertEquals("DE", state.selectedLocation?.countryCode)
    }

    @Test
    fun `settings screen falls back to stored country when SDK selectedLocation is best available token`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byClientJwt = "test-jwt",
                selectedLocation = UrnetworkLocationSelection(countryCode = "DE", region = null, city = null),
                cachedCountries = listOf(UrnetworkCachedLocation(name = "Germany", countryCode = "DE")),
            ),
        )
        val bridge = FakeUrnetworkBridge(
            deviceAvailable = true,
            initialLocation = FakeLocationToken(countryCode = null, bestAvailable = true),
        )
        val v = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, idleTunnel())
        advanceUntilIdle()
        val state = assertIs<UrnetworkSettingsUiState.Ready>(awaitReadyState(v))
        assertEquals("DE", state.selectedLocation?.countryCode)
    }

    @Test
    fun `settings screen observes config store update after ViewModel creation`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(byClientJwt = "test-jwt"),
        )
        val bridge = FakeUrnetworkBridge(deviceAvailable = true, initialLocation = null)
        val v = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, idleTunnel())
        advanceUntilIdle()
        store.update {
            it.copy(
                selectedLocation = UrnetworkLocationSelection(countryCode = "DE", region = null, city = null),
                cachedCountries = listOf(UrnetworkCachedLocation(name = "Germany", countryCode = "DE")),
            )
        }
        advanceUntilIdle()
        val state = assertIs<UrnetworkSettingsUiState.Ready>(awaitReadyState(v))
        assertEquals("DE", state.selectedLocation?.countryCode)
    }

    @Test
    fun `selectedLocationFromStore synthesizes fallback token when SDK has no exact match`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byClientJwt = "test-jwt",
                selectedLocation = UrnetworkLocationSelection(
                    countryCode = "DE",
                    region = "Bavaria",
                    city = "Munich",
                ),
            ),
        )
        val bridge = FakeUrnetworkBridge(deviceAvailable = true, initialLocation = null)
        val v = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, idleTunnel())
        advanceUntilIdle()

        val ready = awaitReadyState(v)
        assertEquals("DE", ready.selectedLocation?.countryCode)
        assertEquals("Bavaria", ready.selectedLocation?.region)
        assertEquals("Munich", ready.selectedLocation?.city)
    }

    @Test
    fun `selectLocation null chooses best available when engine is active`() = runTest {
        val bridge = FakeUrnetworkBridge(connected = true, initialLocation = FakeLocationToken("DE"))
        val store = fakeUrnetworkConfigStoreWithJwt()
        val v = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, activeTunnel())
        advanceUntilIdle()

        v.selectLocation(null)
        advanceUntilIdle()

        assertEquals(1, bridge.connectBestAvailableCallCount.get())
        assertEquals(null, store.selectedLocation().first().countryCode)
    }

    @Test
    fun `selectLocation custom token uses preferred location reconnect path`() = runTest {
        val custom = UrnetworkCachedLocation(name = "Munich", countryCode = "DE", region = "Bavaria", city = "Munich")
        val bridge = FakeUrnetworkBridge(connected = true, initialLocation = FakeLocationToken("US"))
        val store = fakeUrnetworkConfigStoreWithJwt()
        val v = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, activeTunnel())
        advanceUntilIdle()

        v.selectLocation(custom)
        advanceUntilIdle()

        assertEquals(0, bridge.connectToCallCount.get())
        assertEquals(1, bridge.connectPreferredLocationCallCount.get())
        assertEquals("DE", bridge.lastPreferredLocation?.countryCode)
        assertEquals("Bavaria", bridge.lastPreferredLocation?.region)
        assertEquals("Munich", bridge.lastPreferredLocation?.city)
    }

    @Test
    fun `stored region and city resolve to exact cached location`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byClientJwt = "test-jwt",
                selectedLocation = UrnetworkLocationSelection(
                    countryCode = "DE",
                    region = "Bavaria",
                    city = "Munich",
                ),
                cachedCountries = listOf(UrnetworkCachedLocation(name = "Germany", countryCode = "DE")),
                cachedRegions = listOf(
                    UrnetworkCachedLocation(name = "Bavaria", countryCode = "DE", region = "Bavaria"),
                ),
                cachedCities = listOf(
                    UrnetworkCachedLocation(
                        name = "Munich",
                        countryCode = "DE",
                        region = "Bavaria",
                        city = "Munich",
                    ),
                ),
            ),
        )
        val v = UrnetworkLocationsViewModel(
            FakeUrnetworkBridge(deviceAvailable = true, initialLocation = null),
            FakeSettingsRepo(),
            store,
            idleTunnel(),
        )
        advanceUntilIdle()

        val state = assertIs<UrnetworkSettingsUiState.Ready>(awaitReadyState(v))
        assertEquals("Bavaria", state.selectedLocation?.region)
        assertEquals("Munich", state.selectedLocation?.city)
    }

    @Test
    fun `ready config update keeps current sdk selected location`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                byClientJwt = "test-jwt",
                cachedCountries = listOf(UrnetworkCachedLocation(name = "Germany", countryCode = "DE")),
            ),
        )
        val v = UrnetworkLocationsViewModel(
            FakeUrnetworkBridge(deviceAvailable = true, initialLocation = FakeLocationToken("US")),
            FakeSettingsRepo(),
            store,
            idleTunnel(),
        )
        advanceUntilIdle()
        assertEquals("US", awaitReadyState(v).selectedLocation?.countryCode)

        store.update {
            it.copy(
                selectedLocation = UrnetworkLocationSelection(countryCode = "DE", region = null, city = null),
                cachedCountries = listOf(UrnetworkCachedLocation(name = "Germany", countryCode = "DE")),
            )
        }
        advanceUntilIdle()

        assertEquals("US", awaitReadyState(v).selectedLocation?.countryCode)
    }

    @Test
    fun `switching indicator clears when peers appear before timeout`() = runTest {
        val bridge = FakeUrnetworkBridge(
            connected = true,
            initialLocation = FakeLocationToken("US"),
            peerCountValue = 1,
        )
        val v = vm(bridge = bridge, tunnel = activeTunnel())
        runCurrent()

        v.selectLocation(FakeLocationToken("DE"))
        runCurrent()

        assertEquals(true, v.switchingCountry.value)
        advanceTimeBy(1_600L)
        runCurrent()
        assertEquals(false, v.switchingCountry.value)
        assertTrue(bridge.peerCountCallCount.get() > 0)
    }
}
