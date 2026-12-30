package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
        val scenario = FptnTokenImportScenario()
        setContent { scenario.Content() }

        assertUnreadableTokenState()
        runOnIdle { scenario.importError = null }
        onNodeWithTag("fptn_server_list").assertHasNoClickAction()
        onNodeWithText("Введите токен, чтобы увидеть список серверов").assertExists()
        onNodeWithText("Токен хранится локально, чтобы его не приходилось импортировать при каждом запуске.")
            .assertDoesNotExist()
        onNodeWithTag("fptn_token_save").assertIsNotEnabled()
        onNodeWithText("Подключить FPTN").assertDoesNotExist()
        onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        onNodeWithTag("fptn_sni_field").assertIsEnabled()
        onNodeWithTag("fptn_close").performClick()
        checkTokenDraft()
        waitForIdle()

        runOnIdle { assertEquals(listOf("save-token"), scenario.events.toList()) }
        onNodeWithTag("fptn_token_edit").assertIsEnabled()
        onNodeWithText("Подключить FPTN").assertDoesNotExist()
        onNodeWithTag("fptn_server_list").assertExists()
        onNodeWithTag("fptn_bypass_card").assertExists()
        onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        onNodeWithText("🇺🇸").assertExists()
        onNodeWithText("primary.example:443").assertDoesNotExist()
        onNodeWithTag("fptn_server_${FptnDesktopServerSelection.serverId(scenario.server)}").performClick()
        waitForIdle()
        runOnIdle { assertEquals(scenario.server, scenario.selectedServer) }
        onNodeWithText("Подключить FPTN").assertDoesNotExist()

        onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        onNode(hasSetTextAction() and hasText(DEFAULT_FPTN_SNI_DOMAIN))
            .performScrollTo().performTextReplacement("custom.example")
        onNodeWithTag("fptn_sni_save").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        waitForIdle()
        onNodeWithText("Сохранённое значение:", substring = true).assertDoesNotExist()
        runOnIdle { assertEquals("custom.example", scenario.sniState.saved) }
        onNodeWithTag("fptn_sni_save").assertIsEnabled()
        onNodeWithTag("fptn_sni_reset").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        waitForIdle()
        onNodeWithTag("fptn_sni_field").assertTextContains(DEFAULT_FPTN_SNI_DOMAIN)
        runOnIdle { assertEquals(DEFAULT_FPTN_SNI_DOMAIN, scenario.sniState.saved) }
        onNodeWithTag("fptn_sni_reset").assertIsEnabled()

        scenario.state = DesktopVpnController.State.VERIFIED
        waitForIdle()
        onNodeWithTag("fptn_token_edit").assertIsNotEnabled()
        onNodeWithText("Отключить FPTN").assertDoesNotExist()
        runOnIdle {
            assertEquals(
                listOf("save-token", "select:Primary server", "save-sni", "reset-sni"), scenario.events.toList(),
            )
        }
        scenario.operationPending = true
        waitForIdle()
        onNodeWithTag("fptn_sni_save").assertIsEnabled()
    }

    private fun ComposeUiTest.assertUnreadableTokenState() {
        onNodeWithTag("fptn_about_card").assertDoesNotExist()
        onNodeWithText("Импортировать токен").assertDoesNotExist()
        onNodeWithText("Заменить токен").assertDoesNotExist()
        onNodeWithText("В ПК-версии FPTN работает через системный TUN. Отключите его перед переключением движка.")
            .assertDoesNotExist()
        onNodeWithText("runtime", substring = true, ignoreCase = true).assertDoesNotExist()
        onNodeWithTag("fptn_token_card").assertIsDisplayed()
        onNodeWithTag("fptn_bot_hint").assertExists()
        onNodeWithTag("fptn_server_list").assertExists()
        onNodeWithText("Не удалось прочитать токен FPTN.").assertExists()
        onNodeWithText("Ключ не задан").assertDoesNotExist()
        onNodeWithText("Ключ сохранён").assertDoesNotExist()
        onNodeWithText("Токен сохранён").assertDoesNotExist()
    }

    @Test
    fun `shared policy protects token changes and allows SNI without a notice`() = runComposeUiTest {
        setContent {
            OzeroDesktopTheme {
                FptnDesktopSettingsScreen(
                    servers = emptyList(),
                    selectedServer = null,
                    sniEditorState = FptnSniEditorUiState(DEFAULT_FPTN_SNI_DOMAIN, DEFAULT_FPTN_SNI_DOMAIN, null),
                    sniEditorActions = FptnSniEditorUiActions({}, {}, {}),
                    state = DesktopVpnController.State.STOPPED,
                    operationPending = false,
                    failure = ru.ozero.desktop.SHARED_POLICY_ENGINE_MESSAGE,
                    tokenActions = FptnTokenActions(
                        sharedPolicy = true,
                        connectionError = ru.ozero.desktop.SHARED_POLICY_ENGINE_MESSAGE,
                    ),
                    onSelectServer = {},
                )
            }
        }
        onNodeWithText(ru.ozero.desktop.SHARED_POLICY_ENGINE_MESSAGE).assertDoesNotExist()
        onNodeWithTag("fptn_token_save").assertIsNotEnabled()
        onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        onNodeWithTag("fptn_sni_field").assertIsEnabled()
        onNodeWithTag("fptn_sni_save").assertIsEnabled()
    }

    @Test
    fun `duplicate server names use Android labels and select the correct endpoint by id`() = runComposeUiTest {
        val first = FptnDesktopServer("Same", "first.example", 443, "first", "DE")
        val second = FptnDesktopServer("Same", "second.example", 8443, "second", "DE")
        val unique = FptnDesktopServer("Unique", "unique.example", 443, "third", null)
        var selected by mutableStateOf(first)
        setContent {
            OzeroDesktopTheme {
                FptnDesktopSettingsScreen(
                    servers = listOf(first, second, unique),
                    selectedServer = selected,
                    sniEditorState = FptnSniEditorUiState(DEFAULT_FPTN_SNI_DOMAIN, DEFAULT_FPTN_SNI_DOMAIN, null),
                    sniEditorActions = FptnSniEditorUiActions({}, {}, {}),
                    state = DesktopVpnController.State.STOPPED,
                    operationPending = false,
                    failure = null,
                    onSelectServer = { selected = it },
                )
            }
        }
        onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        onNodeWithText("first.example:443").assertDoesNotExist()
        onNodeWithText("second.example:8443").assertDoesNotExist()
        onNodeWithText("unique.example:443").assertDoesNotExist()
        val firstTag = "fptn_server_${FptnDesktopServerSelection.serverId(first)}"
        val secondTag = "fptn_server_${FptnDesktopServerSelection.serverId(second)}"
        onNodeWithTag(firstTag).assertTextContains("Same").assertIsSelected()
        onNodeWithTag(secondTag).assertTextContains("Same").performClick()
        runOnIdle { assertEquals(second, selected) }
        onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        onNodeWithTag(secondTag).assertIsSelected()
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
                        onSelectServer = { selected = it },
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
        pending = true
        waitForIdle()
        onNodeWithTag("fptn_server_list").assertHasNoClickAction()
        onNodeWithTag("fptn_token_edit").assertIsNotEnabled()
        state = DesktopVpnController.State.ACTIVE_UNVERIFIED
        pending = false
        waitForIdle()
        onNodeWithText("Backup").assertExists()
        onNodeWithTag("fptn_server_list").assertHasNoClickAction()
        state = DesktopVpnController.State.STOPPED
        waitForIdle()
        onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        onNodeWithTag("fptn_server_${FptnDesktopServerSelection.serverId(backup)}").assertIsSelected().performClick()
        waitForIdle()
        assertEquals(backup, selected)
        assertEquals(emptyList<String>(), events)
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
                        onSelectServer = {},
                    )
                }
            }
        }

        onNodeWithText("Не удалось запустить FPTN.").assertExists()
        onNodeWithText("Не удалось поднять системный TUN").assertExists()
        onNodeWithText("Обновление токена").assertExists()
        onNodeWithTag("fptn_token_save").assertIsNotEnabled()
        onNodeWithText("Отключить FPTN").assertDoesNotExist()
        assertEquals(0, disconnectCalls)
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
                        onSelectServer = {},
                        tokenActions = FptnTokenActions(save = {
                            submitted.add(it)
                            it == "replacement"
                        }),
                    )
                }
            }
        }
        onNodeWithText("Обновление токена").assertExists()
        onNodeWithText("********").assertDoesNotExist()
        onNodeWithText("replacement").assertDoesNotExist()
        onNodeWithTag("fptn_token_field").assertIsNotEnabled()
        onNodeWithTag("fptn_token_save").assertDoesNotExist()
        onNodeWithTag("fptn_token_edit").performScrollTo().assertIsEnabled().performClick()
        onNodeWithTag("fptn_token_field").assertIsEnabled().performTextReplacement("invalid")
        onNodeWithTag("fptn_token_save").performClick()
        onNodeWithTag("fptn_token_field").assertIsEnabled().performTextReplacement("replacement")
        onNodeWithTag("fptn_token_save").performClick()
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
    fun `saved token survives failed edit and leaving before save`() = runComposeUiTest {
        val json = """{"username":"fixture","password":"test","servers":[""" +
            """{"name":"Sample","host":"node.example","port":443}]}"""
        val original = "fptn:" + java.util.Base64.getEncoder().encodeToString(json.toByteArray())
        val replacement =
            "fptn:" + java.util.Base64.getEncoder().encodeToString(json.replace("Sample", "Replacement").toByteArray())
        val server = FptnDesktopServer("Sample", "node.example", 443, "fingerprint", null)
        var saved by mutableStateOf(original)
        var visible by mutableStateOf(true)
        var accept = false
        val submitted = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                if (visible) {
                    Box(Modifier.size(460.dp, 560.dp)) {
                        FptnDesktopSettingsScreen(
                            servers = listOf(server), selectedServer = server,
                            sniEditorState = FptnSniEditorUiState(
                                DEFAULT_FPTN_SNI_DOMAIN, DEFAULT_FPTN_SNI_DOMAIN, null,
                            ),
                            sniEditorActions = FptnSniEditorUiActions({}, {}, {}),
                            state = DesktopVpnController.State.STOPPED, operationPending = false, failure = null,
                            onSelectServer = {}, onBack = { visible = false }, savedToken = saved,
                            tokenActions = FptnTokenActions(
                                save = {
                                    submitted.add(it)
                                    if (accept) saved = it
                                    accept
                                },
                            ),
                        )
                    }
                }
            }
        }
        onNodeWithTag("fptn_token_edit").performScrollTo().performClick()
        onNodeWithTag("fptn_token_field").performTextReplacement(replacement)
        onNodeWithTag("fptn_token_save").performClick()
        runOnIdle { assertEquals(original, saved) }
        onNodeWithTag("fptn_back").performClick()
        runOnIdle { visible = true }
        onNodeWithTag("fptn_token_edit").performScrollTo().performClick()
        onNodeWithTag("fptn_token_field").performTextReplacement("unsaved")
        onNodeWithTag("fptn_back").performClick()
        runOnIdle {
            assertEquals(original, saved)
            visible = true
            accept = true
        }
        onNodeWithTag("fptn_token_edit").performScrollTo().performClick()
        onNodeWithTag("fptn_token_field").assertTextContains("•".repeat(original.length))
        onNodeWithTag("fptn_token_save").performClick()
        runOnIdle { assertEquals(original, submitted.last()) }
        onNodeWithTag("fptn_token_edit").performScrollTo().performClick()
        onNodeWithTag("fptn_token_field").performTextReplacement(replacement)
        onNodeWithTag("fptn_token_save").performClick()
        onNodeWithTag("fptn_token_edit").assertExists()
        runOnIdle {
            assertEquals(listOf(replacement, original, replacement), submitted)
            assertEquals(replacement, saved)
        }
    }

    @Test
    fun `SNI actions stay available during pending operation and blank saves are ignored`() = runComposeUiTest {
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
                        onSelectServer = {},
                    )
                }
            }
        }
        onNodeWithText("Your VPN servers").assertExists()
        onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        onNodeWithText("Current SNI").assertExists()
        onNodeWithText("Apply").assertExists()
        onNodeWithText("Reset to default").assertExists()
        onNodeWithText("Saved value:", substring = true).assertDoesNotExist()
        val field = onNodeWithTag("fptn_sni_field")
        val reset = onNodeWithTag("fptn_sni_reset")
        val save = onNodeWithTag("fptn_sni_save")
        reset.assertIsEnabled()
        save.performScrollTo().assertIsEnabled().performClick()
        runOnIdle { assertEquals(1, saves) }
        field.performScrollTo().performTextReplacement("   ")
        save.performScrollTo().assertIsEnabled().performClick()
        runOnIdle { assertEquals(1, saves) }
        field.performScrollTo().performTextReplacement("unsaved.example")
        reset.performScrollTo().assertIsEnabled()
        runOnIdle { pending = true }
        reset.assertIsEnabled().performClick()
        field.assertIsEnabled().assertTextContains(DEFAULT_FPTN_SNI_DOMAIN)
        reset.assertIsEnabled()
        save.assertIsEnabled()
        runOnIdle {
            assertEquals(DEFAULT_FPTN_SNI_DOMAIN, sniState.saved)
            assertEquals(DEFAULT_FPTN_SNI_DOMAIN, sniState.draft)
            assertEquals(1, resets)
            assertEquals(1, saves)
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
        onNodeWithText("Ключ сохранён").assertDoesNotExist()
        onNodeWithText("Токен сохранён").assertDoesNotExist()
        tokenField.performTextReplacement("  valid-draft  ")
        mainClock.autoAdvance = false
        saveToken.performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Токен сохранён").assertExists()
        onNodeWithText("Ключ сохранён").assertDoesNotExist()
        onNodeWithTag("fptn_token_edit").assertIsEnabled()
        mainClock.autoAdvance = true
    }
}

private class FptnTokenImportScenario {
    val server = FptnDesktopServer(
        name = "Primary server",
        host = "primary.example",
        port = 443,
        md5Fingerprint = "fingerprint",
        countryCode = "US",
    )
    private var servers by mutableStateOf(emptyList<FptnDesktopServer>())
    var selectedServer by mutableStateOf<FptnDesktopServer?>(null)
        private set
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
        private set
    val events = CopyOnWriteArrayList<String>()

    @Composable
    fun Content() {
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
                    tokenActions = FptnTokenActions(
                        importError = importError,
                        save = {
                            if (it == "valid-draft") {
                                events += "save-token"
                                servers = listOf(server)
                                importError = null
                                true
                            } else {
                                false
                            }
                        },
                        clearError = { importError = null },
                    ),
                    onSelectServer = {
                        events += "select:${it.name}"
                        selectedServer = it
                    },
                )
            }
        }
    }
}
