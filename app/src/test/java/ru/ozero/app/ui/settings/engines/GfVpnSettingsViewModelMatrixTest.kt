package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.SettingsModel
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GfVpnSettingsViewModelMatrixTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `settings flow follows repository and editable tracks idle versus active tunnel`() = runTest {
        val cases = listOf(
            "idle" to idleTunnel(),
            "connecting" to activeTunnel(),
        )

        cases.forEach { (name, tunnel) ->
            val repo = FakeSettingsRepo()
            val viewModel = GfVpnSettingsViewModel(repo, tunnel)
            advanceUntilIdle()

            assertEquals(
                SettingsModel.DEFAULT.gfVpnOptions,
                viewModel.settings.value.gfVpnOptions,
                "$name initial settings",
            )
            assertEquals(name == "idle", viewModel.editable.value, "$name editable state")

            if (name == "idle") {
                val next = GfVpnOptions.DEFAULT.copy(serverSelection = "performance", bypassLocalServices = true)
                viewModel.updateOptions { next }
                advanceUntilIdle()
                assertEquals(
                    next,
                    viewModel.settings.value.gfVpnOptions,
                    "idle StateFlow must reflect persisted options",
                )
            }
        }
    }

    @Test
    fun `option update matrix persists transformed options only while tunnel is idle`() = runTest {
        val idleRepo = FakeSettingsRepo()
        val idleViewModel = GfVpnSettingsViewModel(idleRepo, idleTunnel())
        advanceUntilIdle()

        val transforms: List<Pair<String, (GfVpnOptions) -> GfVpnOptions>> = listOf(
            "server mode" to { it.copy(serverSelection = "reliability") },
            "transport" to { it.copy(transport = "H2") },
            "cached nodes and local bypass" to { it.copy(cachedNodes = false, bypassLocalServices = true) },
        )
        var expected = GfVpnOptions.DEFAULT
        transforms.forEach { (label, transform) ->
            idleViewModel.updateOptions(transform)
            expected = transform(expected)
            advanceUntilIdle()
            assertEquals(expected, idleRepo.settings.first().gfVpnOptions, "$label should be persisted")
            assertEquals(expected, idleRepo.gfVpnOptionsUpdates.last(), "$label should receive the current options")
        }
        assertEquals(transforms.size, idleRepo.gfVpnOptionsUpdates.size)

        val activeRepo = FakeSettingsRepo()
        val activeViewModel = GfVpnSettingsViewModel(activeRepo, activeTunnel())
        advanceUntilIdle()
        val original = activeRepo.settings.first().gfVpnOptions
        activeViewModel.updateOptions { it.copy(serverSelection = "performance", autoUpdate = false) }
        advanceUntilIdle()

        assertTrue(activeRepo.gfVpnOptionsUpdates.isEmpty(), "active tunnel must not call updateGfVpnOptions")
        assertEquals(
            original,
            activeRepo.settings.first().gfVpnOptions,
            "active tunnel must leave repository unchanged",
        )
        assertFalse(activeViewModel.editable.value)
    }
}
