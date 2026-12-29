package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RoutingPolicyEditorTags
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RuleSetKind

@OptIn(ExperimentalTestApi::class)
class DesktopRoutingScreenActionsTest {
    @TempDir
    lateinit var root: Path

    private val ruleSetBytes = "SRS".toByteArray() + ByteArray(64) { it.toByte() }
    private var now = Instant.parse("2026-12-14T10:00:00Z")
    private fun store() = DesktopRoutingPolicyStore(root.resolve("config/routing-policy.json"))
    private fun ruleSets(fetcher: RuleSetFetcher = RuleSetFetcher { _, _ -> ruleSetBytes }) =
        DesktopRuleSetStore(
            root.resolve("state/ozero/rulesets"),
            null,
            fetcher,
            { ru.ozero.desktop.vpn.routing.RuleSetValidator {} },
        ) { now }

    private fun ComposeUiTest.show(
        state: DesktopRoutingEditorState,
        ruleSets: DesktopRuleSetStore = ruleSets(),
        checker: DesktopRoutingChecker = DesktopRoutingChecker { config, value ->
            RoutingCheckResult(config.groups.firstOrNull(), RoutingGroupAction.Direct, listOf(value))
        },
        processes: List<DesktopRunningProcess> = emptyList(),
        exported: MutableList<String> = mutableListOf(),
        modes: MutableList<DesktopSplitTunnelMode> = mutableListOf(),
        language: String = "ru",
    ) {
        setContent {
            CompositionLocalProvider(LocalDesktopLanguageTag provides language) {
                OzeroDesktopTheme {
                    Box(Modifier.size(1000.dp, 700.dp)) {
                        DesktopRoutingScreen(
                            state = state,
                            availableEngineIds = listOf("warp", "masque"),
                            ruleSets = ruleSets,
                            checker = checker,
                            runningProcesses = {
                                check(!javax.swing.SwingUtilities.isEventDispatchThread())
                                processes
                            },
                            selectedMode = DesktopSplitTunnelMode.ALL,
                            onModeChange = { modes += it },
                            onExport = { exported += it },
                            zone = ZoneOffset.ofHours(1),
                        )
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.field(label: String) = onNode(hasSetTextAction() and hasText(label))

    @Test
    fun `windows direct warning follows screen language`() = runComposeUiTest {
        val group = RoutingGroup(
            "legacy", "Legacy", false, RoutingGroupAction.Direct,
            RoutingGroupSources(domainSuffixes = listOf("example.org")),
        )
        store().saveConfig(RoutingConfig(groups = listOf(group)))
        show(DesktopRoutingEditorState(store(), "Windows 11"), language = "en")
        onNodeWithTag(DesktopRoutingScreenTags.GROUP + group.id).performScrollTo()
        onNodeWithText("On Windows, a direct route is unavailable: the kill switch allows traffic only through VPN.")
            .assertExists()
        onNodeWithText(DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE).assertDoesNotExist()
    }

    private fun ComposeUiTest.inside(tag: String, text: String) =
        onNode(hasText(text) and hasClickAction() and hasAnyAncestor(hasTestTag(tag)))

    @Test
    fun `one WARP routing choice preserves the exact transport and switches it explicitly`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state)
        val warp = DesktopRoutingScreenTags.FINAL_ACTION + "engine_warp"
        val masque = DesktopRoutingScreenTags.FINAL_ACTION + "engine_masque"
        onNodeWithTag(masque).assertDoesNotExist()
        onNodeWithTag(warp).performScrollTo().performClick()
        onNodeWithText("WARP").assertIsSelected()
        onNodeWithText("MASQUE").performScrollTo().performClick()
        onNodeWithTag(warp).assertDoesNotExist()
        onNodeWithTag(masque).assertIsSelected()
        assertEquals("masque", store().loadConfig().finalAction.engineId)
        onNodeWithText("WARP").performScrollTo().performClick()
        onNodeWithTag(warp).assertIsSelected()
        assertEquals("warp", store().loadConfig().finalAction.engineId)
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
        onNodeWithText("Весь трафик через VPN").performScrollTo().performClick()
        onNodeWithTag("routing_preset_confirm").performClick()
        waitForIdle()
        assertEquals(RoutingPresets.fullTunnel(), store().loadConfig())
        onNodeWithText("Групп пока нет: весь трафик идёт по маршруту по умолчанию.").assertDoesNotExist()
        onNodeWithText("Россия").performScrollTo().performClick()
        onNodeWithTag("routing_preset_confirm").performClick()
        waitForIdle()
        assertEquals(RoutingPresets.russia(), store().loadConfig())
        onNodeWithText("Групп пока нет: весь трафик идёт по маршруту по умолчанию.").assertDoesNotExist()
        inside(DesktopRoutingScreenTags.GROUP + "ru-ads", "↓").performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf("ru-malware", "ru-ads"), store().loadConfig().groups.take(2).map { it.id })
        inside(DesktopRoutingScreenTags.GROUP + "ru-ads", "↑").performScrollTo().performClick()
        waitForIdle()
        assertEquals("ru-ads", store().loadConfig().groups.first().id)
        inside(DesktopRoutingScreenTags.GROUP + "ru-ads", "Удалить").performScrollTo().performClick()
        waitForIdle()
        assertFalse(store().loadConfig().groups.any { it.id == "ru-ads" })
        onNodeWithTag("split_tunnel_bypass_lan").performScrollTo().performClick()
        assertEquals(listOf(DesktopSplitTunnelMode.BYPASS_LAN), modes)
    }

    @Test
    fun `group limit keeps the shared add label and blocks creating a draft`() = runComposeUiTest {
        val group = RoutingGroup(
            "g-0", "Group", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domainSuffixes = listOf("example.org")),
        )
        val groups = (1..RoutingModelRules.MAX_GROUPS).map { group.copy(id = "g-$it") }
        store().saveConfig(RoutingConfig(groups = groups))
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state)

        onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP)
            .performScrollTo().assertIsNotEnabled().assertTextEquals("Добавить группу")
        onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertDoesNotExist()
        assertNull(state.newDraft())
        assertEquals(groups, store().loadConfig().groups)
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
        field("Название группы").performScrollTo().performTextReplacement("Мессенджеры")
        onNodeWithTag(DesktopRoutingScreenTags.CATALOG_SEARCH).performScrollTo().performTextInput("telegram")
        waitForIdle()
        onNodeWithTag(DesktopRoutingScreenTags.CATALOG_ENTRY + "geosite:telegram").performScrollTo().performClick()
        field("Домены с поддоменами").performScrollTo().performTextInput("t.me")
        field("Порты (443 или 1000:2000)").performScrollTo().performTextInput("443")
        onNodeWithText("Выбрать из запущенных процессов").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Поиск процесса").fetchSemanticsNodes().isNotEmpty() }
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

        inside(DesktopRoutingScreenTags.GROUP + group.id, "Редактировать").performScrollTo().performClick()
        waitForIdle()
        field("Домены (точное совпадение)").performScrollTo().performTextInput("bad domain")
        onNodeWithTag(DesktopRoutingScreenTags.GROUP + group.id).assertExists()
        onNodeWithTag("desktop_routing_edit_defaults").assertDoesNotExist()
        onNodeWithTag("desktop_routing_edit_groups").assertDoesNotExist()
        onNodeWithTag("routing_preset_full").assertExists()
        field("Домены (точное совпадение)").assertTextContains("bad domain")
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Проверьте поле «домен».").assertExists()
        onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertExists()
        onNodeWithText("Отмена").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertDoesNotExist()
        assertEquals(group, store().loadConfig().groups.single())

        inside(DesktopRoutingScreenTags.GROUP + group.id, "Редактировать").performScrollTo().performClick()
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
        val summary = ruleSetSummary(ruleSets().status(state.config))
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(summary).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText(summary).assertExists()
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
    fun `full remote cache explains why refresh was deferred`() = runComposeUiTest {
        val remote = RemoteRuleSet("r", "https://example.com/r.srs", RuleSetKind.IP)
        store().saveConfig(
            RoutingConfig(
                groups = listOf(
                    RoutingGroup(
                        "g", "G", true, RoutingGroupAction.Block,
                        RoutingGroupSources(remoteRuleSets = listOf(remote)),
                    ),
                ),
            ),
        )
        val lists = DesktopRuleSetStore(
            root.resolve("state/ozero/rulesets"),
            null,
            RuleSetFetcher { _, _ -> ruleSetBytes },
            { ru.ozero.desktop.vpn.routing.RuleSetValidator {} },
            remoteCacheLimit = 0,
        ) { now }
        show(DesktopRoutingEditorState(store(), "Linux"), ruleSets = lists)
        onNodeWithText("Обновить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText(
                DesktopRuleSetStore.REMOTE_CACHE_FULL_MESSAGE,
                substring = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun `rule lists remain interactive while a download is waiting`() = runComposeUiTest {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lists = ruleSets { _, _ ->
            started.countDown()
            if (!release.await(15, TimeUnit.SECONDS)) {
                throw java.io.IOException("download timed out")
            }
            ruleSetBytes
        }
        show(DesktopRoutingEditorState(store(), "Linux"), ruleSets = lists)
        try {
            onNodeWithText("Обновить").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { started.count == 0L }
            onNodeWithText("Показать списки").performScrollTo().performClick()
            onNodeWithText("Скрыть списки").assertExists()
        } finally {
            release.countDown()
        }
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText("Обновлено списков:", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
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
        inside(DesktopRoutingScreenTags.GROUP + group.id, "Редактировать").performScrollTo().performClick()
        waitForIdle()
        field("Название группы").performScrollTo().performTextReplacement("Unsaved draft")
        waitForIdle()
        val directory = root.resolve("config")
        val backup = root.resolve("config-backup")
        Files.move(directory, backup)
        try {
            Files.writeString(directory, "blocked")
            onNodeWithText("Сохранить").performScrollTo().performClick()
            waitForIdle()
            assertEquals("Custom", state.config.groups.single().name)
            val message = DesktopRoutingEditorState.SAVE_FAILED
            assertEquals(1, onAllNodesWithText(message).fetchSemanticsNodes().size)
            field("Название группы").performScrollTo().performTextReplacement("Updated")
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
    fun `rejected removal keeps the open group editor`() = runComposeUiTest {
        val sources = RoutingGroupSources(domainSuffixes = listOf("example.org"))
        val legacy = RoutingGroup("legacy", "Legacy", true, RoutingGroupAction.Direct, sources)
        val other = RoutingGroup("other", "Other", true, RoutingGroupAction.Block, sources)
        store().saveConfig(RoutingConfig(groups = listOf(legacy, other), finalAction = RoutingGroupAction.Auto))
        val state = DesktopRoutingEditorState(store(), "Windows 11")
        show(state)
        inside(DesktopRoutingScreenTags.GROUP + other.id, "Редактировать").performScrollTo().performClick()
        inside(DesktopRoutingScreenTags.GROUP + other.id, "Удалить").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertExists()
        assertEquals(listOf(legacy, other), state.config.groups)
        inside(DesktopRoutingScreenTags.GROUP + legacy.id, "Удалить").performScrollTo().performClick()
        inside(DesktopRoutingScreenTags.GROUP + other.id, "Удалить").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertDoesNotExist()
        assertTrue(state.config.groups.isEmpty())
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
        onNodeWithText(DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE).assertExists()
        inside(DesktopRoutingScreenTags.GROUP + group.id, "Редактировать").performScrollTo().performClick()
        waitForIdle()
        inside(DesktopRoutingScreenTags.EDITOR, "Напрямую").assertIsSelected()
        field("Название группы").performScrollTo().performTextReplacement("Updated")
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
    fun `windows disables the preset and hides direct actions`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Windows 11")
        show(state)
        val previous = state.config
        onNodeWithText("Россия").assertIsNotEnabled().performScrollTo().performClick()
        waitForIdle()
        assertEquals(previous, state.config)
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
        onNodeWithTag(DesktopRoutingScreenTags.GROUP_SWITCH + added.id).performScrollTo().assertIsNotEnabled()
        waitForIdle()
        assertFalse(state.config.groups.single().enabled)
    }
}

class DesktopRoutingLabelsTest {
    @Test
    fun `labels and summaries`() {
        val now = Instant.parse("2026-12-14T10:00:00Z")
        assertEquals("Движок WARP", routingActionLabel(RoutingGroupAction.engine("warp")))
        assertEquals(
            listOf(
                "Sing-box",
                "Opera",
                "WARP (MASQUE)",
                "WARP",
                "FPTN",
                "URnetwork",
                "Sing-box → ByeDPI",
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
