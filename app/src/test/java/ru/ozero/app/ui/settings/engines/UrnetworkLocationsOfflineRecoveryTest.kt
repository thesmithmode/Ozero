package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkCachedLocation
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkLocationsOfflineRecoveryTest {
    @Test
    fun disconnectRestoresCachedLocationsAfterUnavailableRefresh() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val tunnel = activeTunnel()
        var available = true
        val bridge = object : UrnetworkSdkBridge by FakeUrnetworkBridge() {
            override fun isDeviceAvailable() = available
        }
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(cachedCountries = listOf(UrnetworkCachedLocation("Germany", "DE"))),
        )
        val model = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, tunnel)
        try {
            runCurrent()
            val ready = assertIs<UrnetworkSettingsUiState.Ready>(model.uiState.value)
            assertEquals("Germany", ready.countries.single().name)
            available = false
            model.refresh()
            assertIs<UrnetworkSettingsUiState.NotConnected>(model.uiState.value)
            tunnel.onDisconnecting()
            runCurrent()
            val restored = assertIs<UrnetworkSettingsUiState.Ready>(model.uiState.value)
            assertEquals("Germany", restored.countries.single().name)
            assertTrue(restored.providePaused)
        } finally {
            model.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }
}
