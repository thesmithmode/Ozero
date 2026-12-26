package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.SettingsDropdown
import ru.ozero.app.ui.settings.SettingsOptionCard
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.shared.routing.RoutingActionSelector
import ru.ozero.shared.routing.RoutingGroupRow
import ru.ozero.shared.routing.RoutingRulePreviewCard
import ru.ozero.shared.routing.RoutingRulePreviewResult
import ru.ozero.shared.routing.defaultRoutingActionLabel
import ru.ozero.shared.routing.routingRulePreviewMessage
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.desktop.awaitUi

@OptIn(ExperimentalTestApi::class)
class SharedRoutingPreviewRecoveryTest {
    @Test
    fun `preview explains invalid matched default and uncertain results`() {
        val group = RoutingGroup(
            id = "work",
            name = "Работа",
            enabled = true,
            action = RoutingGroupAction.Block,
            sources = RoutingGroupSources(domains = listOf("example.org")),
        )
        assertTrue(routingRulePreviewMessage(RoutingRulePreviewResult.InvalidDomain).contains("корректный домен"))
        assertEquals(
            "Первое совпадение: 2. Работа → Блокировать",
            routingRulePreviewMessage(RoutingRulePreviewResult.Match(group, 2)),
        )
        assertEquals(
            "Группы не совпали → Напрямую",
            routingRulePreviewMessage(RoutingRulePreviewResult.Default(RoutingGroupAction.Direct)),
        )
        val uncertain = RoutingRulePreviewResult.Uncertain(group, 2, listOf("порт"), RoutingGroupAction.Auto)
        val message = routingRulePreviewMessage(uncertain)
        assertTrue(message.contains("Группа 2: Работа"))
        assertTrue(message.contains("порт"))
        assertTrue(message.contains("Текущий движок"))
        val unknown = routingRulePreviewMessage(RoutingRulePreviewResult.Uncertain(null, null, listOf("сеть")))
        assertTrue(unknown.startsWith("Результат не определён"))
    }

    @Test
    fun `changing a query clears the previous result and checks the new input`() = runComposeUiTest {
        val queries = mutableListOf<String>()
        setContent {
            OzeroDesktopTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingRulePreviewCard(
                        config = RoutingConfig(),
                        preview = { _, input ->
                            synchronized(queries) { queries += input }
                            "Результат $input"
                        },
                    )
                }
            }
        }
        onNodeWithText("Проверить").assertIsNotEnabled()
        val input = onNodeWithTag("routing_rule_preview_domain")
        input.performTextReplacement("first.example")
        onNodeWithText("Проверить").performScrollTo().performClick()
        awaitUi(timeoutMillis = 5_000) {
            onAllNodesWithTag("routing_rule_preview_result").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Результат first.example").assertExists()
        input.performTextReplacement("second.example")
        onNodeWithTag("routing_rule_preview_result").assertDoesNotExist()
        onNodeWithText("Проверить").performScrollTo().performClick()
        awaitUi(timeoutMillis = 5_000) {
            onAllNodesWithTag("routing_rule_preview_result").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Результат second.example").assertExists()
        assertEquals(listOf("first.example", "second.example"), synchronized(queries) { queries.toList() })
    }

    @Test
    fun `unavailable route remains visible and can be replaced`() = runComposeUiTest {
        var selected by mutableStateOf(RoutingGroupAction.Direct)
        setContent {
            OzeroDesktopTheme {
                Column(Modifier.size(900.dp, 700.dp)) {
                    RoutingActionSelector(
                        selected = selected,
                        engines = listOf("warp", "warp"),
                        directAllowed = false,
                        label = ::defaultRoutingActionLabel,
                        onSelect = { selected = it },
                    )
                }
            }
        }
        onNodeWithText("Прямой маршрут недоступен в текущем режиме.").assertExists()
        onNodeWithText("Напрямую").assertIsNotEnabled()
        onNodeWithText("Движок warp").performClick().assertIsSelected()
        assertEquals(RoutingGroupAction.engine("warp"), selected)
        onNodeWithText("Прямой маршрут недоступен в текущем режиме.").assertDoesNotExist()
    }

    @Test
    fun `preview failure can be retried without changing the domain`() = runComposeUiTest {
        val attempts = AtomicInteger()
        setContent {
            OzeroDesktopTheme {
                RoutingRulePreviewCard(
                    config = RoutingConfig(),
                    preview = { _, _ ->
                        if (attempts.incrementAndGet() == 1) error("unavailable")
                        "Проверка завершена"
                    },
                )
            }
        }
        onNodeWithTag("routing_rule_preview_domain").performTextReplacement("example.org")
        onNodeWithText("Проверить").performClick()
        awaitUi(timeoutMillis = 5_000) {
            onAllNodesWithTag("routing_rule_preview_result").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Не удалось проверить правило. Повторите попытку.").assertExists()
        onNodeWithText("Проверить").assertIsEnabled().performClick()
        awaitUi(timeoutMillis = 5_000) {
            onAllNodesWithText("Проверка завершена").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(2, attempts.get())
    }

    @Test
    fun `missing engine remains visible and cannot be selected again`() = runComposeUiTest {
        var selected by mutableStateOf(RoutingGroupAction.engine("missing"))
        setContent {
            OzeroDesktopTheme {
                Column {
                    RoutingActionSelector(
                        selected = selected,
                        engines = listOf("warp"),
                        directAllowed = true,
                        label = ::defaultRoutingActionLabel,
                        onSelect = { selected = it },
                    )
                }
            }
        }
        onNodeWithText("Движок missing").assertIsSelected().assertIsNotEnabled()
        onNodeWithText("Выбранный движок недоступен. Выберите доступное действие.").assertExists()
        onNodeWithText("Движок warp").performClick().assertIsSelected()
        onNodeWithText("Выбранный движок недоступен. Выберите доступное действие.").assertDoesNotExist()
        assertEquals(RoutingGroupAction.engine("warp"), selected)
    }

    @Test
    fun `compact options and unknown dropdown selection respect disabled state`() = runComposeUiTest {
        var enabled by mutableStateOf(true)
        var choice by mutableStateOf("missing")
        var choices by mutableStateOf(listOf("a" to "First", "b" to "Second"))
        var selected by mutableStateOf(false)
        setContent {
            OzeroDesktopTheme {
                Column {
                    SettingsOptionCard("Compact", selected, enabled, { selected = true }, compact = true)
                    SettingsDropdown("Choice", choice, choices, enabled) {
                        choice = it
                    }
                }
            }
        }
        onNodeWithText("Compact").performClick().assertIsSelected()
        onNodeWithText("Choice").assertExists()
        onNodeWithText("Выбор недоступен").performClick()
        onNodeWithText("Second").assertExists()
        runOnIdle { enabled = false }
        onNodeWithText("Compact").assertIsNotEnabled()
        runOnIdle { enabled = true }
        onNodeWithText("Second").assertDoesNotExist()
        runOnIdle { choices = emptyList() }
        onNodeWithText("Выбор недоступен").assertIsNotEnabled()
        runOnIdle { choices = listOf("a" to "First", "b" to "Second") }
        assertEquals("missing", choice)
        runOnIdle { choice = "a" }
        onNodeWithText("First").performClick()
        onNodeWithText("Second").performClick()
        assertEquals("b", choice)
    }

    @Test
    fun `routing row keeps an enabled invalid group removable while preventing unsafe activation`() = runComposeUiTest {
        var active by mutableStateOf(false)
        var editable by mutableStateOf(true)
        val moves = mutableListOf<Int>()
        var removals = 0
        setContent {
            OzeroDesktopTheme {
                RoutingGroupRow(
                    name = "Работа",
                    priority = "1",
                    summary = "Список недоступен",
                    enabled = active,
                    canMoveUp = false,
                    canMoveDown = true,
                    editable = editable,
                    canEnable = false,
                    switchModifier = Modifier.testTag("group-switch"),
                    onToggle = { active = it },
                    onMove = { moves += it },
                    onEdit = {},
                    onRemove = { removals++ },
                )
            }
        }
        onNodeWithTag("group-switch").assertIsNotEnabled()
        onNodeWithText("↑").assertIsNotEnabled()
        onNodeWithText("↓").performClick()
        assertEquals(listOf(1), moves)
        onNodeWithText("Удалить").performClick()
        assertEquals(1, removals)
        runOnIdle { active = true }
        onNodeWithTag("group-switch").assertIsEnabled()
        runOnIdle { editable = false }
        onNodeWithTag("group-switch").assertIsNotEnabled()
        onNodeWithText("Удалить").assertIsNotEnabled()
        onNodeWithText("Редактировать").assertIsNotEnabled()
        onNodeWithText("↓").assertIsNotEnabled()
        runOnIdle { editable = true }
        onNodeWithText("Удалить").assertIsEnabled()
    }
}
