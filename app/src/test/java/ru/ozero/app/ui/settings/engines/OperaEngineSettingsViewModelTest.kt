package ru.ozero.app.ui.settings.engines

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.engineopera.OperaProxyServer
import ru.ozero.engineopera.OperaProxyServerCatalog
import ru.ozero.engineopera.OperaRegion
import kotlin.test.assertEquals

class OperaEngineSettingsViewModelTest {
    @Test
    fun selectingAnAlreadyListedRegionKeepsTheCompletedCatalog() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repo = mockk<SettingsRepository>()
            val state = MutableStateFlow(SettingsModel.DEFAULT.copy(operaRegion = "EU"))
            every { repo.settings } returns state
            coEvery { repo.setOperaRegion("AM") } coAnswers { state.value = state.value.copy(operaRegion = "AM") }
            val catalog = mockk<OperaProxyServerCatalog>()
            val server = OperaProxyServer("US", "United States", "one.example", "192.0.2.1", 443, 12L)
            coEvery { catalog.list(OperaRegion.AM) } returns listOf(server)
            val model = OperaEngineSettingsViewModel(repo, catalog)
            model.checkServers("AM")
            advanceUntilIdle()

            model.selectRegion("AM")
            advanceUntilIdle()

            assertEquals("AM", model.settings.value.operaRegion)
            assertEquals(listOf(server), model.servers.value.servers)
            coVerify(exactly = 1) { catalog.list(OperaRegion.AM) }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `settings follow repository and persist user choices`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val repo = mockk<SettingsRepository>()
            val state = MutableStateFlow(SettingsModel.DEFAULT)
            every { repo.settings } returns state
            coEvery { repo.setOperaRegion(any()) } coAnswers {
                state.value = state.value.copy(operaRegion = firstArg())
            }
            coEvery { repo.setOperaSelection(any()) } coAnswers {
                state.value = state.value.copy(operaSelection = firstArg())
            }
            coEvery { repo.setOperaAutoEnabled(any()) } returns Unit
            coEvery { repo.setOperaServerAddress(any()) } coAnswers {
                state.value = state.value.copy(operaServerAddress = firstArg())
            }
            val model = OperaEngineSettingsViewModel(repo, mockk<OperaProxyServerCatalog>(relaxed = true))
            advanceUntilIdle()
            assertEquals("EU", model.settings.value.operaRegion)
            model.selectRegion("AM")
            model.selectServer("random")
            model.setAutoEnabled(true)
            advanceUntilIdle()
            coVerify(exactly = 1) { repo.setOperaRegion("AM") }
            coVerify(exactly = 1) { repo.setOperaSelection("random") }
            coVerify(exactly = 1) { repo.setOperaAutoEnabled(true) }
            assertEquals("AM", model.settings.value.operaRegion)
            assertEquals("random", model.settings.value.operaSelection)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
