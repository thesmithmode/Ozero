package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.settings.ByeDpiEditorSettingsRepository
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkCachedLocation
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkLocationSelection
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsDraftAndCacheTransitionsTest {
    private val dispatcher = StandardTestDispatcher()
    private val models = mutableListOf<ViewModel>()
    private val city = UrnetworkCachedLocation("Nice", "FR", "PACA", "Nice")
    private val selection = UrnetworkLocationSelection("fr", "PACA", "Nice")
    private val store = InMemoryUrnetworkConfigStore(UrnetworkConfig(walletOverride = "test"))
    private val bridge = FakeUrnetworkBridge()
    private fun locations() = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, idleTunnel())
        .also { models.add(it) }

    private fun UrnetworkLocationsViewModel.ready() = assertIs<UrnetworkSettingsUiState.Ready>(uiState.value)

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun cleanup() {
        models.forEach { it.viewModelScope.cancel() }
        Dispatchers.resetMain()
    }

    @Test
    fun editsBeforeFirstEmissionDoNotPersistAndResetRemainsAvailable() = runTest(dispatcher) {
        val changes = MutableSharedFlow<SettingsModel>()
        val repository = mockk<ByeDpiEditorSettingsRepository>(relaxUnitFun = true) {
            every { settings } returns changes
        }
        val model = ByeDpiEngineSettingsViewModel(repository).also { models.add(it) }
        model.onArgsChange("-K")
        model.onDnsChange("192.0.2.1")
        model.onDnsPreset(listOf("192.0.2.2"))
        model.onToggleUiMode(false)
        model.onUiSettingsChange(ByeDpiUiSettings.DEFAULT.copy(splitPosition = 9))
        model.onSave()
        advanceUntilIdle()
        coVerify(exactly = 0) { repository.updateByeDpiEditorSettings(any()) }
        model.onResetToDefault()
        advanceUntilIdle()
        coVerify(exactly = 1) {
            repository.updateByeDpiEditorSettings(
                ByeDpiEditorSettingsRepository.Update(
                    args = null, defaultAccepted = true, uiSettings = ByeDpiUiSettings.DEFAULT,
                ),
            )
        }
        assertEquals(ByeDpiSettingsUiState.Loading, model.uiState.value)
        changes.emit(SettingsModel(byedpiWinningArgs = "  "))
        runCurrent()
        val content = assertIs<ByeDpiSettingsUiState.Content>(model.uiState.value)
        assertTrue(content.usingDefault)
        assertFalse(content.dirty)
        assertEquals("", content.dnsText)
    }

    @Test
    fun upstreamChangesPreserveLocalDraftUntilTheSameValuesAreAcknowledged() = runTest(dispatcher) {
        val changes = MutableSharedFlow<SettingsModel>(replay = 1)
        val initial = SettingsModel(byedpiUseUiMode = false, byedpiWinningArgs = "-K")
        changes.emit(initial)
        val repository = mockk<ByeDpiEditorSettingsRepository>(relaxUnitFun = true) {
            every { settings } returns changes
        }
        val model = ByeDpiEngineSettingsViewModel(repository).also { models.add(it) }
        runCurrent()
        val next = initial.byedpiUiSettings.copy(splitPosition = 9)
        model.onUiSettingsChange(next)
        model.onDnsChange("192.0.2.9")
        model.onToggleUiMode(true)
        changes.emit(initial.copy(byedpiWinningArgs = null, customDnsServers = listOf("192.0.2.5")))
        runCurrent()
        val content = assertIs<ByeDpiSettingsUiState.Content>(model.uiState.value)
        assertEquals(content.defaultArgs, content.args)
        assertEquals("192.0.2.9", content.dnsText)
        assertEquals("192.0.2.5", content.savedDnsText)
        assertEquals(next, content.uiSettings)
        assertTrue(content.useUiMode)
        assertTrue(content.dirty)
        model.onSave()
        runCurrent()
        coVerify(exactly = 1) {
            repository.updateByeDpiEditorSettings(
                ByeDpiEditorSettingsRepository.Update(
                    args = null, defaultAccepted = true, dnsServers = listOf("192.0.2.9"),
                    useUiMode = true, uiSettings = next,
                ),
            )
        }
        changes.emit(
            SettingsModel(byedpiUseUiMode = true, byedpiUiSettings = next, customDnsServers = listOf("192.0.2.9")),
        )
        runCurrent()
        assertFalse(assertIs<ByeDpiSettingsUiState.Content>(model.uiState.value).dirty)
    }

    @Test
    fun lateBestMatchesRecoverDisconnectedStateAndExactCityBeatsPartialMatches() = runTest(dispatcher) {
        val model = locations()
        advanceUntilIdle()
        assertIs<UrnetworkSettingsUiState.NotConnected>(model.uiState.value)
        model.setSearchQuery("ni")
        model.refresh()
        val candidates = listOf(
            city.copy(countryCode = null),
            city.copy(countryCode = "ES"),
            city.copy(region = "elsewhere"),
            city.copy(city = "Cannes"),
            city,
        )
        store.inject { it.copy(cachedBestMatches = candidates, selectedLocation = selection) }
        advanceUntilIdle()
        assertEquals(city, model.ready().selectedLocation)
        assertEquals(candidates, model.ready().bestMatches.map { it.location })
        model.refresh()
        model.setProvidePaused(true)
        assertEquals(candidates.size, model.ready().bestMatches.size)
        model.refresh()
        model.selectLocation(city)
        assertEquals(candidates.size, model.ready().bestMatches.size)
        advanceUntilIdle()
        store.inject { it.copy(cachedBestMatches = emptyList()) }
        advanceUntilIdle()
        assertIs<UrnetworkSettingsUiState.NotConnected>(model.uiState.value)
    }

    @Test
    fun emptyCacheOnlyRetainsAnExplicitlyPausedEmptyStateUntilLocationsReturn() = runTest(dispatcher) {
        val model = locations()
        advanceUntilIdle()
        model.setProvidePaused(true)
        store.inject { it.copy(selectedLocation = selection) }
        advanceUntilIdle()
        assertTrue(model.ready().providePaused)
        assertEquals("Nice", model.ready().selectedLocation?.city)
        model.setProvidePaused(false)
        store.inject { it.copy(selectedLocation = UrnetworkLocationSelection.EMPTY) }
        advanceUntilIdle()
        assertIs<UrnetworkSettingsUiState.NotConnected>(model.uiState.value)
        store.inject { it.copy(cachedRegions = listOf(city)) }
        advanceUntilIdle()
        assertEquals(city, model.ready().regions.single().location)
        assertNull(model.ready().selectedLocation)
        store.inject { it.copy(cachedRegions = emptyList(), cachedCities = listOf(city), selectedLocation = selection) }
        advanceUntilIdle()
        assertEquals(city, model.ready().cities.single().location)
        assertEquals(city, model.ready().selectedLocation)
        store.inject { it.copy(cachedCities = emptyList()) }
        advanceUntilIdle()
        assertIs<UrnetworkSettingsUiState.NotConnected>(model.uiState.value)
    }
}
