package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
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
        val events = CopyOnWriteArrayList<String>()

        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 560.dp)) {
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
                        tokenActions = FptnTokenActions(importError = importError, save = { it == "valid-draft" }),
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

        assertUnreadableTokenState()
        runOnIdle { importError = null }
        onNodeWithTag("fptn_server_list").assertHasNoClickAction()
        onNodeWithText("Введите токен, чтобы увидеть список серверов").assertExists()
        onNodeWithText("Токен хранится локально, чтобы его не приходилось импортировать при каждом запуске.")
            .assertExists()
        onNodeWithText("Импортировать токен").assertIsEnabled()
        onNodeWithText("Подключить FPTN").assertIsNotEnabled()
        onNodeWithTag("fptn_sni_field").assertIsEnabled()
        checkTokenDraft()
        onNodeWithText("Импортировать токен").performScrollTo().assertIsDisplayed().performClick()
        waitForIdle()

        runOnIdle { assertEquals(listOf("import"), events.toList()) }
        onNodeWithText("Заменить токен").assertIsEnabled()
        onNodeWithText("Подключить FPTN").assertIsNotEnabled()
        onNodeWithTag("fptn_server_list").assertExists()
        onNodeWithTag("fptn_bypass_card").assertExists()
        onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        onNodeWithText("🇺🇸").assertExists()
        onNodeWithText("primary.example:443").assertDoesNotExist()
        onNodeWithTag("fptn_server_${FptnDesktopServerSelection.serverId(server)}").performClick()
        waitForIdle()
        runOnIdle { assertEquals(server, selectedServer) }
        onNodeWithText("Подключить FPTN").assertIsEnabled()

        onNode(hasSetTextAction() and hasText(DEFAULT_FPTN_SNI_DOMAIN))
            .performScrollTo().performTextReplacement("custom.example")
        onNodeWithTag("fptn_sni_save").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        waitForIdle()
        onNodeWithText("Сохранённое значение: custom.example").assertExists()
        onNodeWithTag("fptn_sni_save").assertIsNotEnabled()
        onNodeWithTag("fptn_sni_reset").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        waitForIdle()
        onNodeWithText("Сохранённое значение: $DEFAULT_FPTN_SNI_DOMAIN").assertExists()
        onNodeWithTag("fptn_sni_reset").assertIsNotEnabled()

        onNodeWithText("Подключить FPTN").performScrollTo().assertIsDisplayed().performClick()
        waitForIdle()
        runOnIdle { assertEquals("connect", events.last()) }
        state = DesktopVpnController.State.VERIFIED
        waitForIdle()
        onNodeWithText("Заменить токен").assertIsNotEnabled()
        onNodeWithText("Отключить FPTN").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        waitForIdle()
        runOnIdle {
            assertEquals("disconnect", events.last())
            assertEquals(
                listOf("import", "select:Primary server", "save-sni", "reset-sni", "connect", "disconnect"),
                events.toList(),
            )
        }
        operationPending = true
        waitForIdle()
        onNodeWithText("Подождите…").assertIsNotEnabled()
        onNodeWithTag("fptn_sni_save").assertIsNotEnabled()
    }

    private fun ComposeUiTest.assertUnreadableTokenState() {
            onNodeWithTag("fptn_about_card").assertIsDisplayed()
            // Same about text as Android; no untranslated English terms in the card.
            onNodeWithText("FPTN — это полностью разработанная с нуля технология VPN", substring = true).assertExists()
            onNodeWithText(FPTN_DESKTOP_TUN_NOTE).assertExists()
            onNodeWithText("runtime", substring = true, ignoreCase = true).assertDoesNotExist()
            onNodeWithTag("fptn_token_card").assertIsDisplayed()
            onNodeWithTag("fptn_bot_hint").assertExists()
            onNodeWithTag("fptn_server_list").assertDoesNotExist()
            onNodeWithText("Не удалось прочитать токен FPTN.").assertExists()
            onNodeWithText("Ключ не задан").assertDoesNotExist()
            onNodeWithText("Ключ сохранён").assertDoesNotExist()
    }

    @Test
    fun `duplicate names show endpoint while distinct names do not`() = runComposeUiTest {
        val first = FptnDesktopServer("Same", "first.example", 443, "first", "DE")
        val second = FptnDesktopServer("Same", "second.example", 8443, "second", "DE")
        val unique = FptnDesktopServer("Unique", "unique.example", 443, "third", null)
        setContent {
            OzeroDesktopTheme {
                FptnDesktopSettingsScreen(
                    servers = listOf(first, second, unique),
                    selectedServer = first,
                    sniEditorState = FptnSniEditorUiState(DEFAULT_FPTN_SNI_DOMAIN, DEFAULT_FPTN_SNI_DOMAIN, null),
                    sniEditorActions = FptnSniEditorUiActions({}, {}, {}),
                    state = DesktopVpnController.State.STOPPED,
                    operationPending = false,
                    failure = null,
                    onImport = {},
                    onSelectServer = {},
                    onConnect = {},
                    onDisconnect = {},
                )
            }
        }
        onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        onNodeWithText("first.example:443").assertExists()
        onNodeWithText("second.example:8443").assertExists()
        onNodeWithText("unique.example:443").assertDoesNotExist()
    }

    @Test
    fun `server selection without a country survives a pending operation and reconnect`() = runComposeUiTest {
        val primary = FptnDesktopServer("First", "primary.example", 443, "fingerprint", "US")
        val backup = FptnDesktopServer("Backup", "backup.example", 8443, "fingerprint", null)
        var selected by mutableStateOf(primary)
        var pending by mutableStateOf(false)
        var state by mutableStateOf(DesktopVpnController.State.STOPPED)
        val events = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 560.dp)) {
                    FptnDesktopSettingsScreen(
                        servers = listOf(primary, backup),
                        selectedServer = selected,
                        sniEditorState = FptnSniEditorUiState(DEFAULT_FPTN_SNI_DOMAIN, DEFAULT_FPTN_SNI_DOMAIN, null),
                        sniEditorActions = FptnSniEditorUiActions({}, {}, {}),
                        state = state,
                        operationPending = pending,
                        failure = null,
                        onImport = {},
                        onSelectServer = { selected = it },
                        onConnect = { events += selected.host },
                        onDisconnect = { events += "disconnect" },
                    )
                }
            }
        }
        onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        onNodeWithTag("fptn_server_${FptnDesktopServerSelection.serverId(backup)}").performClick()
        waitForIdle()
        onNodeWithText("Backup").assertExists()
        onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        onNodeWithTag("fptn_server_${FptnDesktopServerSelection.serverId(backup)}").assertIsSelected()
        pending = true
        waitForIdle()
        onNodeWithTag("fptn_server_${FptnDesktopServerSelection.serverId(backup)}").assertDoesNotExist()
        pending = false
        waitForIdle()
        onNodeWithTag("fptn_server_${FptnDesktopServerSelection.serverId(backup)}").assertDoesNotExist()
        onNodeWithText("Подключить FPTN").performScrollTo().performClick()
        pending = true
        waitForIdle()
        onNodeWithText("Подождите…").assertIsNotEnabled()
        onNodeWithTag("fptn_server_list").assertHasNoClickAction()
        onNodeWithText("Заменить токен").assertIsNotEnabled()
        state = DesktopVpnController.State.ACTIVE_UNVERIFIED
        pending = false
        waitForIdle()
        onNodeWithText("Backup").assertExists()
        onNodeWithTag("fptn_server_list").assertHasNoClickAction()
        onNodeWithText("Проверка подключения…").performScrollTo().assertIsEnabled().performClick()
        state = DesktopVpnController.State.STOPPED
        waitForIdle()
        onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        onNodeWithTag("fptn_server_${FptnDesktopServerSelection.serverId(backup)}").assertIsSelected().performClick()
        onNodeWithText("Подключить FPTN").performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf("backup.example", "disconnect", "backup.example"), events)
    }

    @Test
    fun `failed FPTN session exposes cleanup and reports runtime failure`() = runComposeUiTest {
        var disconnectCalls = 0
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 560.dp)) {
                    FptnDesktopSettingsScreen(
                        servers = emptyList(),
                        selectedServer = null,
                        sniEditorState = FptnSniEditorUiState(
                            saved = DEFAULT_FPTN_SNI_DOMAIN,
                            draft = DEFAULT_FPTN_SNI_DOMAIN,
                            error = null,
                        ),
                        sniEditorActions = FptnSniEditorUiActions({}, {}, {}),
                        state = DesktopVpnController.State.FAILED,
                        operationPending = false,
                        failure = "Не удалось поднять системный TUN",
                        tokenActions = FptnTokenActions(connectionError = "Не удалось запустить FPTN."),
                        onImport = {},
                        onSelectServer = {},
                        onConnect = {},
                        onDisconnect = { disconnectCalls++ },
                    )
                }
            }
        }

        onNodeWithText("Не удалось запустить FPTN.").assertExists()
        onNodeWithText("Не удалось поднять системный TUN").assertExists()
        onNodeWithText("Ключ не задан").assertExists()
        onNodeWithText("Импортировать токен").assertIsNotEnabled()
        onNodeWithText("Отключить FPTN").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        assertEquals(1, disconnectCalls)
    }

    @Test
    fun `saved token is hidden editable only when idle and remains saved after a replacement`() = runComposeUiTest {
        val server = FptnDesktopServer("Existing", "server.example", 443, "fingerprint", null)
        var state by mutableStateOf(DesktopVpnController.State.STOPPED)
        val submitted = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(460.dp, 560.dp)) {
                    FptnDesktopSettingsScreen(
                        servers = listOf(server), selectedServer = server,
                        sniEditorState = FptnSniEditorUiState(DEFAULT_FPTN_SNI_DOMAIN, DEFAULT_FPTN_SNI_DOMAIN, null),
                        sniEditorActions = FptnSniEditorUiActions({}, {}, {}),
                        state = state, operationPending = false, failure = null,
                        onImport = {}, onSelectServer = {}, onConnect = {}, onDisconnect = {},
                        tokenActions = FptnTokenActions(save = {
                            submitted.add(it)
                            it == "replacement"
                        }),
                    )
                }
            }
        }
        onNodeWithText("Ключ сохранён").assertExists()
        onNodeWithText("********").assertDoesNotExist()
        onNodeWithText("replacement").assertDoesNotExist()
        onNodeWithTag("fptn_token_field").assertIsNotEnabled()
        onNodeWithTag("fptn_token_save").assertDoesNotExist()
        onNodeWithTag("fptn_token_edit").performScrollTo().assertIsEnabled().performClick()
        onNodeWithTag("fptn_token_field").assertIsEnabled().performTextReplacement("invalid")
        onNodeWithTag("fptn_token_save").performClick()
        onNodeWithTag("fptn_token_field").assertIsEnabled().performTextReplacement("replacement")
        onNodeWithTag("fptn_token_save").performClick()
        onNodeWithText("Ключ сохранён").assertExists()
        onNodeWithText("********").assertDoesNotExist()
        onNodeWithText("replacement").assertDoesNotExist()
        onNodeWithTag("fptn_token_field").assertIsNotEnabled()
        onNodeWithTag("fptn_token_save").assertDoesNotExist()
        onNodeWithTag("fptn_token_edit").assertIsEnabled()
        runOnIdle { assertEquals(listOf("invalid", "replacement"), submitted) }
        state = DesktopVpnController.State.VERIFIED
        waitForIdle()
        onNodeWithTag("fptn_token_edit").assertIsNotEnabled()
    }

    @Test
    fun `unsaved settings draft can reset even when the persisted value is already the default`() = runComposeUiTest {
        val server = FptnDesktopServer("Fixture", "server.example", 443, "fingerprint", null)
        var sniState by mutableStateOf(
            FptnSniEditorUiState(DEFAULT_FPTN_SNI_DOMAIN, DEFAULT_FPTN_SNI_DOMAIN, null),
        )
        var pending by mutableStateOf(false)
        var resets = 0
        var saves = 0
        setContent {
            OzeroDesktopTheme(languageTag = "en") {
                Box(Modifier.size(460.dp, 560.dp)) {
                    FptnDesktopSettingsScreen(
                        servers = listOf(server),
                        selectedServer = server,
                        sniEditorState = sniState,
                        sniEditorActions = FptnSniEditorUiActions(
                            onChange = { sniState = sniState.copy(draft = it) },
                            onSave = { saves++ },
                            onReset = {
                                resets++
                                sniState = sniState.copy(draft = DEFAULT_FPTN_SNI_DOMAIN, error = null)
                            },
                        ),
                        state = DesktopVpnController.State.STOPPED,
                        operationPending = pending,
                        failure = null,
                        onImport = {},
                        onSelectServer = {},
                        onConnect = {},
                        onDisconnect = {},
                    )
                }
            }
        }
        onNodeWithText("Your VPN servers").assertExists()
        onNodeWithText("Current SNI").assertExists()
        onNodeWithText("Apply").assertExists()
        onNodeWithText("Reset to default").assertExists()
        onNodeWithText("Saved value: $DEFAULT_FPTN_SNI_DOMAIN").assertExists()
        val field = onNodeWithTag("fptn_sni_field")
        val reset = onNodeWithTag("fptn_sni_reset")
        reset.assertIsNotEnabled()
        field.performScrollTo().performTextReplacement("unsaved.example")
        reset.performScrollTo().assertIsEnabled()
        runOnIdle { pending = true }
        reset.assertIsNotEnabled()
        runOnIdle { pending = false }
        reset.assertIsEnabled().performClick()
        reset.assertIsNotEnabled()
        onNodeWithTag("fptn_sni_save").assertIsNotEnabled()
        runOnIdle {
            assertEquals(DEFAULT_FPTN_SNI_DOMAIN, sniState.saved)
            assertEquals(DEFAULT_FPTN_SNI_DOMAIN, sniState.draft)
            assertEquals(1, resets)
            assertEquals(0, saves)
        }
    }

    private fun ComposeUiTest.checkTokenDraft() {
        val tokenField = onNodeWithTag("fptn_token_field")
        val saveToken = onNodeWithTag("fptn_token_save")
        saveToken.assertIsNotEnabled()
        tokenField.performScrollTo().performTextReplacement("   ")
        saveToken.assertIsNotEnabled()
        tokenField.performTextReplacement("invalid-draft")
        saveToken.performScrollTo().assertIsEnabled().performClick()
        saveToken.assertIsEnabled()
        tokenField.performTextReplacement("  valid-draft  ")
        saveToken.performClick()
        saveToken.assertIsNotEnabled()
    }
}
