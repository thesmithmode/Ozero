package ru.ozero.app

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.IpInfoState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.IpProbeRoute
import ru.ozero.enginescore.settings.SettingsModel
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame

@OptIn(ExperimentalCoroutinesApi::class)
class MainHomeLocationRefreshRecoveryTest : MainViewModelFixture() {
    @Test
    fun `recreated home keeps the same location owner while a manual refresh retries across the periodic tick`() =
        runTest {
            viewModel.viewModelScope.cancel()
            runCurrent()
            settingsRepository.emit(SettingsModel.DEFAULT.copy(manualEngine = EngineId.URNETWORK))
            tunnelController.onProbing(EngineId.URNETWORK)
            tunnelController.onConnecting(EngineId.URNETWORK)
            tunnelController.onEngineStarted(EngineId.URNETWORK, 0)
            val session = assertNotNull(tunnelController.connectedSession.value)
            var country: String? = "US"
            var reads = 0
            val plugin = FakeEnginePlugin(EngineId.URNETWORK, route = {
                reads++
                country?.let { IpProbeRoute.StaticLocation("Country", it) }
                    ?: IpProbeRoute.Unavailable("Location pending")
            })
            val reopened = newViewModel(plugins = setOf(plugin))
            backgroundScope.launch { reopened.ipInfo.collect {} }
            try {
                runCurrent()
                assertEquals(EngineId.URNETWORK, reopened.manualEngine.value)
                advanceTimeBy(600)
                runCurrent()
                assertEquals("US", assertIs<IpInfoState.Loaded>(reopened.ipInfo.value).info.countryCode)
                assertEquals(1, reads)

                advanceTimeBy(2_900)
                runCurrent()
                country = null
                reopened.refreshIpInfo()
                runCurrent()
                assertIs<IpInfoState.Loading>(reopened.ipInfo.value)
                assertEquals(2, reads)

                // The ordinary four-second location tick must not compete with the active retry.
                advanceTimeBy(500)
                runCurrent()
                assertEquals(2, reads)
                assertIs<IpInfoState.Loading>(reopened.ipInfo.value)

                country = "DE"
                advanceTimeBy(1_000)
                runCurrent()
                assertEquals("DE", assertIs<IpInfoState.Loaded>(reopened.ipInfo.value).info.countryCode)
                assertEquals(3, reads)

                country = "FR"
                advanceTimeBy(3_000)
                runCurrent()
                assertEquals("FR", assertIs<IpInfoState.Loaded>(reopened.ipInfo.value).info.countryCode)
                assertEquals(4, reads)
                assertSame(session, tunnelController.connectedSession.value)
                assertEquals(0, ipInfoProvider.calls)
            } finally {
                reopened.viewModelScope.cancel()
                runCurrent()
            }
        }
}
