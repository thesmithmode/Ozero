package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingActionSelector
import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routing.RoutingGroupEditor
import ru.ozero.shared.routing.RoutingGroupEditorTags
import ru.ozero.shared.routing.RoutingRulePreviewCard
import ru.ozero.shared.routing.defaultRoutingActionLabel
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetCatalog
import ru.ozero.shared.routingui.RuleSetKind

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedRoutingEditorComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun removingFromFullySelectedCatalogMakesTheRuleAvailableAgainWithoutASearch() {
        val ids = RuleSetCatalog.entries.map { it.id }
        val group = RoutingGroup(
            "all", "Все списки", true, RoutingGroupAction.Auto, RoutingGroupSources(ruleSets = ids),
        )
        val draft = mutableStateOf(RoutingGroupDraft(group))
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(draft.value, emptyList(), true, { draft.value = it }, {}, {})
                }
            }
        }
        val telegram = compose.onNodeWithTag("routing_catalog_geosite:telegram")
        compose.onNodeWithText("Других совпадений нет").assertDoesNotExist()
        telegram.performScrollTo().assertIsOn().performClick()
        compose.runOnIdle { assertEquals(ids.toSet() - "geosite:telegram", draft.value.ruleSets) }
        telegram.performScrollTo().assertIsOff().performClick()
        compose.runOnIdle { assertEquals(ids.toSet(), draft.value.ruleSets) }
        telegram.assertIsOn()
    }

    @Test
    fun selectedCatalogAndRemoteListsRemainRemovableDuringSearch() {
        val group = RoutingGroup(
            id = "work",
            name = "Работа",
            enabled = true,
            action = RoutingGroupAction.Auto,
            sources = RoutingGroupSources(
                ruleSets = listOf("geosite:telegram", "geoip:telegram"),
                remoteRuleSets = listOf(RemoteRuleSet("work-list", "https://example.org/work.srs", RuleSetKind.DOMAIN)),
            ),
        )
        val draft = mutableStateOf(RoutingGroupDraft(group))
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(draft.value, emptyList(), true, { draft.value = it }, {}, {})
                }
            }
        }
        compose.onNodeWithTag("routing_catalog_search").performScrollTo().performTextInput("Google")
        val domain = compose.onNodeWithTag("routing_catalog_geosite:telegram")
        val ip = compose.onNodeWithTag("routing_catalog_geoip:telegram")
        val remote = compose.onNodeWithTag("routing_remote_list_work-list")
        domain.performScrollTo().assertIsOn().performClick().assertDoesNotExist()
        ip.performScrollTo().assertIsOn().performClick().assertDoesNotExist()
        remote.performScrollTo().assertIsOn().performClick().assertIsOff()
        compose.runOnIdle {
            assertEquals(emptySet<String>(), draft.value.ruleSets)
            assertEquals(emptySet<String>(), draft.value.remoteRuleSetIds)
            assertEquals(1, draft.value.remoteRuleSets.size)
        }
    }

    @Test
    fun remoteListValidationAndEditingKeepTheDraftUntilSaved() {
        val group = RoutingGroup(
            id = "work",
            name = "Работа",
            enabled = true,
            action = RoutingGroupAction.Auto,
            sources = RoutingGroupSources(domains = listOf("example.org")),
        )
        val draft = mutableStateOf(RoutingGroupDraft(group))
        val language = mutableStateOf("ru")
        var saved: RoutingGroup? = null
        var cancelled = false
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(
                        draft = draft.value,
                        availableEngineIds = emptyList(),
                        directAllowed = true,
                        languageTag = language.value,
                        onDraftChange = { draft.value = it },
                        onCancel = { cancelled = true },
                        onSave = { saved = draft.value.toGroup() },
                    )
                }
            }
        }
        compose.onNodeWithTag("routing_dns_mode_direct").performScrollTo().performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(RoutingDnsMode.DIRECT, draft.value.dnsMode) }
        compose.onNodeWithText("Добавить HTTPS список").performScrollTo().performClick()
        compose.onNodeWithText("Сохранить").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Применить список").performScrollTo().performClick()
        compose.onNodeWithText(
            "ID должен содержать до 128 букв латиницы, цифр, точек, дефисов или подчёркиваний.",
        ).performScrollTo()
        compose.onNodeWithText("ID списка").performScrollTo().performTextInput("work-list")
        compose.onNodeWithText("HTTPS URL").performScrollTo().performTextInput("http://example.org/work.srs")
        compose.onNodeWithText("Применить список").performScrollTo().performClick()
        compose.onNodeWithText("Укажите HTTPS URL без учётных данных и фрагмента.").performScrollTo()
        compose.runOnIdle { language.value = "en" }
        compose.onNodeWithText("Apply list").assertExists()
        compose.onNodeWithText("Enter an HTTPS URL without credentials or a fragment.").performScrollTo().assertExists()
        compose.onNodeWithText("Укажите HTTPS URL без учётных данных и фрагмента.").assertDoesNotExist()
        compose.runOnIdle { assertEquals(null, saved) }
        compose.onNodeWithText("HTTPS URL").performScrollTo().performTextClearance()
        compose.onNodeWithText("HTTPS URL").performTextInput("https://example.org/work.srs")
        compose.onNodeWithText("IP subnets").performScrollTo().performClick()
        compose.onNodeWithText("Apply list").performScrollTo().performClick()
        compose.onNodeWithText("Edit").performScrollTo().performClick()
        compose.onNodeWithText("HTTPS URL").performScrollTo().performTextClearance()
        compose.onNodeWithText("HTTPS URL").performTextInput("https://example.org/unsaved.srs")
        compose.onNodeWithText("Cancel list").performScrollTo().performClick()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(
                RemoteRuleSet("work-list", "https://example.org/work.srs", RuleSetKind.IP),
                saved?.sources?.remoteRuleSets?.single(),
            )
            assertFalse(cancelled)
            assertEquals(emptyList<Any>(), group.sources.remoteRuleSets)
        }
    }

    @Test
    fun textConditionsAreSavedTogetherWithoutReplacingOtherSources() {
        val group = RoutingGroup(
            "office", "Работа", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("keep.example"), userIds = listOf(1000)),
        )
        val draft = mutableStateOf(RoutingGroupDraft(group))
        val writes = mutableListOf<RoutingGroup>()
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(draft.value, emptyList(), true, { draft.value = it }, {}, {
                        writes += draft.value.toGroup()
                    })
                }
            }
        }
        fun enter(label: String, value: String) {
            compose.onNodeWithText(label).performScrollTo().performTextInput(value)
        }

        enter("Домены с поддоменами", ".Corp.Example")
        enter("Ключевые слова в домене", "ticket")
        enter("Регулярные выражения", "^build[0-9]+")
        enter("IP-адреса и подсети", "192.0.2.7")
        enter("Порты (443 или 1000:2000)", "443\n1000:1010")
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        val expected = group.copy(
            sources = group.sources.copy(
                domainSuffixes = listOf("corp.example"),
                domainKeywords = listOf("ticket"),
                domainRegexes = listOf("^build[0-9]+"),
                ipCidrs = listOf("192.0.2.7/32"),
                ports = listOf(443),
                portRanges = listOf("1000:1010"),
            ),
        )
        compose.runOnIdle { assertEquals(listOf(expected), writes) }
    }

    @Test
    fun automaticActionHasNoExplanatoryHint() {
        compose.setContent {
            OzeroTheme {
                RoutingActionSelector(
                    selected = RoutingGroupAction.Auto,
                    engines = emptyList(),
                    directAllowed = true,
                    label = ::defaultRoutingActionLabel,
                    onSelect = {},
                )
            }
        }
        compose.onNodeWithText("Используется выбранный профиль текущего движка.", substring = true)
            .assertDoesNotExist()
    }

    @Test
    fun unavailableActionsRemainVisibleAndCannotBeSelected() {
        val selected = mutableStateOf(RoutingGroupAction.engine("missing"))
        compose.setContent {
            OzeroTheme {
                RoutingActionSelector(
                    selected = selected.value,
                    engines = listOf("warp", "warp"),
                    directAllowed = false,
                    label = ::defaultRoutingActionLabel,
                    onSelect = { selected.value = it },
                )
            }
        }
        compose.onNodeWithText("Движок missing").assertIsNotEnabled()
        compose.onNodeWithText("Выбранный движок недоступен. Выберите доступное действие.").assertExists()
        compose.onNodeWithText("Движок warp").performClick()
        compose.runOnIdle { assertEquals(RoutingGroupAction.engine("warp"), selected.value) }
        compose.runOnIdle { selected.value = RoutingGroupAction.Direct }
        compose.onNodeWithText("Напрямую").assertIsNotEnabled()
        compose.onNodeWithText("Прямой маршрут недоступен в текущем режиме.").assertExists()
        compose.onNodeWithText("Блокировать").performClick()
        compose.runOnIdle { assertEquals(RoutingGroupAction.Block, selected.value) }
    }

    @Test
    fun networkAndProtocolChipsCanBeAddedAndRemovedIndependently() {
        val group = RoutingGroup(
            "group", "Группа", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val draft = mutableStateOf(RoutingGroupDraft(group))
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(draft.value, emptyList(), true, { draft.value = it }, {}, {})
                }
            }
        }
        compose.onNodeWithText("TCP").performScrollTo().performClick()
        compose.onNodeWithText("HTTP").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(setOf("tcp"), draft.value.networks.map { it.singboxName }.toSet())
            assertEquals(setOf("http"), draft.value.protocols)
        }
        compose.onNodeWithText("UDP").performScrollTo().performClick()
        compose.onNodeWithText("TLS").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(setOf("tcp", "udp"), draft.value.networks.map { it.singboxName }.toSet())
            assertEquals(setOf("http", "tls"), draft.value.protocols)
        }
        compose.onNodeWithText("TCP").performScrollTo().performClick()
        compose.onNodeWithText("HTTP").performScrollTo().performClick()
        compose.onNodeWithText("UDP").performScrollTo().assertIsSelected().performClick()
        compose.onNodeWithText("TLS").performScrollTo().assertIsSelected().performClick()
        compose.runOnIdle {
            assertEquals(emptySet<String>(), draft.value.networks.map { it.singboxName }.toSet())
            assertEquals(emptySet<String>(), draft.value.protocols)
            assertEquals("example.org", draft.value.domains)
        }
    }

    @Test
    fun customizedEditorKeepsSelectedListsVisibleAndHonorsDirectDnsRestriction() {
        val group = RoutingGroup(
            "custom", "Работа", true, RoutingGroupAction.Auto,
            RoutingGroupSources(ruleSets = listOf("geosite:telegram")),
        )
        val draft = mutableStateOf(RoutingGroupDraft(group))
        var saved = 0
        var cancelled = 0
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(
                        draft = draft.value,
                        availableEngineIds = listOf("warp"),
                        directAllowed = false,
                        onDraftChange = { draft.value = it },
                        onCancel = { cancelled++ },
                        onSave = { saved++ },
                        error = "Ошибка проверки",
                        tags = RoutingGroupEditorTags(catalogSearch = "custom_search", catalogEntry = "custom_"),
                        nameFieldModifier = Modifier.testTag("custom_name"),
                        title = "Редактор",
                        nameLabel = "Имя",
                        actionLabel = "Маршрут",
                        actionText = { "Выбор ${it.kind}" },
                        platformFields = { Text("Параметры платформы") },
                    )
                }
            }
        }
        compose.onNodeWithText("Редактор").assertExists()
        compose.onNodeWithTag("custom_name").performScrollTo().performTextClearance()
        compose.onNodeWithTag("custom_name").performTextInput("Новая группа")
        compose.onNodeWithText("Все типы условий").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("routing_dns_mode_direct").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("routing_dns_mode_tunnel").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("custom_search").performScrollTo().performTextInput("no-such-catalog-entry")
        compose.onNodeWithText("Других совпадений нет").performScrollTo().assertExists()
        compose.onNodeWithTag("custom_geosite:telegram").performScrollTo().assertIsOn().performClick()
        compose.onNodeWithTag("custom_geosite:telegram").assertDoesNotExist()
        compose.onNodeWithText("Других совпадений нет").assertExists()
        compose.onNodeWithTag("custom_search").performScrollTo().performTextClearance()
        compose.onNodeWithText("Других совпадений нет").assertDoesNotExist()
        compose.onNodeWithText("Параметры платформы").performScrollTo().assertExists()
        compose.onNodeWithText("Ошибка проверки").performScrollTo().assertExists()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.onNodeWithText("Отмена").performClick()
        compose.runOnIdle {
            assertEquals("Новая группа", draft.value.name)
            assertEquals(true, draft.value.matchAll)
            assertEquals(RoutingDnsMode.TUNNEL, draft.value.dnsMode)
            assertEquals(emptySet<String>(), draft.value.ruleSets)
            assertEquals(1, saved)
            assertEquals(1, cancelled)
        }
    }

    @Test
    fun previewExplainsInvalidAndMatchingDomainsWithoutChangingPolicy() {
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    id = "work",
                    name = "Работа",
                    enabled = true,
                    action = RoutingGroupAction.Direct,
                    sources = RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
        )
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingRulePreviewCard(config)
                }
            }
        }
        compose.onNodeWithText("Проверить").assertIsNotEnabled()
        compose.onNodeWithTag("routing_rule_preview_domain").performTextInput("https://example.org/path")
        compose.onNodeWithText("Проверить").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("routing_rule_preview_result").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Введите корректный домен без адреса страницы или IP.").performScrollTo()
        compose.onNodeWithTag("routing_rule_preview_domain").performTextClearance()
        compose.onNodeWithTag("routing_rule_preview_domain").performTextInput("example.org")
        compose.onNodeWithText("Проверить").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("routing_rule_preview_result").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Первое совпадение: 1. Работа → Напрямую").performScrollTo()
    }

    @Test
    fun previewDoesNotGuessWhenAnEarlierListCannotBeInspected() {
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    id = "lists",
                    name = "Списки",
                    enabled = true,
                    action = RoutingGroupAction.Direct,
                    sources = RoutingGroupSources(ruleSets = listOf("geosite:telegram")),
                ),
                RoutingGroup(
                    id = "later",
                    name = "Позднее правило",
                    enabled = true,
                    action = RoutingGroupAction.Block,
                    sources = RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
        )
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { RoutingRulePreviewCard(config) }
            }
        }
        compose.onNodeWithTag("routing_rule_preview_domain").performTextInput("example.org")
        compose.onNodeWithText("Проверить").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("routing_rule_preview_result").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Группа 1: Списки. Результат не определён", substring = true).performScrollTo()
        compose.onNodeWithTag("routing_rule_preview_domain").performScrollTo().performTextClearance()
        compose.onNodeWithTag("routing_rule_preview_result").assertDoesNotExist()
    }

    @Test
    fun previewUsesInstalledListAndExplainsPrivateNetworkUncertainty() {
        val listGroup = RoutingGroup(
            id = "lists",
            name = "Списки",
            enabled = true,
            action = RoutingGroupAction.Direct,
            sources = RoutingGroupSources(ruleSets = listOf("geosite:telegram")),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(listGroup), privateDirect = false))
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingRulePreviewCard(config.value, matchRuleSets = { _, domain -> domain == "example.org" })
                }
            }
        }
        fun preview(expected: String) {
            compose.onNodeWithText("Проверить").performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(expected).performScrollTo().assertExists()
        }
        val input = compose.onNodeWithTag("routing_rule_preview_domain")
        input.performTextInput("example.org")
        preview("Первое совпадение: 1. Списки → Напрямую")
        input.performScrollTo().performTextClearance()
        input.performTextInput("other.org")
        preview("Группы не совпали → Текущий движок")
        compose.runOnIdle { config.value = config.value.copy(privateDirect = true) }
        compose.onNodeWithTag("routing_rule_preview_result").assertDoesNotExist()
        preview(
            "Результат не определён по одному домену. Нужны данные: адрес назначения и доступ к локальной сети. " +
                "Маршрут по умолчанию: Текущий движок.",
        )
    }
}
