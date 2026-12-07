package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.shared.routingui.RoutingPolicyModel
import ru.ozero.shared.routingui.SplitTunnelContentTags

@OptIn(ExperimentalTestApi::class)
class DesktopSplitTunnelScreenTest {
    @Test
    fun `mode descriptions remain visible in a narrow desktop window`() = runComposeUiTest {
        val allDescription = "Системный трафик направляется через VPN."
        val bypassLanDescription =
            "Трафик к локальным и специальным адресам идёт напрямую; публичный трафик — через VPN."
        val selectedMode = mutableStateOf(DesktopSplitTunnelMode.ALL)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 560.dp)) {
                    DesktopSplitTunnelScreen(
                        selectedMode = selectedMode.value,
                        onModeChange = { selectedMode.value = it },
                        routingPolicy = RoutingPolicyModel(),
                        routingMatchModes = emptyMap(),
                        availableEngineIds = listOf("warp"),
                        routingPolicyError = null,
                        onRoutingPolicyChange = {},
                        onRoutingMatchModesChange = {},
                        onImportRoutingPolicy = {},
                        onExportRoutingPolicy = {},
                    )
                }
            }
        }

        onNodeWithText("Режимы разделения трафика").assertExists()
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertExists()
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertTextEquals(allDescription)
        onAllNodesWithText(allDescription).assertCountEquals(1)
        onAllNodesWithText(bypassLanDescription).assertCountEquals(0)
        onNodeWithTag(SplitTunnelContentTags.MODE_SEGMENT_PREFIX + "bypass_lan").performClick()
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertExists()
        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertTextEquals(bypassLanDescription)
        onAllNodesWithText(allDescription).assertCountEquals(0)
        onAllNodesWithText(bypassLanDescription).assertCountEquals(1)
        onNodeWithText("Группы маршрутизации").assertExists()
    }

    @Test
    fun `mode description and errors remain readable at increased font scale`() = runComposeUiTest {
        val modeError = "Не удалось применить настройки маршрутизации"
        val screenError = "Проверьте конфигурацию сети"
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 1.8f)) {
                OzeroDesktopTheme {
                    Box(Modifier.size(460.dp, 560.dp)) {
                        DesktopSplitTunnelScreen(
                            selectedMode = DesktopSplitTunnelMode.ALL,
                            onModeChange = {},
                            routingPolicy = RoutingPolicyModel(),
                            routingMatchModes = emptyMap(),
                            availableEngineIds = listOf("warp"),
                            routingPolicyError = modeError,
                            onRoutingPolicyChange = {},
                            onRoutingMatchModesChange = {},
                            onImportRoutingPolicy = {},
                            onExportRoutingPolicy = {},
                            error = screenError,
                        )
                    }
                }
            }
        }

        onNodeWithTag(SplitTunnelContentTags.MODE_DESCRIPTION).assertTextEquals(
            "Системный трафик направляется через VPN.",
        )
        onNodeWithText(modeError).assertExists()
        onNodeWithText(screenError).assertExists()
        onNodeWithText("Группы маршрутизации").assertExists()
    }
}
