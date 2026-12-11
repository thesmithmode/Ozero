package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopMasterDnsSettingsStateMatrixTest {
    @Test
    fun `all controller states present the correct action and dispatch only that callback`() = runComposeUiTest {
        var state by mutableStateOf(DesktopVpnController.State.STOPPED)
        var error by mutableStateOf<String?>(null)
        val actions = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 1_000.dp)) {
                    DesktopMasterDnsSettingsScreen(
                        configToml = "server = true",
                        resolvers = listOf("1.1.1.1"),
                        autoEnabled = false,
                        error = error,
                        state = state,
                        operationPending = false,
                        onSave = { _, _ -> },
                        onAutoEnabled = {},
                        onConnect = { actions += "connect" },
                        onDisconnect = { actions += "disconnect" },
                    )
                }
            }
        }

        val cases = listOf(
            Triple(DesktopVpnController.State.STOPPED, "Отключено", "Подключить MasterDNS" to "connect"),
            Triple(DesktopVpnController.State.STARTING, "Подключение…", "Подключение…" to null),
            Triple(
                DesktopVpnController.State.ACTIVE_UNVERIFIED,
                "Проверка подключения…",
                "Отключить MasterDNS" to "disconnect",
            ),
            Triple(
                DesktopVpnController.State.VERIFIED,
                "Подключено; внешний трафик проверен",
                "Отключить MasterDNS" to "disconnect",
            ),
            Triple(DesktopVpnController.State.STOPPING, "Отключение…", "Отключение…" to null),
            Triple(DesktopVpnController.State.FAILED, "Ошибка соединения", "Повторить очистку" to "disconnect"),
        )

        cases.forEach { (nextState, expectedStatus, action) ->
            runOnIdle {
                state = nextState
                error = if (nextState == DesktopVpnController.State.FAILED) "Tunnel cleanup required" else null
            }
            waitForIdle()

            onAllNodesWithText(expectedStatus)
                .assertCountEquals(
                    if (nextState in setOf(
                            DesktopVpnController.State.STARTING,
                            DesktopVpnController.State.STOPPING,
                        )
                    ) {
                        2
                    } else {
                        1
                    }
                )
            val actionNode = onNode(hasText(action.first) and hasClickAction())
            if (action.second == null) {
                actionNode.assertIsNotEnabled()
            } else {
                actionNode.assertIsEnabled().performClick()
                assertEquals(action.second, actions.last())
            }
            if (nextState == DesktopVpnController.State.FAILED) {
                onNodeWithText("Tunnel cleanup required").assertExists()
            }
        }
        assertEquals(listOf("connect", "disconnect", "disconnect", "disconnect"), actions)
    }

    @Test
    fun `pending operations lock editor and action while stopped auto toggle remains callback driven`() =
        runComposeUiTest {
            var pending by mutableStateOf(true)
            var state by mutableStateOf(DesktopVpnController.State.STOPPED)
            val autoChanges = mutableListOf<Boolean>()
            setContent {
                OzeroDesktopTheme {
                    Box(Modifier.size(700.dp, 1_000.dp)) {
                        DesktopMasterDnsSettingsScreen(
                            configToml = "server = true",
                            resolvers = listOf("1.1.1.1"),
                            autoEnabled = true,
                            error = null,
                            state = state,
                            operationPending = pending,
                            onSave = { _, _ -> error("Pending editor must not save") },
                            onAutoEnabled = { autoChanges += it },
                            onConnect = { error("Pending action must not connect") },
                            onDisconnect = { error("Pending action must not disconnect") },
                        )
                    }
                }
            }

            DesktopVpnController.State.entries.forEach { nextState ->
                runOnIdle { state = nextState }
                waitForIdle()
                val label = when (nextState) {
                    DesktopVpnController.State.STOPPED -> "Подключить MasterDNS"
                    DesktopVpnController.State.STARTING -> "Подключение…"
                    DesktopVpnController.State.ACTIVE_UNVERIFIED,
                    DesktopVpnController.State.VERIFIED -> "Отключить MasterDNS"
                    DesktopVpnController.State.STOPPING -> "Отключение…"
                    DesktopVpnController.State.FAILED -> "Повторить очистку"
                }
                onNode(hasText(label) and hasClickAction()).assertIsNotEnabled()
                onNodeWithText("Сохранить конфигурацию").assertIsNotEnabled()
                onNode(isToggleable()).assertIsNotEnabled()
                assertEquals(emptyList<Boolean>(), autoChanges)
            }

            runOnIdle {
                state = DesktopVpnController.State.STOPPED
                pending = false
            }
            waitForIdle()
            onNode(isToggleable()).assertIsEnabled().performClick()
            assertEquals(listOf(false), autoChanges)
        }
}
