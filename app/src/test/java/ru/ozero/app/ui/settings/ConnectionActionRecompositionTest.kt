package ru.ozero.app.ui.settings

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConnectionActionRecompositionTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun actionsFollowTheCurrentTransportAndOwnerWhileSelectionTracksConfirmedSettings() {
        val model = mutableStateOf(
            SettingsModel.DEFAULT.copy(
                appMode = AppMode.EXPERT,
                manualEngine = null,
                warpTransport = EngineId.WARP,
                trafficMode = TrafficMode.TUN,
            ),
        )
        val generation = mutableStateOf(1)
        val engines = mutableListOf<Pair<Int, EngineId?>>()
        val modes = mutableListOf<Pair<Int, TrafficMode>>()
        rule.setContent {
            OzeroTheme {
                val owner = generation.value
                SettingsScreenContent(
                    state = SettingsUiState.Content(model.value),
                    onBack = {},
                    onIpv6Toggle = {},
                    onAutoStartToggle = {},
                    onManualEngineSelect = { engines += owner to it },
                    onTrafficModeSelect = { modes += owner to it },
                )
            }
        }

        val warp = SettingsTestTags.MANUAL_ENGINE_PREFIX + EngineId.WARP.name
        row(warp).performClick()
        row(SettingsTestTags.TRAFFIC_MODE_PROXY).performClick()
        row(SettingsTestTags.MANUAL_ENGINE_AUTO).assertIsSelected()
        row(SettingsTestTags.TRAFFIC_MODE_TUN).assertIsSelected()
        rule.runOnIdle { model.value = model.value.copy(warpTransport = EngineId.MASQUE) }
        row(warp).performClick()
        rule.runOnIdle { generation.value = 2 }
        row(warp).performClick()
        row(SettingsTestTags.TRAFFIC_MODE_PROXY).performClick()
        rule.runOnIdle {
            model.value = model.value.copy(manualEngine = EngineId.MASQUE, trafficMode = TrafficMode.PROXY)
        }
        row(warp).assertIsSelected()
        row(SettingsTestTags.TRAFFIC_MODE_PROXY).assertIsSelected()
        row(SettingsTestTags.MANUAL_ENGINE_AUTO).performClick()
        row(SettingsTestTags.TRAFFIC_MODE_TUN).performClick()

        assertEquals(
            listOf<Pair<Int, EngineId?>>(1 to EngineId.WARP, 1 to EngineId.MASQUE, 2 to EngineId.MASQUE, 2 to null),
            engines,
        )
        assertEquals(listOf(1 to TrafficMode.PROXY, 2 to TrafficMode.PROXY, 2 to TrafficMode.TUN), modes)
    }

    private fun row(tag: String) = rule.onNodeWithTag(tag).also {
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToNode(hasTestTag(tag))
    }
}
