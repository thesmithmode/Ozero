package ru.ozero.app.ui.splittunnel

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routing.RoutingRulePreviewCard
import ru.ozero.shared.routing.RoutingRulePreviewLabels
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingPolicyScreenComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var view: View

    @Test
    fun customPreviewClearsItsResultWhenThePreviewSourceChanges() {
        val source = mutableStateOf(1)
        val config = RoutingConfig()
        val labels = RoutingRulePreviewLabels(
            title = "Проверка",
            input = "Домен",
            inputTag = "custom_preview_input",
            resultTag = "custom_preview_result",
        )
        compose.setContent {
            val currentSource = source.value
            OzeroTheme {
                RoutingRulePreviewCard(
                    config = config,
                    matchRuleSets = { _, _ -> null },
                    preview = { _, query -> "Источник $currentSource: $query" },
                    previewKey = currentSource,
                    labels = labels,
                )
            }
        }
        compose.onNodeWithText("Проверка условий и порядка групп", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Проверить").assertIsNotEnabled()
        compose.onNodeWithTag("custom_preview_input").performTextInput("example.org")
        compose.onNodeWithText("Проверить").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Источник 1: example.org").fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle { source.value = 2 }
        compose.onNodeWithTag("custom_preview_result").assertDoesNotExist()
        compose.onNodeWithText("Проверить").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Источник 2: example.org").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun previewFollowsChangedPriorityAndDisabledGroups() {
        val first = RoutingGroup(
            "first", "Первая", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val second = first.copy(id = "second", name = "Вторая", action = RoutingGroupAction.Block)
        val config = mutableStateOf(
            RoutingConfig(groups = listOf(first, second), finalAction = RoutingGroupAction.Auto, privateDirect = false),
        )
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        compose.onNodeWithText("Проверка идёт сверху вниз. Первое совпавшее правило задаёт маршрут.")
            .assertDoesNotExist()
        fun preview(expected: String) {
            compose.onNodeWithText("Проверить").performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(expected).performScrollTo().assertExists()
        }
        compose.onNodeWithTag("routing_rule_preview_domain").performScrollTo().performTextInput("example.org")
        preview("Первое совпадение: 1. Первая → Напрямую")
        compose.onNode(
            hasContentDescription("Повысить приоритет") and hasAnyAncestor(hasTestTag("android_routing_group_second")),
        ).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(second, first), config.value.groups) }
        compose.onNodeWithTag("routing_rule_preview_result").assertDoesNotExist()
        preview("Первое совпадение: 1. Вторая → Блокировать")
        compose.onNodeWithText("Поиск групп правил").performScrollTo().performTextInput("Первая")
        compose.onNode(
            hasContentDescription("Повысить приоритет") and hasAnyAncestor(hasTestTag("android_routing_group_first")),
        ).performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf(second, first), config.value.groups) }
        compose.onNodeWithText("Очистить поиск").performScrollTo().performClick()
        compose.onNodeWithTag("android_routing_switch_second").performScrollTo().performClick()
        preview("Первое совпадение: 2. Первая → Напрямую")
        compose.onNodeWithTag("android_routing_switch_first").performScrollTo().performClick()
        preview("Группы не совпали → Текущий движок")
    }

    @Test
    fun matchModesRoundTripWithoutChangingOtherGroups() {
        val first = RoutingGroup(
            "first", "Первая", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.com"), ports = listOf(443)),
        )
        val second = first.copy(id = "second", name = "Вторая", matchAll = true)
        val config = mutableStateOf(RoutingConfig(groups = listOf(first, second)))
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        fun edit(id: String) {
            compose.onNode(hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_$id")))
                .performScrollTo().performClick()
        }
        fun chip(label: String) = compose.onNode(
            hasText(label) and hasAnyAncestor(hasTestTag("routing_group_editor")),
        )
        edit(first.id)
        chip("Любое условие").assertIsSelected()
        chip("Все типы условий").performScrollTo().performClick()
        chip("Все типы условий").assertIsSelected()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(config.value.groups[0].matchAll)
            assertTrue(config.value.groups[1].matchAll)
        }
        edit(second.id)
        chip("Все типы условий").assertIsSelected()
        chip("Любое условие").performScrollTo().performClick()
        chip("Все типы условий").assertIsNotSelected()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(config.value.groups[0].matchAll)
            assertTrue(!config.value.groups[1].matchAll)
            assertEquals(first.sources, config.value.groups[0].sources)
            assertEquals(second.sources, config.value.groups[1].sources)
        }
    }

    @Test
    fun invalidPortKeepsDraftAndCanBeCorrectedBeforeSaving() {
        val group = RoutingGroup(
            "first", "Первая", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.com"), ports = listOf(443)),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(group)))
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        compose.onNode(hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_first")))
            .performScrollTo().performClick()
        val port = compose.onNodeWithText("Порты (443 или 1000:2000)")
        port.performScrollTo().performTextClearance()
        port.performTextInput("100001")
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.onNodeWithText("Проверьте порт. Допустимы значения от 1 до 65535.").performScrollTo().assertExists()
        compose.runOnIdle { assertEquals(group, config.value.groups.single()) }
        port.performScrollTo().performTextClearance()
        port.performTextInput("8443")
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(8443), config.value.groups.single().sources.ports) }
    }

    @Test
    fun selectedPackagesRemainRemovableOutsideSearchAndCatalogLimit() {
        val group = RoutingGroup(
            "group", "Приложения", true, RoutingGroupAction.Auto,
            RoutingGroupSources(processNames = listOf("missing.package", "org.example.app35")),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(group)))
        val apps = (1..40).map { InstalledApp("org.example.app$it", "App $it", false) }
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = apps,
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        compose.onNode(hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_group")))
            .performScrollTo().performClick()
        compose.onNodeWithText("Поиск приложения").performScrollTo().performTextInput("App 1")
        compose.onNodeWithTag("android_routing_package_org.example.app1").performScrollTo().assertIsOff().performClick()
        compose.onNodeWithTag("android_routing_package_org.example.app1").performScrollTo().assertIsOn().performClick()
        compose.onNodeWithText("Поиск приложения").performScrollTo().performTextClearance()
        compose.onNodeWithText("Поиск приложения").performTextInput("org.example.app2")
        compose.onNodeWithTag("android_routing_package_org.example.app2").performScrollTo().assertIsOff()
        compose.onNodeWithTag("android_routing_package_org.example.app35").performScrollTo().assertIsOn()
        compose.onNodeWithTag("android_routing_package_missing.package").performScrollTo().assertIsOn().performClick()
        compose.onNodeWithTag("android_routing_package_missing.package").assertDoesNotExist()
        compose.onNodeWithText("Поиск приложения").performScrollTo().performTextClearance()
        compose.onNodeWithText("Поиск приложения").performTextInput("нет такого приложения")
        compose.onNodeWithText("Других приложений не найдено").performScrollTo().assertExists()
        compose.onNodeWithTag("android_routing_package_org.example.app35").performScrollTo().assertIsOn()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf("org.example.app35"), config.value.groups.single().sources.processNames)
        }
    }

    @Test
    fun reopeningKeepsDraftUnlessTheGroupChangedExternally() {
        val group = RoutingGroup(
            "group", "Исходная", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(group)))
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        val edit = hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_group"))
        compose.onNode(edit).performScrollTo().performClick()
        compose.onNodeWithText("Название группы").performScrollTo().performTextClearance()
        compose.onNodeWithText("Название группы").performTextInput("Черновик")
        compose.onNode(edit).performScrollTo().performClick()
        compose.onNodeWithText("Черновик").assertExists()
        compose.runOnIdle { config.value = config.value.copy(groups = listOf(group.copy(name = "Изменено извне"))) }
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.onNodeWithText("Группа была изменена. Откройте её заново.").performScrollTo().assertExists()
        compose.runOnIdle { assertEquals("Изменено извне", config.value.groups.single().name) }
        compose.onNode(edit).performScrollTo().performClick()
        compose.onNode(hasText("Изменено извне") and hasSetTextAction()).performScrollTo().assertExists()
        compose.onNodeWithText("Черновик").assertDoesNotExist()
    }

    @Test
    fun unsupportedGroupCanBeRepairedOrDisabledButCannotBeEnabled() {
        val group = RoutingGroup(
            "group", "Настольная", true, RoutingGroupAction.engine("opera"),
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(group)))
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        val toggle = compose.onNodeWithTag("android_routing_switch_group")
        toggle.performScrollTo().assertIsOn().assertIsEnabled().performClick()
        toggle.assertIsOff().assertIsNotEnabled()
        compose.onNodeWithText(
            "Условия или движок недоступны на этом устройстве. Отредактируйте или удалите группу.",
        ).performScrollTo().assertExists()
        compose.onNode(hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_group")))
            .performScrollTo().performClick()
        compose.onNode(hasText("Текущий движок") and hasAnyAncestor(hasTestTag("routing_group_editor")))
            .performScrollTo().performClick()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(RoutingGroupAction.Auto, config.value.groups.single().action)
            assertTrue(!config.value.groups.single().enabled)
        }
        toggle.performScrollTo().assertIsOff().assertIsEnabled().performClick()
        toggle.assertIsOn()
    }

    @Test
    fun failedSaveKeepsDraftForRetryAndSuccessfulSaveClosesEditor() {
        val group = RoutingGroup(
            "group", "Исходная", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val state = mutableStateOf(
            AndroidRoutingPolicyState(config = RoutingConfig(groups = listOf(group)), loaded = true),
        )
        val requests = mutableListOf<RoutingConfig>()
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    state.value,
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = {
                        requests += it
                        state.value = if (requests.size == 2) {
                            // A fast failure can hide the intermediate saving state from Compose.
                            state.value.copy(writeAttempt = state.value.writeAttempt + 1)
                        } else {
                            state.value.copy(saving = true, error = null, writeAttempt = state.value.writeAttempt + 1)
                        }
                    },
                    onReset = {},
                )
            }
        }
        compose.onNode(hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_group")))
            .performScrollTo().performClick()
        compose.onNodeWithText("Название группы").performScrollTo().performTextClearance()
        compose.onNodeWithText("Название группы").performTextInput("Черновик")
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, requests.size)
            state.value = state.value.copy(error = "Предыдущая ошибка")
        }
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(saving = false, error = null) }
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.runOnIdle {
            state.value = state.value.copy(saving = false, error = "Не удалось сохранить правила.")
        }
        compose.onNodeWithTag("routing_group_editor").assertExists()
        compose.onNodeWithText("Черновик").performScrollTo().assertExists()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.onNodeWithTag("routing_group_editor").assertExists()
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(3, requests.size)
            assertEquals(requests[0], requests[1])
            assertEquals(requests[1], requests[2])
            state.value = AndroidRoutingPolicyState(config = requests.last(), loaded = true)
        }
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.runOnIdle { assertEquals("Черновик", state.value.config?.groups?.single()?.name) }
    }

    @Test
    fun createEditCancelAndRemoveGroupThroughTheScreen() {
        val config = mutableStateOf(RoutingConfig())
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        compose.onNodeWithTag("android_routing_add").performScrollTo().performClick()
        compose.onNodeWithText("Название группы").performScrollTo().performTextClearance()
        compose.onNodeWithText("Название группы").performTextInput("Рабочие сайты")
        compose.onNodeWithText("Домены (точное совпадение)").performScrollTo().performTextInput("example.org")
        compose.onNodeWithText("Сохранить").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("Рабочие сайты", config.value.groups.single().name)
            assertEquals(listOf("example.org"), config.value.groups.single().sources.domains)
            assertTrue(config.value.groups.single().enabled)
        }
        val group = hasAnyAncestor(hasTestTag("android_routing_group_group-1"))
        compose.onNode(hasText("Редактировать") and group).performScrollTo().performClick()
        compose.onNodeWithText("Название группы").performScrollTo().performTextClearance()
        compose.onNodeWithText("Название группы").performTextInput("Черновик")
        compose.onNodeWithText("Отмена").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("Рабочие сайты", config.value.groups.single().name) }
        compose.onNode(hasText("Редактировать") and group).performScrollTo().performClick()
        compose.onNodeWithTag("routing_group_editor").assertExists()
        compose.onNode(hasText("Удалить") and group).performScrollTo().performClick()
        compose.onNodeWithTag("routing_group_editor").assertDoesNotExist()
        compose.runOnIdle { assertTrue(config.value.groups.isEmpty()) }
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h800dp-mdpi")
    fun narrowPolicyShowsPrioritiesAndEditsDnsWithoutSavingTheDraft() {
        val groups = (1..8).map {
            RoutingGroup(
                "group$it", "Длинное название группы $it", true, RoutingGroupAction.Direct,
                RoutingGroupSources(domains = listOf("example.org")),
            )
        }
        val initial = RoutingConfig(groups = groups)
        val config = mutableStateOf(initial)
        compose.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 700.dp).testTag("routing_360_capture")) {
                    AndroidRoutingPolicyScreen(
                        AndroidRoutingPolicyState(config = config.value, loaded = true),
                        apps = emptyList(),
                        editable = true,
                        onBack = {},
                        onChange = { config.value = it },
                        onReset = {},
                    )
                }
            }
        }
        val viewport = compose.onNodeWithTag("routing_360_capture").assertIsDisplayed()
        val viewportBounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, viewportBounds.right - viewportBounds.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(bounds.width.toInt(), bounds.height.toInt(), Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.translate(-bounds.left, -bounds.top)
                view.draw(canvas)
                val first = bitmap.getPixel(0, 0)
                assertTrue((0 until bitmap.height step 10).any { bitmap.getPixel(bitmap.width / 2, it) != first })
                val directory = File("build/reports/ui-screens")
                directory.mkdirs()
                directory.resolve("routing-360.png").outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                bitmap.recycle()
            }
        }
        val group = compose.onNodeWithTag("android_routing_group_group1")
        group.performScrollTo()
        compose.onNode(hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_group1")))
            .performScrollTo().performClick()
        compose.onNodeWithTag("routing_dns_mode_auto").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("routing_dns_mode_direct").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("routing_dns_mode_tunnel").performScrollTo().performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(initial, config.value) }
    }

    @Test
    fun orderingSearchAndPresetsRespectTheCurrentPolicy() {
        val first = RoutingGroup(
            "first", "Первая", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("first.example")),
        )
        val second = first.copy(id = "second", name = "Вторая")
        val config = mutableStateOf(RoutingConfig(groups = listOf(first, second), dnsProvider = DnsProvider.QUAD9))
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        val firstRow = hasAnyAncestor(hasTestTag("android_routing_group_first"))
        compose.onNode(hasText("↓") and firstRow).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("second", "first"), config.value.groups.map { it.id }) }
        compose.onNodeWithText("Поиск групп правил").performScrollTo().performTextInput("Первая")
        compose.onNodeWithText("Очистить поиск").performScrollTo()
        compose.onNode(hasText("↑") and firstRow).assertIsNotEnabled()
        compose.onNodeWithText("Очистить поиск").performClick()
        compose.onNodeWithText("Россия").performScrollTo().performClick()
        compose.onNodeWithText("Отмена").performClick()
        compose.runOnIdle { assertEquals(listOf("second", "first"), config.value.groups.map { it.id }) }
        compose.onNodeWithText("Россия").performScrollTo().performClick()
        compose.onNodeWithText("Заменить").performClick()
        compose.runOnIdle {
            assertTrue(config.value.groups.isNotEmpty())
            assertTrue(config.value.groups.all { it.sources.processNames.isEmpty() })
            assertEquals(DnsProvider.QUAD9, config.value.dnsProvider)
        }
        compose.onNodeWithText("Весь трафик через VPN").performScrollTo().performClick()
        compose.onNodeWithText("Заменить").performClick()
        compose.runOnIdle {
            assertTrue(config.value.groups.isEmpty())
            assertEquals(DnsProvider.QUAD9, config.value.dnsProvider)
        }
    }

    @Test
    fun disabledGroupDetailsAndSearchDoNotModifyPolicy() {
        val group = RoutingGroup(
            "group", "Группа", false, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val config = mutableStateOf(RoutingConfig(groups = listOf(group)))
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        compose.onNodeWithText("Показать подробности").performScrollTo().performClick()
        compose.onNodeWithText("Свернуть подробности").performScrollTo().performClick()
        compose.onNodeWithText("Показать подробности").assertExists()
        compose.onNodeWithText("Поиск групп правил").performScrollTo().performTextInput("нет совпадений")
        compose.onNodeWithText("Группы не найдены").performScrollTo().assertExists()
        compose.onNodeWithText("Очистить поиск").performClick()
        compose.runOnIdle { assertEquals(listOf(group), config.value.groups) }
    }

    @Test
    fun loadingAndInvalidPolicyExposeResetOnlyWhenEditable() {
        val state = mutableStateOf(AndroidRoutingPolicyState(loaded = false))
        var resets = 0
        val editable = mutableStateOf(false)
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    state.value,
                    apps = emptyList(),
                    editable = editable.value,
                    onBack = {},
                    onChange = { error("Unexpected policy change") },
                    onReset = { resets++ },
                )
            }
        }
        compose.onNodeWithText("Загрузка правил…").assertIsDisplayed()
        compose.runOnIdle { state.value = AndroidRoutingPolicyState(loaded = true, error = "Ошибка") }
        compose.onNodeWithText("Ошибка").assertIsDisplayed()
        compose.onNodeWithText("Сбросить сохранённые правила").assertIsNotEnabled()
        compose.runOnIdle { editable.value = true }
        compose.onNodeWithText("Сбросить сохранённые правила").performClick()
        compose.runOnIdle { assertEquals(1, resets) }
    }

    @Test
    fun presetConfirmationDoesNotOverwritePolicyThatBecomesUnavailableOrLocked() {
        val original = RoutingConfig(dnsProvider = DnsProvider.QUAD9)
        val state = mutableStateOf(AndroidRoutingPolicyState(config = original, loaded = true))
        var writes = 0
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    state.value,
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { writes++ },
                    onReset = {},
                )
            }
        }
        compose.onNodeWithText("Россия").performScrollTo().performClick()
        compose.runOnIdle { state.value = state.value.copy(config = null) }
        compose.onNodeWithText("Заменить").performClick()
        compose.onNodeWithText("Заменить группы правил?").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(config = original) }
        compose.onNodeWithText("Россия").performScrollTo().performClick()
        compose.runOnIdle { state.value = state.value.copy(saving = true) }
        compose.onNodeWithText("Заменить").performClick()
        compose.onNodeWithText("Заменить группы правил?").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, writes)
            state.value = state.value.copy(config = null)
        }
        compose.onNodeWithText("Сбросить сохранённые правила").assertIsNotEnabled()
    }

    @Test
    fun removingAnotherGroupPreservesDraftAndSwitchingFromNewGroupLoadsSelectedGroup() {
        val first = RoutingGroup(
            "first", "Первая", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("first.example")),
        )
        val second = first.copy(id = "second", name = "Вторая")
        val config = mutableStateOf(RoutingConfig(groups = listOf(first, second)))
        compose.setContent {
            OzeroTheme {
                AndroidRoutingPolicyScreen(
                    AndroidRoutingPolicyState(config = config.value, loaded = true),
                    apps = emptyList(),
                    editable = true,
                    onBack = {},
                    onChange = { config.value = it },
                    onReset = {},
                )
            }
        }
        val firstRow = hasAnyAncestor(hasTestTag("android_routing_group_first"))
        val secondRow = hasAnyAncestor(hasTestTag("android_routing_group_second"))
        compose.onNode(hasText("Редактировать") and firstRow).performScrollTo().performClick()
        compose.onNodeWithText("Название группы").performScrollTo().performTextClearance()
        compose.onNodeWithText("Название группы").performTextInput("Черновик")
        compose.onNode(hasText("Удалить") and secondRow).performScrollTo().performClick()
        compose.onNode(hasText("Черновик") and hasSetTextAction()).performScrollTo().assertExists()
        compose.runOnIdle { assertEquals(listOf(first), config.value.groups) }
        compose.onNodeWithTag("android_routing_add").performScrollTo().performClick()
        compose.onNode(hasText("Редактировать") and firstRow).performScrollTo().performClick()
        compose.onNode(hasText("Первая") and hasSetTextAction()).performScrollTo().assertExists()
        compose.onNodeWithText("Черновик").assertDoesNotExist()
    }
}
