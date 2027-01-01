package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RuleSetValidator
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingPolicyEditorTags
import ru.ozero.shared.routingui.RoutingPresets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalTestApi::class)
class DesktopRoutingScreenRecoveryTest {
    @TempDir
    lateinit var root: Path

    private val policyFile get() = root.resolve("config/routing-policy.json")

    private fun store() = DesktopRoutingPolicyStore(policyFile)

    private fun ComposeUiTest.show(
        state: DesktopRoutingEditorState,
        mode: DesktopSplitTunnelMode = DesktopSplitTunnelMode.ALL,
        language: () -> String = { "ru" },
        processes: () -> List<DesktopRunningProcess> = { emptyList() },
    ) {
        val lists =
            DesktopRuleSetStore(
                root.resolve("state/ozero/rulesets"),
                null,
                { _, _ -> error("Unexpected list refresh") },
                { RuleSetValidator {} },
            )
        setContent {
            OzeroDesktopTheme(languageTag = language()) {
                Box(Modifier.size(1000.dp, 700.dp)) {
                    DesktopRoutingScreen(
                        state = state,
                        availableEngineIds = listOf("warp"),
                        ruleSets = lists,
                        checker = DesktopRoutingChecker { _, _ -> error("Unexpected route check") },
                        runningProcesses = processes,
                        selectedMode = mode,
                        onModeChange = {},
                        onExport = {},
                    )
                }
            }
        }
        waitForIdle()
    }

    @Test
    fun `changing language keeps an invalid group draft and its correction saves once`() = runComposeUiTest {
        val original = RoutingPresets.fullTunnel()
        store().saveConfig(original)
        val state = DesktopRoutingEditorState(store(), "Linux")
        val locale = mutableStateOf("ru")
        show(state, language = { locale.value })
        onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performScrollTo().performClick()
        val name = onNode(hasSetTextAction() and hasText("Название группы"))
        name.performScrollTo().performTextReplacement("Retained")
        onNodeWithText("Порты (443 или 1000:2000)").performScrollTo().performTextReplacement("100001")
        onNodeWithText("Сохранить").performScrollTo().performClick()
        onNodeWithText("Проверьте порт. Допустимы значения от 1 до 65535.").performScrollTo().assertExists()
        runOnIdle { locale.value = "en" }
        onNodeWithText("Enter a port from 1 to 65535.").performScrollTo().assertExists()
        onNodeWithText("Проверьте порт. Допустимы значения от 1 до 65535.").assertDoesNotExist()
        assertEquals(original, store().loadConfig())
        onNodeWithText("Ports (443 or 1000:2000)").performScrollTo().performTextReplacement("8443")
        onNodeWithText("Save").performScrollTo().performClick()
        waitForIdle()
        val saved = store().loadConfig()
        assertEquals(original.groups.size + 1, saved.groups.size)
        assertEquals("Retained", saved.groups.last().name)
        assertEquals(listOf(8443), saved.groups.last().sources.ports)
    }

    @Test
    fun `Windows resolves a migrated LAN conflict without enabling Direct or losing rules`() =
        runComposeUiTest {
            val rule = DesktopRoutingRule(
                id = "blocked",
                priority = 1,
                enabled = true,
                domains = listOf("blocked.example"),
                action = DesktopRoutingAction.BLOCK,
            )
            val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, listOf(rule), "singbox")
            store().save(policy)
            val state = DesktopRoutingEditorState(store(), "Windows 11")
            val migrated = DesktopRoutingConfigJson.fromLegacy(policy)
            assertFalse(migrated.privateDirect)
            show(state, DesktopSplitTunnelMode.BYPASS_LAN)
            val warning = "Обход локальной сети несовместим с запретом прямого доступа к ней."
            val allow = "Разрешить обход локальной сети"
            onNodeWithText(warning).assertExists()
            assertEquals(policy, store().load())
            onNodeWithTag(DesktopRoutingScreenTags.PRIVATE_DIRECT).assertIsNotEnabled()
            runOnIdle {
                Files.move(policyFile, root.resolve("original.json"))
                Files.createDirectory(policyFile)
            }
            onNodeWithText(allow).performScrollTo().performClick()
            waitForIdle()
            assertFalse(state.valid)
            assertEquals(migrated, state.config)
            onNodeWithText(warning).assertExists()
            runOnIdle { Files.delete(policyFile) }
            onNodeWithText(allow).performScrollTo().performClick()
            waitForIdle()
            assertTrue(state.valid)
            assertEquals(migrated.copy(privateDirect = true), store().loadConfig())
            onNodeWithText(warning).assertDoesNotExist()
            onNodeWithText(allow).assertDoesNotExist()
            onNodeWithTag(DesktopRoutingScreenTags.FINAL_ACTION + "direct").assertDoesNotExist()
            onNodeWithTag(DesktopRoutingScreenTags.PRIVATE_DIRECT).assertIsNotEnabled()
        }

    @Test
    fun `failed process enumeration can be retried and a path match can be saved`() =
        runComposeUiTest {
            store().saveConfig(RoutingConfig())
            val state = DesktopRoutingEditorState(store(), "Linux")
            val calls = AtomicInteger()
            show(state) {
                if (calls.incrementAndGet() == 1) error("Process discovery failed")
                listOf(DesktopRunningProcess("fixture-browser", "/opt/fixture/special"))
            }
            onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performScrollTo().performClick()
            onNodeWithText("Выбрать из запущенных процессов").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Не удалось прочитать список. Закройте и откройте его ещё раз.")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Скрыть список процессов").performScrollTo().performClick()
            onNodeWithText("Выбрать из запущенных процессов").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Поиск процесса").fetchSemanticsNodes().isNotEmpty()
            }
            onNode(hasSetTextAction() and hasText("Поиск процесса")).performScrollTo().performTextReplacement("special")
            onNodeWithText("fixture-browser — /opt/fixture/special").performScrollTo().performClick()
            onNodeWithText("Сохранить").performScrollTo().performClick()
            waitForIdle()
            assertEquals(2, calls.get())
            assertEquals(
                listOf("fixture-browser"),
                store()
                    .loadConfig()
                    .groups
                    .single()
                    .sources.processNames,
            )
        }

    @Test
    fun `failed persistence keeps the group form editable and retry creates exactly one group`() =
        runComposeUiTest {
            val initial = RoutingPresets.fullTunnel()
            store().saveConfig(initial)
            val state = DesktopRoutingEditorState(store(), "Linux")
            show(state)
            onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performScrollTo().performClick()
            onNode(hasSetTextAction() and hasText("Название группы")).performScrollTo().performTextReplacement("Retry")
            runOnIdle {
                Files.delete(policyFile)
                Files.createDirectory(policyFile)
            }
            onNodeWithText("Сохранить").performScrollTo().performClick()
            waitForIdle()
            assertFalse(state.valid)
            assertEquals(initial, state.config)
            onNode(hasSetTextAction() and hasText("Название группы")).assertExists()
            runOnIdle { Files.delete(policyFile) }
            onNodeWithText("Сохранить").performScrollTo().performClick()
            waitForIdle()
            assertTrue(state.valid)
            assertEquals(
                "Retry",
                store()
                    .loadConfig()
                    .groups
                    .last()
                    .name,
            )
            assertEquals(initial.groups.size + 1, store().loadConfig().groups.size)
        }

    @Test
    fun `confirmed import that cannot persist blocks operation until the user retries`() =
        runComposeUiTest {
            val original = RoutingPresets.russia()
            val next = RoutingPresets.fullTunnel()
            store().saveConfig(original)
            val state = DesktopRoutingEditorState(store(), "Linux")
            show(state)
            onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performScrollTo().performClick()
            onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON)
                .performScrollTo()
                .performTextReplacement(DesktopRoutingConfigJson.toJson(next))
            onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).performScrollTo().performClick()
            runOnIdle {
                Files.delete(policyFile)
                Files.createDirectory(policyFile)
            }
            onNodeWithText("Заменить").performClick()
            waitForIdle()
            assertFalse(state.valid)
            assertEquals(next, state.config)
            assertTrue(Files.isDirectory(policyFile))
            runOnIdle { Files.delete(policyFile) }
            onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).performScrollTo().performClick()
            onNodeWithText("Заменить").performClick()
            waitForIdle()
            assertTrue(state.valid)
            assertEquals(next, store().loadConfig())
        }
}
