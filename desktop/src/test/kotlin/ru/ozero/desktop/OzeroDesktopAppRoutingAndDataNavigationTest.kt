package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopRoutingScreenTags
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.vpn.routing.DesktopRoutingConfigJson
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicyJson
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingPolicyEditorTags
import ru.ozero.shared.routingui.RoutingPresets

@OptIn(ExperimentalTestApi::class)
internal class OzeroDesktopAppRoutingAndDataNavigationTest : OzeroDesktopAppNavigationTestFixture() {
    private val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `root routing policy import presents invalid JSON and clears the error after a valid import`() {
        val validPolicyJson = DesktopRoutingPolicyJson.toJson(DesktopRoutingPolicyStore.defaultPolicy())
        val splitTunnelScroll = ScrollState(0)
        withApp(splitTunnelScrollState = splitTunnelScroll) {
            clickDock("Туннелирование")
            scrollToEnd(splitTunnelScroll)
            onNodeWithTag(RoutingPolicyEditorTags.IMPORT).performClick()
            settle()
            val importField = onNodeWithTag(RoutingPolicyEditorTags.IMPORT_JSON)
            scrollTo(splitTunnelScroll, importField)
            importField.performTextReplacement("{")
            settle()
            val applyImport = onNodeWithTag(RoutingPolicyEditorTags.APPLY_IMPORT)
            applyImport.assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()

            val invalidJsonError = onNodeWithText("Некорректный JSON. Проверьте синтаксис и повторите импорт.")
            scrollTo(splitTunnelScroll, importField)
            settle()
            invalidJsonError.assertIsDisplayed()
            scrollTo(splitTunnelScroll, importField)
            importField.performTextReplacement(validPolicyJson)
            applyImport.assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText("Некорректный JSON. Проверьте синтаксис и повторите импорт.").assertDoesNotExist()
            onNodeWithText("Заменить текущую политику?").assertIsDisplayed()
            onNodeWithText("Заменить").performSemanticsAction(SemanticsActions.OnClick)
            settle()
        }

        assertEquals(DesktopRoutingConfigJson.fromJson(validPolicyJson), DesktopRoutingPolicyStore().loadConfig())
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `routing mode and match groups survive dock transitions and root recreation`() {
        val preferences = DesktopPreferencesStore()
        val policies = DesktopRoutingPolicyStore()
        if (windows) policies.saveConfig(RoutingPresets.russia().copy(finalAction = RoutingGroupAction.Auto))
        var before = emptyList<RoutingGroup>()
        var original: RoutingGroup? = null
        withApp {
            clickDock("Туннелирование")
            onNodeWithTag("split_tunnel_bypass_lan").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(DesktopSplitTunnelMode.BYPASS_LAN, preferences.load().splitTunnelMode)
            before = policies.loadConfig().groups
            onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(before, policies.loadConfig().groups)
            onNodeWithText("Сохранить").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            val added = policies.loadConfig().groups.last()
            original = added
            assertEquals(before, policies.loadConfig().groups.dropLast(1))
            assertFalse(added.enabled)
            assertTrue(added.sources.isEmpty())
            onNodeWithTag(DesktopRoutingScreenTags.GROUP_SWITCH + before.first().id)
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(!before.first().enabled, policies.loadConfig().groups.first().enabled)
            back()
            clickDock("Настройки")
            back()
            clickDock("Туннелирование")
            onNodeWithTag(DesktopRoutingScreenTags.GROUP + added.id).assertExists()
            onNodeWithTag(DesktopRoutingScreenTags.GROUP_SWITCH + before.first().id)
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(before + added, policies.loadConfig().groups)
            back()
            onNodeWithTag("power_disc").assertExists()
        }

        withApp {
            clickDock("Туннелирование")
            onNodeWithText(
                "Локальные и специальные адреса обходят туннель. " +
                    "Для остальных действуют правила и маршрут по умолчанию.",
            )
                .assertExists()
            onNodeWithTag("split_tunnel_bypass_lan").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(DesktopSplitTunnelMode.ALL, preferences.load().splitTunnelMode)
            val added = checkNotNull(original)
            onNodeWithTag(DesktopRoutingScreenTags.GROUP + added.id).assertExists()
            onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText("Сохранить").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            val groups = policies.loadConfig().groups
            assertEquals(before.size + 2, groups.size)
            assertEquals(added, groups[before.size])
        }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `routing editor keeps failed changes in memory until group persistence recovers`() {
        val path = DesktopPaths.current.routingPolicy()
        assertTrue(path.startsWith(home))
        Files.createDirectories(path.parent)
        withApp {
            clickDock("Туннелирование")
            val initial = DesktopRoutingPolicyStore().loadConfig()
            Files.createDirectory(path)
            onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText("Сохранить").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            val message = "Не удалось сохранить правила маршрутизации."
            onNodeWithText(message).assertExists()
            Files.delete(path)
            onNodeWithText("Сохранить").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithTag(
                DesktopRoutingScreenTags.FINAL_ACTION + "block",
            ).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText(message).assertDoesNotExist()
            val stored = DesktopRoutingPolicyStore().loadConfig()
            assertEquals(initial.groups.size + 1, stored.groups.size)
            assertEquals(RoutingGroupAction.Block, stored.finalAction)

            Files.move(path, path.resolveSibling("original-policy.json"))
            Files.createDirectory(path)
            onNodeWithTag(
                DesktopRoutingScreenTags.FINAL_ACTION + if (windows) "auto" else "direct",
            ).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText(message).assertExists()
            Files.delete(path)
            onNodeWithTag(DesktopRoutingScreenTags.ADD_GROUP).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText("Сохранить").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText(message).assertDoesNotExist()
            val recovered = DesktopRoutingPolicyStore().loadConfig()
            assertEquals(stored.groups.size + 1, recovered.groups.size)
            assertEquals(stored.groups, recovered.groups.dropLast(1))
            assertEquals(if (windows) RoutingGroupAction.Auto else RoutingGroupAction.Direct, recovered.finalAction)
        }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `unreadable policy remains untouched across navigation until the first explicit edit`() {
        val path = DesktopPaths.current.routingPolicy()
        assertTrue(path.startsWith(home))
        Files.createDirectories(path.parent)
        Files.writeString(path, "{")
        val message = "Не удалось загрузить правила маршрутизации."
        withApp {
            clickDock("Туннелирование")
            onNodeWithText(message).assertExists()
            val defaultAction = if (windows) "Текущий движок" else "Напрямую"
            assertTrue(onNodeWithText(defaultAction).fetchSemanticsNode().config[SemanticsProperties.Selected])
            back()
            clickDock("Туннелирование")
            onNodeWithText(message).assertExists()
            assertEquals("{", Files.readString(path))
            onNodeWithText("Блокировать").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText(message).assertDoesNotExist()
            assertEquals(RoutingGroupAction.Block, DesktopRoutingPolicyStore().loadConfig().finalAction)
            if (!windows) onNodeWithText("Напрямую").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(
                if (windows) RoutingGroupAction.Block else RoutingGroupAction.Direct,
                DesktopRoutingPolicyStore().loadConfig().finalAction,
            )
            onNodeWithText("Текущий движок").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(
                DesktopRoutingPolicyStore.defaultConfig().copy(finalAction = RoutingGroupAction.Auto),
                DesktopRoutingPolicyStore().loadConfig(),
            )
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `root subscription add rejects local URL before persisting an entry`() {
        val singboxScroll = LazyListState()
        withApp(singboxSettingsScrollState = singboxScroll) {
            clickDock("Настройки")
            clickText("Sing-box")
            openSingboxAdd("Добавить подписку")
            val nameField = onNode(hasSetTextAction() and hasText("Название"))
            nameField.performTextReplacement("Offline subscription")
            val urlField = onNode(hasSetTextAction() and hasText("URL подписки"))
            urlField.performTextReplacement("file:///no-network")
            val updatedNameField = onNode(hasSetTextAction() and hasText("Offline subscription"))
            val updatedUrlField = onNode(hasSetTextAction() and hasText("file:///no-network"))
            assertEquals(
                "Offline subscription",
                updatedNameField.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
            )
            assertEquals(
                "file:///no-network",
                updatedUrlField.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
            )
            settle()
            val addButton = onNodeWithTag("singbox_add_group_confirm")
            addButton.assertIsDisplayed().assertIsEnabled().performClick()
            settle()
            val validationError = onNodeWithText("Введите полный URL подписки, начинающийся с http:// или https://.")
            validationError.assertIsDisplayed()
            updatedNameField.assertExists()
            updatedUrlField.assertExists()
        }

        assertTrue(DesktopSubscriptionStore().load().isEmpty())
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `root logs refreshes newly appended entries and clears only after confirmation`() {
        val logStore = DesktopLogStore(home.resolve(".config/Ozero/test-desktop.log"))
        logStore.append(DesktopLogStore.Level.INFO, "Fixture", "initial diagnostic entry")
        DesktopAppTestFixture(home, logStore = logStore).use { fixture ->
            runComposeUiTest {
                mainClock.autoAdvance = false

                fun awaitLogText(text: String, present: Boolean = true) {
                    waitUntil(timeoutMillis = 10_000) {
                        mainClock.advanceTimeByFrame()
                        onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() == present
                    }
                    if (present) {
                        onNodeWithText(text).assertIsDisplayed()
                    } else {
                        onNodeWithText(text).assertDoesNotExist()
                    }
                }

                fun clickLogAction(text: String) {
                    onNodeWithText(text).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
                }

                val settingsScroll = LazyListState()
                settingsOverviewScrollState = settingsScroll
                setContent { fixture.Content(settingsScrollState = settingsScroll) }
                settle()
                clickDock("Настройки")
                clickText("Логи")
                awaitLogText("initial diagnostic entry")

                logStore.append(DesktopLogStore.Level.ERROR, "Fixture", "late diagnostic failure")
                clickLogAction("Обновить")
                awaitLogText("late diagnostic failure")

                clickLogAction("Очистить")
                awaitLogText("Очистить журнал?")
                clickLogAction("Отмена")
                awaitLogText("Очистить журнал?", present = false)
                onNodeWithText("late diagnostic failure").assertIsDisplayed()
                assertTrue(logStore.readRecent().any { "late diagnostic failure" in it })

                clickLogAction("Очистить")
                awaitLogText("Очистить журнал?")
                clickLogAction("Очистить журнал")
                awaitLogText("Очистить журнал?", present = false)
                awaitLogText("Нет событий для выбранных фильтров.")
                onNodeWithText("0 / 0").assertIsDisplayed()
                assertTrue(logStore.readRecent().isEmpty())
            }
        }
    }
}
