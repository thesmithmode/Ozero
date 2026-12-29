package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RoutingCheckResult
import ru.ozero.desktop.vpn.routing.RuleSetFetcher
import ru.ozero.shared.routingui.RoutingGroupAction
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsRecompositionTest {
    @Test
    fun `about actions follow current version and opener`() = runComposeUiTest {
        val first = mutableListOf<URI>()
        val second = mutableListOf<URI>()
        var opener by mutableStateOf<(URI) -> Unit>({ first += it })
        var version by mutableStateOf("1.0")
        setContent {
            OzeroDesktopTheme {
                DesktopAboutScreen(Modifier.size(900.dp, 900.dp), opener, version)
            }
        }

        val telegram = onNodeWithText("Telegram-канал Ozero")
        onNodeWithText("Версия 1.0").assertExists()
        telegram.assertIsEnabled().performClick()
        runOnIdle { opener = { second += it } }
        telegram.assertIsEnabled().performClick()
        runOnIdle { version = "2.0" }
        onNodeWithText("Версия 2.0").assertExists()
        telegram.assertIsEnabled().performClick()
        onNodeWithText("Версия 1.0").assertDoesNotExist()
        assertEquals(listOf(URI("https://t.me/vpn_ozero")), first)
        assertEquals(List(2) { URI("https://t.me/vpn_ozero") }, second)
    }

    @Test
    fun `manual sing box selection requires an identifier and import waits for disconnect`() = runComposeUiTest {
        val profile = manualProfile()
        var id by mutableStateOf<String?>(null)
        var disconnecting by mutableStateOf(true)
        var advanced by mutableStateOf(false)
        val calls = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                SingboxProfileSettingsScreen(
                    modifier = Modifier.size(900.dp, 900.dp),
                    scrollState = rememberLazyListState(),
                    advanced = advanced,
                    navigation = SingboxNavigationActions(
                        onOpenAdvanced = { advanced = true },
                        onAdvancedBack = { advanced = false },
                    ),
                    importInputs = SingboxImportInputs(
                        profile = profile,
                        profileId = id,
                        savedProfileId = "saved",
                        importError = null,
                        preferencesError = null,
                    ),
                    connectionSnapshot = SingboxDesktopConnection.Snapshot(
                        state = DesktopVpnController.State.STOPPED,
                        operationPending = false,
                        disconnecting = disconnecting,
                        errorMessage = null,
                    ),
                    onImport = { calls += "import" },
                    onSaveSelection = { calls += "save" },
                )
            }
        }
        val addMenu = onNodeWithTag("singbox_add_button")
        addMenu.assertIsNotEnabled()
        onNodeWithTag("singbox_advanced_settings_button").performClick()
        onNodeWithTag("singbox_advanced_more_button").performClick()
        onNodeWithText("Локальный профиль").performClick()
        val warning = onNodeWithText("Ранее выбранный профиль sing-box недоступен.", substring = true)
        warning.assertExists()
        onNodeWithText("Экспортировать JSON-профиль").assertDoesNotExist()
        onNodeWithText("Отмена").performClick()
        onNodeWithTag("singbox_advanced_back").performClick()
        runOnIdle { disconnecting = false }
        addMenu.assertIsEnabled().performClick()
        onNodeWithText("Импортировать JSON-профиль").assertIsEnabled().performClick()
        runOnIdle { id = "new" }
        onNodeWithTag("singbox_advanced_settings_button").performClick()
        onNodeWithTag("singbox_advanced_more_button").performClick()
        onNodeWithText("Локальный профиль").performClick()
        warning.assertDoesNotExist()
        onNodeWithText("Сохранить выбранный профиль").assertIsEnabled().performClick()
        runOnIdle { id = "saved" }
        onNodeWithText("Выбор сохранён").assertIsNotEnabled()
        assertEquals(listOf("import", "save"), calls)
    }

    @Test
    fun `split tunnel reports mode and policy errors independently`(@TempDir dir: Path) = runComposeUiTest {
        var modeError by mutableStateOf<String?>("Mode failure")
        val state = DesktopRoutingEditorState(DesktopRoutingPolicyStore(dir.resolve("routing.json")), "Linux")
        val ruleSets = DesktopRuleSetStore(
            dir.resolve("ozero/rulesets"),
            null,
            RuleSetFetcher { _, _ -> "SRS".toByteArray() + ByteArray(64) },
            { ru.ozero.desktop.vpn.routing.RuleSetValidator {} },
        ) { Instant.parse("2026-12-14T10:00:00Z") }
        setContent {
            OzeroDesktopTheme {
                DesktopRoutingScreen(
                    state = state,
                    selectedMode = DesktopSplitTunnelMode.ALL,
                    onModeChange = {},
                    availableEngineIds = listOf("warp"),
                    ruleSets = ruleSets,
                    checker = DesktopRoutingChecker { _, value ->
                        RoutingCheckResult(null, RoutingGroupAction.Auto, listOf(value))
                    },
                    runningProcesses = { emptyList() },
                    onExport = {},
                    error = modeError,
                    modifier = Modifier.size(600.dp, 600.dp),
                    scrollState = rememberScrollState(),
                )
            }
        }
        val mode = onNodeWithText("Mode failure")
        val policy = onNodeWithText("Policy failure", substring = true)
        mode.assertExists()
        policy.assertDoesNotExist()
        runOnIdle { state.showMessage("Policy failure") }
        mode.assertExists()
        policy.performScrollTo().assertExists()
        runOnIdle { modeError = null }
        mode.assertDoesNotExist()
        policy.assertExists()
        runOnIdle { state.showMessage(null) }
        policy.assertDoesNotExist()
    }

    @Test
    fun `export confirmation handles cancellation, write failure and extension choices`(@TempDir dir: Path) =
        runComposeUiTest {
            val profile = manualProfile()
            var selection: Path? = null
            var requests = 0
            setContent {
                OzeroDesktopTheme {
                    SingboxProfileSummary(
                        profile = profile,
                        selectionSaved = false,
                        onSaveSelection = {},
                        chooseExportFile = {
                            requests++
                            selection?.toFile()
                        },
                    )
                }
            }

            val failure = onNodeWithText("Не удалось экспортировать профиль.", substring = true)
            val success = onNodeWithText("JSON-профиль экспортирован.")
            fun export(path: Path?) {
                val before = requests
                selection = path
                onNodeWithTag("desktop-singbox-profile-actions").performClick()
                onNodeWithText("Экспортировать JSON-профиль").performClick()
                onNodeWithText("JSON-файл содержит адреса серверов", substring = true).assertExists()
                assertEquals(before, requests)
                failure.assertDoesNotExist()
                success.assertDoesNotExist()
                onNodeWithText("Выбрать файл").performClick()
                waitForIdle()
                assertEquals(before + 1, requests)
            }

            export(null)
            failure.assertDoesNotExist()
            success.assertDoesNotExist()
            export(dir.resolve("missing/profile"))
            failure.assertExists()
            success.assertDoesNotExist()
            export(dir.resolve("profile"))
            success.assertExists()
            assertEquals(profile.sourceJson, Files.readString(dir.resolve("profile.json")))
            export(dir.resolve("next.JSON"))
            success.assertExists()
            assertEquals(profile.sourceJson, Files.readString(dir.resolve("next.JSON")))
            assertEquals(2L, Files.list(dir).use { it.count() })
        }

    private fun manualProfile() = SingboxDesktopProfile.parse(
        """
        {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],
         "outbounds":[{"type":"vless","server":"manual.example","server_port":443,
         "uuid":"00000000-0000-4000-8000-000000000000"}]}
        """.trimIndent(),
    )
}
