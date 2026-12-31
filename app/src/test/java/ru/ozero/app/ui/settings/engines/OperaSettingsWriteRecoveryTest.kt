package ru.ozero.app.ui.settings.engines

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test
import ru.ozero.engineopera.OperaProxyServerCatalog
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import java.io.IOException
import kotlin.test.assertEquals

class OperaSettingsWriteRecoveryTest {
    @Test
    fun `failed region write keeps committed settings and can be retried`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val settings = MutableStateFlow(
                SettingsModel.DEFAULT.copy(operaServerAddress = "old.example,192.0.2.1:443"),
            )
            val repository = mockk<SettingsRepository>()
            every { repository.settings } returns settings
            var fail = true
            coEvery { repository.setOperaRegion("AS") } coAnswers {
                if (fail) throw IOException("disk")
                settings.value = settings.value.copy(operaRegion = "AS", operaServerAddress = null)
            }
            val model = OperaEngineSettingsViewModel(repository, OperaProxyServerCatalog { emptyList() })
            model.selectRegion("AS")
            advanceUntilIdle()
            assertEquals("EU", settings.value.operaRegion)
            assertEquals("old.example,192.0.2.1:443", settings.value.operaServerAddress)
            fail = false
            model.selectRegion("AS")
            advanceUntilIdle()
            assertEquals("AS", settings.value.operaRegion)
            assertEquals(null, settings.value.operaServerAddress)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
