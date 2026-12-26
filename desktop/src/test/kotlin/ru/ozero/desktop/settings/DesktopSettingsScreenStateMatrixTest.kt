package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsScreenStateMatrixTest {
    @Test
    fun `FPTN screen gates import connect and disconnect actions for every controller state`() = runComposeUiTest {
        val server = FptnDesktopServer("primary", "vpn.example", 443, "fingerprint", "US")
        var state by mutableStateOf(DesktopVpnController.State.STOPPED)
        var pending by mutableStateOf(false)
        val actions = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 700.dp)) {
                    FptnDesktopSettingsScreen(
                        servers = listOf(server),
                        selectedServer = server,
                        sniEditorState = FptnSniEditorUiState(DEFAULT_FPTN_SNI_DOMAIN, DEFAULT_FPTN_SNI_DOMAIN, null),
                        sniEditorActions = FptnSniEditorUiActions({}, {}, {}),
                        state = state,
                        operationPending = pending,
                        failure = null,
                        onSelectServer = { actions += "select" },
                    )
                }
            }
        }

        val cases = listOf(
            Triple(DesktopVpnController.State.STOPPED, false, "Подключить FPTN" to true),
            Triple(DesktopVpnController.State.STARTING, false, "Подключить FPTN" to false),
            Triple(
                DesktopVpnController.State.ACTIVE_UNVERIFIED,
                false,
                "Проверка подключения…" to true,
            ),
            Triple(DesktopVpnController.State.VERIFIED, false, "Отключить FPTN" to true),
            Triple(DesktopVpnController.State.STOPPING, false, "Подключить FPTN" to false),
            Triple(DesktopVpnController.State.FAILED, false, "Отключить FPTN" to true),
            Triple(DesktopVpnController.State.STOPPED, true, "Подождите…" to false),
            Triple(DesktopVpnController.State.ACTIVE_UNVERIFIED, true, "Подождите…" to false),
            Triple(DesktopVpnController.State.FAILED, true, "Подождите…" to false),
        )

        cases.forEach { (nextState, isPending, _) ->
            runOnIdle {
                state = nextState
                pending = isPending
            }
            waitForIdle()

            onNodeWithText("Подключить FPTN").assertDoesNotExist()
            onNodeWithText("Отключить FPTN").assertDoesNotExist()
            val selectionEnabled = nextState == DesktopVpnController.State.STOPPED && !isPending
            onNodeWithText(server.name).performScrollTo().assertIsDisplayed()
            if (selectionEnabled) {
                onNodeWithTag("fptn_server_list").performScrollTo().performClick()
                onNodeWithTag("fptn_server_${FptnDesktopServerSelection.serverId(server)}").performClick()
                assertEquals("select", actions.last())
                onNodeWithTag("fptn_token_edit").assertIsEnabled()
            } else {
                onNodeWithTag("fptn_server_list").assertHasNoClickAction()
                onNodeWithTag("fptn_token_edit").assertIsNotEnabled()
            }
        }
    }

    @Test
    fun `URnetwork screen presents every connection state and hides details from failures`() = runComposeUiTest {
        var state by mutableStateOf(UrnetworkDesktopConnection.State.STOPPED)
        setContent {
            OzeroDesktopTheme {
                UrnetworkDesktopSettingsScreen(
                    termsAccepted = true,
                    connection = UrnetworkDesktopConnection.Snapshot(
                        state,
                        if (state == UrnetworkDesktopConnection.State.FAILED) "private runtime detail" else null,
                    ),
                    runtimeSupported = true,
                    onAcceptTerms = { error("Terms are already accepted") },
                )
            }
        }

        UrnetworkDesktopConnection.State.entries.forEach { nextState ->
            runOnIdle { state = nextState }
            waitForIdle()
            if (nextState == UrnetworkDesktopConnection.State.FAILED) {
                onNodeWithTag("urnetwork_desktop_settings").performScrollToNode(hasTestTag("urnetwork_runtime_card"))
                onNodeWithText("Ошибка. Подробности смотрите в журнале.").assertIsDisplayed()
            } else {
                onNodeWithTag("urnetwork_runtime_card").assertDoesNotExist()
            }
            onNodeWithText("private runtime detail").assertDoesNotExist()
        }
        onNodeWithTag("urnetwork_desktop_settings").performScrollToNode(hasTestTag("urnetwork_terms_card"))
        onNodeWithText("Условия подтверждены.").assertIsDisplayed()
        onNodeWithText("Просмотреть и принять").assertDoesNotExist()
    }
}
