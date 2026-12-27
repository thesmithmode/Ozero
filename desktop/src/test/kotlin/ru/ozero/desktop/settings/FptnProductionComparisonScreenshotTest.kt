package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.saveComparisonScreenshot
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

@OptIn(ExperimentalTestApi::class)
class FptnProductionComparisonScreenshotTest {
    @Test
    fun serverPickerUsesProductionRouteAndActions() = runComposeUiTest {
        val servers = listOf(
            FptnDesktopServer("North", "north.example", 443, "north", "DE"),
            FptnDesktopServer("South", "south.example", 443, "south", "US"),
        )
        val selected = mutableStateOf<FptnDesktopServer?>(null)
        val automatic = mutableStateOf(true)
        val events = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(360.dp, 720.dp).testTag("fptn-production-route")) {
                    FptnDesktopSettingsScreen(
                        servers = servers, selectedServer = selected.value,
                        sniEditorState = FptnSniEditorUiState(DEFAULT_FPTN_SNI_DOMAIN, DEFAULT_FPTN_SNI_DOMAIN, null),
                        sniEditorActions = FptnSniEditorUiActions({}, {}, {}),
                        state = State.STOPPED, operationPending = false, failure = null,
                        savedToken = "token", onBack = {},
                        tokenActions = FptnTokenActions(autoSelect = automatic.value, selectAuto = {
                            events += "auto"
                            automatic.value = true
                        }),
                        onSelectServer = {
                            events += it.name
                            selected.value = it
                            automatic.value = false
                        },
                    )
                }
            }
        }
        onNodeWithTag("fptn_server_list").performScrollTo()
        saveComparisonScreenshot(onNodeWithTag("fptn-production-route"), "fptn-servers-shared-360.png")
        onNodeWithTag("fptn_server_list").performClick()
        onNodeWithTag("fptn_server_auto").assertIsSelected()
        val south = "fptn_server_${FptnDesktopServerSelection.serverId(servers[1])}"
        onNodeWithTag(south).assertIsNotSelected()
        onNodeWithTag(south).performClick()
        saveComparisonScreenshot(onNodeWithTag("fptn-production-route"), "fptn-production-south-360.png")
        onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        onNodeWithTag(south).assertIsSelected()
        onNodeWithTag("fptn_server_auto").assertIsNotSelected()
        onNodeWithTag("fptn_server_auto").performClick()
        assertEquals(listOf("South", "auto"), events)
    }
}
