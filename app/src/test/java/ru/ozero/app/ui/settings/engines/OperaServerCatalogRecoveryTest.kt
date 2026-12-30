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
import ru.ozero.engineopera.OperaProxyServer
import ru.ozero.engineopera.OperaProxyServerCatalog
import ru.ozero.engineopera.OperaRegion
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import kotlin.test.assertEquals

class OperaServerCatalogRecoveryTest {
    @Test
    fun `failed catalog can be retried and an invalid region does not erase the result`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repository = mockk<SettingsRepository>()
            every { repository.settings } returns MutableStateFlow(SettingsModel.DEFAULT)
            val catalog = mockk<OperaProxyServerCatalog>()
            val server = OperaProxyServer("US", "United States", "one.example", "192.0.2.1", 443, 12L)
            coEvery { catalog.list(OperaRegion.EU) } throws IllegalStateException("unavailable") andThen listOf(server)
            val model = OperaEngineSettingsViewModel(repository, catalog)

            model.checkServers("EU")
            advanceUntilIdle()
            assertEquals(
                OperaEngineSettingsViewModel.ServerListState(region = "EU", failed = true),
                model.servers.value,
            )

            model.checkServers("EU")
            advanceUntilIdle()
            val recovered = OperaEngineSettingsViewModel.ServerListState(region = "EU", servers = listOf(server))
            assertEquals(recovered, model.servers.value)

            model.checkServers("invalid")
            advanceUntilIdle()
            assertEquals(recovered, model.servers.value)
            coVerify(exactly = 2) { catalog.list(OperaRegion.EU) }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
