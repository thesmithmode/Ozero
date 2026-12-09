package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.fptn.FptnDesktopServer
import ru.ozero.desktop.vpn.core.DesktopVpnController

@OptIn(ExperimentalTestApi::class)
class FptnDesktopSettingsScreenTest {
    @Test
    fun `empty import error leads to selectable server SNI settings and connected state`() = runComposeUiTest {
        val server = FptnDesktopServer(
            name = "Primary server",
            host = "primary.example",
            port = 443,
            md5Fingerprint = "fingerprint",
            countryCode = "US",
        )
        var servers by mutableStateOf(emptyList<FptnDesktopServer>())
        var selectedServer by mutableStateOf<FptnDesktopServer?>(null)
        var importError by mutableStateOf<String?>("Не удалось прочитать токен FPTN.")
        var state by mutableStateOf(DesktopVpnController.State.STOPPED)
        var operationPending by mutableStateOf(false)
        var sniState by mutableStateOf(
            FptnSniEditorUiState(
                saved = DEFAULT_FPTN_SNI_DOMAIN,
                draft = DEFAULT_FPTN_SNI_DOMAIN,
                error = null,
            ),
        )
        val events = mutableListOf<String>()

        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(700.dp, 1100.dp)) {
                    FptnDesktopSettingsScreen(
                        servers = servers,
                        selectedServer = selectedServer,
                        sniEditorState = sniState,
                        sniEditorActions = FptnSniEditorUiActions(
                            onChange = { draft -> sniState = sniState.copy(draft = draft, error = null) },
                            onSave = {
                                events += "save-sni"
                                sniState = sniState.copy(saved = sniState.draft)
                            },
                            onReset = {
                                events += "reset-sni"
                                sniState = FptnSniEditorUiState(
                                    saved = DEFAULT_FPTN_SNI_DOMAIN,
                                    draft = DEFAULT_FPTN_SNI_DOMAIN,
                                    error = null,
                                )
                            },
                        ),
                        state = state,
                        operationPending = operationPending,
                        failure = null,
                        importError = importError,
                        onImport = {
                            events += "import"
                            servers = listOf(server)
                            importError = null
                        },
                        onSelectServer = {
                            events += "select:${it.name}"
                            selectedServer = it
                        },
                        onConnect = { events += "connect" },
                        onDisconnect = { events += "disconnect" },
                    )
                }
            }
        }

        onNodeWithText("Не удалось прочитать токен FPTN.").assertExists()
        onNodeWithText("Импортировать токен").assertIsEnabled()
        onNodeWithText("Подключить FPTN").assertIsNotEnabled()
        onNodeWithText("SNI-домен").assertDoesNotExist()
        onNodeWithText("Импортировать токен").performClick()

        assertEquals(listOf("import"), events)
        onNodeWithText("Заменить токен").assertIsEnabled()
        onNodeWithText("Подключить FPTN").assertIsNotEnabled()
        onNodeWithText("Primary server").performClick()
        assertEquals(server, selectedServer)
        onNodeWithText("Подключить FPTN").assertIsEnabled()

        onNode(hasSetTextAction() and hasText(DEFAULT_FPTN_SNI_DOMAIN))
            .performTextReplacement("custom.example")
        onNodeWithText("Сохранить SNI").assertIsEnabled().performClick()
        onNodeWithText("Сохранённое значение: custom.example").assertExists()
        onNodeWithText("Сохранить SNI").assertIsNotEnabled()
        onNodeWithText("По умолчанию").assertIsEnabled().performClick()
        assertEquals(DEFAULT_FPTN_SNI_DOMAIN, sniState.saved)
        onNodeWithText("По умолчанию").assertIsNotEnabled()

        onNodeWithText("Подключить FPTN").performClick()
        assertEquals("connect", events.last())
        state = DesktopVpnController.State.VERIFIED
        onNodeWithText("Заменить токен").assertIsNotEnabled()
        onNodeWithText("Отключить FPTN").assertIsEnabled().performClick()
        assertEquals("disconnect", events.last())
        assertEquals(
            listOf("import", "select:Primary server", "save-sni", "reset-sni", "connect", "disconnect"),
            events,
        )
        operationPending = true
        onNodeWithText("Подождите…").assertIsNotEnabled()
        onNodeWithText("Сохранить SNI").assertIsNotEnabled()
    }
}
