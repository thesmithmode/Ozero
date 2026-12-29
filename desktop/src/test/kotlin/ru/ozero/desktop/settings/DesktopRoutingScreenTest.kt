package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.OzeroDesktopTheme
import ru.ozero.desktop.vpn.routing.DesktopRoutingEngineOutbound
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RoutingConfigSingboxCompiler
import ru.ozero.desktop.vpn.routing.RoutingCheckResult
import ru.ozero.desktop.vpn.routing.RuleSetDomainMatcher
import ru.ozero.desktop.vpn.routing.RuleSetFetcher
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingNetwork

@OptIn(ExperimentalTestApi::class)
class DesktopRoutingScreenTest {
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
        width: Int = 1000,
        height: Int = 700,
    ) {
        setContent {
            OzeroDesktopTheme {
                Box(Modifier.size(width.dp, height.dp)) {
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
        waitForIdle()
    }

    @Test
    fun `preset cancellation and failed save preserve rules and editor until a successful confirmation`() =
        runComposeUiTest {
            val original = RoutingConfig(
                groups = listOf(
                    RoutingGroup(
                        "custom", "Custom", true, RoutingGroupAction.Auto,
                        RoutingGroupSources(domains = listOf("example.com")),
                    ),
                ),
            )
            val policyStore = store()
            policyStore.saveConfig(original)
            val state = DesktopRoutingEditorState(policyStore, "Linux")
            show(state, width = 360, height = 640)
            onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performScrollTo().performClick()
            onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertExists()
            onNodeWithTag("routing_preset_full").performScrollTo().performClick()
            onNodeWithTag("routing_preset_cancel").performClick()
            assertEquals(original, state.config)
            assertEquals(original, policyStore.loadConfig())
            onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertExists()

            val file = root.resolve("config/routing-policy.json")
            val bytes = Files.readAllBytes(file)
            Files.delete(file)
            Files.createDirectory(file)
            onNodeWithTag("routing_preset_full").performScrollTo().performClick()
            onNodeWithTag("routing_preset_confirm").performClick()
            assertEquals(original, state.config)
            assertFalse(state.valid)
            onNodeWithTag("routing_preset_dialog").assertExists()
            onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertExists()
            Files.delete(file)
            Files.write(file, bytes)
            onNodeWithTag("routing_preset_confirm").performClick()
            assertEquals(ru.ozero.shared.routingui.RoutingPresets.fullTunnel(), policyStore.loadConfig())
            assertTrue(state.valid)
            onNodeWithTag("routing_preset_dialog").assertDoesNotExist()
            onNodeWithTag(DesktopRoutingScreenTags.EDITOR).assertDoesNotExist()
        }

    @Test
    fun `preset confirmation rejects a changed policy`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state)
        onNodeWithTag("routing_preset_full").performScrollTo().performClick()
        runOnIdle { assertTrue(state.setFinal(RoutingGroupAction.Block)) }
        val current = state.config
        onNodeWithTag("routing_preset_confirm").performClick()
        assertEquals(current, state.config)
        assertEquals(current, store().loadConfig())
        onNodeWithTag("routing_preset_dialog").assertExists()
        onNodeWithTag("routing_preset_cancel").performClick()
    }

    @Test
    fun `compact country picker searches and saves a country before closing`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state, width = 360, height = 640)

        onNodeWithTag("routing_region_selector.open").performScrollTo().performClick()
        onNodeWithTag("routing_region_selector.search").performScrollTo().performTextInput("CA")
        // Scroll the outer form first. A row's nearest scrollable ancestor is the nested LazyColumn.
        onNodeWithTag("routing_region_selector.dialog").performScrollTo()
        onNodeWithTag("routing_region_selector.country.CA").performScrollTo().assertIsDisplayed().performClick()
        waitForIdle()

        assertEquals("ca", ru.ozero.shared.routingui.RoutingRegionSelection.selectedCountry(state.config))
        assertEquals(state.config, store().loadConfig())
        onNodeWithTag("routing_region_selector.dialog").assertDoesNotExist()
    }

    @Test
    fun `regional HTTPS option is explicit saved and removed with the region`() = runComposeUiTest {
        val policyStore = store()
        val regional = ru.ozero.shared.routingui.RoutingRegionSelection.select(RoutingConfig(), "RU", true)
        policyStore.saveConfig(regional)
        val state = DesktopRoutingEditorState(policyStore, "Linux")
        show(state, width = 360, height = 640)
        onNodeWithTag("desktop_region_probe_option").performScrollTo().assertIsDisplayed()
        onNodeWithText("Правило действует для всех приложений", substring = true).assertExists()
        onNodeWithText("ipapi.co", substring = true).assertExists()
        onNodeWithText("ifconfig.co", substring = true).assertExists()
        onNodeWithTag("desktop_region_probe_toggle").assertIsOff().performClick().assertIsOn()
        assertEquals(DesktopRegionProbeRules.Status.ENABLED, DesktopRegionProbeRules.status(policyStore.loadConfig()))
        onNodeWithTag("routing_region_selector.open").performScrollTo().performClick()
        onNodeWithTag("routing_region_selector.search").performScrollTo().performTextInput("DE")
        onNodeWithTag("routing_region_selector.dialog").performScrollTo()
        onNodeWithTag("routing_region_selector.country.DE").performScrollTo().performClick()
        assertEquals(DesktopRegionProbeRules.Status.ENABLED, DesktopRegionProbeRules.status(policyStore.loadConfig()))
        onNodeWithTag("routing_region_selector.open").performScrollTo().performClick()
        onNodeWithTag("routing_region_selector.clear").performScrollTo().performClick()
        assertEquals(emptyList<RoutingGroup>(), policyStore.loadConfig().groups)
        onNodeWithTag("desktop_region_probe_option").assertDoesNotExist()
    }

    @Test
    fun `regional HTTPS option is absent on Windows`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Windows 11")
        show(state)
        onNodeWithTag("desktop_region_probe_option").assertDoesNotExist()
    }

    @Test
    fun `canceling country search leaves routing policy unchanged`() = runComposeUiTest {
        val policyStore = store()
        policyStore.saveConfig(RoutingConfig(finalAction = RoutingGroupAction.Block))
        val state = DesktopRoutingEditorState(policyStore, "Windows 11")
        show(state, width = 360, height = 640)
        val before = state.config

        onNodeWithTag("routing_region_selector.open").performScrollTo().performClick()
        onNodeWithTag("routing_region_selector.search").performScrollTo().performTextInput("CA")
        onNodeWithTag("routing_region_selector.cancel").performScrollTo().performClick()

        assertEquals(before, state.config)
        assertEquals(before, policyStore.loadConfig())
        onNodeWithTag("routing_region_selector.dialog").assertDoesNotExist()
    }

    @Test
    fun `escape dismisses the inline region picker without saving`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state, width = 360, height = 640)
        val before = state.config
        onNodeWithTag("routing_region_selector.open").performScrollTo().performClick()
        onNodeWithTag("routing_region_selector.search").performScrollTo().performTextInput("CA")
        onNodeWithTag("routing_region_selector.search").performKeyInput {
            keyDown(Key.Escape)
            keyUp(Key.Escape)
        }
        onNodeWithTag("routing_region_selector.dialog").assertDoesNotExist()
        assertEquals(before, state.config)
    }

    private fun ComposeUiTest.field(label: String) = onNode(hasSetTextAction() and hasText(label))

    private fun ComposeUiTest.inside(tag: String, text: String) =
        onNode(hasText(text) and hasClickAction() and hasAnyAncestor(hasTestTag(tag)))

    @Test
    fun `Windows keeps Russia preset unavailable without an extra explanation`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Windows 11")
        show(state)

        onNodeWithText("Россия").assertIsNotEnabled()
        onNodeWithText(
            "В Windows пресет недоступен: прямой трафик нельзя безопасно привязать к физическому адаптеру.",
        ).assertDoesNotExist()
        onNodeWithTag("routing_region_selector.open").performScrollTo().performClick()
        onNodeWithText(DesktopStrings.get("routing_region_windows_effect", "ru")).assertExists()
        onNodeWithTag("routing_region_selector.cancel").performScrollTo().performClick()
        assertFalse(state.applyRussiaPreset())
        assertEquals(DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE, state.error)
    }

    @Test
    fun `routing screen preserves saved DNS and allows returning to engine DNS`() = runComposeUiTest {
        val provider = ru.ozero.shared.routingui.DnsProvider.GOOGLE
        store().saveConfig(RoutingConfig(dnsProvider = provider))
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state)
        onNodeWithTag("routing_dns_provider_google").performScrollTo().assertIsSelected()
        assertTrue(state.setPrivateDirect(false))
        assertEquals(provider, store().loadConfig().dnsProvider)
        onNodeWithTag("routing_dns_provider_engine").performScrollTo().performClick().assertIsSelected()
        assertEquals(ru.ozero.shared.routingui.DnsProvider.ENGINE, store().loadConfig().dnsProvider)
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
        inside(DesktopRoutingScreenTags.GROUP + group.id, "Редактировать").performScrollTo().performClick()
        waitForIdle()
        inside(DesktopRoutingScreenTags.EDITOR, "Движок Opera").assertIsSelected()
        field("Название группы").performScrollTo().performTextReplacement("Renamed")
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
        field("Название группы").performScrollTo().performTextReplacement("Draft")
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
        inside(groupTag, "Редактировать").performScrollTo().performClick()
        field("Название группы").performScrollTo().performTextReplacement("Черновик")
        inside(groupTag, "Редактировать").performScrollTo().performClick()
        field("Название группы").assertTextContains("Черновик")
        onNodeWithTag(DesktopRoutingScreenTags.GROUP_SWITCH + group.id).performScrollTo().performClick()
        onNodeWithText("Сохранить").performScrollTo().performClick()
        onNodeWithText("Группа была изменена. Откройте её заново.").performScrollTo().assertExists()
        assertEquals(group.copy(enabled = false), store().loadConfig().groups.single())
        inside(groupTag, "Редактировать").performScrollTo().performClick()
        field("Название группы").assertTextContains("Исходная")
        field("Название группы").performScrollTo().performTextReplacement("Новое")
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
        inside(DesktopRoutingScreenTags.GROUP + group.id, "Редактировать").performScrollTo().performClick()
        onNodeWithText("Выбрать из запущенных процессов").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Поиск процесса").fetchSemanticsNodes().isNotEmpty() }
        field("Поиск процесса").performScrollTo().performTextReplacement("app0")
        onNodeWithTag("desktop_routing_selected_process_missing").performScrollTo().performClick()
        onNodeWithTag("desktop_routing_selected_process_app35").performScrollTo().assertExists()
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf("app35"), store().loadConfig().groups.single().sources.processNames)
    }

    @Test
    fun `network and protocol changes reach the saved and compiled policy`() = runComposeUiTest {
        val group = RoutingGroup(
            "transport", "Transport", true, RoutingGroupAction.Block,
            RoutingGroupSources(
                domains = listOf("example.org"),
                networks = listOf(RoutingNetwork.TCP),
                protocols = listOf("tls"),
            ),
        )
        store().saveConfig(RoutingConfig(groups = listOf(group), privateDirect = false))
        val state = DesktopRoutingEditorState(store(), "Linux")
        show(state)
        inside(DesktopRoutingScreenTags.GROUP + group.id, "Редактировать").performScrollTo().performClick()
        onNodeWithText("TCP").performScrollTo().performClick()
        onNodeWithText("UDP").performScrollTo().performClick()
        onNodeWithText("TLS").performScrollTo().performClick()
        onNodeWithText("HTTP").performScrollTo().performClick()
        onNodeWithText("Сохранить").performScrollTo().performClick()
        waitForIdle()
        val saved = store().loadConfig()
        val sources = saved.groups.single().sources
        assertEquals(listOf(RoutingNetwork.UDP), sources.networks)
        assertEquals(listOf("http"), sources.protocols)
        val rules = RoutingConfigSingboxCompiler.compile(
            config = saved,
            activeEngine = DesktopRoutingEngineOutbound("engine"),
            fakeipServerTag = "fake",
            directDnsServerTag = "direct-dns",
            resolveServerTag = "resolve",
        ).routeRules
        val entries = (0 until rules.length()).map(rules::getJSONObject)
        assertEquals(listOf("udp"), entries.single { it.has("network") }.getJSONArray("network").toList())
        assertEquals(listOf("http"), entries.single { it.has("protocol") }.getJSONArray("protocol").toList())
        assertEquals("block", entries.single { it.has("protocol") }.getString("outbound"))
    }

    @Test
    fun `advanced route fields survive saving together`() = runComposeUiTest {
        val state = DesktopRoutingEditorState(store(), "Linux")
        assertTrue(state.applyFullTunnelPreset())
        show(state)
        onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performScrollTo().performClick()
        waitForIdle()
        field("Название группы").performScrollTo().performTextReplacement("Custom")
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
    fun `preview respects missing lists and changed priority while retaining process checks`() = runComposeUiTest {
        val lists = RoutingGroup(
            "lists", "Списки", true, RoutingGroupAction.Auto,
            RoutingGroupSources(ruleSets = listOf("geosite:telegram")),
        )
        val domain = RoutingGroup(
            "domain", "Домен", true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val process = RoutingGroup(
            "process", "Процесс", true, RoutingGroupAction.Block,
            RoutingGroupSources(processNames = listOf("client.exe")),
        )
        store().saveConfig(RoutingConfig(groups = listOf(lists, domain, process), privateDirect = false))
        val ruleStore = ruleSets()
        show(
            DesktopRoutingEditorState(store(), "Linux"),
            ruleSets = ruleStore,
            checker = DesktopRoutingValueChecker(ruleStore) { check ->
                check(RuleSetDomainMatcher { _, _ -> true })
            },
        )
        val input = onNodeWithTag(DesktopRoutingScreenTags.CHECK_INPUT)
        val result = onNodeWithTag(DesktopRoutingScreenTags.CHECK_RESULT)
        input.performScrollTo().performTextInput("example.org")
        onNodeWithText("Проверить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag(DesktopRoutingScreenTags.CHECK_RESULT).fetchSemanticsNodes().isNotEmpty()
        }
        result.assertTextContains(
            "Группа 1: Списки. Результат не определён по одному домену. " +
                "Нужны данные: списки GeoSite/GeoIP или SRS.",
        )

        onNodeWithText("Обновить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithText("Обновлено списков:", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        result.assertDoesNotExist()
        input.assertTextContains("example.org")
        onNodeWithText("Проверить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag(DesktopRoutingScreenTags.CHECK_RESULT).fetchSemanticsNodes().isNotEmpty()
        }
        result.assertTextContains("Группа «Списки» → Текущий движок\nПервое совпадение, приоритет 1")

        onNode(
            hasContentDescription("Повысить приоритет") and
                hasAnyAncestor(hasTestTag(DesktopRoutingScreenTags.GROUP + domain.id)),
        ).performScrollTo().performClick()
        result.assertDoesNotExist()
        input.assertTextContains("example.org")
        onNodeWithText("Проверить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag(DesktopRoutingScreenTags.CHECK_RESULT).fetchSemanticsNodes().isNotEmpty()
        }
        result.assertTextContains("Группа «Домен» → Блокировать\nПервое совпадение, приоритет 1")

        input.performScrollTo().performTextReplacement("client.exe")
        onNodeWithText("Проверить").performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) {
            onAllNodesWithTag(DesktopRoutingScreenTags.CHECK_RESULT).fetchSemanticsNodes().isNotEmpty()
        }
        result.assertTextContains("Группа 1: Домен. Результат не определён по одному процессу.", substring = true)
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
        onNodeWithTag(DesktopRoutingScreenTags.CHECK_RESULT)
            .assertTextEquals("Не удалось проверить правило. Повторите попытку.")
    }
}
