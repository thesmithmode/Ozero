package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.enginefptn.FptnConfig
import ru.ozero.enginefptn.InMemoryFptnConfigStore
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FptnEngineSettingsTokenRecoveryTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeEach
    fun setup() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun cleanup() {
        Dispatchers.resetMain()
    }

    @Test
    fun blankTokenClearsStaleServerForBothInconsistentSelectionModes() = runTest(dispatcher) {
        for (auto in listOf(false, true)) {
            val config = FptnConfig(token = "old", autoSelect = auto, selectedServerName = if (auto) "old" else null)
            val memory = InMemoryFptnConfigStore(config)
            val model = FptnEngineSettingsViewModel(memory)
            try {
                model.onTokenSave("   ")
                assertTrue(memory.snapshot.autoSelect)
                assertNull(memory.snapshot.selectedServerName)
                assertEquals(config.copy(token = "", autoSelect = true, selectedServerName = null), memory.snapshot)
            } finally {
                model.viewModelScope.cancel()
            }
        }
    }
}
