package ru.ozero.app.ui.settings

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsSelectionStateTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun selectionTracksConfirmedStateAndDispatchesTheChosenOption() {
        val state = mutableStateOf(SettingsModel.DEFAULT.copy(manualEngine = null, trafficMode = TrafficMode.TUN))
        val trafficRequests = mutableListOf<TrafficMode>()
        val engineRequests = mutableListOf<EngineId?>()
        val engines = EngineId.entries.filterNot { it == EngineId.MASQUE }
        composeRule.setContent {
            OzeroTheme {
                SettingsScreenContent(
                    state = SettingsUiState.Content(state.value),
                    onBack = {},
                    onIpv6Toggle = {},
                    onAutoStartToggle = {},
                    onManualEngineSelect = { engineRequests += it },
                    onTrafficModeSelect = { trafficRequests += it },
                )
            }
        }

        fun assertSelections(traffic: TrafficMode, engine: EngineId?) {
            listOf(
                TrafficMode.TUN to SettingsTestTags.TRAFFIC_MODE_TUN,
                TrafficMode.PROXY to SettingsTestTags.TRAFFIC_MODE_PROXY,
            )
                .forEach { (mode, tag) ->
                    val node = row(tag)
                    if (mode == traffic) node.assertIsSelected() else node.assertIsNotSelected()
                }
            val auto = row(SettingsTestTags.MANUAL_ENGINE_AUTO)
            if (engine == null) auto.assertIsSelected() else auto.assertIsNotSelected()
            engines.forEach { option ->
                val node = row(SettingsTestTags.MANUAL_ENGINE_PREFIX + option.name)
                if (option == engine) node.assertIsSelected() else node.assertIsNotSelected()
            }
        }

        assertSelections(TrafficMode.TUN, null)
        row(SettingsTestTags.TRAFFIC_MODE_PROXY).performClick()
        assertEquals(listOf(TrafficMode.PROXY), trafficRequests)
        assertSelections(TrafficMode.TUN, null)
        composeRule.runOnIdle { state.value = state.value.copy(trafficMode = TrafficMode.PROXY) }
        assertSelections(TrafficMode.PROXY, null)
        row(SettingsTestTags.TRAFFIC_MODE_TUN).performClick()
        assertEquals(listOf(TrafficMode.PROXY, TrafficMode.TUN), trafficRequests)
        composeRule.runOnIdle { state.value = state.value.copy(trafficMode = TrafficMode.TUN) }

        engines.forEach { engine ->
            val previous = state.value.manualEngine
            row(SettingsTestTags.MANUAL_ENGINE_PREFIX + engine.name).performClick()
            assertEquals(engine, engineRequests.last())
            assertSelections(TrafficMode.TUN, previous)
            composeRule.runOnIdle { state.value = state.value.copy(manualEngine = engine) }
            assertSelections(TrafficMode.TUN, engine)
        }
        row(SettingsTestTags.MANUAL_ENGINE_AUTO).performClick()
        assertEquals(engines + listOf(null), engineRequests)
        assertSelections(TrafficMode.TUN, engines.last())
        composeRule.runOnIdle { state.value = state.value.copy(manualEngine = null) }
        assertSelections(TrafficMode.TUN, null)
    }

    private fun row(tag: String): SemanticsNodeInteraction {
        composeRule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(tag))
        return composeRule.onNodeWithTag(tag)
    }
}
