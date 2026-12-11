package ru.ozero.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class ByeDpiDesktopSettingsScreenMatrixTest {
    @Test
    fun `controller state matrix selects status and connect or cleanup callback`() = runComposeUiTest {
        var state by mutableStateOf(DesktopVpnController.State.STOPPED)
        var failure by mutableStateOf<String?>(null)
        val actions = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 900.dp)) {
                    ByeDpiDesktopSettingsScreen(
                        available = true,
                        unavailableReason = "runtime unavailable",
                        state = state,
                        failure = failure,
                        operationPending = false,
                        settings = DesktopByeDpiSettings(),
                        settingsError = null,
                        settingsEditable = true,
                        onSaveSettings = {},
                        onConnect = { actions += "connect" },
                        onDisconnect = { actions += "disconnect" },
                    )
                }
            }
        }

        val cases = listOf(
            DesktopVpnController.State.STOPPED to "Отключено",
            DesktopVpnController.State.STARTING to "Подключение…",
            DesktopVpnController.State.ACTIVE_UNVERIFIED to "Проверка подключения…",
            DesktopVpnController.State.VERIFIED to "Подключено",
            DesktopVpnController.State.STOPPING to "Отключение…",
            DesktopVpnController.State.FAILED to "Ошибка соединения",
        )
        cases.forEach { (nextState, expectedStatus) ->
            runOnIdle {
                state = nextState
                failure = if (nextState == DesktopVpnController.State.FAILED) "Tunnel failed" else null
            }
            waitForIdle()

            onNodeWithText(expectedStatus).performScrollTo().assertIsDisplayed()
            val action = if (nextState == DesktopVpnController.State.STOPPED) {
                onNodeWithText("Подключить ByeDPI")
            } else {
                onNodeWithText("Отключить ByeDPI")
            }
            action.performScrollTo().assertIsDisplayed().assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            assertEquals(
                if (nextState == DesktopVpnController.State.STOPPED) "connect" else "disconnect",
                actions.last(),
            )
            if (nextState == DesktopVpnController.State.FAILED) {
                onNodeWithText("Tunnel failed").performScrollTo().assertIsDisplayed()
            } else {
                onAllNodesWithText("Tunnel failed").assertCountEquals(0)
            }
        }
        assertEquals(
            listOf("connect", "disconnect", "disconnect", "disconnect", "disconnect", "disconnect"),
            actions,
        )
    }

    @Test
    fun `pending operations disable both actions and availability only gates a new connection`() = runComposeUiTest {
        var state by mutableStateOf(DesktopVpnController.State.STOPPED)
        var pending by mutableStateOf(true)
        var available by mutableStateOf(true)
        val unavailable = "ByeDPI cannot use the system tunnel"
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 900.dp)) {
                    ByeDpiDesktopSettingsScreen(
                        available = available,
                        unavailableReason = unavailable,
                        state = state,
                        failure = null,
                        operationPending = pending,
                        settings = DesktopByeDpiSettings(),
                        settingsError = null,
                        settingsEditable = false,
                        onSaveSettings = {},
                        onConnect = { error("Pending or unavailable action must not connect") },
                        onDisconnect = { error("Pending action must not disconnect") },
                    )
                }
            }
        }

        val states = DesktopVpnController.State.entries
        states.forEach { nextState ->
            runOnIdle { state = nextState }
            waitForIdle()
            val pendingLabel = if (nextState == DesktopVpnController.State.STOPPED) "Подготовка…" else "Остановка…"
            onNodeWithText(pendingLabel).assertIsNotEnabled()
        }

        runOnIdle {
            state = DesktopVpnController.State.STOPPED
            pending = false
            available = false
        }
        waitForIdle()
        onNodeWithText(unavailable).performScrollTo().assertIsDisplayed()
        onNodeWithText("Подключить ByeDPI").assertIsNotEnabled()

        runOnIdle { state = DesktopVpnController.State.VERIFIED }
        waitForIdle()
        onNodeWithText("Отключить ByeDPI").assertIsEnabled()
        onNodeWithText("Сохранить параметры").assertIsNotEnabled()
    }

    @Test
    fun `blank failure is hidden and editable settings save through the screen callback`() = runComposeUiTest {
        var failure by mutableStateOf(" ")
        var editable by mutableStateOf(false)
        val savedSettings = mutableListOf<DesktopByeDpiSettings>()
        val settings = DesktopByeDpiSettings()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 900.dp)) {
                    ByeDpiDesktopSettingsScreen(
                        available = true,
                        unavailableReason = "",
                        state = DesktopVpnController.State.STOPPED,
                        failure = failure,
                        operationPending = false,
                        settings = settings,
                        settingsError = "Не удалось сохранить параметры.",
                        settingsEditable = editable,
                        onSaveSettings = { savedSettings += it },
                        onConnect = {},
                        onDisconnect = {},
                    )
                }
            }
        }

        onAllNodesWithText(" ").assertCountEquals(0)
        onNodeWithText("Не удалось сохранить параметры.").performScrollTo().assertIsDisplayed()
        onNodeWithText("Сохранить параметры").assertIsNotEnabled()

        runOnIdle {
            failure = "System TUN startup failed"
            editable = true
        }
        waitForIdle()
        onNodeWithText("System TUN startup failed").performScrollTo().assertIsDisplayed()
        onNodeWithText("Сохранить параметры").assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)

        assertEquals(listOf(settings), savedSettings)
    }
}
