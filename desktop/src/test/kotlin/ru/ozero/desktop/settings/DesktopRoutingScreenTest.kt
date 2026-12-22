package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RoutingCheckResult
import ru.ozero.desktop.vpn.routing.RuleSetFetcher
import ru.ozero.desktop.vpn.routing.RuleSetStatus
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RoutingPolicyEditorTags
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RuleSetKind

@OptIn(ExperimentalTestApi::class)
class DesktopRoutingScreenTest {
    @TempDir
    lateinit var root: Path

    private val ruleSetBytes = "SRS".toByteArray() + ByteArray(64) { it.toByte() }
    private var now = Instant.parse("2026-12-14T10:00:00Z")
    private fun store() = DesktopRoutingPolicyStore(root.resolve("config/routing-policy.json"))
    private fun ruleSets(fetcher: RuleSetFetcher = RuleSetFetcher { _, _ -> ruleSetBytes }) =
        DesktopRuleSetStore(root.resolve("state/ozero/rulesets"), null, fetcher, { ru.ozero.desktop.vpn.routing.RuleSetValidator {} }) { now }

    private fun ComposeUiTest.show(
        state: DesktopRoutingEditorState,
        ruleSets: DesktopRuleSetStore = ruleSets(),
        checker: DesktopRoutingChecker = DesktopRoutingChecker { config, value ->
            RoutingCheckResult(config.groups.firstOrNull(), RoutingGroupAction.Direct, listOf(value))
        },
        processes: List<DesktopRunningProcess> = emptyList(),
        exported: MutableList<String> = mutableListOf(),
        modes: MutableList<DesktopSplitTunnelMode> = mutableListOf(),
    ) {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(1000.dp, 700.dp)) {
                    DesktopRoutingScreen(
                        state = state,
                        availableEngineIds = listOf("warp", "masque"),
                        ruleSets = ruleSets,
                        checker = checker,
                        runningProcesses = { processes },
                        selectedMode = DesktopSplitTunnelMode.ALL,
                        onModeChange = { modes += it },
                        onExport = { exported += it },
                        zone = ZoneOffset.ofHours(1),
                    )
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.field(label: String) = onNode(hasSetTextAction() and hasText(label))

    private fun ComposeUiTest.inside(tag: String, text: String) =
        onNode(hasText(text) and hasClickAction() and hasAnyAncestor(hasTestTag(tag)))

    @Test
    fun `encrypted DNS selection is persisted by the routing screen`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state)
        onNodeWithTag("routing_dns_provider_google").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag("routing_dns_provider_google").assertIsSelected()
        assertEquals(ru.ozero.shared.routingui.DnsProvider.GOOGLE, store().loadConfig().dnsProvider)
    }

    @Test
    fun `check summary reports priority only for a group still in the current policy`() {
        val sources = RoutingGroupSources(domains = listOf("example.org"))
        val first = RoutingGroup("first", "First", true, RoutingGroupAction.Auto, sources)
        val second = RoutingGroup("second", "Second", true, RoutingGroupAction.Block, sources)
        val config = RoutingConfig(groups = listOf(first, second))
        val result = RoutingCheckResult(second, RoutingGroupAction.Block, listOf("geosite:missing"))
        assertEquals(
            "Группа «Second» → Блокировать\nПервое совпадение, приоритет 2\n" +
                "Не загружены списки: geosite:missing — нажмите «Обновить».",
            routingCheckMessage(result, config),
        )
        val head = "Группа «Second» → Блокировать\nНе загружены списки: geosite:missing — нажмите «Обновить»."
        assertEquals(head, routingCheckMessage(result, config.copy(groups = listOf(first))))
        assertEquals(head, routingCheckMessage(result))
        assertEquals(
            "Ни одна группа не совпала → маршрут по умолчанию: Блокировать",
            routingCheckMessage(RoutingCheckResult(null, RoutingGroupAction.Block), config),
        )
    }

    @Test
    fun `editing a saved group retains an unavailable engine and its protocol filter`() = runComposeUiTest {
        val group = RoutingGroup(
            "custom", "Custom", true, RoutingGroupAction.engine("opera"),
            RoutingGroupSources(protocols = listOf("tls")),
        )
        store().saveConfig(RoutingConfig(groups = listOf(group)))
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state)
        onNodeWithText("Движок Opera · протоколов: 1").assertExists()
        inside(DesktopRoutingScreenTags.GROUP + group.id, "Изменить").performScrollTo().performClick()
        waitForIdle()
        inside(DesktopRoutingScreenTags.EDITOR, "Движок Opera").assertIsSelected()
        field("Название").performScrollTo().performTextReplacement("Renamed")
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        assertEquals(group.copy(name = "Renamed"), store().loadConfig().groups.single())
    }

    @Test
    fun `cancel a new group without touching priority or storage`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        assertTrue(state.applyRussiaPreset())
        val original = state.config
        show(state)
        onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performScrollTo().performClick()
        field("Название").performScrollTo().performTextReplacement("Draft")
        assertEquals(original, store().loadConfig())
        onNodeWithText("Отмена").performScrollTo().performClick()
        waitForIdle()
        assertEquals(original, state.config)
        assertEquals(original, store().loadConfig())
    }

    @Test
    fun `reopening a changed group discards stale draft without overwriting newer settings`() = runComposeUiTest {
        val group = RoutingGroup(
            "group", "Исходная", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        store().saveConfig(RoutingConfig(groups = listOf(group)))
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state)
        val groupTag = DesktopRoutingScreenTags.GROUP + group.id
        inside(groupTag, "Изменить").performScrollTo().performClick()
        field("Название").performScrollTo().performTextReplacement("Черновик")
        inside(groupTag, "Изменить").performScrollTo().performClick()
        field("Название").assertTextContains("Черновик")
        onNodeWithTag(DesktopRoutingScreenTags.GROUP_SWITCH + group.id).performScrollTo().performClick()
        onNodeWithText("Сохранить").performScrollTo().performClick()
        onNodeWithText("Группа была изменена. Откройте её заново.").performScrollTo().assertExists()
        assertEquals(group.copy(enabled = false), store().loadConfig().groups.single())
        inside(groupTag, "Изменить").performScrollTo().performClick()
        field("Название").assertTextContains("Исходная")
        field("Название").performScrollTo().performTextReplacement("Новое")
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        assertEquals(group.copy(name = "Новое", enabled = false), store().loadConfig().groups.single())
    }

    @Test
    fun `selected processes remain removable when missing or hidden by search and result limit`() = runComposeUiTest {
        val group = RoutingGroup(
            "group", "Processes", true, RoutingGroupAction.Auto,
            RoutingGroupSources(processNames = listOf("missing", "app35")),
        )
        store().saveConfig(RoutingConfig(groups = listOf(group)))
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state, processes = (0..40).map { DesktopRunningProcess("app$it", "/opt/app$it") })
        inside(DesktopRoutingScreenTags.GROUP + group.id, "Изменить").performScrollTo().performClick()
        onNodeWithText("Выбрать из запущенных процессов").performScrollTo().performClick()
        field("Поиск процесса").performScrollTo().performTextReplacement("app0")
        onNodeWithTag("desktop_routing_selected_process_missing").performScrollTo().performClick()
        onNodeWithTag("desktop_routing_selected_process_app35").performScrollTo().assertExists()
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf("app35"), store().loadConfig().groups.single().sources.processNames)
    }

    @Test
    fun `advanced route fields survive saving together`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        assertTrue(state.applyFullTunnelPreset())
        show(state)
        onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performScrollTo().performClick()
        waitForIdle()
        field("Название").performScrollTo().performTextReplacement("Custom")
        field("Ключевые слова в домене").performScrollTo().performTextReplacement("stream")
        field("Регулярные выражения").performScrollTo().performTextReplacement("^example")
        field("IP-адреса и подсети").performScrollTo().performTextReplacement("192.0.2.0/24")
        field("Процессы (имя файла)").performScrollTo().performTextReplacement("client")
        field("Процессы (полный путь)").performScrollTo().performTextReplacement("/opt/client")
        field("UID пользователей Linux").performScrollTo().performTextReplacement("1234")
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertDoesNotExist()
        with(store().loadConfig().groups.single().sources) {
            assertEquals(listOf("stream"), domainKeywords)
            assertEquals(listOf("^example"), domainRegexes)
            assertEquals(listOf("192.0.2.0/24"), ipCidrs)
            assertEquals(listOf("client"), processNames)
            assertEquals(listOf("/opt/client"), processPaths)
            assertEquals(listOf(1234), userIds)
        }
    }

    @Test
    fun `check is cleared when input or policy changes and can be retried`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(
            state,
            checker = DesktopRoutingChecker { _, value ->
                RoutingCheckResult(null, RoutingGroupAction.Direct, listOf(value))
            },
        )
        val input = onNodeWithTag(DesktopRoutingScreenTags.CHECK_INPUT)
        val result = onNodeWithTag(DesktopRoutingScreenTags.CHECK_RESULT)
        input.performScrollTo().performTextInput("youtube")
        onNodeWithText("Проверить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag(DesktopRoutingScreenTags.CHECK_RESULT).fetchSemanticsNodes().isNotEmpty()
        }
        input.performScrollTo().performTextReplacement("example2")
        result.assertDoesNotExist()
        onNodeWithText("Проверить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag(DesktopRoutingScreenTags.CHECK_RESULT).fetchSemanticsNodes().isNotEmpty()
        }
        runOnIdle { state.setPrivateDirect(!state.config.privateDirect) }
        result.assertDoesNotExist()
        input.assertTextContains("example2")
        onNodeWithText("Проверить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag(DesktopRoutingScreenTags.CHECK_RESULT).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun `rule set refresh clears previous check and preserves input`() = runComposeUiTest {
        show(DesktopRoutingEditorState(store(), "Linux"))
        val input = onNodeWithTag(DesktopRoutingScreenTags.CHECK_INPUT)
        input.performScrollTo().performTextInput("youtube.com")
        onNodeWithText("Проверить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag(DesktopRoutingScreenTags.CHECK_RESULT).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Обновить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText("Обновлено списков:", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag(DesktopRoutingScreenTags.CHECK_RESULT).assertDoesNotExist()
        input.assertTextContains("youtube.com")
    }

    @Test
    fun `late check cannot restore result after input changes`() = runComposeUiTest {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        show(
            DesktopRoutingEditorState(store(), "Linux"),
            checker = DesktopRoutingChecker { _, value ->
                if (value == "youtube") {
                    started.countDown()
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    finished.countDown()
                }
                RoutingCheckResult(null, RoutingGroupAction.Direct, listOf(value))
            },
        )
        val input = onNodeWithTag(DesktopRoutingScreenTags.CHECK_INPUT)
        try {
            input.performScrollTo().performTextInput("youtube")
            onNodeWithText("Проверить").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { started.count == 0L }
            input.performScrollTo().performTextReplacement("example2")
        } finally {
            release.countDown()
        }
        waitUntil(timeoutMillis = 5_000) { finished.count == 0L }
        waitForIdle()
        onNodeWithTag(DesktopRoutingScreenTags.CHECK_RESULT).assertDoesNotExist()
        onNodeWithText("Проверить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag(DesktopRoutingScreenTags.CHECK_RESULT).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun `check failure without a message still explains the result`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state, checker = DesktopRoutingChecker { _, _ -> throw java.io.IOException() })
        onNodeWithTag(DesktopRoutingScreenTags.CHECK_INPUT).performScrollTo().performTextInput("example")
        onNodeWithText("Проверить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag(DesktopRoutingScreenTags.CHECK_RESULT).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag(DesktopRoutingScreenTags.CHECK_RESULT).assertTextEquals("Не удалось проверить.")
    }

    @Test
    fun `group list toggles, reorders, removes and sets the default route`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        val modes = mutableListOf<DesktopSplitTunnelMode>()
        show(state, modes = modes)
        onNodeWithTag(DesktopRoutingScreenTags.GROUP_SWITCH + "ru-google").performScrollTo().performClick()
        waitForIdle()
        assertFalse(store().loadConfig().groups.single { it.id == "ru-google" }.enabled)
        onNodeWithTag(DesktopRoutingScreenTags.GROUP_SWITCH + "ru-ads").performScrollTo().performClick()
        waitForIdle()
        assertTrue(store().loadConfig().groups.first().enabled)
        onNodeWithTag(DesktopRoutingScreenTags.FINAL_ACTION + "engine_warp").performScrollTo().performClick()
        waitForIdle()
        assertEquals(RoutingGroupAction.engine("warp"), store().loadConfig().finalAction)
        onNodeWithTag(DesktopRoutingScreenTags.FINAL_ACTION + "block").performScrollTo().performClick()
        waitForIdle()
        assertEquals(RoutingGroupAction.Block, store().loadConfig().finalAction)
        onNodeWithTag(DesktopRoutingScreenTags.PRIVATE_DIRECT).performScrollTo().performClick()
        waitForIdle()
        assertFalse(store().loadConfig().privateDirect)
        onNodeWithText("Всё через VPN").performScrollTo().performClick()
        waitForIdle()
        assertEquals(RoutingPresets.fullTunnel(), store().loadConfig())
        onNodeWithText("Групп пока нет: весь трафик идёт по маршруту по умолчанию.").assertExists()
        onNodeWithText("Пресет «Россия»").performScrollTo().performClick()
        waitForIdle()
        assertEquals(RoutingPresets.russia(), store().loadConfig())
        inside(DesktopRoutingScreenTags.GROUP + "ru-ads", "↓").performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf("ru-malware", "ru-ads"), store().loadConfig().groups.take(2).map { it.id })
        inside(DesktopRoutingScreenTags.GROUP + "ru-ads", "↑").performScrollTo().performClick()
        waitForIdle()
        assertEquals("ru-ads", store().loadConfig().groups.first().id)
        inside(DesktopRoutingScreenTags.GROUP + "ru-ads", "Удалить").performScrollTo().performClick()
        waitForIdle()
        assertFalse(store().loadConfig().groups.any { it.id == "ru-ads" })
        onNodeWithText("Обход локальной сети").performScrollTo().performClick()
        assertEquals(listOf(DesktopSplitTunnelMode.BYPASS_LAN), modes)
    }

    @Test
    fun `group editor builds a group from the catalog, typed values and a picked process`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        assertTrue(state.applyFullTunnelPreset())
        val telegram = DesktopRunningProcess("telegram-desktop", "/opt/Telegram/telegram-desktop")
        show(state, processes = listOf(telegram, DesktopRunningProcess("curl", "/usr/bin/curl")))
        onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertExists()
        field("Название").performScrollTo().performTextReplacement("Мессенджеры")
        onNodeWithTag(DesktopRoutingScreenTags.CATALOG_SEARCH).performScrollTo().performTextInput("telegram")
        waitForIdle()
        onNodeWithTag(DesktopRoutingScreenTags.CATALOG_ENTRY + "geosite:telegram").performScrollTo().performClick()
        field("Домены с поддоменами").performScrollTo().performTextInput("t.me")
        field("Порты (443 или 1000:2000)").performScrollTo().performTextInput("443")
        onNodeWithText("Выбрать из запущенных процессов").performScrollTo().performClick()
        waitForIdle()
        field("Поиск процесса").performScrollTo().performTextInput("telegram")
        waitForIdle()
        onNodeWithText("curl — /usr/bin/curl").assertDoesNotExist()
        onNodeWithText("telegram-desktop — /opt/Telegram/telegram-desktop").performScrollTo().performClick()
        onNodeWithText("Очистить выбор").performScrollTo().performClick()
        onNodeWithText("Выбрано имён процессов: 0").assertExists()
        field("Поиск процесса").assertTextContains("telegram")
        onNodeWithText("telegram-desktop — /opt/Telegram/telegram-desktop").performScrollTo().performClick()
        field("Поиск процесса").performScrollTo().performTextReplacement("nothing")
        waitForIdle()
        onNodeWithText("Процессы не найдены").assertExists()
        onNodeWithText("Скрыть список процессов").performScrollTo().performClick()
        inside(DesktopRoutingScreenTags.EDITOR, "Блокировать").performScrollTo().performClick()
        onNodeWithText("Через VPN").performScrollTo().performClick()
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertDoesNotExist()
        val group = store().loadConfig().groups.single()
        assertEquals("Мессенджеры", group.name)
        assertTrue(group.enabled)
        assertEquals(RoutingGroupAction.Block, group.action)
        assertEquals(listOf("geosite:telegram"), group.sources.ruleSets)
        assertEquals(listOf("t.me"), group.sources.domainSuffixes)
        assertEquals(listOf(443), group.sources.ports)
        assertEquals(listOf("telegram-desktop"), group.sources.processNames)
        onNodeWithText("Блокировать · списков: 1, доменов: 1, портов: 1, процессов: 1").assertExists()

        inside(DesktopRoutingScreenTags.GROUP + group.id, "Изменить").performScrollTo().performClick()
        waitForIdle()
        field("Домены (точное совпадение)").performScrollTo().performTextInput("bad domain")
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Проверьте поле «домен».").assertExists()
        onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertExists()
        onNodeWithText("Отмена").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertDoesNotExist()
        assertEquals(group, store().loadConfig().groups.single())

        inside(DesktopRoutingScreenTags.GROUP + group.id, "Изменить").performScrollTo().performClick()
        waitForIdle()
        inside(DesktopRoutingScreenTags.GROUP + group.id, "Удалить").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertDoesNotExist()
        assertTrue(store().loadConfig().groups.isEmpty())
    }

    @Test
    fun `check, rule-set refresh and import export cards`() = runComposeUiTest {
        store().saveConfig(
            RoutingConfig(
                groups = listOf(
                    RoutingGroup(
                        "ads", "Реклама", true, RoutingGroupAction.Direct,
                        RoutingGroupSources(domains = listOf("t.me")),
                    ),
                ),
                privateDirect = false,
            ),
        )
        val state = DesktopRoutingEditorState(store(), "Linux")
        val exported = mutableListOf<String>()
        show(state, exported = exported)
        onNodeWithTag(DesktopRoutingScreenTags.CHECK_INPUT).performScrollTo().performTextInput("t.me")
        onNodeWithText("Проверить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag(DesktopRoutingScreenTags.CHECK_RESULT).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag(
            DesktopRoutingScreenTags.CHECK_RESULT,
        ).assertTextContains("Группа «Реклама» → Напрямую", substring = true)
        onNodeWithTag(
            DesktopRoutingScreenTags.RULE_SETS,
        ).assertTextEquals("Ещё не обновлялись — используются списки из пакета.")
        onNodeWithText(ruleSetSummary(ruleSets().status(state.config))).assertExists()
        onNodeWithText("Обновить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText("Обновлено списков:", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag(DesktopRoutingScreenTags.RULE_SETS).assertTextEquals("Обновлены: 14.12.2026 11:00")
        onNodeWithText("Показать списки").performScrollTo().performClick()
        onNodeWithText("Telegram: загружен · 1 КБ").assertExists()
        onNodeWithText("Скрыть списки").performScrollTo().performClick()

        onNodeWithTag(RoutingPolicyEditorTags.EXPORT).performScrollTo().performClick()
        assertEquals(listOf(DesktopRoutingConfigJson.toJson(state.config)), exported)
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performScrollTo().performClick()
        onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).assertIsNotEnabled()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).performScrollTo().performTextInput("{")
        onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).performScrollTo().performClick()
        waitForIdle()
        val importError = onNodeWithText("Некорректный JSON. Проверьте синтаксис и повторите импорт.")
        importError.assertIsDisplayed()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON)
            .performTextReplacement(DesktopRoutingConfigJson.toJson(RoutingPresets.fullTunnel()))
        waitForIdle()
        importError.assertDoesNotExist()
        onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Заменить текущую политику?").assertIsDisplayed()
        onNodeWithText("Заменить").performClick()
        waitForIdle()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).assertDoesNotExist()
        assertEquals(RoutingPresets.fullTunnel(), store().loadConfig())
    }

    @Test
    fun `import requires confirmation and cannot replace a changed policy`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        val original = state.config
        show(state)
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performScrollTo().performClick()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).performScrollTo()
            .performTextInput(DesktopRoutingConfigJson.toJson(RoutingPresets.fullTunnel()))
        onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).performScrollTo().performClick()
        onNodeWithText("Заменить текущую политику?").assertIsDisplayed()
        assertEquals(original, state.config)
        onNodeWithText("Отмена").performClick()
        assertEquals(original, state.config)
        onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).performScrollTo().performClick()
        runOnIdle { state.setPrivateDirect(!state.config.privateDirect) }
        val changed = state.config
        onNodeWithText("Заменить").assertIsNotEnabled()
        onNodeWithText("Отмена").performClick()
        assertEquals(changed, state.config)
    }

    @Test
    fun `failed checks and refreshes are reported`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(
            state,
            ruleSets = ruleSets { _, _ -> throw java.io.IOException("offline") },
            checker = DesktopRoutingChecker { _, _ ->
                throw IllegalArgumentException("Введите домен, например telegram.org")
            },
        )
        onNodeWithTag(DesktopRoutingScreenTags.CHECK_INPUT).performScrollTo().performTextInput("???")
        onNodeWithText("Проверить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag(DesktopRoutingScreenTags.CHECK_RESULT).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag(DesktopRoutingScreenTags.CHECK_RESULT).assertTextEquals("Введите домен, например telegram.org")
        onNodeWithText("Обновить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText("не удалось:", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag(
            DesktopRoutingScreenTags.RULE_SETS,
        ).assertTextEquals("Ещё не обновлялись — используются списки из пакета.")
    }

    @Test
    fun `rule list refresh recovers when the cache directory becomes writable`() = runComposeUiTest {
        val lists = ruleSets()
        Files.createDirectories(lists.cacheDirectory.parent)
        Files.createFile(lists.cacheDirectory)
        show(DesktopRoutingEditorState(store(), "Linux"), ruleSets = lists)
        onNodeWithText("Обновить").performScrollTo().performClick()
        val failure = "Не удалось обновить списки. Проверьте доступ к каталогу списков правил."
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText("Не удалось обновить списки", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText(failure).assertExists()
        assertNull(lists.lastUpdate())
        Files.delete(lists.cacheDirectory)
        onNodeWithText("Обновить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText("Обновлено списков:", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText(failure).assertDoesNotExist()
        onNodeWithTag(DesktopRoutingScreenTags.RULE_SETS).assertTextEquals("Обновлены: 14.12.2026 11:00")
        assertEquals(now, lists.lastUpdate())
    }

    @Test
    fun `failed group save shows one error and keeps the blocking reason until recovery`() = runComposeUiTest {
        val group = RoutingGroup(
            "custom", "Custom", true, RoutingGroupAction.Block,
            RoutingGroupSources(domainSuffixes = listOf("example.org")),
        )
        store().saveConfig(RoutingConfig(groups = listOf(group)))
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state)
        inside(DesktopRoutingScreenTags.GROUP + group.id, "Изменить").performScrollTo().performClick()
        waitForIdle()
        val directory = root.resolve("config")
        val backup = root.resolve("config-backup")
        Files.move(directory, backup)
        try {
            Files.writeString(directory, "blocked")
            onNodeWithText("Сохранить").performScrollTo().performClick()
            waitForIdle()
            val message = DesktopRoutingEditorState.SAVE_FAILED
            assertEquals(1, onAllNodesWithText(message).fetchSemanticsNodes().size)
            field("Название").performScrollTo().performTextReplacement("Updated")
            waitForIdle()
            assertEquals(message, state.error)
            assertEquals(1, onAllNodesWithText(message).fetchSemanticsNodes().size)
        } finally {
            Files.deleteIfExists(directory)
            Files.move(backup, directory)
        }
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText(DesktopRoutingEditorState.SAVE_FAILED).assertDoesNotExist()
        assertEquals("Updated", store().loadConfig().groups.single().name)
    }

    @Test
    fun `failed import save shows one error and closing the form preserves the blocking reason`() = runComposeUiTest {
        store().saveConfig(RoutingPresets.fullTunnel())
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state)
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performScrollTo().performClick()
        onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON).performScrollTo().performTextInput(state.exportJson())
        val directory = root.resolve("config")
        val backup = root.resolve("config-backup")
        Files.move(directory, backup)
        try {
            Files.writeString(directory, "blocked")
            onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT).performScrollTo().performClick()
            onNodeWithText("Заменить").performClick()
            waitForIdle()
            val message = DesktopRoutingEditorState.SAVE_FAILED
            assertEquals(1, onAllNodesWithText(message).fetchSemanticsNodes().size)
            onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performScrollTo().performClick()
            waitForIdle()
            assertEquals(message, state.error)
            assertEquals(1, onAllNodesWithText(message).fetchSemanticsNodes().size)
        } finally {
            Files.deleteIfExists(directory)
            Files.move(backup, directory)
        }
    }

    @Test
    fun `Windows editor retains a rejected legacy direct route until corrected`() = runComposeUiTest {
        val group = RoutingGroup(
            "legacy", "Legacy", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domainSuffixes = listOf("example.org")),
        )
        store().saveConfig(RoutingConfig(groups = listOf(group), finalAction = RoutingGroupAction.Auto))
        val state = DesktopRoutingEditorState(store(), "Windows 11")
        show(state)
        inside(DesktopRoutingScreenTags.GROUP + group.id, "Изменить").performScrollTo().performClick()
        waitForIdle()
        inside(DesktopRoutingScreenTags.EDITOR, "Напрямую").assertIsSelected()
        field("Название").performScrollTo().performTextReplacement("Updated")
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText(DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE).assertExists()
        assertEquals(group, store().loadConfig().groups.single())
        inside(DesktopRoutingScreenTags.EDITOR, "Текущий движок").performScrollTo().performClick()
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertDoesNotExist()
        val expected = group.copy(name = "Updated", action = RoutingGroupAction.Auto)
        assertEquals(expected, store().loadConfig().groups.single())
    }

    @Test
    fun `windows hides direct choices`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Windows 11")
        show(state)
        onNodeWithText("Пресет «Россия»").assertDoesNotExist()
        onNodeWithTag(DesktopRoutingScreenTags.FINAL_ACTION + "direct").assertDoesNotExist()
        onNodeWithTag(DesktopRoutingScreenTags.PRIVATE_DIRECT).assertIsNotEnabled()
        assertTrue(
            onNodeWithTag(
                DesktopRoutingScreenTags.FINAL_ACTION + "auto",
            ).fetchSemanticsNode().config[SemanticsProperties.Selected],
        )
        onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performScrollTo().performClick()
        waitForIdle()
        inside(DesktopRoutingScreenTags.EDITOR, "Напрямую").assertDoesNotExist()
        assertTrue(state.config.groups.isEmpty())
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        val added = state.config.groups.single()
        onNodeWithTag(DesktopRoutingScreenTags.GROUP_SWITCH + added.id).performScrollTo().performClick()
        waitForIdle()
        onNodeWithText(DesktopRoutingEditorState.EMPTY_GROUP_MESSAGE).assertExists()
    }

    @Test
    fun `labels and summaries`() {
        assertEquals("Движок WARP", routingActionLabel(RoutingGroupAction.engine("warp")))
        assertEquals(
            listOf(
                "Sing-box",
                "Opera",
                "MASQUE",
                "WARP",
                "FPTN",
                "URnetwork",
                "ByeDPI → Sing-box",
                "custom",
            ),
            listOf(
                "singbox",
                "opera",
                "masque",
                "warp",
                "fptn",
                "urnetwork",
                "byedpi-singbox",
                "custom",
            ).map(::desktopEngineLabel),
        )
        val group = RoutingGroup(
            "g", "Всё", true, RoutingGroupAction.Auto,
            RoutingGroupSources(
                remoteRuleSets = listOf(RemoteRuleSet("r", "https://example.com/r.srs", RuleSetKind.IP)),
                ipCidrs = listOf("10.0.0.0/8"), portRanges = listOf("1:2"), processPaths = listOf("/bin/a"),
                userIds = listOf(0), networks = listOf(RoutingNetwork.UDP),
            ),
        )
        assertEquals(
            "Текущий движок · списков: 1, подсетей: 1, портов: 1, процессов: 1, UID: 1, протоколов: 1",
            routingGroupSummary(group),
        )
        assertEquals(
            "Текущий движок · пусто",
            routingGroupSummary(RoutingGroup("e", "E", false, RoutingGroupAction.Auto)),
        )
        assertEquals(
            "Ни одна группа не совпала → маршрут по умолчанию: Блокировать",
            routingCheckMessage(RoutingCheckResult(null, RoutingGroupAction.Block)),
        )
        assertEquals(
            "Группа «Всё» → Текущий движок\nНе загружены списки: geosite:a — нажмите «Обновить».",
            routingCheckMessage(RoutingCheckResult(group, RoutingGroupAction.Auto, listOf("geosite:a"))),
        )
        val statuses = listOf(
            RuleSetStatus("a.srs", "A", RuleSetStatus.Source.CACHE, now, 2048, "x"),
            RuleSetStatus("b.srs", "B", RuleSetStatus.Source.PACKAGE, null, 1, null),
            RuleSetStatus("c.srs", "C", RuleSetStatus.Source.MISSING, null, null, null),
        )
        assertEquals(
            listOf("A: загружен · 2 КБ", "B: из пакета · 1 КБ", "C: не загружен"),
            statuses.map(::ruleSetStatusLine),
        )
        assertEquals("Загружено: 1, из пакета: 1, нет: 1", ruleSetSummary(statuses))
        assertEquals(RoutingConfig(), RoutingConfig())
    }
}
