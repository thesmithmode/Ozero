package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class DesktopMasterDnsSettingsScreenTest {
    @Test
    fun `empty config does not expose a usable connect or save action`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 1100.dp)) {
                    DesktopMasterDnsSettingsScreen(
                        configToml = "",
                        resolvers = emptyList(),
                        autoEnabled = false,
                        error = null,
                        state = DesktopVpnController.State.STOPPED,
                        operationPending = false,
                        onSave = { _, _ -> },
                        onAutoEnabled = {},
                        onConnect = {},
                        onDisconnect = {},
                    )
                }
            }
        }

        onNodeWithText("MasterDNS").assertExists()
        onNodeWithText("Отключено").assertExists()
        onNodeWithText("Подключить MasterDNS").assertIsNotEnabled()
        onNodeWithText("Сохранить конфигурацию").assertIsNotEnabled()
    }

    @Test
    fun `saving a resolver draft trims entries before enabling connect`() = runComposeUiTest {
        var config by mutableStateOf("server = true")
        var resolvers by mutableStateOf(listOf("1.1.1.1"))
        val savedDraft = mutableStateOf<Pair<String, List<String>>?>(null)
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 1100.dp)) {
                    DesktopMasterDnsSettingsScreen(
                        configToml = config,
                        resolvers = resolvers,
                        autoEnabled = false,
                        error = null,
                        state = DesktopVpnController.State.STOPPED,
                        operationPending = false,
                        onSave = { nextConfig, nextResolvers ->
                            savedDraft.value = nextConfig to nextResolvers
                            config = nextConfig
                            resolvers = nextResolvers
                        },
                        onAutoEnabled = {},
                        onConnect = {},
                        onDisconnect = {},
                    )
                }
            }
        }

        onNodeWithText("Подключить MasterDNS").assertIsEnabled()
        onNode(hasSetTextAction() and hasText("1.1.1.1")).performSemanticsAction(SemanticsActions.SetText) {
            it(AnnotatedString(" 8.8.8.8 \n\n 9.9.9.9 "))
        }

        onNodeWithText("Сохраните изменения перед подключением.").assertExists()
        onNodeWithText("Подключить MasterDNS").assertIsNotEnabled()
        onNodeWithText("Сохранить конфигурацию").performScrollTo().assertIsEnabled().performClick()
        waitForIdle()

        assertEquals("server = true" to listOf("8.8.8.8", "9.9.9.9"), savedDraft.value)
        onNodeWithText("Сохраните изменения перед подключением.")
            .assertDoesNotExist()
        onNodeWithText("Подключить MasterDNS").assertIsEnabled()

        onNode(hasSetTextAction() and hasText("server = true")).performSemanticsAction(SemanticsActions.SetText) {
            it(AnnotatedString("server = false"))
        }
        onNodeWithText("Подключить MasterDNS").assertIsNotEnabled()
        onNodeWithText("Сохранить конфигурацию").performScrollTo().assertIsEnabled().performClick()
        waitForIdle()
        assertEquals("server = false" to listOf("8.8.8.8", "9.9.9.9"), savedDraft.value)
        onNodeWithText("Подключить MasterDNS").assertIsEnabled()

        runOnIdle { resolvers = emptyList() }
        onNodeWithText("Подключить MasterDNS").assertIsNotEnabled()
        onNodeWithText("Сохранить конфигурацию").assertIsNotEnabled()
    }

    @Test
    fun `pending connection locks edits and verified state offers disconnect`() = runComposeUiTest {
        var state by mutableStateOf(DesktopVpnController.State.STARTING)
        var operationPending by mutableStateOf(true)
        var disconnectCalls = 0
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 1100.dp)) {
                    DesktopMasterDnsSettingsScreen(
                        configToml = "server = true",
                        resolvers = listOf("1.1.1.1"),
                        autoEnabled = false,
                        error = null,
                        state = state,
                        operationPending = operationPending,
                        onSave = { _, _ -> },
                        onAutoEnabled = {},
                        onConnect = {},
                        onDisconnect = { disconnectCalls++ },
                    )
                }
            }
        }

        onNode(hasText("Подключение…") and hasClickAction()).assertIsNotEnabled()
        onNodeWithText("Содержимое client_config.toml").assertExists()
        onAllNodes(hasSetTextAction()).assertCountEquals(0)
        onNode(isToggleable()).assertIsNotEnabled()
        onNodeWithText("Сохранить конфигурацию").assertIsNotEnabled()

        state = DesktopVpnController.State.VERIFIED
        operationPending = false

        onNodeWithText("Подключено; внешний трафик проверен").assertExists()
        onNodeWithText("Подключить MasterDNS").assertDoesNotExist()
        onNodeWithText("Отключить MasterDNS").assertIsEnabled()
        onNodeWithText("Отключить MasterDNS").performClick()
        assertEquals(1, disconnectCalls)
    }

    @Test
    fun `failed connection presents cleanup action and keeps failure visible`() = runComposeUiTest {
        var cleanupCalls = 0
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 900.dp)) {
                    DesktopMasterDnsSettingsScreen(
                        configToml = "server = true",
                        resolvers = listOf("1.1.1.1"),
                        autoEnabled = false,
                        error = "Маршрут туннеля не создан",
                        state = DesktopVpnController.State.FAILED,
                        operationPending = false,
                        onSave = { _, _ -> },
                        onAutoEnabled = {},
                        onConnect = {},
                        onDisconnect = { cleanupCalls++ },
                    )
                }
            }
        }

        onNodeWithText("Ошибка соединения").assertExists()
        onNodeWithText("Маршрут туннеля не создан").assertExists()
        onNodeWithText("Повторить очистку").assertIsEnabled().performClick()
        assertEquals(1, cleanupCalls)
    }
}
