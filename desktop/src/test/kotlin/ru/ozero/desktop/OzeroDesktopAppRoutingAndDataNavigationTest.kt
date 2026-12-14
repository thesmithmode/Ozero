package ru.ozero.desktop

import androidx.compose.foundation.ScrollState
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopPreferencesStore
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.settings.DesktopUserPreferences
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingMatchMode
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicyJson
import ru.ozero.shared.routingui.RoutingPolicyEditorTags

@OptIn(ExperimentalTestApi::class)
internal class OzeroDesktopAppRoutingAndDataNavigationTest : OzeroDesktopAppNavigationTestFixture() {
    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `root routing policy import presents invalid JSON and clears the error after a valid import`() {
        val validPolicyJson = DesktopRoutingPolicyJson.toJson(DesktopRoutingPolicyStore.defaultPolicy())
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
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

            val invalidJsonError = onNodeWithText("Routing policy JSON is invalid")
            scrollToStart(splitTunnelScroll)
            settle()
            invalidJsonError.assertIsDisplayed()
            scrollTo(splitTunnelScroll, importField)
            importField.performTextReplacement(validPolicyJson)
            applyImport.assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText("Routing policy JSON is invalid").assertDoesNotExist()
        }

        assertEquals(DesktopRoutingPolicyStore.defaultPolicy(), DesktopRoutingPolicyStore().load())
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `routing mode and match groups survive dock transitions and root recreation`() {
        val preferences = DesktopPreferencesStore()
        preferences.save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        val policies = DesktopRoutingPolicyStore()
        withApp {
            clickDock("Туннелирование")
            onNodeWithText("Обход локальной сети").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(DesktopSplitTunnelMode.BYPASS_LAN, preferences.load().splitTunnelMode)
            onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            val original = policies.load().rules.single()
            assertEquals(DesktopRoutingMatchMode.ALL, original.matchMode)
            clickText("OR")
            assertEquals(original.copy(matchMode = DesktopRoutingMatchMode.ANY), policies.load().rules.single())
            back()
            clickDock("Настройки")
            back()
            clickDock("Туннелирование")
            onNodeWithText("${original.id}:").assertExists()
            clickText("AND")
            assertEquals(original, policies.load().rules.single())
            clickText("OR")
            back()
            onNodeWithTag("power_disc").assertExists()
        }

        withApp {
            clickDock("Туннелирование")
            onNodeWithText("Трафик к локальным и специальным адресам идёт напрямую; публичный трафик — через VPN.")
                .assertExists()
            onNodeWithText("Все приложения").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(DesktopSplitTunnelMode.ALL, preferences.load().splitTunnelMode)
            onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(
                listOf(DesktopRoutingMatchMode.ANY, DesktopRoutingMatchMode.ALL),
                policies.load().rules.map { it.matchMode },
            )
        }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `routing editor keeps failed changes in memory until group persistence recovers`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        val path = DesktopPaths.current.routingPolicy()
        assertTrue(path.startsWith(home))
        withApp {
            clickDock("Туннелирование")
            Files.createDirectory(path)
            onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            val message = "Routing policy path is not a regular file"
            onNodeWithText(message).assertExists()
            Files.delete(path)
            clickText("OR")
            onNodeWithText(message).assertDoesNotExist()
            val stored = DesktopRoutingPolicyStore().load()
            assertEquals(DesktopRoutingMatchMode.ANY, stored.rules.single().matchMode)

            Files.move(path, path.resolveSibling("original-policy.json"))
            Files.createDirectory(path)
            clickText("AND")
            onNodeWithText(message).assertExists()
            Files.delete(path)
            onNodeWithTag(RoutingPolicyEditorTags.ADD_RULE).performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText(message).assertDoesNotExist()
            val recovered = DesktopRoutingPolicyStore().load().rules
            assertEquals(2, recovered.size)
            assertEquals(stored.rules.single().copy(matchMode = DesktopRoutingMatchMode.ALL), recovered.first())
        }
    }

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `unreadable policy remains untouched across navigation until the first explicit edit`() {
        DesktopPreferencesStore().save(DesktopUserPreferences(appMode = DesktopAppMode.EXPERT))
        val path = DesktopPaths.current.routingPolicy()
        assertTrue(path.startsWith(home))
        Files.writeString(path, "{")
        val message = "Не удалось загрузить правила маршрутизации."
        withApp {
            clickDock("Туннелирование")
            onNodeWithText(message).assertExists()
            onNodeWithText("Правил маршрутизации пока нет").assertExists()
            back()
            clickDock("Туннелирование")
            onNodeWithText(message).assertExists()
            assertEquals("{", Files.readString(path))
            onNodeWithText("Блокировать").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            onNodeWithText(message).assertDoesNotExist()
            assertEquals(DesktopRoutingAction.BLOCK, DesktopRoutingPolicyStore().load().defaultAction)
            onNodeWithText("Напрямую").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(DesktopRoutingAction.DIRECT, DesktopRoutingPolicyStore().load().defaultAction)
            onNodeWithText("Движок").performSemanticsAction(SemanticsActions.OnClick)
            settle()
            assertEquals(DesktopRoutingPolicyStore.defaultPolicy(), DesktopRoutingPolicyStore().load())
        }
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun `root subscription add rejects local URL before persisting an entry`() {
        val singboxScroll = ScrollState(0)
        withApp(singboxSettingsScrollState = singboxScroll) {
            clickDock("Настройки")
            clickText("Sing-box")
            val nameField = onNode(hasSetTextAction() and hasText("Название"))
            scrollTo(singboxScroll, nameField)
            nameField.performTextReplacement("Offline subscription")
            val urlField = onNode(hasSetTextAction() and hasText("URL подписки"))
            scrollTo(singboxScroll, urlField)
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
            val addButton = onNodeWithText("Добавить подписку")
            scrollTo(singboxScroll, addButton)
            addButton.assertIsDisplayed().assertIsEnabled().performClick()
            settle()
            val validationError = onNodeWithText("Subscription URL must be a valid HTTP or HTTPS URL")
            scrollTo(singboxScroll, validationError)
            validationError.assertIsDisplayed()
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

                setContent { fixture.Content() }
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
