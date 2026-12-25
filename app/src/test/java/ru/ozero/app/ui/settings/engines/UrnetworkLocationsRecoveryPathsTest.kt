package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import com.bringyour.sdk.LocationsViewController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkCachedLocation
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkLocationsRecoveryPathsTest {
    private val dispatcher = StandardTestDispatcher()
    private val selected = UrnetworkCachedLocation("Munich", "DE", "Bavaria", "Munich")
    private val fake = FakeUrnetworkBridge()
    private var available = false
    private var opens = 0
    private var disconnectOnOpen = false
    private val bridge = object : UrnetworkSdkBridge by fake {
        override fun isDeviceAvailable() = available

        override fun openLocationsViewController(): LocationsViewController? {
            opens++
            if (disconnectOnOpen) available = false
            error("controller unavailable")
        }
    }
    private lateinit var vm: UrnetworkLocationsViewModel
    private fun ready() = assertIs<UrnetworkSettingsUiState.Ready>(vm.uiState.value)

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
        vm = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), fakeUrnetworkConfigStore(), idleTunnel())
    }

    @AfterEach
    fun cleanup() {
        vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun twoCharacterCodesOutsideTheLatinAlphabetCannotProduceFlags() = runTest(dispatcher) {
        val codes = listOf("A1", "!B", "AЖ", "éu", "de")
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(cachedCountries = codes.map { UrnetworkCachedLocation(it, it) }),
        )
        val model = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, idleTunnel())
        try {
            advanceUntilIdle()
            val countries = assertIs<UrnetworkSettingsUiState.Ready>(model.uiState.value).countries
            assertEquals(codes, countries.map { it.countryCode })
            assertTrue(countries.dropLast(1).all { it.flag.isEmpty() && it.nameRu.isEmpty() })
            assertEquals("🇩🇪", countries.last().flag)
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun missingOrBlankClientTokenNeverBootstrapsTheSdk() = runTest(dispatcher) {
        for (token in listOf(null, "", "   ")) {
            val bridge = FakeUrnetworkBridge(deviceAvailable = true)
            val store = InMemoryUrnetworkConfigStore(UrnetworkConfig(byClientJwt = token))
            val model = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, idleTunnel())
            try {
                advanceUntilIdle()
                assertEquals(0, bridge.initDeviceCallCount.get())
                assertIs<UrnetworkSettingsUiState.Ready>(model.uiState.value)
            } finally {
                model.viewModelScope.cancel()
            }
        }
    }

    @Test
    fun reconnectingWithinTheSameCountryDoesNotStartASwitchingIndicator() = runTest(dispatcher) {
        val active = FakeUrnetworkBridge(connected = true, initialLocation = FakeLocationToken("DE"))
        val model = UrnetworkLocationsViewModel(active, FakeSettingsRepo(), fakeUrnetworkConfigStore(), activeTunnel())
        try {
            advanceUntilIdle()
            model.selectLocation(selected)
            assertEquals(false, model.switchingCountry.value)
            assertEquals(1, active.connectPreferredLocationCallCount.get())
            assertEquals("Munich", active.lastPreferredLocation?.city)
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun delayedDeviceBootstrapRetainsPreviouslyRestoredCountries() = runTest(dispatcher) {
        val connected = object : UrnetworkSdkBridge by fake {
            override suspend fun initDeviceForLocations(byClientJwt: String, walletAddress: String): Boolean {
                kotlinx.coroutines.yield()
                return true
            }

            override fun isDeviceAvailable() = true

            override fun openLocationsViewController(): LocationsViewController? {
                opens++
                return null
            }
        }
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(byClientJwt = "test-jwt", cachedCountries = listOf(selected)),
        )
        val model = UrnetworkLocationsViewModel(connected, FakeSettingsRepo(), store, idleTunnel())
        try {
            advanceUntilIdle()
            val state = assertIs<UrnetworkSettingsUiState.Ready>(model.uiState.value)
            assertEquals("DE", state.countries.single().countryCode)
            assertTrue(state.providePaused)
            assertEquals(0, opens)
        } finally {
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun queuedRefreshRechecksAvailabilityAndControllerFailureKeepsOfflineSelection() = runTest(dispatcher) {
        advanceUntilIdle()
        available = true
        vm.refresh()
        available = false
        advanceUntilIdle()
        assertEquals(0, opens)
        assertIs<UrnetworkSettingsUiState.NotConnected>(vm.uiState.value)
        vm.selectLocation(selected)
        assertEquals(selected, ready().selectedLocation)
        advanceUntilIdle()
        available = true
        vm.setSearchQuery("mun")
        vm.refresh()
        advanceUntilIdle()
        assertEquals(1, opens)
        assertEquals("Munich", ready().selectedLocation?.city)
        disconnectOnOpen = true
        vm.refresh()
        advanceUntilIdle()
        assertEquals(2, opens)
        assertIs<UrnetworkSettingsUiState.NotConnected>(vm.uiState.value)
        vm.setSearchQuery("bavaria")
        assertEquals("Bavaria", ready().selectedLocation?.region)
    }

    @Test
    fun pauseBeforeBootstrapAndAfterDisconnectNeverCallsInactiveProvider() = runTest(dispatcher) {
        vm.setProvidePaused(true)
        assertTrue(ready().providePaused)
        advanceUntilIdle()
        vm.setSearchQuery("mun")
        vm.refresh()
        assertIs<UrnetworkSettingsUiState.NotConnected>(vm.uiState.value)
        vm.setProvidePaused(true)
        assertTrue(ready().providePaused)
        assertTrue(ready().bestMatches.isEmpty())
        assertEquals(0, fake.setProvidePausedCallCount.get())
        assertEquals(0, opens)
    }

    @Test
    fun loadingSelectionIsAppliedBeforeBootstrapAndRestoredByOfflineSearch() = runTest(dispatcher) {
        vm.selectLocation(selected)
        assertEquals(selected, ready().selectedLocation)
        assertEquals("Munich", fake.lastPreferredLocation?.city)
        advanceUntilIdle()
        vm.refresh()
        available = true
        vm.setSearchQuery("DE")
        assertEquals("DE", ready().selectedLocation?.countryCode)
        available = false
        vm.refresh()
        vm.selectLocation(selected)
        assertEquals(selected, ready().selectedLocation)
        assertTrue(ready().bestMatches.isEmpty())
    }
}
