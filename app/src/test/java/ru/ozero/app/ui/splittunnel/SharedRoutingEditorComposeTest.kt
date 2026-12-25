package ru.ozero.app.ui.splittunnel

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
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
import androidx.test.espresso.Espresso.pressBack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingActionSelector
import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routing.RoutingGroupDraft
import ru.ozero.shared.routing.RoutingGroupEditor
import ru.ozero.shared.routing.RoutingGroupEditorTags
import ru.ozero.shared.routing.RoutingRegionSelector
import ru.ozero.shared.routing.RoutingRulePreviewCard
import ru.ozero.shared.routing.defaultRoutingActionLabel
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RoutingRegionSelection
import ru.ozero.shared.routingui.RuleSetKind

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedRoutingEditorComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun regionPickerSearchesByNameAndCodeAndSavesTheSelectedCountry() {
        val config = mutableStateOf(RoutingConfig())
        var saved = 0
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config = config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        saved++
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }

        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("Canada")
        compose.onNodeWithTag("region.country.CA").performScrollTo().performClick()
        compose.onNodeWithText("Canada (CA)").assertExists()
        compose.onNodeWithText("routing_region_vpn").assertExists()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals("ca", RoutingRegionSelection.selectedCountry(config.value))
            assertEquals(RoutingGroupAction.Auto, config.value.groups.single().action)
            assertEquals(1, saved)
        }

        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("US")
        compose.onNodeWithTag("region.country.US").performScrollTo().performClick()
        compose.onNodeWithText("United States (US)").assertExists()
        compose.runOnIdle {
            assertEquals("us", RoutingRegionSelection.selectedCountry(config.value))
            assertEquals(RoutingGroupAction.Auto, config.value.groups.single().action)
            assertEquals(2, saved)
        }
    }

    @Test
    fun changingAndClearingRegionKeepsManualAndEditedRegionRulesAfterReload() {
        val manual = RoutingGroup(
            "manual", "Work", true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = listOf("private.example")),
        )
        val original = RoutingRegionSelection.select(RoutingConfig(groups = listOf(manual)), "US", directAllowed = true)
        val editedRegion = original.groups.last().copy(name = "Custom US rules")
        val config = mutableStateOf(original.copy(groups = listOf(manual, editedRegion)))
        var stored = RoutingConfigCodec.toJson(config.value)
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = true,
                    onChange = { next ->
                        stored = RoutingConfigCodec.toJson(next)
                        config.value = RoutingConfigCodec.fromJson(stored)
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }

        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("CA")
        compose.onNodeWithTag("region.country.CA").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(manual, editedRegion), config.value.groups.take(2))
            assertEquals("ca", RoutingRegionSelection.selectedCountry(RoutingConfigCodec.fromJson(stored)))
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.clear").performClick()
        compose.runOnIdle {
            val reloaded = RoutingConfigCodec.fromJson(stored)
            assertEquals(listOf(manual, editedRegion), reloaded.groups)
            assertEquals(null, RoutingRegionSelection.selectedCountry(reloaded))
        }
    }

    @Test
    fun regionPickerUsesActualSavedActionForDirectAndAuto() {
        val config = mutableStateOf(RoutingRegionSelection.select(RoutingConfig(), "RU", directAllowed = true))
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        true
                    },
                    localizedText = { it },
                )
            }
        }
        compose.onNodeWithText("routing_region_direct").assertExists()

        compose.runOnIdle { config.value = RoutingRegionSelection.select(config.value, "US", directAllowed = false) }
        compose.onNodeWithText("routing_region_vpn").assertExists()
        compose.onNodeWithText("routing_region_direct").assertDoesNotExist()
    }

    @Test
    fun regionPickerExplainsDefaultAndSameFallbackEffects() {
        val config = mutableStateOf(RoutingPresets.russia())
        val directAllowed = mutableStateOf(true)
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = directAllowed.value,
                    onChange = {
                        config.value = it
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                )
            }
        }

        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithText("routing_region_default_effect").assertExists()
        compose.onNodeWithTag("region.cancel").performClick()

        compose.runOnIdle { config.value = RoutingConfig(finalAction = RoutingGroupAction.Direct) }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithText("routing_region_same_fallback").assertExists()
        compose.onNodeWithTag("region.cancel").performClick()

        compose.runOnIdle {
            config.value = RoutingConfig()
            directAllowed.value = false
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithText("routing_region_windows_effect").assertExists()
        compose.onNodeWithTag("region.cancel").performClick()

        compose.runOnIdle { directAllowed.value = true }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithText("routing_region_default_effect").assertDoesNotExist()
        compose.onNodeWithText("routing_region_same_fallback").assertDoesNotExist()
        compose.onNodeWithText("routing_region_windows_effect").assertDoesNotExist()
    }

    @Test
    fun regionPickerShowsNoResultsAndCancelKeepsTheCurrentConfig() {
        val config = mutableStateOf(RoutingConfig())
        var changes = 0
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        changes++
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithText("routing_region_none").assertExists()
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("no-such-country")
        compose.onNodeWithText("routing_region_no_results").assertExists()
        compose.onNodeWithTag("region.cancel").performClick()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(RoutingConfig(), config.value)
            assertEquals(0, changes)
        }
    }

    @Test
    fun regionPickerExplainsGroupIdRemoteIdAndCapacityErrors() {
        val groupIdConflict = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "region-auto-us", "User group", true, RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("private.example")),
                ),
            ),
        )
        val config = mutableStateOf(groupIdConflict)
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("US")
        compose.onNodeWithTag("region.country.US").performScrollTo().performClick()
        compose.onNodeWithText("routing_region_error_group_id").assertExists()
        compose.runOnIdle { assertEquals(groupIdConflict, config.value) }
        compose.onNodeWithTag("region.cancel").performClick()

        val remoteConflict = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "custom", "Custom", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(
                        remoteRuleSets = listOf(
                            RemoteRuleSet(
                                "region-geoip-ca", "https://example.org/custom.srs", RuleSetKind.IP,
                            ),
                        ),
                    ),
                ),
            ),
        )
        compose.runOnIdle { config.value = remoteConflict }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("CA")
        compose.onNodeWithTag("region.country.CA").performScrollTo().performClick()
        compose.onNodeWithText("routing_region_error_rule_set_id").assertExists()
        compose.onNodeWithTag("region.search").performTextClearance()
        compose.onNodeWithText("routing_region_error_rule_set_id").assertDoesNotExist()
        compose.onNodeWithTag("region.cancel").performClick()

        val full = RoutingConfig(
            groups = List(RoutingModelRules.MAX_GROUPS) { index ->
                RoutingGroup(
                    "group-$index", "Group $index", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(domains = listOf("host-$index.example")),
                )
            },
        )
        compose.runOnIdle { config.value = full }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("BR")
        compose.onNodeWithTag("region.country.BR").performScrollTo().performClick()
        compose.onNodeWithText("routing_region_error_limit").assertExists()
        compose.runOnIdle { assertEquals(full, config.value) }
    }

    @Test
    fun regionPickerKeepsDialogOpenWhenSavingFailsAndCanClearAfterSuccess() {
        val config = mutableStateOf(RoutingRegionSelection.select(RoutingConfig(), "CA", directAllowed = false))
        var allowSave = false
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = { next ->
                        if (allowSave) config.value = next
                        allowSave
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.clear").performClick()
        compose.onNodeWithText("routing_region_save_failed").assertExists()
        compose.onNodeWithTag("region.dialog").assertExists()
        compose.onNodeWithTag("region.search").performTextInput("US")
        compose.onNodeWithText("routing_region_save_failed").assertDoesNotExist()
        compose.onNodeWithTag("region.country.US").performScrollTo().performClick()
        compose.onNodeWithText("routing_region_save_failed").assertExists()
        compose.runOnIdle { allowSave = true }
        compose.onNodeWithTag("region.clear").performClick()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptyList<RoutingGroup>(), config.value.groups) }
    }

    @Test
    fun regionPickerDisablesSelectionWhileBusyAndDismissesWithoutSaving() {
        val enabled = mutableStateOf(true)
        val config = mutableStateOf(RoutingConfig())
        compose.setContent {
            OzeroTheme {
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        true
                    },
                    localizedText = { it },
                    enabled = enabled.value,
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("US")
        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithTag("region.country.US").assertIsNotEnabled()
        compose.onNodeWithTag("region.clear").assertIsNotEnabled()
        compose.onNodeWithTag("region.cancel").performClick()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(RoutingConfig(), config.value) }
    }

    @Test
    fun regionPickerDismissesOnBackWithoutSaving() {
        val config = mutableStateOf(RoutingConfig())
        var parentBacks = 0
        compose.setContent {
            OzeroTheme {
                BackHandler { parentBacks++ }
                RoutingRegionSelector(
                    config.value,
                    directAllowed = false,
                    onChange = {
                        config.value = it
                        true
                    },
                    localizedText = { it },
                    tag = "region",
                    languageTag = "en",
                )
            }
        }
        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.dialog").assertExists()
        pressBack()
        compose.waitForIdle()
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, parentBacks) }

        compose.onNodeWithTag("region.open").performClick()
        compose.onNodeWithTag("region.search").performTextInput("US")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("region.dialog").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, parentBacks)
            assertEquals(RoutingConfig(), config.value)
            compose.activity.onBackPressedDispatcher.onBackPressed()
            assertEquals(1, parentBacks)
        }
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
        var saved: RoutingGroup? = null
        var cancelled = false
        compose.setContent {
            OzeroTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RoutingGroupEditor(
                        draft = draft.value,
                        availableEngineIds = emptyList(),
                        directAllowed = true,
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
        compose.onNodeWithText("HTTPS URL").performScrollTo().performTextClearance()
        compose.onNodeWithText("HTTPS URL").performTextInput("https://example.org/work.srs")
        compose.onNodeWithText("IP-подсети").performScrollTo().performClick()
        compose.onNodeWithText("Применить список").performScrollTo().performClick()
        compose.onNodeWithText("Редактировать").performScrollTo().performClick()
        compose.onNodeWithText("Отмена списка").performScrollTo().performClick()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("work-list", saved?.sources?.remoteRuleSets?.single()?.id)
            assertFalse(cancelled)
            assertEquals(emptyList<Any>(), group.sources.remoteRuleSets)
        }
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
        compose.onNodeWithText("TCP").performScrollTo().performClick()
        compose.onNodeWithText("HTTP").performScrollTo().performClick()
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
